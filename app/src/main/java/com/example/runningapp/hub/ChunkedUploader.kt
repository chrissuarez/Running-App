package com.example.runningapp.hub

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/** The three requests of a chunked upload, the same for a Run detail file and for the Archive. Each throws [IOException] when no answer came. */
interface ChunkedTransport {
    /** `POST` the start body (from [startUploadBody] or [archiveStartBody]); also resumes. */
    fun startUpload(credentials: HubCredentials, body: String): HttpReply

    /** `PUT .../{uploadId}/chunks/{index}`. Sending a chunk again replaces it. */
    fun putChunk(credentials: HubCredentials, uploadId: String, index: Int, bytes: ByteArray): HttpReply

    /** `POST .../{uploadId}/complete`. */
    fun complete(credentials: HubCredentials, uploadId: String): HttpReply
}

/**
 * The chunked flow of docs/hub-sync-v1.md shared by Run detail files and Archives: start (or resume), send the
 * chunks the hub lacks, complete. Every step is safe to repeat, so a failed attempt is made again at the next
 * one, resuming from the chunks the hub reports having.
 *
 * Each request is bounded by [callDeadlineMillis] and by the caller's `stopAt`, whatever the hub does: when the
 * time is up, or the caller is cancelled, the request's connection is closed and the call returns once the
 * request has finished (or after a short grace), and a late answer is dropped.
 */
class ChunkedUploader(
    private val transport: ChunkedTransport,
    private val callDeadlineMillis: Long = CALL_DEADLINE_MILLIS,
    /** The biggest chunk this app will hold in memory: a hub chunk size above it is not trusted. */
    private val chunkLimit: Int = DETAIL_CHUNK_BYTES,
) {
    /** Why the last request ended in "try again later" ("hub error 502", "no connection"), or null when it did not or the time was up first. */
    @Volatile
    var lastRetryReason: String? = null
        private set

    /** [startBody] names the file (its Run or month), size and checksum; [stopAt] is a [System.nanoTime]. */
    suspend fun upload(hub: HubCredentials, startBody: String, payload: DetailPayload, stopAt: Long): DetailOutcome {
        repeat(MAX_STARTS) {
            val started = when (val reply = call(DetailCall.Start, stopAt) { transport.startUpload(hub, startBody) }) {
                is DetailReply.Started -> reply
                else -> return outcomeOf(reply)
            }
            // A hub chunk size we cannot hold in memory, or a count that does not cover the file, is not the contract.
            if (started.chunkSize > chunkLimit || started.chunkCount != chunkCount(payload.size, started.chunkSize)) return DetailOutcome.RetryLater
            val plan = chunkPlan(payload.size, started.chunkSize)
            var toSend = plan.indices.filter { it !in started.received }
            var vanished = false
            for (round in 0 until MAX_COMPLETE_ROUNDS) {
                for (index in toSend) {
                    val (offset, length) = plan.getOrNull(index) ?: return DetailOutcome.RetryLater
                    val bytes = payload.read(offset, length)
                    when (val reply = call(DetailCall.Chunk, stopAt) { transport.putChunk(hub, started.uploadId, index, bytes) }) {
                        DetailReply.Accepted -> Unit
                        DetailReply.UnknownUpload -> { vanished = true; break }
                        else -> return outcomeOf(reply)
                    }
                }
                if (vanished) break
                when (val reply = call(DetailCall.Complete, stopAt) { transport.complete(hub, started.uploadId) }) {
                    is DetailReply.Stored -> return if (reply.size == payload.size) DetailOutcome.Stored else DetailOutcome.RunFailed
                    is DetailReply.ChunksMissing -> toSend = reply.missing.filter { it in plan.indices }
                    // Stored already (a lost "complete" answer) or cleaned up: starting again is the way.
                    DetailReply.UnknownUpload -> { vanished = true; break }
                    else -> return outcomeOf(reply)
                }
            }
            if (!vanished) return DetailOutcome.RunFailed
        }
        return DetailOutcome.RunFailed
    }


    internal fun outcomeOf(reply: DetailReply): DetailOutcome = when (reply) {
        DetailReply.SignInFailed -> DetailOutcome.SignInFailed
        DetailReply.HubTooOld -> DetailOutcome.HubTooOld
        is DetailReply.Refused, DetailReply.TooLarge -> DetailOutcome.Refused
        DetailReply.RetryLater -> DetailOutcome.RetryLater
        // BadChecksum discards the upload and UnknownUpload/ChunksMissing/odd success shapes are not
        // this step's answer: the Run waits for the next attempt, which starts again.
        else -> DetailOutcome.RunFailed
    }


    /** One request, read by [readDetailReply], dropped when its time is up. A network error is [DetailReply.RetryLater]. */
    internal suspend fun call(kind: DetailCall, stopAt: Long, request: () -> HttpReply): DetailReply {
        lastRetryReason = null
        val left = TimeUnit.NANOSECONDS.toMillis(stopAt - System.nanoTime())
        if (left <= 0) return DetailReply.RetryLater
        val limit = minOf(left, callDeadlineMillis)
        val abort = RequestAbort()
        val finished = CountDownLatch(1)
        val pending = executor.submit<HttpReply> {
            RequestAbort.current.set(abort)
            try {
                request()
            } finally {
                RequestAbort.current.remove()
                finished.countDown()
            }
        }
        val reply = try {
            runInterruptible(Dispatchers.IO) {
                try {
                    pending.get(limit, TimeUnit.MILLISECONDS)
                } catch (e: TimeoutException) {
                    null
                } catch (e: ExecutionException) {
                    if (e.cause is IOException) null else throw (e.cause ?: e)
                }
            }
        } finally {
            // Timed out or cancelled: close the connection and wait for the request's thread, so no
            // dropped request can still be writing to the hub once this call (and the sync) has let go.
            if (finished.count > 0) {
                abort.abort()
                pending.cancel(true)
                withContext(NonCancellable + Dispatchers.IO) { finished.await(ABORT_GRACE_MILLIS, TimeUnit.MILLISECONDS) }
            }
        } ?: run { lastRetryReason = NO_CONNECTION; return DetailReply.RetryLater }
        return readDetailReply(kind, reply).also { if (it == DetailReply.RetryLater) lastRetryReason = retryReasonFor(reply.status) }
    }

    private companion object {
        const val CALL_DEADLINE_MILLIS = 5 * 60_000L
        const val MAX_STARTS = 3

        /** How long a dropped request's thread gets to finish once its connection is closed. */
        const val ABORT_GRACE_MILLIS = 5_000L
        const val MAX_COMPLETE_ROUNDS = 3

        /** Runs the blocking requests, so a hub that never answers cannot hold the caller past its deadline. */
        val executor = Executors.newCachedThreadPool { runnable -> Thread(runnable, "hub-upload-call").apply { isDaemon = true } }
    }
}

package com.example.runningapp.hub

import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/** The four Run detail requests. Each throws [IOException] when no answer came. */
interface DetailTransport {
    /** `PUT /sync/v1/run-details/{runId}`, the file's bytes, header `X-Content-SHA256`. */
    fun putWhole(credentials: HubCredentials, runId: String, sha256: String, bytes: ByteArray): HttpReply

    /** `POST /sync/v1/run-details/uploads` with [body] from [startUploadBody]; also resumes. */
    fun startUpload(credentials: HubCredentials, body: String): HttpReply

    /** `PUT /sync/v1/run-details/uploads/{uploadId}/chunks/{index}`. Sending a chunk again replaces it. */
    fun putChunk(credentials: HubCredentials, uploadId: String, index: Int, bytes: ByteArray): HttpReply

    /** `POST /sync/v1/run-details/uploads/{uploadId}/complete`. */
    fun complete(credentials: HubCredentials, uploadId: String): HttpReply
}

/** How one Run's upload ended. */
enum class DetailOutcome {
    /** The hub holds the file. */
    Stored,

    /** The hub or the network is not answering well (timeout, 408, 429, 5xx, no connection): stop and try at the next attempt. */
    RetryLater,

    /** Only this Run's upload went wrong (bad checksum, an upload that keeps vanishing): leave it pending, carry on with the others. */
    RunFailed,

    /** The hub refused this file: set it aside until the Run changes. */
    Refused,
    SignInFailed,
    HubTooOld,
}

/**
 * Sends one Run's detail file: one request when it fits [wholeFileLimit], else the chunked flow. Every
 * step is safe to repeat (the hub replaces a chunk or a file it already holds), so a failed attempt is
 * simply made again at the next one, resuming from the chunks the hub reports having.
 *
 * Each request is bounded by [callDeadlineMillis] and by the caller's [upload] deadline, whatever the
 * hub does: when the time is up, or the caller is cancelled, the request's connection is closed and the
 * call returns once the request has finished (or after a short grace), and a late answer is dropped.
 */
class RunDetailUploader(
    private val transport: DetailTransport,
    private val callDeadlineMillis: Long = CALL_DEADLINE_MILLIS,
    private val wholeFileLimit: Int = DETAIL_CHUNK_BYTES,
) {
    /** [stopAt] is a [System.nanoTime] after which no request is begun and a running one is dropped. */
    suspend fun upload(hub: HubCredentials, runId: String, payload: DetailPayload, stopAt: Long): DetailOutcome {
        if (payload.size <= 0) return DetailOutcome.Refused
        if (payload.size <= wholeFileLimit) {
            val bytes = payload.read(0, payload.size.toInt())
            when (val reply = call(DetailCall.Put, stopAt) { transport.putWhole(hub, runId, payload.sha256, bytes) }) {
                is DetailReply.Stored -> return if (reply.size == payload.size) DetailOutcome.Stored else DetailOutcome.RunFailed
                DetailReply.TooLarge -> Unit // the chunked flow takes any size
                else -> return outcomeOf(reply)
            }
        }
        return chunked(hub, runId, payload, stopAt)
    }

    private suspend fun chunked(hub: HubCredentials, runId: String, payload: DetailPayload, stopAt: Long): DetailOutcome {
        repeat(MAX_STARTS) {
            val started = when (val reply = call(DetailCall.Start, stopAt) { transport.startUpload(hub, startUploadBody(runId, payload.size, payload.sha256)) }) {
                is DetailReply.Started -> reply
                else -> return outcomeOf(reply)
            }
            // A hub chunk size we cannot hold in memory, or a count that does not cover the file, is not the contract.
            if (started.chunkSize > wholeFileLimit || started.chunkCount != chunkCount(payload.size, started.chunkSize)) return DetailOutcome.RetryLater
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

    private fun outcomeOf(reply: DetailReply): DetailOutcome = when (reply) {
        DetailReply.SignInFailed -> DetailOutcome.SignInFailed
        DetailReply.HubTooOld -> DetailOutcome.HubTooOld
        is DetailReply.Refused, DetailReply.TooLarge -> DetailOutcome.Refused
        DetailReply.RetryLater -> DetailOutcome.RetryLater
        // BadChecksum discards the upload and UnknownUpload/ChunksMissing/odd success shapes are not
        // this step's answer: the Run waits for the next attempt, which starts again.
        else -> DetailOutcome.RunFailed
    }

    /** One request, read by [readDetailReply], dropped when its time is up. A network error is [DetailReply.RetryLater]. */
    private suspend fun call(kind: DetailCall, stopAt: Long, request: () -> HttpReply): DetailReply {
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
        } ?: return DetailReply.RetryLater
        return readDetailReply(kind, reply)
    }

    private companion object {
        const val CALL_DEADLINE_MILLIS = 5 * 60_000L
        const val MAX_STARTS = 3

        /** How long a dropped request's thread gets to finish once its connection is closed. */
        const val ABORT_GRACE_MILLIS = 5_000L
        const val MAX_COMPLETE_ROUNDS = 3

        /** Runs the blocking requests, so a hub that never answers cannot hold the caller past its deadline. */
        val executor = Executors.newCachedThreadPool { runnable -> Thread(runnable, "hub-detail-call").apply { isDaemon = true } }
    }
}

/**
 * Lets a timed hub call close the connection its request opened on another thread. [hubRequest] registers
 * its connection with the [current] one; [abort] closes it, at once or as soon as it is registered.
 */
internal class RequestAbort {
    private var aborted = false
    private var action: (() -> Unit)? = null

    fun register(onAbort: () -> Unit) {
        val now = synchronized(this) { if (!aborted) action = onAbort; aborted }
        if (now) onAbort()
    }

    fun abort() {
        val run = synchronized(this) { aborted = true; action.also { action = null } }
        run?.invoke()
    }

    companion object {
        val current = ThreadLocal<RequestAbort?>()
    }
}

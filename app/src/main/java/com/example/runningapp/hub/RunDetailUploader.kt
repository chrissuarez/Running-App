package com.example.runningapp.hub

/** The four Run detail requests. Each throws [java.io.IOException] when no answer came. */
interface DetailTransport : ChunkedTransport {
    /** `PUT /sync/v1/run-details/{runId}`, the file's bytes, header `X-Content-SHA256`. */
    fun putWhole(credentials: HubCredentials, runId: String, sha256: String, bytes: ByteArray): HttpReply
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
 * Sends one Run's detail file: one request when it fits [wholeFileLimit], else the chunked flow
 * ([ChunkedUploader], which also bounds every request by [callDeadlineMillis] and the caller's deadline).
 */
class RunDetailUploader(
    private val transport: DetailTransport,
    callDeadlineMillis: Long = 5 * 60_000L,
    private val wholeFileLimit: Int = DETAIL_CHUNK_BYTES,
) {
    private val chunked = ChunkedUploader(transport, callDeadlineMillis, wholeFileLimit)

    /** Why the last request ended in "try again later", for the hub-failing hint. */
    val lastRetryReason: String? get() = chunked.lastRetryReason

    /** [stopAt] is a [System.nanoTime] after which no request is begun and a running one is dropped. */
    suspend fun upload(hub: HubCredentials, runId: String, payload: DetailPayload, stopAt: Long): DetailOutcome {
        if (payload.size <= 0) return DetailOutcome.Refused
        if (payload.size <= wholeFileLimit) {
            val bytes = payload.read(0, payload.size.toInt())
            when (val reply = chunked.call(DetailCall.Put, stopAt) { transport.putWhole(hub, runId, payload.sha256, bytes) }) {
                is DetailReply.Stored -> return if (reply.size == payload.size) DetailOutcome.Stored else DetailOutcome.RunFailed
                DetailReply.TooLarge -> Unit // the chunked flow takes any size
                else -> return chunked.outcomeOf(reply)
            }
        }
        return chunked.upload(hub, startUploadBody(runId, payload.size, payload.sha256), payload, stopAt)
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

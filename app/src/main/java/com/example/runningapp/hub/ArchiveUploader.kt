package com.example.runningapp.hub

/**
 * Sends one monthly Archive to the hub (#565): always the chunked flow of docs/hub-sync-v1.md
 * (`/sync/v1/archives`, keyed by the `YYYY-MM` [month]), through the same [ChunkedUploader] as Run detail
 * files, so resuming, retrying and the call deadline behave the same. The hub keeps the Archive only once
 * it has checked the size and SHA-256; [DetailOutcome.Stored] means it did.
 */
class ArchiveUploader(
    transport: ChunkedTransport,
    callDeadlineMillis: Long = 5 * 60_000L,
    chunkLimit: Int = DETAIL_CHUNK_BYTES,
) {
    private val chunked = ChunkedUploader(transport, callDeadlineMillis, chunkLimit)

    /** Why the last request ended in "try again later", for the hub-failing hint. */
    val lastRetryReason: String? get() = chunked.lastRetryReason

    /** [stopAt] is a [System.nanoTime] after which no request is begun and a running one is dropped. */
    suspend fun upload(hub: HubCredentials, month: String, payload: DetailPayload, stopAt: Long): DetailOutcome {
        if (payload.size <= 0) return DetailOutcome.Refused
        return chunked.upload(hub, archiveStartBody(month, payload.size, payload.sha256), payload, stopAt)
    }
}

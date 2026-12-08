package com.example.runningapp.hub

import com.google.gson.Gson
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.io.Closeable

/** A file up to this size goes in one request; bigger ones in chunks of exactly this size (stronger docs/hub-sync-v1.md). */
const val DETAIL_CHUNK_BYTES = 20 * 1024 * 1024

/** A file (a Run's detail file, an Archive) as bytes on disk: read a piece at a time, never loaded whole unless it fits one request. */
interface DetailPayload : Closeable {
    val size: Long

    /** Lower-case hex SHA-256 of the whole file. */
    val sha256: String

    /** [length] bytes from [offset]; fewer only if the file is shorter. */
    fun read(offset: Long, length: Int): ByteArray
}

/** The four calls a Run detail upload is made of; each has its own success body. */
enum class DetailCall { Put, Start, Chunk, Complete }

/** What the hub's answer to one of the [DetailCall]s means. */
sealed interface DetailReply {
    /** The file is stored: the hub's own count of its bytes. */
    data class Stored(val size: Long) : DetailReply

    /** An upload exists: its id, the chunk size, how many chunks it has, and which of them the hub already holds. */
    data class Started(val uploadId: String, val chunkSize: Int, val chunkCount: Int, val received: Set<Int>) : DetailReply

    /** A chunk is stored. */
    data object Accepted : DetailReply

    /** The upload cannot be completed yet: these chunks are missing. */
    data class ChunksMissing(val missing: List<Int>) : DetailReply

    /** The hub hashed something else (422): nothing stored, the upload (if any) is gone. */
    data object BadChecksum : DetailReply

    /** The hub has no such upload (404 unknown_upload): cleaned up, or stored already. Start again. */
    data object UnknownUpload : DetailReply

    /** 413: too big for this request, or over the hub's cap. */
    data object TooLarge : DetailReply

    /** Access refused the credentials: a 3xx, 401, 403 or an HTML page. */
    data object SignInFailed : DetailReply

    /** The hub has no Run detail route: it needs the update. */
    data object HubTooOld : DetailReply

    /** The hub refused this file (400). */
    data class Refused(val message: String) : DetailReply

    /** A fault that may pass (5xx, 408, 429, an unreadable answer): try again later. */
    data object RetryLater : DetailReply
}

/**
 * Sorts the hub's answer by docs/hub-sync-v1.md. Every status with its own meaning is decided before the
 * HTML-page check, which means [DetailReply.SignInFailed] only for a status nothing else claims: a proxy's
 * 502, 413 or 404 page is an outage, a size or an old hub, not a sign-in refusal.
 */
internal fun readDetailReply(call: DetailCall, reply: HttpReply): DetailReply {
    val status = reply.status
    if (status == 408 || status == 429 || status >= 500) return DetailReply.RetryLater
    if (status == 413) return DetailReply.TooLarge
    val json = objectOf(reply.body)
    val error = json?.get("error")?.takeIf { it.isJsonPrimitive }?.asString.orEmpty()
    if (status == 409) {
        val missing = if (error == "chunks_missing") ints(json?.get("missing")) else null
        return if (missing != null) DetailReply.ChunksMissing(missing) else DetailReply.RetryLater
    }
    if (status == 422) return DetailReply.BadChecksum
    if (status == 404) return if (error == "unknown_upload") DetailReply.UnknownUpload else DetailReply.HubTooOld
    if (status == 405) return DetailReply.HubTooOld
    val html = reply.contentType?.contains("html", ignoreCase = true) == true || reply.body.trimStart().startsWith("<")
    if (status in 300..399 || status == 401 || status == 403 || html) return DetailReply.SignInFailed
    if (status in 200..299) return json?.let { success(call, it) } ?: DetailReply.RetryLater
    if (status in 400..499) {
        val message = json?.get("message")?.takeIf { it.isJsonPrimitive }?.asString?.takeIf { it.isNotBlank() } ?: "HTTP $status"
        return DetailReply.Refused(message)
    }
    return DetailReply.RetryLater
}

private fun success(call: DetailCall, json: JsonObject): DetailReply = try {
    when (call) {
        DetailCall.Put, DetailCall.Complete -> DetailReply.Stored(json.get("size").asLong)
        DetailCall.Chunk -> DetailReply.Accepted
        DetailCall.Start -> {
            val chunkSize = json.get("chunk_size").asInt
            val chunkCount = json.get("chunk_count").asInt
            if (chunkSize <= 0 || chunkCount <= 0) {
                DetailReply.RetryLater
            } else {
                DetailReply.Started(json.get("upload_id").asString, chunkSize, chunkCount, ints(json.get("received"))?.toSet() ?: emptySet())
            }
        }
    }
} catch (e: RuntimeException) {
    DetailReply.RetryLater // a missing or mistyped field: the answer cannot be trusted
}

private fun objectOf(body: String): JsonObject? = try {
    JsonParser.parseString(body).takeIf { it.isJsonObject }?.asJsonObject
} catch (e: Exception) {
    null
}

private fun ints(element: JsonElement?): List<Int>? = try {
    element?.takeIf { it.isJsonArray }?.asJsonArray?.map { it.asInt }
} catch (e: RuntimeException) {
    null
}

/** How many chunks of [chunkSize] a file of [size] bytes takes. */
fun chunkCount(size: Long, chunkSize: Int): Int = ((size + chunkSize - 1) / chunkSize).toInt()

/** Offset and length of every chunk: all [chunkSize] long but the last, which is what is left. */
fun chunkPlan(size: Long, chunkSize: Int): List<Pair<Long, Int>> =
    (0 until chunkCount(size, chunkSize)).map { i ->
        val offset = i.toLong() * chunkSize
        offset to minOf(chunkSize.toLong(), size - offset).toInt()
    }

private val bodyGson = Gson()

/** The body that starts (or resumes) a chunked Run detail upload. */
internal fun startUploadBody(runId: String, size: Long, sha256: String): String =
    bodyGson.toJson(linkedMapOf("run_id" to runId, "size" to size, "sha256" to sha256))

/** The body that starts (or resumes) a chunked Archive upload: the month is `YYYY-MM`. */
internal fun archiveStartBody(month: String, size: Long, sha256: String): String =
    bodyGson.toJson(linkedMapOf("month" to month, "size" to size, "sha256" to sha256))

package com.example.runningapp.hub

import android.content.Context
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/**
 * The [SyncLedger] in SharedPreferences: one key per acknowledged or set-aside Run. Not a secret (it
 * holds Run ids, times and a hash of the credentials). Kept apart from the Run database on purpose, so
 * syncing never changes the database's shape. The Run detail files (#566) and the Archives (#565) have their own keys, so a Run
 * can be backed up as a summary and still be waiting for its detail file.
 */
class PrefsSyncLedger(context: Context) : SyncLedger {
    private val prefs = context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    override fun acked(): Map<String, Long> = withPrefix(ACK)
    override fun setAside(): Map<String, Long> = withPrefix(ASIDE)

    override fun acknowledge(acks: Map<String, Long>) {
        val edit = prefs.edit()
        acks.forEach { (id, at) -> edit.putLong(ACK + id, at) }
        edit.commit()
    }

    override fun putAside(id: String, lastChanged: Long) {
        prefs.edit().putLong(ASIDE + id, lastChanged).commit()
    }

    override fun detailAcked(): Map<String, Long> = withPrefix(DETAIL_ACK)
    override fun detailSetAside(): Map<String, Long> = withPrefix(DETAIL_ASIDE)

    override fun acknowledgeDetail(id: String, lastChanged: Long) {
        prefs.edit().putLong(DETAIL_ACK + id, lastChanged).commit()
    }

    override fun putDetailAside(id: String, lastChanged: Long) {
        prefs.edit().putLong(DETAIL_ASIDE + id, lastChanged).commit()
    }

    override fun archiveAcked(): Map<String, Long> = withPrefix(ARCHIVE_ACK)
    override fun archiveSetAside(): Map<String, Long> = withPrefix(ARCHIVE_ASIDE)

    override fun acknowledgeArchive(name: String, size: Long) {
        prefs.edit().putLong(ARCHIVE_ACK + name, size).commit()
    }

    override fun putArchiveAside(name: String, size: Long) {
        prefs.edit().putLong(ARCHIVE_ASIDE + name, size).commit()
    }

    override fun archiveShortOfStorage(): String? = prefs.getString(ARCHIVE_NO_STORAGE, null)

    override fun saveArchiveShortOfStorage(name: String?) {
        prefs.edit().putString(ARCHIVE_NO_STORAGE, name).commit()
    }

    override fun retryStreak(): RetryStreak? {
        val attempts = prefs.getInt(RETRY_ATTEMPTS, 0)
        val reason = prefs.getString(RETRY_REASON, null)
        if (attempts <= 0 || reason == null) return null
        return RetryStreak(attempts, prefs.getLong(RETRY_FIRST, 0L), prefs.getLong(RETRY_LAST, 0L), reason)
    }

    override fun saveRetryStreak(streak: RetryStreak?) {
        val edit = prefs.edit()
        if (streak == null) {
            RETRY_KEYS.forEach(edit::remove)
        } else {
            edit.putInt(RETRY_ATTEMPTS, streak.attempts).putLong(RETRY_FIRST, streak.firstAt).putLong(RETRY_LAST, streak.lastAt).putString(RETRY_REASON, streak.reason)
        }
        edit.commit()
    }

    override fun forgetAll(owner: String) {
        val edit = prefs.edit()
        prefs.all.keys.filter { key -> FORGOTTEN.any(key::startsWith) }.forEach(edit::remove)
        RETRY_KEYS.forEach(edit::remove)
        edit.putString(OWNER, owner).commit()
    }

    override fun owner(): String? = prefs.getString(OWNER, null)

    override fun problem(): Pair<String, String>? {
        val problem = prefs.getString(PROBLEM, null) ?: return null
        return problem to prefs.getString(PROBLEM_WITH, null).orEmpty()
    }

    override fun saveProblem(problem: String?, with: String) {
        prefs.edit().putString(PROBLEM, problem).putString(PROBLEM_WITH, with).commit()
    }

    private fun withPrefix(prefix: String): Map<String, Long> =
        prefs.all.mapNotNull { (key, value) -> if (key.startsWith(prefix) && value is Long) key.removePrefix(prefix) to value else null }.toMap()

    private companion object {
        const val FILE = "hub_sync"
        const val ACK = "ack:"
        const val ASIDE = "aside:"
        const val DETAIL_ACK = "detail-ack:"
        const val DETAIL_ASIDE = "detail-aside:"
        const val ARCHIVE_ACK = "archive-ack:"
        const val ARCHIVE_ASIDE = "archive-aside:"
        const val ARCHIVE_NO_STORAGE = "archive_no_storage"
        val FORGOTTEN = listOf(ACK, ASIDE, DETAIL_ACK, DETAIL_ASIDE, ARCHIVE_ACK, ARCHIVE_ASIDE)
        const val RETRY_ATTEMPTS = "retry_attempts"
        const val RETRY_FIRST = "retry_first_at"
        const val RETRY_LAST = "retry_last_at"
        const val RETRY_REASON = "retry_reason"
        val RETRY_KEYS = listOf(RETRY_ATTEMPTS, RETRY_FIRST, RETRY_LAST, RETRY_REASON)
        const val OWNER = "owner"
        const val PROBLEM = "problem"
        const val PROBLEM_WITH = "problem_with"
    }
}

/**
 * One request to the hub over HttpURLConnection. Redirects are never followed, so the token goes only to
 * the hub address and an Access login redirect comes back as the 3xx it is. [body] is sent with its
 * length known up front, so nothing is buffered a second time. Throws [IOException] when no answer came.
 */
private fun hubRequest(
    credentials: HubCredentials,
    method: String,
    path: String,
    contentType: String?,
    headers: Map<String, String>,
    body: ByteArray?,
    connectTimeoutMillis: Int,
    readTimeoutMillis: Int,
): HttpReply {
    val connection = URL("${credentials.hubAddress}$path").openConnection() as HttpURLConnection
    RequestAbort.current.get()?.register { connection.disconnect() }
    try {
        connection.instanceFollowRedirects = false
        connection.useCaches = false
        connection.connectTimeout = connectTimeoutMillis
        connection.readTimeout = readTimeoutMillis
        connection.requestMethod = method
        connection.setRequestProperty("Accept", "application/json")
        connection.setRequestProperty("CF-Access-Client-Id", credentials.clientId)
        connection.setRequestProperty("CF-Access-Client-Secret", credentials.clientSecret)
        headers.forEach { (name, value) -> connection.setRequestProperty(name, value) }
        if (body != null) {
            connection.doOutput = true
            contentType?.let { connection.setRequestProperty("Content-Type", it) }
            connection.setFixedLengthStreamingMode(body.size)
            connection.outputStream.use { it.write(body) }
        }
        val status = connection.responseCode
        val stream = if (status >= 400) connection.errorStream else connection.inputStream
        val text = stream?.use { it.readBytes().decodeToString() }.orEmpty()
        return HttpReply(status, connection.contentType, text)
    } finally {
        connection.disconnect()
    }
}

/** `POST <hub>/sync/v1/push`, as the Gym app does it. */
class HttpPushTransport(
    private val connectTimeoutMillis: Int = 15_000,
    private val readTimeoutMillis: Int = 45_000,
) : PushTransport {
    override fun push(credentials: HubCredentials, body: String): HttpReply =
        hubRequest(credentials, "POST", PUSH_PATH, "application/json; charset=utf-8", emptyMap(), body.encodeToByteArray(), connectTimeoutMillis, readTimeoutMillis)

    companion object {
        const val PUSH_PATH = "/sync/v1/push"
    }
}

/**
 * The chunked upload routes under [uploadsBase]: `POST <base>` starts, `PUT <base>/{id}/chunks/{n}`, `POST <base>/{id}/complete`.
 * The Run detail files and the Archives differ only in that base (docs/hub-sync-v1.md).
 */
open class HttpChunkedTransport(
    private val uploadsBase: String,
    private val connectTimeoutMillis: Int = 15_000,
    private val readTimeoutMillis: Int = 90_000,
) : ChunkedTransport {
    override fun startUpload(credentials: HubCredentials, body: String): HttpReply =
        hubRequest(credentials, "POST", uploadsBase, "application/json; charset=utf-8", emptyMap(), body.encodeToByteArray(), connectTimeoutMillis, readTimeoutMillis)

    override fun putChunk(credentials: HubCredentials, uploadId: String, index: Int, bytes: ByteArray): HttpReply =
        hubRequest(credentials, "PUT", "$uploadsBase/${encode(uploadId)}/chunks/$index", "application/octet-stream", emptyMap(), bytes, connectTimeoutMillis, readTimeoutMillis)

    override fun complete(credentials: HubCredentials, uploadId: String): HttpReply =
        hubRequest(credentials, "POST", "$uploadsBase/${encode(uploadId)}/complete", "application/json", emptyMap(), ByteArray(0), connectTimeoutMillis, readTimeoutMillis)

    /** An id the hub chose goes into the path as one segment, whatever characters it holds. */
    private fun encode(segment: String) = java.net.URLEncoder.encode(segment, "UTF-8").replace("+", "%20")
}

/** The Archive routes of the hub (docs/hub-sync-v1.md): `/sync/v1/archives...`. */
class HttpArchiveTransport(connectTimeoutMillis: Int = 15_000, readTimeoutMillis: Int = 90_000) :
    HttpChunkedTransport("/sync/v1/archives", connectTimeoutMillis, readTimeoutMillis)

/** The Run detail routes of the hub (docs/hub-sync-v1.md): `/sync/v1/run-details...`. */
class HttpDetailTransport(
    private val connectTimeoutMillis: Int = 15_000,
    private val readTimeoutMillis: Int = 90_000,
) : HttpChunkedTransport("$BASE/uploads", connectTimeoutMillis, readTimeoutMillis), DetailTransport {
    override fun putWhole(credentials: HubCredentials, runId: String, sha256: String, bytes: ByteArray): HttpReply =
        hubRequest(credentials, "PUT", "$BASE/${java.net.URLEncoder.encode(runId, "UTF-8").replace("+", "%20")}", "application/octet-stream", mapOf("X-Content-SHA256" to sha256), bytes, connectTimeoutMillis, readTimeoutMillis)

    private companion object {
        const val BASE = "/sync/v1/run-details"
    }
}

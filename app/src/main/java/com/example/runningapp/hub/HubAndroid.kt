package com.example.runningapp.hub

import android.content.Context
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/**
 * The [SyncLedger] in SharedPreferences: one key per acknowledged or set-aside Run. Not a secret (it
 * holds Run ids, times and a hash of the credentials). Kept apart from the Run database on purpose, so
 * syncing never changes the database's shape. The Run detail files (#566) have their own keys, so a Run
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

    override fun forgetAll(owner: String) {
        val edit = prefs.edit()
        prefs.all.keys.filter { key -> FORGOTTEN.any(key::startsWith) }.forEach(edit::remove)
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
        val FORGOTTEN = listOf(ACK, ASIDE, DETAIL_ACK, DETAIL_ASIDE)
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

/** The Run detail routes of the hub (docs/hub-sync-v1.md): `/sync/v1/run-details...`. */
class HttpDetailTransport(
    private val connectTimeoutMillis: Int = 15_000,
    private val readTimeoutMillis: Int = 90_000,
) : DetailTransport {
    override fun putWhole(credentials: HubCredentials, runId: String, sha256: String, bytes: ByteArray): HttpReply =
        hubRequest(credentials, "PUT", "$BASE/${encode(runId)}", "application/octet-stream", mapOf("X-Content-SHA256" to sha256), bytes, connectTimeoutMillis, readTimeoutMillis)

    override fun startUpload(credentials: HubCredentials, body: String): HttpReply =
        hubRequest(credentials, "POST", "$BASE/uploads", "application/json; charset=utf-8", emptyMap(), body.encodeToByteArray(), connectTimeoutMillis, readTimeoutMillis)

    override fun putChunk(credentials: HubCredentials, uploadId: String, index: Int, bytes: ByteArray): HttpReply =
        hubRequest(credentials, "PUT", "$BASE/uploads/${encode(uploadId)}/chunks/$index", "application/octet-stream", emptyMap(), bytes, connectTimeoutMillis, readTimeoutMillis)

    override fun complete(credentials: HubCredentials, uploadId: String): HttpReply =
        hubRequest(credentials, "POST", "$BASE/uploads/${encode(uploadId)}/complete", "application/json", emptyMap(), ByteArray(0), connectTimeoutMillis, readTimeoutMillis)

    /** An id the hub chose goes into the path as one segment, whatever characters it holds. */
    private fun encode(segment: String) = java.net.URLEncoder.encode(segment, "UTF-8").replace("+", "%20")

    private companion object {
        const val BASE = "/sync/v1/run-details"
    }
}

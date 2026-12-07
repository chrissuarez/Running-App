package com.example.runningapp.hub

import android.content.Context
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/**
 * The [SyncLedger] in SharedPreferences: one key per acknowledged or set-aside Run. Not a secret (it
 * holds Run ids, times and a hash of the credentials). Kept apart from the Run database on purpose, so
 * syncing never changes the database's shape.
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

    override fun forgetAll(owner: String) {
        val edit = prefs.edit()
        prefs.all.keys.filter { it.startsWith(ACK) || it.startsWith(ASIDE) }.forEach(edit::remove)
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
        const val OWNER = "owner"
        const val PROBLEM = "problem"
        const val PROBLEM_WITH = "problem_with"
    }
}

/**
 * `POST <hub>/sync/v1/push` over HttpURLConnection, as the Gym app does it. Redirects are never followed,
 * so the token goes only to the hub address and an Access login redirect comes back as the 3xx it is.
 */
class HttpPushTransport(
    private val connectTimeoutMillis: Int = 15_000,
    private val readTimeoutMillis: Int = 45_000,
) : PushTransport {
    override fun push(credentials: HubCredentials, body: String): HttpReply {
        val connection = URL("${credentials.hubAddress}$PUSH_PATH").openConnection() as HttpURLConnection
        try {
            connection.instanceFollowRedirects = false
            connection.useCaches = false
            connection.connectTimeout = connectTimeoutMillis
            connection.readTimeout = readTimeoutMillis
            connection.requestMethod = "POST"
            connection.doOutput = true
            connection.setRequestProperty("Accept", "application/json")
            connection.setRequestProperty("Content-Type", "application/json; charset=utf-8")
            connection.setRequestProperty("CF-Access-Client-Id", credentials.clientId)
            connection.setRequestProperty("CF-Access-Client-Secret", credentials.clientSecret)
            val bytes = body.encodeToByteArray()
            connection.setFixedLengthStreamingMode(bytes.size)
            connection.outputStream.use { it.write(bytes) }
            val status = connection.responseCode
            val stream = if (status >= 400) connection.errorStream else connection.inputStream
            val text = stream?.use { it.readBytes().decodeToString() }.orEmpty()
            return HttpReply(status, connection.contentType, text)
        } catch (e: IOException) {
            throw e
        } finally {
            connection.disconnect()
        }
    }

    companion object {
        const val PUSH_PATH = "/sync/v1/push"
    }
}

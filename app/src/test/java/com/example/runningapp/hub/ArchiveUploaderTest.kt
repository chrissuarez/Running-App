package com.example.runningapp.hub

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

/** The Archive goes up by the same chunked flow as a Run detail file, keyed by the month (docs/hub-sync-v1.md). */
class ArchiveUploaderTest {
    private val creds = HubCredentials("https://hub.example.com", "id", "secret")
    private val hub = FakeDetailHub(keyField = "month")
    private fun uploader(callDeadline: Long = 5_000) = ArchiveUploader(hub, callDeadlineMillis = callDeadline, chunkLimit = 4)
    private fun upload(payload: DetailPayload, u: ArchiveUploader = uploader(), stopAt: Long = System.nanoTime() + 60_000_000_000L) =
        runBlocking { u.upload(creds, "2026-11", payload, stopAt) }

    @Test
    fun `the start body names the month, the size and the checksum`() {
        val data = ByteArray(10) { it.toByte() }
        val payload = BytesPayload(data)
        assertEquals("""{"month":"2026-11","size":10,"sha256":"${payload.sha256}"}""", archiveStartBody("2026-11", 10, payload.sha256))
    }

    @Test
    fun `an Archive goes in chunks, the last the rest, then complete, even when it is small`() {
        val data = ByteArray(10) { it.toByte() }
        assertEquals(DetailOutcome.Stored, upload(BytesPayload(data)))
        assertEquals(listOf("start", "chunk0", "chunk1", "chunk2", "complete"), hub.calls)
        assertArrayEquals(data, hub.stored["2026-11"])
        hub.calls.clear()
        assertEquals(DetailOutcome.Stored, upload(BytesPayload(byteArrayOf(5))))
        assertEquals(listOf("start", "chunk0", "complete"), hub.calls)
    }

    @Test
    fun `a resumed Archive upload sends only the chunks the hub lacks`() {
        val data = ByteArray(10) { it.toByte() }
        hub.script = { _, name -> if (name == "chunk2") HttpReply(503, null, "") else null }
        assertEquals(DetailOutcome.RetryLater, upload(BytesPayload(data)))
        hub.calls.clear(); hub.script = { _, _ -> null }
        assertEquals(DetailOutcome.Stored, upload(BytesPayload(data)))
        assertEquals(listOf("start", "chunk2", "complete"), hub.calls)
        assertArrayEquals(data, hub.stored["2026-11"])
    }

    @Test
    fun `an upload the hub forgot is started again and a bad checksum waits for the next attempt`() {
        val data = ByteArray(10) { it.toByte() }
        var gone = false
        hub.script = { _, name -> if (name == "chunk1" && !gone) { gone = true; HttpReply(404, "application/json", """{"error":"unknown_upload"}""") } else null }
        assertEquals(DetailOutcome.Stored, upload(BytesPayload(data)))
        assertEquals(2, hub.calls.count { it == "start" })
        hub.script = { _, name -> if (name == "complete") HttpReply(422, "application/json", """{"error":"bad_checksum"}""") else null }
        assertEquals(DetailOutcome.RunFailed, upload(BytesPayload(data)))
    }

    @Test
    fun `every status with its own meaning is decided before the sign-in fallback`() {
        for ((reply, expected) in listOf(
            HttpReply(408, "text/html", "<html/>") to DetailOutcome.RetryLater,
            HttpReply(429, "text/html", "<html/>") to DetailOutcome.RetryLater,
            HttpReply(502, "text/html", "<html/>") to DetailOutcome.RetryLater,
            HttpReply(413, "text/html", "<html>Too large</html>") to DetailOutcome.Refused,
            HttpReply(401, null, "") to DetailOutcome.SignInFailed,
            HttpReply(404, "text/html", "<html>nope</html>") to DetailOutcome.HubTooOld,
            HttpReply(400, "application/json", """{"error":"bad_month"}""") to DetailOutcome.Refused,
        )) {
            hub.script = { _, _ -> reply }
            assertEquals("${reply.status} ${reply.contentType}", expected, upload(BytesPayload(ByteArray(10))))
        }
    }

    @Test
    fun `a network error retries later`() {
        hub.script = { _, _ -> throw IOException("no route") }
        assertEquals(DetailOutcome.RetryLater, upload(BytesPayload(byteArrayOf(1))))
    }

    @Test
    fun `an empty Archive is refused without calling`() {
        assertEquals(DetailOutcome.Refused, upload(BytesPayload(ByteArray(0))))
        assertTrue(hub.calls.isEmpty())
    }

    @Test
    fun `a hub that answers late is dropped at the call's deadline, and no time left means no call`() {
        hub.script = { _, _ -> Thread.sleep(2_000); null }
        val started = System.nanoTime()
        assertEquals(DetailOutcome.RetryLater, upload(BytesPayload(byteArrayOf(1)), uploader(callDeadline = 150)))
        assertTrue(System.nanoTime() - started < 1_000_000_000L)
        hub.calls.clear(); hub.script = { _, _ -> null }
        assertEquals(DetailOutcome.RetryLater, upload(BytesPayload(byteArrayOf(1)), stopAt = System.nanoTime() - 1))
        assertTrue(hub.calls.isEmpty())
    }

    @Test
    fun `a stored size the hub disagrees on is not counted as stored`() {
        hub.script = { _, name -> if (name == "complete") HttpReply(200, "application/json", """{"stored_as":"archive-11.zip","size":99}""") else null }
        assertEquals(DetailOutcome.RunFailed, upload(BytesPayload(byteArrayOf(1))))
        assertFalse(hub.stored.containsKey("2026-11") && hub.stored["2026-11"]!!.size == 99)
    }
}

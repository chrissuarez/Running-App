package com.example.runningapp.hub

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.security.MessageDigest

class BytesPayload(private val bytes: ByteArray, override val sha256: String = sha(bytes)) : DetailPayload {
    override val size get() = bytes.size.toLong()
    var closed = false
    override fun read(offset: Long, length: Int) = bytes.copyOfRange(offset.toInt(), minOf(bytes.size.toLong(), offset + length).toInt())
    override fun close() { closed = true }
    companion object {
        fun sha(b: ByteArray) = MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { "%02x".format(it) }
    }
}

/** A hub that follows docs/hub-sync-v1.md with a tiny chunk size, so a few bytes make several chunks. */
class FakeDetailHub(val chunkSize: Int = 4, private val keyField: String = "run_id") : DetailTransport {
    val stored = mutableMapOf<String, ByteArray>()
    private val uploads = mutableMapOf<String, Upload>()
    val calls = mutableListOf<String>()
    /** Replaces the answer to the n-th call (0-based) when it returns non-null. */
    var script: (Int, String) -> HttpReply? = { _, _ -> null }

    class Upload(val runId: String, val size: Long, val sha: String, val chunks: MutableMap<Int, ByteArray> = mutableMapOf())

    private fun json(status: Int, body: String) = HttpReply(status, "application/json", body)
    private fun step(name: String): HttpReply? { calls += name; return script(calls.size - 1, name) }

    override fun putWhole(credentials: HubCredentials, runId: String, sha256: String, bytes: ByteArray): HttpReply {
        step("put")?.let { return it }
        if (bytes.size > chunkSize) return json(413, """{"error":"use_chunked_flow"}""")
        if (BytesPayload.sha(bytes) != sha256) return json(422, """{"error":"bad_checksum"}""")
        stored[runId.lowercase()] = bytes
        return json(200, """{"stored_as":"${runId.lowercase()}","size":${bytes.size}}""")
    }

    override fun startUpload(credentials: HubCredentials, body: String): HttpReply {
        step("start")?.let { return it }
        val o = com.google.gson.JsonParser.parseString(body).asJsonObject
        val runId = o.get(keyField).asString.lowercase(); val size = o.get("size").asLong; val sha = o.get("sha256").asString
        val up = uploads.values.firstOrNull { it.runId == runId && it.size == size && it.sha == sha } ?: Upload(runId, size, sha)
        val id = "up-$runId"
        uploads[id] = up
        return json(200, """{"upload_id":"$id","size":$size,"chunk_size":$chunkSize,"chunk_count":${chunkCount(size, chunkSize)},"received":[${up.chunks.keys.sorted().joinToString(",")}]}""")
    }

    override fun putChunk(credentials: HubCredentials, uploadId: String, index: Int, bytes: ByteArray): HttpReply {
        step("chunk$index")?.let { return it }
        val up = uploads[uploadId] ?: return json(404, """{"error":"unknown_upload"}""")
        up.chunks[index] = bytes
        return json(200, """{"index":$index}""")
    }

    override fun complete(credentials: HubCredentials, uploadId: String): HttpReply {
        step("complete")?.let { return it }
        val up = uploads[uploadId] ?: return json(404, """{"error":"unknown_upload"}""")
        val missing = (0 until chunkCount(up.size, chunkSize)).filter { it !in up.chunks }
        if (missing.isNotEmpty()) return json(409, """{"error":"chunks_missing","missing":[${missing.joinToString(",")}]}""")
        val all = (0 until chunkCount(up.size, chunkSize)).flatMap { up.chunks.getValue(it).toList() }.toByteArray()
        if (BytesPayload.sha(all) != up.sha) { uploads.remove(uploadId); return json(422, """{"error":"bad_checksum"}""") }
        stored[up.runId] = all
        uploads.remove(uploadId)
        return json(200, """{"stored_as":"${up.runId}","size":${all.size}}""")
    }
}

class RunDetailUploaderTest {
    private val hubCreds = HubCredentials("https://hub.example.com", "id", "secret")
    private val runId = "00000000-0000-4000-8000-000000000001"
    private val hub = FakeDetailHub()
    private fun uploader(callDeadline: Long = 5_000, chunkBytes: Int = 4) = RunDetailUploader(hub, callDeadlineMillis = callDeadline, wholeFileLimit = chunkBytes)
    private fun upload(payload: DetailPayload, u: RunDetailUploader = uploader()) =
        runBlocking { u.upload(hubCreds, runId, payload, System.nanoTime() + 60_000_000_000L) }

    @Test
    fun `a small file goes in one request`() {
        val data = byteArrayOf(1, 2, 3)
        assertEquals(DetailOutcome.Stored, upload(BytesPayload(data)))
        assertEquals(listOf("put"), hub.calls)
        assertArrayEquals(data, hub.stored[runId])
    }

    @Test
    fun `a file over the limit goes in chunks, the last the rest, then complete`() {
        val data = ByteArray(10) { it.toByte() }
        assertEquals(DetailOutcome.Stored, upload(BytesPayload(data)))
        assertEquals(listOf("start", "chunk0", "chunk1", "chunk2", "complete"), hub.calls)
        assertArrayEquals(data, hub.stored[runId])
    }

    @Test
    fun `a resumed upload sends only the chunks the hub lacks`() {
        val data = ByteArray(10) { it.toByte() }
        hub.script = { n, name -> if (name == "chunk2") HttpReply(503, null, "") else null }
        assertEquals(DetailOutcome.RetryLater, upload(BytesPayload(data)))
        hub.calls.clear(); hub.script = { _, _ -> null }
        assertEquals(DetailOutcome.Stored, upload(BytesPayload(data)))
        assertEquals(listOf("start", "chunk2", "complete"), hub.calls)
        assertArrayEquals(data, hub.stored[runId])
    }

    @Test
    fun `sending the whole file again changes nothing on the hub`() {
        val data = ByteArray(10) { it.toByte() }
        assertEquals(DetailOutcome.Stored, upload(BytesPayload(data)))
        assertEquals(DetailOutcome.Stored, upload(BytesPayload(data)))
        assertArrayEquals(data, hub.stored[runId])
        val small = byteArrayOf(9, 9)
        assertEquals(DetailOutcome.Stored, upload(BytesPayload(small)))
        assertEquals(DetailOutcome.Stored, upload(BytesPayload(small)))
        assertArrayEquals(small, hub.stored[runId])
    }

    @Test
    fun `a lost chunk answer is retried by sending that chunk again`() {
        val data = ByteArray(10) { it.toByte() }
        var failedOnce = false
        hub.script = { _, name -> if (name == "chunk1" && !failedOnce) { failedOnce = true; throw IOException("dropped") } else null }
        assertEquals(DetailOutcome.RetryLater, upload(BytesPayload(data)))
        assertEquals(DetailOutcome.Stored, upload(BytesPayload(data)))
        assertArrayEquals(data, hub.stored[runId])
    }

    @Test
    fun `complete naming missing chunks sends them and completes`() {
        val data = ByteArray(10) { it.toByte() }
        var done = false
        // The hub forgets chunk 1 once, as if it had been replaced under us.
        hub.script = { _, name -> if (name == "complete" && !done) { done = true; HttpReply(409, "application/json", """{"error":"chunks_missing","missing":[1]}""") } else null }
        assertEquals(DetailOutcome.Stored, upload(BytesPayload(data)))
        assertEquals(listOf("start", "chunk0", "chunk1", "chunk2", "complete", "chunk1", "complete"), hub.calls)
    }

    @Test
    fun `an upload the hub no longer knows is started again`() {
        val data = ByteArray(10) { it.toByte() }
        var gone = false
        hub.script = { _, name -> if (name == "chunk1" && !gone) { gone = true; HttpReply(404, "application/json", """{"error":"unknown_upload"}""") } else null }
        assertEquals(DetailOutcome.Stored, upload(BytesPayload(data)))
        assertEquals(2, hub.calls.count { it == "start" })
        assertArrayEquals(data, hub.stored[runId])
    }

    @Test
    fun `an upload that keeps vanishing gives up for this attempt`() {
        val data = ByteArray(10) { it.toByte() }
        hub.script = { _, name -> if (name == "chunk0") HttpReply(404, "application/json", """{"error":"unknown_upload"}""") else null }
        assertEquals(DetailOutcome.RunFailed, upload(BytesPayload(data)))
        assertTrue(hub.calls.count { it == "start" } <= 3)
    }

    @Test
    fun `a bad checksum leaves the Run for the next attempt without stopping others`() {
        hub.script = { _, name -> if (name == "put") HttpReply(422, "application/json", """{"error":"bad_checksum"}""") else null }
        assertEquals(DetailOutcome.RunFailed, upload(BytesPayload(byteArrayOf(1))))
        assertFalse(hub.stored.containsKey(runId))
    }

    @Test
    fun `a whole-file 413 falls back to the chunked flow`() {
        hub.script = { _, name -> if (name == "put") HttpReply(413, "text/html", "<html>Request Entity Too Large</html>") else null }
        assertEquals(DetailOutcome.Stored, upload(BytesPayload(byteArrayOf(1, 2))))
        assertEquals(listOf("put", "start", "chunk0", "complete"), hub.calls)
    }

    @Test
    fun `413 at the start of a chunked upload sets the Run aside`() {
        hub.script = { _, name -> if (name == "start") HttpReply(413, "application/json", """{"error":"too_large"}""") else null }
        assertEquals(DetailOutcome.Refused, upload(BytesPayload(ByteArray(10))))
    }

    @Test
    fun `transient statuses retry later and sign-in and old hub stop`() {
        for ((reply, expected) in listOf(
            HttpReply(408, null, "") to DetailOutcome.RetryLater,
            HttpReply(429, "text/html", "<html/>") to DetailOutcome.RetryLater,
            HttpReply(502, "text/html", "<html/>") to DetailOutcome.RetryLater,
            HttpReply(401, null, "") to DetailOutcome.SignInFailed,
            HttpReply(200, "text/html", "<html>login</html>") to DetailOutcome.SignInFailed,
            HttpReply(404, "text/html", "<html>nope</html>") to DetailOutcome.HubTooOld,
            HttpReply(400, "application/json", """{"error":"bad_size"}""") to DetailOutcome.Refused,
        )) {
            hub.script = { _, _ -> reply }
            assertEquals("${reply.status} ${reply.contentType}", expected, upload(BytesPayload(byteArrayOf(1))))
            hub.script = { _, _ -> reply }
            assertEquals("${reply.status} chunked", expected, upload(BytesPayload(ByteArray(10))))
        }
    }

    @Test
    fun `a network error retries later`() {
        hub.script = { _, _ -> throw IOException("no route") }
        assertEquals(DetailOutcome.RetryLater, upload(BytesPayload(byteArrayOf(1))))
    }

    @Test
    fun `a hub that answers late is dropped at the caller's deadline`() {
        hub.script = { _, _ -> Thread.sleep(2_000); null }
        val started = System.nanoTime()
        assertEquals(DetailOutcome.RetryLater, upload(BytesPayload(byteArrayOf(1)), uploader(callDeadline = 150)))
        assertTrue("returned in ${(System.nanoTime() - started) / 1_000_000} ms", System.nanoTime() - started < 1_000_000_000L)
    }

    @Test
    fun `no time left before a call means retry later without calling`() {
        val outcome = runBlocking { uploader().upload(hubCreds, runId, BytesPayload(byteArrayOf(1)), System.nanoTime() - 1) }
        assertEquals(DetailOutcome.RetryLater, outcome)
        assertTrue(hub.calls.isEmpty())
    }

    @Test
    fun `a hub chunk size over the limit is not trusted`() {
        hub.script = { _, name -> if (name == "start") HttpReply(200, "application/json", """{"upload_id":"u","chunk_size":999999,"chunk_count":1,"received":[]}""") else null }
        assertEquals(DetailOutcome.RetryLater, upload(BytesPayload(ByteArray(10))))
    }

    @Test
    fun `a stored size the hub disagrees on is not counted as stored`() {
        hub.script = { _, name -> if (name == "put") HttpReply(200, "application/json", """{"stored_as":"x","size":99}""") else null }
        assertEquals(DetailOutcome.RunFailed, upload(BytesPayload(byteArrayOf(1))))
    }
}

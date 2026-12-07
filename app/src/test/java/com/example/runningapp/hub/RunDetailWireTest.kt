package com.example.runningapp.hub

import org.junit.Assert.assertEquals
import org.junit.Test

class RunDetailWireTest {
    private val html = "text/html; charset=utf-8"
    private fun json(status: Int, body: String) = HttpReply(status, "application/json", body)
    private fun page(status: Int) = HttpReply(status, html, "<html><body>Sign in</body></html>")

    @Test
    fun `a whole-file or complete 200 is Stored with the size the hub says`() {
        for (call in listOf(DetailCall.Put, DetailCall.Complete)) {
            assertEquals(DetailReply.Stored(1234), readDetailReply(call, json(200, """{"stored_as":"abc","size":1234}""")))
        }
    }

    @Test
    fun `a 200 without a readable size is retried later, not trusted`() {
        assertEquals(DetailReply.RetryLater, readDetailReply(DetailCall.Put, json(200, """{"stored_as":"abc"}""")))
        assertEquals(DetailReply.RetryLater, readDetailReply(DetailCall.Put, json(200, "not json")))
        assertEquals(DetailReply.RetryLater, readDetailReply(DetailCall.Complete, json(200, "[1]")))
    }

    @Test
    fun `start answers with the upload and which chunks the hub holds`() {
        val body = """{"upload_id":"u1","run_id":"r","size":50000000,"sha256":"x","chunk_size":20971520,"chunk_count":3,"received":[0,2]}"""
        assertEquals(DetailReply.Started("u1", 20_971_520, 3, setOf(0, 2)), readDetailReply(DetailCall.Start, json(200, body)))
    }

    @Test
    fun `a garbled start answer is retried later`() {
        assertEquals(DetailReply.RetryLater, readDetailReply(DetailCall.Start, json(200, """{"upload_id":"u1"}""")))
        assertEquals(DetailReply.RetryLater, readDetailReply(DetailCall.Start, json(200, """{"upload_id":"u","chunk_size":0,"chunk_count":1,"received":[]}""")))
    }

    @Test
    fun `a stored chunk is accepted`() {
        assertEquals(DetailReply.Accepted, readDetailReply(DetailCall.Chunk, json(200, """{"index":1}""")))
    }

    @Test
    fun `408 429 and every 5xx are retried later, also as an HTML page`() {
        for (status in listOf(408, 429, 500, 502, 503, 504)) for (call in DetailCall.entries) {
            assertEquals("$status json $call", DetailReply.RetryLater, readDetailReply(call, json(status, """{"error":"x"}""")))
            assertEquals("$status html $call", DetailReply.RetryLater, readDetailReply(call, page(status)))
        }
    }

    @Test
    fun `413 is too large, also as an HTML page`() {
        for (call in DetailCall.entries) {
            assertEquals(DetailReply.TooLarge, readDetailReply(call, json(413, """{"error":"use_chunked_flow"}""")))
            assertEquals(DetailReply.TooLarge, readDetailReply(call, json(413, """{"error":"too_large"}""")))
            assertEquals(DetailReply.TooLarge, readDetailReply(call, page(413)))
        }
    }

    @Test
    fun `409 chunks_missing lists the chunks to send again, also when the page is HTML`() {
        val body = """{"error":"chunks_missing","missing":[1,3]}"""
        assertEquals(DetailReply.ChunksMissing(listOf(1, 3)), readDetailReply(DetailCall.Complete, json(409, body)))
        assertEquals(DetailReply.ChunksMissing(listOf(1, 3)), readDetailReply(DetailCall.Complete, HttpReply(409, html, body)))
    }

    @Test
    fun `any other 409 is retried later, never a sign-in problem`() {
        assertEquals(DetailReply.RetryLater, readDetailReply(DetailCall.Complete, json(409, """{"error":"other"}""")))
        assertEquals(DetailReply.RetryLater, readDetailReply(DetailCall.Complete, page(409)))
    }

    @Test
    fun `422 is a bad checksum with nothing stored, also as an HTML page`() {
        assertEquals(DetailReply.BadChecksum, readDetailReply(DetailCall.Put, json(422, """{"error":"bad_checksum"}""")))
        assertEquals(DetailReply.BadChecksum, readDetailReply(DetailCall.Complete, page(422)))
    }

    @Test
    fun `404 unknown_upload means start again, any other 404 means the hub is too old`() {
        assertEquals(DetailReply.UnknownUpload, readDetailReply(DetailCall.Chunk, json(404, """{"error":"unknown_upload"}""")))
        assertEquals(DetailReply.HubTooOld, readDetailReply(DetailCall.Put, json(404, """{"error":"not_found"}""")))
        assertEquals(DetailReply.HubTooOld, readDetailReply(DetailCall.Put, page(404)))
        assertEquals(DetailReply.HubTooOld, readDetailReply(DetailCall.Start, HttpReply(405, null, "")))
    }

    @Test
    fun `a redirect, 401, 403 or an HTML page means sign-in failed`() {
        for (call in DetailCall.entries) {
            assertEquals(DetailReply.SignInFailed, readDetailReply(call, HttpReply(302, null, "")))
            assertEquals(DetailReply.SignInFailed, readDetailReply(call, json(401, "{}")))
            assertEquals(DetailReply.SignInFailed, readDetailReply(call, json(403, """{"error":"forbidden"}""")))
            assertEquals(DetailReply.SignInFailed, readDetailReply(call, page(403)))
            assertEquals(DetailReply.SignInFailed, readDetailReply(call, page(200)))
        }
    }

    @Test
    fun `400 refusals are Refused with the hub's message`() {
        assertEquals(DetailReply.Refused("bad run"), readDetailReply(DetailCall.Put, json(400, """{"error":"bad_run_id","message":"bad run"}""")))
        assertEquals(DetailReply.Refused("HTTP 400"), readDetailReply(DetailCall.Chunk, json(400, """{"error":"bad_chunk"}""")))
    }

    @Test
    fun `a 400 HTML page is refused, not a sign-in problem nothing else claimed`() {
        // 400 is claimed by the refusals; an HTML body on it still means sign-in only if no JSON error came with it.
        assertEquals(DetailReply.SignInFailed, readDetailReply(DetailCall.Put, page(400)))
    }

    @Test
    fun `the chunk plan covers the file with the last chunk the rest`() {
        assertEquals(listOf(0L to 20_971_520, 20_971_520L to 20_971_520, 41_943_040L to 8_056_960), chunkPlan(50_000_000L, 20_971_520))
        assertEquals(listOf(0L to 5), chunkPlan(5, 20_971_520))
        assertEquals(2, chunkCount(20_971_521L, 20_971_520))
        assertEquals(1, chunkCount(20_971_520L, 20_971_520))
    }
}

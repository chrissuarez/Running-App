package com.example.runningapp.hub

import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertTrue
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

class HttpDetailTransportTest {
    private class Seen(val method: String, val path: String, val headers: Map<String, String>, val body: ByteArray)

    private val seen = java.util.Collections.synchronizedList(mutableListOf<Seen>())
    private val server = ServerSocket(0, 5, InetAddress.getByName("127.0.0.1"))

    /** A one-thread HTTP/1.1 server, enough to see the request the transport really sends. */
    private val serving = thread(isDaemon = true) {
        while (!server.isClosed) {
            try {
                server.accept().use { socket ->
                    val input = socket.getInputStream().buffered()
                    val requestLine = readLine(input)
                    val headers = linkedMapOf<String, String>()
                    while (true) {
                        val line = readLine(input)
                        if (line.isEmpty()) break
                        headers[line.substringBefore(':').lowercase()] = line.substringAfter(':').trim()
                    }
                    val body = ByteArray(headers["content-length"]?.toInt() ?: 0).also { var n = 0; while (n < it.size) n += input.read(it, n, it.size - n) }
                    val (method, path) = requestLine.split(" ")
                    seen += Seen(method, path, headers, body)
                    val reply = """{"stored_as":"x","size":3}"""
                    socket.getOutputStream().write("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: ${reply.length}\r\nConnection: close\r\n\r\n$reply".toByteArray())
                }
            } catch (e: java.io.IOException) {
                // closed by stop()
            }
        }
    }

    private fun readLine(input: java.io.InputStream): String {
        val line = StringBuilder()
        while (true) {
            val c = input.read()
            if (c < 0 || c == '\n'.code) break
            if (c != '\r'.code) line.append(c.toChar())
        }
        return line.toString()
    }

    private val creds = HubCredentials("http://127.0.0.1:${server.localPort}", "id.access", "secret")
    private val transport = HttpDetailTransport()

    @After fun stop() = server.close()

    @Test
    fun `a whole file is a PUT of the raw bytes with its checksum and the access token`() {
        val reply = transport.putWhole(creds, "AAAAAAAA-0000-4000-8000-000000000001", "ab".repeat(32), byteArrayOf(1, 2, 3))
        assertEquals(200, reply.status)
        val request = seen.single()
        assertEquals("PUT", request.method)
        assertEquals("/sync/v1/run-details/AAAAAAAA-0000-4000-8000-000000000001", request.path)
        assertEquals("ab".repeat(32), request.headers["x-content-sha256"])
        assertEquals("id.access", request.headers["cf-access-client-id"])
        assertEquals("secret", request.headers["cf-access-client-secret"])
        assertArrayEquals(byteArrayOf(1, 2, 3), request.body)
    }

    @Test
    fun `the chunked flow uses the upload routes`() {
        transport.startUpload(creds, startUploadBody("r", 50, "h"))
        transport.putChunk(creds, "up 1", 2, byteArrayOf(7))
        transport.complete(creds, "up 1")
        assertEquals(listOf("POST /sync/v1/run-details/uploads", "PUT /sync/v1/run-details/uploads/up%201/chunks/2", "POST /sync/v1/run-details/uploads/up%201/complete"),
            seen.map { "${it.method} ${it.path}" })
        assertEquals("""{"run_id":"r","size":50,"sha256":"h"}""", seen[0].body.decodeToString())
        assertArrayEquals(byteArrayOf(7), seen[1].body)
    }

    @Test
    fun `the Archive flow uses the archive routes and names the month`() {
        val archives = HttpArchiveTransport()
        archives.startUpload(creds, archiveStartBody("2026-11", 50, "h"))
        archives.putChunk(creds, "up 1", 2, byteArrayOf(7))
        archives.complete(creds, "up 1")
        assertEquals(listOf("POST /sync/v1/archives", "PUT /sync/v1/archives/up%201/chunks/2", "POST /sync/v1/archives/up%201/complete"),
            seen.map { "${it.method} ${it.path}" })
        assertEquals("""{"month":"2026-11","size":50,"sha256":"h"}""", seen[0].body.decodeToString())
        assertEquals("id.access", seen[1].headers["cf-access-client-id"])
        assertArrayEquals(byteArrayOf(7), seen[1].body)
    }

    @Test
    fun `a cancelled upload aborts its request before the call returns`() {
        val silent = ServerSocket(0, 5, InetAddress.getByName("127.0.0.1"))
        val received = CountDownLatch(1)
        val hangUp = CountDownLatch(1)
        // Takes the request, never answers, and notes when the app hangs up.
        thread(isDaemon = true) {
            try {
                silent.accept().use { socket ->
                    val input = socket.getInputStream()
                    received.countDown()
                    while (input.read() >= 0) Unit
                    hangUp.countDown()
                }
            } catch (e: java.io.IOException) {
                hangUp.countDown()
            }
        }
        val requestFinished = AtomicBoolean(false)
        val real = HttpDetailTransport()
        val watched = object : DetailTransport by real {
            override fun putWhole(credentials: HubCredentials, runId: String, sha256: String, bytes: ByteArray): HttpReply =
                try { real.putWhole(credentials, runId, sha256, bytes) } finally { requestFinished.set(true) }
        }
        try {
            runBlocking {
                val job = launch(Dispatchers.Default) {
                    RunDetailUploader(watched).upload(HubCredentials("http://127.0.0.1:${silent.localPort}", "id", "s"), "r", BytesPayload(byteArrayOf(1, 2, 3)), System.nanoTime() + 60_000_000_000L)
                }
                assertTrue(received.await(10, TimeUnit.SECONDS))
                job.cancelAndJoin()
            }
            assertTrue("the request is still running after the cancelled call returned", requestFinished.get())
            assertTrue(hangUp.await(5, TimeUnit.SECONDS))
        } finally {
            silent.close()
        }
    }
}

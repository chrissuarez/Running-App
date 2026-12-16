package com.example.runningapp.hub

import com.example.runningapp.data.RunnerSession
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class HubSyncArchiveTest {
    private val creds = HubCredentials("https://hub.example.com", "id.access", "secret")
    private var saved: HubCredentials? = creds
    private val ledger = InMemoryLedger()
    private val summaries = FakeHub()
    private val detailHub = FakeDetailHub()
    private val archiveHub = FakeDetailHub(keyField = "month")
    private var newest: ArchiveFile? = ArchiveFile("running-app-archive-2026-11-30-071200.zip", "2026-11")
    private val bytes = mutableMapOf("running-app-archive-2026-11-30-071200.zip" to ByteArray(10) { it.toByte() })
    private val opened = mutableListOf<BytesPayload>()
    private var runs = emptyList<HubRecord>()
    private var latestThrows = false
    private var unfinished = false
    private var openThrows = false
    private var noRoom = false
    private var onOpen: () -> Unit = {}

    private val source = object : ArchiveSource {
        override suspend fun latest(): ArchiveFile? { if (latestThrows) throw IOException("folder gone"); return newest }
        val done = mutableListOf<String>()
        override fun done(file: ArchiveFile) { done += file.name }
        override suspend fun open(file: ArchiveFile, stopAt: Long): DetailPayload? {
            if (unfinished) throw StagingUnfinished()
            if (noRoom) throw NotEnoughStorage()
            onOpen()
            if (openThrows) throw SecurityException("grant revoked")
            return bytes[file.name]?.let { BytesPayload(it).also(opened::add) }
        }
    }

    private fun sync(deadline: Long = 60_000, withDetails: Boolean = false) = HubSync(
        { saved }, { runs.toList() }, ledger, summaries, 200,
        if (withDetails) DetailSync({ null }, RunDetailUploader(detailHub, wholeFileLimit = 4), deadline) else null,
        ArchiveSync(source, ArchiveUploader(archiveHub, chunkLimit = 4)),
    )

    @Test
    fun `the Archive made is uploaded in chunks and acknowledged, and not sent again`() = runBlocking {
        val sync = sync()
        assertEquals(SyncRun.Done, sync.run())
        assertEquals(listOf("start", "chunk0", "chunk1", "chunk2", "complete"), archiveHub.calls)
        assertArrayEquals(bytes.values.single(), archiveHub.stored["2026-11"])
        assertEquals(mapOf("running-app-archive-2026-11-30-071200.zip" to 10L), ledger.archiveAcks)
        assertTrue(opened.all { it.closed })
        archiveHub.calls.clear()
        assertEquals(SyncRun.Done, sync.run())
        assertTrue(archiveHub.calls.isEmpty())
    }

    @Test
    fun `a new Archive goes up and an interrupted upload resumes at the next attempt`() = runBlocking {
        val sync = sync()
        archiveHub.script = { _, name -> if (name == "chunk2") HttpReply(503, null, "") else null }
        assertEquals(SyncRun.RetryLater, sync.run())
        assertTrue(ledger.archiveAcks.isEmpty())
        assertNull(ledger.lastProblem)
        archiveHub.calls.clear(); archiveHub.script = { _, _ -> null }
        assertEquals(SyncRun.Done, sync.run())
        assertEquals(listOf("start", "chunk2", "complete"), archiveHub.calls)
        val next = ArchiveFile("running-app-archive-2026-12-31-080000.zip", "2026-12")
        newest = next; bytes[next.name] = byteArrayOf(1, 2)
        archiveHub.calls.clear()
        sync.run()
        assertArrayEquals(byteArrayOf(1, 2), archiveHub.stored["2026-12"])
        assertEquals(setOf(next.name, "running-app-archive-2026-11-30-071200.zip"), ledger.archiveAcks.keys)
    }

    @Test
    fun `a transient hub error never pauses sync, as JSON or an HTML page`() = runBlocking {
        val sync = sync()
        for (reply in listOf(HttpReply(503, "application/json", "{}"), HttpReply(502, "text/html", "<html/>"), HttpReply(429, null, ""), HttpReply(408, "text/html", "<html/>"))) {
            archiveHub.script = { _, _ -> reply }
            assertEquals(SyncRun.RetryLater, sync.run())
            assertNull(ledger.lastProblem)
        }
    }

    @Test
    fun `a sign-in failure or an old hub stops with the problem on the line`() = runBlocking {
        val sync = sync()
        archiveHub.script = { _, _ -> HttpReply(403, "application/json", """{"error":"forbidden"}""") }
        assertEquals(SyncRun.SignInFailed, sync.run())
        assertEquals(SyncProblem.SignInFailed, sync.status().problem)
        saved = creds.copy(clientSecret = "other")
        archiveHub.script = { _, _ -> HttpReply(404, "text/html", "<html>Not found</html>") }
        assertEquals(SyncRun.HubTooOld, sync.run())
        assertEquals(SyncProblem.HubTooOld, sync.status().problem)
    }

    @Test
    fun `an Archive the hub refuses is set aside and not sent again`() = runBlocking {
        val sync = sync()
        archiveHub.script = { _, _ -> HttpReply(413, "application/json", """{"error":"too_large"}""") }
        assertEquals(SyncRun.Done, sync.run())
        assertEquals(setOf("running-app-archive-2026-11-30-071200.zip"), ledger.archiveAside.keys)
        archiveHub.calls.clear()
        sync.run()
        assertTrue(archiveHub.calls.isEmpty())
    }

    @Test
    fun `an Archive still being staged waits for the next attempt, and a stored one is released`() = runBlocking {
        val sync = sync()
        unfinished = true
        assertEquals(SyncRun.RetryLater, sync.run())
        assertNull(ledger.lastProblem)
        assertTrue(source.done.isEmpty())
        unfinished = false
        assertEquals(SyncRun.Done, sync.run())
        assertEquals(listOf("running-app-archive-2026-11-30-071200.zip"), source.done)
    }

    @Test
    fun `an Archive that cannot be read costs only that upload`() = runBlocking {
        val sync = sync()
        openThrows = true
        assertEquals(SyncRun.Done, sync.run())
        assertTrue(archiveHub.calls.isEmpty())
        assertTrue(ledger.archiveAcks.isEmpty())
        openThrows = false; latestThrows = true
        assertEquals(SyncRun.Done, sync.run())
        latestThrows = false
        assertEquals(SyncRun.Done, sync.run())
        assertEquals(1, ledger.archiveAcks.size)
    }

    @Test
    fun `no Archive yet, or one that vanished, sends nothing`() = runBlocking {
        newest = null
        assertEquals(SyncRun.Done, sync().run())
        newest = ArchiveFile("running-app-archive-2026-12-31-080000.zip", "2026-12")
        assertEquals(SyncRun.Done, sync().run())
        assertTrue(archiveHub.calls.isEmpty())
        assertTrue(ledger.archiveAcks.isEmpty())
    }

    @Test
    fun `the Archive waits behind a hub that is not answering the summaries`() = runBlocking {
        runs = listOf(RunnerSession(startTime = 1_700_000_000_000L, endTime = 1_700_001_800_000L, runId = "00000000-0000-4000-8000-000000000001", lastChanged = 1_000L).toHubRecord(java.time.ZoneOffset.UTC))
        summaries.failWith = IOException("no signal")
        assertEquals(SyncRun.RetryLater, sync().run())
        assertTrue(archiveHub.calls.isEmpty())
    }

    @Test
    fun `send everything again sends the Archive again`() = runBlocking {
        val sync = sync()
        sync.run()
        archiveHub.calls.clear()
        sync.sendEverythingAgain()
        sync.run()
        assertEquals("start", archiveHub.calls.first())
    }

    @Test
    fun `a hub address change forgets what was acknowledged for the old one`() = runBlocking {
        val sync = sync()
        sync.run()
        saved = HubCredentials("https://other.example.com", "id", "secret")
        archiveHub.calls.clear()
        sync.run()
        assertTrue(archiveHub.calls.isNotEmpty())
    }

    @Test
    fun `a call that outlives the sync's deadline is dropped and leaves the Archive pending`() = runBlocking {
        archiveHub.script = { _, _ -> Thread.sleep(2_000); null }
        val started = System.nanoTime()
        assertEquals(SyncRun.RetryLater, sync(deadline = 200, withDetails = true).run())
        assertTrue(System.nanoTime() - started < 1_500_000_000L)
        assertTrue(ledger.archiveAcks.isEmpty())
    }

    @Test
    fun `without an Archive source the sync is unchanged`() = runBlocking {
        val plain = HubSync({ saved }, { emptyList() }, ledger, summaries)
        assertEquals(SyncRun.Done, plain.run())
    }
    private val older = "running-app-archive-2026-11-30-071200.zip"
    private fun oneRun() = listOf(RunnerSession(startTime = 1_700_000_000_000L, endTime = 1_700_001_800_000L, runId = "00000000-0000-4000-8000-000000000001", lastChanged = 1_000L).toHubRecord(java.time.ZoneOffset.UTC))

    @Test
    fun `an Archive waiting shows on the line, even with no Run waiting`() = runBlocking {
        assertEquals("Archive waiting", syncStatusText(sync().status()))
        runs = oneRun()
        assertEquals("1 Run and the Archive waiting", syncStatusText(sync().status()))
    }

    @Test
    fun `an acknowledged Archive is backed up, and a newer one waits again`() = runBlocking {
        val sync = sync()
        sync.run()
        assertEquals("All backed up ✓", syncStatusText(sync.status()))
        newest = ArchiveFile("running-app-archive-2026-12-31-080000.zip", "2026-12")
        assertEquals("Archive waiting", syncStatusText(sync.status()))
    }

    @Test
    fun `no backup folder, or one that cannot be read, adds nothing to the line`() = runBlocking {
        newest = null
        assertEquals("All backed up ✓", syncStatusText(sync().status()))
        newest = ArchiveFile(older, "2026-11"); latestThrows = true
        assertEquals("All backed up ✓", syncStatusText(sync().status()))
        val plain = HubSync({ saved }, { emptyList() }, ledger, summaries)
        assertEquals("All backed up ✓", syncStatusText(plain.status()))
    }

    @Test
    fun `an Archive the hub refused shows like a refused Run`() = runBlocking {
        val sync = sync()
        archiveHub.script = { _, _ -> HttpReply(413, "application/json", """{"error":"too_large"}""") }
        sync.run()
        assertEquals("The hub refused the Archive", syncStatusText(sync.status()))
        runs = oneRun()
        assertEquals("1 Run waiting · The hub refused the Archive", syncStatusText(sync.status()))
    }

    @Test
    fun `a phone too full to copy the Archive says so, until a copy works`() = runBlocking {
        val sync = sync()
        noRoom = true
        assertEquals(SyncRun.Done, sync.run())
        assertTrue(archiveHub.calls.isEmpty())
        assertNull(ledger.streak)
        assertEquals("Not enough storage to back up the Archive", syncStatusText(sync.status()))
        newest = ArchiveFile("running-app-archive-2026-12-31-080000.zip", "2026-12"); bytes[newest!!.name] = byteArrayOf(1)
        assertEquals("a newer Archive has not been tried yet", "Archive waiting", syncStatusText(sync.status()))
        newest = ArchiveFile(older, "2026-11")
        noRoom = false
        assertEquals(SyncRun.Done, sync.run())
        assertNull(ledger.archiveNoStorage)
        assertEquals("All backed up ✓", syncStatusText(sync.status()))
    }

    @Test
    fun `with no hub set up a waiting Archive follows the problem`() = runBlocking {
        saved = null
        assertEquals("Hub backup off: add the hub below · Archive waiting", syncStatusText(sync().status()))
    }
}

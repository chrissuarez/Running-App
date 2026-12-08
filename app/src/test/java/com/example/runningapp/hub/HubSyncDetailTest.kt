package com.example.runningapp.hub

import com.example.runningapp.data.RunnerSession
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.time.ZoneOffset

class HubSyncDetailTest {
    private val creds = HubCredentials("https://hub.example.com", "id.access", "secret")
    private var saved: HubCredentials? = creds
    private val ledger = InMemoryLedger()
    private val summaries = FakeHub()
    private val detailHub = FakeDetailHub()
    private var runs = mutableListOf<HubRecord>()
    private val payloads = mutableMapOf<String, ByteArray>()
    private val opened = mutableListOf<BytesPayload>()
    private var onOpen: (HubRecord) -> Unit = {}
    private var openThrows = setOf<String>()

    private fun id(n: Int) = "00000000-0000-4000-8000-%012d".format(n)
    private fun run(n: Int, lastChanged: Long = 1_000L) =
        RunnerSession(startTime = 1_700_000_000_000L + n * 86_400_000L, endTime = 1_700_000_000_000L + n * 86_400_000L + 1_800_000L,
            runId = id(n), lastChanged = lastChanged).toHubRecord(ZoneOffset.UTC)

    private val source = RunDetailSource { record ->
        onOpen(record)
        if (record.id in openThrows) throw IllegalStateException("damaged row")
        payloads[record.id]?.let { BytesPayload(it).also(opened::add) }
    }

    private fun sync(deadline: Long = 60_000) = HubSync(
        { saved }, { runs.toList() }, ledger, summaries, 200,
        DetailSync(source, RunDetailUploader(detailHub, wholeFileLimit = 4), deadline),
        now = { 1_796_634_000_000L }, zone = ZoneOffset.UTC,
    )

    private fun give(vararg n: Int) { n.forEach { payloads[id(it)] = ByteArray(3) { b -> (it + b).toByte() } } }

    @Test
    fun `after the summaries each finished Run's detail file is uploaded and acknowledged`() = runBlocking {
        runs = mutableListOf(run(1), run(2)); give(1, 2)
        val sync = sync()
        assertEquals(SyncStatus(2, null, 0), sync.status())
        assertEquals(SyncRun.Done, sync.run())
        assertEquals(setOf(id(1), id(2)), detailHub.stored.keys)
        assertEquals(mapOf(id(1) to 1_000L, id(2) to 1_000L), ledger.detailAcks)
        assertEquals("All backed up ✓", syncStatusText(sync.status()))
        assertTrue(opened.all { it.closed })
    }

    @Test
    fun `an edit moves the Run's last-changed time and its detail goes up again`() = runBlocking {
        runs = mutableListOf(run(1)); give(1)
        val sync = sync()
        sync.run()
        summaries.bodies.clear(); detailHub.calls.clear()
        assertEquals(SyncStatus(0, null, 0), sync.status())
        sync.run()
        assertTrue(detailHub.calls.isEmpty())
        runs = mutableListOf(run(1, lastChanged = 5_000L)); payloads[id(1)] = byteArrayOf(9, 9)
        assertEquals(SyncStatus(1, null, 0), sync.status())
        sync.run()
        assertArrayEquals(byteArrayOf(9, 9), detailHub.stored[id(1)])
        assertEquals(5_000L, ledger.detailAcks[id(1)])
    }

    @Test
    fun `a failed upload stays pending and is retried at the next attempt`() = runBlocking {
        runs = mutableListOf(run(1)); give(1)
        val sync = sync()
        detailHub.script = { _, _ -> throw IOException("no signal") }
        assertEquals(SyncRun.RetryLater, sync.run())
        assertTrue(ledger.detailAcks.isEmpty())
        assertNull(ledger.lastProblem)
        assertEquals(SyncStatus(1, null, 0), sync.status())
        detailHub.script = { _, _ -> null }
        assertEquals(SyncRun.Done, sync.run())
        assertEquals(setOf(id(1)), detailHub.stored.keys)
    }

    @Test
    fun `a transient hub error never pauses sync, as a JSON error or an HTML page`() = runBlocking {
        runs = mutableListOf(run(1)); give(1)
        val sync = sync()
        for (reply in listOf(HttpReply(503, "application/json", "{}"), HttpReply(502, "text/html", "<html>Bad gateway</html>"), HttpReply(429, null, ""), HttpReply(408, "text/html", "<html/>"))) {
            detailHub.script = { _, _ -> reply }
            assertEquals(SyncRun.RetryLater, sync.run())
            assertNull(ledger.lastProblem)
        }
    }

    @Test
    fun `a Run whose detail cannot be read does not stop the others`() = runBlocking {
        runs = mutableListOf(run(1), run(2), run(3)); give(1, 2, 3)
        openThrows = setOf(id(2))
        val sync = sync()
        assertEquals(SyncRun.Done, sync.run())
        assertEquals(setOf(id(1), id(3)), detailHub.stored.keys)
        assertEquals(SyncStatus(1, null, 0), sync.status())
    }

    @Test
    fun `a Run with no detail to send is skipped, not counted as sent`() = runBlocking {
        runs = mutableListOf(run(1), run(2)); give(2)
        assertEquals(SyncRun.Done, sync().run())
        assertEquals(setOf(id(2)), detailHub.stored.keys)
        assertFalse(ledger.detailAcks.containsKey(id(1)))
    }

    @Test
    fun `an edit during the upload keeps the Run pending`() = runBlocking {
        runs = mutableListOf(run(1, lastChanged = 1_000L)); give(1)
        val sync = sync()
        detailHub.script = { _, name ->
            if (name == "put") runs = mutableListOf(run(1, lastChanged = 2_000L)) // the Run is edited while its upload is in flight
            null
        }
        sync.run()
        assertEquals(1_000L, ledger.detailAcks[id(1)])
        assertEquals(SyncStatus(1, null, 0), sync.status())
        detailHub.script = { _, _ -> null }
        sync.run()
        assertEquals(2_000L, ledger.detailAcks[id(1)])
    }

    @Test
    fun `a refused detail is set aside until the Run changes`() = runBlocking {
        runs = mutableListOf(run(1)); give(1)
        val sync = sync()
        detailHub.script = { _, _ -> HttpReply(400, "application/json", """{"error":"bad_run_id"}""") }
        assertEquals(SyncRun.Done, sync.run())
        assertEquals(SyncStatus(0, null, 1), sync.status())
        detailHub.calls.clear()
        sync.run()
        assertTrue(detailHub.calls.isEmpty())
        runs = mutableListOf(run(1, lastChanged = 3_000L))
        assertEquals(SyncStatus(1, null, 0), sync.status())
    }

    @Test
    fun `a sign-in failure or an old hub shows on the status line and stops`() = runBlocking {
        runs = mutableListOf(run(1), run(2)); give(1, 2)
        val sync = sync()
        detailHub.script = { _, _ -> HttpReply(403, "application/json", """{"error":"forbidden"}""") }
        assertEquals(SyncRun.SignInFailed, sync.run())
        assertEquals("Backup paused: hub sign-in failed · 2 Runs waiting", syncStatusText(sync.status()))
        assertEquals(1, detailHub.calls.size)
    }

    @Test
    fun `an old hub without the route says update the hub`() = runBlocking {
        runs = mutableListOf(run(1)); give(1)
        detailHub.script = { _, _ -> HttpReply(404, "text/html", "<html>Not found</html>") }
        val sync = sync()
        assertEquals(SyncRun.HubTooOld, sync.run())
        assertEquals(SyncProblem.HubTooOld, sync.status().problem)
    }

    @Test
    fun `a deleted Run sends no detail`() = runBlocking {
        runs = mutableListOf(run(1).copy(deleted = true)); give(1)
        assertEquals(SyncRun.Done, sync().run())
        assertTrue(detailHub.calls.isEmpty())
    }

    @Test
    fun `send everything again sends the detail files again`() = runBlocking {
        runs = mutableListOf(run(1)); give(1)
        val sync = sync()
        sync.run()
        detailHub.calls.clear()
        sync.sendEverythingAgain()
        assertEquals(SyncStatus(1, null, 0), sync.status())
        sync.run()
        assertEquals(listOf("put"), detailHub.calls)
    }

    @Test
    fun `the phase deadline stops starting new Runs and leaves the rest pending`() = runBlocking {
        runs = mutableListOf(run(1), run(2)); give(1, 2)
        onOpen = { Thread.sleep(300) }
        val sync = sync(deadline = 200)
        assertEquals(SyncRun.RetryLater, sync.run())
        assertTrue(ledger.detailAcks.size < 2)
    }

    @Test
    fun `a hub address change forgets what was acknowledged for the old one`() = runBlocking {
        runs = mutableListOf(run(1)); give(1)
        val sync = sync()
        sync.run()
        saved = HubCredentials("https://other.example.com", "id", "secret")
        assertEquals(SyncStatus(1, null, 0), sync.status())
        assertTrue(ledger.detailAcks.isEmpty())
    }

    @Test
    fun `without detail uploading the summary behaviour is unchanged`() = runBlocking {
        runs = mutableListOf(run(1))
        val plain = HubSync({ saved }, { runs.toList() }, ledger, summaries)
        assertEquals(SyncRun.Done, plain.run())
        assertEquals(SyncStatus(0, null, 0), plain.status())
    }

    @Test
    fun `a hub that answers 500 to every detail upload keeps its reason, and the summaries still count as progress`() = runBlocking {
        runs = mutableListOf(run(1)); give(1)
        detailHub.script = { _, _ -> HttpReply(500, "text/plain", "boom") }
        val sync = sync()
        assertEquals(SyncRun.RetryLater, sync.run())
        // the summary was acknowledged this attempt, so it was progress
        assertNull(ledger.streak)
        assertEquals(SyncRun.RetryLater, sync.run())
        assertEquals(RetryStreak(1, 1_796_634_000_000L, 1_796_634_000_000L, "hub error 500"), ledger.streak)
        assertEquals(SyncRun.RetryLater, sync.run())
        assertEquals(2, ledger.streak!!.attempts)
    }

    @Test
    fun `no signal during a detail upload is remembered as no connection`() = runBlocking {
        runs = mutableListOf(run(1)); give(1)
        detailHub.script = { _, _ -> throw IOException("no signal") }
        sync().run() // the summary goes up (progress), the detail file does not
        sync().run()
        assertEquals("no connection", ledger.streak!!.reason)
    }

    @Test
    fun `a detail file the hub stores clears the streak`() = runBlocking {
        runs = mutableListOf(run(1)); give(1)
        detailHub.script = { _, _ -> HttpReply(500, null, "") }
        repeat(3) { sync().run() } // the first attempt backs up the summary, the next two only fail
        assertEquals(2, ledger.streak!!.attempts)
        detailHub.script = { _, _ -> null }
        assertEquals(SyncRun.Done, sync().run())
        assertNull(ledger.streak)
    }

    @Test
    fun `running out of time adds nothing to the streak`() = runBlocking {
        runs = mutableListOf(run(1), run(2)); give(1, 2)
        onOpen = { Thread.sleep(300) }
        assertEquals(SyncRun.RetryLater, sync(deadline = 200).run())
        assertNull(ledger.streak)
    }

    @Test
    fun `an attempt that is cancelled after something was acknowledged leaves no streak`() = runBlocking {
        runs = mutableListOf(run(1)); give(1)
        ledger.ownerAddress = creds.hubAddress // the hub is the one the streak belongs to, so it is not forgotten
        ledger.streak = RetryStreak(4, 1_796_634_000_000L - 30 * 3_600_000L, 1_796_634_000_000L - 3_600_000L, "hub error 500")
        onOpen = { throw CancellationException("network gone") }
        try {
            sync().run()
            org.junit.Assert.fail("the cancellation should reach the caller")
        } catch (e: CancellationException) {
            // expected: it is rethrown
        }
        assertEquals(1, ledger.acks.size) // the summary was acknowledged before the cancel
        assertNull(ledger.streak)
    }
}

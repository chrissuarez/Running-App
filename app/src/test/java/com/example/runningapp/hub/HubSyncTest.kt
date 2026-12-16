package com.example.runningapp.hub

import com.example.runningapp.data.RunnerSession
import com.example.runningapp.data.toTombstone
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.time.Instant
import java.time.ZoneOffset

class InMemoryLedger : SyncLedger {
    val acks = mutableMapOf<String, Long>()
    val aside = mutableMapOf<String, Long>()
    var ownerAddress: String? = null
    var lastProblem: Pair<String, String>? = null
    override fun acked() = acks.toMap()
    override fun acknowledge(acks: Map<String, Long>) { this.acks.putAll(acks) }
    override fun setAside() = aside.toMap()
    override fun putAside(id: String, lastChanged: Long) { aside[id] = lastChanged }
    val detailAcks = mutableMapOf<String, Long>()
    val detailAside = mutableMapOf<String, Long>()
    override fun detailAcked() = detailAcks.toMap()
    override fun acknowledgeDetail(id: String, lastChanged: Long) { detailAcks[id] = lastChanged }
    override fun detailSetAside() = detailAside.toMap()
    override fun putDetailAside(id: String, lastChanged: Long) { detailAside[id] = lastChanged }
    val archiveAcks = mutableMapOf<String, Long>()
    val archiveAside = mutableMapOf<String, Long>()
    override fun archiveAcked() = archiveAcks.toMap()
    override fun acknowledgeArchive(name: String, size: Long) { archiveAcks[name] = size }
    override fun archiveSetAside() = archiveAside.toMap()
    override fun putArchiveAside(name: String, size: Long) { archiveAside[name] = size }
    var archiveNoStorage: String? = null
    override fun archiveShortOfStorage() = archiveNoStorage
    override fun saveArchiveShortOfStorage(name: String?) { archiveNoStorage = name }
    var streak: RetryStreak? = null
    override fun retryStreak() = streak
    override fun saveRetryStreak(streak: RetryStreak?) { this.streak = streak }
    override fun forgetAll(owner: String) { streak = null; acks.clear(); aside.clear(); detailAcks.clear(); detailAside.clear(); archiveAcks.clear(); archiveAside.clear(); ownerAddress = owner }
    override fun owner() = ownerAddress
    override fun problem() = lastProblem
    override fun saveProblem(problem: String?, with: String) { lastProblem = problem?.let { it to with } }
}

/** A hub that stores what it is sent, newest last-changed wins, and acknowledges every record. */
class FakeHub : PushTransport {
    val stored = mutableMapOf<String, JsonObject>()
    val bodies = mutableListOf<String>()
    var next: ((String) -> HttpReply)? = null
    var failWith: IOException? = null

    override fun push(credentials: HubCredentials, body: String): HttpReply {
        failWith?.let { throw it }
        bodies += body
        next?.let { return it(body) }
        val records = JsonParser.parseString(body).asJsonObject.getAsJsonArray("records").map { it.asJsonObject }
        val acks = records.map { r ->
            val id = r.get("id").asString
            val old = stored[id]
            if (old == null || Instant.parse(old.get("last_changed").asString) < Instant.parse(r.get("last_changed").asString)) stored[id] = r
            """{"id":"$id","last_changed":"${r.get("last_changed").asString}"}"""
        }
        return HttpReply(200, "application/json", """{"acknowledged":[${acks.joinToString(",")}],"server_time":"2026-12-07T09:00:00Z"}""")
    }

    fun sentIds(): List<List<String>> = bodies.map { b ->
        JsonParser.parseString(b).asJsonObject.getAsJsonArray("records").map { it.asJsonObject.get("id").asString }
    }
}

class HubSyncTest {
    private val creds = HubCredentials("https://hub.example.com", "id.access", "secret")
    private var saved: HubCredentials? = creds
    private val ledger = InMemoryLedger()
    private val hub = FakeHub()
    private var runs = mutableListOf<HubRecord>()

    private fun run(n: Int, lastChanged: Long = 1_000L) =
        RunnerSession(startTime = 1_700_000_000_000L + n * 86_400_000L, endTime = 1_700_000_000_000L + n * 86_400_000L + 1_800_000L,
            runId = "00000000-0000-4000-8000-%012d".format(n), lastChanged = lastChanged)

    private var clock = 1_796_634_000_000L // 7 Dec 2026, 09:00 UTC
    private val hour = 3_600_000L

    private fun sync(batch: Int = 200) = HubSync({ saved }, { runs.toList() }, ledger, hub, batch, now = { clock }, zone = ZoneOffset.UTC)

    @Test
    fun `every Run is pushed in batches and acknowledged, then all is backed up`() = runTest {
        runs = (1..5).map { run(it).toHubRecord(ZoneOffset.UTC) }.toMutableList()
        val sync = sync(batch = 2)
        assertEquals(SyncStatus(5, null, 0), sync.status())
        assertEquals(SyncRun.Done, sync.run())
        assertEquals(listOf(2, 2, 1), hub.sentIds().map { it.size })
        assertEquals(5, hub.stored.size)
        assertEquals("All backed up ✓", syncStatusText(sync.status()))
    }

    @Test
    fun `an edit makes a Run waiting again and only it is sent`() = runTest {
        runs = (1..3).map { run(it).toHubRecord(ZoneOffset.UTC) }.toMutableList()
        val sync = sync()
        sync.run()
        runs[1] = run(2, lastChanged = 2_000L).copy(isWalk = true).toHubRecord(ZoneOffset.UTC)
        assertEquals("1 Run waiting", syncStatusText(sync.status()))
        sync.run()
        assertEquals(listOf(runs[1].id), hub.sentIds().last())
        assertTrue(hub.stored[runs[1].id]!!.getAsJsonObject("fields").get("walk").asBoolean)
    }

    @Test
    fun `a deleted Run goes as a tombstone carrying its contents`() = runTest {
        val gone = run(1).copy(distanceKm = 5.25, sessionNote = "last one")
        runs = mutableListOf(gone.toTombstone(deletedAt = 5_000L).toHubRecord(ZoneOffset.UTC))
        sync().run()
        val sent = hub.stored[gone.runId]!!
        assertTrue(sent.get("deleted").asBoolean)
        assertEquals("1970-01-01T00:00:05Z", sent.get("last_changed").asString)
        assertEquals(5.25, sent.getAsJsonObject("fields").get("distance_km").asDouble, 0.0)
        assertEquals("last one", sent.getAsJsonObject("fields").get("note").asString)
    }

    @Test
    fun `a lost reply is harmless - the resend changes nothing on the hub`() = runTest {
        runs = mutableListOf(run(1).toHubRecord(ZoneOffset.UTC))
        val sync = sync()
        hub.next = { body -> hub.next = null; hub.push(creds, body); throw IOException("reply lost") }
        assertEquals(SyncRun.RetryLater, sync.run())
        val before = hub.stored.toMap()
        assertEquals(SyncRun.Done, sync.run())
        assertEquals(before, hub.stored)
        assertEquals("All backed up ✓", syncStatusText(sync.status()))
    }

    @Test
    fun `send everything again resends every Run, and twice is the same as once`() = runTest {
        runs = (1..3).map { run(it).toHubRecord(ZoneOffset.UTC) }.toMutableList()
        val sync = sync()
        sync.run()
        hub.stored.clear() // a hub that lost its records
        assertTrue(sync.sendEverythingAgain())
        assertTrue(sync.sendEverythingAgain())
        assertEquals("3 Runs waiting", syncStatusText(sync.status()))
        sync.run()
        assertEquals(3, hub.stored.size)
    }

    @Test
    fun `send everything again with no hub saved does nothing`() = runTest {
        saved = null
        assertFalse(sync().sendEverythingAgain())
    }

    @Test
    fun `no credentials - nothing sent and the indicator says so`() = runTest {
        saved = null
        runs = mutableListOf(run(1).toHubRecord(ZoneOffset.UTC))
        val sync = sync()
        assertEquals(SyncRun.NotSetUp, sync.run())
        assertTrue(hub.bodies.isEmpty())
        assertEquals("Hub backup off: add the hub below · 1 Run waiting", syncStatusText(sync.status()))
    }

    @Test
    fun `a sign-in failure is shown and nothing is sent again until new credentials`() = runTest {
        runs = mutableListOf(run(1).toHubRecord(ZoneOffset.UTC))
        hub.next = { HttpReply(401, "application/json", """{"error":"unauthorized","message":"no"}""") }
        val sync = sync()
        assertEquals(SyncRun.SignInFailed, sync.run())
        assertEquals(SyncRun.SignInFailed, sync.run())
        assertEquals(1, hub.bodies.size)
        assertEquals("Backup paused: hub sign-in failed · 1 Run waiting", syncStatusText(sync.status()))
        hub.next = null
        saved = creds.copy(clientSecret = "new")
        assertEquals(SyncRun.Done, sync.run())
        assertEquals("All backed up ✓", syncStatusText(sync.status()))
    }

    @Test
    fun `a hub too old is shown, nothing is acknowledged, and the next run tries again`() = runTest {
        runs = mutableListOf(run(1).toHubRecord(ZoneOffset.UTC))
        hub.next = { HttpReply(400, "application/json", """{"error":"format_version_too_new","message":"Update the hub first."}""") }
        val sync = sync()
        assertEquals(SyncRun.HubTooOld, sync.run())
        assertEquals("Backup paused: update the hub · 1 Run waiting", syncStatusText(sync.status()))
        hub.next = null
        assertEquals(SyncRun.Done, sync.run())
        assertEquals("All backed up ✓", syncStatusText(sync.status()))
    }

    @Test
    fun `a refused Run is set aside and the rest still back up`() = runTest {
        runs = (1..3).map { run(it).toHubRecord(ZoneOffset.UTC) }.toMutableList()
        val bad = runs[1].id
        hub.next = { body ->
            if (bad in body) HttpReply(400, "application/json", """{"error":"bad_record","message":"bad","record_id":"$bad"}""")
            else { val saveNext = hub.next; hub.next = null; hub.push(creds, body).also { hub.next = saveNext } }
        }
        val sync = sync()
        assertEquals(SyncRun.Done, sync.run())
        assertEquals(2, hub.stored.size)
        assertEquals("1 Run the hub refused", syncStatusText(sync.status()))
    }

    @Test
    fun `a new hub address makes every Run waiting`() = runTest {
        runs = (1..2).map { run(it).toHubRecord(ZoneOffset.UTC) }.toMutableList()
        val sync = sync()
        sync.run()
        saved = creds.copy(hubAddress = "https://other.example.com")
        assertEquals(2, sync.status().waiting)
    }

    @Test
    fun `server faults are retried later`() = runTest {
        runs = mutableListOf(run(1).toHubRecord(ZoneOffset.UTC))
        hub.next = { HttpReply(503, "application/json", "{}") }
        assertEquals(SyncRun.RetryLater, sync().run())
        hub.failWith = IOException("offline")
        assertEquals(SyncRun.RetryLater, sync().run())
        assertNull(ledger.lastProblem)
    }

    @Test
    fun `failed attempts are counted, and the hint shows after three and a day`() = runTest {
        runs = mutableListOf(run(1).toHubRecord(ZoneOffset.UTC))
        val sync = sync()
        hub.next = { HttpReply(500, null, "") }
        repeat(3) { assertEquals(SyncRun.RetryLater, sync.run()); clock += 12 * hour }
        assertEquals(RetryStreak(3, 1_796_634_000_000L, 1_796_634_000_000L + 24 * hour, "hub error 500"), ledger.streak)
        assertEquals("1 Run waiting\nThe hub isn't accepting backups \u2014 last tried today 09:00: hub error 500", syncStatusText(sync.status()))
    }

    @Test
    fun `three failures inside a day show no hint, and a failure never pauses sync`() = runTest {
        runs = mutableListOf(run(1).toHubRecord(ZoneOffset.UTC))
        val sync = sync()
        hub.next = { HttpReply(503, null, "") }
        repeat(3) { sync.run(); clock += hour }
        assertEquals("1 Run waiting", syncStatusText(sync.status()))
        assertNull(ledger.lastProblem)
        hub.next = null
        assertEquals(SyncRun.Done, sync.run()) // the very next attempt still sends
    }

    @Test
    fun `no connection is remembered as the reason`() = runTest {
        runs = mutableListOf(run(1).toHubRecord(ZoneOffset.UTC))
        hub.failWith = IOException("offline")
        sync().run()
        assertEquals("no connection", ledger.streak!!.reason)
    }

    @Test
    fun `an acknowledged Run clears the streak and the hint`() = runTest {
        runs = mutableListOf(run(1).toHubRecord(ZoneOffset.UTC))
        val sync = sync()
        hub.next = { HttpReply(500, null, "") }
        repeat(3) { sync.run(); clock += 12 * hour }
        assertTrue(syncStatusText(sync.status()).contains("isn't accepting"))
        hub.next = null
        assertEquals(SyncRun.Done, sync.run())
        assertNull(ledger.streak)
        assertEquals("All backed up \u2713", syncStatusText(sync.status()))
    }

    @Test
    fun `an attempt that backed up some Runs before failing starts no streak`() = runTest {
        runs = (1..3).map { run(it).toHubRecord(ZoneOffset.UTC) }.toMutableList()
        val sync = sync(batch = 1)
        var calls = 0
        val failing: (String) -> HttpReply = { HttpReply(500, null, "") }
        hub.next = { body -> if (++calls == 1) { hub.next = null; hub.push(creds, body).also { hub.next = failing } } else failing(body) }
        // the first batch is acknowledged, the second fails
        assertEquals(SyncRun.RetryLater, sync.run())
        assertNull(ledger.streak)
    }

    @Test
    fun `a streak belongs to one hub address`() = runTest {
        runs = mutableListOf(run(1).toHubRecord(ZoneOffset.UTC))
        val sync = sync()
        hub.next = { HttpReply(500, null, "") }
        repeat(3) { sync.run(); clock += 12 * hour }
        saved = creds.copy(hubAddress = "https://other.example.com")
        hub.next = null
        sync.run()
        assertNull(ledger.streak)
    }
}

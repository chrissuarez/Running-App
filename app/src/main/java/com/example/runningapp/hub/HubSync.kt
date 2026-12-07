package com.example.runningapp.hub

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.IOException
import java.security.MessageDigest

/** Sends one batch (the JSON body) to the hub's push endpoint. Throws [IOException] when no answer came. */
fun interface PushTransport {
    fun push(credentials: HubCredentials, body: String): HttpReply
}

/**
 * What the app remembers about the hub between runs: which version of each Run the hub acknowledged,
 * which it refused (set aside), which hub address those belong to, and the last problem with the
 * credentials it happened with (a fingerprint, never the secret).
 */
interface SyncLedger {
    /** Run id (lower case) to the last-changed time the hub acknowledged. */
    fun acked(): Map<String, Long>
    fun acknowledge(acks: Map<String, Long>)

    /** Run id (lower case) to the last-changed time the hub refused. */
    fun setAside(): Map<String, Long>
    fun putAside(id: String, lastChanged: Long)

    /** Forgets every acknowledgement and set-aside Run, and records [owner] as the hub they now belong to. */
    fun forgetAll(owner: String)
    fun owner(): String?

    fun problem(): Pair<String, String>?
    fun saveProblem(problem: String?, with: String)
}

/** How one [HubSync.run] ended. */
enum class SyncRun { Done, NotSetUp, SignInFailed, HubTooOld, Refused, RetryLater }

/** Why sending is stopped, as the indicator says it. */
enum class SyncProblem { NotSetUp, SignInFailed, HubTooOld, Refused }

/** What the indicator shows: Runs waiting, what stops sending if anything, and Runs the hub refused. */
data class SyncStatus(val waiting: Int, val problem: SyncProblem?, val setAside: Int)

/**
 * The Running app's push of Run summaries to the Home hub (#564), the Gym app's sync client cut to one
 * record type. Every Run and every tombstone ([records]) the hub has not acknowledged at its current
 * last-changed time goes, [batchSize] at a time; an acknowledged one is marked backed up. An edit moves a
 * Run's last-changed time, which makes it waiting again. A resend is harmless: the hub skips a version it
 * already holds and acknowledges it all the same.
 *
 * A sign-in failure is remembered with the credentials it happened with, so no request is made again
 * until different ones are saved. A refused Run is set aside until it changes or the hub address does;
 * the rest of its batch is sent again in the same run. Acknowledgements belong to one hub address: a
 * different address makes every Run waiting.
 */
class HubSync(
    private val credentials: () -> HubCredentials?,
    private val records: suspend () -> List<HubRecord>,
    private val ledger: SyncLedger,
    private val transport: PushTransport,
    private val batchSize: Int = BATCH_SIZE,
) {
    private val running = Mutex()
    private val ledgerLock = Mutex()
    private val finishedRuns = MutableStateFlow(0)

    /** Counts finished runs, so a screen can read [status] again after one ends in the background. */
    val runs: StateFlow<Int> = finishedRuns

    suspend fun run(): SyncRun = running.withLock {
        try {
            push()
        } finally {
            finishedRuns.update { it + 1 }
        }
    }

    private suspend fun push(): SyncRun {
        val hub = credentials() ?: return SyncRun.NotSetUp
        if (ledger.problem() == SyncProblem.SignInFailed.name to fingerprint(hub)) return SyncRun.SignInFailed
        ownedBy(hub)
        var size = batchSize
        var setAside = 0
        while (true) {
            val batch = waiting().take(size)
            if (batch.isEmpty()) {
                ledger.saveProblem(null, fingerprint(hub))
                return SyncRun.Done
            }
            val reply = try {
                withContext(Dispatchers.IO) { transport.push(hub, pushBody(batch)) }
            } catch (e: IOException) {
                return SyncRun.RetryLater
            }
            when (val read = readReply(reply)) {
                is PushReply.Acknowledged -> {
                    val sent = batch.associateBy { it.id.lowercase() }
                    // Only an ack of the very version sent counts.
                    val acks = read.acks.mapNotNull { (id, at) ->
                        sent[id.lowercase()]?.takeIf { it.lastChanged == at.toEpochMilli() }?.let { id.lowercase() to it.lastChanged }
                    }.toMap()
                    // A hub that acknowledges none of a batch would be sent the same batch forever.
                    if (acks.isEmpty()) return SyncRun.RetryLater
                    if (!fromSavedHub(hub) { ledger.acknowledge(acks) }) return SyncRun.RetryLater
                    ledger.saveProblem(null, fingerprint(hub))
                }
                is PushReply.Refused -> {
                    val refused = read.recordId?.let { id -> batch.singleOrNull { it.id.equals(id, ignoreCase = true) } }
                        ?: return stop(SyncProblem.Refused, hub, SyncRun.Refused)
                    if (!fromSavedHub(hub) { ledger.putAside(refused.id.lowercase(), refused.lastChanged) }) return SyncRun.RetryLater
                    if (++setAside >= batchSize) return SyncRun.RetryLater
                }
                PushReply.TooLarge -> if (batch.size > 1) {
                    size = batch.size / 2
                } else {
                    val single = batch.single()
                    if (!fromSavedHub(hub) { ledger.putAside(single.id.lowercase(), single.lastChanged) }) return SyncRun.RetryLater
                    if (++setAside >= batchSize) return SyncRun.RetryLater
                }
                PushReply.SignInFailed -> return stop(SyncProblem.SignInFailed, hub, SyncRun.SignInFailed)
                PushReply.HubTooOld -> return stop(SyncProblem.HubTooOld, hub, SyncRun.HubTooOld)
                PushReply.RetryLater -> return SyncRun.RetryLater
            }
        }
    }

    /** The Runs to send: neither acknowledged nor set aside at their current last-changed time. */
    private suspend fun waiting(): List<HubRecord> {
        val acked = ledger.acked()
        val aside = ledger.setAside()
        return newestPerRun(records()).filter { record ->
            val id = record.id.lowercase()
            acked[id] != record.lastChanged && aside[id] != record.lastChanged
        }
    }

    /** "Send everything again": forgets every acknowledgement and refusal of the saved hub. False when none is saved. */
    suspend fun sendEverythingAgain(): Boolean = ledgerLock.withLock {
        val saved = credentials() ?: return@withLock false
        ledger.forgetAll(saved.hubAddress)
        true
    }

    suspend fun status(): SyncStatus {
        val saved = credentials()
        if (saved != null) ownedBy(saved)
        val all = newestPerRun(records())
        val acked = ledger.acked()
        val aside = ledger.setAside()
        val setAside = all.count { aside[it.id.lowercase()] == it.lastChanged && acked[it.id.lowercase()] != it.lastChanged }
        val waiting = all.count { acked[it.id.lowercase()] != it.lastChanged && aside[it.id.lowercase()] != it.lastChanged }
        val hub = saved ?: return SyncStatus(waiting, SyncProblem.NotSetUp, setAside)
        val (name, with) = ledger.problem() ?: return SyncStatus(waiting, null, setAside)
        val problem = SyncProblem.entries.firstOrNull { it.name == name }?.takeIf { with == fingerprint(hub) }
        return SyncStatus(waiting, problem, setAside)
    }

    private suspend fun ownedBy(hub: HubCredentials) = ledgerLock.withLock {
        val owner = ledger.owner()
        if (owner == null || !sameHub(owner, hub.hubAddress)) ledger.forgetAll(hub.hubAddress)
    }

    /** Writes a reply only if [sentTo] is still the saved hub, the one the ledger belongs to. */
    private suspend fun fromSavedHub(sentTo: HubCredentials, write: () -> Unit): Boolean = ledgerLock.withLock {
        val saved = credentials() ?: return@withLock false
        val owner = ledger.owner() ?: return@withLock false
        if (!sameHub(saved.hubAddress, sentTo.hubAddress) || !sameHub(owner, sentTo.hubAddress)) return@withLock false
        write()
        true
    }

    private fun stop(problem: SyncProblem, hub: HubCredentials, run: SyncRun): SyncRun {
        ledger.saveProblem(problem.name, fingerprint(hub))
        return run
    }

    companion object {
        /** Runs per request: far under the hub's 4 MB cap. */
        const val BATCH_SIZE = 200

        internal fun sameHub(a: String, b: String): Boolean = a.trimEnd('/').equals(b.trimEnd('/'), ignoreCase = true)

        /** Tells credentials apart without keeping the secret. */
        internal fun fingerprint(hub: HubCredentials): String =
            MessageDigest.getInstance("SHA-256")
                .digest("${hub.hubAddress}\n${hub.clientId}\n${hub.clientSecret}".encodeToByteArray())
                .joinToString("") { "%02x".format(it) }

        /** One record per Run id: should a Run and its tombstone both exist, the newer one. */
        private fun newestPerRun(all: List<HubRecord>): List<HubRecord> =
            all.groupBy { it.id.lowercase() }.values.map { same -> same.maxBy { it.lastChanged } }
    }
}

/**
 * The indicator's line: "All backed up ✓" when nothing waits, else "N Runs waiting"; Runs the hub refused
 * follow, and a problem leads.
 */
fun syncStatusText(status: SyncStatus): String {
    val waiting = status.waiting.takeIf { it > 0 }?.let { "$it ${if (it == 1) "Run" else "Runs"} waiting" }
    val refused = status.setAside.takeIf { it > 0 }?.let { "$it ${if (it == 1) "Run" else "Runs"} the hub refused" }
    val details = listOfNotNull(waiting, refused).joinToString(" · ").ifEmpty { null }
    val problem = when (status.problem) {
        null -> return details ?: "All backed up ✓"
        SyncProblem.NotSetUp -> "Hub backup off: add the hub below"
        SyncProblem.SignInFailed -> "Backup paused: hub sign-in failed"
        SyncProblem.HubTooOld -> "Backup paused: update the hub"
        SyncProblem.Refused -> "Backup paused: the hub refused a Run"
    }
    return if (details == null) problem else "$problem · $details"
}

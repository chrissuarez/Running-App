package com.example.runningapp.hub

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.IOException
import java.security.MessageDigest
import java.time.ZoneId
import java.util.concurrent.TimeUnit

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

    /** Run id (lower case) to the last-changed time whose detail file the hub stored. */
    fun detailAcked(): Map<String, Long>
    fun acknowledgeDetail(id: String, lastChanged: Long)

    /** Run id (lower case) to the last-changed time whose detail file the hub refused. */
    fun detailSetAside(): Map<String, Long>
    fun putDetailAside(id: String, lastChanged: Long)

    /** Archive file name to the size the hub stored. */
    fun archiveAcked(): Map<String, Long>
    fun acknowledgeArchive(name: String, size: Long)

    /** Archive file name to the size the hub refused. */
    fun archiveSetAside(): Map<String, Long>
    fun putArchiveAside(name: String, size: Long)

    /** The Archive whose copy last failed for want of free space (#594), or null. Not hub-bound: [forgetAll] keeps it. */
    fun archiveShortOfStorage(): String?
    fun saveArchiveShortOfStorage(name: String?)

    /** The run of failed attempts ("try again later", no progress) so far, or null. Not a secret. */
    fun retryStreak(): RetryStreak?
    fun saveRetryStreak(streak: RetryStreak?)

    /** Forgets every acknowledgement and set-aside Run, and records [owner] as the hub they now belong to. */
    fun forgetAll(owner: String)
    fun owner(): String?

    fun problem(): Pair<String, String>?
    fun saveProblem(problem: String?, with: String)
}

/** Opens the detail file of a Run as it is now, or null when there is nothing to send (the Run is gone). Throws when it cannot be made. */
fun interface RunDetailSource {
    suspend fun open(record: HubRecord): DetailPayload?
}

/** What uploading Run detail files needs: where the files come from, how they go, and how long one attempt may take. */
class DetailSync(
    val source: RunDetailSource,
    val uploader: RunDetailUploader,
    val deadlineMillis: Long = DEADLINE_MILLIS,
) {
    companion object {
        /** Under the ten minutes WorkManager gives a background job; what is left goes at the next attempt. */
        const val DEADLINE_MILLIS = 9 * 60_000L
    }
}

/**
 * What uploading the monthly Archive needs: where it comes from and how it goes (#565). One [HubSync.run]
 * shares its deadline between Run detail files and the Archive, so the whole stays under what a background job gets.
 */
class ArchiveSync(
    val source: ArchiveSource,
    val uploader: ArchiveUploader,
)

/** How one [HubSync.run] ended. */
enum class SyncRun { Done, NotSetUp, SignInFailed, HubTooOld, Refused, RetryLater }

/** Why sending is stopped, as the indicator says it. */
enum class SyncProblem { NotSetUp, SignInFailed, HubTooOld, Refused }

/** Where the newest Archive in the backup folder stands, when the hub does not hold it yet (#593). */
enum class ArchiveState { Waiting, Refused, NoStorage }

/** What the indicator shows: Runs waiting, what stops sending if anything, Runs the hub refused, and the newest Archive unless it is backed up. */
data class SyncStatus(
    val waiting: Int,
    val problem: SyncProblem?,
    val setAside: Int,
    val hint: String? = null,
    val archive: ArchiveState? = null,
)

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
 *
 * After the summaries, each Run's detail file goes up too (#566, [details]): a Run is waiting for it until
 * the hub stores the file at the Run's current last-changed time, so an edit (which moves that time)
 * sends it again and a failed upload simply stays waiting for the next attempt. The time acknowledged is
 * the one the upload began with, so an edit made while it was in flight leaves the Run waiting.
 *
 * Last, the newest monthly Archive goes up in chunks (#565, [archives]) unless the hub already stored or
 * refused that very file; an interrupted upload resumes at the next attempt.
 */
class HubSync(
    private val credentials: () -> HubCredentials?,
    private val records: suspend () -> List<HubRecord>,
    private val ledger: SyncLedger,
    private val transport: PushTransport,
    private val batchSize: Int = BATCH_SIZE,
    private val details: DetailSync? = null,
    private val archives: ArchiveSync? = null,
    private val now: () -> Long = System::currentTimeMillis,
    private val zone: ZoneId = ZoneId.systemDefault(),
) {
    private val running = Mutex()
    private val ledgerLock = Mutex()
    private val finishedRuns = MutableStateFlow(0)

    /** Counts finished runs, so a screen can read [status] again after one ends in the background. */
    val runs: StateFlow<Int> = finishedRuns

    /** What this attempt met, for the streak of failed attempts ([RetryStreak]); only [run] touches it, one at a time. */
    private var progressed = false
    private var retryReason: String? = null

    suspend fun run(): SyncRun = running.withLock {
        progressed = false
        retryReason = null
        try {
            push().also(::recordAttempt)
        } finally {
            finishedRuns.update { it + 1 }
        }
    }

    /**
     * Keeps the streak of failed attempts: an attempt that ended in "try again later" because the hub or the network
     * failed adds to it; one that got something acknowledged, or finished, clears it. One that only ran out of time,
     * or stopped for another reason, leaves it as it was. Never changes what the next attempt does.
     */
    /**
     * Something was acknowledged: the hub is taking backups, so the streak ends now, not when the attempt does. An
     * attempt cancelled after this point (the network went) throws past [recordAttempt], and with no network no later
     * attempt could clear it.
     */
    private fun markProgress() {
        progressed = true
        if (ledger.retryStreak() != null) ledger.saveRetryStreak(null)
    }

    private fun recordAttempt(result: SyncRun) {
        val reason = retryReason
        when {
            result == SyncRun.Done || progressed -> if (ledger.retryStreak() != null) ledger.saveRetryStreak(null)
            result == SyncRun.RetryLater && reason != null -> ledger.saveRetryStreak(ledger.retryStreak().afterRetryLater(reason, now()))
        }
    }

    private suspend fun push(): SyncRun {
        val hub = credentials() ?: return SyncRun.NotSetUp
        if (ledger.problem() == SyncProblem.SignInFailed.name to fingerprint(hub)) return SyncRun.SignInFailed
        ownedBy(hub)
        val summaries = pushSummaries(hub)
        if (summaries != SyncRun.Done) return summaries
        // One deadline for both: what the detail files leave goes to the Archive, and what neither finishes goes at the next attempt.
        val stopAt = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(details?.deadlineMillis ?: DetailSync.DEADLINE_MILLIS)
        val detailRun = pushDetails(hub, stopAt)
        return if (detailRun == SyncRun.Done) pushArchive(hub, stopAt) else detailRun
    }

    private suspend fun pushSummaries(hub: HubCredentials): SyncRun {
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
                retryReason = NO_CONNECTION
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
                    if (acks.isEmpty()) { retryReason = UNEXPECTED_REPLY; return SyncRun.RetryLater }
                    if (!fromSavedHub(hub) { ledger.acknowledge(acks) }) return SyncRun.RetryLater
                    markProgress()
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
                PushReply.RetryLater -> { retryReason = retryReasonFor(reply.status); return SyncRun.RetryLater }
            }
        }
    }

    /**
     * Uploads the detail file of every finished Run the hub does not hold at its current last-changed time,
     * newest first, until [DetailSync.deadlineMillis] is spent. A hub or network that is not answering
     * ends the attempt with the rest still waiting; a Run that alone goes wrong is skipped, and the others go on.
     */
    private suspend fun pushDetails(hub: HubCredentials, stopAt: Long): SyncRun {
        val sync = details ?: return SyncRun.Done
        for (record in waitingDetails().sortedByDescending { it.lastChanged }) {
            if (System.nanoTime() >= stopAt) return SyncRun.RetryLater
            val outcome = try {
                val payload = sync.source.open(record)
                if (payload == null) null else payload.use { sync.uploader.upload(hub, record.id, it, stopAt) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                DetailOutcome.RunFailed // a file that cannot be made or read costs this Run only
            }
            when (outcome) {
                null, DetailOutcome.RunFailed -> Unit
                DetailOutcome.Stored -> {
                    if (!fromSavedHub(hub) { ledger.acknowledgeDetail(record.id.lowercase(), record.lastChanged) }) return SyncRun.RetryLater
                    markProgress()
                }
                DetailOutcome.Refused ->
                    if (!fromSavedHub(hub) { ledger.putDetailAside(record.id.lowercase(), record.lastChanged) }) return SyncRun.RetryLater
                DetailOutcome.RetryLater -> { noteUploadRetry(sync.uploader.lastRetryReason, stopAt); return SyncRun.RetryLater }
                DetailOutcome.SignInFailed -> return stop(SyncProblem.SignInFailed, hub, SyncRun.SignInFailed)
                DetailOutcome.HubTooOld -> return stop(SyncProblem.HubTooOld, hub, SyncRun.HubTooOld)
            }
        }
        return SyncRun.Done
    }

    /**
     * Uploads the newest Archive the hub has not stored or refused (#565), in chunks, resuming what an earlier
     * attempt left. Anything that goes wrong reading the folder or the file costs only this upload: it is tried
     * again at the next attempt, and never stops the sync.
     */
    private suspend fun pushArchive(hub: HubCredentials, stopAt: Long): SyncRun {
        val sync = archives ?: return SyncRun.Done
        var size = 0L
        val file = try {
            val latest = sync.source.latest() ?: return SyncRun.Done
            if (latest.name in ledger.archiveAcked() || latest.name in ledger.archiveSetAside()) return SyncRun.Done
            latest
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return SyncRun.Done
        }
        if (System.nanoTime() >= stopAt) return SyncRun.RetryLater
        val outcome = try {
            val payload = sync.source.open(file, stopAt)
            if (payload != null && ledger.archiveShortOfStorage() != null) ledger.saveArchiveShortOfStorage(null)
            if (payload == null) null else payload.use { size = it.size; sync.uploader.upload(hub, file.month, it, stopAt) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: StagingUnfinished) {
            return SyncRun.RetryLater // the copy so far is kept; the next attempt carries on
        } catch (e: NotEnoughStorage) {
            ledger.saveArchiveShortOfStorage(file.name) // the backup line says so (#594); tried again next time
            return SyncRun.Done
        } catch (e: Exception) {
            DetailOutcome.RunFailed
        }
        return when (outcome) {
            null, DetailOutcome.RunFailed -> SyncRun.Done
            DetailOutcome.Stored -> {
                val saved = fromSavedHub(hub) { ledger.acknowledgeArchive(file.name, size) }
                if (saved) markProgress()
                runCatching { sync.source.done(file) }
                if (saved) SyncRun.Done else SyncRun.RetryLater
            }
            DetailOutcome.Refused -> {
                val saved = fromSavedHub(hub) { ledger.putArchiveAside(file.name, size) }
                runCatching { sync.source.done(file) }
                if (saved) SyncRun.Done else SyncRun.RetryLater
            }
            DetailOutcome.RetryLater -> { noteUploadRetry(sync.uploader.lastRetryReason, stopAt); SyncRun.RetryLater }
            DetailOutcome.SignInFailed -> stop(SyncProblem.SignInFailed, hub, SyncRun.SignInFailed)
            DetailOutcome.HubTooOld -> stop(SyncProblem.HubTooOld, hub, SyncRun.HubTooOld)
        }
    }

    /** An upload that ended in "try again later" is the hub's fault unless the attempt's own time was up. */
    private fun noteUploadRetry(reason: String?, stopAt: Long) {
        if (System.nanoTime() < stopAt) retryReason = reason ?: UNEXPECTED_REPLY
    }

    /** The finished Runs whose detail file the hub neither holds nor refused at their current last-changed time. */
    private suspend fun waitingDetails(): List<HubRecord> {
        val acked = ledger.detailAcked()
        val aside = ledger.detailSetAside()
        return newestPerRun(records()).filter { record ->
            val id = record.id.lowercase()
            !record.deleted && acked[id] != record.lastChanged && aside[id] != record.lastChanged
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
        val detailAcked = ledger.detailAcked()
        val detailAside = ledger.detailSetAside()
        fun HubRecord.summaryWaiting() = acked[id.lowercase()] != lastChanged && aside[id.lowercase()] != lastChanged
        fun HubRecord.summaryRefused() = aside[id.lowercase()] == lastChanged && acked[id.lowercase()] != lastChanged
        fun HubRecord.detailWaiting() = details != null && !deleted && detailAcked[id.lowercase()] != lastChanged && detailAside[id.lowercase()] != lastChanged
        fun HubRecord.detailRefused() = details != null && !deleted && detailAside[id.lowercase()] == lastChanged && detailAcked[id.lowercase()] != lastChanged
        val setAside = all.count { it.summaryRefused() || it.detailRefused() }
        val waiting = all.count { it.summaryWaiting() || it.detailWaiting() }
        val archive = archiveState()
        val hub = saved ?: return SyncStatus(waiting, SyncProblem.NotSetUp, setAside, archive = archive)
        val hint = failingHint(ledger.retryStreak(), now(), zone)
        val (name, with) = ledger.problem() ?: return SyncStatus(waiting, null, setAside, hint, archive)
        val problem = SyncProblem.entries.firstOrNull { it.name == name }?.takeIf { with == fingerprint(hub) }
        return SyncStatus(waiting, problem, setAside, hint.takeIf { problem == null }, archive)
    }

    /**
     * The newest Archive in the backup folder, unless the hub stored it (#593): refused, short of storage to copy
     * (#594), or else waiting. Nothing when Archives are not sent, no folder is chosen, or the folder cannot be read.
     */
    private suspend fun archiveState(): ArchiveState? {
        val sync = archives ?: return null
        val latest = try {
            sync.source.latest()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        } ?: return null
        return when (latest.name) {
            in ledger.archiveAcked() -> null
            in ledger.archiveSetAside() -> ArchiveState.Refused
            ledger.archiveShortOfStorage() -> ArchiveState.NoStorage
            else -> ArchiveState.Waiting
        }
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
 * The indicator's line: "All backed up ✓" when nothing waits, else "N Runs waiting" (with "and the Archive" when
 * the newest Archive waits too, #593); Runs the hub refused follow, then an Archive the hub refused or one the
 * phone has no room to copy (#594), and a problem leads. When the hub keeps failing ([failingHint]) its hint closes
 * the text on a line of its own.
 */
fun syncStatusText(status: SyncStatus): String {
    val runs = status.waiting.takeIf { it > 0 }?.let { "$it ${if (it == 1) "Run" else "Runs"}" }
    val waiting = when {
        status.archive == ArchiveState.Waiting -> if (runs == null) "Archive waiting" else "$runs and the Archive waiting"
        else -> runs?.let { "$it waiting" }
    }
    val refused = status.setAside.takeIf { it > 0 }?.let { "$it ${if (it == 1) "Run" else "Runs"} the hub refused" }
    val archive = when (status.archive) {
        ArchiveState.Refused -> "The hub refused the Archive"
        ArchiveState.NoStorage -> "Not enough storage to back up the Archive"
        ArchiveState.Waiting, null -> null
    }
    val details = listOfNotNull(waiting, refused, archive).joinToString(" · ").ifEmpty { null }
    val problem = when (status.problem) {
        null -> return listOfNotNull(details ?: "All backed up ✓".takeIf { status.hint == null }, status.hint).joinToString("\n")
        SyncProblem.NotSetUp -> "Hub backup off: add the hub below"
        SyncProblem.SignInFailed -> "Backup paused: hub sign-in failed"
        SyncProblem.HubTooOld -> "Backup paused: update the hub"
        SyncProblem.Refused -> "Backup paused: the hub refused a Run"
    }
    return if (details == null) problem else "$problem · $details"
}

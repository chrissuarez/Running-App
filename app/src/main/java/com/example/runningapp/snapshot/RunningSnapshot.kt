package com.example.runningapp.snapshot

import com.example.runningapp.training.ScoredRun
import com.example.runningapp.training.progressCurve
import com.google.gson.stream.JsonWriter
import java.io.StringWriter
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * The Running snapshot the Gym app reads (Running-App#563, contract chrissuarez/stronger#15, format
 * version 1): daily Fatigue over a window of days and the Runs that ended in it.
 *
 * Pure, so the shape is pinned by unit tests against the contract's own schema. The window is a
 * parameter because the same builder serves the 180-day snapshot and the full-history export (#568).
 */
const val SNAPSHOT_FORMAT_VERSION = 1

/** The Gym app's window: 180 days, the last one today. */
const val SNAPSHOT_DAYS = 180L

/**
 * One finished, non-deleted Run as the snapshot sees it. [effortScore] is null when the Run recorded
 * no heart rate — never 0.
 */
data class SnapshotRun(
    val runId: String,
    val startedAtMillis: Long,
    val endedAtMillis: Long,
    val effortScore: Int?,
    val isWalk: Boolean,
    val ranAtUtcOffsetSeconds: Int? = null,
    /** The length the app shows for the Run (its recorded clock, pauses included), in seconds. */
    val durationSeconds: Long,
)

/**
 * A session shorter than this is not a Run for anything the Gym app reads (#572): test taps and
 * fragments. 600 s itself is kept. Nothing is deleted; the session stays in the app's own history.
 */
const val SNAPSHOT_MIN_RUN_SECONDS = 600L

/** The first day of the [SNAPSHOT_DAYS]-day window ending on [today]. */
fun snapshotWindowStart(today: LocalDate): LocalDate = today.minusDays(SNAPSHOT_DAYS - 1)

/**
 * The snapshot JSON for every day from [from] to [through], both included.
 *
 * Fatigue is the app's own curve ([progressCurve]) built over the whole of history, so the first day
 * of the window carries the training before it. A day before the runner's first scored Run is 0.
 * [runs] are every finished Run in history; the snapshot keeps those that ended inside the window
 * and lasted at least [SNAPSHOT_MIN_RUN_SECONDS]. Fatigue still reads every one of them.
 */
fun buildRunningSnapshot(
    runs: List<SnapshotRun>,
    from: LocalDate,
    through: LocalDate,
    zone: ZoneId,
    generatedAt: Instant,
): String {
    require(!from.isAfter(through)) { "the window $from..$through is empty" }
    val scored = runs.mapNotNull { run ->
        run.effortScore?.let {
            ScoredRun(run.startedAtMillis, it, run.isWalk, run.ranAtUtcOffsetSeconds)
        }
    }
    val fatigueByDay = progressCurve(scored, through = through, zone = zone)
        .associate { it.date to it.fatigue }
    val inWindow = runs
        .filter { it.durationSeconds >= SNAPSHOT_MIN_RUN_SECONDS }
        .filter { run ->
            val endedOn = Instant.ofEpochMilli(run.endedAtMillis).atZone(zone).toLocalDate()
            !endedOn.isBefore(from) && !endedOn.isAfter(through)
        }
        .sortedBy { it.endedAtMillis }

    val out = StringWriter()
    JsonWriter(out).use { json ->
        json.serializeNulls = true
        json.beginObject()
        json.name("formatVersion").value(SNAPSHOT_FORMAT_VERSION.toLong())
        json.name("generatedAt").value(utc(generatedAt))
        json.name("fatigue").beginArray()
        var day = from
        while (!day.isAfter(through)) {
            json.beginObject()
            json.name("date").value(day.toString())
            json.name("value").value(fatigueByDay[day] ?: 0.0)
            json.endObject()
            day = day.plusDays(1)
        }
        json.endArray()
        json.name("runs").beginArray()
        inWindow.forEach { run ->
            json.beginObject()
            json.name("runId").value(run.runId)
            json.name("endTime").value(utc(Instant.ofEpochMilli(run.endedAtMillis)))
            json.name("effortScore")
            if (run.effortScore == null) json.nullValue() else json.value(run.effortScore.toLong())
            json.name("walk").value(run.isWalk)
            json.name("durationSeconds").value(run.durationSeconds)
            json.endObject()
        }
        json.endArray()
        json.endObject()
    }
    return out.toString()
}

/** An instant in UTC ending in Z, as the contract's pattern wants it. */
private fun utc(instant: Instant): String = DateTimeFormatter.ISO_INSTANT.format(instant)

/** The snapshot's view of one stored finished Run. */
fun com.example.runningapp.data.SnapshotRunProjection.toSnapshotRun() = SnapshotRun(
    runId = runId,
    startedAtMillis = startTime,
    endedAtMillis = endTime,
    effortScore = effortScore,
    isWalk = isWalk,
    ranAtUtcOffsetSeconds = ranAtUtcOffsetSeconds,
    durationSeconds = durationSeconds,
)

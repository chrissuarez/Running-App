package com.example.runningapp.snapshot

import com.example.runningapp.ranOn
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * The one-off full-history export for the laptop backtest (Running-App#568): the same contract
 * snapshot as the Gym app's, but with a Fatigue entry for every day from the first Run through
 * today instead of the last 180. Fatigue is the app's own curve, as everywhere.
 *
 * An empty history still exports one day (today), because the contract wants at least one entry.
 */
fun buildFullHistoryExport(
    runs: List<SnapshotRun>,
    today: LocalDate,
    zone: ZoneId,
    generatedAt: Instant,
): String {
    // The snapshot's run filter reads start and end in the phone's zone; Fatigue places a Run on the
    // day it was recorded in. Start from whichever is earlier so neither drops the first day.
    val firstDay = runs
        .flatMap { run ->
            listOf(
                Instant.ofEpochMilli(run.startedAtMillis).atZone(zone).toLocalDate(),
                Instant.ofEpochMilli(run.endedAtMillis).atZone(zone).toLocalDate(),
                ranOn(run.startedAtMillis, run.ranAtUtcOffsetSeconds, zone),
            )
        }
        .minOrNull()
        ?.takeIf { !it.isAfter(today) }
        ?: today
    return buildRunningSnapshot(runs, from = firstDay, through = today, zone = zone, generatedAt = generatedAt)
}

/** `running-history-YYYYMMDD-HHmm.json`, in the phone's local time. */
fun historyExportFileName(now: Instant, zone: ZoneId): String =
    "running-history-" + DateTimeFormatter.ofPattern("yyyyMMdd-HHmm").format(now.atZone(zone)) + ".json"

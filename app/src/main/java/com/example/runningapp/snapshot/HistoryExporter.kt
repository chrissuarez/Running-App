package com.example.runningapp.snapshot

import java.time.Instant
import java.time.ZoneId

/** Where a finished export file goes. Writes the whole file or throws, leaving nothing behind. Returns the name the file was actually saved under (the phone may number it). */
interface HistoryFileSink {
    suspend fun save(fileName: String, contents: ByteArray): String
}

sealed interface HistoryExportOutcome {
    data class Saved(val fileName: String) : HistoryExportOutcome
    data class Failed(val reason: String) : HistoryExportOutcome
}

/**
 * Builds the full-history JSON completely in memory, then hands it to the [sink] in one piece, so a
 * failure while building never touches the sink and a failure while saving is the sink's to clean up.
 */
class HistoryExporter(
    private val loadRuns: suspend () -> List<SnapshotRun>,
    private val sink: HistoryFileSink,
    private val clock: () -> Instant = Instant::now,
    private val zone: () -> ZoneId = ZoneId::systemDefault,
) {
    suspend fun export(): HistoryExportOutcome {
        val now = clock()
        val z = zone()
        return try {
            val json = buildFullHistoryExport(loadRuns(), now.atZone(z).toLocalDate(), z, now)
            val name = historyExportFileName(now, z)
            val saved = sink.save(name, json.toByteArray(Charsets.UTF_8))
            HistoryExportOutcome.Saved(saved)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            HistoryExportOutcome.Failed(e.message ?: e.javaClass.simpleName)
        }
    }
}

/** The text the Prefs row shows once an export has finished. */
fun historyExportMessage(outcome: HistoryExportOutcome): String = when (outcome) {
    is HistoryExportOutcome.Saved -> "Saved ${outcome.fileName} to Downloads"
    is HistoryExportOutcome.Failed -> "Export failed, nothing saved: ${outcome.reason}"
}

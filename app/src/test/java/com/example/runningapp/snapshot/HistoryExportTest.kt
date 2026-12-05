package com.example.runningapp.snapshot

import com.google.gson.JsonParser
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import stronger.runningcontract.RunningSnapshotContract
import stronger.runningcontract.SnapshotCheck
import stronger.runningcontract.Variant
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

class HistoryExportTest {
    private val zone = ZoneId.of("Europe/London")
    private val today = LocalDate.of(2026, 12, 5)
    private val now = Instant.parse("2026-12-05T09:30:00Z")

    private fun run(id: Int, day: LocalDate, score: Int?, walk: Boolean = false): SnapshotRun {
        val start = day.atTime(8, 0).atZone(zone).toInstant().toEpochMilli()
        return SnapshotRun("00000000-0000-4000-8000-%012d".format(id), start, start + 45 * 60_000L, score, walk, durationSeconds = 45 * 60L)
    }

    private fun assertFullHistoryValid(json: String) {
        val check = RunningSnapshotContract.check(json, Variant.FullHistory)
        if (check !is SnapshotCheck.Valid) fail("not valid: $check")
    }

    @Test
    fun `the export covers every day from the first Run to today and validates`() {
        val runs = listOf(
            run(1, today.minusDays(400), 80),
            run(2, today.minusDays(200), null),
            run(3, today.minusDays(1), 40, walk = true),
        )
        val json = buildFullHistoryExport(runs, today, zone, now)
        assertFullHistoryValid(json)
        val root = JsonParser.parseString(json).asJsonObject
        val fatigue = root.getAsJsonArray("fatigue")
        assertEquals(401, fatigue.size())
        assertEquals(today.minusDays(400).toString(), fatigue[0].asJsonObject["date"].asString)
        assertEquals(today.toString(), fatigue[400].asJsonObject["date"].asString)
        // The window is longer than 180 days, so the 180-day rule must not hold.
        assertTrue(RunningSnapshotContract.check(json, Variant.Window180) is SnapshotCheck.Invalid)
    }

    @Test
    fun `Walk flag and null Effort Score are preserved, every Run is kept`() {
        val runs = listOf(run(1, today.minusDays(300), null), run(2, today.minusDays(2), 55, walk = true))
        val rs = JsonParser.parseString(buildFullHistoryExport(runs, today, zone, now))
            .asJsonObject.getAsJsonArray("runs").map { it.asJsonObject }
        assertEquals(2, rs.size)
        assertTrue(rs[0]["effortScore"].isJsonNull)
        assertEquals(false, rs[0]["walk"].asBoolean)
        assertEquals(55, rs[1]["effortScore"].asInt)
        assertEquals(true, rs[1]["walk"].asBoolean)
    }

    @Test
    fun `Fatigue matches the 180-day snapshot on the days they share`() {
        val runs = listOf(run(1, today.minusDays(300), 90), run(2, today.minusDays(20), 60))
        val full = JsonParser.parseString(buildFullHistoryExport(runs, today, zone, now)).asJsonObject
        val window = JsonParser.parseString(
            buildRunningSnapshot(runs, snapshotWindowStart(today), today, zone, now)
        ).asJsonObject
        val fullByDay = full.getAsJsonArray("fatigue").associate { it.asJsonObject["date"].asString to it.asJsonObject["value"].asDouble }
        window.getAsJsonArray("fatigue").forEach {
            assertEquals(fullByDay[it.asJsonObject["date"].asString]!!, it.asJsonObject["value"].asDouble, 1e-9)
        }
    }

    @Test
    fun `an empty history exports today alone and still validates`() {
        val json = buildFullHistoryExport(emptyList(), today, zone, now)
        assertFullHistoryValid(json)
        assertEquals(1, JsonParser.parseString(json).asJsonObject.getAsJsonArray("fatigue").size())
    }

    @Test
    fun `a Run on the first day only still validates`() {
        assertFullHistoryValid(buildFullHistoryExport(listOf(run(1, today, 70)), today, zone, now))
    }

    @Test
    fun `the file name is local time to the minute`() {
        assertEquals("running-history-20261205-0930.json", historyExportFileName(now, zone))
        assertEquals("running-history-20261205-1030.json", historyExportFileName(now, ZoneId.of("Europe/Paris")))
    }

    private class FakeSink(var failWith: Exception? = null, val renameTo: String? = null) : HistoryFileSink {
        var saved: Pair<String, ByteArray>? = null
        override suspend fun save(fileName: String, contents: ByteArray): String {
            failWith?.let { throw it }
            saved = fileName to contents
            return renameTo ?: fileName
        }
    }

    private fun exporter(sink: HistoryFileSink, load: suspend () -> List<SnapshotRun>) =
        HistoryExporter(load, sink, clock = { now }, zone = { zone })

    @Test
    fun `the exporter saves a valid file under the stamped name and says so`() = runBlocking {
        val sink = FakeSink()
        val outcome = exporter(sink) { listOf(run(1, today.minusDays(30), 70)) }.export()
        assertEquals(HistoryExportOutcome.Saved("running-history-20261205-0930.json"), outcome)
        assertEquals("Saved running-history-20261205-0930.json to Downloads", historyExportMessage(outcome))
        assertFullHistoryValid(sink.saved!!.second.toString(Charsets.UTF_8))
    }

    @Test
    fun `a failure while reading never reaches the sink`() = runBlocking {
        val sink = FakeSink()
        val outcome = exporter(sink) { error("database busy") }.export()
        assertTrue(outcome is HistoryExportOutcome.Failed)
        assertNull(sink.saved)
        assertTrue(historyExportMessage(outcome).contains("database busy"))
    }

    @Test
    fun `a failure while saving is reported`() = runBlocking {
        val outcome = exporter(FakeSink(java.io.IOException("disk full"))) { emptyList() }.export()
        assertEquals(HistoryExportOutcome.Failed("disk full"), outcome)
    }

    @Test
    fun `the outcome names the file the sink really saved`() = runBlocking {
        val sink = FakeSink(renameTo = "running-history-20261205-0930 (1).json")
        val outcome = exporter(sink) { emptyList() }.export()
        assertEquals(HistoryExportOutcome.Saved("running-history-20261205-0930 (1).json"), outcome)
    }

    @Test
    fun `a Run recorded a day earlier than the phone zone keeps its first day`() {
        val la = ZoneId.of("America/Los_Angeles")
        // 1 Dec 23:30 in UTC-8 is 2 Dec 07:30 UTC; the export zone is UTC.
        val start = java.time.ZonedDateTime.of(2026, 12, 1, 23, 30, 0, 0, la).toInstant().toEpochMilli()
        val r = SnapshotRun("00000000-0000-4000-8000-000000000001", start, start + 45 * 60_000L, 70, false,
            ranAtUtcOffsetSeconds = -8 * 3600, durationSeconds = 45 * 60L)
        val json = buildFullHistoryExport(listOf(r), today, ZoneId.of("UTC"), now)
        val first = JsonParser.parseString(json).asJsonObject.getAsJsonArray("fatigue")[0].asJsonObject["date"].asString
        assertEquals("2026-12-01", first)
    }

    @Test
    fun `the export leaves out sessions under 600 seconds and sends each Run's length`() {
        fun r(id: Int, secs: Long): SnapshotRun {
            val start = today.minusDays(id.toLong()).atTime(8, 0).atZone(zone).toInstant().toEpochMilli()
            return SnapshotRun("00000000-0000-4000-8000-%012d".format(id), start, start + secs * 1_000L, 50, false, durationSeconds = secs)
        }
        val json = buildFullHistoryExport(listOf(r(3, 599), r(2, 600), r(1, 3_000)), today, zone, now)
        assertFullHistoryValid(json)
        val runs = JsonParser.parseString(json).asJsonObject.getAsJsonArray("runs").map { it.asJsonObject }
        assertEquals(listOf(600L, 3_000L), runs.map { it["durationSeconds"].asLong })
    }
}

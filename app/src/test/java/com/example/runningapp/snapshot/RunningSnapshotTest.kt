package com.example.runningapp.snapshot

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import stronger.runningcontract.RunningSnapshotContract
import stronger.runningcontract.SnapshotCheck
import stronger.runningcontract.Variant
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

class RunningSnapshotTest {
    private val zone = ZoneId.of("Europe/London")
    private val today = LocalDate.of(2026, 12, 5)
    private val now = Instant.parse("2026-12-05T09:30:00Z")

    private fun run(
        id: Int,
        day: LocalDate,
        score: Int?,
        walk: Boolean = false,
        durationSeconds: Long = 45 * 60L,
    ): SnapshotRun {
        val start = day.atTime(8, 0).atZone(zone).toInstant().toEpochMilli()
        return SnapshotRun(
            runId = "00000000-0000-4000-8000-%012d".format(id),
            startedAtMillis = start,
            endedAtMillis = start + durationSeconds * 1_000L,
            effortScore = score,
            isWalk = walk,
            durationSeconds = durationSeconds,
        )
    }

    private fun snapshot(runs: List<SnapshotRun>, from: LocalDate = snapshotWindowStart(today)) =
        buildRunningSnapshot(runs, from = from, through = today, zone = zone, generatedAt = now)

    private fun parse(json: String): JsonObject = JsonParser.parseString(json).asJsonObject

    private fun fatigueOn(json: String, day: LocalDate): Double =
        parse(json).getAsJsonArray("fatigue").map { it.asJsonObject }
            .single { it["date"].asString == day.toString() }["value"].asDouble

    private fun assertValid(json: String, variant: Variant = Variant.Window180) {
        val check = RunningSnapshotContract.check(json, variant)
        if (check !is SnapshotCheck.Valid) fail("not valid against the contract: $check\n$json")
    }

    @Test
    fun `a snapshot of a normal history is valid against the contract`() {
        val runs = listOf(
            run(1, today.minusDays(200), 80),
            run(2, today.minusDays(10), 60),
            run(3, today.minusDays(3), null),
            run(4, today.minusDays(1), 40, walk = true),
        )
        assertValid(snapshot(runs))
    }

    @Test
    fun `an empty history is 180 Fatigue days and no Runs, and valid`() {
        val json = snapshot(emptyList())
        assertValid(json)
        val root = parse(json)
        assertEquals(180, root.getAsJsonArray("fatigue").size())
        assertTrue(root.getAsJsonArray("runs").isEmpty)
        assertTrue(root.getAsJsonArray("fatigue").all { it.asJsonObject["value"].asDouble == 0.0 })
    }

    @Test
    fun `there are 180 consecutive daily entries ending today`() {
        val fatigue = parse(snapshot(listOf(run(1, today.minusDays(5), 50)))).getAsJsonArray("fatigue")
        assertEquals(180, fatigue.size())
        assertEquals(today.minusDays(179).toString(), fatigue.first().asJsonObject["date"].asString)
        assertEquals(today.toString(), fatigue.last().asJsonObject["date"].asString)
    }

    @Test
    fun `the header names format version 1 and when it was built, in UTC`() {
        val root = parse(snapshot(emptyList()))
        assertEquals(1, root["formatVersion"].asInt)
        assertEquals("2026-12-05T09:30:00Z", root["generatedAt"].asString)
    }

    @Test
    fun `a Run with no heart rate has a null Effort Score, not 0`() {
        val json = snapshot(listOf(run(1, today.minusDays(2), null)))
        assertValid(json)
        val r = parse(json).getAsJsonArray("runs").single().asJsonObject
        assertTrue(r.has("effortScore"))
        assertTrue(r["effortScore"].isJsonNull)
        assertEquals("00000000-0000-4000-8000-000000000001", r["runId"].asString)
        assertFalse(r["walk"].asBoolean)
    }

    @Test
    fun `only Runs that ended in the window are listed, oldest first`() {
        val json = snapshot(
            listOf(
                run(3, today.minusDays(1), 30),
                run(1, today.minusDays(200), 80),
                run(2, today.minusDays(100), 50),
            ),
        )
        val ids = parse(json).getAsJsonArray("runs").map { it.asJsonObject["runId"].asString.takeLast(1) }
        assertEquals(listOf("2", "3"), ids)
    }

    @Test
    fun `Fatigue carries training from before the window`() {
        val json = snapshot(listOf(run(1, snapshotWindowStart(today).minusDays(1), 100)))
        assertTrue(fatigueOn(json, snapshotWindowStart(today)) > 0.0)
    }

    @Test
    fun `marking a Run a Walk lowers the Fatigue of every day after it`() {
        val day = today.minusDays(20)
        val asRun = snapshot(listOf(run(1, day, 100)))
        val asWalk = snapshot(listOf(run(1, day, 100, walk = true)))
        assertEquals(fatigueOn(asRun, day.minusDays(1)), fatigueOn(asWalk, day.minusDays(1)), 0.0)
        assertTrue(fatigueOn(asWalk, day) < fatigueOn(asRun, day))
        assertTrue(fatigueOn(asWalk, today) < fatigueOn(asRun, today))
        val walkFlag = parse(asWalk).getAsJsonArray("runs").single().asJsonObject["walk"].asBoolean
        assertTrue(walkFlag)
    }

    @Test
    fun `the day range is a parameter, so a full-history export is valid too`() {
        val first = today.minusDays(400)
        val json = snapshot(listOf(run(1, first, 70), run(2, today, 20)), from = first)
        assertValid(json, Variant.FullHistory)
        assertEquals(401, parse(json).getAsJsonArray("fatigue").size())
        assertEquals(2, parse(json).getAsJsonArray("runs").size())
    }

    private fun sentIds(json: String): List<String> =
        parse(json).getAsJsonArray("runs").map { it.asJsonObject["runId"].asString }

    @Test
    fun `a session of 599 seconds is not a Run but 600 seconds is`() {
        val short = run(1, today.minusDays(3), 50, durationSeconds = 599)
        val exact = run(2, today.minusDays(2), 50, durationSeconds = 600)
        val json = snapshot(listOf(short, exact))
        assertValid(json)
        assertEquals(listOf(exact.runId), sentIds(json))
    }

    @Test
    fun `every Run sent carries its length in seconds`() {
        val json = snapshot(listOf(run(1, today.minusDays(3), 50, durationSeconds = 2_700), run(2, today.minusDays(1), null, durationSeconds = 600)))
        assertValid(json)
        val runs = parse(json).getAsJsonArray("runs").map { it.asJsonObject }
        assertEquals(listOf(2_700L, 600L), runs.map { it["durationSeconds"].asLong })
    }

    @Test
    fun `a left-out session still counts in Fatigue`() {
        val real = run(1, today.minusDays(3), 80)
        val short = run(2, today.minusDays(2), 90, durationSeconds = 120)
        val withShort = fatigueOn(snapshot(listOf(real, short)), today)
        val without = fatigueOn(snapshot(listOf(real)), today)
        assertTrue("the short session's Score still feeds the app's own Fatigue", withShort > without)
    }
}

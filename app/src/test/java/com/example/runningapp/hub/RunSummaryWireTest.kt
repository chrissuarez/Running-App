package com.example.runningapp.hub

import com.example.runningapp.data.RunTombstone
import com.example.runningapp.data.RunnerSession
import com.google.gson.JsonParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.time.ZoneOffset

class RunSummaryWireTest {
    /** The RunSummary fields in stronger docs/hub-sync-v1.md; the hub refuses a batch with one missing or extra. */
    private val hubFields = listOf(
        "date", "utc_offset_seconds", "start_time", "end_time", "distance_km", "duration_seconds",
        "moving_time_seconds", "effort_score", "walk", "avg_bpm", "max_bpm", "target_zone", "zone1_seconds",
        "zone2_seconds", "zone3_seconds", "zone4_seconds", "zone5_seconds", "no_data_seconds", "run_mode",
        "run_walk_mode", "walk_breaks_count", "perceived_effort", "note", "start_latitude", "start_longitude",
        "weather_temp_c", "weather_feels_like_c", "weather_humidity_percent", "weather_wind_speed_kmh",
        "weather_condition_code", "banded_on_max_hr", "banded_on_resting_hr", "stage_id", "workout_id", "simulation",
    )

    private val run = RunnerSession(
        startTime = Instant.parse("2026-12-06T23:30:00Z").toEpochMilli(),
        endTime = Instant.parse("2026-12-07T00:10:00Z").toEpochMilli(),
        durationSeconds = 2400, distanceKm = 6.5, avgBpm = 140, maxBpm = 170, runMode = "outdoor",
        ranAtUtcOffsetSeconds = 3600, runId = "ABCDEF00-0000-4000-8000-000000000001", lastChanged = 1234L,
    )

    private fun sent(record: HubRecord) =
        JsonParser.parseString(pushBody(listOf(record))).asJsonObject

    @Test
    fun `a Run goes as a RunSummary with every hub field, nulls included`() {
        val body = sent(run.toHubRecord(ZoneOffset.UTC))
        assertEquals(FORMAT_VERSION, body.get("format_version").asInt)
        val record = body.getAsJsonArray("records")[0].asJsonObject
        assertEquals("RunSummary", record.get("type").asString)
        assertEquals(run.runId, record.get("id").asString)
        assertEquals("1970-01-01T00:00:01.234Z", record.get("last_changed").asString)
        val fields = record.getAsJsonObject("fields")
        assertEquals(hubFields.toSet(), fields.keySet())
        assertTrue(fields.get("effort_score").isJsonNull)
        // The day on the runner's own clock, not UTC's.
        assertEquals("2026-12-07", fields.get("date").asString)
        assertEquals("2400", fields.get("duration_seconds").toString())
        assertEquals("2026-12-06T23:30:00Z", fields.get("start_time").asString)
    }

    @Test
    fun `the app sends format version 5, the version that brought simulation`() {
        assertEquals(5, FORMAT_VERSION)
    }

    @Test
    fun `a Run sends its simulation mark, true for a test run and false for a real one`() {
        fun mark(r: RunnerSession) =
            sent(r.toHubRecord(ZoneOffset.UTC)).getAsJsonArray("records")[0].asJsonObject
                .getAsJsonObject("fields").get("simulation")
        assertEquals(false, mark(run).asBoolean)
        assertEquals(true, mark(run.copy(isSimulationRun = true)).asBoolean)
    }

    @Test
    fun `a tombstone keeps the simulation mark of the Run it replaces`() {
        val contents = com.google.gson.Gson().toJson(run.copy(isSimulationRun = true))
        val tomb = RunTombstone(runId = run.runId, sessionId = 1, startTime = 0, endTime = 0, lastChanged = 9, lastContents = contents)
        val fields = sent(tomb.toHubRecord(ZoneOffset.UTC)).getAsJsonArray("records")[0].asJsonObject.getAsJsonObject("fields")
        assertEquals(true, fields.get("simulation").asBoolean)
    }

    @Test
    fun `a tombstone whose contents cannot be read goes with no fields`() {
        val tomb = RunTombstone(runId = run.runId, sessionId = 1, startTime = 0, endTime = 0, lastChanged = 9, lastContents = "{not json")
        val record = sent(tomb.toHubRecord(ZoneOffset.UTC)).getAsJsonArray("records")[0].asJsonObject
        assertTrue(record.get("deleted").asBoolean)
        assertTrue(record.get("fields").isJsonNull)
    }

    @Test
    fun `replies are read as the Gym app reads them`() {
        assertEquals(PushReply.SignInFailed, readReply(HttpReply(302, null, "")))
        assertEquals(PushReply.SignInFailed, readReply(HttpReply(200, "text/html", "<html>login</html>")))
        assertEquals(PushReply.SignInFailed, readReply(HttpReply(403, "application/json", """{"error":"forbidden"}""")))
        assertEquals(PushReply.Refused("other app", "x"), readReply(HttpReply(403, "application/json", """{"error":"bad_record","message":"other app","record_id":"x"}""")))
        assertEquals(PushReply.HubTooOld, readReply(HttpReply(400, "application/json", """{"error":"format_version_too_new"}""")))
        assertEquals(PushReply.TooLarge, readReply(HttpReply(413, "application/json", """{"error":"too_large"}""")))
        assertEquals(PushReply.RetryLater, readReply(HttpReply(500, null, "")))
        assertEquals(PushReply.RetryLater, readReply(HttpReply(429, null, "")))
        assertEquals(PushReply.RetryLater, readReply(HttpReply(200, "application/json", "garbled")))
        val ack = readReply(HttpReply(200, "application/json", """{"acknowledged":[{"id":"a","last_changed":"2026-12-01T10:00:00Z"}]}"""))
        assertEquals(PushReply.Acknowledged(listOf("a" to Instant.parse("2026-12-01T10:00:00Z"))), ack)
    }

    @Test
    fun `an oversized batch with an HTML error page is too large, not a sign-in failure`() {
        assertEquals(PushReply.TooLarge, readReply(HttpReply(413, "text/html", "<html>Payload Too Large</html>")))
        assertEquals(PushReply.TooLarge, readReply(HttpReply(413, null, "<!DOCTYPE html><title>413</title>")))
    }

    @Test
    fun `a transient status with an HTML error page is retried, not read as a sign-in failure`() {
        for (status in listOf(408, 429, 500, 502, 503, 504)) {
            assertEquals(PushReply.RetryLater, readReply(HttpReply(status, "text/html", "<html>Bad gateway</html>")))
            assertEquals(PushReply.RetryLater, readReply(HttpReply(status, null, "<!DOCTYPE html><title>down</title>")))
        }
        assertEquals(PushReply.SignInFailed, readReply(HttpReply(401, "text/html", "<html>login</html>")))
        assertEquals(PushReply.SignInFailed, readReply(HttpReply(403, "text/html", "<html>denied</html>")))
    }

    @Test
    fun `credentials are read from the pasted Cloudflare lines`() {
        val secret = "ab12".repeat(16)
        val read = credentialsInput("hub.example.com/", "CF-Access-Client-Id: abc.access\nCF-Access-Client-Secret: $secret")
        assertEquals(CredentialsInput.Ok(HubCredentials("https://hub.example.com", "abc.access", secret)), read)
        assertTrue(credentialsInput("http://hub.example.com", "CF-Access-Client-Id: a\nCF-Access-Client-Secret: b") is CredentialsInput.Invalid)
        assertTrue(credentialsInput("https://hub.example.com", "CF-Access-Client-Id: a") is CredentialsInput.Invalid)
        assertNull((credentialsInput("", "") as? CredentialsInput.Ok))
    }
}

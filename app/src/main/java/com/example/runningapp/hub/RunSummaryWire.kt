package com.example.runningapp.hub

import com.example.runningapp.data.RunTombstone
import com.example.runningapp.data.RunnerSession
import com.example.runningapp.ranOn
import com.google.gson.Gson
import com.google.gson.GsonBuilder
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeParseException

/**
 * The push format version this app writes (stronger docs/hub-sync-v1.md). 5 is the version that
 * brought a Run summary's `simulation` mark (#586). A version 5 sender must send `simulation`, and the
 * hub must already take version 5, or it answers format_version_too_new (the app then waits and retries).
 */
const val FORMAT_VERSION = 5

/** The hub's record type for a Run. */
const val RUN_SUMMARY = "RunSummary"

/**
 * One Run as the hub is sent it: the Run's permanent id, its last-changed time (epoch millis UTC),
 * and its fields. A tombstone carries the deleted Run's last contents, or null [fields] when those
 * could not be read (the hub then keeps what it already has).
 */
data class HubRecord(val id: String, val lastChanged: Long, val deleted: Boolean, val fields: Map<String, Any?>?)

/** A Run in history as a Run summary. [zone] reads the day of a Run that never stamped its offset. */
fun RunnerSession.toHubRecord(zone: ZoneId): HubRecord =
    HubRecord(runId, lastChanged, deleted = false, fields = summaryFields(zone))

/** A deleted Run: a tombstone that still carries what the Run was, so the hub keeps its contents. */
fun RunTombstone.toHubRecord(zone: ZoneId): HubRecord {
    val run = try {
        Gson().fromJson(lastContents, RunnerSession::class.java)
    } catch (e: Exception) {
        null
    }
    val fields = try {
        run?.summaryFields(zone)
    } catch (e: Exception) {
        null // an old or damaged copy (a field Gson left null): the hub keeps the contents it has
    }
    return HubRecord(runId, lastChanged, deleted = true, fields = fields)
}

/** Every field of the hub's RunSummary type, in the docs' order; null where the Run has none. */
internal fun RunnerSession.summaryFields(zone: ZoneId): Map<String, Any?> = linkedMapOf(
    "date" to ranOn(startTime, ranAtUtcOffsetSeconds, zone).toString(),
    "utc_offset_seconds" to ranAtUtcOffsetSeconds,
    "start_time" to Instant.ofEpochMilli(startTime).toString(),
    "end_time" to Instant.ofEpochMilli(endTime).toString(),
    "distance_km" to distanceKm,
    "duration_seconds" to durationSeconds,
    "moving_time_seconds" to movingTimeSeconds,
    "effort_score" to effortScore,
    "walk" to isWalk,
    "avg_bpm" to avgBpm,
    "max_bpm" to maxBpm,
    "target_zone" to targetZone,
    "zone1_seconds" to zone1Seconds,
    "zone2_seconds" to zone2Seconds,
    "zone3_seconds" to zone3Seconds,
    "zone4_seconds" to zone4Seconds,
    "zone5_seconds" to zone5Seconds,
    "no_data_seconds" to noDataSeconds,
    // A Gson copy of an old row can hold null here despite the type: refuse it rather than send it.
    "run_mode" to ((runMode as String?) ?: error("no run mode")),
    "run_walk_mode" to isRunWalkMode,
    "walk_breaks_count" to walkBreaksCount,
    "perceived_effort" to perceivedEffort,
    "note" to sessionNote,
    "start_latitude" to startLatitude,
    "start_longitude" to startLongitude,
    "weather_temp_c" to weatherTempC,
    "weather_feels_like_c" to weatherFeelsLikeC,
    "weather_humidity_percent" to weatherHumidityPercent,
    "weather_wind_speed_kmh" to weatherWindSpeedKmh,
    "weather_condition_code" to weatherConditionCode,
    "banded_on_max_hr" to bandedOnMaxHr,
    "banded_on_resting_hr" to bandedOnRestingHr,
    "stage_id" to ranUnderStageId,
    "workout_id" to ranUnderWorkoutId,
    "simulation" to isSimulationRun,
)

private val wireGson: Gson = GsonBuilder().serializeNulls().disableHtmlEscaping().create()

/** One push request's body: the format version and [records]. Every optional field goes as JSON null. */
internal fun pushBody(records: List<HubRecord>): String = wireGson.toJson(
    linkedMapOf(
        "format_version" to FORMAT_VERSION,
        "records" to records.map {
            linkedMapOf(
                "type" to RUN_SUMMARY,
                "id" to it.id,
                "last_changed" to Instant.ofEpochMilli(it.lastChanged).toString(),
                "deleted" to it.deleted,
                "fields" to it.fields,
            )
        },
    ),
)

/** The hub's answer to one push: status, Content-Type and body as text (empty when none). */
data class HttpReply(val status: Int, val contentType: String?, val body: String)

/** What one push came to. */
sealed interface PushReply {
    /** The hub stored or skipped every record in the batch and acknowledged these (id, last changed). */
    data class Acknowledged(val acks: List<Pair<String, Instant>>) : PushReply

    /** Access or the hub refused the credentials: a 3xx, 401, an HTML page, or a 403 not naming a record. */
    data object SignInFailed : PushReply

    /** The hub does not know this app's format version yet. */
    data object HubTooOld : PushReply

    /** The hub refused the whole batch, storing nothing. [recordId] is the record it named, if any. */
    data class Refused(val message: String, val recordId: String?) : PushReply

    /** Over the hub's size cap (413): send fewer. */
    data object TooLarge : PushReply

    /** A fault that may pass (5xx, 408, 429, a garbled answer): try again later. */
    data object RetryLater : PushReply
}

/**
 * Sorts the hub's answer by the rules in docs/hub-sync-v1.md, as the Gym app does; a status with its own
 * handling (408, 429, 5xx, 413) is decided before the HTML-page check, which only means SignInFailed for a status nothing else claims.
 */
internal fun readReply(reply: HttpReply): PushReply {
    val html = reply.contentType?.contains("html", ignoreCase = true) == true ||
        reply.body.trimStart().startsWith("<")
    val status = reply.status
    // A proxy's 502 or 413 page is an outage or an oversized batch, not a sign-in refusal.
    if (status == 408 || status == 429 || status >= 500) return PushReply.RetryLater
    if (status == 413) return PushReply.TooLarge
    if (status in 300..399 || status == 401 || html) return PushReply.SignInFailed
    val json = try {
        JsonParser.parseString(reply.body).takeIf { it.isJsonObject }?.asJsonObject
    } catch (e: Exception) {
        null
    }
    if (status in 200..299) return json?.let(::acknowledged) ?: PushReply.RetryLater
    val error = json.text("error").orEmpty()
    val recordId = json.text("record_id")?.takeIf { error == "bad_record" && it.isNotBlank() }
    if (status == 403 && recordId == null) return PushReply.SignInFailed
    if (error == "format_version_too_new") return PushReply.HubTooOld
    val message = json.text("message")?.takeIf { it.isNotBlank() } ?: "HTTP $status"
    return PushReply.Refused(message, recordId)
}

private fun JsonObject?.text(name: String): String? =
    this?.get(name)?.takeIf { it.isJsonPrimitive }?.asString

private fun acknowledged(json: JsonObject): PushReply {
    val list = json.get("acknowledged")?.takeIf(JsonElement::isJsonArray)?.asJsonArray ?: return PushReply.RetryLater
    return try {
        PushReply.Acknowledged(
            list.map { element ->
                val ack = element.asJsonObject
                ack.get("id").asString to Instant.parse(ack.get("last_changed").asString)
            },
        )
    } catch (e: IllegalStateException) {
        PushReply.RetryLater
    } catch (e: NullPointerException) {
        PushReply.RetryLater
    } catch (e: UnsupportedOperationException) {
        PushReply.RetryLater
    } catch (e: DateTimeParseException) {
        PushReply.RetryLater
    }
}

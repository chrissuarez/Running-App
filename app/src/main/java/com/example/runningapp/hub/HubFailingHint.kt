package com.example.runningapp.hub

import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * Consecutive sync attempts that ended in "try again later" with no progress: how many, when the first and the
 * last were, and why the last one failed ("hub error 500" or "no connection"). Not a secret.
 */
data class RetryStreak(val attempts: Int, val firstAt: Long, val lastAt: Long, val reason: String)

/** A failed attempt joins the streak, or starts one. */
fun RetryStreak?.afterRetryLater(reason: String, now: Long): RetryStreak =
    RetryStreak(attempts = (this?.attempts ?: 0) + 1, firstAt = this?.firstAt ?: now, lastAt = now, reason = reason)

private const val HINT_MIN_ATTEMPTS = 3
private const val HINT_MIN_MILLIS = 24 * 60 * 60 * 1000L

/**
 * The plain line for Settings > Home hub when the hub keeps failing, or null while it is only slow: at least
 * three failed attempts in a row, the first at least 24 hours ago. Says when it last tried and why it failed.
 */
fun failingHint(streak: RetryStreak?, now: Long, zone: ZoneId): String? {
    if (streak == null || streak.attempts < HINT_MIN_ATTEMPTS || now - streak.firstAt < HINT_MIN_MILLIS) return null
    return "The hub isn't accepting backups — last tried ${tried(streak.lastAt, now, zone)}: ${streak.reason}"
}

private fun tried(at: Long, now: Long, zone: ZoneId): String {
    val time = Instant.ofEpochMilli(at).atZone(zone)
    val days = java.time.temporal.ChronoUnit.DAYS.between(time.toLocalDate(), Instant.ofEpochMilli(now).atZone(zone).toLocalDate())
    val clock = time.format(DateTimeFormatter.ofPattern("HH:mm", Locale.ENGLISH))
    return when (days) {
        0L -> "today $clock"
        1L -> "yesterday $clock"
        else -> time.format(DateTimeFormatter.ofPattern("d MMM HH:mm", Locale.ENGLISH))
    }
}

internal const val NO_CONNECTION = "no connection"
internal const val UNEXPECTED_REPLY = "unexpected hub reply"

/** Why an answer the hub gave means "try again later": the status code when it is a fault that may pass, else a garbled answer. */
internal fun retryReasonFor(status: Int): String =
    if (status == 408 || status == 429 || status >= 500) "hub error $status" else UNEXPECTED_REPLY

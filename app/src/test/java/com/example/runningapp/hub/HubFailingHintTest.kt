package com.example.runningapp.hub

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.time.ZoneOffset

class HubFailingHintTest {
    private val hour = 3_600_000L

    // 7 Dec 2026, 09:00 UTC
    private val start = 1_796_634_000_000L
    private fun streak(attempts: Int, firstAt: Long = start, lastAt: Long = start, reason: String = "hub error 500") =
        RetryStreak(attempts, firstAt, lastAt, reason)

    private fun hint(streak: RetryStreak?, now: Long) = failingHint(streak, now, ZoneOffset.UTC)

    @Test
    fun `no failed attempts means no hint`() {
        assertNull(hint(null, start + 100 * hour))
    }

    @Test
    fun `three attempts and a day show the hint with the last reason and time`() {
        val s = streak(3, lastAt = start + 26 * hour)
        assertEquals("The hub isn't accepting backups — last tried 8 Dec 11:00: hub error 500", hint(s, start + 80 * hour))
    }

    @Test
    fun `two attempts are not enough however long`() {
        assertNull(hint(streak(2, lastAt = start + 50 * hour), start + 50 * hour))
    }

    @Test
    fun `three attempts under a day are not enough`() {
        assertNull(hint(streak(5, lastAt = start + 23 * hour), start + 23 * hour + 59 * 60_000L))
    }

    @Test
    fun `exactly a day and three attempts is enough`() {
        val s = streak(3, lastAt = start + 24 * hour)
        assertEquals(true, hint(s, start + 24 * hour) != null)
    }

    @Test
    fun `a last try today or yesterday is said that way`() {
        val s = streak(4, lastAt = start + 26 * hour, reason = "no connection")
        assertEquals("The hub isn't accepting backups — last tried today 11:00: no connection", hint(s, start + 26 * hour + 1))
        assertEquals("The hub isn't accepting backups — last tried yesterday 11:00: no connection", hint(s.copy(lastAt = start + 26 * hour), start + 40 * hour))
    }

    @Test
    fun `the first failed attempt starts a streak and later ones add to it`() {
        val first = null.afterRetryLater("hub error 500", start)
        assertEquals(RetryStreak(1, start, start, "hub error 500"), first)
        val second = first.afterRetryLater("no connection", start + hour)
        assertEquals(RetryStreak(2, start, start + hour, "no connection"), second)
    }

    @Test
    fun `the status line adds the hint on its own line after the waiting count`() {
        val status = SyncStatus(72, null, 0, hint = "The hub isn't accepting backups — last tried today 11:00: hub error 500")
        assertEquals("72 Runs waiting\nThe hub isn't accepting backups — last tried today 11:00: hub error 500", syncStatusText(status))
    }

    @Test
    fun `a problem that stops sending leaves no hint`() {
        val status = SyncStatus(1, SyncProblem.SignInFailed, 0, hint = "x")
        assertEquals("Backup paused: hub sign-in failed · 1 Run waiting", syncStatusText(status))
    }
}

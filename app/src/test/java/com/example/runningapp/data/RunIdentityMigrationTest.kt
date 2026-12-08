package com.example.runningapp.data

import java.sql.Connection
import java.sql.DriverManager
import java.sql.SQLException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The v45 to v46 upgrade (#562), with the exact strings [MIGRATION_45_46] executes put to a real
 * SQLite database — [RouteFlipMigrationTest]'s reason.
 */
class RunIdentityMigrationTest {

    /** A v45 history: just the columns this upgrade reads. */
    private fun v45History(vararg startTimes: Long): Connection =
        DriverManager.getConnection("jdbc:sqlite::memory:").apply {
            exec(
                "CREATE TABLE sessions (id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                    "startTime INTEGER NOT NULL, isWalk INTEGER NOT NULL DEFAULT 0)"
            )
            startTimes.forEach { exec("INSERT INTO sessions (startTime) VALUES ($it)") }
        }

    /** What [MIGRATION_45_46] does, statement for statement. */
    private fun Connection.upgrade(now: Long) {
        ADD_RUN_IDENTITY_SQL.forEach { exec(it) }
        backfill(now)
        exec(CREATE_RUN_ID_INDEX_SQL)
    }

    private fun Connection.backfill(now: Long) {
        val rows = ArrayList<Pair<Long, Long>>()
        createStatement().executeQuery(RUNS_WITHOUT_ID_SQL).use { r ->
            while (r.next()) rows += r.getLong(1) to r.getLong(2)
        }
        RunIdentity.backfill(rows).forEach { (id, runId) ->
            prepareStatement(SET_RUN_ID_SQL).use {
                it.setString(1, runId); it.setLong(2, now); it.setLong(3, id); it.executeUpdate()
            }
        }
    }

    private fun Connection.ids(): Map<Long, Pair<String, Long>> {
        val out = LinkedHashMap<Long, Pair<String, Long>>()
        createStatement().executeQuery("SELECT id, runId, lastChanged FROM sessions ORDER BY id")
            .use { r -> while (r.next()) out[r.getLong(1)] = r.getString(2) to r.getLong(3) }
        return out
    }

    @Test
    fun `every Run kept gets an id named from its start time, and a last-changed time of the upgrade`() {
        val db = v45History(1000L, 2000L, 2000L)
        db.upgrade(now = 55L)

        val ids = db.ids()
        assertEquals(RunIdentity.backfill(listOf(1L to 1000L, 2L to 2000L, 3L to 2000L)),
            ids.mapValues { it.value.first })
        assertEquals(setOf(55L), ids.values.map { it.second }.toSet())
        assertEquals(3, ids.values.map { it.first }.toSet().size)
    }

    @Test
    fun `restoring a pre-upgrade Archive gives the same ids, and no Run twice`() {
        val phone = v45History(1000L, 2000L, 3000L)
        val archive = v45History(1000L, 2000L, 3000L)
        phone.upgrade(now = 10L)
        archive.upgrade(now = 99L)

        assertEquals(phone.ids().mapValues { it.value.first }, archive.ids().mapValues { it.value.first })
    }

    @Test
    fun `a second launch moves no id`() {
        val db = v45History(1000L, 2000L)
        db.upgrade(now = 10L)
        val before = db.ids()

        db.backfill(now = 20L)

        assertEquals(before, db.ids())
    }

    @Test
    fun `two Runs can never share an id`() {
        val db = v45History(1000L, 2000L)
        db.upgrade(now = 10L)
        val first = db.ids().getValue(1L).first

        val refused = try {
            db.exec("UPDATE sessions SET runId = '$first' WHERE id = 2"); false
        } catch (e: SQLException) { true }
        assertTrue(refused)
    }

    @Test
    fun `the tombstones table takes a deleted Run once, latest delete wins`() {
        val db = v45History(1000L)
        db.upgrade(now = 10L)
        db.exec("INSERT OR REPLACE INTO run_tombstones VALUES ('a', 1, 1000, 2000, 30, '{}')")
        db.exec("INSERT OR REPLACE INTO run_tombstones VALUES ('a', 1, 1000, 2000, 40, '{}')")

        db.createStatement().executeQuery("SELECT COUNT(*), MAX(lastChanged) FROM run_tombstones")
            .use { r -> r.next(); assertEquals(1, r.getInt(1)); assertEquals(40L, r.getLong(2)) }
    }

    private fun Connection.exec(sql: String) = createStatement().use { it.execute(sql) }
}

package com.example.runningapp.data

import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

/** The permanent ids Runs are known by outside the app (#562). */
class RunIdentityTest {

    @Test
    fun `a Run kept before the upgrade is named by its start time, the same on every phone`() {
        val first = RunIdentity.backfill(listOf(1L to 1_700_000_000_000L))
        val again = RunIdentity.backfill(listOf(99L to 1_700_000_000_000L))

        assertEquals(first.getValue(1L), again.getValue(99L))
        val uuid = UUID.fromString(first.getValue(1L))
        assertEquals(5, uuid.version())
        assertEquals(2, uuid.variant())
    }

    @Test
    fun `different start times give different ids`() {
        val ids = RunIdentity.backfill(listOf(1L to 1000L, 2L to 2000L))
        assertNotEquals(ids.getValue(1L), ids.getValue(2L))
    }

    @Test
    fun `two Runs that started in the same millisecond still get two ids, in a fixed order`() {
        val ids = RunIdentity.backfill(listOf(7L to 1000L, 3L to 1000L))
        val reordered = RunIdentity.backfill(listOf(3L to 1000L, 7L to 1000L))

        assertNotEquals(ids.getValue(3L), ids.getValue(7L))
        assertEquals(ids, reordered)
        // The lower id keeps the plain name, so a lone Run at that time is named the same.
        assertEquals(RunIdentity.backfill(listOf(1L to 1000L)).getValue(1L), ids.getValue(3L))
    }

    @Test
    fun `the name is pinned, so an id never moves between app versions`() {
        assertEquals(
            RunIdentity.nameBasedUuid("run:0"),
            RunIdentity.backfill(listOf(1L to 0L)).getValue(1L)
        )
        // Pinned value: changing the namespace or the name format would re-identify every Run.
        assertEquals(PINNED_RUN_0, RunIdentity.nameBasedUuid("run:0"))
    }

    @Test
    fun `a new Run gets a random id`() {
        val id = RunIdentity.newRunId()
        assertEquals(4, UUID.fromString(id).version())
        assertNotEquals(id, RunIdentity.newRunId())
    }

    private companion object {
        const val PINNED_RUN_0 = "16e546fb-4223-599c-8abb-0a3e55cc0dc9" // uuid.uuid5 in Python agrees
    }
}

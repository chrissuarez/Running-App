package com.example.runningapp.snapshot

import org.junit.Assert.assertThrows
import org.junit.Test
import org.mockito.kotlin.mock

/** The snapshot door is read-only: every write throws (#563). Who may read is the manifest's. */
class RunningSnapshotProviderTest {
    private val provider = RunningSnapshotProvider()

    @Test
    fun `every write is refused`() {
        assertThrows(UnsupportedOperationException::class.java) { provider.insert(mock(), null) }
        assertThrows(UnsupportedOperationException::class.java) { provider.update(mock(), null, null, null) }
        assertThrows(UnsupportedOperationException::class.java) { provider.delete(mock(), null, null) }
    }
}

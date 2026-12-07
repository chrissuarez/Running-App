package com.example.runningapp.hub

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.security.MessageDigest

class RunDetailFilesTest {
    @get:Rule val folder = TemporaryFolder()

    @Test
    fun `a file payload knows its size and hash and reads pieces, the last the rest`() {
        val data = ByteArray(10_000) { (it % 251).toByte() }
        val file = folder.newFile().apply { writeBytes(data) }
        FilePayload(file).use { payload ->
            assertEquals(10_000L, payload.size)
            assertEquals(MessageDigest.getInstance("SHA-256").digest(data).joinToString("") { "%02x".format(it) }, payload.sha256)
            assertArrayEquals(data.copyOfRange(0, 4096), payload.read(0, 4096))
            assertArrayEquals(data.copyOfRange(8192, 10_000), payload.read(8192, 4096))
        }
        assertFalse("closing removes the cache copy", file.exists())
    }
}

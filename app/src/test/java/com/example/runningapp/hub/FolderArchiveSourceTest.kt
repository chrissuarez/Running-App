package com.example.runningapp.hub

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream

class FolderArchiveSourceTest {
    @get:Rule val tmp = TemporaryFolder()

    private class Folder(val files: MutableMap<String, ByteArray>) : ArchiveReader {
        var readThrows: IOException? = null
        var bytesRead = 0L
        override suspend fun list() = files.keys.toList()
        override suspend fun read(fileName: String): InputStream? {
            readThrows?.let { throw it }
            return files[fileName]?.let { data -> object : ByteArrayInputStream(data) {
                override fun read(b: ByteArray, off: Int, len: Int): Int = super.read(b, off, minOf(len, 1000)).also { if (it > 0) bytesRead += it }
                override fun skip(n: Long): Long = super.skip(n)
            } }
        }
    }

    private val FAR get() = System.nanoTime() + 60_000_000_000L
    private val name = "running-app-archive-2026-11-30-071200.zip"
    private val folder = Folder(mutableMapOf(name to ByteArray(100_000) { (it % 251).toByte() }))
    private var present: ArchiveReader? = folder
    private fun source() = FolderArchiveSource({ present }, tmp.root.resolve("hub-archive"))

    @Test
    fun `the newest finished archive is the one waiting, with its month`() = runBlocking {
        folder.files["running-app-archive-2026-10-31-071200.zip"] = byteArrayOf(1)
        folder.files["running-app-archive-2026-12-01-071200.zip.part"] = byteArrayOf(1)
        folder.files["holiday.jpg"] = byteArrayOf(1)
        assertEquals(ArchiveFile(name, "2026-11"), source().latest())
    }

    @Test
    fun `no folder, or no archive in it, is nothing to send`() = runBlocking {
        present = null
        assertNull(source().latest())
        present = Folder(mutableMapOf("holiday.jpg" to byteArrayOf(1)))
        assertNull(source().latest())
    }

    @Test
    fun `opening copies the archive aside, with its size and checksum, and done deletes the copy`() = runBlocking {
        val file = ArchiveFile(name, "2026-11")
        val payload = source().open(file, FAR)!!
        assertEquals(100_000L, payload.size)
        assertEquals(BytesPayload.sha(folder.files.getValue(name)), payload.sha256)
        assertArrayEquals(folder.files.getValue(name).copyOfRange(99_990, 100_000), payload.read(99_990, 10))
        payload.close()
        assertEquals(1, tmp.root.resolve("hub-archive").listFiles()!!.size)
        source().done(file)
        assertTrue(tmp.root.resolve("hub-archive").listFiles()!!.isEmpty())
    }

    @Test
    fun `a finished copy is kept for the next attempt, which does not read the folder again`() = runBlocking {
        val file = ArchiveFile(name, "2026-11")
        source().open(file, FAR)!!.close()
        val read = folder.bytesRead
        source().open(file, FAR)!!.use { assertEquals(100_000L, it.size) }
        assertEquals(read, folder.bytesRead)
    }

    @Test
    fun `staging that runs out of time keeps what it copied and the next attempt carries on from there`() = runBlocking {
        val file = ArchiveFile(name, "2026-11")
        try {
            source().open(file, System.nanoTime() - 1)
            throw AssertionError("expected the copy to be cut short")
        } catch (e: StagingUnfinished) {
            // expected
        }
        // A deadline that lets part of the copy through.
        var calls = 0
        val slow = FolderArchiveSource({ present }, tmp.root.resolve("hub-archive"), { calls++ >= 20 })
        try {
            slow.open(file, FAR)
            throw AssertionError("expected the copy to be cut short")
        } catch (e: StagingUnfinished) {
            // expected
        }
        val before = folder.bytesRead
        assertTrue(before in 1 until 100_000L)
        val payload = FolderArchiveSource({ present }, tmp.root.resolve("hub-archive")).open(file, FAR)!!
        assertEquals(BytesPayload.sha(folder.files.getValue(name)), payload.sha256)
        assertTrue("copied again from the start", folder.bytesRead - before < 100_000L)
        payload.close()
    }

    @Test
    fun `an archive that has gone from the folder opens as nothing`() = runBlocking {
        folder.files.clear()
        assertNull(source().open(ArchiveFile(name, "2026-11"), FAR))
        assertTrue(tmp.root.resolve("hub-archive").listFiles().orEmpty().isEmpty())
    }

    @Test
    fun `a read that fails leaves no partial copy behind`() {
        folder.readThrows = IOException("card out")
        try {
            runBlocking { source().open(ArchiveFile(name, "2026-11"), FAR) }
            throw AssertionError("expected the failure")
        } catch (e: IOException) {
            assertEquals("card out", e.message)
        }
        assertTrue(tmp.root.resolve("hub-archive").listFiles().orEmpty().isEmpty())
    }

    @Test
    fun `a copy left by a process that died is swept before the next one is made`() = runBlocking {
        val dir = tmp.root.resolve("hub-archive").also { it.mkdirs() }
        dir.resolve("archive-old.zip").writeBytes(ByteArray(10))
        source().open(ArchiveFile(name, "2026-11"), FAR)!!.use { assertFalse(dir.resolve("archive-old.zip").exists()) }
    }
}

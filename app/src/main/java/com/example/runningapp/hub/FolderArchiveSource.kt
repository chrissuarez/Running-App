package com.example.runningapp.hub

import com.example.runningapp.archive.ArchiveNames
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream

/** An Archive in the runner's folder: its file name (unique, dated to the second) and the `YYYY-MM` the hub files it under. */
data class ArchiveFile(val name: String, val month: String)

/** Where the Archive to send comes from. Both calls may throw (a folder that cannot be reached); that costs only the upload. */
interface ArchiveSource {
    /** The newest finished Archive, or null when there is none (or no folder chosen). */
    suspend fun latest(): ArchiveFile?

    /**
     * The Archive's bytes, ready to be read a piece at a time, or null when it has gone from the folder.
     * Work done before [stopAt] (a [System.nanoTime]) passes is kept for the next attempt; running out
     * of time throws [StagingUnfinished].
     */
    suspend fun open(file: ArchiveFile, stopAt: Long): DetailPayload?

    /** The hub stored or refused [file]: whatever was kept for it can go. */
    fun done(file: ArchiveFile) {}
}

/** Getting the Archive ready took longer than the sync had: what was done is kept, the sync tries again later. */
class StagingUnfinished : java.io.IOException("The Archive could not be copied in time")

/** The phone has too little free space to copy the Archive before it is sent (#594): the backup line says so. */
class NotEnoughStorage(cause: Throwable? = null) : java.io.IOException("Not enough storage to copy the Archive", cause)

/** The runner's backup folder, read-only. */
interface ArchiveReader {
    suspend fun list(): List<String>

    /** The file's bytes, or null when it is not there. */
    suspend fun read(fileName: String): InputStream?

    /** The file's size in bytes, or null when the folder does not say (or the file is not there). */
    suspend fun size(fileName: String): Long? = null
}

/**
 * The newest Archive in the backup folder. Its bytes are copied into [directory] (the app's cache) before
 * they are sent: a folder on a cloud provider may not allow reading from the middle of a file, and the
 * upload reads chunks out of order when it resumes.
 *
 * The copy is kept, under the Archive's own (never reused) name, until [done]: an attempt that runs out of
 * time during the upload finds it whole at the next one, and one that runs out during the copy carries on
 * from the bytes already copied, so a slow folder still gets there. Only one sync runs at a time, so any
 * other file in [directory] is a leftover (an older Archive, a process that died) and goes first.
 *
 * Before copying, the space left in [directory] ([freeSpace]) is checked against what the copy still needs,
 * when the folder gives the Archive's size; too little, or a write that runs out of space, throws
 * [NotEnoughStorage] (#594). A copy cut short by a full phone is deleted, to give the space back.
 */
class FolderArchiveSource(
    private val folder: suspend () -> ArchiveReader?,
    private val directory: File,
    private val pastDeadline: (Long) -> Boolean = { System.nanoTime() >= it },
    private val freeSpace: (File) -> Long = File::getUsableSpace,
) : ArchiveSource {
    override suspend fun latest(): ArchiveFile? {
        val reader = folder() ?: return null
        val name = ArchiveNames.newest(reader.list()) ?: return null
        return ArchiveFile(name, ArchiveNames.monthOf(name) ?: return null)
    }

    override suspend fun open(file: ArchiveFile, stopAt: Long): DetailPayload? {
        val reader = folder() ?: return null
        return withContext(Dispatchers.IO) {
            directory.mkdirs()
            val whole = File(directory, file.name)
            val part = File(directory, file.name + ".part")
            directory.listFiles()?.filter { it != whole && it != part }?.forEach { it.delete() }
            if (!whole.exists()) {
                val total = reader.size(file.name)
                val copied = if (part.exists()) part.length() else 0L
                if (total != null && freeSpace(directory) < total - copied) throw NotEnoughStorage()
                if (!stage(reader, file.name, part, stopAt)) return@withContext null
                if (!part.renameTo(whole)) {
                    part.delete()
                    throw java.io.IOException("Could not keep the copy of ${file.name}")
                }
            }
            try {
                FilePayload(whole, deleteOnClose = false)
            } catch (e: Throwable) {
                whole.delete()
                throw e
            }
        }
    }

    override fun done(file: ArchiveFile) {
        File(directory, file.name).delete()
        File(directory, file.name + ".part").delete()
    }

    /** Copies the file into [part], carrying on from what is already there. False when it is no longer in the folder. */
    private suspend fun stage(reader: ArchiveReader, name: String, part: File, stopAt: Long): Boolean {
        var resume = if (part.exists()) part.length() else 0L
        while (true) {
            val input = reader.read(name)
            if (input == null) {
                part.delete()
                return false
            }
            try {
                val finished = input.use { source ->
                    if (resume > 0 && !skipped(source, resume)) {
                        // The folder would not skip that far: start the copy over.
                        part.delete()
                        resume = 0
                        return@use false
                    }
                    FileOutputStream(part, true).use { out ->
                        val buffer = ByteArray(64 * 1024)
                        while (true) {
                            currentCoroutineContext().ensureActive()
                            if (pastDeadline(stopAt)) throw StagingUnfinished()
                            val n = source.read(buffer)
                            if (n < 0) break
                            out.write(buffer, 0, n)
                        }
                    }
                    true
                }
                if (finished) return true
            } catch (e: StagingUnfinished) {
                throw e
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Throwable) {
                part.delete()
                if (outOfSpace(e)) throw NotEnoughStorage(e)
                throw e
            }
        }
    }

    /** A write refused because the phone is full: Android says ENOSPC, the JVM "No space left on device". */
    private fun outOfSpace(e: Throwable): Boolean =
        generateSequence(e) { it.cause }.take(5).any { cause ->
            cause.message.orEmpty().let { "ENOSPC" in it || "No space left" in it }
        }

    private fun skipped(source: java.io.InputStream, count: Long): Boolean {
        var left = count
        while (left > 0) {
            val n = source.skip(left)
            if (n <= 0) {
                if (source.read() < 0) return false
                left--
            } else {
                left -= n
            }
        }
        return true
    }
}

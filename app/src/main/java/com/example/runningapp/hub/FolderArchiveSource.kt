package com.example.runningapp.hub

import com.example.runningapp.archive.ArchiveNames
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.io.InputStream

/** An Archive in the runner's folder: its file name (unique, dated to the second) and the `YYYY-MM` the hub files it under. */
data class ArchiveFile(val name: String, val month: String)

/** Where the Archive to send comes from. Both calls may throw (a folder that cannot be reached); that costs only the upload. */
interface ArchiveSource {
    /** The newest finished Archive, or null when there is none (or no folder chosen). */
    suspend fun latest(): ArchiveFile?

    /** The Archive's bytes, ready to be read a piece at a time, or null when it has gone from the folder. */
    suspend fun open(file: ArchiveFile): DetailPayload?
}

/** The runner's backup folder, read-only. */
interface ArchiveReader {
    suspend fun list(): List<String>

    /** The file's bytes, or null when it is not there. */
    suspend fun read(fileName: String): InputStream?
}

/**
 * The newest Archive in the backup folder. Its bytes are copied into [directory] (the app's cache) before
 * they are sent: a folder on a cloud provider may not allow reading from the middle of a file, and the
 * upload reads chunks out of order when it resumes. Only one sync runs at a time, so anything already in
 * [directory] is a leftover of a process that died, and goes first. Closing the payload deletes its copy.
 */
class FolderArchiveSource(
    private val folder: suspend () -> ArchiveReader?,
    private val directory: File,
) : ArchiveSource {
    override suspend fun latest(): ArchiveFile? {
        val reader = folder() ?: return null
        val name = ArchiveNames.newest(reader.list()) ?: return null
        return ArchiveFile(name, ArchiveNames.monthOf(name) ?: return null)
    }

    override suspend fun open(file: ArchiveFile): DetailPayload? {
        val reader = folder() ?: return null
        return withContext(Dispatchers.IO) {
            directory.mkdirs()
            directory.listFiles()?.forEach { it.delete() }
            val copy = File.createTempFile("archive-", ".zip", directory)
            try {
                val input = reader.read(file.name)
                if (input == null) {
                    copy.delete()
                    return@withContext null
                }
                input.use { source ->
                    copy.outputStream().use { out ->
                        val buffer = ByteArray(64 * 1024)
                        while (true) {
                            ensureActive()
                            val n = source.read(buffer)
                            if (n < 0) break
                            out.write(buffer, 0, n)
                        }
                    }
                }
                FilePayload(copy)
            } catch (e: Throwable) {
                copy.delete()
                throw e
            }
        }
    }
}

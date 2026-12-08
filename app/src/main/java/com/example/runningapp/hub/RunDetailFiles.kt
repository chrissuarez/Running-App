package com.example.runningapp.hub

import com.example.runningapp.analysis.RunAnalysis
import com.example.runningapp.data.RunnerSession
import com.example.runningapp.data.SessionRepository
import com.example.runningapp.data.isFinished
import com.example.runningapp.export.FitWriter
import com.example.runningapp.export.RunFitActivity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.RandomAccessFile
import java.security.MessageDigest

/**
 * A detail file kept on disk in the app's cache: its size and SHA-256 are worked out by reading it in
 * pieces, and chunks are read from it a piece at a time, so a big file is never held whole beyond the
 * one request that sends it. Closing deletes it, unless it is kept ([deleteOnClose]).
 */
class FilePayload(private val file: File, private val deleteOnClose: Boolean = true) : DetailPayload {
    override val size: Long = file.length()
    override val sha256: String = file.inputStream().use { input ->
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(64 * 1024)
        while (true) {
            val n = input.read(buffer)
            if (n < 0) break
            digest.update(buffer, 0, n)
        }
        digest.digest().joinToString("") { "%02x".format(it) }
    }

    override fun read(offset: Long, length: Int): ByteArray = RandomAccessFile(file, "r").use { raf ->
        val out = ByteArray(minOf(length.toLong(), maxOf(0L, size - offset)).toInt())
        raf.seek(offset)
        raf.readFully(out)
        out
    }

    override fun close() {
        if (deleteOnClose) file.delete()
    }
}

/**
 * A Run's detail file is its Garmin `.fit` (#218): the summary, the kilometre splits as laps, and a moment
 * for every second that recorded a GPS fix or a heart rate, so a treadmill Run's heart-rate trace is whole
 * too. It is the file already offered by "Share a run", built the same way from the same data, and the
 * hub keeps it as opaque bytes. Written to [directory] (the app's cache) first, so it can be sent in pieces.
 */
class RunDetailFiles(
    private val session: suspend (runId: String) -> RunnerSession?,
    private val repository: SessionRepository,
    private val directory: File,
) : RunDetailSource {
    override suspend fun open(record: HubRecord): DetailPayload? {
        val run = session(record.id)?.takeIf { it.isFinished() } ?: return null
        val trackPoints = repository.getTrackPointsForMap(run.id)
        val hrSamples = repository.getHrSamples(run.id)
        val pauses = repository.getPauses(run.id)
        return withContext(Dispatchers.IO) {
            directory.mkdirs()
            directory.listFiles()?.filter { it.lastModified() < System.currentTimeMillis() - STALE_MILLIS }?.forEach { it.delete() }
            val bytes = FitWriter.write(
                RunFitActivity.build(
                    session = run,
                    trackPoints = trackPoints,
                    hrSamples = hrSamples,
                    recordedPauses = pauses,
                    analysis = RunAnalysis.of(run, hrSamples, trackPoints),
                ),
            )
            val file = File.createTempFile("run-", ".fit", directory)
            try {
                file.writeBytes(bytes)
                FilePayload(file)
            } catch (e: Throwable) {
                file.delete()
                throw e
            }
        }
    }

    private companion object {
        /** A leftover from a process that died mid-upload. */
        const val STALE_MILLIS = 60 * 60_000L
    }
}

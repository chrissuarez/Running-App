package com.example.runningapp.snapshot

import android.content.ContentProvider
import android.content.ContentValues
import android.content.UriMatcher
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.CancellationSignal
import android.util.Log
import com.example.runningapp.runningAppContainer
import kotlinx.coroutines.runBlocking
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

/**
 * The read-only door the Gym app reads the Running snapshot through (#563).
 *
 * `content://com.example.runningapp.snapshot/snapshot` answers one row with one TEXT column,
 * `snapshot`: the 180-day snapshot JSON (contract format version 1), built fresh on each read from
 * the app's own Fatigue curve. Guarded in the manifest by a signature permission, so only an app
 * signed with this app's key can read it. Every write throws.
 *
 * A snapshot that cannot be built is thrown, never answered in part: the Gym app treats a failed
 * read as "keep the last copy". The Gym app gives up after 5 s and cancels; the signal is checked
 * before the answer is handed back.
 */
class RunningSnapshotProvider : ContentProvider() {

    override fun onCreate(): Boolean = true

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?,
    ): Cursor = query(uri, projection, selection, selectionArgs, sortOrder, null)

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?,
        cancellationSignal: CancellationSignal?,
    ): Cursor {
        require(matcher.match(uri) == SNAPSHOT) { "unknown uri $uri" }
        projection?.let { asked ->
            require(asked.all { it == COLUMN }) { "only the '$COLUMN' column exists" }
        }
        val json = try {
            buildNow()
        } catch (e: Exception) {
            Log.w(TAG, "the Running snapshot could not be built", e)
            throw IllegalStateException("the Running snapshot could not be built", e)
        }
        cancellationSignal?.throwIfCanceled()
        return MatrixCursor(arrayOf(COLUMN), 1).apply { addRow(arrayOf(json)) }
    }

    private fun buildNow(): String {
        val dao = context!!.runningAppContainer().database.sessionDao()
        val runs = runBlocking { dao.snapshotRuns() }.map {
            SnapshotRun(
                runId = it.runId,
                startedAtMillis = it.startTime,
                endedAtMillis = it.endTime,
                effortScore = it.effortScore,
                isWalk = it.isWalk,
                ranAtUtcOffsetSeconds = it.ranAtUtcOffsetSeconds,
            )
        }
        val zone = ZoneId.systemDefault()
        val now = Instant.now()
        val today = LocalDate.ofInstant(now, zone)
        return buildRunningSnapshot(runs, snapshotWindowStart(today), today, zone, now)
    }

    override fun getType(uri: Uri): String? = null

    override fun insert(uri: Uri, values: ContentValues?): Uri? =
        throw UnsupportedOperationException("the Running snapshot is read-only")

    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int =
        throw UnsupportedOperationException("the Running snapshot is read-only")

    override fun update(
        uri: Uri,
        values: ContentValues?,
        selection: String?,
        selectionArgs: Array<out String>?,
    ): Int = throw UnsupportedOperationException("the Running snapshot is read-only")

    companion object {
        /** Must match the Gym app's `RunningLink` (chrissuarez/stronger). */
        const val AUTHORITY = "com.example.runningapp.snapshot"
        const val COLUMN = "snapshot"
        private const val TAG = "RunningSnapshot"
        private const val SNAPSHOT = 1
        private val matcher = UriMatcher(UriMatcher.NO_MATCH).apply { addURI(AUTHORITY, "snapshot", SNAPSHOT) }
    }
}

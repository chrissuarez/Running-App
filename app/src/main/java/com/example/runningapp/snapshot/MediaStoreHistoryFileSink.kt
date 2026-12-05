package com.example.runningapp.snapshot

import android.content.ContentValues
import android.content.Context
import android.os.Environment
import android.provider.MediaStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Saves into the phone's public Downloads folder through MediaStore (no storage permission needed).
 * The entry stays pending, invisible to other apps, until every byte is written; a failure deletes it.
 */
class MediaStoreHistoryFileSink(context: Context) : HistoryFileSink {
    private val resolver = context.applicationContext.contentResolver

    override suspend fun save(fileName: String, contents: ByteArray): String = withContext(Dispatchers.IO) {
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, fileName)
            put(MediaStore.Downloads.MIME_TYPE, "application/json")
            put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
            put(MediaStore.Downloads.IS_PENDING, 1)
        }
        val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            ?: error("the phone would not create a file in Downloads")
        try {
            val stream = resolver.openOutputStream(uri) ?: error("could not open the new file")
            stream.use { it.write(contents) }
            val done = ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) }
            resolver.update(uri, done, null, null)
            // MediaStore numbers a name that is already taken; report the one the file really has.
            resolver.query(uri, arrayOf(MediaStore.Downloads.DISPLAY_NAME), null, null, null)?.use {
                if (it.moveToFirst()) it.getString(0) else null
            } ?: fileName
        } catch (e: Throwable) {
            runCatching { resolver.delete(uri, null, null) }
            throw e
        }
    }
}

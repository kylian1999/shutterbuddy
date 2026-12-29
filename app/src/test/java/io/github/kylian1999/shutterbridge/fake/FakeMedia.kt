package io.github.kylian1999.shutterbridge.fake

import android.content.ContentProvider
import android.content.ContentUris
import android.content.ContentValues
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/** The phone's gallery: files with their details, in memory and in a temporary folder. */
class FakeMedia : ContentProvider() {
    class Entry(val file: File, val values: ContentValues) {
        val name: String get() = values.getAsString(MediaStore.MediaColumns.DISPLAY_NAME)
        val pending: Boolean get() = values.getAsInteger(MediaStore.MediaColumns.IS_PENDING) == 1
    }

    val entries = ConcurrentHashMap<Long, Entry>()
    private val ids = AtomicLong()

    override fun onCreate() = true
    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri {
        val id = ids.incrementAndGet()
        entries[id] = Entry(File.createTempFile("media", null).apply { deleteOnExit() }, ContentValues(values))
        return ContentUris.withAppendedId(uri, id)
    }
    override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<out String>?): Int {
        val entry = entries[ContentUris.parseId(uri)] ?: return 0
        entry.values.putAll(values)
        return 1
    }
    override fun delete(uri: Uri, selection: String?, args: Array<out String>?): Int = if (entries.remove(ContentUris.parseId(uri)) != null) 1 else 0
    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, args: Array<out String>?, order: String?): Cursor =
        MatrixCursor(projection ?: arrayOf(MediaStore.MediaColumns.DISPLAY_NAME)).also { c ->
            uri.lastPathSegment?.toLongOrNull()?.let { entries[it] }?.let { c.addRow(arrayOf(it.name)) }
        }
    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor =
        ParcelFileDescriptor.open(entries.getValue(ContentUris.parseId(uri)).file, ParcelFileDescriptor.parseMode(mode))
}

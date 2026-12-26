package io.github.kylian1999.shutterbridge.data

import android.content.Context
import android.util.Log
import io.github.kylian1999.shutterbridge.camera.CameraClock
import io.github.kylian1999.shutterbridge.camera.CameraFile
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.io.File
import kotlin.math.abs

/**
 * Which camera files are on the phone already. A file counts as the same one when its name,
 * size and time agree. The time may be off by a time zone: earlier versions stored it in the
 * phone's zone, so the same photo had another time after a trip.
 */
class ImportedFiles private constructor(private val byName: Map<String, List<Long>>, private val bySize: Map<Long, List<Long>>, val count: Int) {
    constructor() : this(emptyMap(), emptyMap(), 0)

    operator fun contains(file: CameraFile): Boolean =
        byName[nameKey(file.name, file.size)].orEmpty().any { sameMoment(it, file.cameraTime) } ||
            // Without its real name a file can only be recognised by size and time.
            (file.unnamed && file.size > 0 && file.cameraTime > 0 &&
                bySize[file.size].orEmpty().any { it == file.cameraTime || CameraClock.fromPhoneMillis(it) == file.cameraTime })

    fun plus(keys: Collection<String>): ImportedFiles {
        val names = HashMap(byName)
        val sizes = HashMap(bySize)
        var added = 0
        for (key in keys) {
            val (name, size, time) = split(key) ?: continue
            val k = nameKey(name, size)
            if (time in names[k].orEmpty()) continue
            names[k] = names[k].orEmpty() + time
            sizes[size] = sizes[size].orEmpty() + time
            added++
        }
        return ImportedFiles(names, sizes, count + added)
    }

    companion object {
        private const val QUARTER_MS = 15 * 60_000L
        private const val MAX_ZONES_APART_MS = 26 * 3600_000L

        private fun nameKey(name: String, size: Long) = "${name.uppercase()}|$size"

        /** The same moment, or the same clock time read in two time zones (always whole quarters apart). */
        internal fun sameMoment(a: Long, b: Long): Boolean =
            a == b || (abs(a - b) <= MAX_ZONES_APART_MS && (a - b) % QUARTER_MS == 0L)

        /** A key as made by [CameraFile.key]: name|size|time. */
        private fun split(key: String): Triple<String, Long, Long>? {
            val last = key.lastIndexOf('|')
            val middle = key.lastIndexOf('|', last - 1)
            if (middle <= 0) return null
            return Triple(key.substring(0, middle), key.substring(middle + 1, last).toLongOrNull() ?: return null, key.substring(last + 1).toLongOrNull() ?: return null)
        }
    }
}

/** Keeps [ImportedFiles] on the phone: one line per file, only ever added to. */
class ImportedStore private constructor(context: Context) {
    private val file = File(context.filesDir, "imported.txt")
    private val _files = MutableStateFlow(ImportedFiles())
    val files: StateFlow<ImportedFiles> = _files

    init {
        // Up to 0.4.4 all keys were one setting that was written out in full after every photo.
        val old = context.getSharedPreferences("imported", Context.MODE_PRIVATE)
        old.getStringSet("keys", null)?.let { keys ->
            runCatching {
                file.appendText(keys.joinToString("") { it + "\n" })
                old.edit().clear().apply()
            }.onFailure { Log.w("ShutterBuddy", "Import history not moved", it) }
        }
        _files.value = ImportedFiles().plus(runCatching { file.readLines() }.getOrDefault(emptyList()))
    }

    @Synchronized
    fun add(photo: CameraFile) {
        runCatching { file.appendText(photo.key + "\n") }.onFailure { Log.w("ShutterBuddy", "Import history not saved", it) }
        _files.value = _files.value.plus(listOf(photo.key))
    }

    @Synchronized
    fun clear() {
        file.delete()
        _files.value = ImportedFiles()
    }

    companion object {
        @Volatile private var shared: ImportedStore? = null

        /** One for the whole app, so a photo imported in the background counts everywhere at once. */
        @Synchronized
        fun get(context: Context): ImportedStore = shared ?: ImportedStore(context.applicationContext).also { shared = it }
    }
}

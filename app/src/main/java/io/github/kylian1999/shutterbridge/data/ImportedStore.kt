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
class ImportedFiles private constructor(
    private val byName: Map<String, List<Long>>,
    /** For files without a name: everything of one size. */
    private val bySize: Map<Long, List<Entry>>,
    val count: Int,
) {
    constructor() : this(emptyMap(), emptyMap(), 0)

    private class Entry(val nameKey: String, val time: Long, val unnamed: Boolean) {
        fun isAt(cameraTime: Long) = time == cameraTime || CameraClock.fromPhoneMillis(time) == cameraTime
    }

    operator fun contains(file: CameraFile): Boolean = file.key in among(listOf(file))

    /**
     * The keys of those of [files], all from one card, that are here already.
     *
     * A camera sometimes gives no name for a file, now or when it was imported. Then size and
     * time have to do. In a burst of RAW files those can be equal, so that only counts when
     * there are as many such files here as on the card: rather one twice than one missed.
     */
    fun among(files: List<CameraFile>): Set<String> {
        val here = HashSet<String>()
        val rest = ArrayList<CameraFile>()
        for (file in files) if (hasName(file)) here += file.key else if (file.size > 0 && file.cameraTime > 0) rest += file
        for ((sizeAndTime, left) in rest.groupBy { it.size to it.cameraTime }) {
            val entries = bySize[sizeAndTime.first].orEmpty().filter { it.isAt(sizeAndTime.second) }
            if (entries.isEmpty()) continue
            val taken = files.filter { it.size == sizeAndTime.first && it.cameraTime == sizeAndTime.second && it.key in here }.mapTo(HashSet()) { nameKey(it.name, it.size) }
            val (nameless, named) = entries.filter { it.nameKey !in taken }.partition { it.unnamed }
            val (unnamedLeft, namedLeft) = left.partition { it.unnamed }
            // A file with a name can only be one that had none when it was imported.
            val matched = if (namedLeft.size <= nameless.size) namedLeft else emptyList()
            matched.forEach { here += it.key }
            if (unnamedLeft.size <= nameless.size - matched.size + named.size) unnamedLeft.forEach { here += it.key }
        }
        return here
    }

    private fun hasName(file: CameraFile) = byName[nameKey(file.name, file.size)].orEmpty().any { sameMoment(it, file.cameraTime) }

    fun plus(keys: Collection<String>): ImportedFiles {
        val names = HashMap(byName)
        val sizes = HashMap(bySize)
        var added = 0
        for (key in keys) {
            val (name, size, time) = split(key.removePrefix(UNNAMED)) ?: continue
            val k = nameKey(name, size)
            if (time in names[k].orEmpty()) continue
            names[k] = names[k].orEmpty() + time
            sizes[size] = sizes[size].orEmpty() + Entry(k, time, unnamed = key.startsWith(UNNAMED))
            added++
        }
        return ImportedFiles(names, sizes, count + added)
    }

    companion object {
        /** Before the key of a file that came without a name. No name on a card can have this. */
        private const val UNNAMED = "?"
        fun keyOf(file: CameraFile) = if (file.unnamed) UNNAMED + file.key else file.key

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
        runCatching { file.appendText(ImportedFiles.keyOf(photo) + "\n") }.onFailure { Log.w("ShutterBuddy", "Import history not saved", it) }
        _files.value = _files.value.plus(listOf(ImportedFiles.keyOf(photo)))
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

package io.github.kylian1999.shutterbridge.transfer

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.provider.MediaStore
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.util.Log
import androidx.exifinterface.media.ExifInterface
import io.github.kylian1999.shutterbridge.R
import io.github.kylian1999.shutterbridge.camera.CameraClock
import io.github.kylian1999.shutterbridge.camera.CameraFile
import io.github.kylian1999.shutterbridge.camera.CameraRefusedException
import io.github.kylian1999.shutterbridge.camera.FileSource
import io.github.kylian1999.shutterbridge.camera.MediaKind
import io.github.kylian1999.shutterbridge.data.AppSettings
import io.github.kylian1999.shutterbridge.data.MediaLog
import io.github.kylian1999.shutterbridge.data.PlacedMedia
import io.github.kylian1999.shutterbridge.geo.CaptureTime
import io.github.kylian1999.shutterbridge.geo.Fix
import io.github.kylian1999.shutterbridge.geo.Mp4Location
import io.github.kylian1999.shutterbridge.geo.RandomAccess
import io.github.kylian1999.shutterbridge.geo.Track
import io.github.kylian1999.shutterbridge.geo.XmpSidecar
import io.github.kylian1999.shutterbridge.tr
import java.io.EOFException
import java.io.FileDescriptor
import java.io.IOException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.CancellationException
import java.util.concurrent.atomic.AtomicBoolean

data class ImportProgress(
    val index: Int,
    val total: Int,
    val fileName: String,
    val bytesDone: Long,
    val bytesTotal: Long,
    val bytesPerSecond: Double,
)

data class ImportResult(
    val imported: Int,
    val withLocation: Int,
    /** Files that did not make it, each with the reason. */
    val failed: List<String>,
    val cancelled: Boolean,
    val photoFolder: String = "",
    val rawFolder: String = "",
    /** Why the import ended before the last file (connection lost, phone full); null if it did not. */
    val stoppedBecause: String? = null,
    /** Files that were not tried any more. */
    val notTried: Int = 0,
)

/** What an import needs to know besides the files. */
class ImportJob(
    val files: List<CameraFile>,
    /** The camera's model, for the folder names. */
    val model: String,
    val settings: AppSettings,
    /** Minutes to add to this camera's clock. */
    val clockOffsetMinutes: Int = 0,
    val track: Track? = null,
)

/** The camera an import reads from, replaced when the connection is made again. */
private class Source(var camera: FileSource, val reconnect: (() -> FileSource?)?) {
    var reconnected = false
}

/** The phone is full: no other file will fit either. */
private class PhoneFullException : IOException(tr(R.string.err_phone_full))

/**
 * Speed over the last seconds rather than since the start: after a pause or a reconnect the
 * time that is left is right again soon.
 */
internal class SpeedMeter(private val windowMs: Long = 12_000) {
    private val points = ArrayDeque<Pair<Long, Long>>()

    /** [bytes] in total have arrived at [timeMs]. Returns bytes per second, 0 when unknown yet. */
    fun update(timeMs: Long, bytes: Long): Double {
        // Going back happens when a file starts over: what was measured does not count then.
        if (points.isNotEmpty() && bytes < points.last().second) points.clear()
        if (points.isEmpty() || timeMs - points.last().first >= 250) points.addLast(timeMs to bytes)
        while (points.size > 2 && timeMs - points[1].first >= windowMs) points.removeFirst()
        val (t, b) = points.first()
        return if (timeMs - t < 500) 0.0 else (bytes - b) * 1000.0 / (timeMs - t)
    }
}

class Importer(context: Context) {
    private val resolver = context.contentResolver
    private val filesDir = context.filesDir
    private var photoFolder = photoFolder("")
    private var rawFolder = rawFolder("")

    /** Imports the files of [job] one by one. Blocking: run it off the main thread. */
    fun importAll(
        camera: FileSource,
        job: ImportJob,
        cancelled: AtomicBoolean,
        /** Connects again after the connection dropped; null when that is not possible. */
        reconnect: (() -> FileSource?)? = null,
        onImported: (CameraFile) -> Unit,
        onProgress: (ImportProgress) -> Unit,
    ): ImportResult {
        val source = Source(camera, reconnect)
        val files = job.files
        photoFolder = photoFolder(job.model)
        rawFolder = rawFolder(job.model)
        val totalBytes = files.sumOf { it.size }.coerceAtLeast(1)
        val speed = SpeedMeter()
        var finishedBytes = 0L
        var lastReport = 0L
        var count = 0
        var withLocation = 0
        var wasCancelled = false
        var stoppedBecause: String? = null
        var notTried = 0
        val failed = ArrayList<String>()
        var failedInARow = 0

        for ((i, file) in files.withIndex()) {
            if (cancelled.get()) { wasCancelled = true; break }
            fun report(bytes: Long, always: Boolean = false) {
                val now = SystemClock.elapsedRealtime()
                val done = finishedBytes + bytes
                val rate = speed.update(now, done)
                if (!always && now - lastReport < REPORT_EVERY_MS) return
                lastReport = now
                onProgress(ImportProgress(i, files.size, file.name, done, totalBytes, rate))
            }
            report(0, always = true)
            try {
                if (importOne(source, file, job, cancelled) { report(it) }) withLocation++
                onImported(file)
                failedInARow = 0
                count++
            } catch (e: CancellationException) {
                wasCancelled = true
                break
            } catch (e: Exception) {
                if (cancelled.get()) { wasCancelled = true; break }
                Log.w(TAG, "Import of ${file.name} failed", e)
                failed += "${file.name}: ${e.message ?: e.javaClass.simpleName}"
                // One file the camera refuses says nothing about the next. A lost connection or a
                // full phone does: trying every other file would only take long and fail as well.
                failedInARow++
                stoppedBecause = when {
                    e is PhoneFullException -> e.message
                    !source.camera.alive || e is SocketException -> tr(R.string.err_connection_lost)
                    failedInARow >= MAX_FAILED_IN_A_ROW -> e.message ?: tr(R.string.err_connection_lost)
                    else -> null
                }
                if (stoppedBecause != null) {
                    notTried = files.size - i - 1
                    break
                }
            }
            finishedBytes += file.size
        }
        return ImportResult(count, withLocation, failed, wasCancelled, photoFolder, rawFolder, stoppedBecause, notTried)
    }

    /**
     * Downloads [file]; when the connection drops, connects again and carries on from the last
     * byte that arrived instead of failing the rest of the import.
     */
    private fun download(source: Source, file: CameraFile, fd: ParcelFileDescriptor, cancelled: AtomicBoolean, onBytes: (Long) -> Unit) {
        fun find() = source.camera.relocate(file) ?: throw CameraRefusedException(tr(R.string.err_file_gone, file.name))
        var target: CameraFile? = file.takeIf { !source.reconnected }
        var got = 0L
        // Tries since the last real progress: a long video may drop many times and still get
        // there, as long as each new connection brings in data.
        var tries = 0
        var gotAtLastTry = 0L
        while (true) {
            try {
                val from = target ?: find().also { target = it }
                source.camera.download(from, fd, cancelled, got) { b -> got = b; onBytes(b) }
                return
            } catch (e: CameraRefusedException) {
                throw e
            } catch (e: IOException) {
                if (isFull(e)) throw PhoneFullException()
                // An older camera makes a connection per file: one can break off while the rest works.
                val lost = !source.camera.alive || e is SocketException || e is SocketTimeoutException || e is EOFException
                if (got - gotAtLastTry >= PROGRESS_RESETS_TRIES) tries = 0
                gotAtLastTry = got
                if (cancelled.get() || source.reconnect == null || !lost || ++tries > MAX_TRIES_WITHOUT_PROGRESS) throw e
                Log.w(TAG, "Connection lost during ${file.name} at $got bytes (${e.message}); connecting again")
                source.camera = source.reconnect.invoke() ?: throw e
                source.reconnected = true
                target = null
            }
        }
    }

    private fun isFull(e: Throwable) = generateSequence(e) { it.cause }.take(5).any { it is ErrnoException && it.errno == OsConstants.ENOSPC }

    /** Room for [bytes] more, with some left over so the phone itself keeps working. */
    private fun checkRoom(bytes: Long) {
        val free = runCatching { Environment.getExternalStorageDirectory().usableSpace }.getOrDefault(0L)
        if (free > 0 && free < bytes + KEEP_FREE) throw PhoneFullException()
    }

    /** Returns true if a location was written. */
    private fun importOne(
        source: Source,
        file: CameraFile,
        job: ImportJob,
        cancelled: AtomicBoolean,
        onBytes: (Long) -> Unit,
    ): Boolean {
        checkRoom(file.size)
        val (uri, folder) = createPending(file)
        var success = false
        try {
            resolver.openFileDescriptor(uri, "rw")!!.use { fd -> download(source, file, fd, cancelled, onBytes) }

            // Null when neither the file nor the camera says when it was made.
            val taken = cameraClock(uri, file)?.let { CaptureTime.resolve(it.plusMinutes(job.clockOffsetMinutes.toLong()), job.track) }
            if (taken != null) writeTime(uri, file, taken)
            var located = false
            // With the Bluetooth location link the camera already wrote GPS into photos; keep it.
            var place: Pair<Double, Double>? = cameraGps(uri, file)
            if (place != null) located = true
            else if (job.settings.geotag && job.track != null && taken != null) {
                val fix = job.track.locate(taken.epochMillis, job.settings.maxGapMinutes * 60_000L)
                if (fix != null) {
                    located = writeLocation(uri, file, fix, folder)
                    if (located) place = fix.lat to fix.lon
                }
            }
            place?.let { (lat, lon) ->
                runCatching {
                    MediaLog.add(filesDir, PlacedMedia(taken?.epochMillis ?: System.currentTimeMillis(), lat, lon, file.kind == MediaKind.VIDEO, uri.toString(), file.name))
                }
            }

            resolver.update(uri, ContentValues().apply {
                put(MediaStore.MediaColumns.IS_PENDING, 0)
                if (taken != null) put(MediaStore.MediaColumns.DATE_TAKEN, taken.epochMillis)
            }, null, null)
            success = true
            return located
        } finally {
            if (!success) runCatching { resolver.delete(uri, null, null) }
        }
    }

    private data class Target(val collection: Uri, val folder: String, val mime: String)

    private fun targets(file: CameraFile): List<Target> {
        val images = MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        val videos = MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        val files = MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        return when (file.kind) {
            MediaKind.PHOTO -> listOf(
                Target(images, photoFolder, when (file.extension) {
                    "HEIC" -> "image/heic"
                    "HIF", "HEIF" -> "image/heif"
                    else -> "image/jpeg"
                })
            )
            MediaKind.VIDEO -> listOf(
                Target(videos, photoFolder, when (file.extension) {
                    "MOV" -> "video/quicktime"
                    "MTS", "M2TS" -> "video/mp2t"
                    else -> "video/mp4"
                })
            )
            // RAW files sit in Documents so their .xmp sidecars can sit right next to them.
            MediaKind.RAW -> listOf(
                Target(files, rawFolder, rawMime(file.extension)),
                Target(files, rawFolder, "application/octet-stream"),
                Target(images, photoFolder, rawMime(file.extension)),
            )
        }
    }

    private fun createPending(file: CameraFile): Pair<Uri, String> {
        var lastError: Exception? = null
        for (t in targets(file)) {
            try {
                val values = ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, file.name)
                    put(MediaStore.MediaColumns.MIME_TYPE, t.mime)
                    put(MediaStore.MediaColumns.RELATIVE_PATH, t.folder)
                    put(MediaStore.MediaColumns.IS_PENDING, 1)
                }
                resolver.insert(t.collection, values)?.let { return it to t.folder }
            } catch (e: Exception) {
                lastError = e
            }
        }
        throw IOException(tr(R.string.err_create_file), lastError)
    }

    /**
     * The time the camera's clock showed when the picture was taken: EXIF for photos, the
     * date of the file on the card for videos.
     */
    private fun cameraClock(uri: Uri, file: CameraFile): LocalDateTime? {
        val fromCamera = file.cameraTime.takeIf { it > 0 }?.let(CameraClock::toLocal)
        if (file.kind == MediaKind.VIDEO) return fromCamera
        return runCatching {
            resolver.openFileDescriptor(uri, "r")!!.use { pfd ->
                val exif = ExifInterface(pfd.fileDescriptor)
                val text = exif.getAttribute(ExifInterface.TAG_DATETIME_ORIGINAL)
                    ?: exif.getAttribute(ExifInterface.TAG_DATETIME)
                text?.let { LocalDateTime.parse(it.trim(), EXIF_DATE) }
            }
        }.getOrNull() ?: fromCamera
    }

    /**
     * Writes the real moment into the file, so galleries show the right time even when the
     * camera's time zone setting was wrong. RAW files are left untouched.
     */
    private fun writeTime(uri: Uri, file: CameraFile, taken: CaptureTime.Resolved) {
        runCatching {
            when {
                file.kind == MediaKind.PHOTO && (file.extension == "JPG" || file.extension == "JPEG") ->
                    resolver.openFileDescriptor(uri, "rw")!!.use { pfd ->
                        val exif = ExifInterface(pfd.fileDescriptor)
                        val offset = taken.offsetText
                        exif.setAttribute(ExifInterface.TAG_OFFSET_TIME_ORIGINAL, offset)
                        exif.setAttribute(ExifInterface.TAG_OFFSET_TIME_DIGITIZED, offset)
                        exif.setAttribute(ExifInterface.TAG_OFFSET_TIME, offset)
                        exif.saveAttributes()
                    }
                file.kind == MediaKind.VIDEO && (file.extension == "MP4" || file.extension == "MOV") ->
                    resolver.openFileDescriptor(uri, "rw")!!.use { pfd ->
                        Mp4Location.writeCreationTime(FdRandomAccess(pfd.fileDescriptor), taken.epochMillis)
                    }
            }
        } // a file with the camera's own time is still a good file
    }

    /** GPS position the camera itself put in a photo's EXIF, if any. */
    private fun cameraGps(uri: Uri, file: CameraFile): Pair<Double, Double>? {
        if (file.kind == MediaKind.VIDEO) return null
        return runCatching {
            resolver.openFileDescriptor(uri, "r")!!.use { pfd ->
                ExifInterface(pfd.fileDescriptor).latLong?.let { it[0] to it[1] }
            }
        }.getOrNull()?.takeIf { (lat, lon) -> lat != 0.0 || lon != 0.0 }
    }

    private fun writeLocation(uri: Uri, file: CameraFile, fix: Fix, folder: String): Boolean = try {
        when (file.kind) {
            MediaKind.PHOTO -> {
                if (file.extension != "JPG" && file.extension != "JPEG") false
                else resolver.openFileDescriptor(uri, "rw")!!.use { pfd ->
                    val exif = ExifInterface(pfd.fileDescriptor)
                    exif.setLatLong(fix.lat, fix.lon)
                    fix.alt?.let { exif.setAltitude(it) }
                    exif.saveAttributes()
                    true
                }
            }
            MediaKind.VIDEO -> {
                if (file.extension != "MP4" && file.extension != "MOV") false
                else resolver.openFileDescriptor(uri, "rw")!!.use { pfd ->
                    Mp4Location.write(FdRandomAccess(pfd.fileDescriptor), fix.lat, fix.lon, fix.alt)
                    true
                }
            }
            MediaKind.RAW -> {
                writeSidecar(savedName(uri) ?: file.name, if (folder == rawFolder) folder else rawFolder, fix)
                true
            }
        }
    } catch (e: Exception) {
        false // the file itself is fine; it just has no location
    }

    private fun savedName(uri: Uri): String? =
        resolver.query(uri, arrayOf(MediaStore.MediaColumns.DISPLAY_NAME), null, null, null)?.use {
            if (it.moveToFirst()) it.getString(0) else null
        }

    private fun writeSidecar(rawName: String, folder: String, fix: Fix) {
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, rawName.substringBeforeLast('.') + ".xmp")
            put(MediaStore.MediaColumns.MIME_TYPE, "application/octet-stream")
            put(MediaStore.MediaColumns.RELATIVE_PATH, folder)
        }
        val uri = resolver.insert(MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), values)
            ?: throw IOException(tr(R.string.err_create_xmp))
        resolver.openOutputStream(uri)!!.use { it.write(XmpSidecar.build(fix).toByteArray()) }
    }

    companion object {
        /** A new connection that brought in this much counts as progress: the tries start over. */
        private const val PROGRESS_RESETS_TRIES = 4L * 1024 * 1024
        private const val MAX_TRIES_WITHOUT_PROGRESS = 4
        private const val MAX_FAILED_IN_A_ROW = 5
        private const val REPORT_EVERY_MS = 200L
        private const val KEEP_FREE = 200L * 1024 * 1024
        private const val TAG = "ShutterBuddy"
        private val EXIF_DATE: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy:MM:dd HH:mm:ss")

        private fun rawMime(extension: String) = when (extension) {
            "ARW" -> "image/x-sony-arw"
            "DNG" -> "image/x-adobe-dng"
            "CR2" -> "image/x-canon-cr2"
            "NEF" -> "image/x-nikon-nef"
            "NRW" -> "image/x-nikon-nrw"
            "RAF" -> "image/x-fuji-raf"
            "ORF" -> "image/x-olympus-orf"
            "RW2" -> "image/x-panasonic-rw2"
            "PEF" -> "image/x-pentax-pef"
            else -> "application/octet-stream"
        }

        /** A folder name from the camera's model, e.g. "ZV-E10" or "ILCE-7M3". */
        fun folderName(model: String): String =
            model.replace(Regex("[^A-Za-z0-9 ._-]"), "").trim().ifBlank { "Camera" }

        /** Photos and videos go to the gallery, one folder per camera model. */
        fun photoFolder(model: String) = "DCIM/${folderName(model)}"

        /** RAW files sit in Documents so their .xmp sidecars can sit right next to them. */
        fun rawFolder(model: String) = "Documents/${folderName(model)} RAW"
    }
}

/** [RandomAccess] over an open file descriptor. */
private class FdRandomAccess(private val fd: FileDescriptor) : RandomAccess {
    override val size: Long get() = Os.fstat(fd).st_size

    override fun read(position: Long, length: Int): ByteArray {
        val buf = ByteArray(length)
        var off = 0
        while (off < length) {
            val n = Os.pread(fd, buf, off, length - off, position + off)
            if (n <= 0) throw IOException(tr(R.string.err_unexpected_eof))
            off += n
        }
        return buf
    }

    override fun write(position: Long, data: ByteArray) {
        var off = 0
        while (off < data.size) off += Os.pwrite(fd, data, off, data.size - off, position + off)
    }
}

package io.github.kylian1999.shutterbridge.camera

import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.util.Log
import io.github.kylian1999.shutterbridge.R
import io.github.kylian1999.shutterbridge.data.Diagnostics
import io.github.kylian1999.shutterbridge.tr
import java.io.FileOutputStream
import java.io.IOException
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CancellationException
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.SocketFactory
import kotlin.math.min

/**
 * A Sony camera over Wi-Fi (PTP/IP), in "Send to Smartphone" mode.
 *
 * Sony keeps the card hidden until the session is switched to contents transfer:
 * SDIO_OpenSession in contents mode, the SDIO connect handshake (protocol version 300),
 * then SetContentsTransferMode for the whole card. Tested with a ZV-E10 (firmware 2.00).
 */
class PtpCamera private constructor(private val session: SonyPtp.Session) : CameraSource {
    private val ptp = session.ptp
    override val protocol: Protocol get() = Protocol.PTP_IP
    override val identity: CameraIdentity get() = session.identity
    override val alive: Boolean get() = ptp.alive

    /** The cards in the camera: a camera with two slots has two. */
    private var storages = IntArray(0)

    private fun showCard(report: MutableList<String>) {
        if (!ptp.operation(SET_CONTENTS_TRANSFER_MODE, 2, 1, 0).ok) throw IOException(tr(R.string.err_card_not_released))
        // The card shows up a moment later. The low half of the number is 0 for an empty slot.
        repeat(40) {
            val ids = PtpData.intArray(ptp.operation(GET_STORAGE_IDS).data) ?: IntArray(0)
            storages = ids.filter { it and 0xFFFF != 0 }.toIntArray()
            if (storages.isNotEmpty()) {
                report += "Storage: " + ids.joinToString { "0x%08X".format(it) }
                return
            }
            Thread.sleep(250)
        }
        throw IOException(tr(R.string.err_card_not_released_send))
    }

    // ---------- Reading the card ----------

    override fun listFiles(known: List<CameraFile>, onProgress: (Int, List<CameraFile>) -> Unit): CardListing =
        CardReader(known, onProgress).read()

    /**
     * Reads the card folder by folder, newest folder first, so the photos you just took are
     * there at once. Each folder is listed right before its files are asked for: a ZV-E10 only
     * describes a file properly once its folder has been listed.
     */
    private inner class CardReader(
        known: List<CameraFile>,
        private val onProgress: (Int, List<CameraFile>) -> Unit,
        /** Stops reading as soon as this file turns up. */
        private val lookingFor: CameraFile? = null,
    ) {
        private val names = known.filter { !it.unnamed }.groupBy { it.size to it.cameraTime }
        private val files = ArrayList<CameraFile>()
        private val used = HashSet<String>()
        private val visited = HashSet<Int>()
        private var seen = 0
        private var unread = 0
        private val unknown = ArrayList<Pair<Int, PtpData.ObjectInfo>>()
        private var refusedInARow = 0
        /** Something the camera did describe, to ask for again when it starts refusing. */
        private var lastGood: Int? = null
        var found: CameraFile? = null
            private set

        fun read(): CardListing {
            for (storage in storages) folder(storage, ROOT, 0)
            val unnamed = files.count { it.unnamed }
            if (unnamed + unread + unknown.size > 0) {
                Log.w(TAG, "Card: ${files.size} files, $unnamed without a name, $unread not described by the camera, ${unknown.size} without a name or known type")
            }
            if (unknown.isNotEmpty()) describeUnknown()
            if (lookingFor == null && Log.isLoggable(PROBE, Log.DEBUG)) probe()
            return CardListing(files.sortedByDescending { it.cameraTime }, unread, unknown.size)
        }

        private fun folder(storage: Int, folder: Int, depth: Int) {
            val children = handles(storage, folder)
            if (children == null) { refused(); return }
            refusedInARow = 0
            val nameless = ArrayList<Pair<Int, PtpData.ObjectInfo>>()
            for (handle in children.reversed()) {
                if (found != null) return
                if (!visited.add(handle)) continue
                val info = describe(handle)
                if (info == null) { refused(); continue }
                refusedInARow = 0
                lastGood = handle
                onProgress(++seen, files)
                when {
                    info.isFolder -> if (depth < MAX_DEPTH) folder(storage, handle, depth + 1)
                    info.name.isEmpty() -> nameless += handle to info
                    else -> add(handle, info, info.name)
                }
            }
            if (nameless.isNotEmpty()) name(storage, folder, nameless)
        }

        /**
         * What the camera does say about the things it gives no name and no known type for, so a
         * log can tell whether they are photos.
         */
        private fun describeUnknown() {
            for ((format, group) in unknown.groupBy { it.second.format }) {
                Log.w(TAG, "Unknown type 0x%04X: %d, of which %d empty and %d without a date; numbers end in %s".format(
                    format, group.size, group.count { it.second.size == 0L }, group.count { it.second.cameraTime <= 0 },
                    group.groupingBy { it.first and 0xF }.eachCount().entries.joinToString { "%X (%d×)".format(it.key, it.value) }))
            }
        }

        /**
         * Tries out what this camera can do, for the log only. Runs only when asked for with
         * "adb shell setprop log.tag.$PROBE DEBUG": a camera may stop answering altogether when
         * it is asked for something it does not have. What was tried is not tried again the
         * next time the card is read, so the rest still gets its turn after such a stop.
         */
        private fun probe() {
            fun ask(what: String, code: Int, vararg params: Int) {
                val step = "$what (%04X %s)".format(code, params.joinToString(",") { "%X".format(it) })
                if (!probed.add(step)) return
                Log.d(PROBE, "$step…")
                val started = SystemClock.elapsedRealtime()
                val r = ptp.operation(code, *params)
                Log.d(PROBE, "$step: %04X, %d bytes in %d ms: %s".format(
                    r.code, r.data.size, SystemClock.elapsedRealtime() - started, r.data.take(160).joinToString("") { "%02x".format(it) }))
            }
            val strange = unknown.groupBy { it.first and 0xF }.values.flatMap { setOf(it.first().first, it.last().first) }
            val timeout = ptp.readTimeoutMs
            try {
                ptp.readTimeoutMs = PROBE_TIMEOUT_MS
                for (handle in strange) {
                    ask("info", GET_OBJECT_INFO, handle)
                    ask("type", GET_OBJECT_PROP_VALUE, handle, PROP_OBJECT_FORMAT)
                    ask("size", GET_OBJECT_PROP_VALUE, handle, PROP_OBJECT_SIZE)
                    ask("name", GET_OBJECT_PROP_VALUE, handle, PROP_OBJECT_FILE_NAME)
                }
                // Can it describe a whole folder at once? One of files with a name, and a strange one.
                files.firstOrNull()?.let { ask("one file at once", GET_OBJECT_PROP_LIST, it.handle, 0, ALL, 0, 0) }
                val folders = listOfNotNull(files.firstOrNull()?.handle, strange.firstOrNull()).mapNotNull { describe(it)?.parent }.distinct()
                for (folder in folders) {
                    storages.firstOrNull()?.let { handles(it, folder) }
                    ask("names in a folder", GET_OBJECT_PROP_LIST, folder, 0, PROP_OBJECT_FILE_NAME, 0, 1)
                    ask("everything in a folder", GET_OBJECT_PROP_LIST, folder, 0, ALL, 0, 1)
                }
                ask("names on the card", GET_OBJECT_PROP_LIST, ALL, 0, PROP_OBJECT_FILE_NAME, 0, 0)
                for (handle in strange) ask("thumbnail", GET_THUMB, handle)
                for (handle in strange) ask("first bytes", GET_PARTIAL_LARGE_OBJECT, handle, 0, 0, 32)
                Log.d(PROBE, "Done")
            } catch (e: IOException) {
                Log.w(PROBE, "The camera stopped answering: ${e.message}")
            } finally {
                ptp.readTimeoutMs = timeout
            }
        }

        /**
         * One object the camera would not describe. After many in a row, ask for one it did
         * describe before: refused as well means it is switching off, or the card is gone.
         * Otherwise its list has a stretch of files that are damaged or no longer exist.
         */
        private fun refused() {
            unread++
            if (++refusedInARow < MAX_REFUSED) return
            refusedInARow = 0
            if (lastGood?.let(::describe) == null) throw IOException(tr(R.string.err_card_reading_stopped))
        }

        /**
         * Files the camera returned without a name. Ask again after listing their folder once
         * more, then ask for the name on its own. If the first one keeps silent both ways, the
         * others in that folder do too, so they get the name they had last time, or one made
         * from their date.
         */
        private fun name(storage: Int, folder: Int, nameless: List<Pair<Int, PtpData.ObjectInfo>>) {
            handles(storage, folder)
            val first = nameless.first().first
            val ask: ((Int) -> String?)? = listOf<(Int) -> String?>(
                { handle -> describe(handle)?.name },
                { handle -> nameProperty(handle) },
            ).firstOrNull { !it(first).isNullOrEmpty() }
            for ((handle, info) in nameless) {
                val name = ask?.invoke(handle)
                if (!name.isNullOrEmpty()) add(handle, info, name) else addUnnamed(handle, info)
            }
        }

        private fun addUnnamed(handle: Int, info: PtpData.ObjectInfo) {
            val before = names[info.size to info.cameraTime]?.singleOrNull()
            val extension = PtpData.extensionOf(info.format)
            val name = before?.name
                ?: if (extension == null || info.cameraTime <= 0) null else madeUpName(info.cameraTime, extension)
            if (name == null) { unknown += handle to info; return }
            add(handle, info, name, unnamed = true)
        }

        private fun madeUpName(time: Long, extension: String): String {
            val base = CameraClock.toLocal(time).let { "%04d%02d%02d_%02d%02d%02d".format(it.year, it.monthValue, it.dayOfMonth, it.hour, it.minute, it.second) }
            return generateSequence(1) { it + 1 }.map { if (it == 1) "$base.$extension" else "$base-$it.$extension" }.first { it !in used }
        }

        private fun add(handle: Int, info: PtpData.ObjectInfo, name: String, unnamed: Boolean = false) {
            val kind = MediaKind.of(name) ?: return
            val size = if (info.size == UNKNOWN_SIZE) largeSize(handle) else info.size
            val file = CameraFile(handle, name, size, info.cameraTime, kind, unnamed = unnamed)
            used += name
            files += file
            if (lookingFor != null && sameFile(file, lookingFor)) found = file
        }

        /** Reads until [lookingFor] turns up. */
        fun find(): CameraFile? { read(); return found }
    }

    private fun handles(storage: Int, folder: Int): IntArray? =
        ptp.operation(GET_OBJECT_HANDLES, storage, 0, folder).takeIf { it.ok }?.let { PtpData.intArray(it.data) }

    private fun describe(handle: Int): PtpData.ObjectInfo? =
        ptp.operation(GET_OBJECT_INFO, handle).takeIf { it.ok }?.let { PtpData.objectInfo(it.data) }

    private fun nameProperty(handle: Int): String? =
        if (!session.supports(GET_OBJECT_PROP_VALUE)) null
        else ptp.operation(GET_OBJECT_PROP_VALUE, handle, PROP_OBJECT_FILE_NAME).takeIf { it.ok }?.let { PtpData.propString(it.data) }

    /** Files over 4 GB do not fit the size field; ask for the 64-bit ObjectSize property instead. */
    private fun largeSize(handle: Int): Long {
        val r = ptp.operation(GET_OBJECT_PROP_VALUE, handle, PROP_OBJECT_SIZE)
        return if (r.ok && r.data.size >= 8) ByteBuffer.wrap(r.data).order(ByteOrder.LITTLE_ENDIAN).long else 0L
    }

    // ---------- Finding a file back after reconnecting ----------

    /**
     * The numbers of files can change between connections (they shift when files are deleted),
     * so a number only counts when the file under it is the same one. Otherwise the card is
     * read again until the file turns up.
     */
    override fun relocate(file: CameraFile): CameraFile? {
        val info = describe(file.handle)?.let { if (it.name.isEmpty()) listFoldersAbove(file.handle, it) ?: it else it }
        if (info != null && isStill(info, file)) return file
        Log.i(TAG, "${file.name} is not under its number any more: looking for it on the card")
        return CardReader(listOf(file), { _, _ -> }, lookingFor = file).find()
    }

    /** Lists the folders from the root down to the file's own folder, then describes it again. */
    private fun listFoldersAbove(handle: Int, info: PtpData.ObjectInfo): PtpData.ObjectInfo? {
        val chain = ArrayList<Int>()
        var parent = info.parent
        while (parent != ROOT && parent != 0 && chain.size < MAX_DEPTH) {
            chain += parent
            parent = describe(parent)?.parent ?: break
        }
        for (storage in storages) {
            handles(storage, ROOT)
            chain.asReversed().forEach { handles(storage, it) }
        }
        return describe(handle)
    }

    private fun isStill(info: PtpData.ObjectInfo, file: CameraFile): Boolean {
        val size = info.size == file.size || (info.size == UNKNOWN_SIZE && file.size >= UNKNOWN_SIZE)
        val name = info.name.isEmpty() || file.unnamed || info.name.equals(file.name, ignoreCase = true)
        return size && name && info.cameraTime == file.cameraTime
    }

    private fun sameFile(a: CameraFile, b: CameraFile) =
        a.size == b.size && a.cameraTime == b.cameraTime && (a.unnamed || b.unnamed || a.name.equals(b.name, ignoreCase = true))

    // ---------- Copying ----------

    override fun thumbnail(file: CameraFile): ByteArray? =
        runCatching { ptp.operation(GET_THUMB, file.handle).takeIf { it.ok && it.data.isNotEmpty() }?.data }.getOrNull()

    override fun download(file: CameraFile, target: ParcelFileDescriptor, cancelled: AtomicBoolean, startAt: Long, onProgress: (Long) -> Unit) {
        // Without a size there is no telling when the file is complete.
        val size = file.size.takeIf { it > 0 } ?: largeSize(file.handle)
        if (size <= 0) throw CameraRefusedException(tr(R.string.err_transfer_failed, file.name))
        val out = FileOutputStream(target.fileDescriptor)
        out.channel.position(startAt)
        var offset = startAt
        if (startAt > 0) Log.i(TAG, "Carrying on with ${file.name} at $startAt of $size bytes")
        val counting = object : OutputStream() {
            override fun write(b: Int) { out.write(b); offset++ }
            override fun write(b: ByteArray, off: Int, len: Int) {
                out.write(b, off, len)
                offset += len
                onProgress(offset)
            }
        }
        val started = SystemClock.elapsedRealtime()
        ptp.readTimeoutMs = DOWNLOAD_READ_TIMEOUT_MS
        try {
            while (offset < size) {
                if (cancelled.get()) throw CancellationException()
                val want = min(CHUNK, size - offset).toInt()
                val before = offset
                val result = ptp.operation(
                    GET_PARTIAL_LARGE_OBJECT, file.handle, offset.toInt(), (offset ushr 32).toInt(), want,
                    sink = counting,
                )
                if (!result.ok || offset == before) {
                    Log.w(TAG, "Camera refused ${file.name} at $before: %04X".format(result.code))
                    throw CameraRefusedException(tr(R.string.err_transfer_failed, file.name))
                }
            }
        } finally {
            ptp.readTimeoutMs = PtpIp.DEFAULT_READ_TIMEOUT_MS
        }
        out.flush()
        val seconds = (SystemClock.elapsedRealtime() - started) / 1000.0
        Log.i(TAG, "Downloaded ${file.name}: ${size - startAt} bytes in %.1f s (%.2f MB/s)".format(
            seconds, (size - startAt) / seconds.coerceAtLeast(0.001) / 1e6))
    }

    /**
     * Card space only. The battery level (GetDevicePropDesc 0x5001) is never answered by a
     * ZV-E10 in contents transfer mode: asking hangs the whole connection. The remote control
     * session reports the battery instead.
     */
    override fun status(): CameraStatus = runCatching {
        val spaces = storages.toList().mapNotNull { id ->
            ptp.operation(GET_STORAGE_INFO, id).takeIf { it.ok }?.data?.let(PtpData::storageInfo)
        }
        if (spaces.isEmpty()) CameraStatus() else CameraStatus(null, spaces.sumOf { it.second }, spaces.sumOf { it.first })
    }.getOrDefault(CameraStatus())

    override fun close() = ptp.close()
    override fun abort() = ptp.abort()

    companion object {
        private const val TAG = "ShutterBuddy"
        private const val PROBE = "ShutterBuddyProbe"
        private const val PROBE_TIMEOUT_MS = 8_000
        private const val ALL = -1
        private val probed = HashSet<String>()
        /** A healthy camera pauses up to ~13 s per 8 MB part; past this it has stopped sending. */
        private const val DOWNLOAD_READ_TIMEOUT_MS = 20_000
        private const val GET_STORAGE_IDS = 0x1004
        private const val GET_STORAGE_INFO = 0x1005
        private const val GET_OBJECT_HANDLES = 0x1007
        private const val GET_OBJECT_INFO = 0x1008
        private const val GET_THUMB = 0x100A
        private const val GET_OBJECT_PROP_VALUE = 0x9803
        private const val GET_OBJECT_PROP_LIST = 0x9805
        private const val GET_PARTIAL_LARGE_OBJECT = 0x9211
        private const val SET_CONTENTS_TRANSFER_MODE = 0x9212
        const val PROP_BATTERY_LEVEL = 0x5001
        private const val PROP_OBJECT_FORMAT = 0xDC02
        private const val PROP_OBJECT_SIZE = 0xDC04
        private const val PROP_OBJECT_FILE_NAME = 0xDC07
        private const val ROOT = -1
        private const val MAX_DEPTH = 6
        private const val UNKNOWN_SIZE = 0xFFFFFFFFL
        private const val MAX_REFUSED = 10
        /**
         * Part size per request. Tried 1, 4, 8 and 16 MB on 12 RAW files (Dec 2026): the camera's
         * own pauses swamp the difference; 16 MB came out a little ahead (1.6 vs 1.0-1.4 MB/s).
         */
        private const val CHUNK = 16L * 1024 * 1024

        fun open(factory: SocketFactory, host: String, port: Int = PtpIp.PORT): PtpCamera {
            val report = ArrayList<String>()
            try {
                val session = SonyPtp.open(factory, host, port, SonyPtp.FUNCTION_CONTENTS_TRANSFER, report)
                val camera = PtpCamera(session)
                try {
                    camera.showCard(report)
                } catch (e: Exception) {
                    camera.close()
                    throw e
                }
                Diagnostics.record("wifi-import", report)
                Log.i(TAG, "Wi-Fi session ready: ${camera.identity.model}, ${camera.storages.size} card(s)")
                return camera
            } catch (e: Exception) {
                // A camera that was not reached says nothing about the camera: keep the old report.
                if (report.isNotEmpty()) Diagnostics.record("wifi-import", report + "Failed: ${e.message}")
                throw e
            }
        }
    }
}

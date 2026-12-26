package io.github.kylian1999.shutterbridge.camera

import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbManager
import android.mtp.MtpConstants
import android.mtp.MtpDevice
import android.mtp.MtpObjectInfo
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.system.Os
import android.system.OsConstants
import android.util.Log
import io.github.kylian1999.shutterbridge.R
import io.github.kylian1999.shutterbridge.data.Diagnostics
import io.github.kylian1999.shutterbridge.tr
import java.io.FileOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.ArrayDeque
import java.util.concurrent.CancellationException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.thread
import kotlin.concurrent.withLock
import kotlin.math.min

/**
 * A camera connected over USB in MTP mode.
 */
class MtpCamera private constructor(
    val device: UsbDevice,
    private val connection: UsbDeviceConnection,
    private val mtp: MtpDevice,
    /** Read before the MTP session opened: android.mtp has no call for device properties. */
    private val batteryPercent: Int?,
) : CameraSource {

    override val protocol: Protocol get() = Protocol.USB

    override val identity: CameraIdentity = mtp.deviceInfo.let { info ->
        CameraIdentity(
            model = info?.model?.takeIf { it.isNotBlank() } ?: device.productName.orEmpty(),
            firmware = info?.version?.takeIf { it.isNotBlank() },
            body = CameraIdentity.bodyId(info?.serialNumber),
        )
    }

    private val turn = ReentrantLock(true)
    private var partialReadWorks: Boolean? = null
    @Volatile private var closed = false
    override val alive: Boolean get() = !closed

    /** One request at a time, in turn: a thumbnail fits in between two parts of an import. */
    private fun <T> locked(request: () -> T): T = turn.withLock {
        if (closed) throw IOException(tr(R.string.err_connection_lost))
        request()
    }

    /** Lists all photos and videos on every card. */
    override fun listFiles(known: List<CameraFile>, onProgress: (Int, List<CameraFile>) -> Unit): CardListing {
        val infos = LinkedHashMap<Int, MtpObjectInfo>()
        val visited = HashSet<Int>()
        var unread = 0
        val found = ArrayList<CameraFile>()

        for (storageId in locked { mtp.storageIds } ?: IntArray(0)) {
            // 0xFFFFFFFF = objects in the storage root; some devices only answer to 0.
            var roots = locked { mtp.getObjectHandles(storageId, 0, ROOT) } ?: IntArray(0)
            if (roots.isEmpty()) roots = locked { mtp.getObjectHandles(storageId, 0, 0) } ?: IntArray(0)

            val queue = ArrayDeque<Pair<Int, Int>>() // handle to depth
            roots.forEach { queue.add(it to 0) }
            while (queue.isNotEmpty()) {
                val (handle, depth) = queue.removeFirst()
                if (!visited.add(handle)) continue
                val info = locked { mtp.getObjectInfo(handle) }
                if (info == null) { unread++; continue }
                infos[handle] = info
                if (info.format == MtpConstants.FORMAT_ASSOCIATION) {
                    if (depth < MAX_DEPTH && info.name.uppercase() !in SKIPPED_FOLDERS) {
                        locked { mtp.getObjectHandles(storageId, 0, handle) }?.forEach { queue.add(it to depth + 1) }
                    }
                } else if (!isThumbnail(info, infos)) {
                    describe(handle, info)?.let { found += it }
                }
                onProgress(infos.size, found)
            }
        }

        // Video thumbnails: M4ROOT/THMBNL/C0001T01.JPG belongs to M4ROOT/CLIP/C0001.MP4
        val videoThumbs = HashMap<String, Int>()
        for ((handle, info) in infos) {
            val name = info.name.uppercase()
            if (name.endsWith("T01.JPG") && isThumbnail(info, infos)) videoThumbs[name.removeSuffix("T01.JPG")] = handle
        }
        val files = found.map { f ->
            if (f.kind != MediaKind.VIDEO) f else f.copy(thumbHandle = videoThumbs[f.name.substringBeforeLast('.').uppercase()])
        }.sortedByDescending { it.cameraTime }

        // Seen on a ZV-E10 with a damaged image database: the folders list thousands of
        // objects, but the camera cannot describe any of them.
        if (files.isEmpty() && unread > 0) throw IOException(tr(R.string.err_db, unread))
        return CardListing(files, unread)
    }

    private fun isThumbnail(info: MtpObjectInfo, infos: Map<Int, MtpObjectInfo>) =
        infos[info.parent]?.name?.uppercase() == "THMBNL"

    private fun describe(handle: Int, info: MtpObjectInfo): CameraFile? {
        val kind = MediaKind.of(info.name) ?: return null
        val time = info.dateCreated.takeIf { it > 0 } ?: info.dateModified
        return CameraFile(handle, info.name, info.compressedSizeLong, CameraClock.fromPhoneMillis(time), kind)
    }

    /** After the cable was pulled and plugged in again: is it still there, under this number? */
    override fun relocate(file: CameraFile): CameraFile? {
        val now = locked { mtp.getObjectInfo(file.handle) }?.let { describe(file.handle, it) }
        if (now?.key == file.key) return file
        return listFiles().files.firstOrNull { it.key == file.key }
    }

    /** JPEG thumbnail bytes, or null if the camera has none. */
    override fun thumbnail(file: CameraFile): ByteArray? = runCatching {
        locked {
            val separate = file.thumbHandle
            if (separate == null) mtp.getThumbnail(file.handle)
            else mtp.getObjectInfo(separate)?.let { mtp.getObject(separate, it.compressedSize) }
        }
    }.getOrNull()

    override fun download(file: CameraFile, target: ParcelFileDescriptor, cancelled: AtomicBoolean, startAt: Long, onProgress: (Long) -> Unit) {
        val started = SystemClock.elapsedRealtime()
        copy(file, target, cancelled, startAt, onProgress)
        val seconds = (SystemClock.elapsedRealtime() - started) / 1000.0
        Log.i(TAG, "Downloaded ${file.name} over USB: ${file.size - startAt} bytes in %.1f s (%.2f MB/s)".format(
            seconds, (file.size - startAt) / seconds.coerceAtLeast(0.001) / 1e6))
    }

    /**
     * Reads in parts, so that progress can be shown and the import can carry on after the cable
     * was pulled; falls back to a single transfer if the camera does not support that.
     */
    private fun copy(file: CameraFile, target: ParcelFileDescriptor, cancelled: AtomicBoolean, startAt: Long, onProgress: (Long) -> Unit) {
        if (file.size in 1 until MAX_PARTIAL_OFFSET && partialReadWorks != false) {
            val out = FileOutputStream(target.fileDescriptor)
            out.channel.position(startAt)
            val buffer = ByteArray(CHUNK)
            var offset = startAt
            while (offset < file.size) {
                if (cancelled.get()) throw CancellationException()
                val want = min(CHUNK.toLong(), file.size - offset)
                val read = try {
                    locked { mtp.getPartialObject(file.handle, offset, want, buffer) }
                } catch (e: IOException) {
                    if (closed) throw e
                    0L // Android's way to say it failed, whatever the reason: sorted out below
                }
                if (read <= 0) {
                    // Nothing came at all: maybe the camera does not do parts. Try in one go.
                    if (offset > startAt || startAt > 0 || partialReadWorks == true) throw refused(file)
                    partialReadWorks = false
                    break
                }
                partialReadWorks = true
                out.write(buffer, 0, read.toInt())
                offset += read
                onProgress(offset)
            }
            out.flush()
            if (partialReadWorks == true) return
        }

        // One transfer: watch the file grow to show progress.
        Os.ftruncate(target.fileDescriptor, 0)
        Os.lseek(target.fileDescriptor, 0, OsConstants.SEEK_SET)
        val done = AtomicBoolean(false)
        val watcher = thread(isDaemon = true) {
            while (!done.get()) {
                runCatching { onProgress(Os.fstat(target.fileDescriptor).st_size) }
                Thread.sleep(300)
            }
        }
        val ok = try {
            locked { mtp.importFile(file.handle, target) }
        } finally {
            done.set(true)
            watcher.join(500)
        }
        if (!ok) throw refused(file)
        onProgress(file.size)
    }

    /** Android does not say why a transfer failed; a camera that answers nothing at all is gone. */
    private fun refused(file: CameraFile): IOException {
        if (runCatching { locked { mtp.storageIds } }.getOrNull() != null) return CameraRefusedException(tr(R.string.err_read_failed, file.name))
        closed = true
        return IOException(tr(R.string.err_connection_lost))
    }

    override fun status(): CameraStatus = runCatching { locked { statusNow() } }.getOrDefault(CameraStatus())

    private fun statusNow(): CameraStatus {
        var free = 0L
        var capacity = 0L
        for (id in mtp.storageIds ?: IntArray(0)) {
            val info = mtp.getStorageInfo(id) ?: continue
            free += info.freeSpace
            capacity += info.maxCapacity
        }
        Log.i(TAG, "Status: battery $batteryPercent, free $free of $capacity")
        return CameraStatus(batteryPercent, free.takeIf { capacity > 0 }, capacity.takeIf { it > 0 })
    }

    private val released = AtomicBoolean(false)

    /**
     * Android's MtpDevice must not be closed while a request runs in it, so this waits for that
     * request; with the cable pulled it ends by itself. New requests are refused from here on.
     */
    override fun close() {
        closed = true
        if (!runCatching { turn.tryLock(CLOSE_WAIT_S, TimeUnit.SECONDS) }.getOrDefault(false)) {
            Log.w(TAG, "The camera is still busy with a request; leaving the USB connection to Android")
            return
        }
        try {
            if (!released.compareAndSet(false, true)) return
            runCatching { mtp.close() }
            runCatching { connection.close() }
        } finally {
            turn.unlock()
        }
    }

    override fun abort() {
        closed = true
        thread(isDaemon = true, name = "usb-close") { close() }
    }

    companion object {
        const val SONY_VENDOR_ID = 0x054C
        private const val TAG = "ShutterBuddy"
        private const val OPEN_ATTEMPTS = 3
        private const val CLOSE_WAIT_S = 10L
        private const val ROOT = -1 // 0xFFFFFFFF
        private const val MAX_DEPTH = 6
        private const val CHUNK = 4 * 1024 * 1024
        private const val MAX_PARTIAL_OFFSET = 0xFFFFFFFFL // GetPartialObject uses 32-bit offsets
        /** Proxy clips, database and system folders that hold nothing to import. */
        private val SKIPPED_FOLDERS = setOf("SUB", "AVF_INFO", "GENERAL", "MISC", "CUEUP", "TAKE", "SONY")

        fun isCamera(device: UsbDevice): Boolean =
            device.vendorId == SONY_VENDOR_ID ||
                (0 until device.interfaceCount).any {
                    device.getInterface(it).interfaceClass == UsbConstants.USB_CLASS_STILL_IMAGE
                }

        fun open(usb: UsbManager, device: UsbDevice): MtpCamera {
            val hasPtp = (0 until device.interfaceCount).any {
                device.getInterface(it).interfaceClass == UsbConstants.USB_CLASS_STILL_IMAGE
            }
            if (!hasPtp) throw IOException(
                tr(R.string.err_mass_storage)
            )
            // After an app kill or a refused request the camera's pipes can be stuck; MtpDevice
            // then "opens" but answers nothing. Clean up and try again, each time on a fresh
            // connection because closing an MtpDevice may take its connection with it.
            var battery: Int? = null
            for (attempt in 1..OPEN_ATTEMPTS) {
                val connection = usb.openDevice(device)
                    ?: throw IOException(tr(R.string.err_usb_open))
                recoverPipes(connection, device)
                if (attempt == 1 && battery == null) {
                    // Right after a reset the camera can refuse the first transfer; try twice.
                    battery = runCatching { readBattery(connection, device) }
                        .recoverCatching { Thread.sleep(300); recoverPipes(connection, device); readBattery(connection, device) }
                        .onFailure { Log.w(TAG, "Battery read failed: ${it.message}") }.getOrNull() ?: -1
                    Log.i(TAG, "Battery: $battery")
                    recoverPipes(connection, device) // leave no session behind for MtpDevice
                }
                val mtp = MtpDevice(device)
                if (!mtp.open(connection)) {
                    Log.w(TAG, "MtpDevice.open failed (attempt $attempt)")
                } else if (mtp.deviceInfo != null && mtp.storageIds != null) {
                    Log.i(TAG, "Connected to ${mtp.deviceInfo?.model} (attempt $attempt)")
                    mtp.deviceInfo?.let { d ->
                        Diagnostics.record("usb", listOf(
                            "Model: ${d.manufacturer} ${d.model}, firmware ${d.version}",
                            "USB: %04X:%04X".format(device.vendorId, device.productId),
                            "Operations: ${Diagnostics.hex(d.operationsSupported?.toList() ?: emptyList())}",
                            "Events: ${Diagnostics.hex(d.eventsSupported?.toList() ?: emptyList())}",
                            "Battery: ${battery ?: "?"}",
                        ))
                    }
                    return MtpCamera(device, connection, mtp, battery?.takeIf { it >= 0 })
                } else {
                    Log.w(TAG, "Camera did not answer after open (attempt $attempt)")
                    runCatching { mtp.close() }
                }
                runCatching { connection.close() }
                Thread.sleep(300L * attempt)
            }
            throw IOException(
                tr(R.string.err_usb_no_answer)
            )
        }

        /**
         * Brings the camera's bulk pipes back to a clean state. When an earlier session ended
         * badly (app killed, cable pulled, a request the camera refused) the ZV-E10 leaves both
         * bulk endpoints halted, and android.mtp.MtpDevice then fails every request without an
         * error. Clearing the halt and sending the still-image class reset fixes that.
         */
        private fun recoverPipes(conn: UsbDeviceConnection, device: UsbDevice) {
            val intf = (0 until device.interfaceCount).map { device.getInterface(it) }
                .firstOrNull { it.interfaceClass == UsbConstants.USB_CLASS_STILL_IMAGE }
                ?: return
            if (!conn.claimInterface(intf, true)) return
            try {
                for (i in 0 until intf.endpointCount) {
                    val ep = intf.getEndpoint(i)
                    if (ep.type == UsbConstants.USB_ENDPOINT_XFER_BULK) {
                        // CLEAR_FEATURE(ENDPOINT_HALT)
                        conn.controlTransfer(0x02, 0x01, 0, ep.address, null, 0, 1000)
                    }
                }
                // PTP class request: Device Reset
                conn.controlTransfer(0x21, 0x66, 0, intf.id, null, 0, 1000)
                waitUntilReady(conn, intf.id)
                // Throw away whatever is left of an answer to the previous session.
                val bulkIn = (0 until intf.endpointCount).map { intf.getEndpoint(it) }.firstOrNull {
                    it.type == UsbConstants.USB_ENDPOINT_XFER_BULK && it.direction == UsbConstants.USB_DIR_IN
                }
                if (bulkIn != null) {
                    val junk = ByteArray(16384)
                    var reads = 0
                    while (reads++ < 64 && conn.bulkTransfer(bulkIn, junk, junk.size, 50) > 0) Unit
                }
            } finally {
                conn.releaseInterface(intf)
            }
        }

        /**
         * One short raw PTP session: OpenSession, GetDevicePropDesc(BatteryLevel), CloseSession.
         * Returns the battery percentage, or null if the camera does not offer it.
         */
        private fun readBattery(conn: UsbDeviceConnection, device: UsbDevice): Int? {
            val intf = (0 until device.interfaceCount).map { device.getInterface(it) }
                .firstOrNull { it.interfaceClass == UsbConstants.USB_CLASS_STILL_IMAGE } ?: return null
            val eps = (0 until intf.endpointCount).map { intf.getEndpoint(it) }.filter { it.type == UsbConstants.USB_ENDPOINT_XFER_BULK }
            val out = eps.firstOrNull { it.direction == UsbConstants.USB_DIR_OUT } ?: return null
            val inp = eps.firstOrNull { it.direction == UsbConstants.USB_DIR_IN } ?: return null
            if (!conn.claimInterface(intf, true)) return null
            try {
                fun transaction(code: Int, tid: Int, vararg params: Int): Pair<Int, ByteArray> {
                    val len = 12 + 4 * params.size
                    val cmd = ByteBuffer.allocate(len).order(ByteOrder.LITTLE_ENDIAN)
                        .putInt(len).putShort(1).putShort(code.toShort()).putInt(tid)
                    params.forEach { cmd.putInt(it) }
                    if (conn.bulkTransfer(out, cmd.array(), len, 1000) != len) throw IOException("send")
                    val buf = ByteArray(16384)
                    var data = ByteArray(0)
                    repeat(6) {
                        val n = conn.bulkTransfer(inp, buf, buf.size, 2000)
                        if (n < 12) throw IOException("read $n")
                        val bb = ByteBuffer.wrap(buf, 0, n).order(ByteOrder.LITTLE_ENDIAN)
                        val type = bb.getShort(4).toInt()
                        val rc = bb.getShort(6).toInt() and 0xFFFF
                        if (type == 2) data = buf.copyOfRange(12, n)
                        if (type == 3) return rc to data
                    }
                    throw IOException("no response")
                }
                val open = transaction(0x1002, 0, 1).first
                if (open != 0x2001 && open != 0x201E) return null
                val (rc, desc) = transaction(0x1014, 1, PtpCamera.PROP_BATTERY_LEVEL)
                runCatching { transaction(0x1003, 2) }
                Log.i(TAG, "BatteryLevel desc rc=%04x ".format(rc) + desc.joinToString(" ") { "%02x".format(it) })
                return if (rc == 0x2001) PtpData.batteryPercent(desc) else null
            } finally {
                conn.releaseInterface(intf)
            }
        }

        /** Polls the class Get Device Status request until the camera reports OK (0x2001). */
        private fun waitUntilReady(conn: UsbDeviceConnection, interfaceId: Int) {
            val status = ByteArray(32)
            repeat(20) {
                val n = conn.controlTransfer(0xA1, 0x67, 0, interfaceId, status, status.size, 1000)
                if (n >= 4 && (status[2].toInt() and 0xFF or (status[3].toInt() and 0xFF shl 8)) == 0x2001) return
                Thread.sleep(100)
            }
        }
    }
}

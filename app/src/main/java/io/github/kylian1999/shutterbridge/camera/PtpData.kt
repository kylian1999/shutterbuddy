package io.github.kylian1999.shutterbridge.camera

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter

/** Parsing of PTP datasets. */
object PtpData {
    class ObjectInfo(
        val format: Int,
        val size: Long,
        val parent: Int,
        val name: String,
        val captureDate: String?,
        val modificationDate: String?,
    ) {
        val isFolder: Boolean get() = format == FORMAT_ASSOCIATION
        val cameraTime: Long get() = parseDate(captureDate ?: modificationDate)
    }

    private const val FORMAT_ASSOCIATION = 0x3001

    /** The extension that goes with a PTP object format, for a file without a name. */
    fun extensionOf(format: Int): String? = when (format) {
        0x3801, 0x3808 -> "JPG"
        0xB101 -> "ARW"
        0xB110 -> "HIF"
        0xB982 -> "MP4"
        0x300D -> "MOV"
        else -> null
    }

    /** A counted list of numbers, such as object handles; null when it is cut short. */
    fun intArray(data: ByteArray): IntArray? {
        if (data.size < 4) return null
        val bb = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)
        val n = bb.int
        if (n < 0 || data.size < 4 + 4L * n) return null
        return IntArray(n) { bb.int }
    }

    fun objectInfo(data: ByteArray): ObjectInfo? = runCatching {
        val bb = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)
        val format = bb.getShort(4).toInt() and 0xFFFF
        val size = bb.getInt(8).toLong() and 0xFFFFFFFFL
        val parent = bb.getInt(38)
        bb.position(52)
        val name = string(bb)
        val capture = string(bb).ifEmpty { null }
        val modified = string(bb).ifEmpty { null }
        ObjectInfo(format, size, parent, name, capture, modified)
    }.getOrNull()

    /**
     * The answer to GetObjectPropList: name, size, type and date of many objects at once. Null
     * when it cannot be read to the end; objects with something missing are left out.
     *
     * A ZV-E10 writes an empty text as a length of 1 without the character that should follow,
     * which cannot be told apart from the real thing on the spot. So it is read by the book
     * first, and then the way that camera does it: only the right way ends exactly at the end.
     * [onFailure] is told where it went wrong when neither works.
     */
    fun objectPropList(data: ByteArray, onFailure: (String) -> Unit = {}): Map<Int, ObjectInfo>? {
        val failures = ArrayList<String>()
        for (bareEmpty in listOf(false, true)) {
            val bb = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)
            runCatching { objectPropList(bb, bareEmpty) }.onSuccess { return it }.onFailure { e ->
                val at = bb.position()
                val around = data.copyOfRange((at - 48).coerceAtLeast(0), (at + 16).coerceAtMost(data.size))
                failures += "at $at of ${data.size} ($e): ${around.joinToString("") { "%02x".format(it) }}"
            }
        }
        failures.forEach(onFailure)
        return null
    }

    private fun objectPropList(bb: ByteBuffer, bareEmpty: Boolean): Map<Int, ObjectInfo> {
        val found = LinkedHashMap<Int, HashMap<Int, Any>>()
        repeat(bb.int) {
            val handle = bb.int
            val property = bb.short.toInt() and 0xFFFF
            found.getOrPut(handle) { HashMap() }[property] = value(bb, bb.short.toInt() and 0xFFFF, bareEmpty)
        }
        require(!bb.hasRemaining()) { "${bb.remaining()} bytes left" }
        val all = LinkedHashMap<Int, ObjectInfo>()
        for ((handle, p) in found) {
            val format = p[0xDC02] as? Long ?: continue
            val size = p[0xDC04] as? Long ?: continue
            val name = p[0xDC07] as? String ?: continue
            val date = p[0xDC08] as? String
            if (date == null && format.toInt() != FORMAT_ASSOCIATION && (name.isNotEmpty() || size > 0)) continue
            all[handle] = ObjectInfo(format.toInt(), size, 0, name, date?.ifEmpty { null }, null)
        }
        return all
    }

    /** One value of the PTP data type [type]: a String, a Long, or Unit for what the app has no use for. */
    private fun value(bb: ByteBuffer, type: Int, bareEmpty: Boolean): Any = when (type) {
        1, 2 -> bb.get().toLong() and 0xFF
        3, 4 -> bb.short.toLong() and 0xFFFF
        5, 6 -> bb.int.toLong() and 0xFFFFFFFFL
        7, 8 -> bb.long
        9, 10 -> bb.position(bb.position() + 16).let { }
        0xFFFF -> if (bareEmpty && bb.get(bb.position()).toInt() == 1) { bb.get(); "" } else string(bb)
        in 0x4001..0x400A -> { val n = bb.int; require(n >= 0); repeat(n) { value(bb, type - 0x4000, bareEmpty) } }
        else -> throw IllegalArgumentException("data type $type")
    }

    private fun string(bb: ByteBuffer): String {
        if (!bb.hasRemaining()) return ""
        val chars = bb.get().toInt() and 0xFF
        if (chars == 0) return ""
        val bytes = ByteArray(chars * 2).also { bb.get(it) }
        return String(bytes, Charsets.UTF_16LE).substringBefore('\u0000')
    }

    /** StorageInfo dataset: (capacity, free bytes). */
    fun storageInfo(data: ByteArray): Pair<Long, Long>? {
        if (data.size < 22) return null
        val bb = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)
        // Over Wi-Fi a ZV-E10 reports 0 for both: unknown rather than a full card.
        return (bb.getLong(6) to bb.getLong(14)).takeIf { it.first > 0 }
    }

    /**
     * Battery level from a DevicePropDesc dataset for BatteryLevel (0x5001), as a percentage.
     * Cameras give a range (often 0–100, sometimes a few bars); scale the current value in it.
     */
    fun batteryPercent(data: ByteArray): Int? = runCatching {
        val bb = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)
        if ((bb.getShort(0).toInt() and 0xFFFF) != 0x5001) return null
        val type = bb.getShort(2).toInt() and 0xFFFF
        val size = when (type) { 1, 2 -> 1; 3, 4 -> 2; 5, 6 -> 4; else -> return null }
        fun value(at: Int): Int = when (size) {
            1 -> if (type == 1) data[at].toInt() else data[at].toInt() and 0xFF
            2 -> if (type == 3) bb.getShort(at).toInt() else bb.getShort(at).toInt() and 0xFFFF
            else -> bb.getInt(at)
        }
        var at = 5 + size // code, type, get/set, factory default
        val current = value(at); at += size
        val form = data[at].toInt(); at += 1
        if (form == 1 && data.size >= at + 2 * size) {
            val min = value(at); val max = value(at + size)
            if (max > min) return ((current - min) * 100 / (max - min)).coerceIn(0, 100)
        }
        current.takeIf { it in 0..100 }
    }.getOrNull()

    private val DATE: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss")

    /** A PTP date ("20210714T204954", maybe with tenths or a zone suffix) as [CameraClock] time; 0 if unreadable. */
    fun parseDate(text: String?): Long {
        if (text == null || text.length < 15) return 0L
        return runCatching { CameraClock.toMillis(LocalDateTime.parse(text.substring(0, 15), DATE)) }.getOrDefault(0L)
    }

    /** A string property as GetObjectPropValue returns it, such as the file name. */
    fun propString(data: ByteArray): String =
        runCatching { string(ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)) }.getOrDefault("")
}

package io.github.kylian1999.shutterbridge.camera

import io.github.kylian1999.shutterbridge.R
import io.github.kylian1999.shutterbridge.tr
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.text.DecimalFormatSymbols
import java.util.Locale

/** One camera setting as the camera describes it. */
data class CameraProp(
    val code: Int,
    val type: Int,
    val writable: Boolean,
    val enabled: Boolean,
    val value: Long,
    /** Values the camera accepts now, for list settings. */
    val choices: List<Long> = emptyList(),
    val range: LongRange? = null,
    val step: Long = 1,
    /** The camera's own words for its values, for cameras that speak in text instead of numbers. */
    val texts: Map<Long, String>? = null,
) {
    val canChange: Boolean get() = writable && enabled && (choices.size > 1 || range != null)

    /** A value as the camera would show it. */
    fun text(value: Long = this.value): String = texts?.get(value) ?: SonyProps.format(code, value)
}

/** Sony's extended property datasets, and how to show their values. */
object SonyProps {
    const val WHITE_BALANCE = 0x5005
    const val F_NUMBER = 0x5007
    const val FOCUS_MODE = 0x500A
    const val EXPOSURE_MODE = 0x500E
    const val EXPOSURE_BIAS = 0x5010
    const val SHUTTER = 0xD20D
    const val ISO = 0xD21E
    const val DRIVE = 0x5013
    const val METERING = 0x500B
    const val FOCUS_AREA = 0xD22C
    const val BATTERY = 0xD218
    const val SHOTS_LEFT = 0xD249
    const val MOVIE_RECORDING = 0xD21D
    /** What the autofocus is doing: 1 nothing, 2 and 6 in focus, 3 cannot focus, 5 following. */
    const val FOCUS_FOUND = 0xD213

    /** The settings the remote shows, in this order; each camera shows the ones it has. */
    val DIALS = listOf(
        EXPOSURE_MODE, F_NUMBER, SHUTTER, ISO, EXPOSURE_BIAS, WHITE_BALANCE, FOCUS_MODE, DRIVE, FOCUS_AREA, METERING,
    )

    const val MANUAL_FOCUS = 1L

    /** Settings with many special values: only those with a name can be chosen from the app. */
    fun hasName(code: Int, value: Long): Boolean = when (code) {
        DRIVE -> drive(value) != null
        FOCUS_AREA -> focusArea(value) != null
        METERING -> metering(value) != null
        else -> true
    }

    // Newer cameras put a group number in the upper half; the lower half is the same everywhere.
    private fun drive(value: Long): String? = when ((value and 0xFFFF).toInt()) {
        0x0001 -> tr(R.string.drive_single)
        0x0002, 0x8011 -> tr(R.string.drive_continuous, "Hi")
        0x8010 -> tr(R.string.drive_continuous, "Hi+")
        0x8015 -> tr(R.string.drive_continuous, "Mid")
        0x8012 -> tr(R.string.drive_continuous, "Lo")
        0x8013 -> tr(R.string.drive_continuous, "").trim()
        0x8014 -> tr(R.string.drive_continuous, "SP")
        0x8005 -> tr(R.string.drive_timer, 2)
        0x8003 -> tr(R.string.drive_timer, 5)
        0x8004 -> tr(R.string.drive_timer, 10)
        else -> null
    }

    private fun focusArea(value: Long): String? = when (value.toInt()) {
        0x0001 -> tr(R.string.area_wide)
        0x0002 -> tr(R.string.area_zone)
        0x0003 -> tr(R.string.area_center)
        0x0101 -> tr(R.string.area_spot, "S")
        0x0102 -> tr(R.string.area_spot, "M")
        0x0103 -> tr(R.string.area_spot, "L")
        0x0104 -> tr(R.string.area_spot, "+")
        else -> null
    }

    private fun metering(value: Long): String? = when (value.toInt()) {
        0x0003, 0x8001 -> tr(R.string.metering_multi)
        0x0002, 0x8002 -> tr(R.string.area_center)
        0x0004, 0x8004 -> "Spot"
        0x8005 -> "Spot L"
        0x8003 -> tr(R.string.metering_average)
        0x8006 -> tr(R.string.metering_highlight)
        else -> null
    }

    private val SIZES = mapOf(1 to 1, 2 to 1, 3 to 2, 4 to 2, 5 to 4, 6 to 4, 7 to 8, 8 to 8)

    private fun read(bb: ByteBuffer, type: Int): Long = when (type) {
        1 -> bb.get().toLong()
        2 -> bb.get().toLong() and 0xFF
        3 -> bb.short.toLong()
        4 -> bb.short.toLong() and 0xFFFF
        5 -> bb.int.toLong()
        6 -> bb.int.toLong() and 0xFFFFFFFFL
        7, 8 -> bb.long
        0xFFFF -> { val n = bb.get().toInt() and 0xFF; bb.position(bb.position() + 2 * n); 0L }
        else -> if (type and 0x4000 != 0) {
            val n = bb.int
            if (n < 0 || n > bb.remaining()) throw IOException("array of $n")
            repeat(n) { read(bb, type and 0x0FFF) }
            0L
        } else throw IOException("type %04x".format(type))
    }

    /** Parses SDIO_GetAllExtDevicePropInfo: a 64-bit count, then one descriptor per setting. */
    fun parseAll(data: ByteArray): List<CameraProp> {
        val out = ArrayList<CameraProp>()
        if (data.size < 8) return out
        val bb = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)
        val count = bb.long
        try {
            repeat(count.coerceIn(0, 1000).toInt()) {
                val code = bb.short.toInt() and 0xFFFF
                val type = bb.short.toInt() and 0xFFFF
                val getSet = bb.get().toInt()
                val enabled = bb.get().toInt()
                read(bb, type) // factory default
                val current = read(bb, type)
                when (bb.get().toInt()) {
                    1 -> {
                        val min = read(bb, type); val max = read(bb, type); val step = read(bb, type)
                        out += CameraProp(code, type, getSet == 1, enabled == 1, current,
                            range = if (max >= min) min..max else null, step = step.coerceAtLeast(1))
                    }
                    2 -> {
                        // Two lists: values that can be shown, and values that can be set now.
                        var settable = emptyList<Long>()
                        repeat(2) { i ->
                            val n = bb.short.toInt() and 0xFFFF
                            val values = List(n) { read(bb, type) }
                            if (i == 1) settable = values
                        }
                        out += CameraProp(code, type, getSet == 1, enabled == 1, current, choices = settable)
                    }
                    else -> out += CameraProp(code, type, getSet == 1, enabled == 1, current)
                }
            }
        } catch (e: Exception) {
            // Keep what was read; a later model may add a type we don't know.
        }
        return out
    }

    fun encode(type: Int, value: Long): ByteArray {
        val size = SIZES[type] ?: 4
        val bb = ByteBuffer.allocate(size).order(ByteOrder.LITTLE_ENDIAN)
        when (size) {
            1 -> bb.put(value.toByte())
            2 -> bb.putShort(value.toShort())
            4 -> bb.putInt(value.toInt())
            else -> bb.putLong(value)
        }
        return bb.array()
    }

    /** The JPEG inside a live view object: offset and size of the image come first. */
    fun liveViewJpeg(data: ByteArray): ByteArray? {
        if (data.size < 8) return null
        val bb = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)
        val offset = bb.getInt(0)
        val size = bb.getInt(4)
        if (offset < 8 || size <= 0 || offset.toLong() + size > data.size) return null
        return data.copyOfRange(offset, offset + size)
    }

    fun label(code: Int): String = when (code) {
        F_NUMBER -> tr(R.string.prop_aperture)
        SHUTTER -> tr(R.string.prop_shutter)
        ISO -> "ISO"
        EXPOSURE_BIAS -> tr(R.string.prop_exposure)
        WHITE_BALANCE -> tr(R.string.prop_wb)
        FOCUS_MODE -> tr(R.string.prop_focus)
        EXPOSURE_MODE -> tr(R.string.prop_mode)
        DRIVE -> tr(R.string.prop_drive)
        FOCUS_AREA -> tr(R.string.prop_focus_area)
        METERING -> tr(R.string.prop_metering)
        else -> "%04X".format(code)
    }

    /** A value as the camera would show it. */
    fun format(code: Int, value: Long): String = when (code) {
        F_NUMBER -> if (value == 0L || value >= 0xFFFE) "--" else "f/" + trim(value / 100.0)
        SHUTTER -> when {
            value == 0L -> "BULB"
            value == 0xFFFFFFFFL -> "--"
            else -> {
                val num = (value ushr 16) and 0xFFFF
                val den = value and 0xFFFF
                when {
                    den == 1L -> "${num}\""
                    num == 1L -> "1/$den"
                    num % den == 0L -> "${num / den}\""
                    else -> trim(num.toDouble() / den) + "\""
                }
            }
        }
        ISO -> {
            val iso = value and 0xFFFFFF
            if (iso == 0xFFFFFFL) "AUTO" else iso.toString()
        }
        EXPOSURE_BIAS -> {
            val v = value.toShort() / 1000.0
            when {
                v == 0.0 -> "±0"
                v > 0 -> "+" + trim(v)
                else -> "−" + trim(-v)
            }
        }
        WHITE_BALANCE -> when (value.toInt()) {
            0x0002 -> tr(R.string.wb_auto)
            0x0004 -> tr(R.string.wb_daylight)
            0x8011 -> tr(R.string.wb_shade)
            0x8010 -> tr(R.string.wb_cloudy)
            0x0006 -> tr(R.string.wb_incandescent)
            0x8001 -> tr(R.string.wb_fl_warm)
            0x8002 -> tr(R.string.wb_fl_cool)
            0x8003 -> tr(R.string.wb_fl_day_white)
            0x8004 -> tr(R.string.wb_fl_daylight)
            0x0007 -> tr(R.string.wb_flash)
            0x8030 -> tr(R.string.wb_underwater)
            0x8012 -> tr(R.string.wb_kelvin)
            0x8020, 0x8021, 0x8022, 0x8023 -> tr(R.string.wb_custom, value.toInt() - 0x801F)
            else -> "%04X".format(value)
        }
        FOCUS_MODE -> when (value.toInt()) {
            0x0001 -> "MF"
            0x0002 -> "AF-S"
            0x8004 -> "AF-C"
            0x8005 -> "AF-A"
            0x8006 -> "DMF"
            else -> "%04X".format(value)
        }
        EXPOSURE_MODE -> when (value.toInt()) {
            0x0001 -> "M"
            0x0002 -> "P"
            0x0003 -> "A"
            0x0004 -> "S"
            0x8000 -> "AUTO"
            0x8001 -> "AUTO+"
            0x8050 -> tr(R.string.mode_movie, "P")
            0x8051 -> tr(R.string.mode_movie, "A")
            0x8052 -> tr(R.string.mode_movie, "S")
            0x8053 -> tr(R.string.mode_movie, "M")
            0x8054 -> tr(R.string.mode_movie, "AUTO")
            0x8084 -> "S&Q P"
            0x8085 -> "S&Q A"
            0x8086 -> "S&Q S"
            0x8087 -> "S&Q M"
            else -> "%X".format(value)
        }
        DRIVE -> drive(value) ?: "%X".format(value)
        FOCUS_AREA -> focusArea(value) ?: "%X".format(value)
        METERING -> metering(value) ?: "%X".format(value)
        else -> value.toString()
    }

    private fun trim(v: Double): String {
        val s = String.format(Locale.ROOT, "%.1f", v)
        val sep = DecimalFormatSymbols.getInstance().decimalSeparator
        return (if (s.endsWith(".0")) s.dropLast(2) else s).replace('.', sep)
    }
}

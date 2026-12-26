package io.github.kylian1999.shutterbridge.geo

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.UUID
import kotlin.math.roundToInt

/**
 * Sony's Bluetooth LE "Location Information Link": the phone sends its position and the
 * time to the camera, which writes them into every photo and video and sets its clock.
 *
 * Layout from whc2001/ILCE7M3ExternalGps (reverse-engineered from Imaging Edge Mobile).
 * The ZV-E10 announces the function as "LocationInfoFromSmartPhone" version 1.1.
 */
object SonyBle {
    const val SONY_COMPANY_ID = 0x012D

    val LOCATION_SERVICE: UUID = UUID.fromString("8000dd00-dd00-ffff-ffff-ffffffffffff")
    val PAIRING_SERVICE: UUID = UUID.fromString("8000ee00-ee00-ffff-ffff-ffffffffffff")
    /** The camera's Bluetooth remote (MENU → Network → Bluetooth Rmt Ctrl must be On). */
    val REMOTE_SERVICE: UUID = UUID.fromString("8000ff00-ff00-ffff-ffff-ffffffffffff")
    val CCCD: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

    const val STATUS = 0xDD01 // notify: location link on/off on the camera
    const val LOCATION = 0xDD11 // write: the location packet
    const val CONFIG = 0xDD21 // read: whether the camera wants time zone and DST
    const val LOCK = 0xDD30 // newer firmware: write 1 before sending, 0 when done
    const val ENABLE = 0xDD31
    const val PAIR = 0xEE01
    // Wi-Fi handover (service 8000CC00): the camera's own network name and password.
    const val WIFI_STATUS_OLD = 0xCC05 // notify, older cameras (e.g. ZV-E10)
    const val WIFI_SSID = 0xCC06 // read: 3-byte header, then ASCII; fails while Wi-Fi is off
    const val WIFI_PASSWORD = 0xCC07 // read: same layout
    const val WIFI_ON = 0xCC08 // write 01: newer cameras switch their Wi-Fi on
    const val CAMERA_STATUS = 0xCC09 // notify/read, newer cameras: type-1 records carry the Wi-Fi state

    /** A Wi-Fi name or password from CC06/CC07: ASCII after a 3-byte record header. */
    fun wifiText(raw: ByteArray?): String? {
        if (raw == null || raw.size <= 3) return null
        val text = String(raw, 3, raw.size - 3, Charsets.US_ASCII).trimEnd('\u0000').trim()
        return text.takeIf { it.isNotEmpty() && it.all { c -> c.code in 0x20..0x7E } }
    }

    const val REMOTE_COMMAND = 0xFF01 // write: button presses
    const val REMOTE_STATUS = 0xFF02 // notify: 02 3F xx focus, 02 A0 xx shutter, 02 D5 xx recording (0x20 = on)

    // Button presses as Sony's own Bluetooth remotes send them: release, then press.
    val FOCUS_UP = byteArrayOf(0x01, 0x06)
    val FOCUS_DOWN = byteArrayOf(0x01, 0x07)
    val SHUTTER_UP = byteArrayOf(0x01, 0x08)
    val SHUTTER_DOWN = byteArrayOf(0x01, 0x09)
    val RECORD_UP = byteArrayOf(0x01, 0x0E)
    val RECORD_DOWN = byteArrayOf(0x01, 0x0F)

    /** Starts pairing on a camera that shows its Bluetooth pairing screen. */
    val PAIR_COMMAND = byteArrayOf(0x06, 0x08, 0x01, 0x00, 0x00, 0x00, 0x00)

    /** The 16-bit short id of a characteristic UUID such as 0000dd11-0000-1000-8000-00805f9b34fb. */
    fun shortId(uuid: UUID): Int = ((uuid.mostSignificantBits ushr 32) and 0xFFFF).toInt()

    /** True if the camera's DD21 answer asks for time zone and DST fields. */
    fun wantsTimeZone(config: ByteArray?): Boolean =
        config != null && config.size >= 5 && (config[4].toInt() and 0x02) != 0

    /**
     * The location packet: big-endian, 95 bytes with time zone fields, 91 without.
     * Time is UTC; the zone gives the camera its standard offset and the DST shift.
     */
    fun locationPacket(lat: Double, lon: Double, utcMillis: Long, zone: ZoneId, withTimeZone: Boolean): ByteArray {
        val size = if (withTimeZone) 95 else 91
        val bb = ByteBuffer.allocate(size).order(ByteOrder.BIG_ENDIAN)
        bb.putShort((size - 2).toShort())
        bb.put(byteArrayOf(0x08, 0x02, 0xFC.toByte()))
        bb.put(if (withTimeZone) 0x03 else 0x00)
        bb.put(byteArrayOf(0x00, 0x00, 0x10, 0x10, 0x10))
        bb.putInt((lat * 1e7).roundToInt())
        bb.putInt((lon * 1e7).roundToInt())
        val utc = Instant.ofEpochMilli(utcMillis).atOffset(ZoneOffset.UTC)
        bb.putShort(utc.year.toShort())
        bb.put(utc.monthValue.toByte())
        bb.put(utc.dayOfMonth.toByte())
        bb.put(utc.hour.toByte())
        bb.put(utc.minute.toByte())
        bb.put(utc.second.toByte())
        bb.position(91) // 65 zero bytes
        if (withTimeZone) {
            val instant = Instant.ofEpochMilli(utcMillis)
            val rules = zone.rules
            bb.putShort((rules.getStandardOffset(instant).totalSeconds / 60).toShort())
            bb.putShort((rules.getDaylightSavings(instant).seconds / 60).toShort())
        }
        return bb.array()
    }

    /**
     * Reads Sony's advertisement (manufacturer data after the company id): device type
     * 0x0003 is a camera. Returns null for anything else.
     */
    fun parseAdvert(data: ByteArray?): Advert? {
        if (data == null || data.size < 4) return null
        if (data[0].toInt() != 0x03 || data[1].toInt() != 0x00) return null
        var pairingMode = false
        var locationLink: Boolean? = null
        var i = 6
        while (i + 1 < data.size) {
            val type = data[i].toInt() and 0xFF
            if (type == 0) break
            val bits = data[i + 1].toInt() and 0xFF
            if (type == 0x22) {
                // b7 supports pairing, b6 paired, b5 supports location, b4 location enabled
                pairingMode = bits and 0x80 != 0 && bits and 0x40 == 0
                locationLink = bits and 0x10 != 0
            }
            i += 3
        }
        return Advert(pairingMode, locationLink)
    }

    class Advert(val pairingMode: Boolean, val locationLinkOn: Boolean?)
}

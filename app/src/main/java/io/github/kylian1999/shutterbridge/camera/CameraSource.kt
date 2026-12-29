package io.github.kylian1999.shutterbridge.camera

import java.io.Closeable
import java.security.MessageDigest

/** How the app talks to a camera. Remembered per camera, so the next connection tries it first. */
enum class Protocol {
    USB,
    /** PTP over Wi-Fi with Sony's extensions, about 2018 and newer. */
    PTP_IP,
    /** The web services of older cameras: file transfer over UPnP, remote control over JSON. */
    WEB,
}

/** Which camera answered: enough to tell two cameras of the same model apart. */
data class CameraIdentity(
    /** Empty when the camera does not say. */
    val model: String,
    val firmware: String? = null,
    /** Stands for the serial number without giving it away; see [bodyId]. */
    val body: String? = null,
) {
    companion object {
        /**
         * A short fingerprint of a serial number. Its length comes first, because an id is only
         * comparable with one of the same form (USB and Wi-Fi need not report the same thing).
         */
        fun bodyId(serial: String?): String? {
            val s = serial?.trim()?.trimEnd('\u0000')?.uppercase().orEmpty()
            if (s.isEmpty() || s.all { it == '0' || it == '-' || it == ' ' }) return null
            val hash = MessageDigest.getInstance("SHA-256").digest(s.toByteArray())
            return "${s.length}:" + hash.take(8).joinToString("") { "%02x".format(it) }
        }

        /** True when two ids have the same form, so that "different" really means another camera. */
        fun comparable(a: String, b: String) = a.substringBefore(':') == b.substringBefore(':')
    }
}

/** What one reading of the card gave. */
class CardListing(
    /** Photos and videos, newest first. */
    val files: List<CameraFile>,
    /** Files and folders the camera would not describe: the list has gaps then. */
    val unread: Int = 0,
    /** Things on the card without a name or a known type: perhaps photos, perhaps not. */
    val unknown: Int = 0,
) {
    val complete: Boolean get() = unread == 0
    /** Files the camera gave no name for. */
    val unnamed: Int get() = files.count { it.unnamed }
}

/** A connected camera to import from. Requests are done one at a time, from any thread. */
interface CameraSource : FileSource, Closeable {
    val identity: CameraIdentity
    val protocol: Protocol
    val viaWifi: Boolean get() = protocol != Protocol.USB

    /**
     * Reads what is on the card. [known] is the list from last time, to recognise files by.
     * [onProgress] gets the number of objects read so far and the files found up to then.
     */
    fun listFiles(known: List<CameraFile> = emptyList(), onProgress: (Int, List<CameraFile>) -> Unit = { _, _ -> }): CardListing

    /** JPEG thumbnail bytes, or null if the camera has none. */
    fun thumbnail(file: CameraFile): ByteArray?

    /** Battery and card space; fields the camera does not tell are null. */
    fun status(): CameraStatus

    /** Ends the connection at once, from any thread, even in the middle of a transfer. */
    fun abort() = close()
}

data class CameraStatus(
    val batteryPercent: Int? = null,
    val freeBytes: Long? = null,
    val capacityBytes: Long? = null,
)

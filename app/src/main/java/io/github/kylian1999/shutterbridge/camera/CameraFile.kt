package io.github.kylian1999.shutterbridge.camera

import android.os.ParcelFileDescriptor
import java.io.IOException
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.concurrent.atomic.AtomicBoolean

enum class MediaKind {
    PHOTO, RAW, VIDEO;

    companion object {
        /** What a file on the card is, by its extension; null for anything the app does not import. */
        fun of(name: String): MediaKind? = when (name.substringAfterLast('.', "").uppercase()) {
            "JPG", "JPEG", "HIF", "HEIF", "HEIC" -> PHOTO
            "ARW", "SR2", "SRF" -> RAW
            // Over USB any camera works that speaks MTP, so know the other brands' RAW files too.
            "DNG", "CR2", "CR3", "NEF", "NRW", "RAF", "ORF", "RW2", "PEF" -> RAW
            "MP4", "MOV", "MTS", "M2TS" -> VIDEO
            else -> null
        }
    }
}

data class CameraFile(
    val handle: Int,
    val name: String,
    val size: Long,
    /** What the camera's clock showed when the file was made; see [CameraClock]. */
    val cameraTime: Long,
    val kind: MediaKind,
    /** Separate thumbnail file on the card (Sony stores video thumbnails in M4ROOT/THMBNL). */
    val thumbHandle: Int? = null,
    /** From last time's list: it can be looked at, but the camera has not confirmed it yet. */
    val cached: Boolean = false,
    /** The camera gave no name for it; [name] comes from last time or was made up from the date. */
    val unnamed: Boolean = false,
    /** From last time's list: how many readings with gaps it has not turned up in since. */
    val missed: Int = 0,
) {
    /** Identifies a file across sessions, connections and time zones. */
    val key: String get() = "$name|$size|$cameraTime"
    val extension: String get() = name.substringAfterLast('.', "").uppercase()
}

/**
 * A camera stores the time on its own clock, without a time zone. The app keeps that clock time
 * as milliseconds "as if it were UTC", so it never changes when the phone's time zone does.
 */
object CameraClock {
    fun toMillis(clock: LocalDateTime): Long = clock.toInstant(ZoneOffset.UTC).toEpochMilli()
    fun toLocal(millis: Long): LocalDateTime = LocalDateTime.ofInstant(Instant.ofEpochMilli(millis), ZoneOffset.UTC)

    /** Android reads camera dates in the phone's time zone; this gets the camera's clock back. */
    fun fromPhoneMillis(millis: Long, zone: ZoneId = ZoneId.systemDefault()): Long =
        if (millis <= 0) 0 else toMillis(LocalDateTime.ofInstant(Instant.ofEpochMilli(millis), zone))
}

/** The camera is there and answers, but refuses this one request: trying other files makes sense. */
class CameraRefusedException(message: String) : IOException(message)

/** Something files can be copied from. */
interface FileSource {
    /**
     * Copies [file] to [target], starting at byte [startAt] (to carry on after reconnecting).
     * [onProgress] gets the number of bytes of the file that are in [target] now.
     */
    fun download(file: CameraFile, target: ParcelFileDescriptor, cancelled: AtomicBoolean, startAt: Long = 0, onProgress: (Long) -> Unit)

    /** The same file in this session: after reconnecting the camera may number files differently. */
    fun relocate(file: CameraFile): CameraFile? = file

    /** False once the connection is lost; a new connection is needed then. */
    val alive: Boolean get() = true
}

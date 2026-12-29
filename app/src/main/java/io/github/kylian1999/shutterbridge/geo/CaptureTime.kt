package io.github.kylian1999.shutterbridge.geo

import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZoneOffset

/**
 * Turns the time on the camera's clock into a real moment.
 *
 * The camera's own time zone setting is not trusted: it is easily left on the wrong area,
 * and a ZV-E10 then writes wrong UTC times into its videos. What is trusted is the time
 * the camera's clock showed. That is read in the time zone of where you were, taken from
 * the route (each fix stores the phone's zone), and in the phone's own zone when there is no route.
 */
object CaptureTime {
    data class Resolved(val epochMillis: Long, val zone: ZoneId) {
        val offset: ZoneOffset get() = zone.rules.getOffset(Instant.ofEpochMilli(epochMillis))

        /** "+01:00", as EXIF OffsetTime* wants it. */
        val offsetText: String get() = offset.id.let { if (it == "Z") "+00:00" else it }
    }

    fun resolve(local: LocalDateTime, track: Track?, fallback: ZoneId = ZoneId.systemDefault()): Resolved {
        var zone = fallback
        // The zone depends on the moment and the moment on the zone; two rounds settle it
        // (the second only matters right around a border crossing).
        repeat(2) {
            val millis = local.atZone(zone).toInstant().toEpochMilli()
            val found = track?.zoneAt(millis) ?: return Resolved(millis, zone)
            if (found.rules.getOffset(local) == zone.rules.getOffset(local)) return Resolved(millis, found)
            zone = found
        }
        return Resolved(local.atZone(zone).toInstant().toEpochMilli(), zone)
    }
}

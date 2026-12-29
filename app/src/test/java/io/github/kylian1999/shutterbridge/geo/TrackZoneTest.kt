package io.github.kylian1999.shutterbridge.geo

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.time.LocalDateTime
import java.time.ZoneId

class TrackZoneTest {
    private val hour = 3_600_000L
    private fun fix(time: Long, zone: String?) = Fix(time, 0.0, 0.0, null, 5f, zone)

    @Test fun zoneIsThatOfTheNearestPointThatHasOne() {
        val track = Track(listOf(fix(0, "Europe/Amsterdam"), fix(10 * hour, null), fix(11 * hour, "Asia/Tokyo"), fix(12 * hour, null)))
        assertEquals("Europe/Amsterdam", track.zoneAt(-hour)?.id)
        assertEquals("Europe/Amsterdam", track.zoneAt(5 * hour)?.id)
        assertEquals("Asia/Tokyo", track.zoneAt(10 * hour)?.id)
        assertEquals("Asia/Tokyo", track.zoneAt(23 * hour)?.id)
        assertNull(track.zoneAt(24 * hour))
        assertNull(Track(emptyList()).zoneAt(0))
        assertNull(Track(listOf(fix(0, "Not/AZone"))).zoneAt(0))
    }

    @Test fun findsThePlaceInALongRoute() {
        val track = Track((0 until 10_000).shuffled().map { Fix(it * 1000L, it.toDouble(), 0.0, null, 5f) })
        for (i in listOf(0, 1, 4_999, 9_998)) assertEquals(i + 0.5, track.locate(i * 1000L + 500, 5_000)!!.lat, 1e-9)
        assertEquals(9_999.0, track.locate(10_003_000, 5_000)!!.lat, 0.0)
        assertNull(track.locate(10_005_000, 5_000))
        assertEquals("exactly on a point", 7.0, track.locate(7_000, 0)!!.lat, 0.0)
    }

    @Test fun summerTimeChangeSettles() {
        val zone = ZoneId.of("Europe/Amsterdam")
        val local = LocalDateTime.parse("2026-03-29T03:30:00")
        val at = local.atZone(zone).toInstant().toEpochMilli()
        val r = CaptureTime.resolve(local, Track(listOf(fix(at, "Europe/Amsterdam"))), ZoneId.of("America/New_York"))
        assertEquals(at, r.epochMillis); assertEquals("+02:00", r.offsetText)
    }
}

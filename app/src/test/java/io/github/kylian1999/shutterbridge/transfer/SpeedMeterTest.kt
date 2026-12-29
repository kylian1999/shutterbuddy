package io.github.kylian1999.shutterbridge.transfer

import org.junit.Assert.assertEquals
import org.junit.Test

class SpeedMeterTest {
    @Test fun followsWhatHappensNow() {
        val meter = SpeedMeter(windowMs = 10_000)
        assertEquals("nothing known yet", 0.0, meter.update(0, 0), 0.0)
        var speed = 0.0
        for (s in 1..60) speed = meter.update(s * 1000L, s * 1_000_000L)
        assertEquals(1_000_000.0, speed, 1.0)
        // The connection drops for a minute, then comes back twice as fast.
        for (s in 121..140) speed = meter.update(s * 1000L, 60_000_000L + (s - 120) * 2_000_000L)
        assertEquals(2_000_000.0, speed, 1.0)
    }

    @Test fun aFileThatStartsOverDoesNotCountBackwards() {
        val meter = SpeedMeter()
        meter.update(0, 0); meter.update(1000, 5_000_000)
        assertEquals(0.0, meter.update(2000, 0), 0.0)
        assertEquals(1_000_000.0, meter.update(3000, 1_000_000), 1.0)
    }
}

package io.github.kylian1999.shutterbridge.camera

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** Answers a ZV-E10 gave over Wi-Fi. */
class ObjectPropListTest {
    private fun bytes(hex: String) = hex.chunked(2).map { it.toInt(16).toByte() }.toByteArray()

    /** One photo: the last property is an empty text, a length of 1 with nothing after it. */
    private val photo = "e30b004001dc060001000100e30b004002dc040001b1e30b004003dc04000000e30b004004dc080000fb770100000000" +
        "e30b004007dcffff0d440053004300300035003000300037002e004100520057000000" +
        "e30b004008dcffff103200300032003600310032003200390054003100340033003000340039000000" +
        "e30b004087dc060070170000e30b004088dc0600a00f0000e30b0040d3dc060000000000e30b004044dcffff01"

    /** A deleted one: nothing left but its type. */
    private val deleted = "530b004001dc060001000100530b004002dc040001b1530b004003dc04000000530b004004dc08000000000000000000530b004007dcffff01"

    @Test fun readsAPhotoAndADeletedOne() {
        val all = PtpData.objectPropList(bytes("0f000000$deleted$photo")) { fail("nothing went wrong: $it") }!!
        val info = all.getValue(0x40000BE3)
        assertEquals("DSC05007.ARW", info.name)
        assertEquals(0xB101, info.format)
        assertEquals(0x0177FB00L, info.size)
        assertEquals(PtpData.parseDate("20261229T143049"), info.cameraTime)
        val gone = all.getValue(0x40000B53)
        assertEquals("", gone.name); assertEquals(0L, gone.size); assertEquals(0L, gone.cameraTime)
    }

    @Test fun saysWhereItWentWrong() {
        val said = ArrayList<String>()
        assertNull(PtpData.objectPropList(bytes("0f000000$deleted$photo").copyOf(100)) { said += it })
        assertEquals(2, said.size); assertTrue(said[1], said[1].contains("of 100"))
        assertNull(PtpData.objectPropList(ByteArray(0)))
    }
}

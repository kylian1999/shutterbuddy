package io.github.kylian1999.shutterbridge.camera

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.SocketException
import java.net.SocketTimeoutException

class WifiBlockedTest {
    @Test fun vpnLockdownIsRecognised() {
        // As seen on a Pixel with a VPN and "Block connections without VPN" on.
        val e = SocketException("Binding socket to network 166 failed: EPERM (Operation not permitted)")
        assertTrue(AndroidWifi.isPermissionDenied(e))
        assertTrue(AndroidWifi.isPermissionDenied(IOException("open failed", e)))
    }

    @Test fun otherFailuresAreNot() {
        assertFalse(AndroidWifi.isPermissionDenied(SocketTimeoutException("connect timed out")))
        assertFalse(AndroidWifi.isPermissionDenied(IOException("Connection refused")))
    }
}

package io.github.kylian1999.shutterbridge.camera

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BssidTest {
    @Test fun realAddressIsUsable() = assertTrue(WifiLink.usableBssid("fc:f1:52:8a:61:31"))
    @Test fun hiddenAddressIsNot() = assertFalse(WifiLink.usableBssid("02:00:00:00:00:00"))
    @Test fun emptyOrBroadcastIsNot() {
        assertFalse(WifiLink.usableBssid(""))
        assertFalse(WifiLink.usableBssid("00:00:00:00:00:00"))
        assertFalse(WifiLink.usableBssid("ff:ff:ff:ff:ff:ff"))
        assertFalse(WifiLink.usableBssid("<unknown ssid>"))
    }
}

package io.github.kylian1999.shutterbridge.camera

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BssidTest {
    @Test fun realAddressIsUsable() = assertTrue(AndroidWifi.usableBssid("fc:f1:52:8a:61:31"))
    @Test fun hiddenAddressIsNot() = assertFalse(AndroidWifi.usableBssid("02:00:00:00:00:00"))
    @Test fun emptyOrBroadcastIsNot() {
        assertFalse(AndroidWifi.usableBssid(""))
        assertFalse(AndroidWifi.usableBssid("00:00:00:00:00:00"))
        assertFalse(AndroidWifi.usableBssid("ff:ff:ff:ff:ff:ff"))
        assertFalse(AndroidWifi.usableBssid("<unknown ssid>"))
    }
}

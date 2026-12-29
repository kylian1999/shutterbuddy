package io.github.kylian1999.shutterbridge.geo

import android.app.Application
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.os.Looper
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import java.time.Duration

/** The Bluetooth connection when the camera or the phone does not do what it should. */
@RunWith(RobolectricTestRunner::class)
class GattSessionTest {
    private val app: Application = RuntimeEnvironment.getApplication()
    private val device: BluetoothDevice = app.getSystemService(BluetoothManager::class.java).adapter.getRemoteDevice("11:22:33:44:55:66")
    private var ready = 0
    private var gone = 0
    private val session = GattSession(app, device, autoConnect = true, listener = object : GattSession.Listener {
        override fun onReady(session: GattSession) { ready++ }
        override fun onDisconnected(session: GattSession) { gone++ }
    }).also { it.connect() }
    private val gatt: BluetoothGatt = shadowOf(device).bluetoothGatts.single()
    private val callback get() = shadowOf(gatt).gattCallback

    private fun idle(seconds: Long) = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(seconds))
    private fun state(new: Int) { callback.onConnectionStateChange(gatt, BluetoothGatt.GATT_SUCCESS, new); idle(0) }

    @Test fun aRequestNobodyCanAnswerIsAnswered() {
        var answer: ByteArray? = byteArrayOf(1)
        session.read(SonyBle.WIFI_SSID) { answer = it }
        idle(0)
        assertNull(answer)
    }

    @Test fun readyOncePerConnection() {
        state(BluetoothProfile.STATE_CONNECTED)
        callback.onServicesDiscovered(gatt, BluetoothGatt.GATT_SUCCESS); idle(60)
        assertEquals(1, ready); assertEquals(0, gone)
        state(BluetoothProfile.STATE_DISCONNECTED)
        assertEquals(1, gone)
    }

    /** Connected, but the camera never tells what it offers: let go, and look for it again. */
    @Test fun aStuckConnectionStartsAgain() {
        gatt.connect(); idle(20)
        assertEquals("not too soon", 0, gone)
        idle(6)
        assertEquals(1, gone); assertFalse(shadowOf(gatt).isConnected)
        idle(3)
        assertTrue("waits for the camera again", shadowOf(gatt).isConnected)
        callback.onServicesDiscovered(gatt, BluetoothGatt.GATT_SUCCESS); idle(60)
        assertEquals(1, ready); assertEquals(1, gone)
    }

    @Test fun nothingHappensAnyMoreAfterClosing() {
        state(BluetoothProfile.STATE_CONNECTED)
        session.close(); idle(60)
        assertEquals(0, ready); assertEquals(0, gone)
    }
}

package io.github.kylian1999.shutterbridge.geo

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothProfile
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import io.github.kylian1999.shutterbridge.data.DiagLog
import java.util.ArrayDeque

/**
 * A GATT connection with a queue: Android allows one request at a time, so requests wait
 * for the previous answer. All callbacks arrive on the main thread.
 */
@SuppressLint("MissingPermission") // callers check BLUETOOTH_CONNECT
class GattSession(
    private val context: Context,
    private val device: BluetoothDevice,
    private val autoConnect: Boolean,
    private val listener: Listener,
) {
    interface Listener {
        /** Services are discovered and the MTU is set: the session can be used. */
        fun onReady(session: GattSession)
        fun onDisconnected(session: GattSession)
        fun onNotify(id: Int, value: ByteArray) {}
    }

    private val main = Handler(Looper.getMainLooper())
    private var gatt: BluetoothGatt? = null
    private val queue = ArrayDeque<Op>()
    private var current: Op? = null
    /** Services are looked up once per connection; the camera can change the MTU again later. */
    private var discovering = false
    /** After giving up on a connection that did not get going: look for the camera again. */
    private var again = false
    /** Phones exist that never answer the request for a larger MTU. */
    private val withoutMtu = Runnable { gatt?.takeIf { connected }?.let(::discover) }
    private val stuck = Runnable { gatt?.takeIf { connected }?.let(::restart) }
    @Volatile var connected = false
        private set

    val name: String? get() = device.name

    private sealed class Op(val c: BluetoothGattCharacteristic) {
        class Read(c: BluetoothGattCharacteristic, val done: (ByteArray?) -> Unit) : Op(c)
        class Write(c: BluetoothGattCharacteristic, val value: ByteArray, val done: (Boolean) -> Unit) : Op(c)
        class Notify(c: BluetoothGattCharacteristic, val done: (Boolean) -> Unit) : Op(c)

        fun fail() = when (this) {
            is Read -> done(null)
            is Write -> done(false)
            is Notify -> done(false)
        }
    }

    fun connect() {
        gatt = device.connectGatt(context, autoConnect, callback, BluetoothDevice.TRANSPORT_LE)
    }

    fun close() {
        main.post {
            connected = false
            again = false
            main.removeCallbacks(withoutMtu); main.removeCallbacks(stuck)
            runCatching { gatt?.disconnect() }
            runCatching { gatt?.close() }
            gatt = null
            dropRequests()
        }
    }

    private fun discover(g: BluetoothGatt) {
        if (discovering) return
        discovering = true
        g.discoverServices()
    }

    /**
     * Connected, but the camera does not tell what it offers. Disconnecting by hand also ends
     * Android's own waiting for the camera, so that has to be asked for again afterwards.
     */
    private fun restart(g: BluetoothGatt) {
        Log.w(TAG, "No services from the camera; connecting again")
        again = autoConnect
        g.disconnect()
    }

    /** Nobody will answer these any more: tell whoever is waiting. */
    private fun dropRequests() {
        val waiting = listOfNotNull(current) + queue
        current = null
        queue.clear()
        waiting.forEach { it.fail() }
    }

    /** The characteristic with short id [id] (e.g. 0xDD11) in any service, or null. */
    fun find(id: Int): BluetoothGattCharacteristic? =
        gatt?.services?.firstNotNullOfOrNull { s -> s.characteristics.firstOrNull { SonyBle.shortId(it.uuid) == id } }

    fun hasService(uuid: java.util.UUID) = gatt?.getService(uuid) != null

    /** Services and their characteristics, for the diagnostics report. */
    fun describe(): List<String> = gatt?.services?.map { s ->
        s.uuid.toString().substring(0, 8) + ": " + s.characteristics.joinToString(" ") { it.uuid.toString().substring(4, 8) }
    } ?: emptyList()

    fun read(id: Int, done: (ByteArray?) -> Unit) {
        val c = find(id) ?: run { main.post { done(null) }; return }
        enqueue(Op.Read(c, done))
    }

    fun write(id: Int, value: ByteArray, done: (Boolean) -> Unit = {}) {
        val c = find(id) ?: run { main.post { done(false) }; return }
        enqueue(Op.Write(c, value, done))
    }

    fun enableNotify(id: Int, done: (Boolean) -> Unit = {}) {
        val c = find(id) ?: run { main.post { done(false) }; return }
        enqueue(Op.Notify(c, done))
    }

    /** Requests waiting or in flight; used to skip a location update when the link is slow. */
    val pending: Int get() = queue.size + if (current != null) 1 else 0

    private fun enqueue(op: Op) = main.post { queue.add(op); next() }

    private fun next() {
        if (current != null) return
        val g = gatt ?: return dropRequests()
        val op = queue.poll() ?: return
        current = op
        // A camera that is busy (e.g. bonding) may never answer; don't let one request block the rest.
        main.postDelayed({ if (current === op) { Log.w(TAG, "GATT request timed out"); finish(op.c, null, false) } }, OP_TIMEOUT_MS)
        val started = when (op) {
            is Op.Read -> g.readCharacteristic(op.c)
            is Op.Write -> {
                val type = if (op.c.properties and BluetoothGattCharacteristic.PROPERTY_WRITE != 0)
                    BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT else BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
                if (Build.VERSION.SDK_INT >= 33) {
                    g.writeCharacteristic(op.c, op.value, type) == android.bluetooth.BluetoothStatusCodes.SUCCESS
                } else {
                    @Suppress("DEPRECATION")
                    run { op.c.writeType = type; op.c.value = op.value; g.writeCharacteristic(op.c) }
                }
            }
            is Op.Notify -> {
                g.setCharacteristicNotification(op.c, true)
                val d = op.c.getDescriptor(SonyBle.CCCD)
                if (d == null) false
                else if (Build.VERSION.SDK_INT >= 33) {
                    g.writeDescriptor(d, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE) == android.bluetooth.BluetoothStatusCodes.SUCCESS
                } else {
                    @Suppress("DEPRECATION")
                    run { d.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE; g.writeDescriptor(d) }
                }
            }
        }
        if (!started) finish(op.c, null, false)
    }

    private fun finish(c: BluetoothGattCharacteristic, value: ByteArray?, ok: Boolean) {
        // An answer that comes after its request timed out must not end the next one.
        val op = current?.takeIf { it.c.uuid == c.uuid } ?: return
        current = null
        DiagLog.trace("ble") {
            val (kind, data) = when (op) {
                is Op.Read -> "read" to value
                is Op.Write -> "write" to op.value
                is Op.Notify -> "notify-on" to null
            }
            val id = SonyBle.shortId(c.uuid)
            "%s %04X %s%s".format(kind, id, if (ok) "ok" else "FAILED", traceValue(id, data))
        }
        when (op) {
            is Op.Read -> op.done(if (ok) value else null)
            is Op.Write -> op.done(ok)
            is Op.Notify -> op.done(ok)
        }
        next()
    }

    private val callback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) = main.post {
            DiagLog.trace("ble") { "connection state $newState (status $status)" }
            Log.i(TAG, "GATT state $newState (status $status)")
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                connected = true
                discovering = false
                main.postDelayed(withoutMtu, MTU_TIMEOUT_MS)
                main.postDelayed(stuck, READY_TIMEOUT_MS)
                // The location packet is 95 bytes; ask for room for it in one write.
                if (!g.requestMtu(185)) discover(g)
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                val was = connected
                connected = false
                main.removeCallbacks(withoutMtu); main.removeCallbacks(stuck)
                dropRequests()
                if (was || !autoConnect) listener.onDisconnected(this@GattSession)
                if (again) { again = false; main.postDelayed({ gatt?.connect() }, 2_000) }
            }
        }.let { }

        override fun onMtuChanged(g: BluetoothGatt, mtu: Int, status: Int) = main.post {
            Log.i(TAG, "MTU $mtu (status $status)")
            discover(g)
        }.let { }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) = main.post {
            Log.i(TAG, "Services: " + g.services.joinToString { it.uuid.toString().substring(0, 8) })
            main.removeCallbacks(stuck)
            if (status == BluetoothGatt.GATT_SUCCESS) listener.onReady(this@GattSession) else restart(g)
        }.let { }

        override fun onCharacteristicRead(g: BluetoothGatt, c: BluetoothGattCharacteristic, value: ByteArray, status: Int) =
            main.post { finish(c, value, status == BluetoothGatt.GATT_SUCCESS) }.let { }

        @Deprecated("Before Android 13")
        override fun onCharacteristicRead(g: BluetoothGatt, c: BluetoothGattCharacteristic, status: Int) {
            if (Build.VERSION.SDK_INT >= 33) return
            @Suppress("DEPRECATION") val v = c.value
            main.post { finish(c, v, status == BluetoothGatt.GATT_SUCCESS) }
        }

        override fun onCharacteristicWrite(g: BluetoothGatt, c: BluetoothGattCharacteristic, status: Int) =
            main.post {
                if (status != BluetoothGatt.GATT_SUCCESS) Log.w(TAG, "Write ${"%04X".format(SonyBle.shortId(c.uuid))} status $status")
                finish(c, null, status == BluetoothGatt.GATT_SUCCESS)
            }.let { }

        override fun onDescriptorWrite(g: BluetoothGatt, d: BluetoothGattDescriptor, status: Int) =
            main.post { finish(d.characteristic, null, status == BluetoothGatt.GATT_SUCCESS) }.let { }

        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic, value: ByteArray) =
            main.post {
                val id = SonyBle.shortId(c.uuid)
                DiagLog.trace("ble") { "notify %04X%s".format(id, traceValue(id, value)) }
                listener.onNotify(id, value)
            }.let { }

        @Deprecated("Before Android 13")
        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic) {
            if (Build.VERSION.SDK_INT >= 33) return
            @Suppress("DEPRECATION") val v = c.value
            main.post { listener.onNotify(SonyBle.shortId(c.uuid), v) }
        }
    }

    companion object {
        /** Bytes for the diagnostics log; location, Wi-Fi name and password stay out. */
        private fun traceValue(id: Int, data: ByteArray?): String = when {
            data == null -> ""
            id == SonyBle.LOCATION || id == SonyBle.WIFI_SSID || id == SonyBle.WIFI_PASSWORD -> " (${data.size} bytes)"
            else -> ": " + data.take(24).joinToString(" ") { "%02x".format(it) } + if (data.size > 24) " …" else ""
        }
        private const val TAG = "ShutterBuddyBle"
        private const val OP_TIMEOUT_MS = 5_000L
        private const val MTU_TIMEOUT_MS = 4_000L
        private const val READY_TIMEOUT_MS = 25_000L
    }
}

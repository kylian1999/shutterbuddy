package io.github.kylian1999.shutterbridge.geo

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.widget.Toast
import androidx.core.content.ContextCompat
import androidx.core.content.IntentCompat
import io.github.kylian1999.shutterbridge.R
import io.github.kylian1999.shutterbridge.camera.SonyModels
import io.github.kylian1999.shutterbridge.data.CameraStore
import io.github.kylian1999.shutterbridge.data.DiagLog
import io.github.kylian1999.shutterbridge.data.Diagnostics
import io.github.kylian1999.shutterbridge.tr
import io.github.kylian1999.shutterbridge.widget.Widgets
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import java.time.ZoneId

/** What the Bluetooth location link is doing, for the screens. */
sealed interface LinkState {
    data object Off : LinkState
    /** Paired, waiting for the camera to turn on or come in range. */
    data object Waiting : LinkState
    data object Connecting : LinkState
    /** Connected; [lastSent] is when the camera last accepted a location, 0 if not yet. */
    data class Connected(val lastSent: Long, val linkOnCamera: Boolean?, val sent: Int) : LinkState
    data class Problem(val message: String) : LinkState
}

/** The camera's Bluetooth remote: whether it is there, and what the camera reports. */
data class BleRemote(
    val available: Boolean = false,
    val focused: Boolean = false,
    val recording: Boolean = false,
    /** When the camera last reported a photo taken. */
    val lastShot: Long = 0,
)

/**
 * The Bluetooth LE connection to a paired Sony camera: sends it the phone's location and time
 * (if [sendLocation]) and works as a shutter remote. Runs inside [LocationService]: Android
 * reconnects by itself whenever the camera turns on.
 */
@SuppressLint("MissingPermission")
class CameraLink(private val context: Context, val address: String, private val sendLocation: Boolean) : GattSession.Listener {
    private val main = Handler(Looper.getMainLooper())
    private val adapter: BluetoothAdapter? = context.getSystemService(BluetoothManager::class.java)?.adapter
    private var started = false
    private var session: GattSession? = null
    private var ready = false
    private var connected = false
    private var timeZoneFields = true
    private var lastSent = 0L
    private var sentCount = 0
    private var linkOnCamera: Boolean? = null
    private var latest: Fix? = null

    /** With Bluetooth off every connection is gone for good; make a new one when it is back. */
    private val bluetoothSwitch = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, -1)) {
                BluetoothAdapter.STATE_ON -> if (session == null) open()
                BluetoothAdapter.STATE_TURNING_OFF, BluetoothAdapter.STATE_OFF -> {
                    session?.close()
                    session = null
                    disconnected()
                    set(LinkState.Problem(tr(R.string.err_bt_off)))
                }
            }
        }
    }

    fun start() {
        if (!hasPermission(context)) { set(LinkState.Problem(tr(R.string.err_no_bt_permission))); return }
        started = true
        current = this
        ContextCompat.registerReceiver(context, bluetoothSwitch, IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED), ContextCompat.RECEIVER_EXPORTED)
        main.postDelayed(tick, SEND_INTERVAL_MS)
        open()
    }

    private fun open() {
        val a = adapter
        if (a == null || !a.isEnabled) { set(LinkState.Problem(tr(R.string.err_bt_off))); return }
        val device = runCatching { a.getRemoteDevice(address.uppercase()) }.getOrNull() ?: return
        set(LinkState.Waiting)
        session = GattSession(context, device, autoConnect = true, listener = this).also { it.connect() }
    }

    fun stop() {
        main.removeCallbacks(tick)
        if (started) runCatching { context.unregisterReceiver(bluetoothSwitch) }
        started = false
        val s = session
        session = null
        if (s != null && ready) {
            // Hand the location function back to the camera before going.
            s.write(SonyBle.LOCK, byteArrayOf(0))
            s.write(SonyBle.ENABLE, byteArrayOf(0)) { s.close() }
            main.postDelayed({ s.close() }, 1500)
        } else s?.close()
        disconnected()
        if (current === this) current = null
        set(LinkState.Off)
    }

    private fun disconnected() {
        ready = false
        connected = false
        remote.value = BleRemote()
    }

    /** A camera on its send screen or in a menu refuses the buttons (a ZV-E10 with status 144). */
    private fun pressed(ok: Boolean) {
        if (!ok) Toast.makeText(context, tr(R.string.shutter_refused), Toast.LENGTH_LONG).show()
    }

    /** Half press, full press, release: one photo, like the shutter button on a Sony remote. */
    fun shutter(): Boolean {
        val s = session?.takeIf { remote.value.available } ?: return false
        s.write(SonyBle.REMOTE_COMMAND, SonyBle.FOCUS_DOWN)
        main.postDelayed({ s.write(SonyBle.REMOTE_COMMAND, SonyBle.SHUTTER_DOWN, ::pressed) }, 300)
        main.postDelayed({ s.write(SonyBle.REMOTE_COMMAND, SonyBle.SHUTTER_UP) }, 450)
        main.postDelayed({ s.write(SonyBle.REMOTE_COMMAND, SonyBle.FOCUS_UP) }, 500)
        return true
    }

    /**
     * The camera's Wi-Fi network name and password, read over Bluetooth. Newer cameras switch
     * their Wi-Fi on first; older ones (like the ZV-E10) only give them while their Wi-Fi is on
     * (Send to Smartphone or Smartphone Connect). [done] gets null when that didn't work.
     */
    fun wifiCredentials(done: (Pair<String, String>?) -> Unit) {
        val s = session?.takeIf { connected } ?: run { done(null); return }
        val canSwitchOn = s.find(SonyBle.WIFI_ON) != null
        val attempts = if (canSwitchOn) 20 else 2
        fun read(attempt: Int) {
            s.read(SonyBle.WIFI_SSID) { raw ->
                val ssid = SonyBle.wifiText(raw)
                if (ssid == null) {
                    Log.i(TAG, "Wi-Fi name not available yet (${raw?.size ?: "read failed"})")
                    if (attempt + 1 < attempts) main.postDelayed({ read(attempt + 1) }, 1000) else done(null)
                    return@read
                }
                s.read(SonyBle.WIFI_PASSWORD) { pw ->
                    val password = SonyBle.wifiText(pw)
                    Log.i(TAG, "Wi-Fi details over Bluetooth: name ${ssid.length} chars, password ${password?.length ?: 0} chars")
                    Diagnostics.note("bluetooth", "Wi-Fi handover: ${if (password != null) "ok" else "no password"}" +
                        (if (canSwitchOn) " (CC08)" else ""))
                    done(if (password != null) ssid to password else null)
                }
            }
        }
        if (canSwitchOn) s.write(SonyBle.WIFI_ON, byteArrayOf(1)) { ok -> Log.i(TAG, "Wi-Fi on: $ok"); read(0) }
        else read(0)
    }

    /** Whether the camera can switch its Wi-Fi on over Bluetooth (newer cameras). */
    val canSwitchWifiOn: Boolean get() = session?.find(SonyBle.WIFI_ON) != null

    /** Holds (true) or lets go of (false) the half press that focuses. */
    fun focus(down: Boolean): Boolean {
        val s = session?.takeIf { remote.value.available } ?: return false
        s.write(SonyBle.REMOTE_COMMAND, if (down) SonyBle.FOCUS_DOWN else SonyBle.FOCUS_UP)
        return true
    }

    /** Presses the movie button: starts or stops recording. */
    fun record(): Boolean {
        val s = session?.takeIf { remote.value.available } ?: return false
        s.write(SonyBle.REMOTE_COMMAND, SonyBle.RECORD_DOWN, ::pressed)
        main.postDelayed({ s.write(SonyBle.REMOTE_COMMAND, SonyBle.RECORD_UP) }, 150)
        return true
    }

    /** The newest position; sent with the current time every few seconds. */
    fun update(fix: Fix) {
        latest = fix
        if (ready && lastSent == 0L) send()
    }

    private val tick = object : Runnable {
        override fun run() {
            if (ready) send()
            main.postDelayed(this, SEND_INTERVAL_MS)
        }
    }

    private fun send() {
        val s = session ?: return
        val fix = latest ?: return
        if (System.currentTimeMillis() - fix.time > MAX_FIX_AGE_MS) return
        if (s.pending > 2) return // camera is slow; skip this round
        val zone = runCatching { ZoneId.of(fix.zone ?: ZoneId.systemDefault().id) }.getOrDefault(ZoneId.systemDefault())
        val packet = SonyBle.locationPacket(fix.lat, fix.lon, System.currentTimeMillis(), zone, timeZoneFields)
        s.write(SonyBle.LOCATION, packet) { ok ->
            if (ok) {
                lastSent = System.currentTimeMillis()
                sentCount++
                publish()
            } else Log.w(TAG, "Camera refused the location")
        }
    }

    /** Updates the shared state; the widget redraws when the kind of state changes. */
    private fun set(next: LinkState) {
        val changed = next::class != state.value::class
        if (changed) DiagLog.trace("link") { "${linkName(state.value)} -> ${linkName(next)}${(next as? LinkState.Problem)?.message?.let { ": $it" } ?: ""}" }
        state.value = next
        if (changed) Widgets.update(context)
    }

    private fun publish() {
        if (connected) set(LinkState.Connected(lastSent, linkOnCamera, sentCount))
    }

    override fun onReady(session: GattSession) {
        Diagnostics.record("bluetooth", listOf("Camera: ${session.name ?: "?"}") + session.describe())
        connected = true
        // Only to learn what older cameras report about their Wi-Fi; logged, not used yet.
        session.enableNotify(SonyBle.WIFI_STATUS_OLD)
        session.enableNotify(SonyBle.CAMERA_STATUS)
        if (session.hasService(SonyBle.REMOTE_SERVICE)) {
            session.enableNotify(SonyBle.REMOTE_STATUS) { ok -> Log.i(TAG, "Remote status notifications: $ok") }
            remote.value = BleRemote(available = true)
        }
        if (!sendLocation) {
            publish()
            return
        }
        if (!session.hasService(SonyBle.LOCATION_SERVICE)) {
            set(LinkState.Problem(
                tr(R.string.err_no_location_service)
            ))
            return
        }
        set(LinkState.Connecting)
        session.enableNotify(SonyBle.STATUS)
        session.read(SonyBle.CONFIG) { config ->
            timeZoneFields = config == null || SonyBle.wantsTimeZone(config)
            Log.i(TAG, "Config ${config?.joinToString(" ") { "%02x".format(it) }} → time zone fields $timeZoneFields")
            Diagnostics.note("bluetooth", "Location config: ${config?.joinToString(" ") { "%02x".format(it) }}")
        }
        Log.i(TAG, "Lock/enable present: ${session.find(SonyBle.LOCK) != null}/${session.find(SonyBle.ENABLE) != null}")
        lockAndEnable(session)
    }

    /**
     * Newer firmware wants the location function locked and enabled before it uses the
     * positions; older firmware has no such characteristics and the writes are skipped.
     * The camera refuses the lock while Location Info Link is off, so this is repeated when
     * the camera reports that the link was switched on.
     */
    private fun lockAndEnable(session: GattSession) {
        session.write(SonyBle.LOCK, byteArrayOf(1)) { ok -> Log.i(TAG, "Lock: $ok") }
        session.write(SonyBle.ENABLE, byteArrayOf(1)) { ok ->
            Log.i(TAG, "Enable: $ok")
            ready = true
            lastSent = 0
            publish()
            send()
        }
    }

    override fun onDisconnected(session: GattSession) {
        if (session !== this.session) return // one that was given up already
        disconnected()
        set(LinkState.Waiting)
    }

    override fun onNotify(id: Int, value: ByteArray) {
        if (id == SonyBle.WIFI_STATUS_OLD || id == SonyBle.CAMERA_STATUS) {
            Log.i(TAG, "%04X: %s".format(id, value.joinToString(" ") { "%02x".format(it) }))
            return
        }
        if (id == SonyBle.REMOTE_STATUS && value.size >= 3 && value[0].toInt() == 0x02) {
            val on = value[2].toInt() and 0xFF == 0x20
            val r = remote.value
            remote.value = when (value[1].toInt() and 0xFF) {
                0x3F -> r.copy(focused = on)
                0xA0 -> if (on) r.copy(lastShot = System.currentTimeMillis()) else r
                0xD5 -> r.copy(recording = on)
                else -> r
            }
            Log.i(TAG, "Remote status ${value.joinToString(" ") { "%02x".format(it) }}")
            return
        }
        // 03 01 02 01 = location link switched on on the camera, ... 00 = off
        if (id == SonyBle.STATUS && value.size >= 4) {
            val on = value[3].toInt() != 0
            Log.i(TAG, "Camera location link ${if (on) "on" else "off"}")
            val switchedOn = on && linkOnCamera != true
            linkOnCamera = on
            publish()
            if (switchedOn) session?.let { lockAndEnable(it) }
        }
    }

    companion object {
        private const val TAG = "ShutterBuddyBle"
        private const val SEND_INTERVAL_MS = 5_000L
        private const val MAX_FIX_AGE_MS = 10 * 60_000L

        val state = MutableStateFlow<LinkState>(LinkState.Off)
        val remote = MutableStateFlow(BleRemote())

        /** Wi-Fi details from the connected camera, or null (not connected, Wi-Fi off, timeout). */
        suspend fun wifiCredentials(): Pair<String, String>? {
            val link = current ?: return null
            return withTimeoutOrNull(30_000) {
                suspendCancellableCoroutine { cont ->
                    Handler(Looper.getMainLooper()).post {
                        link.wifiCredentials { if (cont.isActive) cont.resumeWith(Result.success(it)) }
                    }
                }
            }
        }

        /** The running link, for the shutter buttons in the app and the widget. */
        @Volatile var current: CameraLink? = null
            private set

        fun hasPermission(context: Context): Boolean = permissions().all {
            ContextCompat.checkSelfPermission(context, it) == PackageManager.PERMISSION_GRANTED
        }

        fun permissions(): Array<String> =
            if (Build.VERSION.SDK_INT >= 31) arrayOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
            else arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
    }
}

/** A camera found while searching. */
data class FoundCamera(val name: String, val address: String, val pairingMode: Boolean)

/**
 * Searching for and pairing a Sony camera. The camera must show its Bluetooth pairing
 * screen; it then asks on its own screen to confirm.
 */
@SuppressLint("MissingPermission")
class CameraPairing(private val context: Context) {
    sealed interface State {
        data object Idle : State
        data class Searching(val found: List<FoundCamera>) : State
        data class Pairing(val camera: FoundCamera) : State
        data class Paired(val camera: FoundCamera) : State
        data class Failed(val message: String) : State
    }

    private val _state = MutableStateFlow<State>(State.Idle)
    val state: StateFlow<State> = _state
    private val main = Handler(Looper.getMainLooper())
    private val adapter: BluetoothAdapter? = context.getSystemService(BluetoothManager::class.java)?.adapter
    private val found = LinkedHashMap<String, FoundCamera>()
    private var session: GattSession? = null
    private var bondReceiver: BroadcastReceiver? = null
    private var onPaired: ((FoundCamera) -> Unit)? = null

    private val scanCallback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            val data = result.scanRecord?.getManufacturerSpecificData(SonyBle.SONY_COMPANY_ID) ?: return
            val name = result.scanRecord?.deviceName ?: result.device.name ?: tr(R.string.sony_camera)
            val advert = SonyBle.parseAdvert(data)
            // Sony headphones and speakers advertise too; keep cameras only.
            if (advert == null && !SonyModels.looksLikeCamera(name)) return
            found[result.device.address] = FoundCamera(name, result.device.address, advert?.pairingMode == true)
            if (_state.value is State.Searching) _state.value = State.Searching(found.values.toList())
        }

        override fun onScanFailed(errorCode: Int) {
            _state.value = State.Failed(tr(R.string.err_scan_failed, errorCode))
        }
    }

    fun search() {
        val a = adapter
        if (a == null || !a.isEnabled) { _state.value = State.Failed(tr(R.string.err_turn_on_bt)); return }
        stopScan()
        found.clear()
        _state.value = State.Searching(emptyList())
        val filter = ScanFilter.Builder().setManufacturerData(SonyBle.SONY_COMPANY_ID, byteArrayOf()).build()
        val settings = ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build()
        a.bluetoothLeScanner?.startScan(listOf(filter), settings, scanCallback)
        main.postDelayed({ stopScan() }, 30_000)
    }

    fun stopScan() {
        main.removeCallbacksAndMessages(null)
        runCatching { adapter?.bluetoothLeScanner?.stopScan(scanCallback) }
    }

    fun pair(camera: FoundCamera, onPaired: (FoundCamera) -> Unit) {
        stopScan()
        this.onPaired = onPaired
        _state.value = State.Pairing(camera)
        val device = adapter!!.getRemoteDevice(camera.address)
        session = GattSession(context, device, autoConnect = false, listener = object : GattSession.Listener {
            override fun onReady(session: GattSession) {
                if (session.hasService(SonyBle.PAIRING_SERVICE)) session.write(SonyBle.PAIR, SonyBle.PAIR_COMMAND)
                if (device.bondState == BluetoothDevice.BOND_BONDED) succeed(camera)
                else {
                    watchBond(device, session, camera)
                    device.createBond()
                }
            }

            override fun onDisconnected(session: GattSession) {
                if (_state.value is State.Pairing) {
                    // The camera drops the link while it bonds; that is fine if bonding worked.
                    if (device.bondState == BluetoothDevice.BOND_BONDED) succeed(camera)
                    else fail(tr(R.string.err_pair_disconnected))
                }
            }
        }).also { it.connect() }
        main.postDelayed({ if (_state.value is State.Pairing) fail(tr(R.string.err_pair_timeout)) }, 60_000)
    }

    private fun watchBond(device: BluetoothDevice, session: GattSession, camera: FoundCamera) {
        val r = object : BroadcastReceiver() {
            override fun onReceive(c: Context, intent: Intent) {
                val d = IntentCompat.getParcelableExtra(intent, BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
                if (d?.address != device.address) return
                when (intent.getIntExtra(BluetoothDevice.EXTRA_BOND_STATE, -1)) {
                    BluetoothDevice.BOND_BONDED -> succeed(camera)
                    BluetoothDevice.BOND_NONE -> fail(tr(R.string.err_pair_refused))
                }
            }
        }
        bondReceiver = r
        ContextCompat.registerReceiver(context, r, IntentFilter(BluetoothDevice.ACTION_BOND_STATE_CHANGED), ContextCompat.RECEIVER_EXPORTED)
    }


    private fun succeed(camera: FoundCamera) {
        if (_state.value is State.Paired) return
        cleanup()
        _state.value = State.Paired(camera)
        onPaired?.invoke(camera)
    }

    private fun fail(message: String) {
        if (_state.value !is State.Pairing) return
        cleanup()
        _state.value = State.Failed(message)
    }

    private fun cleanup() {
        main.removeCallbacksAndMessages(null)
        bondReceiver?.let { runCatching { context.unregisterReceiver(it) } }
        bondReceiver = null
        session?.close()
        session = null
    }

    fun reset() { stopScan(); cleanup(); _state.value = State.Idle }
}


/**
 * Takes the Wi-Fi name and password of the saved camera [cameraId] over Bluetooth, if that
 * camera is connected and gives them, and remembers them. Returns true when it did.
 */
suspend fun updateWifiFromCamera(cameraId: String): Boolean {
    val camera = CameraStore.list.byId(cameraId) ?: return false
    fun link() = CameraLink.current?.takeIf { it.address.equals(camera.bleAddress, ignoreCase = true) }
    if (link() == null) return false
    // Without details the link may still be connecting (camera just switched on): give it a moment.
    withTimeoutOrNull(if (camera.hasWifi) 2_000 else 8_000) {
        CameraLink.state.first { it is LinkState.Connected || it is LinkState.Off || it is LinkState.Problem }
    }
    if (CameraLink.state.value !is LinkState.Connected) return false
    // Older cameras (like the ZV-E10) can't switch Wi-Fi on over Bluetooth and, in practice,
    // give no details then: with details already saved, don't make the user wait for them.
    if (link()?.canSwitchWifiOn != true && camera.hasWifi) return false
    val (ssid, password) = CameraLink.wifiCredentials() ?: return false
    CameraStore.update(cameraId) { it.copy(wifiSsid = ssid, wifiPassword = password) }
    return true
}

/** State names for the diagnostics log (class names are shortened in release builds). */
internal fun linkName(s: LinkState): String = when (s) {
    LinkState.Off -> "Off"
    LinkState.Waiting -> "Waiting"
    LinkState.Connecting -> "Connecting"
    is LinkState.Connected -> "Connected"
    is LinkState.Problem -> "Problem"
}

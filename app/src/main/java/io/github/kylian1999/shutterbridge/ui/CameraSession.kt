package io.github.kylian1999.shutterbridge.ui

import android.app.Application
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.BitmapFactory
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.util.Log
import android.util.LruCache
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.core.content.ContextCompat
import androidx.core.content.IntentCompat
import io.github.kylian1999.shutterbridge.R
import io.github.kylian1999.shutterbridge.camera.CameraFile
import io.github.kylian1999.shutterbridge.camera.CameraSource
import io.github.kylian1999.shutterbridge.camera.MediaKind
import io.github.kylian1999.shutterbridge.camera.MtpCamera
import io.github.kylian1999.shutterbridge.camera.WifiCamera
import io.github.kylian1999.shutterbridge.camera.WifiLink
import io.github.kylian1999.shutterbridge.data.CardCache
import io.github.kylian1999.shutterbridge.data.ImportedStore
import io.github.kylian1999.shutterbridge.data.Settings
import io.github.kylian1999.shutterbridge.data.StatusStore
import io.github.kylian1999.shutterbridge.data.ThumbCache
import io.github.kylian1999.shutterbridge.geo.TrackStore
import io.github.kylian1999.shutterbridge.geo.updateWifiFromCamera
import io.github.kylian1999.shutterbridge.tr
import io.github.kylian1999.shutterbridge.transfer.ImportService
import io.github.kylian1999.shutterbridge.transfer.Importer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean

/**
 * The connection to the camera for importing, over USB or Wi-Fi. Lives as long as the app's
 * process rather than a screen, so an import goes on when you leave the app ([ImportService]
 * keeps the process alive meanwhile).
 */
object CameraSession {
    private const val TAG = "ShutterBuddy"
    private const val ACTION_PERMISSION = "io.github.kylian1999.shutterbridge.USB_PERMISSION"

    private lateinit var app: Application
    private lateinit var usb: UsbManager
    private lateinit var wifi: WifiLink
    private lateinit var settings: Settings
    private lateinit var imported: ImportedStore
    private lateinit var importer: Importer
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val thumbs = LruCache<String, ImageBitmap>(400)

    @Volatile private var camera: CameraSource? = null
    /** The camera's Wi-Fi network, kept to connect again on it mid-import. */
    @Volatile private var wifiNet: WifiLink.Connected? = null

    /** The phone stays on another Wi-Fi network too, which can slow imports down. */
    val wifiShared: Boolean get() = camera?.viaWifi == true && wifi.alsoOnOtherWifi
    private var connecting = false
    private var cancelFlag = AtomicBoolean(false)

    private val _state = MutableStateFlow<CameraState>(CameraState.NoCamera)
    val state: StateFlow<CameraState> = _state
    private val _import = MutableStateFlow<ImportState>(ImportState.Idle)
    val importState: StateFlow<ImportState> = _import

    val viaWifi: Boolean get() = camera?.viaWifi == true

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val device = IntentCompat.getParcelableExtra(intent, UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
            when (intent.action) {
                ACTION_PERMISSION -> if (intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false) && device != null) {
                    connect(device)
                } else {
                    _state.value = CameraState.Failed(tr(R.string.err_usb_denied))
                }
                UsbManager.ACTION_USB_DEVICE_ATTACHED -> device?.let { onDeviceAttached(it) }
                UsbManager.ACTION_USB_DEVICE_DETACHED ->
                    if (device != null && device == (camera as? MtpCamera)?.device) disconnect()
            }
        }
    }

    @Synchronized
    fun init(application: Application) {
        if (::app.isInitialized) return
        app = application
        usb = app.getSystemService(UsbManager::class.java)
        wifi = WifiLink(app)
        settings = Settings(app)
        imported = ImportedStore(app)
        importer = Importer(app)
        val filter = IntentFilter().apply {
            addAction(ACTION_PERMISSION)
            addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
            addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
        }
        ContextCompat.registerReceiver(app, receiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
        scope.launch(Dispatchers.IO) { ThumbCache.trim(app) }
        scope.launch {
            state.collect { s ->
                io.github.kylian1999.shutterbridge.data.DiagLog.trace("import") {
                    when (s) {
                        is CameraState.Ready -> "camera: Ready ${s.model} via ${if (s.viaWifi) "wifi" else "usb"}, ${s.files.size} files" +
                            (s.refreshing?.let { ", refreshing $it" } ?: "")
                        is CameraState.Reading -> "camera: Reading ${s.count} via ${if (s.viaWifi) "wifi" else "usb"}"
                        is CameraState.Failed -> "camera: Failed: ${s.message}"
                        CameraState.NoCamera -> "camera: none"
                        CameraState.WaitingForPermission -> "camera: waiting for USB permission"
                    }
                }
            }
        }
        scope.launch {
            var last: String? = null
            importState.collect { s ->
                val line = when (s) {
                    is ImportState.Running -> "import: ${s.progress?.index ?: 0}/${s.total}${if (s.stopping) " stopping" else ""}${if (s.reconnecting) " reconnecting" else ""} ${s.progress?.fileName ?: ""}"
                    is ImportState.Done -> "import: done ${s.result.imported} imported, ${s.result.failed.size} failed, cancelled ${s.result.cancelled}"
                    ImportState.Idle -> "import: idle"
                }
                if (line != last) { last = line; io.github.kylian1999.shutterbridge.data.DiagLog.trace("import") { line } }
            }
        }
    }

    /** Looks for a camera already plugged in. */
    fun findCamera() {
        if (camera != null || connecting) return
        val device = usb.deviceList.values.firstOrNull { MtpCamera.isCamera(it) }
        if (device == null) {
            if (_state.value !is CameraState.Failed || (_state.value as CameraState.Failed).viaWifi.not()) _state.value = CameraState.NoCamera
        } else {
            onDeviceAttached(device)
        }
    }

    fun onDeviceAttached(device: UsbDevice) {
        if (!MtpCamera.isCamera(device) || camera != null || connecting) return
        if (usb.hasPermission(device)) {
            connect(device)
        } else {
            _state.value = CameraState.WaitingForPermission
            val intent = Intent(ACTION_PERMISSION).setPackage(app.packageName)
            val pending = PendingIntent.getBroadcast(app, 0, intent, PendingIntent.FLAG_MUTABLE)
            usb.requestPermission(device, pending)
        }
    }

    private fun connect(device: UsbDevice) {
        if (connecting || camera != null) return
        connecting = true
        scope.launch {
            _state.value = CameraState.Reading(0)
            try {
                val cam = withContext(Dispatchers.IO) { MtpCamera.open(usb, device) }
                camera = cam
                connecting = false
                loadFiles(cam)
            } catch (e: Exception) {
                _state.value = CameraState.Failed(e.message ?: tr(R.string.err_connect))
            } finally {
                connecting = false
            }
        }
    }

    fun reload() {
        val cam = camera ?: return findCamera()
        if (_import.value is ImportState.Running) return
        scope.launch { loadFiles(cam) }
    }

    /** Joins the camera's Wi-Fi network and opens a PTP/IP session. */
    fun connectWifi() {
        if (camera != null || connecting) return
        connecting = true
        scope.launch {
            _state.value = CameraState.Reading(0, viaWifi = true)
            try {
                // Over Bluetooth newer cameras hand over their network details: nothing to type.
                updateWifiFromCamera(settings)
                val s = settings.state.value
                if (s.wifiSsid.isBlank() || s.wifiPassword.isBlank()) {
                    _state.value = CameraState.Failed(tr(R.string.err_need_wifi_details), viaWifi = true)
                    return@launch
                }
                val link = joinWifi()
                Log.i(TAG, "Camera network up, camera at ${link.cameraAddress}")
                val cam = withContext(Dispatchers.IO) {
                    // Retry briefly: the camera's server can need a moment after the network is up.
                    var last: Exception? = null
                    repeat(3) { attempt ->
                        try {
                            return@withContext WifiCamera.open(link.network.socketFactory, link.cameraAddress)
                        } catch (e: Exception) {
                            Log.w(TAG, "Wi-Fi camera open failed (attempt ${attempt + 1})", e)
                            wifi.blocked(e)?.let { throw it } // a VPN or policy: trying again won't help
                            last = e
                            Thread.sleep(1000L * (attempt + 1))
                        }
                    }
                    throw last!!
                }
                camera = cam
                connecting = false
                loadFiles(cam)
            } catch (e: Exception) {
                Log.w(TAG, "Wi-Fi connect failed", e)
                wifi.release()
                _state.value = CameraState.Failed(e.message ?: tr(R.string.err_connect_wifi), viaWifi = true)
            } finally {
                connecting = false
            }
        }
    }

    private suspend fun joinWifi(): WifiLink.Connected {
        val s = settings.state.value
        return wifi.connect(s.wifiSsid.trim(), s.wifiPassword.trim()) {
            scope.launch {
                // Mid-import the importer connects again itself; dropping everything would stop it.
                if (_import.value is ImportState.Running) Log.w(TAG, "Camera Wi-Fi lost during the import")
                else if (camera?.viaWifi == true) disconnect()
            }
        }.also { wifiNet = it }
    }

    /**
     * Opens a new session after the camera dropped the connection mid-import: on the same
     * network if it is still up, otherwise after joining it again. Blocking (import thread).
     */
    private fun reconnectForImport(): CameraSource? {
        val old = camera ?: return null
        if (!old.viaWifi) return null
        val flag = cancelFlag
        fun mark(on: Boolean) { (_import.value as? ImportState.Running)?.let { _import.value = it.copy(reconnecting = on) } }
        mark(true)
        runCatching { old.abort() }
        val connectivity = app.getSystemService(android.net.ConnectivityManager::class.java)
        try {
            for (attempt in 1..4) {
                Thread.sleep(2000L * attempt)
                if (flag.get() || camera !== old) return null
                try {
                    var net = wifiNet
                    if (net == null || connectivity.getNetworkCapabilities(net.network) == null) {
                        Log.i(TAG, "Joining the camera's Wi-Fi again")
                        net = kotlinx.coroutines.runBlocking { joinWifi() }
                    }
                    val cam = WifiCamera.open(net.network.socketFactory, net.cameraAddress)
                    if (flag.get() || camera !== old) { cam.close(); return null }
                    camera = cam
                    Log.i(TAG, "Connected to the camera again (attempt $attempt)")
                    return cam
                } catch (e: Exception) {
                    Log.w(TAG, "Connecting again failed (attempt $attempt): ${e.message}")
                }
            }
            return null
        } finally {
            mark(false)
        }
    }

    fun disconnectWifi() {
        if (camera?.viaWifi == true) disconnect() else wifi.release()
        _state.value = CameraState.NoCamera
    }

    /**
     * Reads the card. With a list from last time the gallery shows that at once (marked as
     * being refreshed) while the camera is asked again in the background.
     */
    private suspend fun loadFiles(cam: CameraSource) {
        val cached = withContext(Dispatchers.IO) { CardCache.load(app, cam.model) }
        try {
            // Status only after the list: over Wi-Fi the ZV-E10 stops answering when asked for
            // its battery before the card has been read.
            val last = StatusStore.load(app)
            val known = io.github.kylian1999.shutterbridge.camera.CameraStatus(last.battery, last.freeBytes, last.capacityBytes)
                .takeIf { last.model == cam.model } ?: io.github.kylian1999.shutterbridge.camera.CameraStatus()
            _state.value = if (cached.isNotEmpty()) CameraState.Ready(cam.model, cached, cam.viaWifi, known, refreshing = 0)
                else CameraState.Reading(0, cam.viaWifi)
            val files = withContext(Dispatchers.IO) {
                cam.listFiles { n ->
                    if (n % 10 != 0 || camera !== cam) return@listFiles
                    val now = _state.value
                    _state.value = if (now is CameraState.Ready) now.copy(refreshing = n) else CameraState.Reading(n, cam.viaWifi)
                }
            }
            if (camera !== cam) return
            val status = withContext(Dispatchers.IO) { cam.status() }
            StatusStore.save(app, cam.model, status.batteryPercent, status.freeBytes, status.capacityBytes, null,
                if (cam.viaWifi) "wifi" else "USB")
            withContext(Dispatchers.IO) { CardCache.save(app, cam.model, files) }
            _state.value = CameraState.Ready(cam.model, files, cam.viaWifi, status)
            StatusStore.saveCard(app, cam.model, cam.firmware, files.size, newFiles().size)
            Log.i(TAG, "Card read: ${files.size} files (${cached.size} from last time)")
            val fresh = newFiles()
            if (settings.state.value.autoImport && fresh.isNotEmpty()) {
                Log.i(TAG, "Auto import: ${fresh.size} new files")
                startImport(fresh)
            }
        } catch (e: Exception) {
            if (camera !== cam) return
            if (!cam.alive) return connectionLost()
            Log.w(TAG, "Reading the card failed", e)
            _state.value = CameraState.Failed(tr(R.string.err_read_files, e.message ?: ""), cam.viaWifi)
        }
    }

    /** The camera stopped answering: say so, and let the user connect again. */
    private fun connectionLost() {
        val wasWifi = camera?.viaWifi == true
        Log.w(TAG, "Connection to the camera lost")
        disconnect()
        _state.value = CameraState.Failed(tr(R.string.err_connection_lost_retry), viaWifi = wasWifi)
    }

    fun disconnect() {
        cancelFlag.set(true)
        val cam = camera
        camera = null
        thumbs.evictAll()
        _state.value = CameraState.NoCamera
        val busy = _import.value is ImportState.Running
        // During an import the camera may be mid-transfer: drop the connection rather than wait.
        if (busy) runCatching { cam?.abort() }
        scope.launch(Dispatchers.IO) {
            if (!busy) cam?.close()
            if (cam?.viaWifi == true) wifi.release()
        }
    }

    /** Files on the card that are not on the phone yet (with RAW only when RAW is imported). */
    fun newFiles(): List<CameraFile> {
        val ready = _state.value as? CameraState.Ready ?: return emptyList()
        if (ready.refreshing != null) return emptyList()
        val keys = imported.keys.value
        val raw = settings.state.value.importRaw
        return ready.files.filter { it.key !in keys && (raw || it.kind != MediaKind.RAW) }
    }

    /** Thumbnail from memory, from disk (also for files from last time), or from the camera. */
    suspend fun thumbnail(file: CameraFile): ImageBitmap? {
        thumbs.get(file.key)?.let { return it }
        val bytes = withContext(Dispatchers.IO) {
            ThumbCache.get(app, file) ?: run {
                val cam = camera
                when {
                    cam == null || file.handle < 0 -> null
                    // Over Wi-Fi the camera answers one request at a time and slowly: thumbnails
                    // would hold up the import, and video thumbnails are not offered there.
                    cam.viaWifi && (_import.value is ImportState.Running || file.kind == MediaKind.VIDEO) -> null
                    else -> cam.thumbnail(file)?.also { ThumbCache.put(app, file, it) }
                        ?: run { if (!cam.alive) withContext(Dispatchers.Main) { if (camera === cam) connectionLost() }; null }
                }
            }
        } ?: return null
        val bitmap = withContext(Dispatchers.Default) { decode(bytes) } ?: return null
        thumbs.put(file.key, bitmap)
        return bitmap
    }

    private fun decode(bytes: ByteArray): ImageBitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        var sample = 1
        while (bounds.outWidth / (sample * 2) >= 240) sample *= 2
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = sample })
            ?.asImageBitmap()
    }

    /** Imports [files] in the background, with progress in a notification. */
    fun startImport(files: List<CameraFile>) {
        val cam = camera ?: return
        val todo = files.filter { it.handle >= 0 }
        if (todo.isEmpty() || _import.value is ImportState.Running) return
        cancelFlag = AtomicBoolean(false)
        val flag = cancelFlag
        _import.value = ImportState.Running(null, todo.size)
        ImportService.start(app)
        val linkLog = if (cam.viaWifi) scope.launch(Dispatchers.IO) { logImportLink() } else null
        scope.launch {
            val s = settings.state.value
            val result = withContext(Dispatchers.IO) {
                val track = if (s.geotag) TrackStore.load(app.filesDir) else null
                // Oldest first, so the gallery fills up in shooting order.
                importer.importAll(cam, todo.sortedBy { it.captureTime }, s, track, imported, flag,
                    reconnect = if (cam.viaWifi) ::reconnectForImport else null) {
                    _import.value = ImportState.Running(it, todo.size, stopping = flag.get())
                }
            }
            linkLog?.cancel()
            Log.i(TAG, "Import done: ${result.imported} imported, ${result.failed.size} failed, cancelled ${result.cancelled}")
            StatusStore.updateNew(app, newFiles().size)
            camera?.let { if (!it.alive) connectionLost() }
            result.failed.take(3).forEach { Log.w(TAG, "Import failed: $it") }
            _import.value = ImportState.Done(result)
        }
    }

    /**
     * During a Wi-Fi import, every 30 s: speed over those 30 s next to the link's signal and
     * rates, and whether Bluetooth is on, to see what slows the camera down.
     */
    private suspend fun logImportLink() {
        var lastBytes = -1L
        var lastFile = ""
        while (true) {
            delay(30_000)
            val running = _import.value as? ImportState.Running ?: return
            val p = running.progress
            val bytes = p?.bytesDone ?: 0L
            val speed = if (lastBytes >= 0 && bytes >= lastBytes) "%.2f MB/s".format((bytes - lastBytes) / 30.0 / 1e6) else "-"
            lastBytes = bytes
            val bt = runCatching {
                app.getSystemService(android.bluetooth.BluetoothManager::class.java)?.adapter?.isEnabled
            }.getOrNull()
            val link = wifiNet?.let { wifi.linkNow(it.network) } ?: "no camera Wi-Fi"
            val file = p?.fileName.orEmpty().takeIf { it != lastFile }?.also { lastFile = it }?.let { ", now $it" } ?: ""
            Log.i(TAG, "Import link: last 30 s $speed${if (running.reconnecting) " (reconnecting)" else ""}; " +
                "$link; phone Bluetooth ${when (bt) { true -> "on"; false -> "off"; null -> "?" }}$file")
        }
    }

    /**
     * Stops the import after the piece of the file that is on its way (a moment). The camera
     * stays connected, so you can pick other files right away.
     */
    fun cancelImport() {
        val running = _import.value as? ImportState.Running ?: return
        if (running.stopping) return
        cancelFlag.set(true)
        _import.value = running.copy(stopping = true)
    }
    fun dismissImportResult() { if (_import.value is ImportState.Done) _import.value = ImportState.Idle }
}

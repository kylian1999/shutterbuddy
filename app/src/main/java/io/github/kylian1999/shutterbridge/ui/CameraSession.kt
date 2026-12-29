package io.github.kylian1999.shutterbridge.ui

import android.app.Application
import android.app.PendingIntent
import android.bluetooth.BluetoothManager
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
import io.github.kylian1999.shutterbridge.camera.AndroidWifi
import io.github.kylian1999.shutterbridge.camera.CameraConnector
import io.github.kylian1999.shutterbridge.camera.CameraFile
import io.github.kylian1999.shutterbridge.camera.CameraNetwork
import io.github.kylian1999.shutterbridge.camera.CameraSource
import io.github.kylian1999.shutterbridge.camera.CameraStatus
import io.github.kylian1999.shutterbridge.camera.CardListing
import io.github.kylian1999.shutterbridge.camera.MediaKind
import io.github.kylian1999.shutterbridge.camera.MtpCamera
import io.github.kylian1999.shutterbridge.camera.Protocol
import io.github.kylian1999.shutterbridge.camera.SonyWifi
import io.github.kylian1999.shutterbridge.data.CameraProfile
import io.github.kylian1999.shutterbridge.data.CameraStore
import io.github.kylian1999.shutterbridge.data.CardCache
import io.github.kylian1999.shutterbridge.data.DiagLog
import io.github.kylian1999.shutterbridge.data.ImportedStore
import io.github.kylian1999.shutterbridge.data.Settings
import io.github.kylian1999.shutterbridge.data.ThumbCache
import io.github.kylian1999.shutterbridge.geo.TrackStore
import io.github.kylian1999.shutterbridge.geo.updateWifiFromCamera
import io.github.kylian1999.shutterbridge.tr
import io.github.kylian1999.shutterbridge.transfer.ImportJob
import io.github.kylian1999.shutterbridge.transfer.ImportProgress
import io.github.kylian1999.shutterbridge.transfer.ImportResult
import io.github.kylian1999.shutterbridge.transfer.ImportService
import io.github.kylian1999.shutterbridge.transfer.Importer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import java.io.IOException
import java.util.Collections
import java.util.concurrent.atomic.AtomicBoolean

sealed interface CameraState {
    data object NoCamera : CameraState
    data object WaitingForPermission : CameraState
    data class Reading(val count: Int, val viaWifi: Boolean = false) : CameraState
    data class Ready(
        /** What the user calls this camera. */
        val name: String,
        val files: List<CameraFile>,
        val viaWifi: Boolean = false,
        val status: CameraStatus = CameraStatus(),
        /** Not null while the card is being read: how many files were read so far. */
        val refreshing: Int? = null,
        /** Files and folders the camera would not describe. */
        val unread: Int = 0,
        /** Things on the card the app cannot tell the type of. */
        val unknown: Int = 0,
    ) : CameraState
    data class Failed(val message: String, val viaWifi: Boolean = false) : CameraState
}

sealed interface ImportState {
    data object Idle : ImportState
    data class Running(val progress: ImportProgress?, val total: Int, val stopping: Boolean = false, val reconnecting: Boolean = false) : ImportState
    data class Done(val result: ImportResult) : ImportState
}

/**
 * The connection to the camera for importing, over USB or Wi-Fi. Lives as long as the app's
 * process rather than a screen, so an import goes on when you leave the app ([ImportService]
 * keeps the process alive meanwhile).
 *
 * All state changes happen on the main thread; only the talking to the camera does not. Every
 * step runs in a job, so "disconnect" always means: stop the job, drop the connection, done.
 */
object CameraSession {
    private const val TAG = "ShutterBuddy"
    private const val ACTION_PERMISSION = "io.github.kylian1999.shutterbridge.USB_PERMISSION"

    /** An open connection, and the camera in "your cameras" it belongs to. */
    private class Connection(val cameraId: String, val source: CameraSource, val lease: CameraNetwork.Lease? = null)

    private lateinit var app: Application
    private lateinit var usb: UsbManager
    private lateinit var network: CameraNetwork
    private lateinit var connector: CameraConnector
    private lateinit var settings: Settings
    private lateinit var imported: ImportedStore
    private lateinit var importer: Importer
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val thumbs = LruCache<String, ImageBitmap>(400)
    /** Files the camera gave no thumbnail for: asking again on every scroll only costs time. */
    private val withoutThumb = Collections.synchronizedSet(HashSet<String>())

    @Volatile private var connection: Connection? = null
    private var connecting: Job? = null
    private var reading: Job? = null
    @Volatile private var reconnecting: Job? = null
    private var cancelFlag = AtomicBoolean(false)

    private val _state = MutableStateFlow<CameraState>(CameraState.NoCamera)
    val state: StateFlow<CameraState> = _state
    private val _import = MutableStateFlow<ImportState>(ImportState.Idle)
    val importState: StateFlow<ImportState> = _import

    val viaWifi: Boolean get() = connection?.source?.viaWifi == true
    val importing: Boolean get() = _import.value is ImportState.Running
    /** The phone stays on another Wi-Fi network too, which can slow imports down. */
    val wifiShared: Boolean get() = connection?.lease?.network?.sharesRadio == true
    /** Connected, connecting or importing: the active camera should not change by itself now. */
    val busy: Boolean get() = connection != null || connecting?.isActive == true || importing

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val device = IntentCompat.getParcelableExtra(intent, UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
            when (intent.action) {
                ACTION_PERMISSION -> when {
                    importing -> Unit // the import is waiting for this and sees it by itself
                    device != null && usb.hasPermission(device) -> connectUsb(device)
                    else -> _state.value = CameraState.Failed(tr(R.string.err_usb_denied))
                }
                UsbManager.ACTION_USB_DEVICE_ATTACHED -> device?.let { onDeviceAttached(it) }
                UsbManager.ACTION_USB_DEVICE_DETACHED -> {
                    val camera = connection?.source as? MtpCamera ?: return
                    if (device == null || device != camera.device) return
                    // Mid-import the importer waits for the cable to come back.
                    if (importing) camera.abort() else disconnect()
                }
            }
        }
    }

    @Synchronized
    fun init(application: Application) {
        if (::app.isInitialized) return
        app = application
        usb = app.getSystemService(UsbManager::class.java)
        network = AndroidWifi.network(app)
        connector = CameraConnector(AndroidWifi.get(app)::blocked)
        settings = Settings(app)
        imported = ImportedStore.get(app)
        importer = Importer(app)
        val filter = IntentFilter().apply {
            addAction(ACTION_PERMISSION)
            addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
            addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
        }
        ContextCompat.registerReceiver(app, receiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
        scope.launch(Dispatchers.IO) { ThumbCache.trim(app) }
        scope.launch { state.collect { s -> DiagLog.trace("import") { describe(s) } } }
        scope.launch {
            var last: String? = null
            importState.collect { s ->
                val line = describe(s)
                if (line != last) { last = line; DiagLog.trace("import") { line } }
            }
        }
    }

    private fun describe(s: CameraState) = when (s) {
        is CameraState.Ready -> "camera: Ready via ${if (s.viaWifi) "wifi" else "usb"}, ${s.files.size} files" +
            (s.refreshing?.let { ", refreshing $it" } ?: "") + (if (s.unread > 0) ", ${s.unread} unread" else "")
        is CameraState.Reading -> "camera: Reading ${s.count} via ${if (s.viaWifi) "wifi" else "usb"}"
        is CameraState.Failed -> "camera: Failed: ${s.message}"
        CameraState.NoCamera -> "camera: none"
        CameraState.WaitingForPermission -> "camera: waiting for USB permission"
    }

    private fun describe(s: ImportState) = when (s) {
        is ImportState.Running -> "import: ${s.progress?.index ?: 0}/${s.total}${if (s.stopping) " stopping" else ""}${if (s.reconnecting) " reconnecting" else ""} ${s.progress?.fileName ?: ""}"
        is ImportState.Done -> "import: done ${s.result.imported} imported, ${s.result.failed.size} failed, ${s.result.notTried} not tried, cancelled ${s.result.cancelled}"
        ImportState.Idle -> "import: idle"
    }

    // ---------- Connecting ----------

    /** Looks for a camera already plugged in. */
    fun findCamera() {
        if (busy) return
        val device = pluggedIn()
        if (device != null) onDeviceAttached(device)
        else if ((_state.value as? CameraState.Failed)?.viaWifi != true) _state.value = CameraState.NoCamera
    }

    private fun pluggedIn(): UsbDevice? = usb.deviceList.values.firstOrNull { MtpCamera.isCamera(it) }

    fun onDeviceAttached(device: UsbDevice) {
        if (!MtpCamera.isCamera(device) || busy) return
        if (usb.hasPermission(device)) connectUsb(device)
        else {
            _state.value = CameraState.WaitingForPermission
            askPermission(device)
        }
    }

    private fun askPermission(device: UsbDevice) {
        val intent = Intent(ACTION_PERMISSION).setPackage(app.packageName)
        usb.requestPermission(device, PendingIntent.getBroadcast(app, 0, intent, PendingIntent.FLAG_MUTABLE))
    }

    private fun connectUsb(device: UsbDevice) = connect(viaWifi = false, tr(R.string.err_connect)) {
        val source = openUsb(device)
        Connection(CameraStore.recognise(source.identity, Protocol.USB, null), source)
    }

    private suspend fun openUsb(device: UsbDevice): MtpCamera {
        var opened: MtpCamera? = null
        try {
            withContext(Dispatchers.IO) { opened = MtpCamera.open(usb, device) }
        } catch (e: CancellationException) {
            opened?.abort() // cancelled just as it was ready: nobody else will close it
            throw e
        }
        return opened!!
    }

    /**
     * Joins the camera's Wi-Fi network and opens a session to import from. [previous] is the
     * network as the remote control left it; it is given up or taken over here.
     */
    fun connectWifi(previous: CameraNetwork.Lease? = null) {
        if (busy) return network.leave(previous)
        val camera = CameraStore.active
        connect(viaWifi = true, tr(R.string.err_connect_wifi)) {
            if (camera == null) throw NoDetailsException()
            // Over Bluetooth newer cameras hand over their network details: nothing to type.
            updateWifiFromCamera(camera.id)
            val (lease, source) = openWifi(CameraStore.list.byId(camera.id) ?: camera)
            Connection(CameraStore.recognise(source.identity, source.protocol, camera.id), source, lease)
        }
        // Does nothing when the network was taken over.
        connecting?.invokeOnCompletion { network.leave(previous) }
    }

    private class NoDetailsException : Exception(tr(R.string.err_need_wifi_details))

    private suspend fun openWifi(camera: CameraProfile, again: Boolean = false): Pair<CameraNetwork.Lease, CameraSource> {
        if (!camera.hasWifi) throw NoDetailsException()
        return connector.connect(network, camera.wifiSsid.trim(), camera.wifiPassword.trim(), { scope.launch { networkLost() } }, again) { sockets, host ->
            SonyWifi.openForImport(sockets, host, camera.protocol)
        }
    }

    private fun connect(viaWifi: Boolean, otherwise: String, open: suspend () -> Connection) {
        if (busy) return
        _state.value = CameraState.Reading(0, viaWifi)
        connecting = scope.launch {
            val opened = try {
                open()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Connecting failed", e)
                _state.value = CameraState.Failed(e.message ?: otherwise, viaWifi)
                return@launch
            }
            connection = opened
            withoutThumb.clear()
            readCard(opened)
        }
    }

    /** Android says the camera's network is gone. */
    private fun networkLost() {
        val conn = connection ?: return
        if (!conn.source.viaWifi || network.isUp(conn.lease)) return
        Log.w(TAG, "Camera Wi-Fi lost${if (importing) " during the import" else ""}")
        // Whoever is waiting for the camera hears it now, instead of when the time runs out,
        // and then connects again (an import, reading the card) or gives up.
        conn.source.abort()
        if (!importing && reading?.isActive != true) connectionLost(conn)
    }

    /**
     * Opens a new session with the same camera after the connection dropped. Over Wi-Fi: on the
     * same network if it is still up, otherwise after joining it again. Over USB: as soon as
     * the camera is back on the cable.
     */
    private suspend fun reopen(old: Connection, attempts: Int): Connection? {
        old.source.abort()
        for (attempt in 1..attempts) {
            delay(1_500L * attempt)
            val (lease, source) = try {
                if (old.source is MtpCamera) null to waitForUsb() else openWifi(CameraStore.list.byId(old.cameraId) ?: return null, again = true)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Connecting again failed (attempt $attempt): ${e.message}")
                continue
            }
            val same = CameraStore.list.byId(old.cameraId)?.isOther(source.identity, source.protocol) == false
            val again = Connection(old.cameraId, source, lease)
            val taken = same && withContext(NonCancellable + Dispatchers.Main.immediate) {
                (connection === old).also { if (it) connection = again }
            }
            if (taken) {
                Log.i(TAG, "Connected to the camera again (attempt $attempt)")
                return again
            }
            Log.w(TAG, if (same) "Connected again, but no longer needed" else "Another camera answered")
            source.abort()
            network.leave(lease)
            return null
        }
        return null
    }

    private suspend fun waitForUsb(): CameraSource {
        var asked = false
        repeat(USB_BACK_S) {
            val device = pluggedIn()
            if (device != null) {
                if (usb.hasPermission(device)) return openUsb(device)
                if (!asked) { asked = true; askPermission(device) }
            }
            delay(1_000)
        }
        throw IOException(tr(R.string.err_connection_lost))
    }

    fun disconnectWifi() {
        if (viaWifi || connecting?.isActive == true) disconnect()
        else if (connection == null) _state.value = CameraState.NoCamera
    }

    /** Ends everything that has to do with the camera, whatever it is doing. */
    fun disconnect() {
        val conn = release()
        if (conn != null) scope.launch { close(conn); network.leave(conn.lease) }
    }

    private fun release(): Connection? {
        val conn = connection
        connection = null
        connecting?.cancel()
        reading?.cancel()
        reconnecting?.cancel()
        cancelFlag.set(true)
        _state.value = CameraState.NoCamera
        return conn
    }

    private suspend fun close(conn: Connection) = withContext(NonCancellable + Dispatchers.IO) {
        // During an import the camera may be mid-transfer: drop the connection rather than wait.
        if (importing) runCatching { conn.source.abort() } else runCatching { conn.source.close() }
    }

    /**
     * Ends the import session but leaves the phone on the camera's network, for the remote
     * control to take over. Whoever calls this leaves the network in the end.
     */
    suspend fun handOver(): CameraNetwork.Lease? {
        if (!viaWifi) { if (connecting?.isActive == true && (_state.value as? CameraState.Reading)?.viaWifi == true) disconnect(); return null }
        val conn = release() ?: return null
        close(conn)
        return conn.lease
    }

    /** The camera stopped answering: say so, and let the user connect again. */
    private fun connectionLost(conn: Connection) {
        if (connection !== conn) return
        Log.w(TAG, "Connection to the camera lost")
        disconnect()
        _state.value = CameraState.Failed(tr(R.string.err_connection_lost_retry), conn.source.viaWifi)
    }

    // ---------- Reading the card ----------

    fun reload() {
        val conn = connection ?: return findCamera()
        if (!importing && reading?.isActive != true) readCard(conn)
    }

    /**
     * Reads the card. With a list from last time the gallery shows that at once, and files show
     * up as soon as the camera has named them, newest first.
     */
    private fun readCard(conn: Connection) {
        reading = scope.launch {
            var current = conn
            var secondTry = false
            while (true) {
                try {
                    return@launch readOnce(current)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    if (connection !== current) return@launch
                    Log.w(TAG, "Reading the card failed", e)
                    if (!current.source.alive) {
                        // Reading a full card takes a while; one dropped connection should not end it.
                        val again = if (secondTry) null else reopen(current, attempts = 1)
                        if (again == null) return@launch connectionLost(current)
                        secondTry = true
                        current = again
                        continue
                    }
                    disconnect()
                    _state.value = CameraState.Failed(tr(R.string.err_read_files, e.message ?: ""), current.source.viaWifi)
                    return@launch
                }
            }
        }
    }

    private suspend fun readOnce(conn: Connection) {
        val source = conn.source
        val camera = CameraStore.list.byId(conn.cameraId) ?: return
        val before = withContext(Dispatchers.IO) { CardCache.load(app, camera) }
        val lastStatus = CameraStatus(camera.battery, camera.freeBytes, camera.capacityBytes)
        _state.value = if (before.isEmpty()) CameraState.Reading(0, source.viaWifi)
            else CameraState.Ready(camera.label, before, source.viaWifi, lastStatus, refreshing = 0)

        var shown = 0L
        val listing = withContext(Dispatchers.IO) {
            source.listFiles(before) { seen, found ->
                if (connection !== conn) throw CancellationException("disconnected")
                val now = System.nanoTime()
                if (now - shown < SHOW_EVERY_NS) return@listFiles
                shown = now
                val files = merged(before, found)
                scope.launch {
                    if (connection !== conn || reading?.isActive != true) return@launch
                    _state.value = if (files.isEmpty()) CameraState.Reading(seen, source.viaWifi)
                        else CameraState.Ready(camera.label, files, source.viaWifi, lastStatus, refreshing = seen)
                }
            }
        }
        // Status only after the list: over Wi-Fi the ZV-E10 stops answering when asked for its
        // battery before the card has been read.
        val status = withContext(Dispatchers.IO) { source.status() }
        if (connection !== conn) return
        CameraStore.report(conn.cameraId, status)
        // A list with gaps is not the truth about the card: keep what was there last time as
        // well. Not forever: a file that stays away a few times in a row was deleted, and the
        // gap is something else on the card that the camera can never read.
        val files = if (listing.complete) listing.files
            else merged(before.map { it.copy(missed = it.missed + 1) }.filter { it.missed <= MAX_MISSED }, listing.files)
        withContext(Dispatchers.IO) { CardCache.save(app, conn.cameraId, files) }
        if (connection !== conn) return
        val known = CameraStore.list.byId(conn.cameraId)
        _state.value = CameraState.Ready(
            camera.label, files, source.viaWifi,
            CameraStatus(known?.battery, status.freeBytes ?: known?.freeBytes, status.capacityBytes ?: known?.capacityBytes), unread = listing.unread, unknown = listing.unknown,
        )
        report(listing, before.size)
        val fresh = newFiles()
        if (settings.state.value.autoImport && fresh.isNotEmpty()) {
            Log.i(TAG, "Auto import: ${fresh.size} new files")
            startImport(fresh)
        }
    }

    private fun report(listing: CardListing, before: Int) {
        Log.i(TAG, "Card read: ${listing.files.size} files ($before from last time), ${listing.unnamed} without a name, ${listing.unread} not described, ${listing.unknown} unknown")
        updateCard()
    }

    /** Brings "12 new" on the home screen and the widget up to date. */
    private fun updateCard() {
        val conn = connection ?: return
        val ready = _state.value as? CameraState.Ready ?: return
        if (ready.refreshing == null) CameraStore.reportCard(conn.cameraId, ready.files.size, newFiles().size)
    }

    /** The files found now, plus those of last time that have not turned up (yet). */
    private fun merged(before: List<CameraFile>, found: List<CameraFile>): List<CameraFile> {
        val keys = found.mapTo(HashSet()) { it.key }
        return (found + before.filter { it.key !in keys }).sortedByDescending { it.cameraTime }
    }

    /**
     * Files on the card that are not on the phone yet (with RAW only when RAW is imported).
     * Files without a real name are left to the user: they may be ones that are here already.
     */
    fun newFiles(): List<CameraFile> {
        val ready = _state.value as? CameraState.Ready ?: return emptyList()
        if (ready.refreshing != null) return emptyList()
        val have = imported.files.value.among(ready.files)
        val raw = settings.state.value.importRaw
        return ready.files.filter { !it.cached && !it.unnamed && it.key !in have && (raw || it.kind != MediaKind.RAW) }
    }

    // ---------- Thumbnails ----------

    /** Thumbnail from memory, from disk (also for files from last time), or from the camera. */
    suspend fun thumbnail(file: CameraFile): ImageBitmap? {
        thumbs.get(file.key)?.let { return it }
        val bytes = withContext(Dispatchers.IO) { ThumbCache.get(app, file) ?: fromCamera(file) } ?: return null
        val bitmap = withContext(Dispatchers.Default) { decode(bytes) } ?: return null
        thumbs.put(file.key, bitmap)
        return bitmap
    }

    private suspend fun fromCamera(file: CameraFile): ByteArray? {
        val conn = connection ?: return null
        if (file.cached || file.key in withoutThumb) return null
        // Over Wi-Fi the camera answers one request at a time and slowly: thumbnails would hold
        // up the import, and newer cameras do not offer them for videos there.
        if (conn.source.viaWifi && importing) return null
        if (conn.source.protocol == Protocol.PTP_IP && file.kind == MediaKind.VIDEO) return null
        val bytes = conn.source.thumbnail(file)
        when {
            bytes != null -> ThumbCache.put(app, file, bytes)
            conn.source.alive -> withoutThumb += file.key
            // While the card is read or files are copied, those notice it themselves.
            else -> withContext(Dispatchers.Main) { if (!importing && reading?.isActive != true) connectionLost(conn) }
        }
        return bytes
    }

    private fun decode(bytes: ByteArray): ImageBitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        var sample = 1
        while (bounds.outWidth / (sample * 2) >= 240) sample *= 2
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = sample })
            ?.asImageBitmap()
    }

    // ---------- Importing ----------

    /** Imports [files] in the background, with progress in a notification. */
    fun startImport(files: List<CameraFile>) {
        val conn = connection ?: return
        val camera = CameraStore.list.byId(conn.cameraId) ?: return
        // Oldest first, so the gallery fills up in shooting order.
        val todo = files.filter { !it.cached }.sortedBy { it.cameraTime }
        if (todo.isEmpty() || importing) return
        val flag = AtomicBoolean(false)
        cancelFlag = flag
        _import.value = ImportState.Running(null, todo.size)
        ImportService.start(app)
        val linkLog = if (conn.source.viaWifi) scope.launch(Dispatchers.IO) { logImportLink() } else null
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                try {
                    val track = TrackStore.load(app.filesDir)
                    val job = ImportJob(todo, camera.model, settings.state.value, camera.clockOffsetMinutes, track)
                    importer.importAll(conn.source, job, flag, reconnect = ::reconnectForImport, onImported = imported::add) {
                        _import.value = ImportState.Running(it, todo.size, stopping = flag.get())
                    }
                } catch (e: Exception) {
                    // Nothing in here should fail as a whole; but if it does, never stay on "importing".
                    Log.e(TAG, "Import broke off", e)
                    ImportResult(0, 0, emptyList(), false, stoppedBecause = e.message ?: e.javaClass.simpleName, notTried = todo.size)
                }
            }
            linkLog?.cancel()
            Log.i(TAG, "Import done: ${result.imported} imported, ${result.failed.size} failed, cancelled ${result.cancelled}, stopped: ${result.stoppedBecause}")
            _import.value = ImportState.Done(result)
            updateCard()
            connection?.let { if (!it.source.alive) connectionLost(it) }
        }
    }

    /** Called by the importer, on its own thread, when the connection dropped mid-import. */
    private fun reconnectForImport(): CameraSource? {
        val old = connection ?: return null
        val flag = cancelFlag
        if (flag.get()) return null
        fun mark(on: Boolean) { (_import.value as? ImportState.Running)?.let { _import.value = it.copy(reconnecting = on, stopping = flag.get()) } }
        mark(true)
        val job = scope.async(Dispatchers.IO) { reopen(old, attempts = if (old.source is MtpCamera) 1 else 4) }
        reconnecting = job
        return try {
            if (flag.get()) job.cancel() // "stop" came in just before the job was there to stop
            runBlocking { job.await() }?.source
        } catch (e: CancellationException) {
            null
        } finally {
            reconnecting = null
            mark(false)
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
            val bt = runCatching { app.getSystemService(BluetoothManager::class.java)?.adapter?.isEnabled }.getOrNull()
            val link = connection?.lease?.network?.describe() ?: "no camera Wi-Fi"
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
        cancelFlag.set(true)
        reconnecting?.cancel()
        if (!running.stopping) _import.value = running.copy(stopping = true)
    }

    fun dismissImportResult() { if (_import.value is ImportState.Done) _import.value = ImportState.Idle }

    /** So many incomplete readings in a row a file from last time is still shown without turning up. */
    private const val MAX_MISSED = 2
    private const val SHOW_EVERY_NS = 400_000_000L
    /** How long an import waits for the camera to come back on the cable, in seconds. */
    private const val USB_BACK_S = 60
}

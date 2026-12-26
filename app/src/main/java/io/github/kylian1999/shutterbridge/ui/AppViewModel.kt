package io.github.kylian1999.shutterbridge.ui

import android.app.Application
import android.content.IntentSender
import android.hardware.usb.UsbDevice
import androidx.annotation.StringRes
import androidx.compose.ui.graphics.ImageBitmap
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import io.github.kylian1999.shutterbridge.R
import io.github.kylian1999.shutterbridge.camera.CameraFile
import io.github.kylian1999.shutterbridge.camera.MediaKind
import io.github.kylian1999.shutterbridge.data.CameraList
import io.github.kylian1999.shutterbridge.data.CameraProfile
import io.github.kylian1999.shutterbridge.data.CameraStore
import io.github.kylian1999.shutterbridge.data.DiagLog
import io.github.kylian1999.shutterbridge.data.ImportedFiles
import io.github.kylian1999.shutterbridge.data.ImportedStore
import io.github.kylian1999.shutterbridge.data.MediaLog
import io.github.kylian1999.shutterbridge.data.Settings
import io.github.kylian1999.shutterbridge.geo.CameraPairing
import io.github.kylian1999.shutterbridge.geo.CameraPresence
import io.github.kylian1999.shutterbridge.geo.FoundCamera
import io.github.kylian1999.shutterbridge.geo.LocationService
import io.github.kylian1999.shutterbridge.geo.TrackStore
import io.github.kylian1999.shutterbridge.tr
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

enum class Filter(@StringRes val labelId: Int) {
    ALL(R.string.filter_all), PHOTOS(R.string.filter_photos), VIDEOS(R.string.filter_videos), NEW(R.string.filter_new);

    val label: String get() = tr(labelId)
}

class AppViewModel(app: Application) : AndroidViewModel(app) {
    val settings = Settings(app)
    val imported = ImportedStore.get(app)
    val pairing = CameraPairing(app)
    val remote = RemoteController(app)

    /** The import connection lives in [CameraSession], so an import goes on when the screen goes. */
    val cameraState: StateFlow<CameraState> = CameraSession.state
    val importState: StateFlow<ImportState> = CameraSession.importState

    /** Selected files, by key: a selection survives the card being read again. */
    private val _selection = MutableStateFlow<Set<String>>(emptySet())
    val selection: StateFlow<Set<String>> = _selection
    private val _filter = MutableStateFlow(Filter.ALL)
    val filter: StateFlow<Filter> = _filter
    private val _overview = MutableStateFlow(Overview())
    val overview: StateFlow<Overview> = _overview
    private val _mapData = MutableStateFlow<MapData?>(null)
    val mapData: StateFlow<MapData?> = _mapData
    private val _trackPoints = MutableStateFlow(0)
    val trackPoints: StateFlow<Int> = _trackPoints

    init {
        CameraSession.init(app)
        CameraSession.findCamera()
        viewModelScope.launch {
            var last: String? = null
            remote.state.collect { s ->
                val line = when (s) {
                    is RemoteState.Failed -> "Failed: ${s.message}"
                    is RemoteState.Live -> if (s.reconnecting) "Reconnecting" else "Live"
                    RemoteState.Connecting -> "Connecting"
                    RemoteState.Off -> "Off"
                }
                // Live comes by with every frame; once is enough for the log.
                if (line != last) { last = line; DiagLog.trace("remote") { line } }
            }
        }
        refreshTrackCount()
        // After an update Android forgets what to watch; ask again.
        CameraPresence.observeAll(app)
        // The route does not start by itself on opening the app: only the switch starts it.
        if (settings.state.value.tracking && !LocationService.running.value) {
            settings.update { it.copy(tracking = false) }
        }
    }

    fun findCamera() = CameraSession.findCamera()
    fun onDeviceAttached(device: UsbDevice) = CameraSession.onDeviceAttached(device)
    fun reload() = CameraSession.reload()

    /** Remote control and Wi-Fi import share the camera's single connection: one at a time. */
    fun connectRemote() {
        if (CameraSession.importing && CameraSession.viaWifi) return remote.refuse(tr(R.string.err_import_busy))
        viewModelScope.launch { remote.connect(CameraSession.handOver()) }
    }

    fun connectWifi() {
        viewModelScope.launch {
            remote.stop()
            CameraSession.connectWifi()
        }
    }

    fun disconnectWifi() = CameraSession.disconnectWifi()
    /** Stops connecting, or drops the connection there is. */
    fun disconnect() = CameraSession.disconnect()

    suspend fun thumbnail(file: CameraFile): ImageBitmap? = CameraSession.thumbnail(file)

    fun setFilter(f: Filter) { _filter.value = f }

    fun visibleFiles(all: List<CameraFile>, filter: Filter, have: ImportedFiles): List<CameraFile> {
        val s = settings.state.value
        return all.filter { f ->
            val isNew = f !in have
            (s.importRaw || f.kind != MediaKind.RAW) &&
                (!s.hideImported || isNew) &&
                when (filter) {
                    Filter.ALL -> true
                    Filter.PHOTOS -> f.kind != MediaKind.VIDEO
                    Filter.VIDEOS -> f.kind == MediaKind.VIDEO
                    Filter.NEW -> isNew
                }
        }
    }

    fun toggle(file: CameraFile) {
        _selection.value = _selection.value.let { if (file.key in it) it - file.key else it + file.key }
    }

    fun selectAll(files: List<CameraFile>) { _selection.value = files.map { it.key }.toSet() }
    fun clearSelection() { _selection.value = emptySet() }

    fun newFiles(): List<CameraFile> = CameraSession.newFiles()

    fun importSelected() {
        val ready = cameraState.value as? CameraState.Ready ?: return
        if (ready.refreshing != null) return
        val sel = _selection.value
        // Files from last time that the camera has not confirmed can't be copied.
        CameraSession.startImport(ready.files.filter { it.key in sel && !it.cached })
        _selection.value = emptySet()
    }

    fun importNew() = CameraSession.startImport(newFiles())
    fun cancelImport() = CameraSession.cancelImport()
    fun dismissImportResult() = CameraSession.dismissImportResult()

    fun setTracking(on: Boolean) {
        settings.update { it.copy(tracking = on) }
        LocationService.refresh(getApplication())
    }

    // ---------- Your cameras ----------

    val cameras: StateFlow<CameraList> = CameraStore.state

    /**
     * The camera being added, while its page is open. It joins the list only when it is saved,
     * so leaving halfway leaves nothing behind and the camera in use stays in use.
     */
    private val _draft = MutableStateFlow<CameraProfile?>(null)
    val draft: StateFlow<CameraProfile?> = _draft
    private var draftWatched = false

    /** Applies [change] to the camera that is being set up: the new one, or the active one. */
    private fun changeCamera(change: (CameraProfile) -> CameraProfile) {
        val d = _draft.value
        if (d != null) { _draft.value = change(d); return }
        val id = CameraStore.active?.id ?: CameraStore.add(CameraProfile(""))
        CameraStore.update(id, change)
    }

    fun pairCamera(camera: FoundCamera) = pairing.pair(camera) { cam ->
        val adding = _draft.value != null
        changeCamera { it.copy(bleAddress = cam.address, bleName = cam.name, locationToCamera = true) }
        // Without "camera on = app active" the route carries the link; otherwise the screen
        // offers to set that up next, while the camera is still on.
        if (!CameraPresence.supported && !adding) setTracking(true)
    }

    fun setLocationToCamera(on: Boolean) {
        changeCamera { it.copy(locationToCamera = on) }
        if (_draft.value != null) return
        val app = getApplication<Application>()
        when {
            LocationService.active.value -> LocationService.refresh(app)
            on && !CameraPresence.isSetUp(app, CameraStore.active?.bleAddress.orEmpty()) -> setTracking(true)
        }
    }

    /** Lets Android start the app when the camera turns on. [launch] shows Android's confirmation. */
    fun setUpCameraPresence(launch: (IntentSender) -> Unit, done: (Boolean) -> Unit) {
        val app = getApplication<Application>()
        val address = (_draft.value ?: CameraStore.active)?.bleAddress.orEmpty()
        CameraPresence.setUp(app, address, launch) { ok ->
            if (ok) {
                settings.update { it.copy(autoStart = true) }
                // The camera is on right now (it had to be, to set this up): start the session.
                if (_draft.value == null) CameraPresence.turnedOn(app, address) else draftWatched = true
            }
            done(ok)
        }
    }

    fun setAutoStart(on: Boolean) {
        settings.update { it.copy(autoStart = on) }
        LocationService.refresh(getApplication())
    }

    fun forgetCamera() {
        val camera = _draft.value ?: CameraStore.active ?: return
        removePresenceIfUnused(camera)
        changeCamera { it.copy(bleAddress = "", bleName = "", locationToCamera = false) }
        pairing.reset()
        if (_draft.value == null && LocationService.active.value) LocationService.refresh(getApplication())
    }

    /** Why the active camera cannot be changed right now, or null when it can. */
    private fun inUse(): String? = if (CameraSession.importing) tr(R.string.err_import_busy) else null

    private val _notice = MutableStateFlow<String?>(null)
    /** Something to tell the user once, such as why a tap did nothing. */
    val notice: StateFlow<String?> = _notice
    fun noticeShown() { _notice.value = null }

    /** Switches to another saved camera: its Bluetooth link and Wi-Fi details take over. */
    fun selectCamera(id: String) {
        if (CameraStore.active?.id == id) return
        inUse()?.let { _notice.value = it; return }
        letGo()
        CameraStore.choose(id)
        afterCameraChange()
    }

    /** What is connected belongs to the camera that was active until now. */
    private fun letGo() {
        CameraSession.disconnect()
        if (remote.state.value !is RemoteState.Off) remote.disconnect()
    }

    fun startAddCamera() {
        if (_draft.value != null) return
        _draft.value = CameraProfile("")
        draftWatched = false
        pairing.reset()
    }

    /** Saves the new camera with its name and Wi-Fi details (Bluetooth was paired on the way). */
    fun finishAddCamera(name: String, ssid: String, password: String): Boolean {
        val camera = _draft.value ?: return true
        inUse()?.let { _notice.value = it; return false }
        _draft.value = null
        letGo()
        CameraStore.add(camera.copy(name = name.trim(), wifiSsid = ssid.trim(), wifiPassword = password.trim()))
        afterCameraChange()
        val app = getApplication<Application>()
        if (draftWatched) CameraPresence.turnedOn(app, camera.bleAddress)
        else if (camera.locationToCamera && !CameraPresence.supported) setTracking(true)
        return true
    }

    fun cancelAddCamera() {
        val camera = _draft.value ?: return
        _draft.value = null
        removePresenceIfUnused(camera)
        pairing.reset()
    }

    fun renameCamera(id: String, name: String) = CameraStore.update(id) { it.copy(name = name.trim()) }

    fun setWifi(ssid: String, password: String) = changeCamera { it.copy(wifiSsid = ssid.trim(), wifiPassword = password.trim()) }

    fun shiftClock(minutes: Int) = changeCamera { it.copy(clockOffsetMinutes = it.clockOffsetMinutes + minutes) }
    fun resetClock() = changeCamera { it.copy(clockOffsetMinutes = 0) }

    fun removeCamera(id: String) {
        inUse()?.let { _notice.value = it; return }
        val camera = CameraStore.list.byId(id) ?: return
        val wasActive = CameraStore.active?.id == id
        if (wasActive) letGo()
        CameraStore.remove(id)
        removePresenceIfUnused(camera)
        if (wasActive) afterCameraChange()
    }

    /** Forgets the companion link of [camera], unless another saved camera is the same body. */
    private fun removePresenceIfUnused(camera: CameraProfile) {
        if (!camera.paired) return
        val sharing = CameraStore.list.cameras.any { it.id != camera.id && it.bleAddress.equals(camera.bleAddress, ignoreCase = true) }
        if (!sharing) CameraPresence.remove(getApplication(), camera.bleAddress)
    }

    private fun afterCameraChange() {
        val app = getApplication<Application>()
        _selection.value = emptySet()
        pairing.reset()
        CameraPresence.observeAll(app)
        // The new one may be on already; then its session starts, and otherwise the old one ends.
        LocationService.refresh(app)
        loadOverview()
    }

    fun loadOverview() {
        viewModelScope.launch(Dispatchers.IO) {
            _overview.value = loadOverview(getApplication(), imported.files.value.count)
        }
    }

    fun loadMap() {
        viewModelScope.launch(Dispatchers.IO) {
            val dir = getApplication<Application>().filesDir
            _mapData.value = MapData(TrackStore.load(dir).fixes, MediaLog.load(dir))
        }
    }

    fun refreshTrackCount() {
        viewModelScope.launch(Dispatchers.IO) {
            _trackPoints.value = TrackStore.load(getApplication<Application>().filesDir).size
        }
    }

    fun clearTrack() {
        TrackStore.clear(getApplication<Application>().filesDir)
        _trackPoints.value = 0
    }

    override fun onCleared() {
        pairing.reset()
        remote.disconnect()
    }
}

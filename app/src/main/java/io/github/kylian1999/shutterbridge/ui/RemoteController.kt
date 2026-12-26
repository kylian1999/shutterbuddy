package io.github.kylian1999.shutterbridge.ui

import io.github.kylian1999.shutterbridge.tr
import io.github.kylian1999.shutterbridge.R
import android.app.Application
import android.graphics.BitmapFactory
import android.util.Log
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import io.github.kylian1999.shutterbridge.camera.CameraProp
import io.github.kylian1999.shutterbridge.camera.RemoteCamera
import io.github.kylian1999.shutterbridge.camera.SonyProps
import io.github.kylian1999.shutterbridge.camera.WifiLink
import io.github.kylian1999.shutterbridge.data.Settings
import io.github.kylian1999.shutterbridge.data.StatusStore
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Executors

sealed interface RemoteState {
    data object Off : RemoteState
    data object Connecting : RemoteState
    data class Live(val model: String, val props: Map<Int, CameraProp>, val recording: Boolean, val fps: Float) : RemoteState
    data class Failed(val message: String) : RemoteState
}

/**
 * Runs the remote session: fetches live view frames in a loop and, between frames, carries
 * out commands (settings, shutter, movie) and picks up changed settings.
 */
class RemoteController(private val app: Application, private val scope: CoroutineScope, private val settings: Settings) {
    private val thread = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
    private val wifi = WifiLink(app)
    private var camera: RemoteCamera? = null
    private var loop: Job? = null
    private val commands = ConcurrentLinkedQueue<(RemoteCamera) -> Unit>()

    private val _state = MutableStateFlow<RemoteState>(RemoteState.Off)
    val state: StateFlow<RemoteState> = _state
    private val _frame = MutableStateFlow<ImageBitmap?>(null)
    val frame: StateFlow<ImageBitmap?> = _frame
    private val _busy = MutableStateFlow(false)
    /** True while a photo is being taken. */
    val busy: StateFlow<Boolean> = _busy

    fun connect() {
        if (loop?.isActive == true) return
        loop = scope.launch {
            _state.value = RemoteState.Connecting
            // Over Bluetooth the camera hands over its network details: nothing to type.
            io.github.kylian1999.shutterbridge.geo.updateWifiFromCamera(settings)
            val s = settings.state.value
            if (s.wifiSsid.isBlank()) { _state.value = RemoteState.Failed(tr(R.string.err_need_wifi_details)); return@launch }
            try {
                val link = wifi.connect(s.wifiSsid.trim(), s.wifiPassword.trim()) { scope.launch { disconnect() } }
                val cam = withContext(thread) {
                    var last: Exception? = null
                    repeat(3) { attempt ->
                        try { return@withContext RemoteCamera.open(link.network.socketFactory, link.cameraAddress) }
                        catch (e: Exception) {
                            Log.w(TAG, "Remote open failed (attempt ${attempt + 1})", e)
                            wifi.blocked(e)?.let { throw it } // a VPN or policy: trying again won't help
                            last = e
                            Thread.sleep(1000L * (attempt + 1))
                        }
                    }
                    throw last!!
                }
                Log.i(TAG, "Remote session ready: ${cam.model}")
                camera = cam
                run(cam)
            } catch (e: Exception) {
                Log.w(TAG, "Remote failed", e)
                if (_state.value !is RemoteState.Off) _state.value = RemoteState.Failed(e.message ?: tr(R.string.err_connect))
                release()
            }
        }
    }

    private suspend fun run(cam: RemoteCamera) = withContext(thread) {
        var props = cam.refresh()
        var frames = 0
        var windowStart = System.currentTimeMillis()
        var fps = 0f
        var lastRefresh = 0L
        while (isActive && camera === cam) {
            while (true) {
                val c = commands.poll() ?: break
                runCatching { c(cam) }.onFailure { Log.w(TAG, "Command failed", it) }
                lastRefresh = 0
            }
            val now = System.currentTimeMillis()
            if (now - lastRefresh > REFRESH_MS) {
                props = cam.refresh()
                lastRefresh = now
                saveStatus(cam.model, props)
            }
            val jpeg = cam.liveViewFrame()
            if (jpeg != null) {
                BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size)?.let { _frame.value = it.asImageBitmap() }
                frames++
            } else Thread.sleep(80)
            if (now - windowStart >= 2000) {
                fps = frames * 1000f / (now - windowStart)
                frames = 0; windowStart = now
            }
            val recording = (props[SonyProps.MOVIE_RECORDING]?.value ?: 0L) == 1L
            // Disconnect may have happened during this round: then stay Off.
            if (camera === cam) _state.value = RemoteState.Live(cam.model, props, recording, fps)
        }
    }

    private var lastSaved = 0L
    private fun saveStatus(model: String, props: Map<Int, CameraProp>) {
        val now = System.currentTimeMillis()
        if (now - lastSaved < 30_000) return
        lastSaved = now
        val battery = props[SonyProps.BATTERY]?.value?.toInt()?.takeIf { it in 0..100 }
        StatusStore.save(app, model, battery, null, null, props[SonyProps.SHOTS_LEFT]?.value?.takeIf { it > 0 }, "wifi")
    }

    fun setProp(code: Int, value: Long) { commands += { it.setProp(code, value) } }

    /** Steps a setting one choice up or down. */
    fun step(prop: CameraProp, delta: Int) {
        val next = when {
            prop.choices.isNotEmpty() -> {
                val i = prop.choices.indexOf(prop.value)
                prop.choices.getOrNull((if (i < 0) 0 else i) + delta)
            }
            prop.range != null -> (prop.value + delta * prop.step).takeIf { it in prop.range }
            else -> null
        } ?: return
        setProp(prop.code, next)
    }

    fun takePhoto() {
        _busy.value = true
        commands += { cam -> try { cam.takePhoto() } finally { _busy.value = false } }
    }

    fun toggleMovie() {
        val recording = (_state.value as? RemoteState.Live)?.recording ?: false
        commands += { it.movie(!recording) }
    }

    fun disconnect() {
        _state.value = RemoteState.Off
        release()
    }

    private fun release() {
        val cam = camera
        camera = null
        _frame.value = null
        commands.clear()
        scope.launch(thread) { runCatching { cam?.close() }; wifi.release() }
    }

    companion object {
        private const val TAG = "ShutterBuddy"
        private const val REFRESH_MS = 700L
    }
}

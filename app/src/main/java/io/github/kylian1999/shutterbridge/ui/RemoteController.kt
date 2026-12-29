package io.github.kylian1999.shutterbridge.ui

import android.app.Application
import android.graphics.BitmapFactory
import android.util.Log
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import io.github.kylian1999.shutterbridge.R
import io.github.kylian1999.shutterbridge.camera.AndroidWifi
import io.github.kylian1999.shutterbridge.camera.CameraConnector
import io.github.kylian1999.shutterbridge.camera.CameraNetwork
import io.github.kylian1999.shutterbridge.camera.CameraProp
import io.github.kylian1999.shutterbridge.camera.CameraStatus
import io.github.kylian1999.shutterbridge.camera.RemoteSession
import io.github.kylian1999.shutterbridge.camera.SonyProps
import io.github.kylian1999.shutterbridge.camera.SonyWifi
import io.github.kylian1999.shutterbridge.camera.WrongModeException
import io.github.kylian1999.shutterbridge.data.CameraStore
import io.github.kylian1999.shutterbridge.geo.updateWifiFromCamera
import io.github.kylian1999.shutterbridge.tr
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger

sealed interface RemoteState {
    data object Off : RemoteState
    data object Connecting : RemoteState
    data class Live(
        val name: String,
        val props: Map<Int, CameraProp>,
        val recording: Boolean,
        val fps: Float,
        /** The connection dropped and is being made again. */
        val reconnecting: Boolean = false,
    ) : RemoteState
    data class Failed(val message: String) : RemoteState
}

/**
 * Runs the remote session: fetches live view frames in a loop and, between frames, carries
 * out commands (settings, shutter, movie) and picks up changed settings. When the connection
 * drops it is made again by itself, a few times, before giving up.
 */
class RemoteController(app: Application) {
    // Its own scope: closing the session has to go on after the screen is gone.
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val worker = Dispatchers.IO.limitedParallelism(1)
    private val network = AndroidWifi.network(app)
    private val connector = CameraConnector(AndroidWifi.get(app)::blocked)
    private var job: Job? = null
    @Volatile private var session: RemoteSession? = null
    /** The session that is ending keeps the network, in [kept], for whoever comes next. */
    private var handingOver = false
    private var kept: CameraNetwork.Lease? = null
    private val commands = ConcurrentLinkedQueue<(RemoteSession) -> Unit>()

    private val _state = MutableStateFlow<RemoteState>(RemoteState.Off)
    val state: StateFlow<RemoteState> = _state
    private val _frame = MutableStateFlow<ImageBitmap?>(null)
    val frame: StateFlow<ImageBitmap?> = _frame
    private val _busy = MutableStateFlow(false)
    /** True while a photo is being taken. */
    val busy: StateFlow<Boolean> = _busy

    val active: Boolean get() = job?.isActive == true

    /** [previous] is the network as the import left it; it is given up or taken over here. */
    fun connect(previous: CameraNetwork.Lease? = null) {
        if (active) return network.leave(previous)
        val before = job // may still be saying goodbye to the camera
        _state.value = RemoteState.Connecting
        job = scope.launch {
            var left = previous
            var failures = 0
            // Stay with this camera, also when another one becomes the active one meanwhile.
            var cameraId = CameraStore.active?.id
            running.incrementAndGet()
            try {
                before?.join()
                while (true) {
                    val liveSince = try {
                        // After a drop the network is often still there: keep it for the next try.
                        runOnce(cameraId, again = _state.value is RemoteState.Live, onKnown = { cameraId = it }, onLeft = { left = it })
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Log.w(TAG, "Remote failed", e)
                        // Never been live: say why. Trying again by itself would only hide it.
                        if (_state.value !is RemoteState.Live || e is WrongModeException || e is NoDetailsException) {
                            _state.value = RemoteState.Failed(e.message ?: tr(R.string.err_connect))
                            return@launch
                        }
                        null
                    }
                    if (liveSince != null && System.nanoTime() - liveSince > STABLE_NS) failures = 0
                    if (++failures > MAX_RECONNECTS) {
                        _state.value = RemoteState.Failed(tr(R.string.err_connection_lost_retry))
                        return@launch
                    }
                    (_state.value as? RemoteState.Live)?.let { _state.value = it.copy(reconnecting = true) }
                    delay(1_000L * failures)
                }
            } finally {
                running.decrementAndGet()
                if (handingOver) kept = left else network.leave(left)
                _frame.value = null
            }
        }
    }

    private class NoDetailsException : Exception(tr(R.string.err_need_wifi_details))

    /** One connection from start to end. Returns when it dropped, with the moment it went live. */
    private suspend fun runOnce(usedId: String?, again: Boolean, onKnown: (String) -> Unit, onLeft: (CameraNetwork.Lease) -> Unit): Long {
        val id = usedId ?: throw NoDetailsException()
        // Over Bluetooth the camera hands over its network details: nothing to type.
        if (!again) updateWifiFromCamera(id)
        val camera = CameraStore.list.byId(id)?.takeIf { it.hasWifi } ?: throw NoDetailsException()
        val (lease, remote) = connector.connect(
            network, camera.wifiSsid.trim(), camera.wifiPassword.trim(),
            // Stops waiting for the camera; the loop below then ends and connects again.
            onLost = { session?.abort() }, again,
        ) { sockets, host -> SonyWifi.openForRemote(sockets, host, camera.protocol, camera.impliedModel) }
        session = remote
        try {
            val cameraId = CameraStore.recognise(remote.identity, remote.protocol, id).also(onKnown)
            Log.i(TAG, "Remote session ready: ${remote.identity.model}")
            val started = System.nanoTime()
            try {
                loop(remote, cameraId)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Remote connection dropped: ${e.message}")
            }
            return started
        } finally {
            session = null
            commands.clear()
            _busy.value = false
            // Before closing: when stopped, nothing after that is carried out any more.
            onLeft(lease)
            withContext(NonCancellable + worker) { runCatching { remote.close() } }
        }
    }

    private suspend fun loop(remote: RemoteSession, cameraId: String) = withContext(worker) {
        val name = CameraStore.list.byId(cameraId)?.label ?: remote.identity.model
        var props = remote.refresh()
        var frames = 0
        var windowStart = System.nanoTime()
        var fps = 0f
        var lastRefresh = 0L
        var lastSaved = 0L
        while (true) {
            ensureActive()
            while (true) {
                val command = commands.poll() ?: break
                command(remote)
                lastRefresh = 0
            }
            if (System.nanoTime() - lastRefresh > REFRESH_NS) {
                props = remote.refresh()
                lastRefresh = System.nanoTime()
                if (lastRefresh - lastSaved > SAVE_NS) { lastSaved = lastRefresh; saveStatus(cameraId, props) }
            }
            val jpeg = remote.liveViewFrame()
            if (jpeg != null) {
                BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size)?.let { _frame.value = it.asImageBitmap() }
                frames++
            } else delay(40)
            val now = System.nanoTime()
            if (now - windowStart >= 2_000_000_000) {
                fps = frames * 1e9f / (now - windowStart)
                frames = 0; windowStart = now
            }
            ensureActive() // disconnected during this round: do not come back to life
            _state.value = RemoteState.Live(name, props, props[SonyProps.MOVIE_RECORDING]?.value == 1L, fps)
        }
    }

    private fun saveStatus(cameraId: String, props: Map<Int, CameraProp>) {
        val battery = props[SonyProps.BATTERY]?.value?.toInt()?.takeIf { it in 0..100 }
        CameraStore.report(cameraId, CameraStatus(battery), props[SonyProps.SHOTS_LEFT]?.value?.takeIf { it > 0 })
    }

    fun setProp(code: Int, value: Long) { if (session != null) commands += { it.setProp(code, value) } }

    fun takePhoto() {
        if (session == null || !_busy.compareAndSet(expect = false, update = true)) return
        commands += { camera -> try { camera.takePhoto() } finally { _busy.value = false } }
    }

    fun toggleMovie() {
        val recording = (_state.value as? RemoteState.Live)?.takeIf { session != null }?.recording ?: return
        commands += { it.movie(!recording) }
    }

    /** Shows [message] instead of connecting. */
    fun refuse(message: String) { if (!active) _state.value = RemoteState.Failed(message) }

    fun disconnect() { scope.launch { stop() } }

    /** Ends the session and waits until the camera is free for the next one. */
    suspend fun stop() {
        val running = job ?: run { _state.value = RemoteState.Off; return }
        val open = session
        _state.value = RemoteState.Off
        // Normally the loop ends within one frame and says goodbye. A camera that is silent by
        // then does not get to keep us waiting.
        val hurry = scope.launch { delay(2_500); open?.abort() }
        running.cancelAndJoin()
        hurry.cancel()
        if (job === running) { job = null; _state.value = RemoteState.Off }
    }

    /**
     * Ends the session but leaves the phone on the camera's network, for the import to take
     * over. Whoever calls this leaves the network in the end.
     */
    suspend fun handOver(): CameraNetwork.Lease? {
        handingOver = true
        var lease: CameraNetwork.Lease? = null
        try {
            stop()
            lease = kept
        } finally {
            handingOver = false
            if (lease == null) network.leave(kept)
            kept = null
        }
        return lease
    }

    companion object {
        private const val TAG = "ShutterBuddy"
        private const val REFRESH_NS = 700_000_000L
        private const val SAVE_NS = 30_000_000_000L
        private const val MAX_RECONNECTS = 4
        /** Live for this long means the connection is good again: count failures from zero. */
        private const val STABLE_NS = 20_000_000_000L

        /** True while a camera is under remote control, or being connected for it. */
        val anyActive: Boolean get() = running.get() > 0
        /** Counted: a session that is still saying goodbye must not switch this off for the next. */
        private val running = AtomicInteger()
    }
}

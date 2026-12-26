package io.github.kylian1999.shutterbridge.camera

import io.github.kylian1999.shutterbridge.R
import io.github.kylian1999.shutterbridge.tr
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.Closeable
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.SocketFactory
import kotlin.coroutines.resume

/** The phone's part of joining an access point. In the tests a fake takes its place. */
interface WifiJoiner {
    interface Events {
        fun joined(network: JoinedNetwork)
        /** The access point's own address, once Android tells it. */
        fun accessPoint(bssid: String)
        /** Not found in time, refused by the user, or the wrong password. */
        fun unavailable()
        fun lost()
    }

    /** Starts joining [ssid]; closing the result gives up, or leaves the network again. */
    fun join(ssid: String, password: String, bssid: String?, timeoutMs: Int, events: Events): Closeable
}

/** The camera's network once the phone is on it. */
interface JoinedNetwork {
    /** Makes connections that go over the camera's network, whatever else the phone is on. */
    val sockets: SocketFactory
    val cameraAddress: String
    /** The phone stays on another Wi-Fi network too, which can slow imports down. */
    val sharesRadio: Boolean get() = false
    /** Band, rates and signal, for the log. */
    fun describe(): String = ""
}

/** Remembers which access point belongs to a network name, so Android need not ask again. */
interface AccessPoints {
    operator fun get(ssid: String): String?
    fun remember(ssid: String, bssid: String)
    fun forget(ssid: String)
}

/**
 * The one owner of the camera's Wi-Fi network. Importing and remote control both get it here:
 * the phone can be on only one camera network at a time, and leaving it just to join it again
 * for the other screen costs half a minute.
 *
 * Joining can be cancelled at any moment by cancelling the calling coroutine; the request to
 * Android is withdrawn then and the next [join] starts afresh.
 */
class CameraNetwork(
    private val joiner: WifiJoiner,
    private val accessPoints: AccessPoints,
    private val pinnedTimeoutMs: Int = PINNED_TIMEOUT_MS,
    private val timeoutMs: Int = TIMEOUT_MS,
) {
    /** The right to use the network, until [leave] or until someone else joins. */
    class Lease internal constructor(val network: JoinedNetwork, internal val onLost: () -> Unit)

    private class Held(val ssid: String) {
        var request: Closeable? = null
        var lease: Lease? = null
        var up = true
    }

    private val joining = Mutex()
    private val lock = Any()
    private var held: Held? = null

    /**
     * Joins the network, or takes it over when the phone is on it already. [onLost] is called
     * when the network goes away later, unless the lease was given up or taken over by then.
     *
     * With [again] (the connection just dropped) only the access point it was on is looked for:
     * asking for the name would put Android's question on the screen in the middle of an import.
     */
    suspend fun join(ssid: String, password: String, again: Boolean = false, onLost: () -> Unit): Lease = joining.withLock {
        synchronized(lock) {
            val h = held
            val network = h?.lease?.network
            if (h != null && network != null && h.up && h.ssid == ssid) {
                return@withLock Lease(network, onLost).also { h.lease = it }
            }
        }
        drop()
        // With the camera's own access point pinned, Android connects straight away once you
        // allowed it before; with the name alone it asks again every time. If that access point
        // is not there (another camera with this name, a reset one), fall back to the name.
        val pinned = accessPoints[ssid]
        if (pinned != null) {
            attempt(ssid, password, pinned, pinnedTimeoutMs, onLost)?.let { return@withLock it }
            if (again) throw IOException(tr(R.string.err_wifi_unavailable))
            accessPoints.forget(ssid)
        }
        attempt(ssid, password, null, timeoutMs, onLost) ?: throw IOException(tr(R.string.err_wifi_unavailable))
    }

    /** One request to Android; null when the network could not be joined. */
    private suspend fun attempt(ssid: String, password: String, bssid: String?, timeoutMs: Int, onLost: () -> Unit): Lease? {
        val h = Held(ssid)
        synchronized(lock) { held = h }
        val network = suspendCancellableCoroutine { cont ->
            val answered = AtomicBoolean(false)
            val events = object : WifiJoiner.Events {
                override fun joined(network: JoinedNetwork) {
                    if (answered.compareAndSet(false, true)) cont.resume(network) { _, _, _ -> drop(h) }
                }
                override fun accessPoint(bssid: String) = accessPoints.remember(ssid, bssid)
                override fun unavailable() {
                    if (answered.compareAndSet(false, true)) cont.resume(null)
                }
                override fun lost() {
                    val lease = synchronized(lock) { h.up = false; h.lease }
                    drop(h) // the request is of no use any more; the next join makes a new one
                    // Gone before it was really there: whoever is waiting must not wait forever.
                    if (answered.compareAndSet(false, true)) cont.resume(null)
                    lease?.onLost?.invoke()
                }
            }
            cont.invokeOnCancellation { drop(h) }
            val request = joiner.join(ssid, password, bssid, timeoutMs, events)
            // Cancelled in the meantime: nobody will close this request otherwise.
            val dropped = synchronized(lock) { h.request = request; held !== h }
            if (dropped) runCatching { request.close() }
        }
        val lease = synchronized(lock) {
            if (network == null || !h.up || held !== h) null else Lease(network, onLost).also { h.lease = it }
        }
        if (lease == null) drop(h)
        return lease
    }

    /** Gives the network up. Does nothing when someone else has taken it over since. */
    fun leave(lease: Lease?) {
        val h = synchronized(lock) { held?.takeIf { lease != null && it.lease === lease } } ?: return
        drop(h)
    }

    /** True while the phone is on the network this lease is for. */
    fun isUp(lease: Lease?): Boolean = synchronized(lock) { lease != null && held?.lease === lease && held?.up == true }

    private fun drop(which: Held? = null) {
        val request = synchronized(lock) {
            val h = which ?: held ?: return
            if (held === h) held = null
            h.lease = null
            h.request.also { h.request = null }
        }
        runCatching { request?.close() }
    }

    companion object {
        /** A known camera that is on answers within a few seconds, or it is not there. */
        const val PINNED_TIMEOUT_MS = 20_000
        /**
         * Time for Android to find the camera, ask you, and join. Finding it alone can take
         * 15 to 20 seconds on some phones, so 30 seconds was often just too short.
         */
        const val TIMEOUT_MS = 60_000
    }
}

package io.github.kylian1999.shutterbridge.camera

import android.util.Log
import io.github.kylian1999.shutterbridge.R
import io.github.kylian1999.shutterbridge.tr
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import java.io.Closeable
import java.io.IOException
import java.net.ConnectException
import java.net.InetAddress
import java.net.NoRouteToHostException
import java.net.Socket
import java.net.SocketTimeoutException
import javax.net.SocketFactory
import kotlin.concurrent.thread
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Makes sockets and can drop them all at once, so waiting for a camera that does not answer
 * stops the moment you cancel, instead of when the time runs out.
 */
class AbortableSockets(private val inner: SocketFactory) : SocketFactory() {
    private val open = ArrayList<Socket>()
    private var aborted = false

    fun abort() {
        val all = synchronized(open) { aborted = true; open.toList().also { open.clear() } }
        all.forEach { runCatching { it.close() } }
    }

    override fun createSocket(): Socket {
        val socket = inner.createSocket()
        val late = synchronized(open) {
            if (!aborted) { open.removeAll { it.isClosed }; open += socket }
            aborted
        }
        if (late) { socket.close(); throw IOException("cancelled") }
        return socket
    }

    override fun createSocket(host: String, port: Int): Socket = throw UnsupportedOperationException()
    override fun createSocket(host: String, port: Int, localHost: InetAddress, localPort: Int): Socket = throw UnsupportedOperationException()
    override fun createSocket(host: InetAddress, port: Int): Socket = throw UnsupportedOperationException()
    override fun createSocket(address: InetAddress, port: Int, localAddress: InetAddress, localPort: Int): Socket =
        throw UnsupportedOperationException()
}

/** Opens a session with the camera once the phone is on its network. */
class CameraConnector(
    /** Turns "Android does not let the app on this network" into a clear error; see [AndroidWifi.blocked]. */
    private val blocked: (Throwable) -> IOException?,
    private val attempts: Int = 4,
    private val pauseMs: Long = 1_000,
) {
    /**
     * Joins the camera's network and opens a session on it. When the network turns out to be
     * going down (the camera was just switched to another mode), joins once more.
     */
    suspend fun <T : Closeable> connect(
        network: CameraNetwork, ssid: String, password: String, onLost: () -> Unit, again: Boolean = false, open: (SocketFactory, String) -> T,
    ): Pair<CameraNetwork.Lease, T> {
        var secondTry = false
        while (true) {
            val lease = network.join(ssid, password, again, onLost)
            try {
                return lease to open(lease.network, open)
            } catch (e: Exception) {
                val wentDown = e is IOException && !network.isUp(lease)
                network.leave(lease)
                if (!wentDown || secondTry) throw e
                Log.i(TAG, "The camera's network went away; joining again")
                secondTry = true
            }
        }
    }

    /**
     * Runs [open], trying again for a while: the camera's server can need a moment after its
     * network is up. Cancelling the calling coroutine drops the connection attempt at once.
     */
    suspend fun <T : Closeable> open(network: JoinedNetwork, open: (SocketFactory, String) -> T): T {
        var last: Exception? = null
        for (attempt in 1..attempts) {
            try {
                return once(network, open)
            } catch (e: WrongModeException) {
                throw e // the camera answered; asking again gives the same answer
            } catch (e: IOException) {
                Log.w(TAG, "Opening the camera failed (attempt $attempt): ${e.message}")
                blocked(e)?.let { throw it }
                last = e
            }
            if (attempt < attempts) delay(pauseMs * attempt)
        }
        throw explain(last!!)
    }

    private suspend fun <T : Closeable> once(network: JoinedNetwork, open: (SocketFactory, String) -> T): T =
        suspendCancellableCoroutine { cont ->
            val sockets = AbortableSockets(network.sockets)
            cont.invokeOnCancellation { sockets.abort() }
            thread(isDaemon = true, name = "camera-open") {
                try {
                    val session = open(sockets, network.cameraAddress)
                    // Cancelled just now: nobody will use the session, so close it again.
                    cont.resume(session) { _, unused, _ -> thread(isDaemon = true) { runCatching { unused.close() } } }
                } catch (e: Throwable) {
                    sockets.abort()
                    if (cont.isActive) cont.resumeWithException(e)
                }
            }
        }

    /** Java's own words ("failed to connect to /192.168…") help nobody. */
    private fun explain(e: Exception): Exception = when (e) {
        is ConnectException, is NoRouteToHostException, is SocketTimeoutException -> IOException(tr(R.string.err_camera_silent), e)
        else -> e
    }

    private companion object { const val TAG = "ShutterBuddy" }
}

/** The camera answered, but is not in the mode this needs (or cannot do it at all). */
class WrongModeException(message: String, cause: Throwable? = null) : IOException(message, cause)

package io.github.kylian1999.shutterbridge.camera

import android.util.Log
import io.github.kylian1999.shutterbridge.data.Diagnostics
import java.io.IOException
import javax.net.SocketFactory

/** A Sony camera in "Smartphone Connect" (remote) mode over Wi-Fi (PTP/IP). */
class PtpRemote private constructor(private val session: SonyPtp.Session) : RemoteSession {
    private val ptp = session.ptp
    override val identity: CameraIdentity get() = session.identity
    override val protocol: Protocol get() = Protocol.PTP_IP
    private val props = HashMap<Int, CameraProp>()

    private fun start(report: MutableList<String>) {
        // The settings list fills a moment after the handshake.
        for (i in 0 until 10) {
            refresh()
            if (props.size > 10) break
            Thread.sleep(300)
        }
        report += "Settings (${props.size}): " + props.values.sortedBy { it.code }.joinToString(" ") {
            "%04X%s=%d".format(it.code, if (it.canChange) "*" else "", it.value)
        }
        val frame = liveViewFrame()
        report += "Live view: ${frame?.let { "${it.size} byte JPEG" } ?: "none"}"
    }

    /** Reads settings that changed since the last call (the first call returns all) and merges them. */
    override fun refresh(): Map<Int, CameraProp> {
        val r = ptp.operation(SDIO_GET_ALL_EXT_DEVICE_PROP_INFO, 1)
        if (r.ok) SonyProps.parseAll(r.data).forEach { props[it.code] = it }
        return HashMap(props)
    }

    override fun setProp(code: Int, value: Long): Boolean {
        val prop = props[code] ?: return false
        val ok = ptp.operationOut(SDIO_SET_EXT_DEVICE_PROP_VALUE, SonyProps.encode(prop.type, value), code).ok
        if (!ok) Log.w(TAG, "Set %04X = %d refused".format(code, value))
        return ok
    }

    /** Presses (true) or releases (false) a camera button. */
    private fun button(code: Int, down: Boolean): Boolean =
        ptp.operationOut(SDIO_CONTROL_DEVICE, SonyProps.encode(0x0004, if (down) 2 else 1), code).ok

    /** Half press, wait for focus, full press, release. */
    override fun takePhoto(): Boolean {
        try {
            button(BUTTON_S1, true)
            waitForFocus()
            val ok = button(BUTTON_S2, true)
            Thread.sleep(150)
            return ok
        } finally {
            // Never leave the shutter pressed: the camera would keep shooting in continuous mode.
            if (ptp.alive) {
                button(BUTTON_S2, false)
                button(BUTTON_S1, false)
            }
        }
    }

    /**
     * Until the camera reports what the autofocus found, instead of a fixed pause: quick when
     * focus is there at once, patient in the dark. In manual focus there is nothing to wait for.
     */
    private fun waitForFocus() {
        val mode = props[SonyProps.FOCUS_MODE]?.value
        if (!props.containsKey(SonyProps.FOCUS_FOUND)) { Thread.sleep(FOCUS_PAUSE_MS); return }
        if (mode == SonyProps.MANUAL_FOCUS) return
        val until = System.nanoTime() + MAX_FOCUS_MS * 1_000_000
        do {
            Thread.sleep(60)
            val state = refresh()[SonyProps.FOCUS_FOUND]?.value ?: return
            if (state != FOCUS_IDLE) return // found, following, or not possible: take it now
        } while (System.nanoTime() < until)
    }

    override fun movie(start: Boolean): Boolean {
        val ok = button(BUTTON_MOVIE, true)
        Thread.sleep(100)
        button(BUTTON_MOVIE, false)
        Log.i(TAG, "Movie ${if (start) "start" else "stop"}: $ok")
        return ok
    }

    override fun liveViewFrame(): ByteArray? {
        val r = ptp.operation(GET_OBJECT, LIVE_VIEW_HANDLE)
        return if (r.ok) SonyProps.liveViewJpeg(r.data) else null
    }

    override fun close() = ptp.close()
    override fun abort() = ptp.abort()

    companion object {
        private const val TAG = "ShutterBuddy"
        private const val GET_OBJECT = 0x1009
        private const val SDIO_SET_EXT_DEVICE_PROP_VALUE = 0x9205
        private const val SDIO_CONTROL_DEVICE = 0x9207
        private const val SDIO_GET_ALL_EXT_DEVICE_PROP_INFO = 0x9209
        private const val LIVE_VIEW_HANDLE = 0xFFFFC002.toInt()
        private const val BUTTON_S1 = 0xD2C1
        private const val BUTTON_S2 = 0xD2C2
        private const val BUTTON_MOVIE = 0xD2C8
        private const val FOCUS_IDLE = 1L
        private const val FOCUS_PAUSE_MS = 350L
        private const val MAX_FOCUS_MS = 1_500L

        fun open(factory: SocketFactory, host: String, port: Int = PtpIp.PORT): PtpRemote {
            val report = ArrayList<String>()
            try {
                val session = SonyPtp.open(factory, host, port, SonyPtp.FUNCTION_REMOTE, report)
                val remote = PtpRemote(session)
                try {
                    remote.start(report)
                } catch (e: IOException) {
                    session.ptp.abort()
                    throw e
                }
                Diagnostics.record("wifi-remote", report)
                // A silent camera is noticed sooner this way, so the picture comes back sooner.
                session.ptp.readTimeoutMs = READ_TIMEOUT_MS
                return remote
            } catch (e: Exception) {
                if (report.isNotEmpty()) Diagnostics.record("wifi-remote", report + "Failed: ${e.message}")
                throw e
            }
        }

        private const val READ_TIMEOUT_MS = 10_000
    }
}

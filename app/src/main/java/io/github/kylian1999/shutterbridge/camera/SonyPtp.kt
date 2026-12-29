package io.github.kylian1999.shutterbridge.camera

import io.github.kylian1999.shutterbridge.R
import io.github.kylian1999.shutterbridge.data.PtpDeviceInfo
import io.github.kylian1999.shutterbridge.tr
import java.io.IOException
import javax.net.SocketFactory

/** Sony's own operations on top of PTP, and the steps that open a session with them. */
internal object SonyPtp {
    const val GET_DEVICE_INFO = 0x1001
    const val SDIO_CONNECT = 0x9201
    const val SDIO_GET_EXT_DEVICE_INFO = 0x9202
    const val SDIO_OPEN_SESSION = 0x9210

    const val FUNCTION_REMOTE = 0
    const val FUNCTION_CONTENTS_TRANSFER = 1
    private const val PROTOCOL_VERSION = 300

    class Session(val ptp: PtpIp, val info: PtpDeviceInfo?) {
        val identity = CameraIdentity(
            model = info?.model?.ifBlank { null } ?: ptp.cameraName,
            firmware = info?.version?.ifBlank { null },
            body = info?.body,
        )

        fun supports(operation: Int) = info == null || operation in info.operations
        /** Like [supports], but only when the camera said so itself. */
        fun lists(operation: Int) = info != null && operation in info.operations
    }

    /**
     * Connects and asks for [function]. The camera only agrees when it is in the matching mode
     * ("Send to Smartphone" or "Smartphone Connect"). What the camera says goes into [report].
     */
    fun open(factory: SocketFactory, host: String, port: Int, function: Int, report: MutableList<String>): Session {
        val ptp = PtpIp.connect(factory, host, "ShutterBuddy", port = port)
        try {
            val answer = ptp.operation(GET_DEVICE_INFO)
            if (!answer.ok) throw IOException(tr(R.string.err_not_responding))
            val info = PtpDeviceInfo.parse(answer.data)
            report += info?.describe() ?: listOf("DeviceInfo unreadable (${answer.data.size} bytes)")
            report += "PTP/IP name: ${ptp.cameraName}"
            val session = Session(ptp, info)
            if (!session.supports(SDIO_OPEN_SESSION)) throw WrongModeException(tr(R.string.err_wifi_protocol_unsupported))
            val open = ptp.operation(SDIO_OPEN_SESSION, 1, function)
            report += "SDIO_OpenSession($function): 0x%04X".format(open.code)
            if (!open.ok) {
                throw IOException(tr(if (function == FUNCTION_REMOTE) R.string.err_not_smartphone_connect else R.string.err_no_session))
            }
            // Three steps, with the protocol version announced before the last one.
            val steps = ptp.operation(SDIO_CONNECT, 1, 0, 0).ok && ptp.operation(SDIO_CONNECT, 2, 0, 0).ok
            ptp.operation(SDIO_GET_EXT_DEVICE_INFO, PROTOCOL_VERSION)
            if (!steps || !ptp.operation(SDIO_CONNECT, 3, 0, 0).ok) throw IOException(tr(R.string.err_handshake))
            ptp.readTimeoutMs = PtpIp.DEFAULT_READ_TIMEOUT_MS
            return session
        } catch (e: Exception) {
            ptp.close()
            throw e
        }
    }
}

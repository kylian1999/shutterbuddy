package io.github.kylian1999.shutterbridge.camera

import android.util.Log
import java.io.IOException
import java.net.ConnectException
import javax.net.SocketFactory

/**
 * Finds out how a camera wants to be spoken to. Newer Sony cameras answer PTP over Wi-Fi, older
 * ones run web services; which one it is can't be read from the model name with certainty, so
 * just ask. A camera that refuses the one port at once is asked on the other.
 */
object SonyWifi {
    fun openForImport(sockets: SocketFactory, host: String, usual: Protocol?): CameraSource = firstThatAnswers(
        usual,
        ptp = { PtpCamera.open(sockets, host) },
        web = { WebCamera.open(sockets, host) },
    )

    fun openForRemote(sockets: SocketFactory, host: String, usual: Protocol?, model: String?): RemoteSession = firstThatAnswers(
        usual,
        ptp = { PtpRemote.open(sockets, host) },
        web = { WebRemote.open(sockets, host, model) },
    )

    internal fun <T> firstThatAnswers(usual: Protocol?, ptp: () -> T, web: () -> T): T {
        val order = if (usual == Protocol.WEB) listOf(web, ptp) else listOf(ptp, web)
        var first: IOException? = null
        for (way in order) {
            try {
                return way()
            } catch (e: IOException) {
                // Only "nobody listens here" and "not for this camera" are a reason to try the
                // other way; anything else means this was the right one and it went wrong.
                val other = (e is ConnectException && !AndroidWifi.isPermissionDenied(e)) || e is WrongModeException
                if (!other) throw e
                Log.i("ShutterBuddy", "Camera does not answer this way: ${e.message}")
                // Being told "wrong mode" says more than being refused.
                if (first == null || (first is ConnectException && e is WrongModeException)) first = e
            }
        }
        throw first!!
    }
}

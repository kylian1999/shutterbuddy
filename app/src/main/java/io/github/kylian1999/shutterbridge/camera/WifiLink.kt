package io.github.kylian1999.shutterbridge.camera

import io.github.kylian1999.shutterbridge.tr
import io.github.kylian1999.shutterbridge.R
import android.content.Context
import android.net.ConnectivityManager
import android.net.MacAddress
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiNetworkSpecifier
import androidx.annotation.RequiresApi
import kotlinx.coroutines.suspendCancellableCoroutine
import java.io.IOException
import java.net.Inet4Address
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Joins the camera's own Wi-Fi network for this app only. Android asks the user once to
 * allow it; the phone keeps using its normal network for everything else where it can.
 */
class WifiLink(context: Context) {
    private val connectivity = context.getSystemService(ConnectivityManager::class.java)
    private val prefs = context.applicationContext.getSharedPreferences("wifi_bssid", Context.MODE_PRIVATE)
    private var callback: ConnectivityManager.NetworkCallback? = null

    class Connected(val network: Network, val cameraAddress: String)

    /** Connects to [ssid]; [onLost] is called if the network goes away later. */
    suspend fun connect(ssid: String, password: String, onLost: () -> Unit): Connected =
        suspendCancellableCoroutine { cont ->
            release()
            // With the camera's own access point pinned, Android connects straight away once
            // you allowed it before; with the name alone it asks again every time, and only
            // after a scan has found the camera.
            val pinned = rememberedBssid(ssid)
            val specifier = WifiNetworkSpecifier.Builder()
                .setSsid(ssid)
                .setWpa2Passphrase(password)
                .apply { pinned?.let { runCatching { setBssid(MacAddress.fromString(it)) } } }
                .build()
            android.util.Log.i("ShutterBuddy", "Joining camera Wi-Fi" + if (pinned != null) " (known access point)" else "")
            val request = NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .setNetworkSpecifier(specifier)
                .build()
            var resumed = false
            val events = object : LinkEvents {
                override fun capabilities(network: Network, caps: NetworkCapabilities) {
                    remember(ssid, (caps.transportInfo as? android.net.wifi.WifiInfo)?.bssid)
                }

                override fun available(network: Network) {
                    if (resumed) return
                    resumed = true
                    logLink(network)
                    cont.resume(Connected(network, cameraAddress(network)))
                }

                override fun unavailable() {
                    if (resumed) return
                    resumed = true
                    // A pinned access point that is not found: try by name alone next time.
                    if (pinned != null) forget(ssid)
                    cont.resumeWithException(IOException(tr(R.string.err_wifi_unavailable)))
                }

                override fun lost(network: Network) {
                    if (resumed) onLost()
                }
            }
            // On Android 12+ ask for the access point's address too, so it can be pinned next time.
            val cb = if (android.os.Build.VERSION.SDK_INT >= 31) {
                LinkCallback(ConnectivityManager.NetworkCallback.FLAG_INCLUDE_LOCATION_INFO, events)
            } else {
                LinkCallback(events)
            }
            callback = cb
            connectivity.requestNetwork(request, cb, TIMEOUT_MS)
            cont.invokeOnCancellation { release() }
        }

    /**
     * How good the camera's Wi-Fi link is, for the log: band, speed, signal, and whether the
     * phone stays on another Wi-Fi network at the same time (that shares the radio and can
     * slow transfers down a lot).
     */
    @Volatile var alsoOnOtherWifi = false
        private set

    private fun logLink(network: Network) {
        runCatching {
            val caps = connectivity.getNetworkCapabilities(network)
            val info = caps?.transportInfo as? android.net.wifi.WifiInfo
            val other = connectivity.allNetworks.filter { it != network }.mapNotNull { connectivity.getNetworkCapabilities(it) }
                .any { it.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) }
            alsoOnOtherWifi = other
            android.util.Log.i("ShutterBuddy", "Camera Wi-Fi: " + (info?.let {
                "${it.frequency} MHz, link ${it.linkSpeed} Mbps (rx ${if (android.os.Build.VERSION.SDK_INT >= 29) it.rxLinkSpeedMbps else -1}), RSSI ${it.rssi} dBm"
            } ?: "no details") + (if (other) "; phone also on another Wi-Fi network at the same time" else "") +
                if (vpnActive()) "; a VPN is active" else "")
        }
    }

    /** One line on the camera link now, for the import log: band, rates and signal. */
    fun linkNow(network: Network): String = runCatching {
        val info = connectivity.getNetworkCapabilities(network)?.transportInfo as? android.net.wifi.WifiInfo
            ?: return "camera Wi-Fi gone"
        val rx = if (android.os.Build.VERSION.SDK_INT >= 29) info.rxLinkSpeedMbps else -1
        val tx = if (android.os.Build.VERSION.SDK_INT >= 29) info.txLinkSpeedMbps else -1
        "${info.frequency} MHz, RSSI ${info.rssi} dBm, rx $rx / tx $tx Mbps"
    }.getOrDefault("no details")

    private fun rememberedBssid(ssid: String): String? = prefs.getString(ssid, null)?.takeIf(::usableBssid)

    private fun remember(ssid: String, bssid: String?) {
        if (bssid == null || !usableBssid(bssid)) return
        if (prefs.getString(ssid, null) != bssid) prefs.edit().putString(ssid, bssid.lowercase()).apply()
    }

    private fun forget(ssid: String) = prefs.edit().remove(ssid).apply()

    /** True while a VPN runs on the phone (for this app). */
    fun vpnActive(): Boolean = runCatching {
        val active = connectivity.activeNetwork?.let { connectivity.getNetworkCapabilities(it) }
        active?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true ||
            @Suppress("DEPRECATION")
            connectivity.allNetworks.any { connectivity.getNetworkCapabilities(it)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true }
    }.getOrDefault(false)

    /**
     * When Android refused to let the app use the camera's network, a clear error to show
     * instead of [e]; null for any other failure. Android refuses with EPERM, most often
     * because a VPN runs with "Block connections without VPN" on. Retrying does not help.
     */
    fun blocked(e: Throwable): IOException? {
        if (!isPermissionDenied(e)) return null
        return IOException(tr(if (vpnActive()) R.string.err_vpn_blocks else R.string.err_network_blocked), e)
    }

    fun release() {
        callback?.let { runCatching { connectivity.unregisterNetworkCallback(it) } }
        callback = null
    }

    /** The camera is the network's DHCP server and gateway; a ZV-E10 uses 192.168.122.1. */
    private fun cameraAddress(network: Network): String {
        val props = connectivity.getLinkProperties(network)
        if (props != null) {
            if (android.os.Build.VERSION.SDK_INT >= 30) {
                props.dhcpServerAddress?.hostAddress?.let { return it }
            }
            props.routes.firstNotNullOfOrNull { r ->
                r.gateway?.takeIf { it is Inet4Address && !it.isAnyLocalAddress }?.hostAddress
            }?.let { return it }
        }
        return DEFAULT_CAMERA_ADDRESS
    }

    private interface LinkEvents {
        fun capabilities(network: Network, caps: NetworkCapabilities)
        fun available(network: Network)
        fun unavailable()
        fun lost(network: Network)
    }

    private class LinkCallback : ConnectivityManager.NetworkCallback {
        private val events: LinkEvents

        constructor(events: LinkEvents) : super() { this.events = events }

        @RequiresApi(31)
        constructor(flags: Int, events: LinkEvents) : super(flags) { this.events = events }

        override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) = events.capabilities(network, caps)
        override fun onAvailable(network: Network) = events.available(network)
        override fun onUnavailable() = events.unavailable()
        override fun onLost(network: Network) = events.lost(network)
    }

    companion object {
        /** A real access point address; Android hands out 02:00:00:00:00:00 when it hides it. */
        fun usableBssid(bssid: String): Boolean =
            BSSID.matches(bssid) && !bssid.equals("02:00:00:00:00:00", ignoreCase = true) &&
                !bssid.equals("00:00:00:00:00:00", ignoreCase = true) && !bssid.equals("ff:ff:ff:ff:ff:ff", ignoreCase = true)

        private val BSSID = Regex("[0-9a-fA-F]{2}(:[0-9a-fA-F]{2}){5}")

        /**
         * Time for Android to find the camera, ask you, and join. Finding it alone can take
         * 15 to 20 seconds on some phones, so 30 seconds was often just too short.
         */
        private const val TIMEOUT_MS = 60_000
        /** EPERM anywhere in the chain, as Network.bindSocket throws when the app may not use the network. */
        fun isPermissionDenied(e: Throwable): Boolean = generateSequence(e) { it.cause }.take(8).any {
            (it is android.system.ErrnoException && it.errno == android.system.OsConstants.EPERM) ||
                it.message?.contains("EPERM") == true
        }

        const val DEFAULT_CAMERA_ADDRESS = "192.168.122.1"
    }
}

package io.github.kylian1999.shutterbridge.camera

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.MacAddress
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiInfo
import android.net.wifi.WifiNetworkSpecifier
import android.os.Build
import android.system.ErrnoException
import android.system.OsConstants
import android.util.Log
import androidx.annotation.RequiresApi
import io.github.kylian1999.shutterbridge.R
import io.github.kylian1999.shutterbridge.tr
import java.io.Closeable
import java.io.IOException
import java.net.Inet4Address
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.SocketFactory

/**
 * Joins the camera's own Wi-Fi network for this app only. Android asks the user once to
 * allow it; the phone keeps using its normal network for everything else where it can.
 */
class AndroidWifi private constructor(context: Context) : WifiJoiner {
    private val connectivity = context.getSystemService(ConnectivityManager::class.java)

    override fun join(ssid: String, password: String, bssid: String?, timeoutMs: Int, events: WifiJoiner.Events): Closeable {
        val specifier = WifiNetworkSpecifier.Builder()
            .setSsid(ssid)
            .setWpa2Passphrase(password)
            .apply { bssid?.let { address -> runCatching { setBssid(MacAddress.fromString(address)) } } }
            .build()
        Log.i(TAG, "Joining camera Wi-Fi" + if (bssid != null) " (known access point)" else "")
        val request = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .setNetworkSpecifier(specifier)
            .build()
        val forward = Forward(events)
        // On Android 12+ ask for the access point's address too, so it can be pinned next time.
        val callback = if (Build.VERSION.SDK_INT >= 31) {
            LinkCallback(ConnectivityManager.NetworkCallback.FLAG_INCLUDE_LOCATION_INFO, forward)
        } else {
            LinkCallback(forward)
        }
        connectivity.requestNetwork(request, callback, timeoutMs)
        return Closeable { runCatching { connectivity.unregisterNetworkCallback(callback) } }
    }

    /** Turns Android's callbacks into [WifiJoiner.Events]. */
    private inner class Forward(private val events: WifiJoiner.Events) : LinkEvents {
        private val joined = AtomicBoolean(false)

        override fun capabilities(network: Network, caps: NetworkCapabilities) {
            (caps.transportInfo as? WifiInfo)?.bssid?.takeIf(::usableBssid)?.let { events.accessPoint(it.lowercase()) }
        }

        // Android tells the addresses only after onAvailable, so that is the moment to go on.
        override fun addresses(network: Network, properties: LinkProperties) {
            if (!joined.compareAndSet(false, true)) return
            val camera = AndroidNetwork(network, cameraAddress(properties))
            Log.i(TAG, "Camera Wi-Fi: ${camera.describe()}" +
                (if (camera.sharesRadio) "; phone also on another Wi-Fi network at the same time" else "") +
                (if (vpnActive()) "; a VPN is active" else ""))
            events.joined(camera)
        }

        override fun unavailable() = events.unavailable()
        override fun lost() = events.lost()
        override fun blocked(blocked: Boolean) {
            if (blocked) Log.w(TAG, "Android blocks the app on the camera's network")
        }
    }

    private inner class AndroidNetwork(private val network: Network, override val cameraAddress: String) : JoinedNetwork {
        override val sockets: SocketFactory get() = network.socketFactory

        @Suppress("DEPRECATION")
        override val sharesRadio: Boolean
            get() = runCatching {
                connectivity.allNetworks.filter { it != network }.mapNotNull { connectivity.getNetworkCapabilities(it) }
                    .any { it.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) }
            }.getOrDefault(false)

        override fun describe(): String = runCatching {
            val info = connectivity.getNetworkCapabilities(network)?.transportInfo as? WifiInfo ?: return "camera Wi-Fi gone"
            "${info.frequency} MHz, RSSI ${info.rssi} dBm, rx ${info.rxLinkSpeedMbps} / tx ${info.txLinkSpeedMbps} Mbps"
        }.getOrDefault("no details")
    }

    /** True while a VPN runs on the phone (for this app). */
    @Suppress("DEPRECATION")
    fun vpnActive(): Boolean = runCatching {
        (listOfNotNull(connectivity.activeNetwork) + connectivity.allNetworks).any {
            connectivity.getNetworkCapabilities(it)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true
        }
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

    private interface LinkEvents {
        fun capabilities(network: Network, caps: NetworkCapabilities)
        fun addresses(network: Network, properties: LinkProperties)
        fun unavailable()
        fun lost()
        fun blocked(blocked: Boolean)
    }

    private class LinkCallback : ConnectivityManager.NetworkCallback {
        private val events: LinkEvents

        constructor(events: LinkEvents) : super() { this.events = events }

        @RequiresApi(31)
        constructor(flags: Int, events: LinkEvents) : super(flags) { this.events = events }

        override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) = events.capabilities(network, caps)
        override fun onLinkPropertiesChanged(network: Network, properties: LinkProperties) = events.addresses(network, properties)
        override fun onUnavailable() = events.unavailable()
        override fun onLost(network: Network) = events.lost()
        override fun onBlockedStatusChanged(network: Network, blocked: Boolean) = events.blocked(blocked)
    }

    /** The remembered access points, by network name. */
    private class SavedAccessPoints(context: Context) : AccessPoints {
        private val prefs = context.getSharedPreferences("wifi_bssid", Context.MODE_PRIVATE)
        override fun get(ssid: String): String? = prefs.getString(ssid, null)?.takeIf(::usableBssid)
        override fun remember(ssid: String, bssid: String) {
            if (prefs.getString(ssid, null) != bssid) prefs.edit().putString(ssid, bssid).apply()
        }
        override fun forget(ssid: String) = prefs.edit().remove(ssid).apply()
    }

    companion object {
        private const val TAG = "ShutterBuddy"
        /** What Sony cameras use for themselves on their own network. */
        const val DEFAULT_CAMERA_ADDRESS = "192.168.122.1"
        private val BSSID = Regex("[0-9a-fA-F]{2}(:[0-9a-fA-F]{2}){5}")

        @Volatile private var wifi: AndroidWifi? = null
        @Volatile private var network: CameraNetwork? = null

        @Synchronized
        fun get(context: Context): AndroidWifi = wifi ?: AndroidWifi(context.applicationContext).also { wifi = it }

        /** The camera network, shared by importing and remote control. */
        @Synchronized
        fun network(context: Context): CameraNetwork = network
            ?: CameraNetwork(get(context), SavedAccessPoints(context.applicationContext)).also { network = it }

        /** A real access point address; Android hands out 02:00:00:00:00:00 when it hides it. */
        fun usableBssid(bssid: String): Boolean =
            BSSID.matches(bssid) && bssid.lowercase() !in setOf("02:00:00:00:00:00", "00:00:00:00:00:00", "ff:ff:ff:ff:ff:ff")

        /** EPERM anywhere in the chain, as Network.bindSocket throws when the app may not use the network. */
        fun isPermissionDenied(e: Throwable): Boolean = generateSequence(e) { it.cause }.take(8).any {
            (it is ErrnoException && it.errno == OsConstants.EPERM) || it.message?.contains("EPERM") == true
        }

        /** The camera is the network's DHCP server and gateway. */
        private fun cameraAddress(properties: LinkProperties): String {
            if (Build.VERSION.SDK_INT >= 30) properties.dhcpServerAddress?.hostAddress?.let { return it }
            return properties.routes.firstNotNullOfOrNull { route ->
                route.gateway?.takeIf { it is Inet4Address && !it.isAnyLocalAddress }?.hostAddress
            } ?: DEFAULT_CAMERA_ADDRESS
        }
    }
}

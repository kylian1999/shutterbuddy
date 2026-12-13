package io.github.kylian1999.shutterbridge.geo

import android.bluetooth.le.ScanFilter
import android.companion.AssociationInfo
import android.companion.AssociationRequest
import android.companion.BluetoothLeDeviceFilter
import android.companion.CompanionDeviceManager
import android.companion.CompanionDeviceService
import android.content.Context
import android.content.IntentSender
import android.os.Build
import android.util.Log
import androidx.annotation.RequiresApi
import io.github.kylian1999.shutterbridge.data.CameraStore
import io.github.kylian1999.shutterbridge.data.Settings

/**
 * "Camera on = app active": the paired camera becomes a companion device, and Android tells the
 * app when it turns on (comes in range) or off. The app then runs only while the camera is on,
 * instead of all the time. Needs Android 13.
 */
object CameraPresence {
    private const val TAG = "ShutterBuddyBle"

    val supported: Boolean get() = Build.VERSION.SDK_INT >= 33

    private fun manager(context: Context): CompanionDeviceManager? =
        context.getSystemService(CompanionDeviceManager::class.java)

    /**
     * The camera's Bluetooth address in an association. Newer Android versions can leave the
     * plain address empty and keep it only in the scan result the association was made from.
     */
    @RequiresApi(33)
    internal fun addressOf(info: AssociationInfo): String? =
        info.deviceMacAddress?.toString()
            ?: if (Build.VERSION.SDK_INT >= 34) runCatching { info.associatedDevice?.bleDevice?.device?.address }.getOrNull() else null

    @RequiresApi(33)
    private fun association(context: Context, address: String): AssociationInfo? {
        val all = manager(context)?.myAssociations ?: return null
        return all.firstOrNull { addressOf(it).equals(address, ignoreCase = true) }
            // Without any address: the camera's name is the best clue left.
            ?: all.firstOrNull { addressOf(it) == null && CameraStore.byAddress(context, address)?.bleName?.let { n -> n == it.displayName?.toString() } == true }
    }

    /** True when Android already watches this camera for the app. */
    fun isSetUp(context: Context, address: String): Boolean =
        supported && address.isNotBlank() && association(context, address) != null

    /**
     * Asks Android (with its own confirmation dialog) to treat the camera as this app's
     * companion device. The camera must be on. [launch] shows the dialog; [done] reports success.
     */
    fun setUp(context: Context, address: String, launch: (IntentSender) -> Unit, done: (Boolean) -> Unit) {
        if (!supported) { done(false); return }
        val existing = association(context, address)
        if (existing != null) { observe(context, address); done(true); return }
        val filter = BluetoothLeDeviceFilter.Builder()
            .setScanFilter(ScanFilter.Builder().setDeviceAddress(address.uppercase()).build())
            .build()
        val request = AssociationRequest.Builder().addDeviceFilter(filter).setSingleDevice(true).build()
        manager(context)?.associate(request, context.mainExecutor, object : CompanionDeviceManager.Callback() {
            override fun onAssociationPending(intentSender: IntentSender) = launch(intentSender)
            override fun onAssociationCreated(associationInfo: AssociationInfo) {
                Log.i(TAG, "Camera is now a companion device")
                observe(context, address)
                done(true)
            }
            override fun onFailure(error: CharSequence?) {
                Log.w(TAG, "Companion setup failed: $error")
                done(false)
            }
        }) ?: done(false)
    }

    /** Watches every saved camera that is set up, so any of them can start the app. */
    fun observeAll(context: Context) {
        if (supported) runCatching {
            val all = manager(context)?.myAssociations.orEmpty()
            val saved = CameraStore.current(context).cameras.map { it.bleAddress.takeLast(5) to it.bleName }
            Log.i(TAG, "Associations: " + all.joinToString { "#${it.id} ${it.displayName} address …${addressOf(it)?.takeLast(5)}" } + "; saved cameras: $saved")
        }
        CameraStore.current(context).cameras.map { it.bleAddress }.filter { it.isNotBlank() }.forEach { observe(context, it) }
    }

    /** Starts (or restarts, e.g. after an update) watching the camera. */
    fun observe(context: Context, address: String) {
        if (!supported || !isSetUp(context, address)) return
        runCatching {
            val m = manager(context) ?: return
            if (Build.VERSION.SDK_INT >= 36) {
                // By association, which works also when Android did not keep the address.
                val id = association(context, address)?.id ?: return
                m.startObservingDevicePresence(
                    android.companion.ObservingDevicePresenceRequest.Builder().setAssociationId(id).build())
            } else {
                @Suppress("DEPRECATION")
                m.startObservingDevicePresence(address.uppercase())
            }
        }.onFailure { Log.w(TAG, "Observe failed", it) }
    }

    /** Stops watching and forgets the companion device, e.g. when the camera is unpaired. */
    fun remove(context: Context, address: String) {
        if (!supported || address.isBlank()) return
        val info = association(context, address) ?: return
        runCatching {
            if (Build.VERSION.SDK_INT >= 36) {
                manager(context)?.stopObservingDevicePresence(
                    android.companion.ObservingDevicePresenceRequest.Builder().setAssociationId(info.id).build())
            } else {
                @Suppress("DEPRECATION")
                manager(context)?.stopObservingDevicePresence(address.uppercase())
            }
            manager(context)?.disassociate(info.id)
        }
    }

    private val main = android.os.Handler(android.os.Looper.getMainLooper())
    private var pendingOff: Runnable? = null

    /**
     * Called by [CameraPresenceService]; starts or stops the camera session. Android reports the
     * camera as gone now and then while it is connected (it stops advertising then), and often
     * twice: so "off" only counts once the Bluetooth link has really been down for a while.
     */
    internal fun onPresence(context: Context, address: String?, present: Boolean) {
        val app = context.applicationContext
        var s = Settings(app).state.value
        if (address != null && !address.equals(s.bleAddress, ignoreCase = true)) {
            // Another of your cameras: when it turns on, it becomes the active camera.
            val other = CameraStore.byAddress(app, address) ?: return
            if (!present) return
            // You are setting up a new camera: keep it, do not jump back to one you already have.
            if (s.bleAddress.isBlank()) {
                Log.i(TAG, "Presence: another saved camera turned on; staying on the camera being set up")
                return
            }
            Log.i(TAG, "Presence: another saved camera turned on, switching to it")
            CameraStore.activate(app, other.id)
            s = Settings(app).state.value
            pendingOff?.let { main.removeCallbacks(it) }
            pendingOff = null
            // Also when the session already runs for the previous camera: it reconnects to this one.
            if (s.autoStart) LocationService.cameraPresent(app, true)
            return
        }
        Log.i(TAG, "Presence: camera ${if (present) "seen" else "gone"}")
        if (present) {
            pendingOff?.let { main.removeCallbacks(it) }
            pendingOff = null
            if (s.autoStart && !LocationService.cameraOn) LocationService.cameraPresent(app, true)
            return
        }
        if (pendingOff != null) return
        val check = object : Runnable {
            override fun run() {
                if (CameraLink.state.value is LinkState.Connected) {
                    main.postDelayed(this, OFF_GRACE_MS) // still connected: the camera is on
                    return
                }
                pendingOff = null
                Log.i(TAG, "Camera turned off")
                LocationService.cameraPresent(app, false)
            }
        }
        pendingOff = check
        main.postDelayed(check, OFF_GRACE_MS)
    }

    private const val OFF_GRACE_MS = 45_000L
}

/** Android binds this while the paired camera is on (in range), and tells it when that changes. */
@RequiresApi(33)
class CameraPresenceService : CompanionDeviceService() {
    override fun onDeviceAppeared(associationInfo: AssociationInfo) =
        CameraPresence.onPresence(this, CameraPresence.addressOf(associationInfo), true)

    override fun onDeviceDisappeared(associationInfo: AssociationInfo) =
        CameraPresence.onPresence(this, CameraPresence.addressOf(associationInfo), false)
}

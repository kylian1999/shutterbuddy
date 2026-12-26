package io.github.kylian1999.shutterbridge.transfer

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import android.os.SystemClock
import io.github.kylian1999.shutterbridge.MainActivity
import io.github.kylian1999.shutterbridge.R
import io.github.kylian1999.shutterbridge.ui.CameraSession
import io.github.kylian1999.shutterbridge.ui.ImportState
import io.github.kylian1999.shutterbridge.ui.formatBytes
import io.github.kylian1999.shutterbridge.ui.formatDuration
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * Keeps the app alive while it imports, so you can leave the app meanwhile, and shows the
 * progress in a notification with a Stop button. Ends by itself when the import is done.
 */
class ImportService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var lastUpdate = 0L
    private var started = false
    private var wakeLock: android.os.PowerManager.WakeLock? = null
    private val wifiLocks = ArrayList<android.net.wifi.WifiManager.WifiLock>()

    /**
     * Keeps the phone and its Wi-Fi radio awake and out of power saving while importing:
     * with the screen off, power saving makes transfers from the camera much slower.
     */
    @Suppress("DEPRECATION")
    private fun holdLocks() {
        if (wakeLock != null) return
        wakeLock = getSystemService(android.os.PowerManager::class.java)
            .newWakeLock(android.os.PowerManager.PARTIAL_WAKE_LOCK, "ShutterBuddy:import").apply { acquire(4 * 60 * 60 * 1000L) }
        val wifi = applicationContext.getSystemService(android.net.wifi.WifiManager::class.java)
        listOf(android.net.wifi.WifiManager.WIFI_MODE_FULL_HIGH_PERF, android.net.wifi.WifiManager.WIFI_MODE_FULL_LOW_LATENCY).forEach { mode ->
            runCatching { wifi.createWifiLock(mode, "ShutterBuddy:import").apply { setReferenceCounted(false); acquire() } }.getOrNull()?.let { wifiLocks += it }
        }
    }

    private fun releaseLocks() {
        wakeLock?.let { if (it.isHeld) it.release() }
        wakeLock = null
        wifiLocks.forEach { runCatching { it.release() } }
        wifiLocks.clear()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            CameraSession.cancelImport()
            return START_NOT_STICKY
        }
        createChannels()
        // Android closes the app when this call does not come, so it goes first, also when the
        // import is over by now (a full phone is noticed before the first byte).
        val state = CameraSession.importState.value
        startForeground(NOTIFICATION_ID, progressNotification(state as? ImportState.Running ?: ImportState.Running(null, 0)),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
        when (state) {
            is ImportState.Running -> holdLocks()
            is ImportState.Done -> { finish(state); return START_NOT_STICKY }
            ImportState.Idle -> { stopForeground(STOP_FOREGROUND_REMOVE); stopSelf(); return START_NOT_STICKY }
        }
        if (!started) {
            started = true
            scope.launch {
                CameraSession.importState.collect { s ->
                    when (s) {
                        is ImportState.Running -> {
                            val now = SystemClock.elapsedRealtime()
                            if (now - lastUpdate >= 1000 || s.stopping || s.reconnecting) {
                                lastUpdate = now
                                manager().notify(NOTIFICATION_ID, progressNotification(s))
                            }
                        }
                        is ImportState.Done -> { finish(s); return@collect }
                        ImportState.Idle -> stopSelf()
                    }
                }
            }
        }
        return START_NOT_STICKY
    }

    private fun finish(done: ImportState.Done) {
        stopForeground(STOP_FOREGROUND_REMOVE)
        val r = done.result
        val title = getString(if (r.cancelled || r.stoppedBecause != null) R.string.import_stopped else R.string.import_done)
        val text = buildString {
            append(resources.getQuantityString(R.plurals.import_count, r.imported, r.imported))
            if (r.failed.isNotEmpty()) append(" · ").append(getString(R.string.import_failed_short, r.failed.size))
            if (r.notTried > 0) append(" · ").append(resources.getQuantityString(R.plurals.import_not_tried, r.notTried, r.notTried))
            r.stoppedBecause?.let { append("\n").append(it) }
        }
        manager().notify(DONE_ID, Notification.Builder(this, CHANNEL_DONE)
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(Notification.BigTextStyle().bigText(text))
            .setContentIntent(openApp())
            .setAutoCancel(true)
            .build())
        stopSelf()
    }

    private fun progressNotification(s: ImportState.Running): Notification {
        val p = s.progress
        val done = p?.index ?: 0
        val title = when {
            s.stopping -> getString(R.string.import_stopping, done, s.total)
            s.reconnecting -> getString(R.string.import_reconnecting, done, s.total)
            else -> getString(R.string.import_notif_title, done, s.total)
        }
        val text = if (p == null) getString(R.string.import_starting) else buildString {
            append(resources.getQuantityString(R.plurals.import_to_go, s.total - done, s.total - done))
            if (p.bytesPerSecond > 0) {
                append(" · ").append(formatBytes(p.bytesPerSecond.toLong())).append("/s")
                append(" · ").append(getString(R.string.import_left, formatDuration(((p.bytesTotal - p.bytesDone) / p.bytesPerSecond).toLong())).trim().removePrefix("·").trim())
            }
        }
        val permille = if (p == null || p.bytesTotal <= 0) 0 else (p.bytesDone * 1000 / p.bytesTotal).toInt().coerceIn(0, 1000)
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle(title)
            .setContentText(text)
            .setSubText(p?.fileName)
            .setProgress(1000, permille, p == null)
            .setContentIntent(openApp())
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .addAction(Notification.Action.Builder(null, getString(R.string.action_stop),
                PendingIntent.getService(this, 1, Intent(this, ImportService::class.java).setAction(ACTION_STOP),
                    PendingIntent.FLAG_IMMUTABLE)).build())
            .build()
    }

    private fun openApp() = PendingIntent.getActivity(
        this, 0, Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP), PendingIntent.FLAG_IMMUTABLE)

    private fun manager() = getSystemService(NotificationManager::class.java)

    private fun createChannels() {
        manager().createNotificationChannel(NotificationChannel(CHANNEL, getString(R.string.import_channel), NotificationManager.IMPORTANCE_LOW))
        manager().createNotificationChannel(NotificationChannel(CHANNEL_DONE, getString(R.string.import_done_channel), NotificationManager.IMPORTANCE_DEFAULT))
    }

    override fun onDestroy() {
        releaseLocks()
        scope.cancel()
        super.onDestroy()
    }

    companion object {
        private const val CHANNEL = "import"
        private const val CHANNEL_DONE = "import-done"
        private const val NOTIFICATION_ID = 2
        private const val DONE_ID = 3
        private const val ACTION_STOP = "stop"

        fun start(context: Context) {
            runCatching { context.startForegroundService(Intent(context, ImportService::class.java)) }
                .onFailure { android.util.Log.w("ShutterBuddy", "Import service not started: ${it.message}") }
        }
    }
}

package io.github.kylian1999.shutterbridge.geo

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.graphics.drawable.Icon
import io.github.kylian1999.shutterbridge.MainActivity
import io.github.kylian1999.shutterbridge.R
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import java.text.DateFormat
import java.util.Date

/**
 * A notification with Photo and Movie buttons while the camera is connected over Bluetooth.
 * Android passes notifications on to a paired watch (Wear OS, Galaxy Watch), so this puts a
 * shutter button on the wrist without a watch app. Not ongoing: watches skip ongoing ones.
 */
object RemoteNotification {
    private const val CHANNEL = "remote"
    /** 1 to 3 belong to the route and the import. */
    private const val ID = 4
    private const val ACTION_PHOTO = "io.github.kylian1999.shutterbridge.PHOTO"
    private const val ACTION_MOVIE = "io.github.kylian1999.shutterbridge.MOVIE"

    /** Follows the Bluetooth remote for as long as the app's process lives. */
    fun follow(context: Context) {
        val app = context.applicationContext
        CoroutineScope(SupervisorJob() + Dispatchers.Main).launch {
            CameraLink.remote.map { it.available to it.recording }.distinctUntilChanged().collect { (available, recording) ->
                if (available) show(app, recording, null) else hide(app)
            }
        }
    }

    private fun show(context: Context, recording: Boolean, note: String?) {
        val manager = context.getSystemService(NotificationManager::class.java)
        if (!manager.areNotificationsEnabled()) return
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL, context.getString(R.string.remote_notif_channel), NotificationManager.IMPORTANCE_DEFAULT).apply {
                description = context.getString(R.string.remote_notif_channel_sub)
                setSound(null, null)
                enableVibration(false)
                setShowBadge(false)
            }
        )
        val open = PendingIntent.getActivity(context, 0, Intent(context, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        fun action(title: Int, action: String, code: Int) = Notification.Action.Builder(
            Icon.createWithResource(context, R.drawable.ic_w_shutter), context.getString(title),
            PendingIntent.getBroadcast(context, code, Intent(context, Receiver::class.java).setAction(action), PendingIntent.FLAG_IMMUTABLE),
        ).build()
        val text = note ?: context.getString(if (recording) R.string.remote_notif_recording else R.string.remote_notif_ready)
        val notification = Notification.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_w_shutter)
            .setContentTitle(context.getString(R.string.remote_notif_title))
            .setContentText(text)
            .setContentIntent(open)
            .setOnlyAlertOnce(true)
            .setCategory(Notification.CATEGORY_STATUS)
            .addAction(action(R.string.remote_notif_photo, ACTION_PHOTO, 10))
            .addAction(action(if (recording) R.string.remote_notif_movie_stop else R.string.remote_notif_movie_start, ACTION_MOVIE, 11))
            .build()
        runCatching { manager.notify(ID, notification) }
    }

    private fun hide(context: Context) {
        context.getSystemService(NotificationManager::class.java).cancel(ID)
    }

    class Receiver : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val link = CameraLink.current
            val ok = when (intent.action) {
                ACTION_PHOTO -> link?.shutter() ?: false
                ACTION_MOVIE -> link?.record() ?: false
                else -> return
            }
            android.util.Log.i("ShutterBuddy", "Notification ${intent.action?.substringAfterLast('.')}: ${if (ok) "sent" else "camera not connected over Bluetooth"}")
            if (!ok) { hide(context); return }
            // Say on the watch that it worked; the camera's own status updates the movie button.
            val time = DateFormat.getTimeInstance(DateFormat.MEDIUM).format(Date())
            val note = context.getString(if (intent.action == ACTION_PHOTO) R.string.remote_notif_photo_sent else R.string.remote_notif_movie_sent, time)
            show(context, CameraLink.remote.value.recording, note)
        }
    }
}

package io.github.kylian1999.shutterbridge.widget

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.glance.ColorFilter
import androidx.glance.GlanceId
import androidx.glance.GlanceModifier
import androidx.glance.GlanceTheme
import androidx.glance.Image
import androidx.glance.ImageProvider
import androidx.glance.LocalSize
import androidx.glance.action.ActionParameters
import androidx.glance.action.actionStartActivity
import androidx.glance.action.clickable
import androidx.glance.appwidget.GlanceAppWidget
import androidx.glance.appwidget.GlanceAppWidgetReceiver
import androidx.glance.appwidget.SizeMode
import androidx.glance.appwidget.action.ActionCallback
import androidx.glance.appwidget.action.actionRunCallback
import androidx.glance.appwidget.cornerRadius
import androidx.glance.appwidget.provideContent
import androidx.glance.appwidget.updateAll
import androidx.glance.background
import androidx.glance.layout.Alignment
import androidx.glance.layout.Box
import androidx.glance.layout.Column
import androidx.glance.layout.Row
import androidx.glance.layout.Spacer
import androidx.glance.layout.fillMaxSize
import androidx.glance.layout.fillMaxWidth
import androidx.glance.layout.height
import androidx.glance.layout.padding
import androidx.glance.layout.size
import androidx.glance.layout.width
import androidx.glance.text.FontWeight
import androidx.glance.text.Text
import androidx.glance.text.TextStyle
import androidx.glance.unit.ColorProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import io.github.kylian1999.shutterbridge.MainActivity
import io.github.kylian1999.shutterbridge.R
import io.github.kylian1999.shutterbridge.data.LastStatus
import io.github.kylian1999.shutterbridge.data.Settings
import io.github.kylian1999.shutterbridge.data.CameraStore
import io.github.kylian1999.shutterbridge.geo.CameraLink
import io.github.kylian1999.shutterbridge.geo.LinkState
import io.github.kylian1999.shutterbridge.geo.LocationService
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private val Bg = ColorProvider(Color(0xFF16181D))
private val Tile = ColorProvider(Color(0xFF22252C))
private val TextMain = ColorProvider(Color(0xFFF2F3F5))
private val TextMuted = ColorProvider(Color(0xFF8C9099))
private val Orange = ColorProvider(Color(0xFFFF7A1A))
private val OrangeDim = ColorProvider(Color(0x33FF7A1A))
private val Green = ColorProvider(Color(0xFF3DDC84))

/** Home screen widget: the camera at a glance, and the route switch. */
class CameraWidget : GlanceAppWidget() {
    override val sizeMode = SizeMode.Responsive(setOf(SMALL, WIDE))

    override suspend fun provideGlance(context: Context, id: GlanceId) {
        val status = CameraStore.status.value
        val camera = CameraStore.active
        val tracking = Settings(context).state.value.tracking
        val link = CameraLink.state.value
        val linkText = when {
            camera?.paired != true -> context.getString(R.string.w_not_paired)
            !camera.locationToCamera -> context.getString(R.string.w_off)
            link is LinkState.Connected -> context.getString(R.string.w_connected)
            link is LinkState.Waiting -> context.getString(R.string.w_waiting)
            link is LinkState.Connecting -> context.getString(R.string.link_connecting)
            link is LinkState.Problem -> context.getString(R.string.w_problem)
            LocationService.running.value -> context.getString(R.string.w_starting)
            else -> context.getString(R.string.w_off)
        }
        val linked = link is LinkState.Connected
        val shutter = CameraLink.remote.value.available
        provideContent {
            GlanceTheme {
                if (LocalSize.current.width < 200.dp) Small(status, linked, shutter)
                else Wide(context, camera?.label, status, tracking, linkText, linked, shutter)
            }
        }
    }

    companion object {
        val SMALL = DpSize(110.dp, 50.dp)
        val WIDE = DpSize(250.dp, 110.dp)
    }
}

@Composable
private fun Small(status: LastStatus, linked: Boolean, shutter: Boolean) {
    Row(
        GlanceModifier.fillMaxSize().background(Bg).cornerRadius(20.dp).padding(12.dp)
            .clickable(actionStartActivity<MainActivity>()),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(R.drawable.ic_w_battery, Orange, 22)
        Spacer(GlanceModifier.width(6.dp))
        Text(status.battery?.let { "$it%" } ?: "--", style = TextStyle(color = TextMain, fontSize = 20.sp, fontWeight = FontWeight.Bold))
        Spacer(GlanceModifier.defaultWeight())
        if (shutter) ShutterButton(32) else Icon(R.drawable.ic_w_bluetooth, if (linked) Green else TextMuted, 20)
    }
}

@Composable
private fun Wide(context: Context, name: String?, status: LastStatus, tracking: Boolean, linkText: String, linked: Boolean, shutter: Boolean) {
    Column(GlanceModifier.fillMaxSize().background(Bg).cornerRadius(24.dp).padding(14.dp)) {
        Row(GlanceModifier.fillMaxWidth().clickable(actionStartActivity<MainActivity>()), verticalAlignment = Alignment.CenterVertically) {
            Box(GlanceModifier.size(32.dp).background(OrangeDim).cornerRadius(16.dp), contentAlignment = Alignment.Center) {
                Icon(R.drawable.ic_w_camera, Orange, 18)
            }
            Spacer(GlanceModifier.width(10.dp))
            Column(GlanceModifier.defaultWeight()) {
                Text(name ?: "ShutterBuddy", style = TextStyle(color = TextMain, fontSize = 15.sp, fontWeight = FontWeight.Bold))
                Text(seenText(context, status), style = TextStyle(color = TextMuted, fontSize = 11.sp), maxLines = 1)
            }
            if (shutter) ShutterButton(40)
        }
        Spacer(GlanceModifier.height(10.dp))
        Row(GlanceModifier.fillMaxWidth()) {
            Metric(R.drawable.ic_w_battery, status.battery?.let { "$it%" } ?: "--", context.getString(R.string.battery), GlanceModifier.defaultWeight())
            Spacer(GlanceModifier.width(8.dp))
            // Free space, and how many photos still fit when the camera said so (remote session).
            Metric(R.drawable.ic_w_card, status.freeBytes?.let { gb(it) } ?: status.shotsLeft?.toString() ?: "--",
                status.shotsLeft?.let { context.resources.getQuantityString(R.plurals.w_photos_left, it.coerceAtMost(9999).toInt(), it.toInt()) }
                    ?: context.getString(R.string.w_free),
                GlanceModifier.defaultWeight())
            Spacer(GlanceModifier.width(8.dp))
            Metric(R.drawable.ic_w_bluetooth, linkText, context.getString(R.string.tab_location), GlanceModifier.defaultWeight(), if (linked) Green else Orange)
        }
        Spacer(GlanceModifier.height(10.dp))
        Row(
            GlanceModifier.fillMaxWidth().background(if (tracking) OrangeDim else Tile).cornerRadius(14.dp)
                .padding(horizontal = 12.dp, vertical = 8.dp).clickable(actionRunCallback<ToggleRoute>()),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(R.drawable.ic_w_place, if (tracking) Orange else TextMuted, 18)
            Spacer(GlanceModifier.width(8.dp))
            Text(context.getString(if (tracking) R.string.w_route_on else R.string.w_route_off),
                style = TextStyle(color = TextMain, fontSize = 13.sp), modifier = GlanceModifier.defaultWeight())
            Text(context.getString(if (tracking) R.string.w_stop else R.string.w_start), style = TextStyle(color = Orange, fontSize = 13.sp, fontWeight = FontWeight.Bold))
        }
    }
}

/** Takes a photo over Bluetooth; shown while the camera's Bluetooth remote is connected. */
@Composable
private fun ShutterButton(size: Int) {
    Box(
        GlanceModifier.size(size.dp).background(Orange).cornerRadius((size / 2).dp).clickable(actionRunCallback<TakePhoto>()),
        contentAlignment = Alignment.Center,
    ) {
        Image(ImageProvider(R.drawable.ic_w_shutter), null, GlanceModifier.size((size * 0.65f).dp),
            colorFilter = ColorFilter.tint(ColorProvider(Color(0xFF1A0E05))))
    }
}

class TakePhoto : ActionCallback {
    override suspend fun onAction(context: Context, glanceId: GlanceId, parameters: ActionParameters) {
        val ok = CameraLink.current?.shutter() ?: false
        android.util.Log.i("ShutterBuddy", "Widget shutter: ${if (ok) "sent" else "camera not connected over Bluetooth"}")
        if (!ok) android.os.Handler(android.os.Looper.getMainLooper()).post {
            android.widget.Toast.makeText(context, context.getString(R.string.shutter_not_connected), android.widget.Toast.LENGTH_SHORT).show()
        }
    }
}

@Composable
private fun Metric(icon: Int, value: String, label: String, modifier: GlanceModifier, tint: ColorProvider = Orange) {
    Column(modifier.background(Tile).cornerRadius(14.dp).padding(horizontal = 10.dp, vertical = 8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(icon, tint, 14)
            Spacer(GlanceModifier.width(4.dp))
            Text(label, style = TextStyle(color = TextMuted, fontSize = 11.sp))
        }
        Text(value, style = TextStyle(color = TextMain, fontSize = 14.sp, fontWeight = FontWeight.Bold), maxLines = 1)
    }
}

@Composable
private fun Icon(res: Int, tint: ColorProvider, size: Int) {
    Image(ImageProvider(res), null, GlanceModifier.size(size.dp), colorFilter = ColorFilter.tint(tint))
}

private fun gb(bytes: Long) = String.format(Locale.getDefault(), "%.0f GB", bytes / (1L shl 30).toDouble())

private fun seenText(context: Context, s: LastStatus): String {
    if (s.time == 0L) return context.getString(R.string.w_not_connected)
    return io.github.kylian1999.shutterbridge.ui.seenText(s.time) + if (s.via.isNotBlank()) context.getString(R.string.seen_via, io.github.kylian1999.shutterbridge.ui.viaLabel(s.via)) else ""
}

/** Turns the route (and with it the camera location link) on or off. */
class ToggleRoute : ActionCallback {
    override suspend fun onAction(context: Context, glanceId: GlanceId, parameters: ActionParameters) {
        val settings = Settings(context)
        val on = !settings.state.value.tracking
        settings.update { it.copy(tracking = on) }
        LocationService.refresh(context)
        CameraWidget().updateAll(context)
    }
}

class CameraWidgetReceiver : GlanceAppWidgetReceiver() {
    override val glanceAppWidget: GlanceAppWidget = CameraWidget()
}

/** Asks the widgets to redraw; cheap to call often. */
object Widgets {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var pending: kotlinx.coroutines.Job? = null

    /** Redraws shortly after the last request, so a burst of changes costs one update. */
    @Synchronized
    fun update(context: Context) {
        val app = context.applicationContext
        pending?.cancel()
        pending = scope.launch {
            kotlinx.coroutines.delay(400)
            runCatching { CameraWidget().updateAll(app) }
        }
    }
}

package io.github.kylian1999.shutterbridge.ui

import io.github.kylian1999.shutterbridge.trp
import io.github.kylian1999.shutterbridge.tr
import io.github.kylian1999.shutterbridge.R
import android.content.Intent
import android.net.Uri
import android.util.Size
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ArrowDropDown
import androidx.compose.material.icons.outlined.Bluetooth
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.BluetoothConnected
import androidx.compose.material.icons.outlined.Download
import androidx.compose.material.icons.outlined.Map
import androidx.compose.material.icons.outlined.PhotoCamera
import androidx.compose.material.icons.outlined.PlayArrow
import androidx.compose.material.icons.outlined.Route
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.outlined.SettingsRemote
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import io.github.kylian1999.shutterbridge.data.CameraList
import io.github.kylian1999.shutterbridge.data.LastStatus
import io.github.kylian1999.shutterbridge.data.CameraProfile
import io.github.kylian1999.shutterbridge.data.CameraStore
import io.github.kylian1999.shutterbridge.geo.CameraLink
import io.github.kylian1999.shutterbridge.geo.CameraPresence
import io.github.kylian1999.shutterbridge.geo.LinkState
import io.github.kylian1999.shutterbridge.geo.LocationService
import java.util.Calendar

/** The overview: the camera, the location link, quick actions and the latest imports. */
@Composable
fun HomeScreen(vm: AppViewModel, onNavigate: (Int) -> Unit) {
    val status by CameraStore.status.collectAsStateWithLifecycle()
    val camera by vm.cameraState.collectAsStateWithLifecycle()
    val remote by vm.remote.state.collectAsStateWithLifecycle()
    val overview by vm.overview.collectAsStateWithLifecycle()
    LaunchedEffect(Unit) { vm.loadOverview() }
    val themeId = LocalSb.current.id
    if (themeId != ThemeId.ORIGINAL) return ThemedHome(vm, themeId, onNavigate)

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 20.dp, vertical = 16.dp),
        verticalArrangement = Arrangement.spacedBy(18.dp),
    ) {
        val link by CameraLink.state.collectAsStateWithLifecycle()
        val cameras by vm.cameras.collectAsStateWithLifecycle()
        Column {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("SHUTTERBUDDY", color = Accent, fontSize = 12.sp, fontWeight = FontWeight.Bold, letterSpacing = 2.sp,
                    modifier = Modifier.weight(1f))
                ConnectionLamp(connectionOf(camera, remote, link))
                IconButton(onClick = { onNavigate(TAB_SETTINGS) }) { Icon(Icons.Outlined.Settings, tr(R.string.settings_title)) }
            }
            Text(greeting(), style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.SemiBold)
        }

        val live = when {
            camera is CameraState.Ready -> tr(R.string.home_now_via, if ((camera as CameraState.Ready).viaWifi) tr(R.string.via_wifi) else "USB")
            remote is RemoteState.Live -> tr(R.string.home_now_live)
            else -> null
        }
        CameraHero(
            status, live, cameras,
            onSelect = vm::selectCamera, onManage = { onNavigate(TAB_SETTINGS) },
        ) { onNavigate(TAB_IMPORT) }

        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            val newCount = (camera as? CameraState.Ready)?.let { vm.newFiles().size }
            QuickAction(Icons.Outlined.Download, tr(R.string.tab_import), (newCount ?: status.newFiles?.takeIf { it > 0 })?.let { tr(R.string.home_new, it) } ?: tr(R.string.home_usb_or_wifi), Modifier.weight(1f)) { onNavigate(TAB_IMPORT) }
            // One tap, one photo: over Bluetooth, or through the live remote session when that runs.
            val bleRemote by CameraLink.remote.collectAsStateWithLifecycle()
            val context = LocalContext.current
            val canShoot = bleRemote.available || remote is RemoteState.Live
            QuickAction(Icons.Outlined.PhotoCamera, tr(R.string.home_take_photo),
                tr(if (canShoot) R.string.home_take_photo_ready else R.string.home_take_photo_off), Modifier.weight(1f)) {
                val sent = if (remote is RemoteState.Live) { vm.remote.takePhoto(); true }
                    else CameraLink.current?.shutter() == true
                if (!sent) android.widget.Toast.makeText(context, tr(R.string.shutter_not_connected), android.widget.Toast.LENGTH_SHORT).show()
            }
            QuickAction(Icons.Outlined.Map, tr(R.string.tab_map), tr(R.string.home_places, overview.placedCount), Modifier.weight(1f)) { onNavigate(TAB_MAP) }
        }

        LocationCard(vm, overview) { onNavigate(TAB_LOCATION) }

        if (overview.recent.isNotEmpty()) {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(verticalAlignment = Alignment.Bottom) {
                    Text(tr(R.string.home_recent), style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
                    Text(tr(R.string.home_total, overview.importedCount), color = Muted, fontSize = 13.sp)
                }
                LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    items(overview.recent, key = { it.uri }) { RecentTile(it) }
                }
            }
        }
    }
}

@Composable
private fun CameraHero(
    s: LastStatus, live: String?, cameras: CameraList,
    onSelect: (String) -> Unit, onManage: () -> Unit, onClick: () -> Unit,
) {
    var menu by remember { mutableStateOf(false) }
    Column(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(28.dp))
            .background(Brush.linearGradient(listOf(LocalSb.current.c.extra, Color(0xFF1B1C20), Color(0xFF16171A))))
            .clickable(onClick = onClick).padding(22.dp),
        verticalArrangement = Arrangement.spacedBy(18.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(52.dp).clip(CircleShape).background(Accent.copy(alpha = 0.18f)), contentAlignment = Alignment.Center) {
                Icon(Icons.Outlined.PhotoCamera, null, tint = Accent, modifier = Modifier.size(28.dp))
            }
            Spacer(Modifier.width(14.dp))
            Column(Modifier.weight(1f)) {
                val title = cameras.active?.label ?: s.model.ifBlank { tr(R.string.home_your_camera) }
                Box {
                    Row(
                        Modifier.clip(RoundedCornerShape(8.dp)).clickable(enabled = cameras.cameras.isNotEmpty()) { menu = true },
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(title, fontSize = 24.sp, fontWeight = FontWeight.Bold)
                        if (cameras.cameras.isNotEmpty()) Icon(Icons.Outlined.ArrowDropDown, tr(R.string.cameras_switch), tint = Muted)
                    }
                    DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                        cameras.cameras.forEach { cam ->
                            DropdownMenuItem(
                                text = { Text(cam.label, fontWeight = if (cam.id == cameras.activeId) FontWeight.Bold else FontWeight.Normal) },
                                leadingIcon = { if (cam.id == cameras.activeId) Icon(Icons.Outlined.Check, null, tint = Accent) },
                                onClick = { menu = false; onSelect(cam.id) },
                            )
                        }
                        HorizontalDivider()
                        DropdownMenuItem(text = { Text(tr(R.string.cameras_manage)) }, onClick = { menu = false; onManage() })
                    }
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (live != null) {
                        Box(Modifier.size(8.dp).clip(CircleShape).background(Ok))
                        Spacer(Modifier.width(6.dp))
                    }
                    Text(live ?: seen(s), color = if (live != null) Ok else Muted, fontSize = 13.sp)
                }
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(18.dp)) {
            Gauge(tr(R.string.battery), s.battery?.let { "$it%" } ?: "--", s.battery?.let { it / 100f },
                if ((s.battery ?: 100) <= 20) Color(0xFFFF5A4D) else Ok, Modifier.weight(1f),
                if (s.battery == null && s.model.isNotBlank()) tr(R.string.home_battery_hint) else null)
            val used = if (s.freeBytes != null && s.capacityBytes != null && s.capacityBytes > 0)
                1f - s.freeBytes.toFloat() / s.capacityBytes else null
            val knownCard = (s.capacityBytes ?: 0) > 0 // a ZV-E10 over Wi-Fi once reported 0 of 0
            Gauge(tr(R.string.card), s.freeBytes?.takeIf { knownCard }?.let { tr(R.string.free, formatBytes(it)) } ?: "--",
                used?.takeIf { knownCard }, Accent, Modifier.weight(1f),
                s.capacityBytes?.takeIf { knownCard }?.let { tr(R.string.of_capacity, formatBytes(it)) })
        }
        // More of what the camera told: what is on the card, room left, firmware.
        val facts = listOfNotNull(
            s.cardFiles?.let { tr(R.string.home_card_files, it) },
            s.newFiles?.takeIf { it > 0 }?.let { tr(R.string.home_new_files, it) },
            s.shotsLeft?.takeIf { it in 1..999_999 }?.let { tr(R.string.home_shots_left, it.toInt()) },
            s.firmware.takeIf { it.isNotBlank() }?.let { tr(R.string.home_firmware, it) },
        )
        if (facts.isNotEmpty()) FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            facts.forEach { f ->
                Text(f, fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.clip(RoundedCornerShape(50)).background(Color.White.copy(alpha = 0.06f)).padding(horizontal = 10.dp, vertical = 5.dp))
            }
        }
    }
}

@Composable
private fun Gauge(label: String, value: String, fraction: Float?, color: Color, modifier: Modifier, sub: String? = null) {
    Column(modifier, verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(label.uppercase(), color = Muted, fontSize = 11.sp, fontWeight = FontWeight.SemiBold, letterSpacing = 1.sp)
        Text(value, fontSize = 20.sp, fontWeight = FontWeight.SemiBold)
        LinearProgressIndicator(
            progress = { fraction ?: 0f },
            modifier = Modifier.fillMaxWidth().height(6.dp).clip(RoundedCornerShape(3.dp)),
            color = color, trackColor = Color.White.copy(alpha = 0.08f), strokeCap = StrokeCap.Round,
            drawStopIndicator = {},
        )
        if (sub != null) Text(sub, color = Muted, fontSize = 12.sp)
    }
}

@Composable
private fun QuickAction(icon: ImageVector, title: String, sub: String, modifier: Modifier, onClick: () -> Unit) {
    Column(
        modifier.clip(RoundedCornerShape(22.dp)).background(MaterialTheme.colorScheme.surfaceContainerHigh)
            .clickable(onClick = onClick).padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Box(Modifier.size(40.dp).clip(RoundedCornerShape(12.dp)).background(Accent.copy(alpha = 0.15f)), contentAlignment = Alignment.Center) {
            Icon(icon, null, tint = Accent)
        }
        Column {
            Text(title, fontWeight = FontWeight.SemiBold, fontSize = 15.sp)
            Text(sub, color = Muted, fontSize = 12.sp, maxLines = 1)
        }
    }
}

@Composable
private fun LocationCard(vm: AppViewModel, overview: Overview, onOpen: () -> Unit) {
    val s by vm.settings.state.collectAsStateWithLifecycle()
    val cameras by vm.cameras.collectAsStateWithLifecycle()
    val setRoute = rememberRouteSwitch(vm)
    val running by LocationService.running.collectAsStateWithLifecycle()
    val link by CameraLink.state.collectAsStateWithLifecycle()
    Column(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(24.dp)).background(MaterialTheme.colorScheme.surfaceContainerHigh)
            .clickable(onClick = onOpen).padding(18.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Outlined.Route, null, tint = if (running) Accent else Muted)
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(tr(if (running) R.string.route_on else R.string.route_off_short), fontWeight = FontWeight.SemiBold)
                Text(
                    if (overview.todayPoints > 0) tr(R.string.home_today_route, formatKm(overview.todayMeters), overview.todayPoints)
                    else tr(R.string.home_no_route_today), color = Muted, fontSize = 13.sp,
                )
            }
            Switch(checked = running, onCheckedChange = setRoute)
        }
        BluetoothRow(cameras.active, s.autoStart, link)
    }
}

/** What the Bluetooth link is doing, in plain words: connected or not, and what works now. */
@Composable
private fun BluetoothRow(camera: CameraProfile?, autoStart: Boolean, link: LinkState) {
    val (title, detail, connected) = bluetoothStatus(camera, autoStart, link)
    Row(verticalAlignment = Alignment.CenterVertically) {
        Icon(if (connected) Icons.Outlined.BluetoothConnected else Icons.Outlined.Bluetooth, null, tint = if (connected) Ok else Muted)
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(title, fontWeight = FontWeight.SemiBold, color = if (connected) Ok else MaterialTheme.colorScheme.onSurface)
            Text(detail, color = Muted, fontSize = 13.sp)
        }
    }
}

/** The Bluetooth link in words: a title, what works now, and whether it is connected. */
@Composable
internal fun bluetoothStatus(camera: CameraProfile?, startsWithCamera: Boolean, link: LinkState): Triple<String, String, Boolean> {
    val context = LocalContext.current
    val remote by CameraLink.remote.collectAsStateWithLifecycle()
    val connected = link is LinkState.Connected || link is LinkState.Connecting
    val address = camera?.bleAddress.orEmpty()
    val name = camera?.bleName?.ifBlank { null } ?: tr(R.string.camera_generic)
    val toCamera = camera?.locationToCamera == true
    val autoStart = startsWithCamera && remember(address, link) { CameraPresence.isSetUp(context, address) }
    val (title, detail) = when {
        address.isBlank() -> tr(R.string.bt_not_paired) to tr(R.string.bt_not_paired_sub)
        connected -> tr(R.string.bt_connected, name) to listOfNotNull(
            if (remote.available) tr(R.string.bt_shutter_ready) else null,
            when {
                !toCamera -> tr(R.string.bt_location_off)
                link is LinkState.Connected -> tr(R.string.bt_location_on)
                else -> tr(R.string.bt_location_starting)
            },
        ).joinToString(" · ")
        link is LinkState.Waiting -> tr(R.string.bt_waiting, name) to tr(R.string.bt_waiting_sub)
        link is LinkState.Problem -> tr(R.string.bt_problem) to link.message
        autoStart -> tr(R.string.bt_camera_off, name) to tr(R.string.bt_auto_sub)
        toCamera -> tr(R.string.bt_off) to tr(R.string.home_starts_with_route)
        else -> tr(R.string.bt_off) to tr(R.string.bt_off_sub)
    }
    return Triple(title, detail, connected)
}

@Composable
private fun RecentTile(item: RecentMedia) {
    RecentThumb(item, Modifier.size(96.dp).clip(RoundedCornerShape(16.dp)))
}

/** A recently imported photo or video, filling [modifier]; tap to open it. */
@Composable
internal fun RecentThumb(item: RecentMedia, modifier: Modifier) {
    val context = LocalContext.current
    val thumb by produceState<androidx.compose.ui.graphics.ImageBitmap?>(null, item.uri) {
        value = withContext(Dispatchers.IO) {
            runCatching { context.contentResolver.loadThumbnail(Uri.parse(item.uri), Size(320, 320), null).asImageBitmap() }.getOrNull()
        }
    }
    Box(
        modifier.background(MaterialTheme.colorScheme.surfaceContainer)
            .clickable {
                runCatching {
                    context.startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(Uri.parse(item.uri), item.mime)
                        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
                }
            },
    ) {
        thumb?.let { Image(it, item.name, Modifier.fillMaxSize(), contentScale = ContentScale.Crop) }
        if (item.mime.startsWith("video")) Icon(Icons.Outlined.PlayArrow, null, tint = Color.White,
            modifier = Modifier.align(Alignment.Center).size(30.dp).clip(CircleShape).background(Color.Black.copy(alpha = 0.4f)))
    }
}

private fun greeting(): String = when (Calendar.getInstance().get(Calendar.HOUR_OF_DAY)) {
    in 5..11 -> tr(R.string.greet_morning)
    in 12..17 -> tr(R.string.greet_afternoon)
    in 18..23 -> tr(R.string.greet_evening)
    else -> tr(R.string.greet_night)
}

internal fun seen(s: LastStatus): String =
    if (s.time == 0L) tr(R.string.home_connect_to_start)
    else seenText(s.time) + if (s.via.isNotBlank()) tr(R.string.seen_via, viaLabel(s.via)) else ""

/** How the camera was connected, as stored ("wifi" or "USB"), in the app's language. */
fun viaLabel(via: String): String = if (via == "wifi") tr(R.string.via_wifi) else via

/** "Last seen today at 20:50", "… yesterday …" or "… 3 Dec at …". */
fun seenText(time: Long): String {
    val day = dayKey(time)
    return when (day) {
        dayKey(System.currentTimeMillis()) -> tr(R.string.seen_today, formatTime(time))
        dayKey(System.currentTimeMillis() - 24 * 3600 * 1000) -> tr(R.string.seen_yesterday, formatTime(time))
        else -> tr(R.string.seen_date, java.text.SimpleDateFormat(
            android.text.format.DateFormat.getBestDateTimePattern(java.util.Locale.getDefault(), "dMMM"),
            java.util.Locale.getDefault()).format(java.util.Date(time)), formatTime(time))
    }
}

internal fun formatKm(m: Double): String =
    if (m < 1000) "${m.toInt()} m" else String.format(java.util.Locale.getDefault(), "%.1f km", m / 1000)

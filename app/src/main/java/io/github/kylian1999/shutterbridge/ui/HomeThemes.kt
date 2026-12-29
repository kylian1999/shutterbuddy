package io.github.kylian1999.shutterbridge.ui

import io.github.kylian1999.shutterbridge.R
import io.github.kylian1999.shutterbridge.tr
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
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
import androidx.compose.material.icons.outlined.BluetoothConnected
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.Download
import androidx.compose.material.icons.outlined.Map
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.kylian1999.shutterbridge.data.CameraList
import io.github.kylian1999.shutterbridge.data.CameraStore
import io.github.kylian1999.shutterbridge.geo.CameraLink
import io.github.kylian1999.shutterbridge.geo.LocationService
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/** Everything a home screen shows, gathered once for every theme. */
internal class HomeInfo(
    val title: String,
    val seen: String,
    val live: String?,
    val newCount: Int?,
    val cardFiles: Int?,
    val battery: Int?,
    val free: Long?,
    val capacity: Long?,
    val shotsLeft: Long?,
    val firmware: String,
    val canShoot: Boolean,
    val overview: Overview,
    val routeOn: Boolean,
    val btTitle: String,
    val btDetail: String,
    val btConnected: Boolean,
    val cameras: CameraList,
    val connection: Connection,
) {
    val status: String get() = live ?: seen
    val freeText: String? get() = free?.let { formatBytes(it) }
    val freeFraction: Float? get() = if (free != null && capacity != null && capacity > 0) free.toFloat() / capacity else null
}

internal class HomeActions(
    val import: () -> Unit,
    val shoot: () -> Unit,
    val map: () -> Unit,
    val settings: () -> Unit,
    val route: (Boolean) -> Unit,
    val selectCamera: (String) -> Unit,
)

/** The home screen of every theme but the original one. */
@Composable
internal fun ThemedHome(vm: AppViewModel, id: ThemeId, onNavigate: (Int) -> Unit) {
    val context = LocalContext.current
    val s by CameraStore.status.collectAsStateWithLifecycle()
    val camera by vm.cameraState.collectAsStateWithLifecycle()
    val remote by vm.remote.state.collectAsStateWithLifecycle()
    val overview by vm.overview.collectAsStateWithLifecycle()
    val link by CameraLink.state.collectAsStateWithLifecycle()
    val cameras by vm.cameras.collectAsStateWithLifecycle()
    val bleRemote by CameraLink.remote.collectAsStateWithLifecycle()
    val running by LocationService.running.collectAsStateWithLifecycle()
    val settings by vm.settings.state.collectAsStateWithLifecycle()
    val (btTitle, btDetail, btConnected) = bluetoothStatus(cameras.active, settings.autoStart, link)
    val setRoute = rememberRouteSwitch(vm)
    val ready = camera as? CameraState.Ready
    val knownCard = (s.capacityBytes ?: 0) > 0
    val info = HomeInfo(
        title = cameras.active?.label ?: s.model.ifBlank { tr(R.string.home_your_camera) },
        seen = seen(s),
        live = when {
            ready != null -> tr(R.string.home_now_via, if (ready.viaWifi) tr(R.string.via_wifi) else "USB")
            remote is RemoteState.Live -> tr(R.string.home_now_live)
            else -> null
        },
        newCount = ready?.let { vm.newFiles().size } ?: s.newFiles,
        cardFiles = ready?.files?.size ?: s.cardFiles,
        battery = s.battery,
        free = s.freeBytes?.takeIf { knownCard },
        capacity = s.capacityBytes?.takeIf { knownCard },
        shotsLeft = s.shotsLeft?.takeIf { it in 1..999_999 },
        firmware = s.firmware,
        canShoot = bleRemote.available || remote is RemoteState.Live,
        overview = overview,
        routeOn = running,
        btTitle = btTitle, btDetail = btDetail, btConnected = btConnected,
        cameras = cameras,
        connection = connectionOf(camera, remote, link),
    )
    val actions = HomeActions(
        import = { onNavigate(TAB_IMPORT) },
        shoot = {
            val sent = if (remote is RemoteState.Live) { vm.remote.takePhoto(); true } else CameraLink.current?.shutter() == true
            if (!sent) android.widget.Toast.makeText(context, tr(R.string.shutter_not_connected), android.widget.Toast.LENGTH_SHORT).show()
        },
        map = { onNavigate(TAB_MAP) },
        settings = { onNavigate(TAB_SETTINGS) },
        route = setRoute,
        selectCamera = vm::selectCamera,
    )
    when (id) {
        ThemeId.VIEWFINDER -> ViewfinderHome(info, actions)
        ThemeId.CONTACT -> ContactHome(info, actions)
        ThemeId.FIELDMAP -> FieldMapHome(info, actions)
        ThemeId.METER -> MeterHome(info, actions)
        ThemeId.VLOG -> VlogHome(info, actions)
        else -> NightHome(info, actions)
    }
}

// ---- Shared pieces ----

private val sb @Composable get() = LocalSb.current.c
private val display @Composable get() = LocalSb.current.display

/** The camera's name; with several cameras saved, a tap switches between them. */
@Composable
private fun CameraName(i: HomeInfo, a: HomeActions, style: TextStyle, color: Color = sb.text) {
    var menu by remember { mutableStateOf(false) }
    Box {
        Row(
            Modifier.clip(RoundedCornerShape(8.dp)).clickable(enabled = i.cameras.cameras.size > 1) { menu = true },
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(i.title, style = style, color = color, maxLines = 1)
            if (i.cameras.cameras.size > 1) Icon(Icons.Outlined.ArrowDropDown, tr(R.string.cameras_switch), tint = color)
        }
        DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
            i.cameras.cameras.forEach { cam ->
                DropdownMenuItem(
                    text = { Text(cam.label, fontWeight = if (cam.id == i.cameras.activeId) FontWeight.Bold else FontWeight.Normal) },
                    leadingIcon = { if (cam.id == i.cameras.activeId) Icon(Icons.Outlined.Check, null, tint = Accent) },
                    onClick = { menu = false; a.selectCamera(cam.id) },
                )
            }
            HorizontalDivider()
            DropdownMenuItem(text = { Text(tr(R.string.cameras_manage)) }, onClick = { menu = false; a.settings() })
        }
    }
}

@Composable
private fun TopLine(i: HomeInfo, a: HomeActions, brandSize: Int = 17) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text("ShutterBuddy", fontSize = brandSize.sp, fontWeight = FontWeight.Bold, color = sb.text, modifier = Modifier.weight(1f))
        ConnectionLamp(i.connection)
        IconButton(onClick = a.settings) { Icon(Icons.Outlined.Settings, tr(R.string.settings_title), tint = sb.text) }
    }
}

@Composable
private fun RouteRow(i: HomeInfo, a: HomeActions) {
    Row(Modifier.fillMaxWidth().padding(vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(tr(if (i.routeOn) R.string.route_on else R.string.route_off_short), fontWeight = FontWeight.SemiBold, fontSize = 16.sp)
            Text(routeLine(i.overview), color = sb.muted, fontSize = 13.sp)
        }
        Switch(checked = i.routeOn, onCheckedChange = a.route)
    }
}

@Composable
private fun BluetoothLine(i: HomeInfo, icon: Boolean = false, tint: Color = sb.muted) {
    Row(Modifier.fillMaxWidth().padding(vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
        if (icon) {
            Icon(if (i.btConnected) Icons.Outlined.BluetoothConnected else Icons.Outlined.Bluetooth, null,
                tint = if (i.btConnected) sb.ok else tint, modifier = Modifier.size(20.dp))
            Spacer(Modifier.width(12.dp))
        }
        Column(Modifier.weight(1f)) {
            Text(i.btTitle, fontWeight = FontWeight.SemiBold, fontSize = 16.sp, color = if (i.btConnected) sb.ok else sb.text)
            Text(i.btDetail, color = sb.muted, fontSize = 13.sp)
        }
    }
}

@Composable
private fun routeLine(o: Overview): String =
    if (o.todayPoints > 0) tr(R.string.home_today_route, formatKm(o.todayMeters), o.todayPoints) else tr(R.string.home_no_route_today)

@Composable
private fun shootHint(i: HomeInfo): String = tr(if (i.canShoot) R.string.home_take_photo_ready else R.string.home_take_photo_off)

@Composable
private fun newLabel(i: HomeInfo): String = i.newCount?.let { tr(R.string.home_new, it) } ?: tr(R.string.home_usb_or_wifi)

/** Corner brackets around a box, like the frame in a viewfinder. */
private fun Modifier.corners(color: Color, len: Dp, stroke: Dp) = drawBehind {
    val l = len.toPx(); val s = stroke.toPx(); val w = size.width; val h = size.height; val o = s / 2
    fun line(x1: Float, y1: Float, x2: Float, y2: Float) = drawLine(color, Offset(x1, y1), Offset(x2, y2), s)
    line(0f, o, l, o); line(o, 0f, o, l)
    line(w - l, o, w, o); line(w - o, 0f, w - o, l)
    line(0f, h - o, l, h - o); line(o, h - l, o, h)
    line(w - l, h - o, w, h - o); line(w - o, h - l, w - o, h)
}

// ---- A. Viewfinder ----

@Composable
private fun ViewfinderHome(i: HomeInfo, a: HomeActions) {
    val c = sb
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 20.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        TopLine(i, a, 20)
        Box(Modifier.fillMaxWidth().corners(c.text, 22.dp, 2.dp).padding(22.dp)) {
            Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
                Row(verticalAlignment = Alignment.Top) {
                    Column(Modifier.weight(1f)) {
                        CameraName(i, a, TextStyle(fontFamily = display, fontSize = 34.sp, fontWeight = FontWeight.SemiBold))
                        Text(i.status, color = if (i.live != null) c.ok else c.muted, fontSize = 15.sp)
                    }
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        BatteryIcon(i.battery, c.text)
                        Text(i.battery?.let { "$it%" } ?: "--", fontSize = 17.sp, fontWeight = FontWeight.Medium)
                    }
                }
                Box(Modifier.align(Alignment.CenterHorizontally).size(64.dp, 40.dp).corners(c.ok, 10.dp, 1.5.dp))
                Row(verticalAlignment = Alignment.Bottom) {
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                        if (i.newCount != null && i.cardFiles != null) Text(tr(R.string.hv_new_of, i.newCount, i.cardFiles), fontSize = 16.sp)
                        Text(i.freeText?.let { tr(R.string.free, it) } ?: tr(R.string.hv_card_unknown), color = c.muted, fontSize = 15.sp)
                        if (i.firmware.isNotBlank()) Text(tr(R.string.home_firmware, i.firmware), color = c.muted, fontSize = 15.sp)
                    }
                    Column(horizontalAlignment = Alignment.End) {
                        Text(i.shotsLeft?.toString() ?: "--", fontSize = 56.sp, fontWeight = FontWeight.SemiBold, lineHeight = 52.sp)
                        Text(tr(R.string.hv_photos_fit), color = c.muted, fontSize = 14.sp)
                    }
                }
            }
        }
        Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.Top) {
            RingAction(Icons.Outlined.Download, tr(R.string.tab_import), a.import)
            Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Box(
                    Modifier.size(84.dp).clip(CircleShape).border(3.dp, c.text, CircleShape).clickable(onClick = a.shoot).padding(9.dp)
                        .clip(CircleShape).background(if (i.canShoot) c.text else c.text.copy(alpha = 0.55f)),
                )
                Text(shootHint(i), color = c.muted, fontSize = 14.sp)
            }
            RingAction(Icons.Outlined.Map, tr(R.string.tab_map), a.map)
        }
        Column {
            HorizontalDivider(color = c.outline)
            RouteRow(i, a)
            HorizontalDivider(color = c.outline)
            BluetoothLine(i, icon = true)
            HorizontalDivider(color = c.outline)
        }
        RecentStrip(i, square = 80.dp, radius = 0.dp)
    }
}

@Composable
private fun RingAction(icon: androidx.compose.ui.graphics.vector.ImageVector, label: String, onClick: () -> Unit) {
    Column(Modifier.width(76.dp).clip(RoundedCornerShape(12.dp)).clickable(onClick = onClick), horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Box(Modifier.size(52.dp).border(1.5.dp, sb.outline, CircleShape), contentAlignment = Alignment.Center) {
            Icon(icon, null, tint = sb.text, modifier = Modifier.size(22.dp))
        }
        Text(label, fontSize = 15.sp)
    }
}

@Composable
private fun BatteryIcon(level: Int?, color: Color) {
    Canvas(Modifier.size(30.dp, 16.dp)) {
        val s = 1.6.dp.toPx()
        drawRoundRect(color, Offset(s / 2, s / 2), Size(size.width - 4.dp.toPx() - s, size.height - s), CornerRadius(2.dp.toPx()), style = Stroke(s))
        drawRect(color, Offset(size.width - 3.dp.toPx(), size.height * 0.32f), Size(2.dp.toPx(), size.height * 0.36f))
        val bars = ((level ?: 0) + 24) / 25
        val inner = size.width - 4.dp.toPx() - 5.dp.toPx()
        val w = (inner - 3 * 1.2.dp.toPx()) / 4
        for (b in 0 until bars.coerceIn(0, 4)) {
            drawRect(color, Offset(3.5.dp.toPx() + b * (w + 1.2.dp.toPx()), 3.5.dp.toPx()), Size(w, size.height - 7.dp.toPx()))
        }
    }
}

@Composable
private fun RecentStrip(i: HomeInfo, square: Dp, radius: Dp) {
    if (i.overview.recent.isEmpty()) return
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Row {
            Text(tr(R.string.home_recent), fontWeight = FontWeight.Medium, fontSize = 15.sp, modifier = Modifier.weight(1f))
            Text(tr(R.string.home_total, i.overview.importedCount), color = sb.muted, fontSize = 13.sp)
        }
        LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            items(i.overview.recent, key = { it.uri }) { RecentThumb(it, Modifier.size(square).clip(RoundedCornerShape(radius))) }
        }
    }
}

// ---- B. Contact sheet ----

@Composable
private fun ContactHome(i: HomeInfo, a: HomeActions) {
    val c = sb
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(18.dp),
    ) {
        Box(Modifier.padding(horizontal = 20.dp)) { TopLine(i, a) }
        Column(Modifier.padding(horizontal = 20.dp)) {
            CameraName(i, a, TextStyle(fontFamily = display, fontSize = 52.sp, fontWeight = FontWeight.ExtraBold, lineHeight = 52.sp))
            Text(i.status, color = if (i.live != null) c.ok else c.muted, fontSize = 14.sp)
        }
        FilmStrip(i)
        Row(Modifier.padding(horizontal = 20.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Stat(tr(R.string.battery), i.battery?.let { "$it%" } ?: "--", Modifier.weight(1f))
            Stat(tr(R.string.card), i.freeText ?: tr(R.string.hv_unknown), Modifier.weight(1f), dim = i.freeText == null)
            Stat(tr(R.string.hv_photos_that_fit), i.shotsLeft?.toString() ?: "--", Modifier.weight(1f))
        }
        Row(Modifier.padding(horizontal = 20.dp).height(IntrinsicSize.Min).border(1.dp, c.outline)) {
            SheetCell(Icons.Outlined.Download, tr(R.string.tab_import), Modifier.weight(1f), a.import) {
                val n = i.newCount
                if (n != null && n > 0) Text(tr(R.string.home_new, n), color = c.accent, fontWeight = FontWeight.SemiBold, fontSize = 14.sp,
                    modifier = Modifier.padding(horizontal = 4.dp).drawBehind {
                        rotate(-4f) {
                            drawOval(c.accent, Offset(-7.dp.toPx(), -4.dp.toPx()), Size(size.width + 14.dp.toPx(), size.height + 8.dp.toPx()),
                                style = Stroke(1.8.dp.toPx()))
                        }
                    })
                else Text(newLabel(i), color = c.muted, fontSize = 14.sp)
            }
            Box(Modifier.width(1.dp).fillMaxHeight().background(c.outline))
            SheetCell(null, tr(R.string.home_take_photo), Modifier.weight(1f), a.shoot) { Text(shootHint(i), color = c.muted, fontSize = 14.sp) }
            Box(Modifier.width(1.dp).fillMaxHeight().background(c.outline))
            SheetCell(Icons.Outlined.Map, tr(R.string.tab_map), Modifier.weight(1f), a.map) {
                Text(tr(R.string.home_places, i.overview.placedCount), color = c.muted, fontSize = 14.sp)
            }
        }
        Column(Modifier.padding(horizontal = 20.dp)) {
            RouteRow(i, a)
            HorizontalDivider(color = c.outline)
            BluetoothLine(i)
        }
    }
}

@Composable
private fun Stat(label: String, value: String, modifier: Modifier, dim: Boolean = false) {
    Column(modifier) {
        Text(label, color = sb.muted, fontSize = 13.sp, maxLines = 1)
        Text(value, fontFamily = display, fontSize = 26.sp, fontWeight = FontWeight.Bold, color = if (dim) sb.muted else sb.text, maxLines = 1)
    }
}

@Composable
private fun SheetCell(icon: androidx.compose.ui.graphics.vector.ImageVector?, title: String, modifier: Modifier, onClick: () -> Unit, sub: @Composable () -> Unit) {
    Column(
        modifier.background(sb.containerHigh).clickable(onClick = onClick).padding(horizontal = 12.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(20.dp),
    ) {
        val ink = sb.text
        if (icon != null) Icon(icon, null, tint = ink, modifier = Modifier.size(22.dp))
        else Canvas(Modifier.size(22.dp)) {
            drawCircle(ink, radius = size.minDimension / 2 - 1.dp.toPx(), style = Stroke(1.8.dp.toPx()))
            drawCircle(ink, radius = size.minDimension / 4, style = Stroke(1.8.dp.toPx()))
        }
        Column {
            Text(title, fontWeight = FontWeight.Bold, fontSize = 16.sp, maxLines = 1)
            sub()
        }
    }
}

@Composable
private fun FilmStrip(i: HomeInfo) {
    val film = Color(0xFF24262A)
    val edge = sb.extra
    Column(Modifier.fillMaxWidth().background(film).padding(vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Sprockets()
        if (i.overview.recent.isEmpty()) {
            Box(Modifier.fillMaxWidth().height(84.dp), contentAlignment = Alignment.Center) {
                Text(tr(R.string.hv_film_empty), color = edge, fontSize = 13.sp)
            }
        } else {
            LazyRow(contentPadding = PaddingValues(horizontal = 6.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                items(i.overview.recent, key = { it.uri }) { RecentThumb(it, Modifier.size(118.dp, 84.dp)) }
            }
        }
        Sprockets()
        Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp)) {
            Text(i.overview.recent.take(3).joinToString("   ") { it.name.substringBeforeLast('.') }, color = edge, fontSize = 11.sp,
                fontFamily = display, maxLines = 1, modifier = Modifier.weight(1f))
            Text(tr(R.string.hv_imported_n, i.overview.importedCount), color = edge, fontSize = 11.sp, fontFamily = display)
        }
    }
}

@Composable
private fun Sprockets() {
    Canvas(Modifier.fillMaxWidth().height(6.dp)) {
        var x = 6.dp.toPx()
        while (x < size.width) {
            drawRoundRect(Color(0xFFEEF1F2), Offset(x, 0f), Size(9.dp.toPx(), size.height), CornerRadius(1.5.dp.toPx()))
            x += 18.dp.toPx()
        }
    }
}

// ---- C. Field map ----

@Composable
private fun FieldMapHome(i: HomeInfo, a: HomeActions) {
    val c = sb
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 20.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("ShutterBuddy", color = c.muted, fontSize = 15.sp)
                CameraName(i, a, TextStyle(fontFamily = display, fontSize = 32.sp, fontWeight = FontWeight.Bold))
            }
            ConnectionLamp(i.connection)
            IconButton(onClick = a.settings) { Icon(Icons.Outlined.Settings, tr(R.string.settings_title), tint = c.text) }
        }
        Text(i.status, color = if (i.live != null) c.ok else c.muted, fontSize = 14.sp, modifier = Modifier.padding(top = 0.dp))
        Box(Modifier.fillMaxWidth().height(286.dp).clip(RoundedCornerShape(20.dp)).background(c.containerHigh).clickable(onClick = a.map)) {
            RouteMap(i.overview, Modifier.fillMaxSize())
            Column(Modifier.align(Alignment.TopStart).padding(16.dp)) {
                Text(tr(R.string.hv_today), fontSize = 22.sp, fontWeight = FontWeight.Bold)
                Text(
                    if (i.overview.todayPoints > 0) tr(R.string.hv_today_sub, formatKm(i.overview.todayMeters), i.overview.todayShots.size)
                    else tr(R.string.home_no_route_today), color = c.muted, fontSize = 14.sp,
                )
            }
            Row(
                Modifier.align(Alignment.BottomEnd).padding(12.dp).height(44.dp).clip(RoundedCornerShape(22.dp)).background(c.primary)
                    .clickable { a.route(!i.routeOn) }.padding(horizontal = 18.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Box(Modifier.size(9.dp).clip(CircleShape).background(if (i.routeOn) Color(0xFF7BC47F) else Color(0xFFD9581A)))
                Text(tr(if (i.routeOn) R.string.hv_stop_route else R.string.hv_start_route), color = c.onPrimary, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(20.dp)) {
            LedgerBar(tr(R.string.battery), i.battery?.let { "$it%" } ?: "--", i.battery?.let { it / 100f }, Modifier.weight(1f))
            LedgerBar(tr(R.string.card), i.freeText ?: tr(R.string.hv_unknown), i.freeFraction, Modifier.weight(1f))
        }
        Row(horizontalArrangement = Arrangement.spacedBy(20.dp)) {
            Ledger(tr(R.string.hv_still_fits), i.shotsLeft?.let { "$it ${tr(R.string.hv_photos)}" } ?: "--", Modifier.weight(1f))
            Ledger(tr(R.string.hv_firmware), i.firmware.ifBlank { "--" }, Modifier.weight(1f))
        }
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Column(
                Modifier.weight(1f).height(88.dp).clip(RoundedCornerShape(16.dp)).background(c.primary).clickable(onClick = a.import).padding(14.dp),
                verticalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(i.newCount?.takeIf { it > 0 }?.let { tr(R.string.hv_import_n, it) } ?: tr(R.string.tab_import),
                    color = c.onPrimary, fontSize = 17.sp, fontWeight = FontWeight.Bold, maxLines = 1)
                Text(i.cardFiles?.let { tr(R.string.home_card_files, it) } ?: tr(R.string.home_usb_or_wifi), color = c.onPrimary.copy(alpha = 0.75f), fontSize = 14.sp)
            }
            Column(
                Modifier.weight(1f).height(88.dp).clip(RoundedCornerShape(16.dp)).border(1.5.dp, c.text, RoundedCornerShape(16.dp))
                    .clickable(onClick = a.shoot).padding(14.dp),
                verticalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(tr(R.string.home_take_photo), fontSize = 17.sp, fontWeight = FontWeight.Bold)
                Text(shootHint(i), color = c.muted, fontSize = 14.sp)
            }
        }
        BluetoothLine(i, icon = true, tint = c.extra)
    }
}

@Composable
private fun LedgerBar(label: String, value: String, fraction: Float?, modifier: Modifier) {
    Column(modifier, verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Ledger(label, value, Modifier.fillMaxWidth())
        Box(Modifier.fillMaxWidth().height(4.dp).clip(RoundedCornerShape(2.dp)).background(sb.outline)) {
            if (fraction != null) Box(Modifier.fillMaxWidth(fraction.coerceIn(0f, 1f)).height(4.dp).background(sb.text))
        }
    }
}

@Composable
private fun Ledger(label: String, value: String, modifier: Modifier) {
    Row(modifier) {
        Text(label, color = sb.muted, fontSize = 15.sp, modifier = Modifier.weight(1f), maxLines = 1)
        Text(value, fontWeight = FontWeight.SemiBold, fontSize = 15.sp, maxLines = 1)
    }
}

/** Contour lines, today's route and where today's photos were taken, fitted to the box. */
@Composable
private fun RouteMap(o: Overview, modifier: Modifier) {
    val contour = sb.outline
    val ink = sb.text
    val paper = sb.containerHigh
    Canvas(modifier) {
        val w = size.width; val h = size.height
        for (k in 0 until 6) {
            val y = h * (0.2f + k * 0.14f)
            val p = Path().apply {
                moveTo(-10f, y)
                cubicTo(w * 0.2f, y - h * 0.1f, w * 0.32f, y + h * 0.08f, w * 0.52f, y - h * 0.02f)
                cubicTo(w * 0.72f, y - h * 0.1f, w * 0.86f, y - h * 0.04f, w + 10f, y + h * 0.04f)
            }
            drawPath(p, contour, style = Stroke(1.2.dp.toPx()))
        }
        val pts = o.todayRoute + o.todayShots
        if (o.todayRoute.size < 2) return@Canvas
        val lat0 = pts.minOf { it.first }; val lat1 = pts.maxOf { it.first }
        val lon0 = pts.minOf { it.second }; val lon1 = pts.maxOf { it.second }
        val k = cos(Math.toRadians((lat0 + lat1) / 2))
        val spanX = max((lon1 - lon0) * k, 1e-6); val spanY = max(lat1 - lat0, 1e-6)
        // Room for the title at the top and the route button at the bottom.
        val side = 32.dp.toPx(); val top = 92.dp.toPx(); val bottom = 66.dp.toPx()
        val scale = min((w - 2 * side) / spanX, (h - top - bottom) / spanY)
        val ox = (w - spanX * scale) / 2; val oy = top + (h - top - bottom - spanY * scale) / 2
        fun at(p: Pair<Double, Double>) = Offset((ox + (p.second - lon0) * k * scale).toFloat(), (oy + (lat1 - p.first) * scale).toFloat())
        val route = Path().apply {
            o.todayRoute.forEachIndexed { n, p -> val q = at(p); if (n == 0) moveTo(q.x, q.y) else lineTo(q.x, q.y) }
        }
        drawPath(route, Color(0xFFD9581A), style = Stroke(4.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round))
        val start = at(o.todayRoute.first())
        drawCircle(paper, 6.dp.toPx(), start); drawCircle(ink, 6.dp.toPx(), start, style = Stroke(2.dp.toPx()))
        o.todayShots.forEach { s ->
            val q = at(s)
            drawCircle(ink, 11.dp.toPx(), q); drawCircle(paper, 4.dp.toPx(), q, style = Stroke(1.6.dp.toPx()))
        }
    }
}

// ---- D. Light meter ----

@Composable
private fun MeterHome(i: HomeInfo, a: HomeActions) {
    val c = sb
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 20.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        TopLine(i, a)
        Column(
            Modifier.fillMaxWidth().clip(RoundedCornerShape(18.dp)).background(c.containerHigh).border(1.dp, c.outline, RoundedCornerShape(18.dp)).padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Column {
                CameraName(i, a, TextStyle(fontFamily = display, fontSize = 28.sp, fontWeight = FontWeight.ExtraBold))
                Text(i.status, color = if (i.live != null) c.ok else c.muted, fontSize = 14.sp)
            }
            Row {
                Dial(i.battery?.let { it / 100f }, i.battery?.let { "$it%" } ?: "--", tr(R.string.battery), Modifier.weight(1f))
                Dial(i.freeFraction, i.freeText ?: tr(R.string.hv_unknown), tr(R.string.hv_card_space), Modifier.weight(1f))
            }
            HorizontalDivider(color = c.outline)
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(tr(R.string.hv_photos_fit_two_lines), color = c.muted, fontSize = 14.sp, modifier = Modifier.weight(1f))
                val digits = i.shotsLeft?.toString() ?: "----"
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    digits.forEach { d ->
                        Box(Modifier.size(32.dp, 44.dp).clip(RoundedCornerShape(6.dp)).background(c.text), contentAlignment = Alignment.Center) {
                            Text(d.toString(), color = c.containerHigh, fontSize = 26.sp, fontWeight = FontWeight.Bold)
                        }
                    }
                }
            }
            val line = listOfNotNull(
                if (i.cardFiles != null && i.newCount != null) tr(R.string.hv_meter_line, i.cardFiles, i.newCount) else null,
                i.firmware.takeIf { it.isNotBlank() }?.let { tr(R.string.home_firmware, it) },
            ).joinToString(" ")
            if (line.isNotBlank()) Text(line, color = c.muted, fontSize = 14.sp)
        }
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            MeterTile(newLabel(i), tr(R.string.tab_import), c.text, c.containerHigh, Modifier.weight(1f), a.import)
            MeterTile(shootHint(i), tr(R.string.home_take_photo), c.extra, Color.White, Modifier.weight(1f), a.shoot)
            MeterTile(tr(R.string.home_places, i.overview.placedCount), tr(R.string.tab_map), c.containerHigh, c.text, Modifier.weight(1f), a.map, border = true)
        }
        Column(
            Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(c.containerHigh).border(1.dp, c.outline, RoundedCornerShape(14.dp))
                .padding(horizontal = 16.dp),
        ) {
            RouteRow(i, a)
            HorizontalDivider(color = c.outline)
            BluetoothLine(i)
        }
    }
}

@Composable
private fun MeterTile(sub: String, title: String, bg: Color, fg: Color, modifier: Modifier, onClick: () -> Unit, border: Boolean = false) {
    Column(
        modifier.height(96.dp).clip(RoundedCornerShape(14.dp)).background(bg)
            .then(if (border) Modifier.border(1.dp, sb.outline, RoundedCornerShape(14.dp)) else Modifier)
            .clickable(onClick = onClick).padding(horizontal = 12.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.SpaceBetween,
    ) {
        Text(sub, color = fg.copy(alpha = 0.78f), fontSize = 13.sp, maxLines = 2, lineHeight = 15.sp)
        Text(title, color = fg, fontSize = 16.sp, fontWeight = FontWeight.Bold, maxLines = 1)
    }
}

@Composable
private fun Dial(fraction: Float?, value: String, label: String, modifier: Modifier) {
    val c = sb
    Column(modifier, horizontalAlignment = Alignment.CenterHorizontally) {
        Canvas(Modifier.size(140.dp, 80.dp)) { dial(fraction, c.outline, c.text, if (fraction != null) c.extra else c.muted) }
        Text(value, fontSize = 22.sp, fontWeight = FontWeight.ExtraBold, color = if (fraction != null) c.text else c.muted, maxLines = 1)
        Text(label, color = c.muted, fontSize = 13.sp)
    }
}

private fun DrawScope.dial(fraction: Float?, track: Color, ticks: Color, needle: Color) {
    val r = size.width / 2 - 10.dp.toPx()
    val cx = size.width / 2; val cy = size.height - 6.dp.toPx()
    drawArc(track, 180f, 180f, false, Offset(cx - r, cy - r), Size(2 * r, 2 * r), style = Stroke(2.dp.toPx()))
    for (k in 0..4) {
        val ang = Math.toRadians(180.0 + k * 45.0)
        val o = Offset(cx + (r * cos(ang)).toFloat(), cy + (r * sin(ang)).toFloat())
        val n = Offset(cx + ((r - 8.dp.toPx()) * cos(ang)).toFloat(), cy + ((r - 8.dp.toPx()) * sin(ang)).toFloat())
        drawLine(ticks, o, n, 1.6.dp.toPx())
    }
    val f = (fraction ?: 0.04f).coerceIn(0.04f, 0.96f)
    val ang = Math.toRadians(180.0 + f * 180.0)
    drawLine(needle, Offset(cx, cy), Offset(cx + ((r - 4.dp.toPx()) * cos(ang)).toFloat(), cy + ((r - 4.dp.toPx()) * sin(ang)).toFloat()),
        2.5.dp.toPx(), cap = StrokeCap.Round)
    drawCircle(ticks, 5.dp.toPx(), Offset(cx, cy))
}

// ---- E. Vlog ----

@Composable
private fun VlogHome(i: HomeInfo, a: HomeActions) {
    val c = sb
    val ink = c.text
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        TopLine(i, a, 19)
        val n = i.newCount ?: 0
        Column(
            Modifier.fillMaxWidth().clip(RoundedCornerShape(28.dp)).background(c.accent).clickable(onClick = a.import).padding(22.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                CameraName(i, a, TextStyle(fontSize = 16.sp, fontWeight = FontWeight.SemiBold), Color.White)
                Spacer(Modifier.width(8.dp))
                Text(i.status, color = Color(0xFFD5DAFF), fontSize = 14.sp, maxLines = 1)
            }
            Text(if (n > 0) tr(R.string.hv_new_big, n) else tr(R.string.hv_all_in), color = Color.White, fontFamily = display,
                fontSize = 46.sp, fontWeight = FontWeight.ExtraBold, lineHeight = 46.sp)
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(i.cardFiles?.let { tr(R.string.home_card_files, it) } ?: tr(R.string.home_usb_or_wifi), color = Color(0xFFD5DAFF),
                    fontSize = 14.sp, modifier = Modifier.weight(1f))
                Box(Modifier.height(48.dp).clip(RoundedCornerShape(24.dp)).background(Color.White).clickable(onClick = a.import).padding(horizontal = 20.dp),
                    contentAlignment = Alignment.Center) {
                    Text(tr(R.string.tab_import), color = c.accent, fontSize = 16.sp, fontWeight = FontWeight.Bold)
                }
            }
        }
        Row(Modifier.height(IntrinsicSize.Min), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Column(
                Modifier.weight(1f).fillMaxHeight().clip(RoundedCornerShape(24.dp)).background(c.extra).clickable(onClick = a.shoot).padding(18.dp),
                verticalArrangement = Arrangement.SpaceBetween,
            ) {
                Box(Modifier.size(72.dp).border(4.dp, ink, CircleShape).padding(11.dp).clip(CircleShape).background(Color(0xFFE5483B)))
                Spacer(Modifier.height(24.dp))
                Column {
                    Text(tr(R.string.home_take_photo), color = ink, fontSize = 24.sp, fontWeight = FontWeight.ExtraBold, lineHeight = 24.sp)
                    Text(shootHint(i), color = ink, fontSize = 14.sp)
                }
            }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                VlogTile(tr(R.string.battery), i.battery?.let { "$it%" } ?: "--", null)
                VlogTile(tr(R.string.hv_still_fits), i.shotsLeft?.toString() ?: "--", if (i.shotsLeft != null) tr(R.string.hv_photos) else null)
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            VlogButton(tr(R.string.hv_route), tr(if (i.routeOn) R.string.hv_on_today else R.string.hv_off_today, formatKm(i.overview.todayMeters)),
                Modifier.weight(1f), if (i.routeOn) c.accent else null) { a.route(!i.routeOn) }
            VlogButton(tr(R.string.tab_map), tr(R.string.home_places, i.overview.placedCount), Modifier.weight(1f), null, a.map)
        }
        Text(i.btDetail.ifBlank { i.btTitle }, color = c.muted, fontSize = 14.sp, modifier = Modifier.padding(horizontal = 4.dp))
        RecentStrip(i, square = 86.dp, radius = 18.dp)
    }
}

@Composable
private fun VlogTile(label: String, value: String, unit: String?) {
    Column(
        Modifier.fillMaxWidth().height(104.dp).clip(RoundedCornerShape(20.dp)).background(sb.containerHigh).padding(horizontal = 16.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.SpaceBetween,
    ) {
        Text(label, color = sb.muted, fontSize = 14.sp)
        Row(verticalAlignment = Alignment.Bottom) {
            Text(value, fontSize = 32.sp, fontWeight = FontWeight.ExtraBold, lineHeight = 32.sp)
            if (unit != null) Text(" $unit", fontSize = 15.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(bottom = 3.dp))
        }
    }
}

@Composable
private fun VlogButton(title: String, sub: String, modifier: Modifier, fill: Color?, onClick: () -> Unit) {
    val fg = if (fill != null) Color.White else sb.text
    Column(
        modifier.height(64.dp).clip(RoundedCornerShape(20.dp)).then(
            if (fill != null) Modifier.background(fill) else Modifier.border(BorderStroke(2.dp, sb.text), RoundedCornerShape(20.dp)),
        ).clickable(onClick = onClick).padding(horizontal = 16.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.Center,
    ) {
        Text(title, color = fg, fontSize = 16.sp, fontWeight = FontWeight.Bold)
        Text(sub, color = fg.copy(alpha = 0.8f), fontSize = 13.sp, maxLines = 1)
    }
}

// ---- F. Night red ----

@Composable
private fun NightHome(i: HomeInfo, a: HomeActions) {
    val c = sb
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 24.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(22.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("ShutterBuddy", fontWeight = FontWeight.Bold, fontSize = 15.sp, modifier = Modifier.weight(1f))
            Text(tr(R.string.hv_night_mode), color = c.muted, fontSize = 15.sp)
            IconButton(onClick = a.settings) { Icon(Icons.Outlined.Settings, tr(R.string.settings_title), tint = c.text) }
        }
        Column {
            CameraName(i, a, TextStyle(fontFamily = display, fontSize = 46.sp, fontWeight = FontWeight.Black))
            Text(i.status, color = c.muted, fontSize = 15.sp)
        }
        Column {
            HorizontalDivider(color = c.outline)
            Row(Modifier.height(IntrinsicSize.Min)) {
                NightStat(i.battery?.let { "$it%" } ?: "--", tr(R.string.hv_battery_small), Modifier.weight(1f), first = true)
                Box(Modifier.width(1.dp).fillMaxHeight().background(c.outline))
                NightStat(i.shotsLeft?.toString() ?: "--", tr(R.string.hv_photos_fit_small), Modifier.weight(1f))
                Box(Modifier.width(1.dp).fillMaxHeight().background(c.outline))
                NightStat(i.newCount?.toString() ?: "--", tr(R.string.hv_new_small), Modifier.weight(1f))
            }
            HorizontalDivider(color = c.outline)
        }
        Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(14.dp)) {
            Box(
                Modifier.size(168.dp).clip(CircleShape).border(3.dp, c.text, CircleShape).clickable(onClick = a.shoot).padding(16.dp)
                    .clip(CircleShape).background(c.containerHighest),
                contentAlignment = Alignment.Center,
            ) { Text(tr(R.string.home_take_photo), fontSize = 20.sp, fontWeight = FontWeight.Bold) }
            Text(if (i.canShoot) shootHint(i) else i.btDetail, color = c.muted, fontSize = 14.sp, textAlign = TextAlign.Center,
                modifier = Modifier.padding(horizontal = 40.dp))
        }
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            NightButton(tr(R.string.hv_route), tr(if (i.routeOn) R.string.hv_on else R.string.hv_off), Modifier.weight(1f)) { a.route(!i.routeOn) }
            NightButton(tr(R.string.tab_import), newLabel(i), Modifier.weight(1f), a.import)
        }
    }
}

@Composable
private fun NightStat(value: String, label: String, modifier: Modifier, first: Boolean = false) {
    Column(modifier.padding(start = if (first) 0.dp else 14.dp, top = 14.dp, bottom = 14.dp)) {
        Text(value, fontSize = 26.sp, fontWeight = FontWeight.Bold, maxLines = 1)
        Text(label, color = sb.muted, fontSize = 13.sp, maxLines = 1)
    }
}

@Composable
private fun NightButton(title: String, sub: String, modifier: Modifier, onClick: () -> Unit) {
    Row(
        modifier.height(56.dp).clip(RoundedCornerShape(14.dp)).border(1.dp, sb.outline, RoundedCornerShape(14.dp))
            .clickable(onClick = onClick).padding(horizontal = 16.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(title, fontSize = 16.sp, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f), maxLines = 1)
        Text(sub, color = sb.muted, fontSize = 13.sp, maxLines = 1)
    }
}

package io.github.kylian1999.shutterbridge.ui

import androidx.compose.runtime.mutableStateOf
import kotlin.math.roundToInt
import io.github.kylian1999.shutterbridge.trp
import io.github.kylian1999.shutterbridge.tr
import io.github.kylian1999.shutterbridge.R
import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ChevronLeft
import androidx.compose.material.icons.outlined.ChevronRight
import androidx.compose.material.icons.outlined.LinkOff
import androidx.compose.material.icons.outlined.SettingsRemote
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.kylian1999.shutterbridge.camera.CameraProp
import io.github.kylian1999.shutterbridge.camera.SonyProps

private val Rec = Color(0xFFFF4D4D)

@Composable
fun RemoteScreen(vm: AppViewModel) {
    val state by vm.remote.state.collectAsStateWithLifecycle()
    when (val s = state) {
        RemoteState.Off -> RemoteIntro(vm, null)
        is RemoteState.Failed -> RemoteIntro(vm, s.message)
        RemoteState.Connecting -> Column(
            Modifier.fillMaxSize(), verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            CircularProgressIndicator()
            Spacer(Modifier.height(16.dp))
            Text(tr(R.string.remote_connecting))
            Spacer(Modifier.height(8.dp))
            Text(tr(R.string.allow_connection), color = Muted, fontSize = 13.sp)
            TextButton(onClick = vm.remote::disconnect) { Text(tr(R.string.action_cancel)) }
        }
        is RemoteState.Live -> RemoteLive(vm, s)
    }
}

@Composable
private fun RemoteIntro(vm: AppViewModel, error: String?) {
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Text(tr(R.string.remote_title), style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.SemiBold)
        Box(
            Modifier.fillMaxWidth().aspectRatio(3f / 2f).clip(RoundedCornerShape(24.dp))
                .background(MaterialTheme.colorScheme.surfaceContainer),
            contentAlignment = Alignment.Center,
        ) {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                IconBadge(Icons.Outlined.SettingsRemote, Accent)
                Spacer(Modifier.height(12.dp))
                Text(tr(R.string.remote_placeholder), color = Muted)
            }
        }
        BleRemoteCard(vm)
        Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh)) {
            Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(tr(R.string.remote_intro_title), style = MaterialTheme.typography.titleMedium)
                Step(1, tr(R.string.remote_step1))
                Step(2, tr(R.string.remote_step2))
                Step(3, tr(R.string.remote_step3))
                if (error != null) Text(error, color = MaterialTheme.colorScheme.error, fontSize = 14.sp)
                Button(onClick = vm::connectRemote, modifier = Modifier.fillMaxWidth()) { Text(tr(R.string.action_connect)) }
            }
        }
    }
}

@Composable
private fun RemoteLive(vm: AppViewModel, s: RemoteState.Live) {
    val frame by vm.remote.frame.collectAsStateWithLifecycle()
    val busy by vm.remote.busy.collectAsStateWithLifecycle()
    var selected by rememberSaveable { mutableIntStateOf(SonyProps.F_NUMBER) }
    val shown = selected.takeIf { s.props.containsKey(it) } ?: SonyProps.DIALS.firstOrNull { s.props.containsKey(it) } ?: selected
    val available = SonyProps.DIALS.filter { s.props.containsKey(it) }

    BoxWithConstraints(Modifier.fillMaxSize()) {
        val wide = maxWidth > maxHeight
        val viewer: @Composable (Modifier) -> Unit = { m -> LiveView(frame, s, m) }
        val controls: @Composable (Modifier) -> Unit = { m ->
            Column(m, verticalArrangement = Arrangement.spacedBy(14.dp)) {
                SettingTiles(available, s.props, shown) { selected = it }
                // A camera without the setting picked last time shows its first one.
                s.props[shown]?.let { Dial(it) { v -> vm.remote.setProp(shown, v) } }
                Spacer(Modifier.weight(1f))
                ShutterRow(s.recording, busy, onPhoto = vm.remote::takePhoto, onMovie = vm.remote::toggleMovie)
            }
        }
        if (wide) {
            Row(Modifier.fillMaxSize().padding(12.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                viewer(Modifier.weight(1.4f).fillMaxHeight())
                Column(Modifier.weight(1f).fillMaxHeight()) {
                    Header(vm, s)
                    controls(Modifier.weight(1f))
                }
            }
        } else {
            Column(Modifier.fillMaxSize().padding(horizontal = 16.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Header(vm, s)
                viewer(Modifier.fillMaxWidth().aspectRatio(3f / 2f))
                controls(Modifier.weight(1f))
            }
        }
    }
}

@Composable
private fun Header(vm: AppViewModel, s: RemoteState.Live) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(s.name, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(8.dp).clip(CircleShape).background(if (s.reconnecting) Accent else Ok))
                Spacer(Modifier.width(6.dp))
                Text(if (s.reconnecting) tr(R.string.remote_reconnecting) else tr(R.string.remote_live) + if (s.fps > 0) tr(R.string.remote_fps, s.fps.roundToInt()) else "", color = Muted, fontSize = 13.sp)
            }
        }
        IconButton(onClick = vm.remote::disconnect) { Icon(Icons.Outlined.LinkOff, tr(R.string.disconnect)) }
    }
}

@Composable
private fun LiveView(frame: androidx.compose.ui.graphics.ImageBitmap?, s: RemoteState.Live, modifier: Modifier) {
    Box(modifier.clip(RoundedCornerShape(20.dp)).background(Color.Black)) {
        if (frame != null) Image(frame, tr(R.string.live_view), Modifier.fillMaxSize(), contentScale = ContentScale.Fit)
        else CircularProgressIndicator(Modifier.align(Alignment.Center))
        if (s.reconnecting) Column(
            Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.6f)),
            verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            CircularProgressIndicator()
            Spacer(Modifier.height(10.dp))
            Text(tr(R.string.remote_reconnecting), color = Color.White, fontSize = 13.sp)
        }
        Row(Modifier.fillMaxWidth().padding(10.dp), verticalAlignment = Alignment.CenterVertically) {
            s.props[SonyProps.EXPOSURE_MODE]?.let { Pill(it.text()) }
            Spacer(Modifier.weight(1f))
            if (s.recording) Pill("● REC", Rec)
            s.props[SonyProps.BATTERY]?.value?.takeIf { it in 0..100 }?.let { Spacer(Modifier.width(6.dp)); Pill("$it%") }
            s.props[SonyProps.SHOTS_LEFT]?.value?.takeIf { it in 1..999_999 }?.let { Spacer(Modifier.width(6.dp)); Pill("$it") }
        }
        // Exposure readout along the bottom, like the camera's own screen.
        Row(
            Modifier.align(Alignment.BottomCenter).fillMaxWidth()
                .background(Color.Black.copy(alpha = 0.45f)).padding(horizontal = 14.dp, vertical = 6.dp),
            horizontalArrangement = Arrangement.SpaceEvenly,
        ) {
            listOf(SonyProps.SHUTTER, SonyProps.F_NUMBER, SonyProps.EXPOSURE_BIAS, SonyProps.ISO).forEach { code ->
                s.props[code]?.let {
                    Text((if (code == SonyProps.ISO) "ISO " else "") + it.text(),
                        color = Color.White, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                }
            }
        }
    }
}

@Composable
private fun Pill(text: String, color: Color = Color.White) {
    Surface(color = Color.Black.copy(alpha = 0.55f), shape = RoundedCornerShape(50)) {
        Text(text, color = color, fontSize = 12.sp, fontWeight = FontWeight.SemiBold,
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp))
    }
}

@Composable
private fun SettingTiles(codes: List<Int>, props: Map<Int, CameraProp>, selected: Int, onSelect: (Int) -> Unit) {
    LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        itemsIndexed(codes) { _, code ->
            val p = props[code] ?: return@itemsIndexed
            val isSel = code == selected
            val bg by animateColorAsState(if (isSel) Accent.copy(alpha = 0.18f) else MaterialTheme.colorScheme.surfaceContainerHigh, label = "tile")
            Column(
                Modifier.clip(RoundedCornerShape(16.dp)).background(bg)
                    .then(if (isSel) Modifier.border(1.5.dp, Accent, RoundedCornerShape(16.dp)) else Modifier)
                    .clickable { onSelect(code) }.padding(horizontal = 14.dp, vertical = 10.dp),
            ) {
                Text(SonyProps.label(code), color = if (isSel) Accent else Muted, fontSize = 11.sp)
                Text(p.text(), fontSize = 17.sp, fontWeight = FontWeight.SemiBold,
                    color = if (p.canChange) MaterialTheme.colorScheme.onSurface else Muted)
            }
        }
    }
}

/** A row of the values a setting can take, centred on the current one, like a camera dial. */
@Composable
private fun Dial(prop: CameraProp, onSet: (Long) -> Unit) {
    val values = remember(prop.code, prop.choices, prop.range, prop.step, prop.value) {
        when {
            // Values without a name stay out of it, but the one that is set now always shows.
            prop.choices.isNotEmpty() -> prop.choices.filter { prop.texts != null || it == prop.value || SonyProps.hasName(prop.code, it) }
            prop.range != null && (prop.range.last - prop.range.first) / prop.step <= 400 ->
                (prop.range.first..prop.range.last step prop.step).toList()
            else -> emptyList()
        }
    }
    if (!prop.canChange || values.isEmpty()) {
        Text(
            if (prop.code == SonyProps.EXPOSURE_MODE) tr(R.string.remote_mode_on_camera)
            else tr(R.string.remote_camera_only),
            color = Muted, fontSize = 13.sp,
        )
        return
    }
    val index = values.indexOf(prop.value).coerceAtLeast(0)
    val list = rememberLazyListState()
    LaunchedEffect(prop.code, index) { list.animateScrollToItem((index - 2).coerceAtLeast(0)) }
    Row(verticalAlignment = Alignment.CenterVertically) {
        IconButton(onClick = { values.getOrNull(index - 1)?.let(onSet) }, enabled = index > 0) {
            Icon(Icons.Outlined.ChevronLeft, tr(R.string.lower))
        }
        LazyRow(Modifier.weight(1f), state = list, contentPadding = PaddingValues(horizontal = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            itemsIndexed(values) { i, v ->
                val current = i == index
                Text(
                    prop.text(v),
                    modifier = Modifier.clip(RoundedCornerShape(12.dp))
                        .background(if (current) Accent else MaterialTheme.colorScheme.surfaceContainer)
                        .clickable { onSet(v) }.padding(horizontal = 12.dp, vertical = 8.dp),
                    color = if (current) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurface,
                    fontWeight = if (current) FontWeight.Bold else FontWeight.Normal,
                )
            }
        }
        IconButton(onClick = { values.getOrNull(index + 1)?.let(onSet) }, enabled = index < values.size - 1) {
            Icon(Icons.Outlined.ChevronRight, tr(R.string.higher))
        }
    }
}

@Composable
private fun ShutterRow(recording: Boolean, busy: Boolean, onPhoto: () -> Unit, onMovie: () -> Unit) {
    Row(Modifier.fillMaxWidth().padding(bottom = 8.dp), horizontalArrangement = Arrangement.SpaceEvenly, verticalAlignment = Alignment.CenterVertically) {
        // Movie
        Box(
            Modifier.size(60.dp).clip(CircleShape).border(BorderStroke(3.dp, MaterialTheme.colorScheme.onSurface.copy(alpha = 0.8f)), CircleShape)
                .clickable(onClick = onMovie),
            contentAlignment = Alignment.Center,
        ) {
            Box(Modifier.size(if (recording) 22.dp else 28.dp).clip(if (recording) RoundedCornerShape(5.dp) else CircleShape).background(Rec))
        }
        // Photo
        Box(
            Modifier.size(84.dp).clip(CircleShape).border(BorderStroke(4.dp, MaterialTheme.colorScheme.onSurface), CircleShape).padding(8.dp)
                .clip(CircleShape).background(if (busy) Accent else MaterialTheme.colorScheme.onSurface).clickable(enabled = !busy, onClick = onPhoto),
        )
        Spacer(Modifier.size(60.dp))
    }
}


/** Shutter and movie button over Bluetooth: no Wi-Fi, no live view, ready as soon as the camera is on. */
@Composable
private fun BleRemoteCard(vm: AppViewModel) {
    val cameras by vm.cameras.collectAsStateWithLifecycle()
    val camera = cameras.active
    val link by io.github.kylian1999.shutterbridge.geo.CameraLink.state.collectAsStateWithLifecycle()
    val remote by io.github.kylian1999.shutterbridge.geo.CameraLink.remote.collectAsStateWithLifecycle()
    var busy by remember { mutableStateOf(false) }
    LaunchedEffect(busy) { if (busy) { kotlinx.coroutines.delay(700); busy = false } }
    Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh)) {
        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(tr(R.string.ble_remote_title), style = MaterialTheme.typography.titleMedium)
                    Text(
                        when {
                            camera?.paired != true -> tr(R.string.ble_remote_pair_first)
                            remote.available && remote.recording -> tr(R.string.ble_remote_recording)
                            remote.available && remote.focused -> tr(R.string.ble_remote_focused)
                            remote.available -> tr(R.string.ble_remote_ready, camera.bleName.ifBlank { tr(R.string.camera_generic) })
                            link is io.github.kylian1999.shutterbridge.geo.LinkState.Connecting -> tr(R.string.link_connecting)
                            else -> tr(R.string.ble_remote_turn_on)
                        },
                        color = if (remote.recording) Rec else Muted, fontSize = 13.sp,
                    )
                }
            }
            if (remote.available) {
                ShutterRow(remote.recording, busy,
                    onPhoto = { busy = io.github.kylian1999.shutterbridge.geo.CameraLink.current?.shutter() == true },
                    onMovie = { io.github.kylian1999.shutterbridge.geo.CameraLink.current?.record() })
                Text(tr(R.string.ble_remote_hint), color = Muted, fontSize = 12.sp)
            }
        }
    }
}

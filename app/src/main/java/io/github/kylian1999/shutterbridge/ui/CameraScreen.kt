package io.github.kylian1999.shutterbridge.ui

import io.github.kylian1999.shutterbridge.trp
import io.github.kylian1999.shutterbridge.tr
import io.github.kylian1999.shutterbridge.R
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.outlined.CloudDone
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.material.icons.outlined.Image
import androidx.compose.material.icons.outlined.QrCodeScanner
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Usb
import androidx.compose.material.icons.outlined.Wifi
import androidx.compose.material.icons.outlined.WifiOff
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.kylian1999.shutterbridge.camera.CameraFile
import io.github.kylian1999.shutterbridge.camera.MediaKind

@Composable
fun CameraScreen(vm: AppViewModel) {
    val state by vm.cameraState.collectAsStateWithLifecycle()
    when (val s = state) {
        CameraState.NoCamera -> ConnectHelp(vm)
        CameraState.WaitingForPermission -> Centered {
            CircularProgressIndicator()
            Spacer(Modifier.height(16.dp))
            Text(tr(R.string.usb_permission))
            TextButton(onClick = vm::findCamera) { Text(tr(R.string.usb_permission_again)) }
        }
        is CameraState.Reading -> Centered {
            CircularProgressIndicator()
            Spacer(Modifier.height(16.dp))
            Text(
                when {
                    s.count > 0 -> tr(R.string.reading_card, s.count)
                    s.viaWifi -> tr(R.string.connecting_wifi)
                    else -> tr(R.string.connecting)
                }
            )
            if (s.viaWifi && s.count == 0) {
                Spacer(Modifier.height(8.dp))
                Text(tr(R.string.allow_connection), color = Muted, fontSize = 13.sp)
            }
            TextButton(onClick = vm::disconnect) { Text(tr(R.string.action_cancel)) }
        }
        is CameraState.Failed -> Centered {
            Icon(Icons.Outlined.ErrorOutline, null, tint = MaterialTheme.colorScheme.error, modifier = Modifier.size(48.dp))
            Spacer(Modifier.height(12.dp))
            Text(s.message, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(horizontal = 32.dp))
            Spacer(Modifier.height(16.dp))
            if (s.viaWifi) {
                Button(onClick = vm::connectWifi) { Text(tr(R.string.retry_wifi)) }
                TextButton(onClick = vm::disconnectWifi) { Text(tr(R.string.back)) }
            } else {
                Button(onClick = vm::reload) { Text(tr(R.string.retry)) }
            }
        }
        is CameraState.Ready -> Gallery(vm, s)
    }
}

@Composable
private fun Centered(content: @Composable () -> Unit) {
    Column(
        Modifier.fillMaxSize().padding(24.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) { content() }
}

@Composable
private fun ConnectHelp(vm: AppViewModel) {
    val onRetry = vm::findCamera
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Text(tr(R.string.import_title), style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.SemiBold)
        WifiCard(vm)
        Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh)) {
            Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    IconBadge(Icons.Outlined.Usb, Accent)
                    Spacer(Modifier.width(14.dp))
                    Column {
                        Text(tr(R.string.usb_title), style = MaterialTheme.typography.titleMedium)
                        Text(tr(R.string.usb_sub), color = Muted, fontSize = 13.sp)
                    }
                }
                Step(1, tr(R.string.usb_step1))
                Step(2, tr(R.string.usb_step2))
                Step(3, tr(R.string.usb_step3))
                OutlinedButton(onClick = onRetry, modifier = Modifier.fillMaxWidth()) {
                    Icon(Icons.Outlined.Refresh, null)
                    Spacer(Modifier.width(8.dp))
                    Text(tr(R.string.find_camera))
                }
            }
        }
    }
}

@Composable
private fun WifiCard(vm: AppViewModel) {
    val cameras by vm.cameras.collectAsStateWithLifecycle()
    val camera = cameras.active
    // With a camera paired over Bluetooth the details come from the camera itself.
    val viaBluetooth = camera?.paired == true
    // Another camera, or new details from the camera: start again from what is saved.
    val saved = listOf(camera?.id, camera?.wifiSsid, camera?.wifiPassword)
    var editing by remember(saved) { mutableStateOf(camera?.hasWifi != true && !viaBluetooth) }
    var ssid by remember(saved) { mutableStateOf(camera?.wifiSsid.orEmpty()) }
    var password by remember(saved) { mutableStateOf(camera?.wifiPassword.orEmpty()) }
    var scanning by remember { mutableStateOf(false) }
    if (scanning) io.github.kylian1999.shutterbridge.qr.QrScanDialog(
        onResult = { d ->
            scanning = false
            vm.setWifi(d.ssid, d.password)
            editing = false
            vm.connectWifi()
        },
        onDismiss = { scanning = false },
    )

    Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh)) {
        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                IconBadge(Icons.Outlined.Wifi, Accent)
                Spacer(Modifier.width(14.dp))
                Column {
                    // With several cameras: which one this is about.
                    if (cameras.cameras.size > 1 && camera != null) Text(camera.label, color = Accent, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(tr(R.string.wifi_title), style = MaterialTheme.typography.titleMedium)
                        Spacer(Modifier.width(8.dp))
                        Text(
                            tr(R.string.import_recommended), color = MaterialTheme.colorScheme.onPrimary, fontSize = 11.sp,
                            fontWeight = FontWeight.Bold,
                            modifier = Modifier.clip(RoundedCornerShape(6.dp)).background(Accent).padding(horizontal = 6.dp, vertical = 2.dp),
                        )
                    }
                    Text(tr(R.string.wifi_sub), color = Muted, fontSize = 13.sp)
                }
            }
            Step(1, tr(R.string.wifi_step1))
            Step(2, tr(R.string.wifi_step2))
            // The camera shows a QR code with the same details: scanning saves the typing.
            OutlinedButton(onClick = { scanning = true }, modifier = Modifier.fillMaxWidth()) {
                Icon(Icons.Outlined.QrCodeScanner, null)
                Spacer(Modifier.width(8.dp))
                Text(tr(R.string.qr_scan))
            }
            if (editing) {
                Step(3, tr(R.string.wifi_step3_enter))
                OutlinedTextField(
                    value = ssid, onValueChange = { ssid = it }, singleLine = true,
                    label = { Text(tr(R.string.wifi_ssid)) }, modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = password, onValueChange = { password = it }, singleLine = true,
                    label = { Text(tr(R.string.wifi_password)) }, modifier = Modifier.fillMaxWidth(),
                )
                Button(
                    onClick = {
                        vm.setWifi(ssid, password)
                        editing = false
                        vm.connectWifi()
                    },
                    enabled = ssid.isNotBlank() && password.length >= 8,
                    modifier = Modifier.fillMaxWidth(),
                ) { Text(tr(R.string.wifi_save_connect)) }
            } else {
                Step(3, when {
                    viaBluetooth -> tr(R.string.wifi_step3_bluetooth)
                    else -> tr(R.string.wifi_step3_connect, camera?.wifiSsid.orEmpty())
                })
                Button(onClick = vm::connectWifi, modifier = Modifier.fillMaxWidth()) {
                    Icon(Icons.Outlined.Wifi, null)
                    Spacer(Modifier.width(8.dp))
                    Text(tr(R.string.wifi_connect))
                }
                TextButton(onClick = { editing = true }) { Text(tr(R.string.wifi_change)) }
            }
        }
    }
}

@Composable
internal fun IconBadge(icon: ImageVector, tint: Color) {
    Box(
        Modifier.size(44.dp).clip(CircleShape).background(tint.copy(alpha = 0.15f)),
        contentAlignment = Alignment.Center,
    ) { Icon(icon, null, tint = tint) }
}

@Composable
internal fun Step(n: Int, text: String) {
    Row {
        Box(
            Modifier.size(24.dp).clip(CircleShape).background(MaterialTheme.colorScheme.surfaceContainerHighest),
            contentAlignment = Alignment.Center,
        ) { Text("$n", fontSize = 12.sp, fontWeight = FontWeight.Bold) }
        Spacer(Modifier.width(12.dp))
        Text(text, color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 14.sp)
    }
}

/** What the camera kept to itself about the card, so files are never missing without a word. */
@Composable
private fun CardNotes(ready: CameraState.Ready, unnamed: List<CameraFile>, onSelect: (List<CameraFile>) -> Unit) {
    if (ready.unread > 0) Text(
        trp(R.plurals.card_unread, ready.unread), Modifier.padding(horizontal = 20.dp, vertical = 2.dp),
        color = MaterialTheme.colorScheme.error, fontSize = 13.sp, lineHeight = 17.sp,
    )
    if (ready.unknown > 0) Text(
        trp(R.plurals.card_unknown, ready.unknown), Modifier.padding(horizontal = 20.dp, vertical = 2.dp),
        color = Muted, fontSize = 13.sp, lineHeight = 17.sp,
    )
    if (unnamed.isNotEmpty()) Row(Modifier.padding(start = 20.dp, end = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(trp(R.plurals.card_unnamed, unnamed.size), Modifier.weight(1f), color = Muted, fontSize = 13.sp, lineHeight = 17.sp)
        TextButton(onClick = { onSelect(unnamed) }) { Text(tr(R.string.select)) }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Gallery(vm: AppViewModel, ready: CameraState.Ready) {
    val filter by vm.filter.collectAsStateWithLifecycle()
    val selection by vm.selection.collectAsStateWithLifecycle()
    val history by vm.imported.files.collectAsStateWithLifecycle()
    val have = remember(ready.files, history) { history.among(ready.files) }
    val settings by vm.settings.state.collectAsStateWithLifecycle()
    val visible = remember(ready.files, filter, have, settings) {
        vm.visibleFiles(ready.files, filter, have).distinctBy { it.key }
    }
    val importing by vm.importState.collectAsStateWithLifecycle()
    val groups = remember(visible) { visible.groupBy { cameraDay(it.cameraTime) } }
    val newFiles = remember(ready, have, settings) { vm.newFiles() }

    // While the card is read, files from last time can be picked already.
    val selected = ready.files.filter { it.key in selection && (ready.refreshing != null || !it.cached) }
    val header = @Composable {
        Row(Modifier.fillMaxWidth().padding(start = 20.dp, end = 8.dp, top = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(ready.name, style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.SemiBold)
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.size(8.dp).clip(CircleShape).background(Ok))
                    Spacer(Modifier.width(6.dp))
                    Text(
                        tr(R.string.connected_via, if (ready.viaWifi) tr(R.string.via_wifi) else "USB", ready.files.size),
                        color = Muted, fontSize = 13.sp,
                    )
                }
                statusLine(ready.status)?.let { Text(it, color = Muted, fontSize = 13.sp) }
                if (ready.refreshing != null) Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(top = 4.dp)) {
                    CircularProgressIndicator(Modifier.size(12.dp), strokeWidth = 2.dp)
                    Spacer(Modifier.width(6.dp))
                    Text(tr(R.string.card_refreshing, ready.refreshing), color = Accent, fontSize = 13.sp)
                }
            }
            IconButton(onClick = vm::reload, enabled = ready.refreshing == null && importing !is ImportState.Running) {
                Icon(Icons.Outlined.Refresh, tr(R.string.refresh))
            }
            if (ready.viaWifi) IconButton(onClick = vm::disconnectWifi) { Icon(Icons.Outlined.WifiOff, tr(R.string.wifi_disconnect)) }
        }
        if (ready.refreshing == null) {
            CardNotes(ready, remember(ready.files, have) { ready.files.filter { it.unnamed && !it.cached && it.key !in have } }, vm::selectAll)
        }
    }
    val chip = @Composable { f: Filter ->
        FilterChip(selected = f == filter, onClick = { vm.setFilter(f) }, label = {
            Text(if (f == Filter.NEW) "${f.label} (${newFiles.size})" else f.label)
        })
    }
    val selectButton = @Composable {
        TextButton(onClick = {
            if (selection.isNotEmpty()) vm.clearSelection() else vm.selectAll(visible.filter { ready.refreshing != null || !it.cached })
        }) { Text(tr(if (selection.isNotEmpty()) R.string.selection_clear else R.string.select_all)) }
    }
    val grid = @Composable { top: Dp ->
        if (visible.isEmpty()) {
            Centered {
                Icon(Icons.Outlined.CloudDone, null, tint = Muted, modifier = Modifier.size(48.dp))
                Spacer(Modifier.height(8.dp))
                Text(tr(if (filter == Filter.NEW) R.string.all_imported else R.string.nothing_to_show), color = Muted)
            }
        } else {
            LazyVerticalGrid(
                columns = GridCells.Adaptive(108.dp),
                contentPadding = PaddingValues(start = 12.dp, end = 12.dp, bottom = 12.dp, top = top),
                horizontalArrangement = Arrangement.spacedBy(4.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                groups.forEach { (day, files) ->
                    item(key = "h$day", span = { GridItemSpan(maxLineSpan) }) {
                        Text(
                            cameraDayLabel(day) + "  ·  ${files.size}",
                            style = MaterialTheme.typography.titleSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(top = 14.dp, bottom = 6.dp, start = 4.dp),
                        )
                    }
                    items(files, key = { it.key }) { file ->
                        Tile(vm, file, file.key in selection, file.key in have, usable = ready.refreshing != null || !file.cached)
                    }
                }
            }
        }
    }

    BoxWithConstraints(Modifier.fillMaxSize()) {
        // Landscape on a phone: header, filters and the import bar go in a side column, so
        // the photos get the full height instead of one row.
        if (maxWidth > maxHeight && maxHeight < 520.dp) {
            Row(Modifier.fillMaxSize()) {
                Column(Modifier.width(300.dp).fillMaxHeight().verticalScroll(rememberScrollState())) {
                    header()
                    FlowRow(
                        Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Filter.entries.forEach { chip(it) }
                        selectButton()
                    }
                    BottomBar(vm, importing, ready, selected, newFiles)
                }
                Box(Modifier.weight(1f).fillMaxHeight()) { grid(8.dp) }
            }
        } else {
            Column(Modifier.fillMaxSize()) {
                header()
                LazyRow(
                    contentPadding = PaddingValues(horizontal = 16.dp, vertical = 10.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    items(Filter.entries.size) { i -> chip(Filter.entries[i]) }
                    item { selectButton() }
                }
                Box(Modifier.weight(1f)) { grid(0.dp) }
                BottomBar(vm, importing, ready, selected, newFiles)
            }
        }
    }
}

@Composable
private fun Tile(vm: AppViewModel, file: CameraFile, selected: Boolean, imported: Boolean, usable: Boolean) {
    val thumb by produceState<ImageBitmap?>(null, file.key, file.handle, file.cached) {
        value = vm.thumbnail(file)
    }
    val shape = RoundedCornerShape(6.dp)
    Box(
        Modifier
            .aspectRatio(1f)
            .clip(shape)
            .background(MaterialTheme.colorScheme.surfaceContainerHigh)
            .then(if (selected) Modifier.border(3.dp, Accent, shape) else Modifier)
            .alpha(if (usable) 1f else 0.4f)
            .clickable(enabled = usable) { vm.toggle(file) },
    ) {
        val bmp = thumb
        if (bmp != null) {
            Image(bmp, file.name, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
        } else {
            Icon(Icons.Outlined.Image, null, tint = MaterialTheme.colorScheme.outline, modifier = Modifier.align(Alignment.Center))
        }
        if (imported && !selected) Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.35f)))

        // Type badge
        Row(
            Modifier.align(Alignment.BottomStart).padding(5.dp)
                .clip(RoundedCornerShape(4.dp)).background(Color.Black.copy(alpha = 0.6f))
                .padding(horizontal = 5.dp, vertical = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (file.kind == MediaKind.VIDEO) Icon(Icons.Filled.PlayArrow, null, tint = Color.White, modifier = Modifier.size(12.dp))
            Text(
                when (file.kind) { MediaKind.RAW -> "RAW"; MediaKind.VIDEO -> formatBytes(file.size); MediaKind.PHOTO -> file.extension },
                color = Color.White, fontSize = 10.sp, fontWeight = FontWeight.Medium,
            )
        }
        if (imported) {
            Icon(
                Icons.Outlined.CloudDone, tr(R.string.already_imported), tint = Ok,
                modifier = Modifier.align(Alignment.TopStart).padding(5.dp).size(16.dp),
            )
        }
        if (selected) {
            Icon(
                Icons.Filled.CheckCircle, tr(R.string.selected), tint = Accent,
                modifier = Modifier.align(Alignment.TopEnd).padding(5.dp).size(22.dp)
                    .clip(CircleShape).background(Color.White),
            )
        }
    }
}

/** Import progress while importing, a note while the card is read, otherwise the import button. */
@Composable
private fun BottomBar(vm: AppViewModel, importing: ImportState, ready: CameraState.Ready, selected: List<CameraFile>, newFiles: List<CameraFile>) {
    when {
        importing is ImportState.Running -> ImportProgressBar(vm, importing)
        ready.refreshing != null -> Surface(
            modifier = Modifier.padding(12.dp).fillMaxWidth(),
            shape = RoundedCornerShape(16.dp),
            color = MaterialTheme.colorScheme.surfaceContainerHighest,
        ) {
            Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                Spacer(Modifier.width(12.dp))
                Text(tr(R.string.card_refreshing_wait), color = Muted, fontSize = 13.sp)
            }
        }
        else -> ActionBar(vm = vm, selected = selected, newFiles = newFiles, modifier = Modifier)
    }
}

@Composable
private fun ImportProgressBar(vm: AppViewModel, s: ImportState.Running) {
    val p = s.progress
    val done = p?.index ?: 0
    Surface(
        modifier = Modifier.padding(12.dp).fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHighest,
        shadowElevation = 8.dp,
    ) {
        Column(Modifier.padding(horizontal = 16.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(tr(when {
                        s.stopping -> R.string.import_stopping
                        s.reconnecting -> R.string.import_reconnecting
                        else -> R.string.import_progress_count
                    }, done, s.total), fontWeight = FontWeight.SemiBold)
                    Text(trp(R.plurals.import_to_go, s.total - done), color = Muted, fontSize = 13.sp)
                }
                if (s.stopping) CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                else if (s.reconnecting) {
                    CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                    TextButton(onClick = vm::cancelImport) { Text(tr(R.string.action_stop)) }
                } else TextButton(onClick = vm::cancelImport) { Text(tr(R.string.action_stop)) }
            }
            if (p == null) {
                LinearProgressIndicator(Modifier.fillMaxWidth())
            } else {
                LinearProgressIndicator(
                    progress = { (p.bytesDone.toFloat() / p.bytesTotal).coerceIn(0f, 1f) },
                    modifier = Modifier.fillMaxWidth(),
                )
                val speed = if (p.bytesPerSecond > 0) tr(R.string.import_speed, formatBytes(p.bytesPerSecond.toLong())) else ""
                val left = if (p.bytesPerSecond > 0)
                    tr(R.string.import_left, formatDuration(((p.bytesTotal - p.bytesDone) / p.bytesPerSecond).toLong())) else ""
                Text(p.fileName, color = Muted, fontSize = 12.sp, maxLines = 1)
                Text(tr(R.string.import_bytes, formatBytes(p.bytesDone), formatBytes(p.bytesTotal), speed, left), color = Muted, fontSize = 12.sp)
            }
            Text(tr(R.string.import_background), color = Muted, fontSize = 12.sp)
            if (CameraSession.wifiShared) Text(tr(R.string.import_tip_other_wifi), color = Muted, fontSize = 12.sp)
            // Over Wi-Fi a ZV-E10 sends about 1-2 MB/s, over USB about 36 MB/s.
            if (CameraSession.viaWifi && p != null && p.bytesTotal - p.bytesDone > USB_TIP_BYTES)
                Text(tr(R.string.import_tip_usb), color = Muted, fontSize = 12.sp)
        }
    }
}

@Composable
private fun ActionBar(vm: AppViewModel, selected: List<CameraFile>, newFiles: List<CameraFile>, modifier: Modifier) {
    val (title, sub, action, onClick) = when {
        selected.isNotEmpty() -> Quad(
            tr(R.string.n_selected, selected.size), formatBytes(selected.sumOf { it.size }),
            tr(R.string.action_import), vm::importSelected,
        )
        newFiles.isNotEmpty() -> Quad(
            trp(R.plurals.n_new_files, newFiles.size), formatBytes(newFiles.sumOf { it.size }),
            tr(R.string.import_all_new), vm::importNew,
        )
        else -> return
    }
    // The progress shows in a notification: ask for that once, and import either way.
    val context = androidx.compose.ui.platform.LocalContext.current
    val notify = androidx.activity.compose.rememberLauncherForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.RequestPermission()) {}
    val start = {
        if (android.os.Build.VERSION.SDK_INT >= 33 && androidx.core.content.ContextCompat.checkSelfPermission(
                context, android.Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED)
            notify.launch(android.Manifest.permission.POST_NOTIFICATIONS)
        onClick()
    }
    Surface(
        modifier = modifier.padding(12.dp).fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHighest,
        shadowElevation = 8.dp,
    ) {
        Row(Modifier.padding(horizontal = 16.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(title, fontWeight = FontWeight.SemiBold)
                Text(sub, color = Muted, fontSize = 13.sp)
            }
            Button(onClick = start) { Text(action) }
        }
    }
}

private data class Quad(val a: String, val b: String, val c: String, val d: () -> Unit)

/** "Battery 78% · 41.2 GB free of 59.5 GB", or null when the camera told nothing. */
private fun statusLine(s: io.github.kylian1999.shutterbridge.camera.CameraStatus): String? {
    val parts = buildList {
        s.batteryPercent?.let { add(tr(R.string.battery_value, it)) }
        if (s.freeBytes != null && s.capacityBytes != null && s.capacityBytes > 0)
            add(tr(R.string.free_of, formatBytes(s.freeBytes), formatBytes(s.capacityBytes)))
    }
    return parts.takeIf { it.isNotEmpty() }?.joinToString(" · ")
}

private const val USB_TIP_BYTES = 500L * 1024 * 1024

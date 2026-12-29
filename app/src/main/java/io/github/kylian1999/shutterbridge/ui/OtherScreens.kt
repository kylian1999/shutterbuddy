package io.github.kylian1999.shutterbridge.ui

import io.github.kylian1999.shutterbridge.data.Diagnostics
import io.github.kylian1999.shutterbridge.trp
import io.github.kylian1999.shutterbridge.tr
import io.github.kylian1999.shutterbridge.R
import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.LocationOff
import androidx.compose.material.icons.outlined.LocationOn
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.kylian1999.shutterbridge.geo.LocationService
import io.github.kylian1999.shutterbridge.transfer.Importer

// ---------- Import progress ----------

@Composable
fun ImportDialog(vm: AppViewModel) {
    val state by vm.importState.collectAsStateWithLifecycle()
    when (val s = state) {
        ImportState.Idle -> Unit
        is ImportState.Running -> Unit // shown in the gallery and in a notification
        is ImportState.Done -> AlertDialog(
            onDismissRequest = vm::dismissImportResult,
            title = { Text(tr(if (s.result.cancelled || s.result.stoppedBecause != null) R.string.import_stopped else R.string.import_done)) },
            text = {
                val r = s.result
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    r.stoppedBecause?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                    Text(trp(R.plurals.import_count, r.imported))
                    if (r.notTried > 0) Text(trp(R.plurals.import_not_tried, r.notTried), color = Muted)
                    val settings by vm.settings.state.collectAsStateWithLifecycle()
                    if (settings.geotag && r.imported > 0) Text(tr(R.string.import_with_location, r.withLocation), color = Muted)
                    if (r.imported > 0) Text(tr(R.string.import_where, r.photoFolder.substringAfter('/'), r.rawFolder), color = Muted, fontSize = 13.sp)
                    if (r.failed.isNotEmpty()) {
                        Spacer(Modifier.height(6.dp))
                        Text(tr(R.string.import_failed, r.failed.size), color = MaterialTheme.colorScheme.error)
                        r.failed.take(5).forEach { Text(it, fontSize = 12.sp, color = Muted) }
                        if (r.failed.size > 5) Text(tr(R.string.import_more, r.failed.size - 5), fontSize = 12.sp, color = Muted)
                    }
                }
            },
            confirmButton = { Button(onClick = vm::dismissImportResult) { Text("OK") } },
        )
    }
}

// ---------- Location ----------

@Composable
fun LocationScreen(vm: AppViewModel, onBack: () -> Unit) {
    val running by LocationService.running.collectAsStateWithLifecycle()
    val last by LocationService.lastFix.collectAsStateWithLifecycle()
    val points by vm.trackPoints.collectAsStateWithLifecycle()
    val cameras by vm.cameras.collectAsStateWithLifecycle()
    var confirmClear by remember { mutableStateOf(false) }
    var denied by remember { mutableStateOf(false) }

    LaunchedEffect(last) { vm.refreshTrackCount() }

    val setRoute = rememberRouteSwitch(vm) { denied = it }

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        PageHeader(tr(R.string.location_title), onBack)

        Card(colors = CardDefaults.cardColors(
            containerColor = if (running) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceContainerHigh
        )) {
            Column(Modifier.padding(20.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(
                        if (running) Icons.Outlined.LocationOn else Icons.Outlined.LocationOff, null,
                        tint = if (running) Accent else Muted,
                    )
                    Spacer(Modifier.width(12.dp))
                    Column(Modifier.weight(1f)) {
                        Text(tr(if (running) R.string.route_on else R.string.route_off),
                            style = MaterialTheme.typography.titleMedium)
                        Text(
                            last?.let { tr(R.string.route_last_point, formatTime(it.time), it.accuracy.toInt()) }
                                ?: tr(if (running) R.string.route_waiting_gps else R.string.route_hint),
                            color = Muted, fontSize = 13.sp,
                        )
                    }
                    Switch(checked = running, onCheckedChange = setRoute)
                }
            }
        }
        CameraLinkCard(vm, cameras.active)

        if (denied) Text(
            tr(R.string.route_denied),
            color = MaterialTheme.colorScheme.error, fontSize = 13.sp,
        )

        Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer)) {
            Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(tr(R.string.how_title), style = MaterialTheme.typography.titleMedium)
                Text(
                    tr(R.string.how_1),
                    color = Muted, fontSize = 14.sp,
                )
                Text(
                    tr(R.string.how_2),
                    color = Muted, fontSize = 14.sp,
                )
                Text(
                    tr(R.string.how_3),
                    color = Muted, fontSize = 14.sp,
                )
            }
        }

        Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer)) {
            Row(Modifier.padding(20.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(tr(R.string.route_saved), style = MaterialTheme.typography.titleMedium)
                    Text(tr(R.string.route_points, points), color = Muted, fontSize = 13.sp)
                }
                OutlinedButton(onClick = { confirmClear = true }, enabled = points > 0) { Text(tr(R.string.action_clear)) }
            }
        }
    }

    if (confirmClear) AlertDialog(
        onDismissRequest = { confirmClear = false },
        title = { Text(tr(R.string.route_clear_title)) },
        text = { Text(tr(R.string.route_clear_text)) },
        confirmButton = { Button(onClick = { vm.clearTrack(); confirmClear = false }) { Text(tr(R.string.action_clear)) } },
        dismissButton = { TextButton(onClick = { confirmClear = false }) { Text(tr(R.string.action_cancel)) } },
    )
}

// ---------- Settings ----------

@Composable
fun SettingsScreen(vm: AppViewModel, onOpenLocation: () -> Unit) {
    var page by rememberSaveable { mutableStateOf(SettingsPage.MAIN) }
    androidx.activity.compose.BackHandler(enabled = page != SettingsPage.MAIN) { page = SettingsPage.MAIN }
    when (page) {
        SettingsPage.CAMERAS -> return CamerasPage(vm, onBack = { page = SettingsPage.MAIN }, onAdd = { page = SettingsPage.ADD_CAMERA })
        SettingsPage.ADD_CAMERA -> return AddCameraPage(vm) { page = SettingsPage.CAMERAS }
        SettingsPage.REPORT -> return ReportPage { page = SettingsPage.MAIN }
        SettingsPage.CREDITS -> return CreditsPage { page = SettingsPage.MAIN }
        SettingsPage.THEME -> return ThemePage(vm) { page = SettingsPage.MAIN }
        SettingsPage.MAIN -> Unit
    }
    val s by vm.settings.state.collectAsStateWithLifecycle()
    val cameras by vm.cameras.collectAsStateWithLifecycle()
    var confirmReset by remember { mutableStateOf(false) }

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Text(tr(R.string.settings_title), style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.SemiBold)

        Section(tr(R.string.settings_cameras)) {
            NavRow(
                tr(R.string.settings_cameras),
                cameras.active?.let { tr(R.string.settings_cameras_sub, cameras.cameras.size, it.label) } ?: tr(R.string.settings_cameras_none),
            ) { page = SettingsPage.CAMERAS }
        }

        Section(tr(R.string.settings_look)) {
            NavRow(tr(R.string.theme_title), tr(ThemeId.of(s.theme).title)) { page = SettingsPage.THEME }
        }

        Section(tr(R.string.tab_location)) {
            NavRow(tr(R.string.location_title), tr(R.string.settings_location_sub)) { onOpenLocation() }
        }

        Section(tr(R.string.settings_import)) {
            SwitchRow(tr(R.string.settings_auto_import), tr(R.string.settings_auto_import_sub), s.autoImport) { v ->
                vm.settings.update { it.copy(autoImport = v) }
            }
            HorizontalDivider()
            SwitchRow(tr(R.string.settings_raw), tr(R.string.settings_raw_where, Importer.rawFolder(cameras.active?.model?.ifBlank { null } ?: "…")), s.importRaw) { v ->
                vm.settings.update { it.copy(importRaw = v) }
            }
            HorizontalDivider()
            SwitchRow(tr(R.string.settings_hide_imported), tr(R.string.settings_hide_imported_sub), s.hideImported) { v ->
                vm.settings.update { it.copy(hideImported = v) }
            }
            HorizontalDivider()
            Row(Modifier.padding(vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(tr(R.string.settings_reset_history))
                    Text(tr(R.string.settings_reset_history_sub), color = Muted, fontSize = 13.sp)
                }
                OutlinedButton(onClick = { confirmReset = true }) { Text(tr(R.string.action_clear)) }
            }
        }

        Section(tr(R.string.settings_geotag_section)) {
            SwitchRow(tr(R.string.settings_geotag), tr(R.string.settings_geotag_sub), s.geotag) { v ->
                vm.settings.update { it.copy(geotag = v) }
            }
            HorizontalDivider()
            Column(Modifier.padding(vertical = 12.dp)) {
                Text(tr(R.string.settings_max_gap))
                Text(tr(R.string.settings_max_gap_sub), color = Muted, fontSize = 13.sp)
                Spacer(Modifier.height(10.dp))
                val options = listOf(5, 15, 30, 60)
                SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                    options.forEachIndexed { i, m ->
                        SegmentedButton(
                            selected = s.maxGapMinutes == m,
                            onClick = { vm.settings.update { it.copy(maxGapMinutes = m) } },
                            shape = SegmentedButtonDefaults.itemShape(i, options.size),
                        ) { Text(if (m < 60) tr(R.string.minutes_short, m) else tr(R.string.one_hour)) }
                    }
                }
            }
            cameras.active?.let { cam ->
            HorizontalDivider()
            Column(Modifier.padding(vertical = 12.dp)) {
                Text(tr(R.string.settings_clock_of, cam.label))
                Text(
                    tr(R.string.settings_clock_sub),
                    color = Muted, fontSize = 13.sp,
                )
                Spacer(Modifier.height(10.dp))
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    listOf(-60, -1).forEach { d ->
                        OutlinedButton(onClick = { vm.shiftClock(d) }) {
                            Text(if (d == -60) tr(R.string.hour_minus) else "−1")
                        }
                    }
                    Text(formatOffset(cam.clockOffsetMinutes), modifier = Modifier.weight(1f),
                        style = MaterialTheme.typography.titleMedium, textAlign = androidx.compose.ui.text.style.TextAlign.Center)
                    listOf(1, 60).forEach { d ->
                        OutlinedButton(onClick = { vm.shiftClock(d) }) {
                            Text(if (d == 60) tr(R.string.hour_plus) else "+1")
                        }
                    }
                }
                if (cam.clockOffsetMinutes != 0) TextButton(onClick = vm::resetClock) {
                    Text(tr(R.string.settings_clock_reset))
                }
            }
            }
        }

        Section(tr(R.string.settings_compat)) {
            NavRow(tr(R.string.report_title), tr(R.string.report_open_page)) { page = SettingsPage.REPORT }
            HorizontalDivider()
            DiagnosticsArea()
        }

        Section(tr(R.string.update_section)) {
            SwitchRow(tr(R.string.update_auto), tr(R.string.update_auto_sub), s.updateCheck) { v ->
                vm.settings.update { it.copy(updateCheck = v) }
            }
            HorizontalDivider()
            UpdateNowRow()
        }

        Section(tr(R.string.settings_about)) {
            NavRow(tr(R.string.settings_credits), tr(R.string.settings_credits_sub, appVersion(LocalContext.current))) { page = SettingsPage.CREDITS }
        }
    }

    if (confirmReset) AlertDialog(
        onDismissRequest = { confirmReset = false },
        title = { Text(tr(R.string.settings_reset_title)) },
        text = { Text(tr(R.string.settings_reset_text)) },
        confirmButton = { Button(onClick = { vm.imported.clear(); confirmReset = false }) { Text(tr(R.string.action_clear)) } },
        dismissButton = { TextButton(onClick = { confirmReset = false }) { Text(tr(R.string.action_cancel)) } },
    )
}

private enum class SettingsPage { MAIN, CAMERAS, ADD_CAMERA, REPORT, CREDITS, THEME }

@Composable
private fun Section(title: String, content: @Composable () -> Unit) {
    Column {
        Text(title.uppercase(), color = Accent, fontSize = 12.sp, fontWeight = FontWeight.SemiBold,
            modifier = Modifier.padding(start = 4.dp, bottom = 6.dp))
        Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh)) {
            Column(Modifier.padding(horizontal = 16.dp)) { content() }
        }
    }
}

/** Extended diagnostics: a switch, and sharing or clearing what was recorded. */
@Composable
private fun DiagnosticsArea() {
    val context = LocalContext.current
    val on by io.github.kylian1999.shutterbridge.data.DiagLog.enabled.collectAsStateWithLifecycle()
    var size by remember { mutableStateOf(io.github.kylian1999.shutterbridge.data.DiagLog.sizeBytes()) }
    LaunchedEffect(on) {
        while (true) {
            size = io.github.kylian1999.shutterbridge.data.DiagLog.sizeBytes()
            kotlinx.coroutines.delay(2000)
        }
    }
    SwitchRow(tr(R.string.diag_title), tr(R.string.diag_sub), on) { v ->
        io.github.kylian1999.shutterbridge.data.DiagLog.setEnabled(context, v)
    }
    if (on || size > 0) Row(verticalAlignment = Alignment.CenterVertically) {
        Text(tr(R.string.diag_size, formatBytes(size)), color = Muted, fontSize = 13.sp, modifier = Modifier.weight(1f))
        TextButton(onClick = { io.github.kylian1999.shutterbridge.data.DiagLog.clear(); size = 0 }, enabled = size > 0) { Text(tr(R.string.action_clear)) }
        Button(onClick = { io.github.kylian1999.shutterbridge.data.DiagLog.share(context) }, enabled = size > 0) { Text(tr(R.string.diag_share)) }
    }
}

@Composable
private fun SwitchRow(title: String, subtitle: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(Modifier.padding(vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(title)
            Text(subtitle, color = Muted, fontSize = 13.sp)
        }
        Spacer(Modifier.width(12.dp))
        Switch(checked = checked, onCheckedChange = onChange)
    }
}

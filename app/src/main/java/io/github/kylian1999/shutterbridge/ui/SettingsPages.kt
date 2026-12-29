package io.github.kylian1999.shutterbridge.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.automirrored.outlined.OpenInNew
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.outlined.QrCodeScanner
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.Bluetooth
import androidx.compose.material.icons.outlined.Circle
import androidx.compose.material.icons.outlined.MoreVert
import androidx.compose.material.icons.outlined.PhotoCamera
import androidx.compose.material.icons.outlined.Share
import androidx.compose.material.icons.outlined.Wifi
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.kylian1999.shutterbridge.R
import io.github.kylian1999.shutterbridge.data.CameraProfile
import io.github.kylian1999.shutterbridge.data.Diagnostics
import io.github.kylian1999.shutterbridge.tr

@Composable
internal fun PageHeader(title: String, onBack: () -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Outlined.ArrowBack, tr(R.string.back)) }
        Spacer(Modifier.width(4.dp))
        Text(title, style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.SemiBold)
    }
}

@Composable
internal fun Page(title: String, onBack: () -> Unit, content: @Composable () -> Unit) {
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(start = 8.dp, end = 20.dp, top = 12.dp, bottom = 24.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        PageHeader(title, onBack)
        Column(Modifier.padding(start = 12.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) { content() }
    }
}

/** A row in the settings list that opens a page. */
@Composable
internal fun NavRow(title: String, subtitle: String, onClick: () -> Unit) {
    Row(Modifier.fillMaxWidth().clickable(onClick = onClick).padding(vertical = 14.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(title)
            Text(subtitle, color = Muted, fontSize = 13.sp)
        }
        Text("›", fontSize = 22.sp, color = Muted, modifier = Modifier.padding(start = 12.dp))
    }
}

// ---------- Your cameras ----------

@Composable
fun CamerasPage(vm: AppViewModel, onBack: () -> Unit, onAdd: () -> Unit) {
    val list by vm.cameras.collectAsStateWithLifecycle()
    var renaming by remember { mutableStateOf<CameraProfile?>(null) }
    var removing by remember { mutableStateOf<CameraProfile?>(null) }

    Page(tr(R.string.settings_cameras), onBack) {
        Text(tr(R.string.cameras_intro), color = Muted, fontSize = 14.sp)
        list.cameras.forEach { cam ->
            CameraRow(
                cam, active = cam.id == list.activeId,
                onUse = { vm.selectCamera(cam.id) },
                onRename = { renaming = cam },
                onRemove = { removing = cam },
            )
        }
        Button(onClick = onAdd, modifier = Modifier.fillMaxWidth()) {
            Icon(Icons.Outlined.Add, null)
            Spacer(Modifier.width(8.dp))
            Text(tr(R.string.cameras_add))
        }
        Text(tr(R.string.cameras_add_hint), color = Muted, fontSize = 13.sp)
    }

    renaming?.let { cam ->
        var name by remember(cam.id) { mutableStateOf(cam.name.ifBlank { cam.model }) }
        AlertDialog(
            onDismissRequest = { renaming = null },
            title = { Text(tr(R.string.cameras_rename)) },
            text = {
                OutlinedTextField(name, { name = it }, singleLine = true,
                    label = { Text(tr(R.string.cameras_name)) }, placeholder = { Text(tr(R.string.cameras_name_hint)) })
            },
            confirmButton = { Button(onClick = { vm.renameCamera(cam.id, name); renaming = null }) { Text(tr(R.string.action_save)) } },
            dismissButton = { TextButton(onClick = { renaming = null }) { Text(tr(R.string.action_cancel)) } },
        )
    }
    removing?.let { cam ->
        AlertDialog(
            onDismissRequest = { removing = null },
            title = { Text(tr(R.string.cameras_remove_title, cam.label)) },
            text = { Text(tr(R.string.cameras_remove_text)) },
            confirmButton = { Button(onClick = { vm.removeCamera(cam.id); removing = null }) { Text(tr(R.string.cameras_remove)) } },
            dismissButton = { TextButton(onClick = { removing = null }) { Text(tr(R.string.action_cancel)) } },
        )
    }
}

@Composable
private fun CameraRow(cam: CameraProfile, active: Boolean, onUse: () -> Unit, onRename: () -> Unit, onRemove: () -> Unit) {
    var menu by remember { mutableStateOf(false) }
    Card(
        colors = CardDefaults.cardColors(
            containerColor = if (active) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceContainerHigh,
        ),
        modifier = Modifier.fillMaxWidth().clickable(enabled = !active, onClick = onUse),
    ) {
        Row(Modifier.padding(start = 16.dp, top = 14.dp, bottom = 14.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(44.dp).clip(CircleShape).background(Accent.copy(alpha = 0.15f)), contentAlignment = Alignment.Center) {
                Icon(Icons.Outlined.PhotoCamera, null, tint = Accent)
            }
            Spacer(Modifier.width(14.dp))
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(cam.label, fontWeight = FontWeight.SemiBold, fontSize = 16.sp)
                    if (active) {
                        Spacer(Modifier.width(8.dp))
                        Text(tr(R.string.cameras_active), color = Accent, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                    }
                }
                if (cam.name.isNotBlank() && cam.model.isNotBlank()) Text(cam.model, color = Muted, fontSize = 13.sp)
                Text(
                    if (cam.lastSeen == 0L) tr(R.string.cameras_never)
                    else seenText(cam.lastSeen) + if (cam.via.isNotBlank()) tr(R.string.seen_via, viaLabel(cam.via)) else "",
                    color = Muted, fontSize = 13.sp,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    if (cam.bleAddress.isNotBlank()) Feature(Icons.Outlined.Bluetooth, tr(R.string.cameras_paired))
                    if (cam.wifiSsid.isNotBlank()) Feature(Icons.Outlined.Wifi, tr(R.string.cameras_wifi))
                    cam.battery?.let { Text("${tr(R.string.battery)} $it%", color = Muted, fontSize = 12.sp) }
                }
            }
            if (!active) TextButton(onClick = onUse) { Text(tr(R.string.cameras_use)) }
            Box {
                IconButton(onClick = { menu = true }) { Icon(Icons.Outlined.MoreVert, null) }
                DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                    DropdownMenuItem(text = { Text(tr(R.string.cameras_rename)) }, onClick = { menu = false; onRename() })
                    DropdownMenuItem(text = { Text(tr(R.string.cameras_remove)) }, onClick = { menu = false; onRemove() })
                }
            }
        }
    }
}

@Composable
private fun Feature(icon: androidx.compose.ui.graphics.vector.ImageVector, label: String) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Icon(icon, null, tint = Ok, modifier = Modifier.size(14.dp))
        Spacer(Modifier.width(4.dp))
        Text(label, color = Muted, fontSize = 12.sp)
    }
}

// ---------- Add a camera ----------

/**
 * Setting up a new camera: a name, pairing over Bluetooth and the Wi-Fi details. At least one
 * way to reach the camera is needed before it can be saved; leaving the page drops it again.
 */
@Composable
fun AddCameraPage(vm: AppViewModel, onDone: () -> Unit) {
    androidx.compose.runtime.LaunchedEffect(Unit) { vm.startAddCamera() }
    // Also when you leave through the bar at the bottom: from then on changes are for the
    // camera in use again. Turning the phone only draws the page anew.
    val activity = androidx.activity.compose.LocalActivity.current
    androidx.compose.runtime.DisposableEffect(Unit) {
        onDispose { if (activity?.isChangingConfigurations != true) vm.cancelAddCamera() }
    }
    val draft by vm.draft.collectAsStateWithLifecycle()
    var name by rememberSaveable { mutableStateOf("") }
    var ssid by rememberSaveable { mutableStateOf("") }
    var password by rememberSaveable { mutableStateOf("") }
    var scanning by remember { mutableStateOf(false) }
    if (scanning) io.github.kylian1999.shutterbridge.qr.QrScanDialog(
        onResult = { d ->
            scanning = false
            ssid = d.ssid; password = d.password
            if (name.isBlank()) d.model?.let { name = it }
        },
        onDismiss = { scanning = false },
    )
    val cancel = { vm.cancelAddCamera(); onDone() }
    androidx.activity.compose.BackHandler(onBack = cancel)
    val paired = draft?.paired == true
    val wifiOk = ssid.isNotBlank() && password.length >= 8
    val card = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh)

    Page(tr(R.string.add_title), cancel) {
        Text(tr(R.string.add_intro), color = Muted, fontSize = 14.sp)

        Card(colors = card) {
            Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(tr(R.string.add_step_name), style = MaterialTheme.typography.titleMedium)
                OutlinedTextField(name, { name = it }, singleLine = true, modifier = Modifier.fillMaxWidth(),
                    label = { Text(tr(R.string.cameras_name)) }, placeholder = { Text(tr(R.string.cameras_name_hint)) })
            }
        }

        Text(tr(R.string.add_step_bluetooth), style = MaterialTheme.typography.titleMedium)
        CameraLinkCard(vm, draft)

        Card(colors = card) {
            Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(tr(R.string.add_step_wifi), style = MaterialTheme.typography.titleMedium)
                Text(tr(R.string.add_wifi_why), color = Muted, fontSize = 13.sp)
                Step(1, tr(R.string.wifi_step1))
                Step(2, tr(R.string.wifi_step2))
                OutlinedButton(onClick = { scanning = true }, modifier = Modifier.fillMaxWidth()) {
                    Icon(Icons.Outlined.QrCodeScanner, null)
                    Spacer(Modifier.width(8.dp))
                    Text(tr(R.string.qr_scan))
                }
                OutlinedTextField(ssid, { ssid = it }, singleLine = true, modifier = Modifier.fillMaxWidth(),
                    label = { Text(tr(R.string.wifi_ssid)) })
                OutlinedTextField(password, { password = it }, singleLine = true, modifier = Modifier.fillMaxWidth(),
                    label = { Text(tr(R.string.wifi_password)) })
            }
        }

        Button(
            onClick = { if (vm.finishAddCamera(name, if (wifiOk) ssid else "", if (wifiOk) password else "")) onDone() },
            enabled = paired || wifiOk,
            modifier = Modifier.fillMaxWidth(),
        ) { Text(tr(R.string.add_save)) }
        if (!paired && !wifiOk) Text(tr(R.string.add_need_one), color = Muted, fontSize = 13.sp)
        TextButton(onClick = cancel, modifier = Modifier.fillMaxWidth()) { Text(tr(R.string.action_cancel)) }
    }
}

// ---------- Camera report ----------

@Composable
fun ReportPage(onBack: () -> Unit) {
    val context = LocalContext.current
    val channels = remember { Diagnostics.channels(context) }
    val hasAny = channels.values.any { it }
    val report = remember { if (hasAny) Diagnostics.report(context) else "" }
    var showReport by remember { mutableStateOf(false) }

    Page(tr(R.string.report_title), onBack) {
        Text(tr(R.string.report_why), color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 14.sp)

        ReportStep(1, tr(R.string.report_step1_title), tr(R.string.report_step1)) {
            val labels = mapOf(
                "usb" to R.string.report_channel_usb, "wifi-import" to R.string.report_channel_wifi_import,
                "wifi-remote" to R.string.report_channel_wifi_remote, "bluetooth" to R.string.report_channel_bluetooth,
            )
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                channels.forEach { (key, done) ->
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(if (done) Icons.Filled.CheckCircle else Icons.Outlined.Circle, null,
                            tint = if (done) Ok else Muted, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(8.dp))
                        Text(tr(labels.getValue(key)), fontSize = 14.sp, color = if (done) MaterialTheme.colorScheme.onSurface else Muted)
                    }
                }
            }
        }

        ReportStep(2, tr(R.string.report_step2_title), tr(R.string.report_step2)) {
            if (!hasAny) {
                Text(tr(R.string.settings_report_empty), color = MaterialTheme.colorScheme.error, fontSize = 13.sp)
            } else {
                OutlinedButton(onClick = { showReport = !showReport }) { Text(tr(if (showReport) R.string.report_hide else R.string.report_show)) }
                if (showReport) Box(
                    Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(MaterialTheme.colorScheme.surfaceContainerHighest)
                        .horizontalScroll(rememberScrollState()).padding(12.dp),
                ) { Text(report, fontFamily = FontFamily.Monospace, fontSize = 11.sp, lineHeight = 15.sp) }
                Text(tr(R.string.report_privacy), color = Muted, fontSize = 12.sp)
            }
        }

        ReportStep(3, tr(R.string.report_step3_title), tr(R.string.report_step3)) {
            Button(onClick = { sendOnGitHub(context, report) }, enabled = hasAny, modifier = Modifier.fillMaxWidth()) {
                Icon(Icons.AutoMirrored.Outlined.OpenInNew, null)
                Spacer(Modifier.width(8.dp))
                Text(tr(R.string.report_open_github))
            }
            Text("github.com/kylian1999/shutterbuddy/issues", color = Muted, fontSize = 12.sp)
            HorizontalDivider(Modifier.padding(vertical = 4.dp))
            OutlinedButton(onClick = { Diagnostics.share(context) }, enabled = hasAny, modifier = Modifier.fillMaxWidth()) {
                Icon(Icons.Outlined.Share, null)
                Spacer(Modifier.width(8.dp))
                Text(tr(R.string.report_other))
            }
            Text(tr(R.string.report_other_sub), color = Muted, fontSize = 12.sp)
        }
    }
}

@Composable
private fun ReportStep(n: Int, title: String, text: String, content: @Composable () -> Unit) {
    Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh)) {
        Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(28.dp).clip(CircleShape).background(Accent), contentAlignment = Alignment.Center) {
                    Text("$n", color = MaterialTheme.colorScheme.onPrimary, fontWeight = FontWeight.Bold, fontSize = 14.sp)
                }
                Spacer(Modifier.width(12.dp))
                Text(title, style = MaterialTheme.typography.titleMedium)
            }
            Text(text, color = Muted, fontSize = 14.sp)
            content()
        }
    }
}

/** Copies the report, then opens the GitHub form, filled in as far as the address allows. */
private fun sendOnGitHub(context: Context, report: String) {
    context.getSystemService(ClipboardManager::class.java)
        ?.setPrimaryClip(ClipData.newPlainText("ShutterBuddy camera report", report))
    val fits = Diagnostics.fitsInUrl(context)
    Toast.makeText(context, tr(if (fits) R.string.report_copied_filled else R.string.report_copied), Toast.LENGTH_LONG).show()
    openUrl(context, Diagnostics.issueUrl(context, withReport = fits))
}

internal fun openUrl(context: Context, url: String) {
    runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
}

// ---------- About and credits ----------

/** Libraries in the app, with their licenses. */
private val libraries = listOf(
    "Jetpack Compose, AndroidX, Glance" to "Apache License 2.0 · Google",
    "Kotlin, kotlinx.coroutines" to "Apache License 2.0 · JetBrains",
    "osmdroid" to "Apache License 2.0 · osmdroid contributors",
    "Material Symbols / Icons" to "Apache License 2.0 · Google",
)

@Composable
fun CreditsPage(onBack: () -> Unit) {
    val context = LocalContext.current
    Page(tr(R.string.settings_credits), onBack) {
        Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh)) {
            Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("ShutterBuddy", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                Text(tr(R.string.credits_version, appVersion(context)), color = Muted, fontSize = 13.sp)
                Text(tr(R.string.credits_intro), color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 14.sp)
            }
        }
        CreditCard(tr(R.string.credits_data)) {
            Text(tr(R.string.credits_osm), color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 14.sp)
            TextButton(onClick = { openUrl(context, "https://www.openstreetmap.org/copyright") }) {
                Text(tr(R.string.credits_osm_link))
            }
        }
        CreditCard(tr(R.string.credits_fonts_title)) {
            Text(tr(R.string.credits_fonts), color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 14.sp)
        }
        CreditCard(tr(R.string.credits_libs)) {
            libraries.forEachIndexed { i, (name, license) ->
                if (i > 0) HorizontalDivider()
                Column(Modifier.padding(vertical = 6.dp)) {
                    Text(name, fontSize = 14.sp)
                    Text(license, color = Muted, fontSize = 12.sp)
                }
            }
        }
        CreditCard(tr(R.string.credits_protocol_title)) {
            Text(tr(R.string.credits_protocol), fontSize = 14.sp)
        }
        CreditCard(tr(R.string.credits_source)) {
            TextButton(onClick = { openUrl(context, Diagnostics.REPO_URL) }) { Text("github.com/kylian1999/shutterbuddy") }
            Text(tr(R.string.credits_trademark), color = Muted, fontSize = 12.sp)
        }
    }
}

@Composable
private fun CreditCard(title: String, content: @Composable () -> Unit) {
    Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh)) {
        Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(title.uppercase(), color = Accent, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
            content()
        }
    }
}

fun appVersion(context: Context): String =
    runCatching { context.packageManager.getPackageInfo(context.packageName, 0).versionName }.getOrNull() ?: "?"

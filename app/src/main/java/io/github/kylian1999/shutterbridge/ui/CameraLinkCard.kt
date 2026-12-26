package io.github.kylian1999.shutterbridge.ui

import androidx.compose.ui.platform.LocalContext
import io.github.kylian1999.shutterbridge.geo.CameraPresence
import android.os.Build
import androidx.activity.result.IntentSenderRequest
import io.github.kylian1999.shutterbridge.data.CameraProfile
import io.github.kylian1999.shutterbridge.tr
import io.github.kylian1999.shutterbridge.R
import android.Manifest
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Bluetooth
import androidx.compose.material.icons.outlined.BluetoothConnected
import androidx.compose.material.icons.outlined.PhotoCamera
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.kylian1999.shutterbridge.geo.CameraLink
import io.github.kylian1999.shutterbridge.geo.CameraPairing
import io.github.kylian1999.shutterbridge.geo.LinkState

/** Pairing and the switch for sending the phone's location to the camera over Bluetooth. */
@Composable
fun CameraLinkCard(vm: AppViewModel, camera: CameraProfile?) {
    val s = camera ?: CameraProfile("")
    val pairing by vm.pairing.state.collectAsStateWithLifecycle()
    val current by CameraLink.state.collectAsStateWithLifecycle()
    // The link that is running may be another camera's: the one in use, while a new one is added.
    val link = if (CameraLink.current?.address.equals(s.bleAddress, ignoreCase = true)) current else LinkState.Off
    var denied by remember { mutableStateOf(false) }
    var action by remember { mutableStateOf<() -> Unit>({}) }

    val permissions = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { result ->
        denied = result.values.any { !it }
        if (!denied) action()
    }
    fun withPermissions(then: () -> Unit) {
        action = then
        permissions.launch(CameraLink.permissions() + arrayOf(
            Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.POST_NOTIFICATIONS,
        ))
    }

    Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh)) {
        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                IconBadge(if (link is LinkState.Connected) Icons.Outlined.BluetoothConnected else Icons.Outlined.Bluetooth, Accent)
                Spacer(Modifier.width(14.dp))
                Column(Modifier.weight(1f)) {
                    Text(tr(R.string.link_title), style = MaterialTheme.typography.titleMedium)
                    Text(tr(R.string.link_sub), color = Muted, fontSize = 13.sp)
                }
            }

            if (s.bleAddress.isBlank()) {
                Text(
                    tr(R.string.link_intro),
                    color = Muted, fontSize = 14.sp,
                )
                Step(1, tr(R.string.link_step1))
                Step(2, tr(R.string.link_step2))
                Step(3, tr(R.string.link_step3))
                PairingArea(vm, pairing, onSearch = { withPermissions { vm.pairing.search() } })
            } else {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(tr(R.string.link_send_to, s.bleName.ifBlank { tr(R.string.camera_generic) }))
                        Text(linkText(link, s.locationToCamera), color = Muted, fontSize = 13.sp)
                    }
                    Spacer(Modifier.width(12.dp))
                    Switch(checked = s.locationToCamera, onCheckedChange = { on ->
                        if (on) withPermissions { vm.setLocationToCamera(true) } else vm.setLocationToCamera(false)
                    })
                }
                if (s.locationToCamera) Text(
                    tr(R.string.link_background),
                    color = Muted, fontSize = 13.sp,
                )
                HorizontalDivider()
                AutoStartArea(vm, s)
                HorizontalDivider()
                TextButton(onClick = vm::forgetCamera) { Text(tr(R.string.link_forget)) }
            }
            if (denied) Text(
                tr(R.string.link_denied),
                color = MaterialTheme.colorScheme.error, fontSize = 13.sp,
            )
        }
    }
}

@Composable
private fun PairingArea(vm: AppViewModel, state: CameraPairing.State, onSearch: () -> Unit) {
    when (state) {
        CameraPairing.State.Idle -> Button(onClick = onSearch, modifier = Modifier.fillMaxWidth()) {
            Icon(Icons.Outlined.Bluetooth, null); Spacer(Modifier.width(8.dp)); Text(tr(R.string.link_find))
        }
        is CameraPairing.State.Searching -> Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                Spacer(Modifier.width(10.dp))
                Text(tr(if (state.found.isEmpty()) R.string.link_searching else R.string.link_tap_camera), fontSize = 14.sp)
            }
            state.found.forEach { cam ->
                Row(
                    Modifier.fillMaxWidth().clickable { vm.pairCamera(cam) }.padding(vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(Icons.Outlined.PhotoCamera, null, tint = Accent)
                    Spacer(Modifier.width(12.dp))
                    Column {
                        Text(cam.name)
                        Text(if (cam.pairingMode) tr(R.string.link_ready_to_pair) else cam.address, color = Muted, fontSize = 12.sp)
                    }
                }
            }
            TextButton(onClick = vm.pairing::reset) { Text(tr(R.string.action_stop)) }
        }
        is CameraPairing.State.Pairing -> Row(verticalAlignment = Alignment.CenterVertically) {
            CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
            Spacer(Modifier.width(10.dp))
            Text(tr(R.string.link_pairing, state.camera.name), fontSize = 14.sp)
        }
        is CameraPairing.State.Paired -> Text(tr(R.string.link_paired, state.camera.name), color = Accent)
        is CameraPairing.State.Failed -> Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(state.message, color = MaterialTheme.colorScheme.error, fontSize = 14.sp)
            OutlinedButton(onClick = onSearch) { Text(tr(R.string.link_search_again)) }
        }
    }
}

private fun linkText(link: LinkState, on: Boolean): String = when {
    !on -> tr(R.string.state_off)
    else -> when (link) {
        LinkState.Off -> tr(R.string.link_off_until_route)
        LinkState.Waiting -> tr(R.string.link_waiting)
        LinkState.Connecting -> tr(R.string.link_connecting)
        is LinkState.Connected -> when {
            link.linkOnCamera == false -> tr(R.string.link_camera_setting_off)
            link.lastSent > 0 -> tr(R.string.link_last_sent, formatTime(link.lastSent), link.sent)
            else -> tr(R.string.link_wait_gps)
        }
        is LinkState.Problem -> link.message
    }
}


/** "Camera on = app active": set up once, then a switch; plus background location for it. */
@Composable
private fun AutoStartArea(vm: AppViewModel, s: CameraProfile) {
    val settings by vm.settings.state.collectAsStateWithLifecycle()
    val context = LocalContext.current
    if (!CameraPresence.supported) {
        Text(tr(R.string.auto_unsupported), color = Muted, fontSize = 13.sp)
        return
    }
    var setUp by remember(s.bleAddress) { mutableStateOf(CameraPresence.isSetUp(context, s.bleAddress)) }
    var failed by remember { mutableStateOf(false) }
    val dialog = rememberLauncherForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { }
    if (!setUp) {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(tr(R.string.auto_title))
            Text(tr(R.string.auto_setup_sub), color = Muted, fontSize = 13.sp)
            OutlinedButton(onClick = {
                failed = false
                vm.setUpCameraPresence({ sender -> dialog.launch(IntentSenderRequest.Builder(sender).build()) }) { ok ->
                    setUp = ok
                    failed = !ok
                }
            }) { Text(tr(R.string.auto_setup)) }
            if (failed) Text(tr(R.string.auto_failed), color = MaterialTheme.colorScheme.error, fontSize = 13.sp)
        }
        return
    }
    Row(verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(tr(R.string.auto_title))
            Text(tr(R.string.auto_sub), color = Muted, fontSize = 13.sp)
        }
        Spacer(Modifier.width(12.dp))
        Switch(checked = settings.autoStart, onCheckedChange = vm::setAutoStart)
    }
    // Sending location after a background start needs "Allow all the time".
    if (settings.autoStart && s.locationToCamera && Build.VERSION.SDK_INT >= 29) {
        var granted by remember { mutableStateOf(hasBackgroundLocation(context)) }
        val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted = it || hasBackgroundLocation(context) }
        if (!granted) Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(tr(R.string.auto_bg_location), color = Muted, fontSize = 13.sp)
            OutlinedButton(onClick = { ask.launch(Manifest.permission.ACCESS_BACKGROUND_LOCATION) }) {
                Text(tr(R.string.auto_bg_location_allow))
            }
        }
    }
}

private fun hasBackgroundLocation(context: android.content.Context): Boolean =
    androidx.core.content.ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_BACKGROUND_LOCATION) ==
        android.content.pm.PackageManager.PERMISSION_GRANTED

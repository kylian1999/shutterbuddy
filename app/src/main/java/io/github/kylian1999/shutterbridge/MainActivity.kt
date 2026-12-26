package io.github.kylian1999.shutterbridge

import android.content.Intent
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.LocationOn
import androidx.compose.material.icons.outlined.Map
import androidx.compose.material.icons.outlined.PhotoCamera
import androidx.compose.material.icons.outlined.Home
import androidx.compose.material.icons.outlined.SettingsRemote
import androidx.activity.compose.BackHandler
import io.github.kylian1999.shutterbridge.ui.HomeScreen
import io.github.kylian1999.shutterbridge.ui.RemoteScreen
import io.github.kylian1999.shutterbridge.ui.TAB_HOME
import io.github.kylian1999.shutterbridge.ui.TAB_IMPORT
import io.github.kylian1999.shutterbridge.ui.TAB_LOCATION
import io.github.kylian1999.shutterbridge.ui.TAB_MAP
import io.github.kylian1999.shutterbridge.ui.TAB_REMOTE
import io.github.kylian1999.shutterbridge.ui.TAB_SETTINGS
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.core.content.IntentCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.kylian1999.shutterbridge.ui.AppTheme
import io.github.kylian1999.shutterbridge.ui.AppViewModel
import io.github.kylian1999.shutterbridge.ui.CameraScreen
import io.github.kylian1999.shutterbridge.ui.ImportDialog
import io.github.kylian1999.shutterbridge.ui.ImportState
import io.github.kylian1999.shutterbridge.ui.LocationScreen
import io.github.kylian1999.shutterbridge.ui.MapScreen
import io.github.kylian1999.shutterbridge.ui.SettingsScreen

class MainActivity : ComponentActivity() {
    private val vm: AppViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        handleUsbIntent(intent)
        setContent {
            val prefs by vm.settings.state.collectAsStateWithLifecycle()
            val theme = remember(prefs.theme, prefs.accent) {
                io.github.kylian1999.shutterbridge.ui.sbTheme(io.github.kylian1999.shutterbridge.ui.ThemeId.of(prefs.theme), prefs.accent)
            }
            // Light themes need dark status bar icons.
            LaunchedEffect(theme.id.dark) {
                val clear = android.graphics.Color.TRANSPARENT
                val style = if (theme.id.dark) androidx.activity.SystemBarStyle.dark(clear) else androidx.activity.SystemBarStyle.light(clear, clear)
                enableEdgeToEdge(statusBarStyle = style, navigationBarStyle = style)
            }
            // A newer version on GitHub? Asked only while the app is open, at most once a day.
            LaunchedEffect(prefs.updateCheck) {
                if (prefs.updateCheck) io.github.kylian1999.shutterbridge.data.UpdateCheck.checkIfDue(applicationContext)
            }
            // Why a tap did nothing, for instance switching cameras during an import.
            val notice by vm.notice.collectAsStateWithLifecycle()
            LaunchedEffect(notice) {
                notice?.let { Toast.makeText(applicationContext, it, Toast.LENGTH_LONG).show(); vm.noticeShown() }
            }
            AppTheme(theme) {
                var tab by rememberSaveable { mutableIntStateOf(TAB_HOME) }
                // A camera plugged in over USB opens the import screen.
                val cameraState by vm.cameraState.collectAsStateWithLifecycle()
                val usbReading = (cameraState as? io.github.kylian1999.shutterbridge.ui.CameraState.Reading)?.viaWifi == false
                LaunchedEffect(usbReading) { if (usbReading) tab = TAB_IMPORT }
                Scaffold(
                    containerColor = MaterialTheme.colorScheme.background,
                    bottomBar = {
                        NavigationBar(containerColor = MaterialTheme.colorScheme.surfaceContainer) {
                            listOf(
                                Triple(tr(R.string.tab_home), Icons.Outlined.Home, TAB_HOME),
                                Triple(tr(R.string.tab_import), Icons.Outlined.PhotoCamera, TAB_IMPORT),
                                Triple(tr(R.string.tab_remote), Icons.Outlined.SettingsRemote, TAB_REMOTE),
                                Triple(tr(R.string.tab_map), Icons.Outlined.Map, TAB_MAP),
                            ).forEach { (label, icon, i) ->
                                NavigationBarItem(
                                    selected = tab == i, onClick = { tab = i },
                                    icon = { Icon(icon, null) }, label = { Text(label) },
                                )
                            }
                        }
                    },
                ) { padding ->
                    Box(Modifier.fillMaxSize().padding(padding)) {
                        // Declared before the screens, so a screen's own back handling (settings pages) wins.
                        BackHandler(enabled = tab != TAB_HOME) { tab = if (tab == TAB_LOCATION) TAB_SETTINGS else TAB_HOME }
                        when (tab) {
                            TAB_HOME -> HomeScreen(vm) { tab = it }
                            TAB_IMPORT -> CameraScreen(vm)
                            TAB_REMOTE -> RemoteScreen(vm)
                            TAB_MAP -> MapScreen(vm)
                            TAB_LOCATION -> LocationScreen(vm) { tab = TAB_SETTINGS }
                            else -> SettingsScreen(vm) { tab = TAB_LOCATION }
                        }
                    }
                    ImportDialog(vm)
                    io.github.kylian1999.shutterbridge.ui.UpdateDialog()
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleUsbIntent(intent)
    }

    private fun handleUsbIntent(intent: Intent?) {
        if (intent?.action != UsbManager.ACTION_USB_DEVICE_ATTACHED) return
        IntentCompat.getParcelableExtra(intent, UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
            ?.let { vm.onDeviceAttached(it) }
    }
}

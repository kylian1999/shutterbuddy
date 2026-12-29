package io.github.kylian1999.shutterbridge.ui

import android.Manifest
import android.content.pm.PackageManager
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.ContextCompat
import io.github.kylian1999.shutterbridge.R
import io.github.kylian1999.shutterbridge.tr

/**
 * What a route switch does, wherever it is: without permission for the location Android refuses
 * the whole route, so ask for it first. [onDenied] hears whether that was refused; by default a
 * short message says so.
 */
@Composable
internal fun rememberRouteSwitch(vm: AppViewModel, onDenied: ((Boolean) -> Unit)? = null): (Boolean) -> Unit {
    val context = LocalContext.current
    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { result ->
        val ok = result[Manifest.permission.ACCESS_FINE_LOCATION] == true || result[Manifest.permission.ACCESS_COARSE_LOCATION] == true
        when {
            onDenied != null -> onDenied(!ok)
            !ok -> Toast.makeText(context, tr(R.string.route_denied), Toast.LENGTH_LONG).show()
        }
        if (ok) vm.setTracking(true)
    }
    return { on ->
        val granted = ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        if (!on || granted) vm.setTracking(on)
        else ask.launch(arrayOf(
            Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION, Manifest.permission.POST_NOTIFICATIONS,
        ))
    }
}

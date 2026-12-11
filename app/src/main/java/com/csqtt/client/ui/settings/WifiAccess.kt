package com.csqtt.client.ui.settings

import android.Manifest
import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.IntentFilter
import android.location.LocationManager
import android.os.SystemClock
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.net.toUri
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.csqtt.client.R
import com.csqtt.client.TunnelService
import com.csqtt.client.hasFineLocation
import com.csqtt.client.locationEnabled

/*
 * Precise location for a Wi-Fi's name (B5f2's, moved here from classic's Wi-Fi controls by P3 B6a-2): «Главная»'s line
 * «Автопауза не действует: имя сети Wi-Fi неизвестно» and the Wi-Fi sheet ask through it.
 */

/** What Android needs before it gives a Wi-Fi's name, and the one action that fixes what is missing. */
internal class WifiNameAccess(
    val fine: Boolean,
    val locationOn: Boolean,
    val fixLabel: String?,
    val fix: () -> Unit,
    /** Android's request, when it may still ask (a rule that needs the name was just chosen). */
    val request: () -> Unit,
) {
    val ok: Boolean get() = fine && locationOn
}

/**
 * Re-read on every return to the screen (a grant, the location settings) and on every location switch while shown (the
 * quick settings leave the app resumed). The fix: Android's request for precise location; once Android refuses to ask
 * again, the app's settings; with the permission but location off, its settings.
 */
@Composable
internal fun rememberWifiNameAccess(): WifiNameAccess {
    val context = LocalContext.current
    var fine by remember { mutableStateOf(hasFineLocation(context)) }
    var locationOn by remember { mutableStateOf(locationEnabled(context)) }
    var deniedForGood by rememberSaveable { mutableStateOf(false) }
    // when the request went out, whether Android showed its rationale before it (review F5), and whether the fix button
    // asked (a pick in the dropdown never opens the settings: review N2)
    var askedAt by rememberSaveable { mutableLongStateOf(0L) }
    var rationaleBefore by rememberSaveable { mutableStateOf(false) }
    var askedByButton by rememberSaveable { mutableStateOf(false) }
    // refusals in a row from the button with no rationale before or after (review N4)
    var silentRefusals by rememberSaveable { mutableIntStateOf(0) }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            fine = hasFineLocation(context)
            locationOn = locationEnabled(context)
        }
    }
    // review F4: location switched from the quick settings — the line follows, and the service reads the name again
    DisposableEffect(context) {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(receiverContext: Context, intent: Intent) {
                locationOn = locationEnabled(context)
                TunnelService.onAppInFront(context)
            }
        }
        val registered = runCatching {
            ContextCompat.registerReceiver(
                context, receiver, IntentFilter(LocationManager.MODE_CHANGED_ACTION), ContextCompat.RECEIVER_NOT_EXPORTED,
            )
        }.isSuccess
        onDispose { if (registered) runCatching { context.unregisterReceiver(receiver) } }
    }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { result ->
        fine = hasFineLocation(context)
        if (result[Manifest.permission.ACCESS_FINE_LOCATION] == true) {
            silentRefusals = 0
            return@rememberLauncherForActivityResult
        }
        val activity = context.findActivity() ?: return@rememberLauncherForActivityResult
        val rationaleAfter = ActivityCompat.shouldShowRequestPermissionRationale(activity, Manifest.permission.ACCESS_FINE_LOCATION)
        // Android stops asking after a second refusal: its rationale shown before the request and not after. Refused for
        // good earlier, it shows no dialog and answers at once — then the fix button opens the app's settings instead of
        // a dead tap. With the rationale shown before, Android always shows its dialog, so a fast answer there is a
        // person's. A dialog dismissed with Back changes nothing: Android asks again next time (review F5, N2)
        val noDialog = !rationaleBefore && SystemClock.elapsedRealtime() - askedAt < NO_DIALOG_ANSWER_MS
        // a slow phone answers a refusal with no dialog later than the timer: two such answers in a row from the button
        // mean the same (two dialogs dismissed with Back do too, and the settings are a way to grant as well) (review N4)
        if (askedByButton) silentRefusals = if (!rationaleBefore && !rationaleAfter) silentRefusals + 1 else 0
        val silentTwice = askedByButton && silentRefusals >= 2
        if (!rationaleAfter && (rationaleBefore || noDialog || silentTwice)) {
            deniedForGood = true
            if ((noDialog || silentTwice) && askedByButton) openAppSettings(context)
        }
    }
    val ask = { byButton: Boolean ->
        rationaleBefore = context.findActivity()
            ?.let { ActivityCompat.shouldShowRequestPermissionRationale(it, Manifest.permission.ACCESS_FINE_LOCATION) } == true
        askedByButton = byButton
        askedAt = SystemClock.elapsedRealtime()
        launcher.launch(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION))
    }
    val allow = stringResource(R.string.wifi_location_allow)
    val turnOn = stringResource(R.string.wifi_location_turn_on)
    return when {
        !fine -> WifiNameAccess(
            fine = false,
            locationOn = locationOn,
            fixLabel = allow,
            fix = { if (deniedForGood) openAppSettings(context) else ask(true) },
            request = { if (!deniedForGood) ask(false) },
        )
        !locationOn -> WifiNameAccess(
            fine = true,
            locationOn = false,
            fixLabel = turnOn,
            fix = { runCatching { context.startActivity(Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS)) } },
            request = {},
        )
        else -> WifiNameAccess(fine = true, locationOn = true, fixLabel = null, fix = {}, request = {})
    }
}

// no person answers Android's dialog this fast: an answer sooner means none was shown
private const val NO_DIALOG_ANSWER_MS = 300L

private fun openAppSettings(context: Context) {
    runCatching {
        context.startActivity(
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, "package:${context.packageName}".toUri()),
        )
    }
}

private tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}

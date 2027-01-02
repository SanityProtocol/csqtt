package com.csqtt.client.ui.shell

import com.csqtt.client.ui.settings.modeText
import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.VpnService
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.core.content.ContextCompat
import com.csqtt.client.AppOwners
import com.csqtt.client.ProfileScope
import com.csqtt.client.ProxyMode
import com.csqtt.client.R
import com.csqtt.client.SettingsStore
import com.csqtt.client.ShareManager
import com.csqtt.client.TunnelManager
import com.csqtt.client.TunnelStart
import com.csqtt.client.connectionStore
import com.csqtt.client.pickProfile
import com.csqtt.client.reconnectRun
import com.csqtt.client.startBlocker
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * The app's one VPN start (§0 item 26, change 1; P3 §1.9): Android's notification permission, asked by Android itself,
 * then the VPN consent, then the connection's service. The C of «Главная» and a server card's «Подключиться» both start
 * here, in the shell — a first start from «Сервер», a new user's with no VPN consent yet, asks for it as the C's does.
 * [forget]: a stop drops a start that still waits for the consent's answer. [reconnect]: «Переподключить» — a run of «Только
 * прокси» that goes over to the VPN asks for it first, and keeps running if the answer is no.
 */
internal class VpnStart(val start: () -> Unit, val forget: () -> Unit, val reconnect: () -> Unit)

/** What waits for the answer to Android's VPN question. */
private enum class AfterConsent { Start, Reconnect }

internal val LocalVpnStart = staticCompositionLocalOf<VpnStart> { error("the VPN start is the shell's") }

/**
 * Android's VPN question, or null when the app may run a VPN already (VpnService.prepare); an instrumented test puts its
 * own here: a phone that once ran this app's VPN is never asked again, and the question could not be shown to it.
 */
@Volatile
internal var vpnConsent: (Context) -> Intent? = { VpnService.prepare(it) }

@Composable
internal fun rememberVpnStart(): VpnStart {
    val context = LocalContext.current.applicationContext
    val messages = LocalOwners.current.messages
    // what a start starts is the connection, whichever profile «Туннель» is showing (card p3-list-notes)
    val store = remember(context) { connectionStore(context) }
    val fillSettings = stringResource(R.string.home_fill_settings)
    val startRefused = modeText(R.string.home_start_refused, R.string.proxy_home_start_refused)
    val vpnDenied = stringResource(R.string.home_vpn_denied)
    // a start asked for before the VPN question is still wanted when the screen was made again while Android asked (U4)
    val afterConsent = rememberSaveable { mutableStateOf<AfterConsent?>(null) }

    // on the app's scope: a start asked for goes out even if the screen goes the same moment (§4.2 rule 8)
    val startService = remember(store, fillSettings, startRefused) {
        {
            TunnelManager.scope.launch(Dispatchers.Main) {
                when (TunnelStart.start(context, store)) {
                    TunnelStart.Result.Started -> Unit
                    TunnelStart.Result.NothingToStart -> messages.show(fillSettings)
                    TunnelStart.Result.Refused -> messages.show(startRefused)
                }
            }
            Unit
        }
    }
    val goOn = remember(startService) {
        { after: AfterConsent -> if (after == AfterConsent.Start) startService() else reconnectRun(context) }
    }
    val consentAsk = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        afterConsent.value?.let { after ->
            afterConsent.value = null
            TunnelManager.scope.launch(Dispatchers.Main) {
                ShareManager.vpnMayBeAsked()
                if (vpnConsent(context) == null) goOn(after) else messages.show(vpnDenied)
            }
        }
    }
    val askVpnAnd = remember(consentAsk, goOn) {
        { after: AfterConsent ->
            TunnelManager.scope.launch(Dispatchers.Main) {
                // a VPN run that reconnects holds the VPN already
                val holds = after == AfterConsent.Reconnect && !TunnelManager.proxyRun
                ShareManager.vpnMayBeAsked()
                val consent = if (holds) null else ProxyMode.vpnQuestion(store.proxyMode.first()) { vpnConsent(context) }
                if (consent == null) {
                    goOn(after)
                } else {
                    afterConsent.value = after
                    // the screen may have gone while the mode was read: then nobody is there to be asked
                    runCatching { consentAsk.launch(consent) }.onFailure { afterConsent.value = null }
                }
            }
            Unit
        }
    }
    // whatever the answer, the start goes on: refused, the screen says what is lost
    val notificationsAsk = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { askVpnAnd(AfterConsent.Start) }
    return remember(askVpnAnd, notificationsAsk) {
        VpnStart(
            start = {
                val missing = Build.VERSION.SDK_INT >= 33 &&
                    ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
                if (missing) notificationsAsk.launch(Manifest.permission.POST_NOTIFICATIONS) else askVpnAnd(AfterConsent.Start)
            },
            forget = { afterConsent.value = null },
            reconnect = { askVpnAnd(AfterConsent.Reconnect) },
        )
    }
}

/** How long a start waits for a stop still under way and its short wait to end (Home's C refuses a start until then). */
internal const val STOP_WAIT_MS = 5_000L

/**
 * «Подключиться» of a server whose profile is on the phone, and the end of one whose read-back made it (§0 item 26,
 * change 1): [profile] becomes the connection and the VPN runs on it, in one tap. A start its settings would refuse
 * picks nothing — the message says so, «Открыть» shows what it lacks, as for a pick that would end a tunnel
 * ([pickOrSay]); a tunnel that runs moves onto it with the pick ([pickProfile]); one that is off starts by the app's
 * one start ([vpn]), once a stop still under way and its short wait are over.
 */
internal suspend fun connectTo(context: Context, nav: NavModel, owners: AppOwners, store: SettingsStore, profile: Int, vpn: VpnStart) {
    SettingsStore(context, ProfileScope.Fixed(profile)).startBlocker()?.let { blocker ->
        TunnelStart.logPickBlocked(blocker)
        sayPickRefused(context, nav, owners, store, profile)
        return
    }
    pickProfile(context, store, profile)
    if (TunnelManager.currentConnectionState().powerIsOn) return
    withTimeoutOrNull(STOP_WAIT_MS) {
        TunnelManager.stopping.first { !it }
        TunnelManager.cooldownActive.first { !it }
    } ?: return
    vpn.start()
}

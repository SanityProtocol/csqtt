package com.csqtt.client.ui.share

import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import com.csqtt.client.CableLook
import com.csqtt.client.R
import com.csqtt.client.ShareManager
import com.csqtt.client.ShareNews
import com.csqtt.client.SharePages
import com.csqtt.client.ShareState
import com.csqtt.client.ShareWord
import com.csqtt.client.TunnelManager
import com.csqtt.client.Told
import com.csqtt.client.ui.components.Btn
import com.csqtt.client.ui.components.BtnKind
import com.csqtt.client.ui.components.DialogFrame
import com.csqtt.client.ui.components.TextBtn
import com.csqtt.client.ui.design.Csq
import com.csqtt.client.ui.design.Type
import com.csqtt.client.ui.shell.LocalNav
import com.csqtt.client.ui.shell.LocalOwners
import com.csqtt.client.ui.shell.LocalStore
import com.csqtt.client.ui.shell.Routes
import com.csqtt.client.ui.shell.Tab
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/** The questions of «Раздать VPN», by the route's argument. */
internal object ShareAsk {
    const val BY_HAND = "by-hand"
    /** The same without the helper, which any phone may end. */
    const val ALONE = "alone"

    /** [ALONE], of a hotspot that is on and goes past the VPN. */
    const val STRAYED = "strayed"
    const val NOT_ALLOWED = "not-allowed"
    const val WIFI = "wifi"
    /** The hotspot stayed on past the sharing's end: its devices have no internet. */
    const val LEFT = "left"
    /** It stayed on without csqtt: they go past the VPN. */
    const val PAST = "past"
    /** A computer at the cable goes past the VPN. */
    const val CABLE = "cable"
    /** csqtt took it out of what the phone shares, and it did not come back. */
    const val CABLE_LOST = "cable-lost"
    /** The feature was switched off. */
    const val OFF = "off"

    /** [OFF], where the phone does not say whether USB debugging is still on. */
    const val OFF_UNSEEN = "off-unseen"

    /** What is said of USB debugging once the sharing is off for good; null: it is off as well. */
    fun off(usbDebugging: Told): String? = when (usbDebugging) {
        Told.On -> OFF
        Told.Unknown -> OFF_UNSEEN
        Told.Off -> null
    }
}

/** Says each change of a sharing once, while the app is in front; composed at the root, beside the shell. */
@Composable
internal fun ShareWords() {
    if (!ShareManager.supported) return
    val nav = LocalNav.current
    val store = LocalStore.current
    val messages = LocalOwners.current.messages
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle

    fun say(word: ShareWord) {
        fun text(id: Int) = context.getString(id)
        fun failed(id: Int) = messages.show(text(id), text(R.string.share_more)) { nav.select(Tab.Logs) }
        when (word) {
            ShareWord.Shared -> messages.show(text(R.string.share_said_on), text(R.string.share_adjust)) { nav.open(Routes.share()) }
            ShareWord.ByHand -> nav.open(Routes.shareAsk(ShareAsk.BY_HAND))
            ShareWord.ByHandAlone -> nav.open(Routes.shareAsk(ShareAsk.ALONE))
            ShareWord.Idle -> messages.show(text(R.string.share_said_idle))
            ShareWord.HotspotOff -> messages.show(text(R.string.share_said_hotspot_off))
            ShareWord.NeedsWifi -> nav.open(Routes.shareAsk(ShareAsk.WIFI))
            ShareWord.SetUp -> openShareSetup(nav, anew = false)
            ShareWord.NotStarted -> failed(R.string.share_said_not_started)
            ShareWord.Stopped -> failed(R.string.share_said_stopped)
            ShareWord.CableTaken -> messages.show(text(R.string.share_cable_taken))
            ShareWord.CableLost -> nav.open(Routes.shareAsk(ShareAsk.CABLE_LOST))
            ShareWord.NotAllowed -> {
                // the icon goes with the feature's switch; «Настройки» can bring it back
                TunnelManager.scope.launch { ShareManager.enable(false) }
                nav.closeRoutes(Routes.SHARE_SETUP)
                nav.open(Routes.shareAsk(ShareAsk.NOT_ALLOWED))
            }
            ShareWord.Left, ShareWord.LeftPast -> {
                // the sheet is of a sharing csqtt has a hand on
                nav.closeRoutes(Routes.SHARE)
                nav.open(Routes.shareAsk(if (word == ShareWord.Left) ShareAsk.LEFT else ShareAsk.PAST))
            }
        }
    }

    LaunchedEffect(lifecycle, nav) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            coroutineScope {
                launch { ShareNews.word.collect { word -> if (word != null && ShareNews.take(context, word)) say(word) } }
                // a computer at the cable that csqtt cannot take in: asked once for each
                launch {
                    ShareNews.cable.collectLatest { past ->
                        if (past && !ShareNews.cableSaid) {
                            // another question that is open is answered first
                            snapshotFlow { nav.stack.none { it.route == Routes.SHARE_ASK } }.first { it }
                            ShareNews.cableSaid = true
                            nav.open(Routes.shareAsk(ShareAsk.CABLE))
                        }
                    }
                }
                // a hotspot the user switched on by themselves: said once for each
                launch {
                    combine(ShareNews.outside, store.shareEnabled) { outside, offered -> outside && offered }.collect { outside ->
                        if (outside && !ShareNews.outsideSaid) {
                            ShareNews.outsideSaid = true
                            messages.show(context.getString(R.string.share_outside), context.getString(R.string.share_title)) {
                                ShareNews.ask.value = true
                                nav.select(Tab.Home)
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun ShareAskDialog(topic: String, close: () -> Unit) {
    val nav = LocalNav.current
    val context = LocalContext.current
    val state by ShareManager.state.collectAsStateWithLifecycle()
    val cable by ShareNews.cable.collectAsStateWithLifecycle(initialValue = true)
    val cableLook by ShareManager.cableLook.collectAsStateWithLifecycle(initialValue = CableLook.Off)
    val hotspotIsOff by ShareManager.hotspotIsOff.collectAsStateWithLifecycle(initialValue = false)
    val canStart by ShareManager.canStart.collectAsStateWithLifecycle(initialValue = false)
    val cableText by produceState(R.string.share_cable_again, topic) { if (topic == ShareAsk.CABLE) value = ShareNews.cableText() }
    // the question goes once what it asks about is over: the hotspot was switched on, or off, in the phone's settings
    val over = when (topic) {
        ShareAsk.BY_HAND, ShareAsk.ALONE -> state !is ShareState.ByHand
        ShareAsk.LEFT -> (state as? ShareState.Off)?.left != true
        ShareAsk.PAST -> state !is ShareState.Lost
        ShareAsk.CABLE -> !cable
        ShareAsk.CABLE_LOST -> cableLook != CableLook.Off
        ShareAsk.WIFI -> canStart
        else -> false
    }
    LaunchedEffect(over) { if (over) close() }
    // the hotspot is off, and only its lasting is waited for: nothing is left to ask
    if (over || hotspotIsOff && (topic == ShareAsk.LEFT || topic == ShareAsk.PAST)) return
    ShareAskBody(
        if (topic == ShareAsk.ALONE && (state as? ShareState.ByHand)?.strayed == true) ShareAsk.STRAYED else topic,
        dismiss = {
            // the sharing waits for the hotspot only as long as it is asked for
            if (topic == ShareAsk.BY_HAND || topic == ShareAsk.ALONE) {
                // this window has just said it
                if ((state as? ShareState.ByHand)?.strayed == true) ShareNews.outsideSaid = true
                ShareManager.off()
            }
            close()
            if (topic == ShareAsk.NOT_ALLOWED) ShareAsk.off(ShareManager.usbDebugging)?.let { nav.open(Routes.shareAsk(it)) }
        },
        setting = {
            if (topic == ShareAsk.OFF || topic == ShareAsk.OFF_UNSEEN) {
                close()
                SharePages.debugging(context)
            } else SharePages.openHotspot(context)
        },
        logs = {
            close()
            nav.select(Tab.Logs)
        },
        cableText = cableText,
    )
}

@Composable
internal fun ShareAskBody(topic: String, dismiss: () -> Unit, setting: () -> Unit = {}, logs: () -> Unit = {}, cableText: Int = R.string.share_cable_again) {
    val (title, text) = when (topic) {
        ShareAsk.BY_HAND -> R.string.share_by_hand_title to R.string.share_by_hand_text
        ShareAsk.ALONE -> R.string.share_by_hand_title to R.string.share_alone_text
        ShareAsk.STRAYED -> R.string.share_outside to R.string.share_strayed_text
        ShareAsk.NOT_ALLOWED -> R.string.share_not_allowed_title to R.string.share_not_allowed_text
        ShareAsk.WIFI -> R.string.share_wifi_title to R.string.share_wifi_text
        ShareAsk.LEFT -> R.string.share_left_title to R.string.share_left_text
        ShareAsk.PAST -> R.string.share_past_title to R.string.share_past_text
        ShareAsk.CABLE -> R.string.share_cable_past to cableText
        ShareAsk.CABLE_LOST -> R.string.share_cable_lost to R.string.share_cable_lost_text
        ShareAsk.OFF_UNSEEN -> R.string.share_off_title to R.string.share_off_text_unseen
        else -> R.string.share_off_title to R.string.share_off_text
    }
    DialogFrame(
        stringResource(title), onDismiss = dismiss,
        actions = {
            when (topic) {
                ShareAsk.WIFI -> Unit
                ShareAsk.NOT_ALLOWED -> TextBtn(stringResource(R.string.share_not_allowed_logs), logs)
                ShareAsk.LEFT, ShareAsk.PAST -> TextBtn(stringResource(R.string.share_later), dismiss)
                ShareAsk.BY_HAND, ShareAsk.ALONE, ShareAsk.STRAYED, ShareAsk.CABLE, ShareAsk.CABLE_LOST -> TextBtn(stringResource(R.string.action_cancel), dismiss)
                else -> TextBtn(stringResource(R.string.action_understood), dismiss)
            }
            when (topic) {
                ShareAsk.WIFI, ShareAsk.NOT_ALLOWED -> Btn(stringResource(R.string.action_understood), dismiss, kind = BtnKind.Primary)
                else -> Btn(stringResource(R.string.share_open_setting), setting, kind = BtnKind.Primary)
            }
        },
    ) { Text(stringResource(text), style = Type.body, color = Csq.colors.text) }
}

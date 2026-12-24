package com.csqtt.client.ui.share

import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import com.csqtt.client.R
import com.csqtt.client.ShareManager
import com.csqtt.client.ShareNews
import com.csqtt.client.SharePages
import com.csqtt.client.ShareState
import com.csqtt.client.ShareWord
import com.csqtt.client.TunnelManager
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
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

/** The questions of «Раздать VPN», by the route's argument. */
internal object ShareAsk {
    const val BY_HAND = "by-hand"
    const val NOT_ALLOWED = "not-allowed"
    const val WIFI = "wifi"
    /** The hotspot stayed on without the helper: its devices are in the VPN. */
    const val LEFT = "left"
    /** It stayed on without csqtt too: they go past it. */
    const val PAST = "past"
    /** The feature was switched off. */
    const val OFF = "off"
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
            ShareWord.Idle -> messages.show(text(R.string.share_said_idle))
            ShareWord.HotspotOff -> messages.show(text(R.string.share_said_hotspot_off))
            ShareWord.NeedsWifi -> nav.open(Routes.shareAsk(ShareAsk.WIFI))
            ShareWord.SetUp -> openShareSetup(nav, anew = false)
            ShareWord.NotStarted -> failed(R.string.share_said_not_started)
            ShareWord.Stopped -> failed(R.string.share_said_stopped)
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
    // the question goes once what it asks about is over: the hotspot was switched on, or off, in the phone's settings
    val over = when (topic) {
        ShareAsk.BY_HAND -> state != ShareState.ByHand
        ShareAsk.LEFT -> (state as? ShareState.Lost)?.past != false
        ShareAsk.PAST -> (state as? ShareState.Lost)?.past != true
        else -> false
    }
    LaunchedEffect(over) { if (over) close() }
    if (over) return
    ShareAskBody(
        topic,
        dismiss = {
            // the sharing waits for the hotspot only as long as it is asked for
            if (topic == ShareAsk.BY_HAND) ShareManager.off()
            close()
            if (topic == ShareAsk.NOT_ALLOWED && ShareManager.usbDebugging) nav.open(Routes.shareAsk(ShareAsk.OFF))
        },
        setting = {
            if (topic == ShareAsk.OFF) {
                close()
                SharePages.debugging(context)
            } else SharePages.openHotspot(context)
        },
        again = {
            close()
            ShareNews.ask.value = true
            nav.select(Tab.Home)
        },
        logs = {
            close()
            nav.select(Tab.Logs)
        },
    )
}

@Composable
internal fun ShareAskBody(topic: String, dismiss: () -> Unit, setting: () -> Unit = {}, again: () -> Unit = {}, logs: () -> Unit = {}) {
    val (title, text) = when (topic) {
        ShareAsk.BY_HAND -> R.string.share_by_hand_title to R.string.share_by_hand_text
        ShareAsk.NOT_ALLOWED -> R.string.share_not_allowed_title to R.string.share_not_allowed_text
        ShareAsk.WIFI -> R.string.share_wifi_title to R.string.share_wifi_text
        ShareAsk.LEFT -> R.string.share_left_title to R.string.share_left_text
        ShareAsk.PAST -> R.string.share_past_title to R.string.share_past_text
        else -> R.string.share_off_title to R.string.share_off_text
    }
    DialogFrame(
        stringResource(title), onDismiss = dismiss,
        actions = {
            when (topic) {
                ShareAsk.WIFI -> Unit
                ShareAsk.NOT_ALLOWED -> TextBtn(stringResource(R.string.share_not_allowed_logs), logs)
                ShareAsk.LEFT -> TextBtn(stringResource(R.string.share_open_setting), setting)
                ShareAsk.PAST -> TextBtn(stringResource(R.string.share_later), dismiss)
                ShareAsk.BY_HAND -> TextBtn(stringResource(R.string.action_cancel), dismiss)
                else -> TextBtn(stringResource(R.string.action_understood), dismiss)
            }
            when (topic) {
                ShareAsk.WIFI, ShareAsk.NOT_ALLOWED -> Btn(stringResource(R.string.action_understood), dismiss, kind = BtnKind.Primary)
                ShareAsk.LEFT -> Btn(stringResource(R.string.share_again), again, kind = BtnKind.Primary)
                else -> Btn(stringResource(R.string.share_open_setting), setting, kind = BtnKind.Primary)
            }
        },
    ) { Text(stringResource(text), style = Type.body, color = Csq.colors.text) }
}

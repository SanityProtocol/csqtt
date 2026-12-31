package com.csqtt.client.ui.tunnel

import androidx.compose.runtime.getValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.csqtt.client.CsqttConstants
import com.csqtt.client.R
import com.csqtt.client.StreamZone
import com.csqtt.client.StreamsPlan
import com.csqtt.client.TunnelManager
import com.csqtt.client.VkAccess
import com.csqtt.client.ui.components.Btn
import com.csqtt.client.ui.components.BtnKind
import com.csqtt.client.ui.components.DialogFrame
import com.csqtt.client.ui.components.TextBtn
import com.csqtt.client.ui.design.Csq
import com.csqtt.client.ui.design.Type
import kotlinx.coroutines.launch

/**
 * What a risk question is about: a count of streams in the slider's orange or red zone (its value: the count picked,
 * the most one hash would carry and whether the profile could have more hashes, «60:60:1»). The question about acting
 * as the user's VK account is asked at the first sign-in (VkSheets, card p3-vk-account-entry), not at a way's switch.
 */
internal object RiskKind {
    const val STREAMS = "streams"

    /**
     * «Режим SRTP» set to WRAP-SRTP (card p3-dtls-password-binding; the operator, 2026-12-05, on variants/dtls-binding/
     * out/warn.png: «3. Both» — this question, and the orange line under the row while it is chosen).
     */
    const val SRTP_WRAP = "srtp-wrap"
}

/** The explainers the «?» of a setting opens. */
internal object InfoTopic {
    const val ACCESS = "access"

    /** «Авторизация» (card p3-teams-guests; its «?» is the operator's text, D6). */
    const val IDENTITY = "identity"

    /** «Провайдер» of «По ссылкам» (card p3-dion, D35: info.png). */
    const val PROVIDER = "provider"
    const val TRANSPORT = "transport"
    const val STREAMS = "streams"

    /** «Потоки на хеш» of «По хешам» (plan VK-ACCOUNT-ENTRY §3.6). */
    const val STREAMS_PER_HASH = "streams-per-hash"
    const val SRTP = "srtp"
    const val CAPTCHA = "captcha"

    /** «Приостановить туннель» of a run of «Сервер» (P3 B4b-2; its «?», the plan's «⛔ SESSION 39»). */
    const val PAUSE = "pause"

    /** «Автопауза при Wi-Fi» of «Настройки» (P3 B6a-2). */
    const val WIFI = "wifi"

    /** «Раздать VPN» of «Настройки» (card p3-share-screens). */
    const val SHARE = "share"

    /** Its set-up on a phone that keeps csqtt from switching the debugging on (card p3-share-hint). */
    const val SHARE_ITSELF = "share-itself"
}

/**
 * The question before a count of streams of «Свой звонок» above the recommended one is taken (the canvas,
 * F-RiskStreams), and before WRAP-SRTP is (RiskKind.SRTP_WRAP): what is risked, a real «Отмена», and no timer. It is a route of the shell, with the count it was
 * asked for in its argument, so the question and the count are still there after the screen was made again (U4). The
 * count is stored only on «Понятно», and asked about every time it goes up into a zone. (The question before the
 * first VK sign-in is the sign-in's own, VkSheets' AfterRiskQuestion, card p3-vk-account-entry.)
 */
@Composable
internal fun RiskDialog(arg: String, close: () -> Unit) {
    val parts = arg.split('|')
    val profile = parts.getOrNull(0)?.toIntOrNull()
    val kind = parts.getOrNull(1)
    val value = parts.getOrNull(2).orEmpty()
    // the count of streams on the account's one call, which says the zone it is in
    val streams = value.toIntOrNull()?.takeIf { kind == RiskKind.STREAMS }
    val streamsZone = streams?.let { StreamsPlan.zone(it) }
    val wrap = kind == RiskKind.SRTP_WRAP && value == CsqttConstants.SrtpMode.WRAP
    val known = streamsZone == StreamZone.Orange || streamsZone == StreamZone.Red || wrap
    if (profile == null || !known || value.isEmpty()) {
        LaunchedEffect(Unit) { close() }
        return
    }
    val store = rememberProfileStore(profile)
    val danger = streamsZone == StreamZone.Red
    DialogFrame(
        title = stringResource(if (danger) R.string.risk_danger_title else R.string.risk_title),
        onDismiss = close, dismissOnOutside = false,
        actions = {
            TextBtn(stringResource(R.string.action_cancel), close)
            Btn(
                stringResource(R.string.action_understood),
                {
                    // on the app's scope: the choice is stored even as the dialog goes
                    TunnelManager.scope.launch {
                        if (wrap) store.saveSrtpMode(CsqttConstants.SrtpMode.WRAP) else store.saveWorkersPerHash(streams ?: return@launch)
                    }
                    close()
                },
                // the danger zone's «Понятно» is drawn as what it is
                kind = if (danger) BtnKind.Destroy else BtnKind.Primary, modifier = Modifier.widthIn(min = 140.dp),
            )
        },
    ) {
        Text(
            when {
                wrap -> stringResource(R.string.risk_srtp_wrap)
                danger -> stringResource(R.string.risk_streams_danger_plain, streams ?: 0, StreamsPlan.ORANGE_PER_HASH)
                else -> stringResource(R.string.risk_streams_over_plain, streams ?: 0, StreamsPlan.RECOMMENDED_PER_HASH)
            },
            style = Type.fact, color = Csq.colors.text,
        )
    }
}

/** A way's paragraph under the «?» of «Звонки» (the canvas, vk-account-entry/final), in the order its list has them. */
internal fun accessInfo(access: VkAccess): Int = when (access) {
    VkAccess.Around -> R.string.info_access_around
    VkAccess.Hashes -> R.string.info_access_hashes
    VkAccess.Server -> R.string.info_access_server
}

/**
 * «?» of «Звонки» (card p3-teams-guests, M4 of call-providers/out/menus.png, approved with the boards): what the field is,
 * then the three ways in the list's order. Who enters, and the account's risk, are «Авторизация»'s ([IdentityInfo]).
 */
internal val AccessInfo: List<Int>
    get() = listOf(R.string.info_access) + VkAccess.entries.map(::accessInfo)

/**
 * «?» of «Авторизация» (card p3-teams-guests; the operator's text, D6, without its first word in the dialog — it is the
 * title): what it is, its three choices in the order its list has them, the account's risk.
 */
internal val IdentityInfo = listOf(
    R.string.info_identity, R.string.info_identity_auto, R.string.info_identity_guest, R.string.info_identity_account,
    R.string.info_identity_risk,
)

/**
 * «?» of «Капча» (the canvas, F-TunnelCaptchaInfo; the operator, 2026-12-01: «explaining what each option does
 * briefly»): what the setting is for, then its choices in the order its list has them.
 */
internal val CaptchaInfo = listOf(R.string.info_captcha, R.string.info_captcha_auto, R.string.info_captcha_rjs, R.string.info_captcha_wbv)

/** What a setting's choices mean, one paragraph a choice. */
@Composable
internal fun InfoDialog(topic: String, close: () -> Unit) {
    val proxy by TunnelManager.proxyShown.collectAsStateWithLifecycle()
    val (title, paragraphs) = when (topic) {
        InfoTopic.ACCESS -> R.string.tunnel_access to AccessInfo
        InfoTopic.IDENTITY -> R.string.tunnel_identity to IdentityInfo
        InfoTopic.PROVIDER -> R.string.tunnel_provider to listOf(R.string.info_provider, R.string.info_provider_reserve, R.string.info_provider_blocked, R.string.info_provider_dion)
        InfoTopic.TRANSPORT -> R.string.info_transport_title to listOf(R.string.info_transport_udp, R.string.info_transport_tcp, R.string.info_transport_when)
        // «Потоки» is the own call's alone (card p3-vk-account-entry): nothing of hashes under its «?» (the review's F3)
        // «Динамически» first, as on its track (card p3-dynamic-streams)
        InfoTopic.STREAMS -> R.string.info_streams_title to listOf(R.string.info_streams_dynamic, R.string.info_streams, R.string.info_streams_server)
        InfoTopic.STREAMS_PER_HASH -> R.string.tunnel_streams_per_hash_label to listOf(R.string.info_streams_per_hash_dynamic, R.string.info_streams_per_hash)
        InfoTopic.SRTP -> R.string.info_srtp_title to SrtpChoices.map { it.info }
        InfoTopic.CAPTCHA -> R.string.tunnel_captcha to CaptchaInfo
        InfoTopic.PAUSE -> R.string.server_pause to listOf(R.string.info_pause)
        InfoTopic.WIFI -> R.string.wifi_title to listOf(if (proxy) R.string.proxy_info_wifi else R.string.info_wifi, R.string.info_wifi_lists, R.string.info_wifi_location)
        InfoTopic.SHARE -> R.string.share_title to listOf(R.string.info_share, R.string.info_share_icon, R.string.info_share_left)
        InfoTopic.SHARE_ITSELF -> R.string.info_share_itself_title to
            listOf(R.string.info_share_itself, R.string.info_share_itself_1, R.string.info_share_itself_2, R.string.info_share_itself_3, R.string.info_share_itself_usb)
        else -> {
            LaunchedEffect(Unit) { close() }
            return
        }
    }
    DialogFrame(
        title = stringResource(title), onDismiss = close,
        actions = { Btn(stringResource(R.string.action_understood), close, kind = BtnKind.Primary, modifier = Modifier.widthIn(min = 140.dp)) },
    ) {
        for (paragraph in paragraphs) {
            Text(stringResource(paragraph), style = Type.fact, color = Csq.colors.text)
        }
    }
}

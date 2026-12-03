package com.csqtt.client.ui.tunnel

import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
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
 * What a risk question is about: «В обход API», the way to VK that is not its official API (its value: the way's
 * name), or a count of streams in the slider's orange or red zone (its value: the count picked, the most one hash
 * would carry and whether the profile could have more hashes, «60:60:1»).
 */
internal object RiskKind {
    const val ACCESS = "access"
    const val STREAMS = "streams"
}

/** The explainers the «?» of a setting opens. */
internal object InfoTopic {
    const val ACCESS = "access"
    const val TRANSPORT = "transport"
    const val STREAMS = "streams"

    /** «Потоки» in «Через API»: the account makes the calls there, and the count is said of a call, not of a hash. */
    const val STREAMS_API = "streams-api"
    const val SRTP = "srtp"
    const val CAPTCHA = "captcha"

    /** «Приостановить туннель» of a run of «Сервер» (P3 B4b-2; its «?», the plan's «⛔ SESSION 39»). */
    const val PAUSE = "pause"
}

/**
 * The question before «В обход API» or a count of streams above the recommended one is taken (the canvas,
 * F-RiskDialog, F-RiskStreams): what is risked, a real «Отмена», and no timer. It is a route of the shell, with the
 * choice it was asked for in its argument, so the question and the choice are still there after the screen was made
 * again (U4). The choice is stored only on the answer — «Продолжить» for the way, «Понятно» for the streams.
 *
 * «В обход API» is asked about once for the app, the first time it is picked (the operator, 2026-11-29: «Keep it once,
 * but change the text»; 2026-12-01: once for the app): «Продолжить» is the answer that is kept, so there is nothing
 * to «Не напоминать». A count of streams is asked about every time it goes up into a zone.
 */
@Composable
internal fun RiskDialog(arg: String, close: () -> Unit) {
    val parts = arg.split('|')
    val profile = parts.getOrNull(0)?.toIntOrNull()
    val kind = parts.getOrNull(1)
    val value = parts.getOrNull(2).orEmpty()
    // a count of streams comes with the most one hash would carry of it, which says the zone it is in, and with
    // whether the profile has hashes of which it could have more (1) or one call that is the account's own (0)
    val streams = value.split(':').mapNotNull(String::toIntOrNull).takeIf { kind == RiskKind.STREAMS && it.size == 3 }
    val moreHashesHelp = streams?.get(2) == 1
    val streamsZone = streams?.let { StreamsPlan.zone(it[1]) }
    val around = kind == RiskKind.ACCESS && value == VkAccess.Around.name
    val known = around || streamsZone == StreamZone.Orange || streamsZone == StreamZone.Red
    if (profile == null || !known || value.isEmpty()) {
        LaunchedEffect(Unit) { close() }
        return
    }
    val store = rememberProfileStore(profile)
    val danger = streamsZone == StreamZone.Red
    DialogFrame(
        title = stringResource(
            when {
                around -> R.string.access_around
                danger -> R.string.risk_danger_title
                else -> R.string.risk_title
            },
        ),
        onDismiss = close, dismissOnOutside = false,
        actions = {
            TextBtn(stringResource(R.string.action_cancel), close)
            Btn(
                stringResource(if (around) R.string.action_continue else R.string.action_understood),
                {
                    // on the app's scope: the choice is stored even as the dialog goes
                    TunnelManager.scope.launch {
                        if (around) {
                            store.saveVkAccess(VkAccess.Around)
                            store.saveAutoJsRiskAcknowledged(true)
                        } else {
                            streams?.let { store.saveWorkersPerHash(it[0]) }
                        }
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
                danger -> stringResource(
                    if (moreHashesHelp) R.string.risk_streams_danger else R.string.risk_streams_danger_plain, streams[1], StreamsPlan.ORANGE_PER_HASH,
                )
                streams != null -> stringResource(
                    if (moreHashesHelp) R.string.risk_streams_over else R.string.risk_streams_over_plain, streams[1], StreamsPlan.RECOMMENDED_PER_HASH,
                )
                else -> stringResource(R.string.risk_around)
            },
            style = Type.fact, color = Csq.colors.text,
        )
    }
}

/** A way's paragraph under the «?» of «Доступ к VK» (the canvas, F-TunnelAccessInfo), in the order its list has them. */
internal fun accessInfo(access: VkAccess): Int = when (access) {
    VkAccess.Hashes -> R.string.info_access_hashes
    VkAccess.Api -> R.string.info_access_api
    VkAccess.Around -> R.string.info_access_around
}

/**
 * «?» of «Капча» (the canvas, F-TunnelCaptchaInfo; the operator, 2026-12-01: «explaining what each option does
 * briefly»): what the setting is for, then its choices in the order its list has them.
 */
internal val CaptchaInfo = listOf(R.string.info_captcha, R.string.info_captcha_auto, R.string.info_captcha_rjs, R.string.info_captcha_wbv)

/** What a setting's choices mean, one paragraph a choice. */
@Composable
internal fun InfoDialog(topic: String, close: () -> Unit) {
    val (title, paragraphs) = when (topic) {
        InfoTopic.ACCESS -> R.string.tunnel_access to VkAccess.entries.map(::accessInfo)
        InfoTopic.TRANSPORT -> R.string.info_transport_title to listOf(R.string.info_transport_udp, R.string.info_transport_tcp, R.string.info_transport_when)
        InfoTopic.STREAMS -> R.string.info_streams_title to listOf(R.string.info_streams, R.string.info_streams_hashes, R.string.info_streams_server)
        InfoTopic.STREAMS_API -> R.string.info_streams_title to listOf(R.string.info_streams, R.string.info_streams_api, R.string.info_streams_server)
        InfoTopic.SRTP -> R.string.info_srtp_title to SrtpChoices.map { it.info }
        InfoTopic.CAPTCHA -> R.string.tunnel_captcha to CaptchaInfo
        InfoTopic.PAUSE -> R.string.server_pause to listOf(R.string.info_pause)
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
            // the one paragraph with numbers in it: where the zones end on a hash
            val text = if (paragraph == R.string.info_streams_hashes) {
                stringResource(paragraph, StreamsPlan.GREEN_PER_HASH, StreamsPlan.RECOMMENDED_PER_HASH, StreamsPlan.ORANGE_PER_HASH)
            } else {
                stringResource(paragraph)
            }
            Text(text, style = Type.fact, color = Csq.colors.text)
        }
    }
}

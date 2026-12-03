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
 * What a risk question is about: a count of streams in the slider's orange or red zone (its value: the count picked,
 * the most one hash would carry and whether the profile could have more hashes, «60:60:1»). The question about acting
 * as the user's VK account is asked at the first sign-in (VkSheets, card p3-vk-account-entry), not at a way's switch.
 */
internal object RiskKind {
    const val STREAMS = "streams"
}

/** The explainers the «?» of a setting opens. */
internal object InfoTopic {
    const val ACCESS = "access"
    const val TRANSPORT = "transport"
    const val STREAMS = "streams"

    /** «Потоки на хеш» of «По хешам» (plan VK-ACCOUNT-ENTRY §3.6). */
    const val STREAMS_PER_HASH = "streams-per-hash"
    const val SRTP = "srtp"
    const val CAPTCHA = "captcha"

    /** «Приостановить туннель» of a run of «Сервер» (P3 B4b-2; its «?», the plan's «⛔ SESSION 39»). */
    const val PAUSE = "pause"
}

/**
 * The question before a count of streams of «Свой звонок» above the recommended one is taken (the canvas,
 * F-RiskStreams): what is risked, a real «Отмена», and no timer. It is a route of the shell, with the count it was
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
    val known = streamsZone == StreamZone.Orange || streamsZone == StreamZone.Red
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
                    TunnelManager.scope.launch { store.saveWorkersPerHash(streams) }
                    close()
                },
                // the danger zone's «Понятно» is drawn as what it is
                kind = if (danger) BtnKind.Destroy else BtnKind.Primary, modifier = Modifier.widthIn(min = 140.dp),
            )
        },
    ) {
        Text(
            when {
                danger -> stringResource(R.string.risk_streams_danger_plain, streams, StreamsPlan.ORANGE_PER_HASH)
                else -> stringResource(R.string.risk_streams_over_plain, streams, StreamsPlan.RECOMMENDED_PER_HASH)
            },
            style = Type.fact, color = Csq.colors.text,
        )
    }
}

/** A way's paragraph under the «?» of «Звонки VK» (the canvas, vk-account-entry/final), in the order its list has them. */
internal fun accessInfo(access: VkAccess): Int = when (access) {
    VkAccess.Around -> R.string.info_access_around
    VkAccess.Hashes -> R.string.info_access_hashes
}

/** «?» of «Звонки VK»: why both ways need an account, the two ways in the list's order, and the risk they share. */
internal val AccessInfo: List<Int>
    get() = listOf(R.string.info_access) + VkAccess.entries.map(::accessInfo) + R.string.info_access_risk

/**
 * «?» of «Капча» (the canvas, F-TunnelCaptchaInfo; the operator, 2026-12-01: «explaining what each option does
 * briefly»): what the setting is for, then its choices in the order its list has them.
 */
internal val CaptchaInfo = listOf(R.string.info_captcha, R.string.info_captcha_auto, R.string.info_captcha_rjs, R.string.info_captcha_wbv)

/** What a setting's choices mean, one paragraph a choice. */
@Composable
internal fun InfoDialog(topic: String, close: () -> Unit) {
    val (title, paragraphs) = when (topic) {
        InfoTopic.ACCESS -> R.string.tunnel_access to AccessInfo
        InfoTopic.TRANSPORT -> R.string.info_transport_title to listOf(R.string.info_transport_udp, R.string.info_transport_tcp, R.string.info_transport_when)
        InfoTopic.STREAMS -> R.string.info_streams_title to listOf(R.string.info_streams, R.string.info_streams_hashes, R.string.info_streams_server)
        InfoTopic.STREAMS_PER_HASH -> R.string.tunnel_streams_per_hash_label to listOf(R.string.info_streams_per_hash)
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

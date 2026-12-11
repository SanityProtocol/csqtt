package com.csqtt.client

import android.content.Context
import android.content.res.Configuration
import androidx.compose.ui.graphics.toArgb
import com.csqtt.client.ui.design.DarkPalette
import com.csqtt.client.ui.design.LightPalette
import com.csqtt.client.ui.design.Tone

/**
 * How the system's surfaces — the notifications, the tile, the widget — show a state (P3 B6b-3, F-Notifications,
 * F-TileWidget). One icon, the C; its colour says the state, as the legend draws it: blue at work, grey off, orange needs
 * you and pauses, red stopped or failed, green done.
 */

/** A connection state's tone, read off the C's disc of «Главная» — one mapping for the C, the notice and the widget (§1.3). */
internal fun Disc.tone(): Tone = when (this) {
    Disc.On, Disc.Busy, Disc.Dim -> Tone.Working
    Disc.Off -> Tone.Off
    Disc.Warn, Disc.Paused -> Tone.NeedsYou
}

internal fun noticeTone(state: ConnectionState): Tone = connectionVisuals(state).disc.tone()

/**
 * A tone's colour in the palette the shade is drawn in — the SYSTEM's light or dark (an app set to dark over a light system
 * still has a light shade). Androids that draw the small icon show it; the operator's draws the launcher icon (§0 item 25,
 * «Keep as built»).
 */
internal fun toneColor(context: Context, tone: Tone): Int {
    val night = (context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
    val palette = if (night) DarkPalette else LightPalette
    return when (tone) {
        Tone.Working -> palette.accent
        Tone.Off -> palette.muted
        Tone.NeedsYou -> palette.warn
        Tone.Failed -> palette.danger
        Tone.Done -> palette.ok
    }.toArgb()
}

/** The C's own colour on a tone's ground, as «Главная»'s roundel draws it (CRoundel): white, the dark theme's soft grounds. */
internal fun toneInk(context: Context, tone: Tone): Int {
    val night = (context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
    val palette = if (night) DarkPalette else LightPalette
    return when (tone) {
        Tone.Working -> palette.onAccent
        Tone.Off -> androidx.compose.ui.graphics.Color.White
        Tone.NeedsYou -> palette.onWarn
        Tone.Failed -> palette.onDanger
        Tone.Done -> palette.onOk
    }.toArgb()
}

/** What the tunnel's one notification says ([tunnelNoticeFor]). [captcha]: «Решить капчу»; [paused]: «Возобновить». */
internal data class TunnelNotice(val title: String, val text: String, val tone: Tone, val captcha: Boolean, val paused: Boolean)

/**
 * The tunnel's notification for [state] (F-Notifications): the state's word, and with it — the streams while connected
 * (the operator, 2026-12-11, Q2: «always», as the board: «Подключено · потоки 20 / 20»), the pause's or the captcha's own
 * line, else [line] (the traffic, a transition's own words, why the Wi-Fi pause does not act). A server's work pause says
 * its [work] title and line. The Wi-Fi network is never named: the lock screen shows this notice (B5f2, F6).
 */
internal fun tunnelNoticeFor(
    state: ConnectionState,
    line: String,
    shown: Int,
    running: Int,
    work: Pair<String, String>? = null,
): TunnelNotice {
    val tone = noticeTone(state)
    return when (state) {
        // none at rest (§1.9): a resting tunnel's core counts no stream, and its count is no news
        is ConnectionState.Connected -> TunnelNotice(
            if (state.workers > 0 && running > 0) "${state.label} · потоки ${minOf(shown, running)} / $running" else state.label,
            line, tone, false, false,
        )
        ConnectionState.PausedOnWifi -> TunnelNotice(state.label, WIFI_PAUSE_LINE, tone, false, true)
        ConnectionState.PausedForWork -> TunnelNotice(work?.first ?: state.label, work?.second.orEmpty(), tone, false, true)
        ConnectionState.CaptchaNeeded -> TunnelNotice(state.label, CAPTCHA_LINE, tone, true, false)
        else -> TunnelNotice(state.label, line, tone, false, false)
    }
}

internal const val WIFI_PAUSE_LINE = "VPN вернётся, когда телефон уйдёт из этой сети"
internal const val CAPTCHA_LINE = "VK просит проверку: без неё подключение не продолжится"

/** The widget's face for a state: its word, its button's word, whether the button is the primary one, and the C's tone. */
internal data class WidgetLook(val word: String, val button: String, val primary: Boolean, val tone: Tone)

/**
 * F-TileWidget: «Включить» (primary) when off, «Отключить» when on, «Решить» while a captcha waits, «Возобновить» (primary)
 * while paused — a tap resumes, as Home's C (the operator, 2026-12-11, Q1: «A»). Everything here is a function of the
 * state's word, which is what redraws the widget (TunnelManager), so two states with one word draw alike.
 */
internal fun widgetLook(state: ConnectionState): WidgetLook {
    val tone = noticeTone(state)
    return when (quickTapFor(state, stopping = false)) {
        QuickTap.START -> WidgetLook(state.label, "Включить", true, tone)
        QuickTap.RESUME -> WidgetLook(state.label, "Возобновить", true, tone)
        QuickTap.OPEN_CAPTCHA -> WidgetLook(state.label, "Решить", false, tone)
        QuickTap.STOP, QuickTap.IGNORE -> WidgetLook(state.label, "Отключить", false, tone)
    }
}

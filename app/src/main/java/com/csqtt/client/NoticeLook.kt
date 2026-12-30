package com.csqtt.client

import android.content.Context
import android.content.res.Configuration
import android.view.View
import android.widget.RemoteViews
import androidx.core.app.NotificationCompat
import androidx.compose.ui.graphics.toArgb
import com.csqtt.client.ui.design.DarkPalette
import com.csqtt.client.ui.design.LightPalette
import com.csqtt.client.ui.design.Tone
import com.csqtt.client.ui.design.proxyInk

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
internal fun toneColor(context: Context, tone: Tone, proxy: Boolean = false): Int {
    val night = (context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
    val palette = if (night) DarkPalette else LightPalette
    return when (tone) {
        Tone.Working -> if (proxy) proxyInk(palette).fill else palette.accent
        // «Главная»'s roundel and the board draw off on «track» (the review's F5)
        Tone.Off -> palette.track
        Tone.NeedsYou -> palette.warn
        Tone.Failed -> palette.danger
        Tone.Done -> palette.ok
    }.toArgb()
}

/**
 * One shape for every notice (card p3-notices-look; the operator, 2026-12-13: «Move connection name to top … Universal,
 * across all the notifications … Second line — bold, third line (if any) — smaller than the second»; «Display only 2 rows
 * when collapsed and all when expanded»): the header is the system's — the app, [header] (the connection, a VPS, a
 * subscription; none: «CSQTT» alone; a name too long is cut by the system) and the time —, under it [title] in bold at the
 * template's size and [line] a step smaller. Closed: those two rows (Android 12+ draws no header over a closed custom body);
 * opened: all of it. Android strips a plain text's bold and size, so the body is our own two-row layout.
 */
internal fun NotificationCompat.Builder.noticeShape(context: Context, title: String, line: String, header: String?): NotificationCompat.Builder {
    fun body(layout: Int) = RemoteViews(context.packageName, layout).apply {
        setTextViewText(R.id.notice_title, title)
        if (line.isEmpty()) setViewVisibility(R.id.notice_line, View.GONE) else setTextViewText(R.id.notice_line, line)
    }
    return setContentTitle(title)
        .setContentText(line.ifEmpty { null })
        .setSubText(header?.takeIf { it.isNotBlank() })
        .setStyle(NotificationCompat.DecoratedCustomViewStyle())
        .setCustomContentView(body(R.layout.notice_small))
        .setCustomBigContentView(body(R.layout.notice_big))
}

/**
 * What the tunnel's one notification says ([tunnelNoticeFor]). [captcha]: «Решить капчу»; [paused]: «Возобновить».
 * [publicTitle]: the title the lock screen shows when the phone hides sensitive content — set where [title] names the
 * Wi-Fi network.
 */
internal data class TunnelNotice(
    val title: String,
    val text: String,
    val tone: Tone,
    val captcha: Boolean,
    val paused: Boolean,
    val publicTitle: String? = null,
    /** A run of «Только прокси»: its colour at work. */
    val proxy: Boolean = false,
    /** The action that opens the guide: its word («Как исключить»), null for none. */
    val guide: String? = null,
)

/**
 * The tunnel's notification for [state] (F-Notifications): the state's word, and with it — the streams while connected
 * (the operator, 2026-12-11, Q2: «always», as the board: «Подключено · потоки 20 / 20»), the pause's or the captcha's own
 * line, else [line] (the traffic, a transition's own words, why the Wi-Fi pause does not act). A server's work pause says
 * its [work] title and line. «Пауза Wi-Fi · <сеть>» names the network [wifi] where the app knows it (a list rule; the
 * operator, 2026-12-13), with a title without it for a lock screen that hides sensitive content (the operator: «Name it,
 * Android decides» — under Android's default the lock screen shows the name, as «Новая сеть Wi-Fi» does).
 */
internal fun tunnelNoticeFor(
    state: ConnectionState,
    line: String,
    shown: Int,
    running: Int,
    work: Pair<String, String>? = null,
    wifi: String? = null,
    proxy: Boolean = false,
    /** Why a proxy run waits though the phone has a network. */
    waits: PhysicalNetworkPauseReason? = null,
): TunnelNotice {
    val notice = vpnNoticeFor(state, line, shown, running, work, wifi)
    if (!proxy) return notice
    val own = when {
        state is ConnectionState.WaitingForNetwork && waits != null -> {
            val blocked = waits == PhysicalNetworkPauseReason.BLOCKED
            notice.copy(
                text = if (blocked) PROXY_BLOCKED_LINE else PROXY_OTHER_VPN_LINE, tone = Tone.NeedsYou,
                guide = if (blocked) "Как настроить" else "Как исключить",
            )
        }
        state == ConnectionState.PausedOnWifi -> notice.copy(text = proxyWords(WIFI_PAUSE_LINE))
        state == ConnectionState.WaitingForServer -> notice.copy(text = proxyWords(SERVER_WAIT_LINE))
        state == ConnectionState.PausedForWork -> notice.copy(text = proxyWords(notice.text))
        else -> notice
    }
    return own.copy(title = "$PROXY_WORD · ${own.title}", publicTitle = own.publicTitle?.let { "$PROXY_WORD · $it" }, proxy = true)
}

private const val PROXY_WORD = "Прокси"
internal const val PROXY_OTHER_VPN_LINE = "CSQTT идёт через другой VPN. Исключите его в том VPN."
internal const val PROXY_BLOCKED_LINE = "Android не пускает CSQTT в сеть. Если в другом VPN включено «Блокировать соединения без VPN», выключите."

/** «VPN вернётся…» of a proxy run. */
private fun proxyWords(line: String): String = if (line.startsWith("VPN ")) PROXY_WORD + line.removePrefix("VPN") else line

private fun vpnNoticeFor(
    state: ConnectionState, line: String, shown: Int, running: Int, work: Pair<String, String>?, wifi: String?,
): TunnelNotice {
    val tone = noticeTone(state)
    return when (state) {
        // none at rest (§1.9): a resting tunnel's core counts no stream, and its count is no news
        is ConnectionState.Connected -> TunnelNotice(
            if (state.workers > 0 && running > 0) "${state.label} · потоки ${minOf(shown, running)} / $running" else state.label,
            line, tone, false, false,
        )
        ConnectionState.PausedOnWifi -> wifi?.takeIf { it.isNotBlank() }
            ?.let { TunnelNotice("${state.label} · $it", WIFI_PAUSE_LINE, tone, false, true, publicTitle = state.label) }
            ?: TunnelNotice(state.label, WIFI_PAUSE_LINE, tone, false, true)
        ConnectionState.PausedForWork -> TunnelNotice(work?.first ?: state.label, work?.second.orEmpty(), tone, false, true)
        ConnectionState.CaptchaNeeded -> TunnelNotice(state.label, CAPTCHA_LINE, tone, true, false)
        ConnectionState.WaitingForServer -> TunnelNotice(state.label, SERVER_WAIT_LINE, tone, false, false)
        else -> TunnelNotice(state.label, line, tone, false, false)
    }
}

/**
 * A check while a pause stands (card p3-notices-look, the review's F1): the network the notice names from now on — the one
 * this check [read] —, and whether that differs from the one it [named] (the notice is posted again). A name read later
 * than the pause, another listed network, a rule that no longer reads names (null) alike.
 */
internal fun pausedNetworkAfter(named: String?, read: String?): Pair<String?, Boolean> = read to (read != named)

internal const val WIFI_PAUSE_LINE = "VPN вернётся, когда телефон уйдёт из этой сети"
internal const val CAPTCHA_LINE = "VK просит проверку: без неё подключение не продолжится"
/** Card p3-server-gone (Q2 «A», the operator 2026-12-16): the notice's line, as Home's ([R.string.home_hint_server_waiting]). */
internal const val SERVER_WAIT_LINE = "VPN вернётся, когда сервер ответит"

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

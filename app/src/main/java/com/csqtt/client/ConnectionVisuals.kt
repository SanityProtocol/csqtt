package com.csqtt.client

import androidx.annotation.StringRes

/**
 * How the round button of Home's list is drawn: off, at work, on, waiting with nothing to do, asking, and paused. On is
 * the only one that glows, in both layouts (the operator, 2026-12-18: «glow means everything is fine»).
 */
internal enum class Disc { Off, Busy, On, Dim, Warn, Paused }

/** The colour of the status in both layouts, the classic panel's own (P3-PLAN §1.3a) but for the captcha's. */
internal enum class StatusTone { Accent, Warn, Danger, Muted }

/** What a tap on the C does. [Resume]: a pause ends (P3 B4b-2: for every pause; «Отключить VPN» is a button under it). */
internal enum class Tap { Start, Stop, Captcha, Resume, Nothing }

/**
 * How Home says and shows a connection state (APP-PLAN §4.3, P3-PLAN §1.3): the word, the C of both layouts, the hint
 * under the time and what a tap does. One mapping, [connectionVisuals], for both layouts; the word is the state's own
 * [ConnectionState.label], which the notification, the tile and the widget show too — but for the short wait after a
 * stop, which Home alone knows of and says as the stop it ends.
 */
internal data class ConnectionVisuals(
    val label: String,
    val disc: Disc,
    val status: StatusTone,
    @StringRes val hint: Int?,
    val tap: Tap,
)

/**
 * [cooldown]: the short wait after a stop is on. [configurationValid]: the profile has what a start needs; when it has
 * not, a tap leads to the settings, so it is never refused.
 */
internal fun connectionVisuals(
    state: ConnectionState,
    cooldown: Boolean = false,
    configurationValid: Boolean = true,
): ConnectionVisuals {
    // a start is refused only during the wait, and only when it would be a start
    val start = if (cooldown && configurationValid) Tap.Nothing else Tap.Start
    return when (state) {
        ConnectionState.Idle -> if (cooldown) {
            // the short wait after a stop, before the next start is taken: it reads as the stop it ends («Остановка…»),
            // so a disconnect shows one state on its way to «Отключено», not two in half a second
            ConnectionVisuals(ConnectionState.Stopping.label, Disc.Dim, StatusTone.Warn, null, start)
        } else {
            // the hint only where a tap connects: with settings missing, what is said under the button tells what to do
            ConnectionVisuals(state.label, Disc.Off, StatusTone.Muted, R.string.home_hint_start.takeIf { configurationValid }, start)
        }
        // stopped by itself: a tap connects again. The hint stands through the short wait too, though no tap is taken in it:
        // its place would close and open again within 0.3 s
        is ConnectionState.Failed -> ConnectionVisuals(state.label, Disc.Off, StatusTone.Danger, R.string.home_hint_start.takeIf { configurationValid }, start)
        ConnectionState.Preparing, ConnectionState.Connecting ->
            ConnectionVisuals(state.label, Disc.Busy, StatusTone.Accent, null, Tap.Stop)
        is ConnectionState.Connected -> ConnectionVisuals(state.label, Disc.On, StatusTone.Accent, null, Tap.Stop)
        ConnectionState.Reconnecting -> ConnectionVisuals(state.label, Disc.Busy, StatusTone.Warn, null, Tap.Stop)
        ConnectionState.ServerNotResponding -> ConnectionVisuals(state.label, Disc.Busy, StatusTone.Danger, null, Tap.Stop)
        ConnectionState.WaitingForNetwork -> ConnectionVisuals(state.label, Disc.Dim, StatusTone.Warn, null, Tap.Stop)
        // card p3-server-gone (Q2 «A», the operator 2026-12-16): waiting as for the network, and the line that nothing needs
        // doing
        ConnectionState.WaitingForServer ->
            ConnectionVisuals(state.label, Disc.Dim, StatusTone.Warn, R.string.home_hint_server_waiting, Tap.Stop)
        // its line stands with the notices, over its button
        is ConnectionState.WaitingForCalls -> ConnectionVisuals(state.label, Disc.Dim, StatusTone.Warn, null, Tap.Stop)
        // a tap resumes whatever paused the run (the operator, 2026-12-03); the C stays where it is
        ConnectionState.PausedOnWifi, ConnectionState.PausedForWork ->
            ConnectionVisuals(state.label, Disc.Paused, StatusTone.Warn, R.string.home_hint_resume, Tap.Resume)
        ConnectionState.Stopping -> ConnectionVisuals(state.label, Disc.Dim, StatusTone.Warn, null, Tap.Nothing)
        // the C opens the captcha, it never stops the run that waits for it: «Отключить» is in the notification. Amber, as
        // its disc: it waits for the user, red is for what failed (the operator, 2027-01-02)
        ConnectionState.CaptchaNeeded ->
            ConnectionVisuals(state.label, Disc.Warn, StatusTone.Warn, null, Tap.Captcha)
    }
}

/**
 * The count of streams, said only while it is news (the operator, 2026-11-26): while not every stream the core runs is
 * up, and for [HOLD_MS] after the last one came. Never for a tunnel at rest, whose count is no news (§1.9).
 */
internal object StreamsLine {
    const val HOLD_MS = 2_000L

    /**
     * The states in which streams are being made or carry traffic. Not while a captcha is waited for: no stream can
     * come before it is solved, and the state says why.
     */
    fun applies(state: ConnectionState): Boolean = when (state) {
        ConnectionState.Preparing, ConnectionState.Connecting, is ConnectionState.Connected, ConnectionState.Reconnecting,
        ConnectionState.ServerNotResponding -> true
        else -> false
    }

    /** The count the core runs: the profile's own, or the server's limit when that is lower. */
    fun running(target: Int, serverLimit: Int?): Int =
        if (serverLimit != null && serverLimit in 1 until target) serverLimit else target

    /**
     * Under «Динамически» (card p3-dynamic-streams; [busy] from the core's STATS, null for a fixed count) the count the
     * line counts against: while quiet the quiet 3 (or the run's own count when lower), while loading the most streams
     * up since the loading began ([peak]) — a grow is never «missing», a stream lost after it is.
     */
    fun running(target: Int, serverLimit: Int?, busy: Boolean?, peak: Int): Int {
        val fixed = running(target, serverLimit)
        return when (busy) {
            null -> fixed
            false -> minOf(CsqttConstants.Tunnel.DYNAMIC_QUIET, fixed)
            true -> peak.coerceIn(minOf(CsqttConstants.Tunnel.DYNAMIC_QUIET, fixed), fixed)
        }
    }

    /** What the line under a «Динамически» track says of this profile's run (card p3-dynamic-old-server-line). */
    enum class DynamicNow { Quiet, Busy, Held, Count, None }

    /**
     * [here]: the run is this profile's; [busy]/[held]: the core's STATS; [shown]: the streams up. A run on an older
     * server holds its streams for good — «Всегда 20 — сервер не обновлён» with the count it says; a run that says
     * neither — one that cannot grow (one link of «По ссылкам», a server's limit of 3) — says its count alone.
     */
    fun dynamicNow(here: Boolean, busy: Boolean?, held: Int?, shown: Int): DynamicNow = when {
        !here -> DynamicNow.None
        held != null -> DynamicNow.Held
        busy == true -> DynamicNow.Busy
        busy == false -> DynamicNow.Quiet
        shown > 0 -> DynamicNow.Count
        else -> DynamicNow.None
    }

    /** The most streams up since the run's [busy] last changed: [up] when it just did, else the larger. */
    fun peak(previous: Int, previousBusy: Boolean?, busy: Boolean?, up: Int): Int =
        if (busy != previousBusy) up else maxOf(previous, up)

    /**
     * When the count last became full, on the caller's clock: [previous] while it stays full, [nowMs] the moment it
     * becomes full, null while a stream is missing.
     */
    fun fullSince(previous: Long?, active: Int, running: Int, nowMs: Long): Long? =
        if (running <= 0 || active < running) null else previous ?: nowMs

    fun shown(state: ConnectionState, dormant: Boolean, active: Int, running: Int, fullSince: Long?, nowMs: Long): Boolean =
        holdLeft(state, dormant, active, running, fullSince, nowMs) != null

    /**
     * Null: not shown. 0: shown until a stream comes or the run ends. Above 0: every stream is up and the line goes after
     * that many milliseconds.
     */
    fun holdLeft(state: ConnectionState, dormant: Boolean, active: Int, running: Int, fullSince: Long?, nowMs: Long): Long? {
        if (!applies(state) || dormant || running <= 0) return null
        if (active < running) return 0L
        val left = (fullSince ?: return null) + HOLD_MS - nowMs
        return left.takeIf { it > 0 }
    }
}

/** The count Home says: the core's last report and the [readySince] streams ready after it, never above what it runs. */
internal fun streamsShown(active: Int, readySince: Int, running: Int): Int =
    if (running > 0) minOf(active + readySince, running) else active

/** What a start is doing, as Home says it under «Подключение…» (the operator, 2026-11-26). */
internal enum class StartStage(@StringRes val text: Int) {
    VkAccess(R.string.home_stage_vk),
    DionAccess(R.string.home_stage_dion),
    Server(R.string.home_stage_server),
    Vpn(R.string.home_stage_vpn),
}

/**
 * The stage of the start [state] is in, null when it is not a start. [progress] is the running process's
 * ([TunnelManager.startProgress]; none yet while the service prepares), [tunconf] whether it sent its TUNCONF: with a
 * stream ready or the TUNCONF here, only the VPN interface is left. [dion]: the start is on Dion
 * ([TunnelManager.startOnDion], [profileStartsOnDion] before the run says it) — its access is Dion's, not VK's (card
 * p3-ping-light, the operator 2026-12-15).
 */
internal fun startStage(state: ConnectionState, progress: TunnelStartupStage?, tunconf: Boolean, dion: Boolean = false): StartStage? = when {
    state != ConnectionState.Preparing && state != ConnectionState.Connecting -> null
    progress == TunnelStartupStage.READY || tunconf -> StartStage.Vpn
    progress == TunnelStartupStage.WAITING_FOR_TURN_OR_PEER -> StartStage.Server
    dion -> StartStage.DionAccess
    else -> StartStage.VkAccess
}

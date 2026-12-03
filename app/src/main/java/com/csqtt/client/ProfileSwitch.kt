package com.csqtt.client

import android.content.Context
import android.content.Intent
import kotlinx.coroutines.flow.getAndUpdate

/**
 * The operator (2026-11-21): a run stays on its profile until the user picks another one. A pick of another profile
 * while the tunnel is on reconnects onto it; «Добавить профиль» opens the new profile for editing and leaves the run where
 * it is; a run paused on Wi-Fi resumes on its own profile. Since 2026-11-29 a pick is made on «Главная» alone (and by
 * «Сменить»): a profile opened on «Туннель» is looked at, and the connection — what a start connects — stays. The run's profile is the persisted run_profile (a Run-scoped
 * store reads it); TunnelManager.sourceProfile is its in-memory copy, with switchTarget a pick still under way.
 */
internal object ProfileSwitch {
    /** Running or starting: a pick reconnects it. A Wi-Fi-paused run takes the pick at its resume; a stopping one ends. */
    fun runIsOn(running: Boolean, starting: Boolean, stopping: Boolean, pausedOnWifi: Boolean): Boolean =
        (running || starting) && !stopping && !pausedOnWifi

    /** A pick reconnects only onto a profile the run is not on: picking the run's own profile back just selects it. */
    fun pickReconnects(runOn: Boolean, picked: Int, runProfile: Int): Boolean = runOn && picked != runProfile

    /**
     * Whether a pick of [picked] moves a tunnel: one that is on reconnects onto it ([pickReconnects]), one paused on
     * its Wi-Fi comes back on it by itself. A pick of the profile the run is already on, or going to, moves nothing.
     */
    fun pickMoves(runOn: Boolean, pausedOnWifi: Boolean, picked: Int, runProfile: Int): Boolean =
        (runOn || pausedOnWifi) && picked != runProfile

    /**
     * A pick need not be of a profile that is whole: «Сменить» on «Туннель» stands on a form being filled in (the
     * review's F3), and a row of a list is tapped whatever its profile holds. A pick that moves a tunnel ([pickMoves])
     * onto a profile that cannot start would end that tunnel: it is not made. The tunnel is kept and the form shows
     * what is missing, as for «Переподключить» (the operator, 2026-11-28: «Keep the tunnel, show what is missing»;
     * 2026-11-29, of the lists: «Keep the tunnel»). With no tunnel to move the pick is always taken: the start that
     * follows says what the profile lacks.
     */
    fun pickKeepsTunnel(movesTunnel: Boolean, blocker: ConnectionStartBlocker?): Boolean = movesTunnel && blocker != null

    /**
     * Whose settings the service reads when it builds a connection: a resume and the system's restart come back on the
     * run's own profile; a switch resolves its pick, fixed (an add while it runs does not change it) — and a switch with
     * no pick recorded goes to the connection, which is what a pick writes.
     */
    fun restoreScope(switching: Boolean, target: Int?): ProfileScope = when {
        !switching -> ProfileScope.Run
        target != null -> ProfileScope.Fixed(target)
        else -> ProfileScope.Connection
    }

    /**
     * The notification while the service builds the next connection of a run that is on: onto another profile, or —
     * «Переподключить» — onto its own ([target] is where the run goes, null for a switch with no pick).
     */
    fun notice(target: Int?, runProfile: Int): String = if (target != null && target == runProfile) "Переподключение…" else "Переключение профиля..."
}

/** How a reconnect reaches the service; an instrumented test puts a recorder here (there is no tunnel to reconnect). */
@Volatile
internal var reconnectSend: (Context, Intent) -> Unit = { context, intent -> context.startService(intent) }

/**
 * «Переподключить» (card p3-apply-bar; the operator, 2026-11-28): a run that is on reconnects in place with what its
 * profile holds now. It is the switch a pick of another profile makes, onto the run's own profile: the store is read
 * anew, new VK calls are made, the core is replaced — and the VPN interface is never closed, so nothing goes past the
 * tunnel meanwhile, as it would between a stop and a start. A pick still under way keeps its target: the run reconnects
 * onto where it is going. False when no run is on to reconnect (off, stopping, paused on Wi-Fi: its resume reads the
 * store by itself).
 */
internal fun reconnectRun(context: Context, send: (Intent) -> Unit = { reconnectSend(context, it) }): Boolean {
    val runOn = ProfileSwitch.runIsOn(
        TunnelManager.running.value, TunnelManager.starting.value,
        TunnelManager.stopping.value, TunnelManager.autoPausedForWifi.value,
    )
    if (!runOn) return false
    TunnelManager.switchTarget = TunnelManager.runTargetProfile()
    TunnelManager.reconnecting.value = true
    val sent = runCatching {
        send(Intent(context, TunnelService::class.java).setAction(CsqttConstants.General.ACTION_SWITCH_PROFILE))
    }.isSuccess
    if (!sent) {
        TunnelManager.switchTarget = null
        TunnelManager.reconnecting.value = false
    }
    return sent
}

/**
 * A pick of [profile] as every screen of the new design makes it — a row of «Главная» or of «Профили» opened from it,
 * «Выбрать» of the message after a link is added, «Сменить» on «Туннель» — unless it would move a tunnel onto a profile
 * a start would refuse ([ProfileSwitch.pickKeepsTunnel]): then nothing is written, and what a start of that profile
 * lacks is the answer.
 * Null: the pick was made ([pickProfile]). One rule for all of them (card p3-list-pick): a pick the check passes is one
 * the switch connects, for the check reads a profile's calls as the switch does ([SourceCalls]).
 */
internal suspend fun pickUnlessItEndsTheTunnel(context: Context, store: SettingsStore, profile: Int): ConnectionStartBlocker? {
    val paused = TunnelManager.autoPausedForWifi.value
    val runOn = ProfileSwitch.runIsOn(TunnelManager.running.value, TunnelManager.starting.value, TunnelManager.stopping.value, paused)
    val moves = ProfileSwitch.pickMoves(runOn, paused, profile, TunnelManager.runTargetProfile())
    val blocker = if (moves) SettingsStore(context, ProfileScope.Fixed(profile)).startBlocker() else null
    if (blocker != null && ProfileSwitch.pickKeepsTunnel(moves, blocker)) {
        TunnelStart.logPickBlocked(blocker)
        return blocker
    }
    pickProfile(context, store, profile)
    return null
}

/**
 * The pick itself: [profile] becomes the connection, and the profile the screens show; a run on another profile
 * reconnects onto it, and a run paused on Wi-Fi takes it at its resume. The screens ask [pickUnlessItEndsTheTunnel]
 * first; only classic's header picker comes here straight. Looking at a profile is not a pick (the operator,
 * 2026-11-29): «Туннель»'s own list, «Открыть в «Туннеле»» and «Вручную» only change what the screens show
 * ([SettingsStore.saveActiveProfile]).
 */
internal suspend fun pickProfile(context: Context, store: SettingsStore, profile: Int) {
    val before = TunnelManager.runTargetProfile()
    store.pickConnection(profile)
    val runOn = ProfileSwitch.runIsOn(
        TunnelManager.running.value, TunnelManager.starting.value,
        TunnelManager.stopping.value, TunnelManager.autoPausedForWifi.value,
    )
    // against where the run is going: a switch still pending counts as done (verify N1)
    if (ProfileSwitch.pickReconnects(runOn, profile, TunnelManager.runTargetProfile())) {
        TunnelManager.switchTarget = profile
        runCatching {
            reconnectSend(context, Intent(context, TunnelService::class.java).setAction(CsqttConstants.General.ACTION_SWITCH_PROFILE))
        }
    } else if (TunnelManager.autoPausedForWifi.value) {
        // a run paused on Wi-Fi resumes on the pick (its run_profile)
        TunnelManager.sourceProfile = profile
        store.saveRunProfile(profile)
        // a server's pause held the tunnel off the server under work (P3 B4b-2): a pick of another profile ends it, as
        // «Возобновить» does, and the tunnel comes back on the pick; a Wi-Fi's pause stays (the review's F4)
        if (profile != before && TunnelManager.workPause.getAndUpdate { null } != null) {
            TunnelService.poke(context, TunnelService.ACTION_PAUSE_CHANGED)
        }
    }
}

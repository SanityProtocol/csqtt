package com.csqtt.client

import android.content.Context
import android.content.Intent

/**
 * The operator (2026-11-21): a run stays on its profile until the user picks another one. A pick of another profile
 * while the tunnel is on reconnects onto it; «Добавить профиль» opens the new profile for editing and leaves the run where
 * it is; a run paused on Wi-Fi resumes on its own profile. Since 2026-11-29 a pick is made on «Главная» alone (and by
 * «Выбрать»): a profile opened on «Туннель» is looked at, and the connection — what a start connects — stays. The run's profile is the persisted run_profile (a Run-scoped
 * store reads it); TunnelManager.sourceProfile is its in-memory copy, with switchTarget a pick still under way.
 */
internal object ProfileSwitch {
    /** Running or starting: a pick reconnects it. A Wi-Fi-paused run takes the pick at its resume; a stopping one ends. */
    fun runIsOn(running: Boolean, starting: Boolean, stopping: Boolean, pausedOnWifi: Boolean): Boolean =
        (running || starting) && !stopping && !pausedOnWifi

    /** A pick reconnects only onto a profile the run is not on: picking the run's own profile back just selects it. */
    fun pickReconnects(runOn: Boolean, picked: Int, runProfile: Int): Boolean = runOn && picked != runProfile

    /**
     * «Выбрать» on «Туннель» stands on the form of a profile that need not be whole yet (the review's F3). A pick that
     * moves a tunnel — one that is on, or paused on its Wi-Fi and coming back by itself — onto a profile that cannot
     * start would end that tunnel: it is not made. The tunnel is kept and the form shows what is missing, as for
     * «Переподключить» (the operator, 2026-11-28: «Keep the tunnel, show what is missing»). With no tunnel to move the
     * pick is always taken: the start that follows says what the profile lacks.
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
 * «Выбрать» on «Туннель»: a pick of [profile], unless it would end a tunnel ([ProfileSwitch.pickKeepsTunnel]) — then
 * nothing is written, and what a start of that profile lacks is the answer. Null: the pick was made.
 */
internal suspend fun pickFromForm(context: Context, store: SettingsStore, profile: Int): ConnectionStartBlocker? {
    val runOn = ProfileSwitch.runIsOn(
        TunnelManager.running.value, TunnelManager.starting.value,
        TunnelManager.stopping.value, TunnelManager.autoPausedForWifi.value,
    )
    val moves = ProfileSwitch.pickReconnects(runOn, profile, TunnelManager.runTargetProfile()) || TunnelManager.autoPausedForWifi.value
    val blocker = if (moves) SettingsStore(context, ProfileScope.Fixed(profile)).startBlocker() else null
    if (ProfileSwitch.pickKeepsTunnel(moves, blocker)) return blocker
    pickProfile(context, store, profile)
    return null
}

/**
 * A pick of [profile] — a row of «Главная», of «Профили» opened from it, or «Выбрать»: it becomes the connection, and the
 * profile the screens show; a run on another profile reconnects onto it, and a run paused on Wi-Fi takes it at its
 * resume. Looking at a profile is not this (the operator, 2026-11-29): «Туннель»'s own list, «Открыть в «Туннеле»» and
 * «Вручную» only change what the screens show ([SettingsStore.saveActiveProfile]).
 */
internal suspend fun pickProfile(context: Context, store: SettingsStore, profile: Int) {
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
    }
}

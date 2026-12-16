package com.csqtt.client

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.getAndUpdate

/*
 * «Приостановить туннель» (P3 B4b-2; the operator, 2026-12-02 and 2026-12-03): a run of «Сервер» on the server the tunnel
 * connects to may hold the tunnel paused while it works there — the user's switch, in the run's confirmation and on its
 * card. It is the Wi-Fi pause's own pause (the data plane down, the service kept, TunnelService); the run's end whatever
 * it ended in, the switch turned off, a stop of the tunnel and «Возобновить» end it.
 */

/** The work a run of «Сервер» pauses the tunnel for: [work] («обновление») on the VPS called [server] («Хельсинки»). */
internal data class WorkPause(val work: String, val server: String) {
    /** «Главная»'s line under «Пауза». */
    val home: String get() = "Работа на сервере «$server»"

    /** The notification's text under [NOTICE_TITLE]. */
    val notice: String get() = "VPN вернётся, когда $work на «$server» закончится"

    companion object {
        const val NOTICE_TITLE = "Пауза · работа на сервере"

        fun of(work: Work, server: String) = WorkPause(RunTexts.named(work, "").replaceFirstChar { it.lowercase() }, server)
    }
}

/**
 * What the service does about a pause, for both of its causes: the Wi-Fi rule wants one on this network ([wifi]: the
 * rule's decision, and not «Возобновить» on this network), or a run's work does ([work]). Paused while either holds, so
 * a phone that leaves its Wi-Fi does not end a server's pause, nor the work's end a pause the Wi-Fi still wants.
 */
internal fun pauseAction(wifi: Boolean, work: Boolean, desiredRunning: Boolean, paused: Boolean): WifiAutoPauseAction =
    wifiAutoPauseAction(enabled = true, wifiConnected = wifi || work, desiredRunning = desiredRunning, paused = paused)

/**
 * «Возобновить»'s marks the phone has not left (P3 B4b-2): the Wi-Fi networks the callback still reports ([reported]), or
 * the one Android gives as the default ([default]) — which it can do a moment after the callback lost it (the review's
 * F2). A network gone from both is left, and its next visit pauses again.
 */
internal fun <N> marksKept(marks: Set<N>, reported: Set<N>, default: N?): Set<N> = marks.filterTo(LinkedHashSet()) { it in reported || it == default }

/**
 * The tunnel as the user left it (§0 item 26): whether it is [on], the profile it runs on or last ran on ([profile]), and
 * the connection picked ([connection]). A read-back's «Подключиться» starts the VPN at its end only over the same.
 */
internal data class TunnelAt(val on: Boolean, val profile: Int, val connection: Int?)

/** The profile the tunnel runs on in [state] — on, and neither paused nor stopping — else null. */
internal fun tunnelRunsOn(state: ConnectionState, profile: Int): Int? = profile.takeIf { state.powerIsOn && !state.paused && it >= 0 }

/**
 * Whether «Приостановить туннель» is shown for a run that works on the installation [profiles] connect to: the tunnel runs
 * on one of them ([runsOn]), or it is paused for this run already ([asked]) — never for another server, «Создать новый» or
 * «Исправить», whose requests name no profile (the operator, 2026-12-02: «only if a user is connected to the same
 * interface profile which is being worked on»).
 */
internal fun pauseRowShown(profiles: List<Int>, runsOn: Int?, asked: Boolean): Boolean = asked || (runsOn != null && runsOn in profiles)

/** The tunnel as a run of «Сервер» holds it (DeployOwner). The app's is [App]; a test puts a stand-in. */
internal interface TunnelHold {
    /** The profile the tunnel runs on now ([tunnelRunsOn]); null: off, stopping or paused. */
    fun runsOn(): Int?

    /** The work the tunnel is asked to pause for, null: none — what the run's switch shows. */
    val asked: StateFlow<WorkPause?>

    /** The tunnel pauses for [pause], if it runs. */
    fun pause(pause: WorkPause)

    /** The work's pause ends; a pause the Wi-Fi still wants stays. */
    fun release()

    /** The tunnel as the user left it now; null where nothing is known of it. */
    suspend fun at(): TunnelAt? = null

    object None : TunnelHold {
        override fun runsOn(): Int? = null
        override val asked: StateFlow<WorkPause?> = MutableStateFlow(null)
        override fun pause(pause: WorkPause) {}
        override fun release() {}
    }

    /** The tunnel service's: what is asked is [TunnelManager.workPause], and the running service is told to look at it. */
    class App(private val context: Context) : TunnelHold {
        override fun runsOn(): Int? = tunnelRunsOn(TunnelManager.currentConnectionState(), TunnelManager.runTargetProfile())

        override val asked: StateFlow<WorkPause?> get() = TunnelManager.workPause

        override fun pause(pause: WorkPause) {
            // only a tunnel that runs is paused: a stop clears what was asked, and nothing asked waits for the next start
            if (runsOn() == null) return
            TunnelManager.workPause.value = pause
            TunnelService.poke(context, TunnelService.ACTION_PAUSE_CHANGED)
        }

        override fun release() {
            if (TunnelManager.workPause.getAndUpdate { null } != null) TunnelService.poke(context, TunnelService.ACTION_PAUSE_CHANGED)
        }

        override suspend fun at(): TunnelAt = TunnelAt(
            TunnelManager.currentConnectionState().powerIsOn, TunnelManager.runTargetProfile(), SettingsStore(context).connectionProfile.first(),
        )
    }
}

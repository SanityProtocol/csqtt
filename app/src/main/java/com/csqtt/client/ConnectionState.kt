package com.csqtt.client

/**
 * One connection state for the app, the notification, the QS tile and the widget (M-43, plan §4.3). It is derived from
 * what the tunnel reports, never stored: «Подключено» needs a TUNCONF from the running process, the VPN interface and
 * live workers, not a started process (amurcanov #45).
 */
sealed class ConnectionState {
    data object Idle : ConnectionState()
    data object Preparing : ConnectionState()
    data object Connecting : ConnectionState()
    data class Connected(val workers: Int) : ConnectionState()
    data object Reconnecting : ConnectionState()
    data object WaitingForNetwork : ConnectionState()
    data object PausedOnWifi : ConnectionState()

    /** P3 B4b-2: «Приостановить туннель» of a run of «Сервер» holds the tunnel paused while it works on its server. */
    data object PausedForWork : ConnectionState()
    data object Stopping : ConnectionState()
    data object CaptchaNeeded : ConnectionState()
    data object ServerNotResponding : ConnectionState()

    /**
     * Card p3-server-gone: the server stopped answering mid-run (or at a start) while VK's side works — the core keeps its
     * streams' allocations and tries the server now and then, only while the tunnel is wanted; it comes back by itself.
     */
    data object WaitingForServer : ConnectionState()

    /** Card p3-small-262: the network lets the start into no calls; the run stays on and tries again by itself. */
    internal data class WaitingForCalls(val wait: CallsWait) : ConnectionState()
    data class Failed(val reason: String) : ConnectionState()

    /** The power button, the tile and the widget are «on»: a tap stops. */
    val powerIsOn: Boolean
        get() = this !is Idle && this !is Failed && this !is Stopping

    /** A run that is on and paused, whatever for (P3 B4b-2): a tap on the C resumes it, «Отключить VPN» stops it. */
    val paused: Boolean
        get() = this is PausedOnWifi || this is PausedForWork

    /**
     * P3 §1.9: the app is at work for the tunnel, a start or a repair, which the phone's sleep must not cut short
     * (TunnelLockPolicy). Waiting for a network, for a captcha's answer or for a Wi-Fi pause to end is not work.
     */
    val isWork: Boolean
        get() = this is Preparing || this is Connecting || this is Reconnecting || this is ServerNotResponding ||
            this is Stopping

    /**
     * The state's word: the one place that names a state. Home takes it through [connectionVisuals]; the notification, the
     * tile and the widget read it here.
     */
    val label: String
        get() = when (this) {
            Idle -> "Отключено"
            Preparing, Connecting -> "Подключение…"
            is Connected -> "Подключено"
            Reconnecting -> "Переподключение…"
            WaitingForNetwork -> "Ожидание сети"
            PausedOnWifi -> "Пауза Wi-Fi"
            PausedForWork -> "Пауза"
            Stopping -> "Остановка…"
            CaptchaNeeded -> "Нужна капча"
            ServerNotResponding -> "Сервер не отвечает"
            WaitingForServer -> "Ожидание сервера"
            is WaitingForCalls -> wait.whom.label
            // a run that failed is off: its cause is said beside the state, never in its place
            is Failed -> "Отключено"
        }
}

internal data class ConnectionInputs(
    /** A run is on: from the process start to the stop, through a crash restart's backoff (TunnelManager.running). */
    val running: Boolean = false,
    /** The service prepares a start (hashes, network) before the process exists. */
    val starting: Boolean = false,
    val stopping: Boolean = false,
    /** The run is paused (TunnelManager.autoPausedForWifi: the one paused flag, for Wi-Fi or for a server's work). */
    val pausedOnWifi: Boolean = false,
    /** ...and the pause is for a server's work (TunnelManager.pausedForWork), not for the Wi-Fi. */
    val pausedForWork: Boolean = false,
    val waitingForNetwork: Boolean = false,
    /**
     * A captcha episode is open (B5h2): from the core's ask until it is solved, the run connects or gets credentials, or
     * it stops. It outlives one ask, as the core asks again after its captcha lock.
     */
    val captchaNeeded: Boolean = false,
    /** The running process sent its TUNCONF (a crash restart's retained one does not count). */
    val tunconf: Boolean = false,
    val vpnReady: Boolean = false,
    val activeWorkers: Int = 0,
    /** This run was connected at least once. */
    val everConnected: Boolean = false,
    /** A stream is ready but the server never answered GETCONF (M-2). */
    val serverSilent: Boolean = false,
    /**
     * P3 §1.9: the core is at rest, and the tunnel had streams when it went to rest ([TunnelRest.connected]). The phone
     * slept and nothing has wanted the tunnel since, so streams the relay dropped meanwhile are made again only when
     * the phone sends a packet or the screen comes on.
     */
    val dormant: Boolean = false,
    /** Card p3-server-gone: the core waits for its server (STATS `waiting`). */
    val waitingForServer: Boolean = false,
    /** Card p3-small-262: the wait between, and through, the tries of a start the network lets into no calls. */
    val waitingForCalls: CallsWait? = null,
    /** The first fatal cause of the last run, until the next start. */
    val failure: String? = null,
)

internal fun deriveConnectionState(input: ConnectionInputs): ConnectionState = with(input) {
    when {
        stopping -> ConnectionState.Stopping
        pausedOnWifi -> if (pausedForWork) ConnectionState.PausedForWork else ConnectionState.PausedOnWifi
        !running && !starting -> failure?.let { ConnectionState.Failed(it) } ?: ConnectionState.Idle
        waitingForNetwork -> ConnectionState.WaitingForNetwork
        // the server is gone as of the core's last look: said over a resting tunnel too, and before a stream count the
        // STATS that said it may have left behind
        running && waitingForServer -> ConnectionState.WaitingForServer
        // through its tries too; a captcha of the account's is the person's to solve, and said
        running && waitingForCalls != null && !captchaNeeded -> ConnectionState.WaitingForCalls(waitingForCalls)
        running && tunconf && vpnReady && activeWorkers > 0 -> ConnectionState.Connected(activeWorkers)
        // a tunnel at rest repairs itself when it is needed: it is a working tunnel, whatever its stream count (§1.9)
        running && tunconf && vpnReady && dormant && everConnected -> ConnectionState.Connected(activeWorkers)
        // a silent server is not hidden by a captcha that cannot help it (review F4)
        serverSilent -> ConnectionState.ServerNotResponding
        // after «Подключено»: a captcha asked for more workers does not hide a working tunnel (B5h2)
        captchaNeeded -> ConnectionState.CaptchaNeeded
        running && everConnected -> ConnectionState.Reconnecting
        !running -> ConnectionState.Preparing
        else -> ConnectionState.Connecting
    }
}

/** The first fatal cause of a run (M-47): retry chatter or a second error never replaces it. */
internal class FirstFatal {
    @Volatile
    var cause: String? = null
        private set

    @Synchronized
    fun record(cause: String): Boolean {
        if (this.cause != null) return false
        this.cause = cause.trim().ifEmpty { "ошибка" }
        return true
    }
}

/** A process that ended with a fatal cause is never restarted, whichever of the stop and the exit runs first (M-47). */
internal fun shouldRestartProcess(lifecycleWantsRestart: Boolean, fatal: FirstFatal): Boolean =
    lifecycleWantsRestart && fatal.cause == null

/**
 * Intents to TunVpnService carry (process generation, sequence). One made for an older process, or overtaken by a newer
 * one, is dropped: a START delivered after its run stopped would bring the TUN back with no core behind it, and a STOP
 * delivered after the next run's START would tear the new one down.
 */
internal class VpnIntentGate {
    private var nextSequence = 0L
    private var lastStartApplied = 0L

    @Synchronized
    fun stamp(): Long = ++nextSequence

    /**
     * [currentGeneration] is the generation of the running process (null: none) and [runWanted] whether a run is on.
     * A START or RELOAD is applied only for the current process of a wanted run (two of one process may arrive in
     * either order: both are current); a STOP unless a START made after it was applied already.
     */
    @Synchronized
    fun accept(
        isStop: Boolean,
        generation: Long,
        sequence: Long,
        currentGeneration: Long?,
        runWanted: Boolean,
    ): Boolean {
        if (isStop) return sequence > lastStartApplied
        if (!runWanted || currentGeneration != generation) return false
        lastStartApplied = maxOf(lastStartApplied, sequence)
        return true
    }
}

/** The traffic line is shown only while it means something: connected, or reconnecting after a connection. */
internal fun showsTraffic(state: ConnectionState): Boolean =
    state is ConnectionState.Connected || state is ConnectionState.Reconnecting

/** The run's start ([startedAtMs], elapsedRealtime) while it runs; [frozenSeconds] after it stopped; neither before. */
data class UptimeMark(val startedAtMs: Long = 0L, val frozenSeconds: Long? = null)

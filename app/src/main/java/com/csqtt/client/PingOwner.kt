package com.csqtt.client

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.coroutines.coroutineContext

/**
 * Card p3-b9-ping (P3 plan §0 item 22, B9): a profile's last ping as the lists show it — [ms] the answer's; none: no answer
 * ([ms] and [cause] null) or no check could be made ([cause]: the row's second line says it, the start's own words). Taken
 * for the profile at [where] added at [addedAt]: a profile is a slot that a new profile may take after a deletion, and a
 * figure shows only while both still hold.
 */
internal data class PingFigure(val ms: Int?, val cause: String?, val where: String, val addedAt: Long) {
    fun holdsFor(entry: ProfileEntry): Boolean = where == whereOf(entry) && addedAt == entry.addedAt

    companion object {
        fun of(entry: ProfileEntry, ms: Int? = null, cause: String? = null) = PingFigure(ms, cause, whereOf(entry), entry.addedAt)

        private fun whereOf(entry: ProfileEntry) = "${entry.peer}|${entry.port}|${entry.link}"
    }
}

/** Which check runs: every profile on the main screen without the VPN, or the connection through the tunnel. */
internal enum class PingRun { Idle, Tunnel }

/** The figures by profile, the row being checked (its loader), and the check that runs (none: «Пинг», else «Отменить»). */
internal data class PingState(
    val figures: Map<Int, PingFigure> = emptyMap(),
    val checking: Int? = null,
    val run: PingRun? = null,
) {
    fun figure(entry: ProfileEntry): PingFigure? = figures[entry.index]?.takeIf { it.holdsFor(entry) }
}

/** What «Пинг» does in the run's [ConnectionState] (§0 item 22): the idle check, the tunnel's, or nothing — greyed. */
internal enum class PingAsk { Idle, Tunnel, Off }

internal fun pingAsk(state: ConnectionState): PingAsk = when (state) {
    is ConnectionState.Idle, is ConnectionState.Failed -> PingAsk.Idle
    // a pause (the Wi-Fi's, a server's work) has stopped the run's core: nothing of the run is on the wire, so the check is
    // the VPN-off one (the operator, 2026-12-13: «On pause users still need to be able to ping»); the resume is a tunnel
    // start, which kills the check's core first (beginStartRequest → tunnelStarting)
    ConnectionState.PausedOnWifi, ConnectionState.PausedForWork -> PingAsk.Idle
    is ConnectionState.Connected -> PingAsk.Tunnel
    // a start, a reconnect, «Ожидание сети», a captcha, a silent server, a stop: the tunnel is not ready
    else -> PingAsk.Off
}

/** The check's own words, from resources: a captcha VK asked, the tunnel with no stream, a check that could not be made. */
internal class PingCauses(val captcha: String, val noStreams: String, val failed: String) {
    companion object {
        fun of(context: Context) = PingCauses(
            context.getString(R.string.ping_cause_captcha),
            context.getString(R.string.ping_cause_no_streams),
            context.getString(R.string.ping_cause_failed),
        )
    }
}

/** A PROBE's answer as [entry]'s figure: a SYN-ACK or a reset times the path; no answer in time is «нет ответа». */
internal fun tunnelFigure(answer: TunnelProbe, entry: ProfileEntry, causes: PingCauses): PingFigure = when (answer.result) {
    "synack", "rst" -> PingFigure.of(entry, ms = answer.ms?.toInt())
    "timeout" -> PingFigure.of(entry)
    "no_workers" -> PingFigure.of(entry, cause = causes.noStreams)
    else -> PingFigure.of(entry, cause = causes.failed)
}

/** What a press of «Пинг» came to. */
internal enum class PingStart { Started, Busy, NoNetwork, Nothing }

/**
 * The lists' «Пинг» (card p3-b9-ping): one check for «Список профилей» and the «Профили» sheet alike — started in either,
 * its figures, its loader and «Отменить» show in both. Above the screens, as the hash check is: a tab switch or a
 * recreate loses nothing; the figures go with the process (the plan's B9-2 trade-off: none of another day is shown as
 * today's).
 */
internal object PingOwner {
    private val mutable = MutableStateFlow(PingState())
    val state: StateFlow<PingState> = mutable
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var job: Job? = null

    /**
     * «Пинг» pressed while the run is in [ask]: with the VPN off ([PingAsk.Idle]) each of [rows] in turn — the profiles on
     * the main screen, in the list's order; connected ([PingAsk.Tunnel]) [connection] alone, through the tunnel.
     */
    fun start(context: Context, ask: PingAsk, rows: List<ProfileEntry>, connection: ProfileEntry?): PingStart =
        start(ask, rows, connection, PingWork.of(context.applicationContext))

    @Synchronized
    internal fun start(ask: PingAsk, rows: List<ProfileEntry>, connection: ProfileEntry?, work: PingWork): PingStart {
        if (mutable.value.run != null) return PingStart.Busy
        val mine = Any()
        when (ask) {
            PingAsk.Off -> return PingStart.Nothing
            PingAsk.Idle -> {
                if (rows.isEmpty()) return PingStart.Nothing
                // with no network every profile would wait out its minute
                if (!work.online()) return PingStart.NoNetwork
                begin(mine, PingRun.Idle, rows.first().index)
                job = scope.launch {
                    try {
                        for (entry in rows) {
                            if (!checking(mine, entry)) break
                            val figure = work.idle(entry)
                            coroutineContext.ensureActive()
                            if (!record(mine, entry, figure)) break
                            work.log("[ПИНГ] ${entry.name}: ${figureLine(figure)}")
                        }
                    } finally {
                        ended(mine)
                    }
                }
            }
            PingAsk.Tunnel -> {
                val entry = connection ?: return PingStart.Nothing
                begin(mine, PingRun.Tunnel, entry.index)
                job = scope.launch {
                    try {
                        val answer = work.tunnel()
                        coroutineContext.ensureActive()
                        if (answer != null) record(mine, entry, tunnelFigure(answer, entry, work.causes))
                    } finally {
                        ended(mine)
                    }
                }
            }
        }
        return PingStart.Started
    }

    /** The check that runs, so that a check's end never ends the next one's, and one ended writes no row. */
    private var owner: Any? = null

    private fun begin(mine: Any, run: PingRun, first: Int) {
        owner = mine
        mutable.update { it.copy(run = run, checking = first) }
    }

    @Synchronized
    private fun checking(mine: Any, entry: ProfileEntry): Boolean {
        if (owner !== mine) return false
        mutable.update { it.copy(checking = entry.index) }
        return true
    }

    @Synchronized
    private fun record(mine: Any, entry: ProfileEntry, figure: PingFigure): Boolean {
        if (owner !== mine) return false
        mutable.update { it.copy(figures = it.figures + (entry.index to figure)) }
        return true
    }

    /** The check this [mine] started ended: the button is «Пинг» again — unless another check began meanwhile. */
    @Synchronized
    private fun ended(mine: Any) {
        if (owner !== mine) return
        owner = null
        mutable.update { it.copy(run = null, checking = null) }
    }

    /**
     * «Отменить»: the idle check ends its core as a user's stop does (its call finished, the session's DISCONNECT) and
     * goes no further; the tunnel's drops its answer. The button is «Пинг» again once the core has ended.
     */
    fun cancel() {
        job?.cancel()
    }

    /**
     * A tunnel start (V47: no second core beside a running tunnel): an idle check ends now — it writes no row from here —
     * and its core is killed, not stopped (IdleProbe.kill).
     */
    @Synchronized
    fun tunnelStarting() {
        if (mutable.value.run != PingRun.Idle) return
        owner = null
        mutable.update { it.copy(run = null, checking = null) }
        IdleProbe.kill()
        job?.cancel()
    }

    private fun figureLine(figure: PingFigure): String = when {
        figure.ms != null -> "${figure.ms} мс"
        figure.cause != null -> figure.cause
        else -> "нет ответа за ${IdleProbe.CAP_MS / 1000} с"
    }

    /** For the tests: no figure, no check. */
    internal fun reset() {
        job?.cancel()
        owner = null
        mutable.value = PingState()
    }
}

/**
 * What a check is made with — the check's words, the network, the check of a profile with the VPN off and the tunnel's of
 * the connection, and «Логи» — apart from Android for the tests.
 */
internal class PingWork(
    val causes: PingCauses,
    val online: () -> Boolean,
    val idle: suspend (ProfileEntry) -> PingFigure,
    val tunnel: suspend () -> TunnelProbe?,
    val log: (String) -> Unit,
) {
    companion object {
        fun of(app: Context): PingWork {
            val causes = PingCauses.of(app)
            return PingWork(
                causes, { phoneOnline(app) }, { entry -> IdleProbe.check(app, entry, causes) },
                // the run's process is read where the run writes it, as the main screen's ping did
                { withContext(Dispatchers.Main) { TunnelManager.probe() } },
                { line -> TunnelManager.updateLog("ping_idle", line, 30, false, LogLevel.PING) },
            )
        }
    }
}

/** The phone's own network can carry a check (the VPN is off whenever one runs). */
private fun phoneOnline(context: Context): Boolean {
    val manager = context.getSystemService(ConnectivityManager::class.java) ?: return true
    val network = manager.activeNetwork ?: return false
    return manager.getNetworkCapabilities(network)?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
}

package com.csqtt.client

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * Card p3-b9-ping (P3 plan §0 item 22, B9): a profile's last ping as the lists show it — [ms] the answer's; none: no answer
 * ([ms] and [cause] null) or no check could be made ([cause]: the row's second line says it). Taken for the profile at
 * [where] added at [addedAt]: a profile is a slot that a new profile may take after a deletion, and a figure shows only
 * while both still hold.
 */
internal data class PingFigure(val ms: Int?, val cause: String?, val where: String, val addedAt: Long) {
    fun holdsFor(entry: ProfileEntry): Boolean = where == whereOf(entry) && addedAt == entry.addedAt

    companion object {
        fun of(entry: ProfileEntry, ms: Int? = null, cause: String? = null) = PingFigure(ms, cause, whereOf(entry), entry.addedAt)

        private fun whereOf(entry: ProfileEntry) = "${entry.peer}|${entry.port}|${entry.link}"
    }
}

/** The figures by profile, the rows a press still waits for (their loaders), and whether a press runs («Отменить»). */
internal data class PingState(
    val figures: Map<Int, PingFigure> = emptyMap(),
    val checking: Set<Int> = emptySet(),
    val running: Boolean = false,
) {
    fun figure(entry: ProfileEntry): PingFigure? = figures[entry.index]?.takeIf { it.holdsFor(entry) }
}

/** The press's own words, from resources: no login for the row's relays, a row that could not be checked. */
internal class PingCauses(val noAccessVk: String, val noAccessDion: String, val failed: String) {
    companion object {
        fun of(context: Context) = PingCauses(
            context.getString(R.string.ping_cause_no_access_vk),
            context.getString(R.string.ping_cause_no_access_dion),
            context.getString(R.string.ping_cause_failed),
        )
    }
}

/** What a press of «Пинг» came to. */
internal enum class PingStart { Started, Busy, NoNetwork, Nothing }

/**
 * The lists' «Пинг» (card p3-b9-ping; card p3-ping-light): one press for «Список профилей» and the «Профили» sheet alike —
 * started in either, its figures, its loaders and «Отменить» show in both. A press goes through the rows of the list it
 * was pressed in, all at once (PingCore), the VPN on or off and in any state of a run: it touches nothing of one. Above
 * the screens, as the hash check is: a tab switch or a recreate loses nothing; the figures go with the process (B9-2's
 * trade-off: none of another day is shown as today's).
 */
internal object PingOwner {
    private val mutable = MutableStateFlow(PingState())
    val state: StateFlow<PingState> = mutable
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var job: Job? = null

    /** «Пинг» pressed in a list of [rows]: Home's shown profiles, or every profile of the «Профили» sheet (PL-3, Q3). */
    fun start(context: Context, rows: List<ProfileEntry>): PingStart = start(rows, PingWork.of(context.applicationContext))

    @Synchronized
    internal fun start(rows: List<ProfileEntry>, work: PingWork): PingStart {
        if (mutable.value.running) return PingStart.Busy
        if (rows.isEmpty()) return PingStart.Nothing
        // with no network every row would wait out the press for nothing
        if (!work.online()) return PingStart.NoNetwork
        val mine = Any()
        owner = mine
        mutable.update { it.copy(running = true, checking = rows.mapTo(LinkedHashSet()) { row -> row.index }) }
        job = scope.launch {
            try {
                work.press(rows) { entry, figure, why ->
                    if (record(mine, entry, figure)) work.log("[ПИНГ] ${entry.name}: ${figureLine(figure)}${if (why.isBlank()) "" else " ($why)"}")
                }
            } finally {
                ended(mine)
            }
        }
        return PingStart.Started
    }

    /** The press that runs, so that a press's end never ends the next one's, and one cancelled writes no row. */
    private var owner: Any? = null

    @Synchronized
    private fun record(mine: Any, entry: ProfileEntry, figure: PingFigure): Boolean {
        if (owner !== mine) return false
        mutable.update { it.copy(figures = it.figures + (entry.index to figure), checking = it.checking - entry.index) }
        return true
    }

    /** The press [mine] started ended: the button is «Пинг» again — unless another began meanwhile. */
    @Synchronized
    private fun ended(mine: Any) {
        if (owner !== mine) return
        owner = null
        mutable.update { it.copy(running = false, checking = emptySet()) }
    }

    /**
     * «Отменить»: the press's core is told STOP (its allocations released) and ended; the rows said keep their figures, the
     * others what they had. The button is «Пинг» again once the core has ended.
     */
    fun cancel() {
        job?.cancel()
    }

    private fun figureLine(figure: PingFigure): String = when {
        figure.ms != null -> "${figure.ms} мс"
        figure.cause != null -> figure.cause
        else -> "нет ответа"
    }

    /** For the tests: no figure, no press. */
    internal fun reset() {
        job?.cancel()
        owner = null
        mutable.value = PingState()
    }
}

/** What a press is made with — its words, the network, the press itself, «Логи» — apart from Android for the tests. */
internal class PingWork(
    val causes: PingCauses,
    val online: () -> Boolean,
    val press: suspend (List<ProfileEntry>, (ProfileEntry, PingFigure, String) -> Unit) -> Unit,
    val log: (String) -> Unit,
) {
    companion object {
        fun of(app: Context): PingWork {
            val causes = PingCauses.of(app)
            return PingWork(
                causes, { phoneOnline(app) }, { rows, said -> PingCore.press(app, rows, causes, said) },
                { line -> TunnelManager.updateLog("ping_idle", line, 30, false, LogLevel.PING) },
            )
        }
    }
}

/**
 * The phone's own network can carry a press: a network that is not a VPN and reaches the internet. Not the active
 * network — while connected that is the tunnel's own, up whatever the phone's (the review's Round 8).
 */
@Suppress("DEPRECATION")
private fun phoneOnline(context: Context): Boolean {
    val manager = context.getSystemService(ConnectivityManager::class.java) ?: return true
    return manager.allNetworks.any { network ->
        val caps = manager.getNetworkCapabilities(network) ?: return@any false
        !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }
}

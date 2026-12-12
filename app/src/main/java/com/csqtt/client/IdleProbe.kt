package com.csqtt.client

import android.content.Context
import android.os.SystemClock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.io.InputStream
import java.util.concurrent.TimeUnit
import kotlin.coroutines.cancellation.CancellationException
import kotlin.coroutines.coroutineContext

/**
 * Card p3-b9-ping (P3 plan B9-3): a profile's ping with the VPN off — the profile started as its connection would be, by
 * a core of its own with no VPN interface (the core relays to its local socket with none) and one stream, until the
 * server gave it its tunnel address; then B4b's PROBE times a SYN to the server's DNS through it, and the core is ended
 * as a user's stop ends it. What the run asks of the app on the way is answered as the run answers it: a token
 * (`VK_TOKEN_NEEDED`), and the run's two hand-overs to a new core — «Авто» moving to the account, «С сервера» with no
 * logins going on as «Свой звонок». A captcha is never asked for a check: the row says VK asked one. Nothing of the run
 * is kept.
 */
internal object IdleProbe {
    /** A profile's check ends here with no answer (F-HomePing: «до 60 с на каждый»). */
    const val CAP_MS = 60_000L

    /** The core's own end after STOP: «Свой звонок»'s call finished (its 9 s, rust-client main.rs) and the session's DISCONNECT. */
    private const val CLOSE_MS = 10_000L

    /** A line is cut here: the core writes none this long, and a reader must not grow without end (#19's fix). */
    internal const val LINE_CAP = 64 * 1024

    @Volatile
    internal var current: Process? = null

    /**
     * How many times [kill] was called: a check notes it when it begins, and a core of a check begun before the last kill
     * is never started and never told STOP (the review's F5: a kill can fall between a spawn and [current]).
     */
    @Volatile
    internal var kills = 0L
        private set

    /**
     * A tunnel start (TunnelManager.beginStartRequest, under PingOwner's lock): the check's core ends at once. Not by STOP —
     * the session's DISCONNECT drops every session of the phone on that server, the new run's too (rust-server
     * handle_disconnect, B6).
     */
    fun kill() {
        kills++
        current?.destroyForcibly()
    }

    /** [entry]'s figure; cancelled, its core is ended as a user's stop ends it. */
    suspend fun check(context: Context, entry: ProfileEntry, causes: PingCauses): PingFigure = withContext(Dispatchers.IO) {
        val epoch = kills
        try {
            val app = context.applicationContext
            val store = SettingsStore(app, ProfileScope.Fixed(entry.index))
            val source = readConnectionSource(store).source
                ?: return@withContext PingFigure.of(entry, cause = StopCause.NO_CONNECTION_SOURCE)
            if (!store.csqttLinkMode.first() && store.connectionPasswordState.first().state == StoredSecretState.Unreadable) {
                return@withContext PingFigure.of(entry, cause = StopCause.PASSWORD_UNREADABLE)
            }
            val read = store.runRead()
            when (val run = storedRunParams(store, source, read, System.currentTimeMillis() / 1000L, newTunnelSessionId())) {
                is StoredRun.Refused -> PingFigure.of(entry, cause = run.cause)
                is StoredRun.Ready -> figureOf(entry, probe(app, store, run.params, causes, epoch), causes)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // the review's F4: what a start's restore catches — a store or key store that fails — ends this row, not the app
            PingFigure.of(entry, cause = causes.failed)
        }
    }

    /**
     * The check's core command (the review's F2, the verify's V1): the profile's run with one stream (the core makes it its
     * floor, 3, where it counts by itself) and one a link where the account joins links — whatever the run's command says
     * of either, a VK Teams or Dion-first run's own 3 a link included — never «Динамически»; no -tun-uds and no routing
     * flags: the core relays to its local socket, and nothing of the phone's traffic is its.
     */
    internal fun checkCommand(binary: String, params: TunnelParams): List<String> {
        val one = params.copy(workersPerHash = 1, streamsPerHash = 1)
        val line = coreBaseCommand(binary, one, 1, coreAuthMode(one)).toMutableList()
        line.indexOf("-streams-per-hash").takeIf { it >= 0 }?.let { at -> line[at + 1] = "1" }
        val at = line.indexOf("-tun-uds")
        return if (at < 0) line else line.filterIndexed { i, _ -> i != at && i != at + 1 }
    }

    internal fun figureOf(entry: ProfileEntry, end: CoreEnd, causes: PingCauses): PingFigure = when (end) {
        is CoreEnd.Answer -> tunnelFigure(end.probe, entry, causes)
        is CoreEnd.Cause -> PingFigure.of(entry, cause = end.cause)
        else -> PingFigure.of(entry)
    }

    /** At most one hand-over (the plan's B9-3): a second core's own would end the check with what it said. */
    private suspend fun probe(app: Context, store: SettingsStore, first: TunnelParams, causes: PingCauses, epoch: Long): CoreEnd {
        val deadline = SystemClock.elapsedRealtime() + CAP_MS
        var params = first
        repeat(2) { round ->
            // the account a «С сервера» run with no logins goes on with: the phone's selected one, as the run reads it at
            // its exit (the review's F1)
            val selected = store.vkSelectedAccount.first()
            val process = start(app, store, params, epoch) ?: return CoreEnd.Cause(causes.failed)
            val end = try {
                CoreCheck(params, causes, round == 0, selected, { line -> write(process, line) }, { account, first ->
                    tokenNeededAnswer(store, account, first) {}
                }).run(process.inputStream, deadline - SystemClock.elapsedRealtime())
            } finally {
                close(process, epoch)
            }
            if (end !is CoreEnd.Next) return end
            val next = end.params
            // «Свой звонок» under «Свой аккаунт» enters with the account's token at once, as the run's restart takes it
            params = if (VkIdentity.of(next.vkIdentity) == VkIdentity.Account) next.copy(vkAccessToken = store.vkAccountToken(next.vkAccount)) else next
        }
        return CoreEnd.Cause(causes.failed)
    }

    private suspend fun start(app: Context, store: SettingsStore, params: TunnelParams, epoch: Long): Process? {
        val binary = File(app.applicationInfo.nativeLibraryDir, CsqttConstants.Tunnel.BINARY_NAME)
        if (!binary.isFile) return null
        val hashes = coreHashes(params)
        val deviceKey = store.deviceKey()
        val bootstrap = when {
            params.vkHashMode == CsqttConstants.VkAutoHash.MODE_SERVER -> serverLoginsBootstrapLine(params.serverLogins)
            coreAccountRun(params) -> accountBootstrapLine(params.vkAccessToken, store.vkDeviceId())
            else -> null
        }
        coroutineContext.ensureActive()
        if (kills != epoch) return null
        val process = try {
            ProcessBuilder(checkCommand(binary.absolutePath, params)).directory(app.filesDir).redirectErrorStream(true).apply {
                environment()["LD_LIBRARY_PATH"] = app.applicationInfo.nativeLibraryDir
                environment()[CsqttConstants.Tunnel.PROCESS_ENV_EVENTS] = "1"
                environment()["RAYON_NUM_THREADS"] = "2"
                environment().putAll(coreSecretEnv(params.connectionPassword, hashes, deviceKey))
                environment().putAll(coreLocaleEnv(android.os.LocaleList.getDefault().toLanguageTags()))
            }.start()
        } catch (e: java.io.IOException) {
            return null
        }
        current = process
        // a kill between the check above and [current]: the core is ended before it says a word to anyone
        if (kills != epoch) {
            process.destroyForcibly()
            current = null
            return null
        }
        if (bootstrap != null && !write(process, bootstrap)) {
            process.destroyForcibly()
            return null
        }
        return process
    }

    private fun write(process: Process, line: String): Boolean = runCatching {
        synchronized(process) {
            process.outputStream.write("$line\n".toByteArray(Charsets.UTF_8))
            process.outputStream.flush()
        }
    }.isSuccess

    /** As a user's stop: the own call finished, then STOP; what does not end in [CLOSE_MS] is killed. Killed: not a word. */
    internal suspend fun close(process: Process, epoch: Long) = withContext(NonCancellable + Dispatchers.IO) {
        if (process.isAlive && kills == epoch) write(process, "FINISH_VK_CALLS\nSTOP")
        if (!runCatching { process.waitFor(CLOSE_MS, TimeUnit.MILLISECONDS) }.getOrDefault(false)) {
            process.destroyForcibly()
            runCatching { process.waitFor(2, TimeUnit.SECONDS) }
        }
        runCatching { process.outputStream.close() }
        if (current === process) current = null
    }
}

/** How a check's core ended. [Next]: the run's hand-over («С сервера» with no logins) — a new core with these parameters. */
internal sealed interface CoreEnd {
    data class Answer(val probe: TunnelProbe) : CoreEnd

    data class Cause(val cause: String) : CoreEnd

    data object NoAnswer : CoreEnd

    data class Next(val params: TunnelParams) : CoreEnd
}

/**
 * One core of a check, read line by line ([run]): apart from Android and the process, for the tests. [send] writes a
 * line to the core; [token] is the answer to `VK_TOKEN_NEEDED` for an account (its key, whether the core asks its first).
 * [handOver]: this core may hand over to another; [selected]: the phone's selected VK account, the one «С сервера» with no
 * logins goes on with. «Авто» moving to the account needs no hand-over: at a start the core goes on in its own process
 * (rust-client main.rs, `Took::Runs(None)`), asking its first token here; only a refetch mid-run ends the core
 * (`VK_TEAMS_RESTART`), which a check of 60 s rarely reaches — it reads «Не удалось проверить» then (the review's F3).
 */
internal class CoreCheck(
    private val params: TunnelParams,
    private val causes: PingCauses,
    private val handOver: Boolean,
    private val selected: String,
    private val send: (String) -> Boolean,
    private val token: suspend (account: String, first: Boolean) -> TokenAnswer?,
) {
    private var target: Pair<String, String>? = null
    private var ready = false
    private var asked = false
    private var account = params.vkAccount
    private var hasToken = params.vkAccessToken.isNotBlank()
    private var providerSwitched = false
    private var serverCalls: CoreFatal.ServerCalls? = null

    /**
     * Reads [output] until the answer, a cause, the core's end or [waitMs]. The reading itself is not this call's child: a
     * blocked read ends only with the stream, when the core is closed after this returns.
     */
    suspend fun run(output: InputStream, waitMs: Long): CoreEnd {
        val lines = Channel<String?>(Channel.UNLIMITED)
        val reading = CoroutineScope(Dispatchers.IO)
        reading.launch {
            runCatching {
                output.bufferedReader(Charsets.UTF_8).use { reader ->
                    while (true) lines.trySend(cappedLine(reader, IdleProbe.LINE_CAP) ?: break)
                }
            }
            lines.trySend(null)
        }
        return try {
            withTimeoutOrNull(waitMs.coerceAtLeast(0L)) { readAll(lines) } ?: CoreEnd.NoAnswer
        } finally {
            reading.cancel()
        }
    }

    private suspend fun readAll(lines: Channel<String?>): CoreEnd {
        while (true) {
            val line = lines.receive() ?: return atEnd()
            read(line)?.let { return it }
        }
    }

    /** One line of the core's: an end, or null to read on. */
    internal suspend fun read(line: String): CoreEnd? {
        val text = line.trim()
        if (text == VK_TOKEN_NEEDED) {
            val answer = token(account, !hasToken) ?: return null
            if (!hasToken && answer.token.isNotBlank()) {
                hasToken = true
                account = answer.key
            }
            send(answer.line)
            return null
        }
        if (text.startsWith("CAPTCHA_SOLVE|")) return CoreEnd.Cause(causes.captcha)
        val at = text.indexOf(CsqttConstants.General.CSQTT_EVENT_PREFIX)
        if (at < 0) return null
        return when (val event = TunnelEventParser.parse(text.substring(at))) {
            is TunnelEventParser.Event.Config -> {
                target = probeTarget(event.config) ?: target
                ask()
            }
            is TunnelEventParser.Event.Ready -> {
                ready = true
                ask()
            }
            is TunnelEventParser.Event.Probe -> CoreEnd.Answer(TunnelProbe(event.result, event.ms, event.target))
            is TunnelEventParser.Event.CaptchaRequest -> CoreEnd.Cause(causes.captcha)
            // card p3-dion-account: «Свой звонок»'s own Dion room is dead — the core waits for the run to make a new one, which a
            // check does not (it keeps nothing of the run): the row says so now, not after the cap (the rebase check's R2)
            is TunnelEventParser.Event.CallUnavailable ->
                if (coreOwnRoom(params) && CallLinks.isDion(event.hash)) CoreEnd.Cause(StopCause.DION_ROOMS_DEAD) else null
            is TunnelEventParser.Event.Provider -> {
                providerSwitched = true
                null
            }
            is TunnelEventParser.Event.Error -> if (event.fatal) fatal(event) else null
            else -> null
        }
    }

    private fun ask(): CoreEnd? {
        val (tunnel, dns) = target ?: return null
        if (!ready || asked) return null
        asked = true
        if (!send("PROBE|$tunnel|$dns|$PROBE_PORT")) return CoreEnd.Cause(causes.failed)
        return null
    }

    /** A run's fatal word, as RunKeeps reads it — the words only, never the run's handling (no account unselected). */
    private fun fatal(event: TunnelEventParser.Event.Error): CoreEnd? {
        val accountLinks = coreAuthMode(params) != CsqttConstants.VkAuth.MODE_ACCOUNT || coreHashes(params).any(CallLinks::isVk)
        return when (val fatal = RunKeeps.onFatal(event.code, event.message, VkIdentity.of(params.vkIdentity), accountLinks, providerSwitched)) {
            is CoreFatal.Stop -> CoreEnd.Cause(fatal.cause)
            is CoreFatal.Hold -> CoreEnd.Cause(StopCause.vkCallsNotCreated(fatal.refusal))
            // decided at the core's end, as the run decides it (RunKeeps.serverCallsExit)
            is CoreFatal.ServerCalls -> {
                serverCalls = fatal
                null
            }
        }
    }

    /** The core ended before an answer: the run's hand-over, once, or what the check could not do. */
    internal fun atEnd(): CoreEnd {
        val word = serverCalls
        if (word != null) {
            return when (val exit = RunKeeps.serverCallsExit(word, selected, VkIdentity.of(params.vkIdentity))) {
                is ServerCallsExit.Stop -> CoreEnd.Cause(exit.cause)
                is ServerCallsExit.OwnCall -> if (handOver) CoreEnd.Next(serverFallbackParams(params, exit.account, "")) else CoreEnd.Cause(causes.failed)
            }
        }
        return CoreEnd.Cause(causes.failed)
    }

    private companion object {
        const val VK_TOKEN_NEEDED = "VK_TOKEN_NEEDED"
        const val PROBE_PORT = 53
    }
}

/** A line of at most [cap] characters: the rest of a longer one is read past. Null at the stream's end. */
internal fun cappedLine(reader: java.io.Reader, cap: Int): String? {
    val line = StringBuilder()
    var any = false
    while (true) {
        val c = reader.read()
        if (c < 0) return if (any) line.toString() else null
        any = true
        if (c == '\n'.code) return line.toString()
        if (line.length < cap) line.append(c.toChar())
    }
}

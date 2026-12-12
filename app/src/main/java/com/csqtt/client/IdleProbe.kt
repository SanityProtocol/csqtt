package com.csqtt.client

import android.content.Context
import android.os.SystemClock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.io.InputStream
import java.util.concurrent.TimeUnit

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

    /** The core [kill] ended: its close says nothing more to it. */
    @Volatile
    private var killed: Process? = null

    /**
     * A tunnel start (TunnelManager.beginStartRequest): the check's core ends at once. Not by STOP — the session's
     * DISCONNECT drops every session of the phone on that server, the new run's too (rust-server handle_disconnect, B6).
     */
    fun kill() {
        val process = current ?: return
        killed = process
        process.destroyForcibly()
    }

    /** [entry]'s figure; cancelled, its core is ended as a user's stop ends it. */
    suspend fun check(context: Context, entry: ProfileEntry, causes: PingCauses): PingFigure = withContext(Dispatchers.IO) {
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
            is StoredRun.Ready -> figureOf(entry, probe(app, store, checkParams(run.params), causes), causes)
        }
    }

    /** A check's core takes one stream: the profile's count is a run's, not a ping's. */
    internal fun checkParams(params: TunnelParams): TunnelParams = params.copy(workersPerHash = 1, streamsPerHash = 1)

    internal fun figureOf(entry: ProfileEntry, end: CoreEnd, causes: PingCauses): PingFigure = when (end) {
        is CoreEnd.Answer -> tunnelFigure(end.probe, entry, causes)
        is CoreEnd.Cause -> PingFigure.of(entry, cause = end.cause)
        else -> PingFigure.of(entry)
    }

    /** At most one hand-over (the plan's B9-3): a second core's own would end the check with what it said. */
    private suspend fun probe(app: Context, store: SettingsStore, first: TunnelParams, causes: PingCauses): CoreEnd {
        val deadline = SystemClock.elapsedRealtime() + CAP_MS
        var params = first
        repeat(2) { round ->
            val process = start(app, store, params) ?: return CoreEnd.Cause(causes.failed)
            val end = try {
                CoreCheck(params, causes, round == 0, { line -> write(process, line) }, { account, first ->
                    tokenNeededAnswer(store, account, first) {}
                }).run(process.inputStream, deadline - SystemClock.elapsedRealtime())
            } finally {
                close(process)
            }
            if (end !is CoreEnd.Next) return end
            val next = end.params
            params = if (next.serverFallback && VkIdentity.of(next.vkIdentity) == VkIdentity.Account) {
                next.copy(vkAccessToken = runCatching { store.vkAccountToken(next.vkAccount) }.getOrDefault(""))
            } else {
                next
            }
        }
        return CoreEnd.Cause(causes.failed)
    }

    private suspend fun start(app: Context, store: SettingsStore, params: TunnelParams): Process? {
        val binary = File(app.applicationInfo.nativeLibraryDir, CsqttConstants.Tunnel.BINARY_NAME)
        if (!binary.isFile) return null
        val hashes = coreHashes(params)
        // no -tun-uds and no routing flags: the core relays to its local socket, and nothing of the phone's traffic is its
        val command = coreBaseCommand(binary.absolutePath, params, coreStreams(params, hashes), coreAuthMode(params))
            .filterNot { it == "-dynamic-workers" }
            .let { line -> line.indexOf("-tun-uds").takeIf { it >= 0 }?.let { at -> line.filterIndexed { i, _ -> i != at && i != at + 1 } } ?: line }
        val deviceKey = runCatching { store.deviceKey() }.getOrDefault("")
        val process = runCatching {
            ProcessBuilder(command).directory(app.filesDir).redirectErrorStream(true).apply {
                environment()["LD_LIBRARY_PATH"] = app.applicationInfo.nativeLibraryDir
                environment()[CsqttConstants.Tunnel.PROCESS_ENV_EVENTS] = "1"
                environment()["RAYON_NUM_THREADS"] = "2"
                environment().putAll(coreSecretEnv(params.connectionPassword, hashes, deviceKey))
                environment().putAll(coreLocaleEnv(android.os.LocaleList.getDefault().toLanguageTags()))
            }.start()
        }.getOrNull() ?: return null
        current = process
        val bootstrap = when {
            params.vkHashMode == CsqttConstants.VkAutoHash.MODE_SERVER -> serverLoginsBootstrapLine(params.serverLogins)
            coreAccountRun(params) -> accountBootstrapLine(params.vkAccessToken, runCatching { store.vkDeviceId() }.getOrDefault(""))
            else -> null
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

    /** As a user's stop: the own call finished, then STOP; what does not end in [CLOSE_MS] is killed. */
    internal suspend fun close(process: Process) = withContext(NonCancellable + Dispatchers.IO) {
        if (process.isAlive && killed !== process) write(process, "FINISH_VK_CALLS\nSTOP")
        if (!runCatching { process.waitFor(CLOSE_MS, TimeUnit.MILLISECONDS) }.getOrDefault(false)) {
            process.destroyForcibly()
            runCatching { process.waitFor(2, TimeUnit.SECONDS) }
        }
        runCatching { process.outputStream.close() }
        if (current === process) current = null
        if (killed === process) killed = null
    }
}

/** How a check's core ended. [Next]: the run's hand-over — a new core with these parameters. */
internal sealed interface CoreEnd {
    data class Answer(val probe: TunnelProbe) : CoreEnd

    data class Cause(val cause: String) : CoreEnd

    data object NoAnswer : CoreEnd

    data class Next(val params: TunnelParams) : CoreEnd
}

/**
 * One core of a check, read line by line ([run]): apart from Android and the process, for the tests. [send] writes a
 * line to the core; [token] is the answer to `VK_TOKEN_NEEDED` for an account (its key, whether the core asks its first).
 * [handOver]: this core may hand over to another.
 */
internal class CoreCheck(
    private val params: TunnelParams,
    private val causes: PingCauses,
    private val handOver: Boolean,
    private val send: (String) -> Boolean,
    private val token: suspend (account: String, first: Boolean) -> TokenAnswer?,
) {
    private var target: Pair<String, String>? = null
    private var ready = false
    private var asked = false
    private var account = params.vkAccount
    private var hasToken = params.vkAccessToken.isNotBlank()
    private var onAccount = false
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
            is TunnelEventParser.Event.Identity -> {
                if (event.identity == "account") onAccount = true
                null
            }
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
            return when (val exit = RunKeeps.serverCallsExit(word, params.vkAccount, VkIdentity.of(params.vkIdentity))) {
                is ServerCallsExit.Stop -> CoreEnd.Cause(exit.cause)
                is ServerCallsExit.OwnCall -> if (handOver) CoreEnd.Next(serverFallbackParams(params, exit.account, "")) else CoreEnd.Cause(causes.failed)
            }
        }
        if (onAccount && VkIdentity.of(params.vkIdentity) != VkIdentity.Account) {
            return if (handOver) CoreEnd.Next(onTheAccount(params)) else CoreEnd.Cause(causes.failed)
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

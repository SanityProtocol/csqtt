package com.csqtt.client

import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.InputStream
import java.util.concurrent.TimeUnit

/**
 * Card p3-ping-light (P3 plan PL-3, PL-5): one press of «Пинг» — every row of the list it was pressed in at once, by one
 * core of its own (`client -ping`, rust-client ping.rs): one allocation a login on its provider's relays, each server's
 * card-6 check timed, a server before card 6 timed by its flight to a hello. No session on any server and no call of the
 * profile's — a «С сервера» row goes through its own logins, any other through its family's guest (a VK Teams guest for
 * VK's relays, a Dion guest of a room the phone holds for Dion's): so the VPN on or off, a start under way, nothing of a
 * run is touched (design V47's three reasons gone). A row's figure is its server's distance through those relays — not
 * whether the profile's own way in works, which a start says.
 */
internal object PingCore {
    /** The press ends here whatever it still waits for (the core ends its own at 25 s). */
    const val CAP_MS = 35_000L

    /** «Отменить»: the core releases its allocations on STOP; what has not ended by then is killed. */
    private const val STOP_MS = 2_000L

    /** A line is cut here: the core writes none this long, and a reader must not grow without end (#19's fix). */
    internal const val LINE_CAP = 64 * 1024

    /**
     * The press of [rows]: each row's figure to [said] as its answer comes, with the core's reason when it gives one (for
     * «Логи»). A row with no server to ping says why at once; a row the core said nothing of by its end has no answer.
     * Cancelled, the core is told STOP and the rows not yet said are left as they were.
     */
    suspend fun press(context: Context, rows: List<ProfileEntry>, causes: PingCauses, said: (ProfileEntry, PingFigure, String) -> Unit) =
        withContext(Dispatchers.IO) {
            val app = context.applicationContext
            val targets = readTargets(rows, causes, said) { entry -> pingTarget(SettingsStore(app, ProfileScope.Fixed(entry.index)), entry.index) }
            if (targets.isEmpty()) return@withContext
            val byRow = rows.associateBy { it.index }
            val process = start(app, targets)
            if (process == null) {
                for (target in targets) byRow[target.row]?.let { said(it, PingFigure.of(it, cause = causes.failed), "") }
                return@withContext
            }
            try {
                follow(process.inputStream, targets, byRow, causes, CAP_MS, said)
            } finally {
                close(process)
            }
        }

    /**
     * Each of [rows] read by [read] for the press: a row with no server to ping says why at once, a row whose reading
     * throws (a store, a key store) «Не удалось проверить». A cancel («Отменить») is no failure: it ends the reading, the
     * rows not read left as they were (the review's F1 — B9's check rethrew it too).
     */
    internal suspend fun readTargets(
        rows: List<ProfileEntry>,
        causes: PingCauses,
        said: (ProfileEntry, PingFigure, String) -> Unit,
        read: suspend (ProfileEntry) -> PingRead,
    ): List<PingTarget> {
        val targets = mutableListOf<PingTarget>()
        for (entry in rows) {
            val got = try {
                read(entry)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                null
            }
            when (got) {
                is PingRead.Target -> targets += got.target
                is PingRead.Refused -> said(entry, PingFigure.of(entry, cause = got.cause), "")
                null -> said(entry, PingFigure.of(entry, cause = causes.failed), "")
            }
        }
        return targets
    }

    /**
     * The press's answers from the core's [output], each row's once, as they come; when the core has ended or [waitMs] ran
     * out, every row it said nothing of has no answer. Cancelled («Отменить»), the rows not said are left as they were.
     */
    internal suspend fun follow(
        output: InputStream,
        targets: List<PingTarget>,
        byRow: Map<Int, ProfileEntry>,
        causes: PingCauses,
        waitMs: Long,
        said: (ProfileEntry, PingFigure, String) -> Unit,
    ) {
        val left = targets.associateByTo(LinkedHashMap()) { it.row }
        read(output, waitMs) { event ->
            val target = left.remove(event.row) ?: return@read
            val entry = byRow[event.row] ?: return@read
            said(entry, event.figure(entry, target.dion, causes), event.why)
        }
        for (target in left.values) byRow[target.row]?.let { said(it, PingFigure.of(it), "") }
    }

    private suspend fun start(app: Context, targets: List<PingTarget>): Process? {
        val binary = File(app.applicationInfo.nativeLibraryDir, CsqttConstants.Tunnel.BINARY_NAME)
        if (!binary.isFile) return null
        val deviceKey = SettingsStore(app).deviceKey()
        val process = try {
            ProcessBuilder(binary.absolutePath, "-ping").directory(app.filesDir).redirectErrorStream(true).apply {
                environment()["LD_LIBRARY_PATH"] = app.applicationInfo.nativeLibraryDir
                environment()[CsqttConstants.Tunnel.PROCESS_ENV_EVENTS] = "1"
                environment()["RAYON_NUM_THREADS"] = "2"
                environment().putAll(coreSecretEnv("", emptyList(), deviceKey))
                environment().putAll(coreLocaleEnv(android.os.LocaleList.getDefault().toLanguageTags()))
            }.start()
        } catch (e: java.io.IOException) {
            return null
        }
        val written = runCatching {
            process.outputStream.write((targets.joinToString("") { it.line() + "\n" } + "$PING_GO\n").toByteArray(Charsets.UTF_8))
            process.outputStream.flush()
        }.isSuccess
        if (!written) {
            process.destroyForcibly()
            return null
        }
        return process
    }

    /** As «Отменить» or the cap ends it: STOP (the core releases its allocations), then killed after [STOP_MS]. */
    private suspend fun close(process: Process) = withContext(NonCancellable + Dispatchers.IO) {
        if (process.isAlive) runCatching {
            process.outputStream.write("STOP\n".toByteArray(Charsets.UTF_8))
            process.outputStream.flush()
        }
        if (!runCatching { process.waitFor(STOP_MS, TimeUnit.MILLISECONDS) }.getOrDefault(false)) {
            process.destroyForcibly()
            runCatching { process.waitFor(2, TimeUnit.SECONDS) }
        }
        runCatching { process.outputStream.close() }
    }

    /**
     * Reads [output] until its end or [waitMs], each `PING` event to [said]. The reading itself is not this call's child: a
     * blocked read ends only with the stream, when the core is closed after this returns. False: the time ran out.
     */
    internal suspend fun read(output: InputStream, waitMs: Long, said: (PingEvent) -> Unit): Boolean {
        val lines = Channel<String?>(Channel.UNLIMITED)
        val reading = CoroutineScope(Dispatchers.IO)
        reading.launch {
            runCatching {
                output.bufferedReader(Charsets.UTF_8).use { reader ->
                    while (true) lines.trySend(cappedLine(reader, LINE_CAP) ?: break)
                }
            }
            lines.trySend(null)
        }
        return try {
            withTimeoutOrNull(waitMs.coerceAtLeast(0L)) {
                while (true) {
                    val line = lines.receive() ?: break
                    PingEvent.of(line)?.let(said)
                }
                true
            } ?: false
        } finally {
            reading.cancel()
        }
    }

    private const val PING_GO = "PING_GO"
}

/** A row as the core's press takes it (ping.rs `Target`): its server, and where its relays' login comes from. */
internal data class PingTarget(
    val row: Int,
    val peer: String,
    val password: String,
    /** the row starts on Dion: Dion's relays, a Dion guest of one of [rooms] when the row holds no logins of its own */
    val dion: Boolean,
    /** «С сервера»: the server's logins the profile holds (shared/turn_logins.rs), "" for none */
    val logins: String = "",
    /** the Dion rooms the row's guest may join, in order: its links' rooms, then the phone's own kept room */
    val rooms: List<String> = emptyList(),
) {
    fun line(): String {
        val json = JSONObject().put("row", row.toString()).put("peer", peer).put("password", password)
        if (dion) json.put("dion", true)
        if (rooms.isNotEmpty()) json.put("rooms", JSONArray(rooms))
        if (logins.isNotBlank()) runCatching { json.put("logins", JSONObject(logins)) }
        return "PING_TARGET:$json"
    }
}

internal sealed interface PingRead {
    data class Target(val target: PingTarget) : PingRead

    /** No server to ping: no connection, or a password the key store cannot read — a start's own words. */
    data class Refused(val cause: String) : PingRead
}

/**
 * A row read for its server alone (PL-3; the review's Rounds 2, 9): never through a START's builder (`storedRunParams`
 * resolves the account's token and makes the phone's Dion room when none is kept) — the kept room is read, never made.
 */
internal suspend fun pingTarget(store: SettingsStore, row: Int): PingRead {
    val source = readConnectionSource(store).source ?: return PingRead.Refused(StopCause.NO_CONNECTION_SOURCE)
    if (!store.csqttLinkMode.first() && store.connectionPasswordState.first().state == StoredSecretState.Unreadable) {
        return PingRead.Refused(StopCause.PASSWORD_UNREADABLE)
    }
    val read = store.runRead()
    val access = VkAccess.of(read.hashMode, sanitizeVkAuthMode(read.settings.vkAuthMode))
    val logins = if (access == VkAccess.Server) store.serverLogins(source.peer, source.password) else ""
    // as ownStart reads them: the selected VK account, and the phone's room — the kept one only (a press makes none)
    val vkSelected = store.vkAccessToken.first().isNotBlank()
    val ownRoom = keptOwnRoom(store)
    val (dion, rooms) = pingFamily(access, read.settings.provider, read.identity, CallLinks.split(source.hashes), logins, ownRoom, vkSelected)
    return PingRead.Target(PingTarget(row, source.peer, source.password, dion, logins, rooms))
}

/** The phone's own Dion room as kept (card p3-dion-account), its link; "" for none — never made here. */
private suspend fun keptOwnRoom(store: SettingsStore): String {
    val key = store.dionSelectedAccount() ?: return ""
    return store.dionEntry(key)?.room.orEmpty().takeIf(DionApi::slugOk)?.let(DionApi::link).orEmpty()
}

/**
 * A row's family as its run would start (PL-3): Dion — «С сервера» whose logins are Dion's; «Свой звонок» whose own call
 * goes on Dion ([ownCall] as a start decides it, with the phone's KEPT room as its Dion — a press makes none; the
 * review's F6); «По ссылкам» whose main is Dion (rule 2, [Held.dionMain]) — else VK's relays (VK Teams' are VK's). And
 * the Dion rooms a Dion row's guest may join, in order: its links' rooms, then the phone's own kept room (the review's F4).
 */
internal fun pingFamily(
    access: VkAccess,
    provider: String,
    identity: VkIdentity,
    links: List<String>,
    serverLogins: String,
    ownRoom: String,
    vkSelected: Boolean,
): Pair<Boolean, List<String>> {
    val dion = when (access) {
        VkAccess.Server -> loginsOnDion(serverLogins)
        VkAccess.Around -> ownCall(provider, identity, vkSelected, dionUsable = ownRoom.isNotEmpty()).main == Provider.DION
        VkAccess.Hashes -> Held.of(links, provider).dionMain(identity)
    }
    if (!dion) return false to emptyList()
    val rooms = (if (access == VkAccess.Hashes) links.filter(CallLinks::isDion) else emptyList()) + listOfNotNull(ownRoom.ifEmpty { null })
    return true to rooms.distinct()
}

/** One `PING` event of the core's (ping.rs `Outcome`). */
internal data class PingEvent(val row: Int, val result: String, val ms: Int?, val why: String) {
    fun figure(entry: ProfileEntry, dion: Boolean, causes: PingCauses): PingFigure = when (result) {
        "answer" -> PingFigure.of(entry, ms = ms)
        "no_answer" -> PingFigure.of(entry)
        "no_access" -> PingFigure.of(entry, cause = if (dion) causes.noAccessDion else causes.noAccessVk)
        else -> PingFigure.of(entry, cause = causes.failed)
    }

    companion object {
        private const val KIND = "PING|"

        fun of(line: String): PingEvent? {
            val at = line.indexOf(CsqttConstants.General.CSQTT_EVENT_PREFIX + KIND)
            if (at < 0) return null
            val json = runCatching {
                JSONObject(line.substring(at + CsqttConstants.General.CSQTT_EVENT_PREFIX.length + KIND.length).trim())
            }.getOrNull() ?: return null
            val row = json.optString("row").toIntOrNull() ?: return null
            val ms = if (json.has("ms") && !json.isNull("ms")) json.optInt("ms") else null
            return PingEvent(row, json.optString("result"), ms, json.optString("why"))
        }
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

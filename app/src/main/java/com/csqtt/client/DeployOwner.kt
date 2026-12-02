package com.csqtt.client

import android.content.Context
import com.csqtt.deploy.bundle.Bundle
import com.csqtt.deploy.plan.Version
import com.csqtt.deploy.run.Coordinator
import com.csqtt.deploy.run.DeployState
import com.csqtt.deploy.run.FileStateStore
import com.csqtt.deploy.ssh.HostKeyChanged
import com.csqtt.deploy.ssh.HostKeyPins
import com.csqtt.deploy.ssh.Privilege
import com.csqtt.deploy.ssh.PrivilegeError
import com.csqtt.deploy.ssh.RootRunner
import com.csqtt.deploy.ssh.SshAuth
import com.csqtt.deploy.ssh.SshError
import com.csqtt.deploy.ssh.SshFailure
import com.csqtt.deploy.ssh.SshSession
import com.csqtt.deploy.ssh.SshTarget
import com.csqtt.deploy.ssh.asRemote
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.bouncycastle.jce.provider.BouncyCastleProvider
import org.json.JSONObject
import java.io.Closeable
import java.io.File
import java.security.Security
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * One check of a VPS: the engine's on a phone ([EngineChecker]); a test answers with a report the zoo recorded.
 * Blocking. [stage] is told as the check moves on, with how it became root once that is known; [opened] is given the
 * session while it is open (null after), for a cancel to close. Returns the inspection's report, its marker lines alone.
 * Throws HostKeyChanged, SshError, PrivilegeError.
 */
internal fun interface Checker {
    fun check(access: VpsAccess, pins: HostKeyPins, stage: (CheckStage, RootWay?) -> Unit, opened: (Closeable?) -> Unit): String
}

/** deploy-cli's own path (its `inspect`): sign in, become root, run the bundle's inspection, read nothing but its lines. */
internal object EngineChecker : Checker {
    private val provider = AtomicBoolean(false)

    /**
     * The full Bouncy Castle goes first among the providers, once — as the 2.5 app did before every SSH session of its
     * deploy (Android's own «BC» is a cut-down one). Kept as it was; no test of this card shows that today's Android
     * still needs it: on the bench's Android 16 an Ed25519 key reads and a client is made without it
     * (EngineOnDeviceTest stays green), and the key exchange, where sshj asks for X25519, needs a server to meet.
     */
    internal fun fullBouncyCastle() {
        if (provider.compareAndSet(false, true)) {
            Security.removeProvider("BC")
            Security.insertProviderAt(BouncyCastleProvider(), 1)
        }
    }

    internal fun target(access: VpsAccess): SshTarget = SshTarget(
        access.host.trim(), access.sshPort.trim().toIntOrNull() ?: 0, access.login.trim(),
        if (access.byKey) {
            SshAuth.Key(access.privateKey, access.keyPassphrase.ifEmpty { null }, access.certificate.ifBlank { null })
        } else {
            SshAuth.Password(access.password)
        },
    )

    override fun check(access: VpsAccess, pins: HostKeyPins, stage: (CheckStage, RootWay?) -> Unit, opened: (Closeable?) -> Unit): String {
        fullBouncyCastle()
        stage(CheckStage.Connecting, null)
        val session = SshSession.open(target(access), pins)
        opened(session)
        try {
            val remote = session.asRemote()
            stage(CheckStage.Elevating, null)
            // with a key the password is sudo's; a password login has the one password for both
            val privilege = Privilege.detect(remote, access.password.ifEmpty { null })
            stage(CheckStage.Inspecting, if (privilege is Privilege.Root) RootWay.Root else RootWay.Sudo)
            val result = RootRunner(remote, privilege)
                .runScript(Bundle.bytes("lib/marker.sh") + Bundle.bytes("inspect.sh"), emptyList(), deadlineMs = 60_000)
            // the report as the engine's own test data keeps it: the marker lines, a login banner's noise dropped
            return result.stdoutText.lines().filter { it.startsWith("CSQTT_") }.joinToString("\n", postfix = "\n")
        } finally {
            opened(null)
            runCatching { session.close() }
        }
    }
}

/** What «Сервер» draws for one VPS. Only [KeyChanged] and [Checked] outlive the process: the questions (rule 9). */
internal sealed interface VpsState {
    /** Nothing is known of it: never checked, or what was known is no longer kept. */
    data object Unchecked : VpsState

    data class Checking(val progress: CheckProgress, val startedAtMs: Long) : VpsState

    data class Failed(val progress: CheckProgress, val atMs: Long, val tookMs: Long) : VpsState

    /** D1: the server presented another key than the one remembered for it. A question until it is answered. */
    data class KeyChanged(val host: String, val port: Int, val pinned: String, val presented: String) : VpsState

    /** The question's answer was «Отмена»: nothing was sent to the server, and nothing is known of it. */
    data object KeyRefused : VpsState

    /** The inspection is in, and its list is open: the choice the user has not made yet (K0). */
    data class Checked(val box: ServerBox, val atSeconds: Long) : VpsState
}

/** The check's lines in «Логи». */
internal interface DeployLog {
    fun begin(line: String)
    fun info(line: String)
    fun ok(line: String)
    fun error(line: String)

    object App : DeployLog {
        override fun begin(line: String) = TunnelManager.beginDeployLog(line)
        override fun info(line: String) = TunnelManager.addDeployInfoLog(line)
        override fun ok(line: String) = TunnelManager.addDeploySuccessLog(line)
        override fun error(line: String) = TunnelManager.addDeployErrorLog(line)
    }
}

/**
 * The deploy's owner (APP-PLAN §4.2 rules 8 and 9; P3 B4a): a check runs here, whatever screen is open, and what it
 * ends in is kept here — one engine [Coordinator] per VPS record, its state in a file of the app's own
 * (`files/deploy/<vps>.state`), so a question is there again after the process died. The screens only draw [states].
 * B4a checks; the runs a choice starts are B4b's.
 */
internal class DeployOwner(
    private val questions: Questions,
    private val dir: File,
    private val pins: HostKeyPins,
    private val access: suspend (Int) -> VpsAccess?,
    carried: () -> Version,
    private val log: DeployLog = DeployLog.App,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
    private val now: () -> Long = System::currentTimeMillis,
) {
    /** What runs a check. A device test puts its own here: there is no VPS to sign in to. */
    @Volatile
    internal var checker: Checker = EngineChecker

    /**
     * The server build this app carries: what «Обновить» is offered against. A device test names its own — the
     * worktree's asset is whatever cores were last put there, a release's is the cores it was built with.
     */
    @Volatile
    internal var carried: () -> Version = carried

    private val shown = MutableStateFlow<Map<Int, VpsState>>(emptyMap())
    val states: StateFlow<Map<Int, VpsState>> = shown.asStateFlow()

    /**
     * Where «Сервер» stands, for the session and never stored: the VPS the user is on ([picked]: the one the tab last
     * showed, or a question's card led to), and the access form open over it ([form]: [NEW_VPS], or a record's index to change its access).
     */
    val picked = MutableStateFlow<Int?>(null)
    val form = MutableStateFlow<String?>(null)

    private val loaded = MutableStateFlow(false)

    /** [states] holds what was kept for the store's records: until then a VPS with a question would read as unchecked. */
    val ready: StateFlow<Boolean> = loaded.asStateFlow()

    private val working = MutableStateFlow(false)

    /** A check is under way: the phone is kept awake for it (TunnelLocks), and «Логи» follows its lines. */
    val busy: StateFlow<Boolean> = working.asStateFlow()

    private val lock = Any()
    private val coordinators = HashMap<Int, Coordinator>()
    private val records = HashMap<Int, VpsEntry>()

    /** The check that may still write VPS n's state: a cancelled one, or one a newer took the place of, writes nothing. */
    private val runs = HashMap<Int, Any>()
    private val sessions = ConcurrentHashMap<Int, Closeable>()

    /** Follows the store's VPS records: what is kept for a record that is gone goes, and the questions take the names. */
    fun follow(entries: Flow<List<VpsEntry>>) {
        scope.launch { entries.collect { records(it) } }
    }

    /** The VPS records as the store has them now: see [follow]. */
    internal fun records(entries: List<VpsEntry>) {
        synchronized(lock) {
            val known = entries.associateBy { it.index }
            // a record being checked is left alone: «Проверить сервер» stores a new record and checks it at once, and the
            // list that names it may come a moment after an older one
            val gone = ((records.keys + keptIndices()) - known.keys).filterNot { it in runs }
            // a record that signs in somewhere else now (a backup restored over it) is another VPS: what was found on
            // the one before is not this one's
            val moved = known.values.filter { entry ->
                records[entry.index]?.let { it.host != entry.host || it.sshPort != entry.sshPort } == true && entry.index !in runs
            }.map { it.index }
            for (index in gone + moved) forget(index)
            records.keys.retainAll { it in known || it in runs }
            records.putAll(known)
            val next = HashMap<Int, VpsState>()
            for ((index, entry) in records) next[index] = shown.value[index]?.takeIf { index !in moved } ?: restored(entry)
            shown.value = next
            ask()
            loaded.value = true
        }
    }

    private fun keptIndices(): Set<Int> =
        dir.list().orEmpty().mapNotNullTo(HashSet()) { it.removeSuffix(".state").removeSuffix(".state.new").toIntOrNull() }

    private fun coordinator(index: Int): Coordinator = coordinators.getOrPut(index) {
        dir.mkdirs()
        val file = File(dir, "$index.state")
        try {
            Coordinator(FileStateStore(file))
        } catch (_: Exception) {
            // a file that does not read (cut short by a full disk) is nothing kept: the VPS reads as never checked
            file.delete()
            Coordinator(FileStateStore(file))
        }
    }

    /** What the engine kept for [entry], as the screens draw it. A report this build cannot read whole is dropped. */
    private fun restored(entry: VpsEntry): VpsState = when (val kept = coordinator(entry.index).state) {
        is DeployState.HostKeyChanged -> VpsState.KeyChanged(entry.host, entry.sshPort, kept.pinned, kept.presented)
        is DeployState.Choosing -> ServerBox.from(kept.report, carried(), kept.checkedAt, kept.draft)
            ?.takeIf { it.opensList }?.let { VpsState.Checked(it, kept.checkedAt) }
            ?: VpsState.Unchecked.also { coordinator(entry.index).move(DeployState.Idle) }
        // a run's states are B4b's; nothing else is kept
        else -> VpsState.Unchecked
    }

    private fun forget(index: Int) {
        coordinators.remove(index)
        File(dir, "$index.state").delete()
        File(dir, "$index.state.new").delete()
        questions.settle(questionId(index))
    }

    private fun set(index: Int, state: VpsState) {
        if (index !in records) return
        shown.update { it + (index to state) }
        ask()
    }

    /** Rule 9: a checked VPS and a changed host key are questions, from here until answered or replaced. */
    private fun ask() {
        for ((index, entry) in records) {
            when (val state = shown.value[index]) {
                is VpsState.Checked -> questions.ask(
                    Question(questionId(index), QuestionPlace.Server, serverQuestionTitle(entry.name, entry.host), serverQuestionText(state.box), "Выбрать"),
                )
                is VpsState.KeyChanged -> questions.ask(
                    Question(
                        questionId(index), QuestionPlace.Server, "SSH-ключ сервера изменился",
                        "${state.host}:${state.port} предъявил другой ключ, чем при первом подключении.", "Ответить",
                    ),
                )
                else -> questions.settle(questionId(index))
            }
        }
    }

    /** «Проверить сервер», «Проверить снова», «Повторить»: one check of VPS [index] at a time. It changes nothing there. */
    fun check(index: Int) {
        val run = Any()
        synchronized(lock) {
            if (index in runs) return
            runs[index] = run
            working.value = true
            // whatever was kept is replaced by this check, also when it fails: a question about an older inspection
            // does not stand beside a newer failure
            coordinator(index).move(DeployState.Connecting)
            scope.launch { runCheck(index, run) }
        }
    }

    private suspend fun runCheck(index: Int, run: Any) {
        val started = now()
        // a record that is gone, or whose secrets no longer read: there is nothing to sign in with
        val access = runCatching { access(index) }.getOrNull()
        if (access == null) {
            end(index, run, VpsState.Unchecked)
            return
        }
        // a record that lacks what its login signs in with (an older form's half-filled slot) is not dialled with an
        // empty password: its access form opens instead, and «Проверить сервер» there says what is missing
        if (if (access.byKey) access.privateKey.isBlank() else access.password.isEmpty()) {
            end(index, run, VpsState.Unchecked)
            form.value = index.toString()
            return
        }
        var progress = CheckProgress("${access.login.trim()}@${access.host.trim()}:${access.sshPort.trim()}", access.byKey, CheckStage.Connecting)
        fun failed(with: CheckProgress, line: String) = synchronized(lock) {
            // a cancelled check ends in its session's closing: that is no failure to tell of
            if (runs[index] !== run) return@synchronized
            log.error(line)
            end(index, run, VpsState.Failed(with, now(), now() - started))
        }
        synchronized(lock) {
            if (runs[index] !== run) return
            // a record stored a moment ago, which the store's list has not named here yet
            if (index !in records) {
                records[index] = VpsEntry(
                    index, access.name.trim(), access.host.trim(), access.sshPort.trim().toIntOrNull() ?: 0, access.login.trim(), access.byKey, emptyList(),
                )
            }
            set(index, VpsState.Checking(progress, started))
        }
        log.begin("Проверка сервера ${access.host.trim()}")
        try {
            val report = checker.check(
                access, pins,
                stage = { stage, root ->
                    progress = progress.copy(stage = stage, root = root ?: progress.root)
                    synchronized(lock) {
                        if (runs[index] === run) {
                            if (stage == CheckStage.Elevating) log.info("SSH: вход " + if (access.byKey) "по ключу" else "по паролю")
                            if (stage == CheckStage.Inspecting) coordinator(index).move(DeployState.Inspecting)
                            set(index, VpsState.Checking(progress, started))
                        }
                    }
                },
                opened = { session ->
                    val mine = synchronized(lock) {
                        (runs[index] === run).also { if (it) { if (session == null) sessions.remove(index) else sessions[index] = session } }
                    }
                    // a check cancelled before its session was open: closed the moment it opens, so the check ends there
                    // and never takes a later check's session out of the way
                    if (!mine) session?.let { runCatching { it.close() } }
                },
            )
            val at = now() / 1000
            val box = ServerBox.checked(report, carried(), at)
            when {
                box == null -> failed(progress.copy(stage = CheckStage.Ended, broken = true), "Отчёт проверки пришёл не целиком")
                !box.opensList -> failed(
                    progress.copy(stage = CheckStage.Ended, box = box),
                    "Проверка: " + box.stops.joinToString("; ") { ServerTexts.stop(it).fact },
                )
                else -> synchronized(lock) {
                    if (runs[index] === run) {
                        coordinator(index).move(DeployState.Choosing(report, box.draft, at))
                        log.ok("Найдено серверов CSQTT: ${box.servers} · проблем сервера: ${box.issues.size}")
                        log.info("Ждём ваш выбор на вкладке «Сервер»")
                        end(index, run, VpsState.Checked(box, at))
                    }
                }
            }
        } catch (change: HostKeyChanged) {
            synchronized(lock) {
                if (runs[index] === run) {
                    coordinator(index).move(DeployState.HostKeyChanged(change.pinned, change.presented))
                    log.error("SSH-ключ сервера ${change.host}:${change.port} изменился: был ${change.pinned}, сейчас ${change.presented}")
                    end(index, run, VpsState.KeyChanged(change.host, change.port, change.pinned, change.presented))
                }
            }
        } catch (error: SshError) {
            // before the sign-in was through it is the connection's failure; after it the server had answered, and the
            // failure is said where the check stood
            if (progress.stage == CheckStage.Connecting) {
                failed(progress.copy(ssh = error.kind), "${ServerTexts.ssh(error.kind, progress.login).fact} (${error.detail})")
            } else {
                failed(progress.copy(lost = error.kind), "${ServerTexts.lost(error.kind).fact} (${error.detail})")
            }
        } catch (error: PrivilegeError) {
            failed(progress.copy(privilege = error.kind), "${ServerTexts.privilege(error.kind, progress.login).fact} (${error.detail})")
        } catch (error: Exception) {
            // what the engine has no kind for (an address or a port it refuses to take): said as a connection that failed
            failed(progress.copy(ssh = SshFailure.OTHER), "Проверка не удалась: ${error.message ?: error.javaClass.simpleName}")
        }
    }

    /** The check [run] ends in [state], unless it was cancelled or replaced meanwhile. */
    private fun end(index: Int, run: Any, state: VpsState) = synchronized(lock) {
        if (runs[index] !== run) return@synchronized
        runs.remove(index)
        working.value = runs.isNotEmpty()
        if (state !is VpsState.Checked && state !is VpsState.KeyChanged) runCatching { coordinator(index).move(DeployState.Idle) }
        set(index, state)
    }

    /**
     * «Отменить проверку»: the session is closed under it — at once, or the moment it opens — and nothing is kept. The
     * server was not changed.
     */
    fun cancel(index: Int) {
        synchronized(lock) {
            if (runs.remove(index) == null) return
            working.value = runs.isNotEmpty()
            runCatching { coordinator(index).move(DeployState.Idle) }
            set(index, VpsState.Unchecked)
        }
        log.info("Проверка отменена")
        sessions.remove(index)?.let { runCatching { it.close() } }
    }

    /**
     * «Доверять новому ключу»: exactly the key that was shown is remembered (never whatever the next connection
     * meets), and the check goes on.
     */
    fun trustKey(index: Int) {
        synchronized(lock) {
            val question = shown.value[index] as? VpsState.KeyChanged ?: return
            pins.pin(question.host, question.port, question.presented)
            log.info("SSH-ключ ${question.host}:${question.port} принят: ${question.presented}")
            runCatching { coordinator(index).move(DeployState.Idle) }
            set(index, VpsState.Unchecked)
        }
        check(index)
    }

    /** «Отмена» of the key's question: the key is not taken, and the question no longer stands. */
    fun refuseKey(index: Int) = synchronized(lock) {
        if (shown.value[index] !is VpsState.KeyChanged) return@synchronized
        runCatching { coordinator(index).move(DeployState.Idle) }
        set(index, VpsState.KeyRefused)
    }

    companion object {
        /** [form] for a VPS that has no record yet. */
        const val NEW_VPS = "new"

        fun questionId(index: Int) = "deploy:$index"

        /** The VPS record a server question is about; null for another owner's question. */
        fun vpsOf(question: Question): Int? = question.id.removePrefix("deploy:").takeIf { it != question.id }?.toIntOrNull()

        /** The owner as the app has it: its files, its pins, its store; the server version is the one this build carries. */
        fun of(context: Context, questions: Questions): DeployOwner {
            val app = context.applicationContext
            val store = SettingsStore(app)
            val carried by lazy { carriedServerVersion(app) }
            return DeployOwner(questions, File(app.filesDir, "deploy"), SshHostKeyStore(app), store::vpsAccess, { carried })
                .also { it.follow(store.vpsEntries) }
        }

        /**
         * The server build this app installs (assets/csqtt.server-provenance.json, written with the cores it carries):
         * what «Обновить» is offered against. A build without one offers no update — every server reads as newer.
         */
        internal fun carriedServerVersion(context: Context): Version = runCatching {
            context.assets.open("csqtt.server-provenance.json").bufferedReader().use { it.readText() }
                .let { Version.parse(JSONObject(it).optString("version")) }
        }.getOrNull() ?: Version(0, 0, 0)
    }
}

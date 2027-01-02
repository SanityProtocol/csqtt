package com.csqtt.client

import com.csqtt.deploy.run.SwgBox
import com.csqtt.deploy.inspect.InstallState
import com.csqtt.deploy.inspect.ServerTitle
import com.csqtt.deploy.inspect.SwgHost
import com.csqtt.deploy.run.SwgRelayed
import android.content.Context
import com.csqtt.deploy.bundle.Bundle
import com.csqtt.deploy.plan.Version
import com.csqtt.deploy.run.Attached
import com.csqtt.deploy.run.CertAnswer
import com.csqtt.deploy.run.CertCheckFailed
import com.csqtt.deploy.run.CertFiles
import com.csqtt.deploy.run.CancelOutcome
import com.csqtt.deploy.run.Connection
import com.csqtt.deploy.run.Addresses
import com.csqtt.deploy.run.Coordinator
import com.csqtt.deploy.run.Core
import com.csqtt.deploy.run.Credentials
import com.csqtt.deploy.run.DeployState
import com.csqtt.deploy.run.FileStateStore
import com.csqtt.deploy.run.LeRun
import com.csqtt.deploy.run.Maintenance
import com.csqtt.deploy.run.NameFacts
import com.csqtt.deploy.run.OwnCert
import com.csqtt.deploy.run.Outside
import com.csqtt.deploy.run.OutsideCheck
import com.csqtt.deploy.run.PanelAnswer
import com.csqtt.deploy.run.ReadBack
import com.csqtt.deploy.run.ReadBackFailed
import com.csqtt.deploy.run.RenameRefused
import com.csqtt.deploy.run.RunEvent
import com.csqtt.deploy.run.RunInfo
import com.csqtt.deploy.run.RunPlan
import com.csqtt.deploy.run.RunResult
import com.csqtt.deploy.run.Runner
import com.csqtt.deploy.run.StartOutcome
import com.csqtt.deploy.run.StartWatch
import com.csqtt.deploy.run.CoreWay
import com.csqtt.deploy.ssh.HostKeyChanged
import com.csqtt.deploy.ssh.HostKeyPins
import com.csqtt.deploy.ssh.LoginKey
import com.csqtt.deploy.ssh.LoginKeyState
import com.csqtt.deploy.ssh.LoginKeys
import com.csqtt.deploy.ssh.Privilege
import com.csqtt.deploy.ssh.PrivilegeError
import com.csqtt.deploy.ssh.RootRunner
import com.csqtt.deploy.ssh.SshAuth
import com.csqtt.deploy.ssh.SshError
import com.csqtt.deploy.ssh.SshFailure
import com.csqtt.deploy.ssh.SshFailures
import com.csqtt.deploy.ssh.SshSession
import com.csqtt.deploy.ssh.SshTarget
import com.csqtt.deploy.ssh.asRemote
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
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
        val session = SshSession.open(target(access), pins, through = TunnelDial::socket)
        opened(session)
        try {
            val box = EngineOpener.rooted(session, access, stage)
            return box.inspect(emptyList())
        } finally {
            opened(null)
            runCatching { session.close() }
        }
    }
}

/**
 * A session to a VPS, signed in and root: what a run asks of the box (P3 B4b-1). The engine's on a phone
 * ([EngineOpener]); a test answers as a box would. Blocking; every call may throw SshError.
 */
internal interface Box : Closeable {
    /** The inspection's report, its marker lines alone; [reach]: the hosts the run that follows must reach from the box. */
    fun inspect(reach: List<String>): String

    fun start(runId: String, plan: RunPlan): StartOutcome

    /** [start] with what one try leaves to the next and how the core goes (2.6.1 item 13); a test's box answers as its plain start. */
    fun start(runId: String, plan: RunPlan, watch: StartWatch): StartOutcome = start(runId, plan)

    /** The upload directories [watch]'s tries left, removed (Runner.clean): when no try follows them. */
    fun clean(watch: StartWatch) {}

    /** Follows run [runId] from its first line to its end: every event to [onEvent]. */
    fun attach(runId: String, onEvent: (RunEvent) -> Unit): Attached

    fun cancel(runId: String): CancelOutcome

    /** The runs the box keeps: how one that was cut off is found. */
    fun runs(): List<RunInfo>

    fun keptPlan(runId: String): String?

    /** The connection of instance `sqc-<id>`; throws ReadBackFailed. Its answer goes nowhere but to the caller. */
    fun readBack(id: String, fallbackHost: String): Connection

    fun journal(id: String): List<String>

    /** Instance `sqc-<id>` called [title] ("" for none), nothing restarted; throws RenameRefused. */
    fun rename(id: String, title: String): Unit = throw UnsupportedOperationException("no rename here")

    /** Whether the panel of instance `sqc-<id>` could use [files] at [panelHost] (2.6.1 item 39); throws CertCheckFailed. */
    fun checkCert(id: String, files: CertFiles, panelHost: String): CertAnswer = throw UnsupportedOperationException("no certificate check here")

    /** What the box says of [names] (Addresses.lookup, as the login user; nothing changes there): «Создать новый»'s typed names. */
    fun names(names: List<String>): NameFacts = NameFacts(false, emptySet(), emptyMap())

    /** The address the session reached (card 4a's `here`: a box behind NAT is signed in to by it). */
    val reachedAt: String? get() = null

    /** The login is root itself (not through sudo): «Вход без пароля» then drops the stored password. */
    val root: Boolean get() = false

    /** «Вход без пароля»: [key]'s line in the login user's authorized_keys (LoginKeys, as that user; nothing as root). */
    fun installKey(key: LoginKey): LoginKeyState = throw UnsupportedOperationException("no login key here")

    /** Exactly the lines that carry the key [publicBlob]. */
    fun removeKey(publicBlob: String): LoginKeyState = throw UnsupportedOperationException("no login key here")

    /** swgPanel on this box (card p3-create-swg): a one-time code from its own panel (root's `swg-app-code`). */
    fun swgCode(): Result<String> = Result.failure(UnsupportedOperationException("no swgPanel here"))

    /** One call of the app API at the local door of the panel on this box (run.sh swg-api, root: the phone speaks no plain HTTP). */
    fun swgApi(token: String, method: String, path: String, body: String): SwgRelayed = SwgRelayed.Failed("no relay here")

    /** A csqtt server's UDP port opened in this box's firewall for a server on its node: ufw, firewalld, none or manual. */
    fun fwOpen(iface: String, port: Int): Result<String> = Result.failure(UnsupportedOperationException("no firewall here"))

    /** The ports the app opened for these servers, closed (a check found them gone from the node). */
    fun fwClose(ifaces: List<String>): Result<String> = Result.failure(UnsupportedOperationException("no firewall here"))
}

/** Opens a [Box]: signs in and becomes root. Throws HostKeyChanged, SshError, PrivilegeError. */
internal fun interface Opener {
    fun open(access: VpsAccess, pins: HostKeyPins, stage: (CheckStage, RootWay?) -> Unit): Box
}

/** deploy-cli's own path to a run (its `withSession` and `rootOf`): one session, the engine's Runner over it. */
internal object EngineOpener : Opener {
    override fun open(access: VpsAccess, pins: HostKeyPins, stage: (CheckStage, RootWay?) -> Unit): Box {
        EngineChecker.fullBouncyCastle()
        stage(CheckStage.Connecting, null)
        val session = SshSession.open(EngineChecker.target(access), pins, through = TunnelDial::socket)
        try {
            return rooted(session, access, stage)
        } catch (error: Throwable) {
            runCatching { session.close() }
            throw error
        }
    }

    internal fun rooted(session: SshSession, access: VpsAccess, stage: (CheckStage, RootWay?) -> Unit): Box {
        val remote = session.asRemote()
        stage(CheckStage.Elevating, null)
        // with a key the password is sudo's; a password login has the one password for both
        val privilege = Privilege.detect(remote, access.password.ifEmpty { null })
        stage(CheckStage.Inspecting, if (privilege is Privilege.Root) RootWay.Root else RootWay.Sudo)
        val root = RootRunner(remote, privilege)
        val runner = Runner(remote, root)
        return object : Box {
            // the report as the engine's own test data keeps it: the marker lines, a login banner's noise dropped
            override fun inspect(reach: List<String>): String =
                root.runScript(Bundle.bytes("lib/marker.sh") + Bundle.bytes("inspect.sh"), reach, deadlineMs = 60_000)
                    .stdoutText.lines().filter { it.startsWith("CSQTT_") }.joinToString("\n", postfix = "\n")

            override fun start(runId: String, plan: RunPlan): StartOutcome = runner.start(runId, plan)
            override fun start(runId: String, plan: RunPlan, watch: StartWatch): StartOutcome = runner.start(runId, plan, watch)
            override fun clean(watch: StartWatch) = runner.clean(watch)
            override fun attach(runId: String, onEvent: (RunEvent) -> Unit): Attached = runner.attach(runId) { event, _ -> onEvent(event) }
            override fun cancel(runId: String): CancelOutcome = runner.cancel(runId)
            override fun runs(): List<RunInfo> = runner.status()
            override fun keptPlan(runId: String): String? = runner.keptPlan(runId)
            override fun readBack(id: String, fallbackHost: String): Connection = ReadBack.read(root, id, fallbackHost)
            override fun journal(id: String): List<String> = Maintenance.journal(root, id)
            override fun rename(id: String, title: String) = Maintenance.rename(root, id, title)
            override fun checkCert(id: String, files: CertFiles, panelHost: String): CertAnswer = OwnCert.check(root, id, files, panelHost)
            override fun names(names: List<String>): NameFacts = Addresses.lookup(remote, names)
            override val reachedAt: String? get() = session.reachedAt
            override val root: Boolean get() = privilege is Privilege.Root
            override fun installKey(key: LoginKey): LoginKeyState = LoginKeys.install(remote, key)
            override fun removeKey(publicBlob: String): LoginKeyState = LoginKeys.remove(remote, publicBlob)
            override fun swgCode(): Result<String> = SwgBox.code(root)
            override fun swgApi(token: String, method: String, path: String, body: String): SwgRelayed = SwgBox.api(root, token, method, path, body)
            override fun fwOpen(iface: String, port: Int): Result<String> = SwgBox.fwOpen(root, iface, port)
            override fun fwClose(ifaces: List<String>): Result<String> = SwgBox.fwClose(root, ifaces)
            override fun close() = session.close()
        }
    }
}

/**
 * What a run's end writes on the phone (D2: a profile only from a read-back), and what follows a write. The app's own
 * are the store's ([DeployOwner.of]); a test keeps what it was asked.
 */
internal interface RunWrites {
    suspend fun record(vps: Int, into: Int?, record: ServerRecord, fresh: Boolean): RecordWritten?

    /** «Удалить и профили»: the names of those that went (one a tunnel runs on stays). */
    suspend fun dropProfiles(profiles: List<Int>): List<String>

    /** A server of VPS [vps] renamed from [was] to [title]: those of its [profiles] the app named itself are renamed with it. */
    suspend fun followTitle(vps: Int, profiles: List<Int>, was: String, title: String) {}

    /** Which profiles' panels listen on their server's 127.0.0.1 alone, by profile, as a check found them (item 43). */
    suspend fun panelsLocal(found: Map<Int, Boolean>) {}

    /** «Вход без пароля» (P3 B4b-2): the key made for VPS [vps], kept BEFORE it is installed (P2 B2). False: not kept. */
    suspend fun pendingKey(vps: Int, key: LoginKey): Boolean = true

    /** The key is on the server and signs in: the record signs in with it; [dropPassword] for a root login. */
    suspend fun useKey(vps: Int, key: LoginKey, dropPassword: Boolean) {}

    /** The key is off the server: the record signs in with [password] (null: the one it holds). */
    suspend fun dropKey(vps: Int, password: String?) {}

    // ---- swgPanel (card p3-create-swg) ----
    /** The panels the app has access to (SwgPanels). */
    suspend fun swgPanels(): List<SwgPanel> = emptyList()

    /** [panel] kept, [drop] ids forgotten: only from a verified answer (§4). */
    suspend fun saveSwgPanel(panel: SwgPanel?, drop: Set<String> = emptySet()) {}

    /** This install's id for the panels' `pair` (SwgPanels.installId). */
    suspend fun swgInstallId(): String = ""

    /** A master's install about to start: its login and password kept first (a death during the run loses neither). */
    suspend fun swgPending(vps: Int, login: String, password: String): Boolean = true

    /** The password kept for the install of VPS [vps], to be sent with its plan. */
    suspend fun swgPendingPassword(vps: Int): String = ""

    /** The password of the master's login the app keeps for VPS [vps] (settled); "" when none. */
    suspend fun swgLoginPassword(vps: Int): String = ""

    /** The install's end: [ok] keeps the login and password as the panel's, anything else drops them. */
    suspend fun settleSwg(vps: Int, ok: Boolean) {}

    /** swgPanel removed from VPS [vps]: the login and password kept for it go. */
    suspend fun dropSwgLogin(vps: Int) {}

    /** The profile from this phone's device on a swgPanel server ([link]), into [into] or a new one, tied to [vps] and [ref]. */
    suspend fun swgProfile(vps: Int, into: Int?, link: String, name: String, ref: SwgRef): RecordWritten? = null

    /** The swgPanel server each profile was made from. */
    suspend fun swgRefs(): Map<Int, SwgRef> = emptyMap()

    /** The profile a swgPanel server row of VPS [vps] shows for its server [iface] (card p3-swg-connect); null when none. */
    suspend fun swgProfileFor(vps: Int, iface: String): Int? = null

    object None : RunWrites {
        override suspend fun record(vps: Int, into: Int?, record: ServerRecord, fresh: Boolean): RecordWritten? = null
        override suspend fun dropProfiles(profiles: List<Int>): List<String> = emptyList()
    }
}

/** «Журнал» of an installation, as its sheet draws it: [lines] null while it is read; [failure] why it could not be. */
internal data class JournalView(val vps: Int, val name: String, val lines: List<String>? = null, val failure: String? = null)

/**
 * «Вход без пароля» or «Отключить вход без пароля» on VPS [vps] (P3 B4b-2), while it goes on ([busy]) and once it ended:
 * [done] the line to say, or [failure] why nothing changed. Its dialog stays until it ends.
 */
internal data class KeyWork(val vps: Int, val on: Boolean, val busy: Boolean = true, val done: String? = null, val failure: String? = null)

/**
 * How a server's panel is opened, for «Подробнее» (item 21 of 2.6.1): being read over SSH, read, or why it could not be.
 * [Read.local]: it listens on the server alone. Its sheet holds it, and nothing else does.
 */
internal sealed interface PanelRead {
    data object Reading : PanelRead

    data class Read(val access: PanelAccess, val local: Boolean) : PanelRead

    data class Failed(val reason: String) : PanelRead
}

/** «Сертификат панели»'s sheet (2.6.1 item 39): the server read when it opens. */
internal sealed interface CertRead {
    data object Reading : CertRead

    /**
     * [panel]: the address the panel opens at. [files]: the owner's files it takes its certificate from, null for none; with them the
     * [names] of the one in place, its last day [until] or, once past, [over], and [why] the newest pair was not taken ("": it was).
     */
    data class Read(val panel: String, val files: CertFiles?, val names: String, val until: String, val over: String, val why: String) : CertRead

    data class Failed(val reason: String) : CertRead
}

/** «На swgPanel»'s read for the sheet (card p3-create-swg): reading; the node and its proposal; a code wanted; why not. */
internal sealed interface SwgRead {
    data object Reading : SwgRead

    /** The node in its panel ([version]: the panel's release); [defaults] its proposal, or [why] there is none (the node offline…). */
    data class Ready(val panel: SwgPanel, val node: SwgNodeView, val version: String, val defaults: SwgDefaults?, val why: String = "") : SwgRead

    /** A plain node whose panel the app has no access to: «Код из панели»; [said] why a code was not taken, or the panel let go. */
    data class NeedCode(val said: String = "") : SwgRead

    data class Failed(val reason: String) : SwgRead
}

/** What a panel answered, in the screens' words (CREATE-NEW-PLAN §1.9). */
internal object SwgWords {
    fun answer(a: SwgAnswer, url: String): String = when (a) {
        is SwgAnswer.Ok -> ""
        is SwgAnswer.Refused -> refusal(a)
        SwgAnswer.TooOld -> "Нужна swgPanel 1.8.12 или новее: обновите панель"
        is SwgAnswer.Unreachable -> "Панель не отвечает" + (url.takeIf { it.isNotEmpty() }?.let { ": $it" } ?: "") +
            (a.reason.takeIf { it.isNotEmpty() }?.let { " ($it)" } ?: "")
        SwgAnswer.CertificateChanged -> "Сертификат панели изменился: нужен код из панели заново"
    }

    fun refusal(r: SwgAnswer.Refused): String = when (r.code) {
        "unauthorized" -> "Доступ к панели отозван: подключите приложение заново"
        "node_offline" -> if (r.synced) "Нода не на связи с панелью" else "Нода ещё ни разу не связалась с панелью"
        "csqtt_unavailable" -> unavailable(r.why)
        "no_proposal" -> "В панели не осталось свободной подсети"
        "server_full" -> "На сервере не осталось адресов для нового устройства"
        "exists" -> "Сервер с этим именем уже есть в панели, с другими настройками"
        "node_synced" -> "Эта нода уже работала с панелью. Восстановите её из панели"
        "failover_read_only" -> "Резервная нода: её серверами управляет панель"
        "stopped" -> "Сервер остановлен: запустите его в панели"
        "needs_26" -> "Серверу нужна сборка CSQTT 2.6 или новее"
        "invalid" -> "Панель не приняла ${field(r.field)}: ${r.error}"
        // a call a panel before 1.8.13 does not have (the server's account: swg card 2), and card 2's own (the review's U11)
        "not_found" -> if (r.error == DeployOwner.SWG_NO_ROUTE) "Нужна swgPanel 1.8.13 или новее: обновите панель" else "В панели этого больше нет"
        "not_reported" -> "Нода ещё не сообщила о сервере: повторите, когда она выйдет на связь"
        "node_update" -> "Обновите ноду в панели: её сборка этого не умеет"
        else -> r.error.ifEmpty { "Панель ответила кодом ${r.status}" }
    }

    fun unavailable(why: String): String = when (why) {
        "off" -> "В панели выключен CSQTT 2.5"
        "not_managed" -> "Нода не управляет серверами CSQTT"
        "arch" -> "Процессор ноды не подходит для CSQTT"
        else -> "Нода слишком старая для CSQTT 2.5: обновите её в панели"
    }

    fun code(code: String, error: String): String = when (code) {
        "code_used" -> "Код уже использован: откройте «Добавить ноду» в панели ещё раз"
        "code_expired" -> "Код устарел: откройте «Добавить ноду» в панели ещё раз"
        "code_invalid" -> "Панель не приняла этот код"
        else -> error.ifEmpty { "Панель не приняла код ($code)" }
    }

    private fun field(field: String): String = when (field) {
        "iface" -> "имя интерфейса"
        "host" -> "адрес подключения"
        "port" -> "порт"
        "subnet" -> "подсеть"
        "name" -> "название ноды"
        else -> field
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

    /**
     * The inspection is in, and its list is open. [asked]: it is the choice the user has not made yet (K0) — a check's
     * list. The list a run left behind, once its result was put away, asks nothing: an action was chosen.
     */
    data class Checked(val box: ServerBox, val atSeconds: Long, val asked: Boolean = true) : VpsState

    /**
     * A run on this VPS, as far as it is (P3 B4b-1). One run in the app at a time. [box]: the list it was started from,
     * in memory alone — a read-back is drawn in its server's card over it (§0 item 26, change 1); a run followed again
     * after the process died has none, and is drawn as the run's card.
     */
    data class Running(val run: RunProgress, val box: ServerBox? = null) : VpsState

    /**
     * What a run ended in: it stays until it is put away, and is a question meanwhile. [box] is the VPS as it was
     * inspected right after — the list under the result; null where it was not. [rechecking]: «Проверить снова» asks
     * the server from outside once more.
     */
    data class Ended(val end: RunEnd, val box: ServerBox?, val atSeconds: Long, val rechecking: Boolean = false) : VpsState
}

/** The list of what is installed there, as far as one is known. */
internal val VpsState.list: ServerBox?
    get() = when (this) {
        is VpsState.Checked -> box
        is VpsState.Ended -> box
        is VpsState.Running -> box
        else -> null
    }

/**
 * What waits for the user on «Сервер» (§0 item 26, R3): a result that did not end well (a good end said once is no
 * longer a result: its list asks nothing), a changed host key, a check's list no action was chosen from.
 */
internal val VpsState.waits: Boolean
    get() = when (this) {
        is VpsState.Ended, is VpsState.KeyChanged -> true
        is VpsState.Checked -> asked
        else -> false
    }

/**
 * «Сервер»'s own «!» (§0 item 26a; the operator, 2026-12-09: «Gone once seen»): a result that did not end well and a
 * changed host key, until they are dealt with, seen or not. A check's list says «!» through its question alone — the
 * question's badge comes over the tab's, and the question goes once its VPS was on the screen ([DeployOwner.see]): a check
 * the user ran and watched calls for nothing.
 */
internal fun serverWaits(states: Map<Int, VpsState>): Boolean =
    states.values.any { it.waits && it !is VpsState.Checked }

/**
 * A run that ended well, said once (§0 item 26, change 2): «Сервер» draws it [SHOWN_MS] from [atMs]; memory alone.
 * [connects]: a read-back whose profile the shell was asked to pick and start — its card goes on with «Включаем VPN».
 */
internal data class GoodEnd(val vps: Int, val title: String, val end: RunEnd, val atMs: Long, val connects: Boolean = false) {
    companion object {
        const val SHOWN_MS = 5_000L
    }
}

/** The end of a «Подключиться» whose read-back made [profile] (§0 item 26, change 1): the shell picks it and starts the VPN. */
internal data class ConnectAsk(val vps: Int, val profile: Int, val id: Long)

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
 * The deploy's owner (APP-PLAN §4.2 rules 8 and 9; P3 B4a, B4b-1): a check and a run go on here, whatever screen is
 * open, and what they end in is kept here — one engine [Coordinator] per VPS record, its state in a file of the app's
 * own (`files/deploy/<vps>.state`), and beside it what the app keeps of a run (`<vps>.run`, [RunRecord]) — so a
 * question, a run under way and a result are there again after the process died. The screens only draw [states].
 * A run is deploy-cli's own drive path: the box inspected again, the plan made from what it is now ([DeployPlans]),
 * the run started and followed by its id, then the certificate, the read-back, the check from outside, the profile,
 * and the list as the box is after it.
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
    private val writes: RunWrites = RunWrites.None,
    core: (arch: String) -> Core? = { null },
    /** A run began: the app keeps itself alive for it (DeployService). */
    private val keepAlive: () -> Unit = {},
    /** The tunnel, as «Приостановить туннель» holds it (P3 B4b-2): the app's is TunnelHold.App. */
    private val tunnel: TunnelHold = TunnelHold.None,
    /** The phone's own servers' profiles (SettingsStore.serverProfiles): which server «Обновить с сервера» of «Главная» reads. */
    private val profiles: suspend () -> List<ServerProfile> = { emptyList() },
    /** The app is in front of the user (MainActivity.isForeground): a read-back's end starts the VPN only then. */
    private val foreground: () -> Boolean = { false },
) {
    /** What runs a check. A device test puts its own here: there is no VPS to sign in to. */
    @Volatile
    internal var checker: Checker = EngineChecker

    /** What opens a run's session. A device test puts its own here. */
    @Volatile
    internal var opener: Opener = EngineOpener

    /** The check from outside: a DTLS ClientHello to the UDP port, the panel over HTTPS. A test answers for the network. */
    @Volatile
    internal var outside: (Connection) -> OutsideCheck = { Outside.check(it) }

    /** A swgPanel server's check from outside (card p3-create-swg): its UDP port alone — it has no panel of its own. */
    internal var outsideUdp: (host: String, port: Int, password: String) -> Boolean = { h, p, pw -> Outside.udp(h, p, password = pw) }

    /** A new master's panel from outside (card p3-create-swg, F-NodeInstalling's last step): why its port takes no connection from here. */
    internal var outsideTcp: (host: String, port: Int) -> PanelAnswer.NoAnswer? = { h, p -> Outside.tcp(h, p) }

    private fun noPanel(host: String, port: Int, answer: PanelAnswer.NoAnswer) = log.error("Проверка снаружи: панель ($host, TCP $port): ${answer.reason}")

    /** A new master's panel asked from outside; what is wrong with it, if anything. */
    private fun masterOutside(host: String, port: Int): OutsideNote? =
        outsideTcp(host, port)?.let { noPanel(host, port, it); OutsideNote.swgPanel(host, port, it) }

    /** What [outside] finds wrong of [connection]; why its panel gave no answer goes into «Логи» alone. */
    private fun askedOutside(connection: Connection): OutsideNote? {
        val check = outside(connection)
        (check.panel as? PanelAnswer.NoAnswer)?.takeIf { check.unresolved == null }?.let { noPanel(connection.panelHost, connection.webPort, it) }
        return OutsideNote.of(check, connection)
    }

    /** How long a lost link is waited on before each try to make it again; a test waits no time. */
    @Volatile
    internal var retryPausesMs: List<Long> = listOf(2_000, 5_000, 10_000, 20_000)

    /**
     * A swgPanel install or removal (card p3-create-swg; the operator, 2026-12-16 ~10:45 UTC «Keep reconnecting itself»): a
     * small VPS building the AmneziaWG module answers no SSH for minutes while the run goes on, so the app keeps trying —
     * every 30 s, 20 minutes in all — before «Связь с сервером потеряна» (seen on alb-onyx, 1 vCPU).
     */
    internal var swgRetryPausesMs: List<Long> = List(40) { 30_000L }

    /**
     * The server build this app carries: what «Обновить» is offered against. A device test names its own — the
     * worktree's asset is whatever cores were last put there, a release's is the cores it was built with.
     */
    @Volatile
    internal var carried: () -> Version = carried

    /**
     * The server build this app carries for an architecture (amd64, arm64, armv7); null: it carries none — a bench
     * build's tree holds no core, and a device test names its own.
     */
    @Volatile
    internal var core: (arch: String) -> Core? = core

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

    /** A check or a run is under way: the phone is kept awake for it (TunnelLocks), and «Логи» follows its lines. */
    val busy: StateFlow<Boolean> = working.asStateFlow()

    private val running = MutableStateFlow<Int?>(null)

    /** The VPS a run goes on, or null: one run in the app at a time (D32). */
    val active: StateFlow<Int?> = running.asStateFlow()

    /** «Все серверы» ([wide]) or one VPS, as this session last chose; null: as the phone keeps it (SettingsStore.allServers). */
    val wide = MutableStateFlow<Boolean?>(null)

    /** The VPS whose lists the user is looking at (the tab says so): their questions need no notification. */
    val onScreen = MutableStateFlow<Set<Int>>(emptySet())

    private val read = MutableStateFlow<JournalView?>(null)

    /** «Журнал», while its sheet is open. */
    val journal: StateFlow<JournalView?> = read.asStateFlow()

    /** «Вход без пароля» and its undoing: the one under way, or the last one's end until its dialog reads it. */
    val keyWork = MutableStateFlow<KeyWork?>(null)

    private val said = MutableStateFlow<GoodEnd?>(null)

    /** The last run that ended well, said once (§0 item 26, change 2): its line on «Сервер», the app's message elsewhere. */
    val goodEnd: StateFlow<GoodEnd?> = said.asStateFlow()

    /** A «Подключиться» whose read-back ended well, the app in front and the tunnel as the user left it: the shell takes it. */
    val connects = MutableStateFlow<ConnectAsk?>(null)

    /**
     * A run that goes on: its card ([view]), its session, and what «Отменить» needs to know of it. [list]: the list it was
     * started from, which a read-back is drawn over. [connects]: a read-back that ends with the VPN started — [at] is the
     * tunnel as the user left it when they tapped, in memory alone (stored, it would start a VPN after a process death).
     */
    private class Live(
        val index: Int, @Volatile var view: RunProgress, val before: VpsState?, val credentials: Credentials? = null,
        val list: ServerBox? = null, val connects: Boolean = false,
        /** A master's install (card p3-create-swg): its panel's password, in memory until the VPS record keeps it. */
        val swgPassword: String? = null,
        /** The copy a new server starts from (card p3-backup), in memory alone. */
        val copy: ByteArray? = null,
    ) {
        @Volatile var box: Box? = null
        @Volatile var at: TunnelAt? = null

        /** This run read the node from its panel itself: what the rows go by after it ([swgNodes]). */
        @Volatile var looked = false

        /** A note was added that the user must read: the end stands as its card (§0 item 26, change 2). */
        @Volatile var heed = false

        /** [detail]: the engine's words behind [line], for the report and «Логи» alone (§0 item 26c). */
        fun note(line: String, heed: Boolean = true, detail: String = "") {
            notes += line
            if (detail.isNotEmpty()) details += detail
            if (heed) this.heed = true
        }

        val state: VpsState.Running get() = VpsState.Running(view, list)

        /** The run on the box, from the moment its id is kept. */
        @Volatile var runId: String? = null

        /** The plan is being sent: the session is not closed under it, or a run could start with nobody to stop it. */
        @Volatile var starting = false
        @Volatile var cancelAsked = false

        /** The run that was told to stop: one telling a run. */
        @Volatile var cancelTold: String? = null

        /** Puts back what was kept for the VPS before this run's id was: for a run that turns out never to have begun. */
        @Volatile var back: (() -> Unit)? = null

        /**
         * The start of this process's run (2.6.1 item 13): its companion across tries; the error its last try threw (null:
         * it answered), with the plan to send again and how many times it was; [started]: the box answered «started».
         */
        @Volatile var watch: StartWatch? = null
        @Volatile var startError: SshError? = null
        @Volatile var resend: RunPlan? = null
        @Volatile var resends = 0
        @Volatile var started = false

        /** The run whose lines the card shows, and the card as it stood before that run's first line. */
        var followed: String? = null
        var base: RunProgress? = null
        val notes = ArrayList<String>()
        val details = ArrayList<String>()
    }


    private var live: Live? = null

    private val lock = Any()
    private val coordinators = HashMap<Int, Coordinator>()
    private val records = HashMap<Int, VpsEntry>()

    /** The check that may still write VPS n's state: a cancelled one, or one a newer took the place of, writes nothing. */
    private val runs = HashMap<Int, Any>()
    private val sessions = ConcurrentHashMap<Int, Closeable>()

    /**
     * The VPS whose waiting thing the user has seen on «Сервер» (§0 item 26, change 3): «Главная», «Логи» and the
     * notifications call them to it no more. Written while [onScreen] names the VPS, stored with what it marks (the
     * run's record, the check's kept state: Q5) and read back with it; cleared at the VPS's next check or run.
     */
    private val seen = HashSet<Int>()

    init {
        scope.launch { onScreen.collect { looked -> synchronized(lock) { if (looked.count(::see) > 0) ask() } } }
    }

    /** Follows the store's VPS records: what is kept for a record that is gone goes, and the questions take the names. */
    fun follow(entries: Flow<List<VpsEntry>>) {
        scope.launch { entries.collect { records(it) } }
    }

    /** The VPS records as the store has them now: see [follow]. */
    internal fun records(entries: List<VpsEntry>) {
        synchronized(lock) {
            val known = entries.associateBy { it.index }
            // a record being checked is left alone: «Проверить сервер» stores a new record and checks it at once, and the
            // list that names it may come a moment after an older one; nor one a run goes on
            fun held(index: Int) = index in runs || live?.index == index
            val gone = ((records.keys + keptIndices()) - known.keys).filterNot(::held)
            // a record that signs in somewhere else now (a backup restored over it) is another VPS: what was found on
            // the one before is not this one's
            val moved = known.values.filter { entry ->
                records[entry.index]?.let { it.host != entry.host || it.sshPort != entry.sshPort } == true && !held(entry.index)
            }.map { it.index }
            for (index in gone + moved) forget(index)
            records.keys.retainAll { it in known || held(it) }
            records.putAll(known)
            val next = HashMap<Int, VpsState>()
            val attach = ArrayList<Pair<Int, RunRecord>>()
            for ((index, entry) in records) {
                next[index] = shown.value[index]?.takeIf { index !in moved } ?: restored(entry) { attach += index to it }
            }
            shown.value = next
            ask()
            loaded.value = true
            // a run that was under way when the process died goes on at the server: it is found again by its id. One is
            // followed at a time; another is shown as lost, with «Подключиться снова» (the review's F4)
            // a server made through a panel runs nothing on the box: it goes on only by «Подключиться снова», never unasked at
            // the next start, where it would make again a server deleted in the panel meanwhile (the verify of O1)
            val (asked, onBox) = attach.partition { it.second.request.work.viaPanel }
            (asked + onBox.drop(1)).forEach { (index, record) ->
                if (record.seen) seen += index
                set(index, VpsState.Ended(lostEnd(record), null, now() / 1000))
            }
            onBox.firstOrNull()?.let { (index, record) -> follow(index, record) }
        }
    }

    private fun keptIndices(): Set<Int> = dir.list().orEmpty()
        .mapNotNullTo(HashSet()) { it.removeSuffix(".new").removeSuffix(".state").removeSuffix(".run").toIntOrNull() }

    private fun recordFile(index: Int) = File(dir, "$index.run")

    private fun kept(index: Int): RunRecord? = runCatching { recordFile(index).takeIf { it.isFile }?.readText()?.let(RunRecord::decode) }.getOrNull()

    /** Written whole and moved into place, as the engine's own state is; null removes it. A failure keeps nothing. */
    private fun keep(index: Int, record: RunRecord?) {
        val file = recordFile(index)
        if (record == null) {
            file.delete()
            return
        }
        runCatching {
            dir.mkdirs()
            val next = File(file.path + ".new")
            next.writeText(record.encode())
            if (!next.renameTo(file)) next.delete()
        }
    }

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

    /**
     * What was kept for [entry], as the screens draw it. A report this build cannot read whole is dropped. A run that
     * was under way is handed to [attach], to be followed again.
     */
    private fun restored(entry: VpsEntry, attach: (RunRecord) -> Unit): VpsState {
        val index = entry.index
        fun nothing(): VpsState = VpsState.Unchecked.also {
            coordinator(index).move(DeployState.Idle)
            keep(index, null)
        }
        return when (val state = coordinator(index).state) {
            is DeployState.HostKeyChanged -> VpsState.KeyChanged(entry.host, entry.sshPort, state.pinned, state.presented).also { if (state.seen) seen += index }
            // (a list kept with no proposal is asked for one again: an app updated since may make it — 2.6.1 item 11)
            is DeployState.Choosing -> (if (state.draft != null) ServerBox.from(state.report, carried(), state.checkedAt, state.draft)
                else ServerBox.checked(state.report, carried(), state.checkedAt))
                ?.takeIf { it.opensList }?.let { if (state.seen) seen += index; VpsState.Checked(it, state.checkedAt) } ?: nothing()
            is DeployState.Running -> kept(index)?.takeIf { it.runId == state.runId }?.let { record ->
                val end = record.end
                if (end == null) {
                    attach(record)
                    VpsState.Running(RunProgress(record.request, record.name, record.startedAtMs, lost = true).step(RunTexts.SIGN_IN))
                } else {
                    // the process died between the result's two writes: the result is in the record, and is the state now —
                    // a good end closed at once (said once) is its list, as a finished one is
                    coordinator(index).move(DeployState.Finished(RunResult(end.kind, end.step, end.cause, "")))
                    shownAfter(index, record, end)
                }
            } ?: nothing()
            is DeployState.Interrupted -> kept(index)?.takeIf { it.runId == state.runId }?.let {
                if (it.seen) seen += index
                VpsState.Ended(cutOff(it, ""), null, now() / 1000)
            } ?: nothing()
            is DeployState.Finished -> kept(index)?.let { record -> record.end?.let { shownAfter(index, record, it) } } ?: nothing()
            else -> VpsState.Unchecked
        }
    }

    /**
     * A kept result as the next process shows it: a card that stands until it is put away, or — put away, or a good end
     * said once (§0 item 26) — the list under it, asking nothing. The list is the box as it was inspected right after the
     * run, with a proposal made now; null: nothing to show.
     */
    private fun shownAfter(index: Int, record: RunRecord, end: RunEnd): VpsState? {
        val box = ServerBox.checked(record.report, carried(), record.checkedAt)?.takeIf { it.opensList }
        return when {
            !record.closed -> VpsState.Ended(end, box, record.checkedAt).also { if (record.seen) seen += index }
            box != null -> VpsState.Checked(box, record.checkedAt, asked = false)
            else -> null
        }
    }

    private fun cutOff(record: RunRecord, step: String) = RunEnd(
        record.request, record.name, RunEnd.INTERRUPTED, step = step, runId = record.runId, version = record.version,
        resumable = record.action == "create" && record.stage == RunRecord.MAIN,
    )

    private fun forget(index: Int) {
        coordinators.remove(index)
        seen -= index
        for (name in listOf("$index.state", "$index.state.new", "$index.run", "$index.run.new")) File(dir, name).delete()
        questions.settle(questionId(index))
    }

    private fun set(index: Int, state: VpsState) {
        if (index !in records) return
        shown.update { it + (index to state) }
        // a check or a run that ends while its VPS is on the screen raises nothing anywhere else (§0 item 26, change 3)
        if (index in onScreen.value) see(index)
        ask()
    }

    /**
     * Under the lock: VPS [index] is on the screen, and what waits there is seen — the mark stored with what it marks, a
     * result's in its record, a check's list and a changed host key in the engine's kept state (Q5).
     * False: nothing waits there, or it was seen already.
     */
    private fun see(index: Int): Boolean {
        val state = shown.value[index]
        if (state?.waits != true || !seen.add(index)) return false
        when (state) {
            // the record of this very result: a refusal that kept nothing of its own leaves an older record as it is
            is VpsState.Ended -> kept(index)?.takeIf { !it.closed && (it.end == state.end || it.end == null && it.runId == state.end.runId) }
                ?.let { keep(index, it.copy(seen = true)) }
            is VpsState.Checked -> (coordinator(index).state as? DeployState.Choosing)?.let { coordinator(index).move(it.copy(seen = true)) }
            is VpsState.KeyChanged -> (coordinator(index).state as? DeployState.HostKeyChanged)?.let { coordinator(index).move(it.copy(seen = true)) }
            else -> {}
        }
        return true
    }

    /**
     * Rule 9: a checked VPS, a changed host key and a run's result that did not end well are questions, from here until
     * answered, put away or replaced — and on «Главная», over «Логи» and in the notifications only until seen on «Сервер»
     * (§0 item 26, change 3).
     */
    private fun ask() {
        for ((index, entry) in records) {
            val state = shown.value[index]
            if (index in seen && state?.waits == true) {
                questions.settle(questionId(index))
                continue
            }
            when (state) {
                is VpsState.Checked -> if (!state.asked) questions.settle(questionId(index)) else questions.ask(
                    Question(
                        questionId(index), QuestionPlace.Server, serverQuestionTitle(entry.name, entry.host), serverQuestionText(state.box), "Перейти",
                        notice = SERVER_CHECK_READY to serverQuestionText(state.box),
                    ),
                )
                is VpsState.Ended -> RunTexts.question(state.end, entry.title).let { (title, text) ->
                    questions.ask(
                        Question(
                            questionId(index), QuestionPlace.Server, title, text, "Открыть", RunTexts.questionTone(state.end),
                            notice = RunTexts.question(state.end, ""),
                        ),
                    )
                }
                is VpsState.KeyChanged -> questions.ask(
                    Question(
                        questionId(index), QuestionPlace.Server, "SSH-ключ сервера изменился",
                        "${state.host}:${state.port} предъявил другой ключ, чем при первом подключении.", "Ответить", Tone.Warn,
                        // the VPS — its name, else this address — is the notice's header (the verify's V2)
                        notice = "SSH-ключ сервера изменился" to "Сервер предъявил другой ключ, чем при первом подключении.",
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
            if (index in runs || live?.index == index || keyBusy(index)) return
            runs[index] = run
            working.value = true
            // whatever was kept is replaced by this check, also when it fails: a question about an older inspection
            // does not stand beside a newer failure
            coordinator(index).move(DeployState.Connecting)
            // a master's install of the app's that started and whose end the app never saw: noted before its record goes, so the
            // check can settle its login (the review's O5; the verify of round 2: the record was gone by the check's end)
            if (kept(index)?.let { it.request.work == Work.SwgInstall && it.request.swg?.master != null && it.runId.isNotEmpty() && it.end == null } == true) {
                swgUnsettled += index
            }
            keep(index, null)
            scope.launch { runCheck(index, run) }
        }
    }

    /**
     * What a check says of the panels this phone's profiles hold, for the profile that signs in to each (panelHolder): one
     * written before the app kept it (item 43), or a server made anew elsewhere, is right again with no «Подключиться».
     */
    private suspend fun panelsAfterCheck(index: Int, host: String, box: ServerBox) {
        runCatching {
            val found = InstanceViews.of(box, index, host, profiles()).mapNotNull { view ->
                view.panelHolder?.let { it.index to view.entry.installation.claims.panelLocal }
            }.toMap()
            if (found.isNotEmpty()) writes.panelsLocal(found)
        }.onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }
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
            // the mark goes with the list it marks, here where the check takes the list's place: cleared at check(), a
            // look at the old list while the access is read (the access form closing over it) marked the new one as seen
            // (§0 item 26a, the review's F1)
            seen -= index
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
                else -> {
                    val mine = synchronized(lock) {
                        (runs[index] === run).also { mine ->
                            if (mine) {
                                coordinator(index).move(DeployState.Choosing(report, box.draft, at))
                                // the panel's own word on the list before is not this one's: the card reads it anew
                                swgNodes.update { it - index }
                                log.ok("Найдено серверов CSQTT: ${box.servers} · проблем сервера: ${box.issues.size}")
                                log.info("Ждём ваш выбор на вкладке «Сервер»")
                                end(index, run, VpsState.Checked(box, at))
                            }
                        }
                    }
                    // a new list: «На swgPanel»'s read of the box before it is read again (the review's O6)
                    if (mine) swgReads.update { it - index }
                    if (mine) box.swg?.let { host -> scope.launch { swgAfterCheck(index, host) } }
                    if (mine) scope.launch { panelsAfterCheck(index, access.host.trim(), box) }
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
            // before the server answered, or by its refusal, it is the connection's failure; after that the server had answered,
            // and the failure is said where the check stood: a sign-in cut short on the sign-in's own row
            if (progress.stage == CheckStage.Connecting && !(error.signingIn && error.kind.retryable)) {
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
        working.value = runs.isNotEmpty() || live != null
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
            working.value = runs.isNotEmpty() || live != null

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

    // ── the runs (P3 B4b-1) ──────────────────────────────────────────────────────────────────────────────────────

    /** What VPS record [index] is called: its own name, else its address; "" for none. */
    fun vpsTitle(index: Int?): String = synchronized(lock) { records[index]?.title.orEmpty() }

    private fun boxOf(state: VpsState?): ServerBox? = when (state) {
        is VpsState.Checked -> state.box
        is VpsState.Ended -> state.box
        else -> null
    }

    private fun begin(index: Int, view: RunProgress, before: VpsState?, credentials: Credentials? = null, connects: Boolean = false,
        swgPassword: String? = null, copy: ByteArray? = null): Live {
        val run = Live(index, view.copy(connects = connects), before, credentials, boxOf(before), connects, swgPassword, copy)
        live = run
        running.value = index
        working.value = true
        seen -= index
        set(index, run.state)
        return run
    }

    /** The run's card moves on by [change] — unless the run is no longer the one that goes on. */
    private fun update(run: Live, change: (RunProgress) -> RunProgress) = synchronized(lock) {
        if (live !== run) return@synchronized
        run.view = change(run.view)
        set(run.index, run.state)
    }

    /**
     * The app has done with the run: its VPS shows [state] from here, and a tunnel it paused comes back, whatever the run
     * ended in (the operator, 2026-12-02). False when the run was left already.
     */
    private fun leave(run: Live, state: VpsState): Boolean = synchronized(lock) {
        if (live !== run) return@synchronized false
        live = null
        running.value = null
        working.value = runs.isNotEmpty()
        set(run.index, state)
        // one run in the app at a time: a work's pause is this run's
        if (tunnel.asked.value != null) tunnel.release()
        true
    }

    /**
     * «Приостановить туннель» of the run on VPS [index] (P3 B4b-2; the operator, 2026-12-02: the user's switch, on the
     * run's card and in its confirmation): [on] pauses the tunnel for the run's work, where it runs on a profile on the
     * installation the run works on; off ends that pause (a pause the Wi-Fi wants stays). Nothing for a VPS no run goes on.
     */
    fun pauseTunnel(index: Int, on: Boolean) {
        val (request, title) = synchronized(lock) {
            val run = live?.takeIf { it.index == index } ?: return
            run.view.request to records[index]?.title.orEmpty()
        }
        if (!on) {
            tunnel.release()
            return
        }
        if (tunnel.runsOn()?.let { it in request.tunnelProfiles } == true) tunnel.pause(WorkPause.of(request.work, title))
    }

    /**
     * Starts [request] on VPS [index]. False, and nothing is started, while a run goes on in the app ([active] says
     * where: one at a time, D32) or a check of this VPS does. [credentials]: «Создать новый»'s passwords as the form
     * holds them, kept in memory for the run's start alone (null: the engine draws them). [connects]: a read-back whose end,
     * with the app in front and the tunnel as the user left it, picks the profile it wrote and starts the VPN ([connects]
     * the flow; §0 item 26, change 1 and Q6). [copy]: what the form's copy holds, for a create that starts from it.
     */
    fun run(index: Int, request: RunRequest, credentials: Credentials? = null, connects: Boolean = false,
        swgPassword: String? = null, copy: ByteArray? = null): Boolean {
        val run = synchronized(lock) {
            if (live != null || index in runs || index !in records || keyBusy(index)) return false
            // a new run on the VPS: a lost install's note is the record's, which this run replaces
            swgUnsettled -= index
            val before = shown.value[index]
            val name = when (request.work) {
                Work.Create -> shownName(request.create?.title.orEmpty(), boxOf(before)?.draft?.instance.orEmpty())
                Work.FixBox, Work.Resume -> ""
                Work.SwgInstall, Work.SwgUninstall -> "swgPanel"
                Work.SwgCreate -> request.swg?.server?.let { shownName(it.title, it.iface) }.orEmpty()
                Work.SwgConnect, Work.SwgRestart, Work.SwgRemove -> shownName(SwgRows.title(swgNodes.value[index], request.target), request.target)
                else -> boxOf(before)?.entries?.firstOrNull { it.installation.name == request.target }?.installation?.label ?: request.target
            }
            begin(index, RunProgress(request, name, now()).step(RunTexts.SIGN_IN), before, credentials,
                connects = connects && (request.work == Work.Connect || request.work == Work.SwgConnect),
                swgPassword = swgPassword, copy = copy)
        }
        keepAlive()
        // the confirmation's «Приостановить туннель» (variant C): the run's card shows the same switch from here
        if (request.pauseTunnel) pauseTunnel(index, true)
        scope.launch { drive(run) }
        return true
    }

    /** deploy-cli's drive path, from the sign-in to the run's start; [chain] takes it from there. */
    private suspend fun drive(run: Live) {
        val index = run.index
        var request = run.view.request
        // the tunnel as the user left it at the tap: the read-back's end starts the VPN only over the same (§0 item 26)
        if (run.connects) run.at = runCatching { tunnel.at() }.getOrNull()
        val access = runCatching { access(index) }.getOrNull()
        if (access == null || (if (access.byKey) access.privateKey.isBlank() else access.password.isEmpty())) {
            notStarted(run, "Доступ к этому VPS по SSH не заполнен")
            return
        }
        val host = access.host.trim()
        log.begin("${RunTexts.named(request.work, run.view.name)} · $host")
        // sessions to another VPS a swg run reaches its panel through (card p3-create-swg), closed with the run's own
        val swgOpened = mutableListOf<Box>()
        try {
            val box = open(run, access) ?: return
            update(run) { it.step(RunTexts.INSPECT) }
            // the box as it is now, never as the list showed it: the plan is made from this, and the run re-checks it
            // a Docker run's image is asked for by its file, of the box's architecture as the check found it (card p3-alone-stays)
            val machine = boxOf(run.before)?.preflight?.facts("arch")?.get("machine").orEmpty()
            // and the core's own file on its release, which the box fetches first where it reaches it (2.6.1 item 13)
            val report = box.inspect(DeployPlans.reach(request) { DeployPlans.image(machine) { arch -> core(arch)?.version } } +
                DeployPlans.coreReach(request.work) { DeployPlans.coreFile(machine, carried().toString()) })
            val at = now() / 1000
            val fresh = ServerBox.from(report, carried(), at, boxOf(run.before)?.draft?.takeIf { request.work == Work.Create })
            if (fresh == null) {
                notStarted(run, "Сервер ответил на проверку не полностью")
                return
            }
            // «Обновить с сервера» of «Главная» names a profile, not a server: the one it is on, on the box as it is now
            if (request.work == Work.Connect && request.target.isEmpty()) {
                val target = serverOf(fresh, index, host, request.profile)
                if (target == null) {
                    notStarted(run, CONNECT_NO_SERVER, ServerBox.checked(report, carried(), at)?.takeIf { it.opensList }, at)
                    return
                }
                request = request.copy(target = target)
                update(run) { it.copy(request = request, name = target) }
            }
            val cut = if (request.work != Work.Resume) null else CutRun(box.runs().firstOrNull { it.id == request.resumeOf }, box.keptPlan(request.resumeOf))
            // a master's install: its password kept on the VPS record first, so a death during the run loses nothing (§1.5)
            request.swg?.master?.let { m ->
                val pw = run.swgPassword
                // over a kept login (the form's `admin`, a typed one being refused) no pair of the app's is pending: one left by an
                // earlier try is not settled over the kept login at this one's end (the verify of round 2, V2-2)
                if (m.user == com.csqtt.deploy.run.SwgInstall.KEPT_USER) writes.settleSwg(index, false)
                else if (pw != null && !writes.swgPending(index, m.user, pw)) return notStarted(run, "Запись VPS не найдена")
            }
            val swgPassword = if (request.swg?.master == null) "" else writes.swgPendingPassword(index)
                .ifEmpty { if (request.swg?.again == true) writes.swgLoginPassword(index) else "" }
            // «Удалить установленное» after a node's install that did not finish (§1.9): its record in the panel goes too, found
            // by the key the box still holds — the panel deletes only a record this app made that no node ever synced with
            if (request.work == Work.SwgUninstall) request.swg?.node?.let { ask ->
                val key = fresh.swg?.nodeKey.orEmpty()
                val panel = writes.swgPanels().firstOrNull { it.id == ask.panel }
                if (panel != null && key.isNotEmpty()) {
                    val way = swgWayFor(panel, index, box, swgOpened)
                    (SwgApi.nodeByKey(way, panel.token, key) as? SwgAnswer.Ok)?.data?.optString("id")?.takeIf { it.isNotEmpty() }?.let { id ->
                        when (val d = SwgApi.deleteNode(way, panel.token, id)) {
                            is SwgAnswer.Ok -> run.note("Запись ноды удалена из панели", heed = false)
                            is SwgAnswer.Refused -> run.note("Запись ноды в панели осталась: ${SwgWords.refusal(d)}")
                            else -> run.note("Запись ноды в панели осталась: ${SwgWords.answer(d, panel.url)}")
                        }
                    }
                }
            }
            // a node's install: its record in its panel, made inside the plan, after every check passed (§1.5)
            val swgNode = request.swg?.node?.let { ask ->
                val panel = writes.swgPanels().firstOrNull { it.id == ask.panel } ?: return notStarted(run, SWG_NO_ACCESS)
                val way = swgWayFor(panel, index, box, swgOpened)
                val vpsKey = swgVpsKey(access)
                val make: (SwgNodeAsk) -> SwgMadeNode = { a ->
                    when (val made = SwgApi.addNode(way, panel.token, a.name, vpsKey, a.endpoint)) {
                        // a panel reached through its own box: its certificate is the node's installer's to trust, as by hand
                        is SwgAnswer.Ok -> SwgMadeNode(made.data.optString("id"), made.url.ifEmpty { panel.url },
                            if (panel.vps != null) null else panel.pin, made.data.optString("token"), made.data.optString("ref"))
                        is SwgAnswer.Refused -> throw PlanRefused(SwgWords.refusal(made))
                        else -> throw PlanRefused(SwgWords.answer(made, panel.url))
                    }
                }
                make
            }
            val planned = try {
                DeployPlans.of(
                    request, fresh, host, core, cut, credentials = { run.credentials ?: Credentials.generate() },
                    names = box::names, reachedAt = box.reachedAt, swgPassword = { swgPassword },
                    swgNode = swgNode ?: { _ -> throw PlanRefused(SWG_NO_ACCESS) },
                    copy = { run.copy },
                )
            } catch (refused: PlanRefused) {
                // a form that waits keeps the proposal it shows: the list under it is the one the user opened it from
                val draft = boxOf(run.before)?.draft?.takeIf { request.work == Work.Create }
                // under the refusal, the list as the box is now, with a proposal of its own — and that list is what is
                // kept, so the next process does not ask about the one the user saw before (the review's F7)
                val now = (if (draft != null) ServerBox.from(report, carried(), at, draft) else ServerBox.checked(report, carried(), at))?.takeIf { it.opensList }
                // (not over a run that was cut off: its «Продолжить» stays, refused for now or not — the verify's N3)
                if (now != null && request.work != Work.Resume) {
                    synchronized(lock) { if (live === run) coordinator(index).move(DeployState.Choosing(report, now.draft, at)) }
                }
                // what the form held was refused (card p3-alone-stays: the form did not wait): «Не начато», each field's reason
                // kept for «Изменить», which opens the form again under it; nothing ran
                notStarted(run, refused.reason, now, at, fields = (refused as? FieldsRefused)?.fields.orEmpty())
                return
            }
            // (a panel's server is called as the panel calls it, which its plan does not know: the name stays as it began)
            val name = if (request.work.viaPanel) run.view.name.ifEmpty { planned.name } else planned.name
            update(run) { it.copy(name = name) }
            synchronized(lock) { planned.notes.forEach { run.note(it) } }
            val record = RunRecord(
                request, name, run.view.startedAtMs, readBack = planned.readBack.orEmpty(), certificate = planned.certificate,
                fresh = planned.fresh, version = planned.version, action = planned.plan?.action.orEmpty(),
            )
            // a core the box reached on its release is fetched there first (2.6.1 item 13)
            val plan = planned.plan?.let { DeployPlans.fetching(it, fresh) }
            if (request.work == Work.SwgRestart || request.work == Work.SwgRemove) {
                swgAct(run, box, access, record, fresh.swg)
            } else if (request.work == Work.SwgCreate || request.work == Work.SwgConnect) {
                // the panel makes it, or gives this phone its device on it: its calls, here (cards p3-create-swg, p3-swg-connect)
                swgCreate(run, box, access, record, fresh.swg)
            } else if (plan == null) {
                // nothing runs on the server: its connection is read, no more
                finish(run, box, access, record, RunEnd(request, name, "ok"))
            } else {
                chain(run, access, start(run, box, record, plan) ?: return)
            }
        } catch (change: HostKeyChanged) {
            // D1's question: nothing was started, and nothing is until it is answered
            synchronized(lock) {
                if (live === run) {
                    coordinator(index).move(DeployState.HostKeyChanged(change.pinned, change.presented))
                    keep(index, null)
                    log.error("SSH-ключ сервера ${change.host}:${change.port} изменился: был ${change.pinned}, сейчас ${change.presented}")
                    leave(run, VpsState.KeyChanged(change.host, change.port, change.pinned, change.presented))
                }
            }
        } catch (error: Exception) {
            val said = words(error, access)
            notStarted(run, said.text, detail = said.detail)
        } finally {
            run.box?.let { runCatching { it.close() } }
            swgOpened.forEach { runCatching { it.close() } }
        }
    }

    /**
     * The installation of [box] profile [profile] is on (InstanceViews: one it dials or was proved out of date against,
     * else the one whose panel it holds);
     * null when there is none, or more than one to choose from — the read-back would write another server into it.
     */
    private suspend fun serverOf(box: ServerBox, vps: Int, host: String, profile: Int?): String? {
        if (profile == null) return null
        val views = InstanceViews.of(box, vps, host, runCatching { profiles() }.getOrDefault(emptyList()))
        // one it dials, or the one a check proved it out of date against (the drift's own proof); else whose panel it holds
        val on = views.filter { view -> view.stale?.index == profile || view.profiles.any { it.index == profile } }
            .ifEmpty { views.filter { it.panelHolder?.index == profile } }
        // (of two on one port the phone is on the one that runs: Contest)
        return (on.singleOrNull() ?: on.singleOrNull { it.entry.installation.state == InstallState.RUNNING })?.entry?.installation?.name
    }

    /** A failure in the app's words ([text]) and the engine's own behind them ([detail]; "" when the text is all there is). */
    private class Words(val text: String, val detail: String = "")

    /**
     * [error] in the app's own Russian (§0 item 26c): the engine's words go to [Words.detail], never to the screen. One no
     * row knows is said as an internal error, with where its details are — [where], the report or «Логи».
     */
    private fun words(error: Throwable, access: VpsAccess?, where: String = RunCauses.IN_REPORT): Words {
        val login = access?.let { "${it.login.trim()}@${it.host.trim()}:${it.sshPort.trim()}" }.orEmpty()
        // (what sshj, sudo or the engine said — «AUTH: sign in as root: …» — so a run that ends at the sign-in or at sudo keeps
        // it for the report too, §0 item 26c's b3)
        val said = error.message ?: error.javaClass.simpleName
        return when (error) {
            is SshError -> {
                // (a server that greeted and then ran out of time is not one that is off or shut)
                val answered = error.signingIn && error.kind == SshFailure.TIMEOUT
                Words((if (answered) ServerTexts.lost(error.kind) else ServerTexts.ssh(error.kind, login)).let { "${it.fact}. ${it.help}" }, said)
            }
            is PrivilegeError -> Words(ServerTexts.privilege(error.kind, login).let { "${it.fact}. ${it.help}" }, said)
            is HostKeyChanged -> Words("SSH-ключ сервера изменился. Проверьте сервер снова: приложение спросит, доверять ли новому ключу", said)
            is ReadBackFailed -> Words("Настройки подключения с сервера прочитать не удалось", error.reason)
            // (the app's own refusals — «доступ к этому VPS не найден» — are Russian already, and said as they are)
            else -> if (RunCauses.russian(said)) Words(said) else Words(RunCauses.engine(said) ?: "${RunCauses.INTERNAL} — подробности $where", said)
        }
    }

    /** [said]'s text for a line that has no report under it: its engine's words go to «Логи» ([RunCauses.IN_LOGS]). */
    private fun logged(said: Words, what: String): String {
        if (said.detail.isNotEmpty()) log.error("$what: ${said.text} (${said.detail})")
        return said.text
    }

    private fun open(run: Live, access: VpsAccess): Box? {
        val box = opener.open(access, pins) { _, _ -> }
        val mine = synchronized(lock) {
            (live === run).also {
                if (!it) return@also
                run.box = box
                // the server answers again: there is nothing to stop waiting for (2.6.1 item 31, the review's R2)
                if (run.view.lost) {
                    run.view = run.view.copy(lost = false, joining = true)
                    set(run.index, run.state)
                }
            }
        }
        // a run left while its session was being opened: closed the moment it opens, and nothing is started over it
        if (!mine) {
            runCatching { box.close() }
            return null
        }
        return box
    }

    /** Nothing was started (or nothing of it is on the server): said as that, over [box] — the list as it stands. */
    private fun notStarted(run: Live, reason: String, box: ServerBox? = boxOf(run.before), at: Long = now() / 1000, detail: String = "",
        fields: Map<String, String> = emptyMap()) {
        // a list newer than the one the panel's word was read for: the card asks again (card p3-swg-actions, the review's F3)
        if (box !== boxOf(run.before)) swgNodes.update { it - run.index }
        val view = run.view.end(RowState.Failed)
        val end = RunEnd(
            run.view.request, view.name, RunEnd.NOT_STARTED, cause = reason, tookMs = now() - view.startedAtMs, steps = view.steps, log = view.log,
            connects = run.connects, detail = detail, fields = fields,
        )
        if (leave(run, VpsState.Ended(end, box, at))) {
            log.error("${RunTexts.named(end.request.work, end.name)} не начато: $reason" + (if (detail.isEmpty()) "" else " ($detail)"))
        }
    }

    /**
     * Keeps the run's id, then sends its plan — the id first (§4.7's pendingRunId): a death in between finds the run by
     * it, or finds no run at all. Null: nothing started, and said. A link lost while the plan was being sent leaves it
     * unknown whether the run began: [chain] looks for it by its id over a new session.
     */
    private fun start(run: Live, box: Box, planned: RunRecord, plan: RunPlan): RunRecord? {
        val index = run.index
        val record = planned.copy(runId = Runner.newRunId())
        var stateBefore: DeployState = DeployState.Idle
        var recordBefore: RunRecord? = null
        synchronized(lock) {
            if (live !== run) return null
            stateBefore = coordinator(index).state
            recordBefore = kept(index)
            run.runId = record.runId
            run.starting = true
            keep(index, record)
            coordinator(index).move(DeployState.Running(record.runId))
        }
        val back = {
            synchronized(lock) {
                run.runId = null
                keep(index, recordBefore)
                coordinator(index).move(stateBefore)
            }
        }
        run.back = back
        update(run) { it.step(RunTexts.START) }
        val bytes = plan.core?.size ?: 0
        run.watch = StartWatch { way -> coreWent(run, way, bytes) }
        return send(run, box, record, plan)
    }

    /**
     * Sends [plan] as run [record]'s start over [box]; null when the box refused it or another work holds it, said so. A
     * start that threw keeps its error and its plan (2.6.1 item 13): [chain] asks for the run by its id over a new session,
     * and where the box has none sends it again (a link's kind) or says why it did not begin.
     */
    private fun send(run: Live, box: Box, record: RunRecord, plan: RunPlan): RunRecord? {
        synchronized(lock) {
            if (live !== run) return null
            run.starting = true
        }
        val outcome = try {
            box.start(record.runId, plan, run.watch ?: StartWatch()).also { run.startError = null }
        } catch (error: SshError) {
            run.startError = error
            run.resend = plan
            log.error("Запуск на сервере не прошёл: ${error.message}")
            runCatching { box.close() }
            run.box = null
            null
        } finally {
            run.starting = false
        }
        when (outcome) {
            null -> {}
            is StartOutcome.Started -> run.started = true
            // (a try sent again meets the run an earlier try did start after all: its own)
            is StartOutcome.Busy -> if (outcome.activeRunId == record.runId) run.started = true else {
                run.back?.invoke()
                notStarted(run, "На сервере уже идёт другая работа" + (outcome.activeRunId.takeIf { it.isNotEmpty() }?.let { " ($it)" } ?: "") + ". Дождитесь её конца и проверьте сервер снова")
                return null
            }
            is StartOutcome.Refused -> {
                run.back?.invoke()
                notStarted(run, RunCauses.startRefused(outcome.reason), detail = outcome.reason)
                return null
            }
        }
        // («Отменить» asked while the plan was on its way: [chain] tells the run first thing, by the id it has now)
        return record
    }

    /** How the run's core goes to the box (2.6.1 item 13), in its card's log and «Логи»: the report then says it too. */
    private fun coreWent(run: Live, way: CoreWay, bytes: Int) {
        val line = when (way) {
            is CoreWay.Fetched -> "Ядро CSQTT сервер скачал сам: ${way.url}"
            is CoreWay.Uploaded -> "Ядро CSQTT уходит на сервер отсюда (${RunTexts.megabytes(bytes.toLong())})" +
                (way.why?.let { "; сервер сам его не скачал: $it" } ?: "")
        }
        log.info(line)
        update(run) { it.line(line) }
    }

    /**
     * From a run that is on the box, or may be: followed by its id to its result, then what follows it — the
     * certificate's run, the read-back, the result. A lost link is made again (the run goes on at the server all the
     * same) and the run followed from its first line; when it cannot be, the run is left as lost, to be followed later.
     * This is where a run goes on after the process died, too.
     */
    private suspend fun chain(run: Live, access: VpsAccess, started: RunRecord) {
        var record = started
        var failures = 0
        // the runs followed to their end: reaching one is progress, and gives the tries back — once a run, so a step
        // after the end that keeps failing (a read-back that times out) is not tried for ever (the review's F3)
        val reached = HashSet<String>()
        while (true) {
            try {
                val box = run.box ?: open(run, access) ?: return
                // «Отменить» asked before the run had an id, or before a lost link was made again: told now, once
                if (run.cancelAsked && run.cancelTold != record.runId) sendCancel(run, box, record.runId)
                val certificate = record.stage == RunRecord.CERTIFICATE
                val attached = followRun(run, box, record.runId, certificate)
                if (reached.add(record.runId)) failures = 0
                val request = record.request
                val took = now() - run.view.startedAtMs
                when {
                    attached is Attached.Done && certificate -> {
                        val result = attached.result
                        when {
                            // the run's good news, said in its card where one stands; nothing to read for a good end said once
                            result.ok && result.cause.isEmpty() -> run.note("Сертификат Let's Encrypt получен", heed = false)
                            result.ok -> run.note(
                                "Сертификат Let's Encrypt не получен, панель осталась на своём" + leWhy(result.cause.removePrefix("the panel keeps its own certificate: ")),
                                detail = result.cause,
                            )
                            else -> run.note("Сертификат Let's Encrypt получить не удалось, панель осталась на своём" + leWhy(result.cause), detail = result.cause)
                        }
                        return finish(run, box, access, record, RunEnd(request, record.name, "ok", tookMs = took))
                    }
                    // the certificate's run is one of its own, after a verified instance: cut off, it undoes nothing; one whose
                    // start threw keeps the reason for the report (2.6.1 item 13)
                    certificate -> {
                        val why = run.startError?.takeIf { attached == Attached.NotFound }?.message.orEmpty()
                        run.note("Получение сертификата Let's Encrypt прервалось: панель осталась на своём", detail = why)
                        return finish(run, box, access, record, RunEnd(request, record.name, "ok", tookMs = took))
                    }
                    attached is Attached.Done -> {
                        val end = RunEnd.of(request, record.name, attached.result, took)
                        // (taken, with a word its owner should read: a chain without its middle, phones that do not know who issued it)
                        if (end.ok && end.cause.startsWith(OwnCert.NOTE)) run.note(end.cause.removePrefix(OwnCert.NOTE))
                        record = (if (end.ok && record.certificate) certificate(run, box, access, record) else null)
                            ?: return finish(run, box, access, record, end)
                    }
                    attached == Attached.Interrupted -> return interrupted(run, record)
                    // its start threw and the box has no such run: run.sh never reached its log, so nothing began there and it
                    // is sent again over this new session — for a lost link, a few times, never after «Отменить»; a box's
                    // own error (no room in /tmp) or a deadline (a link too slow for the core) would only meet itself
                    // again (2.6.1 item 13)
                    resendable(run) -> {
                        val tries = "${run.resends + 2} из ${retryPausesMs.size + 1}"
                        delay(retryPausesMs[run.resends++])
                        if (run.cancelAsked || synchronized(lock) { live !== run }) return gone(run, record, box)
                        "Работа не дошла до сервера: отправляю ещё раз ($tries)".let { line ->
                            log.info(line)
                            update(run) { it.line(line) }
                        }
                        record = send(run, box, record, run.resend ?: return gone(run, record, box)) ?: return
                    }
                    else -> return gone(run, record, box)
                }
            } catch (error: Exception) {
                run.box?.let { runCatching { it.close() } }
                run.box = null
                if (synchronized(lock) { live !== run }) return
                // a refused sign-in is never tried again (fail2ban counts them), and one that got no answer not beyond the
                // engine's own second try (the server may have counted it); a link that dropped is, a few times
                val pauses = if (record.request.work == Work.SwgInstall || record.request.work == Work.SwgUninstall) swgRetryPausesMs else retryPausesMs
                val again = error is SshError && error.kind.retryable && SshFailures.cutSignIn(error) == null && failures < pauses.size
                if (!again) return lost(run, record, words(error, access, RunCauses.IN_LOGS))
                update(run) { it.dropped() }
                delay(pauses[failures++])
                if (synchronized(lock) { live !== run }) return
            }
        }
    }

    /**
     * The certificate's run after a create, a move or a restore (deploy-cli's runLe), started; null when none was. A panel on
     * 127.0.0.1 alone gets none, as a create's form asks none for it (CreateSpec.certificate): run.sh's `le` would end at once
     * with nothing done, and the result would say a certificate was not had where nothing failed (§0 item 26c's b6).
     */
    private fun certificate(run: Live, box: Box, access: VpsAccess, record: RunRecord): RunRecord? {
        // (for the address the instance's panel is opened at: the read-back's; a read-back that fails is said by the end)
        val back = try {
            box.readBack(record.readBack, access.host.trim())
        } catch (_: ReadBackFailed) {
            return null
        }
        if (back.panelLocalOnly) return null
        // (a server put back with its owner's own certificate files: theirs is the choice)
        if (back.certFiles != null) return null
        val panelHost = back.panelHost
        val next = record.copy(runId = Runner.newRunId(), stage = RunRecord.CERTIFICATE)
        synchronized(lock) {
            if (live !== run) return null
            run.runId = next.runId
            run.starting = true
            keep(run.index, next)
            coordinator(run.index).move(DeployState.Running(next.runId))
        }
        val outcome = try {
            box.start(next.runId, LeRun.plan(record.readBack, panelHost))
        } catch (error: SshError) {
            // the link dropped while the plan was sent: whether the run began is asked by its id over a new session —
            // never a second certificate run beside one that may go on (the review's F2); its reason kept (2.6.1 item 13)
            run.startError = error
            log.error("Запуск получения сертификата не прошёл: ${error.message}")
            null
        } finally {
            run.starting = false
        }
        if (outcome == null) {
            runCatching { box.close() }
            run.box = null
            return next
        }
        if (outcome is StartOutcome.Started) return next
        val refused = (outcome as? StartOutcome.Refused)?.reason
        if (refused == null) run.note("Сертификат Let's Encrypt не запрошен: на сервере идёт другая работа")
        else run.note("Сертификат Let's Encrypt не запрошен" + leWhy(refused), detail = refused)
        return null
    }

    /** Why the certificate run did not give one ([cause], the engine's), to follow the note's words; its details in «Логи». */
    private fun leWhy(cause: String): String =
        RunCauses.said(cause)?.let { ": ${RunCauses.low(it.text)}" } ?: " — подробности ${RunCauses.IN_LOGS}"

    /**
     * Follows run [runId] from its first line. What the card showed of this run before — a link was lost, the process
     * died — is drawn again from there, on the rows that stood before the run began.
     */
    private fun followRun(run: Live, box: Box, runId: String, certificate: Boolean): Attached {
        synchronized(lock) {
            if (run.followed != runId) {
                run.followed = runId
                // (the percent is the main run's own: the certificate's run after it does not take the bar back)
                run.base = run.view.end(RowState.Done).copy(percent = if (certificate) run.view.percent else 0, phase = "", waitingFor = null)
            }
            val base = run.base ?: run.view
            if (live === run) {
                run.view = base.copy(cancelling = run.view.cancelling, name = run.view.name)
                set(run.index, run.state)
            }
        }
        return box.attach(runId) { event ->
            synchronized(lock) {
                if (live !== run) return@synchronized
                val view = run.view
                run.view = when (event) {
                    // (a run followed again is followed from its first line: its first phase says it is followed — the review's F6)
                    is RunEvent.Phase -> (RunTexts.phase(event.name, certificate)?.let { view.step(it) } ?: view).copy(phase = event.name, waitingFor = null, quiet = null, lost = false, joining = false)
                    is RunEvent.Percent -> if (certificate) view else view.copy(percent = event.value)
                    is RunEvent.Beat -> view.beat(event.waitingFor)
                    is RunEvent.Step -> view.line("${event.name}: ${event.command}")
                    is RunEvent.Output -> view.line(event.line)
                    is RunEvent.Note -> view.also { run.note("${event.title}. ${event.text}") }
                    is RunEvent.Result -> view
                }
                set(run.index, run.state)
                // (a line that changes nothing of these is no write: the coordinator keeps what it has)
                coordinator(run.index).move(DeployState.Running(runId, run.view.phase, run.view.percent, run.view.waitingFor))
            }
        }
    }

    /**
     * A run's end: after one that ended well, the connection is read back, asked from outside and written into a
     * profile (D2: a profile only from a read-back; an unreachable server's too — it is there), and the profiles
     * «Удалить и профили» named go; then the box is inspected again, so the list under the result is as the box is.
     * Done twice (a link lost in the middle of it) it writes the same.
     */
    private suspend fun finish(run: Live, box: Box, access: VpsAccess, record: RunRecord, result: RunEnd) {
        val index = run.index
        val request = record.request
        var end = result
        // the server's work is over: what is left is the app's own, and there is nothing to stop (the review's F10)
        update(run) { it.copy(over = true) }
        if (!end.ok) update(run) { it.end(RowState.Failed) }
        // the box's list is read anew below: a panel's word from before the run is not held against it (a server made since
        // would read as one being removed); the card asks again
        if (!run.looked) swgNodes.update { it - index }
        if (end.ok && record.readBack.isNotEmpty()) {
            update(run) { it.step(RunTexts.READ_BACK).copy(phase = "", waitingFor = null) }
            val connection = try {
                box.readBack(record.readBack, access.host.trim())
            } catch (failed: ReadBackFailed) {
                val said = RunCauses.readBack(failed.reason, record.readBack)
                run.note("${said.fact}: профиль не записан. ${said.advice.ifEmpty { "«Подключиться» у сервера в списке прочитает их снова" }}",
                    detail = failed.reason)
                null
            }
            if (connection != null) {
                update(run) { it.step(RunTexts.OUTSIDE) }
                val note = runCatching { askedOutside(connection) }.getOrElse {
                    log.error("Проверка снаружи: ${it.message ?: it.javaClass.simpleName}")
                    OutsideNote("проверить не удалось — подробности ${RunCauses.IN_LOGS}")
                }
                val written = writes.record(
                    index, request.profile,
                    ServerRecord(
                        connection.host, connection.udpPort, connection.webPort, connection.panelHost, connection.mainPassword, connection.webUser,
                        connection.webPass, connection.secretPath, connection.certSha256,
                        // «Звонки VK» of the server (plan VK-ACCOUNT-ENTRY §4a.5): «Создать новый» and «Восстановить» write the
                        // profile's way from it; a profile made by any run takes it too
                        vkCalls = connection.vkCalls,
                        prov = connection.prov,
                        takesWay = request.work == Work.Create || request.work == Work.Resume || request.work == Work.Restore,
                        title = connection.title,
                        panelLocal = connection.panelLocalOnly,
                    ),
                    record.fresh,
                )
                if (written == null) run.note("Профиль не записан: свободных мест для профилей нет") else update(run) { it.copy(written = written) }
                end = end.copy(
                    outside = note, profile = written?.profile, profileName = written?.name.orEmpty(), profileMade = written?.made == true,
                    instance = record.readBack,
                )
            }
        }
        // «Подключиться» is the profile: one it could not write is no result (the review's F5)
        if (end.ok && request.work.readsOnly && end.profile == null) {
            end = end.copy(kind = RunEnd.NOT_STARTED, cause = run.notes.lastOrNull().orEmpty())
            run.notes.clear()
        }
        if (end.ok && request.dropProfiles.isNotEmpty()) {
            val gone = writes.dropProfiles(request.dropProfiles)
            gone.forEach { run.note("Профиль «$it» удалён из приложения", heed = false) }
            if (gone.size < request.dropProfiles.size) run.note("Профиль, на котором сейчас работает туннель, оставлен")
        }
        if (request.work == Work.SwgInstall || request.work == Work.SwgUninstall || request.work.viaPanel) {
            swgReads.update { it - index }
        }
        if (request.work == Work.SwgInstall || request.work == Work.SwgUninstall) {
            swgSettle(run, index, record, end, box)?.let { end = end.copy(outside = it) }
            // swgPanel installed: «Шаг 2 из 2» stands as the result's question, never a line said once (§1.6)
            if (request.work == Work.SwgInstall && end.ok) run.heed = true
        }
        update(run) { it.step(RunTexts.INSPECT_AFTER).copy(phase = "", waitingFor = null) }
        // (a list that could not be read is no reason to hold a result back: the result stands without one)
        val report = runCatching { box.inspect(emptyList()) }.getOrNull()
        val at = now() / 1000
        val after = report?.let { ServerBox.checked(it, carried(), at) }?.takeIf { it.opensList }
        // the one tap's end (change 1): the profile picked and the VPN started — with the app in front, and over the tunnel
        // as the user left it at the tap; a run followed again after the process died has no tap to go by
        val profile = end.profile
        val connect = run.connects && end.ok && profile != null && run.at != null && foreground() &&
            runCatching { tunnel.at() }.getOrNull() == run.at
        synchronized(lock) {
            if (live !== run) return
            val view = run.view.end(if (report == null) RowState.Failed else RowState.Done)
            end = end.copy(
                tookMs = now() - view.startedAtMs, notes = run.notes.distinct(), version = record.version, runId = record.runId,
                steps = view.steps, log = view.log, connects = run.connects, detail = run.details.distinct().joinToString("; "),
                action = record.action,
            )
            // a good end is said once and goes (§0 item 26, change 2): its record closed at once, so no process brings it
            // back, and the list under it asks nothing; anything else stands as its card, a question until handled
            val list = after.takeIf { end.saidOnce(run.heed, listed = after != null) }
            keep(index, record.copy(end = end, report = report.orEmpty(), checkedAt = at, closed = list != null, seen = false))
            coordinator(index).move(DeployState.Finished(RunResult(end.kind, end.step, end.cause, "")))
            leave(run, if (list != null) VpsState.Checked(list, at, asked = false) else VpsState.Ended(end, after, at))
            if (list != null) said.value = GoodEnd(index, records[index]?.title.orEmpty(), end, now(), connects = connect)
        }
        if (connect && profile != null) connects.value = ConnectAsk(index, profile, now())
        val line = "${RunTexts.named(request.work, end.name)}: ${RunTexts.title(end)}" + (end.cause.takeIf { it.isNotEmpty() && !end.ok }?.let { " — $it" } ?: "")
        if (end.ok) log.ok(line) else log.error(line)
        // (the engine's words behind the end's own: an ok end has no report to carry them)
        if (end.detail.isNotEmpty()) log.error("Подробно: ${end.detail}")
        end.outside?.let { log.error("${it.title}: ${it.text}") }
    }

    /** The run's unit ended with no result — a reboot, a kill: kept as that, with what can be done about it. */
    private fun interrupted(run: Live, record: RunRecord) = synchronized(lock) {
        if (live !== run) return@synchronized
        val view = run.view.end(RowState.Failed)
        keep(run.index, record.copy(seen = false))
        coordinator(run.index).move(DeployState.Interrupted(record.runId))
        log.error("${RunTexts.named(record.request.work, record.name)}: работа на сервере прервана")
        leave(run, VpsState.Ended(cutOff(record, view.phase).copy(tookMs = now() - view.startedAtMs, steps = view.steps, log = view.log), null, now() / 1000))
    }

    /**
     * The box has no such run: its start never reached it. What was kept before it is kept again — the list and its
     * question, in the process that asked; a later process has only the run's id, and keeps nothing — and it is said, with
     * why where this process knows it: the error its start threw (2.6.1 item 13), never a cause guessed. A start the box
     * answered «started» whose log cannot be read here goes on there: it is left as lost, never «nothing changed». What the
     * start's tries left in the box's /tmp goes over [box], the session that found no run.
     */
    private fun gone(run: Live, record: RunRecord, box: Box) {
        run.watch?.let { watch -> runCatching { box.clean(watch) } }
        if (run.started && run.startError == null) {
            return lost(run, record, Words("Работа на сервере запущена, но её ход отсюда не читается", "the start answered started; its tail gave no CSQTT_TAIL header"))
        }
        val back = run.back
        synchronized(lock) {
            if (live !== run) return
            if (back == null) {
                keep(run.index, null)
                coordinator(run.index).move(DeployState.Idle)
            }
        }
        back?.invoke()
        val error = run.startError ?: return notStarted(run, "Работа на сервере не началась. На сервере ничего не изменено")
        val why = RunCauses.startFailed(error.kind, error.detail)
        val tries = if (run.resends > 0) " — попыток: ${run.resends + 1}" else ""
        notStarted(run, "Работа на сервере не началась: ${why.fact}$tries. На сервере ничего не изменено" +
            (if (why.advice.isEmpty()) "" else ". ${why.advice}"), detail = error.message.orEmpty())
    }

    /**
     * A start whose link was lost (CLOSED), of a run the box does not have, with tries left (2.6.1 item 13). Not a TIMEOUT:
     * an upload past its deadline on a link that slow would run out the same way at every try (the review's F1).
     */
    private fun resendable(run: Live): Boolean =
        run.resend != null && run.startError?.kind == SshFailure.CLOSED && !run.cancelAsked && run.resends < retryPausesMs.size

    /**
     * The link is lost and could not be made again. The run goes on at the server; what was kept of it stays, so it is
     * followed again by its id — by «Подключиться снова», or when the app starts next.
     */
    private fun lost(run: Live, record: RunRecord, why: Words) {
        // the same run lost again after a process death, its loss seen before it (the record's mark): no news to call for
        // (§0 item 26, change 3) — a run's real end is still news: finish and interrupted write the mark off
        synchronized(lock) {
            if (live === run && kept(run.index)?.takeIf { it.runId == record.runId && it.end == null }?.seen == true) seen += run.index
        }
        val view = run.view
        val end = RunEnd(record.request, record.name, RunEnd.LOST, step = view.phase, cause = why.text, tookMs = now() - view.startedAtMs,
            runId = record.runId, version = record.version, steps = view.steps, log = view.log, detail = why.detail)
        if (leave(run, VpsState.Ended(end, null, now() / 1000))) {
            log.error("${RunTexts.named(record.request.work, record.name)}: связь с сервером потеряна (${why.text}" + (if (why.detail.isEmpty()) ")" else "; ${why.detail})"))
        }
    }

    /** A run kept as going on that nobody follows yet: «Подключиться снова» follows it. */
    private fun lostEnd(record: RunRecord) = RunEnd(record.request, record.name, RunEnd.LOST, runId = record.runId, version = record.version)

    /** Under the lock: a run that goes on at the server with nobody following it is followed again, by its id. */
    private fun follow(index: Int, record: RunRecord) {
        if (live != null) return
        val run = begin(index, RunProgress(record.request, record.name, record.startedAtMs, lost = true).step(RunTexts.SIGN_IN), null)
        run.runId = record.runId
        keepAlive()
        scope.launch {
            val access = runCatching { access(index) }.getOrNull()
            if (access == null) {
                lost(run, record, Words("Доступ к этому VPS по SSH не найден"))
                return@launch
            }
            log.begin("${RunTexts.named(record.request.work, record.name)} · ${access.host.trim()}: продолжаем следить")
            try {
                // the panel's server has no run on the box: its calls are asked again from the first — each answers the same twice, but a restart, which is done again
                if (record.request.work.viaPanel) {
                    val box = try {
                        open(run, access)
                    } catch (error: Exception) {
                        lost(run, record, words(error, access, RunCauses.IN_LOGS))
                        null
                    } ?: return@launch
                    if (record.request.work == Work.SwgRestart || record.request.work == Work.SwgRemove) swgAct(run, box, access, record)
                    else swgCreate(run, box, access, record)
                    return@launch
                }
                chain(run, access, record)
            } finally {
                run.box?.let { runCatching { it.close() } }
            }
        }
    }

    /**
     * «Не ждать»: the link is being made again and the user will not wait for it (2.6.1 item 31: a server that does not come
     * back). The run is left as lost at once, as when the tries run out; at the server nothing is touched. Only while there is
     * no session ([open] ends the loss): over one, the run would be followed on beside the card that says it is not.
     */
    fun stopWaiting(index: Int) = synchronized(lock) {
        val run = live?.takeIf { it.index == index && it.view.lost } ?: return@synchronized
        val record = kept(index)?.takeIf { it.runId == run.runId } ?: return@synchronized
        lost(run, record, Words("Вы решили не ждать"))
    }

    /** «Подключиться снова» of a run the link to which was lost. */
    fun followAgain(index: Int) = synchronized(lock) {
        val state = shown.value[index] as? VpsState.Ended ?: return@synchronized
        if (state.end.kind != RunEnd.LOST) return@synchronized
        val record = kept(index)?.takeIf { it.runId == (coordinator(index).state as? DeployState.Running)?.runId } ?: return@synchronized
        follow(index, record)
    }

    /**
     * «Отменить». Before anything was sent to the server the work ends here, and its session is closed under it — at
     * once, or the moment it opens. From the moment the plan is on its way the session is never just closed (the run
     * would go on with nobody to stop it): the run is told to stop, as soon as it has an id to be told by, and is
     * followed to its end — it stops at its next safe point and undoes what it made.
     */
    fun cancelRun(index: Int) {
        var close: Box? = null
        var tell: Pair<Box, String>? = null
        val run = synchronized(lock) {
            val run = live?.takeIf { it.index == index } ?: return
            if (run.runId == null && !run.starting) {
                close = run.box
                leave(run, run.before ?: VpsState.Unchecked)
            } else {
                run.cancelAsked = true
                run.view = run.view.copy(cancelling = true)
                set(index, run.state)
                val box = run.box
                val id = run.runId
                if (!run.starting && box != null && id != null) tell = box to id
            }
            run
        }
        if (tell == null && !run.cancelAsked) log.info("Отменено: на сервер ничего не отправлено")
        close?.let { runCatching { it.close() } }
        tell?.let { (box, id) -> scope.launch { sendCancel(run, box, id) } }
    }

    private fun sendCancel(run: Live, box: Box, runId: String) {
        when (runCatching { box.cancel(runId) }.getOrNull()) {
            CancelOutcome.Requested -> {
                run.cancelTold = runId
                log.info(if (run.view.installing) "Остановка: установщик swgPanel будет остановлен, начатое останется на сервере" else "Отмена: работа остановится на ближайшем безопасном шаге и уберёт за собой")
            }
            is CancelOutcome.Refused -> {
                // inside its switch a run is not stopped: it finishes, or undoes itself
                run.cancelAsked = false
                update(run) { it.copy(cancelling = false) }
                log.info(if (run.view.installing) "Остановить уже нельзя: установщик swgPanel снова работает"
                    else "Отменить уже нельзя: идёт переключение, работа закончится сама или откатится")
            }
            else -> {}
        }
    }

    /**
     * A result is put away («Закрыть», «К серверам»). The list under it stays and asks nothing: an action was chosen.
     * A run that was cut off or lost is not put away — it is continued, followed again, or the server is checked.
     */
    fun closeResult(index: Int) = synchronized(lock) {
        val state = shown.value[index] as? VpsState.Ended ?: return@synchronized
        val kind = state.end.kind
        if (kind == RunEnd.LOST || kind == RunEnd.INTERRUPTED || state.rechecking) return@synchronized
        // a refused «Продолжить» put away: the run it would have continued is still cut off, and is shown as that again,
        // with its «Продолжить» (the verify's N3)
        (coordinator(index).state as? DeployState.Interrupted)?.let { cut ->
            kept(index)?.takeIf { it.runId == cut.runId }?.let { record ->
                set(index, VpsState.Ended(cutOff(record, ""), null, now() / 1000))
                return@synchronized
            }
        }
        // a refusal before the run kept nothing of its own; one the run's end made (a «Подключиться» that wrote no
        // profile) is in the record, and is put away there
        if (kind != RunEnd.NOT_STARTED || kept(index)?.end == state.end) {
            val record = kept(index)
            if (state.box == null || record == null) {
                keep(index, null)
                coordinator(index).move(DeployState.Idle)
            } else {
                keep(index, record.copy(closed = true))
            }
        }
        set(index, state.box?.let { VpsState.Checked(it, state.atSeconds, asked = false) } ?: VpsState.Unchecked)
    }

    /**
     * «Проверить снова» of a server that did not answer from outside: its connection is read back again (nothing of it
     * is kept) and asked from here once more. Nothing changes on the server.
     */
    fun recheckOutside(index: Int) {
        val state = synchronized(lock) {
            val state = shown.value[index] as? VpsState.Ended ?: return
            if (state.rechecking || (state.end.instance.isEmpty() && state.end.request.work != Work.SwgInstall) || index in runs) return
            set(index, state.copy(rechecking = true))
            state
        }
        scope.launch {
            var access: VpsAccess? = null
            val note = try {
                access = access(index) ?: error("доступ к этому VPS не найден")
                when (state.end.request.work) {
                    // a new master: its panel's port from the phone; a server made through the panel: this phone's device
                    // on it, asked again (it answers the same), checked as at the end (the review's O8)
                    Work.SwgInstall -> state.end.request.swg?.master?.let { m -> masterOutside(m.address, m.port) }
                    Work.SwgCreate, Work.SwgConnect -> swgOutsideAgain(index, access, state.end)
                    else -> opener.open(access, pins) { _, _ -> }.use { box -> askedOutside(box.readBack(state.end.instance, access.host.trim())) }
                }
            } catch (error: Exception) {
                OutsideNote.notAsked(RunCauses.low(logged(words(error, access, RunCauses.IN_LOGS), "Проверка снаружи")), state.end.outside)
            }
            synchronized(lock) {
                val current = shown.value[index] as? VpsState.Ended ?: return@synchronized
                if (current.end != state.end) return@synchronized
                outsideNow(index, current, note)
            }
        }
    }

    /** «Скрыть»: this result's note about the panel goes, for the next process too; the next run or check that finds it says it anew. */
    fun hideOutside(index: Int) = synchronized(lock) {
        val state = shown.value[index] as? VpsState.Ended ?: return
        if (state.end.outside?.panel == true) outsideNow(index, state, null)
    }

    /** The result with [note] in place of the one it had, shown and kept; under [lock]. */
    private fun outsideNow(index: Int, state: VpsState.Ended, note: OutsideNote?) {
        val end = state.end.copy(outside = note)
        kept(index)?.takeIf { it.end != null }?.let { keep(index, it.copy(end = end)) }
        set(index, state.copy(end = end, rechecking = false))
    }

    // ── «Вход без пароля» (P3 B4b-2; APP-PLAN §6.3, P2 B2; the operator, 2026-12-03) ─────────────────────────────────

    /** «Вход без пароля» or its undoing goes on for VPS [index]: no check or run starts beside it. */
    private fun keyBusy(index: Int): Boolean = index in renaming || keyWork.value.let { it != null && it.busy && it.vps == index }

    /** VPSes a server of which is being renamed ([rename]), under [lock]: no check, run or key's work meanwhile. */
    private val renaming = HashSet<Int>()

    /**
     * One sign-in at a time on a VPS: not beside its check, its run, or another key's work. When free, [work] is marked
     * as going on, under the same lock, so no check or run starts in between.
     */
    private fun keyStarts(work: KeyWork): Boolean = synchronized(lock) {
        val free = work.vps !in runs && live?.index != work.vps && work.vps !in renaming && keyWork.value?.busy != true
        if (free) keyWork.value = work
        free
    }

    /** [detail]: the engine's words behind a failure, in the same «Логи» line (one line a failure). */
    private fun keyEnds(work: KeyWork, detail: String = "") {
        keyWork.value = work.copy(busy = false)
        if (work.failure != null) {
            log.error("${if (work.on) "Вход без пароля" else "Отключить вход без пароля"}: ${work.failure}" + if (detail.isEmpty()) "" else " ($detail)")
        } else work.done?.let(log::ok)
    }

    /**
     * «Вход без пароля» of a record that signs in with a password: the app's own ed25519 key, SAVED first (a pending
     * key from a try that was cut off is taken again), its line added for the login user, then a sign-in by the key
     * alone — only after that one is through does the record sign in by it, and a root login's password is dropped (a
     * sudo login keeps its own: sudo asks for it). A key that does not sign in has its line taken away again, and the
     * record stays as it was. False when another sign-in to this VPS goes on.
     */
    fun keyOn(index: Int): Boolean {
        val work = KeyWork(index, on = true)
        if (!keyStarts(work)) return false
        scope.launch {
            var access: VpsAccess? = null
            var detail = ""
            val end = try {
                val now = access(index) ?: error("доступ к этому VPS не найден")
                access = now
                if (now.byKey) error("вход без пароля включается у входа по паролю")
                if (now.password.isEmpty()) error("нужен пароль: впишите его в «Доступ по SSH» и проверьте сервер")
                val key = now.pendingKey.takeIf { it.isNotBlank() && now.pendingPub.isNotBlank() }?.let { LoginKey(it, now.pendingPub) }
                    ?: LoginKey.generate().also { made -> if (!writes.pendingKey(index, made)) error("ключ не сохранился на телефоне") }
                var root = false
                opener.open(now, pins) { _, _ -> }.use { box ->
                    root = box.root
                    box.installKey(key)
                    // the key signs in by itself, and becomes root as before, before anything of the password goes
                    try {
                        opener.open(now.copy(byKey = true, privateKey = key.privateKey, keyPassphrase = "", certificate = ""), pins) { _, _ -> }.close()
                    } catch (refused: Exception) {
                        val off = runCatching { box.removeKey(key.publicBlob) }.isSuccess
                        val said = words(refused, now, RunCauses.IN_LOGS)
                        detail = said.detail
                        throw KeyRefused("вход по ключу не удался: ${RunCauses.low(said.text)}. " +
                            (if (off) "Ключ убран, вход по паролю остался" else "Вход по паролю остался; строку ключа убрать не удалось"))
                    }
                }
                writes.useKey(index, key, dropPassword = root)
                work.copy(done = if (root) "Вход без пароля включён: пароль root на телефоне больше не хранится"
                else "Вход без пароля включён: пароль ${now.login.trim()} остался на телефоне для sudo")
            } catch (refused: KeyRefused) {
                work.copy(failure = refused.message)
            } catch (error: Exception) {
                val said = keyWords(error, access)
                detail = said.detail
                work.copy(failure = said.text)
            }
            keyEnds(end, detail)
        }
        return true
    }

    /**
     * A key's failure in words: the box's own reason where authorized_keys could not be changed (the key script's refusal,
     * through [RunCauses]) — a key put on, or one [removing] taken off — else the sign-in's.
     */
    private fun keyWords(error: Exception, access: VpsAccess?, removing: Boolean = false): Words {
        if (error !is SshError || !error.detail.startsWith("authorized_keys:")) return words(error, access, RunCauses.IN_LOGS)
        val said = error.detail.removePrefix("authorized_keys:").trim().removePrefix("error ").let(RunCauses::say)
        val what = if (removing) "с сервера ключ не убран" else "на сервере ключ не записан"
        return Words(what + (said?.let { ": ${RunCauses.low(it)}" } ?: " — подробности ${RunCauses.IN_LOGS}"), error.detail)
    }

    /**
     * «Отключить вход без пароля» (the operator, 2026-12-03: a root login's password asked and checked first): a sign-in
     * with [password] (null: the record's own, a sudo login's) — only when it is through is the app's key line taken off
     * the server, and the record signs in by that password from here. A password the server refuses changes nothing.
     */
    fun keyOff(index: Int, password: String?): Boolean {
        val work = KeyWork(index, on = false)
        if (!keyStarts(work)) return false
        scope.launch {
            var access: VpsAccess? = null
            var detail = ""
            val end = try {
                val now = access(index) ?: error("доступ к этому VPS не найден")
                access = now
                if (now.appKeyPub.isEmpty()) error("вход без пароля здесь не включён")
                val pass = password ?: now.password
                if (pass.isEmpty()) error("нужен пароль")
                val byPassword = now.copy(byKey = false, password = pass, privateKey = "", keyPassphrase = "", certificate = "")
                opener.open(byPassword, pins) { _, _ -> }.use { box ->
                    box.removeKey(now.appKeyPub)
                    if (now.pendingPub.isNotBlank()) runCatching { box.removeKey(now.pendingPub) }
                }
                writes.dropKey(index, password)
                work.copy(done = "Вход без пароля отключён: ключ приложения убран с сервера, вход по паролю")
            } catch (error: Exception) {
                val said = keyWords(error, access, removing = true)
                detail = said.detail
                work.copy(failure = said.text + ". Ключ приложения остался, вход без пароля работает")
            }
            keyEnds(end, detail)
        }
        return true
    }

    /**
     * «Удалить из приложения» of a VPS the app signs in to by its own key (the operator, 2026-12-03: the key leaves with the
     * VPS): its line taken off the server first, over the key's own sign-in; then the record forgets the key, so that
     * «Вернуть» brings back a record that asks for the password, not a key the server no longer takes. False: the server
     * did not answer, or refused — the line stays, which the deletion's message says. Null: another key's sign-in goes on
     * (a deletion tapped again, another VPS's): nothing was tried, and the VPS is not deleted yet (the verify's N1).
     */
    suspend fun removeAppKey(index: Int): Boolean? {
        val access = runCatching { access(index) }.getOrNull() ?: return false
        if (access.appKeyPub.isEmpty()) return false
        // a key's work like the others: no check or run starts on the VPS while its line is being taken off (the review's F7)
        if (!keyStarts(KeyWork(index, on = false))) return null
        return try {
            kotlinx.coroutines.withContext(Dispatchers.IO) {
                opener.open(access, pins) { _, _ -> }.use { box ->
                    box.removeKey(access.appKeyPub)
                    if (access.pendingPub.isNotBlank()) runCatching { box.removeKey(access.pendingPub) }
                }
            }
            writes.dropKey(index, null)
            log.ok("Ключ приложения убран с сервера ${access.host.trim()}")
            true
        } catch (error: Exception) {
            keyWords(error, access, removing = true).let { log.error("Ключ приложения не убран с сервера ${access.host.trim()}: ${it.text}" + if (it.detail.isEmpty()) "" else " (${it.detail})") }
            false
        } finally {
            keyWork.value = null
        }
    }

    private class KeyRefused(message: String) : Exception(message)

    /** «Журнал» of instance [id] on VPS [index]: its unit's last lines, read as root; nothing changes on the server. */
    fun readJournal(index: Int, name: String, id: String) {
        val asked = JournalView(index, name)
        read.value = asked
        scope.launch {
            var access: VpsAccess? = null
            val view = try {
                access = access(index) ?: error("доступ к этому VPS не найден")
                asked.copy(lines = opener.open(access, pins) { _, _ -> }.use { it.journal(id) })
            } catch (error: Exception) {
                asked.copy(failure = logged(words(error, access, RunCauses.IN_LOGS), "Журнал $name"))
            }
            // (the sheet was closed, or another was opened, meanwhile: this one's answer is nobody's)
            read.update { if (it === asked) view else it }
        }
    }

    fun closeJournal() {
        read.value = null
    }

    /**
     * How the panel of server [id] on VPS [index] is opened, read back over SSH as «Подключиться» reads it, with no profile
     * made (item 21 of 2.6.1). It goes to the caller alone: nothing of it is kept here or said in «Логи». A read whose sheet
     * was closed meanwhile says nothing either, whatever it ends in.
     */
    suspend fun readPanel(index: Int, name: String, id: String): PanelRead = kotlinx.coroutines.withContext(Dispatchers.IO) {
        var access: VpsAccess? = null
        val what = "Доступ к панели $name"
        try {
            val with = access(index) ?: error("доступ к этому VPS не найден")
            access = with
            val connection = opener.open(with, pins) { _, _ -> }.use { it.readBack(id, with.host.trim()) }
            PanelRead.Read(PanelAccess(connection.panelUrl, connection.webUser, connection.webPass), connection.panelLocalOnly)
        } catch (closed: kotlinx.coroutines.CancellationException) {
            throw closed
        } catch (failed: ReadBackFailed) {
            ensureActive()
            PanelRead.Failed(logged(Words(RunCauses.readBack(failed.reason, id).text, failed.reason), what))
        } catch (error: Exception) {
            ensureActive()
            PanelRead.Failed(logged(words(error, access, RunCauses.IN_LOGS), what))
        }
    }

    /** «Сертификат панели» of server [id] on VPS [index] (2.6.1 item 39), read as [readPanel] reads. The files' paths go to the sheet alone. */
    suspend fun readCert(index: Int, name: String, id: String): CertRead = certWork(index, "Сертификат панели $name", {
        val c = it.readBack(id, "")
        CertRead.Read(c.panelHost, c.certFiles, c.certNames, c.certUntil, RunCauses.low(c.certOver.removePrefix("Сертификат ")), c.certWhy)
    }, CertRead::Failed)

    /**
     * What the server says of [files] for its panel at [panel], by the sheet's field ([CreateTexts.CHAIN], …; "" for a check that did not
     * happen); empty: it can use them. An address that is [changed] is asked about as «Создать новый» asks: does it lead to this server.
     */
    suspend fun checkCert(index: Int, name: String, id: String, files: CertFiles, panel: String, changed: Boolean): Map<String, String> =
        certWork(index, "Проверка сертификата $name", { box ->
            val own = boxOf(shown.value[index])?.preflight
            val host = access(index)?.host?.trim().orEmpty()
            val leads = if (!changed || own == null) null else {
                val facts = box.names(listOf(panel))
                Addresses.panelProblem(panel, facts, Addresses.leadsHere(com.csqtt.deploy.run.CreateRun.publicAddress(own, host), host, box.reachedAt))
            }
            CreateTexts.refusedFiles(box.checkCert(id, files, panel)).ifEmpty { if (leads == null) emptyMap() else mapOf("panel" to leads) }
        }, { mapOf("" to it) })

    /** One look at the box for the certificate's sheet: [work]'s answer, or [failed] with why there is none. */
    private suspend fun <T> certWork(index: Int, what: String, work: suspend (Box) -> T, failed: (String) -> T): T =
        kotlinx.coroutines.withContext(Dispatchers.IO) {
            var access: VpsAccess? = null
            try {
                val with = access(index) ?: error("доступ к этому VPS не найден")
                access = with
                opener.open(with, pins) { _, _ -> }.use { work(it) }
            } catch (closed: kotlinx.coroutines.CancellationException) {
                throw closed
            } catch (refused: ReadBackFailed) {
                ensureActive()
                failed(logged(Words(RunCauses.CERT_UNREAD, refused.reason), what))
            } catch (refused: CertCheckFailed) {
                ensureActive()
                failed(logged(Words(RunCauses.CERT_UNREAD, refused.reason), what))
            } catch (error: Exception) {
                ensureActive()
                failed(logged(words(error, access, RunCauses.IN_LOGS), what))
            }
        }

    /**
     * «Переименовать» of a server (card p3-server-title): [target] of VPS [index] is called [title] from now on, "" for none —
     * one of ours by a file beside its store, one of its swgPanel node ([onPanel]) by the panel. Nothing is restarted. Those
     * of its [profiles] the app named itself follow, and the list shows it with no new check. Null: done; else why not, in the
     * screen's words. On the owner's scope: a dialog closed meanwhile stops nothing halfway.
     */
    suspend fun rename(index: Int, target: String, onPanel: Boolean, title: String, profiles: List<Int>): String? {
        val free = synchronized(lock) { (index !in runs && live?.index != index && !keyBusy(index)).also { if (it) renaming += index } }
        if (!free) return RENAME_BUSY
        return scope.async {
            try {
                val (was, refused) = if (onPanel) renameOnPanel(index, target, title) else renameOurs(index, target, title)
                if (refused == null) {
                    writes.followTitle(index, profiles, was, title)
                    log.ok("Сервер ${shownName(was, target)} теперь называется ${shownName(title, target)}")
                }
                refused
            } finally {
                synchronized(lock) { renaming -= index }
            }
        }.await()
    }

    /** What it was called, and why it was not renamed (null: it was). */
    private suspend fun renameOurs(index: Int, target: String, title: String): Pair<String, String?> {
        val list = boxOf(shown.value[index]) ?: return "" to SWG_CHECK_AGAIN
        val install = list.entries.firstOrNull { it.installation.name == target }?.installation ?: return "" to SWG_CHECK_AGAIN
        val id = runCatching { Maintenance.idOf(install) }.getOrNull() ?: return "" to SWG_CHECK_AGAIN
        var access: VpsAccess? = null
        try {
            val with = access(index) ?: return "" to "Доступ к этому VPS не найден"
            access = with
            opener.open(with, pins) { _, _ -> }.use { it.rename(id, title) }
        } catch (refused: RenameRefused) {
            val gone = refused.reason.endsWith("is not installed")
            val said = if (gone) "Этого сервера на VPS больше нет. $SWG_CHECK_AGAIN" else "Имя не записалось на сервер — подробности ${RunCauses.IN_LOGS}"
            return "" to logged(Words(said, refused.reason), "Переименовать ${install.label}")
        } catch (error: Exception) {
            if (error is kotlinx.coroutines.CancellationException) throw error
            return "" to logged(words(error, access, RunCauses.IN_LOGS), "Переименовать ${install.label}")
        }
        // the list as a check would read it now, on the screen and as it is kept for the next process
        synchronized(lock) {
            val state = shown.value[index]
            if (boxOf(state) !== list) return@synchronized
            val report = ServerTitle.inReport(list.report, id, title)
            val now = (if (list.draft != null) ServerBox.from(report, carried(), list.checkedAt, list.draft) else ServerBox.checked(report, carried(), list.checkedAt))
                ?: return@synchronized
            when (val at = coordinator(index).state) {
                is DeployState.Choosing -> coordinator(index).move(at.copy(report = report))
                is DeployState.Finished -> kept(index)?.let { keep(index, it.copy(report = report)) }
                else -> {}
            }
            when (state) {
                is VpsState.Checked -> set(index, state.copy(box = now))
                is VpsState.Ended -> set(index, state.copy(box = now))
                else -> {}
            }
        }
        return install.title to null
    }

    /** [renameOurs], of a server the node's panel keeps. */
    private suspend fun renameOnPanel(index: Int, iface: String, title: String): Pair<String, String?> {
        val host = boxOf(shown.value[index])?.swg ?: return "" to SWG_CHECK_AGAIN
        val node = swgNodes.value[index] ?: return "" to SWG_CHECK_AGAIN
        val panel = swgPanelOf(index, host) ?: return "" to SWG_NEED_CODE
        val answer = try {
            swgReach(panel) { way -> SwgApi.renameServer(way, panel.token, node.id, iface, title) } ?: return "" to SWG_NO_SSH
        } catch (error: Exception) {
            if (error is kotlinx.coroutines.CancellationException) throw error
            return "" to logged(words(error, null, RunCauses.IN_LOGS), "Переименовать $iface")
        }
        if (answer !is SwgAnswer.Ok) return "" to if (answer is SwgAnswer.Refused) SwgWords.refusal(answer) else SwgWords.answer(answer, panel.url)
        val was = SwgRows.title(node, iface)
        swgNodes.update { all ->
            val now = all[index] ?: return@update all
            all + (index to now.copy(servers = now.servers.map { if (it.iface == iface) it.copy(title = title) else it }))
        }
        return was to null
    }

    // ================================================================================================================
    // «На swgPanel» (card p3-create-swg; CREATE-NEW-PLAN §1.4–§1.7, §2; plan docs/CSQTT-CREATE-SWG-PLAN.md §3.2)
    // ================================================================================================================

    /** Moves when a login the app keeps for a master changes outside a run's end (a check settling a lost install's). */
    val swgLogins = MutableStateFlow(0)

    /** VPSes whose check found a master's install of the app's that started and never ended here (under [lock]). */
    private val swgUnsettled = HashSet<Int>()

    /** The sheet's read of «На swgPanel», by VPS: the panel's access, the node in it, its proposal for a server. */
    val swgReads = MutableStateFlow<Map<Int, SwgRead>>(emptyMap())

    /**
     * Reads «На swgPanel» for VPS [index] as its last check found it: the panel on this box (its door, through the box: a code
     * signed by root and paired once, CREATE-NEW-PLAN §2.3), or the panel a node of this box syncs to (a token the app holds,
     * else [code] — «Код из панели»); then the node by its key and the panel's proposal. Nothing on the server changes,
     * except the panel's own record of this phone (its pairing).
     */
    fun swgRead(index: Int, code: String? = null) {
        if (swgReads.value[index] == SwgRead.Reading) return
        swgReads.update { it + (index to SwgRead.Reading) }
        scope.launch {
            val read = runCatching { readSwg(index, code) }.getOrElse { SwgRead.Failed(words(it as? Exception ?: Exception(it), null).text) }
            swgReads.update { it + (index to read) }
        }
    }

    /**
     * «Код из панели» in a node's install (§1.5, F-CreateNodeCode): exchanged at once (15 minutes, one use), the panel kept
     * only from a verified answer. The panel, or null with why in the screens' words.
     */
    suspend fun swgPair(code: String): Pair<SwgPanel?, String> = kotlinx.coroutines.withContext(Dispatchers.IO) {
        val read = SwgCode.read(code) ?: return@withContext null to SWG_NOT_A_CODE
        if (read.url.isEmpty()) return@withContext null to SWG_BOX_CODE
        when (val a = SwgApi.pair(SwgWay.Https(read.url, read.pin), read.text, writes.swgInstallId(), SwgPanels.label())) {
            is SwgAnswer.Ok -> swgKeep(read.url, if (a.byPin) read.pin else "", a.data.optString("token")).also {
                swgReads.update { m -> m.filterValues { v -> v !is SwgRead.NeedCode } }
            } to ""
            is SwgAnswer.Refused -> null to SwgWords.code(a.code, a.error)
            else -> null to SwgWords.answer(a, read.url)
        }
    }

    /**
     * «Подключиться» on a server of the panel card with no profile for it on the phone, or «Обновить с сервера» of one the
     * panel moved (card p3-swg-connect; the operator, «A: like a standalone card»): a read-back of this phone's device on
     * server [iface], drawn in its row, the VPN started at its end when [connects]. The panel and the node are found in the
     * run, from the box (the plan review's round 3). False: another run goes on.
     */
    fun swgConnect(index: Int, iface: String, connects: Boolean): Boolean =
        run(index, RunRequest(Work.SwgConnect, iface), connects = connects)

    /**
     * The node of each VPS as its panel lists it (card p3-swg-actions): which servers a row can restart or delete. Memory
     * alone, and of the list on the screen: a new check drops it, and the card asks for it again ([swgLook]).
     */
    val swgNodes = MutableStateFlow<Map<Int, SwgNodeView>>(emptyMap())

    /** The list each VPS's node is being read for; and the one whose look was refused at the SSH sign-in: not tried again for it. */
    private val swgLooking = HashMap<Int, ServerBox>()
    private val swgRefused = HashMap<Int, ServerBox>()

    /**
     * Reads VPS [index]'s node from its panel for the rows, once for a list; nothing without an access the app already holds. A
     * look nobody tapped never repeats a refused sign-in: a server that counts them would shut the phone out (the review's F4).
     */
    fun swgLook(index: Int) {
        synchronized(lock) {
            if (index in swgNodes.value || live?.index == index || index in runs) return
        }
        val list = boxOf(shown.value[index]) ?: return
        synchronized(lock) {
            // (a look for the list before this one may still be out: what it brings is not kept)
            if (swgLooking[index] === list || swgRefused[index] === list) return
            swgLooking[index] = list
        }
        scope.launch {
            try {
                swgNode(index)
            } finally {
                synchronized(lock) { if (swgLooking[index] === list) swgLooking -= index }
            }
        }
    }

    /** The panel of VPS [index]'s node, of those the app has access to. */
    private suspend fun swgPanelOf(index: Int, host: SwgHost): SwgPanel? = writes.swgPanels().firstOrNull {
        if (host.role == SwgHost.Role.MASTER) it.vps == index else sameUrl(it.url, host.nodePanelUrl)
    }

    /** One call of [panel]: from the phone, or through its VPS, opened for it; null where that one's access is gone. */
    private suspend fun swgReach(panel: SwgPanel, call: suspend (SwgWay) -> SwgAnswer): SwgAnswer? {
        val vps = panel.vps ?: return call(SwgWay.Https(panel.url, panel.pin))
        val box = opener.open(access(vps) ?: return null, pins) { _, _ -> }
        try {
            return call(SwgWay.OnBox(vps, box::swgApi))
        } finally {
            runCatching { box.close() }
        }
    }

    /**
     * VPS [index]'s node as its panel lists it now, or null and why not. Through a panel the app has access to already: a
     * look never pairs. What it read is kept for the rows while the list it was read for stands.
     */
    suspend fun swgNode(index: Int): Pair<SwgNodeView?, String> = kotlinx.coroutines.withContext(Dispatchers.IO) {
        val list = boxOf(shown.value[index])
        val host = list?.swg?.takeIf { it.node != null && it.nodeKey.isNotEmpty() } ?: return@withContext null to SWG_CHECK_AGAIN
        val panel = swgPanelOf(index, host) ?: return@withContext null to SWG_NEED_CODE
        val answer = try {
            swgReach(panel) { way -> SwgApi.nodeByKey(way, panel.token, host.nodeKey) } ?: return@withContext null to SWG_NO_SSH
        } catch (error: Exception) {
            if (error is kotlinx.coroutines.CancellationException) throw error
            if (SshFailures.classify(error) == SshFailure.AUTH) synchronized(lock) { swgRefused[index] = list }
            return@withContext null to words(error, null, RunCauses.IN_LOGS).text
        }
        if (answer !is SwgAnswer.Ok) return@withContext null to SwgWords.answer(answer, panel.url)
        val node = SwgNodeView.of(answer.data)
        synchronized(lock) { if (boxOf(shown.value[index]) === list) swgNodes.update { it + (index to node) } }
        node to ""
    }

    /** What [run] read of its node just now, for the rows; null: no answer, so nothing is held for them. */
    private fun looked(run: Live, node: SwgNodeView?) {
        run.looked = node != null
        swgNodes.update { if (node == null) it - run.index else it + (run.index to node) }
    }

    /** How often, and how many times, the box is looked at for a restart or a delete the panel took: a node syncs every 5 s. */
    internal var swgActLooks = 20
    internal var swgActLookMs = 3_000L

    /**
     * «Перезапустить» and «Удалить» of a server of this box's node (card p3-swg-actions): asked of the panel, then seen on the
     * box — another process of the server, or the server gone. The record is kept from just before the call: a return after
     * the process died shows it as lost, and never asks it again by itself.
     */
    private suspend fun swgAct(run: Live, box: Box, access: VpsAccess, started: RunRecord, host: SwgHost? = null) {
        val index = run.index
        val request = started.request
        val iface = request.target
        val removes = request.work == Work.SwgRemove
        var record = started
        update(run) { it.copy(lost = false) }
        val opened = mutableListOf<Box>()
        fun look(): SwgHost? = ServerBox.from(box.inspect(emptyList()), carried(), now() / 1000, null)?.swg
        // the call may have reached the panel: asked before this one (a run followed again), or sent and not answered. From then
        // on only the panel's yes, or the server gone, is an end; anything else leaves it unknown (the review's F1)
        var sent = started.runId.isNotEmpty()
        suspend fun refused(why: String) =
            if (sent) lost(run, record, Words(why)) else finish(run, box, access, record, RunEnd(request, record.name, RunEnd.NOT_STARTED, cause = why))
        try {
            val before = host ?: look() ?: return refused(SWG_CHECK_AGAIN)
            val pid = before.servers.firstOrNull { it.iface == iface }?.pid
            val found = swgDeviceAsk(index, box, iface, before, opened)
            val panel = found.panel ?: return refused(found.why)
            val node = found.ask!!.node
            val way = found.way!!
            update(run) { it.step(RunTexts.phase(RunTexts.SWG_ACT)!!) }
            if (record.runId.isEmpty()) {
                record = record.copy(runId = Runner.newRunId(), action = SWG_ACT_ACTION)
                synchronized(lock) {
                    if (live !== run) return
                    run.runId = record.runId
                    keep(index, record)
                    coordinator(index).move(DeployState.Running(record.runId))
                }
            }
            fun ask() = if (removes) SwgApi.deleteServer(way, panel.token, node, iface) else SwgApi.restartServer(way, panel.token, node, iface)
            // no answer to a call that was sent: the panel may have done it
            fun unsure(a: SwgAnswer) = a is SwgAnswer.Unreachable && !a.unsent || a is SwgAnswer.Refused && a.status >= 500
            var answer = ask()
            if (unsure(answer)) sent = true
            // a delete is asked again: done already, it answers that there is no such server
            if (removes && unsure(answer)) answer = ask()
            val refusal = answer as? SwgAnswer.Refused
            val gone = removes && refusal?.code == "not_found" && refusal.error != SWG_NO_ROUTE
            val sure = !unsure(answer)
            if (!sure && removes) return lost(run, record, Words(SwgWords.answer(answer, panel.url)))
            if (sure && !gone && answer !is SwgAnswer.Ok) {
                return refused(if (refusal?.error == SWG_NO_ROUTE) "Нужна swgPanel 1.8.14 или новее: обновите панель" else SwgWords.answer(answer, panel.url))
            }
            val online = (answer as? SwgAnswer.Ok)?.data?.optBoolean("online", true) ?: true
            update(run) { it.step(RunTexts.phase(RunTexts.SWG_APPLY)!!) }
            var done = false
            for (at in 1..(if (online) swgActLooks else 1)) {
                val now = look()
                val server = now?.servers?.firstOrNull { it.iface == iface }
                done = now != null && if (removes) server == null else server?.running == true && server.pid != null && server.pid != pid
                if (done || !online) break
                delay(swgActLookMs)
            }
            if (!done && !sure) return lost(run, record, Words(SwgWords.answer(answer, panel.url)))
            // the port the app opened for it (a server still there keeps it: the check that finds it gone closes it)
            if (removes && done && before.openedPorts.any { it.iface == iface }) box.fwClose(listOf(iface))
            if (!done) run.note(
                if (online) "Проверьте сервер через минуту: список покажет, " + if (removes) "убран ли он" else "работает ли он"
                else "Нода сейчас не на связи с панелью: " + (if (removes) "уберёт сервер" else "перезапустит сервер") + ", когда вернётся",
            )
            val listed = (SwgApi.node(way, panel.token, node) as? SwgAnswer.Ok)?.let { SwgNodeView.of(it.data) }
            looked(run, listed)
            finish(run, box, access, record, RunEnd(request, record.name, if (done) "ok" else RunEnd.WAITS))
        } catch (error: Exception) {
            if (error is kotlinx.coroutines.CancellationException) throw error
            // nothing was asked of the panel yet: the caller says «Не начато»
            if (record.runId.isEmpty()) throw error
            lost(run, record, words(error, access, RunCauses.IN_LOGS))
        } finally {
            opened.forEach { runCatching { it.close() } }
        }
    }

    /** The panel, the node and the way to it, for a server of this box's node; or why not ([why]) with [panel] null. */
    private class SwgFound(val panel: SwgPanel?, val ask: SwgServerAsk?, val way: SwgWay?, val why: String = "")

    /**
     * [Work.SwgConnect]'s panel and node, from the box the run signed in to ([host]: its inspection; read again when null —
     * a run followed again): this box's own panel (a master; its access paired from root's code when the app has none), else
     * the panel the node syncs to, which the app must hold a token for; the node by its key.
     */
    private suspend fun swgDeviceAsk(index: Int, box: Box, iface: String, host: SwgHost?, opened: MutableList<Box>): SwgFound {
        val h = host ?: ServerBox.from(box.inspect(emptyList()), carried(), now() / 1000, null)?.swg ?: return SwgFound(null, null, null, SWG_CHECK_AGAIN)
        if (h.role == SwgHost.Role.HOST) return SwgFound(null, null, null, SWG_HOST_ONLY)
        if (h.nodeKey.isEmpty()) return SwgFound(null, null, null, "У ноды на этом сервере нет ключа панели: переустановите её")
        val panel = if (h.role == SwgHost.Role.MASTER) swgOnBox(index, box) ?: return SwgFound(null, null, null, SWG_NO_CODE)
        else writes.swgPanels().firstOrNull { sameUrl(it.url, h.nodePanelUrl) } ?: return SwgFound(null, null, null, SWG_NEED_CODE)
        val way = swgWayFor(panel, index, box, opened)
        val node = when (val found = SwgApi.nodeByKey(way, panel.token, h.nodeKey)) {
            is SwgAnswer.Ok -> SwgNodeView.of(found.data).also { if (it.id.isEmpty()) return SwgFound(null, null, null, SWG_NODE_UNKNOWN) }
            is SwgAnswer.Refused -> return SwgFound(null, null, null, when {
                found.status == 401 -> SWG_REVOKED
                found.code == "not_found" -> SWG_NODE_UNKNOWN
                else -> SwgWords.refusal(found)
            })
            else -> return SwgFound(null, null, null, SwgWords.answer(found, panel.url))
        }
        return SwgFound(panel, SwgServerAsk(panel.id, node.id, iface, "", 0, "", SwgRows.title(node, iface)), way)
    }

    /**
     * «Аккаунт VK / Dion сервера» of a profile made from a swgPanel server (card 2 `calls`, the app side; plan §3.2 A7): the
     * sign-in given to the server through its panel ([remove]: taken away). The panel relays it and keeps nothing, and
     * nothing reads it back (the operator's Q2: the state is the panel's to show).
     */
    suspend fun swgAccount(profile: Int, kind: String, cookies: String, token: String, remove: Boolean): SwgAnswer =
        kotlinx.coroutines.withContext(Dispatchers.IO) {
            val ref = writes.swgRefs()[profile] ?: return@withContext SwgAnswer.Unreachable("no swgPanel server", unsent = true)
            val panel = writes.swgPanels().firstOrNull { it.id == ref.panel } ?: return@withContext SwgAnswer.Refused(401, "unauthorized", "")
            val vps = panel.vps ?: return@withContext SwgApi.account(SwgWay.Https(panel.url, panel.pin), panel.token, ref.node, ref.iface, kind, cookies, token, remove)
            // the panel's VPS not answering SSH is no answer, never a crash of the caller's scope (the review's O2)
            var opened = false
            runCatching {
                val box = opener.open(access(vps) ?: return@withContext SwgAnswer.Unreachable("no SSH access", unsent = true), pins) { _, _ -> }
                opened = true
                try {
                    SwgApi.account(SwgWay.OnBox(vps, box::swgApi), panel.token, ref.node, ref.iface, kind, cookies, token, remove)
                } finally {
                    runCatching { box.close() }
                }
            }.getOrElse { if (it is kotlinx.coroutines.CancellationException) throw it else SwgAnswer.Unreachable(words(it, null).text, unsent = !opened) }
        }

    private suspend fun readSwg(index: Int, code: String?): SwgRead {
        val box = boxOf(shown.value[index]) ?: return SwgRead.Failed(SWG_CHECK_AGAIN)
        val host = box.swg ?: return SwgRead.Failed("swgPanel на этом сервере не найдена. Проверьте сервер снова")
        if (host.role == SwgHost.Role.HOST) return SwgRead.Failed(SWG_HOST_ONLY)
        if (!host.running) return SwgRead.Failed("swgPanel на этом сервере не запущена. Откройте сервер в терминале или переустановите её")
        if (host.role == SwgHost.Role.MASTER) {
            val access = access(index) ?: return SwgRead.Failed("Доступ к этому VPS по SSH не заполнен")
            val session = opener.open(access, pins) { _, _ -> }
            try {
                val panel = swgOnBox(index, session) ?: return SwgRead.Failed(SWG_NO_CODE)
                return swgNodeRead(panel, SwgWay.OnBox(index, session::swgApi), host)
            } finally {
                runCatching { session.close() }
            }
        }
        // a node of a panel elsewhere: a token for it (a master on another VPS of the app's included), or the code
        val known = writes.swgPanels().firstOrNull { sameUrl(it.url, host.nodePanelUrl) }
        if (code != null) {
            val read = SwgCode.read(code) ?: return SwgRead.NeedCode(SWG_NOT_A_CODE)
            if (read.url.isEmpty()) return SwgRead.NeedCode(SWG_BOX_CODE)
            val way = SwgWay.Https(read.url, read.pin)
            when (val paired = SwgApi.pair(way, read.text, writes.swgInstallId(), SwgPanels.label())) {
                is SwgAnswer.Ok -> {
                    val pin = if (paired.byPin) read.pin else ""
                    val panel = swgKeep(read.url, pin, paired.data.optString("token"))
                    // (the way it was paired by: a record of one of the app's VPSes keeps no pin — the verify's V-owner-7)
                    return swgNodeRead(panel, SwgWay.Https(read.url, pin), host)
                }
                is SwgAnswer.Refused -> return SwgRead.NeedCode(SwgWords.code(paired.code, paired.error))
                else -> return SwgRead.NeedCode(SwgWords.answer(paired, read.url))
            }
        }
        known ?: return SwgRead.NeedCode()
        val vps = known.vps ?: return swgNodeRead(known, SwgWay.Https(known.url, known.pin), host)
        val other = opener.open(access(vps) ?: return SwgRead.NeedCode(), pins) { _, _ -> }
        try {
            return swgNodeRead(known, SwgWay.OnBox(vps, other::swgApi), host)
        } finally {
            runCatching { other.close() }
        }
    }

    /** The app's access to the panel on VPS [index] through [box]: the token it holds, else one paired now from root's code. */
    private suspend fun swgOnBox(index: Int, box: Box): SwgPanel? {
        writes.swgPanels().firstOrNull { it.vps == index }?.let { held ->
            // a token the panel no longer takes (revoked, the panel reinstalled) is paired again by root, once (S13)
            val probe = SwgApi.call(SwgWay.OnBox(index, box::swgApi), held.token, "GET", "nodes?key=" + "0".repeat(64))
            if (!(probe is SwgAnswer.Refused && probe.status == 401)) return held
        }
        val code = box.swgCode().getOrElse { log.error("swgPanel: код на сервере не получен — ${it.message}"); return null }
        val paired = SwgApi.pair(SwgWay.OnBox(index, box::swgApi), code, writes.swgInstallId(), SwgPanels.label())
        if (paired !is SwgAnswer.Ok) {
            log.error("swgPanel: приложение не подключено к панели — $paired")
            return null
        }
        return SwgPanel.onVps(index, paired.data.optString("token"), paired.url).also { new ->
            writes.saveSwgPanel(new)
            // the panel's record kept by its address too (a code read before) takes the new token, as this pairing revoked its
            // own: a profile made through either keeps working (the review's U15, the verify's V-ui-4)
            writes.swgPanels().filter { it.vps == null && sameUrl(it.url, new.url) }.forEach { writes.saveSwgPanel(it.copy(token = new.token)) }
        }
    }

    /**
     * A panel paired by its code, kept: the pin only when the pin let the phone in — a CA's certificate is renewed, and a node
     * pinned to it stops syncing at the renewal (the review's EK2; swg-panel-server `_app_cert_sha`); and one record a panel:
     * the token goes into a record the app already holds for that address (a master on one of its VPSes: `vps:<i>`), as a
     * second pairing of this install revokes the first's token (the review's U15).
     */
    private suspend fun swgKeep(url: String, pin: String, token: String): SwgPanel {
        val held = writes.swgPanels().filter { sameUrl(it.url, url) }
        // every record of this panel: the pairing revoked each one's own token (the verify of round 2, V-ui-4)
        held.forEach { writes.saveSwgPanel(it.copy(token = token, pin = if (it.vps != null) it.pin else pin)) }
        return held.firstOrNull()?.copy(token = token, pin = if (held.first().vps != null) held.first().pin else pin)
            ?: SwgPanel.remote(url, pin, token).also { writes.saveSwgPanel(it) }
    }

    /** The node of [host] in [panel] (by its key), and the panel's proposal for a server on it. */
    private fun swgNodeRead(panel: SwgPanel, way: SwgWay, host: SwgHost): SwgRead {
        if (host.nodeKey.isEmpty()) return SwgRead.Failed("У ноды на этом сервере нет ключа панели: переустановите её")
        val found = SwgApi.nodeByKey(way, panel.token, host.nodeKey)
        val answer = found as? SwgAnswer.Ok ?: return when {
            found is SwgAnswer.Refused && found.status == 401 -> SwgRead.NeedCode(SWG_REVOKED)
            found is SwgAnswer.Refused && found.code == "not_found" -> SwgRead.Failed(SWG_NODE_UNKNOWN)
            found is SwgAnswer.CertificateChanged -> SwgRead.NeedCode(SwgWords.answer(found, panel.url))
            else -> SwgRead.Failed(SwgWords.answer(found, panel.url))
        }
        val node = SwgNodeView.of(answer.data)
        if (node.failoverOf.isNotEmpty()) return SwgRead.Failed("Резервная нода: серверы на ней создаёт панель")
        if (SWG_LINE !in node.lines) return SwgRead.Ready(panel, node, answer.version, null, SwgWords.unavailable(node.why))
        return when (val d = SwgApi.defaults(way, panel.token, node.id)) {
            is SwgAnswer.Ok -> SwgRead.Ready(panel, node, answer.version, SwgDefaults.of(d.data))
            is SwgAnswer.Refused -> SwgRead.Ready(panel, node, answer.version, null, SwgWords.refusal(d))
            else -> SwgRead.Failed(SwgWords.answer(d, panel.url))
        }
    }

    private fun sameUrl(a: String, b: String) = a.trim().trimEnd('/').equals(b.trim().trimEnd('/'), ignoreCase = true) && a.isNotBlank()

    /**
     * How panel [panel] is reached from a run on VPS [here] over [box]: its door through [box] when it is that VPS's, through
     * a session of its own when it is another VPS's (closed by the caller: [opened]), else HTTPS.
     */
    private suspend fun swgWayFor(panel: SwgPanel, here: Int, box: Box, opened: MutableList<Box>): SwgWay {
        val vps = panel.vps ?: return SwgWay.Https(panel.url, panel.pin)
        if (vps == here) return SwgWay.OnBox(vps, box::swgApi)
        val other = opener.open(access(vps) ?: throw PlanRefused("Доступ к VPS панели по SSH не найден"), pins) { _, _ -> }
        opened += other
        return SwgWay.OnBox(vps, other::swgApi)
    }

    /** The node's `vps` for its panel: the box's SSH host key (a VPS slot index is reused by the next VPS: §3.2 A1). */
    private fun swgVpsKey(access: VpsAccess): String {
        val port = access.sshPort.trim().toIntOrNull() ?: 22
        val pinned = pins.pinned(access.host.trim(), port) ?: "${access.host.trim()}:$port"
        return java.util.Base64.getUrlEncoder().withoutPadding()
            .encodeToString(java.security.MessageDigest.getInstance("SHA-256").digest(pinned.toByteArray())).take(22)
    }

    /**
     * «Сервер CSQTT» on a swgPanel node (§1.7, §2.4): the server asked of the panel, its UDP port opened here, this phone's
     * device, the profile — written before the wait, so a node slow to start it still leaves one — then the node starting
     * it (3 s a look, 3 minutes at most) and the check from outside. No run.sh unit: its record is kept under an id of its
     * own, and a return after the process died asks again from the first call — every one answers the same twice.
     */
    private suspend fun swgCreate(run: Live, box: Box, access: VpsAccess, started: RunRecord, host: SwgHost? = null) {
        val index = run.index
        val request = started.request
        // «Подключиться» (card p3-swg-connect): this phone's device on a server the node has — the panel and the node found
        // from the box in this run, nothing made on the server
        val deviceOnly = request.work == Work.SwgConnect
        val asked = request.swg?.server
        if (!deviceOnly && asked == null) return notStarted(run, "Нечего создавать")
        var record = started
        if (record.runId.isEmpty()) {
            record = record.copy(runId = Runner.newRunId(), action = SWG_CREATE_ACTION)
            synchronized(lock) {
                if (live !== run) return
                run.runId = record.runId
                keep(index, record)
                coordinator(index).move(DeployState.Running(record.runId))
            }
        }
        // (followed again: the run is here now, not «идёт без телефона» — the review's O17)
        update(run) { it.copy(lost = false) }
        val opened = mutableListOf<Box>()
        fun ended(kind: String, step: String, cause: String) = RunEnd(request, record.name, kind, step = step, cause = cause)
        try {
            val found = if (deviceOnly) swgDeviceAsk(index, box, request.target, host, opened) else {
                val held = writes.swgPanels().firstOrNull { it.id == asked!!.panel }
                    ?: return finish(run, box, access, record, ended(RunEnd.NOT_STARTED, "", SWG_NO_ACCESS))
                SwgFound(held, asked, swgWayFor(held, index, box, opened))
            }
            val panel = found.panel ?: return finish(run, box, access, record, ended(RunEnd.NOT_STARTED, "", found.why))
            val ask = found.ask!!
            val way = found.way!!
            if (!deviceOnly) update(run) { it.step(RunTexts.phase(RunTexts.SWG_SERVER)!!) }
            if (!deviceOnly) when (val made = SwgApi.createServer(way, panel.token, ask.node, ask.iface, ask.host, ask.port, ask.subnet, ask.title)) {
                is SwgAnswer.Ok -> {}
                // made before this one (a return after a death, or the same server asked twice): the device is asked as it stands
                is SwgAnswer.Refused -> if (made.code != "exists") {
                    return finish(run, box, access, record, ended(RunEnd.NOT_STARTED, RunTexts.SWG_SERVER, SwgWords.refusal(made)))
                } else run.note("Сервер ${ask.iface} уже был в панели: настройки взяты оттуда", heed = false)
                else -> return finish(run, box, access, record, ended(RunEnd.NOT_STARTED, RunTexts.SWG_SERVER, SwgWords.answer(made, panel.url)))
            }
            if (!deviceOnly) update(run) { it.step(RunTexts.phase(RunTexts.SWG_PORT)!!) }
            if (!deviceOnly) box.fwOpen(ask.iface, ask.port).onSuccess { fw ->
                if (fw == "manual") run.note("Откройте порт UDP ${ask.port} в файрволе сервера: его правила здесь не сохраняются после перезагрузки")
            }.onFailure { run.note("Порт UDP ${ask.port} в файрволе сервера не открыт: ${it.message}", detail = it.message.orEmpty()) }
            update(run) { it.step(RunTexts.phase(RunTexts.SWG_DEVICE)!!) }
            val dev = SwgApi.device(way, panel.token, ask.node, ask.iface, SwgPanels.label(), emptyList())
            val device = (dev as? SwgAnswer.Ok)?.let { SwgDevice.of(it.data) }
                ?: return finish(run, box, access, record, ended("failed-not-rolled-back", RunTexts.SWG_DEVICE,
                    (if (deviceOnly) "Устройство для телефона не получено: " else "Сервер создан в панели, устройство для телефона — нет: ") +
                        if (dev is SwgAnswer.Refused) SwgWords.refusal(dev) else SwgWords.answer(dev, panel.url)))
            if (device.disabled) run.note("Панель отключила доступ этого телефона к серверу")
            val ref = SwgRef(panel.id, ask.node, ask.iface)
            // (a device-only run rewrites the profile the row shows — this VPS's for this server — also after the node was enrolled
            // again under a new id: the review's F4)
            val into = writes.swgRefs().entries.firstOrNull { it.value == ref }?.key ?: if (deviceOnly) writes.swgProfileFor(index, ask.iface) else null
            // a profile made now is called by the server, else by the VPS; one that is there follows a server made now, unless the
            // user named it, and «Подключиться» leaves its name alone (card p3-server-title)
            val name = if (into != null) ask.title.takeUnless { deviceOnly }.orEmpty()
                else ask.title.ifEmpty { records[index]?.title?.ifEmpty { null } ?: access.host.trim() }
            val written = writes.swgProfile(index, into, device.link(name), name, ref)
            if (written == null) {
                // «Подключиться» makes nothing but the profile: none written is nothing done (as Work.Connect; the review's O18)
                if (deviceOnly) return finish(run, box, access, record, ended(RunEnd.NOT_STARTED, "", SWG_NO_SLOT))
                run.note(SWG_NO_SLOT)
            } else update(run) { it.copy(written = written) }
            // a server made now is waited for; one «Подключиться» asks a device of is looked at once — it runs already, or the
            // node is off, which no wait mends (card p3-swg-connect)
            if (!deviceOnly) update(run) { it.step(RunTexts.phase(RunTexts.SWG_WAIT)!!) }
            var state = ""
            var reason = ""
            val until = now() + SWG_WAIT_MS
            var build = ""
            do {
                val seen = (SwgApi.node(way, panel.token, ask.node) as? SwgAnswer.Ok)?.let { SwgNodeView.of(it.data) }
                looked(run, seen)
                val server = seen?.servers?.firstOrNull { it.iface == ask.iface }
                state = server?.state.orEmpty()
                reason = server?.reason.orEmpty()
                build = server?.build.orEmpty()
                if (deviceOnly || state == "running" || state == "failed") break
                delay(SWG_LOOK_MS)
            } while (now() < until)
            var outside: OutsideNote? = null
            when (state) {
                "running" -> {
                    update(run) { it.step(RunTexts.OUTSIDE) }
                    val answered = runCatching { outsideUdp(device.host, device.port, device.password) }.getOrDefault(false)
                    if (!answered) outside = OutsideNote("${device.host}, UDP ${device.port}")
                }
                // the node's own words: an end of its own, never «Установлено» (the review's O18)
                "failed" -> return finish(run, box, access, record, ended("failed-not-rolled-back", RunTexts.SWG_WAIT,
                    "Нода не запустила сервер" + reason.takeIf { it.isNotBlank() }?.let { ": $it" }.orEmpty())
                    // (the profile written before the wait stays, and says so: the verify's V-owner-1)
                    .copy(profile = written?.profile, profileName = written?.name.orEmpty(), profileMade = written?.made == true, instance = ask.iface))
                else -> run.note(if (deviceOnly) "Сервер сейчас не запущен в панели: VPN не включается, пока его не запустят"
                    else "Создано в панели. Нода применит, когда вернётся на связь: «Проверить снова» покажет")
            }
            // «Подключиться» to a server that does not serve, or one the panel shut this phone out of: the profile kept, no VPN
            // started — finish hands it to the start only with the tap's tunnel state (the review's F1)
            if (deviceOnly && (state != "running" || device.disabled)) run.at = null
            // (finish takes the end's version from the record: the build the node runs, as a create's is the core it installed)
            finish(run, box, access, record.copy(version = build.substringBefore('-')), RunEnd(request, record.name, "ok", outside = outside,
                profile = written?.profile, profileName = written?.name.orEmpty(), profileMade = written?.made == true, instance = ask.iface))
        } catch (error: Exception) {
            if (error is kotlinx.coroutines.CancellationException) throw error
            // a link that dropped, a relay past its deadline, another VPS's access gone: the panel may have made the server and
            // the profile may be written, so never «Не начато»; kept as a run «Подключиться снова» follows from its first call,
            // each answering the same twice (the review's O1)
            lost(run, record, words(error, access, RunCauses.IN_LOGS))
        } finally {
            opened.forEach { runCatching { it.close() } }
        }
    }

    /**
     * A check's afterwards for swgPanel (card p3-create-swg). A master's install whose end the app never saw (lost, cut off)
     * has its login settled once a check finds the master (the review's O5). And the ports the app opened for servers this
     * node no longer has are closed (the operator's Q3): a candidate — a port of ours whose server the box neither runs nor
     * keeps — only when the node's panel lists no such server for the node, as a server the panel made and the node has not
     * yet is not on the box either (the review's R1). With no node on the box, every candidate; with no access to the panel
     * held, or no answer from it, none — the next check tries again.
     */
    private suspend fun swgAfterCheck(index: Int, host: SwgHost) = kotlinx.coroutines.withContext(Dispatchers.IO) {
        // (only after an install of the app's that started: a pending pair of one that never did is no login — the verify's
        // V-owner-4); the card reads the login again (V-owner-5)
        val started = synchronized(lock) { index in swgUnsettled }
        if (host.role == SwgHost.Role.MASTER && started && writes.swgPendingPassword(index).isNotEmpty()) {
            // (the note is kept until then: a check while the install still runs finds no master yet — V2-3)
            synchronized(lock) { swgUnsettled -= index }
            writes.settleSwg(index, true)
            swgLogins.update { it + 1 }
        }
        val stale = host.stalePorts.map { it.iface }.distinct()
        if (stale.isEmpty()) return@withContext
        val access = access(index) ?: return@withContext
        val panel = if (host.node == null) null else writes.swgPanels().firstOrNull {
            if (host.role == SwgHost.Role.MASTER) it.vps == index else sameUrl(it.url, host.nodePanelUrl)
        } ?: return@withContext
        if (host.node != null && host.nodeKey.isEmpty()) return@withContext
        val opened = mutableListOf<Box>()
        try {
            val box = opener.open(access, pins) { _, _ -> }.also { opened += it }
            val close = if (panel == null) stale else {
                val way = swgWayFor(panel, index, box, opened)
                val node = (SwgApi.nodeByKey(way, panel.token, host.nodeKey) as? SwgAnswer.Ok)?.let { SwgNodeView.of(it.data) } ?: return@withContext
                stale.filter { iface -> node.servers.none { it.iface == iface } }
            }
            if (close.isNotEmpty()) box.fwClose(close).onSuccess { log.info("swgPanel: закрыты порты серверов, которых на ноде больше нет: ${close.joinToString()}") }
        } catch (error: Exception) {
            if (error is kotlinx.coroutines.CancellationException) throw error
        } finally {
            opened.forEach { runCatching { it.close() } }
        }
    }

    /** «Проверить снова» of a server made through a panel: this phone's device on it asked again, and checked from outside. */
    private suspend fun swgOutsideAgain(index: Int, access: VpsAccess, end: RunEnd): OutsideNote? {
        val opened = mutableListOf<Box>()
        try {
            val box = opener.open(access, pins) { _, _ -> }.also { opened += it }
            // a server made through the panel names its panel and node; «Подключиться»'s are found from the box again
            val found = if (end.request.work == Work.SwgConnect) swgDeviceAsk(index, box, end.request.target, null, opened) else {
                val ask = end.request.swg?.server ?: return null
                val held = writes.swgPanels().firstOrNull { it.id == ask.panel } ?: error("доступа к панели больше нет")
                SwgFound(held, ask, swgWayFor(held, index, box, opened))
            }
            val panel = found.panel ?: error(found.why)
            val ask = found.ask!!
            val dev = SwgApi.device(found.way!!, panel.token, ask.node, ask.iface, SwgPanels.label(), emptyList())
            val device = (dev as? SwgAnswer.Ok)?.let { SwgDevice.of(it.data) } ?: error(SwgWords.answer(dev, panel.url))
            return if (outsideUdp(device.host, device.port, device.password)) null else OutsideNote("${device.host}, UDP ${device.port}")
        } finally {
            opened.forEach { runCatching { it.close() } }
        }
    }

    /** A swg run's end, beside finish's own (card p3-create-swg): a master's login moved or dropped; a removal's leftovers. */
    private suspend fun swgSettle(run: Live, index: Int, record: RunRecord, end: RunEnd, box: Box): OutsideNote? {
        var outside: OutsideNote? = null
        when (record.request.work) {
            Work.SwgInstall -> {
                // «Проверка снаружи» of a new master: its panel takes a connection from the phone (a hoster's firewall in front)
                record.request.swg?.master?.takeIf { end.ok }?.let { m ->
                    update(run) { it.step(RunTexts.OUTSIDE) }
                    // (said in the card, as a standalone server's silent port is)
                    outside = masterOutside(m.address, m.port)
                }
                // a master's login: kept as the panel's on ok (also «installed, not working»: the panel holds it already); any
                // other end keeps it pending, so «Повторить» finishes the install with the same password
                if (record.request.swg?.master != null && (end.ok || end.kind == SWG_NOT_WORKING)) writes.settleSwg(index, true)
                // the app's access to its own new master, paired at once, so «Шаг 2» opens with the panel's proposal
                if (end.ok && record.request.swg?.master != null) runCatching { swgOnBox(index, box) }
                // a node now where a removal kept a master's data: that master's login and access are not this box's (V2-4)
                if (end.ok && record.request.swg?.node != null) {
                    writes.dropSwgLogin(index)
                    writes.saveSwgPanel(null, setOf("vps:$index"))
                }
            }
            // (a removal that kept the panel's data keeps the app's copy of its login and its access: a reinstall over it keeps that
            // login, and the pairing is in the kept data — the operator, 2026-12-16 «Keep the switch, fix it»)
            Work.SwgUninstall -> if (end.ok && record.request.swg?.keepData != true) {
                writes.dropSwgLogin(index)
                writes.saveSwgPanel(null, setOf("vps:$index"))
            }
            else -> {}
        }
        return outside
    }

    companion object {
        /** [form] for a VPS that has no record yet. */
        const val NEW_VPS = "new"

        // card p3-create-swg
        const val SWG_LINE = "2.5"
        const val SWG_CREATE_ACTION = "swg-create"
        const val SWG_ACT_ACTION = "swg-act"

        /** The panel's sentence for a call it does not have, under the same `not_found` as a server it does not have. */
        const val SWG_NO_ROUTE = "no such route"
        const val SWG_NOT_WORKING = "installed-not-working"
        const val SWG_WAIT_MS = 180_000L
        const val SWG_LOOK_MS = 10_000L
        const val SWG_CHECK_AGAIN = "Проверьте сервер снова"
        const val SWG_NO_SSH = "Доступ к VPS панели по SSH не найден"
        const val RENAME_BUSY = "С этим VPS сейчас идёт другая работа: повторите, когда она закончится"
        const val SWG_HOST_ONLY = "На этом сервере панель swgPanel без ноды: добавьте ноду в самой панели"
        const val SWG_NO_CODE = "Приложение не подключилось к панели на этом сервере: она ни разу не запускалась или не отвечает"
        const val SWG_NOT_A_CODE = "Это не код из панели"
        const val SWG_BOX_CODE = "Этот код — для панели на самом сервере"
        const val SWG_REVOKED = "Доступ к панели отозван: нужен код из панели заново"
        const val SWG_NODE_UNKNOWN = "Панель не знает эту ноду: её запись удалена в панели"
        const val SWG_NO_ACCESS = "Доступа к панели больше нет: откройте «Создать новый» снова"
        const val SWG_BUSY = "Сейчас идёт другая работа на сервере: дождитесь её конца"
        const val SWG_NEED_CODE = "Нужен код из панели: «Подключить панель»"
        const val SWG_NO_SLOT = "Профиль не записан: свободных мест для профилей нет"

        /** «Обновить с сервера» of «Главная» where the box has no server the profile connects to (or two). */
        const val CONNECT_NO_SERVER = "На этом VPS не нашлось сервера, к которому подключается профиль. Проверьте сервер: список покажет, что на нём есть"

        fun questionId(index: Int) = "deploy:$index"

        /** The VPS record a server question is about; null for another owner's question. */
        fun vpsOf(question: Question): Int? = question.id.removePrefix("deploy:").takeIf { it != question.id }?.toIntOrNull()

        /** The owner as the app has it: its files, its pins, its store; the server build is the one this build carries. */
        fun of(context: Context, questions: Questions): DeployOwner {
            val app = context.applicationContext
            val store = SettingsStore(app)
            val carried by lazy { carriedServerVersion(app) }
            val writes = object : RunWrites {
                override suspend fun record(vps: Int, into: Int?, record: ServerRecord, fresh: Boolean) = store.saveReadBack(vps, into, record, fresh)

                // a profile under a running tunnel is never deleted from under its run
                override suspend fun dropProfiles(profiles: List<Int>): List<String> =
                    store.deleteProfilesOfServer(profiles, TunnelManager.runTargetProfile().takeIf { TunnelManager.connectionState.value.powerIsOn })

                override suspend fun followTitle(vps: Int, profiles: List<Int>, was: String, title: String) = store.followTitle(vps, profiles, was, title)

                override suspend fun panelsLocal(found: Map<Int, Boolean>) = store.savePanelsLocal(found)

                override suspend fun pendingKey(vps: Int, key: LoginKey): Boolean = store.saveLoginKeyPending(vps, key.privateKey, key.publicBlob)
                override suspend fun useKey(vps: Int, key: LoginKey, dropPassword: Boolean) = store.useLoginKey(vps, key.privateKey, key.publicBlob, dropPassword)
                override suspend fun dropKey(vps: Int, password: String?) = store.dropLoginKey(vps, password)

                override suspend fun swgPanels(): List<SwgPanel> = store.swgPanels()
                override suspend fun saveSwgPanel(panel: SwgPanel?, drop: Set<String>) = store.saveSwgPanel(panel, drop)
                override suspend fun swgInstallId(): String = SwgPanels.installId(store.deviceKey())
                override suspend fun swgPending(vps: Int, login: String, password: String): Boolean = store.saveSwgPending(vps, login, password)
                override suspend fun swgPendingPassword(vps: Int): String = store.swgPanelLogin(vps, pending = true).second
                override suspend fun swgLoginPassword(vps: Int): String = store.swgPanelLogin(vps).second
                override suspend fun settleSwg(vps: Int, ok: Boolean) = store.settleSwgPending(vps, ok)
                override suspend fun dropSwgLogin(vps: Int) = store.dropSwgLogin(vps)
                override suspend fun swgProfile(vps: Int, into: Int?, link: String, name: String, ref: SwgRef): RecordWritten? =
                    store.saveSwgProfile(link, into, name, vps, ref)?.let { (profile, shown) -> RecordWritten(profile, shown, into == null) }
                override suspend fun swgRefs(): Map<Int, SwgRef> = store.swgRefs()
                override suspend fun swgProfileFor(vps: Int, iface: String): Int? =
                    SwgRows.profiles(vps, iface, store.swgServerProfiles.first().map { it.first }, store.swgRefs()).firstOrNull()?.index

            }
            return DeployOwner(
                questions, File(app.filesDir, "deploy"), SshHostKeyStore(app), store::vpsAccess, { carried }, writes = writes,
                core = { arch -> carriedCore(app, arch) }, keepAlive = { DeployService.start(app) },
                tunnel = TunnelHold.App(app), profiles = { store.serverProfiles.first() }, foreground = { MainActivity.isForeground },
            ).also { it.follow(store.vpsEntries) }
        }

        private fun provenance(context: Context): JSONObject? = runCatching {
            JSONObject(context.assets.open("csqtt.server-provenance.json").bufferedReader().use { it.readText() })
        }.getOrNull()

        /**
         * The server build this app installs (assets/csqtt.server-provenance.json, written with the cores it carries):
         * what «Обновить» is offered against. A build without one offers no update — every server reads as newer.
         */
        internal fun carriedServerVersion(context: Context): Version =
            provenance(context)?.let { Version.parse(it.optString("version")) } ?: Version(0, 0, 0)

        /**
         * The core this build carries for [arch] (assets/csqtt-linux-<arch>, put there by the build with the manifest
         * that names their version); null where it carries none — a bench build's tree holds the manifest alone.
         */
        internal fun carriedCore(context: Context, arch: String): Core? = runCatching {
            val version = provenance(context)?.optString("version")?.takeIf { it.isNotBlank() } ?: return null
            Core(context.assets.open("csqtt-linux-$arch").use { it.readBytes() }, version)
        }.getOrNull()
    }
}

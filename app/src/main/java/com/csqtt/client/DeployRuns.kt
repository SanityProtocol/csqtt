package com.csqtt.client

import com.csqtt.deploy.inspect.InstallState
import com.csqtt.deploy.inspect.Installation
import com.csqtt.deploy.inspect.Owner
import com.csqtt.deploy.inspect.ServerTitle
import com.csqtt.deploy.plan.Action
import com.csqtt.deploy.plan.Contest
import com.csqtt.deploy.plan.Proposal
import com.csqtt.deploy.plan.ProposalRefused
import com.csqtt.deploy.plan.Proposer
import com.csqtt.deploy.plan.Version
import com.csqtt.deploy.run.BackupSeal
import com.csqtt.deploy.run.BoxRepair
import com.csqtt.deploy.run.CertAnswer
import com.csqtt.deploy.run.CertFiles
import com.csqtt.deploy.run.Connection
import com.csqtt.deploy.run.Core
import com.csqtt.deploy.run.CoreRelease
import com.csqtt.deploy.run.CreateRun
import com.csqtt.deploy.run.Credentials
import com.csqtt.deploy.run.DockerMode
import com.csqtt.deploy.run.ForeignRemoval
import com.csqtt.deploy.run.Addresses
import com.csqtt.deploy.run.LeRun
import com.csqtt.deploy.run.Maintenance
import com.csqtt.deploy.run.NameFacts
import com.csqtt.deploy.run.MoveRun
import com.csqtt.deploy.run.OutsideCheck
import com.csqtt.deploy.run.OwnCert
import com.csqtt.deploy.run.PanelAnswer
import com.csqtt.deploy.run.Rootfs
import com.csqtt.deploy.run.RootfsChoice
import com.csqtt.deploy.run.RunInfo
import com.csqtt.deploy.run.RunPlan
import com.csqtt.deploy.run.RunResult
import com.csqtt.deploy.run.SwgInstall
import com.csqtt.deploy.run.SwgNode
import com.csqtt.deploy.run.SwgStop
import com.csqtt.deploy.run.UpdateRun
import com.csqtt.deploy.run.proposalOfKeptPlan
import org.json.JSONArray
import org.json.JSONObject
import kotlin.random.Random

/**
 * «Сервер»'s runs (P3 B4b-1), the part with nothing of Android or of a session in it: what the user asked for
 * ([RunRequest]), the run that becomes on a box as it is now ([DeployPlans], deploy-cli's own drive path), what a run
 * shows while it goes ([RunProgress]) and what it ended in ([RunEnd]), and what is kept of it beside the engine's own state
 * ([RunRecord]) so that a result is there again after the process died. The owner (DeployOwner) drives; the tab draws.
 */

/** What can be asked of a VPS. [action] is the engine's offer it answers, where it answers one. */
internal enum class Work(val action: Action?) {
    Create(Action.CREATE),

    /** «Подключиться» and «Обновить с сервера»: the connection read back, nothing changed on the server. */
    Connect(Action.CONNECT),
    Update(Action.UPDATE),
    UpdateFrom21(Action.UPDATE_FROM_21),
    Restart(Action.RESTART),
    Start(Action.START),
    IntoDocker(Action.INTO_DOCKER),
    OutOfDocker(Action.OUT_OF_DOCKER),

    /** «Сертификат панели» (2.6.1 item 39): from [RunRequest.cert]'s files on the server, or its own again. */
    Certificate(Action.CERTIFICATE),
    Repair(Action.REPAIR),
    RebuildManifest(Action.REBUILD_MANIFEST),
    Remove(Action.REMOVE),
    RemoveWithStore(Action.REMOVE_WITH_STORE),
    Restore(Action.RESTORE),
    RemoveLeftovers(Action.REMOVE_LEFTOVERS),

    /** «Исправить» a problem of the box itself: [RunRequest.target] is its code. */
    FixBox(null),

    /** «Продолжить» a create or a move that a reboot or a kill cut off: [RunRequest.resumeOf] is its run. */
    Resume(null),

    /** «На swgPanel» (card p3-create-swg): swgPanel installed — a master or a node, [RunRequest.swg]'s. */
    SwgInstall(null),

    /** swgPanel's own uninstaller over every swg component on the box (CREATE-NEW-PLAN K6, the operator's Q1 «In 2.6.0»). */
    SwgUninstall(null),

    /** A csqtt server made by the panel on its node, and this phone's device on it: no run.sh unit, the panel's calls. */
    SwgCreate(null),

    /**
     * «Подключиться» on a server of a swgPanel node with no profile for it on the phone (card p3-swg-connect; the operator
     * 2026-12-16, «A: like a standalone card»): this phone's device on [RunRequest.target], the profile from it — a
     * read-back, as [Connect] is; nothing is made on the server.
     */
    SwgConnect(null),

    /** «Перезапустить» and «Удалить» of a server of a swgPanel node (card p3-swg-actions): the panel's calls; [RunRequest.target] is its interface. */
    SwgRestart(null),
    SwgRemove(null);

    val removes: Boolean get() = this == Remove || this == RemoveWithStore || this == RemoveLeftovers

    /** Nothing runs on the server: its connection is read, no more. */
    val readsOnly: Boolean get() = this == Connect || this == SwgConnect

    /** The panel's calls, no run of ours on the box: nothing to follow there, and nothing asked again but by the user. */
    val viaPanel: Boolean get() = this == SwgCreate || this == SwgConnect || this == SwgRestart || this == SwgRemove

    companion object {
        fun of(action: Action): Work? = entries.firstOrNull { it.action == action }
    }
}

/**
 * One thing asked of a VPS, as the confirmation showed it. [target] names the installation in the list (for
 * [Work.FixBox] the problem's code); [seed] is the draw of the instance a move
 * becomes, so the run makes the one the confirmation named; [profile] is the profile the read-back is written into
 * (null: a new one); [dropProfiles] are the profiles «Удалить и профили» takes when the removal ends well; [create] is
 * «Создать новый»'s form as it was sent (P3 B4b-2). No secret: the form's passwords go to the run in memory alone.
 * [tunnelProfiles] are the profiles on the installation the run works on (InstanceView.profiles): «Приостановить
 * туннель» is offered while the tunnel runs on one of them, and [pauseTunnel] is the confirmation's choice (P3 B4b-2).
 * A [Work.Connect] with no [target] is «Обновить с сервера» from «Главная»: the server [profile] is on, as the run finds it.
 */
internal data class RunRequest(
    val work: Work,
    val target: String = "",
    val seed: Long = 0,
    val profile: Int? = null,
    val dropProfiles: List<Int> = emptyList(),
    val resumeOf: String = "",
    val create: CreateSpec? = null,
    val tunnelProfiles: List<Int> = emptyList(),
    val pauseTunnel: Boolean = false,
    /** [Work.SwgInstall], [Work.SwgUninstall], [Work.SwgCreate]: what is asked (card p3-create-swg). */
    val swg: SwgSpec? = null,
    /** [Work.Certificate]: the files and the panel's address. */
    val cert: CertSpec? = null,
    /** The servers on the same port the user was told of, which this run switches off: never another one (Contest). */
    val aside: List<String> = emptyList(),
)

/** «Сертификат панели» as it was sent: the owner's files on the server and the address its panel opens at; [files] null: used no more. */
internal data class CertSpec(val files: CertFiles?, val panel: String = "")

/**
 * «На swgPanel» (card p3-create-swg; CREATE-NEW-PLAN §1.4–§1.6): one of — a master's install ([master]; its password is the
 * VPS record's pending one, never here), a node's ([node]: the panel it joins), a server on a node ([server]); [keepData]
 * for a removal. No secret.
 */
internal data class SwgSpec(
    val master: com.csqtt.deploy.run.SwgMaster? = null,
    val node: SwgNodeAsk? = null,
    val server: SwgServerAsk? = null,
    val keepData: Boolean = false,
    /** «Повторить» of an install of the app's that did not finish: it goes over what that one left (the review's EK3). */
    val again: Boolean = false,
)

/** A node's install: the panel it joins ([SwgPanel.id]), its name there, Docker or not, the address its clients dial. */
internal data class SwgNodeAsk(val panel: String, val name: String, val docker: Boolean, val endpoint: String)

/** A server asked of panel [panel] on its node [node]: the four values of the panel's own create sheet, and its name ("" for none). */
internal data class SwgServerAsk(val panel: String, val node: String, val iface: String, val host: String, val port: Int, val subnet: String,
    val title: String = "")

/**
 * «Создать новый»'s form (F-CreateNewP3; P3 B4b-2): the ports, the interface and the subnet as the form holds them (the
 * check's proposal, as the user left it); [connect] and [panel] the two addresses where one was typed — null is the
 * server's own address, which the run finds on the box as it is then (card 4a: only a TYPED address is held to the
 * form's rules and asked on the box); [docker] the server in our Docker mode; [localPanel] the panel on 127.0.0.1 alone
 * («Панель только для своего прокси»: no certificate, no panel port in the firewall); [le] the certificate's run after
 * the install; [backup] the server starts from a copy (card p3-backup), which the form holds in memory and no record does;
 * [title] the name its owner gives it ([ServerTitle]), "" for none; [files] the panel's certificate from files on the server,
 * in place of [le].
 */
internal data class CreateSpec(
    val udpPort: Int,
    val webPort: Int,
    val iface: String,
    val subnet: String,
    val connect: String? = null,
    val panel: String? = null,
    val docker: Boolean = false,
    val localPanel: Boolean = false,
    val le: Boolean = true,
    val backup: Boolean = false,
    val title: String = "",
    val files: CertFiles? = null,
) {
    /** The engine's proposal with the form's changes: the id and the slot stay the engine's. */
    fun applied(to: Proposal): Proposal = to.copy(
        udpPort = udpPort, webPort = webPort, iface = iface.trim(), subnet = subnet.trim(),
        webBind = if (localPanel) LOCAL_PANEL else null, docker = docker,
    )

    /** The certificate is asked for a panel the world reaches, and only when the form says so. */
    val certificate: Boolean get() = le && !localPanel && files == null

    /** The addresses the user typed: the ones the form's rules hold and the box is asked about. */
    val typed: List<String> get() = listOfNotNull(connect, panel)

    companion object {
        const val LOCAL_PANEL = "127.0.0.1"

        /** The form opened on a proposal: everything as the engine drew it. */
        fun of(p: Proposal) = CreateSpec(p.udpPort, p.webPort, p.iface, p.subnet, docker = p.docker, localPanel = p.webBind == LOCAL_PANEL)
    }
}

/** Why nothing was started: said on the result as it is, with «На сервере ничего не изменено». */
internal open class PlanRefused(val reason: String) : Exception(reason)

/**
 * The server refused what the form holds, field by field (P3 B4b-2): [fields] maps a field of the form — «connect»,
 * «panel», «udpPort», «webPort», «iface», «subnet», «docker» — to why, in the engine's words. The form that waits says
 * each under its field (the operator, 2026-12-03); a form that is gone has the run's «Не начато» say them in a line.
 */
internal class FieldsRefused(val fields: Map<String, String>) :
    PlanRefused(fields.entries.joinToString("; ") { (field, why) -> "${CreateTexts.field(field)}: $why" })

/**
 * A request turned into what runs. [plan] null: nothing runs, the connection of [readBack] is read alone. [readBack]:
 * the instance whose connection is read when the run ends well (null: none — a removal, a box repair). [certificate]:
 * a certificate run follows (a create, a move, a restore: the engine's default, as deploy-cli's). [fresh]: the server
 * was installed again, so the profile's record of the pool it last sent starts over. [name]: what the run is about, for
 * its card.
 */
internal class Planned(
    val plan: RunPlan?,
    val readBack: String?,
    val certificate: Boolean,
    val fresh: Boolean,
    val name: String,
    /** The server build the run installs, where it installs one. */
    val version: String = "",
    /** What the result says beside the run's own words: a typed name the box could not be asked about (card 4a). */
    val notes: List<String> = emptyList(),
)

/** A node's record made in its panel for an install (card p3-create-swg): the URL nodes dial, its pin, the token, the channel. */
internal data class SwgMadeNode(val id: String, val panelUrl: String, val pin: String?, val token: String, val ref: String)

/** The words of «На swgPanel» (card p3-create-swg): what stops an install, said as the screens say a stop. */
internal object SwgTexts {
    fun stop(stop: SwgStop, detail: String): String = when (stop) {
        SwgStop.OS -> "swgPanel ставится на Ubuntu 20.04 и новее или Debian 11 и новее, а здесь ${detail.ifEmpty { "другая система" }}"
        SwgStop.ARCH -> "swgPanel работает на x86_64 и arm64, а здесь ${detail.ifEmpty { "другой процессор" }}"
        SwgStop.DECLARATIVE -> "Система этого сервера собирается из описания${detail.takeIf { it.isNotEmpty() }?.let { " ($it)" }.orEmpty()}: swgPanel ставится через него"
        SwgStop.NO_SYSTEMD -> "На сервере нет systemd, без него swgPanel не работает"
        SwgStop.SWG_PRESENT -> "swgPanel уже есть на этом сервере"
        SwgStop.RECOVERY -> "На сервере осталась прерванная смена способа установки swgPanel: завершите её в терминале"
        SwgStop.UNREACHABLE -> "С сервера не открывается $detail, откуда скачивается swgPanel"
        SwgStop.DOCKER_FLAVOUR -> "Docker этого сервера ($detail) для swgPanel не подходит: выключите «Установить в Docker»"
    }
}

/** A run the box lists as cut off, with the plan it kept: what «Продолжить» runs again. */
internal class CutRun(val info: RunInfo?, val keptPlan: String?)

/**
 * deploy-cli's drive path (Main.kt: create, update, move, maintain, repairBox, removeForeign), as a function: from the
 * box as a fresh inspection found it, the run a request becomes — or why none does. Every refusal deploy-cli makes
 * before it starts anything is made here.
 */
internal object DeployPlans {
    private const val CHANGED = "Сервер изменился с последней проверки"

    /**
     * What the inspection before a run must try: where a run may fetch Docker's root filesystem — the [image] file itself
     * where the box's architecture is known (card p3-alone-stays: a release without it refuses the run before anything is
     * done), else the release's host.
     */
    fun reach(work: Work, image: () -> String? = { null }): List<String> =
        if (work in setOf(Work.Update, Work.UpdateFrom21, Work.Repair, Work.Restore, Work.Resume, Work.IntoDocker)) listOf(image() ?: Rootfs.HOST) else emptyList()

    /** [reach] of a request: a create in Docker mode too, whose image the box fetches (P3 B4b-2). */
    fun reach(request: RunRequest, image: () -> String? = { null }): List<String> = when {
        request.work == Work.Create && request.create?.docker == true -> listOf(image() ?: Rootfs.HOST)
        // swgPanel comes from GitHub, by its bootstrap (card p3-create-swg)
        request.work == Work.SwgInstall -> SwgInstall.reach(request.swg?.master?.docker ?: request.swg?.node?.docker ?: false)
        request.work == Work.SwgUninstall -> SwgInstall.REACH
        else -> reach(request.work, image)
    }

    /**
     * What the inspection before a run that installs a core asks for besides [reach]'s, after them (whose answer decides a
     * Docker run): the core's own [file] on its release, which the box then fetches first where it reached it (2.6.1 item 13).
     */
    fun coreReach(work: Work, file: () -> String?): List<String> =
        if (work in setOf(Work.Create, Work.Update, Work.UpdateFrom21, Work.Repair, Work.Restore, Work.Resume)) listOfNotNull(file()) else emptyList()

    /** The core's file on its release of [version] for a box of [machine] (`uname -m`); null: an architecture we build none for. */
    fun coreFile(machine: String, version: String): String? = Rootfs.archOf(machine)?.let { CoreRelease.url(version, it) }

    /**
     * [plan] with its core fetched by the box first (2.6.1 item 13), where the run's inspection of [box] reached the core's
     * file on its release; else as it is, the client uploading it.
     */
    fun fetching(plan: RunPlan, box: ServerBox): RunPlan {
        if (plan.core == null) return plan
        val url = coreFile(box.preflight.facts("arch")["machine"], box.carried.toString()) ?: return plan
        return if (CoreRelease.reached(url, box.preflight)) plan.fetchingCore(url) else plan
    }

    /** What a run that installs a core says of it in its «Будет» (2.6.1 item 13): the box fetches it, else it goes from here. */
    fun coreWill(version: Version): String = "Сервер скачает ядро CSQTT $version с github.com, а если не сможет — оно уйдёт на сервер отсюда"

    /** The image file a Docker run on a box of [machine] (`uname -m`) fetches for the core of [version]; null: none we build. */
    fun image(machine: String, version: (arch: String) -> String?): String? {
        val arch = Rootfs.archOf(machine) ?: return null
        val pin = Rootfs.pin(arch) ?: return null
        return version(arch)?.let { Rootfs.url(it, pin) }
    }

    fun of(
        request: RunRequest,
        box: ServerBox,
        sshHost: String,
        core: (arch: String) -> Core?,
        cut: CutRun? = null,
        credentials: () -> Credentials = { Credentials.generate() },
        /** What the box says of the typed names (Addresses.lookup over the run's session): one call, asked only when one is typed. */
        names: (List<String>) -> NameFacts = { NameFacts(false, emptySet(), emptyMap()) },
        /** The address the run's SSH session reached (card 4a: a box behind NAT leads here by it). */
        reachedAt: String? = null,
        /** A master's install: the password its panel gets, kept on the VPS record before the run (card p3-create-swg). */
        swgPassword: () -> String = { "" },
        /** A node's install: its record in the panel it joins, made LAST — after every check here passed (plan §1.5). */
        swgNode: (SwgNodeAsk) -> SwgMadeNode = { throw PlanRefused("Панель недоступна") },
        /** What the form's copy holds (card p3-backup); null: it is gone from the memory. */
        copy: () -> ByteArray? = { null },
    ): Planned {
        fun refuse(reason: String): Nothing = throw PlanRefused(reason)
        fun theCore(): Core {
            val machine = box.preflight.facts("arch")["machine"]
            return Rootfs.archOf(machine)?.let(core) ?: refuse("В этой сборке приложения нет сервера для архитектуры ${machine.ifEmpty { "этого VPS" }}")
        }
        // (an update, a repair, a move, a restore: only the disk and the run directory stop one, as deploy-cli's coreRunStopped)
        fun coreStops() = box.coreStops.firstOrNull()?.let { refuse(ServerTexts.stop(it).fact) }
        fun rootfs(version: String): RootfsChoice {
            val machine = box.preflight.facts("arch")["machine"]
            val pin = Rootfs.archOf(machine)?.let { Rootfs.pin(it) } ?: refuse("Docker: для архитектуры $machine нет образа")
            // the phone carries no copy of the root filesystem: the box has the image, or fetches it from the release
            val url = Rootfs.url(version, pin)
            return DockerMode.source(pin, url, box.preflight, box.inventory, copy = null)?.let { RootfsChoice(pin, it) }
                ?: refuse(
                    if (DockerMode.missing(url, box.preflight)) "Docker: образа сервера $version нет на ${Rootfs.HOST}"
                    else "Docker: образ сервера собрать не из чего — ${Rootfs.HOST} с сервера недоступен",
                )
        }
        when (request.work) {
            Work.Create -> {
                box.stops.firstOrNull()?.let { refuse(ServerTexts.stop(it).fact) }
                val draft = box.draft ?: refuse(box.noDraft ?: "$CHANGED: новый сервер на него не поставить")
                val spec = request.create
                val proposal = spec?.applied(draft) ?: draft
                // what the form holds, against the box as it is now: field by field, so the form can say each where it stands
                val held = Proposer.problems(proposal, box.classification, box.inventory, fromCopy = spec?.backup == true)
                if (spec == null) held.firstOrNull()?.let { refuse("$CHANGED: ${fieldName(it.field)} — ${it.reason}. Проверьте сервер снова") }
                val fields = LinkedHashMap<String, String>()
                for (problem in held) if (problem.field in CreateTexts.FIELDS) fields.putIfAbsent(problem.field, problem.reason)
                held.firstOrNull { it.field !in CreateTexts.FIELDS }?.let { refuse("$CHANGED: ${fieldName(it.field)} — ${it.reason}. Проверьте сервер снова") }
                // the two addresses (card 4a): the server's own unless typed; a typed one held to the form's rule, a typed name
                // asked on the box (one call), the panel's leading here
                val own = CreateRun.publicAddress(box.preflight, sshHost)
                spec?.connect?.let { a -> Addresses.problem(a)?.let { fields.putIfAbsent("connect", it) } }
                spec?.panel?.let { a -> Addresses.problem(a)?.let { fields.putIfAbsent("panel", it) } }
                // (one name typed for both is asked, and said, once: the verify's N2)
                val asked = spec?.typed.orEmpty().filter { Addresses.problem(it) == null && Addresses.isName(it) }.distinctBy { it.lowercase() }
                val notes = ArrayList<String>()
                if (asked.isNotEmpty()) {
                    val facts = names(asked)
                    // a box with no getent says nothing of a name: nothing is refused, and that it was not checked is said
                    if (!facts.checked) notes += "${CreateTexts.unchecked(asked)}: на сервере нет getent"
                    spec?.connect?.let { a -> Addresses.connectionProblem(a, facts)?.let { fields.putIfAbsent("connect", it) } }
                    spec?.panel?.let { a -> Addresses.panelProblem(a, facts, Addresses.leadsHere(own, sshHost, reachedAt))?.let { fields.putIfAbsent("panel", it) } }
                }
                val using = theCore()
                // Docker mode: where the box allows it, with its image fetched by the box or already there (the phone carries none)
                val dockerRefusal = if (proposal.docker) DockerMode.refusal(box.preflight) else null
                if (dockerRefusal != null) fields.putIfAbsent("docker", dockerRefusal)
                val rootfs = if (!proposal.docker || dockerRefusal != null) null else try {
                    rootfs(using.version)
                } catch (refused: PlanRefused) {
                    fields.putIfAbsent("docker", refused.reason.removePrefix("Docker: "))
                    null
                }
                if (fields.isNotEmpty()) throw FieldsRefused(fields)
                val connect = spec?.connect ?: own
                // (never an empty server in place of the one asked for)
                val backup = if (spec?.backup != true) null else BackupSeal.forTheWay(copy() ?: refuse(CreateTexts.COPY_GONE))
                val plan = CreateRun.plan(proposal, connect, using, credentials(), rootfs = rootfs, panelHost = spec?.panel ?: own, backup = backup, ownIp = own, title = spec?.title.orEmpty(),
                    certFiles = spec?.files)
                return Planned(plan, proposal.id, certificate = spec?.certificate ?: true, fresh = true, name = shownName(spec?.title.orEmpty(), proposal.instance), version = using.version, notes = notes)
            }
            Work.SwgInstall -> {
                val spec = request.swg ?: refuse("Нечего устанавливать")
                val master = spec.master
                SwgInstall.stops(box.preflight, box.swg, master?.docker ?: spec.node?.docker ?: false, again = spec.again).firstOrNull()
                    ?.let { (stop, detail) -> refuse(SwgTexts.stop(stop, detail)) }
                if (master != null) {
                    // the panel's port, free on the box as it is now (run.sh's recheck asks again at the start, of any socket);
                    // a retry's own panel may hold it already
                    if (!spec.again && box.inventory.listens.any { it.port == master.port }) refuse("Порт ${master.port} занят на сервере: выберите другой")
                    // a login a removal kept by this method stays the panel's: no password of the app's (the review's R7); the other
                    // method's installer never sees it (the verify's V-es-2)
                    // (a request made over a kept login says so by its `admin`, as the form gives it — its «Повторить» too, which meets
                    // the half-install it left and no kept login any more: the verify of round 2, V2-1)
                    val kept = (if (master.docker) com.csqtt.deploy.inspect.SwgHost.Method.DOCKER else com.csqtt.deploy.inspect.SwgHost.Method.BARE) in
                        box.swg?.kept.orEmpty() || master.user == SwgInstall.KEPT_USER
                    val password = if (kept) "" else swgPassword().ifEmpty { refuse("Пароль панели не сохранился: откройте «Создать новый» снова") }
                    return Planned(SwgInstall.masterPlan(master, password, again = spec.again), null, certificate = false, fresh = false, name = "swgPanel")
                }
                val node = spec.node ?: refuse("Нечего устанавливать")
                val made = swgNode(node)
                return Planned(SwgInstall.nodePlan(SwgNode(made.panelUrl, node.name, node.endpoint, node.docker, made.ref, made.pin), made.token),
                    null, certificate = false, fresh = false, name = "swgPanel")
            }
            Work.SwgUninstall -> {
                if (box.swg?.role == null) refuse("$CHANGED: swgPanel на нём больше нет")
                return Planned(SwgInstall.uninstallPlan(request.swg?.keepData == true), null, certificate = false, fresh = false, name = "swgPanel")
            }
            // the panel makes it: nothing runs here, the owner drives the panel's calls (DeployOwner.swgCreate)
            Work.SwgCreate -> return Planned(null, null, certificate = false, fresh = false, name = request.swg?.server?.let { shownName(it.title, it.iface) }.orEmpty())
            // this phone's device on a server the node has (card p3-swg-connect): the owner asks the panel, nothing runs here
            Work.SwgConnect, Work.SwgRestart, Work.SwgRemove -> return Planned(null, null, certificate = false, fresh = false, name = request.target)
            Work.FixBox -> {
                val problem = box.classification.problems.firstOrNull { it.code == request.target } ?: refuse("$CHANGED: этой проблемы на нём больше нет")
                val fix = BoxRepair.plan(problem, box.inventory.dockerStopped) ?: refuse("Для этой проблемы исправления нет")
                return Planned(fix.run, null, certificate = false, fresh = false, name = problem.subject)
            }
            Work.Resume -> {
                val info = cut?.info?.takeIf { it.interrupted && it.action == "create" } ?: refuse("$CHANGED: прерванной установки на нём больше нет")
                val text = cut.keptPlan ?: refuse("План прерванной установки на сервере не сохранился")
                val kept = text.lines().filter { '=' in it }.associate { it.substringBefore('=') to it.substringAfter('=') }
                // a create's continuation is held to the stops a create is, as deploy-cli's `create … resume=` (the review's
                // F11); a move's to none, as its `move … resume=`: a move is offered on boxes a create is not (an older OS),
                // and one cut off there must still be finished (the verify's N1)
                if (kept["move_role"].isNullOrEmpty()) box.stops.firstOrNull()?.let { refuse(ServerTexts.stop(it).fact) }
                val proposal = proposalOfKeptPlan(text) ?: refuse("План прерванной установки на сервере не читается")
                val using = theCore()
                val choice = if (proposal.docker) rootfs(using.version) else null
                // a move's own plan again (its stock objects are in it); a create's from its proposal and its two addresses
                val plan = MoveRun.resumePlan(kept, info.id, using, credentials(), choice) ?: CreateRun.addressesOfKeptPlan(text).let { (connect, panel) ->
                    CreateRun.plan(proposal, connect.ifEmpty { CreateRun.publicAddress(box.preflight, sshHost) }, using, credentials(), info.id, choice,
                        panelHost = panel.ifEmpty { CreateRun.publicAddress(box.preflight, sshHost) }, fromBackup = CreateRun.fromBackup(text),
                        ownIp = CreateRun.publicAddress(box.preflight, sshHost), title = CreateRun.titleOfKeptPlan(text),
                        certFiles = CreateRun.certFilesOfKeptPlan(text))
                }
                // (the form's «Сертификат Let's Encrypt» rides with the request: a create it switched off continues without one)
                return Planned(plan, proposal.id, certificate = request.create?.certificate ?: (CreateRun.certFilesOfKeptPlan(text) == null), fresh = true, name = shownName(CreateRun.titleOfKeptPlan(text), proposal.instance), version = using.version)
            }
            else -> {}
        }
        val entry = box.entries.firstOrNull { it.installation.name == request.target } ?: refuse("$CHANGED: ${request.target} на нём больше нет")
        val install = entry.installation
        // (a start is a start, and a stock server's move is one: which word the card has follows from whether it runs just now)
        val same = when {
            request.work == Work.Restart || request.work == Work.Start -> setOf(Action.RESTART, Action.START)
            install.owner != Owner.OURS && (request.work == Work.Update || request.work == Work.Repair) -> setOf(Action.UPDATE, Action.REPAIR)
            else -> setOf(request.work.action)
        }
        if (request.work == Work.Restore || Action.START in same || (install.owner != Owner.OURS && (Action.UPDATE in same || request.work == Work.UpdateFrom21)))
            Contest.rivals(install, box.classification).firstOrNull { it.name !in request.aside }?.let {
                refuse("$CHANGED: на том же порту теперь ${it.label}. Выберите, какой сервер оставить")
            }
        val offer = entry.offers.firstOrNull { it.action in same }
            ?: refuse("$CHANGED: для ${install.label} это действие больше не предлагается" + (entry.note?.let { " ($it)" } ?: ""))
        val ours = install.owner == Owner.OURS
        fun id(): String = runCatching { Maintenance.idOf(install) }.getOrNull() ?: refuse("${install.label} — не наш сервер")
        return when (request.work) {
            Work.Connect -> Planned(null, id(), certificate = false, fresh = false, name = install.label)
            Work.Update, Work.Repair, Work.UpdateFrom21 -> {
                coreStops()
                val using = theCore()
                if (ours) {
                    val choice = if (UpdateRun.inDocker(install)) rootfs(using.version) else null
                    Planned(UpdateRun.plan(install, box.inventory, using, choice), id(), certificate = false, fresh = true, name = install.label, version = using.version)
                } else {
                    // a stock install moves into our layout: the instance the confirmation named, drawn again by its seed
                    val proposal = try {
                        Proposer.offerPlan(entry, offer, box.classification, box.inventory, box.carried, Random(request.seed)).proposal
                    } catch (refused: ProposalRefused) {
                        refuse("Перенос невозможен: ${refused.reason}")
                    } ?: refuse("${install.label} перенести нельзя")
                    // a stock Docker install goes into our Docker mode where the box allows one, else into a unit
                    val choice = if (MoveRun.inDocker(install) && DockerMode.refusal(box.preflight) == null) rootfs(using.version) else null
                    val plan = MoveRun.plan(install, box.classification, box.inventory, proposal, CreateRun.publicAddress(box.preflight, sshHost), using, credentials(), choice)
                        ?: refuse("${install.label} перенести нельзя")
                    Planned(plan, proposal.id, certificate = true, fresh = true, name = install.label, version = using.version)
                }
            }
            Work.Restart, Work.Start -> Planned(Maintenance.restart(install, box.classification), id(), certificate = false, fresh = false, name = install.label)
            Work.IntoDocker, Work.OutOfDocker -> {
                coreStops()
                val choice = if (request.work == Work.IntoDocker) rootfs(box.carried.toString()) else null
                Planned(UpdateRun.convert(install, box.inventory, choice), id(), certificate = false, fresh = false, name = install.label)
            }
            // («Перестать использовать»: a Let's Encrypt one is asked for after it, as after «Восстановить»)
            Work.Certificate -> (request.cert ?: refuse("Файлы сертификата не указаны")).let { cert ->
                Planned(OwnCert.plan(id(), cert.files, cert.panel), id(), certificate = cert.files == null, fresh = false, name = install.label)
            }
            Work.RebuildManifest -> Planned(Maintenance.rebuildManifest(install, box.inventory), null, certificate = false, fresh = false, name = install.label)
            Work.Remove, Work.RemoveWithStore, Work.RemoveLeftovers -> {
                // what is left of ours goes whole, as «Удалить» with the base does: there is no server to keep a store for
                val purge = request.work != Work.Remove
                val plan = if (ours) Maintenance.remove(install, purge) else {
                    val listing = ForeignRemoval.listing(install, box.classification, box.inventory, purge) ?: refuse("${install.name}: такую установку удалять не умеем")
                    ForeignRemoval.plan(install, box.inventory, listing)
                }
                Planned(plan, null, certificate = false, fresh = false, name = install.label)
            }
            Work.Restore -> {
                coreStops()
                val using = theCore()
                val choice = if (UpdateRun.inDocker(install)) {
                    DockerMode.refusal(box.preflight)?.let { refuse("Docker: $it") }
                    rootfs(using.version)
                } else null
                Planned(Maintenance.restore(install, box.classification, using, choice), id(), certificate = true, fresh = true, name = install.label, version = using.version)
            }
            // (answered above, before an installation is looked for)
            Work.Create, Work.FixBox, Work.Resume, Work.SwgInstall, Work.SwgUninstall, Work.SwgCreate, Work.SwgConnect,
            Work.SwgRestart, Work.SwgRemove -> refuse("Это действие здесь не запускается")
        }
    }

    private fun fieldName(field: String): String = when (field) {
        "udpPort" -> "порт UDP"
        "webPort" -> "порт панели"
        "iface" -> "интерфейс"
        "subnet" -> "подсеть"
        "slot" -> "слот"
        else -> field
    }
}

/** A row of a run's card: a step of the app's own (the sign-in, the inspection, the read-back) or a phase of the run. */
internal data class RunStep(val title: String, val state: RowState, val fact: String? = null)

/**
 * A run as its card draws it. [phase] is the run's own phase as the box names it; [waitingFor] what it waits for;
 * [log] its last lines; [cancelling] once «Отменить» was asked; [lost] while the link to the server is being made again
 * (the run goes on there all the same); [quiet] swgPanel's installer writing nothing for a while.
 */
/** The phases a run is not stopped in: its switch, and swgPanel's own installer and uninstaller (the review's ES3). */
private val UNSTOPPABLE = setOf("switch", "swg install", "uninstall")

/** swgPanel's installer has written nothing for [minutes]; [stoppable]: the server would take the user's stop now (run.sh's swg_watch). */
internal data class Quiet(val minutes: Int, val stoppable: Boolean)

internal data class RunProgress(
    val request: RunRequest,
    val name: String,
    val startedAtMs: Long,
    val steps: List<RunStep> = emptyList(),
    val percent: Int = 0,
    val phase: String = "",
    val waitingFor: String? = null,
    val log: List<String> = emptyList(),
    val cancelling: Boolean = false,
    val lost: Boolean = false,
    val quiet: Quiet? = null,
    /** The link was just made again and the run's first line is not read yet: what it is at is not known. */
    val joining: Boolean = false,
    /** The server's work is over; the app's own last steps go on. */
    val over: Boolean = false,
    /**
     * A read-back that ends with the VPN started (§0 item 26, change 1: «Подключиться» of a server with no profile on the
     * phone, «Обновить с сервера» of «Главная»). Memory only: a run followed again after the process died never starts it.
     */
    val connects: Boolean = false,
    /** The profile the read-back wrote, once written: its server's card says it. */
    val written: RecordWritten? = null,
) {
    /**
     * The engine cannot stop a run inside its switch (run.sh: «the run finishes or undoes itself»), nor one that ended;
     * swgPanel's installer only once it has been silent for long (2.6.1 item 31), and not in the moment the link is back: a
     * tap meant for «Не ждать», which stood there, would stop it.
     */
    val cancellable: Boolean get() = !cancelling && !over && !(joining && swgBox) && (phase !in UNSTOPPABLE || quiet?.stoppable == true) && !request.work.viaPanel

    /** swgPanel's own installer or uninstaller is at work: stopped, it undoes nothing. */
    val installing: Boolean get() = swgBox && phase in UNSTOPPABLE

    /** swgPanel's install or removal on the server. */
    private val swgBox: Boolean get() = request.work == Work.SwgInstall || request.work == Work.SwgUninstall

    /** What the server writes of its wait, as it stands now: [what] in words, or how long it has been silent. */
    fun beat(what: String): RunProgress = copy(waitingFor = RunTexts.waiting(what), quiet = RunTexts.quiet(what))

    /** The link is gone: what the server said of its wait is old news. */
    fun dropped(): RunProgress = copy(lost = true, waitingFor = null, quiet = null)

    /** The step that turns is done, and [title] turns after it. */
    fun step(title: String, fact: String? = null): RunProgress =
        copy(steps = steps.map { if (it.state == RowState.Active) it.copy(state = RowState.Done) else it } + RunStep(title, RowState.Active, fact))

    /** The step that turns ends as [state], with [fact] where one is given. */
    fun end(state: RowState, fact: String? = null): RunProgress =
        copy(steps = steps.map { if (it.state == RowState.Active) it.copy(state = state, fact = fact ?: it.fact) else it })

    fun line(text: String): RunProgress = copy(log = (log + text).takeLast(RunTexts.LOG_LINES))
}

/**
 * What the check from outside found wrong, as its card, «Логи» and the report say it. [panel]: the panel alone did not open,
 * and the note can be hidden; else the server itself was silent — as is every note an older build kept, which has its [text]
 * alone. [hint]: what to do about it, in the card's smaller words.
 */
internal data class OutsideNote(val text: String, val panel: Boolean = false, val hint: String = "") {
    val title: String get() = if (panel) "Панель не открылась" else "Снаружи не отвечает"

    companion object {
        private const val ANSWERS = "Сервер отвечает, подключению это не мешает."

        fun of(check: OutsideCheck, asked: Connection): OutsideNote? {
            val cause = check.cause(asked) ?: return null
            val panel = check.panel
            return when {
                !check.panelOnly -> OutsideNote(cause)
                panel is PanelAnswer.NoAnswer && check.unresolved == null -> OutsideNote(
                    "$ANSWERS С этого телефона не открылась только панель (${asked.panelHost}, TCP ${asked.webPort}).", panel = true,
                    // (a port that took the connection is open)
                    hint = (if (panel.connected) "" else "Если панель нужна, откройте этот порт в файрволе хостера. ") +
                        "Через включённый VPN она может открываться и так.",
                )
                else -> OutsideNote("$ANSWERS ${cause.replaceFirstChar { it.uppercase() }}.", panel = true)
            }
        }

        /** A new swgPanel's own panel: only its port was asked, so nothing is said of a server. */
        fun swgPanel(address: String, port: Int, answer: PanelAnswer.NoAnswer) =
            if (answer.noName) OutsideNote("Домен $address не найден.", panel = true)
            else OutsideNote("С этого телефона не открылась панель ($address, TCP $port).", panel = true, hint = "Откройте этот порт в файрволе хостера.")

        /** «Проверить снова» that could not ask: [why], under the title of the note it was pressed in. */
        fun notAsked(why: String, before: OutsideNote?) =
            if (before?.panel == true) OutsideNote(RunTexts.sentences(listOf("Проверить не удалось: $why")), panel = true) else OutsideNote("проверить не удалось: $why")
    }
}

/**
 * What a run ended in. [kind] is the engine's result kind — ok, failed-cleaned, failed-rolled-back,
 * failed-not-rolled-back — or one of the app's own: [NOT_STARTED] (nothing was started: a refusal, a sign-in that
 * failed), [INTERRUPTED] (the run's unit ended with no result: a reboot, a kill), [LOST] (the link was lost and the
 * run may still go on). [step] and [cause] are the engine's own words — for one of the app's own kinds, the app's own
 * sentence; a card shows [RunTexts.shownCause], never [cause] itself (§0 item 26c). [detail]: the engine's words behind the
 * app's sentences of this end (its cause, a note's), for «Скопировать отчёт» and «Логи» alone; "" when there are none.
 * [outside]: what did not answer from outside, null when all did, nothing was asked or the note was hidden. [instance]: the instance
 * that was read back (for «Проверить снова»). [action]: run.sh's action of the plan the run carried (RunRecord.action —
 * `create` for a create and a move, `update`, `restore`…); "" for an end with no plan, and in one an older build stored.
 */
internal data class RunEnd(
    val request: RunRequest,
    val name: String,
    val kind: String,
    val step: String = "",
    val cause: String = "",
    val tookMs: Long = 0,
    val profile: Int? = null,
    val profileName: String = "",
    val profileMade: Boolean = false,
    val outside: OutsideNote? = null,
    val notes: List<String> = emptyList(),
    val instance: String = "",
    val version: String = "",
    val runId: String = "",
    val steps: List<RunStep> = emptyList(),
    val log: List<String> = emptyList(),
    /** A cut-off run that «Продолжить» can take up: a create or a move (run.sh's `create`), no other. */
    val resumable: Boolean = false,
    /**
     * A read-back the user's tap meant to end with the VPN started (§0 item 26, change 1 and Q6): «Повторить» asks the
     * same. Safe to keep: a start still needs the new tap's own reading of the tunnel.
     */
    val connects: Boolean = false,
    val detail: String = "",
    val action: String = "",
    /**
     * What the server refused of «Создать новый»'s form, field by field (card p3-alone-stays): said under each when it opens
     * again. Not kept with the run's record: a refusal comes before there is one, and a new process shows the list.
     */
    val fields: Map<String, String> = emptyMap(),
) {
    val ok: Boolean get() = kind.startsWith("ok")

    companion object {
        const val NOT_STARTED = "not-started"
        const val INTERRUPTED = "interrupted"
        const val LOST = "lost"

        /** The panel took a restart or a delete, and the node has not done it yet (card p3-swg-actions). */
        const val WAITS = "ok-waits"

        fun of(request: RunRequest, name: String, result: RunResult, tookMs: Long) = RunEnd(
            request, name, result.kind, result.step, result.cause, tookMs, fields = if (request.work == Work.Create) CreateTexts.refusedFiles(result.cause) else emptyMap(),
        )
    }
}

/**
 * What the app keeps of a run beside the engine's own state file, in `files/deploy/<vps>.run`: who asked what
 * ([request]), where the chain stands ([runId] of the run on the box now, [stage]), what follows it, and at its end
 * what it ended in with the box as it was inspected right after — so the result, and the list under it, are there
 * again after the process died. [closed]: the result was read and put away, or was a good end said once (§0 item 26);
 * the list stays, and asks nothing. [seen]: the result waits on «Сервер», where the user has seen it — «Главная» and the
 * notifications call them to it no more, in this process or the next (§0 item 26, Q5).
 * No secret is in it: a connection is read back again whenever it is needed.
 */
internal data class RunRecord(
    val request: RunRequest,
    val name: String,
    val startedAtMs: Long,
    val runId: String = "",
    val stage: String = MAIN,
    val readBack: String = "",
    val certificate: Boolean = false,
    val fresh: Boolean = false,
    val version: String = "",
    /** The run's action as run.sh names it; "" where nothing runs. */
    val action: String = "",
    val end: RunEnd? = null,
    val report: String = "",
    val checkedAt: Long = 0,
    val closed: Boolean = false,
    val seen: Boolean = false,
) {
    fun encode(): String = JSONObject()
        .put("request", request.json()).put("name", name).put("started", startedAtMs).put("run", runId).put("stage", stage)
        .put("read_back", readBack).put("certificate", certificate).put("fresh", fresh).put("version", version).put("action", action)
        .put("report", report).put("checked_at", checkedAt).put("closed", closed).put("seen", seen)
        .apply { end?.let { put("end", it.json()) } }.toString()

    companion object {
        const val MAIN = "main"
        const val CERTIFICATE = "certificate"

        fun decode(text: String): RunRecord? = runCatching {
            val o = JSONObject(text)
            val request = request(o.getJSONObject("request"))
            RunRecord(
                request, o.getString("name"), o.getLong("started"), o.optString("run"), o.optString("stage", MAIN), o.optString("read_back"),
                o.optBoolean("certificate"), o.optBoolean("fresh"), o.optString("version"), o.optString("action"),
                o.optJSONObject("end")?.let { end(it, request, o.getString("name")) }, o.optString("report"), o.optLong("checked_at"), o.optBoolean("closed"),
                o.optBoolean("seen"),
            )
        }.getOrNull()

        private fun RunRequest.json() = JSONObject().put("work", work.name).put("target", target).put("seed", seed)
            .put("profile", profile ?: -1).put("drop", JSONArray(dropProfiles)).put("resume_of", resumeOf)
            .put("tunnel", JSONArray(tunnelProfiles)).put("pause", pauseTunnel).put("aside", JSONArray(aside))
            .apply { create?.let { put("create", it.json()) } }
            .apply { swg?.let { put("swg", it.json()) } }
            .apply { cert?.let { put("cert", JSONObject().put("files", it.files?.json() ?: JSONObject.NULL).put("panel", it.panel)) } }

        private fun request(o: JSONObject) = RunRequest(
            Work.valueOf(o.getString("work")), o.optString("target"), o.optLong("seed"), o.optInt("profile", -1).takeIf { it >= 0 },
            o.optJSONArray("drop").ints(), o.optString("resume_of"), o.optJSONObject("create")?.let(::spec),
            o.optJSONArray("tunnel").ints(), o.optBoolean("pause"), o.optJSONObject("swg")?.let(::swg),
            o.optJSONObject("cert")?.let { CertSpec(files(it.optJSONObject("files")), it.optString("panel")) },
            o.optJSONArray("aside")?.let { a -> (0 until a.length()).map(a::getString) }.orEmpty(),
        )

        private fun CertFiles.json() = JSONObject().put("chain", chain).put("key", key)
        private fun files(o: JSONObject?) = o?.let { CertFiles(it.getString("chain"), it.getString("key")) }

        private fun SwgSpec.json() = JSONObject().put("keep_data", keepData).put("again", again)
            .apply {
                master?.let { m ->
                    put("master", JSONObject().put("address", m.address).put("port", m.port).put("le", m.letsEncrypt).put("user", m.user)
                        .put("node_name", m.nodeName).put("endpoint", m.endpoint).put("docker", m.docker))
                }
                node?.let { n -> put("node", JSONObject().put("panel", n.panel).put("name", n.name).put("docker", n.docker).put("endpoint", n.endpoint)) }
                server?.let { v ->
                    put("server", JSONObject().put("panel", v.panel).put("node", v.node).put("iface", v.iface).put("host", v.host)
                        .put("port", v.port).put("subnet", v.subnet).put("title", v.title))
                }
            }

        private fun swg(o: JSONObject) = SwgSpec(
            o.optJSONObject("master")?.let { m ->
                com.csqtt.deploy.run.SwgMaster(m.getString("address"), m.getInt("port"), m.optBoolean("le"), m.getString("user"),
                    m.getString("node_name"), m.getString("endpoint"), m.optBoolean("docker"))
            },
            o.optJSONObject("node")?.let { n -> SwgNodeAsk(n.getString("panel"), n.getString("name"), n.optBoolean("docker"), n.optString("endpoint")) },
            o.optJSONObject("server")?.let { v ->
                SwgServerAsk(v.getString("panel"), v.getString("node"), v.getString("iface"), v.getString("host"), v.getInt("port"), v.getString("subnet"),
                    v.optString("title"))
            },
            o.optBoolean("keep_data"),
            o.optBoolean("again"),
        )

        private fun CreateSpec.json() = JSONObject().put("udp", udpPort).put("web", webPort).put("iface", iface).put("subnet", subnet)
            .put("connect", connect ?: JSONObject.NULL).put("panel", panel ?: JSONObject.NULL)
            .put("docker", docker).put("local_panel", localPanel).put("le", le).put("backup", backup).put("title", title).put("files", files?.json() ?: JSONObject.NULL)

        private fun spec(o: JSONObject) = CreateSpec(
            o.getInt("udp"), o.getInt("web"), o.getString("iface"), o.getString("subnet"),
            if (o.isNull("connect")) null else o.optString("connect"), if (o.isNull("panel")) null else o.optString("panel"),
            o.optBoolean("docker"), o.optBoolean("local_panel"), o.optBoolean("le", true), o.optBoolean("backup"), o.optString("title"),
            files(o.optJSONObject("files")),
        )

        private fun JSONArray?.ints(): List<Int> = if (this == null) emptyList() else (0 until length()).map { getInt(it) }
        private fun JSONArray?.strings(): List<String> = if (this == null) emptyList() else (0 until length()).map { getString(it) }

        private fun RunEnd.json() = JSONObject()
            .put("kind", kind).put("step", step).put("cause", cause).put("took", tookMs).put("profile", profile ?: -1)
            .put("profile_name", profileName).put("profile_made", profileMade).put("instance", instance).put("version", version).put("run", runId)
            .put("notes", JSONArray(notes)).put("log", JSONArray(log)).put("resumable", resumable).put("connects", connects).put("detail", detail)
            .put("action", action)
            .put("steps", JSONArray(steps.map { JSONObject().put("title", it.title).put("state", it.state.name).put("fact", it.fact ?: JSONObject.NULL) }))
            .apply { outside?.let { put("outside", it.text).put("outside_panel", it.panel).put("outside_hint", it.hint) } }

        private fun end(o: JSONObject, request: RunRequest, name: String) = RunEnd(
            request, name, o.getString("kind"), o.optString("step"), o.optString("cause"), o.optLong("took"), o.optInt("profile", -1).takeIf { it >= 0 },
            o.optString("profile_name"), o.optBoolean("profile_made"),
            if (o.has("outside")) OutsideNote(o.getString("outside"), o.optBoolean("outside_panel"), o.optString("outside_hint")) else null,
            o.optJSONArray("notes").strings(), o.optString("instance"), o.optString("version"), o.optString("run"),
            o.optJSONArray("steps").let { steps ->
                if (steps == null) emptyList() else (0 until steps.length()).map { at ->
                    steps.getJSONObject(at).let { RunStep(it.getString("title"), RowState.valueOf(it.getString("state")), if (it.isNull("fact")) null else it.getString("fact")) }
                }
            },
            o.optJSONArray("log").strings(), o.optBoolean("resumable"), o.optBoolean("connects"), o.optString("detail"), o.optString("action"),
        )
    }
}

/** The words of «Создать новый»'s form (F-CreateNewP3; P3 B4b-2). */
internal object CreateTexts {
    /** The certificate files' fields (2.6.1 item 39). */
    const val CHAIN = "certChain"
    const val KEY = "certKey"

    /** What the server refused of the certificate files ([OwnCert]'s answer), under the form's own field. */
    fun refusedFiles(answer: CertAnswer?): Map<String, String> = when (answer?.field) {
        null -> emptyMap()
        CertAnswer.KEY -> mapOf(KEY to answer.why)
        CertAnswer.HOST -> mapOf("panel" to answer.why)
        else -> mapOf(CHAIN to answer.why)
    }
    fun refusedFiles(cause: String): Map<String, String> = refusedFiles(OwnCert.refusal(cause))

    /** The form's fields a refusal can name: the engine's ProposalProblem fields and the form's own. */
    val FIELDS = setOf("connect", "panel", "udpPort", "webPort", "iface", "subnet", "docker")

    fun field(field: String): String = when (field) {
        "connect" -> "Адрес подключения"
        "panel" -> "Адрес панели"
        "udpPort" -> "Порт (UDP)"
        "webPort" -> "Порт панели"
        "iface" -> "Имя интерфейса"
        "subnet" -> "Подсеть клиентов"
        "docker" -> "Docker"
        else -> field
    }

    const val PASSWORD_MAX = 64
    private val SAFE = (('a'..'z') + ('A'..'Z') + ('0'..'9') + listOf('-', '_', '.')).toSet()

    /**
     * What «Пароли сервера» holds a password to: the engine's characters (Credentials refuses others) and a length a
     * profile carries (≤ 128 bytes: TUNNEL_PASSWORD_MAX_BYTES); null when it stands.
     */
    fun passwordProblem(value: String): String? = when {
        value.isEmpty() -> "не может быть пустым"
        value.length > PASSWORD_MAX || value.any { it !in SAFE } -> "только латиница, цифры и - _ ."
        else -> null
    }

    /** A server from a copy asked again after the app was closed: the form asks for the file. */
    const val COPY_GONE = "Файл копии не сохранился: выберите его ещё раз"

    /** The copy's port [port], held here by [holder], an installation of csqtt, or (null) by another program: [web] the panel's. */
    fun copyPortBusy(port: Int, web: Boolean, holder: Installation?): String {
        val other = if (web) "понадобятся новые ссылки подписок" else "клиентам понадобятся новые ссылки"
        return when (holder?.state) {
            null -> "Порт $port занят другой программой. Освободите его или выберите другой: тогда $other."
            InstallState.LEFTOVER -> "Порт $port держат остатки прежнего сервера. Нажмите у них «Удалить остатки» или выберите другой порт: тогда $other."
            else -> "Порт $port у сервера, который уже есть на этом VPS. Если копия его, восстановите её в его веб-панели. С другим портом $other."
        }
    }

    /** «Домен vpn.example.net не проверен», for each name the box could not be asked about. */
    fun unchecked(names: List<String>): String =
        if (names.size == 1) "Домен ${names[0]} не проверен" else "Домены ${names.joinToString(", ")} не проверены"

    /** «4 пункта». */
    fun points(n: Int): String = "$n ${ServerTexts.plural(n, "пункт", "пункта", "пунктов")}"
}

/** What a run's lines call a server: «Дом», or [name] where its owner gave it none. */
internal fun shownName(title: String, name: String): String = ServerTitle.clean(title).let { if (it.isEmpty()) name else "«$it»" }

/** The words of the form's «Будет», from the proposal as the form holds it. */
internal object CreateSummary {
    fun will(spec: CreateSpec, id: String, connect: String, panel: String, profile: String): String {
        val panelLine = if (spec.localPanel) "панель слушает ${CreateSpec.LOCAL_PANEL}:${spec.webPort} — откройте её через свой прокси"
        else "панель https://$panel:${spec.webPort}"
        val made = if (profile.isEmpty()) "" else " Профиль «$profile» создастся после установки."
        return "Новый сервер ${shownName(spec.title, "sqc-$id")}: подключение $connect, UDP ${spec.udpPort}; $panelLine.$made"
    }

    /** What the run changes on the host, in the engine's words: what «Что изменится на сервере» unfolds. */
    fun changes(box: ServerBox, spec: CreateSpec, panel: String): List<String> {
        val draft = box.draft ?: return emptyList()
        val p = spec.applied(draft)
        val docker = if (!spec.docker || DockerMode.refusal(box.preflight) != null) emptyList() else {
            val pin = Rootfs.archOf(box.preflight.facts("arch")["machine"])?.let { Rootfs.pin(it) }
            val source = pin?.let {
                if (box.inventory.images.any { image -> image.ref == it.tag }) DockerMode.Source.Present
                else DockerMode.Source.Fetch(Rootfs.url(box.carried.toString(), it))
            }
            DockerMode.hostChanges(box.preflight) + listOfNotNull(if (pin != null && source != null) DockerMode.sourceWill(RootfsChoice(pin, source)) else null)
        }
        return docker + DeployPlans.coreWill(box.carried) + CreateRun.hostChanges(box.preflight, p) +
            if (spec.certificate) LeRun.will(box.preflight, panel) else emptyList()
    }

    fun unchanged(box: ServerBox): List<String> =
        box.draft?.let { Proposer.createPlan(it, box.classification).unchanged }.orEmpty().ifEmpty { listOf("Других серверов CSQTT на этом VPS нет.") }
}

/** The words of a run's card and of its result. */
internal object RunTexts {
    /** How many of a run's lines its card keeps: what «Журнал установки» shows and «Скопировать отчёт» carries. */
    const val LOG_LINES = 200

    /** [bytes] in megabytes, one decimal, as Russian writes it: «16,4 МБ». */
    fun megabytes(bytes: Long): String = String.format(java.util.Locale.forLanguageTag("ru"), "%.1f МБ", bytes / 1_048_576.0)

    const val SIGN_IN = "Подключение по SSH"
    const val INSPECT = "Проверка сервера"
    const val START = "Запуск на сервере"
    const val READ_BACK = "Чтение настроек с сервера"
    const val OUTSIDE = "Проверка снаружи"
    const val INSPECT_AFTER = "Список установок"

    /**
     * A phase of the run as run.sh names it (its `run_phase` names; `start` before the first), in words. [certificate]:
     * the phase is the certificate run's. Null for the last one, «done», which is no step. A phase this build does not
     * know is shown by its own name.
     */
    fun phase(name: String, certificate: Boolean = false): String? = when {
        name == "done" -> null
        name in SWG_PHASES -> SWG_PHASES[name]
        certificate -> when (name) {
            "prepare" -> "Сертификат: подготовка"
            "issue" -> "Сертификат: получение"
            "install" -> "Сертификат: установка"
            "verify" -> "Сертификат: проверка"
            else -> "Сертификат: ${(PHASES[name] ?: name).replaceFirstChar { it.lowercase() }}"
        }
        name.startsWith("step ") -> "Шаг ${name.removePrefix("step ")}"
        else -> PHASES[name] ?: name
    }

    // card p3-create-swg: swg-install's and swg-uninstall's phases (run.sh), and the server a panel makes (DeployOwner's own)
    private val SWG_PHASES = mapOf(
        "fetch" to "Загрузка swgPanel",
        "swg install" to "Установка swgPanel",
        "uninstall" to "Удаление swgPanel",
        "ports" to "Порты в файрволе",
        "result" to "Проверка результата",
        SWG_NODE to SWG_NODE_STEP,
        SWG_SERVER to "Сервер в панели",
        SWG_PORT to "Порт в файрволе",
        SWG_DEVICE to "Устройство для этого телефона",
        SWG_WAIT to "Нода запускает сервер",
        SWG_ACT to "Запрос панели",
        SWG_APPLY to "Нода выполняет",
    )
    const val SWG_NODE = "swg node"
    const val SWG_NODE_STEP = "Нода в панели"
    const val SWG_SERVER = "swg server"
    const val SWG_PORT = "swg port"
    const val SWG_DEVICE = "swg device"
    const val SWG_WAIT = "swg wait"
    const val SWG_ACT = "swg act"
    const val SWG_APPLY = "swg apply"

    private val PHASES = mapOf(
        "start" to "Запуск на сервере",
        "recheck" to "Проверка плана на сервере",
        "recover" to "Завершение прерванной работы",
        "stage" to "Загрузка сервера на VPS",
        "packages" to "Установка пакетов",
        "state and unit" to "Служба и её настройки",
        "host" to "Настройка системы и файрвола",
        "switch" to "Переключение",
        "verify" to "Проверка службы",
        "roll back" to "Откат",
        "take down" to "Остановка прежнего сервера",
        "stop" to "Остановка сервера",
        "remove" to "Удаление",
        "repair" to "Исправление",
        "prepare" to "Подготовка",
        "issue" to "Получение сертификата",
        "install" to "Установка сертификата",
        "finish" to "Завершение",
    )

    /**
     * What a run waits for, as run.sh's heartbeat names it (`run_beat_start`; the package lock with its holder after it,
     * «the package lock: unattended-upgr (812)»), in words; one this build does not know is no line at all — never the
     * script's English on the card (P3 plan §0 item 26c's b1).
     */
    fun waiting(what: String): String? = when {
        what == "the package lock" -> "другая установка пакетов на сервере"
        what.startsWith("the package lock: ") -> "другая установка пакетов на сервере — ${what.removePrefix("the package lock: ")}"
        what == "the package manager" -> "установка пакетов"
        what == "github.com" -> "github.com"
        what == "the swgPanel installer" -> "установщик swgPanel · несколько минут"
        what == "the swgPanel uninstaller" -> "удаление swgPanel"
        else -> Regex("""step (\d+) of (\d+)""").matchEntire(what)?.let { "шаг ${it.groupValues[1]} из ${it.groupValues[2]}" }
    }

    /** The heartbeat of swgPanel's installer or uninstaller that writes nothing: «the swgPanel installer: quiet 12, stoppable». */
    fun quiet(what: String): Quiet? = Regex("""the swgPanel (?:un)?installer: quiet (\d+)(, stoppable)?""").matchEntire(what)
        ?.let { Quiet(it.groupValues[1].toInt(), it.groupValues[2].isNotEmpty()) }

    /** The note of a silent installer (the operator's choice of the drawn cards, 2026-12-23), its title and its text. */
    fun quietNote(work: Work, quiet: Quiet): Pair<String, String> {
        val removes = work == Work.SwgUninstall
        val minutes = "${quiet.minutes} ${ServerTexts.plural(quiet.minutes, "минуту", "минуты", "минут")}"
        return "${if (removes) "Удаление" else "Установщик"} молчит $minutes" to when {
            removes && quiet.stoppable -> "На медленном сервере так бывает. Можно подождать или остановить удаление и потом повторить: оно доделает начатое."
            removes -> "На медленном сервере так бывает: подождите."
            quiet.stoppable -> "На медленном сервере так бывает: большие файлы скачиваются без новых строк. Можно подождать или остановить установку и потом повторить: она доделает начатое."
            else -> "На медленном сервере так бывает: большие файлы скачиваются без новых строк. Подождите."
        }
    }

    /** The note of a swgPanel run whose server does not answer, its title and its text; null for any other run's. */
    fun lostNote(work: Work): Pair<String, String>? = when (work) {
        Work.SwgInstall -> "Сервер не отвечает" to "Пробуем подключиться снова. Если сервер перезагрузился, установка прервалась, и её можно будет повторить."
        Work.SwgUninstall -> "Сервер не отвечает" to "Пробуем подключиться снова. Если сервер перезагрузился, удаление прервалось, и его можно будет повторить."
        else -> null
    }

    /** The card's heading while the work goes on. */
    fun running(work: Work): String = when (work) {
        Work.Create, Work.Resume -> "Идёт установка"
        Work.Connect -> "Читаем настройки с сервера"
        Work.Update, Work.UpdateFrom21 -> "Идёт обновление"
        Work.Repair, Work.RebuildManifest -> "Идёт починка"
        Work.Restart -> "Идёт перезапуск"
        Work.Start -> "Идёт запуск"
        Work.IntoDocker -> "Идёт перенос в Docker"
        Work.OutOfDocker -> "Идёт перенос из Docker"
        Work.Certificate -> "Идёт замена сертификата панели"
        Work.Remove, Work.RemoveWithStore, Work.RemoveLeftovers -> "Идёт удаление"
        Work.Restore -> "Идёт восстановление"
        Work.FixBox -> "Идёт исправление"
        Work.SwgInstall -> "Идёт установка swgPanel"
        Work.SwgUninstall -> "Идёт удаление swgPanel"
        Work.SwgCreate -> "Идёт создание сервера"
        Work.SwgConnect -> "Получаем устройство в панели"
        Work.SwgRestart -> "Идёт перезапуск"
        Work.SwgRemove -> "Идёт удаление"
    }

    /** The work as a line of the notification and of the log: «Установка sqc-3f2a1c». */
    fun named(work: Work, name: String): String = when (work) {
        Work.Create, Work.Resume -> "Установка"
        Work.Connect -> "Чтение настроек"
        Work.Update, Work.UpdateFrom21 -> "Обновление"
        Work.Repair, Work.RebuildManifest -> "Починка"
        Work.Restart -> "Перезапуск"
        Work.Start -> "Запуск"
        Work.IntoDocker -> "Перенос в Docker"
        Work.OutOfDocker -> "Перенос из Docker"
        Work.Certificate -> "Сертификат панели"
        Work.Remove, Work.RemoveWithStore, Work.RemoveLeftovers -> "Удаление"
        Work.Restore -> "Восстановление"
        Work.FixBox -> "Исправление"
        Work.SwgInstall -> "Установка swgPanel"
        Work.SwgUninstall -> "Удаление swgPanel"
        Work.SwgCreate -> "Сервер CSQTT на swgPanel"
        Work.SwgConnect -> "Подключение к"
        Work.SwgRestart -> "Перезапуск"
        Work.SwgRemove -> "Удаление"
    }.let { if (name.isEmpty()) it else "$it $name" }

    /** The result's heading. */
    fun title(end: RunEnd): String = when {
        end.kind == RunEnd.NOT_STARTED -> "Не начато"
        // swg-install's own end: swgPanel is on the box and does not work yet (card p3-create-swg)
        end.kind == "installed-not-working" -> "swgPanel установлена, но пока не работает"
        end.kind == RunEnd.INTERRUPTED -> when (end.request.work) {
            Work.Create, Work.Resume -> "Установка прервана"
            Work.Repair, Work.RebuildManifest -> "Починка прервана"
            Work.IntoDocker, Work.OutOfDocker -> "Перенос прерван"
            Work.SwgInstall -> "Установка прервана"
            Work.SwgUninstall -> "Удаление прервано"
            else -> "Работа на сервере прервана"
        }
        end.kind == RunEnd.LOST -> "Связь с сервером потеряна"
        end.cancelled -> "Отменено"
        end.stopped -> if (end.request.work == Work.SwgUninstall) "Удаление остановлено" else "Установка остановлена"
        !end.ok -> "Не удалось: шаг «${phase(end.step.ifEmpty { "start" }) ?: "Завершение"}»"
        else -> done(end)
    }

    private fun done(end: RunEnd): String {
        val version = end.version.takeIf { it.isNotEmpty() }?.let { " CSQTT $it" }.orEmpty()
        return when (end.request.work) {
            Work.Create, Work.Resume -> "Установлено:$version".removeSuffix(":")
            Work.Connect -> if (end.profileMade) "Профиль «${end.profileName}» создан" else "Профиль «${end.profileName}» обновлён"
            Work.Update, Work.UpdateFrom21 -> "Обновлено:$version".removeSuffix(":")
            Work.Repair, Work.RebuildManifest -> "Починено"
            Work.Restart -> "Перезапущен"
            Work.Start -> "Запущен"
            Work.IntoDocker -> "Перенесён в Docker"
            Work.OutOfDocker -> "Вынесен из Docker"
            Work.Certificate -> if (end.request.cert?.files != null) "Сертификат поставлен" else "Файлы больше не используются"
            Work.Remove, Work.RemoveWithStore, Work.RemoveLeftovers -> "Удалено"
            Work.Restore -> "Восстановлено"
            Work.FixBox -> "Исправлено"
            Work.SwgInstall -> "Установлено: swgPanel" + end.version.takeIf { it.isNotEmpty() }?.let { " $it" }.orEmpty()
            Work.SwgUninstall -> "swgPanel удалена"
            Work.SwgCreate -> "Установлено:$version".removeSuffix(":") + end.instance.takeIf { it.isNotEmpty() }?.let { " · $it" }.orEmpty()
            Work.SwgConnect -> if (end.profileMade) "Профиль «${end.profileName}» создан" else "Профиль «${end.profileName}» обновлён"
            Work.SwgRestart -> if (end.kind == RunEnd.WAITS) "Перезапуск принят панелью, нода его ещё не выполнила" else "Перезапущен"
            Work.SwgRemove -> if (end.kind == RunEnd.WAITS) "Удалён в панели, нода его ещё не убрала" else "Удалено"
        }
    }

    /**
     * A result that waits (§0 item 26, change 3), as «Главная», «Логи» and «Требуется ваше внимание» say it: what went
     * wrong, and under it the VPS [vps] with the step it stopped at — never the work and its unit («Чтение настроек
     * sanity-csqtt-….service»), which read as work still going on.
     */
    fun question(end: RunEnd, vps: String): Pair<String, String> {
        // swgPanel installed: the question is step 2 (card p3-create-swg; CREATE-NEW-PLAN §1.6)
        if (end.ok && end.request.work == Work.SwgInstall) return "swgPanel установлена" to listOfNotNull(vps.ifEmpty { null }, "осталось добавить сервер CSQTT").joinToString(" · ")
        val failed = !end.ok && !end.cancelled && !end.stopped && end.kind != RunEnd.INTERRUPTED && end.kind != RunEnd.LOST
        val step = when {
            failed && end.kind != RunEnd.NOT_STARTED -> phase(end.step.ifEmpty { "start" }) ?: "Завершение"
            !end.ok && end.step.isNotEmpty() -> phase(end.step) ?: end.step
            else -> null
        }
        val what = end.outside?.title?.replaceFirstChar { it.lowercase() } ?: step?.let { "шаг «$it»" }
        return (if (failed) "Не удалось ${verb(end.request.work)}" else title(end)) to listOfNotNull(vps.ifEmpty { null }, what).joinToString(" · ")
    }

    /** The colour of a result that waits: a failure's, or a warning's (cut off, lost, a good end with something to read). */
    fun questionTone(end: RunEnd): Tone =
        if (!end.ok && !end.cancelled && !end.stopped && end.kind != RunEnd.INTERRUPTED && end.kind != RunEnd.LOST) Tone.Danger else Tone.Warn

    private fun verb(work: Work): String = when (work) {
        Work.Create, Work.Resume -> "установить сервер"
        Work.Connect -> "прочитать настройки сервера"
        Work.Update, Work.UpdateFrom21 -> "обновить сервер"
        Work.Repair, Work.RebuildManifest -> "починить сервер"
        Work.Restart -> "перезапустить сервер"
        Work.Start -> "запустить сервер"
        Work.IntoDocker -> "перенести сервер в Docker"
        Work.OutOfDocker -> "вынести сервер из Docker"
        Work.Certificate -> "сменить сертификат панели"
        Work.Remove, Work.RemoveWithStore, Work.RemoveLeftovers -> "удалить сервер"
        Work.Restore -> "восстановить сервер"
        Work.FixBox -> "исправить сервер"
        Work.SwgInstall -> "установить swgPanel"
        Work.SwgUninstall -> "удалить swgPanel"
        Work.SwgCreate -> "создать сервер на swgPanel"
        Work.SwgConnect -> "получить устройство в панели"
        Work.SwgRestart -> "перезапустить сервер"
        Work.SwgRemove -> "удалить сервер"
    }

    /** A good end in a few words, after its VPS's name (§0 item 26, change 2): «Albania: сервер обновлён». */
    fun brief(end: RunEnd): String = if (end.cancelled) "отменено, сервер не изменён" else when (end.request.work) {
        Work.Create, Work.Resume -> "сервер установлен"
        Work.Connect -> "профиль «${end.profileName}» " + if (end.profileMade) "создан" else "обновлён"
        Work.Update, Work.UpdateFrom21 -> "сервер обновлён"
        Work.Repair, Work.RebuildManifest -> "сервер починен"
        Work.Restart -> "сервер перезапущен"
        Work.Start -> "сервер запущен"
        Work.IntoDocker -> "сервер перенесён в Docker"
        Work.OutOfDocker -> "сервер вынесен из Docker"
        Work.Certificate -> "сертификат панели сменился"
        Work.Remove, Work.RemoveWithStore, Work.RemoveLeftovers -> "сервер удалён"
        Work.Restore -> "сервер восстановлен"
        Work.FixBox -> "исправлено"
        Work.SwgInstall -> "swgPanel установлена"
        Work.SwgUninstall -> "swgPanel удалена"
        Work.SwgCreate -> "сервер на swgPanel создан"
        Work.SwgConnect -> "профиль «${end.profileName}» " + if (end.profileMade) "создан" else "обновлён"
        Work.SwgRestart -> if (end.kind == RunEnd.WAITS) "перезапуск принят панелью" else "сервер перезапущен"
        Work.SwgRemove -> if (end.kind == RunEnd.WAITS) "сервер удалён в панели" else "сервер удалён"
    }

    /**
     * The background notice's title (the canvas, F-Notifications): the result itself — «Сервер установлен», «Профиль
     * «Albania» создан». The VPS is the notice's header, named once (card p3-notices-look; the operator, 2026-12-13).
     */
    fun newsTitle(end: RunEnd): String = brief(end).replaceFirstChar { it.uppercase() }

    /** The background notice's line under [done]: a profile the run made, to be connected; else the build and the time. */
    fun newsLine(end: RunEnd): String =
        if (end.profileMade && end.profileName.isNotEmpty()) "Профиль «${end.profileName}» готов: откройте, чтобы подключиться"
        else listOfNotNull(end.version.takeIf { it.isNotEmpty() }?.let { "CSQTT $it" }, took(end.tookMs)).joinToString(" · ")

    /**
     * A read-back drawn in its server's card (§0 item 26, change 1; the canvas, F-ServerConnecting): the settings read, the
     * profile [written], and — for a run that [connects] — the VPN, [vpn] as it stands: waiting while the read-back goes on,
     * at work once the start was asked, done once the tunnel is on.
     */
    fun connectRows(written: RecordWritten?, connects: Boolean, vpn: RowState = RowState.Pending, work: Work = Work.Connect): List<RunStep> = listOfNotNull(
        RunStep(running(work), if (written != null) RowState.Done else RowState.Active),
        if (written == null) RunStep("Профиль на телефоне", RowState.Pending)
        else RunStep("Профиль «${written.name}» " + if (written.made) "создан" else "обновлён", RowState.Done),
        RunStep("Включаем VPN", vpn).takeIf { connects },
    )

    /** What the server is left as after a run that did not end well: the engine's kinds, in words. */
    fun left(end: RunEnd): String? = when {
        end.cancelled -> "Сервер остался таким, каким был до начала."
        end.stopped -> "Начатое осталось на сервере: «Повторить» доделает его."
        end.kind == RunEnd.INTERRUPTED && end.repeats -> "Сервер перезагрузился или работа была остановлена. «Повторить» доделает начатое."
        end.kind == RunEnd.LOST && end.repeats ->
            "Подключитесь снова, чтобы увидеть, чем закончилась работа. Если сервер перезагрузился, она прервалась, и её можно будет повторить."
        // a server made through a panel runs nothing on the box by itself: the panel holds what was made (the review's O1, O7)
        // («Подключиться» makes nothing: it asks this phone's device of a server that exists — the verify's V-owner-6)
        end.request.work == Work.SwgConnect && end.kind == RunEnd.LOST -> "Подключитесь снова: приложение доведёт дело до конца."
        end.request.work == Work.SwgConnect && end.kind.startsWith("failed") -> null
        end.request.work == Work.SwgRestart && end.kind == RunEnd.LOST ->
            "Сервер мог уже перезапуститься: «Проверить сервер» покажет, работает ли он. «Подключиться снова» перезапустит его ещё раз."
        end.request.work == Work.SwgRemove && end.kind == RunEnd.LOST ->
            "Сервер мог уже удалиться: «Проверить сервер» покажет, есть ли он. «Подключиться снова» доведёт удаление до конца."
        end.request.work == Work.SwgCreate && end.kind == RunEnd.LOST -> "Сервер создаётся через панель. Подключитесь снова: приложение доведёт дело до конца."
        end.request.work == Work.SwgCreate && end.kind.startsWith("failed") -> "Сервер остался в панели: «Повторить» доведёт дело до конца, или удалите его в панели."
        end.kind == RunEnd.NOT_STARTED -> "На сервере ничего не изменено."
        end.kind == "failed-cleaned" -> "Всё, что успело появиться на сервере, убрано: он такой же, как до начала."
        // (run.sh's `create` rolls back only a move cut off before whose new server does not serve — mv_settle: the stock
        // install is back as it was, started again only if it ran when the move stopped it (a «Починить» move takes a stopped
        // one), and ours is kept as a store; an update's way back is to the build before, §0 item 26c's b4)
        end.kind == "failed-rolled-back" && end.action == "create" -> "Прежняя установка CSQTT возвращена такой, какой была до переноса; база нового сервера сохранена."
        end.kind == "failed-rolled-back" && end.action == "restart" -> "Выбранный сервер не заработал. Остальные возвращены такими, какими были."
        end.kind == "failed-rolled-back" && end.action == "convert" -> "Сервер работает как прежде, его база не тронута."
        end.kind == "failed-rolled-back" -> "Сервер возвращён к прежней сборке, его база не тронута."
        end.kind == "failed-not-rolled-back" -> "Вернуть сервер к прежнему состоянию не удалось: посмотрите «Журнал» и проверьте сервер снова."
        end.kind == RunEnd.INTERRUPTED && end.resumable ->
            "Сервер перезагрузился или работа была остановлена. «Продолжить» уберёт то, что она оставила, и доведёт её до конца."
        end.kind == RunEnd.INTERRUPTED && (end.request.work == Work.IntoDocker || end.request.work == Work.OutOfDocker) ->
            "Сервер сам вернётся к прежнему виду или закончит перенос. Проверьте его снова через минуту."
        end.kind == RunEnd.INTERRUPTED -> "Сервер перезагрузился или работа была остановлена. Проверьте сервер: список покажет, что на нём сейчас."
        end.kind == RunEnd.LOST -> "Работа на сервере идёт и без телефона. Подключитесь снова, чтобы увидеть, чем она закончилась."
        else -> null
    }

    /**
     * [parts] as one paragraph: the non-empty ones, each ended as a sentence — a cause the app says with no final period
     * («…подробности в «Логах»») gets one, so the next does not run into it (§0 item 26c's b5).
     */
    fun sentences(parts: List<String?>): String = parts.mapNotNull { it?.trim()?.takeIf(String::isNotEmpty) }
        .joinToString(" ") { if (it.last() in ".!?…") it else "$it." }

    /** The profile's line of a result that wrote one. */
    fun profile(end: RunEnd): String? = when {
        end.profileName.isEmpty() || end.request.work == Work.Connect || end.request.work == Work.SwgConnect -> null
        end.profileMade -> "Профиль «${end.profileName}» создан: адрес, порт и пароль подключения прочитаны с сервера"
        else -> "Профиль «${end.profileName}» обновлён с сервера"
    }

    /**
     * The cause a result card shows (§0 item 26c): the app's own Russian, never the engine's words, which go to «Скопировать
     * отчёт» alone. A run's cause (run.sh's) through [RunCauses], or [RunCauses.SERVER_FAILED] where no row knows it; one of
     * the app's own kinds as it is: the app's sentence. "" for none, and for the user's own «Отменить».
     */
    fun shownCause(end: RunEnd): String = when {
        end.cause.isBlank() || end.cancelled || end.stopped -> ""
        end.kind == RunEnd.NOT_STARTED || end.kind == RunEnd.INTERRUPTED || end.kind == RunEnd.LOST -> end.cause
        // (the table first: a certificate's refusal is run.sh's prefix and the server's own Russian; then the app's own words, a
        // server made through a panel: DeployOwner.swgCreate, as they are, the review's O7)
        else -> RunCauses.say(end.cause) ?: if (RunCauses.russian(end.cause)) end.cause else RunCauses.SERVER_FAILED
    }

    /** «2 мин 10 с». */
    fun took(ms: Long): String = (ms / 1000).let { s -> if (s >= 60) "${s / 60} мин ${s % 60} с" else "$s с" }

    /** «Скопировать отчёт»: what happened, with the run's steps and its lines, for whoever is asked for help. */
    fun report(end: RunEnd, vps: String, appVersion: String): String = buildString {
        appendLine("CSQTT $appVersion · ${named(end.request.work, end.name)} · $vps")
        appendLine("Итог: ${end.kind}" + (if (end.step.isNotEmpty()) " · шаг ${end.step}" else "") + (if (end.runId.isNotEmpty()) " · ${end.runId}" else ""))
        if (end.cause.isNotEmpty()) appendLine("Причина: ${end.cause}")
        if (end.detail.isNotEmpty()) appendLine("Подробно: ${end.detail}")
        end.outside?.let { appendLine("${it.title}: ${it.text}") }
        end.notes.forEach { appendLine(it) }
        if (end.steps.isNotEmpty()) appendLine()
        end.steps.forEach { appendLine("${mark(it.state)} ${it.title}" + (it.fact?.let { fact -> " — $fact" } ?: "")) }
        if (end.log.isNotEmpty()) appendLine()
        end.log.forEach { appendLine(it) }
    }.trimEnd()

    private fun mark(state: RowState) = when (state) {
        RowState.Done -> "✓"
        RowState.Failed -> "✗"
        RowState.Active -> "…"
        RowState.Pending -> "·"
    }
}

/** The user's own «Отменить»: run.sh ends such a run as failed-cleaned with this cause. */
internal val RunEnd.cancelled: Boolean get() = kind == "failed-cleaned" && cause == "cancelled"

/** The user's own «Остановить» of swgPanel's silent installer: what it had made stays on the server. */
internal val RunEnd.stopped: Boolean get() = cause == "swgPanel's installer was stopped as asked" || cause == "swgPanel's uninstaller was stopped as asked"

/** A swgPanel install or removal: cut off or stopped, it is asked again and goes over what it left. */
internal val RunEnd.repeats: Boolean get() = request.work == Work.SwgInstall || request.work == Work.SwgUninstall

/**
 * A good end, said once and gone (§0 item 26, change 2; R2): it ended well — or by the user's own «Отменить» — with no
 * note the user must read ([heed]: «Сертификат Let's Encrypt не запрошен», «профиль не записан»; «Сертификат … получен»
 * is none), nothing that did not answer from outside, and the list read again ([listed]). Anything else stands on «Сервер» as its card.
 */
internal fun RunEnd.saidOnce(heed: Boolean, listed: Boolean): Boolean = (ok || cancelled) && !heed && outside == null && listed

/**
 * What is asked before a run: [will] and [unchanged] are the engine's «Будет» and «Не изменится»; [warning] what is
 * lost; [lead] a removal's first sentence — what happens to those connected; [facts] its list of what goes (false)
 * and what stays (true), where the sentence does not say it; [phrase] what is typed to confirm the loss of a clients' base;
 * [profiles] the profiles on that server — «Удалить также» offers them, never ticked from the start (the operator, 2027-01-01);
 * [withBase] the same removal with the clients' base, its checkbox there where the engine can do both in one run. [onServer]: the profiles on the installation, whatever the work — «Приостановить
 * туннель» is offered while the tunnel runs on one of them (P3 B4b-2).
 */
internal class Confirmation(
    val request: RunRequest,
    val title: String,
    val subtitle: String?,
    val will: List<String>,
    val unchanged: List<String>,
    val warning: String?,
    val lead: String?,
    val facts: List<Pair<Boolean, String>>,
    val phrase: String?,
    val profiles: List<ServerProfile>,
    val button: String,
    val danger: Boolean,
    val onServer: List<ServerProfile> = emptyList(),
    /** «Будет»'s first lines, in the warning colour: what the run turns on that cuts someone off ([ProtectionLines]). */
    val warn: List<String> = emptyList(),
    val withBase: Confirmation? = null,
)

/**
 * Card p3-server-panel-fixes (the operator, 2026-12-13: «Upon update in "what will change" — mention both in orange»;
 * 2026-12-15: no product named — «things are changing»): the two protections a server of this build keeps on unless its
 * owner switches them off, said where a run puts this build on a server that did not keep them — an update's «Будет»
 * (orange) and a new server's (plain).
 */
internal object ProtectionLines {
    const val LOCK_ON = "Защита от сканеров включится: старые приложения не подключатся по DTLS."
    const val WRAP_OFF = "WRAP выключится: подключиться можно будет только по DTLS."
    val create = listOf(
        "Защита от сканеров будет включена: старые приложения не подключатся по DTLS.",
        "WRAP будет выключен: подключиться можно только по DTLS.",
    )

    /** A create's from a copy: what its server let in, the new one lets in too. */
    fun from(copy: ServerCopy): List<String> = listOfNotNull(create[0].takeUnless { copy.lockOff }, create[1].takeUnless { copy.wrapOn })

    /** An update's, a repair's or a restore's: what the build it replaces (or the store it brings back) did not keep. */
    fun of(build: com.csqtt.deploy.inspect.Build?): List<String> = listOfNotNull(
        LOCK_ON.takeUnless { build?.scannerLock == true },
        WRAP_OFF.takeUnless { build?.dtlsOnly == true },
    )
}

internal object Confirmations {
    /** «Исправить» a problem of the box, with what the repair does. Null where the engine has no repair for it. */
    fun fix(box: ServerBox, code: String): Confirmation? {
        val problem = box.classification.problems.firstOrNull { it.code == code } ?: return null
        val fix = BoxRepair.plan(problem, box.inventory.dockerStopped) ?: return null
        return Confirmation(
            RunRequest(Work.FixBox, code), "Исправить", problem.subject, fix.will, emptyList(), null, null, emptyList(), null, emptyList(), "Исправить", danger = false,
        )
    }

    /**
     * The question of [action] on the installation [view] shows. [seed] draws the instance a move becomes, and goes
     * into the request so that the run makes that one. Null for an action that asks nothing first (it changes
     * nothing) or that the installation is not offered.
     */
    fun of(box: ServerBox, view: InstanceView, action: Action, seed: Long, vpsHost: String): Confirmation? {
        val work = Work.of(action) ?: return null
        val entry = view.entry
        val offer = entry.offers.firstOrNull { it.action == action } ?: return null
        val install = entry.installation
        val plan = try {
            Proposer.offerPlan(entry, offer, box.classification, box.inventory, box.carried, Random(seed))
        } catch (_: ProposalRefused) {
            return null
        }
        val ours = install.owner == Owner.OURS
        val move = plan.proposal != null
        val installed = install.build?.version?.takeIf { it.isNotBlank() }
        val shown = InstanceViews.shownAction(offer, box.carried)
        // a profile dials a port: of two servers on it, it is the one that runs the phone is on
        // (a removal takes the profile of this one alone; any other run may stop the one the phone is on)
        val mine = if (work.removes && install.state != InstallState.RUNNING && box.entries.any { it.installation !== install && it.installation.state == InstallState.RUNNING &&
                it.installation.claims.udpPort == install.claims.udpPort }) emptyList()
            else if (work.removes) view.profiles else (view.profiles + view.beside).distinct()
        val request = RunRequest(work, install.name, seed, profile = view.recordProfile?.index, tunnelProfiles = mine.map { it.index },
            aside = Contest.rivals(install, box.classification).map { it.name })
        val docker = dockerLines(box, work, install)
        val host = (if (move) plan.proposal?.let { CreateRun.hostChanges(box.preflight, it.copy(docker = docker.isNotEmpty())) }.orEmpty() else emptyList()) + docker
        if (!work.removes) {
            // the runs that put this build on the server: what it turns on that the old one did not keep
            val puts = work == Work.Update || work == Work.UpdateFrom21 || work == Work.Repair || work == Work.Restore
            return Confirmation(
                request, shown.text + (if (work == Work.IntoDocker || work == Work.OutOfDocker) ": " else " ") + install.label,
                under(install, if (move || work == Work.Update) installed?.let { "$it → ${box.carried}" } else null),
                plan.will + host + listOfNotNull(if (puts) DeployPlans.coreWill(box.carried) else null), if (plan.unchanged.isEmpty() && box.entries.size > 1) emptyList() else unchanged(plan.unchanged), offer.warning, null, emptyList(), null, emptyList(), shown.text, danger = false,
                onServer = mine, warn = if (puts) ProtectionLines.of(install.build) else emptyList(),
            )
        }
        // a removal is one sentence and what may go too (the operator, 2027-01-01): beside them only what stays unasked — a base
        // that no run of this installation takes, and what the engine says it leaves (ports it cannot find by name, shared rules)
        val withBase = if (work == Work.Remove) of(box, view, Action.REMOVE_WITH_STORE, seed, vpsHost) else null
        val stays = if (ours) plan.will.drop(1) else plan.will.filter { it.startsWith("Останется") || "останется (" in it }
        val facts = listOfNotNull("База клиентов останется на сервере".takeIf { work == Work.Remove && withBase == null && install.stores.isNotEmpty() }) + stays
        // a server that serves is cut from under its clients
        val serves = install.state == InstallState.RUNNING || install.state == InstallState.CRASH_LOOPING
        val lead = when {
            serves -> "Сервер на $vpsHost остановится, все подключённые отключатся."
            work == Work.RemoveLeftovers -> "Всё, что осталось от сервера на $vpsHost, удалится."
            else -> "Сервер на $vpsHost удалится."
        }
        return Confirmation(
            // (called and told apart as its card is: two servers may have one name)
            request, "Удалить ${if (view.ownTitle.isEmpty()) view.title else "«${view.title}»"}?", view.sub.ifEmpty { null }, emptyList(), emptyList(),
            offer.warning, lead, facts.map { true to it }, plan.confirm, mine, button = "Удалить", danger = true,
            onServer = mine, withBase = withBase,
        )
    }

    /** The line under a question's title: a named server's own service (two may be called the same), and [version]. */
    private fun under(install: Installation, version: String?): String? =
        listOfNotNull(install.name.takeIf { install.title.isNotEmpty() }, version).joinToString(" · ").ifEmpty { null }

    /** «Перезапустить» of a server of a swgPanel node (card p3-swg-actions), in a standalone restart's words; [title]: its name, "" for none. */
    fun swgRestart(iface: String, mine: List<ServerProfile>, title: String = "") = Confirmation(
        RunRequest(Work.SwgRestart, iface, tunnelProfiles = mine.map { it.index }), "Перезапустить ${shownName(title, iface)}", iface.takeIf { title.isNotEmpty() },
        listOf("${shownName(title, iface)} будет перезапущен: клиенты переподключатся"), listOf("Настройки сервера, пользователи и их ссылки."), null, null, emptyList(), null,
        emptyList(), "Перезапустить", danger = false, onServer = mine,
    )

    /**
     * «Удалить» of one: [devices] lose it, as the panel counts them when the question opens (null: not read yet). A device that
     * is on another server too keeps that one, and the panel keeps the users (API.md).
     */
    fun swgRemove(iface: String, devices: Int?, mine: List<ServerProfile>, title: String = ""): Confirmation {
        val some = devices != null && devices > 0
        return Confirmation(
            RunRequest(Work.SwgRemove, iface, tunnelProfiles = mine.map { it.index }), "Удалить ${shownName(title, iface)}?", iface.takeIf { title.isNotEmpty() }, emptyList(), emptyList(), null,
            when {
                devices == null -> null
                some -> "Этот сервер ${ServerTexts.plural(devices, "потеряет", "потеряют", "потеряют")} $devices " +
                    "${ServerTexts.plural(devices, "устройство", "устройства", "устройств")}: все, кто подключён через него, отключатся. Вернуть сервер будет нельзя."
                else -> "На сервере нет устройств. Вернуть его будет нельзя."
            },
            listOfNotNull(
                if (some) false to "Тем, у кого нет другого сервера, понадобится новая ссылка" else null,
                if (some) true to "Устройства, у которых есть другой сервер, останутся на нём" else null,
                true to "Пользователи останутся в панели",
            ),
            null, mine, button = "Удалить", danger = true, onServer = mine,
        )
    }

    private fun unchanged(lines: List<String>): List<String> = lines.ifEmpty { listOf("Других серверов CSQTT на этом VPS нет.") }

    /**
     * What Docker mode changes, for a run that takes its root filesystem — as DeployPlans decides it (an update, a
     * repair, a restore of ours in Docker; a stock Docker install moved where the box allows Docker) — in deploy-cli's
     * words (the review's F8). Empty for any other run.
     */
    private fun dockerLines(box: ServerBox, work: Work, install: com.csqtt.deploy.inspect.Installation): List<String> {
        val ours = install.owner == Owner.OURS
        val takes = when (work) {
            Work.Update, Work.UpdateFrom21, Work.Repair ->
                if (ours) UpdateRun.inDocker(install) else MoveRun.inDocker(install) && DockerMode.refusal(box.preflight) == null
            Work.Restore -> UpdateRun.inDocker(install)
            Work.IntoDocker -> true
            else -> false
        }
        if (!takes) return emptyList()
        val pin = Rootfs.archOf(box.preflight.facts("arch")["machine"])?.let { Rootfs.pin(it) } ?: return emptyList()
        val source = DockerMode.source(pin, Rootfs.url(box.carried.toString(), pin), box.preflight, box.inventory, copy = null)
        // an update or a repair of ours builds its image again and changes nothing of the host (run.sh's action_update,
        // and deploy-cli says nothing more): only that line; a move and a restore prepare the host as a create does
        // (the verify's N2)
        val host = DockerMode.hostChanges(box.preflight).let { lines ->
            if (ours && work != Work.Restore && work != Work.IntoDocker) lines.filter { it.startsWith("Соберёт образ") } else lines
        }
        return host + listOfNotNull(source?.let { DockerMode.sourceWill(RootfsChoice(pin, it)) })
    }
}

/**
 * The notification «Требуется ваше внимание» (the operator, 2026-12-02): the questions of «Сервер» that stand for a VPS
 * whose list is not on the screen — the app behind another, another tab, another VPS. [onScreen]: the VPS whose
 * lists the user is looking at.
 */
internal fun attentionFor(questions: List<Question>, onScreen: Set<Int>): List<Question> =
    questions.filter { it.place == QuestionPlace.Server && DeployOwner.vpsOf(it).let { vps -> vps != null && vps !in onScreen } }

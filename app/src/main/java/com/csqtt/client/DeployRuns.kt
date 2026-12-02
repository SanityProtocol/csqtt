package com.csqtt.client

import com.csqtt.deploy.inspect.InstallState
import com.csqtt.deploy.inspect.Owner
import com.csqtt.deploy.plan.Action
import com.csqtt.deploy.plan.Proposal
import com.csqtt.deploy.plan.ProposalRefused
import com.csqtt.deploy.plan.Proposer
import com.csqtt.deploy.run.BoxRepair
import com.csqtt.deploy.run.Core
import com.csqtt.deploy.run.CreateRun
import com.csqtt.deploy.run.Credentials
import com.csqtt.deploy.run.DockerMode
import com.csqtt.deploy.run.ForeignRemoval
import com.csqtt.deploy.run.LeRun
import com.csqtt.deploy.run.Maintenance
import com.csqtt.deploy.run.MoveRun
import com.csqtt.deploy.run.Rootfs
import com.csqtt.deploy.run.RootfsChoice
import com.csqtt.deploy.run.RunInfo
import com.csqtt.deploy.run.RunPlan
import com.csqtt.deploy.run.RunResult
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
    Repair(Action.REPAIR),
    RebuildManifest(Action.REBUILD_MANIFEST),
    Remove(Action.REMOVE),
    RemoveWithStore(Action.REMOVE_WITH_STORE),
    Restore(Action.RESTORE),
    RemoveLeftovers(Action.REMOVE_LEFTOVERS),

    /** «Исправить» a problem of the box itself: [RunRequest.target] is its code. */
    FixBox(null),

    /** «Продолжить» a create or a move that a reboot or a kill cut off: [RunRequest.resumeOf] is its run. */
    Resume(null);

    val removes: Boolean get() = this == Remove || this == RemoveWithStore || this == RemoveLeftovers

    /** Nothing runs on the server: its connection is read, no more. */
    val readsOnly: Boolean get() = this == Connect

    companion object {
        fun of(action: Action): Work? = entries.firstOrNull { it.action == action }
    }
}

/**
 * One thing asked of a VPS, as the confirmation showed it. [target] names the installation in the list (for
 * [Work.FixBox] the problem's code); [seed] is the draw of the instance a move
 * becomes, so the run makes the one the confirmation named; [profile] is the profile the read-back is written into
 * (null: a new one); [dropProfiles] are the profiles «Удалить и профили» takes when the removal ends well. No secret.
 */
internal data class RunRequest(
    val work: Work,
    val target: String = "",
    val seed: Long = 0,
    val profile: Int? = null,
    val dropProfiles: List<Int> = emptyList(),
    val resumeOf: String = "",
)

/** Why nothing was started: said on the result as it is, with «На сервере ничего не изменено». */
internal class PlanRefused(val reason: String) : Exception(reason)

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
)

/** A run the box lists as cut off, with the plan it kept: what «Продолжить» runs again. */
internal class CutRun(val info: RunInfo?, val keptPlan: String?)

/**
 * deploy-cli's drive path (Main.kt: create, update, move, maintain, repairBox, removeForeign), as a function: from the
 * box as a fresh inspection found it, the run a request becomes — or why none does. Every refusal deploy-cli makes
 * before it starts anything is made here.
 */
internal object DeployPlans {
    private const val CHANGED = "Сервер изменился с последней проверки"

    /** The hosts the inspection before a run must try: the release's, where a run may fetch Docker's root filesystem. */
    fun reach(work: Work): List<String> =
        if (work in setOf(Work.Update, Work.UpdateFrom21, Work.Repair, Work.Restore, Work.Resume)) listOf(Rootfs.HOST) else emptyList()

    fun of(
        request: RunRequest,
        box: ServerBox,
        sshHost: String,
        core: (arch: String) -> Core?,
        cut: CutRun? = null,
        credentials: () -> Credentials = { Credentials.generate() },
    ): Planned {
        fun refuse(reason: String): Nothing = throw PlanRefused(reason)
        fun theCore(): Core {
            val machine = box.preflight.facts("arch")["machine"]
            return Rootfs.archOf(machine)?.let(core) ?: refuse("В этой сборке приложения нет сервера для архитектуры ${machine.ifEmpty { "этого VPS" }}")
        }
        // (an update, a repair, a move, a restore: only the disk and the run directory stop one, as deploy-cli's coreRunStopped)
        fun coreStops() = box.coreStops.firstOrNull()?.let { refuse(ServerTexts.stop(it).fact) }
        fun rootfs(using: Core): RootfsChoice {
            val machine = box.preflight.facts("arch")["machine"]
            val pin = Rootfs.archOf(machine)?.let { Rootfs.pin(it) } ?: refuse("Docker: для архитектуры $machine нет образа")
            // the phone carries no copy of the root filesystem: the box has the image, or fetches it from the release
            return DockerMode.source(pin, Rootfs.url(using.version, pin), box.preflight, box.inventory, copy = null)?.let { RootfsChoice(pin, it) }
                ?: refuse("Docker: образ сервера собрать не из чего — ${Rootfs.HOST} с сервера недоступен")
        }
        when (request.work) {
            Work.Create -> {
                box.stops.firstOrNull()?.let { refuse(ServerTexts.stop(it).fact) }
                val proposal = box.draft ?: refuse(box.noDraft ?: "$CHANGED: новый сервер на него не поставить")
                Proposer.problems(proposal, box.classification, box.inventory).firstOrNull()
                    ?.let { refuse("$CHANGED: ${fieldName(it.field)} — ${it.reason}. Проверьте сервер снова") }
                val own = CreateRun.publicAddress(box.preflight, sshHost)
                val using = theCore()
                return Planned(CreateRun.plan(proposal, own, using, credentials()), proposal.id, certificate = true, fresh = true, name = proposal.instance, version = using.version)
            }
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
                val choice = if (proposal.docker) rootfs(using) else null
                // a move's own plan again (its stock objects are in it); a create's from its proposal and its two addresses
                val plan = MoveRun.resumePlan(kept, info.id, using, credentials(), choice) ?: CreateRun.addressesOfKeptPlan(text).let { (connect, panel) ->
                    CreateRun.plan(proposal, connect.ifEmpty { CreateRun.publicAddress(box.preflight, sshHost) }, using, credentials(), info.id, choice,
                        panelHost = panel.ifEmpty { CreateRun.publicAddress(box.preflight, sshHost) })
                }
                return Planned(plan, proposal.id, certificate = true, fresh = true, name = proposal.instance, version = using.version)
            }
            else -> {}
        }
        val entry = box.entries.firstOrNull { it.installation.name == request.target } ?: refuse("$CHANGED: ${request.target} на нём больше нет")
        val install = entry.installation
        val offer = entry.offers.firstOrNull { it.action == request.work.action }
            ?: refuse("$CHANGED: для ${install.name} это действие больше не предлагается" + (entry.note?.let { " ($it)" } ?: ""))
        val ours = install.owner == Owner.OURS
        fun id(): String = runCatching { Maintenance.idOf(install) }.getOrNull() ?: refuse("${install.name} — не наш сервер")
        return when (request.work) {
            Work.Connect -> Planned(null, id(), certificate = false, fresh = false, name = install.name)
            Work.Update, Work.Repair, Work.UpdateFrom21 -> {
                coreStops()
                val using = theCore()
                if (ours) {
                    val choice = if (UpdateRun.inDocker(install)) rootfs(using) else null
                    Planned(UpdateRun.plan(install, box.inventory, using, choice), id(), certificate = false, fresh = true, name = install.name, version = using.version)
                } else {
                    // a stock install moves into our layout: the instance the confirmation named, drawn again by its seed
                    val proposal = try {
                        Proposer.offerPlan(entry, offer, box.classification, box.inventory, box.carried, Random(request.seed)).proposal
                    } catch (refused: ProposalRefused) {
                        refuse("Перенос невозможен: ${refused.reason}")
                    } ?: refuse("${install.name} перенести нельзя")
                    // a stock Docker install goes into our Docker mode where the box allows one, else into a unit
                    val choice = if (MoveRun.inDocker(install) && DockerMode.refusal(box.preflight) == null) rootfs(using) else null
                    val plan = MoveRun.plan(install, box.classification, box.inventory, proposal, CreateRun.publicAddress(box.preflight, sshHost), using, credentials(), choice)
                        ?: refuse("${install.name} перенести нельзя")
                    Planned(plan, proposal.id, certificate = true, fresh = true, name = install.name, version = using.version)
                }
            }
            Work.Restart, Work.Start -> Planned(Maintenance.restart(install), id(), certificate = false, fresh = false, name = install.name)
            Work.RebuildManifest -> Planned(Maintenance.rebuildManifest(install), null, certificate = false, fresh = false, name = install.name)
            Work.Remove, Work.RemoveWithStore, Work.RemoveLeftovers -> {
                // what is left of ours goes whole, as «Удалить вместе с базой» does: there is no server to keep a store for
                val purge = request.work != Work.Remove
                val plan = if (ours) Maintenance.remove(install, purge) else {
                    val listing = ForeignRemoval.listing(install, box.classification, box.inventory, purge) ?: refuse("${install.name}: такую установку удалять не умеем")
                    ForeignRemoval.plan(install, box.inventory, listing)
                }
                Planned(plan, null, certificate = false, fresh = false, name = install.name)
            }
            Work.Restore -> {
                coreStops()
                val using = theCore()
                val choice = if (UpdateRun.inDocker(install)) {
                    DockerMode.refusal(box.preflight)?.let { refuse("Docker: $it") }
                    rootfs(using)
                } else null
                Planned(Maintenance.restore(install, using, choice), id(), certificate = true, fresh = true, name = install.name, version = using.version)
            }
            // (answered above, before an installation is looked for)
            Work.Create, Work.FixBox, Work.Resume -> refuse("Это действие здесь не запускается")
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
 * (the run goes on there all the same).
 */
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
    /** The server's work is over; the app's own last steps go on. */
    val over: Boolean = false,
) {
    /** The engine cannot stop a run inside its switch (run.sh: «the run finishes or undoes itself»), nor one that ended. */
    val cancellable: Boolean get() = !cancelling && !over && phase != "switch"

    /** The step that turns is done, and [title] turns after it. */
    fun step(title: String, fact: String? = null): RunProgress =
        copy(steps = steps.map { if (it.state == RowState.Active) it.copy(state = RowState.Done) else it } + RunStep(title, RowState.Active, fact))

    /** The step that turns ends as [state], with [fact] where one is given. */
    fun end(state: RowState, fact: String? = null): RunProgress =
        copy(steps = steps.map { if (it.state == RowState.Active) it.copy(state = state, fact = fact ?: it.fact) else it })

    fun line(text: String): RunProgress = copy(log = (log + text).takeLast(RunTexts.LOG_LINES))
}

/**
 * What a run ended in. [kind] is the engine's result kind — ok, failed-cleaned, failed-rolled-back,
 * failed-not-rolled-back — or one of the app's own: [NOT_STARTED] (nothing was started: a refusal, a sign-in that
 * failed), [INTERRUPTED] (the run's unit ended with no result: a reboot, a kill), [LOST] (the link was lost and the
 * run may still go on). [step] and [cause] are the engine's own words. [outside]: why the server does not answer from
 * outside, null when it does or was not asked. [instance]: the instance that was read back (for «Проверить снова»).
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
    val outside: String? = null,
    val notes: List<String> = emptyList(),
    val instance: String = "",
    val version: String = "",
    val runId: String = "",
    val steps: List<RunStep> = emptyList(),
    val log: List<String> = emptyList(),
    /** A cut-off run that «Продолжить» can take up: a create or a move (run.sh's `create`), no other. */
    val resumable: Boolean = false,
) {
    val ok: Boolean get() = kind.startsWith("ok")

    companion object {
        const val NOT_STARTED = "not-started"
        const val INTERRUPTED = "interrupted"
        const val LOST = "lost"

        fun of(request: RunRequest, name: String, result: RunResult, tookMs: Long) = RunEnd(request, name, result.kind, result.step, result.cause, tookMs)
    }
}

/**
 * What the app keeps of a run beside the engine's own state file, in `files/deploy/<vps>.run`: who asked what
 * ([request]), where the chain stands ([runId] of the run on the box now, [stage]), what follows it, and at its end
 * what it ended in with the box as it was inspected right after — so the result, and the list under it, are there
 * again after the process died. [closed]: the result was read and put away; the list stays, and asks nothing.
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
) {
    fun encode(): String = JSONObject()
        .put("request", request.json()).put("name", name).put("started", startedAtMs).put("run", runId).put("stage", stage)
        .put("read_back", readBack).put("certificate", certificate).put("fresh", fresh).put("version", version).put("action", action)
        .put("report", report).put("checked_at", checkedAt).put("closed", closed)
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
            )
        }.getOrNull()

        private fun RunRequest.json() = JSONObject().put("work", work.name).put("target", target).put("seed", seed)
            .put("profile", profile ?: -1).put("drop", JSONArray(dropProfiles)).put("resume_of", resumeOf)

        private fun request(o: JSONObject) = RunRequest(
            Work.valueOf(o.getString("work")), o.optString("target"), o.optLong("seed"), o.optInt("profile", -1).takeIf { it >= 0 },
            o.optJSONArray("drop").ints(), o.optString("resume_of"),
        )

        private fun JSONArray?.ints(): List<Int> = if (this == null) emptyList() else (0 until length()).map { getInt(it) }
        private fun JSONArray?.strings(): List<String> = if (this == null) emptyList() else (0 until length()).map { getString(it) }

        private fun RunEnd.json() = JSONObject()
            .put("kind", kind).put("step", step).put("cause", cause).put("took", tookMs).put("profile", profile ?: -1)
            .put("profile_name", profileName).put("profile_made", profileMade).put("instance", instance).put("version", version).put("run", runId)
            .put("notes", JSONArray(notes)).put("log", JSONArray(log)).put("resumable", resumable)
            .put("steps", JSONArray(steps.map { JSONObject().put("title", it.title).put("state", it.state.name).put("fact", it.fact ?: JSONObject.NULL) }))
            .apply { outside?.let { put("outside", it) } }

        private fun end(o: JSONObject, request: RunRequest, name: String) = RunEnd(
            request, name, o.getString("kind"), o.optString("step"), o.optString("cause"), o.optLong("took"), o.optInt("profile", -1).takeIf { it >= 0 },
            o.optString("profile_name"), o.optBoolean("profile_made"), if (o.has("outside")) o.getString("outside") else null,
            o.optJSONArray("notes").strings(), o.optString("instance"), o.optString("version"), o.optString("run"),
            o.optJSONArray("steps").let { steps ->
                if (steps == null) emptyList() else (0 until steps.length()).map { at ->
                    steps.getJSONObject(at).let { RunStep(it.getString("title"), RowState.valueOf(it.getString("state")), if (it.isNull("fact")) null else it.getString("fact")) }
                }
            },
            o.optJSONArray("log").strings(), o.optBoolean("resumable"),
        )
    }
}

/** The words of a run's card and of its result. */
internal object RunTexts {
    /** How many of a run's lines its card keeps: what «Журнал установки» shows and «Скопировать отчёт» carries. */
    const val LOG_LINES = 200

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

    private val PHASES = mapOf(
        "start" to "Запуск на сервере",
        "recheck" to "Проверка плана на сервере",
        "recover" to "Разбор прерванной установки",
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

    /** What a run waits for, as run.sh's heartbeat names it. */
    fun waiting(what: String): String = when (what) {
        "the package lock" -> "другая установка пакетов на сервере"
        "the package manager" -> "установка пакетов"
        else -> what
    }

    /** The card's heading while the work goes on. */
    fun running(work: Work): String = when (work) {
        Work.Create, Work.Resume -> "Идёт установка"
        Work.Connect -> "Читаем настройки с сервера"
        Work.Update, Work.UpdateFrom21 -> "Идёт обновление"
        Work.Repair, Work.RebuildManifest -> "Идёт починка"
        Work.Restart -> "Идёт перезапуск"
        Work.Start -> "Идёт запуск"
        Work.Remove, Work.RemoveWithStore, Work.RemoveLeftovers -> "Идёт удаление"
        Work.Restore -> "Идёт восстановление"
        Work.FixBox -> "Идёт исправление"
    }

    /** The work as a line of the notification and of the log: «Установка sqc-3f2a1c». */
    fun named(work: Work, name: String): String = when (work) {
        Work.Create, Work.Resume -> "Установка"
        Work.Connect -> "Чтение настроек"
        Work.Update, Work.UpdateFrom21 -> "Обновление"
        Work.Repair, Work.RebuildManifest -> "Починка"
        Work.Restart -> "Перезапуск"
        Work.Start -> "Запуск"
        Work.Remove, Work.RemoveWithStore, Work.RemoveLeftovers -> "Удаление"
        Work.Restore -> "Восстановление"
        Work.FixBox -> "Исправление"
    }.let { if (name.isEmpty()) it else "$it $name" }

    /** The result's heading. */
    fun title(end: RunEnd): String = when {
        end.kind == RunEnd.NOT_STARTED -> "Не начато"
        end.kind == RunEnd.INTERRUPTED -> when (end.request.work) {
            Work.Create, Work.Resume -> "Установка прервана"
            Work.Repair, Work.RebuildManifest -> "Починка прервана"
            else -> "Работа на сервере прервана"
        }
        end.kind == RunEnd.LOST -> "Связь с сервером потеряна"
        end.cancelled -> "Отменено"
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
            Work.Remove, Work.RemoveWithStore, Work.RemoveLeftovers -> "Удалено"
            Work.Restore -> "Восстановлено"
            Work.FixBox -> "Исправлено"
        }
    }

    /** What the server is left as after a run that did not end well: the engine's kinds, in words. */
    fun left(end: RunEnd): String? = when {
        end.cancelled -> "Сервер остался таким, каким был до начала."
        end.kind == RunEnd.NOT_STARTED -> "На сервере ничего не изменено."
        end.kind == "failed-cleaned" -> "Всё, что успело появиться на сервере, убрано: он такой же, как до начала."
        end.kind == "failed-rolled-back" -> "Сервер возвращён к прежней сборке, его база не тронута."
        end.kind == "failed-not-rolled-back" -> "Вернуть сервер к прежнему состоянию не удалось: посмотрите «Журнал» и проверьте сервер снова."
        end.kind == RunEnd.INTERRUPTED && end.resumable ->
            "Сервер перезагрузился или работа была остановлена. «Продолжить» уберёт то, что она оставила, и доведёт её до конца."
        end.kind == RunEnd.INTERRUPTED -> "Сервер перезагрузился или работа была остановлена. Проверьте сервер: список покажет, что на нём сейчас."
        end.kind == RunEnd.LOST -> "Работа на сервере идёт и без телефона. Подключитесь снова, чтобы увидеть, чем она закончилась."
        else -> null
    }

    /** The profile's line of a result that wrote one. */
    fun profile(end: RunEnd): String? = when {
        end.profileName.isEmpty() || end.request.work == Work.Connect -> null
        end.profileMade -> "Профиль «${end.profileName}» создан: адрес, порт и пароль подключения прочитаны с сервера"
        else -> "Профиль «${end.profileName}» обновлён с сервера"
    }

    /** «2 мин 10 с». */
    fun took(ms: Long): String = (ms / 1000).let { s -> if (s >= 60) "${s / 60} мин ${s % 60} с" else "$s с" }

    /** «Скопировать отчёт»: what happened, with the run's steps and its lines, for whoever is asked for help. */
    fun report(end: RunEnd, vps: String, appVersion: String): String = buildString {
        appendLine("CSQTT $appVersion · ${named(end.request.work, end.name)} · $vps")
        appendLine("Итог: ${end.kind}" + (if (end.step.isNotEmpty()) " · шаг ${end.step}" else "") + (if (end.runId.isNotEmpty()) " · ${end.runId}" else ""))
        if (end.cause.isNotEmpty()) appendLine("Причина: ${end.cause}")
        end.outside?.let { appendLine("Снаружи: $it") }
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

/**
 * What is asked before a run: [will] and [unchanged] are the engine's «Будет» and «Не изменится»; [warning] what is
 * lost; [lead] a removal's first sentence — what happens to those connected; [facts] its list of what goes (false)
 * and what stays (true); [phrase] what is typed to confirm a loss of data;
 * [profiles] the profiles on that server — «Удалить и профили» is offered over them, ticked from the start where the
 * base goes too ([dropByDefault]).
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
    val dropByDefault: Boolean,
    val button: String,
    val danger: Boolean,
)

internal object Confirmations {
    /** «Создать новый» as the engine would make it now: its instance, its ports, what the host is changed for it. */
    fun create(box: ServerBox, sshHost: String): Confirmation? {
        val proposal = box.draft?.takeIf { box.canCreate } ?: return null
        val plan = Proposer.createPlan(proposal, box.classification)
        val own = CreateRun.publicAddress(box.preflight, sshHost)
        return Confirmation(
            RunRequest(Work.Create), "Создать новый сервер", proposal.instance,
            plan.will + CreateRun.hostChanges(box.preflight, proposal) + "Адрес для клиентов и для панели: $own" + LeRun.will(box.preflight, own),
            unchanged(plan.unchanged), null, null, emptyList(), null, emptyList(), false, "Создать", danger = false,
        )
    }

    /** «Исправить» a problem of the box, with what the repair does. Null where the engine has no repair for it. */
    fun fix(box: ServerBox, code: String): Confirmation? {
        val problem = box.classification.problems.firstOrNull { it.code == code } ?: return null
        val fix = BoxRepair.plan(problem, box.inventory.dockerStopped) ?: return null
        return Confirmation(
            RunRequest(Work.FixBox, code), "Исправить", problem.subject, fix.will, emptyList(), null, null, emptyList(), null, emptyList(), false, "Исправить", danger = false,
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
        val shown = InstanceViews.shownAction(offer, box.carried, ours, com.csqtt.deploy.plan.Manager.hasDatabase(install))
        val request = RunRequest(work, install.name, seed, profile = view.recordProfile?.index)
        val docker = dockerLines(box, work, install)
        val host = (if (move) plan.proposal?.let { CreateRun.hostChanges(box.preflight, it.copy(docker = docker.isNotEmpty())) }.orEmpty() else emptyList()) + docker
        if (!work.removes) {
            return Confirmation(
                request, "${shown.text} ${install.name}", if (move || work == Work.Update) installed?.let { "$it → ${box.carried}" } else null,
                plan.will + host, unchanged(plan.unchanged), offer.warning, null, emptyList(), null, emptyList(), false, shown.text, danger = false,
            )
        }
        // a removal says what goes and what stays as a list; the engine's own listing for someone else's install
        val keepsBase = work == Work.Remove && install.stores.isNotEmpty()
        val facts = if (ours) listOfNotNull(
            (install.state != InstallState.LEFTOVER).let { false to if (it) "Служба, правила файрвола и сертификат" else "Всё, что осталось от сервера" },
            if (install.stores.isEmpty()) null else if (keepsBase) true to "База клиентов: «Восстановить» вернёт сервер с ними"
            else false to "База клиентов: пароли и ссылки всех клиентов",
        ) else plan.will.map { line -> (line.startsWith("Останется") || line.contains("останется")) to line }
        // a server that serves is cut from under its clients; with its base gone they do not come back
        val serves = install.state == InstallState.RUNNING || install.state == InstallState.CRASH_LOOPING
        val losesBase = !keepsBase && install.stores.isNotEmpty() && (ours || work == Work.RemoveLeftovers)
        val lead = listOfNotNull(
            if (serves) "Сервер на $vpsHost остановится" + (if (losesBase) ", его база клиентов удалится." else ".") +
                " Все, кто подключён через него, отключатся" + (if (losesBase) ", и вернуть их будет нельзя." else ".") else null,
            if (!serves && losesBase) "База клиентов удалится: вернуть её будет нельзя." else null,
        ).firstOrNull()
        return Confirmation(
            request, "Удалить ${install.name}" + (if (work == Work.RemoveWithStore) " вместе с базой" else "") + "?", null, emptyList(), emptyList(),
            offer.warning, lead, facts, plan.confirm, view.profiles, dropByDefault = work != Work.Remove, button = "Удалить", danger = true,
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
            else -> false
        }
        if (!takes) return emptyList()
        val pin = Rootfs.archOf(box.preflight.facts("arch")["machine"])?.let { Rootfs.pin(it) } ?: return emptyList()
        val source = DockerMode.source(pin, Rootfs.url(box.carried.toString(), pin), box.preflight, box.inventory, copy = null)
        // an update or a repair of ours builds its image again and changes nothing of the host (run.sh's action_update,
        // and deploy-cli says nothing more): only that line; a move and a restore prepare the host as a create does
        // (the verify's N2)
        val host = DockerMode.hostChanges(box.preflight).let { lines ->
            if (ours && work != Work.Restore) lines.filter { it.startsWith("Соберёт образ") } else lines
        }
        return host + listOfNotNull(source?.let { DockerMode.sourceWill(RootfsChoice(pin, it)) })
    }
}

/**
 * The notification «Требуется ваше внимание» (the operator, 2026-12-02): the questions of «Сервер» that stand for a VPS
 * whose list is not on the screen — the app behind another, another tab, another VPS. [onScreen]: the VPS whose list
 * the user is looking at, null when none is.
 */
internal fun attentionFor(questions: List<Question>, onScreen: Int?): List<Question> =
    questions.filter { it.place == QuestionPlace.Server && DeployOwner.vpsOf(it).let { vps -> vps != null && vps != onScreen } }

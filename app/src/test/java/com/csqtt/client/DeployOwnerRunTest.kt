package com.csqtt.client

import com.csqtt.deploy.run.Attached
import com.csqtt.deploy.run.CancelOutcome
import com.csqtt.deploy.run.Connection
import com.csqtt.deploy.run.Core
import com.csqtt.deploy.run.OutsideCheck
import com.csqtt.deploy.run.PanelAnswer
import com.csqtt.deploy.run.ReadBackFailed
import com.csqtt.deploy.run.RunEvent
import com.csqtt.deploy.run.RunInfo
import com.csqtt.deploy.run.RunPlan
import com.csqtt.deploy.run.RunResult
import com.csqtt.deploy.run.StartOutcome
import com.csqtt.deploy.ssh.HostKeyChanged
import com.csqtt.deploy.ssh.HostKeyPins
import com.csqtt.deploy.ssh.PrivilegeError
import com.csqtt.deploy.ssh.PrivilegeFailure
import com.csqtt.deploy.ssh.SshError
import com.csqtt.deploy.ssh.SshFailure
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * The owner's runs (P3 B4b-1), against a box that answers as the engine's does: a run is started by an id kept first
 * and followed to its result, then the certificate, the read-back, the profile and the list as the box is; one run in
 * the app at a time; «Отменить» never leaves a run going with nobody to stop it; a lost link is made again, and a run
 * is found again by its id after the process died; a result is there until it is put away.
 */
class DeployOwnerRunTest {
    private val dir = kotlin.io.path.createTempDirectory("csqtt-runs").toFile()
    private val questions = Questions()
    private val record = VpsEntry(3, "Хельсинки", "203.0.113.5", 22, "root", byKey = false, profiles = emptyList())
    private var access = VpsAccess(name = "Хельсинки", host = "203.0.113.5", sshPort = "22", login = "root", password = "ssh-secret-word")
    private val core = Core(ByteArray(8), "2.6.0")
    private val ours = "sanity-csqtt-0a1b2c.service"

    @After
    fun clean() {
        dir.deleteRecursively()
    }

    private object NoPins : HostKeyPins {
        override fun pinned(host: String, port: Int): String? = null
        override fun pin(host: String, port: Int, fingerprint: String) {}
    }

    private class Lines : DeployLog {
        val all = java.util.concurrent.CopyOnWriteArrayList<String>()
        override fun begin(line: String) = all.add(line).let {}
        override fun info(line: String) = all.add(line).let {}
        override fun ok(line: String) = all.add(line).let {}
        override fun error(line: String) = all.add("ERR $line").let {}
    }

    private val log = Lines()

    private class Writes : RunWrites {
        val records = ArrayList<Triple<Int, Int?, Boolean>>()
        val servers = ArrayList<ServerRecord>()
        val dropped = ArrayList<List<Int>>()
        var written: RecordWritten? = RecordWritten(7, "Хельсинки", made = true)
        var stays = emptyList<Int>()

        override suspend fun record(vps: Int, into: Int?, record: ServerRecord, fresh: Boolean): RecordWritten? {
            records += Triple(vps, into, fresh)
            servers += record
            return written
        }

        override suspend fun dropProfiles(profiles: List<Int>): List<String> {
            dropped += profiles
            return (profiles - stays.toSet()).map { "Профиль $it" }
        }


        /** What a server's «Переименовать» told the profiles. */
        val renamed = java.util.concurrent.CopyOnWriteArrayList<List<Any>>()
        override suspend fun followTitle(vps: Int, profiles: List<Int>, was: String, title: String) { renamed += listOf(vps, profiles, was, title) }

        /** Which profiles' panels a check found on their server's 127.0.0.1 alone (item 43). */
        val local = java.util.concurrent.CopyOnWriteArrayList<Map<Int, Boolean>>()
        override suspend fun panelsLocal(found: Map<Int, Boolean>) { local += found }

        /** «Вход без пароля»'s writes, in the order made (with the box's own steps in [order]). */
        val keys = java.util.concurrent.CopyOnWriteArrayList<String>()
        var order: MutableList<String>? = null

        override suspend fun pendingKey(vps: Int, key: com.csqtt.deploy.ssh.LoginKey): Boolean {
            keys += "pending $vps"; order?.add("pending")
            return true
        }

        override suspend fun useKey(vps: Int, key: com.csqtt.deploy.ssh.LoginKey, dropPassword: Boolean) {
            keys += "use $vps drop=$dropPassword"; order?.add("use")
        }

        override suspend fun dropKey(vps: Int, password: String?) {
            keys += "drop $vps ${password ?: "kept"}"; order?.add("drop")
        }

        /** The panels the app has an access to already. */
        val panels = java.util.concurrent.CopyOnWriteArrayList<SwgPanel>()
        override suspend fun swgPanels(): List<SwgPanel> = panels.toList()

        /** The login of a master's install, kept before it starts, and how each was settled. */
        var swgPw = ""
        val settled = java.util.concurrent.CopyOnWriteArrayList<Boolean>()
        override suspend fun swgPending(vps: Int, login: String, password: String): Boolean { swgPw = password; return true }
        override suspend fun swgPendingPassword(vps: Int): String = swgPw
        override suspend fun settleSwg(vps: Int, ok: Boolean) { settled += ok; swgPw = "" }

        /** swgPanel's profiles (card p3-swg-connect): the ones written, by the ref they carry. */
        val swgWritten = java.util.concurrent.CopyOnWriteArrayList<SwgRef>()

        override suspend fun swgProfile(vps: Int, into: Int?, link: String, name: String, ref: SwgRef): RecordWritten? {
            swgWritten += ref
            return RecordWritten(9, "Хельсинки 2", made = into == null)
        }
    }

    private val writes = Writes()

    /** A VPS as the engine's Box sees one: what it answers is set by the test; what it was asked is kept. */
    private inner class Server : Opener {
        val opens = java.util.concurrent.atomic.AtomicInteger()
        val closes = java.util.concurrent.atomic.AtomicInteger()
        val started = java.util.concurrent.CopyOnWriteArrayList<Pair<String, RunPlan>>()
        val cancels = java.util.concurrent.CopyOnWriteArrayList<String>()
        val readBacks = java.util.concurrent.CopyOnWriteArrayList<String>()
        var reports = ArrayDeque(listOf(Reports.report()))
        var open: () -> Unit = {}
        var inspect: () -> Unit = {}
        /** What each inspection was asked to reach. */
        val reaches = mutableListOf<List<String>>()
        var start: (String, RunPlan) -> StartOutcome = { id, _ -> StartOutcome.Started(id) }
        /** How the engine's start says its core went (2.6.1 item 13): null, said not at all. */
        var way: com.csqtt.deploy.run.CoreWay? = null
        /** The ends of a failed start that removed what its tries left (Box.clean). */
        val cleans = java.util.concurrent.atomic.AtomicInteger()
        var result: (RunPlan?) -> RunResult = { RunResult("ok", "done", "", "") }
        var attach: ((String, (RunEvent) -> Unit) -> Attached)? = null
        var cancel: CancelOutcome = CancelOutcome.Requested
        var runs: List<RunInfo> = emptyList()
        var keptPlan: String? = null
        var connection: () -> Connection = {
            Connection("203.0.113.5", 41111, 41222, null, "MainPass16chars00", "admin", "WebPass20characters0", "abcdef123456", "ab".repeat(32), panelHost = "203.0.113.5")
        }
        var journal: List<String> = listOf("line one", "line two")
        var rename: (String, String) -> Unit = { _, _ -> error("nothing is renamed") }
        var names: (List<String>) -> com.csqtt.deploy.run.NameFacts = { error("no name is asked: $it") }
        var root = true
        /** Every sign-in, by key or by password, and what it was refused with (null: let in). */
        val signIns = java.util.concurrent.CopyOnWriteArrayList<String>()
        var refuse: (VpsAccess) -> SshError? = { null }
        var installFails: SshError? = null
        /** The panel at this box's local door, through the relay: what it answers each app-API call (card p3-swg-connect). */
        var panel: (String, String) -> com.csqtt.deploy.run.SwgRelayed = { _, _ -> com.csqtt.deploy.run.SwgRelayed.Failed("no panel") }
        val panelCalls = java.util.concurrent.CopyOnWriteArrayList<String>()
        var removeFails: SshError? = null
        val keyLines = java.util.concurrent.CopyOnWriteArrayList<String>()

        override fun open(access: VpsAccess, pins: HostKeyPins, stage: (CheckStage, RootWay?) -> Unit): Box {
            // a bound for every test: a rule that signs in for ever fails the test instead of hanging the JVM
            check(opens.incrementAndGet() <= 40) { "signed in more than 40 times" }
            open()
            signIns += if (access.byKey) "key ${access.privateKey.length}" else "password ${access.password}"
            refuse(access)?.let { throw it }
            return object : Box {
                override fun names(names: List<String>) = this@Server.names(names)
                override val root: Boolean get() = this@Server.root
                override fun installKey(key: com.csqtt.deploy.ssh.LoginKey): com.csqtt.deploy.ssh.LoginKeyState {
                    installFails?.let { throw it }
                    keyLines += "add ${key.publicBlob}"; writes.order?.add("install")
                    return com.csqtt.deploy.ssh.LoginKeyState.ADDED
                }
                override fun removeKey(publicBlob: String): com.csqtt.deploy.ssh.LoginKeyState {
                    removeFails?.let { throw it }
                    return com.csqtt.deploy.ssh.LoginKeyState.REMOVED.also { keyLines += "remove $publicBlob" }
                }
                override fun inspect(reach: List<String>): String {
                    reaches += reach
                    this@Server.inspect()
                    return if (reports.size > 1) reports.removeFirst() else reports.first()
                }

                override fun start(runId: String, plan: RunPlan): StartOutcome = this@Server.start(runId, plan).also { if (it is StartOutcome.Started) started += runId to plan }
                override fun start(runId: String, plan: RunPlan, watch: com.csqtt.deploy.run.StartWatch): StartOutcome {
                    way?.let { watch.core(it) }
                    return start(runId, plan)
                }
                override fun clean(watch: com.csqtt.deploy.run.StartWatch) {
                    cleans.incrementAndGet()
                }

                override fun attach(runId: String, onEvent: (RunEvent) -> Unit): Attached {
                    attach?.let { return it(runId, onEvent) }
                    val plan = started.firstOrNull { it.first == runId }?.second
                    val phases = if (plan?.action == "le") listOf("prepare", "issue", "install", "verify") else listOf("recheck", "stage", "switch", "verify")
                    phases.forEachIndexed { at, name ->
                        onEvent(RunEvent.Phase(name))
                        onEvent(RunEvent.Percent((at + 1) * 20))
                        onEvent(RunEvent.Output("$name: done"))
                    }
                    val result = this@Server.result(plan)
                    if (result.ok) onEvent(RunEvent.Phase("done"))
                    onEvent(RunEvent.Result(result))
                    return Attached.Done(result)
                }

                override fun cancel(runId: String): CancelOutcome = cancel.also { cancels += runId }
                override fun runs(): List<RunInfo> = runs
                override fun keptPlan(runId: String): String? = keptPlan
                override fun readBack(id: String, fallbackHost: String): Connection = connection().also { readBacks += id }
                override fun journal(id: String): List<String> = journal
                override fun rename(id: String, title: String) = this@Server.rename(id, title)
                override fun swgCode(): Result<String> = Result.success("swga1_" + java.util.Base64.getUrlEncoder().withoutPadding()
                    .encodeToString("""{"u":"","k":"","t":"n.s"}""".toByteArray()))
                override fun swgApi(token: String, method: String, path: String, body: String): com.csqtt.deploy.run.SwgRelayed =
                    this@Server.panel(method, path).also { panelCalls += "$method $path" }
                override fun close() {
                    closes.incrementAndGet()
                }
            }
        }
    }

    private val server = Server()
    private var reachable: String? = null

    /** The tunnel as a run sees it (P3 B4b-2): the profile it runs on, set by the test, and what it was asked, in order. */
    private class Hold : TunnelHold {
        var on: Int? = null

        /** The tunnel as the user left it (§0 item 26): what a read-back's end compares with the tap's. */
        var now: TunnelAt? = TunnelAt(on = false, profile = 6, connection = 6)
        override suspend fun at(): TunnelAt? = now
        val said = java.util.concurrent.CopyOnWriteArrayList<String>()
        private val wanted = kotlinx.coroutines.flow.MutableStateFlow<WorkPause?>(null)
        override fun runsOn(): Int? = on
        override val asked: kotlinx.coroutines.flow.StateFlow<WorkPause?> = wanted
        override fun pause(pause: WorkPause) {
            wanted.value = pause
            said += "pause ${pause.work} ${pause.server}"
        }
        override fun release() {
            wanted.value = null
            said += "release"
        }
    }

    private val hold = Hold()

    /** The phone's own servers' profiles, as the store gives them. */
    private var phone = emptyList<ServerProfile>()

    /** The app in front of the user (MainActivity.isForeground). */
    private var front = true

    /** What a process of the app holds, from [dir]: with [Dispatchers.Unconfined] a run goes to its end inside `run`. */
    private fun owner(scope: CoroutineScope = CoroutineScope(Dispatchers.Unconfined), entries: List<VpsEntry> = listOf(record)): DeployOwner =
        DeployOwner(
            questions, dir, NoPins, { access }, { Reports.CARRIED }, log, scope, now = { Reports.NOW * 1000 }, writes = writes, core = { core },
            tunnel = hold, profiles = { phone }, foreground = { front },
        )
            .also { owner ->
                owner.opener = server
                owner.retryPausesMs = listOf(0, 0)
                owner.outside = { OutsideCheck(udp = reachable == null, panel = PanelAnswer.Status(200)) }
                owner.checker = Checker { _, _, _, _ -> server.reports.first() }
                owner.records(entries)
            }

    /** An owner with VPS 3 checked: [report] is what its list shows, and what the box answers from then on. */
    private fun checked(report: String = Reports.report(), scope: CoroutineScope = CoroutineScope(Dispatchers.Unconfined)): DeployOwner {
        server.reports = ArrayDeque(listOf(report))
        return owner(scope).also { it.check(3) }
    }

    /** Item 43: a profile written before the app kept it learns from a check whether its panel is open only on its server. */
    @Test
    fun `a check tells each profile that holds a panel whether it is open only on its server`() {
        fun holder(index: Int, web: Int) = ServerProfile(index, "Мой $index", "203.0.113.5", web - 111, 3, "203.0.113.5", web)
        phone = listOf(holder(6, 41222), holder(7, 42222), ServerProfile(8, "Без панели", "203.0.113.5", 41111, 3))
        val two = Reports.ours("0a1b2c", 1).map { it.replace("--web-port 41222", "--web-port 41222 --web-bind 127.0.0.1") } + Reports.ours("0d4e5f", 2)
        checked(Reports.report(more = two))
        await("the check's word") { writes.local.isNotEmpty() }
        assertEquals(listOf(mapOf(6 to true, 7 to false)), writes.local.toList())
    }

    private val stateFile get() = File(dir, "3.state")
    private val runFile get() = File(dir, "3.run")
    private fun question() = questions.pending.value.singleOrNull { it.id == "deploy:3" }

    /** «Сервер»'s «!» as the tab draws it (Shell.tabBadges): its own ([serverWaits]), or VPS 3's question over it. */
    private fun mark(owner: DeployOwner) = serverWaits(owner.states.value) || question() != null
    private fun ended(owner: DeployOwner) = owner.states.value[3] as VpsState.Ended

    /**
     * A good end, said once (§0 item 26): the list under it asking nothing, no question, the end with the owner. The owner
     * shows the list, then says the end, one after the other: a test on another thread that waited for the list waits for
     * the end it reads too (the flaky NPE at the `!!` below, CI 48555108129).
     */
    private fun said(owner: DeployOwner, vps: Int = 3): RunEnd {
        await("the good end") { owner.goodEnd.value != null }
        assertEquals(false, (owner.states.value[vps] as VpsState.Checked).asked)
        assertEquals(vps, owner.goodEnd.value!!.vps)
        return owner.goodEnd.value!!.end
    }

    private fun await(what: String, check: () -> Boolean) {
        val until = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (!check()) {
            if (System.nanoTime() > until) throw AssertionError("not within 10 s: $what")
            Thread.sleep(5)
        }
    }

    @Test
    fun `a create goes to its result, a profile is written from the read-back, and the result is there after the process died`() {
        val owner = checked()
        val draft = (owner.states.value[3] as VpsState.Checked).box.draft!!
        // the box as it is inspected before the run, and with the new server after it
        server.reports = ArrayDeque(listOf(Reports.report(), Reports.report(more = Reports.ours(draft.id, 2))))
        assertTrue(owner.run(3, RunRequest(Work.Create)))

        // the engine's own order: the create, then the certificate's run for the address the panel is opened at
        assertEquals(listOf("create", "le"), server.started.map { it.second.action })
        assertEquals(draft.id, server.started[0].second.values["id"])
        assertEquals("203.0.113.5", server.started[1].second.values["panel_host"])
        // a good end with nothing to read: said once, the list under it (§0 item 26)
        val state = owner.states.value[3] as VpsState.Checked
        val end = said(owner)
        assertTrue(end.ok)
        assertEquals("Установлено: CSQTT 2.6.0", RunTexts.title(end))
        assertEquals(listOf<Any?>(7, "Хельсинки", true, null, draft.id), listOf(end.profile, end.profileName, end.profileMade, end.outside, end.instance))
        assertEquals("good news is no reason to stand", listOf("Сертификат Let's Encrypt получен"), end.notes)
        // a profile only from the read-back: into a new one (none was named), the server installed anew
        assertEquals(listOf(Triple(3, null as Int?, true)), writes.records)
        assertEquals(listOf<Any?>("203.0.113.5", 41111, 41222, "MainPass16chars00", "ab".repeat(32)), writes.servers.single().let { listOf(it.host, it.udpPort, it.webPort, it.mainPassword, it.certSha256) })
        // the run's own rows, then the app's
        val titles = end.steps.map { it.title }
        assertEquals(listOf("Подключение по SSH", "Проверка сервера", "Запуск на сервере", "Проверка плана на сервере"), titles.take(4))
        assertEquals(listOf("Сертификат: проверка", "Чтение настроек с сервера", "Проверка снаружи", "Список установок"), titles.takeLast(4))
        assertTrue(end.steps.all { it.state == RowState.Done })
        assertEquals("the certificate's own rows, worded as its", listOf("Сертификат: подготовка"), titles.filter { it.startsWith("Сертификат: п") }.take(1))
        // the list under the result is the box as it is now, and asks nothing; nor is anything called for
        assertEquals(1, state.box.entries.size)
        assertNull(question())
        assertFalse(owner.busy.value)
        assertNull(owner.active.value)
        assertEquals("one session for the whole of it, closed at its end", 1 to 1, server.opens.get() to server.closes.get())
        // nothing of a password is kept beside the result
        for (secret in listOf("MainPass16chars00", "WebPass20characters0", "abcdef123456", access.password)) {
            assertFalse(secret, runFile.readText().contains(secret) || stateFile.readText().contains(secret))
        }

        // another process: the files alone — the list, asking nothing, and the end not said again
        val second = owner()
        assertEquals(false to 1, (second.states.value[3] as VpsState.Checked).let { it.asked to it.box.entries.size })
        assertNull(question())
        assertNull(second.goodEnd.value)
        assertEquals("nothing is asked of the server for it", 1, server.opens.get())
        // and a check of it starts it all anew
        second.check(3)
        assertTrue((second.states.value[3] as VpsState.Checked).asked)
        assertFalse(runFile.exists())
    }

    @Test
    fun `a create from a copy sends it, says once what the owner must know of it, and keeps none of it`() {
        val owner = checked()
        val draft = (owner.states.value[3] as VpsState.Checked).box.draft!!
        server.reports = ArrayDeque(listOf(Reports.report(), Reports.report(more = Reports.ours(draft.id, 2))))
        // the run is followed again from its first line after a lost link: its note comes twice
        server.attach = { runId, onEvent ->
            val result = RunResult("ok", "done", "", "")
            if (server.started.firstOrNull { it.first == runId }?.second?.action == "create") repeat(2) { onEvent(RunEvent.Note("У этого сервера другой порт", "Раздайте новые ссылки.")) }
            onEvent(RunEvent.Result(result))
            Attached.Done(result)
        }
        assertTrue(owner.run(3, RunRequest(Work.Create, create = CreateSpec.of(draft).copy(backup = true)), copy = "everybody-of-the-copy".toByteArray()))
        val sent = server.started[0].second
        assertTrue(sent.backup!!.isNotEmpty())
        val end = ended(owner).end
        assertTrue(end.ok)
        assertEquals(1, end.notes.count { it == "У этого сервера другой порт. Раздайте новые ссылки." })
        for (secret in listOf("everybody-of-the-copy", sent.secrets.getValue("backup_key"))) assertFalse(runFile.readText().contains(secret) || stateFile.readText().contains(secret))
    }

    @Test
    fun `a server that does not answer from outside still gets its profile, and is asked again without a run`() {
        reachable = "no"
        val owner = checked(Reports.report(more = Reports.ours("0a1b2c", 1)))
        assertTrue(owner.run(3, RunRequest(Work.Restart, ours, profile = 6)))
        val end = ended(owner).end
        assertTrue(end.ok)
        end.outside!!.let { assertTrue(it.text, it.text.contains("UDP 41111 не отвечает снаружи") && !it.panel) }
        assertEquals("the profile on that server is the one written, as it is: not installed anew", listOf(Triple(3, 6 as Int?, false)), writes.records)
        assertTrue(log.all.toString(), log.all.any { it.startsWith("ERR Снаружи не отвечает") })
        // «Проверить снова»: a read-back and the question from outside, nothing started
        reachable = null
        val startedBefore = server.started.size
        owner.recheckOutside(3)
        assertNull(ended(owner).end.outside)
        assertFalse(ended(owner).rechecking)
        assertEquals(startedBefore, server.started.size)
        assertEquals("kept with the result", null, (owner().states.value[3] as VpsState.Ended).end.outside)
    }

    /** Card p3-panel-not-opened: the server answers and its panel does not: said as that, hidden for good, said anew by the next run. */
    @Test
    fun `a panel that alone did not open is said as that, and its note can be hidden`() {
        fun owner(panel: PanelAnswer, udp: Boolean = true) = checked(Reports.report(more = Reports.ours("0a1b2c", 1))).also { it.outside = { OutsideCheck(udp, panel) } }
        val restart = RunRequest(Work.Restart, ours, profile = 6)
        val closed = owner(PanelAnswer.NoAnswer("соединение отклонено"))
        assertTrue(closed.run(3, restart))
        val said = OutsideNote(
            "Сервер отвечает, подключению это не мешает. С этого телефона не открылась только панель (203.0.113.5, TCP 41222).", panel = true,
            hint = "Если панель нужна, откройте этот порт в файрволе хостера. Через включённый VPN она может открываться и так.",
        )
        assertEquals("Панель не открылась" to said, ended(closed).end.outside!!.let { it.title to it })
        assertTrue(log.all.toString(), log.all.any { it == "ERR Панель не открылась: ${said.text}" } && log.all.any { it.endsWith("соединение отклонено") })
        assertFalse(log.all.toString(), log.all.any { "Снаружи не отвечает" in it })
        // «Скрыть»: gone here and in the next process, the result itself stays
        closed.hideOutside(3)
        assertNull(ended(closed).end.outside)
        val next = owner()
        assertEquals(true to null, ended(next).end.let { it.ok to it.outside })
        // the next run that finds it says it again
        next.outside = { OutsideCheck(true, PanelAnswer.NoAnswer("соединение есть, ответа нет", connected = true)) }
        next.closeResult(3)
        next.check(3)
        assertTrue(next.run(3, restart))
        assertEquals("a port that took the connection is not closed by a firewall",
            said.copy(hint = "Через включённый VPN она может открываться и так."), ended(next).end.outside)
        // a check that could not ask keeps the title it was pressed under
        next.outside = { error("нет сети") }
        next.recheckOutside(3)
        ended(next).end.outside!!.let { assertTrue(it.text, it.panel && it.text.startsWith("Проверить не удалось: ") && it.text.endsWith(".")) }
        next.outside = { OutsideCheck(true, PanelAnswer.Status(200)) }
        next.recheckOutside(3)
        assertNull(ended(next).end.outside)

        // what the panel answered with, its name not found, and the server's own silence, which cannot be hidden
        for ((answer, words) in listOf(PanelAnswer.WrongCertificate to "Панель отвечает с другим сертификатом.", PanelAnswer.Status(502) to "Панель ответила HTTP 502.")) {
            val other = owner(answer)
            assertTrue(other.run(3, restart))
            assertEquals(OutsideNote("Сервер отвечает, подключению это не мешает. $words", panel = true), ended(other).end.outside)
        }
        val silent = owner(PanelAnswer.NoAnswer("соединение отклонено"), udp = false)
        assertTrue(silent.run(3, restart))
        val before = ended(silent).end.outside!!
        assertTrue(before.text, !before.panel && before.text.endsWith("не отвечают снаружи: откройте оба порта в файрволе хостера"))
        silent.hideOutside(3)
        assertEquals(before, ended(silent).end.outside)
    }

    @Test
    fun `a run that fails writes no profile, says where it stopped, and can be asked again`() {
        val owner = checked(Reports.report(more = Reports.ours("0a1b2c", 1, version = "2.5.9")))
        server.result = { RunResult("failed-rolled-back", "verify", "the panel answered 502", "the build it ran before runs again, its store as it was") }
        assertTrue(owner.run(3, RunRequest(Work.Update, ours, profile = 6)))
        val end = ended(owner).end
        assertEquals(listOf("failed-rolled-back", "verify", "the panel answered 502"), listOf(end.kind, end.step, end.cause))
        assertEquals("Не удалось обновить сервер" to "Хельсинки · шаг «Проверка службы»", question()?.let { it.title to it.text })
        assertEquals(RunStep("Проверка службы", RowState.Failed), end.steps.single { it.state == RowState.Failed })
        assertTrue("nothing is read back from a run that failed", writes.records.isEmpty() && server.readBacks.isEmpty())
        assertTrue(end.log.any { it == "verify: done" })
        assertTrue(stateFile.readText().contains("state=finished"))
        // «Повторить» is the same request, from a fresh inspection
        server.result = { RunResult("ok", "done", "", "") }
        assertTrue(owner.run(3, end.request))
        assertTrue(said(owner).ok)
        assertEquals(listOf(Triple(3, 6 as Int?, true)), writes.records)
    }

    @Test
    fun `a request the box no longer answers to starts nothing, and the list under the refusal is the box as it is now`() {
        val owner = checked(Reports.report(more = Reports.ours("0a1b2c", 1, version = "2.5.9")))
        // updated from another phone since the check
        server.reports = ArrayDeque(listOf(Reports.report(more = Reports.ours("0a1b2c", 1))))
        assertTrue(owner.run(3, RunRequest(Work.Update, ours)))
        val state = ended(owner)
        assertEquals(RunEnd.NOT_STARTED, state.end.kind)
        assertTrue(state.end.cause, state.end.cause.contains("это действие больше не предлагается"))
        assertTrue(server.started.isEmpty())
        assertEquals("2.6.0", state.box!!.entries.single().installation.build?.version)
        assertTrue("the check's question is what stays kept: nothing was done", stateFile.readText().contains("state=choosing"))
        assertFalse(runFile.exists())
        owner.closeResult(3)
        assertTrue(owner.states.value[3] is VpsState.Checked)
        // what is kept is the box as the refusal found it, not the list the user saw before (the review's F7)
        questions.settle("deploy:3")
        assertEquals("2.6.0", (owner().states.value[3] as VpsState.Checked).box.entries.single().installation.build?.version)
    }

    @Test
    fun `a box that another run holds, and one that refuses the plan, start nothing and keep what was kept`() {
        val owner = checked(Reports.report(more = Reports.ours("0a1b2c", 1)))
        server.start = { _, _ -> StartOutcome.Busy("20261202190000-ffff") }
        assertTrue(owner.run(3, RunRequest(Work.Restart, ours)))
        assertEquals(RunEnd.NOT_STARTED, ended(owner).end.kind)
        assertTrue(ended(owner).end.cause, ended(owner).end.cause.contains("уже идёт другая работа (20261202190000-ffff)"))
        assertTrue(stateFile.readText().contains("state=choosing"))
        assertFalse(runFile.exists())
        server.start = { _, _ -> StartOutcome.Refused("no room in /var") }
        assertTrue(owner.run(3, RunRequest(Work.Restart, ours)))
        // in the app's words (§0 item 26c): one run.sh can give through its row, any other as a refusal; its own words to the report
        assertEquals("Сервер не начал работу — подробности в отчёте", ended(owner).end.cause)
        assertEquals("no room in /var", ended(owner).end.detail)
        assertTrue(stateFile.readText().contains("state=choosing"))
        server.start = { _, _ -> StartOutcome.Refused("run 20261202190000-ffff exists") }
        assertTrue(owner.run(3, RunRequest(Work.Restart, ours)))
        assertEquals("Сервер не начал работу: работа 20261202190000-ffff на сервере уже есть. Проверьте сервер снова", ended(owner).end.cause)
        assertTrue(RunTexts.report(ended(owner).end, "VPS", "2.6.0").contains("\nПодробно: run 20261202190000-ffff exists"))
    }

    @Test
    fun `«Подключиться» runs nothing - the connection is read back into the profile the list named`() {
        val owner = checked(Reports.report(more = Reports.ours("0a1b2c", 1)))
        writes.written = RecordWritten(6, "Мой сервер", made = false)
        assertTrue(owner.run(3, RunRequest(Work.Connect, ours, profile = 6)))
        assertTrue(server.started.isEmpty())
        assertEquals(listOf("0a1b2c"), server.readBacks.toList())
        assertEquals(listOf(Triple(3, 6 as Int?, false)), writes.records)
        assertEquals("Профиль «Мой сервер» обновлён", RunTexts.title(said(owner)))
        assertNull(question())
        assertTrue(stateFile.readText().contains("state=finished"))
        // a read-back that fails writes none, and is no result: «Не начато», saying why (the review's F5)
        server.connection = { throw ReadBackFailed("the read-back has no udp_port") }
        assertTrue(owner.run(3, RunRequest(Work.Connect, ours, profile = 6)))
        assertEquals(1, writes.records.size)
        val failed = ended(owner).end
        assertEquals(RunEnd.NOT_STARTED, failed.kind)
        assertEquals("Настройки подключения с сервера прочитать не удалось: профиль не записан. «Подключиться» у сервера в списке прочитает их снова", failed.cause)
        assertEquals("the read-back has no udp_port", failed.detail)
        assertEquals("Не удалось прочитать настройки сервера", question()?.title)
        // a panel with no password of its own (P3 plan §0 item 26b, D4): said so, with what to do instead of «Подключиться» again
        server.connection = { throw ReadBackFailed("the read-back has no web_pass") }
        assertTrue(owner.run(3, RunRequest(Work.Connect, ours, profile = 6)))
        assertEquals("У панели сервера нет постоянного пароля — сервер задаёт новый при каждом запуске: профиль не записан. " +
            "Задайте пароль панели (CSQTT_WEB_PASS) в /var/lib/sanityprotocol/csqtt/0a1b2c/env и перезапустите сервер", ended(owner).end.cause)
        assertEquals("the read-back has no web_pass", ended(owner).end.detail)
        // nor one with no slot left for the profile
        server.connection = { Connection("203.0.113.5", 41111, 41222, null, "MainPass16chars00", "admin", "w", "p", null) }
        writes.written = null
        assertTrue(owner.run(3, RunRequest(Work.Connect, ours, profile = 6)))
        assertEquals(RunEnd.NOT_STARTED to "Профиль не записан: свободных мест для профилей нет", ended(owner).end.let { it.kind to it.cause })
        // put away, it stays away in the next process
        owner.closeResult(3)
        questions.settle("deploy:3")
        assertFalse(owner().states.value[3] is VpsState.Ended)
        assertNull(question())
    }

    @Test
    fun `«Приостановить туннель» of the confirmation pauses the tunnel for the run, and the run's end brings it back whatever it ended in`() {
        val owner = checked(Reports.report(more = Reports.ours("0a1b2c", 1)))
        hold.on = 6
        var atStart: WorkPause? = null
        server.start = { id, _ -> StartOutcome.Started(id).also { atStart = hold.asked.value } }
        assertTrue(owner.run(3, RunRequest(Work.Restart, ours, profile = 6, tunnelProfiles = listOf(6, 8), pauseTunnel = true)))
        // paused before anything was sent to the server, with the words the notification and «Главная» say
        assertEquals(WorkPause("перезапуск", "Хельсинки"), atStart)
        assertEquals("VPN вернётся, когда перезапуск на «Хельсинки» закончится", atStart!!.notice)
        assertTrue(said(owner).ok)
        assertEquals(listOf("pause перезапуск Хельсинки", "release"), hold.said)
        // what the switch was over is kept with the run: a card followed again after a death shows it
        assertEquals(listOf(6, 8) to true, RunRecord.decode(runFile.readText())!!.request.let { it.tunnelProfiles to it.pauseTunnel })

        // a run that fails, and one that never starts, bring it back all the same
        hold.said.clear()
        server.result = { RunResult("failed-rolled-back", "verify", "the panel answered 502", "") }
        assertTrue(owner.run(3, RunRequest(Work.Restart, ours, tunnelProfiles = listOf(6), pauseTunnel = true)))
        assertFalse(ended(owner).end.ok)
        assertEquals(listOf("pause перезапуск Хельсинки", "release"), hold.said)
        hold.said.clear()
        server.start = { _, _ -> StartOutcome.Busy("20261202190000-ffff") }
        assertTrue(owner.run(3, RunRequest(Work.Restart, ours, tunnelProfiles = listOf(6), pauseTunnel = true)))
        assertEquals(RunEnd.NOT_STARTED, ended(owner).end.kind)
        assertEquals(listOf("pause перезапуск Хельсинки", "release"), hold.said)

        // the tunnel on another server's profile, or off, or paused: nothing is paused, and nothing is released
        hold.said.clear()
        server.start = { id, _ -> StartOutcome.Started(id) }
        server.result = { RunResult("ok", "done", "", "") }
        hold.on = 9
        assertTrue(owner.run(3, RunRequest(Work.Restart, ours, tunnelProfiles = listOf(6), pauseTunnel = true)))
        hold.on = null
        assertTrue(owner.run(3, RunRequest(Work.Restart, ours, tunnelProfiles = listOf(6), pauseTunnel = true)))
        assertEquals(emptyList<String>(), hold.said.toList())
    }

    @Test
    fun `the run card's switch pauses and brings back the tunnel while the run goes on - and only then`() {
        lateinit var owner: DeployOwner
        server.start = { id, _ ->
            // the user, on the run's card: on, off, on again
            owner.pauseTunnel(3, true)
            owner.pauseTunnel(3, false)
            owner.pauseTunnel(3, true)
            StartOutcome.Started(id)
        }
        owner = checked(Reports.report(more = Reports.ours("0a1b2c", 1)))
        hold.on = 6
        assertTrue(owner.run(3, RunRequest(Work.Restart, ours, tunnelProfiles = listOf(6))))
        assertTrue(said(owner).ok)
        assertEquals(listOf("pause перезапуск Хельсинки", "release", "pause перезапуск Хельсинки", "release"), hold.said)
        // no run on the VPS: the switch is not there, and asks nothing
        owner.pauseTunnel(3, true)
        assertEquals(4, hold.said.size)
    }

    @Test
    fun `«Обновить с сервера» of «Главная» reads the server the profile is on - none, and nothing is read`() {
        val owner = checked(Reports.report(more = Reports.ours("0a1b2c", 1) + Reports.ours("3d4e5f", 2)))
        phone = listOf(ServerProfile(6, "Мой сервер", "203.0.113.5", 42111, 3), ServerProfile(8, "Другой", "198.51.100.9", 41111, null))
        writes.written = RecordWritten(6, "Мой сервер", made = false)
        assertTrue(owner.run(3, RunRequest(Work.Connect, profile = 6)))
        assertTrue(server.started.isEmpty())
        assertEquals(listOf("3d4e5f"), server.readBacks.toList())
        assertEquals(listOf(Triple(3, 6 as Int?, false)), writes.records)
        val end = said(owner)
        assertEquals("Профиль «Мой сервер» обновлён", RunTexts.title(end))
        assertEquals("the run is kept as the server it found: «Повторить» reads it again", "sanity-csqtt-3d4e5f.service", end.request.target)

        // the profile's port changed on the server: the one server with no profile on it is the profile's (the drift's proof)
        server.readBacks.clear()
        server.reports = ArrayDeque(listOf(Reports.report(more = Reports.ours("0a1b2c", 1))))
        phone = listOf(ServerProfile(6, "Мой сервер", "203.0.113.5", 45555, 3))
        assertTrue(owner.run(3, RunRequest(Work.Connect, profile = 6)))
        assertEquals(listOf("0a1b2c"), server.readBacks.toList())

        // a profile on no server here: nothing read, nothing written, and it says what to do
        server.readBacks.clear()
        server.reports = ArrayDeque(listOf(Reports.report(more = Reports.ours("0a1b2c", 1) + Reports.ours("3d4e5f", 2))))
        phone = listOf(ServerProfile(6, "Мой сервер", "198.51.100.9", 45555, null))
        assertTrue(owner.run(3, RunRequest(Work.Connect, profile = 6)))
        assertEquals(RunEnd.NOT_STARTED to DeployOwner.CONNECT_NO_SERVER, ended(owner).end.let { it.kind to it.cause })
        assertTrue(server.readBacks.isEmpty())
        assertEquals(2, ended(owner).box!!.entries.size)
    }

    @Test
    fun `a rename writes the name, changes the list with no new check, and is there after the process died`() {
        val owner = checked(Reports.report(more = Reports.ours("0a1b2c", 1, title = "Дом")))
        fun card(of: DeployOwner) = (of.states.value[3] as VpsState.Checked).box.entries.single { it.installation.name == ours }.installation
        fun rename(title: String) = kotlinx.coroutines.runBlocking { owner.rename(3, ours, onPanel = false, title, listOf(7)) }
        val draft = (owner.states.value[3] as VpsState.Checked).box.draft
        val name = "\"Дача\" $(id)"
        val calls = ArrayList<Pair<String, String>>()
        server.rename = { id, title -> calls += id to title }
        assertNull(rename(name))
        assertEquals(listOf("0a1b2c" to name), calls)
        assertEquals(name, card(owner).title)
        assertEquals(draft, (owner.states.value[3] as VpsState.Checked).box.draft)
        assertEquals(listOf(listOf<Any>(3, listOf(7), "Дом", name)), writes.renamed.toList())
        assertTrue("nothing ran on the server", server.started.isEmpty())
        assertEquals(name, card(owner()).title)

        // refused, or the link lost: the name stays, no profile follows, and it can be asked again
        for (failure in listOf<Exception>(com.csqtt.deploy.run.RenameRefused("sqc-0a1b2c is not installed"), SshError(SshFailure.TIMEOUT, "x"))) {
            server.rename = { _, _ -> throw failure }
            val said = rename("x")
            assertTrue("$said", !said.isNullOrBlank() && "installed" !in said)
            assertEquals(name, card(owner).title)
        }
        assertEquals(1, writes.renamed.size)
        // the VPS is free again for a run
        assertTrue(owner.run(3, RunRequest(Work.Restart, ours)))
    }

    @Test
    fun `a removal takes the profiles it was told to, and only when it ended well`() {
        val owner = checked(Reports.report(more = Reports.ours("0a1b2c", 1)))
        server.result = { RunResult("failed-cleaned", "stop", "cannot keep its flags", "check the box's disk") }
        assertTrue(owner.run(3, RunRequest(Work.Remove, ours, dropProfiles = listOf(6, 9))))
        assertTrue(writes.dropped.isEmpty())
        server.result = { RunResult("ok", "done", "", "") }
        writes.stays = listOf(9)
        assertTrue(owner.run(3, RunRequest(Work.Remove, ours, dropProfiles = listOf(6, 9))))
        assertEquals(listOf(listOf(6, 9)), writes.dropped)
        assertEquals(listOf("Профиль «Профиль 6» удалён из приложения", "Профиль, на котором сейчас работает туннель, оставлен"), ended(owner).end.notes)
        assertTrue("a removal reads nothing back", server.readBacks.isEmpty() && writes.records.isEmpty())
        assertEquals("Удалено", question()?.title)
    }

    @Test
    fun `a certificate that cannot be had is a note beside a result that stands`() {
        val owner = checked()
        val taken = "the panel keeps its own certificate: TCP 80 is taken (Let's Encrypt checks the address there)"
        server.result = { plan -> if (plan?.action == "le") RunResult("ok", "done", taken, "") else RunResult("ok", "done", "", "") }
        assertTrue(owner.run(3, RunRequest(Work.Create)))
        assertTrue(ended(owner).end.ok)
        // run.sh's reason in the app's words (§0 item 26c); its own, for an end that has no report, in «Логи»
        assertEquals(
            listOf("Сертификат Let's Encrypt не получен, панель осталась на своём: порт TCP 80 занят, а Let's Encrypt проверяет адрес через него. Освободите TCP 80"),
            ended(owner).end.notes,
        )
        assertEquals(taken, ended(owner).end.detail)
        assertTrue(log.all.toString(), log.all.any { it == "ERR Подробно: $taken" })
        assertEquals(1, writes.records.size)
        // one the box would not start is a note too
        server.start = { id, plan -> if (plan.action == "le") StartOutcome.Refused("no systemd-run") else StartOutcome.Started(id) }
        owner.closeResult(3)
        assertTrue(owner.run(3, RunRequest(Work.Create)))
        assertEquals(listOf("Сертификат Let's Encrypt не запрошен — подробности в «Логах»"), ended(owner).end.notes)
        assertEquals("no systemd-run", ended(owner).end.detail)
        assertTrue(ended(owner).end.ok)
    }

    @Test
    fun `one run in the app at a time, and a check of that VPS waits for it`() {
        val release = CountDownLatch(1)
        val following = CountDownLatch(1)
        server.attach = { _, _ ->
            following.countDown()
            release.await(10, TimeUnit.SECONDS)
            Attached.Done(RunResult("ok", "done", "", ""))
        }
        val other = record.copy(index = 4, name = "Берлин", host = "198.51.100.4")
        server.reports = ArrayDeque(listOf(Reports.report(more = Reports.ours("0a1b2c", 1))))
        val owner = owner(CoroutineScope(Dispatchers.IO), listOf(record, other))
        owner.check(3)
        owner.check(4)
        await("both checked") { owner.states.value[3] is VpsState.Checked && owner.states.value[4] is VpsState.Checked }
        assertTrue(owner.run(3, RunRequest(Work.Restart, ours)))
        assertTrue(following.await(10, TimeUnit.SECONDS))
        assertFalse("a second run is not started", owner.run(4, RunRequest(Work.Restart, ours)))
        assertEquals(3 to "Хельсинки", owner.active.value to owner.vpsTitle(owner.active.value))
        assertTrue(owner.busy.value)
        assertNull("a run under way asks nothing", question())
        owner.check(3)
        Thread.sleep(300)
        assertTrue("the run keeps its place", owner.states.value[3] is VpsState.Running)
        assertTrue("and what is kept of it", runFile.isFile && stateFile.readText().contains("state=running"))
        // the record of a VPS a run goes on is never dropped under it
        owner.records(listOf(other))
        assertTrue(owner.states.value[3] is VpsState.Running)
        release.countDown()
        await("the run's end") { owner.states.value[3] is VpsState.Checked }
        assertNull(owner.active.value)
        assertTrue(owner.run(4, RunRequest(Work.Restart, ours)))
    }

    @Test
    fun `«Отменить» before anything was sent ends the work at once, and the session is closed under it`() {
        val inspecting = CountDownLatch(1)
        val release = CountDownLatch(1)
        val owner = checked(scope = CoroutineScope(Dispatchers.IO))
        await("checked") { owner.states.value[3] is VpsState.Checked }
        server.inspect = {
            inspecting.countDown()
            release.await(10, TimeUnit.SECONDS)
        }
        assertTrue(owner.run(3, RunRequest(Work.Create)))
        assertTrue(inspecting.await(10, TimeUnit.SECONDS))
        owner.cancelRun(3)
        // the list, and its question, are back: the choice was not made after all
        assertTrue((owner.states.value[3] as VpsState.Checked).asked)
        assertEquals("Проверка «Хельсинки» готова", question()?.title)
        assertNull(owner.active.value)
        assertEquals(1, server.closes.get())
        release.countDown()
        Thread.sleep(200)
        assertTrue("nothing is started over a session that was left", server.started.isEmpty())
        assertTrue(owner.states.value[3] is VpsState.Checked)
        assertTrue(stateFile.readText().contains("state=choosing"))
    }

    @Test
    fun `«Отменить» while the plan is on its way never closes the session - the run is told to stop the moment it has an id`() {
        val sending = CountDownLatch(1)
        val release = CountDownLatch(1)
        val owner = checked(scope = CoroutineScope(Dispatchers.IO))
        await("checked") { owner.states.value[3] is VpsState.Checked }
        server.start = { id, _ ->
            sending.countDown()
            release.await(10, TimeUnit.SECONDS)
            StartOutcome.Started(id)
        }
        server.result = { RunResult("failed-cleaned", "stage", "cancelled", "nothing to do: the box is as before this run") }
        assertTrue(owner.run(3, RunRequest(Work.Create)))
        assertTrue(sending.await(10, TimeUnit.SECONDS))
        owner.cancelRun(3)
        val run = (owner.states.value[3] as VpsState.Running).run
        assertTrue("asked, and shown as asked", run.cancelling && !run.cancellable)
        assertEquals("the session stays: a run that started over it must be told", 0, server.closes.get())
        assertTrue(server.cancels.isEmpty())
        release.countDown()
        await("the run's end") { owner.states.value[3] is VpsState.Checked }
        assertEquals("told by its id as soon as it had one", listOf(server.started.single().first), server.cancels.toList())
        val end = said(owner)
        assertTrue(end.cancelled)
        assertEquals("Отменено" to "Сервер остался таким, каким был до начала.", RunTexts.title(end) to RunTexts.left(end))
        assertTrue(writes.records.isEmpty())
    }

    @Test
    fun `«Отменить» of a run under way tells the run, and inside its switch is refused`() {
        val following = CountDownLatch(1)
        val release = CountDownLatch(1)
        server.attach = { _, emit ->
            emit(RunEvent.Phase("stage"))
            following.countDown()
            release.await(10, TimeUnit.SECONDS)
            Attached.Done(RunResult("ok", "done", "", ""))
        }
        val owner = checked(Reports.report(more = Reports.ours("0a1b2c", 1)), CoroutineScope(Dispatchers.IO))
        await("checked") { owner.states.value[3] is VpsState.Checked }
        server.cancel = CancelOutcome.Refused("the switch has begun: the run finishes or undoes itself")
        assertTrue(owner.run(3, RunRequest(Work.Restart, ours)))
        assertTrue(following.await(10, TimeUnit.SECONDS))
        owner.cancelRun(3)
        await("the refusal") { server.cancels.size == 1 && !(owner.states.value[3] as VpsState.Running).run.cancelling }
        assertTrue(log.all.toString(), log.all.any { it.startsWith("Отменить уже нельзя") })
        server.cancel = CancelOutcome.Requested
        owner.cancelRun(3)
        await("the request") { server.cancels.size == 2 }
        assertTrue((owner.states.value[3] as VpsState.Running).run.cancelling)
        assertEquals(0, server.closes.get())
        release.countDown()
        await("the run's end") { owner.states.value[3] is VpsState.Checked }
    }

    @Test
    fun `a lost link is made again and the run followed from its first line - its rows are not doubled`() {
        var drops = 2
        val owner = checked(Reports.report(more = Reports.ours("0a1b2c", 1)))
        server.attach = { _, emit ->
            emit(RunEvent.Phase("switch"))
            if (drops-- > 0) throw SshError(SshFailure.CLOSED, "the link dropped")
            emit(RunEvent.Phase("verify"))
            emit(RunEvent.Result(RunResult("ok", "done", "", "")))
            Attached.Done(RunResult("ok", "done", "", ""))
        }
        assertTrue(owner.run(3, RunRequest(Work.Restart, ours)))
        val end = said(owner)
        assertTrue(end.ok)
        assertEquals("a session for each try", 3, server.opens.get())
        assertEquals(1, end.steps.count { it.title == "Переключение" })
        assertEquals(1, server.started.size)
    }

    /**
     * Card p3-create-swg (the operator, 2026-12-16 «Keep reconnecting itself»): a swgPanel removal on a box that answers no SSH
     * for longer than an ordinary run's tries (a small VPS busy with a module build) is followed on by itself to its result.
     */
    @Test
    fun `a swgPanel run keeps reconnecting by itself past an ordinary run's tries`() {
        val swg = "CSQTT_PRE|swg|panel=bare|panel_state=active|node=bare|node_state=active|version=1.8.12|domain=203.0.113.5|port=443|" +
            "base=|panel_url=http://127.0.0.1:8088|node_key=|recovery=0"
        val owner = checked(Reports.report(more = listOf(swg)))
        owner.swgRetryPausesMs = List(6) { 0L }
        var drops = 5
        server.attach = { _, emit ->
            if (drops-- > 0) throw SshError(SshFailure.TIMEOUT, "no answer")
            emit(RunEvent.Result(RunResult("ok", "result", "", "")))
            Attached.Done(RunResult("ok", "result", "", ""))
        }
        assertTrue(owner.run(3, RunRequest(Work.SwgUninstall, swg = SwgSpec(keepData = false))))
        assertEquals("swg-uninstall", server.started.single().second.action)
        await("the removal's end") { owner.states.value[3] is VpsState.Checked || owner.states.value[3] is VpsState.Ended }
        val end = (owner.states.value[3] as? VpsState.Ended)?.end ?: said(owner)
        assertTrue("five drops, more than retryPausesMs's two, and still its result: $end", end.ok)
        assertEquals("the first try and the five after it", 6, server.opens.get())
    }

    /** 2.6.1 item 31: a server that does not come back is not waited for longer than the user wants, in this process or the next. */
    @Test
    fun `«Не ждать» ends the wait for a server that does not answer, and what was cut off by a reboot is asked again`() {
        val swg = "CSQTT_PRE|swg|panel=bare|panel_state=active|node=bare|node_state=active|version=1.8.12|domain=203.0.113.5|port=443|" +
            "base=|panel_url=http://127.0.0.1:8088|node_key=|recovery=0"
        val removal = RunRequest(Work.SwgUninstall, swg = SwgSpec(keepData = false))
        val owner = checked(Reports.report(more = listOf(swg)), CoroutineScope(Dispatchers.IO))
        await("checked") { owner.states.value[3] is VpsState.Checked }
        owner.swgRetryPausesMs = List(40) { 300L }
        server.attach = { _, emit ->
            emit(RunEvent.Phase("uninstall"))
            emit(RunEvent.Beat("the swgPanel uninstaller: quiet 12, stoppable"))
            throw SshError(SshFailure.TIMEOUT, "no answer")
        }
        assertTrue(owner.run(3, removal))
        await("the link lost") { (owner.states.value[3] as? VpsState.Running)?.run?.lost == true }
        val waiting = (owner.states.value[3] as VpsState.Running).run
        assertEquals("what the server said of its silence is old news", null to null, waiting.quiet to waiting.waitingFor)
        owner.stopWaiting(3)
        val left = ended(owner).end
        assertEquals(RunEnd.LOST to "Вы решили не ждать", left.kind to left.cause)
        val opens = server.opens.get()
        Thread.sleep(900)
        assertEquals("no more sign-ins", opens, server.opens.get())
        assertTrue("nothing asked of the run on the server", server.cancels.isEmpty())

        // the next process follows it again, and is told the same
        val next = owner(CoroutineScope(Dispatchers.IO))
        next.swgRetryPausesMs = List(40) { 300L }
        await("followed again") { (next.states.value[3] as? VpsState.Running)?.run?.lost == true }
        // (between two tries the link may just have been made: the button is not there then)
        await("left") { next.stopWaiting(3); (next.states.value[3] as? VpsState.Ended)?.end?.kind == RunEnd.LOST }

        // over a session that is there nothing is left (the review's R2): the run would be followed on beside the card
        val reading = CountDownLatch(1)
        val answer = CountDownLatch(1)
        server.attach = { _, _ -> reading.countDown(); answer.await(10, TimeUnit.SECONDS); throw SshError(SshFailure.TIMEOUT, "no answer") }
        next.followAgain(3)
        assertTrue(reading.await(10, TimeUnit.SECONDS))
        val back = (next.states.value[3] as VpsState.Running).run
        assertFalse(back.lost)
        assertFalse("a tap meant for «Не ждать» stops nothing in the moment the link is back", back.cancellable)
        next.stopWaiting(3)
        assertTrue(next.states.value[3] is VpsState.Running)
        answer.countDown()
        await("left again") { next.stopWaiting(3); (next.states.value[3] as? VpsState.Ended)?.end?.kind == RunEnd.LOST }

        // the server is back after a reboot, with no run at work: cut off, and asked again
        server.attach = { _, _ -> Attached.Interrupted }
        next.followAgain(3)
        await("cut off") { (next.states.value[3] as? VpsState.Ended)?.end?.kind == RunEnd.INTERRUPTED }
        val cut = ended(next).end
        assertTrue(cut.repeats && RunTexts.left(cut)!!.endsWith("«Повторить» доделает начатое."))
        server.attach = null
        assertTrue(next.run(3, cut.request))
        await("asked again") { server.started.size == 2 }
        assertEquals("swg-uninstall", server.started.last().second.action)
    }

    /** 2.6.1 item 31: the install went through while the phone could not reach the server: «Не ждать», then a check, and its panel is there. */
    @Test
    fun `after «Не ждать» a check finds the panel the install made, and its login is kept`() {
        val owner = checked(scope = CoroutineScope(Dispatchers.IO))
        await("checked") { owner.states.value[3] is VpsState.Checked }
        owner.swgRetryPausesMs = List(40) { 300L }
        server.attach = { _, emit ->
            emit(RunEvent.Phase("swg install"))
            throw SshError(SshFailure.TIMEOUT, "no answer")
        }
        val master = com.csqtt.deploy.run.SwgMaster("203.0.113.5", 443, false, "admin482", "helsinki", "203.0.113.5", docker = false)
        assertTrue(owner.run(3, RunRequest(Work.SwgInstall, swg = SwgSpec(master = master)), swgPassword = "S3CRET-pw"))
        await("the link lost, and not waited for") { owner.stopWaiting(3); (owner.states.value[3] as? VpsState.Ended)?.end?.kind == RunEnd.LOST }
        assertTrue("the login waits for the server to be seen", writes.settled.isEmpty() && writes.swgPw == "S3CRET-pw")
        server.reports = ArrayDeque(listOf(Reports.report(more = listOf("CSQTT_PRE|swg|panel=bare|panel_state=active|node=bare|node_state=active|" +
            "version=1.8.12|domain=203.0.113.5|port=443|base=|panel_url=http://127.0.0.1:8088|node_key=|recovery=0"))))
        owner.check(3)
        await("the list, with the panel") { (owner.states.value[3] as? VpsState.Checked)?.box?.swg?.role == com.csqtt.deploy.inspect.SwgHost.Role.MASTER }
        await("its login kept") { writes.settled.toList() == listOf(true) }
    }

    /** 2.6.1 item 31: a silent installer may be stopped, and the card says so; it is not said to undo anything. */
    @Test
    fun `a silent swgPanel installer is said and may be stopped`() {
        val said = CountDownLatch(1)
        val release = CountDownLatch(1)
        val swg = "CSQTT_PRE|swg|panel=bare|panel_state=active|node=bare|node_state=active|version=1.8.12|domain=203.0.113.5|port=443|" +
            "base=|panel_url=http://127.0.0.1:8088|node_key=|recovery=0"
        val owner = checked(Reports.report(more = listOf(swg)), CoroutineScope(Dispatchers.IO))
        await("checked") { owner.states.value[3] is VpsState.Checked }
        val stopped = RunResult("failed-not-rolled-back", "uninstall", "swgPanel's uninstaller was stopped as asked", "try again")
        server.attach = { _, emit ->
            emit(RunEvent.Phase("uninstall"))
            emit(RunEvent.Beat("the swgPanel uninstaller: quiet 6"))
            assertFalse((owner.states.value[3] as VpsState.Running).run.cancellable)
            emit(RunEvent.Beat("the swgPanel uninstaller: quiet 12, stoppable"))
            said.countDown()
            release.await(10, TimeUnit.SECONDS)
            Attached.Done(stopped)
        }
        assertTrue(owner.run(3, RunRequest(Work.SwgUninstall, swg = SwgSpec(keepData = false))))
        assertTrue(said.await(10, TimeUnit.SECONDS))
        val view = (owner.states.value[3] as VpsState.Running).run
        assertTrue(view.cancellable && view.installing)
        assertEquals(Quiet(12, true), view.quiet)
        owner.cancelRun(3)
        // (its line is written once the server has answered, a moment after the server was told)
        await("told") { server.cancels.size == 1 && log.all.any { it.startsWith("Остановка: установщик swgPanel") } }
        assertTrue(log.all.toString(), log.all.any { it.startsWith("Остановка: установщик swgPanel") } && log.all.none { it.startsWith("Отмена:") })
        release.countDown()
        await("its end") { owner.states.value[3] is VpsState.Ended }
        val end = ended(owner).end
        assertEquals("Удаление остановлено" to "Начатое осталось на сервере: «Повторить» доделает его.", RunTexts.title(end) to RunTexts.left(end))
        assertEquals("", RunTexts.shownCause(end))
    }

    @Test
    fun `a link that cannot be made again leaves the run as lost - it is followed again by its id, at once or by the next process`() {
        val owner = checked(Reports.report(more = Reports.ours("0a1b2c", 1)))
        var down = true
        server.attach = { _, emit ->
            if (down) throw SshError(SshFailure.TIMEOUT, "no answer")
            emit(RunEvent.Result(RunResult("ok", "done", "", "")))
            Attached.Done(RunResult("ok", "done", "", ""))
        }
        assertTrue(owner.run(3, RunRequest(Work.Restart, ours, profile = 6)))
        val lost = ended(owner)
        assertEquals(RunEnd.LOST, lost.end.kind)
        assertEquals("Связь с сервером потеряна", question()?.title)
        assertEquals("the first try and the two after it", 3, server.opens.get())
        val runId = server.started.single().first
        assertTrue("the run is still the VPS's: its id is kept", stateFile.readText().contains("run_id=$runId"))
        assertTrue(writes.records.isEmpty())
        // it is not put away while it may still go on
        owner.closeResult(3)
        assertEquals(RunEnd.LOST, ended(owner).end.kind)

        // the next process finds it by its id, by itself
        down = false
        questions.settle("deploy:3")
        val second = owner()
        assertTrue(said(second).ok)
        assertEquals(listOf(Triple(3, 6 as Int?, false)), writes.records)
        assertEquals("nothing is started twice", 1, server.started.size)

        // and «Подключиться снова» does the same in the process that lost it
        down = true
        val third = checked(Reports.report(more = Reports.ours("0a1b2c", 1)))
        assertTrue(third.run(3, RunRequest(Work.Restart, ours)))
        assertEquals(RunEnd.LOST, ended(third).end.kind)
        down = false
        third.followAgain(3)
        assertTrue(said(third).ok)
    }

    /** As sshj reports it: the login was sent, and the server may have counted it. */
    private fun cutSignIn(kind: SshFailure) = SshError(kind, "sign in as root: Exhausted available authentication methods",
        net.schmizz.sshj.userauth.UserAuthException(if (kind == SshFailure.TIMEOUT) java.util.concurrent.TimeoutException("Timeout expired")
        else net.schmizz.sshj.transport.TransportException("Broken transport; encountered EOF")), signingIn = true)

    @Test
    fun `a sign-in cut short is said as that, and not repeated beyond the engine's own second try`() {
        val owner = checked(Reports.report(more = Reports.ours("0a1b2c", 1)))
        for ((kind, words) in listOf(SshFailure.TIMEOUT to "Сервер не ответил вовремя. Сервер занят", SshFailure.CLOSED to "Соединение оборвалось. ")) {
            server.open = { throw cutSignIn(kind) }
            assertTrue(owner.run(3, RunRequest(Work.Restart, ours)))
            assertEquals(RunEnd.NOT_STARTED, ended(owner).end.kind)
            assertTrue(ended(owner).end.cause, ended(owner).end.cause.startsWith(words))
            owner.closeResult(3)
        }
        server.open = {}
        var signIns = 0
        server.attach = { _, _ -> signIns++; throw cutSignIn(SshFailure.TIMEOUT) }
        assertTrue(owner.run(3, RunRequest(Work.Restart, ours)))
        assertEquals(RunEnd.LOST to 1, ended(owner).end.kind to signIns)
    }

    @Test
    fun `a refused sign-in is never tried again, and a changed host key is the user's question`() {
        val owner = checked(Reports.report(more = Reports.ours("0a1b2c", 1)))
        server.open = { throw SshError(SshFailure.AUTH, "permission denied") }
        assertTrue(owner.run(3, RunRequest(Work.Restart, ours)))
        assertEquals(RunEnd.NOT_STARTED, ended(owner).end.kind)
        assertTrue(ended(owner).end.cause, ended(owner).end.cause.startsWith("root@203.0.113.5:22 отверг пароль или ключ"))
        // what sshj said goes to the report, never to the card (§0 item 26c's b3)
        assertEquals("AUTH: permission denied", ended(owner).end.detail)
        assertTrue(RunTexts.report(ended(owner).end, "VPS", "2.6.0").contains("\nПодробно: AUTH: permission denied"))
        assertEquals("the check and the one try", 1, server.opens.get())
        owner.closeResult(3)
        // refused while the run is followed (its session lost and signed in to again): lost at once, never tried again
        server.open = {}
        var signIns = 0
        server.attach = { _, _ -> signIns++; throw SshError(SshFailure.AUTH, "permission denied") }
        assertTrue(owner.run(3, RunRequest(Work.Restart, ours)))
        assertEquals(RunEnd.LOST to 1, ended(owner).end.kind to signIns)
        assertEquals("AUTH: permission denied", ended(owner).end.detail)
        assertEquals(2, server.opens.get())
        server.attach = null
        owner.followAgain(3)
        owner.closeResult(3)
        // sudo that refused its password: the same, its words in the report
        server.open = { throw PrivilegeError(PrivilegeFailure.SUDO_PASSWORD_WRONG, "sudo refused the password") }
        assertTrue(owner.run(3, RunRequest(Work.Restart, ours)))
        assertEquals(RunEnd.NOT_STARTED, ended(owner).end.kind)
        assertTrue(ended(owner).end.cause, ended(owner).end.cause.startsWith("sudo не принял пароль"))
        assertEquals("SUDO_PASSWORD_WRONG: sudo refused the password", ended(owner).end.detail)
        owner.closeResult(3)
        // a key changed while the run is followed: lost, the fingerprints kept with the end and in «Логи» (a lost end's card
        // has no report button); its cause has no final period, and the note's next sentence does not run into it (b5)
        server.open = {}
        server.attach = { _, _ -> throw HostKeyChanged("203.0.113.5", 22, "SHA256:old", "SHA256:new") }
        assertTrue(owner.run(3, RunRequest(Work.Restart, ours)))
        val changed = ended(owner).end
        assertEquals(RunEnd.LOST, changed.kind)
        assertEquals("the SSH host key of 203.0.113.5:22 changed: pinned SHA256:old, presented SHA256:new", changed.detail)
        assertTrue(RunTexts.sentences(listOf(RunTexts.shownCause(changed), RunTexts.left(changed))).contains("доверять ли новому ключу. Работа на сервере идёт"))
        server.attach = null
        owner.followAgain(3)
        owner.closeResult(3)
        server.open = { throw HostKeyChanged("203.0.113.5", 22, "SHA256:old", "SHA256:new") }
        assertTrue(owner.run(3, RunRequest(Work.Restart, ours)))
        assertEquals(VpsState.KeyChanged("203.0.113.5", 22, "SHA256:old", "SHA256:new"), owner.states.value[3])
        assertEquals("SSH-ключ сервера изменился", question()?.title)
        assertNull(owner.active.value)
    }

    @Test
    fun `a run the server cut off is kept as that - a create is continued from the plan its run kept`() {
        val owner = checked()
        server.attach = { _, emit ->
            emit(RunEvent.Phase("stage"))
            Attached.Interrupted
        }
        assertTrue(owner.run(3, RunRequest(Work.Create)))
        val cut = ended(owner).end
        assertEquals(listOf<Any>(RunEnd.INTERRUPTED, "stage", true), listOf(cut.kind, cut.step, cut.resumable))
        assertEquals("Установка прервана", question()?.title)
        assertTrue(stateFile.readText().contains("state=interrupted"))
        assertTrue(writes.records.isEmpty())
        // the next process shows the same, and asks nothing of the server
        questions.settle("deploy:3")
        val second = owner()
        assertEquals(RunEnd.INTERRUPTED to cut.runId, ended(second).end.let { it.kind to it.runId })
        assertEquals(1, server.opens.get())

        // «Продолжить»: the cut run's own plan again, with resume
        server.attach = null
        server.runs = listOf(RunInfo(cut.runId, active = false, result = "", action = "create"))
        server.keptPlan = "action=create\nid=abc123\niface=sqc0\nsubnet=10.77.0.0/24\nudp=41000\nweb=41002\nslot=2\nweb_bind=\npublic_ip=203.0.113.5\npanel_host=203.0.113.5\n"
        assertTrue(second.run(3, RunRequest(Work.Resume, resumeOf = cut.runId)))
        val resumed = server.started.first { it.second.action == "create" && it.second.values["resume"] == "1" }.second
        assertEquals(cut.runId to "abc123", resumed.values["resume_of"] to resumed.values["id"])
        assertTrue(said(second).ok)

        // a restart cut off is not continued: the server is checked instead
        val third = checked(Reports.report(more = Reports.ours("0a1b2c", 1)))
        server.attach = { _, _ -> Attached.Interrupted }
        assertTrue(third.run(3, RunRequest(Work.Restart, ours)))
        assertFalse(ended(third).end.resumable)
    }

    @Test
    fun `a continued create that rolls back says the stock install is back as it was - and so after the process died`() {
        val owner = checked()
        server.attach = { _, emit ->
            emit(RunEvent.Phase("stage"))
            Attached.Interrupted
        }
        assertTrue(owner.run(3, RunRequest(Work.Create)))
        val cut = ended(owner).end
        questions.settle("deploy:3")
        // «Продолжить» of a move (its kept plan has the move's keys: MoveRun.resumePlan): run.sh's `create` rolls back only a
        // move cut off before whose new server does not serve (mv_settle)
        server.attach = null
        server.runs = listOf(RunInfo(cut.runId, active = false, result = "", action = "create"))
        server.keptPlan = "action=create\nid=abc123\niface=sqc0\nsubnet=10.77.0.0/24\nudp=41000\nweb=41002\nslot=2\nweb_bind=\npublic_ip=203.0.113.5\npanel_host=203.0.113.5\n" +
            "move_role=main\nmove_unit=csqtt.service\nmove_store=/etc/csqtt\nmove_container=\n"
        server.result = { RunResult("failed-rolled-back", "recover", "the move cut off before does not serve: sqc-abc123 is not active", "the stock install is back as it was") }
        assertTrue(owner.run(3, RunRequest(Work.Resume, resumeOf = cut.runId)))
        assertEquals("the move's own plan again", "main", server.started.last().second.values["move_role"])
        val move = "Прежняя установка CSQTT возвращена такой, какой была до переноса; база нового сервера сохранена."
        assertEquals("create" to move, ended(owner).end.let { it.action to RunTexts.left(it) })
        assertEquals(move, RunTexts.left(ended(owner()).end))
        // an update's way back is to the build before
        val update = checked(Reports.report(more = Reports.ours("0a1b2c", 1, version = "2.5.9")))
        server.result = { RunResult("failed-rolled-back", "verify", "the new build does not serve: sqc-0a1b2c is not active", "") }
        assertTrue(update.run(3, RunRequest(Work.Update, ours)))
        assertEquals("update" to "Сервер возвращён к прежней сборке, его база не тронута.", ended(update).end.let { it.action to RunTexts.left(it) })
    }

    @Test
    fun `a panel on 127_0_0_1 alone gets no certificate's run and no note`() {
        // «Восстановить» of a store kept from a server whose panel listened on 127.0.0.1 alone: a restore always asks for a
        // certificate, and the read-back after it says the panel is the loopback's (§0 item 26c's b6)
        val kept = "CSQTT_INV|store|dir=/var/lib/sanityprotocol/csqtt/0a1b2c|files=csqtt.db,env,unit.saved,manifest.json|lock=none|" +
            "schema=table:client_groups|env_keys=CSQTT_WEB_PASS|public_ip=|domain=|kept_flags=--listen 0.0.0.0:41111 --web-port 41222 --web-bind 127.0.0.1 " +
            "--config-dir /var/lib/sanityprotocol/csqtt/0a1b2c --instance sqc-0a1b2c --iface sqc1 --instance-slot 1|kept_release=2.6.0-0a1b2c3d"
        val owner = checked(Reports.report(more = listOf(kept)))
        val store = (owner.states.value[3] as VpsState.Checked).box.entries.single { e -> e.offers.any { it.action == com.csqtt.deploy.plan.Action.RESTORE } }
        server.reports = ArrayDeque(listOf(Reports.report(more = listOf(kept)), Reports.report(more = Reports.ours("0a1b2c", 1))))
        server.connection = {
            Connection("203.0.113.5", 41111, 41222, "127.0.0.1", "MainPass16chars00", "admin", "WebPass20characters0", "abcdef123456", "ab".repeat(32), panelHost = "203.0.113.5")
        }
        assertTrue(owner.run(3, RunRequest(Work.Restore, store.installation.name)))
        assertEquals(listOf("restore"), server.started.map { it.second.action })
        val end = said(owner)
        assertTrue(end.ok)
        assertEquals(emptyList<String>(), end.notes)
        assertEquals(1, writes.records.size)
    }

    @Test
    fun `a run whose start never reached the box is said as not started`() {
        val owner = checked(Reports.report(more = Reports.ours("0a1b2c", 1)))
        // the link drops while the plan is sent; the box, asked by the id, has no such run
        server.start = { _, _ -> throw SshError(SshFailure.CLOSED, "the link dropped") }
        server.attach = { _, _ -> Attached.NotFound }
        assertTrue(owner.run(3, RunRequest(Work.Restart, ours)))
        assertEquals(RunEnd.NOT_STARTED, ended(owner).end.kind)
        assertTrue(ended(owner).end.cause.startsWith("Работа на сервере не началась"))
        // what was kept before the run's id is kept again: the check's list and its question
        assertFalse(runFile.exists())
        assertTrue(stateFile.readText().contains("state=choosing"))
        assertEquals(1, ended(owner).box!!.entries.size)

        // a later process that finds only the id of a run the box does not have keeps nothing
        val asked = checked(Reports.report(more = Reports.ours("0a1b2c", 1)))
        var hold = true
        server.start = { id, _ -> StartOutcome.Started(id) }
        server.attach = { _, _ -> if (hold) throw SshError(SshFailure.AUTH, "denied") else Attached.NotFound }
        assertTrue(asked.run(3, RunRequest(Work.Restart, ours)))
        assertEquals(RunEnd.LOST, ended(asked).end.kind)
        hold = false
        questions.settle("deploy:3")
        val later = owner()
        assertEquals(RunEnd.NOT_STARTED, ended(later).end.kind)
        assertFalse(runFile.exists() || stateFile.exists())
    }

    @Test
    fun `a start the link cut is sent again by its id, and one that went through after all is followed as its own`() {
        // 2.6.1 item 13 (b): the files go up over the phone's network; the link drops twice, and the box, asked by the id
        // over a new session, has no such run — so nothing began there and the same start goes again, in the same tap
        val owner = checked(Reports.report(more = Reports.ours("0a1b2c", 1)))
        val ids = mutableListOf<String>()
        server.start = { id, _ ->
            ids += id
            if (ids.size <= 2) throw SshError(SshFailure.CLOSED, "\"dd of=/tmp/tmp.X/core bs=65536\": the link stopped carrying data for 30 s")
            StartOutcome.Started(id)
        }
        var follows = 0
        server.attach = { _, onEvent ->
            if (follows++ < 2) Attached.NotFound else RunResult("ok", "done", "", "").let { onEvent(RunEvent.Result(it)); Attached.Done(it) }
        }
        assertTrue(owner.run(3, RunRequest(Work.Restart, ours)))
        assertTrue(said(owner).ok)
        assertEquals("one run, its id kept, three tries", 1, ids.toSet().size)
        assertEquals(3, ids.size)
        assertTrue(log.all.toString(), log.all.any { it == "Работа не дошла до сервера: отправляю ещё раз (3 из 3)" })
        // each try's reason is in «Логи», the link's own words
        assertEquals(2, log.all.count { it.startsWith("ERR Запуск на сервере не прошёл: CLOSED: \"dd of=/tmp/tmp.X/core") })

        // a try sent again finds the run an earlier one did start after all (its reply was what the link lost): its own
        val again = checked(Reports.report(more = Reports.ours("0a1b2c", 1)))
        ids.clear()
        follows = 0
        server.start = { id, _ ->
            ids += id
            if (ids.size == 1) throw SshError(SshFailure.CLOSED, "the link dropped") else StartOutcome.Busy(id)
        }
        server.attach = { _, onEvent ->
            if (follows++ < 1) Attached.NotFound else RunResult("ok", "done", "", "").let { onEvent(RunEvent.Result(it)); Attached.Done(it) }
        }
        assertTrue(again.run(3, RunRequest(Work.Restart, ours)))
        assertTrue(said(again).ok)
    }

    @Test
    fun `a start the box itself refused is said as that and not sent again, and a link that never held says how many tries`() {
        // 2.6.1 item 13 (a): a full /tmp ends the upload with dd's own words; another try would only meet it again
        val owner = checked(Reports.report(more = Reports.ours("0a1b2c", 1)))
        var tries = 0
        server.start = { _, _ ->
            tries++
            throw SshError(SshFailure.OTHER, "writing /tmp/tmp.X/core failed: dd: error writing '/tmp/tmp.X/core': No space left on device")
        }
        server.attach = { _, _ -> Attached.NotFound }
        assertTrue(owner.run(3, RunRequest(Work.Restart, ours)))
        val end = ended(owner).end
        assertEquals(RunEnd.NOT_STARTED, end.kind)
        assertEquals(1, tries)
        assertEquals("Работа на сервере не началась: в /tmp на сервере не хватило места. На сервере ничего не изменено. Освободите место и повторите", end.cause)
        assertTrue(end.detail, end.detail.endsWith("No space left on device"))
        // what its try left in the box's /tmp is removed over the session that found no run (the review's F2)
        assertEquals(1, server.cleans.get())
        // no room in either for the bytes: said before any byte went
        server.start = { _, _ -> throw SshError(SshFailure.OTHER, "no room for the upload: /tmp has 12 MB free, /var/tmp 9 MB, 17 MB needed") }
        val roomless = checked(Reports.report(more = Reports.ours("0a1b2c", 1)))
        assertTrue(roomless.run(3, RunRequest(Work.Restart, ours)))
        assertEquals("Работа на сервере не началась: на сервере не хватает места: в /tmp свободно 12 МБ, в /var/tmp — 9 МБ, а нужно 17 МБ. " +
            "На сервере ничего не изменено. Освободите место и повторите", ended(roomless).end.cause)
        // the link drops at every try: the link, and how many tries it had
        tries = 0
        server.start = { _, _ -> tries++; throw SshError(SshFailure.CLOSED, "the link dropped") }
        val dropping = checked(Reports.report(more = Reports.ours("0a1b2c", 1)))
        assertTrue(dropping.run(3, RunRequest(Work.Restart, ours)))
        assertEquals(3, tries)
        assertEquals("Работа на сервере не началась: связь оборвалась раньше — попыток: 3. На сервере ничего не изменено", ended(dropping).end.cause)
        // an upload past its deadline: a link that slow would run out the same way at every try — not sent again (the review's F1)
        tries = 0
        server.start = { _, _ -> tries++; throw SshError(SshFailure.TIMEOUT, "\"dd of=/tmp/tmp.X/core bs=65536\" did not finish in 600 s") }
        val slow = checked(Reports.report(more = Reports.ours("0a1b2c", 1)))
        assertTrue(slow.run(3, RunRequest(Work.Restart, ours)))
        assertEquals(1, tries)
        assertEquals("Работа на сервере не началась: сервер не ответил вовремя. На сервере ничего не изменено. Сервер занят или связь с ним " +
            "медленная: повторите позже", ended(slow).end.cause)
    }

    @Test
    fun `a start the box answered whose log cannot be read here is left as lost, never as nothing changed`() {
        // 2.6.1 item 13 (a): the run goes on at the box; «На сервере ничего не изменено» would be false
        val owner = checked(Reports.report(more = Reports.ours("0a1b2c", 1)))
        server.attach = { _, _ -> Attached.NotFound }
        assertTrue(owner.run(3, RunRequest(Work.Restart, ours)))
        val end = ended(owner).end
        assertEquals(RunEnd.LOST, end.kind)
        assertEquals("Работа на сервере запущена, но её ход отсюда не читается", end.cause)
        assertTrue("its record kept: the run is followed again by its id", runFile.exists())
    }

    @Test
    fun `how the core went to the box is in the run's log and its report`() {
        // 2.6.1 item 13: the box fetched it, or it goes from here, with why the box could not
        val owner = checked(Reports.report(more = Reports.ours("0a1b2c", 1, version = "2.5.9")))
        server.way = com.csqtt.deploy.run.CoreWay.Fetched("https://github.com/SanityProtocol/csqtt/releases/download/v2.6.0/csqtt-linux-amd64")
        assertTrue(owner.run(3, RunRequest(Work.Update, ours)))
        said(owner)
        assertTrue(log.all.contains("Ядро CSQTT сервер скачал сам: https://github.com/SanityProtocol/csqtt/releases/download/v2.6.0/csqtt-linux-amd64"))
        server.way = com.csqtt.deploy.run.CoreWay.Uploaded("curl: (28) Connection timed out after 15001 milliseconds")
        val later = checked(Reports.report(more = Reports.ours("0a1b2c", 1, version = "2.5.9")))
        assertTrue(later.run(3, RunRequest(Work.Update, ours)))
        said(later)
        assertTrue(log.all.toString(), log.all.contains("Ядро CSQTT уходит на сервер отсюда (0,0 МБ); сервер сам его не скачал: curl: (28) Connection timed out after 15001 milliseconds"))
    }

    @Test
    fun `an update's core is fetched by the box where the run's inspection reached its file, else it goes from here`() {
        val url = "https://github.com/SanityProtocol/csqtt/releases/download/v2.6.0/csqtt-linux-amd64"
        val old = Reports.ours("0a1b2c", 1, version = "2.5.9")
        val owner = checked(Reports.report(more = old))
        server.reports = ArrayDeque(listOf(Reports.report(more = old + "CSQTT_PRE|reach|host=github.com|url=$url|dns=1|https=ok"), Reports.report(more = Reports.ours("0a1b2c", 1))))
        assertTrue(owner.run(3, RunRequest(Work.Update, ours)))
        said(owner)
        assertEquals(url, server.reaches.first().last())
        assertEquals(url, server.started.single().second.coreUrl)
        // a release not out yet (404): the client's upload
        server.started.clear()
        val later = checked(Reports.report(more = old))
        server.reports = ArrayDeque(listOf(Reports.report(more = old + "CSQTT_PRE|reach|host=github.com|url=$url|dns=1|https=missing"), Reports.report(more = Reports.ours("0a1b2c", 1))))
        assertTrue(later.run(3, RunRequest(Work.Update, ours)))
        said(later)
        assertNull(server.started.single().second.coreUrl)
    }

    @Test
    fun `a server moves into Docker and back, and an undone move says it works as before`() {
        val url = "https://github.com/SanityProtocol/csqtt/releases/download/v2.6.0/csqtt-rootfs-amd64.tar.gz"
        fun box(docker: Boolean, reach: String = "host=github.com|url=$url") = Reports.report(more = Reports.ours("0a1b2c", 1).map { line ->
            when {
                !docker -> line
                line.startsWith("CSQTT_INV|unit|") -> "CSQTT_INV|ctr|id=c0ffee|name=sanity-csqtt-0a1b2c|image=sanity-csqtt:2.6.0-0123abcd|state=running|pid=4242|restarts=0|exit=0|" +
                    "policy=unless-stopped|net=host|labels=|flags=--listen 0.0.0.0:41111 --web-port 41222 --config-dir /var/lib/sanityprotocol/csqtt/0a1b2c --instance sqc-0a1b2c " +
                    "--iface sqc1 --instance-slot 1 --host-tuning off|mounts=/var/lib/sanityprotocol/csqtt/0a1b2c:/var/lib/sanityprotocol/csqtt/0a1b2c|runtime=docker"
                else -> line.replace("env,manifest.json", "env,manifest.json,docker")
            }
        } + "CSQTT_PRE|reach|$reach|dns=1|https=ok") {
            if (it.startsWith("CSQTT_PRE|docker|")) "CSQTT_PRE|docker|bin=/usr/bin/docker|version=27.3.1|flavour=docker-ce|enabled=enabled|active=active|rootless=0" else it
        }
        fun offered(owner: DeployOwner) = InstanceViews.of((owner.states.value[3] as VpsState.Checked).box, 3, "203.0.113.5", emptyList()).single().more.map { it.action }
        // the row's own question, agreed to
        fun move(owner: DeployOwner, action: com.csqtt.deploy.plan.Action) = (owner.states.value[3] as VpsState.Checked).box.let { b ->
            owner.run(3, Confirmations.of(b, InstanceViews.of(b, 3, "203.0.113.5", emptyList()).single(), action, 0, "203.0.113.5")!!.request)
        }

        val owner = checked(box(docker = false))
        assertTrue(com.csqtt.deploy.plan.Action.INTO_DOCKER in offered(owner) && com.csqtt.deploy.plan.Action.OUT_OF_DOCKER !in offered(owner))
        server.reports = ArrayDeque(listOf(box(docker = false), box(docker = true)))
        assertTrue(move(owner, com.csqtt.deploy.plan.Action.INTO_DOCKER))
        assertEquals("Перенесён в Docker", RunTexts.title(said(owner)))
        assertEquals(url, server.reaches.first().first())
        assertEquals("convert" to "docker", server.started.last().second.let { it.action to it.values["mode"] })
        assertTrue(com.csqtt.deploy.plan.Action.OUT_OF_DOCKER in offered(owner) && com.csqtt.deploy.plan.Action.INTO_DOCKER !in offered(owner))

        server.reports = ArrayDeque(listOf(box(docker = true), box(docker = false)))
        assertTrue(move(owner, com.csqtt.deploy.plan.Action.OUT_OF_DOCKER))
        assertEquals("Вынесен из Docker", RunTexts.title(said(owner)))
        assertEquals("convert" to "systemd", server.started.last().second.let { it.action to it.values["mode"] })

        // undone: the cause in Russian, and that the server works
        server.reports = ArrayDeque(listOf(box(docker = false)))
        server.result = { RunResult("failed-rolled-back", "roll back", "sqc-0a1b2c does not serve in its new mode: its container sanity-csqtt-0a1b2c is not running: exec format error", "") }
        assertTrue(move(owner, com.csqtt.deploy.plan.Action.INTO_DOCKER))
        val undone = ended(owner).end
        assertEquals("convert", undone.action)
        assertEquals("Сервер работает как прежде, его база не тронута.", RunTexts.left(undone))
    }

    @Test
    fun `the owner's certificate files are put by a run of their own, and Let's Encrypt is asked for only once they are used no more`() {
        val files = com.csqtt.deploy.run.CertFiles("/etc/ssl/private/full.pem", "/etc/ssl/private/key.pem")
        val box = Reports.report(more = Reports.ours("0a1b2c", 1))
        val owner = checked(box)
        server.reports = ArrayDeque(listOf(box))
        server.result = { RunResult("ok", "done", "own certificate: В файле нет промежуточного сертификата: укажите fullchain.pem", "") }
        assertTrue(owner.run(3, RunRequest(Work.Certificate, ours, cert = CertSpec(files, "vpn.example.net"))))
        val put = ended(owner).end
        assertEquals("Сертификат поставлен", RunTexts.title(put))
        assertEquals(listOf("В файле нет промежуточного сертификата: укажите fullchain.pem"), put.notes)
        val plan = server.started.single().second
        assertEquals(listOf("cert", "0a1b2c", files.chain, files.key, "vpn.example.net"),
            listOf(plan.action) + listOf("id", "cert_from", "cert_key", "panel_host").map { plan.values[it] })
        assertFalse("no path of theirs in the report", "/etc/ssl" in (listOf(put.detail, put.cause) + put.log + put.notes).joinToString("\n"))

        server.result = { RunResult("ok", "done", "", "") }
        assertTrue(owner.run(3, RunRequest(Work.Certificate, ours, cert = CertSpec(null))))
        assertEquals("Файлы больше не используются", RunTexts.title(said(owner)))
        assertEquals(listOf("cert", "cert", "le"), server.started.map { it.second.action })
    }

    @Test
    fun `a server put back with its owner's certificate files is asked no Let's Encrypt one`() {
        val owner = checked(Reports.report(more = Reports.ours("0a1b2c", 1)))
        server.connection = {
            Connection("203.0.113.5", 41111, 41222, null, "MainPass16chars00", "admin", "WebPass20characters0", "abcdef123456", "ab".repeat(32), panelHost = "vpn.example.net",
                certFiles = com.csqtt.deploy.run.CertFiles("/etc/ssl/full.pem", "/etc/ssl/key.pem"))
        }
        // (the run whose certificate is asked for by the same line as a restore's: files used no more, then found again)
        assertTrue(owner.run(3, RunRequest(Work.Certificate, ours, cert = CertSpec(null))))
        said(owner)
        assertEquals(listOf("cert"), server.started.map { it.second.action })
    }

    @Test
    fun `a process that died between a result's two writes shows the result, and follows nothing`() {
        val owner = checked(Reports.report(more = Reports.ours("0a1b2c", 1)))
        server.result = { RunResult("failed-rolled-back", "verify", "the panel answered 502", "") }
        assertTrue(owner.run(3, RunRequest(Work.Restart, ours)))
        val end = ended(owner).end
        // the record holds the result; the engine's state is made the run's again, as a death in between leaves it
        stateFile.writeText("state=running\nrun_id=${end.runId}\nphase=verify\npercent=80\nwaiting_for=\n")
        val opens = server.opens.get()
        questions.settle("deploy:3")
        val later = owner()
        assertEquals(end, ended(later).end)
        assertEquals(opens, server.opens.get())
        assertTrue(stateFile.readText().contains("state=finished"))

        // a good end, said once, is its list in the next process: never a card that stands (§0 item 26)
        server.result = { RunResult("ok", "done", "", "") }
        assertTrue(later.run(3, RunRequest(Work.Restart, ours)))
        val good = said(later)
        stateFile.writeText("state=running\nrun_id=${good.runId}\nphase=verify\npercent=80\nwaiting_for=\n")
        questions.settle("deploy:3")
        val third = owner()
        assertEquals(false, (third.states.value[3] as VpsState.Checked).asked)
        assertNull(question())
        assertEquals(opens + 1, server.opens.get())
        assertTrue(stateFile.readText().contains("state=finished"))
    }

    @Test
    fun `«Журнал» reads an installation's lines, or says why it could not`() {
        val owner = checked(Reports.report(more = Reports.ours("0a1b2c", 1)))
        owner.readJournal(3, ours, "0a1b2c")
        assertEquals(JournalView(3, ours, lines = listOf("line one", "line two")), owner.journal.value)
        server.open = { throw SshError(SshFailure.TIMEOUT, "no answer") }
        owner.readJournal(3, ours, "0a1b2c")
        assertTrue(owner.journal.value!!.failure!!, owner.journal.value!!.failure!!.startsWith("203.0.113.5:22 не отвечает"))
        owner.closeJournal()
        assertNull(owner.journal.value)
    }
    @Test
    fun `a step after the run's end that keeps failing is tried a bounded number of times`() {
        // the review's F3: a read-back that times out after every attach was signed in to again for ever
        val owner = checked(Reports.report(more = Reports.ours("0a1b2c", 1)))
        server.connection = { throw SshError(SshFailure.TIMEOUT, "no answer") }
        assertTrue(owner.run(3, RunRequest(Work.Restart, ours)))
        assertEquals(RunEnd.LOST, ended(owner).end.kind)
        assertEquals("the first session and the two tries the test allows", 3, server.opens.get())
    }

    @Test
    fun `the certificate's plan sent over a link that drops is followed by its id - never sent twice`() {
        // the review's F2
        val owner = checked()
        var leStarts = 0
        server.start = { id, plan ->
            if (plan.action == "le" && ++leStarts == 1) throw SshError(SshFailure.CLOSED, "the link dropped")
            StartOutcome.Started(id)
        }
        assertTrue(owner.run(3, RunRequest(Work.Create)))
        assertTrue(said(owner).ok)
        assertEquals(1, leStarts)
        assertEquals(1, writes.records.size)
    }

    @Test
    fun `two runs kept as going on at a start - one is followed, the other is said as lost and followed on asking`() {
        // the review's F4
        val other = record.copy(index = 4, name = "Берлин", host = "198.51.100.4")
        server.reports = ArrayDeque(listOf(Reports.report(more = Reports.ours("0a1b2c", 1))))
        val first = owner(entries = listOf(record, other))
        first.check(3)
        first.check(4)
        var down = true
        server.attach = { _, _ -> if (down) throw SshError(SshFailure.TIMEOUT, "no answer") else Attached.Done(RunResult("ok", "done", "", "")) }
        assertTrue(first.run(3, RunRequest(Work.Restart, ours)))
        assertTrue(first.run(4, RunRequest(Work.Restart, ours)))
        assertEquals(RunEnd.LOST to RunEnd.LOST, (first.states.value[3] as VpsState.Ended).end.kind to (first.states.value[4] as VpsState.Ended).end.kind)
        down = false
        val later = owner(entries = listOf(record, other))
        val followed = listOf(3, 4).single { later.states.value[it] is VpsState.Checked }
        assertTrue("one followed to its end", said(later, followed).ok)
        val waiting = listOf(3, 4).single { (later.states.value[it] as? VpsState.Ended)?.end?.kind == RunEnd.LOST }
        later.followAgain(waiting)
        assertTrue(said(later, waiting).ok)
    }

    @Test
    fun `a run followed again is drawn as followed once its lines come, and «Отменить» goes once the server's work is over`() {
        // the review's F6 and F10
        val owner = checked(Reports.report(more = Reports.ours("0a1b2c", 1)), CoroutineScope(Dispatchers.IO))
        await("checked") { owner.states.value[3] is VpsState.Checked }
        var down = true
        val following = CountDownLatch(1)
        val release = CountDownLatch(1)
        server.attach = { _, emit ->
            if (down) throw SshError(SshFailure.TIMEOUT, "no answer")
            emit(RunEvent.Phase("verify"))
            following.countDown()
            release.await(10, TimeUnit.SECONDS)
            Attached.Done(RunResult("ok", "done", "", ""))
        }
        val reading = CountDownLatch(1)
        val readRelease = CountDownLatch(1)
        assertTrue(owner.run(3, RunRequest(Work.Restart, ours)))
        await("lost") { (owner.states.value[3] as? VpsState.Ended)?.end?.kind == RunEnd.LOST }
        down = false
        server.connection = {
            reading.countDown()
            readRelease.await(10, TimeUnit.SECONDS)
            Connection("203.0.113.5", 41111, 41222, null, "MainPass16chars00", "admin", "w", "p", null)
        }
        owner.followAgain(3)
        assertTrue(following.await(10, TimeUnit.SECONDS))
        await("the run's line") { (owner.states.value[3] as? VpsState.Running)?.run?.phase == "verify" }
        assertFalse((owner.states.value[3] as VpsState.Running).run.lost)
        assertTrue((owner.states.value[3] as VpsState.Running).run.cancellable)
        release.countDown()
        assertTrue(reading.await(10, TimeUnit.SECONDS))
        assertFalse("the server's work is over", (owner.states.value[3] as VpsState.Running).run.cancellable)
        readRelease.countDown()
        await("the end") { owner.states.value[3] is VpsState.Checked }
        assertTrue(server.cancels.isEmpty())
    }

    @Test
    fun `a run cancelled while its session opens - the session is closed the moment it opens, and nothing is done over it`() {
        // red-green R17
        val opening = CountDownLatch(1)
        val release = CountDownLatch(1)
        val owner = checked(Reports.report(more = Reports.ours("0a1b2c", 1)), CoroutineScope(Dispatchers.IO))
        await("checked") { owner.states.value[3] is VpsState.Checked }
        var inspected = 0
        server.open = {
            opening.countDown()
            release.await(10, TimeUnit.SECONDS)
        }
        server.inspect = { inspected++ }
        assertTrue(owner.run(3, RunRequest(Work.Restart, ours)))
        assertTrue(opening.await(10, TimeUnit.SECONDS))
        owner.cancelRun(3)
        assertTrue(owner.states.value[3] is VpsState.Checked)
        release.countDown()
        await("closed") { server.closes.get() == 1 }
        Thread.sleep(200)
        assertEquals(0 to 0, inspected to server.started.size)
    }

    @Test
    fun `a refused «Продолжить» leaves the run cut off - put away or the process dead, «Продолжить» is offered again`() {
        // the verify's N3
        val owner = checked()
        server.attach = { _, emit ->
            emit(RunEvent.Phase("stage"))
            Attached.Interrupted
        }
        assertTrue(owner.run(3, RunRequest(Work.Create)))
        val cut = ended(owner).end
        server.attach = null
        // the box now: the half-made instance listed, its disk full (a stop that is freed again)
        server.reports = ArrayDeque(listOf(Reports.report(more = Reports.ours("abc123", 2)) { line ->
            if (line.startsWith("CSQTT_PRE|disk|")) "CSQTT_PRE|disk|root_kb=1000|varlib_kb=1000|opt_kb=1000|docker_kb=" else line
        }))
        server.runs = listOf(RunInfo(cut.runId, active = false, result = "", action = "create"))
        server.keptPlan = "action=create\nid=abc123\niface=sqc0\nsubnet=10.77.0.0/24\nudp=41000\nweb=41002\nslot=2\nweb_bind=\npublic_ip=203.0.113.5\npanel_host=203.0.113.5\n"
        assertTrue(owner.run(3, RunRequest(Work.Resume, resumeOf = cut.runId)))
        assertEquals(RunEnd.NOT_STARTED, ended(owner).end.kind)
        assertTrue(stateFile.readText().contains("state=interrupted"))
        owner.closeResult(3)
        assertEquals(RunEnd.INTERRUPTED to true, ended(owner).end.let { it.kind to it.resumable })
        questions.settle("deploy:3")
        assertEquals(RunEnd.INTERRUPTED to true, ended(owner()).end.let { it.kind to it.resumable })
    }

    // ── «Создать новый»'s form and «Вход без пароля» (P3 B4b-2) ──────────────────────────────────────────────────

    private val formPasswords = com.csqtt.deploy.run.Credentials("FormMain16chars00", "boss", "FormWebPass20chars00", "abcdef123456")

    private fun nameFacts(vararg names: Pair<String, List<String>>) =
        com.csqtt.deploy.run.NameFacts(checked = true, own = setOf("10.0.2.15"), names = names.toMap())

    @Test
    fun `a form the server refused is the run's «Не начато», each field's reason kept for «Изменить», over the form's proposal`() {
        // card p3-alone-stays: the form does not wait for the server (the operator: the install screen at once)
        val owner = checked()
        val draft = (owner.states.value[3] as VpsState.Checked).box.draft!!
        server.names = { nameFacts("vpn.example.net" to listOf("198.51.100.9")) }
        val spec = CreateSpec.of(draft).copy(panel = "vpn.example.net")
        assertTrue(owner.run(3, RunRequest(Work.Create, create = spec), formPasswords))
        val ended = ended(owner)
        assertEquals(RunEnd.NOT_STARTED, ended.end.kind)
        assertEquals("Адрес панели: Домен ведёт на другой адрес (198.51.100.9)", ended.end.cause)
        assertEquals(mapOf("panel" to "Домен ведёт на другой адрес (198.51.100.9)"), ended.end.fields)
        assertEquals("what was sent, for «Изменить»", spec, ended.end.request.create)
        assertEquals("the form's proposal is the one it opens with again", draft, ended.box?.draft)
        assertTrue("nothing was started on the server", server.started.isEmpty())
        assertNull(owner.active.value)
        // nothing ran, so no run's record holds it: a process that starts again shows the list the form was opened over
        assertEquals(draft, (owner().states.value[3] as VpsState.Checked).box.draft)
    }

    @Test
    fun `a Docker run's inspection asks for the image file of the box's architecture`() {
        val owner = checked()
        val draft = (owner.states.value[3] as VpsState.Checked).box.draft!!
        assertTrue(owner.run(3, RunRequest(Work.Create, create = CreateSpec.of(draft).copy(docker = true)), formPasswords))
        ended(owner)
        // and the core's own file after it, which the box fetches first where it reaches it (2.6.1 item 13)
        assertEquals(listOf("https://github.com/SanityProtocol/csqtt/releases/download/v2.6.0/csqtt-rootfs-amd64.tar.gz",
            "https://github.com/SanityProtocol/csqtt/releases/download/v2.6.0/csqtt-linux-amd64"), server.reaches.last())
    }

    @Test
    fun `a form's run takes the form's passwords and its certificate switch`() {
        val owner = checked()
        val draft = (owner.states.value[3] as VpsState.Checked).box.draft!!
        server.reports = ArrayDeque(listOf(Reports.report(), Reports.report(more = Reports.ours(draft.id, 2))))
        assertTrue(owner.run(3, RunRequest(Work.Create, create = CreateSpec.of(draft).copy(le = false, connect = "198.51.100.7")), formPasswords))
        assertEquals("no certificate's run: the form said none", listOf("create"), server.started.map { it.second.action })
        val plan = server.started.single().second
        assertEquals(listOf("FormMain16chars00", "FormWebPass20chars00"), listOf(plan.secrets["main_password"], plan.secrets["web_pass"]))
        assertEquals(listOf("boss", "198.51.100.7"), listOf(plan.values["web_user"], plan.values["public_ip"]))
        assertTrue(said(owner).ok)
        // nothing of the form's passwords is kept with the run
        for (secret in listOf("FormMain16chars00", "FormWebPass20chars00")) assertFalse(secret, runFile.readText().contains(secret))
        assertTrue(runFile.readText().contains("198.51.100.7"))
    }

    @Test
    fun `«Вход без пароля» saves the key first, signs in by it before the password goes, and a root login drops it`() {
        writes.order = java.util.concurrent.CopyOnWriteArrayList()
        val owner = owner()
        assertTrue(owner.keyOn(3))
        val work = owner.keyWork.value!!
        assertEquals(listOf<Any?>(false, null), listOf(work.busy, work.failure))
        assertEquals("Вход без пароля включён: пароль root на телефоне больше не хранится", work.done)
        assertEquals(listOf("pending", "install", "use"), writes.order)
        assertEquals(listOf("pending 3", "use 3 drop=true"), writes.keys)
        assertEquals("by the password, then by the key alone", listOf("password ssh-secret-word"), server.signIns.take(1))
        assertTrue(server.signIns[1], server.signIns[1].startsWith("key "))
        assertEquals(1, server.keyLines.size)

        // a sudo login keeps its password: sudo asks for it
        writes.keys.clear()
        server.root = false
        owner.keyWork.value = null
        assertTrue(owner.keyOn(3))
        assertEquals(listOf("pending 3", "use 3 drop=false"), writes.keys)
    }

    @Test
    fun `a key that does not sign in is taken off again and the password stays`() {
        server.refuse = { if (it.byKey) SshError(SshFailure.AUTH, "publickey refused") else null }
        val owner = owner()
        assertTrue(owner.keyOn(3))
        val work = owner.keyWork.value!!
        assertTrue(work.failure!!, work.failure!!.startsWith("вход по ключу не удался") && work.failure!!.endsWith("Ключ убран, вход по паролю остался"))
        // one «Логи» line for it, with what sshj said
        assertEquals(listOf("ERR Вход без пароля: ${work.failure} (AUTH: publickey refused)"), log.all.filter { it.startsWith("ERR Вход без пароля") })
        assertEquals(listOf("pending 3"), writes.keys)
        assertEquals(2, server.keyLines.size)
        assertTrue(server.keyLines[1].startsWith("remove "))
        // a pending key kept from that try is the one the next try takes: no second line
        access = access.copy(pendingKey = "-----BEGIN OPENSSH PRIVATE KEY-----\nAAAA\n-----END OPENSSH PRIVATE KEY-----\n", pendingPub = "AAAAC3NzaPENDING")
        server.refuse = { null }
        writes.keys.clear()
        owner.keyWork.value = null
        assertTrue(owner.keyOn(3))
        assertEquals("add AAAAC3NzaPENDING", server.keyLines[2])
        assertEquals(listOf("use 3 drop=true"), writes.keys)
    }

    @Test
    fun `«Отключить вход без пароля» signs in with the password first, and only then takes the key off`() {
        access = access.copy(byKey = true, privateKey = "app-key", password = "", appKeyPub = "AAAAC3NzaAPPKEY")
        server.refuse = { if (!it.byKey && it.password != "root-pass") SshError(SshFailure.AUTH, "password refused") else null }
        val owner = owner()
        assertTrue(owner.keyOff(3, "wrong"))
        assertTrue(owner.keyWork.value!!.failure!!.endsWith("Ключ приложения остался, вход без пароля работает"))
        assertTrue("nothing was taken off", server.keyLines.isEmpty() && writes.keys.isEmpty())
        owner.keyWork.value = null
        assertTrue(owner.keyOff(3, "root-pass"))
        assertEquals(listOf("remove AAAAC3NzaAPPKEY"), server.keyLines)
        assertEquals(listOf("drop 3 root-pass"), writes.keys)
        assertEquals("password root-pass", server.signIns.last())
        assertNull(owner.keyWork.value!!.failure)
    }

    @Test
    fun `no check or run starts on a VPS while its key's sign-in goes on - the deletion's too`() {
        val gate = CountDownLatch(1)
        val opened = CountDownLatch(1)
        server.open = { opened.countDown(); gate.await(10, TimeUnit.SECONDS) }
        val owner = owner(CoroutineScope(Dispatchers.IO))
        assertTrue(owner.keyOn(3))
        assertTrue(opened.await(10, TimeUnit.SECONDS))
        assertFalse("a run waits", owner.run(3, RunRequest(Work.Restart, ours)))
        val checkerCalled = java.util.concurrent.atomic.AtomicBoolean()
        owner.checker = Checker { _, _, _, _ -> checkerCalled.set(true); server.reports.first() }
        owner.check(3)
        Thread.sleep(300)
        assertFalse("a check waits: it never signs in", checkerCalled.get())
        assertFalse("a second key's work waits", owner.keyOff(3, "pw"))
        gate.countDown()
        await("the key's work ends") { owner.keyWork.value?.busy == false }

        // «Удалить из приложения»'s sign-in is one too (the review's F7)
        access = access.copy(byKey = true, privateKey = "app-key", password = "", appKeyPub = "AAAAC3NzaAPPKEY")
        val held = CountDownLatch(1)
        val inside = CountDownLatch(1)
        server.open = { inside.countDown(); held.await(10, TimeUnit.SECONDS) }
        val removal = Thread { kotlinx.coroutines.runBlocking { owner.removeAppKey(3) } }.also { it.start() }
        assertTrue(inside.await(10, TimeUnit.SECONDS))
        assertFalse("a run waits for the deletion's sign-in", owner.run(3, RunRequest(Work.Restart, ours)))
        // a deletion tapped again meanwhile tries nothing, and says so: its VPS is not deleted yet (the verify's N1)
        assertNull(kotlinx.coroutines.runBlocking { owner.removeAppKey(3) })
        held.countDown()
        removal.join(10_000)
        assertNull("nothing is left marked as going on", owner.keyWork.value)
    }

    @Test
    fun `a key's failure is said in the box's own words, and a record with no password is told what is missing`() {
        server.installFails = SshError(SshFailure.OTHER, "authorized_keys: error cannot write /root/.ssh/authorized_keys")
        val owner = owner()
        assertTrue(owner.keyOn(3))
        assertEquals(
            "на сервере ключ не записан: не удалось записать /root/.ssh/authorized_keys. Проверьте, есть ли место на диске сервера",
            owner.keyWork.value!!.failure,
        )
        assertTrue(log.all.toString(), log.all.any { it.endsWith("(authorized_keys: error cannot write /root/.ssh/authorized_keys)") })
        server.installFails = null
        owner.keyWork.value = null
        writes.keys.clear()
        access = access.copy(password = "")
        assertTrue(owner.keyOn(3))
        assertEquals("нужен пароль: впишите его в «Доступ по SSH» и проверьте сервер", owner.keyWork.value!!.failure)
        assertTrue("nothing was saved or signed in to", writes.keys.isEmpty())
        // a key that could not be taken off is said as that (the review's F6)
        owner.keyWork.value = null
        access = access.copy(byKey = true, privateKey = "app-key", password = "", appKeyPub = "AAAAC3NzaAPPKEY")
        server.removeFails = SshError(SshFailure.OTHER, "authorized_keys: error cannot remove /root/.ssh/authorized_keys")
        assertTrue(owner.keyOff(3, "root-pass"))
        assertEquals(
            "с сервера ключ не убран: не удалось удалить /root/.ssh/authorized_keys. Ключ приложения остался, вход без пароля работает",
            owner.keyWork.value!!.failure,
        )
    }

    @Test
    fun `a server in the app's folders under a name the app does not work with is offered nothing, and a tap on it says why`() {
        // the operator's screenshot (2026-12-09) was «Починить» of a hand-made instance the engine would not take; since P3 plan
        // §0 item 26b its name, vkcard, is one the app takes (HandmadeTest), and one it does not is offered nothing (D2) — a tap
        // the check before it had offered ends with the list's note, refused before the engine (its own refusal: RunCausesTest)
        val owner = checked(Reports.report(more = Reports.ours("vk_card", 1, state = "activating")))
        assertTrue(owner.run(3, RunRequest(Work.Repair, "sanity-csqtt-vk_card.service")))
        val end = ended(owner).end
        assertEquals(RunEnd.NOT_STARTED, end.kind)
        assertEquals("Сервер изменился с последней проверки: для sanity-csqtt-vk_card.service это действие больше не предлагается " +
            "(Сервер в папках приложения, приложение с ним не работает: он сделан не так, как делает приложение, или его папками пользуется другой сервер)", end.cause)
        assertTrue(server.started.isEmpty())
    }

    @Test
    fun `a typed name the box could not be asked about is said on the result`() {
        val owner = checked()
        val draft = (owner.states.value[3] as VpsState.Checked).box.draft!!
        server.reports = ArrayDeque(listOf(Reports.report(), Reports.report(more = Reports.ours(draft.id, 2))))
        server.names = { com.csqtt.deploy.run.NameFacts(checked = false, own = emptySet(), names = emptyMap()) }
        assertTrue(owner.run(3, RunRequest(Work.Create, create = CreateSpec.of(draft).copy(panel = "vpn.example.net"))))
        val end = ended(owner).end
        assertTrue(end.ok)
        assertTrue(end.notes.toString(), end.notes.contains("Домен vpn.example.net не проверен: на сервере нет getent"))
    }

    @Test
    fun `the VPS deleted from the app takes the app's key off the server first, and says when it could not`() {
        access = access.copy(byKey = true, privateKey = "app-key", password = "", appKeyPub = "AAAAC3NzaAPPKEY")
        val owner = owner()
        assertEquals(true, kotlinx.coroutines.runBlocking { owner.removeAppKey(3) })
        assertEquals(listOf("remove AAAAC3NzaAPPKEY"), server.keyLines)
        assertEquals("the record forgets the key: «Вернуть» brings back one that asks for the password", listOf("drop 3 kept"), writes.keys)
        server.refuse = { SshError(SshFailure.TIMEOUT, "no answer") }
        writes.keys.clear()
        assertEquals(false, kotlinx.coroutines.runBlocking { owner.removeAppKey(3) })
        assertTrue(writes.keys.isEmpty())
    }

    // ── §0 item 26: «Сервер» made plain ──────────────────────────────────────────────────────────────────────────

    /**
     * Change 2 (the operator, 2026-12-09: «display it for 5 seconds or so, and then hide»): a run that ended well is said
     * once — no question, its record closed at once, the list under it asking nothing — and no process brings it back.
     */
    @Test
    fun `a good end is said once - no question, its record closed, nothing after the process died`() {
        val owner = checked(Reports.report(more = Reports.ours("0a1b2c", 1)))
        assertTrue(owner.run(3, RunRequest(Work.Restart, ours, profile = 6)))
        assertEquals(false, (owner.states.value[3] as VpsState.Checked).asked)
        assertNull(question())
        assertFalse(owner.states.value[3]!!.waits)
        assertEquals(listOf<Any?>(3, "Хельсинки", "Перезапущен"), owner.goodEnd.value!!.let { listOf(it.vps, it.title, RunTexts.title(it.end)) })
        assertTrue(RunRecord.decode(runFile.readText())!!.closed)

        // another process: the list, asking nothing, and nothing said again
        val second = owner()
        assertEquals(false, (second.states.value[3] as VpsState.Checked).asked)
        assertNull(question())
        assertNull(second.goodEnd.value)
    }

    /**
     * Change 1 (Q1: «one tap to a running VPN»): «Подключиться» of a server with no profile on the phone reads the server
     * back, writes the profile and — the app in front, the tunnel as the user left it — asks the shell to pick it and
     * start the VPN; it is said once, with no result to put away.
     */
    @Test
    fun `«Подключиться» with no profile on the phone ends with the pick and the start`() {
        val owner = checked(Reports.report(more = Reports.ours("0a1b2c", 1)))
        writes.written = RecordWritten(7, "Хельсинки", made = true)
        assertTrue(owner.run(3, RunRequest(Work.Connect, ours), connects = true))
        assertTrue(server.started.isEmpty())
        assertEquals(listOf(Triple(3, null as Int?, false)), writes.records)
        assertEquals(3 to 7, owner.connects.value!!.let { it.vps to it.profile })
        assertNull(question())
        assertEquals("Профиль «Хельсинки» создан", RunTexts.title(owner.goodEnd.value!!.end))
        // Q6: «Обновить с сервера» of «Главная» (the server refused the password) ends the same way
        owner.connects.value = null
        phone = listOf(ServerProfile(6, "Мой сервер", "203.0.113.5", 41111, 3))
        writes.written = RecordWritten(6, "Мой сервер", made = false)
        assertTrue(owner.run(3, RunRequest(Work.Connect, profile = 6), connects = true))
        assertEquals(6, owner.connects.value?.profile)
    }

    /**
     * Change 1, the plan review's rounds 2–4: the start is the user's own tap's — never after the tunnel was touched
     * meanwhile (stopped, started, another profile picked), never with the app in the background, never for «Обновить с
     * сервера» of a card, nor a read-back that wrote nothing. The profile is written all the same.
     */
    @Test
    fun `no start after the tunnel was touched, in the background, for «Обновить с сервера», or with no profile written`() {
        val owner = checked(Reports.report(more = Reports.ours("0a1b2c", 1)))
        // started meanwhile; another profile picked meanwhile, the tunnel off
        for (meanwhile in listOf(TunnelAt(on = true, profile = 9, connection = 9), TunnelAt(on = false, profile = 6, connection = 9))) {
            hold.now = TunnelAt(on = false, profile = 6, connection = 6)
            server.inspect = { hold.now = meanwhile }
            assertTrue(owner.run(3, RunRequest(Work.Connect, ours), connects = true))
            assertNull(meanwhile.toString(), owner.connects.value)
        }
        // stopped meanwhile
        hold.now = TunnelAt(on = true, profile = 6, connection = 6)
        server.inspect = { hold.now = TunnelAt(on = false, profile = 6, connection = 6) }
        assertTrue(owner.run(3, RunRequest(Work.Connect, ours), connects = true))
        assertNull(owner.connects.value)
        assertEquals("the profile is written all the same", 3, writes.records.size)
        // Q6: «Обновить с сервера» of «Главная», the tunnel started meanwhile: read back, and not started over the user's
        phone = listOf(ServerProfile(6, "Мой сервер", "203.0.113.5", 41111, 3))
        hold.now = TunnelAt(on = false, profile = 6, connection = 6)
        server.inspect = { hold.now = TunnelAt(on = true, profile = 6, connection = 6) }
        assertTrue(owner.run(3, RunRequest(Work.Connect, profile = 6), connects = true))
        assertEquals(4, writes.records.size)
        assertNull(owner.connects.value)
        phone = emptyList()
        server.inspect = {}
        // the app behind another
        front = false
        assertTrue(owner.run(3, RunRequest(Work.Connect, ours), connects = true))
        assertNull(owner.connects.value)
        front = true
        // «Обновить с сервера» of a card reads back and starts nothing; nor does any work but a read-back
        assertTrue(owner.run(3, RunRequest(Work.Connect, ours, profile = 6)))
        assertNull(owner.connects.value)
        assertTrue(owner.run(3, RunRequest(Work.Restart, ours, profile = 6), connects = true))
        assertNull(owner.connects.value)
        // a read-back that wrote no profile is «Не начато»: nothing to connect
        writes.written = null
        assertTrue(owner.run(3, RunRequest(Work.Connect, ours), connects = true))
        assertEquals(RunEnd.NOT_STARTED, ended(owner).end.kind)
        assertNull(owner.connects.value)
    }

    /**
     * Change 3 and Q5 (the operator, 2026-12-09: «Save it»): what waits is called for on «Главная» and in the notifications
     * until its VPS is on the screen once; seen, it stays seen in the next process; «!» stays with it. A run that ends
     * while its VPS is on the screen raises nothing at all; a new run's result is a new thing to see.
     */
    @Test
    fun `what waits is seen once its VPS is on the screen, and stays seen in the next process`() {
        val owner = checked(Reports.report(more = Reports.ours("0a1b2c", 1, version = "2.5.9")))
        server.result = { RunResult("failed-rolled-back", "packages", "apt: another process holds the dpkg lock", "") }
        assertTrue(owner.run(3, RunRequest(Work.Update, ours)))
        assertEquals(
            Question(
                "deploy:3", QuestionPlace.Server, "Не удалось обновить сервер", "Хельсинки · шаг «Установка пакетов»", "Открыть", Tone.Danger,
                // the notice's rows name no VPS: it is the header (card p3-notices-look, the review's F2)
                notice = "Не удалось обновить сервер" to "шаг «Установка пакетов»",
            ),
            question(),
        )
        owner.onScreen.value = setOf(3)
        assertNull(question())
        assertTrue(owner.states.value[3]!!.waits)
        owner.onScreen.value = emptySet()
        assertNull("seen once is seen", question())
        assertTrue(RunRecord.decode(runFile.readText())!!.seen)
        val second = owner()
        assertNull(question())
        assertTrue("«!» stays while the card does", second.states.value[3]!!.waits)

        // a new run, ended while its VPS is on the screen: nothing called for anywhere else
        second.onScreen.value = setOf(3)
        assertTrue(second.run(3, RunRequest(Work.Update, ours)))
        assertNull(question())
        // and ended with the VPS off the screen: called for, a new thing to see
        second.onScreen.value = emptySet()
        assertTrue(second.run(3, RunRequest(Work.Update, ours)))
        assertEquals("Не удалось обновить сервер", question()?.title)
        assertFalse(RunRecord.decode(runFile.readText())!!.seen)
    }

    /**
     * Change 3: a lost run seen on the screen, then followed again to an end with its VPS off the screen, is a new thing
     * to see — the mark the loss stored in the run's record is not carried to its end, in this process or the next.
     */
    @Test
    fun `a lost run seen, then followed to its end off the screen, is called for again`() {
        val owner = checked(Reports.report(more = Reports.ours("0a1b2c", 1)))
        var attached: Attached? = null
        server.attach = { _, _ -> attached ?: throw SshError(SshFailure.TIMEOUT, "no answer") }
        assertTrue(owner.run(3, RunRequest(Work.Restart, ours)))
        assertEquals(RunEnd.LOST, ended(owner).end.kind)
        owner.onScreen.value = setOf(3)
        owner.onScreen.value = emptySet()
        assertTrue("the loss, seen", RunRecord.decode(runFile.readText())!!.seen && question() == null)
        attached = Attached.Done(RunResult("failed-rolled-back", "verify", "the panel answered 502", ""))
        owner.followAgain(3)
        assertEquals("Не удалось перезапустить сервер", question()?.title)
        questions.settle("deploy:3")
        val second = owner()
        assertEquals("in the next process too", "Не удалось перезапустить сервер", question()?.title)

        // cut off after a loss that was seen: the same
        second.closeResult(3)
        attached = null
        assertTrue(second.run(3, RunRequest(Work.Restart, ours)))
        assertEquals(RunEnd.LOST, ended(second).end.kind)
        second.onScreen.value = setOf(3)
        second.onScreen.value = emptySet()
        attached = Attached.Interrupted
        second.followAgain(3)
        assertEquals("Работа на сервере прервана", question()?.title)
        questions.settle("deploy:3")
        owner()
        assertEquals("in the next process too", "Работа на сервере прервана", question()?.title)
    }

    /** Change 3 and Q5: a check's list, seen, asks nothing of «Главная» in the next process; a new check asks again. */
    @Test
    fun `a check's list seen stays seen in the next process, and a new check asks again`() {
        val owner = checked()
        assertEquals("Проверка «Хельсинки» готова", question()?.title)
        owner.onScreen.value = setOf(3)
        assertNull(question())
        assertTrue(stateFile.readText().contains("seen=1"))
        val second = owner()
        assertNull(question())
        assertTrue("the list still asks: no action was chosen", (second.states.value[3] as VpsState.Checked).asked)
        second.check(3)
        assertEquals("Проверка «Хельсинки» готова", question()?.title)
        assertFalse(stateFile.readText().contains("seen=1"))
    }

    /**
     * §0 item 26a (the operator, 2026-12-09: «Gone once seen»): «Сервер»'s «!» for a check's list stands only until its VPS
     * was on the screen, in the next process too; a check that ends with its VPS on the screen raises none at all. A result
     * that did not end well and a changed host key keep it after they were seen, until dealt with.
     */
    @Test
    fun `a check's list says «!» until its VPS is on the screen, a failure and a changed key until dealt with`() {
        // a check that ends off the screen: «!» until the VPS is shown
        val owner = checked()
        assertTrue((owner.states.value[3] as VpsState.Checked).asked)
        assertTrue(mark(owner))
        owner.onScreen.value = setOf(3)
        assertFalse("seen: no «!»", mark(owner))
        owner.onScreen.value = emptySet()
        assertFalse(mark(owner))
        assertFalse("seen in the process before", mark(owner()))

        // a check that ends with its VPS on the screen: nothing to call for
        val next = owner()
        next.onScreen.value = setOf(3)
        server.reports = ArrayDeque(listOf(Reports.report()))
        next.check(3)
        assertTrue((next.states.value[3] as VpsState.Checked).asked)
        assertFalse(mark(next))
        next.onScreen.value = emptySet()
        assertFalse(mark(next))

        // a run that did not end well, and a changed host key: «!» stays after they were seen
        val failed = checked(Reports.report(more = Reports.ours("0a1b2c", 1, version = "2.5.9")))
        server.result = { RunResult("failed-rolled-back", "packages", "apt: another process holds the dpkg lock", "") }
        assertTrue(failed.run(3, RunRequest(Work.Update, ours)))
        failed.onScreen.value = setOf(3)
        assertTrue("a failure says «!» until it is put away", mark(failed))
        failed.onScreen.value = emptySet()
        failed.checker = Checker { _, _, _, _ -> throw HostKeyChanged("203.0.113.5", 22, "SHA256:old", "SHA256:new") }
        failed.check(3)
        assertTrue(failed.states.value[3] is VpsState.KeyChanged)
        failed.onScreen.value = setOf(3)
        assertTrue("a changed key says «!» until it is answered", mark(failed))
    }

    /** An owner whose access read waits on [gate] once [slow] says so: the window between check() and its first state. */
    private fun slowOwner(gate: CountDownLatch, slow: () -> Boolean): DeployOwner =
        DeployOwner(
            questions, dir, NoPins,
            { if (slow()) kotlinx.coroutines.withContext(Dispatchers.IO) { gate.await(5, TimeUnit.SECONDS) }; access },
            { Reports.CARRIED }, log, CoroutineScope(Dispatchers.Unconfined), now = { Reports.NOW * 1000 }, writes = writes,
            core = { core }, tunnel = hold, profiles = { phone }, foreground = { front },
        ).also { owner ->
            owner.opener = server
            owner.retryPausesMs = listOf(0, 0)
            owner.outside = { OutsideCheck(udp = reachable == null, panel = PanelAnswer.Status(200)) }
            owner.checker = Checker { _, _, _, _ -> server.reports.first() }
            owner.records(listOf(record))
        }

    private fun checkEnded(owner: DeployOwner) {
        val until = System.currentTimeMillis() + 5_000
        while ((owner.busy.value || owner.states.value[3] !is VpsState.Checked) && System.currentTimeMillis() < until) Thread.sleep(10)
        assertTrue(owner.states.value[3] is VpsState.Checked)
        Thread.sleep(300) // end() writes the state before ask() writes the question
    }

    /**
     * §0 item 26a, the review's F1: a re-check from «Изменить доступ» — the form closes over the old list while the access is
     * still read, and that look marks the list the check is about to replace. The mark goes with the list it marks, cleared
     * where the check takes its place: a new list nobody saw says «!» and is asked on «Главная».
     */
    @Test
    fun `a re-check from the access form that ends off the screen calls for its new list`() {
        val gate = CountDownLatch(1)
        var slow = false
        val owner = slowOwner(gate) { slow }
        owner.check(3)
        owner.onScreen.value = setOf(3) // the list, seen
        assertFalse(mark(owner))
        owner.onScreen.value = emptySet() // «Изменить доступ»: the access form over the list
        slow = true
        owner.check(3) // «Проверить сервер»: the check started, its access still being read
        owner.onScreen.value = setOf(3) // the form closed: the VPS on the screen again, the old list still shown
        owner.onScreen.value = emptySet() // the user goes to «Главная» while the check runs
        gate.countDown()
        checkEnded(owner)
        assertTrue("a new list nobody saw: «!» on «Сервер»", mark(owner))
        assertEquals("and its question on «Главная»", "Проверка «Хельсинки» готова", question()?.title)
    }

    /** §0 item 26a, the review's F1: the same re-check watched to its end is seen, and stays seen in the next process. */
    @Test
    fun `a re-check from the access form watched to its end stays seen in the next process`() {
        val gate = CountDownLatch(1)
        var slow = false
        val owner = slowOwner(gate) { slow }
        owner.check(3)
        owner.onScreen.value = setOf(3)
        owner.onScreen.value = emptySet()
        slow = true
        owner.check(3)
        owner.onScreen.value = setOf(3) // the form closed; the user stays and watches the check to its end
        gate.countDown()
        checkEnded(owner)
        assertFalse("watched to its end: no «!»", mark(owner))
        assertFalse("seen, in the next process too", mark(owner()))
    }

    /**
     * Change 3 and Q5: a changed host key goes from «Главная» once its VPS is on the screen, and stays seen in the next
     * process (the engine keeps the mark with the question: the review's F2) — its «!» stays until it is answered.
     */
    @Test
    fun `a changed host key seen on the screen is no longer called for, in the next process either`() {
        val owner = owner()
        owner.checker = Checker { _, _, _, _ -> throw HostKeyChanged("203.0.113.5", 22, "SHA256:old", "SHA256:new") }
        owner.check(3)
        assertEquals("SSH-ключ сервера изменился" to Tone.Warn, question()?.let { it.title to it.tone })
        owner.onScreen.value = setOf(3)
        assertNull(question())
        assertTrue(owner.states.value[3]!!.waits)
        assertTrue(stateFile.readText().contains("seen=1"))
        val second = owner()
        assertNull("seen in the process before", question())
        assertTrue(second.states.value[3] is VpsState.KeyChanged)
    }

    /**
     * Change 3 and Q5: a lost run seen on the screen, followed again by the next process and lost again, is the same loss —
     * not called for again (the review's F3); a new run's loss still is.
     */
    @Test
    fun `a lost run seen is not called for again when the next process loses it again`() {
        val owner = checked(Reports.report(more = Reports.ours("0a1b2c", 1)))
        server.attach = { _, _ -> throw SshError(SshFailure.TIMEOUT, "no answer") }
        assertTrue(owner.run(3, RunRequest(Work.Restart, ours)))
        assertEquals("Связь с сервером потеряна", question()?.title)
        owner.onScreen.value = setOf(3)
        owner.onScreen.value = emptySet()
        assertNull(question())
        val second = owner()
        assertEquals("followed again, and lost again", RunEnd.LOST, ended(second).end.kind)
        assertNull("the same loss, seen in the process before", question())
        // put away by a new run: its loss is news
        server.attach = null
        second.followAgain(3)
        server.attach = { _, _ -> throw SshError(SshFailure.TIMEOUT, "no answer") }
        assertTrue(second.run(3, RunRequest(Work.Restart, ours)))
        assertEquals("Связь с сервером потеряна", question()?.title)
    }

    /**
     * Change 1 and Q6: «Повторить» of a «Подключиться» that ended badly is the same tap — it reads the server back and starts
     * the VPN (the review's F1), in this process and after a death; one of «Обновить с сервера» of a card starts nothing.
     */
    @Test
    fun `«Повторить» of a failed «Подключиться» is the one tap again`() {
        val owner = checked(Reports.report(more = Reports.ours("0a1b2c", 1)))
        // refused before anything was read: the tap is kept with that end too
        server.open = { throw SshError(SshFailure.AUTH, "permission denied") }
        assertTrue(owner.run(3, RunRequest(Work.Connect, ours), connects = true))
        assertEquals(RunEnd.NOT_STARTED to true, ended(owner).end.let { it.kind to it.connects })
        server.open = {}
        server.connection = { throw ReadBackFailed("the read-back has no udp_port") }
        assertTrue(owner.run(3, RunRequest(Work.Connect, ours), connects = true))
        val failed = ended(owner).end
        assertEquals(RunEnd.NOT_STARTED to true, failed.kind to failed.connects)
        assertTrue("kept with the result", (owner().states.value[3] as VpsState.Ended).end.connects)
        server.connection = { Connection("203.0.113.5", 41111, 41222, null, "MainPass16chars00", "admin", "w", "p", null) }
        assertTrue(owner.run(3, failed.request, connects = failed.connects))
        assertEquals(3 to 7, owner.connects.value!!.let { it.vps to it.profile })
        // «Обновить с сервера» of a card, failed: its «Повторить» reads back alone
        owner.connects.value = null
        server.connection = { throw ReadBackFailed("the read-back has no udp_port") }
        assertTrue(owner.run(3, RunRequest(Work.Connect, ours, profile = 6)))
        assertFalse(ended(owner).end.connects)
    }

    // ---- card p3-swg-connect: «Подключиться» on a swgPanel server with no profile on the phone ----------------------------

    private fun panelOk(data: org.json.JSONObject) = com.csqtt.deploy.run.SwgRelayed.Answer(200, org.json.JSONObject().put("ok", true)
        .put("panel", org.json.JSONObject().put("version", "1.8.12").put("url", "https://203.0.113.5")).put("data", data).toString())

    private fun aMaster(): String {
        val key = "c".repeat(64)
        server.panel = { _, path ->
            when {
                path == "pair" -> panelOk(org.json.JSONObject().put("token", "swgat_test"))
                path == "nodes?key=$key" || path == "nodes/n1" -> panelOk(org.json.JSONObject().put("id", "n1").put("name", "Хельсинки")
                    .put("servers", org.json.JSONArray().put(org.json.JSONObject().put("iface", "csqtt1").put("port", 56002).put("build", "2.6.0-1").put("state", "running"))))
                path == "nodes/n1/csqtt/csqtt1/device" -> panelOk(org.json.JSONObject().put("host", "203.0.113.5").put("port", 56002)
                    .put("password", "DevPass16chars000").put("hashes", org.json.JSONArray()))
                else -> com.csqtt.deploy.run.SwgRelayed.Answer(404, "{}")
            }
        }
        return "CSQTT_PRE|swg|panel=bare|panel_state=active|node=bare|node_state=active|version=1.8.12|domain=203.0.113.5|port=443|" +
            "base=|panel_url=http://127.0.0.1:8088|node_key=$key|recovery=0|kept=|acme=0"
    }

    @Test
    fun `a swgPanel server's connect gets this phone's device in the run and hands its profile to the VPN start`() {
        val owner = checked(Reports.report(more = listOf(aMaster())))
        owner.outsideUdp = { _, _, _ -> true }
        assertTrue(owner.run(3, RunRequest(Work.SwgConnect, "csqtt1"), connects = true))
        // the panel and the node found in the run, from the box: nothing asked before it (the plan review's round 3)
        await("its end") { owner.connects.value != null || owner.states.value[3] is VpsState.Ended }
        assertEquals(owner.states.value[3].toString(), 3 to 9, owner.connects.value!!.let { it.vps to it.profile })
        assertEquals(listOf(SwgRef("vps:3", "n1", "csqtt1")), writes.swgWritten.toList())
        // nothing made on the server: no create, no port
        assertFalse(server.panelCalls.toString(), server.panelCalls.any { it == "POST nodes/n1/csqtt" })
        assertTrue(server.panelCalls.contains("POST nodes/n1/csqtt/csqtt1/device"))
    }

    @Test
    fun `a swgPanel server's refresh rewrites its profile and starts no VPN`() {
        val owner = checked(Reports.report(more = listOf(aMaster())))
        owner.outsideUdp = { _, _, _ -> true }
        assertTrue(owner.run(3, RunRequest(Work.SwgConnect, "csqtt1"), connects = false))
        await("its end") { writes.swgWritten.isNotEmpty() && owner.busy.value.not() }
        assertNull(owner.connects.value)
        assertEquals("csqtt1", writes.swgWritten.single().iface)
    }

    /** The review's F1: a node that does not run the server (stopped in the panel) keeps the profile and starts no VPN. */
    @Test
    fun `a swgPanel server the panel holds stopped is no VPN start`() {
        val owner = checked(Reports.report(more = listOf(aMaster())))
        owner.outsideUdp = { _, _, _ -> true }
        val running = server.panel
        server.panel = { method, path ->
            if (path == "nodes/n1") panelOk(org.json.JSONObject().put("id", "n1").put("servers", org.json.JSONArray()
                .put(org.json.JSONObject().put("iface", "csqtt1").put("port", 56002).put("state", "stopped"))))
            else running(method, path)
        }
        assertTrue(owner.run(3, RunRequest(Work.SwgConnect, "csqtt1"), connects = true))
        await("its end") { writes.swgWritten.isNotEmpty() && !owner.busy.value }
        assertNull("no VPN start", owner.connects.value)
        assertEquals("the profile kept", "csqtt1", writes.swgWritten.single().iface)
        // one look at the node, never the 3-minute wait of a server made now
        assertEquals(1, server.panelCalls.count { it == "GET nodes/n1" })
    }

    // ---- card p3-swg-actions: «Перезапустить» and «Удалить» of a swgPanel server, through its panel ------------------------

    /** The node behind [aMaster]'s panel: csqtt1 on the box ([pid]; null: gone) and in the panel ([listed], [devices]; null: an older panel). */
    private inner class Node(var pid: Int? = 9, var listed: Boolean = true, var devices: Int? = 3) {
        var online = true
        /** What the node does when it syncs after the call; what the panel answers instead of taking it. */
        var act: (String) -> Unit = { if (it == "restart") pid = 10 else pid = null }
        var answer: (String) -> com.csqtt.deploy.run.SwgRelayed? = { null }
        val asked = java.util.concurrent.CopyOnWriteArrayList<String>()

        private fun json() = org.json.JSONObject().put("id", "n1").put("name", "Хельсинки").put("servers", org.json.JSONArray().apply {
            if (listed) put(org.json.JSONObject().put("iface", "csqtt1").put("port", 56002).put("state", "running").apply { devices?.let { put("devices", it) } })
        })

        fun report(): String = Reports.report(more = listOf(master) + (pid?.let { listOf(
            "CSQTT_INV|unit|id=swg-csqtt-csqtt1.service|load=loaded|active=active|sub=running|result=success|status=0|restarts=0|pid=$it|" +
                "file_state=enabled|fragment=/etc/systemd/system/swg-csqtt-csqtt1.service|exec=/opt/swg-csqtt/csqtt1/csqtt|exec_ok=1|" +
                "flags=--listen 0.0.0.0:56002 --iface csqtt1|pre=|pre_status=|env=",
            "CSQTT_INV|proc|pid=$it|exe=/opt/swg-csqtt/csqtt1/csqtt|deleted=0|comm=csqtt|unit=swg-csqtt-csqtt1.service|ctr=|tun=csqtt1|sha=|" +
                "flags=--listen 0.0.0.0:56002 --iface csqtt1") } ?: emptyList()))

        private val master = aMaster()

        init {
            val rest = server.panel
            server.panel = { method, path ->
                val op = path.removePrefix("nodes/n1/csqtt/csqtt1/")
                when {
                    path == "nodes/n1" || path.startsWith("nodes?key=") -> panelOk(json())
                    op == "restart" || op == "delete" -> {
                        asked += op
                        answer(op) ?: panelOk(org.json.JSONObject().put("iface", "csqtt1").put("online", online)).also {
                            if (op == "delete") listed = false
                            if (online) act(op)
                        }
                    }
                    else -> rest(method, path)
                }
            }
            // each look at the box is the box as it is then
            server.inspect = { server.reports = ArrayDeque(listOf(report())) }
        }
    }

    private fun refusal(status: Int, code: String, error: String = "x") = com.csqtt.deploy.run.SwgRelayed.Answer(status,
        org.json.JSONObject().put("ok", false).put("panel", org.json.JSONObject().put("version", "1.8.14")).put("code", code).put("error", error).toString())

    private fun acting(node: Node) = checked(node.report()).also { it.swgActLooks = 3; it.swgActLookMs = 1 }

    /** The run's end, whether it stands as a result or was said once. */
    private fun over(owner: DeployOwner): RunEnd {
        await("its end") { !owner.busy.value && (owner.goodEnd.value != null || owner.states.value[3] is VpsState.Ended) }
        return owner.goodEnd.value?.end ?: ended(owner).end
    }

    @Test
    fun `a swgPanel server's restart is over when the box runs another process of it`() {
        val node = Node()
        val owner = acting(node)
        assertTrue(owner.run(3, RunRequest(Work.SwgRestart, "csqtt1")))
        val end = over(owner)
        assertEquals("ok" to "Перезапущен", end.kind to RunTexts.title(end))
        assertEquals(listOf("restart"), node.asked.toList())
        assertEquals("no run of ours on the box", 0, server.started.size)
        assertEquals("the rows have the panel's own look", 3, owner.swgNodes.value[3]!!.servers.single().devices)
    }

    @Test
    fun `a restart the node did not do is never said to be done`() {
        val still = Node().apply { act = {} }
        val end = over(acting(still).also { assertTrue(it.run(3, RunRequest(Work.SwgRestart, "csqtt1"))) })
        assertEquals(RunEnd.WAITS, end.kind)
        assertTrue(end.toString(), RunTexts.title(end)!!.contains("ещё не выполнила") && end.notes.any { "через минуту" in it })
    }

    @Test
    fun `a delete is over when the box has the server no more, and its profile goes when asked`() {
        val node = Node()
        val owner = acting(node)
        assertTrue(owner.run(3, RunRequest(Work.SwgRemove, "csqtt1")))
        val end = over(owner)
        assertEquals("ok" to "Удалено", end.kind to RunTexts.title(end))
        assertEquals(listOf("delete"), node.asked.toList())
        assertEquals(emptyList<Any>(), owner.swgNodes.value[3]!!.servers)
    }

    @Test
    fun `a delete with the node away is said as the panel's, and the row left on the box is leaving`() {
        val node = Node().apply { online = false }
        val owner = acting(node)
        assertTrue(owner.run(3, RunRequest(Work.SwgRemove, "csqtt1")))
        val end = over(owner)
        assertEquals(RunEnd.WAITS, end.kind)
        assertTrue(end.toString(), end.notes.any { "не на связи" in it })
        val box = (owner.states.value[3] as VpsState.Ended).box!!
        assertEquals(SwgRows.Acts(leaving = true), SwgRows.acts(owner.swgNodes.value[3], box.swg!!.servers.single()))
    }

    @Test
    fun `a delete whose answer is lost is asked again, and gone already is done`() {
        val node = Node()
        node.answer = { op ->
            if (node.asked.size > 1) refusal(404, "not_found", "no such server")
            else { node.listed = false; node.act(op); com.csqtt.deploy.run.SwgRelayed.Failed("timed out") }
        }
        val owner = acting(node)
        assertTrue(owner.run(3, RunRequest(Work.SwgRemove, "csqtt1")))
        assertEquals("ok", over(owner).kind)
        assertEquals(listOf("delete", "delete"), node.asked.toList())
    }

    @Test
    fun `no answer at all is lost, never a failure said for sure`() {
        for (work in listOf(Work.SwgRestart, Work.SwgRemove)) {
            val node = Node().apply { answer = { com.csqtt.deploy.run.SwgRelayed.Failed("timed out") } }
            val owner = acting(node)
            assertTrue(owner.run(3, RunRequest(work, "csqtt1")))
            val end = over(owner)
            assertEquals(work.name, RunEnd.LOST, end.kind)
            assertTrue(RunTexts.left(end)!!.startsWith("Сервер мог уже"))
            owner.closeResult(3)
        }
    }

    @Test
    fun `an older panel and a refusal start nothing, and a missing call is no deleted server`() {
        val node = Node()
        for ((work, answer, said) in listOf(
            Triple(Work.SwgRemove, refusal(404, "not_found", "no such route"), "Нужна swgPanel 1.8.14 или новее: обновите панель"),
            Triple(Work.SwgRestart, refusal(409, "stopped"), "Сервер остановлен: запустите его в панели"),
            Triple(Work.SwgRestart, refusal(404, "not_found", "no such server"), "В панели этого больше нет"),
            Triple(Work.SwgRemove, refusal(409, "failover_read_only"), "Резервная нода: её серверами управляет панель"),
        )) {
            node.answer = { answer }
            val owner = acting(node)
            assertTrue(owner.run(3, RunRequest(work, "csqtt1")))
            val end = over(owner)
            assertEquals(RunEnd.NOT_STARTED to said, end.kind to end.cause)
            owner.closeResult(3)
        }
    }

    /** The process died in the middle: shown as lost, and a delete is never asked again by the app itself. */
    @Test
    fun `a delete left by a dead process is shown lost and asked by nobody`() {
        val node = Node().apply { answer = { com.csqtt.deploy.run.SwgRelayed.Failed("timed out") } }
        val before = acting(node)
        assertTrue(before.run(3, RunRequest(Work.SwgRemove, "csqtt1")))
        assertEquals(RunEnd.LOST, over(before).kind)
        val asked = node.asked.size
        // the panel would take it now: the next process still asks nothing by itself
        node.answer = { null }
        val later = owner()
        await("shown") { later.states.value[3] is VpsState.Ended }
        assertEquals(RunEnd.LOST, ended(later).end.kind)
        Thread.sleep(200)
        assertEquals(asked, node.asked.size)
        // «Подключиться снова» finishes it
        later.swgActLookMs = 1
        later.followAgain(3)
        assertEquals("ok", over(later).kind)
    }

    @Test
    fun `the rows never pair with a panel to ask it`() {
        val node = Node()
        val owner = acting(node)
        owner.swgLook(3)
        Thread.sleep(200)
        assertEquals("no access kept: nothing asked", emptyList<String>(), server.panelCalls.toList())
        assertEquals(emptyMap<Int, SwgNodeView>(), owner.swgNodes.value)
    }

    /** Another run's new list of the box is not read against the panel's word from before it: a new server is not «нет в панели». */
    @Test
    fun `a panel's list from before a run is dropped with it`() {
        val node = Node()
        val owner = acting(node)
        owner.swgNodes.value = mapOf(3 to SwgNodeView.of(org.json.JSONObject().put("id", "n1").put("name", "n").put("servers", org.json.JSONArray())))
        val rest = server.panel
        server.panel = { method, path -> if (path.endsWith("/device")) refusal(409, "server_full") else rest(method, path) }
        assertTrue(owner.run(3, RunRequest(Work.SwgConnect, "csqtt1")))
        assertFalse(over(owner).ok)
        assertEquals(null, owner.swgNodes.value[3])
        // and what a run read itself stays for the rows
        server.panel = rest
        owner.closeResult(3)
        assertTrue(owner.run(3, RunRequest(Work.SwgRestart, "csqtt1")))
        over(owner)
        assertEquals("csqtt1", owner.swgNodes.value[3]!!.servers.single().iface)
        // a run that did not start shows the box's new list all the same (the review's F3)
        assertTrue(owner.run(3, RunRequest(Work.Connect, "", profile = 6)))
        await("not started") { (owner.states.value[3] as? VpsState.Ended)?.end?.kind == RunEnd.NOT_STARTED }
        assertEquals(null, owner.swgNodes.value[3])
    }

    /** The review's F1: once a call may have reached the panel, nothing short of its yes says «Не начато». */
    @Test
    fun `a delete that may have been taken is never not started`() {
        // the first ask unanswered, the second refused
        val node = Node()
        node.answer = { if (node.asked.size > 1) refusal(401, "unauthorized") else com.csqtt.deploy.run.SwgRelayed.Failed("timed out") }
        val owner = acting(node)
        assertTrue(owner.run(3, RunRequest(Work.SwgRemove, "csqtt1")))
        assertEquals(RunEnd.LOST, over(owner).kind)
        // followed again with the panel away: still lost, and done once the panel is back
        val rest = server.panel
        server.panel = { _, _ -> com.csqtt.deploy.run.SwgRelayed.Failed("no panel") }
        owner.followAgain(3)
        assertEquals(RunEnd.LOST, over(owner).kind)
        server.panel = rest
        node.answer = { null }
        owner.followAgain(3)
        assertEquals("ok", over(owner).kind)
    }

    /** Item 21 of 2.6.1: «Подробнее» reads a panel's sign-in with no profile, no run and no question made of it. */
    @Test
    fun `a panel is read for the details sheet alone, and a read that fails says why`() = kotlinx.coroutines.runBlocking<Unit> {
        val owner = checked(Reports.report(more = Reports.ours("0a1b2c", 1)))
        val before = owner.states.value[3]
        val read = owner.readPanel(3, ours, "0a1b2c") as PanelRead.Read
        assertEquals(PanelAccess("https://203.0.113.5:41222/abcdef123456/", "admin", "WebPass20characters0"), read.access)
        assertFalse(read.local)
        assertEquals(listOf("0a1b2c"), server.readBacks.toList())
        assertTrue("no profile, no run", writes.records.isEmpty() && server.started.isEmpty())
        assertEquals("the list stands as it was", before, owner.states.value[3])
        // a panel that listens on its server alone is told apart, as «Подробнее» says it
        server.connection = { Connection("203.0.113.5", 41111, 41222, "127.0.0.1", "MainPass16chars00", "admin", "WebPass20characters0", "abcdef123456", null) }
        assertTrue((owner.readPanel(3, ours, "0a1b2c") as PanelRead.Read).local)
        assertTrue("nothing of a panel is said in «Логи»", log.all.none { "WebPass" in it || "abcdef123456" in it || "MainPass" in it })
        // why it could not be read, in the app's words; the engine's go to «Логи»
        server.connection = { throw ReadBackFailed("the read-back has no web_pass") }
        assertEquals("У панели сервера нет постоянного пароля — сервер задаёт новый при каждом запуске. Задайте пароль панели (CSQTT_WEB_PASS) " +
            "в /var/lib/sanityprotocol/csqtt/0a1b2c/env и перезапустите сервер", (owner.readPanel(3, ours, "0a1b2c") as PanelRead.Failed).reason)
        assertTrue(log.all.any { it.startsWith("ERR Доступ к панели $ours: ") && "the read-back has no web_pass" in it })
        server.refuse = { SshError(SshFailure.TIMEOUT, "Read timed out") }
        val words = ServerTexts.ssh(SshFailure.TIMEOUT, "").let { it.help }
        assertTrue((owner.readPanel(3, ours, "0a1b2c") as PanelRead.Failed).reason.endsWith(words))
        assertEquals("every session it opened is closed", server.opens.get() - 1, server.closes.get())
    }

    /** The review's F4 and F5: a look refused at the sign-in is not repeated for its list, and a new list has its own. */
    @Test
    fun `a look at the panel is one for a list`() {
        val node = Node()
        val owner = acting(node)
        // the access the app got from this panel before
        writes.panels += SwgPanel.onVps(3, "swgat_test", "http://127.0.0.1:8088")
        server.refuse = { SshError(SshFailure.AUTH, "denied") }
        val before = server.opens.get()
        repeat(3) { owner.swgLook(3); Thread.sleep(100) }
        assertEquals("one sign-in for three visits", before + 1, server.opens.get())
        server.refuse = { null }
        owner.check(3)
        owner.swgLook(3)
        await("the look") { owner.swgNodes.value[3] != null }
    }
}

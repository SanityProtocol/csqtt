package com.csqtt.client

import android.content.Context
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onLast
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.printToString
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.csqtt.client.ui.shell.vpnConsent
import com.csqtt.deploy.plan.Version
import com.csqtt.deploy.run.Attached
import com.csqtt.deploy.run.CancelOutcome
import com.csqtt.deploy.run.Connection
import com.csqtt.deploy.run.Core
import com.csqtt.deploy.run.RunEvent
import com.csqtt.deploy.run.RunInfo
import com.csqtt.deploy.run.RunPlan
import com.csqtt.deploy.run.RunResult
import com.csqtt.deploy.run.StartOutcome
import com.csqtt.deploy.run.SwgRelayed
import com.csqtt.deploy.ssh.HostKeyPins
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.BeforeClass
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit

/**
 * «Создать новый» on swgPanel on the device (card p3-create-swg; CREATE-NEW-PLAN §1.4–§1.7): on a VPS with a master the
 * sheet opens at «На swgPanel», takes the app's access by root's code, shows the panel's proposal, keeps it through a
 * recreate, and «Установить» makes the server, opens its port, gets this phone's device and writes the profile tied to it;
 * on a clean VPS «Мастер-нода» starts swgPanel's install with its password kept before the run, and its good end asks
 * «Шаг 2 из 2», kept through a recreate. The box and the panel are fakes (the device suite has no VPS).
 */
@RunWith(AndroidJUnit4::class)
class CreateSwgTest {
    companion object {
        @JvmStatic
        @BeforeClass
        fun noSystemPromptsOverTheApp() = ShellTestKit.noSystemPromptsOverTheApp()

        private const val HOST = "203.0.113.63"
        private val KEY = "c".repeat(64)

        /** The noble fixture, and swgPanel on it as [swg] says (a `PRE swg` line; empty: none). */
        fun report(swg: String, more: List<String> = emptyList()): String {
            val lines = DeployChoiceSurvivesTest.report("noble").lines().filter { it.startsWith("CSQTT_") && !it.startsWith("CSQTT_END") } +
                listOfNotNull(swg.takeIf { it.isNotEmpty() }) + more
            return lines.joinToString("\n", postfix = "\nCSQTT_END|${lines.size}\n")
        }

        internal val MASTER = "CSQTT_PRE|swg|panel=bare|panel_state=active|node=bare|node_state=active|version=1.8.12|domain=$HOST|port=443|base=|" +
            "panel_url=http://127.0.0.1:8088|node_key=$KEY|recovery=0"

        /** A Docker swgPanel master, as alb-onyx's (swg-panel, swg-node containers). */
        private val DOCKER_MASTER = "CSQTT_PRE|swg|panel=docker|panel_state=running|node=docker|node_state=running|version=1.8.12|domain=$HOST|port=443|base=|" +
            "panel_url=http://127.0.0.1:8088|node_key=$KEY|recovery=0|kept=|acme=0"

        /** No swgPanel, but the login a removal with «Оставить данные панели» kept. */
        private const val KEPT = "CSQTT_PRE|swg|panel=|panel_state=|node=|node_state=|version=|domain=|port=|base=|panel_url=|node_key=|recovery=0|kept=bare|acme=0"
    }

    /** The box and the panel on it: what the app asked of them is kept. */
    private class Server(@Volatile var swg: String) : Opener {
        val calls = CopyOnWriteArrayList<String>()
        val opens = java.util.concurrent.atomic.AtomicInteger()
        @Volatile var started: RunPlan? = null
        /** The ports the app recorded on the box (`INV swgport`), by interface. */
        @Volatile var ports: List<String> = emptyList()
        /** The panel lists csqtt0 for the node, made or not. */
        @Volatile var listed = false
        /** The link drops at the first look at the node (the wait for the node to start the server). */
        @Volatile var dropAtWait = false
        /** The link drops whenever a run is followed (a 1-vCPU box busy with a module build). */
        @Volatile var attachDrops = false
        /** The port the panel's device answer names (card p3-swg-connect: a server it moved). */
        @Volatile var devicePort = 56002
        /** The link drops at a server's account given through the panel (csqtt 2.6.1 item 4), and the bodies it took. */
        @Volatile var accountDrops = false
        /** The box does not answer SSH, so nothing reaches the panel; [accountHeld]: the panel's answer waits for it. */
        @Volatile var closed = false
        @Volatile var accountHeld: java.util.concurrent.CountDownLatch? = null
        val given = CopyOnWriteArrayList<String>()
        /** The node's own servers on the box (`INV unit` + `proc`), as its inspection shows them (card p3-swg-connect). */
        @Volatile var node: List<String> = emptyList()
        /** How many devices lose csqtt0 when it is deleted, as the panel counts them; null: a panel before 1.8.14, which has neither call (card p3-swg-actions). */
        @Volatile var devices: Int? = null
        /** The answer's `online`: false, the node does it at its next sync. */
        @Volatile var online = true
        /** How the next runs end, in turn; then ok. */
        val ends = java.util.concurrent.ConcurrentLinkedQueue<String>()

        private fun ok(data: JSONObject) = SwgRelayed.Answer(200, JSONObject().put("ok", true)
            .put("panel", JSONObject().put("version", "1.8.12").put("url", "https://$HOST")).put("data", data).toString())

        fun panel(method: String, path: String, body: String): SwgRelayed {
            calls += "$method $path"
            return when {
                path == "pair" -> ok(JSONObject().put("token", "swgat_test"))
                path.startsWith("nodes?key=") && path.endsWith(KEY) -> ok(node())
                path.startsWith("nodes?key=") -> SwgRelayed.Answer(404, JSONObject().put("ok", false).put("panel", JSONObject()).put("code", "not_found").toString())
                path == "nodes/n1/csqtt/defaults" -> ok(JSONObject().put("iface", "csqtt0").put("host", HOST).put("port", 56002)
                    .put("subnet", "10.66.66.0/24").put("line", "2.5").put("build", "2.6.0"))
                path == "nodes/n1/csqtt" -> ok(JSONObject(body).put("state", "starting"))
                path == "nodes/n1/csqtt/csqtt0/device" -> ok(JSONObject().put("host", HOST).put("port", devicePort).put("password", "DevPass16chars000")
                    .put("hashes", JSONArray().put("E".repeat(20))))
                path == "nodes/n1/csqtt/csqtt0/account" -> {
                    given += body
                    if (accountDrops) throw com.csqtt.deploy.ssh.SshError(com.csqtt.deploy.ssh.SshFailure.CLOSED, "the link dropped")
                    accountHeld?.await(20, TimeUnit.SECONDS)
                    ok(JSONObject())
                }
                devices != null && path == "nodes/n1/csqtt/csqtt0/restart" -> {
                    node = node.map { it.replace("pid=9|", "pid=10|") }
                    ok(JSONObject().put("iface", "csqtt0").put("online", online))
                }
                devices != null && path == "nodes/n1/csqtt/csqtt0/delete" -> {
                    listed = false
                    if (online) node = emptyList()
                    ok(JSONObject().put("iface", "csqtt0").put("online", online))
                }
                path == "nodes/n1" && dropAtWait -> throw com.csqtt.deploy.ssh.SshError(com.csqtt.deploy.ssh.SshFailure.CLOSED, "the link dropped")
                path == "nodes/n1" -> ok(node())
                else -> SwgRelayed.Answer(404, "{}")
            }
        }

        private fun node() = JSONObject().put("id", "n1").put("name", "Тестовый").put("kind", "awg").put("online", true).put("synced", true)
            .put("endpoint_host", HOST).put("csqtt", JSONObject().put("lines", JSONArray().put("2.5")))
            .put("servers", JSONArray().apply {
                if (listed || calls.any { it == "POST nodes/n1/csqtt" }) put(JSONObject().put("iface", "csqtt0").put("port", 56002).put("line", "2.5")
                    .put("build", "2.6.0-1").put("state", "running").apply { devices?.let { put("devices", it) } })
            })

        override fun open(access: VpsAccess, pins: HostKeyPins, stage: (CheckStage, RootWay?) -> Unit): Box = opens.incrementAndGet().let { if (closed) throw com.csqtt.deploy.ssh.SshError(com.csqtt.deploy.ssh.SshFailure.CLOSED, "no answer"); object : Box {
            override fun inspect(reach: List<String>): String =
                report(swg, ports.map { "CSQTT_INV|swgport|iface=$it|port=5600${it.last()}|fw=ufw" } + node)
            override fun start(runId: String, plan: RunPlan): StartOutcome = StartOutcome.Started(runId).also { started = plan }
            override fun attach(runId: String, onEvent: (RunEvent) -> Unit): Attached {
                if (attachDrops) throw com.csqtt.deploy.ssh.SshError(com.csqtt.deploy.ssh.SshFailure.CLOSED, "the link dropped")
                val result = RunResult(ends.poll() ?: "ok", "result", "", "")
                onEvent(RunEvent.Result(result))
                // swgPanel is on the box once its install is over
                if (started?.action == "swg-install") swg = MASTER
                return Attached.Done(result)
            }

            override fun cancel(runId: String): CancelOutcome = CancelOutcome.Requested
            override fun runs(): List<RunInfo> = emptyList()
            override fun keptPlan(runId: String): String? = null
            override fun readBack(id: String, fallbackHost: String): Connection = throw UnsupportedOperationException()
            override fun journal(id: String): List<String> = emptyList()
            override fun swgCode(): Result<String> = Result.success("swga1_" + Base64.getUrlEncoder().withoutPadding()
                .encodeToString("""{"u":"","k":"","t":"n.s"}""".toByteArray())).also { calls += "code" }
            override fun swgApi(token: String, method: String, path: String, body: String): SwgRelayed = panel(method, path, body)
            override fun fwOpen(iface: String, port: Int): Result<String> = Result.success("ufw").also { calls += "fw-open $iface $port" }
            override fun fwClose(ifaces: List<String>): Result<String> = Result.success("closed").also { calls += "fw-close " + ifaces.joinToString(",") }
            override fun close() {}
        } }
    }

    @get:Rule
    val compose = createEmptyComposeRule()

    private val context: Context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val store by lazy { SettingsStore(context) }
    private val deploy get() = (context.applicationContext as CsqttApplication).owners.deploy
    private lateinit var carriedBefore: () -> Version
    private lateinit var coreBefore: (String) -> Core?
    private lateinit var tcpBefore: (String, Int) -> com.csqtt.deploy.run.PanelAnswer.NoAnswer?
    private val server = Server(MASTER)
    private var vps = -1

    @Before
    fun aVps() = runBlocking {
        vps = checkNotNull(store.saveVpsAccess(null, VpsAccess(name = "Тестовый", host = HOST, sshPort = "22", login = "root", password = "root-pw")))
        carriedBefore = deploy.carried
        coreBefore = deploy.core
        deploy.carried = { Version(2, 6, 0) }
        deploy.core = { Core(ByteArray(8), "2.6.0") }
        deploy.outsideUdp = { _, _, _ -> true }
        tcpBefore = deploy.outsideTcp
        deploy.outsideTcp = { _, _ -> null }
        deploy.opener = server
        deploy.checker = Checker { access, pins, stage, _ -> server.open(access, pins, stage).inspect(emptyList()) }
        deploy.form.value = null
        deploy.picked.value = vps
        deploy.swgReads.value = emptyMap()
    }

    @After
    fun restore() = runBlocking {
        deploy.checker = EngineChecker
        deploy.opener = EngineOpener
        deploy.outsideUdp = { h, p, pw -> com.csqtt.deploy.run.Outside.udp(h, p, password = pw) }
        deploy.outsideTcp = tcpBefore
        deploy.carried = carriedBefore
        deploy.core = coreBefore
        deploy.cancel(vps)
        val until = System.nanoTime() + TimeUnit.SECONDS.toNanos(20)
        while (deploy.active.value != null && System.nanoTime() < until) Thread.sleep(20)
        // a good end is said for 5 s on its VPS's index, and the next test's VPS takes the same free index: nothing said is
        // left over for it (ServerPlainTest's way)
        deploy.goodEnd.value?.let { said -> (said.atMs + GoodEnd.SHOWN_MS - System.currentTimeMillis()).takeIf { it > 0 }?.let { Thread.sleep(it + 200) } }
        deploy.closeResult(vps)
        deploy.picked.value = null
        deploy.swgReads.value = emptyMap()
        store.saveSwgPanel(null, setOf("vps:$vps"))
        store.deleteVps(vps, withProfiles = true)
        Unit
    }

    private fun shown(text: String, substring: Boolean = false): Boolean =
        compose.onAllNodes(hasText(text, substring = substring)).fetchSemanticsNodes().isNotEmpty()

    private fun openCreate() {
        compose.waitUntil(15_000) { shown("Сервер") }
        compose.onNodeWithText("Сервер").performClick()
        compose.waitUntil(10_000) { shown("Проверить сервер") }
        compose.onNodeWithText("Проверить сервер").performScrollTo().performClick()
        compose.waitUntil(10_000) { shown("Создать новый") }
        compose.onNodeWithText("Создать новый").performScrollTo().performClick()
    }

    @Test
    fun aServerOnTheMasterHereIsMadeThroughItsPanelAndItsProfileWritten() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            openCreate()
            // Q1: «На swgPanel» chosen where swgPanel is; the app's access by root's code, then the panel's proposal
            compose.waitUntil(15_000) { shown("Установлена: мастер-нода, версия 1.8.12") }
            compose.waitUntil(15_000) { shown("csqtt0") && shown("10.66.66.0/24") }
            assertTrue(server.calls.toString(), server.calls.containsAll(listOf("code", "POST pair", "GET nodes/n1/csqtt/defaults")))
            // rule 11: the read and the form outlive a recreate (the owner holds the read)
            scenario.recreate()
            compose.waitUntil(15_000) { shown("csqtt0") && shown("10.66.66.0/24") }
            assertEquals("no second pairing after a recreate", 1, server.calls.count { it == "POST pair" })
            compose.onNodeWithText("Установить на swgPanel").performScrollTo().performClick()
            compose.waitUntil(20_000) { shown("Установлено: CSQTT 2.6.0 · csqtt0") }
            assertTrue(server.calls.toString(), server.calls.containsAll(listOf("POST nodes/n1/csqtt", "fw-open csqtt0 56002", "POST nodes/n1/csqtt/csqtt0/device")))
            val ref = runBlocking { store.swgRefs() }.values.single()
            assertEquals(SwgRef("vps:$vps", "n1", "csqtt0"), ref)
        }
    }

    @Test
    fun aMasterIsInstalledWithItsPasswordKeptAndStepTwoAskedThrough() {
        server.swg = ""
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            openCreate()
            compose.waitUntil(10_000) { shown("Сначала установим ноду") }
            compose.onNodeWithText("На swgPanel").performClick()
            compose.waitUntil(10_000) { shown("Установить swgPanel") }
            compose.onNodeWithText("Установить swgPanel").performScrollTo().performClick()
            compose.waitUntil(20_000) { shown("Шаг 2 из 2 · Сервер CSQTT") }
            val plan = checkNotNull(server.started)
            assertEquals("swg-install" to "master", plan.action to plan.values["role"])
            // the login and the password kept for the panel, the pending pair moved on the install's ok
            val (login, password) = runBlocking { store.swgPanelLogin(vps) }
            assertEquals(plan.values["user"], login)
            assertTrue(password.length >= 12)
            assertEquals("" to "", runBlocking { store.swgPanelLogin(vps, pending = true) })
            scenario.recreate()
            compose.waitUntil(15_000) { shown("Шаг 2 из 2 · Сервер CSQTT") }
            // «Дальше» opens the server's form on the new master
            compose.onNodeWithText("Дальше").performScrollTo().performClick()
            compose.waitUntil(15_000) { shown("csqtt0") && shown("10.66.66.0/24") }
            Unit
        }
    }

    private fun checked() {
        val until = System.nanoTime() + TimeUnit.SECONDS.toNanos(20)
        // the run before wholly over: a check asked while it still is does nothing
        while (deploy.busy.value && System.nanoTime() < until) Thread.sleep(20)
        started = System.currentTimeMillis()
        deploy.check(vps)
        // this check's own list: a closed result shows the one before at once (the owner's busy holds until the check ends)
        while ((deploy.busy.value || deploy.states.value[vps] !is VpsState.Checked) && System.nanoTime() < until) Thread.sleep(20)
        assertTrue(deploy.states.value[vps].toString(), deploy.states.value[vps] is VpsState.Checked)
    }

    /**
     * The review's R1 and O5: a check closes the port of a server the panel no longer lists for the node, never of one the panel
     * lists and the node has not made yet; and a master's install whose end the app never saw has its login settled.
     */
    @Test
    fun aCheckClosesOnlyThePortsOfServersThePanelNoLongerHasAndSettlesALostInstallsLogin() = runBlocking {
        // a master's install whose link stayed lost to its end: its password still pending
        server.swg = ""
        checked()
        server.attachDrops = true
        val pauses = deploy.swgRetryPausesMs
        deploy.swgRetryPausesMs = listOf(0L)
        val spec = SwgSpec(master = com.csqtt.deploy.run.SwgMaster(HOST, 443, false, "admin123", "testovyy", HOST, false))
        try {
            assertTrue(deploy.run(vps, RunRequest(Work.SwgInstall, swg = spec), swgPassword = "pending-pw-1234"))
            assertEquals(RunEnd.LOST, ended().kind)
        } finally {
            deploy.swgRetryPausesMs = pauses
            server.attachDrops = false
        }
        assertEquals("admin123" to "pending-pw-1234", store.swgPanelLogin(vps, pending = true))
        // the install went on without the phone: the next check finds the master
        server.swg = MASTER
        store.saveSwgPanel(SwgPanel.onVps(vps, "swgat_test", "https://$HOST"))
        server.ports = listOf("csqtt0", "csqtt7")
        server.listed = true
        checked()
        val until = System.nanoTime() + TimeUnit.SECONDS.toNanos(20)
        while (server.calls.none { it.startsWith("fw-close") } && System.nanoTime() < until) Thread.sleep(20)
        assertEquals(server.calls.toString(), listOf("fw-close csqtt7"), server.calls.filter { it.startsWith("fw-close") })
        assertEquals("admin123" to "pending-pw-1234", store.swgPanelLogin(vps))
        Unit
    }

    /** The review's O1: a server creation whose link drops after the panel made the server is a lost run, never «Не начато». */
    @Test
    fun aCreateWhoseLinkDropsMidWayIsLostNeverNotStarted() = runBlocking {
        store.saveSwgPanel(SwgPanel.onVps(vps, "swgat_test", "https://$HOST"))
        checked()
        server.dropAtWait = true
        val ask = SwgServerAsk("vps:$vps", "n1", "csqtt0", HOST, 56002, "10.66.66.0/24")
        assertTrue(deploy.run(vps, RunRequest(Work.SwgCreate, swg = SwgSpec(server = ask))))
        val until = System.nanoTime() + TimeUnit.SECONDS.toNanos(30)
        while (deploy.states.value[vps] !is VpsState.Ended && System.nanoTime() < until) Thread.sleep(20)
        val end = (deploy.states.value[vps] as VpsState.Ended).end
        assertEquals(RunEnd.LOST, end.kind)
        assertTrue(server.calls.toString(), server.calls.containsAll(listOf("POST nodes/n1/csqtt", "POST nodes/n1/csqtt/csqtt0/device")))
        Unit
    }

    /** The review's R7: over a login a removal kept, the install carries no password of the app's and keeps none. */
    @Test
    fun anInstallOverAKeptLoginKeepsThatLogin() {
        server.swg = KEPT
        ActivityScenario.launch(MainActivity::class.java).use {
            openCreate()
            compose.waitUntil(10_000) { shown("На swgPanel") }
            compose.onNodeWithText("На swgPanel").performClick()
            compose.waitUntil(10_000) { shown("Вход в панель останется прежним", substring = true) }
            compose.onNodeWithText("Установить swgPanel").performScrollTo().performClick()
            compose.waitUntil(20_000) { server.started != null }
            val plan = checkNotNull(server.started)
            assertEquals("", plan.secrets["pass"])
            assertEquals("admin", plan.values["user"])
            compose.waitUntil(20_000) { shown("Шаг 2 из 2 · Сервер CSQTT") }
            assertEquals("" to "", runBlocking { store.swgPanelLogin(vps) })
        }
    }

    /**
     * The verify of round 2 (V2-1): «Повторить» of an install over a kept login meets its own half-install, no kept login any
     * more, and still sends no password — the app's copy of the kept login, held through the removal, would replace it.
     */
    @Test
    fun aRetryOverAKeptLoginStillSendsNoPassword() = runBlocking {
        assertTrue(store.saveSwgPending(vps, "admin373", "kept-pw-123456"))
        store.settleSwgPending(vps, true)
        server.swg = KEPT
        checked()
        server.ends += "installed-not-working"
        val spec = SwgSpec(master = com.csqtt.deploy.run.SwgMaster(HOST, 443, false, com.csqtt.deploy.run.SwgInstall.KEPT_USER, "testovyy", HOST, false))
        assertTrue(deploy.run(vps, RunRequest(Work.SwgInstall, swg = spec)))
        assertEquals("installed-not-working", ended().kind)
        assertEquals("", checkNotNull(server.started).secrets["pass"])
        deploy.closeResult(vps)
        checked()
        assertTrue(deploy.run(vps, RunRequest(Work.SwgInstall, swg = spec.copy(again = true))))
        assertTrue(ended().ok)
        assertEquals("", checkNotNull(server.started).secrets["pass"])
        // the app's copy of the kept login stays as it was
        assertEquals("admin373" to "kept-pw-123456", store.swgPanelLogin(vps))
        Unit
    }

    /** The run's end: a result card's, or a good end's said once over the list (the owner shows the list after a good end). */
    private fun ended(since: Long = started): RunEnd {
        val until = System.nanoTime() + TimeUnit.SECONDS.toNanos(30)
        fun good() = deploy.goodEnd.value?.takeIf { it.vps == vps && it.atMs >= since }?.end
        while (deploy.states.value[vps] !is VpsState.Ended && good() == null && System.nanoTime() < until) Thread.sleep(20)
        return (deploy.states.value[vps] as? VpsState.Ended)?.end ?: checkNotNull(good()) { deploy.states.value[vps].toString() }
    }

    private var started = 0L

    /** The operator's «Keep the switch, fix it»: a removal that keeps the panel's data keeps the app's login and its access. */
    @Test
    fun aRemovalThatKeepsTheDataKeepsTheAppsLogin() = runBlocking {
        store.saveSwgPanel(SwgPanel.onVps(vps, "swgat_test", "https://$HOST"))
        assertTrue(store.saveSwgPending(vps, "admin123", "kept-pw-123456"))
        store.settleSwgPending(vps, true)
        checked()
        assertTrue(deploy.run(vps, RunRequest(Work.SwgUninstall, swg = SwgSpec(keepData = true))))
        assertTrue(ended().ok)
        assertEquals("1", server.started?.values?.get("keep_data"))
        assertEquals("admin123" to "kept-pw-123456", store.swgPanelLogin(vps))
        assertTrue(store.swgPanels().any { it.id == "vps:$vps" })
        Unit
    }

    /** The verify's V-ek-1: «Повторить» of a master that ended «not working» goes with the password it kept, its port unchecked. */
    @Test
    fun aMasterRetryAfterNotWorkingGoesWithItsKeptPassword() = runBlocking {
        server.swg = ""
        checked()
        server.ends += "installed-not-working"
        val spec = SwgSpec(master = com.csqtt.deploy.run.SwgMaster(HOST, 443, false, "admin123", "testovyy", HOST, false))
        assertTrue(deploy.run(vps, RunRequest(Work.SwgInstall, swg = spec), swgPassword = "first-pass-1234"))
        assertEquals("installed-not-working", ended().kind)
        // its login was kept on that end; the retry finds no pending pair
        assertEquals("" to "", store.swgPanelLogin(vps, pending = true))
        deploy.closeResult(vps)
        checked()
        assertTrue(deploy.run(vps, RunRequest(Work.SwgInstall, swg = spec.copy(again = true))))
        assertTrue(ended().ok)
        val plan = checkNotNull(server.started)
        assertEquals("first-pass-1234", plan.secrets["pass"])
        assertEquals("", plan.values["ports"])
        Unit
    }

    // ---- card p3-swg-connect: the server row's «Подключиться» as a standalone card's --------------------------------------

    /** csqtt0 running on this box's node, on UDP [port] (the unit keeps `${SWG_LISTEN}`; the process has it expanded). */
    private fun csqtt0(port: Int) = listOf(
        "CSQTT_INV|unit|id=swg-csqtt-csqtt0.service|load=loaded|active=active|sub=running|result=success|status=0|restarts=0|pid=9|" +
            "file_state=enabled|fragment=/etc/systemd/system/swg-csqtt-csqtt0.service|exec=/opt/swg-csqtt/csqtt0/csqtt|exec_ok=1|" +
            "flags=--listen \${SWG_LISTEN} --iface csqtt0|pre=|pre_status=|env=",
        "CSQTT_INV|proc|pid=9|exe=/opt/swg-csqtt/csqtt0/csqtt|deleted=0|comm=csqtt|unit=swg-csqtt-csqtt0.service|ctr=|tun=csqtt0|sha=|" +
            "flags=--listen 0.0.0.0:$port --iface csqtt0",
    )

    private val vpnStarts = CopyOnWriteArrayList<android.content.Intent>()

    /** A test of the row's tap: the VPN's start recorded, Android's question answered beforehand (ServerPlainTest's way). */
    private fun <T> startsRecorded(block: () -> T): T {
        val send = startSend
        val consent = vpnConsent
        startSend = { _, intent -> vpnStarts += intent }
        vpnConsent = { null }
        ShellTestKit.aVkAccountOnThePhone()
        try {
            return block()
        } finally {
            startSend = send
            vpnConsent = consent
            ShellTestKit.noTestAccount()
        }
    }

    private fun swgRow() {
        compose.waitUntil(15_000) { shown("Сервер") }
        compose.onAllNodes(hasText("Сервер")).onLast().performClick()
        compose.waitUntil(10_000) { shown("Проверить сервер") }
        compose.onNodeWithText("Проверить сервер").performScrollTo().performClick()
        compose.waitUntil(15_000) { shown("csqtt0", substring = true) && shown("swgPanel") }
    }

    /** No profile for it: the line says so; the tap's run is drawn in the row, makes no server, and starts the VPN at its end. */
    @Test
    fun aRowWithNoProfileGetsTheDeviceInsideItAndStartsTheVpn() = startsRecorded {
        server.node = csqtt0(56002)
        server.listed = true
        ActivityScenario.launch(MainActivity::class.java).use {
            swgRow()
            compose.onAllNodes(hasText("Подключиться")).onFirst().performScrollTo().performClick()
            compose.waitUntil(20_000) { vpnStarts.isNotEmpty() }
            assertTrue("never the creation's card", !shown("Идёт создание сервера") && !shown("Отменить"))
            assertTrue(server.calls.toString(), "POST nodes/n1/csqtt/csqtt0/device" in server.calls && "POST nodes/n1/csqtt" !in server.calls)
            val profile = runBlocking { store.swgRefs() }.entries.single { it.value.iface == "csqtt0" }.key
            assertEquals(profile, vpnStarts.single().getIntExtra(CsqttConstants.General.EXTRA_RUN_PROFILE, -1))
            Unit
        }
    }

    /** Its profile on the phone: the line names it; the tap starts the VPN on it at once, with no SSH and no run. */
    @Test
    fun aRowWithItsProfileConnectsAtOnceWithoutTheServer() = startsRecorded {
        server.node = csqtt0(56002)
        val link = SwgDevice("$HOST", 56002, "DevPass16chars000", listOf("E".repeat(20)), emptyList(), emptyList(), "", "", false).link("Тестовый csqtt0")
        val (profile, _) = checkNotNull(runBlocking { store.saveSwgProfile(link, null, "Тестовый csqtt0", vps, SwgRef("vps:$vps", "n1", "csqtt0")) })
        ActivityScenario.launch(MainActivity::class.java).use {
            swgRow()
            // (the row's profiles come by their own flow, a moment after the list)
            compose.waitUntil(10_000) { runBlocking { store.swgRefs() }.isNotEmpty() && shown("Подключиться") }
            compose.waitForIdle()
            val calls = server.calls.size
            val opened = server.opens.get()
            compose.onAllNodes(hasText("Подключиться")).onFirst().performScrollTo().performClick()
            compose.waitUntil(10_000) { vpnStarts.isNotEmpty() }
            assertEquals(profile, vpnStarts.single().getIntExtra(CsqttConstants.General.EXTRA_RUN_PROFILE, -1))
            assertEquals("no panel call", calls, server.calls.size)
            assertEquals("no SSH", opened, server.opens.get())
            assertEquals(null, deploy.active.value)
            Unit
        }
    }

    /**
     * csqtt 2.6.1 item 4: the phone's Dion account goes to a server on swgPanel by the button with the arrow — it stays while
     * the panel does not answer, with what to check said, and leaves the phone once the panel took it.
     */
    @Test
    fun thePhonesDionAccountMovesToTheServerThroughThePanel() {
        val now = System.currentTimeMillis() / 1000
        val access = DionAccountScreenTest.jwt(JSONObject().put("exp", now + 60 * 3600).put("user_id", "u-63"))
        val refresh = DionAccountScreenTest.jwt(JSONObject().put("exp", now + 30 * 86400).put("refresh_id", "r"))
        val link = SwgDevice(HOST, 56002, "DevPass16chars000", listOf("E".repeat(20)), emptyList(), emptyList(), "", "", false).link("Тестовый csqtt0")
        val before = runBlocking { store.dionAccountsStash() }
        try {
            val profile = runBlocking {
                store.dionAccountsRestore(null to null)
                store.saveDionAccount("u-63", access, refresh, now + 30 * 86400, "anna@example.ru")
                store.saveSwgPanel(SwgPanel.onVps(vps, "swgat_test", "https://$HOST"))
                checkNotNull(store.saveSwgProfile(link, null, "Тестовый csqtt0", vps, SwgRef("vps:$vps", "n1", "csqtt0"))).first
            }
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                compose.waitUntil(15_000) { shown("Главная") }
                scenario.onActivity { it.nav.open(com.csqtt.client.ui.shell.Routes.dionAccounts(profile)) }
                val move = androidx.compose.ui.test.hasContentDescription("Перенести аккаунт с телефона")
                compose.waitUntil(10_000) { compose.onAllNodes(move).fetchSemanticsNodes().isNotEmpty() }
                compose.onNode(move).performScrollTo().performClick()
                compose.waitUntil(5_000) { shown("Аккаунт с телефона") && shown("anna@example.ru · выбран на этом телефоне") }
                // the panel's VPS does not answer: nothing was sent, and nothing is said to be unknown
                server.closed = true
                compose.onNodeWithText("Перенести").performClick()
                compose.waitUntil(10_000) { shown("Панель не отвечает", substring = true) }
                assertTrue(server.given.isEmpty() && !shown("Неизвестно, дошёл ли до сервера аккаунт", substring = true))
                server.closed = false
                server.accountDrops = true
                compose.onNodeWithText("Перенести").performClick()
                compose.waitUntil(10_000) { shown("Неизвестно, дошёл ли до сервера аккаунт", substring = true) }
                assertEquals("no answer: the account stays", listOf("u-63"), runBlocking { store.dionAccounts.first() }.map { it.key })
                server.accountDrops = false
                // the sheet closed and opened again while the answer is waited for: no second move of the same account
                val answer = java.util.concurrent.CountDownLatch(1)
                server.accountHeld = answer
                compose.onNodeWithText("Перенести").performClick()
                compose.waitUntil(10_000) { server.given.size == 2 }
                compose.onNodeWithText("Отмена").performClick()
                compose.waitUntil(5_000) { !shown("Аккаунт с телефона") }
                compose.onNode(move).performScrollTo().performClick()
                compose.waitUntil(5_000) { shown("Аккаунт с телефона") }
                compose.onNode(hasText("Перенести")).assert(androidx.compose.ui.test.isNotEnabled())
                answer.countDown()
                compose.waitUntil(10_000) { shown("Аккаунт Dion перенесён на сервер") && shown("Передан через панель") }
                assertTrue("nothing red over a server that has it", !shown("Вход в этот аккаунт закончился", substring = true))
                val cookies = "vc-access-token=$access; vc-refresh-token=$refresh"
                assertEquals(List(2) { "dion" to cookies }, server.given.map { JSONObject(it) }.map { it.getString("kind") to it.getString("cookies") })
                assertTrue("it left the phone", runBlocking { store.dionAccounts.first() }.isEmpty())
            }
        } finally {
            runBlocking { store.dionAccountsRestore(before) }
        }
    }

    /** The panel moved the server's port: «профиль устарел» and «Обновить с сервера», which rewrites it and starts no VPN. */
    @Test
    fun aRowWhosePortMovedRefreshesItsProfileWithoutTheVpn() = startsRecorded {
        server.node = csqtt0(56004)
        server.listed = true
        server.devicePort = 56004
        val link = SwgDevice("$HOST", 56002, "DevPass16chars000", listOf("E".repeat(20)), emptyList(), emptyList(), "", "", false).link("Тестовый csqtt0")
        val (profile, _) = checkNotNull(runBlocking { store.saveSwgProfile(link, null, "Тестовый csqtt0", vps, SwgRef("vps:$vps", "n1", "csqtt0")) })
        ActivityScenario.launch(MainActivity::class.java).use {
            swgRow()
            compose.waitUntil(10_000) { shown("профиль устарел", substring = true) && shown("На сервере UDP 56004, в профиле «Тестовый csqtt0» — 56002", substring = true) }
            // (a freshly booted emulator draws the row again just after the check: the tap is made again until it lands, and
            // a button that never comes back fails with the screen as it was)
            val tapped = runCatching {
                compose.waitUntil(15_000) { runCatching { compose.onAllNodes(hasText("Обновить с сервера")).onFirst().performScrollTo().performClick() }.isSuccess }
            }
            tapped.onFailure { throw AssertionError(compose.onRoot(useUnmergedTree = true).printToString(maxDepth = 60), it) }
            compose.waitUntil(20_000) { "POST nodes/n1/csqtt/csqtt0/device" in server.calls && deploy.active.value == null }
            assertTrue(vpnStarts.isEmpty())
            // rewritten in place: the same profile, the panel's port now (the review's T1: a refresh that wrote nothing stays red)
            val (written, _) = runBlocking { store.swgServerProfiles.first() }.single { it.second.iface == "csqtt0" }
            assertEquals(profile to 56004, written.index to written.port)
            Unit
        }
    }

    /**
     * Card p3-swg-refresh (the operator, «Before 2.6.0»): a swgPanel server's profile whose password its server refused — a
     * device deleted or changed in the panel — is offered «Обновить с сервера» on «Главная», which asks the panel for this
     * phone's device again, rewrites the profile and starts the VPN on it.
     */
    @Test
    fun aSwgProfileTheServerRefusedIsReadAgainFromItsPanel() = startsRecorded {
        server.node = csqtt0(56002)
        server.listed = true
        val link = SwgDevice("$HOST", 56002, "OldPass16chars000", listOf("E".repeat(20)), emptyList(), emptyList(), "", "", false).link("Тестовый csqtt0")
        val (profile, _) = checkNotNull(runBlocking { store.saveSwgProfile(link, null, "Тестовый csqtt0", vps, SwgRef("vps:$vps", "n1", "csqtt0")) })
        // the VPS checked: a run on it starts from its list
        checked()
        runBlocking { store.saveHomeLayout(HomeLayout.List) }
        TunnelManager.applyRunIdentity(TunnelManager.RunIdentity(profile, null, emptyList()))
        TunnelManager.failure.value = StopCause.PASSWORD_REFUSED
        try {
            ActivityScenario.launch(MainActivity::class.java).use {
                compose.waitUntil(15_000) { shown("Обновить с сервера") }
                compose.onNodeWithText("Обновить с сервера").performScrollTo().performClick()
                compose.waitUntil(20_000) { vpnStarts.isNotEmpty() }
                assertTrue(server.calls.toString(), "POST nodes/n1/csqtt/csqtt0/device" in server.calls)
                assertEquals(profile, vpnStarts.single().getIntExtra(CsqttConstants.General.EXTRA_RUN_PROFILE, -1))
                // rewritten in place: the panel's device now
                val (written, _) = runBlocking { store.swgServerProfiles.first() }.single { it.second.iface == "csqtt0" }
                assertEquals(profile, written.index)
                Unit
            }
        } finally {
            TunnelManager.failure.value = null
        }
        // its VPS record gone (the profile kept): no panel to ask through — no «Обновить с сервера» (the review's T2)
        runBlocking { store.deleteVps(vps, withProfiles = false) }
        TunnelManager.applyRunIdentity(TunnelManager.RunIdentity(profile, null, emptyList()))
        TunnelManager.failure.value = StopCause.PASSWORD_REFUSED
        try {
            ActivityScenario.launch(MainActivity::class.java).use {
                compose.waitUntil(15_000) { shown("Доступа по SSH к нему у приложения нет", substring = true) }
                assertTrue(!shown("Обновить с сервера"))
            }
        } finally {
            TunnelManager.failure.value = null
            runBlocking { store.saveHomeLayout(HomeLayout.One) }
            ShellTestKit.tunnelOff()
            runBlocking { store.deleteProfile(profile) }
        }
    }

    /**
     * The operator's report on the 2.6.0 test build (alb-onyx, 2026-12-16; card p3-alone-stays): beside a swgPanel, «Отдельно»
     * makes a standalone server — its button says so — and never one on the panel.
     */
    @Test
    fun aStandaloneServerBesideAPanelIsMadeAlone() = standaloneBeside(MASTER)

    /** The same beside a Docker swgPanel master. */
    @Test
    fun aStandaloneServerBesideADockerPanelIsMadeAlone() = standaloneBeside(DOCKER_MASTER)

    /**
     * alb-onyx: «Отдельно» failed beside the panel, its «Повторить» opened the sheet on «На swgPanel», and that form's
     * «Установить» made csqtt2 in the panel. «Повторить» opens «Отдельно» again, with what was sent.
     */
    @Test
    fun aFailedStandaloneServerBesideAPanelIsAskedAgainAlone() {
        server.ends.add("failed-rolled-back")
        // an interface name the box would not propose: back after «Повторить» only if what was sent is (the review's F3)
        standaloneBeside(DOCKER_MASTER, iface = "sqc7") {
            compose.waitUntil(20_000) { shown("Повторить") }
            assertEquals("sqc7", server.started?.values?.get("iface"))
            server.started = null
            compose.onNodeWithText("Повторить").performScrollTo().performClick()
            compose.waitUntil(10_000) { shown("Установить отдельно") }
            assertFalse("not the panel's form", shown("Установить на swgPanel"))
            assertTrue("what was sent", shown("sqc7"))
            compose.onNodeWithText("Установить отдельно").performScrollTo().performClick()
            compose.waitUntil(20_000) { server.started != null }
            assertEquals("create" to "sqc7", server.started?.action to server.started?.values?.get("iface"))
            assertTrue(server.calls.toString(), server.calls.none { it.startsWith("POST nodes/n1/csqtt") })
        }
    }

    private fun standaloneBeside(swg: String, iface: String? = null, then: () -> Unit = {}) {
        server.swg = swg
        ActivityScenario.launch(MainActivity::class.java).use {
            openCreate()
            compose.waitUntil(15_000) { shown("Отдельно") && shown("Установлена: мастер-нода, версия 1.8.12") }
            compose.onNodeWithText("Отдельно").performScrollTo().performClick()
            compose.waitUntil(10_000) { shown("Установить отдельно") }
            assertFalse(shown("Установить на swgPanel"))
            iface?.let { name ->
                // the form's fields: the server's name, the connection's address, its UDP port, the subnet, the interface…
                val field = compose.onAllNodes(hasSetTextAction())[4]
                field.performScrollTo()
                field.performTextClearance()
                field.performTextInput(name)
            }
            compose.onNodeWithText("Установить отдельно").performScrollTo().performClick()
            compose.waitUntil(20_000) { server.started != null }
            assertTrue(server.calls.toString(), server.calls.none { it.startsWith("POST nodes/n1/csqtt") })
            assertEquals("create", server.started?.action)
            then()
        }
    }

    // ---- card p3-swg-actions: «Перезапустить» and «Удалить» on a swgPanel server's row -------------------------------------

    /** The row of a server the app has a profile for, with this phone's access to the panel kept. */
    private fun actionsRow(): Int {
        server.node = csqtt0(56002)
        server.listed = true
        val link = SwgDevice(HOST, 56002, "DevPass16chars000", listOf("E".repeat(20)), emptyList(), emptyList(), "", "", false).link("Тестовый csqtt0")
        return runBlocking {
            store.saveSwgPanel(SwgPanel.onVps(vps, "swgat_test", "http://127.0.0.1:8088"))
            checkNotNull(store.saveSwgProfile(link, null, "Тестовый csqtt0", vps, SwgRef("vps:$vps", "n1", "csqtt0"))).first
        }
    }

    /** The row's ⋮, once the panel said what it can do: until [row] is in it. */
    private fun rowMenu(row: String) {
        compose.waitUntil(10_000) { deploy.swgNodes.value[vps] != null }
        compose.waitForIdle()
        compose.onNode(hasContentDescription("Ещё действия")).performScrollTo().performClick()
        compose.waitUntil(10_000) { shown(row) }
    }

    private fun idle() = compose.waitUntil(20_000) { deploy.active.value == null }

    @Test
    fun aRowRestartsItsServerThroughThePanel() {
        server.devices = 3
        actionsRow()
        ActivityScenario.launch(MainActivity::class.java).use {
            swgRow()
            assertTrue(shown("Ещё один CSQTT в панель") && shown("В панели"))
            rowMenu("Перезапустить")
            compose.onNodeWithText("Перезапустить").performClick()
            compose.waitUntil(10_000) { shown("Перезапустить csqtt0") }
            assertTrue("nothing before the answer", "POST nodes/n1/csqtt/csqtt0/restart" !in server.calls)
            compose.onAllNodes(hasText("Перезапустить")).onLast().performClick()
            compose.waitUntil(20_000) { "POST nodes/n1/csqtt/csqtt0/restart" in server.calls }
            idle()
            assertEquals("ok", ended().kind)
            compose.waitUntil(10_000) { shown("csqtt0") && shown("Подключиться") }
        }
    }

    @Test
    fun aRowDeletesItsServerWithItsProfileAfterItsQuestion() {
        server.devices = 3
        val profile = actionsRow()
        ActivityScenario.launch(MainActivity::class.java).use {
            swgRow()
            rowMenu("Удалить")
            // another device came since the list was read: the question counts again
            server.devices = 5
            compose.onNodeWithText("Удалить").performClick()
            compose.waitUntil(10_000) { shown("Этот сервер потеряют 5 устройств", substring = true) }
            assertTrue(shown("Удалить csqtt0?") && shown("понадобится новая ссылка", substring = true))
            assertTrue("nothing before the answer", "POST nodes/n1/csqtt/csqtt0/delete" !in server.calls)
            // the connection on this phone goes too only when it is asked for
            compose.onNode(hasText("Подключение «Тестовый csqtt0»", substring = true)).performClick()
            compose.onAllNodes(hasText("Удалить")).onLast().performClick()
            compose.waitUntil(20_000) { "POST nodes/n1/csqtt/csqtt0/delete" in server.calls }
            idle()
            assertEquals("ok", ended().kind)
            assertTrue("its profile gone with it", runBlocking { store.swgRefs() }[profile] == null)
            compose.waitUntil(10_000) { !shown("csqtt0") && shown("Добавить сервер CSQTT в панель") }
        }
    }

    /** The node is away: the panel has the server no more, the box still does, and its row says so with nothing to press. */
    @Test
    fun aServerDeletedWithItsNodeAwayIsLeaving() {
        server.devices = 3
        server.online = false
        actionsRow()
        ActivityScenario.launch(MainActivity::class.java).use {
            swgRow()
            compose.waitUntil(10_000) { shown("Подключиться") }
            assertTrue(deploy.run(vps, RunRequest(Work.SwgRemove, "csqtt0")))
            compose.waitUntil(20_000) { shown("нет в панели", substring = true) }
            assertTrue(shown("нода его ещё не убрала", substring = true))
            assertTrue(!shown("В панели") && !shown("Подключиться"))
        }
    }

    /** A panel before 1.8.14 says no `devices`: the row with what works without them. */
    @Test
    fun anOlderPanelsRowHasNoNewButtons() {
        actionsRow()
        ActivityScenario.launch(MainActivity::class.java).use {
            swgRow()
            compose.waitUntil(10_000) { deploy.swgNodes.value[vps] != null }
            compose.waitForIdle()
            assertTrue(shown("В панели"))
            rowMenu("Подробнее")
            assertFalse(shown("Перезапустить") || shown("Удалить") || shown("Переименовать"))
        }
    }
}

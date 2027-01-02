package com.csqtt.client

import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onLast
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.csqtt.deploy.plan.Version
import com.csqtt.deploy.run.Attached
import com.csqtt.deploy.run.CancelOutcome
import com.csqtt.deploy.run.Connection
import com.csqtt.deploy.run.Core
import com.csqtt.deploy.run.OutsideCheck
import com.csqtt.deploy.run.PanelAnswer
import com.csqtt.deploy.run.RunEvent
import com.csqtt.deploy.run.RunInfo
import com.csqtt.deploy.run.RunPlan
import com.csqtt.deploy.run.RunResult
import com.csqtt.deploy.run.StartOutcome
import com.csqtt.deploy.ssh.HostKeyPins
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.BeforeClass
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.TimeUnit

/**
 * «Какой сервер оставить?» on the screen (card p3-move-twice): two servers on one port are told of once, one is picked with each
 * one's clients in sight, and the run of the picked one sets the other aside. The box is a stand-in.
 */
@RunWith(AndroidJUnit4::class)
class KeepServerScreenTest {
    companion object {
        @JvmStatic
        @BeforeClass
        fun noSystemPromptsOverTheApp() = ShellTestKit.noSystemPromptsOverTheApp()

        private const val HOST = "203.0.113.7"
        private const val OLDER = "aaaaaa"
        private const val NEWER = "bbbbbb"

        /** A server of ours on the port both have: [running], or ended by the other one and about to start again. */
        private fun ours(id: String, slot: Int, clients: Int, running: Boolean) = DeployResultSurvivesTest.ours(id).map { line ->
            val own = line.replace("--iface sqc2 --instance-slot 2", "--iface sqc$slot --instance-slot $slot")
                .replace("|public_ip=|domain=", "|public_ip=|domain=|clients=$clients")
            if (running) own else own.replace("active=active|sub=running", "active=activating|sub=auto-restart").replace("restarts=0", "restarts=1505")
        }
    }

    private class Server : Opener {
        val started = java.util.concurrent.CopyOnWriteArrayList<RunPlan>()
        @Volatile var here = ours(OLDER, 1, clients = 14, running = false) + ours(NEWER, 2, clients = 1, running = true)

        override fun open(access: VpsAccess, pins: HostKeyPins, stage: (CheckStage, RootWay?) -> Unit): Box = object : Box {
            override fun inspect(reach: List<String>): String =
                DeployResultSurvivesTest.reportWith(here)
            override fun start(runId: String, plan: RunPlan): StartOutcome = StartOutcome.Started(runId).also { started += plan }
            override fun attach(runId: String, onEvent: (RunEvent) -> Unit): Attached =
                RunResult("ok", "done", "", "").let { onEvent(RunEvent.Result(it)); Attached.Done(it) }
            override fun cancel(runId: String): CancelOutcome = CancelOutcome.Requested
            override fun runs(): List<RunInfo> = emptyList()
            override fun keptPlan(runId: String): String? = null
            override fun readBack(id: String, fallbackHost: String): Connection = Connection(HOST, 41111, 46002, null, "MainPass16chars00", "admin",
                "WebPass20characters0", "abcdef123456", null, panelHost = HOST)
            override fun journal(id: String): List<String> = emptyList()
            override fun close() {}
        }
    }

    @get:Rule
    val compose = createEmptyComposeRule()

    private val store by lazy { SettingsStore(InstrumentationRegistry.getInstrumentation().targetContext) }
    private val deploy get() = (InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as CsqttApplication).owners.deploy
    private lateinit var carriedBefore: () -> Version
    private lateinit var coreBefore: (String) -> Core?
    private val server = Server()
    private var vps = -1

    @Before
    fun aVps() = runBlocking {
        vps = checkNotNull(store.saveVpsAccess(null, VpsAccess(name = "Хельсинки", host = HOST, sshPort = "22", login = "root", password = "root-pw")))
        carriedBefore = deploy.carried
        coreBefore = deploy.core
        deploy.carried = { Version(2, 6, 0) }
        deploy.core = { Core(ByteArray(8), "2.6.0") }
        deploy.outside = { OutsideCheck(udp = true, panel = PanelAnswer.Status(200)) }
        deploy.opener = server
        deploy.checker = Checker { access, pins, stage, _ -> server.open(access, pins, stage).inspect(emptyList()) }
        deploy.form.value = null
        deploy.picked.value = vps
    }

    @After
    fun restore() = runBlocking {
        deploy.checker = EngineChecker
        deploy.opener = EngineOpener
        deploy.outside = { com.csqtt.deploy.run.Outside.check(it) }
        deploy.carried = carriedBefore
        deploy.core = coreBefore
        val until = System.nanoTime() + TimeUnit.SECONDS.toNanos(20)
        while (deploy.active.value != null && System.nanoTime() < until) Thread.sleep(20)
        deploy.closeResult(vps)
        deploy.picked.value = null
        store.deleteVps(vps, withProfiles = true)
        Unit
    }

    private fun shown(text: String, substring: Boolean = false): Boolean =
        compose.onAllNodes(hasText(text, substring = substring)).fetchSemanticsNodes().isNotEmpty()

    /** The screen as it is, for eyes: /data/local/tmp/keep-<name>.png. */
    private fun shot(name: String) {
        compose.waitForIdle()
        Thread.sleep(400)
        ShellTestKit.shell("screencap -p /data/local/tmp/keep-$name.png")
    }

    private fun check(until: String) {
        compose.waitUntil(15_000) { shown("Сервер") }
        compose.onAllNodes(hasText("Сервер")).onLast().performClick()
        compose.waitUntil(10_000) { shown("Проверить сервер") }
        compose.onNodeWithText("Проверить сервер").performScrollTo().performClick()
        compose.waitUntil(10_000) { shown(until) }
    }

    /** The note, the question with nothing chosen for the user, the pick, and what the run is given. */
    @Test
    fun theOnePickedStaysAndTheOtherIsSetAside() {
        ActivityScenario.launch(MainActivity::class.java).use {
            check("Два сервера на одном порту")
            assertEquals("told of once", 1, compose.onAllNodes(hasText("Два сервера на одном порту")).fetchSemanticsNodes().size)
            compose.onNodeWithText("Выбрать, какой оставить").performScrollTo()
            shot("note")
            compose.onNodeWithText("Выбрать, какой оставить").performClick()
            compose.waitUntil(5_000) { shown("Какой сервер оставить?") }
            assertTrue(shown("14 клиентов") && shown("1 клиент") && shown("сейчас не работает") && shown("работает"))
            compose.onNodeWithText("Оставить").assertIsNotEnabled()
            shot("question")
            compose.onNodeWithText("14 клиентов").performClick()
            compose.onNodeWithText("Оставить").assertIsEnabled()
            shot("picked")
            assertTrue("nothing runs before «Оставить»", server.started.isEmpty())
            compose.onNodeWithText("Оставить").performClick()
            compose.waitUntil(10_000) { server.started.isNotEmpty() }
            assertEquals(listOf("restart", OLDER, NEWER), server.started.single().let { plan -> listOf(plan.action, plan.values["id"], plan.values["aside"]) })
            compose.waitUntil(10_000) { !shown("Какой сервер оставить?") }
            shot("after")
        }
    }

    /** «Отмена» changes nothing. */
    @Test
    fun aCancelRunsNothing() {
        ActivityScenario.launch(MainActivity::class.java).use {
            check("Два сервера на одном порту")
            compose.onNodeWithText("Выбрать, какой оставить").performScrollTo().performClick()
            compose.waitUntil(5_000) { shown("Какой сервер оставить?") }
            compose.onNodeWithText("Отмена").performClick()
            compose.waitUntil(5_000) { !shown("Какой сервер оставить?") }
            assertTrue(server.started.isEmpty())
            assertTrue(shown("Два сервера на одном порту"))
        }
    }

    /** Opens the form; whether it says that the new server starts empty, and with which [button]. */
    private fun create(shot: String, button: String): Boolean {
        ActivityScenario.launch(MainActivity::class.java).use {
            check("Создать новый")
            compose.onNodeWithText("Создать новый").performScrollTo().performClick()
            compose.waitUntil(10_000) { shown("рядом с тем, что уже есть") && shown("Название сервера") }
            shot(shot)
            val said = shown("Новый сервер начнёт с пустого списка")
            assertEquals("the sentence and its button go together", said, shown("нажмите «$button»", substring = true))
            return said
        }
    }

    /** «Создать новый» beside an older server says that the new one starts with nobody, and what keeps the clients. */
    @Test
    fun besideAnOldServerTheNewOneIsSaidToStartEmpty() {
        server.here = ours(OLDER, 1, clients = 14, running = true)
        deploy.carried = { Version(2, 6, 1) }
        assertTrue(create("create-old", "Обновить"))
    }

    @Test
    fun besideABrokenServerTheRepairIsNamed() {
        server.here = ours(OLDER, 1, clients = 14, running = false)
        assertTrue(create("create-broken", "Починить"))
    }

    /** One that works and is up to date needs neither: nothing is said. */
    @Test
    fun besideAServerThatWorksNothingIsSaid() {
        server.here = ours(OLDER, 1, clients = 14, running = true)
        assertFalse(create("create-works", "Обновить"))
    }
}

package com.csqtt.client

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
import org.junit.Assert.assertNull
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.BeforeClass
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.TimeUnit

/**
 * «Панель не открылась» on the screen (card p3-panel-not-opened): after a run on a server that answers while its panel does not,
 * the card under the result says so and can be hidden; a silent server keeps its warning. The box is a stand-in.
 */
@RunWith(AndroidJUnit4::class)
class PanelNotOpenedTest {
    companion object {
        @JvmStatic
        @BeforeClass
        fun noSystemPromptsOverTheApp() = ShellTestKit.noSystemPromptsOverTheApp()

        private const val HOST = "203.0.113.7"
        private const val ID = "0a1b2c"
        private const val KEY = "sanity-csqtt-0a1b2c.service"
    }

    private class Server : Opener {
        override fun open(access: VpsAccess, pins: HostKeyPins, stage: (CheckStage, RootWay?) -> Unit): Box = object : Box {
            override fun inspect(reach: List<String>): String = DeployResultSurvivesTest.reportWith(DeployResultSurvivesTest.ours(ID))
            override fun start(runId: String, plan: RunPlan): StartOutcome = StartOutcome.Started(runId)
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

    /** The screen as it is, for eyes: /data/local/tmp/outside-<name>.png. */
    private fun shot(name: String) {
        compose.waitForIdle()
        Thread.sleep(400)
        ShellTestKit.shell("screencap -p /data/local/tmp/outside-$name.png")
    }

    private fun check(until: String) {
        compose.waitUntil(15_000) { shown("Сервер") }
        compose.onAllNodes(hasText("Сервер")).onLast().performClick()
        compose.waitUntil(10_000) { shown("Проверить сервер") }
        compose.onNodeWithText("Проверить сервер").performScrollTo().performClick()
        compose.waitUntil(10_000) { shown(until) }
    }

    /** What is asked from outside finds the panel shut: the card says that alone, and «Скрыть» puts it away for the next process. */
    @Test
    fun aPanelThatDidNotOpenIsSaidAsThatAndHidden() {
        deploy.outside = { OutsideCheck(udp = true, panel = PanelAnswer.NoAnswer("соединение отклонено")) }
        ActivityScenario.launch(MainActivity::class.java).use {
            check("CSQTT 2.6.0")
            assertTrue(deploy.run(vps, RunRequest(Work.Restart, KEY)))
            compose.waitUntil(15_000) { shown("Панель не открылась") }
            assertTrue(shown("Сервер отвечает, подключению это не мешает. С этого телефона не открылась только панель ($HOST, TCP 46002)."))
            assertTrue(shown("Если панель нужна, откройте этот порт в файрволе хостера. Через включённый VPN она может открываться и так."))
            assertFalse(shown("Снаружи не отвечает"))
            compose.onNodeWithText("Проверить снова").performScrollTo()
            shot("panel")
            // pressed again and still shut: it stays
            compose.onNodeWithText("Проверить снова").performClick()
            compose.waitUntil(10_000) { (deploy.states.value[vps] as? VpsState.Ended)?.rechecking == false }
            assertTrue(shown("Панель не открылась"))
            compose.onNodeWithText("Скрыть").performScrollTo().performClick()
            compose.waitUntil(5_000) { !shown("Панель не открылась") }
            assertTrue("the result itself stays", shown("Перезапущен"))
            shot("hidden")
            assertNull((deploy.states.value[vps] as VpsState.Ended).end.outside)
            val kept = java.io.File(InstrumentationRegistry.getInstrumentation().targetContext.filesDir, "deploy/$vps.run").readText()
            assertNull(kept, checkNotNull(RunRecord.decode(kept)).end?.outside)
        }
    }

    /** The server silent too: today's warning, with nothing to hide it. */
    @Test
    fun aSilentServerKeepsItsWarning() {
        deploy.outside = { OutsideCheck(udp = false, panel = PanelAnswer.NoAnswer("соединение отклонено")) }
        ActivityScenario.launch(MainActivity::class.java).use {
            check("CSQTT 2.6.0")
            assertTrue(deploy.run(vps, RunRequest(Work.Restart, KEY)))
            compose.waitUntil(15_000) { shown("Снаружи не отвечает") }
            assertTrue(shown("Сервер работает, но с интернета до него не достучаться", substring = true))
            assertFalse(shown("Скрыть"))
            compose.onNodeWithText("Проверить снова").performScrollTo()
            shot("server")
        }
    }
}

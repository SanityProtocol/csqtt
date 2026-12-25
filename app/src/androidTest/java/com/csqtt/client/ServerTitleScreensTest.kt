package com.csqtt.client

import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onLast
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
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
import kotlinx.coroutines.flow.first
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
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit

/**
 * A server's own name on the screens (card p3-server-title): typed first in «Создать новый», kept while «На swgPanel» is looked
 * at and through a recreate, in the plan and in the new profile's name; the card and its question are called by it; and
 * «Переименовать» changes both the card and the profile the app named, with nothing run on the server. The box is a stand-in.
 */
@RunWith(AndroidJUnit4::class)
class ServerTitleScreensTest {
    companion object {
        @JvmStatic
        @BeforeClass
        fun noSystemPromptsOverTheApp() = ShellTestKit.noSystemPromptsOverTheApp()

        private const val HOST = "203.0.113.63"
        private const val ID = "0a1b2c"
        private const val UNIT = "sanity-csqtt-$ID.service"
        private const val NAME = "\"Дом\" $(id) 'a"
    }

    private class Server : Opener {
        @Volatile var there = false
        @Volatile var title = ""
        @Volatile var created: RunPlan? = null
        val renamed = CopyOnWriteArrayList<Pair<String, String>>()

        override fun open(access: VpsAccess, pins: HostKeyPins, stage: (CheckStage, RootWay?) -> Unit): Box = object : Box {
            override fun inspect(reach: List<String>): String = if (!there) DeployChoiceSurvivesTest.report("noble")
                else com.csqtt.deploy.inspect.ServerTitle.inReport(DeployResultSurvivesTest.reportWith(DeployResultSurvivesTest.ours(ID)), ID, title)
            override fun start(runId: String, plan: RunPlan): StartOutcome = StartOutcome.Started(runId).also { if (plan.action == "create") created = plan }
            override fun attach(runId: String, onEvent: (RunEvent) -> Unit): Attached =
                RunResult("ok", "done", "", "").let { onEvent(RunEvent.Result(it)); Attached.Done(it) }
            override fun cancel(runId: String): CancelOutcome = CancelOutcome.Requested
            override fun runs(): List<RunInfo> = emptyList()
            override fun keptPlan(runId: String): String? = null
            override fun readBack(id: String, fallbackHost: String): Connection = Connection(HOST, 41111, 41222, null, "MainPass16chars00", "admin",
                "WebPass20characters0", "abcdef123456", null, panelHost = HOST, title = created?.let { com.csqtt.deploy.inspect.ServerTitle.decode(it.values["title"].orEmpty()) } ?: title)
            override fun journal(id: String): List<String> = emptyList()
            override fun rename(id: String, title: String) { renamed += id to title; this@Server.title = title }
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
        com.csqtt.client.ui.server.CreateDrafts.clear(vps)
        deploy.picked.value = null
        store.deleteVps(vps, withProfiles = true)
        Unit
    }

    private fun shown(text: String, substring: Boolean = false): Boolean =
        compose.onAllNodes(hasText(text, substring = substring)).fetchSemanticsNodes().isNotEmpty()

    /** The screen as it is, for eyes: /data/local/tmp/title-<name>.png. */
    private fun shot(name: String) {
        compose.waitForIdle()
        Thread.sleep(400)
        ShellTestKit.shell("screencap -p /data/local/tmp/title-$name.png")
    }

    private fun check(until: String) {
        compose.waitUntil(15_000) { shown("Сервер") }
        compose.onAllNodes(hasText("Сервер")).onLast().performClick()
        compose.waitUntil(10_000) { shown("Проверить сервер") }
        compose.onNodeWithText("Проверить сервер").performScrollTo().performClick()
        compose.waitUntil(10_000) { shown(until) }
    }

    private fun profile(): String = runBlocking { store.serverProfiles.first() }.single { it.vps == vps }.name

    @Test
    fun aNameTypedInTheFormGoesToTheServerAndNamesTheConnection() {
        ActivityScenario.launch(MainActivity::class.java).use { app ->
            check("Создать новый")
            compose.onNodeWithText("Создать новый").performScrollTo().performClick()
            compose.waitUntil(10_000) { shown("Установить отдельно") }
            shot("form-empty")
            compose.onAllNodes(hasSetTextAction()).onFirst().performTextInput(NAME)
            compose.waitUntil(5_000) { shown(NAME) && shown("Новый сервер «$NAME»", substring = true) && shown("Профиль «$NAME» создастся", substring = true) }
            app.recreate()
            compose.waitUntil(15_000) { shown("Установить отдельно") && shown(NAME) }
            shot("form-named")
            compose.onNodeWithText("Установить отдельно").performScrollTo().performClick()
            compose.waitUntil(15_000) { shown("Установлено: CSQTT 2.6.0") }
            shot("result")
            assertEquals(NAME, com.csqtt.deploy.inspect.ServerTitle.decode(checkNotNull(server.created).values["title"].orEmpty()))
            compose.waitUntil(10_000) { runBlocking { store.serverProfiles.first() }.any { it.vps == vps } }
            assertEquals(NAME, profile())
        }
    }

    @Test
    fun aServerIsRenamedFromItsMenuWithTheProfileTheAppNamed() {
        server.there = true
        runBlocking { store.saveReadBack(vps, null, ServerRecord(HOST, 41111, 41222, HOST, "MainPass16chars00", "admin", "WebPass20characters0", "abcdef123456", null), fresh = true) }
        assertEquals("Хельсинки", profile())
        ActivityScenario.launch(MainActivity::class.java).use {
            check(UNIT)
            shot("card-plain")
            rename(NAME, follows = "Хельсинки")
            compose.waitUntil(10_000) { shown(NAME) && !shown("Переименовать сервер") }
            assertFalse("the card has the name in the service's place", shown(UNIT))
            assertTrue(shown("CSQTT 2.6.0 · systemd", substring = true))
            assertEquals(listOf(ID to NAME), server.renamed.toList())
            compose.waitUntil(10_000) { profile() == NAME }
            shot("card-named")

            // what is asked before a delete names the server and the service it is
            menu("Удалить")
            compose.waitUntil(10_000) { shown("Удалить «$NAME»?") }
            assertTrue(shown(UNIT))
            shot("delete")
            compose.onAllNodes(hasText("Отмена")).onLast().performClick()

            // no name again: the card and the profile as they were
            rename("", follows = NAME)
            compose.waitUntil(10_000) { shown(UNIT) && shown("CSQTT 2.6.0 · сборка SanityProtocol") }
            compose.waitUntil(10_000) { profile() == "Хельсинки" }
            assertTrue("nothing ran on the server", server.created == null)
        }
    }

    private fun menu(row: String) {
        compose.waitUntil(10_000) { compose.onAllNodes(hasContentDescription("Ещё действия")).fetchSemanticsNodes().isNotEmpty() }
        compose.onAllNodes(hasContentDescription("Ещё действия")).onFirst().performScrollTo().performClick()
        compose.waitUntil(5_000) { shown(row) }
        compose.onAllNodes(hasText(row)).onFirst().performClick()
    }

    private fun rename(to: String, follows: String) {
        menu("Переименовать")
        compose.waitUntil(5_000) { shown("Переименовать сервер") && shown("Профиль «$follows» на этом телефоне", substring = true) }
        compose.onAllNodes(hasSetTextAction()).onLast().performTextReplacement(to)
        if (to.isNotEmpty()) shot("rename")
        compose.onNodeWithText("Сохранить").performClick()
    }
}

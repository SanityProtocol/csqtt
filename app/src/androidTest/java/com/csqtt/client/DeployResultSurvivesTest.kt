package com.csqtt.client

import android.app.NotificationManager
import android.content.Context
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onLast
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.csqtt.client.ShellTestKit.recreateFromSavedStateAlone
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
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * «Сервер»'s runs on the screen (P3 B4b-1; §4.2 rules 8 and 9): «Создать новый» asks first, runs with its card in
 * place and a foreground service beside it, and ends in a result that stays — after the screen is made again and in a
 * new process — until it is put away; a profile named by the VPS is there, written from the read-back; while the
 * result's VPS is not on the screen it is in the notifications as «Требуется ваше внимание». The box is a stand-in
 * that answers as the engine's does: there is no VPS to sign in to.
 */
@RunWith(AndroidJUnit4::class)
class DeployResultSurvivesTest {
    companion object {
        @JvmStatic
        @BeforeClass
        fun noSystemPromptsOverTheApp() = ShellTestKit.noSystemPromptsOverTheApp()

        private const val HOST = "203.0.113.62"
        private const val DONE = "Установлено: CSQTT 2.6.0"

        /** A report of the engine's own test data with [more] lines after it: the box with a server of ours on it. */
        private fun reportWith(more: List<String>): String {
            val lines = DeployChoiceSurvivesTest.report("noble").lines().filter { it.startsWith("CSQTT_") && !it.startsWith("CSQTT_END") } + more
            return lines.joinToString("\n") + "\nCSQTT_END|${lines.size}\n"
        }

        private fun ours(id: String): List<String> = listOf(
            "CSQTT_INV|exe|sha=${id}0000000000000000000000000000000000000000000000000000000000|path=/opt/sanityprotocol/csqtt/$id/current/csqtt-server|" +
                "size=1|label=v2.6.0|caption=1|startup=2.6.0|swg=1|mrtt=0",
            "CSQTT_INV|bin|path=/opt/sanityprotocol/csqtt/$id/current/csqtt-server|sha=${id}0000000000000000000000000000000000000000000000000000000000",
            "CSQTT_INV|unit|id=sanity-csqtt-$id.service|load=loaded|active=active|sub=running|result=success|status=0|restarts=0|pid=0|file_state=enabled|" +
                "fragment=/etc/systemd/system/sanity-csqtt-$id.service|exec=/opt/sanityprotocol/csqtt/$id/current/csqtt-server|exec_ok=1|" +
                "flags=--listen 0.0.0.0:41111 --web-port 41222 --config-dir /var/lib/sanityprotocol/csqtt/$id --instance sqc-$id --iface sqc2 --instance-slot 2|" +
                "pre=|pre_status=|env=",
            "CSQTT_INV|store|dir=/var/lib/sanityprotocol/csqtt/$id|files=csqtt.db,env,manifest.json|lock=none|schema=table:client_groups|" +
                "env_keys=CSQTT_WEB_PASS|public_ip=|domain=",
        )
    }

    /** The box: a clean VPS until a create was started on it, with that server on it from then on. */
    private class Server(private val hold: CountDownLatch?) : Opener {
        @Volatile var created: String? = null
        @Volatile var removed: RunPlan? = null
        val following = CountDownLatch(1)

        override fun open(access: VpsAccess, pins: HostKeyPins, stage: (CheckStage, RootWay?) -> Unit): Box = object : Box {
            override fun inspect(reach: List<String>): String = reportWith(created?.let(::ours).orEmpty())
            override fun start(runId: String, plan: RunPlan): StartOutcome {
                if (plan.action == "create") created = plan.values["id"]
                if (plan.action == "remove") {
                    removed = plan
                    created = null
                }
                return StartOutcome.Started(runId)
            }

            override fun attach(runId: String, onEvent: (RunEvent) -> Unit): Attached {
                onEvent(RunEvent.Phase("stage"))
                onEvent(RunEvent.Percent(40))
                onEvent(RunEvent.Output("a line of the run"))
                following.countDown()
                hold?.await(20, TimeUnit.SECONDS)
                onEvent(RunEvent.Phase("verify"))
                val result = RunResult("ok", "done", "", "")
                onEvent(RunEvent.Result(result))
                return Attached.Done(result)
            }

            override fun cancel(runId: String): CancelOutcome = CancelOutcome.Requested
            override fun runs(): List<RunInfo> = emptyList()
            override fun keptPlan(runId: String): String? = null
            override fun readBack(id: String, fallbackHost: String): Connection =
                Connection(HOST, 41111, 41222, null, "MainPass16chars00", "admin", "WebPass20characters0", "abcdef123456", null, panelHost = HOST)

            override fun journal(id: String): List<String> = emptyList()
            override fun close() {}
        }
    }

    @get:Rule
    val compose = createEmptyComposeRule()

    private val context: Context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val store by lazy { SettingsStore(context) }
    private val deploy get() = (context.applicationContext as CsqttApplication).owners.deploy
    private lateinit var layoutBefore: HomeLayout
    private lateinit var carriedBefore: () -> Version
    private lateinit var coreBefore: (String) -> Core?
    private var vps = -1

    /** What a held run waits on: let go at the test's end whatever became of the test, so no run outlives it. */
    private val hold = CountDownLatch(1)

    @Before
    fun aVpsNeverChecked() = runBlocking {
        layoutBefore = store.homeLayout.first()
        store.saveHomeLayout(HomeLayout.List)
        vps = checkNotNull(store.saveVpsAccess(null, VpsAccess(name = "Хельсинки", host = HOST, sshPort = "22", login = "root", password = "pw")))
        carriedBefore = deploy.carried
        coreBefore = deploy.core
        // the build under test carries 2.6.0 and a core for the box, whatever the worktree's assets hold
        deploy.carried = { Version(2, 6, 0) }
        deploy.core = { Core(ByteArray(8), "2.6.0") }
        deploy.outside = { OutsideCheck(udp = true, panel = PanelAnswer.Status(200)) }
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
        deploy.cancel(vps)
        hold.countDown()
        val until = System.nanoTime() + TimeUnit.SECONDS.toNanos(20)
        while (deploy.active.value != null && System.nanoTime() < until) Thread.sleep(20)
        deploy.closeResult(vps)
        deploy.picked.value = null
        deploy.form.value = null
        // the profile the run wrote links the record: it goes with it
        store.deleteVps(vps, withProfiles = true)
        store.saveHomeLayout(layoutBefore)
    }

    private fun shown(text: String, substring: Boolean = false): Boolean =
        compose.onAllNodes(hasText(text, substring = substring)).fetchSemanticsNodes().isNotEmpty()

    private fun tab(name: String) = compose.onAllNodes(hasText(name)).onLast().performClick()

    private fun notices(id: Int): Int = context.getSystemService(NotificationManager::class.java).activeNotifications.count { it.id == id }

    private fun use(server: Server) {
        deploy.opener = server
        deploy.checker = Checker { access, pins, stage, _ -> server.open(access, pins, stage).inspect(emptyList()) }
    }

    @Test
    fun aRunsResultStaysUntilItIsPutAwayAndIsThereInANewProcess() {
        val server = Server(hold = null)
        use(server)
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            compose.waitUntil(15_000) { shown("Сервер") }
            compose.onNodeWithText("Сервер").performClick()
            compose.waitUntil(10_000) { shown("Проверить сервер") }
            compose.onNodeWithText("Проверить сервер").performScrollTo().performClick()
            compose.waitUntil(10_000) { shown("Создать новый") }

            // the form (B4b-2): what it will change, in the engine's own words; nothing is sent before «Установить»
            compose.onNodeWithText("Создать новый").performScrollTo().performClick()
            compose.waitUntil(10_000) { shown("Установить") }
            assertTrue(shown("Будет") && shown("Не изменится"))
            assertTrue(shown("Новый сервер sqc-", substring = true))
            assertTrue("the new profile is named in it", shown("Профиль «Хельсинки» создастся после установки", substring = true))
            assertEquals(null, server.created)
            compose.onNodeWithText("Установить").performScrollTo().performClick()

            // the result, with the profile the read-back wrote, and under it the list as the box is now
            compose.waitUntil(15_000) { shown(DONE) }
            val id = checkNotNull(server.created)
            assertTrue(shown("Профиль «Хельсинки» создан", substring = true))
            compose.waitUntil(10_000) { shown("CSQTT 2.6.0 · сборка SanityProtocol") }
            assertTrue(shown("sanity-csqtt-$id.service"))
            val profile = runBlocking { store.serverProfiles.first() }.single { it.vps == vps }
            assertEquals(listOf<Any>("Хельсинки", HOST, 41111), listOf(profile.name, profile.host, profile.port))
            // the result is the question now: on the tab's badge
            assertTrue(compose.onAllNodes(hasContentDescription(DONE, substring = true)).fetchSemanticsNodes().isNotEmpty())
            // nothing of a password is kept beside the result
            val kept = File(context.filesDir, "deploy/$vps.run").readText()
            assertFalse(kept.contains("MainPass16chars00") || kept.contains("WebPass20characters0") || kept.contains("abcdef123456"))
            // its VPS is on the screen: no notification for it
            assertEquals(0, notices(ServerNotices.ATTENTION_ID))

            // the screen made again from its saved state alone
            scenario.recreateFromSavedStateAlone()
            compose.waitUntil(10_000) { shown(DONE) }

            // a new process has the files alone: an owner made over the app's files holds the same result
            val later = DeployOwner(Questions(), File(context.filesDir, "deploy"), SshHostKeyStore(context), store::vpsAccess, { Version(2, 6, 0) })
            later.records(runBlocking { store.vpsEntries.first() })
            val restored = later.states.value[vps] as VpsState.Ended
            assertTrue(restored.end.ok && restored.end.profileName == "Хельсинки")
            assertEquals(1, restored.box!!.entries.size)

            // away from its list the result is in the notifications, and on «Главная» as the question's card
            tab("Главная")
            compose.waitUntil(10_000) { shown(DONE) }
            compose.waitUntil(10_000) { notices(ServerNotices.ATTENTION_ID) == 1 }
            compose.onNodeWithText("Открыть").performScrollTo().performClick()
            compose.waitUntil(10_000) { shown("К серверам") }
            compose.waitUntil(10_000) { notices(ServerNotices.ATTENTION_ID) == 0 }

            // put away: the list stays, and asks nothing
            compose.onNodeWithText("К серверам").performScrollTo().performClick()
            compose.waitUntil(10_000) { !shown(DONE) }
            assertTrue(shown("sanity-csqtt-$id.service"))
            assertTrue(compose.onAllNodes(hasContentDescription(DONE, substring = true)).fetchSemanticsNodes().isEmpty())
            tab("Главная")
            compose.waitUntil(10_000) { shown("Хельсинки") }
            assertFalse(shown(DONE))
            assertEquals(0, notices(ServerNotices.ATTENTION_ID))

            // «Удалить вместе с базой»: what is lost is typed for, and the profile goes with its server unless unticked
            tab("Сервер")
            compose.waitUntil(10_000) { shown("sanity-csqtt-$id.service") }
            compose.onNodeWithContentDescription("Ещё действия").performScrollTo().performClick()
            compose.waitUntil(5_000) { shown("Удалить вместе с базой") }
            compose.onNodeWithText("Удалить вместе с базой").performClick()
            compose.waitUntil(5_000) { shown("Удалить sanity-csqtt-$id.service вместе с базой?") }
            assertTrue(shown("Профиль «Хельсинки» удалится из приложения"))
            assertTrue(shown("База клиентов: пароли и ссылки всех клиентов"))
            val delete = compose.onAllNodes(hasText("Удалить")).onLast()
            delete.assertIsNotEnabled()
            compose.onNode(hasSetTextAction()).performTextInput("удалить sanity-csqtt-$id.service вместе с базой")
            delete.assertIsEnabled()
            delete.performClick()
            compose.waitUntil(15_000) { shown("Удалено") }
            assertEquals("purge=1", "1", server.removed?.values?.get("purge"))
            assertTrue(shown("Профиль «Хельсинки» удалён из приложения"))
            compose.waitUntil(10_000) { runBlocking { store.serverProfiles.first() }.none { it.vps == vps } }
            assertFalse("the box as it is now: the server is gone from the list", shown("sanity-csqtt-$id.service"))
        }
    }

    @Test
    fun theServiceIsThereWhileARunGoesOnAndEndsWithIt() {
        val server = Server(hold)
        use(server)
        ActivityScenario.launch(MainActivity::class.java).use {
            compose.waitUntil(15_000) { shown("Сервер") }
            compose.onNodeWithText("Сервер").performClick()
            compose.waitUntil(10_000) { shown("Проверить сервер") }
            compose.onNodeWithText("Проверить сервер").performScrollTo().performClick()
            compose.waitUntil(10_000) { shown("Создать новый") }
            assertFalse(DeployService.alive)
            compose.onNodeWithText("Создать новый").performScrollTo().performClick()
            compose.waitUntil(10_000) { shown("Установить") }
            compose.onNodeWithText("Установить").performScrollTo().performClick()

            // the run's card in place, the service in the foreground with the run's line
            assertTrue(server.following.await(15, TimeUnit.SECONDS))
            compose.waitUntil(10_000) { shown("Идёт установка") && shown("40 %") }
            assertTrue(shown("Загрузка сервера на VPS") && shown("Отменить"))
            compose.waitUntil(10_000) { DeployService.alive && notices(ServerNotices.RUN_ID) == 1 }
            assertTrue(deploy.busy.value)
            // a second run is not started while this one goes on
            assertFalse(deploy.run(vps, RunRequest(Work.Create)))

            hold.countDown()
            compose.waitUntil(15_000) { shown(DONE) }
            compose.waitUntil(10_000) { !DeployService.alive && notices(ServerNotices.RUN_ID) == 0 }
            assertFalse(deploy.busy.value)
        }
    }
}

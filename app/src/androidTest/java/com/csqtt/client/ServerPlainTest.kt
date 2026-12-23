package com.csqtt.client

import android.app.Activity
import android.app.Instrumentation
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onLast
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.csqtt.client.ui.shell.vpnConsent
import com.csqtt.deploy.plan.Version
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
import com.csqtt.deploy.run.StartOutcome
import com.csqtt.deploy.ssh.HostKeyPins
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.AfterClass
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.BeforeClass
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * «Сервер» made plain (P3 plan §0 item 26; the operator, 2026-12-09: «I added a server, clicked connect. Then I see 2 more
 * connect buttons… If I am connected - why do I see "connect" buttons again?»): «Подключиться» on a server is one tap to
 * a running VPN — with no profile on the phone the read-back is drawn in the server's own card, then the profile is
 * picked and the VPN started; while the VPN is on it the card says so in the button's place; with the profile there the
 * tap picks and starts, no SSH; and the app's one start asks Android's VPN question from «Сервер» too. The box is a
 * stand-in, the start is recorded: there is no VPS and no tunnel.
 */
@RunWith(AndroidJUnit4::class)
class ServerPlainTest {
    companion object {
        @JvmStatic
        @BeforeClass
        fun noSystemPromptsOverTheApp() {
            ShellTestKit.noSystemPromptsOverTheApp()
            // a profile of «Свой звонок» starts only with a VK account on the phone
            ShellTestKit.aVkAccountOnThePhone()
        }

        @JvmStatic
        @AfterClass
        fun noAccount() = ShellTestKit.noTestAccount()

        private const val HOST = "203.0.113.63"
        private const val ID = "0a1b2c"
        private const val NO_PROFILE = "Профиля на телефоне нет: «Подключиться» создаст его и включит VPN"
    }

    /** A VPS with one server of ours on it. Nothing runs there; its read-back waits on [gate] while one is set. */
    private class Server : Opener {
        val opens = AtomicInteger()
        @Volatile var gate: CountDownLatch? = null

        /** The read-back fails while set: the settings cannot be read. */
        @Volatile var refuse = false

        override fun open(access: VpsAccess, pins: HostKeyPins, stage: (CheckStage, RootWay?) -> Unit): Box {
            opens.incrementAndGet()
            return object : Box {
                override fun inspect(reach: List<String>): String = DeployResultSurvivesTest.reportWith(DeployResultSurvivesTest.ours(ID))
                override fun start(runId: String, plan: RunPlan): StartOutcome = StartOutcome.Refused("nothing runs on this box")
                override fun attach(runId: String, onEvent: (RunEvent) -> Unit): Attached = error("nothing runs on this box")
                override fun cancel(runId: String): CancelOutcome = CancelOutcome.Requested
                override fun runs(): List<RunInfo> = emptyList()
                override fun keptPlan(runId: String): String? = null
                override fun readBack(id: String, fallbackHost: String): Connection {
                    gate?.await(20, TimeUnit.SECONDS)
                    if (refuse) throw ReadBackFailed("the read-back has no udp_port")
                    return Connection(HOST, 41111, 41222, null, "MainPass16chars00", "admin", "WebPass20characters0", "abcdef123456", null, panelHost = HOST)
                }

                override fun journal(id: String): List<String> = emptyList()
                override fun close() {}
            }
        }
    }

    @get:Rule
    val compose = createEmptyComposeRule()

    private val context: Context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val store by lazy { SettingsStore(context) }
    private val owners get() = (context.applicationContext as CsqttApplication).owners
    private val deploy get() = owners.deploy
    private val server = Server()
    private val started = CopyOnWriteArrayList<Intent>()
    private lateinit var startBefore: (Context, Intent) -> Unit
    private lateinit var consentBefore: (Context) -> Intent?
    private lateinit var carriedBefore: () -> Version
    private lateinit var coreBefore: (String) -> Core?
    private lateinit var before: String
    private var vps = -1

    @Before
    fun aVpsWithAServerOfOurs() = runBlocking {
        before = store.exportBackupJson(serverSecrets = true)
        vps = checkNotNull(store.saveVpsAccess(null, VpsAccess(name = "Хельсинки", host = HOST, sshPort = "22", login = "root", password = "pw")))
        // the build under test carries 2.6.0 — the server's own version, so «Подключиться» is offered, not «Обновить» —
        // whatever the worktree's assets hold
        carriedBefore = deploy.carried
        coreBefore = deploy.core
        deploy.carried = { Version(2, 6, 0) }
        deploy.core = { Core(ByteArray(8), "2.6.0") }
        deploy.opener = server
        deploy.checker = Checker { access, pins, stage, _ -> server.open(access, pins, stage).inspect(emptyList()) }
        deploy.outside = { OutsideCheck(udp = true, panel = PanelAnswer.Status(200)) }
        deploy.form.value = null
        deploy.picked.value = vps
        off()
        startBefore = startSend
        consentBefore = vpnConsent
        startSend = { _, intent -> started += intent }
        // Android's VPN question, answered beforehand; the test that asks it says its own
        vpnConsent = { null }
    }

    @After
    fun putBack() = runBlocking {
        startSend = startBefore
        vpnConsent = consentBefore
        server.gate?.countDown()
        val until = System.nanoTime() + TimeUnit.SECONDS.toNanos(20)
        while (deploy.active.value != null && System.nanoTime() < until) Thread.sleep(20)
        // a good end is said for 5 s on its VPS's index, and the next test's VPS takes the same free index: nothing said is
        // left over for it
        deploy.goodEnd.value?.let { said -> (said.atMs + GoodEnd.SHOWN_MS - System.currentTimeMillis()).takeIf { it > 0 }?.let { Thread.sleep(it + 200) } }
        deploy.carried = carriedBefore
        deploy.core = coreBefore
        deploy.checker = EngineChecker
        deploy.opener = EngineOpener
        deploy.outside = { com.csqtt.deploy.run.Outside.check(it) }
        deploy.picked.value = null
        off()
        store.deleteVps(vps, withProfiles = true)
        assertTrue(store.restoreBackupJson(before))
    }

    @Suppress("UNCHECKED_CAST")
    private fun <T> hidden(name: String): MutableStateFlow<T> =
        TunnelManager::class.java.getDeclaredField(name).apply { isAccessible = true }.get(TunnelManager) as MutableStateFlow<T>

    // the tunnel's states as the manager would say them, with no tunnel (HomeMotionTest's): the screens read nothing else
    private fun off() {
        TunnelManager.running.value = false; TunnelManager.starting.value = false; TunnelManager.stopping.value = false
        TunnelManager.vpnReady.value = false; TunnelManager.activeWorkers.value = 0; TunnelManager.targetWorkers.value = 0
        TunnelManager.failure.value = null
        hidden<Boolean>("tunconfThisProcess").value = false; hidden<Boolean>("everConnected").value = false
        hidden<Int>("readyAhead").value = 0
    }

    private fun connected() {
        TunnelManager.running.value = true; TunnelManager.targetWorkers.value = 3
        hidden<Boolean>("tunconfThisProcess").value = true; TunnelManager.vpnReady.value = true; TunnelManager.activeWorkers.value = 3
    }

    private fun shown(text: String, substring: Boolean = false): Boolean =
        compose.onAllNodes(hasText(text, substring = substring)).fetchSemanticsNodes().isNotEmpty()

    /** This VPS's notices of [id] (another test's VPS may still have its own). */
    private fun notices(id: Int): Int = context.getSystemService(NotificationManager::class.java).activeNotifications
        .count { it.id == id && it.tag == DeployOwner.questionId(vps) }

    private fun checkTheServer() {
        compose.waitUntil(15_000) { shown("Сервер") }
        compose.onAllNodes(hasText("Сервер")).onLast().performClick()
        compose.waitUntil(10_000) { shown("Проверить сервер") }
        compose.onNodeWithText("Проверить сервер").performScrollTo().performClick()
        compose.waitUntil(10_000) { shown("sanity-csqtt-$ID.service") }
    }

    @Test
    fun oneTapOnAServerWithNoProfileReadsItBackInItsCardThenPicksItAndStartsTheVpn() {
        server.gate = CountDownLatch(1)
        ActivityScenario.launch(MainActivity::class.java).use {
            checkTheServer()
            assertTrue(shown(NO_PROFILE))
            compose.onAllNodes(hasText("Подключиться")).onFirst().performScrollTo().performClick()

            // in the server's own card: the button busy, its rows, never the run's card over the list
            compose.waitUntil(10_000) { shown("Подключение…") && shown("Читаем настройки с сервера") }
            assertTrue(shown("Включаем VPN"))
            assertFalse("no run card", shown("Отменить"))
            assertTrue(shown("sanity-csqtt-$ID.service"))
            checkNotNull(server.gate).countDown()

            // said once, in its line; then the profile picked and the VPN started — the START recorded, for that profile
            compose.waitUntil(15_000) { shown("Профиль «Хельсинки» создан") }
            // read back (the run over, its end said), the VPN being started: the card's button is still the tap's, busy
            // (the review's F4) — read after the run's end, inside the end's 5 s
            compose.waitUntil(15_000) { deploy.goodEnd.value?.connects == true && deploy.active.value == null }
            compose.waitForIdle()
            assertTrue(shown("Подключение…") && !shown("Подключиться"))
            compose.waitUntil(10_000) { started.isNotEmpty() }
            val profile = runBlocking { store.serverProfiles.first() }.single { it.vps == vps }.index
            assertEquals(profile, started.single().getIntExtra(CsqttConstants.General.EXTRA_RUN_PROFILE, -1))
            assertEquals(profile, runBlocking { store.connectionProfile.first() })
            // nothing called for anywhere else: no question, no «Требуется ваше внимание», no result to put away
            assertTrue(owners.questions.pending.value.none { it.id == DeployOwner.questionId(vps) })
            assertEquals(0, notices(ServerNotices.ATTENTION_ID))
            assertFalse(shown("К серверам"))
            assertTrue(shown("Профиль на телефоне: «Хельсинки»"))

            // the VPN on it: Home's word in the button's place, no «Подключиться» on that server
            connected()
            compose.waitUntil(10_000) { shown("Подключено") && !shown("Подключиться") }

            // off again: «Подключиться» is the pick and the start, with no SSH
            off()
            compose.waitUntil(10_000) { shown("Подключиться") }
            val opens = server.opens.get()
            started.clear()
            compose.onAllNodes(hasText("Подключиться")).onFirst().performScrollTo().performClick()
            compose.waitUntil(10_000) { started.isNotEmpty() }
            assertEquals(profile, started.single().getIntExtra(CsqttConstants.General.EXTRA_RUN_PROFILE, -1))
            assertEquals("no SSH: the profile was there", opens, server.opens.get())
        }
    }

    /**
     * The review's F1: «Повторить» of a «Подключиться» whose read-back failed is the same tap — read back, picked, started.
     */
    @Test
    fun theRetryOfAFailedOneTapIsTheOneTapAgain() {
        server.refuse = true
        ActivityScenario.launch(MainActivity::class.java).use {
            checkTheServer()
            compose.onAllNodes(hasText("Подключиться")).onFirst().performScrollTo().performClick()
            compose.waitUntil(15_000) { shown("Повторить") }
            assertTrue("nothing started on a failed read-back", started.isEmpty())
            server.refuse = false
            compose.onNodeWithText("Повторить").performScrollTo().performClick()
            compose.waitUntil(15_000) { started.isNotEmpty() }
            val profile = runBlocking { store.serverProfiles.first() }.single { it.vps == vps }.index
            assertEquals(profile, started.single().getIntExtra(CsqttConstants.General.EXTRA_RUN_PROFILE, -1))
        }
    }

    /** Item 21 of 2.6.1: «Подробнее» of a server with no profile reads its panel's sign-in over SSH, and makes nothing of it. */
    @Test
    fun detailsReadThePanelOfAServerWithNoProfile() {
        ActivityScenario.launch(MainActivity::class.java).use {
            checkTheServer()
            server.refuse = true
            compose.onAllNodes(hasText("Подробнее")).onFirst().performScrollTo().performClick()
            compose.waitUntil(10_000) { shown("Настройки подключения с сервера прочитать не удалось") }
            server.refuse = false
            server.gate = CountDownLatch(1)
            compose.onNodeWithText("Повторить").performScrollTo().performClick()
            compose.waitUntil(10_000) { shown("Читаем доступ к панели с сервера") }
            checkNotNull(server.gate).countDown()
            compose.waitUntil(10_000) { shown("https://$HOST:41222/abcdef123456/") }
            assertTrue(shown("admin") && shown("Открыть панель"))
            assertFalse("hidden until «Показать»", shown("WebPass20characters0"))
            compose.onNodeWithText("Показать").performScrollTo().performClick()
            compose.waitUntil(5_000) { shown("WebPass20characters0") }
            assertTrue("no profile made", runBlocking { store.serverProfiles.first() }.none { it.vps == vps })
            assertTrue(started.isEmpty())
            // closed and opened again: read again, nothing was kept
            val opens = server.opens.get()
            compose.onNodeWithText("Закрыть").performScrollTo().performClick()
            compose.waitUntil(5_000) { !shown("Доступ к панели") }
            compose.onAllNodes(hasText("Подробнее")).onFirst().performScrollTo().performClick()
            compose.waitUntil(10_000) { shown("https://$HOST:41222/abcdef123456/") }
            assertFalse(shown("WebPass20characters0"))
            assertEquals(opens + 1, server.opens.get())
        }
    }

    /**
     * The plan review's round 7: the start moved from «Главная» to the shell, so a new user's first start — from a server's
     * card, with no VPN consent yet — asks Android's question as the C's does; refused, the app says so and starts nothing.
     */
    @Test
    fun theCardAsksAndroidsVpnQuestionWhereThePhoneHasNoConsent() {
        runBlocking {
            store.saveReadBack(vps, null, ServerRecord(HOST, 41111, 41222, HOST, "MainPass16chars00", "admin", "WebPass20characters0", "abcdef123456", null), fresh = true)
        }
        val asked = Intent().setClassName(context.packageName, "com.csqtt.client.NoVpnConsentYet")
        vpnConsent = { asked }
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val monitor = instrumentation.addMonitor("com.csqtt.client.NoVpnConsentYet", Instrumentation.ActivityResult(Activity.RESULT_CANCELED, null), true)
        try {
            ActivityScenario.launch(MainActivity::class.java).use {
                checkTheServer()
                compose.waitUntil(10_000) { shown("Профиль на телефоне: «Хельсинки»") }
                val opens = server.opens.get()
                compose.onAllNodes(hasText("Подключиться")).onFirst().performScrollTo().performClick()
                compose.waitUntil(10_000) { monitor.hits == 1 }
                compose.waitUntil(10_000) { shown("VPN-разрешение не выдано") }
                assertTrue("nothing started without the consent", started.isEmpty())
                assertEquals("no SSH for a profile that is there", opens, server.opens.get())
            }
        } finally {
            instrumentation.removeMonitor(monitor)
        }
    }
}

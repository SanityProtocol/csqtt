package com.csqtt.client

import android.content.Context
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.performTouchInput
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
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import com.csqtt.client.ui.shell.vpnConsent
import androidx.compose.ui.graphics.toArgb
import com.csqtt.client.ui.design.DarkPalette
import com.csqtt.client.ui.design.LightPalette
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.BeforeClass
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * P3 B4b-2 on the device (card p3-b4b2-pause; the operator, 2026-12-02 and 2026-12-03): «Приостановить туннель» in a
 * run's question and on its card, over the server the tunnel connects to only; the paused «Главная» of both layouts,
 * whose C resumes and whose «Отключить VPN» stops, for a server's work and for the Wi-Fi alike; and a password the
 * server refused, answered by «Обновить с сервера» — or, with no SSH access, by the profile's form and «Добавить VPS».
 * The tunnel's own pause (TunnelService) is the live proof's: here the screens, the owner and what they send.
 */
@RunWith(AndroidJUnit4::class)
class PauseAndPasswordTest {
    companion object {
        @JvmStatic
        @BeforeClass
        fun noSystemPromptsOverTheApp() = ShellTestKit.noSystemPromptsOverTheApp()

        private const val HOST = "203.0.113.64"
        private const val ID = "5e6f70"

        /** The box: noble with a server of ours on it, at UDP 41111. */
        private fun report(): String {
            val lines = DeployChoiceSurvivesTest.report("noble").lines().filter { it.startsWith("CSQTT_") && !it.startsWith("CSQTT_END") } + listOf(
                "CSQTT_INV|exe|sha=${ID}0000000000000000000000000000000000000000000000000000000000|path=/opt/sanityprotocol/csqtt/$ID/current/csqtt-server|" +
                    "size=1|label=v2.6.0|caption=1|startup=2.6.0|swg=1|mrtt=0",
                "CSQTT_INV|bin|path=/opt/sanityprotocol/csqtt/$ID/current/csqtt-server|sha=${ID}0000000000000000000000000000000000000000000000000000000000",
                "CSQTT_INV|unit|id=sanity-csqtt-$ID.service|load=loaded|active=active|sub=running|result=success|status=0|restarts=0|pid=0|file_state=enabled|" +
                    "fragment=/etc/systemd/system/sanity-csqtt-$ID.service|exec=/opt/sanityprotocol/csqtt/$ID/current/csqtt-server|exec_ok=1|" +
                    "flags=--listen 0.0.0.0:41111 --web-port 41222 --config-dir /var/lib/sanityprotocol/csqtt/$ID --instance sqc-$ID --iface sqc2 --instance-slot 2|" +
                    "pre=|pre_status=|env=",
                "CSQTT_INV|store|dir=/var/lib/sanityprotocol/csqtt/$ID|files=csqtt.db,env,manifest.json|lock=none|schema=table:client_groups|" +
                    "env_keys=CSQTT_WEB_PASS|public_ip=|domain=",
            )
            return lines.joinToString("\n") + "\nCSQTT_END|${lines.size}\n"
        }
    }

    /** The box: a run on it goes on until [release] lets it end; what was read back is kept. */
    private class Server : Opener {
        val release = CountDownLatch(1)
        val started = CopyOnWriteArrayList<String>()
        val readBacks = CopyOnWriteArrayList<String>()

        override fun open(access: VpsAccess, pins: HostKeyPins, stage: (CheckStage, RootWay?) -> Unit): Box = object : Box {
            override fun inspect(reach: List<String>): String = report()
            override fun start(runId: String, plan: RunPlan): StartOutcome = StartOutcome.Started(runId).also { started += plan.action }
            override fun attach(runId: String, onEvent: (RunEvent) -> Unit): Attached {
                onEvent(RunEvent.Phase("switch"))
                release.await(30, TimeUnit.SECONDS)
                val result = RunResult("ok", "done", "", "")
                onEvent(RunEvent.Result(result))
                return Attached.Done(result)
            }

            override fun cancel(runId: String): CancelOutcome = CancelOutcome.Requested
            override fun runs(): List<RunInfo> = emptyList()
            override fun keptPlan(runId: String): String? = null
            override fun readBack(id: String, fallbackHost: String): Connection =
                Connection(HOST, 41111, 41222, null, "MainPass16chars00", "admin", "WebPass20characters0", "abcdef123456", null, panelHost = HOST)
                    .also { readBacks += id }

            override fun journal(id: String): List<String> = emptyList()
            override fun close() {}
        }
    }

    @get:Rule
    val compose = createEmptyComposeRule()

    private val context: Context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val store by lazy { SettingsStore(context) }
    private val deploy get() = (context.applicationContext as CsqttApplication).owners.deploy
    private lateinit var carriedBefore: () -> Version
    private lateinit var coreBefore: (String) -> Core?
    private lateinit var layoutBefore: HomeLayout
    private val commandBefore = commandSend
    private val sent = CopyOnWriteArrayList<String>()
    private val server = Server()
    private var vps = -1
    private var profile = -1
    private var profileName = ""
    private var manual: Int? = null

    @Before
    fun aServerOfOursWithItsProfile() = runBlocking {
        vps = checkNotNull(store.saveVpsAccess(null, VpsAccess(name = "Хельсинки", host = HOST, sshPort = "22", login = "root", password = "root-pw")))
        val written = checkNotNull(store.saveReadBack(vps, null, ServerRecord(HOST, 41111, 41222, HOST, "MainPass16chars00", "admin", "WebPass20characters0", "abcdef123456", null), fresh = true))
        profile = written.profile
        profileName = written.name
        layoutBefore = store.homeLayout.first()
        carriedBefore = deploy.carried
        coreBefore = deploy.core
        deploy.carried = { Version(2, 6, 0) }
        deploy.core = { Core(ByteArray(8), "2.6.0") }
        deploy.outside = { OutsideCheck(udp = true, panel = PanelAnswer.Status(200)) }
        deploy.opener = server
        deploy.checker = Checker { access, pins, stage, _ -> server.open(access, pins, stage).inspect(emptyList()) }
        deploy.form.value = null
        deploy.picked.value = vps
        commandSend = { _, action -> sent += action }
        TunnelManager.uptime.value = UptimeMark()
    }

    @After
    fun restore() = runBlocking {
        server.release.countDown()
        commandSend = commandBefore
        ShellTestKit.tunnelOff()
        TunnelManager.leaveWifiAutoPause()
        TunnelManager.workPause.value = null
        TunnelManager.wifiStatus.value = null
        TunnelManager.failure.value = null
        deploy.checker = EngineChecker
        deploy.opener = EngineOpener
        deploy.outside = { com.csqtt.deploy.run.Outside.check(it) }
        deploy.carried = carriedBefore
        deploy.core = coreBefore
        val until = System.nanoTime() + TimeUnit.SECONDS.toNanos(20)
        while (deploy.active.value != null && System.nanoTime() < until) Thread.sleep(20)
        deploy.closeResult(vps)
        deploy.form.value = null
        deploy.picked.value = null
        store.deleteVps(vps, withProfiles = true)
        manual?.let { store.deleteProfile(it) }
        store.saveHomeLayout(layoutBefore)
        Unit
    }

    private fun shown(text: String, substring: Boolean = false): Boolean =
        compose.onAllNodes(hasText(text, substring = substring)).fetchSemanticsNodes().isNotEmpty()

    /** «Приостановить туннель»'s row: a tap on its switch's end (its middle is near its «?»). */
    private fun pauseSwitch() = compose.onNode(isToggleable() and hasText("Приостановить туннель"))

    private fun togglePause() {
        pauseSwitch().performScrollTo().performTouchInput { click(centerRight - Offset(60f, 0f)) }
    }

    /** «Перезапустить» of the server's card: in its row, or behind ⋮. */
    private fun restart() {
        if (!shown("Перезапустить")) {
            compose.onNode(hasContentDescription("Ещё действия")).performScrollTo().performClick()
            compose.waitUntil(5_000) { shown("Перезапустить") }
        }
        compose.onNodeWithText("Перезапустить").performClick()
    }

    @Test
    fun aRunOnTheServerTheTunnelIsOnOffersThePauseBeforeItAndOnItsCard() {
        ShellTestKit.tunnelOn(profile)
        ActivityScenario.launch(MainActivity::class.java).use {
            compose.waitUntil(15_000) { shown("Сервер") }
            compose.onNodeWithText("Сервер").performClick()
            compose.waitUntil(10_000) { shown("Проверить сервер") }
            compose.onNodeWithText("Проверить сервер").performScrollTo().performClick()
            compose.waitUntil(10_000) { shown("Создать новый") }
            restart()
            // the question: the switch over the profile the tunnel runs on, off until the user turns it on (variant C)
            compose.waitUntil(5_000) { shown("Приостановить туннель") }
            assertTrue(shown("на время работы · сейчас «$profileName»"))
            pauseSwitch().assertIsOff()
            togglePause()
            pauseSwitch().assertIsOn()
            compose.onAllNodes(hasText("Перезапустить")).onLast().performClick()

            // paused before the server was asked anything; the card's switch says it, and turns it off and on again (variant B)
            compose.waitUntil(10_000) { shown("Идёт перезапуск") }
            assertEquals(WorkPause("перезапуск", "Хельсинки"), TunnelManager.workPause.value)
            compose.waitUntil(10_000) { shown("туннель на паузе · вернётся сам в конце работы") }
            pauseSwitch().assertIsOn()
            togglePause()
            compose.waitUntil(5_000) { shown("на время работы · сейчас «$profileName»") }
            pauseSwitch().assertIsOff()
            assertNull(TunnelManager.workPause.value)
            togglePause()
            compose.waitUntil(5_000) { TunnelManager.workPause.value != null }

            // the run's end brings the tunnel back by itself
            server.release.countDown()
            compose.waitUntil(15_000) { shown("Перезапущен") }
            assertNull(TunnelManager.workPause.value)
            assertEquals(listOf("restart"), server.started.toList())
        }
    }

    @Test
    fun noPauseIsOfferedWhereTheTunnelIsNotOnThatServer() {
        ShellTestKit.tunnelOn(profile)
        // the tunnel's run on another profile: the question has no switch, and the run pauses nothing
        TunnelManager.applyRunIdentity(TunnelManager.RunIdentity(profile + 1, null, emptyList()))
        ActivityScenario.launch(MainActivity::class.java).use {
            compose.waitUntil(15_000) { shown("Сервер") }
            compose.onNodeWithText("Сервер").performClick()
            compose.waitUntil(10_000) { shown("Проверить сервер") }
            compose.onNodeWithText("Проверить сервер").performScrollTo().performClick()
            compose.waitUntil(10_000) { shown("Создать новый") }
            restart()
            compose.waitUntil(5_000) { compose.onAllNodes(hasText("Перезапустить")).fetchSemanticsNodes().size >= 2 }
            assertFalse(shown("Приостановить туннель"))
            compose.onAllNodes(hasText("Перезапустить")).onLast().performClick()
            compose.waitUntil(10_000) { shown("Идёт перезапуск") }
            assertFalse(shown("Приостановить туннель"))
            assertNull(TunnelManager.workPause.value)
        }
    }

    private val HINT = "Нажмите С, чтобы возобновить"

    private fun pausedHome(layout: HomeLayout, cause: String, state: String) {
        runBlocking { store.saveHomeLayout(layout) }
        ActivityScenario.launch(MainActivity::class.java).use {
            compose.waitUntil(15_000) { shown(cause) }
            assertTrue(layout.name, shown(state))
            // the hint names the C, its «С» bold in the pause's orange — both layouts, both pauses (§0 item 25; the operator,
            // 2026-12-09: «Orange in both»)
            val hint = compose.onAllNodes(hasText(HINT)).fetchSemanticsNodes().single()
                .config[androidx.compose.ui.semantics.SemanticsProperties.Text].single { it.text == HINT }
            val letter = hint.spanStyles.single()
            assertEquals(layout.name, HINT.indexOf(" С,") + 1 to HINT.indexOf(" С,") + 2, letter.start to letter.end)
            // TalkBack hears the logo named, not a lone letter (the operator, 2026-12-09)
            assertTrue(layout.name, compose.onAllNodes(hasContentDescription("Нажмите на логотип, чтобы возобновить")).fetchSemanticsNodes().isNotEmpty())
            assertTrue("${layout.name}: ${letter.item.color}", letter.item.color in listOf(LightPalette.warn, DarkPalette.warn))
            assertEquals(layout.name, androidx.compose.ui.text.font.FontWeight.Bold, letter.item.fontWeight)
            // the pause says what it is for in the time's place (the operator's own picture, 2026-12-03)
            assertFalse(layout.name, shown("00:00:00"))
            // the C resumes; «Отключить VPN» under the lines stops
            compose.onNode(hasContentDescription("Возобновить VPN")).performClick()
            compose.waitUntil(5_000) { sent.isNotEmpty() }
            compose.onNodeWithText("Отключить VPN").performScrollTo().performClick()
            compose.waitUntil(5_000) { sent.size == 2 }
            assertEquals(layout.name, listOf(TunnelService.ACTION_RESUME, "STOP"), sent.toList())
            sent.clear()
            // the pause over: its lines are gone, and its button
            TunnelManager.leaveWifiAutoPause()
            compose.waitUntil(5_000) { shown("Отключено") && !shown(HINT) }
            assertFalse(layout.name, shown("Отключить VPN"))
        }
    }

    @Test
    fun aPausedTunnelIsResumedByItsCAndStoppedByItsButtonInBothLayouts() {
        for (layout in listOf(HomeLayout.List, HomeLayout.One)) {
            // a server's work
            TunnelManager.pausedForWork.value = WorkPause("обновление", "Хельсинки")
            TunnelManager.autoPausedForWifi.value = true
            pausedHome(layout, "Работа на сервере «Хельсинки»", "Пауза")
            // the Wi-Fi's: the same two actions
            TunnelManager.wifiStatus.value = WifiStatus(namesNeeded = true, name = "Дом")
            TunnelManager.autoPausedForWifi.value = true
            pausedHome(layout, "Сеть «Дом»", "Пауза Wi-Fi")
            TunnelManager.wifiStatus.value = null
        }
    }

    @Test
    fun aPickOfAnotherProfileEndsAServersPauseAndTheTunnelComesBackOnIt() = runBlocking {
        val other = checkNotNull(store.addManualProfile())
        manual = other
        TunnelManager.applyRunIdentity(TunnelManager.RunIdentity(profile, null, emptyList()))
        val work = WorkPause("обновление", "Хельсинки")
        TunnelManager.workPause.value = work
        TunnelManager.pausedForWork.value = work
        TunnelManager.autoPausedForWifi.value = true
        // the run's own profile picked again: the pause stays
        pickProfile(context, store, profile)
        assertEquals(work, TunnelManager.workPause.value)
        // another profile (the review's F4): the server's pause ends, and the run comes back on the pick
        pickProfile(context, store, other)
        assertNull(TunnelManager.workPause.value)
        assertEquals(other, TunnelManager.runTargetProfile())
        // a Wi-Fi's pause is not the pick's to end: it resumes on the pick when the phone leaves the network
        TunnelManager.pausedForWork.value = null
        pickProfile(context, store, profile)
        assertTrue(TunnelManager.autoPausedForWifi.value)
        assertEquals(profile, TunnelManager.runTargetProfile())
    }

    /**
     * §0 item 25 (the operator, 2026-12-09: «use the "paused" colour for the curtain icon if paused»): the tunnel's notice
     * while paused — the Wi-Fi's pause and a server's work alike — carries the pause's colour, «Главная»'s own warn of the
     * shade's light or dark; since P3 B6b-3 every notice carries its state's colour, a connected one the accent.
     */
    @Test
    fun thePausedNoticeIsInThePausesColourAndNoOtherIs() {
        val pause = pauseColor(context)
        assertTrue(pause in listOf(LightPalette.warn.toArgb(), DarkPalette.warn.toArgb()))
        val work = WorkPause("обновление", "Хельсинки")
        assertEquals(pause, tunnelNotification(context, tunnelNoticeFor(ConnectionState.PausedOnWifi, "", 0, 0)).color)
        assertEquals(pause, tunnelNotification(context, tunnelNoticeFor(ConnectionState.PausedForWork, "", 0, 0, WorkPause.NOTICE_TITLE to work.notice)).color)
        val connected = tunnelNotification(context, tunnelNoticeFor(ConnectionState.Connected(3), "", 3, 3)).color
        assertTrue(connected != pause && connected in listOf(LightPalette.accent.toArgb(), DarkPalette.accent.toArgb()))
    }

    @Test
    fun aPasswordTheServerRefusedIsReadFromTheServerOrMendedByHand() {
        runBlocking { store.saveHomeLayout(HomeLayout.List) }
        TunnelManager.applyRunIdentity(TunnelManager.RunIdentity(profile, null, emptyList()))
        TunnelManager.failure.value = StopCause.PASSWORD_REFUSED
        // §0 item 26, Q6 («Reconnect too»): read back, the VPN starts again — the START recorded, Android's question answered
        val started = mutableListOf<android.content.Intent>()
        val startBefore = startSend
        val consentBefore = vpnConsent
        startSend = { _, intent -> started += intent }
        vpnConsent = { null }
        try {
            ActivityScenario.launch(MainActivity::class.java).use {
                compose.waitUntil(15_000) { shown("Обновить с сервера") }
                assertTrue(shown(StopCause.PASSWORD_REFUSED))
                compose.onNodeWithText("Обновить с сервера").performScrollTo().performClick()
                // «Сервер», on that VPS: the profile's connection read back from the server it is on, nothing run there; the
                // good end said once, in its line
                compose.waitUntil(15_000) { shown("Профиль «$profileName» обновлён") }
                assertEquals(listOf(ID), server.readBacks.toList())
                assertTrue(server.started.isEmpty())
                assertEquals(vps, deploy.picked.value)
                compose.waitUntil(10_000) { started.isNotEmpty() }
                assertEquals(profile, started.single().getIntExtra(CsqttConstants.General.EXTRA_RUN_PROFILE, -1))
            }
        } finally {
            startSend = startBefore
            vpnConsent = consentBefore
        }
        // an own server the app has no SSH access to: the profile's form, or its VPS added
        deploy.closeResult(vps)
        manual = runBlocking { store.addManualProfile() }
        TunnelManager.applyRunIdentity(TunnelManager.RunIdentity(manual!!, null, emptyList()))
        TunnelManager.failure.value = StopCause.PASSWORD_REFUSED
        ActivityScenario.launch(MainActivity::class.java).use {
            compose.waitUntil(15_000) { shown("Доступа по SSH к нему у приложения нет", substring = true) }
            assertFalse(shown("Обновить с сервера"))
            assertTrue(shown("Открыть «Туннель»"))
            compose.onNodeWithText("Добавить VPS").performScrollTo().performClick()
            compose.waitUntil(5_000) { deploy.form.value == DeployOwner.NEW_VPS }
        }
        // a stop for another cause offers none of it
        TunnelManager.failure.value = StopCause.DEVICE_LIMIT
        ActivityScenario.launch(MainActivity::class.java).use {
            compose.waitUntil(15_000) { shown("Достигнут лимит устройств", substring = true) }
            assertFalse(shown("Обновить с сервера") || shown("Добавить VPS"))
        }
    }
}

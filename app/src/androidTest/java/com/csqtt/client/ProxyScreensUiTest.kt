package com.csqtt.client

import org.junit.Assert.assertNull
import android.content.Intent
import android.os.SystemClock
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.csqtt.client.ui.shell.Routes
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.AfterClass
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.BeforeClass
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** «Только прокси» on the screen (card p3-proxy-screens), the run's state set by hand: no core and no port. */
@RunWith(AndroidJUnit4::class)
class ProxyScreensUiTest {
    companion object {
        @JvmStatic
        @BeforeClass
        fun noSystemPromptsOverTheApp() = ShellTestKit.noSystemPromptsOverTheApp()

        @JvmStatic
        @BeforeClass
        fun aVkAccountOnThePhone() = ShellTestKit.aVkAccountOnThePhone()

        @JvmStatic
        @AfterClass
        fun noTestAccount() = ShellTestKit.noTestAccount()

        private const val SLOT = 9
        private const val WAITS = "Ждёт другое приложение. Как настроить"
        private const val GUIDE = "Как настроить другое приложение"

        @Suppress("UNCHECKED_CAST")
        private fun <T> hidden(name: String): MutableStateFlow<T> =
            TunnelManager::class.java.getDeclaredField(name).apply { isAccessible = true }.get(TunnelManager) as MutableStateFlow<T>

        /** A run with [proxy], or of the VPN mode, connected, as the manager would say it. */
        internal fun connected(proxy: ProxyAccess?) {
            TunnelManager.fakeRun(null, TunnelParams(peer = "203.0.113.5:46000", vkHashes = "a", workersPerHash = 10, port = 0, connectionPassword = "pw", proxy = proxy))
            TunnelManager.running.value = true
            TunnelManager.vpnReady.value = true
            hidden<Boolean>("tunconfThisProcess").value = true
            TunnelManager.activeWorkers.value = 10
            TunnelManager.targetWorkers.value = 10
            TunnelManager.uptime.value = UptimeMark(startedAtMs = SystemClock.elapsedRealtime() - 761_000)
        }

        internal fun off() {
            ShellTestKit.tunnelOff()
            TunnelManager.vpnReady.value = false
            hidden<Boolean>("tunconfThisProcess").value = false
            hidden<Boolean>("everConnected").value = false
            TunnelManager.activeWorkers.value = 0
            TunnelManager.targetWorkers.value = 0
            TunnelManager.uptime.value = UptimeMark()
            TunnelManager.traffic.value = null
            TunnelManager.failure.value = null
            hidden<Boolean>("networkPaused").value = false
            TunnelManager.waitSaid.value = null
            TunnelManager.proxyClient.value = false
            TunnelManager.proxyNews.value = null
        }
    }

    @get:Rule
    val compose = createEmptyComposeRule()

    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val store by lazy { SettingsStore(context) }
    private lateinit var layoutBefore: HomeLayout
    private val startBefore = startSend
    private val started = mutableListOf<Intent>()

    @Before
    fun aProxyThatIsOff() = runBlocking {
        layoutBefore = store.homeLayout.first()
        off()
        store.saveProxyMode(true)
        store.clearProfile(SLOT)
        store.pickConnection(SLOT)
        store.importLink("csqtt://connect?v=2&host=alpha.example.net&peer=46000&password=pw&hashes=${"E".repeat(20)}", target = SLOT, name = "Альфа")
        startSend = { _, intent -> started += intent }
    }

    @After
    fun restore() = runBlocking<Unit> {
        startSend = startBefore
        off()
        store.saveProxyMode(false)
        store.pickConnection(0)
        store.deleteProfile(SLOT)
        store.saveHomeLayout(layoutBefore)
    }

    private fun access() = runBlocking { store.proxyAccess()!! }
    private fun shown(text: String) = compose.onAllNodes(hasText(text)).fetchSemanticsNodes().isNotEmpty()
    private fun wait(text: String) = compose.waitUntil(10_000) { shown(text) }
    private fun gone(text: String) = compose.waitUntil(10_000) { !shown(text) }
    private fun waitC(says: String) = compose.waitUntil(10_000) { compose.onAllNodes(hasContentDescription(says)).fetchSemanticsNodes().isNotEmpty() }

    @Test
    fun homeSaysWhichModeItIsAndWaitsForTheOtherApp() {
        ActivityScenario.launch(MainActivity::class.java).use {
            for (layout in HomeLayout.entries) {
                off()
                runBlocking { store.saveHomeLayout(layout) }
                waitC("Включить прокси")
                wait("Прокси")
                assertFalse(shown(WAITS))
                connected(access())
                waitC("Отключить прокси")
                wait(WAITS)
                compose.onNode(hasText(WAITS) and hasClickAction()).performClick()
                wait(GUIDE)
                it.onActivity { activity -> activity.nav.closeRoutes(Routes.PROXY_GUIDE) }
                gone(GUIDE)
                TunnelManager.proxyClient.value = true
                gone(WAITS)
                assertTrue(shown("Прокси"))
                // a VPN run keeps the VPN's words although the switch is on: it changes at the reconnect
                connected(null)
                waitC("Отключить VPN")
                gone("Прокси")
            }
        }
    }

    @Test
    fun aTakenPortAndAnotherVpnAreEndedFromHome() {
        ActivityScenario.launch(MainActivity::class.java).use {
            for (layout in HomeLayout.entries) {
                off()
                runBlocking { store.saveHomeLayout(layout) }
                val port = access().port
                TunnelManager.failure.value = StopCause.proxyPort("port_busy", port)
                wait("Взять порт ${port + 1}")
                compose.onNode(hasText("Взять порт ${port + 1}") and hasClickAction()).performScrollTo().performClick()
                compose.waitUntil(20_000) { started.isNotEmpty() }
                assertEquals("the port is stored before the start reads it", port + 1, access().port)
                assertEquals(SLOT, started.single().getIntExtra(CsqttConstants.General.EXTRA_RUN_PROFILE, -1))
                started.clear()

                off()
                connected(access())
                TunnelManager.vpnReady.value = false
                hidden<Boolean>("networkPaused").value = true
                TunnelManager.waitSaid.value = PhysicalNetworkPauseReason.OTHER_VPN
                wait(ProxyWait.OtherVpn.word)
                assertFalse("the phone has a network", shown("Ожидание сети"))
                TunnelManager.waitSaid.value = PhysicalNetworkPauseReason.BLOCKED
                wait(ProxyWait.Blocked.word)
                TunnelManager.waitSaid.value = null
                wait("Ожидание сети")
                TunnelManager.waitSaid.value = PhysicalNetworkPauseReason.OTHER_VPN
                wait(ProxyWait.OtherVpn.word)
                compose.onNode(hasText("Как исключить") and hasClickAction()).performScrollTo().performClick()
                wait(GUIDE)
                it.onActivity { activity -> activity.nav.closeRoutes(Routes.PROXY_GUIDE) }
                hidden<Boolean>("networkPaused").value = false
            }
        }
    }

    /** The service of a start that failed ends up to a minute later: the switch, turned off meanwhile, is what is shown. */
    @Test
    fun aStartThatFailedLeavesNoModeOfItsOwn() {
        connected(access())
        assertTrue(TunnelManager.proxyShown.value)
        TunnelManager::class.java.getDeclaredMethod("failStartLocked", String::class.java, String::class.java).apply { isAccessible = true }
            .invoke(TunnelManager, "proxy_password_error", "Ошибка: ${StopCause.PROXY_PASSWORD}")
        assertNull(TunnelManager.front.value)
        ActivityScenario.launch(MainActivity::class.java).use {
            wait("Создать пароль")
            runBlocking { store.saveProxyMode(false) }
            waitC("Включить VPN")
            gone("Создать пароль")
            assertFalse(shown("Прокси"))
        }
    }

    @Test
    fun theSwitchShowsWhatTheOtherAppNeeds() {
        runBlocking { store.saveProxyMode(false) }
        ActivityScenario.launch(MainActivity::class.java).use {
            waitC("Включить VPN")
            it.onActivity { activity -> activity.nav.open(Routes.settings()) }
            wait("CSQTT как запасной сервер для другого VPN")
            assertFalse(shown("127.0.0.1"))
            compose.onNode(hasText("Только прокси") and isToggleable()).performScrollTo().performClick()
            wait("VPN телефона включает другое приложение")
            wait("127.0.0.1")
            val before = access()
            assertTrue(shown(before.port.toString()) && shown(ProxyMode.LOGIN) && shown(before.password))

            compose.onNode(hasText("Новый пароль") and hasClickAction()).performScrollTo().performClick()
            wait("Создать новый пароль?")
            compose.onNode(hasText("Создать") and hasClickAction()).performClick()
            compose.waitUntil(10_000) { access().password != before.password }
            assertEquals(before.port, access().port)
            wait(access().password)
            assertNotEquals(before, access())

            // sharing needs the phone's VPN
            wait("работает, когда CSQTT — VPN телефона")
            connected(null)
            wait("Сейчас: VPN. Сменится после переподключения")
        }
    }
}

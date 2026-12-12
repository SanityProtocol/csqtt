package com.csqtt.client

import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.performClick
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.atomic.AtomicInteger

/**
 * The captcha screen (P3 B6b-4, F-Captcha): its header and line, the wait between asks in the page's place, ✕ that hides
 * the screen and leaves the need, and «Отменить и выключить VPN», which stops the run and closes it (B1's carry: «to be
 * closed before any release»); the screen counts as the app in front, and «Оформление» reaches VK's page and the bars.
 */
@RunWith(AndroidJUnit4::class)
class CaptchaScreenTest {
    companion object {
        // an address the captcha policy allows; offline, the page never loads
        private const val ASK = "https://id.vk.ru/not_robot_captcha?session_token=b6b4-test"
    }

    @get:Rule
    val compose = createEmptyComposeRule()

    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val stops = AtomicInteger()
    private val stopBefore = cancelAndStopRun

    @Before
    fun aNeedBetweenAsks() {
        cancelAndStopRun = { stops.incrementAndGet() }
        TunnelManager.starting.value = true
        scope.launch { runCatching { ManlCaptchaWebViewManager.solveCaptchaAsync(context, ASK, "b6b4-test") } }
        compose.waitUntil(5_000) { ManlCaptchaWebViewManager.liveAsk.value == ASK }
        // the ask ends unanswered: the need stays, the screen waits for the next ask
        ManlCaptchaWebViewManager.notifyResult(Result.failure(Exception("timeout")))
        compose.waitUntil(5_000) { ManlCaptchaWebViewManager.liveAsk.value == null }
    }

    @After
    fun endTheNeed() {
        cancelAndStopRun = stopBefore
        ManlCaptchaWebViewManager.cancelCaptcha()
        TunnelManager.starting.value = false
        scope.cancel()
    }

    private fun shown(text: String): Boolean = compose.onAllNodes(hasText(text)).fetchSemanticsNodes().isNotEmpty()

    @Test
    fun theScreenSaysWhatItAsksHidesOnCloseAndStopsOnCancel() {
        val activeBefore = MainActivity.activeActivities
        ActivityScenario.launch<ManlCaptchaActivity>(ManlCaptchaWebViewManager.promptIntent(context)).use { scenario ->
            compose.waitUntil(10_000) { shown("Проверка VK") }
            // the opaque screen stops the activity under it: it counts as the app in front (the review's F4)
            assertTrue("the screen counts as the app in front", MainActivity.isForeground)
            assertTrue(shown("VK просит подтвердить, что вы не робот. После ответа подключение продолжится само."))
            assertTrue("the wait in the page's place", shown("ВК пришлёт новую капчу в течение пары минут — экран обновится сам."))
            assertTrue(shown("Отменить и выключить VPN"))

            // ✕ hides the screen: the need stays, nothing is stopped
            compose.onNode(hasContentDescription("Закрыть") and hasClickAction()).performClick()
            compose.waitUntil(5_000) { scenario.state == Lifecycle.State.DESTROYED }
            assertTrue(ManlCaptchaWebViewManager.needed.value)
            assertEquals(0, stops.get())
            assertEquals("the screen's count given back", activeBefore, MainActivity.activeActivities)
        }
        ActivityScenario.launch<ManlCaptchaActivity>(ManlCaptchaWebViewManager.promptIntent(context)).use { scenario ->
            compose.waitUntil(10_000) { shown("Отменить и выключить VPN") }
            compose.onNode(hasText("Отменить и выключить VPN") and hasClickAction()).performClick()
            compose.waitUntil(5_000) { scenario.state == Lifecycle.State.DESTROYED }
            assertEquals("the run stopped once", 1, stops.get())
        }
    }

    /**
     * «Оформление» reaches VK's page and the system bars (the review's F1 F2): with «Тёмная» the page is told dark
     * (`prefers-color-scheme`) and the status bar's icons are light, with «Светлая» the other way, whatever the phone's mode.
     */
    @Test
    fun thePageAndTheBarsFollowTheAppsTheme() {
        val frame = com.csqtt.client.ui.shell.FirstFrame(context)
        val before = Triple(frame.themeMode, frame.hasServer, frame.homeLayout)
        try {
            for ((mode, dark) in listOf(CsqttConstants.Theme.MODE_DARK to true, CsqttConstants.Theme.MODE_LIGHT to false)) {
                frame.keep(mode, before.second, before.third)
                ActivityScenario.launch<ManlCaptchaActivity>(ManlCaptchaWebViewManager.promptIntent(context)).use { scenario ->
                    compose.waitUntil(10_000) { shown("Проверка VK") }
                    var told: String? = null
                    var lightIcons = false
                    compose.waitUntil(10_000) {
                        scenario.onActivity { activity ->
                            lightIcons = !androidx.core.view.WindowCompat.getInsetsController(activity.window, activity.window.decorView)
                                .isAppearanceLightStatusBars
                            activity.webViewForTest?.evaluateJavascript("matchMedia('(prefers-color-scheme: dark)').matches") { told = it }
                        }
                        told != null
                    }
                    assertEquals("$mode: the page told", dark.toString(), told)
                    assertEquals("$mode: the status bar's icons light", dark, lightIcons)
                }
            }
        } finally {
            frame.keep(before.first, before.second, before.third)
        }
    }
}

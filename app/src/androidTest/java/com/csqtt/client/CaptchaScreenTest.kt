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
 * closed before any release»).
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
        ActivityScenario.launch<ManlCaptchaActivity>(ManlCaptchaWebViewManager.promptIntent(context)).use { scenario ->
            compose.waitUntil(10_000) { shown("Проверка VK") }
            assertTrue(shown("VK просит подтвердить, что вы не робот. После ответа подключение продолжится само."))
            assertTrue("the wait in the page's place", shown("ВК пришлёт новую капчу в течение пары минут — экран обновится сам."))
            assertTrue(shown("Отменить и выключить VPN"))

            // ✕ hides the screen: the need stays, nothing is stopped
            compose.onNode(hasContentDescription("Закрыть") and hasClickAction()).performClick()
            compose.waitUntil(5_000) { scenario.state == Lifecycle.State.DESTROYED }
            assertTrue(ManlCaptchaWebViewManager.needed.value)
            assertEquals(0, stops.get())
        }
        ActivityScenario.launch<ManlCaptchaActivity>(ManlCaptchaWebViewManager.promptIntent(context)).use { scenario ->
            compose.waitUntil(10_000) { shown("Отменить и выключить VPN") }
            compose.onNode(hasText("Отменить и выключить VPN") and hasClickAction()).performClick()
            compose.waitUntil(5_000) { scenario.state == Lifecycle.State.DESTROYED }
            assertEquals("the run stopped once", 1, stops.get())
        }
    }
}

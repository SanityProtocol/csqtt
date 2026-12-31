package com.csqtt.client

import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.csqtt.client.ui.components.PAGE_WINDOW_TAG
import com.csqtt.client.ui.shell.Routes
import com.csqtt.client.ui.tunnel.openVkSignIn
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.BeforeClass
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * csqtt 2.6.1 item 8 (the operator, 2026-12-22: «make them both edge to edge»): the sign-ins to VK and to Dion give their
 * page the whole screen under one line, the title and «Отмена» — Dion's stood in a 460 dp box and barely scrolled.
 */
@RunWith(AndroidJUnit4::class)
class SignInWindowTest {
    companion object {
        @JvmStatic
        @BeforeClass
        fun noSystemPromptsOverTheApp() = ShellTestKit.noSystemPromptsOverTheApp()
    }

    @get:Rule
    val compose = createEmptyComposeRule()

    private val store by lazy { SettingsStore(InstrumentationRegistry.getInstrumentation().targetContext) }
    private var answeredBefore = false

    @Before
    fun theFirstSignInsQuestionIsAnswered() = runBlocking {
        answeredBefore = store.autoJsRiskAcknowledged.first()
        store.saveAutoJsRiskAcknowledged(true)
    }

    @After
    fun restore(): Unit = runBlocking { store.saveAutoJsRiskAcknowledged(answeredBefore) }

    private fun shown(text: String): Boolean = compose.onAllNodes(hasText(text)).fetchSemanticsNodes().isNotEmpty()

    private fun thePageHasTheScreen(title: String, open: (MainActivity) -> Unit) {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            compose.waitUntil(10_000) { shown("Главная") }
            var width = 0
            var room = 0
            scenario.onActivity { activity ->
                val bars = activity.window.decorView.rootWindowInsets.getInsets(android.view.WindowInsets.Type.systemBars())
                width = activity.window.decorView.width - bars.left - bars.right
                room = activity.window.decorView.height - bars.top - bars.bottom
                open(activity)
            }
            compose.waitUntil(10_000) { shown(title) }
            val page = compose.onNode(hasTestTag(PAGE_WINDOW_TAG)).fetchSemanticsNode().size
            assertEquals("$title: the page is as wide as the screen", width, page.width)
            // all of the height but one line of the title: 64 dp at most
            val line = 64 * InstrumentationRegistry.getInstrumentation().targetContext.resources.displayMetrics.density
            assertTrue("$title: the page is ${page.height} px of $room", page.height >= room - line)
            compose.onNodeWithText("Отмена").performClick()
            compose.waitUntil(5_000) { !shown(title) }
        }
    }

    @Test
    fun dionsForThePhone() = thePageHasTheScreen("Вход в Dion") { it.nav.open(Routes.dionSignInForPhone(0)) }

    @Test
    fun dionsForTheServer() = thePageHasTheScreen("Вход в Dion для сервера") { it.nav.open(Routes.dionSignIn(0)) }

    @Test
    fun vks() = thePageHasTheScreen("Войдите в аккаунт VK") { openVkSignIn(it.nav, 0) }
}

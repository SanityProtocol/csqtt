package com.csqtt.client

import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextReplacement
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Before
import org.junit.BeforeClass
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * U5 (P3 plan §0 item 21, card B5b): a list typed into while the first rule of the profile's server arrives — the connect
 * line of a run on it — is not lost: «Сохранить» stores it in the profile's own rules, and the tab shows the choice, on
 * «Правила сервера», the server's in force.
 */
@RunWith(AndroidJUnit4::class)
class RoutingDraftSurvivesTest {
    companion object {
        @JvmStatic
        @BeforeClass
        fun noSystemPromptsOverTheApp() = ShellTestKit.noSystemPromptsOverTheApp()

        private const val RUN = 23
        private const val JSON = """{"is_whitelist": false, "packages": ["com.example.bank", "com.example.gov"], "domains": ["x.example"]}"""
    }

    @get:Rule
    val compose = createEmptyComposeRule()

    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val store by lazy { SettingsStore(context) }
    private val run by lazy { SettingsStore(context, ProfileScope.Fixed(RUN)) }

    @Before
    fun anOwnServerProfile() = runBlocking {
        store.clearProfile(RUN)
        store.pickConnection(RUN)
        store.saveCsqttLinkMode(false)
        run.saveFormAddress("203.0.113.3", null, store.profileEpoch.first())
    }

    @After
    fun restore() {
        ShellTestKit.tunnelOff()
        TunnelManager.activeServerRoutingRule.value = null
        TunnelManager.serverRoutingActive.value = false
        runBlocking {
            store.pickConnection(0)
            store.deleteProfile(RUN)
        }
    }

    private fun shown(text: String): Boolean = compose.onAllNodes(hasText(text)).fetchSemanticsNodes().isNotEmpty()

    @Test
    fun aListTypedWhenTheFirstRuleArrivesIsSavedIntoTheOwnRules() {
        val rule = parseServerRoutingRule(JSON)!!
        ActivityScenario.launch(MainActivity::class.java).use {
            compose.waitUntil(10_000) { shown("Маршруты") }
            compose.onAllNodes(hasText("Маршруты"))[0].performClick()
            compose.waitUntil(10_000) { shown("Домены") && !shown("Свои правила") }
            compose.onNodeWithText("Домены").performClick()
            compose.waitUntil(5_000) { compose.onAllNodes(hasSetTextAction()).fetchSemanticsNodes().isNotEmpty() }
            compose.onNode(hasSetTextAction()).performTextReplacement("draft.example")

            // the run starts on the profile: its connect line, then its server's first rule in a message of its own
            ShellTestKit.tunnelOn(RUN)
            val process = Any()
            TunnelManager.connectLineForTest(process, null, null)
            TunnelManager.routingPushForTest(process, JSON, rule)
            compose.waitUntil(5_000) { runBlocking { run.routesView.first().serverRule } == rule }

            compose.onNodeWithText("Сохранить").performClick()
            compose.waitUntil(5_000) { runBlocking { run.routesView.first().routing.directDomainsBlack } == "draft.example" }
            val view = runBlocking { run.routesView.first() }
            assertFalse("the server's are chosen", view.own)
            assertEquals(rule, TunnelManager.activeServerRoutingRule.value)
            // the tab: the choice, on the server's rows
            compose.waitUntil(5_000) { shown("Свои правила") && shown("Всё через туннель, кроме 2") }
        }
    }
}

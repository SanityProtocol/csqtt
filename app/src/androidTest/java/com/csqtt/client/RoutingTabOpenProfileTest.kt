package com.csqtt.client

import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.BeforeClass
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * B5g, re-pointed by P3 B5a: a server's routing rule belongs to the run. «Маршруты» shows the rule's rows («Правила
 * сервера») in place of the profile's own only on the profile the run is on; a profile «Туннель» shows during the run
 * keeps its own rules, with the rules' file.
 */
@RunWith(AndroidJUnit4::class)
class RoutingTabOpenProfileTest {
    companion object {
        @JvmStatic
        @BeforeClass
        fun noSystemPromptsOverTheApp() = ShellTestKit.noSystemPromptsOverTheApp()

        private const val RUN = 14
        private const val OTHER = 15
        private const val SERVER = "Правила сервера"
        private const val OWN = "Импорт и экспорт правил"
    }

    @get:Rule
    val compose = createEmptyComposeRule()

    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val store by lazy { SettingsStore(context) }

    @After
    fun restore(): Unit = runBlocking {
        ShellTestKit.tunnelOff()
        TunnelManager.activeServerRoutingRule.value = null
        TunnelManager.serverRoutingActive.value = false
        store.pickConnection(0)
        store.deleteProfile(RUN)
        store.deleteProfile(OTHER)
    }

    private fun shown(text: String): Boolean = compose.onAllNodes(hasText(text)).fetchSemanticsNodes().isNotEmpty()

    @Test
    fun theServerRuleStandsInForTheOwnRulesOnlyOnTheRunsProfile() {
        runBlocking {
            store.pickConnection(RUN)
            store.saveCsqttLinkMode(false)
        }
        // what a run on RUN holds when its server pushed a rule
        ShellTestKit.tunnelOn(RUN)
        TunnelManager.activeServerRoutingRule.value = ServerRoutingRule(
            isWhite = false, packages = listOf("com.example.bank"), domains = listOf("a.example", "b.example"), templateDomains = true,
        )
        TunnelManager.serverRoutingActive.value = true
        ActivityScenario.launch(MainActivity::class.java).use {
            compose.waitUntil(10_000) { shown("Маршруты") }
            compose.onNodeWithText("Маршруты").performClick()
            compose.waitUntil(5_000) { shown(SERVER) && shown("Всё через туннель, кроме 2") && !shown(OWN) }

            // another profile «Туннель» shows during the run: its own rules
            runBlocking { store.pickConnection(OTHER) }
            compose.waitUntil(5_000) { shown(OWN) && !shown(SERVER) }

            // back on the run's profile: the server's rule again
            runBlocking { store.pickConnection(RUN) }
            compose.waitUntil(5_000) { shown(SERVER) && !shown(OWN) }
        }
    }
}

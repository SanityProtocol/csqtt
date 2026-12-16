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
 * B5g, re-pointed by P3 B5a and B5b: the rule a profile's server last sent is the profile's. «Маршруты» shows it — the
 * choice «Правила сервера | Свои правила», on the server's rows — for the profile «Туннель» shows, with the tunnel on it,
 * on another profile or off; a profile whose server sent none has its own rules and no choice.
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
        private const val OWN = "Свои правила"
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
    fun theServerRuleIsTheProfilesWithTheTunnelOnElsewhereOrOff() {
        runBlocking {
            store.pickConnection(RUN)
            store.saveCsqttLinkMode(false)
            // what a run on RUN left when its server sent a rule
            SettingsStore(context, ProfileScope.Fixed(RUN)).saveServerRoutingRule(
                """{"is_whitelist": false, "packages": ["com.example.bank"], "domains": ["a.example", "b.example"], "template_domains": true}""",
            )
        }
        ShellTestKit.tunnelOn(RUN)
        ActivityScenario.launch(MainActivity::class.java).use {
            compose.waitUntil(10_000) { shown("Маршруты") }
            compose.onNodeWithText("Маршруты").performClick()
            compose.waitUntil(5_000) { shown(SERVER) && shown(OWN) && shown("Всё через туннель, кроме 2") }

            // another profile «Туннель» shows during the run: its own rules, no choice
            runBlocking { store.pickConnection(OTHER) }
            compose.waitUntil(5_000) { !shown(OWN) && !shown(SERVER) && shown("Импорт и экспорт правил") }

            // back on the run's profile: the choice again
            runBlocking { store.pickConnection(RUN) }
            compose.waitUntil(5_000) { shown(SERVER) && shown(OWN) }

            // the tunnel off: the rule stays the profile's
            ShellTestKit.tunnelOff()
            compose.waitForIdle()
            compose.waitUntil(5_000) { shown(SERVER) && shown(OWN) && shown("Всё через туннель, кроме 2") }
        }
    }
}

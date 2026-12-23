package com.csqtt.client

import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ComposeTimeoutException
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performImeAction
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.test.core.app.ActivityScenario
import androidx.test.espresso.Espresso
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.csqtt.client.ui.legacy.utils.formatCsqttLink
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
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

/**
 * Card p3-controls-app on a device: a rule the server's owner forced (in force over «Свои правила», the user's additions beside
 * it, the own rules back when the mark goes) and the client settings the owner fixed (locked, and the user's own back after).
 * A stand-in run has no core process: that the core got the rule is the live proof's.
 */
@RunWith(AndroidJUnit4::class)
class OwnerControlsScreensTest {
    companion object {
        @JvmStatic
        @BeforeClass
        fun noSystemPromptsOverTheApp() = ShellTestKit.noSystemPromptsOverTheApp()

        private const val RUN = 23
        private const val FORCED = "Правила задал сервер"
        private const val LOCKED = "Задано сервером"
        private const val JSON = """{"is_whitelist": false, "packages": ["com.example.absent", "com.android.settings"],
            "domains": ["x.example"], "template_domains": true, "forced": true}"""
        private val FREE = JSON.replace(", \"forced\": true", "")
    }

    @get:Rule
    val compose = createEmptyComposeRule()

    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val store by lazy { SettingsStore(context) }
    private val run by lazy { SettingsStore(context, ProfileScope.Fixed(RUN)) }

    @Before
    fun aLinkProfileOnItsOwnRules() = runBlocking {
        store.clearProfile(RUN)
        run.saveCsqttParticipantLink(formatCsqttLink("203.0.113.1", 46000, "pw", listOf("E", "F", "G").map { it.repeat(20) }, calls = "hashes"))
        store.pickConnection(RUN)
        run.saveAppRules(false, setOf("com.example.mine"), emptySet(), false)
        run.saveRoutingOwn(true)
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
    private fun wait(text: String) = try {
        compose.waitUntil(5_000) { shown(text) }
    } catch (error: ComposeTimeoutException) {
        val all = compose.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsProperties.Text)).fetchSemanticsNodes()
        throw AssertionError("no «$text» among " + all.flatMap { it.config[SemanticsProperties.Text] }.joinToString(" | ") { it.text }, error)
    }
    private fun view() = runBlocking { run.routesView.first() }
    private fun inForce() = TunnelManager.activeServerRoutingRule.value
    private fun parsed(json: String) = parseServerRoutingRule(json)!!

    private fun openTab(name: String, wait: String) {
        compose.waitUntil(10_000) { shown(name) }
        compose.onAllNodes(hasText(name))[0].performClick()
        compose.waitUntil(10_000) { shown(wait) }
    }

    @Test
    fun aForcedRuleHoldsOverOwnRulesTakesAdditionsAndLeavesThemWhenItGoes() {
        ShellTestKit.tunnelOn(RUN)
        val process = Any()
        TunnelManager.connectLineForTest(process, null, null)
        TunnelManager.routingPushForTest(process, JSON, parsed(JSON))
        compose.waitUntil(5_000) { inForce()?.packages == listOf("com.example.absent", "com.android.settings", "com.example.mine") }
        ActivityScenario.launch(MainActivity::class.java).use {
            openTab("Маршруты", FORCED)
            assertFalse("there is nothing to choose", shown("Правила сервера") || shown("Свои правила"))
            wait("Напрямую: 2 от сервера, 1 ваше")
            wait("Напрямую: 1 от сервера")
            wait("Сервер не задал, можно добавить")

            compose.onNodeWithText("Домены").performScrollTo().performClick()
            wait("1 домен, убрать нельзя")
            val field = compose.onNode(hasSetTextAction())
            field.performTextReplacement("!x.example")
            field.performImeAction()
            compose.waitUntil(5_000) { shown("!x.example") && shown("«!домен» здесь не действует: он убрал бы домен сервера.") }
            assertEquals(ForcedAdditions(blackApps = listOf("com.example.mine")), view().added)
            field.performTextReplacement("shop.example")
            field.performImeAction()
            wait("Вы добавили")
            compose.waitUntil(5_000) { inForce()?.domains == listOf("x.example", "shop.example") }
            compose.onNodeWithContentDescription("Убрать shop.example").performClick()
            compose.waitUntil(5_000) { inForce()?.domains == listOf("x.example") }
            field.performTextReplacement("kept.example")
            // left in the field: stored as the sheet closes
            Espresso.closeSoftKeyboard()
            Espresso.pressBack()
            wait("Напрямую: 1 от сервера, 1 ваш")
            assertTrue("the tunnel stays", TunnelManager.running.value && !TunnelManager.stopping.value)

            TunnelManager.routingPushForTest(process, FREE, parsed(FREE))
            compose.waitUntil(5_000) { inForce() == null }
            wait("Свои правила")
            assertFalse(shown(FORCED))
            assertTrue(view().own)
            assertEquals("the own rules, untouched", setOf("com.example.mine"), view().blackApps)
            assertEquals("", view().routing.directDomainsBlack)
        }
    }

    @Test
    fun theOwnersAppsAreNotInTheListBelow() {
        runBlocking { run.saveServerRoutingRule(JSON) }
        ActivityScenario.launch(MainActivity::class.java).use {
            openTab("Маршруты", FORCED)
            compose.onNodeWithText("Приложения").performScrollTo().performClick()
            wait("2 приложения, убрать нельзя")
            assertFalse("the mode and the rest are the owner's", shown("Всё через туннель") || shown("Через туннель идут"))
            compose.onNodeWithText("От сервера").performClick()
            compose.waitUntil(5_000) { shown("com.example.absent") }
        }
    }

    @Test
    fun aMarkThatGoesUnderTheOpenSheetLeavesTheUsersOwnListAlone() {
        runBlocking {
            run.saveAppRules(false, setOf("my.first", "my.second"), emptySet(), false)
            run.saveServerRoutingRule(JSON)
        }
        val own = view().blackApps
        assertEquals(2, own.size)
        ActivityScenario.launch(MainActivity::class.java).use {
            openTab("Маршруты", FORCED)
            compose.onNodeWithText("Приложения").performScrollTo().performClick()
            wait("2 приложения, убрать нельзя")
            compose.onAllNodes(isToggleable()).onFirst().performClick()
            runBlocking { run.saveServerRoutingRule(FREE) }
            compose.waitUntil(5_000) { !shown("От сервера") }
            compose.waitUntil(5_000) { view().added.blackApps.isNotEmpty() || view().added.whiteApps.isNotEmpty() }
            androidx.test.espresso.Espresso.pressBack()
            compose.waitForIdle()
        }
        assertEquals("the profile's own list", own, view().blackApps)
    }

    @Test
    fun theOwnersSettingsAreLockedAndTheUsersOwnComeBack() {
        runBlocking {
            run.saveLanBypass(false)
            run.saveDnsOverride("9.9.9.9")
            run.saveVkAccess(VkAccess.Around)
            run.saveClientSet(ClientSet(calls = "hashes", streams = 25, dns = true, lan = true), run.runRead().source.link)
        }
        ActivityScenario.launch(MainActivity::class.java).use {
            openTab("Маршруты", "Локальная сеть напрямую")
            compose.waitUntil(5_000) { compose.onAllNodes(hasText(LOCKED)).fetchSemanticsNodes().size == 2 }
            val lan = compose.onNode(isToggleable() and hasText("Локальная сеть напрямую"))
            lan.performScrollTo().assertIsNotEnabled()
            compose.onNode(hasContentDescription("DNS")).assertIsNotEnabled()
            assertEquals("" to true, view().dnsOverride to view().lanBypass)

            openTab("Туннель", "Звонки")
            wait(LOCKED)
            // no VK account here, so no run can start by VK links: the way is the user's to change, lock or not
            compose.onNode(hasContentDescription("Звонки")).assertIsEnabled()
            compose.onNodeWithText("Дополнительно").performScrollTo().performClick()
            // three links of 25 streams: 8 on each
            wait("24")
            assertEquals(VkAccess.Hashes, runBlocking { run.vkAccess.first() })

            // a server that fixes nothing: the user's own are back
            runBlocking { run.saveClientSet(null, run.runRead().source.link) }
            compose.waitUntil(5_000) { !shown(LOCKED) }
            assertEquals(VkAccess.Around, runBlocking { run.vkAccess.first() })
            openTab("Маршруты", "Локальная сеть напрямую")
            compose.onNode(isToggleable() and hasText("Локальная сеть напрямую")).performScrollTo().assertIsEnabled()
            assertEquals("9.9.9.9" to false, view().dnsOverride to view().lanBypass)
            assertNull(view().fixed.streams)
        }
    }
}

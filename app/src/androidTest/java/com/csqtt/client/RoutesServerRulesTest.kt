package com.csqtt.client

import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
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
 * P3 B5b on a device (plan §0 item 21): «Правила сервера | Свои правила» on a profile whose server sent a rule. With a run
 * on the profile a switch takes effect at once, the tunnel kept (the operator, 2026-12-10: «At once»); a rule the server
 * pushes while the profile is on its own rules is kept, not applied; the server's rows open their lists to read;
 * «Скопировать правила» both ways, with «Вернуть»; the choice travels in the settings file. A stand-in run has no core
 * process: that the core's line went out is the live proof's.
 */
@RunWith(AndroidJUnit4::class)
class RoutesServerRulesTest {
    companion object {
        @JvmStatic
        @BeforeClass
        fun noSystemPromptsOverTheApp() = ShellTestKit.noSystemPromptsOverTheApp()

        private const val RUN = 21
        private const val OTHER = 22
        private const val SERVER = "Правила сервера"
        private const val OWN = "Свои правила"

        /** Two apps direct — one the emulator has, one it has not — and two domains direct, the RU list on; no addresses. */
        private const val JSON = """{"is_whitelist": false, "packages": ["com.example.absent", "com.android.settings"],
            "domains": ["x.example", "y.example"], "template_domains": true}"""
    }

    @get:Rule
    val compose = createEmptyComposeRule()

    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val store by lazy { SettingsStore(context) }
    private val run by lazy { SettingsStore(context, ProfileScope.Fixed(RUN)) }
    private val other by lazy { SettingsStore(context, ProfileScope.Fixed(OTHER)) }
    private val rule get() = parseServerRoutingRule(JSON)!!

    @Before
    fun twoOwnServerProfiles() = runBlocking {
        store.clearProfile(RUN)
        store.clearProfile(OTHER)
        store.pickConnection(OTHER)
        store.saveCsqttLinkMode(false)
        other.saveFormAddress("203.0.113.2", null, store.profileEpoch.first())
        store.pickConnection(RUN)
        store.saveCsqttLinkMode(false)
        run.saveFormAddress("203.0.113.1", null, store.profileEpoch.first())
    }

    @After
    fun restore() {
        TunnelManager.ruleWaitMs = 30_000L
        ShellTestKit.tunnelOff()
        TunnelManager.activeServerRoutingRule.value = null
        TunnelManager.serverRoutingActive.value = false
        runBlocking {
            store.pickConnection(0)
            store.deleteProfile(RUN)
            store.deleteProfile(OTHER)
        }
    }

    private fun shown(text: String): Boolean = compose.onAllNodes(hasText(text)).fetchSemanticsNodes().isNotEmpty()
    private fun inForce() = TunnelManager.activeServerRoutingRule.value

    private fun openRoutes() {
        compose.waitUntil(10_000) { shown("Маршруты") }
        compose.onAllNodes(hasText("Маршруты"))[0].performClick()
        compose.waitUntil(10_000) { shown("Локальная сеть напрямую") }
    }

    private fun name(profile: Int) = runBlocking { store.profileEntries.first().first { it.index == profile }.name }

    @Test
    fun theSwitchWithTheTunnelOnTakesEffectAtOnceAndTheTunnelStays() {
        runBlocking { run.saveServerRoutingRule(JSON) }
        ShellTestKit.tunnelOn(RUN)
        // a core process's connect line, then its server's rule, as the parser hands them on
        val process = Any()
        TunnelManager.connectLineForTest(process, null, null)
        TunnelManager.routingPushForTest(process, JSON, rule)
        assertEquals(rule, inForce())
        ActivityScenario.launch(MainActivity::class.java).use {
            openRoutes()
            compose.waitUntil(5_000) { shown(OWN) && shown("Всё через туннель, кроме 2") }
            compose.onNodeWithText(OWN).performClick()
            compose.waitUntil(5_000) { inForce() == null }
            assertTrue(runBlocking { run.routesView.first().own })
            assertTrue("the tunnel stays: no stop, no start", TunnelManager.running.value && !TunnelManager.stopping.value && !TunnelManager.starting.value)
            // the own rows, to change with the tunnel on: none set yet (the first «Свои правила» are empty)
            compose.waitUntil(5_000) { shown("Всё через туннель") && !shown("Всё через туннель, кроме 2") }

            compose.onNodeWithText(SERVER).performClick()
            compose.waitUntil(5_000) { inForce() == rule }
            assertTrue(TunnelManager.running.value && !TunnelManager.stopping.value)
        }
    }

    @Test
    fun aRulePushedWhileTheProfileIsOnItsOwnRulesIsKeptAndNotApplied() {
        runBlocking { run.saveRoutingOwn(true) }
        ShellTestKit.tunnelOn(RUN)
        val process = Any()
        TunnelManager.connectLineForTest(process, null, null)
        TunnelManager.routingPushForTest(process, JSON, rule)
        // the choice reaches the run by its observer: whichever comes first, the own rules end in force
        val until = System.currentTimeMillis() + 5_000
        while (inForce() != null && System.currentTimeMillis() < until) Thread.sleep(20)
        assertNull(inForce())
        assertEquals(rule, runBlocking { awaitStored(rule) })

        val pushedJson = JSON.replace("\"y.example\"", "\"z.example\"")
        val pushed = parseServerRoutingRule(pushedJson)!!
        TunnelManager.routingPushForTest(process, pushedJson, pushed)
        assertEquals("kept for the screens", pushed, runBlocking { awaitStored(pushed) })
        Thread.sleep(300)
        assertNull("not applied", inForce())
    }

    /**
     * The server sends its rule in a message of its own after a connect line, and nothing when it has none (rust-server
     * protocol.rs; the max review's F1): the line alone keeps the rule a process before had, a later line of the same
     * process — the panel's DNS edited, a lost interface — changes nothing, and only a process whose rule did not come
     * within the wait takes the server for one with none.
     */
    @Test
    fun theRuleFollowsTheServersOwnMessageNotTheConnectLine() {
        TunnelManager.ruleWaitMs = 600
        ShellTestKit.tunnelOn(RUN)
        val first = Any()
        TunnelManager.connectLineForTest(first, null, null)
        assertNull("no rule known yet: the own rules", inForce())
        TunnelManager.routingPushForTest(first, JSON, rule)
        assertEquals(rule, inForce())
        assertEquals(rule, runBlocking { awaitStored(rule) })

        // the same process's line again (the panel's DNS or a group edited; a lost interface): the rule stands
        TunnelManager.connectLineForTest(first, null, null)
        Thread.sleep(1_200)
        assertEquals(rule, inForce())
        assertEquals("still stored", rule, runBlocking { run.routesView.first().serverRule })

        // a new core process (a network swap): the rule stays in force until its server says it again
        val second = Any()
        TunnelManager.connectLineForTest(second, null, null)
        assertEquals(rule, inForce())
        TunnelManager.routingPushForTest(second, JSON, rule)
        Thread.sleep(1_200)
        assertEquals(rule, inForce())
        assertEquals(rule, runBlocking { run.routesView.first().serverRule })

        // a process whose server sends no rule within the wait: the server has none — the own rules, the choice goes
        val third = Any()
        TunnelManager.connectLineForTest(third, null, null)
        assertEquals(rule, inForce())
        // other streams are up and the first is not: the server has not been able to say anything, so nothing goes
        Thread.sleep(1_200)
        assertEquals(rule, inForce())
        assertEquals(rule, runBlocking { run.routesView.first().serverRule })
        // the first came up, ended before the server's word and is back: its first life's clock drops nothing
        val life = java.util.concurrent.atomic.AtomicLong()
        TunnelManager.firstStreamForTest(third, life)
        life.incrementAndGet()
        Thread.sleep(1_200)
        assertEquals(rule, inForce())
        assertEquals(rule, runBlocking { run.routesView.first().serverRule })
        TunnelManager.firstStreamForTest(third, life)
        val until = System.currentTimeMillis() + 5_000
        while (runBlocking { run.routesView.first().serverRule } != null && System.currentTimeMillis() < until) Thread.sleep(50)
        assertNull(runBlocking { run.routesView.first().serverRule })
        assertNull(inForce())
        // and a rule that comes later still applies, and is stored again
        TunnelManager.routingPushForTest(third, JSON, rule)
        assertEquals(rule, inForce())
        assertEquals(rule, runBlocking { awaitStored(rule) })
    }

    /** Card p3-core-words: a server whose rule came and could not be read is no server without one. */
    @Test
    fun aRuleThatCannotBeReadKeepsTheOneHeld() {
        TunnelManager.ruleWaitMs = 1_000L
        val rule = parseServerRoutingRule(JSON)!!
        runBlocking { run.saveServerRoutingRule(JSON) }
        ShellTestKit.tunnelOn(RUN)
        TunnelManager.resetServerRule()
        // a new run knows no rule; its server's cannot be read: the stored one is in force, and the silence lifts nothing
        val process = Any()
        TunnelManager.connectLineForTest(process, null, null)
        assertNull(inForce())
        TunnelManager.routingUnreadForTest(process)
        val until = System.currentTimeMillis() + 5_000
        while (inForce() != rule && System.currentTimeMillis() < until) Thread.sleep(20)
        assertEquals(rule, inForce())
        TunnelManager.firstStreamForTest(process, java.util.concurrent.atomic.AtomicLong())
        Thread.sleep(2_000)
        assertEquals(rule, inForce())
        assertEquals(rule, runBlocking { run.routesView.first().serverRule })
    }

    /**
     * Card p3-core-words: the owner takes the rule away while the phone runs: the server says none at the next life of stream
     * 1, and the own rules are back without a reconnect. A life that ended, one whose rule came again or came unreadable: it stays.
     */
    @Test
    fun aRuleTheServerSaysNoMoreGoesAtTheNextLifeOfTheFirstStream() {
        TunnelManager.ruleWaitMs = 600L
        ShellTestKit.tunnelOn(RUN)
        val process = Any()
        val life = java.util.concurrent.atomic.AtomicLong()
        fun up() = TunnelManager.firstStreamForTest(process, life)
        fun down() = life.incrementAndGet()
        TunnelManager.connectLineForTest(process, null, null)
        up()
        TunnelManager.routingPushForTest(process, JSON, rule, life.get())
        Thread.sleep(1_200)
        assertEquals("the first life's own", rule, inForce())
        // a server that restarts: the life ends within its wait, twice
        repeat(2) { down(); up(); Thread.sleep(200) }
        down()
        Thread.sleep(1_200)
        assertEquals("no life was up long enough to say none", rule, inForce())
        // the next life's word comes just ahead of its READY
        TunnelManager.routingPushForTest(process, JSON, rule, life.get())
        up()
        Thread.sleep(1_200)
        assertEquals(rule, inForce())
        // the next one's could not be read
        down(); up()
        TunnelManager.routingUnreadForTest(process, life.get())
        Thread.sleep(1_200)
        assertEquals(rule, inForce())
        // and the next one says nothing: taken away
        down(); up()
        val until = System.currentTimeMillis() + 5_000
        while (inForce() != null && System.currentTimeMillis() < until) Thread.sleep(20)
        assertNull(inForce())
    }

    private suspend fun awaitStored(want: ServerRoutingRule): ServerRoutingRule? {
        val until = System.currentTimeMillis() + 5_000
        while (System.currentTimeMillis() < until) {
            val held = run.routesView.first().serverRule
            if (held == want) return held
            Thread.sleep(20)
        }
        return run.routesView.first().serverRule
    }

    @Test
    fun theServerRowsOpenTheirListsToReadWithTheTunnelOff() {
        runBlocking { run.saveServerRoutingRule(JSON) }
        ActivityScenario.launch(MainActivity::class.java).use {
            openRoutes()
            compose.waitUntil(5_000) { shown(SERVER) && shown(OWN) && shown("Всё через туннель, кроме 2") }
            compose.onNodeWithText("Приложения").performClick()
            compose.waitUntil(5_000) { shown("2 приложения идут напрямую") }
            compose.waitUntil(5_000) { shown("не установлено") && shown("com.example.absent") && shown("com.android.settings") }
            compose.onNode(hasContentDescription("Закрыть")).performClick()
            compose.waitUntil(5_000) { !shown("2 приложения идут напрямую") }

            compose.onNodeWithText("Домены").performClick()
            compose.waitUntil(5_000) { shown("2 домена идут напрямую") && shown("x.example") && shown("y.example") }
            compose.onNode(hasContentDescription("Закрыть")).performClick()
            compose.waitUntil(5_000) { !shown("x.example") }

            // «Не настроено» opens nothing
            compose.onNodeWithText("IP-адреса").performClick()
            compose.waitForIdle()
            Thread.sleep(500)
            assertTrue("no sheet", compose.onAllNodes(hasContentDescription("Закрыть")).fetchSemanticsNodes().isEmpty())
        }
    }

    @Test
    fun aCopyToAnotherProfileTakesItOnTheseRulesAndReturnGivesItBack() {
        runBlocking {
            run.saveDomainRules(false, "copy.example", "")
            other.saveDomainRules(false, "mine.example", "")
            other.saveServerRoutingRule(JSON)
        }
        val otherName = name(OTHER)
        ActivityScenario.launch(MainActivity::class.java).use {
            openRoutes()
            compose.onNodeWithText("Скопировать правила").performClick()
            compose.waitUntil(5_000) { shown("В другие профили") && shown(otherName) }
            compose.onNodeWithText(otherName).performClick()
            compose.waitUntil(5_000) { shown("Скопировать в 1") }
            compose.onNodeWithText("Скопировать в 1").performClick()
            compose.waitUntil(5_000) { shown("Правила скопированы в 1 профиль") }
            runBlocking {
                val got = other.routesView.first()
                assertEquals("copy.example", got.routing.directDomainsBlack)
                assertTrue("on its own rules, else the copy would not show", got.own)
                assertEquals("its server's rule kept", rule, got.serverRule)
            }
            compose.onNodeWithText("Вернуть").performClick()
            compose.waitUntil(5_000) { runBlocking { other.routesView.first().routing.directDomainsBlack == "mine.example" } }
            assertFalse(runBlocking { other.routesView.first().own })
        }
    }

    @Test
    fun theServerRulesCopiedIntoThisProfileBecomeItsOwnAndShow() {
        runBlocking { run.saveServerRoutingRule(JSON) }
        ActivityScenario.launch(MainActivity::class.java).use {
            openRoutes()
            compose.onNodeWithText("Скопировать правила").performClick()
            compose.waitUntil(5_000) { shown("В этот профиль") }
            compose.onNodeWithText("В этот профиль").performClick()
            compose.waitUntil(5_000) { shown("сервер этого профиля · 203.0.113.1") }
            compose.onNodeWithText("сервер этого профиля · 203.0.113.1").performClick()
            compose.onNodeWithText("Скопировать правила сервера").performClick()
            compose.waitUntil(5_000) { shown("Правила сервера скопированы") }
            runBlocking {
                val got = run.routesView.first()
                assertTrue(got.own)
                assertEquals("x.example,y.example", got.routing.directDomainsBlack)
                assertEquals(setOf("com.example.absent", "com.android.settings"), got.blackApps)
            }
            // the tab is on the own rules now: the copied lists, to change
            compose.waitUntil(5_000) { shown("Всё через туннель, кроме 2 своих") }
        }
    }

    @Test
    fun theChoiceTravelsInTheSettingsFile() = runBlocking {
        run.saveRoutingOwn(true)
        val file = store.exportConfigJson(false, false, true, false)
        run.saveRoutingOwn(false)
        assertTrue(store.importConfigJson(file, false, false, true, false))
        assertTrue(run.routesView.first().own)
        // a file from before the choice holds none, and leaves the profile's
        run.saveRoutingOwn(false)
        val older = org.json.JSONObject(file).apply { getJSONObject("exceptions").remove("routing_own") }.toString()
        assertTrue(store.importConfigJson(older, false, false, true, false))
        assertFalse(run.routesView.first().own)
    }
}

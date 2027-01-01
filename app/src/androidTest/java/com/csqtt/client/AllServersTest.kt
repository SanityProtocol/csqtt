package com.csqtt.client

import android.content.Context
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasScrollToNodeAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onLast
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextInput
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.csqtt.client.ui.server.CreateDrafts
import com.csqtt.deploy.plan.Version
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.BeforeClass
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * «Все серверы» of «Сервер» (the operator, 2027-01-01): every VPS on one screen, kept over the app's restart; «Создать новый»
 * asks where first, and its form goes on for another VPS with what was typed; what is left of a removed server is hidden and
 * shown again. The checks are reports: there is no VPS to sign in to.
 */
@RunWith(AndroidJUnit4::class)
class AllServersTest {
    companion object {
        @JvmStatic
        @BeforeClass
        fun noSystemPromptsOverTheApp() = ShellTestKit.noSystemPromptsOverTheApp()

        private const val FIRST = "203.0.113.71"
        private const val SECOND = "203.0.113.72"
        private const val LEFT = "удалён · база клиентов осталась"

        private fun leftover(id: String) = "CSQTT_INV|store|dir=/var/lib/sanityprotocol/csqtt/$id|files=csqtt.db,env,unit.saved,manifest.json|" +
            "lock=none|schema=table:client_groups|env_keys=CSQTT_WEB_PASS|public_ip=|domain=|kept_flags=--listen 0.0.0.0:42111 --web-port 42222 " +
            "--config-dir /var/lib/sanityprotocol/csqtt/$id --instance sqc-$id --iface sqc3 --instance-slot 3|kept_release=2.6.0-0a1b2c3d"
    }

    @get:Rule
    val compose = createEmptyComposeRule()

    private val context: Context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val store by lazy { SettingsStore(context) }
    private val deploy get() = (context.applicationContext as CsqttApplication).owners.deploy
    private lateinit var carriedBefore: () -> Version
    /** What a check of the second VPS finds. */
    @Volatile private var other = DeployResultSurvivesTest.reportWith(emptyList())
    private var first = -1
    private var second = -1

    @Before
    fun twoVpsNeverChecked() = runBlocking {
        fun access(name: String, host: String) = VpsAccess(name = name, host = host, sshPort = "22", login = "root", password = "pw")
        first = checkNotNull(store.saveVpsAccess(null, access("Хельсинки", FIRST)))
        second = checkNotNull(store.saveVpsAccess(null, access("Запасной", SECOND)))
        val taken = DeployResultSurvivesTest.reportWith(DeployResultSurvivesTest.ours("0a1b2c") + leftover("0d4e5f"))
        deploy.checker = Checker { access, pins, stage, opened ->
            DeployChoiceSurvivesTest.answering(if (access.host == FIRST) taken else other).check(access, pins, stage, opened)
        }
        carriedBefore = deploy.carried
        deploy.carried = { Version(2, 6, 0) }
        deploy.form.value = null
        deploy.picked.value = first
        deploy.wide.value = null
    }

    @After
    fun restore() = runBlocking {
        deploy.checker = EngineChecker
        deploy.carried = carriedBefore
        listOf(first, second).forEach {
            deploy.cancel(it)
            CreateDrafts.clear(it)
            store.deleteVps(it, withProfiles = true)
        }
        deploy.picked.value = null
        deploy.wide.value = null
        store.saveAllServers(false)
    }

    private fun shown(text: String, substring: Boolean = false): Boolean =
        compose.onAllNodes(hasText(text, substring = substring)).fetchSemanticsNodes().isNotEmpty()

    /** The screen as it is, for eyes: /data/local/tmp/all-<name>.png. */
    private fun shot(name: String) {
        compose.waitForIdle()
        Thread.sleep(400)
        ShellTestKit.shell("screencap -p /data/local/tmp/all-$name.png")
    }

    private fun server() {
        compose.waitUntil(15_000) { shown("Сервер") }
        compose.onAllNodes(hasText("Сервер")).onLast().performClick()
    }

    private fun scrollTo(text: String) = compose.onNode(hasScrollToNodeAction()).performScrollToNode(hasText(text))

    private fun everyVps() {
        compose.waitUntil(10_000) { shown("$FIRST · ", substring = true) }
        compose.onNode(hasText("$FIRST · ", substring = true) and hasClickAction()).performClick()
        compose.waitUntil(5_000) { shown("всё на одном экране") }
        shot("list")
        compose.onNodeWithText("Все серверы").performClick()
        compose.waitUntil(5_000) { shown("2 VPS") }
    }

    @Test
    fun everyVpsIsOnOneScreenAndStaysSoWithTheApp() {
        ActivityScenario.launch(MainActivity::class.java).use {
            server()
            everyVps()
            // looked at, it starts nothing
            assertTrue(listOf(first, second).all { (deploy.states.value[it] ?: VpsState.Unchecked) == VpsState.Unchecked })
            assertTrue(shown("Хельсинки") && shown("Запасной"))
            assertEquals(2, compose.onAllNodes(hasText("Проверить")).fetchSemanticsNodes().size)
            compose.onAllNodes(hasText("Проверить")).onFirst().performClick()
            compose.waitUntil(10_000) { shown("CSQTT 2.6.0") && shown(LEFT) }
            shot("all")
            scrollTo("Создать новый")
            assertEquals("once, for all of them", 1, compose.onAllNodes(hasText("Создать новый")).fetchSemanticsNodes().size)
            compose.waitUntil(5_000) { runBlocking { store.allServers.first() } }
        }
        // as the next start of the app finds it: the phone's choice, the session's none
        deploy.wide.value = null
        ActivityScenario.launch(MainActivity::class.java).use {
            server()
            compose.waitUntil(10_000) { shown("2 VPS") && shown("CSQTT 2.6.0") }
            // a question that leads to one VPS opens that one, and the phone's choice stays
            compose.runOnUiThread { deploy.picked.value = second; deploy.wide.value = false }
            compose.waitUntil(5_000) { !shown("2 VPS") && shown("$SECOND · ", substring = true) }
            assertTrue(runBlocking { store.allServers.first() })
            // one picked in the list is the phone's choice
            compose.onNode(hasText("$SECOND · ", substring = true) and hasClickAction()).performClick()
            compose.waitUntil(5_000) { shown("всё на одном экране") }
            compose.onAllNodes(hasText("Хельсинки")).onLast().performClick()
            compose.waitUntil(5_000) { !shown("всё на одном экране") && shown("CSQTT 2.6.0") }
            compose.waitUntil(5_000) { !runBlocking { store.allServers.first() } }
        }
    }

    @Test
    fun aNewServersPlaceIsAskedFirstAndChangedInTheForm() {
        ActivityScenario.launch(MainActivity::class.java).use {
            server()
            everyVps()
            scrollTo("Создать новый")
            compose.onNodeWithText("Создать новый").performClick()
            compose.waitUntil(5_000) { shown("Где создать сервер?") }
            shot("where")
            // not checked yet: the tap checks it, and its form opens
            compose.onAllNodes(hasText("Хельсинки")).onLast().performClick()
            compose.waitUntil(15_000) { shown("Установить отдельно") }
            compose.onAllNodes(hasSetTextAction()).onFirst().performTextInput("Семья")
            compose.onNodeWithText("Панель только для своего прокси").performScrollTo().performClick()
            val password = CreateDrafts.credentials(first)?.mainPassword
            shot("form")
            // the other VPS: what was typed stays, what the VPS decides is its own
            compose.onNode(hasContentDescription("VPS: Хельсинки")).performScrollTo().performClick()
            compose.waitUntil(5_000) { shown("Где создать сервер?") }
            compose.onAllNodes(hasText("Хельсинки")).onLast().assertIsSelected()
            compose.onAllNodes(hasText("Запасной")).onLast().performClick()
            compose.waitUntil(15_000) { shown("Адреса, порты и подсеть подобраны для «Запасной»") }
            assertTrue("the name", shown("Семья"))
            assertTrue("its own address", shown(SECOND) && !shown(FIRST))
            assertEquals("the passwords", password, CreateDrafts.credentials(second)?.mainPassword)
            shot("form-moved")
            compose.onNodeWithText("127.0.0.1").performScrollTo()
            compose.onNodeWithText("Отмена").performScrollTo().performClick()
            compose.waitUntil(5_000) { shown("2 VPS") }
        }
    }

    /** The review's F1: changed to a VPS with swgPanel the form goes to «На swgPanel»; «Отдельно» there is that VPS's, not the first one's. */
    @Test
    fun theOtherVpsWithSwgPanelTakesNoAddressOfTheFirst() {
        other = CreateSwgTest.report(CreateSwgTest.MASTER)
        ActivityScenario.launch(MainActivity::class.java).use {
            server()
            everyVps()
            scrollTo("Создать новый")
            compose.onNodeWithText("Создать новый").performClick()
            compose.waitUntil(5_000) { shown("Где создать сервер?") }
            compose.onAllNodes(hasText("Хельсинки")).onLast().performClick()
            compose.waitUntil(15_000) { shown("Установить отдельно") && shown(FIRST) }
            compose.onNode(hasContentDescription("VPS: Хельсинки")).performScrollTo().performClick()
            compose.waitUntil(5_000) { shown("Где создать сервер?") }
            compose.onAllNodes(hasText("Запасной")).onLast().performClick()
            compose.waitUntil(15_000) { shown("Установлена: мастер-нода, версия 1.8.12") }
            compose.onNodeWithText("Отдельно").performScrollTo().performClick()
            compose.waitUntil(10_000) { shown("Установить отдельно") }
            assertTrue("its own address, and not the other's", shown(SECOND) && !shown(FIRST))
            shot("form-beside-swg")
        }
    }

    /** A VPS whose password the phone does not keep: the tap on it leads to its access form, with no form of a new server over it. */
    @Test
    fun aVpsWithNoPasswordKeptLeadsToItsAccessForm() {
        val third = checkNotNull(runBlocking { store.saveVpsAccess(null, VpsAccess(name = "Без пароля", host = "203.0.113.73", sshPort = "22", login = "root", password = "")) })
        try {
            ActivityScenario.launch(MainActivity::class.java).use {
                server()
                compose.waitUntil(10_000) { shown("$FIRST · ", substring = true) }
                compose.runOnUiThread { deploy.check(first) }
                compose.waitUntil(10_000) { shown("Создать новый") }
                compose.onNodeWithText("Создать новый").performScrollTo().performClick()
                compose.waitUntil(10_000) { shown("Установить отдельно") }
                compose.onNode(hasContentDescription("VPS: Хельсинки")).performScrollTo().performClick()
                compose.waitUntil(5_000) { shown("Где создать сервер?") }
                compose.onAllNodes(hasText("Без пароля")).onLast().performScrollTo().performClick()
                compose.waitUntil(5_000) { !shown("Где создать сервер?") && !shown("Установить отдельно") && shown("Доступ по SSH") }
                assertTrue(shown("203.0.113.73"))
            }
        } finally {
            deploy.form.value = null
            runBlocking { store.deleteVps(third, withProfiles = true) }
        }
    }

    @Test
    fun whatIsLeftOfAServerIsHiddenAndShownAgain() {
        ActivityScenario.launch(MainActivity::class.java).use {
            server()
            compose.waitUntil(10_000) { shown("Проверить сервер") }
            compose.onNodeWithText("Проверить сервер").performScrollTo().performClick()
            compose.waitUntil(10_000) { shown(LEFT) && shown("Восстановить") }
            // (what is left of a server stands over the one that runs)
            compose.onAllNodes(hasContentDescription("Ещё действия")).onFirst().performScrollTo().performClick()
            compose.waitUntil(5_000) { shown("Скрыть") && shown("Удалить остатки") }
            shot("leftover-menu")
            compose.onNodeWithText("Скрыть").performClick()
            compose.waitUntil(5_000) { !shown(LEFT) }
            assertTrue("the other one stays", shown("CSQTT 2.6.0"))
            // checked anew it is hidden still
            vpsMenu("Проверить заново")
            compose.waitUntil(10_000) { shown("CSQTT 2.6.0") && shown("Создать новый") }
            compose.waitForIdle()
            assertFalse(shown(LEFT))
            vpsMenu("Показать скрытые · 1")
            compose.waitUntil(5_000) { shown(LEFT) }
        }
    }

    private fun vpsMenu(row: String) {
        compose.onNode(hasContentDescription("Действия с VPS")).performScrollTo().performClick()
        compose.waitUntil(5_000) { shown(row) }
        compose.onNodeWithText(row).performClick()
    }
}

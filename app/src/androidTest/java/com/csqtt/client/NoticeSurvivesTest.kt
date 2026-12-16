package com.csqtt.client

import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.BeforeClass
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * A server's message (S9, card p3-b8-notices; P3 plan rule 11): what the user must see stands on «Главная» from the store,
 * not from a notification that can be swept away nor from a screen that can go — through a recreate, until «Прочитано»;
 * the list shows it as it was when it opened, and the header's way to the list stays while a message is kept, read or
 * not (the operator, 2026-12-16, Q1 «B»). The core's event is stood in for by the store's own write of a set.
 */
@RunWith(AndroidJUnit4::class)
class NoticeSurvivesTest {
    companion object {
        @JvmStatic
        @BeforeClass
        fun noSystemPromptsOverTheApp() = ShellTestKit.noSystemPromptsOverTheApp()

        private const val SLOT = 9
        private const val TEXT = "Плановые работы в субботу с 03:00 до 04:00 по Москве."
    }

    @get:Rule
    val compose = createEmptyComposeRule()

    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val store by lazy { SettingsStore(context) }
    private lateinit var layoutBefore: HomeLayout

    private fun shown(text: String) = compose.onAllNodes(hasText(text, substring = true)).fetchSemanticsNodes().isNotEmpty()
    private fun icon(spoken: String) = compose.onAllNodes(hasContentDescription(spoken, substring = true)).fetchSemanticsNodes().isNotEmpty()

    @Before
    fun aMessage() = runBlocking<Unit> {
        layoutBefore = store.homeLayout.first()
        store.saveHomeLayout(HomeLayout.List)
        store.clearProfile(SLOT)
        store.importLink("csqtt://connect?v=2&host=msg.example.net&peer=46000&password=pw&hashes=${"E".repeat(20)}", target = SLOT, name = "Хельсинки")
        val now = System.currentTimeMillis()
        store.saveServerNotices(SLOT, listOf(ServerMessage("m1", 1, TEXT, now / 1000, now + 86_400_000L)), now)
    }

    @After
    fun restore() = runBlocking {
        store.deleteProfile(SLOT)
        store.saveHomeLayout(layoutBefore)
    }

    @Test
    fun theMessageStandsThroughARecreateUntilReadAndTheListKeepsItsMark() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            compose.waitUntil(10_000) { shown(TEXT) && shown("Сообщение от сервера") && shown("Хельсинки ·") }
            assertTrue(icon("новое: 1"))
            scenario.recreate()
            compose.waitUntil(10_000) { shown(TEXT) }

            // the list: «новое» as it was when it opened, kept through a recreate though opening read it
            compose.onNodeWithText("Все сообщения").performClick()
            compose.waitUntil(10_000) { shown("Сообщения от сервера") && shown("новое") && shown("Ссылки в сообщениях не нажимаются") }
            compose.waitUntil(10_000) { runBlocking { store.serverMessages.first().all { it.message.read } } }
            scenario.recreate()
            compose.waitUntil(10_000) { shown("Ссылки в сообщениях не нажимаются") && shown("новое") }
            compose.onNodeWithText("Закрыть").performClick()

            // read: the list closed, the message off «Главная», and the header's way to the list stays, with no dot
            compose.waitUntil(10_000) { !shown("Ссылки в сообщениях не нажимаются") }
            compose.waitUntil(10_000) { !shown("Все сообщения") }
            compose.waitUntil(10_000) { icon("Сообщения от сервера") && !icon("новое") }
            compose.onNodeWithContentDescription("Сообщения от сервера").performClick()
            // opened again: the list as it is now — read
            compose.waitUntil(10_000) { shown("Ссылки в сообщениях не нажимаются") }
            compose.waitUntil(10_000) { shown(TEXT) }
            compose.waitUntil(10_000) { shown("прочитано") && !shown("новое") }
        }
    }

    @Test
    fun readOnHomeTheNextUnreadTakesItsPlace() {
        runBlocking {
            val now = System.currentTimeMillis()
            store.saveServerNotices(
                SLOT,
                listOf(
                    ServerMessage("m1", 1, TEXT, now / 1000, now + 86_400_000L),
                    ServerMessage("m2", 1, "Второе сообщение", now / 1000 + 60, now + 86_400_000L),
                ),
                now,
            )
        }
        ActivityScenario.launch(MainActivity::class.java).use {
            compose.waitUntil(10_000) { shown("Второе сообщение") }
            compose.onNodeWithText("Прочитано").performClick()
            compose.waitUntil(10_000) { shown(TEXT) && !shown("Второе сообщение") }
            compose.onNodeWithText("Прочитано").performClick()
            compose.waitUntil(10_000) { !shown("Все сообщения") }
        }
    }
}

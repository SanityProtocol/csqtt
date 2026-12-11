package com.csqtt.client

import android.content.ClipboardManager
import android.content.Context
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.click
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isSelectable
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.csqtt.client.ShellTestKit.recreateFromSavedStateAlone
import com.csqtt.client.ui.shell.Tab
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
 * «Логи» (P3 B6a-1): the level and the source chosen stay through a tab change, a recreate and the saved state alone
 * (rule 2); an error that arrives while the tab is on screen raises no badge, one that arrives on another tab does (B0's
 * carry); «Копировать логи» takes the whole log whatever the filter shows.
 */
@RunWith(AndroidJUnit4::class)
class LogsTabTest {
    companion object {
        @JvmStatic
        @BeforeClass
        fun noSystemPromptsOverTheApp() = ShellTestKit.noSystemPromptsOverTheApp()

        private const val START = "[ЗАПУСК] UDP · потоки: 20"
        private const val REFRESH = "[TURN] Refresh выполнен"
        private const val STOP = "[СТОП] Сервер не отвечает"
        private const val VK = "Вход: гость"
        private const val CHECK = "[ДЕПЛОЙ] Проверка сервера 203.0.113.5"
        private const val LATE_ERROR = "[СТОП] Ошибка, пришедшая при открытых логах"
        private const val AWAY_ERROR = "[СТОП] Ошибка, пришедшая на «Главной»"
    }

    @get:Rule
    val compose = createEmptyComposeRule()

    // a record is one text — its time, its source's tag and its words — so a line is found inside it
    private fun shown(text: String, substring: Boolean = true): Boolean =
        compose.onAllNodes(hasText(text, substring = substring)).fetchSemanticsNodes().isNotEmpty()

    private fun tab(name: String) = compose.onNode(hasText(name) and isSelectable())

    private fun chip(name: String) = compose.onNode(hasText(name) and isSelectable())

    @Before
    fun aLog() {
        LogBook.app.clear()
        LogBook.app.beginConnection()
        TunnelManager.updateLog("run_start", START, 30, level = LogLevel.LOG)
        TunnelManager.updateLog("turn_refresh_status", REFRESH, 55, level = LogLevel.LOG)
        TunnelManager.updateLog("vk_identity", VK, 30, level = LogLevel.LOG)
        TunnelManager.updateLog("circuit_breaker", STOP, -1, isError = true)
        TunnelManager.beginDeployLog("Проверка сервера 203.0.113.5")
        TunnelManager.clearUnreadErrors()
    }

    @After
    fun noLog() = LogBook.app.clear()

    /** Only the VK line is on screen: «Подробные» + «VK» are still chosen. */
    private fun vkAloneIsShown(step: String) {
        compose.waitUntil(10_000) { shown(VK) }
        assertFalse(step, shown(START))
        assertFalse(step, shown(STOP))
        assertFalse(step, shown(CHECK.removePrefix("[ДЕПЛОЙ] ")))
        chip("Подробные").assertIsSelected()
        chip("VK").assertIsSelected()
    }

    /** A chip drawn 30 dp high (the board's) is a 48 dp target: Compose's hit test widens it (the operator's «B», W1). */
    @Test
    fun aTapBesideAChipChoosesIt() {
        ActivityScenario.launch(MainActivity::class.java).use {
            compose.waitUntil(10_000) { shown("Логи") }
            tab("Логи").performClick()
            compose.waitUntil(10_000) { shown(START) }
            chip("Подробные").performClick()
            // 8 dp above the drawn pill: the level row is the first, above it the title's band with nothing to tap
            chip("Ошибки").performTouchInput {
                val pillTop = ((height - 30.dp.toPx()) / 2f).coerceAtLeast(0f)
                click(Offset(centerX, pillTop - 8.dp.toPx()))
            }
            compose.waitForIdle()
            chip("Ошибки").assertIsSelected()
        }
    }

    @Test
    fun theFiltersOutliveATabChangeARecreateAndTheSavedStateAloneTheBadgeFollowsWhatIsOnScreenAndCopyTakesItAll() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            compose.waitUntil(10_000) { shown("Логи") }
            tab("Логи").performClick()

            // the board's default: «Обычные» + «Все» — the story without the heartbeat; the deploy's own tag not said twice
            compose.waitUntil(10_000) { shown(START) }
            assertTrue(shown(STOP) && shown(VK) && shown("Проверка сервера 203.0.113.5"))
            assertFalse("a heartbeat under «Обычные»", shown(REFRESH))
            assertFalse("the deploy's tag said twice", shown(CHECK))
            chip("Обычные").assertIsSelected()
            chip("Все").assertIsSelected()

            chip("Ошибки").performClick()
            compose.waitUntil(5_000) { !shown(START) }
            assertTrue(shown(STOP) && shown("Подключение #", substring = true))

            chip("Подробные").performClick()
            compose.waitUntil(5_000) { shown(REFRESH) }
            chip("VK").performClick()
            vkAloneIsShown("chosen")

            tab("Главная").performClick()
            compose.waitUntil(5_000) { !shown(VK) }
            tab("Логи").performClick()
            vkAloneIsShown("after a tab change")

            scenario.recreate()
            vkAloneIsShown("after a recreate")

            scenario.recreateFromSavedStateAlone()
            vkAloneIsShown("from the saved state alone")

            // an error a source filter hides is not read: with «VK» alone on screen a tunnel error keeps its badge (the
            // review's F3)
            TunnelManager.updateLog("late_error", LATE_ERROR, 99, isError = true)
            compose.waitForIdle()
            Thread.sleep(500)
            assertEquals("an error «VK» hides was read", 1, LogBook.app.unreadErrors.value)
            // every source on screen: it is read, and one that arrives then raises no badge over the tab being read
            chip("Все").performClick()
            compose.waitUntil(5_000) { LogBook.app.unreadErrors.value == 0 && shown(LATE_ERROR) }
            TunnelManager.updateLog("late_error_2", "$LATE_ERROR 2", 99, isError = true)
            compose.waitUntil(5_000) { shown("$LATE_ERROR 2") }
            compose.waitForIdle()
            assertEquals("a badge over the open «Логи»", 0, LogBook.app.unreadErrors.value)

            // the app not in front: the tab is not being read (the review's F9) — the error waits, and is read on return
            scenario.moveToState(Lifecycle.State.STARTED)
            TunnelManager.updateLog("paused_error", "$LATE_ERROR 3", 99, isError = true)
            // the effects get their turn: a reader with no RESUMED gate would read it now (the check's backlog, D2)
            compose.waitForIdle()
            Thread.sleep(1_000)
            compose.waitForIdle()
            assertEquals("read with the app not in front", 1, LogBook.app.unreadErrors.value)
            scenario.moveToState(Lifecycle.State.RESUMED)
            compose.waitUntil(5_000) { LogBook.app.unreadErrors.value == 0 }

            // on another tab it raises the badge, and «Логи» opened reads it
            tab("Главная").performClick()
            compose.waitForIdle()
            TunnelManager.updateLog("away_error", AWAY_ERROR, 99, isError = true)
            compose.waitUntil(5_000) { compose.onAllNodes(hasContentDescription("1 новая ошибка", substring = true)).fetchSemanticsNodes().isNotEmpty() }
            assertEquals(1, LogBook.app.unreadErrors.value)
            tab("Логи").performClick()
            compose.waitUntil(5_000) { LogBook.app.unreadErrors.value == 0 }
            chip("VK").performClick()
            vkAloneIsShown("chosen again")

            // «Копировать логи» with «VK» alone on screen: the whole log is copied, the lines the filter hides too
            compose.onNode(hasContentDescription("Копировать логи")).performClick()
            compose.waitUntil(5_000) { shown("Логи скопированы") }
            var copied = ""
            scenario.onActivity { activity ->
                val clipboard = activity.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                copied = clipboard.primaryClip?.getItemAt(0)?.text?.toString().orEmpty()
            }
            for (line in listOf(START, REFRESH, STOP, VK, CHECK, AWAY_ERROR)) assertTrue("not copied: $line", line in copied)
            scenario.onActivity { assertEquals(Tab.Logs, it.nav.tab) }
        }
    }
}

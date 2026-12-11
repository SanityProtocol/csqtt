package com.csqtt.client

import android.content.ClipboardManager
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.core.app.ActivityScenario
import androidx.test.espresso.Espresso
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.csqtt.client.ui.settings.shownVersion
import com.csqtt.client.ui.shell.Routes
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.BeforeClass
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * «О приложении» of «Настройки» (P3 B6b-1): each row opens its sheet or screen and Back closes it; «О приложении» names this
 * build without a version in SanityProtocol's line, links our channel, and «Собрать отчёт» copies the phone's lines and
 * the log as «Логи» copies it — a password written into the log reaches it hidden; «Лицензии» shows the shipped files;
 * «Монитор ресурсов» samples while it is open and not after it is closed (K3).
 */
@RunWith(AndroidJUnit4::class)
class SettingsAboutTest {
    companion object {
        @JvmStatic
        @BeforeClass
        fun noSystemPromptsOverTheApp() = ShellTestKit.noSystemPromptsOverTheApp()

        private const val PLANTED = "planted-secret-b6b"
    }

    @get:Rule
    val compose = createEmptyComposeRule()

    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext

    private fun shown(text: String): Boolean = compose.onAllNodes(hasText(text)).fetchSemanticsNodes().isNotEmpty()
    private fun open(scenario: ActivityScenario<MainActivity>, route: String): Boolean {
        var has = false
        scenario.onActivity { activity -> has = activity.nav.stack.any { it.route == route } }
        return has
    }
    private fun row(text: String) = compose.onNode(hasText(text) and hasClickAction())

    private fun settings(scenario: ActivityScenario<MainActivity>) {
        compose.waitUntil(10_000) { shown("Главная") }
        scenario.onActivity { it.nav.open(Routes.settings()) }
        compose.waitUntil(5_000) { shown("Оформление") }
    }

    @Test
    fun whatsNewAndAboutOpenAndCloseAndTheReportCarriesNoSecret() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            settings(scenario)
            // «Что нового в 2.6.0»: the build's own version, a sheet of the screen
            row("Что нового в $shownVersion").performScrollTo().performClick()
            compose.waitUntil(5_000) { shown("у вас установлена") && shown("Задачи") }
            assertTrue(open(scenario, Routes.WHATS_NEW))
            Espresso.pressBack()
            compose.waitUntil(5_000) { !open(scenario, Routes.WHATS_NEW) }

            // «О приложении»: a screen over «Настройки»
            row("О приложении").performScrollTo().performClick()
            compose.waitUntil(5_000) { shown("CSQTT $shownVersion") && shown("на основе csqtt от amurcanov") }
            assertTrue("SanityProtocol's line carries no version", shown("эта сборка: приложение, сервер, установка"))
            assertTrue(shown("t.me/swgPanel"))

            // the report: written into the log, a password reaches the copy hidden
            TunnelManager.updateLog("b6b_about_test", "password=$PLANTED", 2)
            row("Собрать отчёт для разработчиков").performScrollTo().performClick()
            compose.waitUntil(5_000) { shown("Отчёт скопирован") }
            var copied = ""
            InstrumentationRegistry.getInstrumentation().runOnMainSync {
                copied = context.getSystemService(ClipboardManager::class.java).primaryClip?.getItemAt(0)?.text?.toString().orEmpty()
            }
            assertTrue(copied.startsWith("Версия приложения: "))
            assertTrue("the log under the phone's lines", copied.contains("password=${LogRedaction.HIDDEN}"))
            assertFalse("a secret reached the report", copied.contains(PLANTED))

            // «Лицензии»: the shipped files, the app's own first
            row("PolyForm Noncommercial 1.0.0").performScrollTo().performClick()
            compose.waitUntil(5_000) { shown("CSQTT · LICENSE") && shown("Gooby · LICENSE") && shown("primp · LICENSE") }
            assertTrue(open(scenario, Routes.LICENCES))
            Espresso.pressBack()
            compose.waitUntil(5_000) { !open(scenario, Routes.LICENCES) && open(scenario, Routes.ABOUT) }
            Espresso.pressBack()
            compose.waitUntil(5_000) { !open(scenario, Routes.ABOUT) && shown("Оформление") }
        }
    }

    @Test
    fun theMonitorSamplesOnlyWhileItIsOpen() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            settings(scenario)
            val before = MonitorSampler.taken.get()
            row("Монитор ресурсов").performScrollTo().performClick()
            compose.waitUntil(5_000) { shown("Замер идёт, только пока это окно открыто") }
            // two looks are one CPU figure: the second comes 5 s after the first
            compose.waitUntil(15_000) { MonitorSampler.taken.get() >= before + 2 && shown("Java heap") }
            compose.waitUntil(5_000) { compose.onAllNodes(hasText("%", substring = true)).fetchSemanticsNodes().isNotEmpty() }
            Espresso.pressBack()
            compose.waitUntil(5_000) { !open(scenario, Routes.MONITOR) }
            compose.waitForIdle()
            val closed = MonitorSampler.taken.get()
            Thread.sleep(MonitorSampler.EVERY_MS + 1_500)
            assertEquals("the monitor sampled after its sheet was closed", closed, MonitorSampler.taken.get())
        }
    }
}

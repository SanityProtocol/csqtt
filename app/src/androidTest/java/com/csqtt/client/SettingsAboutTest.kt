package com.csqtt.client

import android.app.Instrumentation
import android.content.Intent
import android.net.Uri
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.text.AnnotatedString
import androidx.lifecycle.Lifecycle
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
import java.io.File
import java.time.LocalDate

/**
 * «О приложении» of «Настройки» (P3 B6b-1): each row opens its sheet or screen and Back closes it; «О приложении» names this
 * build without a version in SanityProtocol's line, links our channel, and «Собрать отчёт» shares a .txt file of the
 * phone's lines and the log as «Логи» shares it — a password written into the log reaches it hidden; «Лицензии» lists the
 * app's licence and every third-party component, with a search;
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
    private fun seconds(clock: String): Int = clock.split(':').let { (m, s) -> m.toInt() * 60 + s.toInt() }

    /** «Замер за период»'s «00:07». */
    private fun periodClock(): String {
        val clock = Regex("^\\d{2}:\\d{2}$")
        val isClock = SemanticsMatcher("the period's clock") { node ->
            node.config.getOrNull(SemanticsProperties.Text)?.any { clock.matches(it.text) } == true
        }
        return compose.onAllNodes(isClock, useUnmergedTree = true).fetchSemanticsNodes().first()
            .config[SemanticsProperties.Text].first { clock.matches(it.text) }.text
    }

    /** The share sheet [tap] asks Android for, caught before it opens. */
    private fun caughtChooser(tap: () -> Unit): Intent {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        var caught: Intent? = null
        val monitor = object : Instrumentation.ActivityMonitor() {
            override fun onStartActivity(intent: Intent): Instrumentation.ActivityResult? {
                if (intent.action != Intent.ACTION_CHOOSER) return null
                caught = intent
                return Instrumentation.ActivityResult(0, null)
            }
        }
        instrumentation.addMonitor(monitor)
        try {
            tap()
            compose.waitUntil(5_000) { caught != null }
        } finally {
            instrumentation.removeMonitor(monitor)
        }
        return caught!!
    }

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

            // the report: a tap opens Android's share sheet (caught here, not shown) with a text file named by its day; an
            // earlier day's file leaves the cache; written into the log, a password reaches the file hidden
            TunnelManager.updateLog("b6b_about_test", "password=$PLANTED", 2)
            val earlier = File(context.cacheDir, "shared/csqtt-report-2000-01-01.txt").apply { parentFile!!.mkdirs(); writeText("old") }
            val chooser = caughtChooser { row("Собрать отчёт для разработчиков").performScrollTo().performClick() }
            @Suppress("DEPRECATION") val send = chooser.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)!!
            assertEquals(Intent.ACTION_SEND, send.action)
            assertEquals("text/plain", send.type)
            @Suppress("DEPRECATION") val uri = send.getParcelableExtra<Uri>(Intent.EXTRA_STREAM)!!
            assertEquals(reportFileName(LocalDate.now()), uri.lastPathSegment)
            assertFalse("an earlier day's report stayed", earlier.exists())
            val report = context.contentResolver.openInputStream(uri)!!.use { it.readBytes().decodeToString() }
            assertTrue(report.startsWith("Версия приложения: "))
            assertTrue("the log under the phone's lines", report.contains("password=${LogRedaction.HIDDEN}"))
            assertFalse("a secret reached the report", report.contains(PLANTED))

            // «Лицензии» (card p3-third-party, the operator: «C»): the app's own licence on top, then every third-party
            // component in one list with a search; a component opens with its copyright line and its licence's text
            row("PolyForm Noncommercial 1.0.0").performScrollTo().performClick()
            compose.waitUntil(5_000) { open(scenario, Routes.LICENCES) && shown("лицензия CSQTT · © amurcanov") && shown("adler2 2.0.1") }
            row("лицензия CSQTT · © amurcanov").performClick()
            // the licence is one text: its line is a part of it
            val notice = hasText("Required Notice: Copyright 2026 amurcanov.", substring = true)
            compose.waitUntil(5_000) { compose.onAllNodes(notice).fetchSemanticsNodes().isNotEmpty() }
            Espresso.pressBack()
            compose.waitUntil(5_000) { compose.onAllNodes(notice).fetchSemanticsNodes().isEmpty() }
            // set, not typed: typing raises the keyboard, which can come up late, over the next screen, and take the test's Back
            compose.onNode(hasSetTextAction()).performSemanticsAction(SemanticsActions.SetText) { it(AnnotatedString("primp-h2")) }
            compose.waitUntil(5_000) { shown("primp-h2 0.4.15") && !shown("adler2 2.0.1") }
            row("primp-h2 0.4.15").performClick()
            compose.waitUntil(5_000) { shown("Copyright (c) 2017 h2 authors") && shown("Текст лицензии") }
            Espresso.pressBack()
            // the component's name is on its own screen too: the next Back waits for that screen to go
            compose.waitUntil(5_000) { !shown("Текст лицензии") && shown("primp-h2 0.4.15") && open(scenario, Routes.LICENCES) }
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
            // the app off the screen, the sheet still open: no look, and the period's clock does not count the absence (K3;
            // the review's F1)
            val clockBefore = seconds(periodClock())
            scenario.moveToState(Lifecycle.State.CREATED)
            val away = MonitorSampler.taken.get()
            Thread.sleep(MonitorSampler.EVERY_MS + 1_500)
            assertEquals("the monitor sampled with the app off the screen", away, MonitorSampler.taken.get())
            scenario.moveToState(Lifecycle.State.RESUMED)
            compose.waitForIdle()
            Thread.sleep(1_500)
            val clockBack = seconds(periodClock())
            assertTrue("the clock counted the absence: $clockBefore s → $clockBack s", clockBack - clockBefore <= 3)
            compose.waitUntil(10_000) { MonitorSampler.taken.get() > away }

            // «Стоп», then a recreate (a theme or a font change): still halted, the period as it was (the review's F2)
            compose.onNode(hasText("Стоп") and hasClickAction()).performClick()
            compose.waitUntil(5_000) { shown("Продолжить") }
            val clock = periodClock()
            scenario.recreate()
            compose.waitUntil(10_000) { shown("Продолжить") }
            assertEquals("the period after a recreate", clock, periodClock())

            // going on, it looks again; closed while it runs, it looks no more (the verify's V1)
            val halted = MonitorSampler.taken.get()
            compose.onNode(hasText("Продолжить") and hasClickAction()).performClick()
            compose.waitUntil(10_000) { MonitorSampler.taken.get() > halted }
            Espresso.pressBack()
            compose.waitUntil(5_000) { !open(scenario, Routes.MONITOR) }
            compose.waitForIdle()
            val closed = MonitorSampler.taken.get()
            Thread.sleep(MonitorSampler.EVERY_MS + 1_500)
            assertEquals("the monitor sampled after its sheet was closed", closed, MonitorSampler.taken.get())

            // opened again: a new period, the closed one's gone with its sheet
            row("Монитор ресурсов").performScrollTo().performClick()
            compose.waitUntil(5_000) { shown("Замер идёт, только пока это окно открыто") }
            assertTrue("a new period", seconds(periodClock()) <= 1)
            Espresso.pressBack()
            compose.waitUntil(5_000) { !open(scenario, Routes.MONITOR) }
        }
    }
}

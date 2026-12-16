package com.csqtt.client

import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Before
import org.junit.BeforeClass
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * A ping run (P3 plan §2, rule 11; card p3-b9-ping): the figures of the lists' check are kept through a tab switch and a
 * recreate, and the sheet shows the check «Главная» made — one owner above the screens. A kill of the process loses them
 * by the plan's B9-2 trade-off (no figure of another day is shown as today's). The press's core is faked: what is followed
 * here is where its figures live, not a relay.
 */
@RunWith(AndroidJUnit4::class)
class PingSurvivesTest {
    companion object {
        @JvmStatic
        @BeforeClass
        fun noSystemPromptsOverTheApp() = ShellTestKit.noSystemPromptsOverTheApp()

        private const val SLOT = 9
    }

    @get:Rule
    val compose = createEmptyComposeRule()

    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val store by lazy { SettingsStore(context) }
    private lateinit var layoutBefore: HomeLayout
    private var beta = -1

    private fun link(host: String) = "csqtt://connect?v=2&host=$host.example.net&peer=46000&password=pw&hashes=${"E".repeat(20)}"
    private fun shown(text: String) = compose.onAllNodes(hasText(text, substring = true)).fetchSemanticsNodes().isNotEmpty()
    private fun figure(spoken: String) = compose.onAllNodes(hasContentDescription(spoken, substring = true)).fetchSemanticsNodes().isNotEmpty()

    @Before
    fun profiles() = runBlocking {
        PingOwner.reset()
        layoutBefore = store.homeLayout.first()
        store.saveHomeLayout(HomeLayout.List)
        store.clearProfile(SLOT)
        store.pickConnection(SLOT)
        store.importLink(link("alpha"), target = SLOT, name = "Альфа")
        beta = store.importLink(link("beta"), target = null, name = "Бета")!!.first
    }

    @After
    fun restore() = runBlocking {
        PingOwner.reset()
        store.pickConnection(0)
        listOf(SLOT, beta).forEach { store.deleteProfile(it) }
        store.saveHomeLayout(layoutBefore)
    }

    @Test
    fun theFiguresOutliveTheTabAndTheScreenAndShowInTheSheet() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            compose.waitUntil(10_000) { shown("Альфа") && shown("Бета") }
            val rows = runBlocking { store.profileEntries.first() }.filter { it.index == SLOT || it.index == beta }
            val work = PingWork(
                PingCauses("Нет доступа к VK для пинга", "Нет доступа к Dion для пинга", "Не удалось проверить"), { true },
                { all, said -> all.forEach { e -> said(e, PingFigure.of(e, ms = if (e.index == SLOT) 38 else 162), "") } }, {},
            )
            PingOwner.start(rows, work)
            compose.waitUntil(10_000) { figure("38 миллисекунд") && figure("162 миллисекунд") }

            compose.onNodeWithText("Туннель").performClick()
            compose.waitUntil(10_000) { !figure("38 миллисекунд") }
            compose.onNodeWithText("Главная").performClick()
            compose.waitUntil(10_000) { figure("38 миллисекунд") && figure("162 миллисекунд") }

            scenario.recreate()
            compose.waitUntil(10_000) { figure("38 миллисекунд") && figure("162 миллисекунд") }

            // the sheet: the same check's figures, and its «Пинг» is the same button
            compose.onNodeWithText("Все профили и подписки", substring = true).performScrollTo().performClick()
            compose.waitUntil(10_000) { shown("Мои профили") }
            compose.waitUntil(10_000) {
                compose.onAllNodes(hasContentDescription("38 миллисекунд", substring = true)).fetchSemanticsNodes().size >= 2
            }
        }
    }
}

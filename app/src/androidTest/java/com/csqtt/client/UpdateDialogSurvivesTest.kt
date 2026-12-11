package com.csqtt.client

import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ActivityScenario
import androidx.test.espresso.Espresso
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.csqtt.client.ShellTestKit.recreateFromSavedStateAlone
import com.csqtt.client.ui.shell.Tab
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.BeforeClass
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The update dialog (P3 B6b-2; the lost-prompt audit's B6, rule 11): an offered release is asked about until it is
 * answered — through a tab change, a recreate and a process death (the offer kept in the store, shown again at the next
 * start without the network) — and «Позже» or Back answer it: the shell's message, the dialog gone for good.
 */
@RunWith(AndroidJUnit4::class)
class UpdateDialogSurvivesTest {
    companion object {
        @JvmStatic
        @BeforeClass
        fun noSystemPromptsOverTheApp() = ShellTestKit.noSystemPromptsOverTheApp()

        private const val TITLE = "Доступно обновление"
    }

    @get:Rule
    val compose = createEmptyComposeRule()

    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val store by lazy { SettingsStore(context) }
    private var intervalBefore = 0

    private val offered = AppReleaseInfo(
        "v9.9.9-beta1", "https://github.com/SanityProtocol/csqtt/releases/tag/v9.9.9-beta1", "2026-11-28T10:00:00Z",
        prerelease = true, notes = "исправления подключения через TCP",
    )

    @Before
    fun anOfferLeftByADeadProcess() = runBlocking {
        intervalBefore = store.updateCheckIntervalHours.first()
        // no hourly check of GitHub during the test: the offer is the stored one alone
        store.saveUpdateCheckIntervalHours(CsqttConstants.Update.CHECK_NEVER)
        store.saveUpdateOffer(offered.toJson())
        AppUpdates.forget()
    }

    @After
    fun restore() = runBlocking {
        store.dropUpdateOffer()
        store.saveUpdatePostponeDroppingOffer("", 0L)
        store.saveUpdateCheckIntervalHours(intervalBefore)
        AppUpdates.forget()
    }

    private fun shown(text: String): Boolean = compose.onAllNodes(hasText(text, substring = true)).fetchSemanticsNodes().isNotEmpty()

    @Test
    fun theOfferOutlivesATabChangeARecreateAndAProcessDeathAndLaterAnswersIt() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            // the stored offer comes back at the first start of the process, with its day, its notes and the prerelease chip
            compose.waitUntil(10_000) { shown(TITLE) }
            assertTrue(shown("csqtt 9.9.9-beta1 · 28 ноября") && shown("исправления подключения через TCP") && shown("бета"))

            scenario.onActivity { it.nav.select(Tab.Tunnel) }
            compose.waitForIdle()
            assertTrue("a tab change", shown(TITLE))

            scenario.recreate()
            compose.waitUntil(10_000) { shown(TITLE) }

            // a process death: nothing in memory, the saved state alone
            AppUpdates.forget()
            scenario.recreateFromSavedStateAlone()
            compose.waitUntil(10_000) { shown(TITLE) }

            compose.onNode(hasText("Позже")).performClick()
            compose.waitUntil(5_000) { !shown(TITLE) && shown("Обновление отложено на 24 часа") }
            runBlocking {
                assertEquals("", store.updateOffer.first())
                assertEquals(offered.versionTag, store.updatePostponeVersion.first())
            }
            AppUpdates.forget()
            scenario.recreateFromSavedStateAlone()
            compose.waitForIdle()
            Thread.sleep(1_500)
            assertTrue("answered, it came back", !shown(TITLE))
        }
    }

    @Test
    fun backAnswersLaterAndAnOfferTheBuildCaughtUpWithIsDropped() {
        ActivityScenario.launch(MainActivity::class.java).use {
            compose.waitUntil(10_000) { shown(TITLE) }
            Espresso.pressBack()
            compose.waitUntil(5_000) { !shown(TITLE) && shown("Обновление отложено на 24 часа") }
            runBlocking { assertEquals(offered.versionTag, store.updatePostponeVersion.first()) }
        }
        // an offer of a version no newer than this build: not asked, and dropped from the store
        runBlocking { store.saveUpdateOffer(offered.copy(versionTag = "v1.0.0").toJson()) }
        AppUpdates.forget()
        ActivityScenario.launch(MainActivity::class.java).use {
            compose.waitUntil(10_000) { shown("Главная") }
            compose.waitUntil(5_000) { runBlocking { store.updateOffer.first() } == "" }
            assertTrue(!shown(TITLE))
        }
    }
}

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

    // a stable release: the bench's build is a stable one, which keeps no prerelease offer (the review's F1); the chip has
    // its own test
    private val offered = AppReleaseInfo(
        "v9.9.9", "https://github.com/SanityProtocol/csqtt/releases/tag/v9.9.9", "2026-11-28T10:00:00Z",
        prerelease = false, notes = "исправления подключения через TCP",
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
            assertTrue(shown("csqtt 9.9.9 · 28\u00A0ноября") && shown("исправления подключения через TCP") && !shown("бета"))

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
            // the store's write runs on the app's scope: waited for, not read at once (the review's F5a)
            compose.waitUntil(5_000) {
                runBlocking { store.updateOffer.first() == "" && store.updatePostponeVersion.first() == offered.versionTag }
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
            compose.waitUntil(5_000) { runBlocking { store.updatePostponeVersion.first() } == offered.versionTag }
        }
        // an offer of a version no newer than this build, and a prerelease kept for this stable build (the review's F1): not
        // asked, and dropped from the store
        for (stale in listOf(offered.copy(versionTag = "v1.0.0"), offered.copy(versionTag = "v9.9.9-beta1", prerelease = true))) {
            runBlocking { store.saveUpdateOffer(stale.toJson()) }
            AppUpdates.forget()
            ActivityScenario.launch(MainActivity::class.java).use {
                compose.waitUntil(10_000) { shown("Главная") }
                compose.waitUntil(5_000) { runBlocking { store.updateOffer.first() } == "" }
                assertTrue("$stale", !shown(TITLE))
            }
        }
    }

    /**
     * «Обновить» of a release with no file for this phone opens its page — the dialog goes, the kept offer with it — and a page no
     * app on the phone opens is said in the shell's message (the review's F5c and F2, the verify's V2). (The feed is asked once
     * more for the file first: it has none for a test build.)
     */
    @Test
    fun updateAnswersTheOfferAndSaysAPageNothingOpens() {
        runBlocking { store.saveUpdateOffer(offered.copy(releaseUrl = "x-none://update").toJson()) }
        AppUpdates.forget()
        ActivityScenario.launch(MainActivity::class.java).use {
            compose.waitUntil(10_000) { shown(TITLE) }
            compose.onNode(hasText("Обновить")).performClick()
            compose.waitUntil(30_000) { !shown(TITLE) && shown("Не удалось открыть ссылку") }
            compose.waitUntil(5_000) { runBlocking { store.updateOffer.first() } == "" }
        }
    }

    /** The update's own steps, each with its words and its ways out; the offer stays kept through all of them. */
    @Test
    fun theUpdatesStepsAreDrawnAndTheOfferStays() {
        val file = UpdateFile("a.apk", "https://127.0.0.1:1/a.apk", 36_251_288, "ab".repeat(32))
        runBlocking { store.saveUpdateOffer(offered.copy(file = file).toJson()) }
        AppUpdates.forget()
        ActivityScenario.launch(MainActivity::class.java).use {
            compose.waitUntil(10_000) { shown(TITLE) && shown("Скачаем 36 МБ. CSQTT закроется на несколько секунд.") }
            fun step(step: UpdateStep, vararg texts: String) {
                UpdateRun.showForTest(step)
                compose.waitUntil(5_000) { texts.all(::shown) }
            }
            step(UpdateStep.Allow, "Разрешите установку", "Открыть настройки", "Страница выпуска")
            step(UpdateStep.Downloading(14_000_000, file.size, true), "Скачиваем 9.9.9", "14 из 36 МБ", "через VPN")
            step(UpdateStep.Ready(), "Готово к установке", "Установить")
            // the work it waits for is seen under it, and nothing is put off
            step(UpdateStep.Ready(waits = true), "Установим, когда закончится работа на сервере.")
            compose.onNode(hasText("Скрыть")).performClick()
            compose.waitUntil(5_000) { !shown("Готово к установке") && shown("Главная") }
            assertEquals(UpdateStep.Ready(waits = true), UpdateRun.step.value)
            assertEquals("", runBlocking { store.updatePostponeVersion.first() })
            step(UpdateStep.Failed(UpdateFail.Network, kept = true), "Не удалось обновить", "Скачанное сохранено", "Страница выпуска", "Повторить")
            // «Отменить» goes back to the offer
            step(UpdateStep.Downloading(14_000_000, file.size, false), "Отменить")
            compose.onNode(hasText("Отменить")).performClick()
            compose.waitUntil(5_000) { shown(TITLE) }
            assertTrue(runBlocking { store.updateOffer.first() }.contains(file.sha256))
        }
    }

    /** A prerelease, as a prerelease build's own check offers one: the «бета» chip (the verify's V1). */
    @Test
    fun aPrereleaseCarriesItsChip() {
        ActivityScenario.launch(MainActivity::class.java).use {
            compose.waitUntil(10_000) { shown("Главная") || shown(TITLE) }
            AppUpdates.showForTest(offered.copy(versionTag = "v9.9.9-beta1", prerelease = true))
            compose.waitUntil(10_000) { shown(TITLE) }
            assertTrue(shown("csqtt 9.9.9-beta1") && shown("бета"))
            compose.onNode(hasText("Позже")).performClick()
            compose.waitUntil(5_000) { !shown(TITLE) }
        }
    }

    /** GitHub's null day and body read as none on the phone's own org.json, which says «null» for them (the review's F5b). */
    @Test
    fun theFeedsNullDayAndBodyAreNoneOnThePhone() {
        val feed = parseReleaseFeed("""[{"tag_name": "v2.6.1", "html_url": "https://x", "published_at": null, "body": null, "assets": []}]""")!!
        assertEquals("", feed[0].publishedAt)
        assertEquals("", feed[0].body)
        assertEquals("", feed[0].offered().notes)
    }
}

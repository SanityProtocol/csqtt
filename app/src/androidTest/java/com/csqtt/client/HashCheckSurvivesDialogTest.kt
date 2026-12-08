package com.csqtt.client

import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.AfterClass
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.BeforeClass
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * B5h2 (U2, APP-PLAN §4.2 rules 8 and 11): a VK hash check started in «Хеши звонков VK» runs on after the sheet closes,
 * a tab switch and a recreate, and its results are stored for the profile it began on, even when another profile is
 * opened meanwhile.
 */
@RunWith(AndroidJUnit4::class)
class HashCheckSurvivesDialogTest {
    companion object {
        @JvmStatic
        @BeforeClass
        fun noSystemPromptsOverTheApp() {
            val instrumentation = InstrumentationRegistry.getInstrumentation()
            val pkg = instrumentation.targetContext.packageName
            instrumentation.uiAutomation.apply {
                executeShellCommand("pm grant $pkg android.permission.POST_NOTIFICATIONS").close()
            }
        }

        // the check asks VK as the phone's account (card p3-vk-account-entry): with none its button is the sign-in
        @JvmStatic
        @BeforeClass
        fun aVkAccountOnThePhone() = ShellTestKit.aVkAccountOnThePhone()

        @JvmStatic
        @AfterClass
        fun noTestAccount() = ShellTestKit.noTestAccount()

        private const val SLOT = 12
        private const val OTHER = 13
        private const val HASH = "B5h2HashCheck_0123456"
    }

    @get:Rule
    val compose = createEmptyComposeRule()

    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val store by lazy { SettingsStore(context) }
    private val realValidator = VkHashCheck.validator
    // the checker answers only when the test lets it; a failed wait still lets it go, or the check stays Running (review)
    private val release = CompletableDeferred<Unit>()

    @After
    fun restore() {
        release.complete(Unit)
        VkHashCheck.validator = realValidator
        runBlocking {
            store.deleteProfile(SLOT)
            store.deleteProfile(OTHER)
        }
    }

    private fun shown(text: String): Boolean = compose.onAllNodes(hasText(text)).fetchSemanticsNodes().isNotEmpty()

    private fun storedResults(profile: Int): Map<String, VkHashValidationStatus> = runBlocking {
        VkHashValidationCodec.decode(SettingsStore(context, ProfileScope.Fixed(profile)).vkHashCheckResults.first())
    }

    @Test
    fun theCheckOutlivesTheDialogTheTabAndTheScreen() {
        // the sheet, the tab and the screen go first
        VkHashCheck.validator = { _, hashes, _, _ ->
            release.await()
            hashes.associateWith { VkHashValidationStatus.Valid }
        }
        runBlocking {
            store.clearProfile(OTHER)
            store.clearProfile(SLOT)
            store.pickConnection(SLOT)
            store.saveCsqttLinkMode(false)
            store.saveVkHashesOnly(HASH)
        }

        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            compose.waitUntil(10_000) { shown("Туннель") }
            compose.onNodeWithText("Туннель").performClick()
            compose.waitUntil(10_000) { shown("Ссылки на звонки · 1 из 6") }
            compose.onNodeWithText("Ссылки на звонки · 1 из 6").performClick()
            compose.waitUntil(5_000) { shown("Проверить актив") }
            compose.onNodeWithText("Проверить актив").performScrollTo().performClick()
            compose.waitUntil(5_000) { VkHashCheck.state.value == VkHashCheck.State.Running(SLOT) }

            // the sheet says it may be closed; it closes, the tab changes, the screen is recreated, another profile is opened
            compose.waitUntil(5_000) { shown("Можно закрыть — проверка продолжится") }
            compose.onNodeWithText("Сохранить").performScrollTo().performClick()
            compose.waitUntil(5_000) { !shown("Можно закрыть — проверка продолжится") }
            compose.onNodeWithText("Главная").performClick()
            scenario.recreate()
            compose.waitUntil(10_000) { shown("Туннель") }
            runBlocking { store.pickConnection(OTHER) }

            release.complete(Unit)
            compose.waitUntil(10_000) { VkHashCheck.state.value is VkHashCheck.State.Done }
            compose.waitUntil(5_000) { storedResults(SLOT)[HASH] == VkHashValidationStatus.Valid }
        }
        assertEquals(VkHashCheck.State.Done(SLOT, listOf(HASH), 0), VkHashCheck.state.value)
        assertNull("the profile opened meanwhile got nothing", storedResults(OTHER)[HASH])
    }

    /**
     * The verify of P3 B3's fix round (V2): a hash a check found dead and entered again — its call was started again —
     * reads as not checked. A check that cannot reach it leaves it so, and drops what the old check said of it; the
     * check that does reach it says what it finds, and «Сохранить» keeps that: the sheet forgot the old verdict, not
     * the new one.
     */
    @Test
    fun aHashEnteredAgainIsShownAndKeptAsTheNextCheckFindsIt() {
        val reached = AtomicBoolean(false)
        VkHashCheck.validator = { _, hashes, _, _ ->
            if (reached.get()) hashes.associateWith { VkHashValidationStatus.Invalid } else emptyMap()
        }
        runBlocking {
            store.clearProfile(OTHER)
            store.clearProfile(SLOT)
            store.pickConnection(SLOT)
            store.saveCsqttLinkMode(false)
            store.saveVkHashesOnly(HASH)
            SettingsStore(context, ProfileScope.Fixed(SLOT)).mergeVkHashCheckResults(mapOf(HASH to VkHashValidationStatus.Invalid))
        }
        val first = hasSetTextAction() and hasText("Ссылка 1 (основная) *")

        ActivityScenario.launch(MainActivity::class.java).use {
            compose.waitUntil(10_000) { shown("Туннель") }
            compose.onNodeWithText("Туннель").performClick()
            compose.waitUntil(10_000) { shown("Ссылки на звонки · добавить") }
            compose.onNodeWithText("Ссылки на звонки · добавить").performClick()
            compose.waitUntil(5_000) { shown("Недействительна") }

            // entered again: the field emptied and the same hash typed into it
            compose.onNode(first).performTextReplacement("")
            compose.onNode(first).performTextReplacement(HASH)
            compose.waitUntil(5_000) { shown("Не проверена") && !shown("Недействительна") }

            // a check that reaches nothing: the hash is unchecked still, and the old verdict went with the asking
            compose.onNodeWithText("Проверить актив").performScrollTo().performClick()
            compose.waitUntil(10_000) { VkHashCheck.state.value == VkHashCheck.State.Done(SLOT, listOf(HASH), 1) }
            compose.waitUntil(5_000) { storedResults(SLOT)[HASH] == null }
            compose.waitUntil(5_000) { shown("Не проверена") && !shown("Недействительна") }

            // the check that reaches it: what it found is shown, and «Сохранить» keeps it
            reached.set(true)
            compose.onNodeWithText("Проверить актив").performScrollTo().performClick()
            compose.waitUntil(10_000) { shown("Недействительна") }
            compose.onNodeWithText("Сохранить").performScrollTo().performClick()
            compose.waitUntil(5_000) { !shown("Проверить актив") }
            // whatever the sheet's save forgets has landed by now
            compose.waitForIdle()
            Thread.sleep(1_000)
        }
        assertEquals("the verdict of the check that ran last was forgotten", VkHashValidationStatus.Invalid, storedResults(SLOT)[HASH])
    }
}

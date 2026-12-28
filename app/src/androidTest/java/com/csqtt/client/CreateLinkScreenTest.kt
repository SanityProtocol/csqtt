package com.csqtt.client

import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isSelectable
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.CompletableDeferred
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
 * Card p3-create-links on the device: «+» in every empty field of «VK Teams» and «Dion» — the link lands in the field it was
 * pressed in and is stored at once, «Отмена» leaves it, a failure stands under its field; «Потоки на ссылку» with no VK
 * link that works says so.
 */
@RunWith(AndroidJUnit4::class)
class CreateLinkScreenTest {
    companion object {
        @JvmStatic
        @BeforeClass
        fun noSystemPromptsOverTheApp() = ShellTestKit.noSystemPromptsOverTheApp()

        private const val SLOT = 15
        private const val VK = "CreateLinkVk_0123456789"
        private const val HELD = "https://calls.myteam.mail.ru/join/CreateLinkHeld012345"
        private const val MADE = "https://calls.myteam.mail.ru/join/CreateLinkMade543210"
        private const val FAILED = "Ссылка не создана: VK Teams не ответил. Попробуйте ещё раз."
    }

    @get:Rule
    val compose = createEmptyComposeRule()

    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val store by lazy { SettingsStore(context) }
    private val slot by lazy { SettingsStore(context, ProfileScope.Fixed(SLOT)) }
    private val realMake = LinkMaker.make
    private var dionBefore: Pair<String?, String?> = null to null

    @Before
    fun aConnectionByLinks() = runBlocking {
        dionBefore = store.dionAccountsStash()
        store.dionAccountsRestore(null to null)
        store.clearProfile(SLOT)
        store.saveProfileConnectionSettings(SLOT, peer = "203.0.113.15", serverPeerPort = 46000, connectionPassword = "pw-fifteen", workersPerHash = 20)
        store.pickConnection(SLOT)
        slot.saveCsqttLinkMode(false)
        slot.saveVkAccess(VkAccess.Hashes)
        slot.saveVkHashesOnly("$VK,$HELD")
    }

    @After
    fun restore(): Unit = runBlocking {
        LinkMaker.make = realMake
        store.dionAccountsRestore(dionBefore)
        store.deleteProfile(SLOT)
    }

    private fun shown(text: String, substring: Boolean = false): Boolean =
        compose.onAllNodes(hasText(text, substring = substring)).fetchSemanticsNodes().isNotEmpty()

    private fun has(description: String): Boolean =
        compose.onAllNodes(hasContentDescription(description)).fetchSemanticsNodes().isNotEmpty()

    private fun press(description: String) = compose.onNode(hasContentDescription(description)).performScrollTo().performClick()

    private fun stored(): List<String> = runBlocking { slot.vkHashes.first() }.split(',').filter(String::isNotEmpty)

    private fun openSheet(count: Int) {
        compose.waitUntil(10_000) { shown("Ссылки на звонки · $count") }
        compose.onNodeWithText("Ссылки на звонки · $count").performScrollTo().performClick()
        compose.waitUntil(5_000) { shown("Сохранить") }
    }

    @Test
    fun aPressMakesOneLinkInItsFieldAndCancelLeavesIt() {
        val go = CompletableDeferred<Unit>()
        LinkMaker.make = { _, _ -> go.await(); LinkMaker.Result.Link(MADE) }
        ActivityScenario.launch(MainActivity::class.java).use {
            compose.waitUntil(10_000) { shown("Туннель") }
            compose.onNodeWithText("Туннель").performClick()
            openSheet(2)
            compose.waitUntil(5_000) { has("Создать ссылку 3") }
            assertFalse("a filled field has none", has("Создать ссылку 1"))
            press("Создать ссылку 3")
            compose.waitUntil(5_000) { shown("Создаём…") }
            assertFalse("one at a time", has("Создать ссылку 2"))
            go.complete(Unit)
            compose.waitUntil(5_000) { has("Очистить ссылку 3") && shown("VK Teams 2") }
            assertTrue("the field between stays empty", has("Создать ссылку 2"))
            assertEquals(setOf(VK, HELD, MADE), stored().toSet())
            // VK has none
            compose.onNode(hasText("VK 1") and isSelectable()).performClick()
            compose.waitUntil(5_000) { has("Вставить в ссылку 2") }
            assertFalse(has("Создать ссылку 2"))
            compose.onNodeWithText("Отмена").performScrollTo().performClick()
            compose.waitUntil(5_000) { shown("Ссылки на звонки · 3") }
            assertEquals(setOf(VK, HELD, MADE), stored().toSet())
        }
    }

    @Test
    fun aSheetClosedMeanwhileLosesNothingAndAFailureStandsUnderItsField() {
        LinkMaker.make = { _, _ -> LinkMaker.Result.None(LinkMaker.Why.NoAnswer) }
        ActivityScenario.launch(MainActivity::class.java).use {
            compose.waitUntil(10_000) { shown("Туннель") }
            compose.onNodeWithText("Туннель").performClick()
            openSheet(2)
            compose.waitUntil(5_000) { has("Создать ссылку 2") }
            press("Создать ссылку 2")
            compose.waitUntil(5_000) { shown(FAILED) }
            assertEquals(listOf(VK, HELD), stored())
            val go = CompletableDeferred<Unit>()
            LinkMaker.make = { _, _ -> go.await(); LinkMaker.Result.Link(MADE) }
            press("Создать ссылку 2")
            compose.waitUntil(5_000) { shown("Создаём…") && !shown(FAILED) }
            compose.onNodeWithText("Сохранить").performScrollTo().performClick()
            compose.waitUntil(5_000) { !shown("Создаём…") }
            go.complete(Unit)
            compose.waitUntil(5_000) { shown("Ссылки на звонки · 3") }
            openSheet(3)
            compose.waitUntil(5_000) { has("Очистить ссылку 2") }
            compose.onNodeWithText("Сохранить").performScrollTo().performClick()
            compose.waitUntil(5_000) { !shown("Сохранить") }
            assertEquals("once, and still there", setOf(VK, HELD, MADE), stored().toSet())
            assertEquals(3, stored().size)
        }
    }

    /** The review's F1: made behind a stopped screen, the link is in its field on the way back, and the save keeps it. */
    @Test
    fun aLinkMadeWhileTheAppIsBehindIsThereOnTheWayBack() {
        val go = CompletableDeferred<Unit>()
        LinkMaker.make = { _, _ -> go.await(); LinkMaker.Result.Link(MADE) }
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            compose.waitUntil(10_000) { shown("Туннель") }
            compose.onNodeWithText("Туннель").performClick()
            openSheet(2)
            compose.waitUntil(5_000) { has("Создать ссылку 3") }
            press("Создать ссылку 3")
            compose.waitUntil(5_000) { shown("Создаём…") }
            scenario.moveToState(androidx.lifecycle.Lifecycle.State.CREATED)
            go.complete(Unit)
            runBlocking { kotlinx.coroutines.withTimeout(5_000) { LinkMaker.state.first { it is LinkMaker.State.Made } } }
            Thread.sleep(7_000)
            scenario.moveToState(androidx.lifecycle.Lifecycle.State.RESUMED)
            compose.waitUntil(5_000) { has("Очистить ссылку 3") }
            compose.onNodeWithText("Сохранить").performScrollTo().performClick()
            compose.waitUntil(5_000) { shown("Ссылки на звонки · 3") }
            assertEquals(setOf(VK, HELD, MADE), stored().toSet())
        }
    }

    @Test
    fun dionWithNoSignInOpensItAndDeadVkLinksAreSaidInWords() {
        LinkMaker.make = { _, _ -> error("no account to make a room with") }
        runBlocking {
            slot.saveVkIdentity(VkIdentity.Account)
            slot.mergeVkHashCheckResults(mapOf(VK to VkHashValidationStatus.Invalid))
        }
        ActivityScenario.launch(MainActivity::class.java).use {
            compose.waitUntil(10_000) { shown("Туннель") }
            compose.onNodeWithText("Туннель").performClick()
            compose.waitUntil(10_000) { shown("Дополнительно") }
            compose.onNodeWithText("Дополнительно").performScrollTo().performClick()
            compose.waitUntil(10_000) { shown("Ссылки VK не работают: проверьте их.") }
            compose.onNodeWithText("Ссылки VK не работают: проверьте их.").performScrollTo()
            compose.waitForIdle()
            Thread.sleep(1_500)
            assertFalse(shown("= 0", substring = true))
            // the dead one is not counted
            openSheet(1)
            compose.onNode(hasText("Dion") and isSelectable()).performClick()
            compose.waitUntil(5_000) { has("Создать ссылку 1") }
            press("Создать ссылку 1")
            compose.waitUntil(10_000) { shown("Войти в Dion", substring = true) || shown("Вход в Dion", substring = true) }
            assertFalse("nothing was asked of Dion", LinkMaker.state.value is LinkMaker.State.Making || LinkMaker.state.value is LinkMaker.State.Failed)
        }
    }
}

package com.csqtt.client

import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onLast
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.csqtt.client.ui.components.MENU_CHECK_TAG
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
 * Card p3-captcha-more (plan §0 item 24; the operator, 2026-12-01: «All the dropdown lists - the check mark must be
 * aligned right - all screens», «Справа везде, как на картинке»): in every menu that marks the chosen one of its rows
 * the check mark stands at the row's end, right of its text — a form's list (`Select`), the profiles' order, and a
 * subscription's «Автообновление», where it stood so already.
 */
@RunWith(AndroidJUnit4::class)
class MenuCheckTest {
    companion object {
        @JvmStatic
        @BeforeClass
        fun noSystemPromptsOverTheApp() = ShellTestKit.noSystemPromptsOverTheApp()

        private const val SLOT = 29
        private const val URL = "https://sub.example.net/c/menu-check"
    }

    @get:Rule
    val compose = createEmptyComposeRule()

    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val store by lazy { SettingsStore(context) }
    private lateinit var layoutBefore: HomeLayout
    private lateinit var sortBefore: ProfileSort

    @Before
    fun anOwnServerOnTheListLayout() = runBlocking {
        layoutBefore = store.homeLayout.first()
        sortBefore = store.profileSort.first()
        store.saveHomeLayout(HomeLayout.List)
        store.saveProfileSort(ProfileSort.Name)
        store.clearProfile(SLOT)
        store.saveProfileConnectionSettings(SLOT, peer = "203.0.113.29", serverPeerPort = 46000, connectionPassword = "pw-twenty-nine", workersPerHash = 20)
        store.pickConnection(SLOT)
    }

    @After
    fun restore(): Unit = runBlocking {
        store.pickConnection(0)
        store.clearSubscription(URL)
        store.deleteProfile(SLOT)
        store.saveProfileSort(sortBefore)
        store.saveHomeLayout(layoutBefore)
    }

    private fun shown(text: String): Boolean = compose.onAllNodes(hasText(text)).fetchSemanticsNodes().isNotEmpty()

    /** The one check mark on screen, and the text of the row it marks: the menu's own [chosen], the last node that says it. */
    private fun assertTheCheckStandsRightOf(chosen: String, where: String) {
        compose.waitUntil(5_000) { compose.onAllNodes(hasTestTag(MENU_CHECK_TAG), useUnmergedTree = true).fetchSemanticsNodes().size == 1 }
        compose.waitForIdle()
        val check: Rect = compose.onNode(hasTestTag(MENU_CHECK_TAG), useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        val text: Rect = compose.onAllNodes(hasText(chosen), useUnmergedTree = true).onLast().fetchSemanticsNode().boundsInRoot
        assertTrue("$where: the mark is on the chosen row ($check, $text)", check.center.y > text.top && check.center.y < text.bottom)
        assertTrue("$where: the mark stands right of the row's text ($check, $text)", check.left >= text.right)
    }

    @Test
    fun aFormsListMarksItsChoiceAtTheRowsEnd() {
        ActivityScenario.launch(MainActivity::class.java).use {
            compose.waitUntil(10_000) { shown("Туннель") }
            compose.onNodeWithText("Туннель").performClick()
            compose.waitUntil(10_000) { shown("Доступ к VK") }
            compose.onNode(hasContentDescription("Доступ к VK")).performScrollTo().performClick()
            compose.waitUntil(5_000) { shown("В обход API") }
            assertTheCheckStandsRightOf("По хешам", "«Доступ к VK»")
            // another row chosen: the mark goes with the choice, to the same side
            compose.onAllNodes(hasText("Через API")).onLast().performClick()
            compose.waitUntil(5_000) { runBlocking { SettingsStore(context, ProfileScope.Fixed(SLOT)).vkAccess.first() } == VkAccess.Api }
            compose.onNode(hasContentDescription("Доступ к VK")).performScrollTo().performClick()
            compose.waitUntil(5_000) { shown("В обход API") }
            assertTheCheckStandsRightOf("Через API", "«Доступ к VK», another choice")
        }
    }

    @Test
    fun theProfilesOrderMarksItsChoiceAtTheRowsEnd() {
        ActivityScenario.launch(MainActivity::class.java).use {
            compose.waitUntil(10_000) { compose.onAllNodes(hasContentDescription("Сортировка профилей")).fetchSemanticsNodes().isNotEmpty() }
            compose.onAllNodes(hasContentDescription("Сортировка профилей")).onLast().performScrollTo().performClick()
            compose.waitUntil(5_000) { shown("По имени") }
            assertTheCheckStandsRightOf("По имени", "the profiles' order")
        }
    }

    @Test
    fun aSubscriptionsIntervalKeepsItsMarkAtTheRowsEnd() {
        runBlocking {
            val free = (12..31).first { it != SLOT && it !in store.occupiedProfiles.first() }
            val link = "csqtt://connect?v=2&host=check.example.net&peer=46000&password=pw&hashes=${"E".repeat(20)}"
            store.applySubscriptionImport(listOf(SubscriptionProfileWrite(free, link, 20, "узел", "Подписка", URL, "uuid-menu-check")))
            store.recordSubscriptionImport(URL, "Подписка", allowHttp = true)
            store.saveSubscriptionAutoUpdate(URL, 180)
        }
        ActivityScenario.launch(MainActivity::class.java).use {
            compose.waitUntil(10_000) { compose.onAllNodes(hasText("Все профили и подписки", substring = true)).fetchSemanticsNodes().isNotEmpty() }
            compose.onAllNodes(hasText("Все профили и подписки", substring = true)).onLast().performScrollTo().performClick()
            compose.waitUntil(5_000) { compose.onAllNodes(hasContentDescription("Настройки подписки")).fetchSemanticsNodes().isNotEmpty() }
            compose.onAllNodes(hasContentDescription("Настройки подписки")).onLast().performScrollTo().performClick()
            compose.waitUntil(5_000) { shown("Автообновление") }
            // the list's button says the interval the subscription holds; its menu marks that one
            val chosen = "Раз в 3 ч"
            assertEquals("the interval is shown once, on the list's button", 1, compose.onAllNodes(hasText(chosen)).fetchSemanticsNodes().size)
            compose.onNodeWithText(chosen).performScrollTo().performClick()
            compose.waitUntil(5_000) { compose.onAllNodes(hasText(chosen)).fetchSemanticsNodes().size == 2 }
            assertTheCheckStandsRightOf(chosen, "«Автообновление»")
        }
    }
}

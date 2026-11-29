package com.csqtt.client

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onLast
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTouchInput
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.csqtt.client.ui.profiles.dotsTag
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
 * «Главная», the list, after the operator's notes (card p3-list-notes, 2026-11-28 and 29): every profile that is on the
 * main screen is there — no limit of three; its rows have ⋮ again, with «Убрать с главной», whose message has
 * «Вернуть»; a long press lifts a row to be put elsewhere, and says nothing; the type of a profile is an icon TalkBack
 * hears in words; and the dots stand in the middle between the row's end and what stands before them.
 */
@RunWith(AndroidJUnit4::class)
class HomeListTest {
    companion object {
        @JvmStatic
        @BeforeClass
        fun noSystemPromptsOverTheApp() = ShellTestKit.noSystemPromptsOverTheApp()

        private const val SLOT = 9
        private val NAMES = listOf("Бета", "Гамма", "Дельта", "Эпсилон")
    }

    @get:Rule
    val compose = createEmptyComposeRule()

    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val store by lazy { SettingsStore(context) }
    private val density get() = context.resources.displayMetrics.density
    private lateinit var layoutBefore: HomeLayout
    private lateinit var sortBefore: ProfileSort
    private lateinit var orderBefore: List<Int>
    private var others = emptyList<Int>()

    private fun link(host: String) = "csqtt://connect?v=2&host=$host.example.net&peer=46000&password=pw&hashes=${"E".repeat(20)}"
    private fun shown(text: String): Boolean = compose.onAllNodes(hasText(text, substring = true)).fetchSemanticsNodes().isNotEmpty()
    private fun last(text: String): SemanticsNodeInteraction = compose.onAllNodes(hasText(text, substring = true)).onLast()
    private fun rows(name: String) = compose.onAllNodes(hasText(name, substring = true) and hasClickAction())
    private fun row(name: String): SemanticsNodeInteraction = rows(name).onLast()
    private fun menuOf(name: String): SemanticsNodeInteraction = compose.onAllNodes(hasContentDescription("Действия: $name")).onLast()
    private fun entry(profile: Int) = runBlocking { store.profileEntries.first() }.first { it.index == profile }
    private fun order() = runBlocking { store.profileOrder.first() }

    @Before
    fun fiveProfilesOnTheMainScreen() = runBlocking {
        layoutBefore = store.homeLayout.first()
        sortBefore = store.profileSort.first()
        orderBefore = store.profileOrder.first()
        store.saveHomeLayout(HomeLayout.List)
        (context.applicationContext as CsqttApplication).owners.messages.let { messages ->
            messages.current.value?.let { messages.dismiss(it.id) }
        }
        store.clearProfile(SLOT)
        store.pickConnection(SLOT)
        store.importLink(link("alpha"), target = SLOT, name = "Альфа")
        others = listOf("beta", "gamma", "delta", "epsilon").zip(NAMES).map { (host, name) -> store.importLink(link(host), target = null, name = name)!!.first }
        // the five of them first, whatever other profiles the device holds
        store.saveProfileMove(listOf(SLOT) + others)
    }

    @After
    fun restore(): Unit = runBlocking {
        store.pickConnection(0)
        (listOf(SLOT) + others).forEach { store.deleteProfile(it) }
        store.saveProfileMove(orderBefore)
        store.saveProfileSort(sortBefore)
        store.saveHomeLayout(layoutBefore)
    }

    @Test
    fun everyProfileOnTheMainScreenIsThereAndARowsMenuTakesOneOffWithTheWayBack() {
        ActivityScenario.launch(MainActivity::class.java).use {
            compose.waitUntil(10_000) { shown("Альфа") }
            // five rows, not three
            for (name in listOf("Альфа") + NAMES) assertTrue("«$name» is not on the main screen", rows(name).fetchSemanticsNodes().isNotEmpty())
            // the type is an icon, and TalkBack hears it in words
            assertTrue(compose.onAllNodes(hasContentDescription("По ссылке")).fetchSemanticsNodes().isNotEmpty())
            assertFalse("the type is still written out", shown("По ссылке ·"))

            // ⋮ on a row of «Главная»: «Убрать с главной», and the message has «Вернуть»
            val gamma = others[1]
            menuOf("Гамма").performScrollTo().performClick()
            compose.waitUntil(5_000) { shown("Убрать с главной") }
            last("Убрать с главной").performClick()
            compose.waitUntil(5_000) { entry(gamma).hidden && rows("Гамма").fetchSemanticsNodes().isEmpty() }
            compose.waitUntil(5_000) { shown("Убрано с главной") && shown("Вернуть") }
            last("Вернуть").performClick()
            compose.waitUntil(5_000) { !entry(gamma).hidden && rows("Гамма").fetchSemanticsNodes().isNotEmpty() }

            // the connection is always on the main screen: its menu does not offer it
            menuOf("Альфа").performScrollTo().performClick()
            compose.waitUntil(5_000) { shown("Закрепить") }
            assertFalse(shown("Убрать с главной"))
            ShellTestKit.shell("input keyevent 4")
            compose.waitUntil(5_000) { !shown("Закрепить") }
        }
    }

    @Test
    fun aLongPressLiftsARowOfTheMainScreenAndItIsDroppedWhereItIsLetGo() {
        ActivityScenario.launch(MainActivity::class.java).use {
            compose.waitUntil(10_000) { shown("Эпсилон") }
            val (delta, epsilon) = others[2] to others[3]
            assertTrue(order().indexOf(delta) < order().indexOf(epsilon))
            // «Эпсилон» one place up, over «Дельта»
            row("Эпсилон").performScrollTo().performTouchInput {
                down(center)
                advanceEventTime(viewConfiguration.longPressTimeoutMillis + 100)
                moveBy(Offset(0f, -height.toFloat()))
                advanceEventTime(100)
                up()
            }
            compose.waitUntil(5_000) { order().indexOf(epsilon) in 0 until order().indexOf(delta) }
            assertEquals(ProfileSort.Custom, runBlocking { store.profileSort.first() })
            // nothing is said, and nothing was picked
            compose.waitForIdle()
            assertFalse("a move raised a message", shown("Порядок") || shown("Вернуть") || shown("Отменить"))
            assertEquals(SLOT, runBlocking { store.connectionProfile.first() })
        }
    }

    /**
     * The review's F5: the lists by name, two profiles off the main screen. A drag on «Главная» makes the order the
     * user's own — made of every profile as the lists had them, so «Профили» still shows those two in the order it did.
     */
    @Test
    fun aDragOnTheMainScreenKeepsTheRowsThatAreOffItInTheOrderTheyWereShown() {
        // by name «Дыня» comes before «Яблоко»; by slot the other way round
        val (apple, melon) = runBlocking {
            val a = store.importLink(link("apple"), target = null, name = "Яблоко")!!.first
            val m = store.importLink(link("melon"), target = null, name = "Дыня")!!.first
            store.setProfileHidden(a, true)
            store.setProfileHidden(m, true)
            store.saveProfileSort(ProfileSort.Name)
            a to m
        }
        try {
            ActivityScenario.launch(MainActivity::class.java).use {
                compose.waitUntil(10_000) { shown("Эпсилон") }
                row("Эпсилон").performScrollTo().performTouchInput {
                    down(center)
                    advanceEventTime(viewConfiguration.longPressTimeoutMillis + 100)
                    moveBy(Offset(0f, -height.toFloat()))
                    advanceEventTime(100)
                    up()
                }
                compose.waitUntil(5_000) { runBlocking { store.profileSort.first() } == ProfileSort.Custom }
                val stored = order()
                assertTrue("the rows that are off the main screen are not in the order they were shown: $stored", stored.indexOf(melon) in 0 until stored.indexOf(apple))
            }
        } finally {
            runBlocking { listOf(apple, melon).forEach { store.deleteProfile(it) } }
        }
    }

    @Test
    fun theDotsStandInTheMiddleBetweenTheRowsEndAndWhatStandsBeforeThem() {
        val beta = others[0]
        runBlocking { store.setProfilePinned(beta, true) }
        ActivityScenario.launch(MainActivity::class.java).use {
            compose.waitUntil(10_000) { shown("Бета") }
            row("Бета").performScrollTo()
            compose.waitForIdle()
            val end = row("Бета").fetchSemanticsNode().boundsInRoot.right
            val dots = compose.onAllNodes(hasTestTag(dotsTag(beta)), useUnmergedTree = true).onLast().fetchSemanticsNode().boundsInRoot
            val pin = compose.onAllNodes(hasContentDescription("Закреплён"), useUnmergedTree = true).onLast().fetchSemanticsNode().boundsInRoot
            val middle = (dots.left + dots.right) / 2
            // the operator, 2026-11-29: «I want the three dots to be in the center between the ping and the end of the
            // line», «20 dp looks good» — the pin stands where the ping will
            assertEquals("the dots are not 20 dp from the row's end", 20 * density, end - middle, 1.5f)
            assertEquals("what stands before the dots does not end 20 dp before them", 20 * density, middle - pin.right, 1.5f)
            // the ⋮'s touch box is 48 dp high and makes the row no higher: 56 dp with a name of one line, as before the
            // rows had a ⋮ (the canvas, F-Home) — every row more on the main screen is that much more to scroll
            assertEquals("a row with a ⋮ is not 56 dp high", 56 * density, row("Бета").fetchSemanticsNode().boundsInRoot.height, 1.5f)
        }
    }
}

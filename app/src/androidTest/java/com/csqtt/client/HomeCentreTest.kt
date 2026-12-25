package com.csqtt.client

import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertIsNotDisplayed
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onLast
import androidx.compose.ui.test.performScrollTo
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.csqtt.client.ui.home.homeAboveProbe
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.AfterClass
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.BeforeClass
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CopyOnWriteArrayList

/**
 * «Главная» as a list stands in the middle of the screen's height (the operator, 2026-11-29: «make the content centered
 * vertically. Now there's too much space underneath the list, and no space above the C button … If the list grows past
 * the screen bottom - it's going to be displayed as it is now»): with a short list the C is as far from the screen's
 * top as the card's end from its bottom; a list longer than the screen starts where it always did; what a connect
 * brings takes its room under the C and the C stays where it is (asked, the operator chose «C stays put») — also a card
 * that does not fit, which goes past the screen's end («C never moves»), and the bar of changes that wait for a
 * reconnect; and the C stands in its place from the first frame, before the store has said which profiles there are.
 */
@RunWith(AndroidJUnit4::class)
class HomeCentreTest {
    companion object {
        @JvmStatic
        @BeforeClass
        fun noSystemPromptsOverTheApp() = ShellTestKit.noSystemPromptsOverTheApp()

        @JvmStatic
        @BeforeClass
        fun aVkAccountOnThePhone() = ShellTestKit.aVkAccountOnThePhone()

        @JvmStatic
        @AfterClass
        fun noTestAccount() = ShellTestKit.noTestAccount()

        private const val SLOT = 9
        private const val ALL = "Все профили и подписки"
        private const val CAUSE = "Все ссылки VK недействительны: добавьте новые"
    }

    @get:Rule
    val compose = createEmptyComposeRule()

    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val store by lazy { SettingsStore(context) }
    private val density get() = context.resources.displayMetrics.density
    private lateinit var layoutBefore: HomeLayout
    private lateinit var sortBefore: ProfileSort
    private lateinit var orderBefore: List<Int>
    private var made = emptyList<Int>()

    private fun link(host: String) = "csqtt://connect?v=2&host=$host.example.net&peer=46000&password=pw&hashes=${"E".repeat(20)}"
    private fun shown(text: String): Boolean = compose.onAllNodes(hasText(text, substring = true)).fetchSemanticsNodes().isNotEmpty()
    private fun footer(): SemanticsNodeInteraction = compose.onAllNodes(hasText(ALL, substring = true) and hasClickAction()).onLast()
    private val button = hasContentDescription("Включить VPN") or hasContentDescription("Отключить VPN")
    private fun bounds(node: SemanticsNodeInteraction): Rect = node.fetchSemanticsNode().boundsInRoot

    /** The C, the screen it scrolls in, and the heading over the profiles' card: where they stand now. */
    private fun c(): Rect = bounds(compose.onNode(button))
    private fun screen(): Rect = bounds(compose.onNode(hasScrollAction()))
    private fun heading(): Rect = bounds(compose.onAllNodes(hasText("Профили")).onLast())

    /** [count] profiles on the main screen, the connection first; every other profile of the device off it for the test. */
    private fun profiles(count: Int) = runBlocking {
        store.clearProfile(SLOT)
        store.pickConnection(SLOT)
        store.importLink(link("alpha"), target = SLOT, name = "Альфа")
        made = listOf(SLOT) + (2..count).map { store.importLink(link("node$it"), target = null, name = "Узел $it")!!.first }
        store.saveProfileMove(made)
    }

    @Before
    fun theListLayout() = runBlocking {
        layoutBefore = store.homeLayout.first()
        sortBefore = store.profileSort.first()
        orderBefore = store.profileOrder.first()
        store.saveHomeLayout(HomeLayout.List)
        (context.applicationContext as CsqttApplication).owners.messages.let { messages ->
            messages.current.value?.let { messages.dismiss(it.id) }
        }
        ShellTestKit.tunnelOff()
    }

    @After
    fun restore(): Unit = runBlocking {
        homeAboveProbe = null
        ShellTestKit.tunnelOff()
        TunnelManager.targetWorkers.value = 0
        TunnelManager.failure.value = null
        store.pickConnection(0)
        made.forEach { store.deleteProfile(it) }
        store.saveProfileMove(orderBefore)
        store.saveProfileSort(sortBefore)
        store.saveHomeLayout(layoutBefore)
    }

    @Test
    fun aShortListStandsInTheMiddleOfTheScreen() {
        profiles(3)
        ActivityScenario.launch(MainActivity::class.java).use {
            compose.waitUntil(10_000) { shown("Узел 3") && shown(ALL) }
            compose.waitForIdle()
            // a profile that is ready: the hint stands in the time's place, as at any rest
            assertTrue(shown("Нажмите С, чтобы подключиться"))
            val above = c().top - screen().top
            val under = screen().bottom - bounds(footer()).bottom
            // before this the C stood 30 dp under the screen's top and all the room left was under the card
            assertTrue("the list is not short enough for the test: $above above the C", above > 60 * density)
            assertEquals("the C is not as far from the top as the card's end from the bottom", above, under, 2 * density)
        }
    }

    @Test
    fun aListLongerThanTheScreenStartsWhereItAlwaysDid() {
        profiles(14)
        ActivityScenario.launch(MainActivity::class.java).use {
            compose.waitUntil(10_000) { shown("Узел 2") }
            compose.waitForIdle()
            assertEquals("the C is not 30 dp under the screen's top", 30 * density, c().top - screen().top, 1.5f)
            // and its end is below the screen's: it is scrolled to
            footer().assertIsNotDisplayed()
        }
    }

    @Test
    fun whatAConnectBringsTakesItsRoomUnderTheCAndTheCStays() {
        profiles(3)
        ActivityScenario.launch(MainActivity::class.java).use {
            compose.waitUntil(10_000) { shown("Узел 3") && shown(ALL) }
            compose.waitForIdle()
            val rest = c()
            val list = heading().top

            // a start: the time takes the hint's place, what the start is doing and the streams' line open under that
            TunnelManager.targetWorkers.value = 10
            TunnelManager.running.value = true
            TunnelManager.starting.value = true
            compose.waitUntil(5_000) { shown("Потоки") && heading().top - list > 10 * density }
            compose.waitForIdle()
            assertEquals("the C moved when the streams' line came", rest.top, c().top, 1f)
            assertEquals(rest.bottom, c().bottom, 1f)

            // off again: the line closes, the list is back where it was, and the C never moved
            ShellTestKit.tunnelOff()
            TunnelManager.targetWorkers.value = 0
            compose.waitUntil(15_000) { !shown("Потоки") && kotlin.math.abs(heading().top - list) < 1f }
            // through the short wait after a stop the C is named by the stop it ends: until a tap connects again
            compose.waitUntil(15_000) { compose.onAllNodes(button).fetchSemanticsNodes().isNotEmpty() }
            compose.waitForIdle()
            assertEquals("the C moved when the line went", rest.top, c().top, 1f)
        }
    }

    @Test
    fun theCStandsInItsPlaceFromTheFirstFrame() {
        profiles(3)
        // drawn once: the card's height is kept beside the theme
        ActivityScenario.launch(MainActivity::class.java).use {
            compose.waitUntil(10_000) { shown("Узел 3") && shown(ALL) }
            compose.waitForIdle()
        }
        // every room the layout started with, from its first placement — which is made before the store has answered
        val seen = CopyOnWriteArrayList<Int>()
        homeAboveProbe = { seen += it }
        ActivityScenario.launch(MainActivity::class.java).use {
            compose.waitUntil(10_000) { shown("Узел 3") && shown(ALL) }
            compose.waitForIdle()
            assertTrue("the layout was never placed", seen.isNotEmpty())
            assertTrue("the list does not stand in the middle: ${seen.last()}", seen.last() > 30 * density)
            assertEquals("the C stood elsewhere on the first frames: $seen", listOf(seen.last()), seen.distinct())
        }
    }

    /**
     * The operator, 2026-11-29, shown what a card that does not fit under the list would do: «C never moves». The C
     * keeps its place, and what does not fit goes past the screen's end, to be scrolled to — as before the list stood
     * in the middle.
     */
    @Test
    fun aCardThatDoesNotFitLeavesTheCWhereItIsAndIsScrolledTo() {
        profiles(4)
        ActivityScenario.launch(MainActivity::class.java).use {
            compose.waitUntil(10_000) { shown("Узел 4") && shown(ALL) }
            compose.waitForIdle()
            val rest = c()
            // a run that ended by itself: its cause, a card under the state — higher than the room under the list
            TunnelManager.failure.value = CAUSE
            compose.waitUntil(5_000) { shown(CAUSE) }
            compose.waitForIdle()
            assertEquals("the C moved when a card came", rest.top, c().top, 1f)
            // a card of its own, and not a line under the state as well
            assertEquals("the cause is said twice", 1, compose.onAllNodes(hasText(CAUSE, substring = true)).fetchSemanticsNodes().size)
            // the list's end is past the screen's: the screen scrolls to it, and the C goes up with the scroll
            footer().performScrollTo()
            compose.waitForIdle()
            assertTrue("the card fits under the list: the test proves nothing", c().top < rest.top - 1f)
            // the card gone, everything is where it was
            TunnelManager.failure.value = null
            compose.waitUntil(5_000) { !shown(CAUSE) && kotlin.math.abs(c().top - rest.top) <= 1f }
        }
    }

    /**
     * The bar of changes that wait for a reconnect stands over the tab bar and takes its height from the page: the C's
     * place is worked out from the page without it, so the bar's coming moves the C by nothing.
     */
    @Test
    fun theBarOfWaitingChangesLeavesTheCWhereItIs() {
        profiles(3)
        ActivityScenario.launch(MainActivity::class.java).use {
            compose.waitUntil(10_000) { shown("Узел 3") && shown(ALL) }
            compose.waitForIdle()
            val rest = c()
            val page = screen().height
            // the tunnel on for the connection, and a setting of it changed since
            ShellTestKit.tunnelOn(SLOT)
            runBlocking { SettingsStore(context, ProfileScope.Fixed(SLOT)).saveTurnTransport(CsqttConstants.Tunnel.TURN_TRANSPORT_TCP_TLS) }
            compose.waitUntil(8_000) { shown(ShellTestKit.BAR) }
            compose.waitForIdle()
            assertTrue("the bar took nothing from the page: the test proves nothing", screen().height < page - 10 * density)
            assertEquals("the C moved when the bar came", rest.top, c().top, 1f)
        }
    }
}

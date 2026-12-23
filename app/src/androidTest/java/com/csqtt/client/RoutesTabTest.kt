package com.csqtt.client

import androidx.activity.BackEventCompat
import androidx.activity.findViewTreeOnBackPressedDispatcherOwner
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isHeading
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performImeAction
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeDown
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.csqtt.client.ui.routes.AppItem
import com.csqtt.client.ui.routes.InstalledApps
import kotlin.math.abs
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
 * P3 B5a: «Маршруты» on a device. «Ручной DNS» is stored when it is left and refuses at the field what it cannot use;
 * a field stored by leaving the tab keeps both of B3's rules — its draft stands only over the value it was typed over
 * ([draftStands]) and is written once ([draftLeft]); «Локальная сеть напрямую» and «Список RU доменов» are on when not
 * held, and a stored «off» stays.
 */
@RunWith(AndroidJUnit4::class)
class RoutesTabTest {
    companion object {
        @JvmStatic
        @BeforeClass
        fun noSystemPromptsOverTheApp() = ShellTestKit.noSystemPromptsOverTheApp()

        private const val SLOT = 18
        private const val FIELD = "Адреса"
        private const val REFUSED = "Укажите 1–2 адреса IPv4"
    }

    @get:Rule
    val compose = createEmptyComposeRule()

    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val store by lazy { SettingsStore(context) }
    private val slot by lazy { SettingsStore(context, ProfileScope.Fixed(SLOT)) }

    @Before
    fun anOwnServerProfile() = runBlocking {
        store.clearProfile(SLOT)
        store.pickConnection(SLOT)
        store.saveCsqttLinkMode(false)
        slot.saveFormAddress("203.0.113.1", null, store.profileEpoch.first())
    }

    @After
    fun restore() {
        runBlocking {
            store.pickConnection(0)
            store.deleteProfile(SLOT)
        }
    }

    private fun shown(text: String): Boolean = compose.onAllNodes(hasText(text)).fetchSemanticsNodes().isNotEmpty()
    private fun field() = compose.onNode(hasSetTextAction() and hasText(FIELD))
    private fun typed(): String? = compose.onAllNodes(hasSetTextAction() and hasText(FIELD))
        .fetchSemanticsNodes().firstOrNull()?.config?.getOrNull(SemanticsProperties.EditableText)?.text
    private fun dns() = runBlocking { slot.dnsOverride.first() }

    private fun openRoutes() {
        compose.waitUntil(10_000) { shown("Маршруты") }
        compose.onAllNodes(hasText("Маршруты"))[0].performClick()
        compose.waitUntil(10_000) { shown("Локальная сеть напрямую") }
    }

    private fun leaveByATabTap() {
        compose.onNodeWithText("Главная").performClick()
        compose.waitForIdle()
    }

    private fun pickManual() {
        compose.onNode(hasContentDescription("DNS")).performClick()
        compose.waitUntil(5_000) { shown("Ручной DNS") }
        compose.onNodeWithText("Ручной DNS").performClick()
        compose.waitUntil(5_000) { compose.onAllNodes(hasSetTextAction() and hasText(FIELD)).fetchSemanticsNodes().isNotEmpty() }
    }

    @Test
    fun theLocalNetworksAndTheRuListAreOnWhenNotHeldAndAStoredOffStays() = runBlocking {
        assertEquals(true, slot.vpnSettings.first().lanBypass)
        assertEquals(true, slot.routingSnapshot.first().templateDomainsEnabled)
        slot.saveLanBypass(false)
        slot.saveTemplateDomainsEnabled(false)
        assertEquals(false, slot.vpnSettings.first().lanBypass)
        assertEquals(false, slot.routesView.first().routing.templateDomainsEnabled)
    }

    @Test
    fun aValueTheFieldCannotUseIsRefusedThereAndNeverStored() {
        ActivityScenario.launch(MainActivity::class.java).use {
            openRoutes()
            pickManual()
            field().performTextReplacement("dns.google")
            field().performImeAction()
            compose.waitUntil(5_000) { shown(REFUSED) }
            assertEquals("", dns())
            // a private resolver is reached directly, so only with the local networks direct (on by default)
            field().performTextReplacement("192.168.1.1")
            field().performImeAction()
            compose.waitUntil(5_000) { dns() == "192.168.1.1" }
            runBlocking { slot.saveLanBypass(false) }
            compose.waitUntil(5_000) { shown("Частный адрес — только с «Локальная сеть напрямую»") }
        }
    }

    /**
     * B3's two rules for a field stored on leaving (plan, «B3 — checked against the code»): left by a tab tap it is
     * written, and its draft does not come back over what another screen stores later — also when that is the very
     * value it was typed over ([draftLeft]); a draft not written (refused) goes once the store holds anything else
     * ([draftStands]). Leaving again writes nothing of the old text back.
     */
    @Test
    fun aFieldLeftByATabTapIsWrittenOnceAndFollowsWhatIsStoredLater() {
        runBlocking { slot.saveDnsOverride("9.9.9.9") }
        ActivityScenario.launch(MainActivity::class.java).use {
            openRoutes()
            compose.waitUntil(5_000) { typed() == "9.9.9.9" }
            field().performTextReplacement("4.4.4.4")
            leaveByATabTap()
            compose.waitUntil(5_000) { dns() == "4.4.4.4" }
            // another screen puts back the value it was typed over
            runBlocking { slot.saveDnsOverride("9.9.9.9") }
            openRoutes()
            compose.waitUntil(5_000) { typed() == "9.9.9.9" }
            leaveByATabTap()
            Thread.sleep(1_000)
            assertEquals("the text left before was written back over the newer value", "9.9.9.9", dns())

            // a draft that was refused, and so never written, goes once the store holds something else
            openRoutes()
            field().performTextReplacement("dns.google")
            field().performImeAction()
            compose.waitUntil(5_000) { shown(REFUSED) }
            runBlocking { slot.saveDnsOverride("1.0.0.1") }
            compose.waitUntil(5_000) { typed() == "1.0.0.1" && !shown(REFUSED) }
            leaveByATabTap()
            Thread.sleep(1_000)
            assertEquals("1.0.0.1", dns())
        }
    }

    @Test
    fun theRuListSaysWhyItDoesNotActWithTheDomainsOnOnlyTheChosen() {
        runBlocking { slot.saveDomainRules(true, "", "white.example") }
        ActivityScenario.launch(MainActivity::class.java).use {
            openRoutes()
            compose.waitUntil(5_000) { shown("не действует при «Только выбранные»") }
            compose.waitUntil(5_000) { shown("Через туннель — только 1") }
        }
    }

    /** On the screen now, not only composed: the row's text inside the window. */
    private fun displayed(text: String): Boolean = runCatching { compose.onNodeWithText(text).assertIsDisplayed() }.isSuccess

    /**
     * «Готовые списки» on top (the operator, 2026-12-10: «have the ready lists item on top so that users don't need to
     * scroll», then «For single selection - keep where they are, so that nothing jumps»; «1: as built»): the row stands
     * above the list, in view however far the list is scrolled; a tick by hand moves no row; a tap on «Готовые списки»
     * ticks the installed apps of the mode's list and the list goes to its start, where they stand with the rest of the
     * choice — before «Сохранить» (or a closing that is not «Отмена») stores them.
     */
    @Test
    fun theReadyListsRowStaysAboveTheListAndWhatItAddsIsShownAtTheHeadBeforeSave() {
        val before = InstalledApps.cached
        // forty plain apps, and two of the direct list's that sort last by name: the list scrolls, and without the move
        // to its head what a tap adds would stay at its far end
        InstalledApps.cached = (1..40).map { AppItem("Приложение %02d".format(it), "com.example.app$it", false) } +
            listOf(AppItem("Ящик Авито", "com.avito.android", false), AppItem("Ящик Госключ", "ru.gosuslugi.goskey", false))
        try {
            ActivityScenario.launch(MainActivity::class.java).use {
                openRoutes()
                compose.onNodeWithText("Приложения").performClick()
                compose.waitUntil(10_000) { shown("Приложение 01") }
                assertTrue("on top: no scroll for it", displayed("Готовые списки"))

                // a tick by hand: the row stays where it is
                val top = compose.onNodeWithText("Приложение 05").fetchSemanticsNode().boundsInRoot.top
                compose.onNodeWithText("Приложение 05").performClick()
                compose.waitUntil(5_000) { shown("Выбрано: 1 · идут напрямую") }
                compose.waitForIdle()
                assertEquals(top, compose.onNodeWithText("Приложение 05").fetchSemanticsNode().boundsInRoot.top)

                // the list scrolled to its end: the row is still there
                compose.onNode(hasScrollToIndexAction()).performScrollToIndex(41)
                compose.waitUntil(5_000) { displayed("Ящик Госключ") }
                assertFalse(displayed("Приложение 01"))
                assertTrue(displayed("Готовые списки"))
                // a phone draws the new order in the frame after the tap, before that frame's layout. The rule's clock lets the
                // layout go first: the list, at its head in the old order, then keeps its first row in view by its key, and what
                // was added stands above it. So the tap and its frame are one step here, as on a phone.
                val tap = compose.onNodeWithText("Готовые списки").fetchSemanticsNode().config[SemanticsActions.OnClick].action
                compose.runOnUiThread {
                    checkNotNull(tap)()
                    Snapshot.sendApplyNotifications()
                    compose.mainClock.advanceTimeByFrame()
                }

                // what it added, ticked, at the head with the rest of the choice, the list at its start — nothing stored yet
                compose.waitUntil(5_000) { shown("Выбрано: 3 · идут напрямую") }
                compose.waitUntil(5_000) { displayed("Ящик Авито") && displayed("Ящик Госключ") && displayed("Приложение 05") }
                compose.onNodeWithText("Ящик Авито").assertIsOn()
                compose.onNodeWithText("Ящик Госключ").assertIsOn()
                assertFalse("the end of the list is out of view", displayed("Приложение 40"))
                assertTrue(runBlocking { slot.routesView.first() }.blackApps.isEmpty())
                compose.onNodeWithText("Сохранить").performClick()
                compose.waitUntil(5_000) { runBlocking { slot.routesView.first() }.blackApps.isNotEmpty() }
                assertEquals(setOf("com.example.app5", "com.avito.android", "ru.gosuslugi.goskey"), runBlocking { slot.routesView.first() }.blackApps)
            }
        } finally {
            InstalledApps.cached = before
        }
    }

    /**
     * The emulator's keyboard shows over a hardware one only when asked to: asked for [block] alone, and put back — the
     * bench is shared (the presets verify's V1).
     */
    private fun withTheScreenKeyboard(block: () -> Unit) {
        val ui = InstrumentationRegistry.getInstrumentation().uiAutomation
        val before = android.os.ParcelFileDescriptor.AutoCloseInputStream(ui.executeShellCommand("settings get secure show_ime_with_hard_keyboard"))
            .use { it.readBytes().decodeToString().trim() }
        ShellTestKit.shell("settings put secure show_ime_with_hard_keyboard 1")
        try {
            block()
        } finally {
            ShellTestKit.shell("settings put secure show_ime_with_hard_keyboard ${before.takeIf { it == "1" } ?: "0"}")
        }
    }

    /**
     * While the keyboard is up «Приложения» keeps the search, the count and the list alone (the presets review's F1; the
     * operator, 2026-12-10: «3: only search + list»): the switch, the mode and «Готовые списки» step aside, and come back
     * when the keyboard's own search key puts it away.
     */
    @Test
    fun whileTheKeyboardIsUpTheAppsSheetKeepsTheSearchAndTheListAlone() = withTheScreenKeyboard {
        ActivityScenario.launch(MainActivity::class.java).use {
            openRoutes()
            compose.onNodeWithText("Приложения").performClick()
            compose.waitUntil(10_000) { shown("Готовые списки") }
            assertTrue(shown("списки ниже не действуют"))
            val search = compose.onNode(hasSetTextAction() and hasText("Название или package name"))
            search.performClick()
            compose.waitUntil(10_000) { !shown("Готовые списки") }
            assertFalse(shown("списки ниже не действуют"))
            assertFalse(shown("Только выбранные"))
            assertTrue(shown("Выбрано: 0 · идут напрямую"))
            compose.onNode(hasSetTextAction()).performImeAction()
            compose.waitUntil(10_000) { shown("Готовые списки") && shown("списки ниже не действуют") }
        }
    }

    /**
     * Back as the operator's phone delivers it while the keyboard is up: to the sheet's own window, as gesture navigation
     * gives it — started, half way, let go. The emulator's keyboard takes the key first (it goes down and the sheet stays),
     * so the key cannot show the sheet's side of it.
     */
    private fun backToTheSheet() {
        val view = (compose.onNode(hasSetTextAction()).fetchSemanticsNode().root as ViewRootForTest).view
        val back = view.findViewTreeOnBackPressedDispatcherOwner()!!.onBackPressedDispatcher
        val main = InstrumentationRegistry.getInstrumentation()
        main.runOnMainSync {
            back.dispatchOnBackStarted(BackEventCompat(0f, 1200f, 0f, BackEventCompat.EDGE_LEFT))
            back.dispatchOnBackProgressed(BackEventCompat(300f, 1200f, 0.5f, BackEventCompat.EDGE_LEFT))
        }
        compose.waitForIdle()
        main.runOnMainSync { back.onBackPressed() }
    }

    /** Where the sheet's heading is drawn: it moves with the sheet, and shrinks with it. */
    private fun heading() = compose.onNode(hasText("Приложения") and isHeading()).fetchSemanticsNode().boundsInWindow

    /**
     * While searching, Back, ✕, a drag down, a pull of the list and the scrim put the search away first (the operator,
     * 2026-12-10: «When I tap back or close or slide down - it goes back to the routing home. It should go back to the
     * normal screen before I clicked on search»): the keyboard goes and the block comes back over the list still filtered
     * by what was typed; the sheet stays where it stood, its size kept, and stores nothing. Out of the search the next Back
     * closes it, storing the choice as any closing but «Отмена» does. (A pull's step taken when the finger lets go, not
     * halfway, is held by the bench's real-time pull, not here: under the test's clock the search never ends mid-swipe.)
     */
    @Test
    fun whileSearchingBackTheCloseButtonADragAndTheScrimPutTheSearchAwayFirst() {
        val before = InstalledApps.cached
        InstalledApps.cached = (1..12).map { AppItem("Приложение %02d".format(it), "com.example.app$it", false) }
        fun stored() = runBlocking { slot.routesView.first() }.blackApps
        fun searched() = compose.onAllNodes(hasSetTextAction()).fetchSemanticsNodes().single()
            .config.getOrNull(SemanticsProperties.EditableText)?.text
        try {
            withTheScreenKeyboard {
                ActivityScenario.launch(MainActivity::class.java).use {
                    openRoutes()
                    compose.onNodeWithText("Приложения").performClick()
                    compose.waitUntil(10_000) { shown("Приложение 01") }
                    // no search: the handle's strip beside the bar is no tap to close (the review's F1 — M3's handle closes
                    // the sheet on a tap, and is as wide as the sheet only while a pull on it takes a step)
                    val dp = InstrumentationRegistry.getInstrumentation().targetContext.resources.displayMetrics.density
                    ShellTestKit.shell("input tap ${(100 * dp).toInt()} ${(heading().top - 12 * dp).toInt()}")
                    Thread.sleep(1500)
                    compose.waitForIdle()
                    assertTrue("a tap beside the handle leaves the sheet open", shown("Сохранить"))
                    // a choice made and not stored yet: what a step out of the search must not store
                    compose.onNodeWithText("Приложение 05").performClick()
                    compose.waitUntil(5_000) { shown("Выбрано: 1 · идут напрямую") }
                    val ways = listOf<Pair<String, () -> Unit>>(
                        "Back" to { backToTheSheet() },
                        "✕" to { compose.onNode(hasContentDescription("Закрыть")).performClick() },
                        "a drag" to {
                            compose.onNode(hasText("Приложения") and isHeading()).performTouchInput { swipeDown(startY = centerY, endY = centerY + 1600f) }
                        },
                        // a slow, long pull of the list past its top
                        "a pull on the list" to {
                            compose.onNode(hasScrollToIndexAction()).performTouchInput { swipeDown(startY = top + 5f, endY = top + 1200f, durationMillis = 900) }
                        },
                        // over the sheet's top, on the screen under it: the scrim
                        "the scrim" to {
                            val top = compose.onNode(hasText("Приложения") and isHeading()).fetchSemanticsNode().boundsInWindow.top
                            ShellTestKit.shell("input tap 540 ${(top / 2).toInt()}")
                        },
                    )
                    // «05» typed by the keyboard, as a user does, and put away by its own search key: the sheet at rest over the
                    // list as it is filtered, where every way must leave it (the review's F2 and F4)
                    compose.onNode(hasSetTextAction()).performClick()
                    compose.waitUntil(10_000) { !shown("Готовые списки") }
                    ShellTestKit.shell("input text 05")
                    compose.waitUntil(5_000) { searched() == "05" }
                    compose.onNode(hasSetTextAction()).performImeAction()
                    compose.waitUntil(10_000) { shown("Готовые списки") }
                    Thread.sleep(1000)
                    compose.waitForIdle()
                    val rest = heading()
                    for ((way, act) in ways) {
                        compose.onNode(hasSetTextAction()).performClick()
                        compose.waitUntil(10_000) { !shown("Готовые списки") }
                        act()
                        compose.waitUntil(10_000) { shown("Готовые списки") }
                        assertTrue("$way: the sheet stays", shown("Сохранить"))
                        assertEquals("$way: the search stays", "05", searched())
                        assertFalse("$way: the list stays filtered", shown("Приложение 01"))
                        assertTrue("$way: nothing stored", stored().isEmpty())
                        val near = { abs(heading().top - rest.top) < 2f && abs(heading().width - rest.width) < 2f }
                        runCatching { compose.waitUntil(5_000) { near() } }
                        assertTrue("$way: the sheet where it was, its size kept: ${heading()} against $rest", near())
                    }
                    // out of the search Back closes the sheet, and the choice is stored by that closing
                    ShellTestKit.shell("input keyevent 4")
                    compose.waitUntil(10_000) { !shown("Готовые списки") && shown("Локальная сеть напрямую") }
                    compose.waitUntil(5_000) { stored().isNotEmpty() }
                    assertEquals(setOf("com.example.app5"), stored())
                }
            }
        } finally {
            InstalledApps.cached = before
        }
    }

    /**
     * «Маршруты» reads ahead what «Приложения» shows first (the operator, 2026-12-10: «apps are loading with a slight
     * delay»): the phone's apps are read while the tab is on screen, before the sheet is opened.
     */
    @Test
    fun theAppsAreReadAheadWhileTheRoutesTabIsOnScreen() {
        val before = InstalledApps.cached
        InstalledApps.cached = null
        try {
            ActivityScenario.launch(MainActivity::class.java).use {
                openRoutes()
                compose.waitUntil(10_000) { InstalledApps.cached != null }
                assertFalse("the sheet is not open", shown("Готовые списки"))
            }
        } finally {
            InstalledApps.cached = before
        }
    }

    /** The review's F6: a pair of the short list typed is that choice, and an emptied field is said, not put back. */
    @Test
    fun aProvidersPairTypedIsThatChoiceAndAnEmptiedFieldIsRefused() {
        ActivityScenario.launch(MainActivity::class.java).use {
            openRoutes()
            pickManual()
            field().performTextReplacement("8.8.8.8, 8.8.4.4")
            field().performImeAction()
            compose.waitUntil(5_000) { dns() == "8.8.8.8,8.8.4.4" }
            compose.waitUntil(5_000) { shown("Google DNS") && compose.onAllNodes(hasSetTextAction() and hasText(FIELD)).fetchSemanticsNodes().isEmpty() }
            runBlocking { slot.saveDnsOverride("9.9.9.9") }
            compose.waitUntil(5_000) { typed() == "9.9.9.9" }
            field().performTextReplacement("")
            field().performImeAction()
            compose.waitUntil(5_000) { shown(REFUSED) }
            assertEquals("9.9.9.9", dns())
        }
    }
}

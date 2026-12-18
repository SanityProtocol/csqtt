package com.csqtt.client

import android.os.SystemClock
import android.view.WindowInsets
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertIsNotDisplayed
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasAnyDescendant
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onLast
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeLeft
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import androidx.compose.ui.test.hasTestTag
import com.csqtt.client.ui.profiles.SUBSCRIPTION_EYE_TAG
import com.csqtt.client.ui.profiles.eyeTag
import com.csqtt.client.ui.profiles.freshTag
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
 * The profiles' rows on a device (the canvas, F-Profiles, F-ProfileActions, F-HomeSwipe), which «Главная» and the sheet
 * share: a tap picks and the sheet closes once the pick is stored (M-97); the eye at a row's left takes the profile off
 * the main screen and puts it back, the connection's eye refuses and says why, and a profile that is picked comes onto
 * the main screen (the operator, 2026-11-29); the swipe shows the row's actions in the row; a rename and its revert;
 * TalkBack's move makes the order the user's own; a long press let go in place picks nothing, and one that is dragged
 * moves the row and says nothing; «Добавить профиль» and the (+) beside «Пинг» leave the sheet open under them; a delete
 * asks first, and its message has «Вернуть»; a profile that came while the sheet stood is brought into sight and marked
 * for a moment.
 */
@RunWith(AndroidJUnit4::class)
class ProfilesSheetTest {
    companion object {
        @JvmStatic
        @BeforeClass
        fun noSystemPromptsOverTheApp() = ShellTestKit.noSystemPromptsOverTheApp()

        private const val SLOT = 9
        private const val SHEET = "Мои профили"
        private const val ALL = "Все профили и подписки"
    }

    @get:Rule
    val compose = createEmptyComposeRule()

    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val store by lazy { SettingsStore(context) }
    private lateinit var layoutBefore: HomeLayout
    private lateinit var sortBefore: ProfileSort
    private lateinit var orderBefore: List<Int>
    private var beta = -1
    private var gamma = -1

    private fun link(host: String) = "csqtt://connect?v=2&host=$host.example.net&peer=46000&password=pw&hashes=${"E".repeat(20)}"
    private fun shown(text: String): Boolean = compose.onAllNodes(hasText(text, substring = true)).fetchSemanticsNodes().isNotEmpty()
    private fun entries() = runBlocking { store.profileEntries.first() }
    private fun entry(profile: Int) = entries().first { it.index == profile }

    /** The node on top: with the sheet open, «Главная»'s own rows are still drawn under it. */
    private fun last(text: String): SemanticsNodeInteraction = compose.onAllNodes(hasText(text, substring = true)).onLast()
    private fun menuOf(name: String): SemanticsNodeInteraction = compose.onAllNodes(hasContentDescription("Действия: $name")).onLast()

    /** The eye of [profile]'s row in the sheet. */
    private fun eye(profile: Int): SemanticsNodeInteraction = compose.onAllNodes(hasTestTag(eyeTag(profile))).onLast()

    /** A profile's row in the sheet: what can be tapped, not a message that names the profile. */
    private fun row(name: String): SemanticsNodeInteraction =
        compose.onAllNodes(hasText(name, substring = true) and hasClickAction()).onLast()

    /**
     * Waits for the sheet's row under [name] after «Переименовать»: its dialog is gone, the row is drawn with the name,
     * and the sheet has come to rest. The dialog's own field holds the name too, and can be tapped: only the row has
     * the menu.
     *
     * The rest is what this test failed on in 3 of its 26 runs in the suite's order on 2026-11-28, never alone (the
     * cause read from the app's own log of four runs that passed): the dialog's field brings up the soft keyboard,
     * which lifts the sheet 312 dp; when the dialog goes the keyboard leaves in the system's time, not by the test's
     * clock, and the sheet comes down with it — in those four runs up to 0.5 s after the row showed its new name, once
     * by way of a second lift, and only 0.12 to 0.22 s before the tap. A tap at a place read before the sheet is down
     * lands that far above its mark: on the row above, the sheet's ✕ or the scrim, each of which closes the sheet.
     */
    private fun awaitRenamedRow(name: String) {
        compose.waitUntil(5_000) {
            !shown("Переименовать профиль") && compose.onAllNodes(hasContentDescription("Действия: $name")).fetchSemanticsNodes().isNotEmpty()
        }
        awaitAtRest(hasContentDescription("Действия: $name"))
    }

    /** No window of the app has the soft keyboard up, and what [matcher] finds has stood in one place for half a second. */
    private fun awaitAtRest(matcher: SemanticsMatcher) {
        var place: Rect? = null
        var since = SystemClock.uptimeMillis()
        compose.waitUntil(10_000) {
            val keyboard = compose.onAllNodes(isRoot()).fetchSemanticsNodes().any { node ->
                (node.root as? ViewRootForTest)?.view?.rootWindowInsets?.isVisible(WindowInsets.Type.ime()) == true
            }
            val now = compose.onAllNodes(matcher).fetchSemanticsNodes().lastOrNull()?.boundsInRoot
            if (keyboard || now != place) { place = now; since = SystemClock.uptimeMillis() }
            now != null && SystemClock.uptimeMillis() - since >= 500
        }
    }

    private fun openSheet() {
        compose.waitUntil(10_000) { shown(ALL) }
        // under every row that is on the main screen: with many of them, below the screen's end
        last(ALL).performScrollTo().performClick()
        compose.waitUntil(5_000) { shown(SHEET) }
    }

    @Before
    fun profiles() = runBlocking {
        layoutBefore = store.homeLayout.first()
        sortBefore = store.profileSort.first()
        orderBefore = store.profileOrder.first()
        store.saveHomeLayout(HomeLayout.List)
        // a message the test before raised is the app's, not its screen's: it would still be shown, and name a profile
        (context.applicationContext as CsqttApplication).owners.messages.let { messages ->
            messages.current.value?.let { messages.dismiss(it.id) }
        }
        store.clearProfile(SLOT)
        store.pickConnection(SLOT)
        store.importLink(link("alpha"), target = SLOT, name = "Альфа")
        beta = store.importLink(link("beta"), target = null, name = "Бета")!!.first
        gamma = store.importLink(link("gamma"), target = null, name = "Гамма")!!.first
    }

    @After
    fun restore() = runBlocking {
        store.pickConnection(0)
        listOf(SLOT, beta, gamma).forEach { store.deleteProfile(it) }
        store.saveProfileMove(orderBefore)
        store.saveProfileSort(sortBefore)
        store.saveHomeLayout(layoutBefore)
    }

    @Test
    fun theRowsPickHideRenameMoveAndDelete() {
        ActivityScenario.launch(MainActivity::class.java).use {
            // a tap picks, and the sheet closes once the pick is stored
            openSheet()
            row("Бета").performClick()
            compose.waitUntil(5_000) { !shown(SHEET) }
            assertEquals(beta, runBlocking { store.connectionProfile.first() })
            // in the list the tinted row says which one is picked: no message names it
            assertFalse(shown("Подключение: Бета"))

            // the eye at a row's left: one tap takes «Гамма» off the main screen, and says nothing; a second puts it back
            openSheet()
            eye(gamma).performClick()
            compose.waitUntil(5_000) { entry(gamma).hidden }
            compose.waitForIdle()
            assertFalse("a tap on the eye raised a message", shown("Вернуть") || shown("Отменить"))
            assertFalse("the group «Скрытые» is back", shown("Скрытые"))
            assertTrue("a profile off the main screen left «Профили»", shown("Гамма"))
            eye(gamma).performClick()
            compose.waitUntil(5_000) { !entry(gamma).hidden }

            // a profile that is off the main screen and is picked comes onto it: the connection is always there
            eye(gamma).performClick()
            compose.waitUntil(5_000) { entry(gamma).hidden }
            row("Гамма").performClick()
            compose.waitUntil(5_000) { !shown(SHEET) }
            compose.waitUntil(5_000) { runBlocking { store.connectionProfile.first() } == gamma && !entry(gamma).hidden }
            openSheet()
            row("Бета").performClick()
            compose.waitUntil(5_000) { !shown(SHEET) && runBlocking { store.connectionProfile.first() } == beta }
            openSheet()

            // the connection's eye does not turn off, and a tap says why
            eye(beta).performClick()
            compose.waitUntil(5_000) { shown("Подключение всегда на главной") }
            assertFalse(entry(beta).hidden)
            // nothing in a row's menu takes it off the main screen here: the eye does that
            menuOf("Гамма").performClick()
            compose.waitUntil(5_000) { shown("Закрепить") }
            assertFalse(shown("Убрать с главной"))
            assertFalse(shown("Скрыть"))
            // the menu is a window of the sheet's: Back goes to it through the system, as a finger's would
            ShellTestKit.shell("input keyevent 4")
            compose.waitUntil(5_000) { !shown("Закрепить") }

            // «Добавить профиль» leaves this sheet open under it (the operator, 2026-11-28: «it should stay open, so that
            // when I add something - I see what I added»): Back from it is back here
            last("Добавить профиль").performClick()
            compose.waitUntil(5_000) { shown("QR-код") }
            ShellTestKit.shell("input keyevent 4")
            compose.waitUntil(5_000) { !shown("QR-код") }
            assertTrue("«Профили» closed when «Добавить профиль» was opened", shown(SHEET))
            // the round (+) beside the sheet's «Пинг» is «Главная»'s own control (csqtt 2.6.1 item 7): the same way in, the
            // sheet left open under it. «Главная»'s (+) is drawn under the sheet with the same name (its bottom button has the
            // words, not this name): there are two, and the one tapped is in the window that says «Мои профили» (the review's F1)
            val plus = hasContentDescription("Добавить профиль")
            assertEquals("«Главная»'s (+) and the sheet's", 2, compose.onAllNodes(plus).fetchSemanticsNodes().size)
            compose.onNode(plus and hasAnyAncestor(hasAnyDescendant(hasText(SHEET)))).performClick()
            compose.waitUntil(5_000) { shown("QR-код") }
            ShellTestKit.shell("input keyevent 4")
            compose.waitUntil(5_000) { !shown("QR-код") }
            assertTrue("«Профили» closed when its (+) was opened", shown(SHEET))

            // a swipe left shows the same actions in the row: rename
            row("Гамма").performTouchInput { swipeLeft() }
            compose.waitUntil(5_000) { compose.onAllNodes(hasContentDescription("Переименовать")).fetchSemanticsNodes().isNotEmpty() }
            compose.onAllNodes(hasContentDescription("Переименовать")).onLast().performClick()
            compose.waitUntil(5_000) { shown("Переименовать профиль") }
            compose.onNode(hasSetTextAction()).performTextReplacement("Дельта")
            last("Сохранить").performClick()
            compose.waitUntil(5_000) { entry(gamma).name == "Дельта" }
            // and the name it came with is one tap away
            awaitRenamedRow("Дельта")
            menuOf("Дельта").performClick()
            compose.waitUntil(5_000) { shown("Переименовать") }
            last("Переименовать").performClick()
            compose.waitUntil(5_000) { shown("Вернуть исходное имя") }
            last("Вернуть исходное имя").performClick()
            last("Сохранить").performClick()
            compose.waitUntil(5_000) { entry(gamma).name == "Гамма" }

            // TalkBack's «Переместить вверх»: the order becomes the user's own, the row one place up in its card
            awaitRenamedRow("Гамма")
            val actions = row("Гамма").fetchSemanticsNode().config.getOrNull(SemanticsActions.CustomActions).orEmpty()
            assertTrue("the row has no move action: ${actions.map { it.label }}", actions.any { it.label == "Переместить вверх" })
            compose.runOnUiThread { actions.first { it.label == "Переместить вверх" }.action() }
            compose.waitUntil(5_000) { runBlocking { store.profileSort.first() } == ProfileSort.Custom }
            compose.waitUntil(5_000) {
                val order = runBlocking { store.profileOrder.first() }
                order.indexOf(gamma) in 0 until order.indexOf(beta)
            }

            // a long press that lifts a row and is let go in place picks nothing: the sheet stays, the open profile too
            row("Альфа").performTouchInput {
                down(center)
                advanceEventTime(viewConfiguration.longPressTimeoutMillis + 100)
                up()
            }
            compose.waitForIdle()
            Thread.sleep(500)
            assertTrue("a long press picked the row", shown(SHEET))
            assertEquals(beta, runBlocking { store.connectionProfile.first() })

            // a long press lifts a row, and it is dropped where it is let go: «Бета» one place up, over «Гамма» again
            row("Бета").performTouchInput {
                down(center)
                advanceEventTime(viewConfiguration.longPressTimeoutMillis + 100)
                moveBy(Offset(0f, -height.toFloat()))
                advanceEventTime(100)
                up()
            }
            compose.waitUntil(5_000) {
                val order = runBlocking { store.profileOrder.first() }
                order.indexOf(beta) in 0 until order.indexOf(gamma)
            }
            // a move says nothing (the operator, 2026-11-28: «I don't think this is useful»)
            compose.waitForIdle()
            assertFalse("a move raised a message", shown("Порядок") || shown("Вернуть") || shown("Отменить"))

            // a delete asks first, and its message has «Вернуть»: the profile comes back whole, where it stood
            val orderWithIt = runBlocking { store.profileOrder.first() }
            menuOf("Альфа").performClick()
            last("Удалить").performClick()
            compose.waitUntil(5_000) { shown("Удалить профиль «Альфа»?") }
            last("Удалить").performClick()
            compose.waitUntil(5_000) { entries().none { it.index == SLOT } }
            compose.waitUntil(5_000) { shown("Профиль «Альфа» удалён") && shown("Вернуть") }
            last("Вернуть").performClick()
            compose.waitUntil(5_000) { entries().any { it.index == SLOT && it.name == "Альфа" } }
            assertEquals(orderWithIt, runBlocking { store.profileOrder.first() })
            assertEquals(link("alpha"), entry(SLOT).link)
        }
    }

    /**
     * P3 B3 (the operator, 2026-11-27): «Одно подключение» has no list, so the icon in its card's corner is the way to
     * another connection — the switch with two or more, which opens the sheet, and «+» with one, which opens «Добавить
     * профиль». A pick made for this layout is named by a short message: the card never names its connection.
     */
    /**
     * The operator, 2026-11-28: «so that when I add something - I see what I added». The sheet stays open under
     * «Добавить профиль», so what was added arrives while it stands: its row is brought into sight — here it is the
     * last of a list longer than the sheet — and is marked, and the mark goes by itself.
     */
    @Test
    fun aProfileThatCameWhileTheSheetStoodIsBroughtIntoSightAndMarked() {
        fun marked(profile: Int) = compose.onAllNodes(hasTestTag(freshTag(profile))).fetchSemanticsNodes().isNotEmpty()
        val fillers = runBlocking { (1..12).map { store.importLink(link("spare$it"), target = null, name = "Запас $it")!!.first } }
        var delta = -1
        try {
            // the user's own order names every row, so a new one stands after them all
            runBlocking { store.saveProfileMove(listOf(SLOT, beta, gamma) + fillers) }
            ActivityScenario.launch(MainActivity::class.java).use {
                openSheet()
                // the list's end is below the sheet's fold: a row added there is out of sight unless it is brought in
                row("Запас 12").assertIsNotDisplayed()
                assertFalse("what the sheet opened with is not marked", (listOf(SLOT, beta, gamma) + fillers).any(::marked))

                delta = runBlocking { store.importLink(link("delta"), target = null, name = "Дельта")!!.first }
                compose.waitUntil(5_000) { marked(delta) }
                compose.waitForIdle()
                row("Дельта").assertIsDisplayed()
                assertFalse("only the new row is marked", (listOf(SLOT, beta, gamma) + fillers).any(::marked))
                // the mark goes by itself, and the row stays where it was brought
                compose.waitUntil(10_000) { !marked(delta) }
                row("Дельта").assertIsDisplayed()
            }
        } finally {
            runBlocking { (fillers + delta).filter { it >= 0 }.forEach { store.deleteProfile(it) } }
        }
    }

    /**
     * A subscription's heading (the review's F1, F2). Its eye works both ways while the connection is one of its nodes —
     * the usual state of a subscription's user: one tap takes the other nodes off the main screen, the next puts them
     * back. And beside a name too long for the row, «Обновить подписку» and «Настройки подписки» keep their whole size:
     * the name gives way, not the only way to the subscription's link, interval and delete.
     */
    @Test
    fun aSubscriptionsEyeWorksBothWaysAndItsButtonsKeepTheirRoom() {
        val url = "https://sub.example.net/c/7f3a9b"
        val title = "Очень длинное название подписки, которое не помещается в строку"
        val nodes = runBlocking {
            val free = (12..31).filter { it !in store.occupiedProfiles.first() }.take(3)
            store.applySubscriptionImport(
                free.mapIndexed { n, slot -> SubscriptionProfileWrite(slot, link("node$n"), 20, "узел-$n", title, url, "uuid-$n") },
            )
            store.recordSubscriptionImport(url, title, allowHttp = true)
            store.pickConnection(free[0])
            free
        }
        val density = context.resources.displayMetrics.density
        try {
            ActivityScenario.launch(MainActivity::class.java).use {
                openSheet()
                val eye = compose.onAllNodes(hasTestTag(SUBSCRIPTION_EYE_TAG)).onLast()
                eye.performScrollTo()
                for (button in listOf("Обновить подписку", "Настройки подписки")) {
                    val node = compose.onAllNodes(hasContentDescription(button)).onLast()
                    node.assertIsDisplayed()
                    assertTrue("«$button» is cut beside a long name", node.fetchSemanticsNode().boundsInRoot.width >= 36 * density - 1)
                }
                // the first tap: every node but the connection leaves the main screen
                eye.performClick()
                compose.waitUntil(5_000) { entry(nodes[1]).hidden && entry(nodes[2]).hidden }
                assertFalse("the connection left the main screen", entry(nodes[0]).hidden)
                // the second: they are back
                eye.performClick()
                compose.waitUntil(5_000) { !entry(nodes[1]).hidden && !entry(nodes[2]).hidden }
            }
        } finally {
            runBlocking {
                store.pickConnection(SLOT)
                store.clearSubscription(url)
            }
        }
    }

    /**
     * The verify's N5: a subscription whose one node is the connection. Its eye has nothing to move: it reads what is
     * so — the node is on the main screen — and a tap says why nothing changes, as the row's own eye does.
     */
    @Test
    fun theEyeOfASubscriptionWhoseOneNodeIsTheConnectionSaysWhyItStays() {
        val url = "https://one.example.net/c/1"
        val node = runBlocking {
            val free = (12..31).first { it !in store.occupiedProfiles.first() }
            store.applySubscriptionImport(listOf(SubscriptionProfileWrite(free, link("solo"), 20, "узел", "Один узел", url, "uuid-solo")))
            store.recordSubscriptionImport(url, "Один узел", allowHttp = true)
            store.pickConnection(free)
            free
        }
        try {
            ActivityScenario.launch(MainActivity::class.java).use {
                openSheet()
                val eye = compose.onAllNodes(hasTestTag(SUBSCRIPTION_EYE_TAG)).onLast()
                eye.performScrollTo().assertIsOn()
                eye.performClick()
                compose.waitUntil(5_000) { shown("Подключение всегда на главной") }
                assertFalse(entry(node).hidden)
            }
        } finally {
            runBlocking {
                store.pickConnection(SLOT)
                store.clearSubscription(url)
            }
        }
    }

    @Test
    fun theCornerControlOfOneConnectionOpensTheSheetAndAPickIsNamed() {
        runBlocking { store.saveHomeLayout(HomeLayout.One) }
        ActivityScenario.launch(MainActivity::class.java).use {
            val switch = hasContentDescription("Выбрать подключение")
            compose.waitUntil(10_000) { compose.onAllNodes(switch).fetchSemanticsNodes().isNotEmpty() }
            assertFalse("the card never names the connection", shown("Альфа"))
            compose.onNode(switch).performClick()
            compose.waitUntil(5_000) { shown(SHEET) }
            row("Бета").performClick()
            compose.waitUntil(5_000) { !shown(SHEET) }
            compose.waitUntil(5_000) { shown("Подключение: Бета") }
            assertEquals(beta, runBlocking { store.activeProfile.first() })

            // with one connection left there is nothing to switch to: the icon is «+», and adds. Whatever else this
            // device's store holds is taken out for the look, and put back after
            val kept = runBlocking { store.exportBackupJson(serverSecrets = true) }
            try {
                runBlocking { entries().filter { it.index != beta }.forEach { store.deleteProfile(it.index) } }
                val add = hasContentDescription("Добавить подключение")
                compose.waitUntil(10_000) { compose.onAllNodes(add).fetchSemanticsNodes().isNotEmpty() }
                assertTrue(compose.onAllNodes(switch).fetchSemanticsNodes().isEmpty())
                compose.onNode(add).performClick()
                // «Добавить профиль» itself, with its ways — «Профили» has a button of that name too
                compose.waitUntil(5_000) { shown("Добавить профиль") && shown("Вручную") && shown("По подписке") }
                assertFalse("«+» opened the list of profiles", shown(SHEET))
            } finally {
                runBlocking { assertTrue(store.restoreBackupJson(kept)) }
            }
        }
    }
}

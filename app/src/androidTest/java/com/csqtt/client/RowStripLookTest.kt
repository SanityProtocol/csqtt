package com.csqtt.client

import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PixelMap
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasStateDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onLast
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeLeft
import androidx.compose.ui.test.swipeRight
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.csqtt.client.ui.design.DarkPalette
import com.csqtt.client.ui.design.LightPalette
import com.csqtt.client.ui.design.Palette
import com.csqtt.client.ui.profiles.dotsTag
import com.csqtt.client.ui.profiles.rowTag
import com.csqtt.client.ui.profiles.stripTag
import kotlin.math.abs
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.fail
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.BeforeClass
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Card p3-list-pick, how a row looks. A swiped row's strip (the operator, 2026-11-29, on sketches: «i like B», «Rounded
 * on the left», and «make sure there's no shadow on the bottom. otherwise it will look a pixel thicker than the rest of
 * the row»): it stands on the row's own ground with its actions on a tray, rounded on the left, 40 dp an action, casts no
 * shadow and changes nothing outside its own row. And in «Профили» opened from «Туннель» the profile shown there is
 * marked in a grey of its own while it is not the connection («A — grey»), which TalkBack hears in words.
 */
@RunWith(AndroidJUnit4::class)
class RowStripLookTest {
    companion object {
        @JvmStatic
        @BeforeClass
        fun noSystemPromptsOverTheApp() = ShellTestKit.noSystemPromptsOverTheApp()

        private const val SLOT = 9
        private const val SHEET = "Мои профили"
        private const val LOOK = "Подключение не изменится"
        private const val ALL = "Все профили и подписки"
        private const val ON_TUNNEL = "Открыт на «Туннеле»"
        private const val IS_CONNECTION = "Подключение"
        private const val RENAME = "Переименовать"
    }

    @get:Rule
    val compose = createEmptyComposeRule()

    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val store by lazy { SettingsStore(context) }
    private val density get() = context.resources.displayMetrics.density
    private lateinit var layoutBefore: HomeLayout
    private lateinit var orderBefore: List<Int>
    private var beta = -1
    private var gamma = -1

    private fun link(host: String) = "csqtt://connect?v=2&host=$host.example.net&peer=46000&password=pw&hashes=${"E".repeat(20)}"
    private fun shown(text: String): Boolean = compose.onAllNodes(hasText(text, substring = true)).fetchSemanticsNodes().isNotEmpty()
    private fun row(name: String): SemanticsNodeInteraction = compose.onAllNodes(hasText(name, substring = true) and hasClickAction()).onLast()
    private fun said(state: String, name: String): Int =
        compose.onAllNodes(hasStateDescription(state) and hasText(name, substring = true)).fetchSemanticsNodes().size
    private fun onScreen() = runBlocking { store.activeProfile.first() }
    /** The node of [tag] on top: a list's row under an open sheet carries the same tag as the sheet's. */
    private fun tagged(tag: String): SemanticsNodeInteraction = compose.onAllNodes(hasTestTag(tag)).onLast()
    private fun bounds(tag: String): Rect = tagged(tag).fetchSemanticsNode().boundsInRoot
    private fun stripOpen(profile: Int) = compose.onAllNodes(hasTestTag(stripTag(profile))).fetchSemanticsNodes().isNotEmpty()

    /** One action's cell, in px: 40 dp, laid out in whole pixels. */
    private val cell: Float get() = Math.round(40 * density).toFloat()
    private val fade: Int get() = Math.round(32 * density)

    /** Clear of the card's own border, which is drawn over a row's ends. */
    private val inset: Int get() = Math.round(4 * density)

    private fun near(a: Color, b: Color, by: Int = 2): Boolean {
        val x = a.toArgb()
        val y = b.toArgb()
        return (0..2).all { abs(((x shr (8 * it)) and 0xFF) - ((y shr (8 * it)) and 0xFF)) <= by }
    }

    /** The theme the app is drawn in, told by a ground only it has. */
    private fun palette(of: Color): Palette = listOf(LightPalette, DarkPalette).first { near(it.surface, of, by = 0) }

    @Before
    fun profiles() = runBlocking {
        layoutBefore = store.homeLayout.first()
        orderBefore = store.profileOrder.first()
        store.saveHomeLayout(HomeLayout.List)
        (context.applicationContext as CsqttApplication).owners.messages.let { messages ->
            messages.current.value?.let { messages.dismiss(it.id) }
        }
        store.clearProfile(SLOT)
        store.pickConnection(SLOT)
        store.importLink(link("alpha"), target = SLOT, name = "Альфа")
        beta = store.importLink(link("beta"), target = null, name = "Бета")!!.first
        gamma = store.importLink(link("gamma"), target = null, name = "Гамма")!!.first
        // the three of them first and in this order, whatever other profiles the device holds
        store.saveProfileMove(listOf(SLOT, beta, gamma))
    }

    @After
    fun restore(): Unit = runBlocking {
        compose.mainClock.autoAdvance = true
        store.pickConnection(0)
        listOf(SLOT, beta, gamma).forEach { store.deleteProfile(it) }
        store.saveProfileMove(orderBefore)
        store.saveHomeLayout(layoutBefore)
    }

    private fun screen(): PixelMap = compose.onAllNodes(isRoot()).onLast().captureToImage().toPixelMap()

    /**
     * Two rows swiped open, one under the other, against the same screen with none: every pixel outside the two rows'
     * own rectangles — from the fade's left edge to the row's end — is the same. So the row above and the row below
     * are untouched, nothing of a strip stands below its row (no shadow), and the name left of the fade is not moved.
     */
    @Test
    fun anOpenStripChangesNothingOutsideItsOwnRowAndCastsNoShadow() {
        ActivityScenario.launch(MainActivity::class.java).use {
            compose.waitUntil(10_000) { shown("Гамма") }
            compose.waitForIdle()
            val closed = screen()
            // a second look at a screen nothing happened on: the comparison below is of the strips alone
            val again = screen()
            for (y in 0 until closed.height) for (x in 0 until closed.width) {
                if (closed[x, y] != again[x, y]) fail("the screen changes by itself at $x,$y: nothing can be compared")
            }

            for (name in listOf("Бета", "Гамма")) {
                row(name).performTouchInput { swipeLeft() }
                compose.waitForIdle()
            }
            assertTrue(stripOpen(beta) && stripOpen(gamma))
            val open = screen()
            val rows = listOf(beta, gamma).map { bounds(rowTag(it)) to bounds(stripTag(it)) }
            for ((row, strip) in rows) {
                assertEquals("the strip is not as wide as its way", 5 * cell, strip.width, 0.5f)
                assertEquals("the strip does not end where the row ends", row.right, strip.right, 0.5f)
                assertEquals("the strip is not as high as its row", row.top, strip.top, 0.5f)
                assertEquals("the strip stands below its row", row.bottom, strip.bottom, 0.5f)
            }
            fun own(x: Int, y: Int) = rows.any { (row, strip) -> y >= row.top && y < row.bottom && x >= strip.left - fade && x < row.right }
            var changed = 0
            for (y in 0 until closed.height) for (x in 0 until closed.width) {
                if (closed[x, y] == open[x, y]) continue
                if (own(x, y)) changed++ else fail("a pixel outside the open rows' own rectangles changed, at $x,$y: ${closed[x, y]} to ${open[x, y]}; rows $rows")
            }
            assertTrue("no strip was drawn", changed > 1000)

            // The strip on the card's own ground, its actions on the tray: square at the row's end, rounded on the
            // left — in the corner the ground shows — and the hairline between the two open rows is still there
            val (betaRow, betaStrip) = rows[0]
            val (gammaRow, gammaStrip) = rows[1]
            val colors = palette(closed[betaRow.right.toInt() - inset, betaRow.center.y.toInt()])
            val tray = colors.tray.compositeOver(colors.surface)
            val mid = betaStrip.center.y.toInt()
            val end = betaStrip.right.toInt() - inset
            assertTrue("the tray does not reach the row's end: ${open[end, mid]}", near(open[end, mid], tray))
            assertTrue("the tray is not at the strip's left edge", near(open[betaStrip.left.toInt() + 1, mid], tray))
            assertTrue("the tray is not as high as the row at its end", near(open[end, betaStrip.top.toInt() + 4], tray))
            assertTrue("the tray is not as high as the row at its end", near(open[end, betaStrip.bottom.toInt() - 5], tray))
            val corner = open[betaStrip.left.toInt() + 1, betaStrip.top.toInt() + 4]
            assertTrue("the tray is not rounded on the left: its corner is $corner", near(corner, colors.surface))
            // between two actions' cells, on the row's first line of pixels
            val seam = open[gammaStrip.left.toInt() + cell.toInt(), gammaRow.top.toInt()]
            assertFalse("the hairline between two open rows is covered by the strip", near(seam, tray, by = 1))

            // shut again, the screen is the one it was: nothing of a strip or of its fade stays
            for (name in listOf("Бета", "Гамма")) {
                row(name).performTouchInput { swipeRight() }
                compose.waitForIdle()
            }
            compose.waitUntil(5_000) { !stripOpen(beta) && !stripOpen(gamma) }
            val shut = screen()
            for (y in 0 until closed.height) for (x in 0 until closed.width) {
                if (closed[x, y] != shut[x, y]) fail("the screen is not as it was once the strips are shut, at $x,$y")
            }
        }
    }

    /**
     * The fade beside the strip is as strong as the strip is far out. On the way back, with a few dp of the strip still
     * in the row, the row's end — the ⋮ there — is as it is with no strip: a fade at its full strength would stand over
     * it until the strip is taken away.
     */
    @Test
    fun onTheWayBackTheFadeDoesNotStandOverTheRowsEnd() {
        ActivityScenario.launch(MainActivity::class.java).use {
            compose.waitUntil(10_000) { shown("Гамма") }
            compose.waitForIdle()
            val dots = compose.onAllNodes(hasTestTag(dotsTag(beta)), useUnmergedTree = true).onLast().fetchSemanticsNode().boundsInRoot.center
            val plain = screen()[dots.x.toInt(), dots.y.toInt()]
            val ground = palette(screen()[bounds(rowTag(beta)).right.toInt() - inset, bounds(rowTag(beta)).center.y.toInt()]).surface
            assertFalse("the point looked at is not on the ⋮: nothing can be told there", near(plain, ground, by = 40))

            row("Бета").performTouchInput { swipeLeft() }
            compose.waitForIdle()
            assertTrue(stripOpen(beta))
            // open, the strip covers the ⋮
            assertFalse(near(screen()[dots.x.toInt(), dots.y.toInt()], plain, by = 12))

            // a tap on the row shuts it; frame by frame, until less of the strip is left than stands between the ⋮ and the row's end
            compose.mainClock.autoAdvance = false
            row("Бета").performTouchInput { click(centerLeft + androidx.compose.ui.geometry.Offset(40 * density, 0f)) }
            var left = Float.MAX_VALUE
            for (frame in 1..60) {
                compose.mainClock.advanceTimeByFrame()
                if (!stripOpen(beta)) break
                left = bounds(rowTag(beta)).right - bounds(stripTag(beta)).left
                if (left < 8 * density) break
            }
            assertTrue("no frame with a little of the strip left: $left px", stripOpen(beta) && left > 0.5f && left < 8 * density)
            val onTheWay = screen()[dots.x.toInt(), dots.y.toInt()]
            compose.mainClock.autoAdvance = true
            assertTrue("with $left px of the strip left the fade stands over the ⋮: $onTheWay, with no strip $plain", near(onTheWay, plain, by = 12))
            compose.waitForIdle()
        }
    }

    /**
     * A row held to be moved is drawn on the raised ground, and its open strip stands on that ground too: on the
     * card's own it was a patch of another colour in the lifted row (the review's F3).
     */
    @Test
    fun aLiftedRowsOpenStripStandsOnTheLiftedRowsGround() {
        ActivityScenario.launch(MainActivity::class.java).use {
            compose.waitUntil(10_000) { shown("Гамма") }
            compose.waitForIdle()
            val colors = palette(screen()[bounds(rowTag(beta)).right.toInt() - inset, bounds(rowTag(beta)).center.y.toInt()])
            row("Бета").performTouchInput { swipeLeft() }
            compose.waitForIdle()
            assertTrue(stripOpen(beta))
            // held, not moved: the row is lifted where it stands
            tagged(rowTag(beta)).performTouchInput {
                down(centerLeft + androidx.compose.ui.geometry.Offset(40 * density, 0f))
                advanceEventTime(viewConfiguration.longPressTimeoutMillis + 100)
                // a pixel's move: the hold's time passes for the app with the next event it is sent
                moveBy(androidx.compose.ui.geometry.Offset(0f, 1f))
            }
            compose.waitForIdle()
            val strip = bounds(stripTag(beta))
            val held = screen()
            // the row's own ground at its start, and the strip's lower left corner — outside the tray's rounding: the strip's ground
            val rowGround = held[bounds(rowTag(beta)).left.toInt() + 2 * inset, strip.top.toInt() + 4]
            val ground = held[strip.left.toInt() + 1, strip.bottom.toInt() - 5]
            tagged(rowTag(beta)).performTouchInput { up() }
            // (the held row's own ground is the raised one under the press's shade: only that it is not the card's is told)
            assertFalse("the row was not lifted: its ground is the card's, $rowGround", near(rowGround, colors.surface, by = 8))
            assertTrue("a lifted row's open strip is not on the raised ground: $ground", near(ground, colors.raised))
        }
    }

    /** A point of a row's ground: above its text, in the middle of its width. */
    private fun groundOf(profile: Int): Color {
        val image = tagged(rowTag(profile)).captureToImage().toPixelMap()
        return image[image.width / 2, 4]
    }

    @Test
    fun theProfileTheTunnelTabShowsIsMarkedInTheListOpenedFromIt() {
        ActivityScenario.launch(MainActivity::class.java).use {
            compose.waitUntil(10_000) { shown("Главная") }
            compose.onNodeWithText("Туннель").performClick()
            compose.waitUntil(5_000) { shown("Дополнительно") }

            // «Туннель» shows the connection: in the list opened from it only the connection is marked
            row("Альфа").performClick()
            compose.waitUntil(5_000) { shown(SHEET) && shown(LOOK) }
            compose.waitForIdle()
            assertEquals(1, said(IS_CONNECTION, "Альфа"))
            assertEquals("a second row is said to be shown", 0, compose.onAllNodes(hasStateDescription(ON_TUNNEL)).fetchSemanticsNodes().size)
            val plain = groundOf(beta)
            val colors = palette(plain)
            assertTrue(near(groundOf(SLOT), colors.accentSoft, by = 0))

            // a tap there shows «Бета» on «Туннель»; opened again, the list marks it too, in its own grey
            row("Бета").performClick()
            compose.waitUntil(5_000) { !shown(SHEET) && onScreen() == beta }
            row("Бета").performClick()
            compose.waitUntil(5_000) { shown(SHEET) && shown(LOOK) }
            compose.waitForIdle()
            assertEquals("TalkBack does not hear which row «Туннель» shows", 1, said(ON_TUNNEL, "Бета"))
            assertEquals(1, said(IS_CONNECTION, "Альфа"))
            assertEquals(0, said(ON_TUNNEL, "Альфа") + said(IS_CONNECTION, "Бета") + said(ON_TUNNEL, "Гамма"))
            assertTrue("the shown profile's row is not the grey: ${groundOf(beta)}", near(groundOf(beta), colors.shown, by = 0))
            assertTrue("the connection lost its own tint", near(groundOf(SLOT), colors.accentSoft, by = 0))
            assertTrue(near(groundOf(gamma), colors.surface, by = 0))

            // its swiped strip stands on that grey, three actions wide: rename, pin, delete
            tagged(rowTag(beta)).performTouchInput { swipeLeft() }
            compose.waitForIdle()
            compose.waitUntil(5_000) { stripOpen(beta) }
            val strip = tagged(stripTag(beta))
            assertEquals(3 * cell, strip.fetchSemanticsNode().boundsInRoot.width, 0.5f)
            val image = strip.captureToImage().toPixelMap()
            assertTrue("the strip's ground is not the row's grey", near(image[1, image.height - 5], colors.shown))
            assertTrue("the tray is not over the row's grey", near(image[image.width - 1 - inset, image.height / 2], colors.tray.compositeOver(colors.shown)))
            ShellTestKit.shell("input keyevent 4")
            compose.waitUntil(5_000) { !shown(SHEET) }
        }
    }

    @Test
    fun theListOpenedFromHomeMarksTheConnectionAloneAndSaysNoStateOfItsOwn() {
        ActivityScenario.launch(MainActivity::class.java).use {
            compose.waitUntil(10_000) { shown("Главная") }
            // «Туннель» looks at «Бета»; the list opened from «Главная» is for picking, and tints the connection alone
            runBlocking { store.saveActiveProfile(beta) }
            compose.waitUntil(5_000) { onScreen() == beta && shown(ALL) }
            compose.onAllNodes(hasText(ALL, substring = true)).onLast().performScrollTo().performClick()
            compose.waitUntil(5_000) { shown(SHEET) }
            compose.waitForIdle()
            assertFalse(shown(LOOK))
            assertEquals(0, compose.onAllNodes(hasStateDescription(ON_TUNNEL)).fetchSemanticsNodes().size)
            assertEquals(0, compose.onAllNodes(hasStateDescription(IS_CONNECTION)).fetchSemanticsNodes().size)
            val colors = palette(groundOf(gamma))
            assertTrue("a row the list does not mark is tinted", near(groundOf(beta), colors.surface, by = 0))
            assertTrue(near(groundOf(SLOT), colors.accentSoft, by = 0))
            // four actions there: «Открыть в «Туннеле»» is one of them
            tagged(rowTag(beta)).performTouchInput { swipeLeft() }
            compose.waitForIdle()
            compose.waitUntil(5_000) { stripOpen(beta) }
            assertEquals(4 * cell, bounds(stripTag(beta)).width, 0.5f)
            assertTrue(compose.onAllNodes(hasContentDescription(RENAME)).fetchSemanticsNodes().isNotEmpty())
            ShellTestKit.shell("input keyevent 4")
            compose.waitUntil(5_000) { !shown(SHEET) }
        }
    }
}

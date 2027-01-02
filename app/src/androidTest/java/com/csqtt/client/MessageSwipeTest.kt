package com.csqtt.client

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipe
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.csqtt.client.ui.components.MessageHost
import com.csqtt.client.ui.components.Sheet
import com.csqtt.client.ui.components.SheetStepBack
import com.csqtt.client.ui.design.CsqTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** A short message is swiped away, left, right, up and down (the operator, 2027-01-02). */
@RunWith(AndroidJUnit4::class)
class MessageSwipeTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    // its clock stands still: a message that goes was swiped, its time was not up
    private val messages = Messages { 0L }
    private val words = hasText("Сообщение")

    private fun show() = compose.setContent {
        CsqTheme("light") { Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { MessageHost(messages) } }
    }

    /** A finger drawn from the middle of [from] by [x] and [y] dp in [ms]. */
    private fun draw(x: Int, y: Int, ms: Long, from: SemanticsMatcher = words) {
        compose.onNode(from).performTouchInput { swipe(center, center + Offset(x.dp.toPx(), y.dp.toPx()), ms) }
        compose.waitForIdle()
    }

    @Test
    fun aMessageGoesWhicheverWayItIsSwiped() {
        show()
        var done = 0
        for (from in listOf(words, hasText("Настроить"))) for ((x, y) in listOf(-120 to 0, 120 to 0, 0 to -120, 0 to 120)) {
            messages.show("Сообщение", "Настроить") { done++ }
            compose.waitForIdle()
            draw(x, y, 200, from)
            assertNull("swiped by $x, $y it stays", messages.current.value)
        }
        assertEquals("a swipe did what the button does", 0, done)
    }

    /** On a sheet, whose own drag down closes it and whose content scrolls, and with a step back inside it, which a pull takes. */
    @Test
    fun theSheetUnderAMessageDoesNotGoAlongWithItsSwipe() {
        var closed = 0
        var stepped = 0
        var step by mutableStateOf(false)
        compose.setContent {
            CsqTheme("light") {
                Sheet({ closed++ }, title = "Лист", messages = messages) {
                    SheetStepBack(step) { stepped++ }
                    repeat(60) { Text("строка $it") }
                }
            }
        }
        for (inside in listOf(false, true)) for (y in listOf(-120, 120)) {
            step = inside
            messages.show("Сообщение", "Настроить") {}
            compose.waitForIdle()
            val line = compose.onNode(hasText("строка 1")).getUnclippedBoundsInRoot()
            draw(0, y, 200)
            assertNull("swiped by $y it stays", messages.current.value)
            assertEquals("the sheet went along by $y", line, compose.onNode(hasText("строка 1")).getUnclippedBoundsInRoot())
            assertEquals("the sheet closed", 0, closed)
            assertEquals("the sheet took a step back", 0, stepped)
        }
    }

    @Test
    fun aMessageDrawnALittleComesBackAndStillDoesWhatItOffers() {
        show()
        var done = 0
        messages.show("Сообщение", "Настроить") { done++ }
        compose.waitForIdle()
        val before = compose.onNode(words).getUnclippedBoundsInRoot()
        draw(30, 0, 1_500)
        assertNotNull("drawn slowly by a little it went", messages.current.value)
        assertEquals("it did not come back", before, compose.onNode(words).getUnclippedBoundsInRoot())
        compose.onNode(hasText("Настроить")).performClick()
        compose.waitForIdle()
        assertEquals(1, done)
        assertNull(messages.current.value)
    }

    /** A finger drawn to the right by 80 dp, then by [back] dp a step the other way for eight steps, and lifted. */
    private fun drawAndTurn(back: Float) {
        messages.show("Сообщение")
        compose.waitForIdle()
        compose.onNode(words).performTouchInput {
            down(center)
            repeat(20) { moveBy(Offset(4.dp.toPx(), 0f), 16) }
            repeat(8) { moveBy(Offset(-back.dp.toPx(), 0f), 16) }
            up()
        }
        compose.waitForIdle()
    }

    @Test
    fun aFingerThatRollsAsItIsLiftedLetsItGoAndOneThatDrawsItBackKeepsIt() {
        show()
        drawAndTurn(back = 0.4f)
        assertNull("it came back though it was drawn far", messages.current.value)
        drawAndTurn(back = 4f)
        assertNotNull("drawn back it went", messages.current.value)
    }

    /** The system's back gesture begins at the screen's edge, where a message does: it takes the touch over after the first moves. */
    @Test
    fun aTouchTheSystemTakesOverLeavesTheMessage() {
        show()
        messages.show("Сообщение", "Отменить") {}
        compose.waitForIdle()
        val before = compose.onNode(words).getUnclippedBoundsInRoot()
        compose.onNode(words).performTouchInput {
            down(center)
            repeat(5) { moveBy(Offset(16.dp.toPx(), 0f), 16) }
            cancel()
        }
        compose.waitForIdle()
        assertNotNull("it went with a gesture that was not its own", messages.current.value)
        assertEquals("it did not come back", before, compose.onNode(words).getUnclippedBoundsInRoot())
    }

    @Test
    fun aQuickFlickOfThreeMovesSendsItAway() {
        show()
        messages.show("Сообщение")
        compose.waitForIdle()
        compose.onNode(words).performTouchInput {
            down(center)
            repeat(3) { moveBy(Offset(15.dp.toPx(), 0f), 16) }
            up()
        }
        compose.waitForIdle()
        assertNull("a flick left it", messages.current.value)
    }

    @Test
    fun aScreenReaderCanSendItAway() {
        show()
        messages.show("Сообщение")
        compose.waitForIdle()
        // on the node that has the words: that is where a screen reader stops
        compose.onNode(words and SemanticsMatcher.keyIsDefined(SemanticsActions.Dismiss)).performSemanticsAction(SemanticsActions.Dismiss)
        compose.waitForIdle()
        assertNull(messages.current.value)
    }
}

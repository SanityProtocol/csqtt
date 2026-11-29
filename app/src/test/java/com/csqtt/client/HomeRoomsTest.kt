package com.csqtt.client

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Where «Главная» as a list stands in the screen's height ([HomeRooms]; the operator, 2026-11-29: «make the content
 * centered vertically … If the list grows past the screen bottom - it's going to be displayed as it is now», and of
 * what comes under the C: «C stays put», «C never moves»). The numbers are a screen of 1600 with the layout's own least
 * rooms, 80 above the C and 40 under the card: [LEAD] is half of what the first has over the second.
 */
class HomeRoomsTest {
    private companion object {
        const val SCREEN = 1600
        const val ABOVE = 80
        const val UNDER = 40
        const val LEAD = (ABOVE - UNDER) / 2
    }

    /** What is there at rest: [core] from the C's top to the card's end, with the two least rooms around it. */
    private fun rest(core: Int) = ABOVE + core + UNDER

    /** The room above the C and the room under the card's end, as the eye has them, with [comes] more under the C. */
    private fun rooms(core: Int, comes: Int = 0): Pair<Int, Int> {
        val above = HomeRooms.above(SCREEN, rest(core), LEAD)
        return above + ABOVE to SCREEN - above - rest(core) - comes + UNDER
    }

    @Test fun `a short list stands in the middle - as far from the top as from the bottom`() {
        assertEquals(400 to 400, rooms(core = 800))
        assertEquals(700 to 700, rooms(core = 200))
        // an odd pixel goes under the card
        assertEquals(399 to 400, rooms(core = 801))
    }

    @Test fun `a list that fills the screen stands as it always did, and a longer one starts at the top and scrolls`() {
        // room for both least rooms and no more: the C is 80 under the top, the card's end 40 over the bottom
        assertEquals(ABOVE to UNDER, rooms(core = SCREEN - ABOVE - UNDER))
        // the rooms are not made equal by taking from the one above the C: between the two it is as it was
        assertEquals(ABOVE to 60, rooms(core = SCREEN - ABOVE - 60))
        assertEquals(ABOVE to ABOVE, rooms(core = SCREEN - 2 * ABOVE))
        // longer than the screen: nothing above but the least room, and what does not fit is scrolled to
        assertEquals(0, HomeRooms.above(SCREEN, rest(2_000), LEAD))
        assertEquals(0, HomeRooms.above(SCREEN, rest(SCREEN), LEAD))
    }

    @Test fun `nothing that comes under the C moves it - what does not fit goes past the screen's end`() {
        // the rule is not told what comes: a line, a card, a card higher than the room under the list. The room under
        // the card pays, and below zero the list's end is past the screen's — scrolled to, as before the list stood in
        // the middle (the operator, 2026-11-29, shown what a card that does not fit would do: «C never moves»)
        val still = rooms(core = 800).first
        for (comes in listOf(60, 320, 360, 361, 560, 900)) {
            val now = rooms(core = 800, comes = comes)
            assertEquals("$comes", still, now.first)
            assertEquals("$comes", 400 - comes, now.second)
        }
    }

    @Test fun `the page's whole height decides, also while a bar over the tab bar takes some of it`() {
        // the layout hands the rule the height the page has with no bar ([FullHeight] in HomeList): with it or without
        // it the room above is one number
        val whole = HomeRooms.above(SCREEN, rest(800), LEAD)
        assertEquals(320, whole)
        assertEquals("a page 160 shorter would stand 80 higher: that is what the bar must not do", 240, HomeRooms.above(SCREEN - 160, rest(800), LEAD))
    }

    @Test fun `with a card that stands over the C, the rest begins at the card - and stands in the middle with it`() {
        // «уведомления выключены»: the card is the first thing of the rest and has no least room over it, so the lead
        // is half of nothing less the least room under the profiles' card (the verify's N6: it stood 15 dp too high)
        val card = 120
        val above = HomeRooms.above(SCREEN, card + 800 + UNDER, lead = -UNDER / 2)
        val under = SCREEN - above - (card + 800 + UNDER) + UNDER
        assertEquals("the card's top is as far from the screen's top as the list's end from its bottom", above, under)
    }
}

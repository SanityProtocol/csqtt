package com.csqtt.client

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Where «Главная» as a list stands in the screen's height ([HomeRooms]; the operator, 2026-11-29: «make the content
 * centered vertically … If the list grows past the screen bottom - it's going to be displayed as it is now», and «C
 * stays put» for what a connect brings). The numbers are a screen of 1600 with the layout's own least rooms, 80 above
 * the C and 40 under the card: [LEAD] is half of what the first has over the second.
 */
class HomeRoomsTest {
    private companion object {
        const val SCREEN = 1600
        const val ABOVE = 80
        const val UNDER = 40
        const val LEAD = (ABOVE - UNDER) / 2
    }

    /** What is always there: [core] from the C's top to the card's end, with the two least rooms around it. */
    private fun always(core: Int) = ABOVE + core + UNDER

    /** The room above the C and the room under the card's end, as the eye has them. */
    private fun rooms(core: Int, comes: Int = 0): Pair<Int, Int> {
        val above = HomeRooms.above(SCREEN, always(core), comes, LEAD)
        return above + ABOVE to SCREEN - above - always(core) - comes + UNDER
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
        assertEquals(0, HomeRooms.above(SCREEN, always(2_000), comes = 0, lead = LEAD))
        assertEquals(0, HomeRooms.above(SCREEN, always(SCREEN), comes = 300, lead = LEAD))
    }

    @Test fun `what comes during a connect takes its room under the C and moves the C by nothing`() {
        val rest = rooms(core = 800)
        // the streams' line, a card with it, a higher card: the C is where it was, the room under the card pays
        for (comes in listOf(60, 120, 320)) {
            val now = rooms(core = 800, comes = comes)
            assertEquals("$comes", rest.first, now.first)
            assertEquals("$comes", rest.second - comes, now.second)
        }
    }

    @Test fun `a line of the rest that is not drawn leaves the C where it stands with one`() {
        // no hint under the time: on the first frames, and where no tap connects. The room it would take is under the card
        val rest = rooms(core = 800)
        val without = rooms(core = 800, comes = -60)
        assertEquals(rest.first, without.first)
        assertEquals(rest.second + 60, without.second)
        // and with a list longer than the screen it is at the top all the same
        assertEquals(0, HomeRooms.above(SCREEN, always(2_000), comes = -60, lead = LEAD))
    }

    @Test fun `with no room left under the card the C gives way before anything goes off the screen`() {
        // 360 is all the room there is under the card at rest but its least 40: one pixel more and the C moves up by it
        assertEquals(400 to UNDER, rooms(core = 800, comes = 360))
        assertEquals(399 to UNDER, rooms(core = 800, comes = 361))
        assertEquals(200 to UNDER, rooms(core = 800, comes = 560))
        // until it stands where it always did: from there on the screen scrolls
        assertEquals(ABOVE, rooms(core = 800, comes = 680).first)
        assertEquals(ABOVE, rooms(core = 800, comes = 900).first)
    }
}

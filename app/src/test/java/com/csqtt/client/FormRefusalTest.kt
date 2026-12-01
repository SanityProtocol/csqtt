package com.csqtt.client

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** A refusal over «Туннель»'s form (card p3-list-pick): when a pick's is over, and which line says it. */
class FormRefusalTest {
    @Test
    fun `a pick's refusal is over once its profile is the connection, and no other refusal is`() {
        assertTrue("the profile was picked", FormRefusal.pickIsOver(pick = true, refused = 3, connection = 3))
        assertFalse("another profile is the connection still", FormRefusal.pickIsOver(pick = true, refused = 3, connection = 0))
        assertFalse("the connection is not read yet", FormRefusal.pickIsOver(pick = true, refused = 3, connection = null))
        assertFalse("a start's refusal stays with the connection", FormRefusal.pickIsOver(pick = false, refused = 3, connection = 3))
        assertFalse("nothing is kept", FormRefusal.pickIsOver(pick = true, refused = -1, connection = -1))
    }

    @Test
    fun `the line is the reconnect's under a run on the profile, the pick's while one is kept, else the start's`() {
        assertEquals(RefusalLine.Reconnect, FormRefusal.line(runsHere = true, pickHeld = false))
        assertEquals(RefusalLine.Reconnect, FormRefusal.line(runsHere = true, pickHeld = true))
        assertEquals(RefusalLine.Pick, FormRefusal.line(runsHere = false, pickHeld = true))
        assertEquals(RefusalLine.Start, FormRefusal.line(runsHere = false, pickHeld = false))
    }
}

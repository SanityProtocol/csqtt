package com.csqtt.client

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Card p3-rtcp-idle-like-call (A1): the core hears only what the screen receiver reported. */
class ScreenWordTest {
    @Test
    fun nothingReportedTellsTheCoreNothing() {
        val word = ScreenWord()
        assertNull(word.command())
        assertNull("a core started before the receiver said anything stays off", word.atStart())
    }

    @Test
    fun theLastWordIsRepeatedAndOnlyOnIsNewsToANewCore() {
        val word = ScreenWord()
        word.reported = true
        assertEquals("WAKE", word.command())
        assertEquals("WAKE", word.atStart())
        word.reported = false
        assertEquals("DIM", word.command())
        assertNull(word.atStart())
    }
}

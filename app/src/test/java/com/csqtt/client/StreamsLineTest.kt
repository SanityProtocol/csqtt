package com.csqtt.client

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** «Потоки» is said only while it is news (P3-PLAN §1.3a; the operator, 2026-11-26). */
class StreamsLineTest {
    private val connected = ConnectionState.Connected(10)

    @Test
    fun shownWhileAStreamIsMissing() {
        assertTrue(StreamsLine.shown(ConnectionState.Connecting, false, active = 0, running = 10, fullSince = null, nowMs = 0))
        assertTrue(StreamsLine.shown(ConnectionState.Preparing, false, active = 0, running = 10, fullSince = null, nowMs = 0))
        assertTrue(StreamsLine.shown(connected, false, active = 9, running = 10, fullSince = null, nowMs = 0))
        assertTrue(StreamsLine.shown(ConnectionState.Reconnecting, false, active = 0, running = 10, fullSince = null, nowMs = 0))
        assertEquals(0L, StreamsLine.holdLeft(connected, false, active = 9, running = 10, fullSince = null, nowMs = 5_000))
    }

    @Test
    fun twoSecondsAfterTheLastOneThenGone() {
        val full = StreamsLine.fullSince(previous = null, active = 10, running = 10, nowMs = 1_000)
        assertEquals(1_000L, full)
        assertTrue(StreamsLine.shown(connected, false, 10, 10, full, nowMs = 1_000))
        assertEquals(500L, StreamsLine.holdLeft(connected, false, 10, 10, full, nowMs = 2_500))
        assertFalse(StreamsLine.shown(connected, false, 10, 10, full, nowMs = 3_000))
        assertFalse(StreamsLine.shown(connected, false, 10, 10, full, nowMs = 60_000))
        // the moment is kept while the count stays full: a recreation inside the two seconds shows the rest of them
        assertEquals(1_000L, StreamsLine.fullSince(previous = full, active = 10, running = 10, nowMs = 2_000))
    }

    @Test
    fun backWhenOneIsLost() {
        val lost = StreamsLine.fullSince(previous = 1_000, active = 9, running = 10, nowMs = 90_000)
        assertNull(lost)
        assertTrue(StreamsLine.shown(connected, false, 9, 10, lost, nowMs = 90_000))
        // and two seconds again once it is back
        val again = StreamsLine.fullSince(lost, active = 10, running = 10, nowMs = 95_000)
        assertEquals(95_000L, again)
        assertTrue(StreamsLine.shown(connected, false, 10, 10, again, nowMs = 96_000))
        assertFalse(StreamsLine.shown(connected, false, 10, 10, again, nowMs = 97_000))
    }

    @Test
    fun neverAtRestAndNeverWithoutARun() {
        // a tunnel at rest lost its streams to the phone's sleep: no news (§1.9)
        assertFalse(StreamsLine.shown(ConnectionState.Connected(0), dormant = true, active = 0, running = 10, fullSince = null, nowMs = 0))
        for (state in listOf(
            ConnectionState.Idle, ConnectionState.Failed("x"), ConnectionState.Stopping, ConnectionState.PausedOnWifi, ConnectionState.PausedForWork,
            // no stream can come before the captcha is solved, and the state says so
            ConnectionState.WaitingForNetwork, ConnectionState.CaptchaNeeded,
        )) {
            assertFalse("$state", StreamsLine.shown(state, false, active = 0, running = 10, fullSince = null, nowMs = 0))
        }
        // no count to speak of yet
        assertFalse(StreamsLine.shown(ConnectionState.Preparing, false, active = 0, running = 0, fullSince = null, nowMs = 0))
        assertNull(StreamsLine.fullSince(null, active = 0, running = 0, nowMs = 0))
    }

    @Test
    fun theServersLowerLimitIsTheCount() {
        assertEquals(6, StreamsLine.running(target = 10, serverLimit = 6))
        assertEquals(10, StreamsLine.running(target = 10, serverLimit = null))
        // a limit at or above the profile's own changes nothing
        assertEquals(10, StreamsLine.running(target = 10, serverLimit = 10))
        assertEquals(10, StreamsLine.running(target = 10, serverLimit = 50))
        // six of six is every stream: the hold, then gone
        val running = StreamsLine.running(10, 6)
        val full = StreamsLine.fullSince(null, active = 6, running = running, nowMs = 0)
        assertTrue(StreamsLine.shown(connected, false, 6, running, full, nowMs = 1_999))
        assertFalse(StreamsLine.shown(connected, false, 6, running, full, nowMs = 2_000))
    }

    /**
     * Card p3-dynamic-streams (the build plan's review R7): under «Динамически» the line counts against the quiet 3 while
     * the run is quiet and against the most streams up since the loading began — a grow is never «missing», a stream
     * lost after it is.
     */
    @Test
    fun underDynamicAGrowIsNeverMissingAndALostStreamIs() {
        // a fixed count, or an older core: as before
        assertEquals(20, StreamsLine.running(20, null, busy = null, peak = 0))
        assertEquals(10, StreamsLine.running(20, 10, busy = null, peak = 0))
        // quiet: the quiet 3, or the run's own count when lower
        assertEquals(3, StreamsLine.running(20, null, busy = false, peak = 20))
        assertEquals(3, StreamsLine.running(3, null, busy = false, peak = 0))
        // loading: what was up since it began, between the quiet 3 and the run's own count
        var peak = StreamsLine.peak(previous = 3, previousBusy = false, busy = true, up = 3)
        assertEquals(3, StreamsLine.running(20, null, true, peak))
        for (up in 4..20) {
            peak = StreamsLine.peak(peak, true, true, up)
            val running = StreamsLine.running(20, null, true, peak)
            assertEquals("a grow to $up is not «missing»", up, running)
            assertFalse(StreamsLine.shown(connected, false, active = up, running = running, fullSince = 0L, nowMs = 60_000))
        }
        // one lost after the grow: shown
        peak = StreamsLine.peak(peak, true, true, 19)
        assertEquals(20, StreamsLine.running(20, null, true, peak))
        assertTrue(StreamsLine.shown(connected, false, active = 19, running = 20, fullSince = null, nowMs = 60_000))
        // the server's limit caps it
        assertEquals(10, StreamsLine.running(20, 10, true, 20))
        // the shrink: back to 3, the 20 still up are no news
        peak = StreamsLine.peak(peak, true, false, 20)
        assertEquals(3, StreamsLine.running(20, null, false, peak))
        assertFalse(StreamsLine.shown(connected, false, active = 20, running = 3, fullSince = 0L, nowMs = 60_000))
    }

    /**
     * Card p3-dynamic-old-server-line: the line under a «Динамически» track — «Всегда N — сервер не обновлён» only for a run
     * the core says holds its streams; a run saying neither (one that cannot grow) keeps «Сейчас: N»; nothing of a run
     * that is not this profile's.
     */
    @Test
    fun `a held run says always, a quiet or busy one says now, another profile's nothing`() {
        assertEquals(StreamsLine.DynamicNow.Held, StreamsLine.dynamicNow(here = true, busy = null, held = 20, shown = 19))
        assertEquals(StreamsLine.DynamicNow.Busy, StreamsLine.dynamicNow(here = true, busy = true, held = null, shown = 20))
        assertEquals(StreamsLine.DynamicNow.Quiet, StreamsLine.dynamicNow(here = true, busy = false, held = null, shown = 3))
        assertEquals(
            "a run that cannot grow (one link, 3 × 1): its count alone",
            StreamsLine.DynamicNow.Count, StreamsLine.dynamicNow(here = true, busy = null, held = null, shown = 3),
        )
        assertEquals(StreamsLine.DynamicNow.None, StreamsLine.dynamicNow(here = true, busy = null, held = null, shown = 0))
        assertEquals(StreamsLine.DynamicNow.None, StreamsLine.dynamicNow(here = false, busy = null, held = 20, shown = 20))
    }
}

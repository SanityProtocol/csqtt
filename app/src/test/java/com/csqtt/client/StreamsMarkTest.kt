package com.csqtt.client

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * P3 B3, the canvas's F-TunnelMore: the «Потоки» slider stops at every ten (the operator, 2026-12-01: «make the step
 * by 10, not by 5»), the server's limit is marked on its track (S10's hint), its four zones are counts per hash, and a
 * line under it says how many of the hashes the count reaches.
 */
class StreamsMarkTest {
    @Test
    fun `the stops are «Динамически» and then the tens from ten up to the profile's maximum`() {
        // card p3-dynamic-streams: «Динамически» first (0), then the stops as before it (the operator, 2026-12-10)
        assertEquals(listOf(0, 10, 20, 30, 40, 50, 60, 70), StreamsSlider.stops(70))
        assertEquals(listOf(0, 10, 20, 30, 40, 50, 60, 70, 80, 90, 100), StreamsSlider.stops(100))
        assertEquals("a subscription's node capped at 40", listOf(0, 10, 20, 30, 40), StreamsSlider.stops(40))
        assertEquals("a cap between two stops", listOf(0, 10, 20), StreamsSlider.stops(28))
        assertEquals(listOf(0, 10), StreamsSlider.stops(10))
        assertEquals("never fewer than one ten", listOf(0, 10), StreamsSlider.stops(3))
        // every stop is a count a profile holds, and a start runs, as it is
        for (stop in StreamsSlider.stops(100)) assertEquals(stop, WorkerCountPolicy.normalize(stop))
    }

    @Test
    fun `a value stands where its share of the track is, «Динамически» at its start, a ten's step before the first ten`() {
        assertEquals(0f, StreamsSlider.fraction(0, 70))
        assertEquals(1f / 7, StreamsSlider.fraction(10, 70), 1e-6f)
        assertEquals(1f, StreamsSlider.fraction(70, 70))
        assertEquals(0.5f, StreamsSlider.fraction(50, 100))
        assertEquals("a track of one ten has two places", 1f, StreamsSlider.fraction(10, 10))
        // «Динамически» reaches 20, or the way's top when that is less
        assertEquals(20, StreamsSlider.dynamicReach(70))
        assertEquals(10, StreamsSlider.dynamicReach(10))
    }

    @Test
    fun `a touch lands on the nearest stop`() {
        assertEquals(0, StreamsSlider.valueAt(0f, 70))
        assertEquals(10, StreamsSlider.valueAt(0.1f, 70))
        assertEquals(70, StreamsSlider.valueAt(1f, 70))
        assertEquals(40, StreamsSlider.valueAt(0.55f, 70))
        assertEquals(20, StreamsSlider.valueAt(0.3f, 70))
        assertEquals(0, StreamsSlider.valueAt(-3f, 70))
        assertEquals(100, StreamsSlider.valueAt(7f, 100))
        assertEquals(10, StreamsSlider.valueAt(0.9f, 10))
        for (stop in StreamsSlider.stops(100)) assertEquals(stop, StreamsSlider.valueAt(StreamsSlider.fraction(stop, 100), 100))
    }

    @Test
    fun `the server's limit is marked where it lies, and at the end it lies beyond`() {
        assertNull("the server named none", StreamsSlider.mark(null, 70))
        assertEquals(0.5f, StreamsSlider.mark(50, 100))
        assertEquals("between two stops", 0.25f, StreamsSlider.mark(25, 100))
        assertEquals("fewer than the first ten", 0.03f, StreamsSlider.mark(3, 100)!!, 1e-6f)
        assertEquals("more than this profile runs", 1f, StreamsSlider.mark(100, 70))
    }

    // the operator, 2026-11-27: the count is said per hash, and the slider's zones are counts per hash

    @Test
    fun `the streams go over the hashes in tens, a ten to a hash in turn, the last ten a part of one`() {
        assertEquals(10, StreamsPlan.perHash(total = 10, hashes = 1))
        assertEquals(70, StreamsPlan.perHash(total = 70, hashes = 1))
        assertEquals("three tens over three hashes", 10, StreamsPlan.perHash(total = 30, hashes = 3))
        assertEquals("two tens use two of six hashes", 10, StreamsPlan.perHash(total = 20, hashes = 6))
        assertEquals("the fourth ten is the first hash's second", 20, StreamsPlan.perHash(total = 40, hashes = 3))
        assertEquals("the seventh and eighth tens are the first two hashes' second", 20, StreamsPlan.perHash(total = 80, hashes = 6))
        assertEquals("seven tens over six hashes: the first carries two", 20, StreamsPlan.perHash(total = 70, hashes = 6))
        assertEquals(30, StreamsPlan.perHash(total = 100, hashes = 4))
        assertEquals(40, StreamsPlan.perHash(total = 100, hashes = 3))
        // a count that is no whole ten (none a profile holds: the server's own limit may be one): its last group is a part
        assertEquals(5, StreamsPlan.perHash(total = 5, hashes = 3))
        assertEquals(15, StreamsPlan.perHash(total = 15, hashes = 1))
        assertEquals("ten on the first hash, five on the second", 10, StreamsPlan.perHash(total = 15, hashes = 2))
        assertEquals("the half group is the first hash's third", 25, StreamsPlan.perHash(total = 45, hashes = 2))
        assertEquals("the half group is the second hash's second", 20, StreamsPlan.perHash(total = 35, hashes = 2))
        // however they are dealt, every stream is on some hash and none is counted twice
        for (hashes in 1..6) for (total in StreamsSlider.stops(100)) {
            val most = StreamsPlan.perHash(total, hashes)
            assertTrue("$total over $hashes", most * hashes >= total && most <= total)
        }
    }

    @Test
    fun `a zone is a count on one hash - green to 20, blue to 50, orange to 70, red above`() {
        assertEquals(listOf(20, 50, 70), listOf(StreamsPlan.GREEN_PER_HASH, StreamsPlan.RECOMMENDED_PER_HASH, StreamsPlan.ORANGE_PER_HASH))
        for ((perHash, zone) in listOf(
            5 to StreamZone.Green, 20 to StreamZone.Green, 25 to StreamZone.Blue, 50 to StreamZone.Blue,
            55 to StreamZone.Orange, 70 to StreamZone.Orange, 75 to StreamZone.Red, 100 to StreamZone.Red,
        )) {
            assertEquals("$perHash on a hash", zone, StreamsPlan.zone(perHash))
        }
        // two hashes with twenty each are no worse off than one hash with twenty
        assertEquals(StreamZone.Green, StreamsPlan.zone(total = 20, hashes = 1))
        assertEquals(StreamZone.Green, StreamsPlan.zone(total = 40, hashes = 2))
        assertEquals(StreamZone.Blue, StreamsPlan.zone(total = 45, hashes = 2))
        assertEquals(StreamZone.Blue, StreamsPlan.zone(total = 100, hashes = 2))
        assertEquals(StreamZone.Orange, StreamsPlan.zone(total = 60, hashes = 1))
        assertEquals(StreamZone.Green, StreamsPlan.zone(total = 60, hashes = 3))
        assertEquals(StreamZone.Red, StreamsPlan.zone(total = 75, hashes = 1))
        assertEquals("five hashes and more: the whole line is green", StreamZone.Green, StreamsPlan.zone(total = 100, hashes = 5))
        // the zones only ever rise along the line
        assertTrue(StreamZone.Green < StreamZone.Blue && StreamZone.Blue < StreamZone.Orange && StreamZone.Orange < StreamZone.Red)
    }

    @Test
    fun `on the line a zone ends at its count times the hashes, and never beyond the line`() {
        assertEquals(listOf(20, 50, 70), listOf(20, 50, 70).map { StreamsPlan.totalWithin(it, hashes = 1, maximum = 100) })
        assertEquals(listOf(40, 100, 100), listOf(20, 50, 70).map { StreamsPlan.totalWithin(it, hashes = 2, maximum = 100) })
        assertEquals(listOf(60, 100, 100), listOf(20, 50, 70).map { StreamsPlan.totalWithin(it, hashes = 3, maximum = 100) })
        assertEquals(listOf(80, 100, 100), listOf(20, 50, 70).map { StreamsPlan.totalWithin(it, hashes = 4, maximum = 100) })
        assertEquals(listOf(100, 100, 100), listOf(20, 50, 70).map { StreamsPlan.totalWithin(it, hashes = 5, maximum = 100) })
        assertEquals("«В обход API»: one call, up to its 70", listOf(20, 50, 70), listOf(20, 50, 70).map { StreamsPlan.totalWithin(it, hashes = 1, maximum = 70) })
        assertEquals("a subscription's node capped at 40", listOf(40, 40, 40), listOf(20, 50, 70).map { StreamsPlan.totalWithin(it, hashes = 3, maximum = 40) })
        // the line's zones are the counts' zones: every stop up to a zone's end is in it or below, the next is above
        for (hashes in 1..6) {
            for ((limit, zone) in listOf(20 to StreamZone.Green, 50 to StreamZone.Blue, 70 to StreamZone.Orange)) {
                val end = StreamsPlan.totalWithin(limit, hashes, 100)
                for (total in StreamsSlider.stops(100)) {
                    assertEquals("$total over $hashes, the end of $zone", total <= end, StreamsPlan.zone(total, hashes) <= zone)
                }
            }
        }
    }

    @Test
    fun `«Потоки на хеш» is 1 to 10, orange from 6, and its total counts the six hashes a start uses at most`() {
        // card p3-vk-account-entry, plan §3.6: green to 5, orange from 6 (the colour changes on the 5 stop)
        assertEquals(listOf(false, false, true, true), listOf(1, 5, 6, 10).map(PerHashStreams::orange))
        // the total: the hashes a start uses × the count — a seventh hash carries nothing (the core takes six)
        assertEquals(18, PerHashStreams.total(3, 6))
        assertEquals(6, PerHashStreams.hashes(7))
        assertEquals(6, PerHashStreams.total(1, 9))
        assertEquals(0, PerHashStreams.total(3, 0))
        assertEquals("a count is 1–10 whatever is stored", 10, PerHashStreams.total(12, 1))
        // card p3-dynamic-streams: «Динамически» (0) runs 3 a link, is kept as it is held, and is never orange
        assertEquals(18, PerHashStreams.total(PerHashStreams.DYNAMIC, 6))
        assertEquals(listOf(0, 1, 10, 10), listOf(0, 1, 10, 12).map(PerHashStreams::held))
        assertEquals(listOf(3, 1, 7), listOf(0, 1, 7).map(PerHashStreams::perLink))
        assertEquals(false, PerHashStreams.orange(PerHashStreams.DYNAMIC))
        // the track: «Динамически» at its start, 1 a step after it, 10 at its end, a stop for every count between
        assertEquals(0f, PerHashStreams.fraction(0), 0f)
        assertEquals(0.1f, PerHashStreams.fraction(1), 1e-6f)
        assertEquals(1f, PerHashStreams.fraction(10), 0f)
        assertEquals((0..10).toList(), (0..10).map { PerHashStreams.valueAt(PerHashStreams.fraction(it)) })
        // the green ends on the 5 stop, under the scale's «5», no further (the operator, 2026-12-03)
        assertEquals(PerHashStreams.fraction(5), PerHashStreams.edge(), 0f)
    }
}

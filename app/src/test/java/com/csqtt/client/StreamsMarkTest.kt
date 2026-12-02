package com.csqtt.client

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
    fun `the stops are the tens from ten up to the profile's maximum`() {
        assertEquals(listOf(10, 20, 30, 40, 50, 60, 70), StreamsSlider.stops(70))
        assertEquals(listOf(10, 20, 30, 40, 50, 60, 70, 80, 90, 100), StreamsSlider.stops(100))
        assertEquals("a subscription's node capped at 40", listOf(10, 20, 30, 40), StreamsSlider.stops(40))
        assertEquals("a cap between two stops", listOf(10, 20), StreamsSlider.stops(28))
        assertEquals(listOf(10), StreamsSlider.stops(10))
        assertEquals("never fewer than one stop", listOf(10), StreamsSlider.stops(3))
        // every stop is a count a profile holds, and a start runs, as it is
        for (stop in StreamsSlider.stops(100)) assertEquals(stop, WorkerCountPolicy.normalize(stop))
    }

    @Test
    fun `a value stands where its share of the track is`() {
        assertEquals(0f, StreamsSlider.fraction(10, 70))
        assertEquals(1f, StreamsSlider.fraction(70, 70))
        assertEquals(0.5f, StreamsSlider.fraction(40, 70))
        assertEquals("a track of one stop has one place", 0f, StreamsSlider.fraction(10, 10))
    }

    @Test
    fun `a touch lands on the nearest stop`() {
        assertEquals(10, StreamsSlider.valueAt(0f, 70))
        assertEquals(70, StreamsSlider.valueAt(1f, 70))
        assertEquals(40, StreamsSlider.valueAt(0.5f, 70))
        assertEquals(20, StreamsSlider.valueAt(0.2f, 70))
        assertEquals(10, StreamsSlider.valueAt(-3f, 70))
        assertEquals(100, StreamsSlider.valueAt(7f, 100))
        assertEquals(10, StreamsSlider.valueAt(0.9f, 10))
        for (stop in StreamsSlider.stops(100)) assertEquals(stop, StreamsSlider.valueAt(StreamsSlider.fraction(stop, 100), 100))
    }

    @Test
    fun `the server's limit is marked where it lies, and at the end it lies beyond`() {
        assertNull("the server named none", StreamsSlider.mark(null, 70))
        assertEquals(0.5f, StreamsSlider.mark(40, 70))
        assertEquals("between two stops", 0.25f, StreamsSlider.mark(25, 70))
        assertEquals("fewer than the first stop", 0f, StreamsSlider.mark(3, 70))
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
    fun `the count reaches as many hashes as it has tens, and no more than there are`() {
        // the operator, 2026-12-01: «I have 5 hashes, and when I set connections to 10 I see 10 per hash» — ten streams
        // are one group, on the first hash; the line under the track says «В работе 1 из 5 хешей»
        assertEquals(listOf(1, 3, 5, 5, 5), listOf(10, 30, 50, 70, 100).map { StreamsPlan.inUse(it, hashes = 5) })
        assertEquals(listOf(1, 2, 2), listOf(10, 20, 100).map { StreamsPlan.inUse(it, hashes = 2) })
        assertEquals("«Через API»: a call for every ten, of the six the core takes", listOf(1, 3, 6, 6), listOf(10, 30, 60, 100).map { StreamsPlan.inUse(it, hashes = 6) })
        assertEquals(1, StreamsPlan.inUse(100, hashes = 1))
        // it is the count of hashes that carry a stream, as the streams are dealt (perHash's own order)
        for (hashes in 1..6) for (total in StreamsSlider.stops(100)) {
            val carrying = (0 until hashes).count { hash -> (0 until total / 10).any { group -> group % hashes == hash } }
            assertEquals("$total over $hashes", carrying, StreamsPlan.inUse(total, hashes))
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
    fun `the calls are the hashes in use, the calls the app makes, or the account's one`() {
        assertEquals(3, StreamsPlan.calls(autoVk = false, autoApi = false, manual = 3))
        // the core takes six of the hashes it is handed (rust-client MAX_VK_HASHES): a seventh carries nothing
        assertEquals("no more than the core takes", 6, StreamsPlan.calls(autoVk = false, autoApi = false, manual = 9))
        assertEquals(CsqttConstants.Tunnel.CORE_VK_HASHES, StreamsPlan.calls(autoVk = false, autoApi = false, manual = 7))
        assertEquals("no hash yet: judged as with one", 1, StreamsPlan.calls(autoVk = false, autoApi = false, manual = 0))
        assertEquals("a call for every ten, of which the core takes six", 6, StreamsPlan.calls(autoVk = false, autoApi = true, manual = 0))
        assertEquals("the account's own call", 1, StreamsPlan.calls(autoVk = true, autoApi = false, manual = 2))
        // «N на хеш» is said where there are hashes to say it of
        assertTrue(StreamsPlan.saidPerHash(autoVk = false, autoApi = false, manual = 1))
        assertTrue(StreamsPlan.saidPerHash(autoVk = false, autoApi = true, manual = 0))
        assertFalse(StreamsPlan.saidPerHash(autoVk = false, autoApi = false, manual = 0))
        assertFalse(StreamsPlan.saidPerHash(autoVk = true, autoApi = false, manual = 3))
    }

    /**
     * Card p3-check-icon (the operator, 2026-12-02: «Вариант 1»): in «Через API» the «?» of «Потоки» speaks of the
     * calls the account makes, in place of the paragraph on hashes. Its numbers are the model's: a call for every
     * ten streams, six calls at most in the count, so ten on a call up to 60 streams and twenty from 70.
     */
    @Test
    fun `what the help of the count says of the API way's calls is what the pill counts`() {
        val calls = StreamsPlan.calls(autoVk = false, autoApi = true, manual = 0)
        assertEquals("«30 потоков — это три звонка»", 3, VkAutoCallsManager.callCountForWorkers(30))
        assertEquals("«по 10 на звонок»", 10, StreamsPlan.perHash(30, calls))
        assertEquals("«не больше чем в шесть звонков»", 6, calls)
        assertEquals("«от 70 потоков на звонок приходится до 20»", listOf(10, 20, 20), listOf(60, 70, 100).map { StreamsPlan.perHash(it, calls) })
        // the line is green up to the last stop there: the paragraph has nothing to say of its colours
        assertEquals(StreamZone.Green, StreamsPlan.zone(CsqttConstants.Tunnel.MAX_WORKERS, calls))
        val strings = java.io.File("src/main/res/values/strings.xml")
        assertTrue("the test runs from the app module: ${strings.absolutePath}", strings.isFile)
        val text = strings.readText().substringAfter("name=\"info_streams_api\">").substringBefore("</string>")
        for (said in listOf("на каждые 10 потоков", "30 потоков — это три звонка, по 10 на звонок", "в шесть звонков", "от 70 потоков на звонок приходится до 20")) {
            assertTrue("the paragraph says «$said»: $text", said in text)
        }
    }
}

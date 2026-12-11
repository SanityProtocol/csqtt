package com.csqtt.client

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * B5f2 (M-54, F1; the two lists of P3 B6a-2): where a name decides and Android does not give it (no precise location,
 * location off, a start in the background), the Wi-Fi never pauses — above all where «Без паузы в этих сетях» holds the
 * network, as #19 paused on the very network the user excluded. The service's reconcile and both of its guards decide
 * through [wifiPauseAction]; the names come from [WifiNameCache].
 */
class UnknownSsidNeverPausesTest {
    private val except = WifiRules(enabled = true, noPause = setOf("Офис"), unknown = WifiUnknown.Pause)
    private val only = WifiRules(enabled = true, pause = setOf("Дом"), unknown = WifiUnknown.NoPause)
    private val ask = WifiRules(enabled = true, pause = setOf("Дом"), unknown = WifiUnknown.Ask)

    private fun action(rules: WifiRules, name: String?, paused: Boolean = false) =
        wifiPauseAction(rules, onWifi = true, name = name, desiredRunning = true, paused = paused)

    @Test
    fun `an unknown name never pauses where a name decides, and ends a pause in force`() {
        for (rules in listOf(except, only, ask)) {
            assertEquals(rules.toString(), WifiAutoPauseAction.NONE, action(rules, name = null))
            assertEquals(rules.toString(), WifiAutoPauseAction.RESUME, action(rules, name = null, paused = true))
        }
        // a known name decides by its check
        assertEquals(WifiAutoPauseAction.PAUSE, action(except, "Кафе"))
        assertEquals(WifiAutoPauseAction.NONE, action(except, "Офис"))
        assertEquals(WifiAutoPauseAction.PAUSE, action(only, "Дом"))
        assertEquals(WifiAutoPauseAction.RESUME, action(only, "Кафе", paused = true))
        // «Спрашивать» lets an unanswered network through
        assertEquals(WifiAutoPauseAction.NONE, action(ask, "Кафе"))
        assertEquals(WifiAutoPauseAction.PAUSE, action(ask, "Дом"))
    }

    @Test
    fun `«Пауза» with nothing let through needs no name and pauses on any Wi-Fi, off and a stopped run do nothing`() {
        val any = WifiRules(enabled = true, pause = setOf("Дом"), unknown = WifiUnknown.Pause)
        assertEquals(WifiAutoPauseAction.PAUSE, action(any, name = null))
        assertEquals(WifiAutoPauseAction.RESUME, action(any.copy(enabled = false), name = null, paused = true))
        assertEquals(
            WifiAutoPauseAction.NONE,
            wifiPauseAction(any, onWifi = true, name = null, desiredRunning = false, paused = false),
        )
        assertEquals(WifiAutoPauseAction.RESUME, wifiPauseAction(any, onWifi = false, name = null, desiredRunning = true, paused = true))
    }

    @Test
    fun `a network keeps its last readable name through a redacted update, and loses it with the network`() {
        val cache = WifiNameCache<String>()
        cache.seen("net-1", "Дом")
        // Android redacts the next update (the app went to the background, location turned off): the name stays
        cache.seen("net-1", null)
        assertEquals("Дом", cache.current(listOf("net-1")))
        assertEquals(WifiAutoPauseAction.PAUSE, action(only, cache.current(listOf("net-1"))))
        // the network is lost: its name goes with it, and a new network whose name is not given is unknown
        cache.lost("net-1")
        assertNull(cache.current(listOf("net-2")))
        assertEquals(WifiAutoPauseAction.NONE, action(only, cache.current(listOf("net-2"))))
    }

    @Test
    fun `a hand-over keeps the old network's name until it is lost, and a clear drops every name`() {
        val cache = WifiNameCache<String>()
        cache.seen("net-1", "Дом")
        cache.seen("net-2", null)
        assertEquals("Дом", cache.current(listOf("net-1", "net-2")))
        cache.lost("net-1")
        assertNull(cache.current(listOf("net-2")))
        cache.seen("net-2", "Кафе")
        assertEquals("Кафе", cache.current(listOf("net-2")))
        cache.clear()
        assertNull(cache.current(listOf("net-2")))
    }

    @Test
    fun `an unknown name is never asked about`() {
        assertNull(wifiOffer(ask, onWifi = true, name = null))
    }
}

package com.csqtt.client

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The rules of «Раздать VPN» (card p3-share-helper; plan CSQTT-VPN-SHARING §2.4, §9) against a phone and a helper of the test's. */
@OptIn(ExperimentalCoroutinesApi::class)
class ShareEngineTest {
    /** What happened, in order: the network must never go while the hotspot is on. */
    private class Phone(private val scope: TestScope) : ShareWorld {
        val done = mutableListOf<String>()
        override val vpn = MutableStateFlow(true)
        override val helper = MutableStateFlow<Hands?>(null)
        override val network = MutableStateFlow(false)
        override val hotspotOn = MutableStateFlow<Boolean?>(null)
        override val stopWhenIdle = MutableStateFlow(true)
        var next = Hands(this)
        var obstacle: ShareEnd? = null
        var coreAnswers = true
        var networkComes = true
        /** Each network is gone this long after it came; null: it stays. */
        var networkLasts: Long? = null
        val shown = mutableListOf<ShareState>()
        /** When each start and each stop was sent. */
        val starts = mutableListOf<Long>()
        val stops = mutableListOf<Long>()
        val now get() = scope.testScheduler.currentTime
        /** What csqtt keeps past its own death. */
        var kept = false
        var left = false

        override suspend fun bringHelper(): ShareEnd? {
            if (helper.value?.alive?.value == true) return null
            obstacle?.let { return it }
            delay(1_000)
            done += "helper"
            helper.value = next
            return null
        }

        override suspend fun openNetwork(): Boolean {
            done += "network"
            network.value = networkComes
            networkLasts?.let { later(it) { network.value = false } }
            return networkComes
        }

        override suspend fun giveCore(): Boolean {
            done += "core"
            return coreAnswers
        }

        override suspend fun closeNetwork() {
            if (!network.value) return
            assertFalse("the network went while the hotspot was on", helper.value?.let { it.alive.value && it.hotspot.value.on } == true)
            done += "network off"
            network.value = false
        }

        override suspend fun keepMayBeOn(may: Boolean) { kept = may }
        override suspend fun leftOn() = left
        override suspend fun sleepThrough(ms: Long) = delay(ms)
        override fun changed(state: ShareState) { shown += state }

        fun later(ms: Long, action: () -> Unit) { scope.backgroundScope.launch { delay(ms); action() } }
    }

    private class Hands(private val phone: Phone) : ShareHands {
        override val alive = MutableStateFlow(true)
        override val hotspot = MutableStateFlow(HotspotView())
        /** The code each start answers, the last one from then on. */
        var codes = listOf(0)
        var way = ShareWay.Ours
        var stops = true
        val bands = mutableListOf<Boolean>()
        private var changing = false

        override suspend fun start(band24: Boolean): Int {
            if (!alive.value) return -1
            assertTrue("a start before it was written down", phone.kept)
            phone.done += "on"
            phone.starts += phone.now
            val code = codes.first()
            if (codes.size > 1) codes = codes.drop(1)
            bands += band24
            if (code == 0) {
                changing = true
                phone.later(300) {
                    changing = false
                    if (alive.value) hotspot.value = HotspotView(true, 0, way)
                }
            }
            return code
        }

        override suspend fun stop() {
            phone.done += "off"
            phone.stops += phone.now
            if (stops && alive.value) phone.later(300) { hotspot.value = HotspotView() }
        }

        override suspend fun idle() = alive.value && !changing && !hotspot.value.on
        override suspend fun name() = "сеть" to "пароль"
        fun guests(count: Int) { hotspot.value = hotspot.value.copy(devices = count) }
        fun die() { alive.value = false }
    }

    private fun rules(left: Boolean = false, test: suspend TestScope.(ShareEngine, Phone) -> Unit) = runTest {
        val phone = Phone(this).apply { this.left = left; kept = left }
        val engine = ShareEngine(phone)
        backgroundScope.launch { engine.run() }
        runCurrent()
        test(engine, phone)
    }

    private fun TestScope.sharing(engine: ShareEngine, phone: Phone) {
        engine.on()
        advanceTimeBy(3_000)
        assertEquals(ShareState.On(0, "сеть", "пароль"), engine.state.value)
        phone.done.clear()
    }

    private fun TestScope.ends(engine: ShareEngine, why: ShareEnd?, after: Long = 2_000) {
        advanceTimeBy(after)
        assertEquals(ShareState.Off(why), engine.state.value)
        assertFalse(engine.isWanted)
    }

    @Test
    fun theOrderOfAStartAndAStop() = rules { engine, phone ->
        engine.on()
        advanceTimeBy(3_000)
        assertEquals(listOf("helper", "network", "core", "on"), phone.done)
        phone.done.clear()
        engine.off()
        ends(engine, null)
        assertEquals(listOf("off", "network off"), phone.done)
    }

    @Test
    fun aHotspotThatIsOnIsSwitchedOffFirst() = rules { engine, phone ->
        phone.next.hotspot.value = HotspotView(true, 1, ShareWay.Other)
        engine.on()
        advanceTimeBy(3_000)
        assertEquals(listOf("helper", "off", "network", "core", "on"), phone.done)
        assertTrue(engine.state.value is ShareState.On)
    }

    @Test
    fun theVpnStopped() = rules { engine, phone ->
        sharing(engine, phone)
        phone.vpn.value = false
        ends(engine, ShareEnd.VpnOff)
        assertEquals(listOf("off", "network off"), phone.done)
        // and it does not come back with the VPN
        phone.vpn.value = true
        advanceTimeBy(60_000)
        assertEquals(ShareState.Off(ShareEnd.VpnOff), engine.state.value)
    }

    @Test
    fun aTapStartsTheVpnToo() = rules { engine, phone ->
        phone.vpn.value = false
        engine.on()
        advanceTimeBy(20_000)
        assertEquals(ShareState.Starting, engine.state.value)
        phone.vpn.value = true
        advanceTimeBy(3_000)
        assertTrue(engine.state.value is ShareState.On)
        engine.off()
        ends(engine, null)
        phone.vpn.value = false
        engine.on()
        ends(engine, ShareEnd.VpnOff, 31_000)
    }

    @Test
    fun anotherWayOutEndsIt() = rules { engine, phone ->
        sharing(engine, phone)
        phone.next.hotspot.value = HotspotView(true, 2, ShareWay.Other)
        ends(engine, ShareEnd.NotOurs)
        assertEquals(listOf("off", "network off"), phone.done)
    }

    @Test
    fun aWrongWayAtTheStartIsTriedOnceMore() = rules { engine, phone ->
        phone.next.way = ShareWay.Other
        engine.on()
        ends(engine, ShareEnd.NotOurs, 5_000)
        // the second one in a network of its own: the first would be met in the same order again
        assertEquals(listOf("helper", "network", "core", "on", "off", "network off", "network", "core", "on", "off", "network off"), phone.done)
        phone.next.way = ShareWay.Ours
        engine.on()
        advanceTimeBy(3_000)
        assertTrue(engine.state.value is ShareState.On)
    }

    /** Three ways for a start to miss our network: each hotspot is off as soon, and in the same order; only the end's name differs. */
    @Test
    fun aStartThatMissesOurNetwork() {
        fun misses(why: ShareEnd, onFor: Long, trial: Boolean, set: (Phone) -> Unit) = rules { engine, phone ->
            set(phone)
            if (trial) engine.trial() else engine.on()
            advanceTimeBy(30_000)
            assertEquals("$why", listOf("helper") + (1..2).flatMap { listOf("network") + (if (trial) emptyList() else listOf("core")) + listOf("on", "off") }, phone.done.filter { it != "network off" })
            assertEquals("$why", listOf(onFor, onFor), phone.stops.zip(phone.starts) { off, on -> off - on })
            assertFalse("$why", phone.kept)
            assertFalse("$why", phone.network.value)
            assertEquals(ShareState.Off(why), engine.state.value)
        }
        for (trial in listOf(true, false)) {
            misses(ShareEnd.NotOurs, 300, trial) { it.next.way = ShareWay.Other }
            misses(ShareEnd.NoWay, 10_000, trial) { it.next.way = ShareWay.None }
            // the network goes between the start and the hotspot's coming on; the hotspot names it all the same, or another way
            misses(ShareEnd.NetworkLost, 300, trial) { it.networkLasts = 100 }
            misses(ShareEnd.NetworkLost, 300, trial) { phone ->
                phone.next.way = ShareWay.Other
                phone.networkLasts = 100
            }
        }
        // one that went once is made anew
        rules { engine, phone ->
            phone.later(1_100) { phone.network.value = false }
            engine.on()
            advanceTimeBy(5_000)
            assertTrue(engine.state.value is ShareState.On)
        }
    }

    /** Our network is made anew until the phone names it first, before any hotspot, and not for ever. */
    @Test
    fun theNetworkStandsFirst() = runTest {
        suspend fun opened(firstAt: Int, comes: Boolean = true): Triple<Boolean?, Int, Int> {
            var opens = 0
            var closes = 0
            val stands = openStandingFirst(
                now = { testScheduler.currentTime },
                open = { opens++; delay(100); comes },
                first = { opens >= firstAt },
                close = { closes++; delay(100) },
            )
            return Triple(stands, opens, closes)
        }
        assertEquals(Triple(true, 1, 0), opened(1))
        assertEquals(Triple(true, 4, 3), opened(4))
        assertEquals(Triple(null, 1, 0), opened(1, comes = false))
        val began = testScheduler.currentTime
        val (stands, opens, closes) = opened(1_000)
        assertEquals(false, stands)
        assertEquals("the last one is kept", opens - 1, closes)
        assertTrue(testScheduler.currentTime - began in 3_000L..3_200L)
    }

    /** The same three while it is on. */
    @Test
    fun aSharingThatLosesItsWay() {
        fun ended(why: ShareEnd, event: (Phone) -> Unit) = rules { engine, phone ->
            sharing(engine, phone)
            val at = phone.now
            phone.stops.clear()
            event(phone)
            advanceTimeBy(2_000)
            assertEquals("$why", listOf(at), phone.stops)
            assertEquals("$why", "off", phone.done.first())
            assertFalse("$why", phone.kept)
            assertEquals(ShareState.Off(why), engine.state.value)
        }
        ended(ShareEnd.NotOurs) { it.next.hotspot.value = HotspotView(true, 1, ShareWay.Other) }
        ended(ShareEnd.NetworkLost) { it.network.value = false }
        // no way named for a moment is no end: the network stands, and the guests in it
        rules { engine, phone ->
            sharing(engine, phone)
            phone.next.hotspot.value = HotspotView(true, 1, ShareWay.None)
            advanceTimeBy(60_000)
            assertEquals(emptyList<String>(), phone.done)
            assertTrue(phone.network.value)
            assertTrue(engine.state.value is ShareState.On)
        }
    }

    @Test
    fun aHotspotByHandThatMissesOurNetwork() {
        for ((way, why) in listOf(ShareWay.Other to ShareEnd.NotOurs, ShareWay.None to ShareEnd.NoWay)) rules { engine, phone ->
            phone.next.codes = listOf(5)
            engine.on()
            advanceTimeBy(3_000)
            assertEquals(ShareState.ByHand, engine.state.value)
            phone.next.hotspot.value = HotspotView(true, 0, way)
            advanceTimeBy(if (way == ShareWay.None) 12_000 else 2_000)
            assertEquals("network off", phone.done.last())
            assertFalse(phone.next.hotspot.value.on)
            assertEquals(ShareState.Off(why), engine.state.value)
        }
    }

    @Test
    fun theNetworkIsWatchedAndNotTheHotspotsWord() = rules { engine, phone ->
        sharing(engine, phone)
        // Android goes on naming the network that went (seen on the S20)
        phone.network.value = false
        ends(engine, ShareEnd.NetworkLost)
        assertEquals("off", phone.done.first())
    }

    @Test
    fun fiveMinutesWithNobody() = rules { engine, phone ->
        sharing(engine, phone)
        phone.next.guests(1)
        advanceTimeBy(ShareEngine.IDLE_MS * 3)
        assertEquals(ShareState.On(1, "сеть", "пароль"), engine.state.value)
        phone.next.guests(0)
        advanceTimeBy(ShareEngine.IDLE_MS - 1_000)
        // someone looks in: the five minutes begin again
        phone.next.guests(1)
        advanceTimeBy(1_000)
        phone.next.guests(0)
        advanceTimeBy(ShareEngine.IDLE_MS - 1_000)
        assertTrue(engine.state.value is ShareState.On)
        ends(engine, ShareEnd.Idle)
    }

    @Test
    fun fiveMinutesSwitchedOff() = rules { engine, phone ->
        phone.stopWhenIdle.value = false
        sharing(engine, phone)
        advanceTimeBy(ShareEngine.IDLE_MS * 4)
        assertTrue(engine.state.value is ShareState.On)
        phone.stopWhenIdle.value = true
        ends(engine, ShareEnd.Idle, ShareEngine.IDLE_MS + 2_000)
    }

    @Test
    fun theHotspotSwitchedOffOnThePhone() = rules { engine, phone ->
        sharing(engine, phone)
        phone.next.hotspot.value = HotspotView()
        ends(engine, ShareEnd.HotspotOff, 11_000)
        assertEquals("network off", phone.done.last())
    }

    @Test
    fun aDeadHelperLeavesTheNetworkStanding() = rules { engine, phone ->
        sharing(engine, phone)
        phone.next.die()
        advanceTimeBy(60_000)
        assertEquals(ShareState.Lost(past = false), engine.state.value)
        assertTrue(phone.network.value)
        // the user switches the hotspot off, and the phone says so
        phone.hotspotOn.value = true
        advanceTimeBy(1_000)
        assertTrue(phone.network.value)
        phone.hotspotOn.value = false
        advanceTimeBy(9_000)
        assertTrue(phone.network.value)
        advanceTimeBy(2_000)
        assertEquals(ShareState.Off(ShareEnd.HelperGone), engine.state.value)
        assertFalse(phone.network.value)
    }

    @Test
    fun whatIsKeptPastCsqttsDeath() {
        // from the start until the helper says the hotspot is off
        rules { engine, phone ->
            assertFalse(phone.kept)
            sharing(engine, phone)
            assertTrue(phone.kept)
            engine.off()
            advanceTimeBy(100)
            assertTrue(phone.kept)
            ends(engine, null)
            assertFalse(phone.kept)
        }
        // a dead helper: until the phone says so
        rules { engine, phone ->
            sharing(engine, phone)
            phone.next.die()
            advanceTimeBy(1_000)
            assertTrue(phone.kept)
            phone.hotspotOn.value = false
            advanceTimeBy(11_000)
            assertFalse(phone.kept)
        }
    }

    @Test
    fun aHotspotLeftOnByADeadCsqtt() {
        rules(left = true) { engine, phone ->
            assertEquals(ShareState.Lost(past = true), engine.state.value)
            phone.hotspotOn.value = true
            advanceTimeBy(60_000)
            assertEquals(ShareState.Lost(past = true), engine.state.value)
            phone.hotspotOn.value = false
            ends(engine, ShareEnd.HelperGone, 11_000)
            assertFalse(phone.kept)
            assertEquals("nothing is done by itself", emptyList<String>(), phone.done)
        }
        // the user's tap: while no helper comes it stays as it was, then the hotspot goes off and a new one begins
        rules(left = true) { engine, phone ->
            phone.obstacle = ShareEnd.NeedsDebugging
            engine.on()
            advanceTimeBy(3_000)
            assertEquals("and why", ShareState.Lost(past = true, lacks = ShareEnd.NeedsDebugging), engine.state.value)
            assertTrue(phone.kept)
            phone.obstacle = null
            phone.next.hotspot.value = HotspotView(true, 1, ShareWay.Other)
            engine.on()
            advanceTimeBy(4_000)
            assertEquals(listOf("helper", "off", "network", "core", "on"), phone.done)
            assertTrue(engine.state.value is ShareState.On)
        }
    }

    @Test
    fun aNewHelperTakesTheHotspotBack() = rules { engine, phone ->
        sharing(engine, phone)
        phone.next.die()
        advanceTimeBy(1_000)
        phone.next = Hands(phone).apply { hotspot.value = HotspotView(true, 1, ShareWay.Ours) }
        engine.on()
        advanceTimeBy(4_000)
        assertEquals(listOf("helper", "off", "network off", "network", "core", "on"), phone.done)
        assertTrue(engine.state.value is ShareState.On)
    }

    @Test
    fun theHelperDiesAtEachStep() {
        // before a start was sent nothing can be on; after it, it may be
        for (at in listOf(500L, 1_100L, 1_299L)) rules { engine, phone ->
            phone.later(at) { phone.next.die() }
            engine.on()
            advanceTimeBy(20_000)
            assertEquals("at $at", if (phone.done.contains("on")) ShareState.Lost(past = false) else ShareState.Off(ShareEnd.HelperGone), engine.state.value)
            assertEquals("at $at", phone.done.contains("on"), phone.network.value)
        }
        // while it is being stopped
        rules { engine, phone ->
            sharing(engine, phone)
            phone.next.stops = false
            engine.off()
            advanceTimeBy(1_000)
            phone.next.die()
            advanceTimeBy(1_000)
            assertEquals(ShareState.Lost(past = false), engine.state.value)
            assertTrue(phone.network.value)
        }
    }

    @Test
    fun aHotspotThatDoesNotGoOff() = rules { engine, phone ->
        sharing(engine, phone)
        phone.next.stops = false
        engine.off()
        advanceTimeBy(30_000)
        assertEquals(2, phone.done.count { it == "off" })
        assertEquals(ShareState.Lost(past = false), engine.state.value)
        assertTrue(phone.network.value)
    }

    @Test
    fun aRefusedStartIsTriedOn24() = rules { engine, phone ->
        phone.next.codes = listOf(5, 0)
        engine.on()
        advanceTimeBy(3_000)
        assertEquals(listOf(false, true), phone.next.bands)
        assertTrue(engine.state.value is ShareState.On)
    }

    @Test
    fun aHotspotSwitchedOnByHandIsTakenIn() = rules { engine, phone ->
        phone.next.codes = listOf(5)
        engine.on()
        advanceTimeBy(3_000)
        assertEquals(ShareState.ByHand, engine.state.value)
        assertTrue(phone.network.value)
        phone.next.hotspot.value = HotspotView(true, 0, ShareWay.Ours)
        advanceTimeBy(1_000)
        assertTrue(engine.state.value is ShareState.On)
        engine.off()
        ends(engine, null)
        engine.on()
        ends(engine, ShareEnd.Refused, ShareEngine.IDLE_MS + 5_000)
        assertFalse(phone.network.value)
    }

    @Test
    fun theLastTapStands() = rules { engine, phone ->
        engine.on()
        engine.off()
        engine.on()
        advanceTimeBy(3_000)
        assertTrue(engine.state.value is ShareState.On)
        engine.off()
        advanceTimeBy(100)
        assertEquals(ShareState.Stopping, engine.state.value)
        // a tap while it goes off: taken down whole, then on again
        engine.on()
        advanceTimeBy(5_000)
        assertTrue(engine.state.value is ShareState.On)
        assertEquals(listOf("helper", "network", "core", "on", "off", "network off", "network", "core", "on"), phone.done)
        engine.off()
        engine.on()
        engine.off()
        ends(engine, null)
    }

    @Test
    fun aTapWhileItStartsEndsTheStart() = rules { engine, phone ->
        engine.on()
        advanceTimeBy(1_100)
        engine.off()
        ends(engine, null)
        assertFalse(phone.network.value)
        assertFalse(phone.next.hotspot.value.on)
    }

    @Test
    fun whatStandsInTheWayIsSaid() {
        for (end in listOf(ShareEnd.NotSetUp, ShareEnd.NeedsWifi, ShareEnd.NeedsDebugging, ShareEnd.HelperFailed)) rules { engine, phone ->
            phone.obstacle = end
            engine.on()
            ends(engine, end)
            assertEquals(emptyList<String>(), phone.done)
        }
        rules { engine, phone ->
            phone.networkComes = false
            engine.on()
            ends(engine, ShareEnd.NoNetwork)
            assertFalse("on" in phone.done)
        }
        rules { engine, phone ->
            phone.coreAnswers = false
            engine.on()
            ends(engine, ShareEnd.NoCore)
            assertFalse("on" in phone.done)
        }
    }

    @Test
    fun theTrialNeedsNoVpn() = rules { engine, phone ->
        phone.vpn.value = false
        engine.trial()
        ends(engine, ShareEnd.Worked, 4_000)
        assertEquals(listOf("helper", "network", "on", "off", "network off"), phone.done)
        phone.next.codes = listOf(5)
        engine.trial()
        ends(engine, ShareEnd.Refused, 4_000)
    }

    @Test
    fun theWifiPauseLeavesASharingAlone() = rules { engine, phone ->
        val rules = WifiRules(enabled = true, unknown = WifiUnknown.Pause)
        fun action(sharing: Boolean) = wifiPauseAction(rules, onWifi = true, name = null, desiredRunning = true, paused = false, sharing = sharing)
        assertFalse(engine.isWanted)
        assertEquals(WifiAutoPauseAction.PAUSE, action(engine.isWanted))
        sharing(engine, phone)
        assertEquals(WifiAutoPauseAction.NONE, action(engine.isWanted))
        // a VPN the Wi-Fi paused comes back for a sharing
        assertEquals(
            WifiAutoPauseAction.RESUME,
            wifiPauseAction(rules, onWifi = true, name = null, desiredRunning = true, paused = true, sharing = true),
        )
    }
}

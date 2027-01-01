package com.csqtt.client

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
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
        /** False in the tests of one sharing alone: with a run asked for our network stands before and after it. */
        override val runAsked = MutableStateFlow(false)
        override val helper = MutableStateFlow<Hands?>(null)
        override val network = MutableStateFlow(false)
        override val hotspotOn = MutableStateFlow<Boolean?>(null)
        override val way = MutableStateFlow(ShareWay.None)
        override val phoneNetworks = MutableStateFlow<Set<Any>>(setOf("home"))
        override val others = MutableStateFlow(false)
        override val cable = MutableStateFlow<String?>(null)
        var taken = 0
        var lost = 0
        override fun cableTaken() { taken++ }
        override fun cableLost() { lost++ }
        /** When a computer at the cable could go past a VPN that is on. */
        val past = mutableListOf<Long>()
        /** From Android 16 on no cable is taken out. */
        var takesCables = true
        /** csqtt's own process is the helper, which the cable does not end. */
        var switchesUsb = false
        var usbComesBack = true
        /** Where a computer goes that is put in again; null: into our network if it stands. */
        var cableWay: ShareWay? = null
        var onBack: () -> Unit = {}
        var onOut: () -> Unit = {}
        /** The helper is gone before its answer, and the phone did it all the same. */
        var diesOnIt = false
        /** Android 13 finds a computer no other way once the network it was in is gone. */
        var looksAgain = true
        /** Android says what it shares this much later than it does it. */
        var word = 0L
        fun say(what: () -> Unit) { if (word == 0L) what() else later(word, what) }
        /** How often our network was made. */
        var made = 0

        /** The user's «USB-модем». */
        fun usb(on: Boolean) {
            others.value = on
            cable.value = if (on) "rndis0" else null
            if (hotspotOn.value != true) goes(if (!on) ShareWay.None else cableWay ?: if (network.value) ShareWay.Ours else ShareWay.Other)
        }

        fun goes(to: ShareWay) {
            way.value = to
            if (to == ShareWay.Other && cable.value != null && vpn.value) past += now
        }
        override val stopWhenIdle = MutableStateFlow(true)
        var next = Hands(this)
        var obstacle: ShareEnd? = null
        var coreAnswers = true
        /** A core that signs in to VK first takes the network this much later. */
        var coreTakes = 0L
        /** The packets of our network go to the core. */
        var carried = false
        var networkComes = true
        var first = true
        /** The phone says itself whether a hotspot is on, as Android does; else [hotspotOn] is the test's alone. */
        var speaks = false
        /** The next hotspots switched on by hand go here, though our network stands. */
        var strays: ShareWay? = null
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

        /** In the background each network takes this long to stand first. */
        var takes = 0L

        override suspend fun openNetwork(patient: Boolean): Boolean {
            if (patient) delay(takes)
            done += "network"
            made++
            network.value = networkComes
            networkLasts?.let { later(it) { network.value = false } }
            return networkComes
        }

        override suspend fun standsFirst() = first

        override suspend fun giveCore(): Boolean {
            delay(coreTakes)
            done += "core"
            carried = coreAnswers
            return coreAnswers
        }

        override suspend fun dropCore() {
            if (carried) done += "core off"
            carried = false
        }

        override suspend fun closeNetwork() {
            if (!network.value) return
            assertFalse("the network went while the hotspot was on", helper.value?.let { it.alive.value && it.hotspot.value.on } == true || speaks && first && hotspotOn.value == true)
            done += "network off"
            network.value = false
            carried = false
            if (others.value) goes(if (looksAgain) ShareWay.Other else ShareWay.None)
        }

        override suspend fun keepMayBeOn(may: Boolean) { kept = may }
        override suspend fun leftOn() = left
        override suspend fun sleepThrough(ms: Long) = delay(ms)
        override fun changed(state: ShareState) { shown += state }

        /** The user's own switch in the phone's settings. */
        fun byHand(on: Boolean) {
            hotspotOn.value = on
            way.value = if (!on) ShareWay.None else strays ?: if (network.value) ShareWay.Ours else ShareWay.Other
            helper.value?.takeIf { it.alive.value }?.let { it.hotspot.value = if (on) HotspotView(true, 0, strays ?: if (network.value) it.way else ShareWay.Other) else HotspotView() }
        }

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
                    if (alive.value) phone.way.value = way
                    if (alive.value && phone.speaks) phone.hotspotOn.value = true
                }
            }
            return code
        }

        override suspend fun stop() {
            phone.done += "off"
            phone.stops += phone.now
            if (stops && alive.value) phone.later(300) {
                hotspot.value = HotspotView()
                // a computer at the cable keeps the one way out Android has for all it shares
                if (!phone.others.value) phone.way.value = ShareWay.None
                if (phone.speaks) phone.say { phone.hotspotOn.value = false }
            }
        }

        override suspend fun cable(name: String, shared: Boolean): Boolean {
            assertEquals("rndis0", name)
            if (!alive.value || !phone.takesCables) return false
            phone.done += if (shared) "cable in" else "cable out"
            if (shared) phone.onBack() else phone.onOut()
            if (!alive.value && !phone.diesOnIt) return false
            phone.say { phone.usb(shared) }
            if (!alive.value) return false
            return true
        }

        override suspend fun cableAgain(): Boolean {
            if (!alive.value || !phone.switchesUsb) return false
            phone.done += "usb off and on"
            phone.usb(false)
            if (phone.usbComesBack) phone.later(4_000) { phone.usb(true) }
            return true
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
    fun aWrongWayAtTheStartIsTriedAgain() = rules { engine, phone ->
        phone.next.way = ShareWay.Other
        engine.on()
        ends(engine, ShareEnd.NotOurs, 10_000)
        // each in a network of its own: the last one would be met in the same order again
        assertEquals(listOf("helper") + (1..4).flatMap { listOf("network", "core", "on", "off", "network off") }, phone.done)
        phone.next.way = ShareWay.Ours
        engine.on()
        advanceTimeBy(3_000)
        assertTrue(engine.state.value is ShareState.On)
    }

    /** Three ways for a start to miss our network: each hotspot is off as soon, and in the same order; only the end's name differs. */
    @Test
    fun aStartThatMissesOurNetwork() {
        fun misses(why: ShareEnd, onFor: Long, trial: Boolean, tries: Int = 2, set: (Phone) -> Unit) = rules { engine, phone ->
            set(phone)
            if (trial) engine.trial() else engine.on()
            advanceTimeBy(30_000)
            assertEquals("$why", listOf("helper") + (1..tries).flatMap { listOf("network") + (if (trial) emptyList() else listOf("core")) + listOf("on", "off") }, phone.done.filter { it != "network off" })
            assertEquals("$why", List(tries) { onFor }, phone.stops.zip(phone.starts) { off, on -> off - on })
            assertFalse("$why", phone.kept)
            assertFalse("$why", phone.network.value)
            assertEquals(ShareState.Off(why), engine.state.value)
        }
        for (trial in listOf(true, false)) {
            misses(ShareEnd.NotOurs, 300, trial, tries = 4) { it.next.way = ShareWay.Other }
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
                lasts = FIRST_MS,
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
            assertEquals(ShareState.ByHand(), engine.state.value)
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
    fun aDeadHelperEndsNoSharing() = rules { engine, phone ->
        phone.speaks = true
        sharing(engine, phone)
        phone.next.guests(2)
        phone.next.die()
        advanceTimeBy(ShareEngine.IDLE_MS * 3)
        // nobody counts the devices, and nothing is asked of anybody
        assertEquals(ShareState.On(null, "сеть", "пароль"), engine.state.value)
        assertTrue(engine.isWanted)
        assertEquals(emptyList<String>(), phone.done)
        assertTrue(phone.kept)
        // the user switches the hotspot off, and it lasts
        phone.byHand(false)
        advanceTimeBy(9_000)
        assertTrue(engine.state.value is ShareState.On)
        ends(engine, ShareEnd.HotspotOff)
        assertFalse(phone.kept)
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
            assertEquals(ShareState.Lost(), engine.state.value)
            phone.hotspotOn.value = true
            advanceTimeBy(60_000)
            assertEquals(ShareState.Lost(), engine.state.value)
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
            assertEquals("and why", ShareState.Lost(ShareEnd.NeedsDebugging), engine.state.value)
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
        phone.speaks = true
        sharing(engine, phone)
        phone.next.die()
        advanceTimeBy(1_000)
        // it comes back by itself, and finds the hotspot in our network
        phone.next = Hands(phone).apply { hotspot.value = HotspotView(true, 1, ShareWay.Ours) }
        phone.helper.value = phone.next
        advanceTimeBy(1_000)
        assertEquals(ShareState.On(1, "сеть", "пароль"), engine.state.value)
        assertEquals(emptyList<String>(), phone.done)
        engine.off()
        ends(engine, null)
        assertEquals(listOf("off", "network off"), phone.done)
    }

    @Test
    fun theHelperDiesAtEachStep() {
        // before a start was sent nothing can be on; after it the user is asked to switch it on
        for (at in listOf(500L, 1_100L, 1_299L)) rules { engine, phone ->
            phone.speaks = true
            phone.later(at) { phone.next.die() }
            engine.on()
            advanceTimeBy(20_000)
            assertEquals("at $at", if (phone.done.contains("on")) ShareState.ByHand(alone = true) else ShareState.Off(ShareEnd.HelperGone), engine.state.value)
            assertEquals("at $at", phone.done.contains("on"), phone.network.value)
        }
        // a start it had sent comes to something without it
        rules { engine, phone ->
            phone.speaks = true
            phone.later(1_100) { phone.next.die() }
            phone.later(3_000) { phone.byHand(true) }
            engine.on()
            advanceTimeBy(4_000)
            assertEquals(ShareState.On(null, null, null), engine.state.value)
        }
        // while it is being stopped
        rules { engine, phone ->
            phone.speaks = true
            sharing(engine, phone)
            phone.next.stops = false
            engine.off()
            advanceTimeBy(1_000)
            phone.next.die()
            advanceTimeBy(1_000)
            assertEquals(ShareState.Off(null, left = true), engine.state.value)
            assertTrue(phone.network.value)
            assertFalse(phone.carried)
        }
    }

    @Test
    fun aHotspotThatDoesNotGoOff() = rules { engine, phone ->
        sharing(engine, phone)
        phone.next.stops = false
        engine.off()
        advanceTimeBy(30_000)
        assertEquals(2, phone.done.count { it == "off" })
        assertEquals(ShareState.Off(null, left = true), engine.state.value)
        assertTrue(phone.network.value)
        assertFalse("its devices are not served any more", phone.carried)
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
        assertEquals(ShareState.ByHand(), engine.state.value)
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

    /** The phone in a car: a run is on, sharing is set up, and the cable ends the helper. */
    private fun car(test: suspend TestScope.(ShareEngine, Phone) -> Unit) = rules { engine, phone ->
        phone.speaks = true
        phone.hotspotOn.value = false
        phone.runAsked.value = true
        phone.helper.value = phone.next
        advanceTimeBy(1_500)
        test(engine, phone)
    }

    private fun Phone.cable() {
        next.die()
        obstacle = ShareEnd.NeedsWifi
        done.clear()
    }

    @Test
    fun offWithoutTheHelper() = car { engine, phone ->
        sharing(engine, phone)
        phone.cable()
        advanceTimeBy(1_000)
        engine.off()
        advanceTimeBy(1_000)
        // the devices get nothing from now on, and not the internet past the VPN
        assertEquals(ShareState.Off(null, left = true), engine.state.value)
        assertEquals(listOf("core off"), phone.done)
        advanceTimeBy(600_000)
        assertEquals(ShareState.Off(null, left = true), engine.state.value)
        assertTrue(phone.network.value)
        // on again while the hotspot is on: at once, and with nothing asked
        engine.on()
        advanceTimeBy(100)
        assertEquals(ShareState.On(null, "сеть", "пароль"), engine.state.value)
        assertTrue(phone.carried)
        engine.off()
        advanceTimeBy(1_000)
        // the user switches it off; the way stays for the next time
        phone.byHand(false)
        ends(engine, null, 11_000)
        assertTrue(phone.network.value)
        assertFalse(phone.kept)
    }

    /** The devices of a hotspot nobody could switch off had no internet after the VPN came back (the Galaxy, 2027-01-01). */
    @Test
    fun aHotspotLeftByTheVpnsEndIsSharedWithTheNextRun() = car { engine, phone ->
        sharing(engine, phone)
        phone.cable()
        phone.vpn.value = false
        phone.runAsked.value = false
        advanceTimeBy(5_000)
        assertEquals(ShareState.Off(ShareEnd.VpnOff, left = true), engine.state.value)
        assertFalse(phone.carried)
        assertTrue(phone.network.value)
        phone.runAsked.value = true
        phone.vpn.value = true
        advanceTimeBy(1_000)
        assertEquals(ShareState.On(null, "сеть", "пароль"), engine.state.value)
        assertTrue(phone.carried)
        // one the user ended stays out of the next run
        engine.off()
        advanceTimeBy(1_000)
        phone.vpn.value = false
        phone.runAsked.value = false
        advanceTimeBy(5_000)
        phone.runAsked.value = true
        phone.vpn.value = true
        advanceTimeBy(60_000)
        assertEquals(ShareState.Off(null, left = true), engine.state.value)
        assertFalse(phone.carried)
    }

    @Test
    fun onWithoutTheHelper() = car { engine, phone ->
        sharing(engine, phone)
        phone.cable()
        phone.byHand(false)
        ends(engine, ShareEnd.HotspotOff, 11_000)
        engine.on()
        advanceTimeBy(1_000)
        assertEquals(ShareState.ByHand(alone = true), engine.state.value)
        phone.byHand(true)
        advanceTimeBy(100)
        assertTrue(engine.state.value is ShareState.On)
        assertTrue(phone.carried)
        phone.byHand(false)
        ends(engine, ShareEnd.HotspotOff, 11_000)
        // nobody switches it on
        engine.on()
        ends(engine, ShareEnd.NotSwitchedOn, ShareEngine.IDLE_MS + 1_000)
        assertTrue(phone.network.value)
        assertFalse(phone.carried)
    }

    @Test
    fun theHotspotByHandSharesTheVpn() = car { engine, phone ->
        // made ready at home, with sharing never on
        assertEquals(listOf("network"), phone.done)
        phone.cable()
        phone.byHand(true)
        advanceTimeBy(100)
        assertEquals(ShareState.On(null, "сеть", "пароль"), engine.state.value)
        assertTrue(phone.carried)
        // its password is changed: off and on again within seconds, and nobody can read the new one
        phone.byHand(false)
        advanceTimeBy(4_000)
        phone.byHand(true)
        advanceTimeBy(60_000)
        assertEquals(ShareState.On(null, null, null), engine.state.value)
        phone.byHand(false)
        ends(engine, ShareEnd.HotspotOff, 11_000)
        phone.byHand(true)
        advanceTimeBy(100)
        assertTrue(engine.state.value is ShareState.On)
    }

    /** The phone takes a network of its own for a hotspot by chance, though ours stands: never shown as shared. */
    @Test
    fun aHotspotByHandThatStrays() {
        for (pause in listOf(2_000L, 30_000L)) car { engine, phone ->
            phone.cable()
            phone.strays = ShareWay.Other
            phone.byHand(true)
            advanceTimeBy(60_000)
            assertEquals(ShareState.Off(), engine.state.value)
            assertFalse(engine.isWanted)
            assertFalse(phone.carried)
            // off and on again is another try
            phone.byHand(false)
            advanceTimeBy(pause)
            phone.strays = null
            phone.byHand(true)
            advanceTimeBy(100)
            assertEquals("after $pause", ShareState.On(null, "сеть", "пароль"), engine.state.value)
            assertTrue(phone.carried)
            // a password is saved, and the one that comes back strays: its devices go past the VPN, and are not said to get nothing
            phone.byHand(false)
            advanceTimeBy(3_000)
            phone.strays = ShareWay.Other
            phone.byHand(true)
            advanceTimeBy(100)
            assertEquals(ShareState.Off(ShareEnd.NotOurs), engine.state.value)
            assertFalse(phone.carried)
            assertTrue(phone.network.value)
            // asked for with it on: the user is told what to do, and it is taken in once it goes the right way
            engine.on()
            advanceTimeBy(100)
            assertEquals(ShareState.ByHand(alone = true, strayed = true), engine.state.value)
            phone.byHand(false)
            advanceTimeBy(pause)
            assertEquals(ShareState.ByHand(alone = true), engine.state.value)
            phone.strays = null
            phone.byHand(true)
            advanceTimeBy(100)
            assertTrue(engine.state.value is ShareState.On)
        }
        // left as it is
        car { engine, phone ->
            phone.cable()
            phone.strays = ShareWay.Other
            phone.byHand(true)
            engine.on()
            ends(engine, ShareEnd.NotOurs, ShareEngine.IDLE_MS + 1_000)
        }
    }

    /** A phone that does not say where a hotspot goes: without the helper nobody can tell, so it is not said to be shared. */
    @Test
    fun aPhoneThatDoesNotSayTheWay() = car { engine, phone ->
        sharing(engine, phone)
        phone.way.value = ShareWay.None
        phone.cable()
        advanceTimeBy(11_000)
        assertEquals(ShareState.Off(ShareEnd.NoWay, left = true), engine.state.value)
        assertFalse(phone.carried)
        phone.byHand(false)
        advanceTimeBy(11_000)
        phone.strays = ShareWay.None
        phone.byHand(true)
        advanceTimeBy(60_000)
        assertFalse(engine.isWanted)
        engine.on()
        advanceTimeBy(21_000)
        assertEquals(ShareEnd.NoWay, (engine.state.value as ShareState.Off).why)
        assertFalse(phone.shown.last() is ShareState.On)
    }

    @Test
    fun theHotspotByHandWithTheHelperThere() = car { engine, phone ->
        phone.byHand(true)
        advanceTimeBy(100)
        assertEquals(ShareState.On(0, "сеть", "пароль"), engine.state.value)
        assertEquals("nothing is switched off and on again", listOf("network", "core"), phone.done)
        engine.off()
        ends(engine, null)
        assertFalse(phone.hotspotOn.value!!)
    }

    @Test
    fun aHotspotThatWasOnBeforeOurNetwork() {
        for (pause in listOf(3_000L, 20_000L)) rules { engine, phone ->
            phone.speaks = true
            phone.hotspotOn.value = true
            phone.runAsked.value = true
            phone.helper.value = phone.next.apply { hotspot.value = HotspotView(true, 1, ShareWay.Other) }
            advanceTimeBy(60_000)
            assertEquals("no way is made under it", emptyList<String>(), phone.done)
            assertEquals(ShareState.Off(), engine.state.value)
            phone.byHand(false)
            advanceTimeBy(pause)
            assertTrue(phone.network.value)
            phone.byHand(true)
            advanceTimeBy(100)
            assertTrue("after $pause", engine.state.value is ShareState.On)
        }
    }

    @Test
    fun theWayGoesWithTheRun() {
        car { engine, phone ->
            assertTrue(phone.network.value)
            // a word between two states of a run
            phone.runAsked.value = false
            advanceTimeBy(300)
            phone.runAsked.value = true
            advanceTimeBy(60_000)
            assertEquals(listOf("network"), phone.done)
            // the helper makes it again: it goes at once, and a hotspot switched on now is the phone's own
            phone.runAsked.value = false
            advanceTimeBy(600)
            assertFalse(phone.network.value)
            phone.byHand(true)
            advanceTimeBy(5_000)
            assertEquals(ShareState.Off(), engine.state.value)
            phone.byHand(false)
            advanceTimeBy(60_000)
            assertFalse(phone.network.value)
            // and comes with the next one
            phone.runAsked.value = true
            advanceTimeBy(2_000)
            assertTrue(phone.network.value)
        }
        // without the helper it waits for a run that comes back
        car { engine, phone ->
            phone.cable()
            phone.runAsked.value = false
            advanceTimeBy(3_000)
            phone.runAsked.value = true
            advanceTimeBy(60_000)
            assertTrue(phone.network.value)
            phone.runAsked.value = false
            advanceTimeBy(3_000)
            // a hotspot that finds it yet has no internet, and the user is told; off and on again it is the phone's own
            phone.byHand(true)
            advanceTimeBy(100)
            assertEquals(ShareState.Off(left = true), engine.state.value)
            advanceTimeBy(60_000)
            assertTrue(phone.network.value)
            phone.byHand(false)
            advanceTimeBy(100)
            assertEquals(ShareState.Off(), engine.state.value)
            assertFalse(phone.network.value)
            phone.byHand(true)
            assertEquals(ShareWay.Other, phone.way.value)
            advanceTimeBy(60_000)
            assertEquals(ShareState.Off(), engine.state.value)
        }
        car { engine, phone ->
            phone.cable()
            phone.runAsked.value = false
            advanceTimeBy(6_000)
            assertFalse(phone.network.value)
            assertEquals(ShareState.Off(), engine.state.value)
        }
        // never from under a hotspot that is on
        car { engine, phone ->
            sharing(engine, phone)
            phone.cable()
            phone.runAsked.value = false
            phone.vpn.value = false
            advanceTimeBy(60_000)
            assertEquals(ShareState.Off(ShareEnd.VpnOff, left = true), engine.state.value)
            assertTrue(phone.network.value)
            phone.byHand(false)
            advanceTimeBy(20_000)
            assertEquals(ShareState.Off(ShareEnd.VpnOff), engine.state.value)
            assertFalse(phone.network.value)
            // the hotspot is then the phone's own again
            phone.byHand(true)
            advanceTimeBy(60_000)
            assertFalse(engine.isWanted)
            // and away from Wi-Fi no way can be made
            phone.byHand(false)
            phone.runAsked.value = true
            phone.vpn.value = true
            advanceTimeBy(20_000)
            engine.on()
            ends(engine, ShareEnd.NeedsWifi)
        }
    }

    @Test
    fun anotherHelperMakesTheWayAnew() = car { _, phone ->
        phone.done.clear()
        phone.next.die()
        advanceTimeBy(60_000)
        assertTrue(phone.network.value)
        phone.next = Hands(phone)
        phone.helper.value = phone.next
        advanceTimeBy(1_500)
        assertEquals(listOf("network off", "network"), phone.done)
    }

    @Test
    fun aWayBehindThePhonesOwnNetworkIsNotKept() = rules { engine, phone ->
        phone.speaks = true
        phone.first = false
        phone.runAsked.value = true
        phone.helper.value = phone.next
        advanceTimeBy(60_000)
        assertEquals("tried again, and not over and over", List(3) { listOf("network", "network off") }.flatten(), phone.done)
        assertFalse(phone.network.value)
        // chance is with it once
        phone.first = true
        advanceTimeBy(20_000)
        assertTrue(phone.network.value)
        val made = phone.done.size
        advanceTimeBy(600_000)
        assertEquals(made, phone.done.size)
        phone.cable()
        phone.byHand(true)
        advanceTimeBy(1_000)
        assertTrue(engine.state.value is ShareState.On)
    }

    /** Behind the phone's own network no hotspot by hand is ever shared: asking for one again and again would help nobody. */
    @Test
    fun aWayThatFellBehindIsNotWaitedFor() {
        car { engine, phone ->
            sharing(engine, phone)
            phone.cable()
            engine.off()
            advanceTimeBy(1_000)
            phone.byHand(false)
            advanceTimeBy(20_000)
            phone.first = false
            engine.on()
            ends(engine, ShareEnd.NeedsWifi, 100)
            assertFalse(phone.shown.takeLast(3).any { it is ShareState.ByHand })
        }
        // it falls behind while the user is asked
        car { engine, phone ->
            phone.cable()
            engine.on()
            advanceTimeBy(100)
            assertEquals(ShareState.ByHand(alone = true), engine.state.value)
            phone.first = false
            phone.strays = ShareWay.Other
            phone.byHand(true)
            ends(engine, ShareEnd.NeedsWifi, 100)
        }
        // the network is lost while the user is asked
        car { engine, phone ->
            phone.cable()
            engine.on()
            advanceTimeBy(100)
            phone.network.value = false
            ends(engine, ShareEnd.NetworkLost, 100)
        }
    }

    /** What is switched on and off by hand before it could be shared was no wish for a sharing, nor for a helper. */
    @Test
    fun aHotspotByHandGoneAgain() {
        for (cable in listOf(false, true)) car { engine, phone ->
            if (cable) phone.cable() else phone.done.clear()
            phone.vpn.value = false
            phone.byHand(true)
            advanceTimeBy(1_000)
            assertTrue(engine.isWanted)
            phone.byHand(false)
            advanceTimeBy(1_000)
            phone.obstacle = null
            phone.vpn.value = true
            advanceTimeBy(20_000)
            assertEquals(ShareState.Off(), engine.state.value)
            assertFalse("$cable ${phone.done}", "on" in phone.done || "helper" in phone.done)
        }
        // on yet and past the VPN, with no helper: none is brought for it
        car { engine, phone ->
            phone.cable()
            phone.obstacle = null
            phone.vpn.value = false
            phone.byHand(true)
            advanceTimeBy(1_000)
            phone.way.value = ShareWay.Other
            phone.vpn.value = true
            advanceTimeBy(1_000)
            assertEquals(ShareState.Off(ShareEnd.NotOurs), engine.state.value)
            assertFalse("helper" in phone.done)
        }
    }

    @Test
    fun aHelperThatComesToAHotspotGoneAstray() = car { engine, phone ->
        phone.cable()
        phone.strays = ShareWay.Other
        phone.byHand(true)
        advanceTimeBy(5_000)
        assertFalse(engine.isWanted)
        phone.strays = null
        phone.next = Hands(phone).apply { hotspot.value = HotspotView(true, 0, ShareWay.Other) }
        phone.helper.value = phone.next
        advanceTimeBy(10_000)
        assertTrue("${engine.state.value}", engine.state.value is ShareState.On)
    }

    /** What the phone shares by cable or Bluetooth is sent into our network too. */
    @Test
    fun theOtherTetheringsGoThroughTheVpn() {
        car { engine, phone ->
            phone.others.value = true
            phone.way.value = ShareWay.Ours
            advanceTimeBy(100)
            assertTrue(phone.carried)
            assertEquals(ShareState.Off(), engine.state.value)
            // a sharing comes and goes above it
            sharing(engine, phone)
            assertTrue(phone.carried)
            phone.others.value = false
            engine.off()
            advanceTimeBy(5_000)
            assertFalse(phone.carried)
        }
        car { _, phone ->
            phone.others.value = true
            phone.way.value = ShareWay.Ours
            advanceTimeBy(100)
            phone.others.value = false
            phone.way.value = ShareWay.None
            advanceTimeBy(100)
            assertFalse(phone.carried)
            // paused or ending: the VPN has nothing for them, and our network goes out of their way before the VPN is gone
            phone.others.value = true
            phone.way.value = ShareWay.Ours
            phone.vpn.value = false
            advanceTimeBy(1)
            assertFalse(phone.network.value)
            advanceTimeBy(60_000)
            assertFalse("none is made under them", phone.network.value)
            phone.vpn.value = true
            advanceTimeBy(5_000)
            assertTrue(phone.network.value)
        }
    }

    /** The hotspot comes and goes beside a computer at the cable, many times: the computer stays in the VPN, with no break. */
    @Test
    fun aHotspotOnAndOffBesideTheCable() = car { engine, phone ->
        phone.usb(true)
        advanceTimeBy(100)
        assertTrue(phone.carried)
        repeat(20) {
            sharing(engine, phone)
            engine.off()
            ends(engine, null, 5_000)
            assertEquals(ShareWay.Ours, phone.way.value)
            assertTrue(phone.carried)
        }
        assertEquals(emptyList<Long>(), phone.past)
        assertEquals("the network it began in", 1, phone.made)
        // Android's word that the hotspot is off comes later than the helper's: the core keeps the network all the same
        phone.word = 500
        repeat(3) {
            sharing(engine, phone)
            engine.off()
            ends(engine, null, 5_000)
            assertEquals(emptyList<String>(), phone.done.filter { it == "core off" })
            assertTrue(phone.carried)
        }
        phone.looksAgain = false
        // the VPN goes off beside both: the network goes, and the computer has the phone's own internet
        sharing(engine, phone)
        phone.vpn.value = false
        phone.runAsked.value = false
        ends(engine, ShareEnd.VpnOff)
        assertFalse(phone.network.value)
        assertEquals(ShareWay.Other, phone.way.value)
        assertEquals("Android 13 would leave it in the network that is gone", listOf("off", "cable out", "network off", "cable in"), phone.done)
    }

    /** One that is in the VPN is not disturbed for a helper that came later. */
    @Test
    fun anotherHelperLeavesAServedComputerAlone() = car { engine, phone ->
        phone.usb(true)
        advanceTimeBy(100)
        phone.cable()
        advanceTimeBy(5_000)
        phone.next = Hands(phone)
        phone.helper.value = phone.next
        advanceTimeBy(120_000)
        assertEquals(emptyList<String>(), phone.done)
        assertTrue(phone.carried)
        assertEquals(ShareState.Off(), engine.state.value)
        // it goes: now the network is made with the helper that is there
        phone.usb(false)
        advanceTimeBy(5_000)
        assertEquals(listOf("core off", "network off", "network"), phone.done)
    }

    /** A Wi-Fi behind which ours hardly ever stands first: the search goes on while nobody waits, and gives way to the user. */
    @Test
    fun aLongSearchForTheFirstPlace() {
        rules { engine, phone ->
            phone.takes = 20_000
            phone.helper.value = phone.next
            phone.runAsked.value = true
            advanceTimeBy(15_000)
            assertEquals(emptyList<String>(), phone.done)
            sharing(engine, phone)
        }
        // the phone leaves that Wi-Fi: another luck at once
        rules { _, phone ->
            phone.takes = 1_000_000
            phone.helper.value = phone.next
            phone.runAsked.value = true
            advanceTimeBy(15_000)
            phone.takes = 0
            phone.phoneNetworks.value = setOf("mobile")
            advanceTimeBy(2_000)
            assertEquals(listOf("network"), phone.done)
        }
    }

    /** «USB-модем» first, then the VPN. */
    @Test
    fun aComputerThatWasThereFirstIsTakenIn() = rules { engine, phone ->
        phone.speaks = true
        phone.hotspotOn.value = false
        phone.helper.value = phone.next
        phone.vpn.value = false
        phone.usb(true)
        advanceTimeBy(60_000)
        assertEquals("the VPN is off: nothing is done", emptyList<String>(), phone.done)
        phone.vpn.value = true
        phone.runAsked.value = true
        advanceTimeBy(1_500)
        assertEquals(listOf("network", "cable out", "cable in", "core"), phone.done)
        assertEquals(ShareWay.Ours, phone.way.value)
        assertEquals(1, phone.taken)
        assertFalse(engine.cableStuck.value)
        // the VPN goes: the phone's own internet, and nothing is made under the computer
        phone.vpn.value = false
        advanceTimeBy(60_000)
        assertEquals(ShareWay.Other, phone.way.value)
        assertFalse(phone.network.value)
        phone.done.clear()
        phone.vpn.value = true
        advanceTimeBy(1_500)
        assertEquals(listOf("network", "cable out", "cable in", "core"), phone.done)
    }

    /** What csqtt cannot do for it is said, and the computer's internet is not broken again and again. */
    @Test
    fun aComputerThatIsNotTakenIn() {
        fun first(test: suspend TestScope.(ShareEngine, Phone) -> Unit) = rules { engine, phone ->
            phone.speaks = true
            phone.hotspotOn.value = false
            phone.usb(true)
            phone.runAsked.value = true
            test(engine, phone)
        }
        // no helper
        first { engine, phone ->
            advanceTimeBy(1_000)
            assertTrue(engine.cableStuck.value)
            phone.helper.value = phone.next
            advanceTimeBy(3_000)
            assertEquals(ShareWay.Ours, phone.way.value)
            assertFalse(engine.cableStuck.value)
        }
        // it goes past each time: twice, and no more
        first { engine, phone ->
            phone.cableWay = ShareWay.Other
            phone.helper.value = phone.next
            advanceTimeBy(13_000)
            assertEquals(2, phone.done.count { it == "cable out" })
            assertTrue(engine.cableStuck.value)
            advanceTimeBy(3_600_000)
            assertEquals(2, phone.done.count { it == "cable out" })
            // another one, much later, has its own two
            phone.usb(false)
            advanceTimeBy(61_000)
            assertFalse(engine.cableStuck.value)
            phone.cableWay = null
            phone.goes(ShareWay.None)
            phone.others.value = true
            phone.cable.value = "rndis0"
            phone.goes(ShareWay.Other)
            advanceTimeBy(1_000)
            assertEquals(ShareWay.Ours, phone.way.value)
        }
        // Android 16 and newer, with no helper but the debugging's own
        first { engine, phone ->
            phone.takesCables = false
            phone.helper.value = phone.next
            advanceTimeBy(8_000)
            assertTrue(engine.cableStuck.value)
            assertEquals(ShareWay.Other, phone.way.value)
            assertEquals(0, phone.lost)
        }
        // with csqtt's own: «USB-модем» off and on, once
        first { engine, phone ->
            phone.takesCables = false
            phone.switchesUsb = true
            phone.helper.value = phone.next
            advanceTimeBy(15_000)
            assertEquals(ShareWay.Ours, phone.way.value)
            assertEquals(1, phone.taken)
            assertEquals(1, phone.done.count { it == "usb off and on" })
            assertFalse(engine.cableStuck.value)
            assertEquals(0, phone.lost)
        }
        // it goes past after that as well
        first { engine, phone ->
            phone.takesCables = false
            phone.switchesUsb = true
            phone.cableWay = ShareWay.Other
            phone.helper.value = phone.next
            advanceTimeBy(600_000)
            assertEquals(1, phone.done.count { it == "usb off and on" })
            assertTrue(engine.cableStuck.value)
        }
        // and where it does not come back the user is told
        first { _, phone ->
            phone.takesCables = false
            phone.switchesUsb = true
            phone.usbComesBack = false
            phone.helper.value = phone.next
            advanceTimeBy(40_000)
            assertEquals(1, phone.lost)
        }
        // Android 17 finds the way by itself as our network comes: nothing is switched
        first { engine, phone ->
            phone.takesCables = false
            phone.switchesUsb = true
            phone.later(3_000) { phone.goes(ShareWay.Ours) }
            phone.helper.value = phone.next
            advanceTimeBy(60_000)
            assertEquals(0, phone.done.count { it == "usb off and on" })
            assertFalse(engine.cableStuck.value)
        }
        // our network does not come
        first { engine, phone ->
            phone.networkComes = false
            phone.helper.value = phone.next
            advanceTimeBy(17_000)
            assertTrue(engine.cableStuck.value)
            phone.networkComes = true
            advanceTimeBy(40_000)
            assertEquals(ShareWay.Ours, phone.way.value)
        }
        // the helper dies between «out» and «in»
        first { _, phone ->
            phone.onBack = { phone.next.die() }
            phone.helper.value = phone.next
            advanceTimeBy(5_000)
            assertEquals(1, phone.lost)
        }
        // and as the phone ends it at the switch itself: the computer is back, and nothing is said of it
        first { _, phone ->
            phone.onBack = { phone.next.die() }
            phone.diesOnIt = true
            phone.word = 400
            phone.helper.value = phone.next
            advanceTimeBy(10_000)
            assertEquals("rndis0", phone.cable.value)
            assertEquals(0, phone.lost)
        }
        // it dies at «out», which the phone did
        first { _, phone ->
            phone.onOut = { phone.next.die() }
            phone.diesOnIt = true
            phone.word = 400
            phone.helper.value = phone.next
            advanceTimeBy(10_000)
            assertEquals(null, phone.cable.value)
            assertEquals(1, phone.lost)
        }
    }

    /** A hotspot beside a computer that goes past the VPN would go out where the computer does: that one is taken in first. */
    @Test
    fun theCableIsTakenInBeforeTheHotspot() {
        car { engine, phone ->
            phone.usb(true)
            phone.cable()
            phone.goes(ShareWay.Other)
            phone.obstacle = null
            phone.next = Hands(phone)
            engine.on()
            advanceTimeBy(4_000)
            assertTrue("${engine.state.value}", engine.state.value is ShareState.On)
            assertEquals(listOf("helper", "cable out", "network off", "network", "cable in", "core", "on"), phone.done)
        }
        // in the VPN, with a helper that did not make the network: it is made anew, and the computer never goes past
        car { engine, phone ->
            phone.usb(true)
            advanceTimeBy(100)
            phone.cable()
            phone.obstacle = null
            phone.next = Hands(phone)
            engine.on()
            advanceTimeBy(4_000)
            assertTrue("${engine.state.value}", engine.state.value is ShareState.On)
            assertEquals(listOf("helper", "cable out", "network off", "network", "cable in", "core", "on"), phone.done)
            assertEquals(emptyList<Long>(), phone.past)
        }
        // the tap is taken back in the middle: the computer is put back all the same
        car { engine, phone ->
            phone.usb(true)
            phone.cable()
            phone.obstacle = null
            phone.next = Hands(phone)
            phone.coreTakes = 5_000
            engine.on()
            advanceTimeBy(2_000)
            assertEquals("the core is not waited for with the computer out", "cable in", phone.done.last())
            engine.off()
            advanceTimeBy(100)
            assertEquals(ShareWay.Ours, phone.way.value)
        }
    }

    /** A second tap while the computer is out, with Android's word of it late: it never goes past the VPN. */
    @Test
    fun aTapTakenBackWhileTheComputerIsOut() {
        for (tap in 1_000L..3_000L step 100) car { engine, phone ->
            phone.usb(true)
            advanceTimeBy(100)
            phone.cable()
            phone.obstacle = null
            phone.next = Hands(phone)
            phone.word = 400
            engine.on()
            advanceTimeBy(tap)
            engine.off()
            advanceTimeBy(20_000)
            assertEquals("$tap", emptyList<Long>(), phone.past)
            assertEquals("$tap", ShareWay.Ours, phone.way.value)
            assertTrue("$tap", phone.carried)
        }
    }

    /** Android 16 lets no computer be taken out: in the VPN it stays there under another helper's hotspot too. */
    @Test
    fun aComputerThatCannotBeTakenOutStaysInTheVpn() = car { engine, phone ->
        phone.takesCables = false
        phone.usb(true)
        advanceTimeBy(100)
        phone.cable()
        phone.obstacle = null
        phone.next = Hands(phone)
        engine.on()
        advanceTimeBy(4_000)
        assertTrue("${engine.state.value}", engine.state.value is ShareState.On)
        assertEquals(listOf("helper", "core", "on"), phone.done)
        assertEquals(emptyList<Long>(), phone.past)
        engine.off()
        ends(engine, null, 5_000)
        assertTrue(phone.carried)
        assertEquals(ShareWay.Ours, phone.way.value)
    }

    /** A run that never connected took the computer into our network: as it ends the phone's own internet is given back. */
    @Test
    fun aRunThatEndsGivesTheComputerThePhonesInternet() = car { engine, phone ->
        phone.looksAgain = false
        phone.usb(true)
        advanceTimeBy(100)
        phone.runAsked.value = false
        phone.vpn.value = false
        advanceTimeBy(5_000)
        assertFalse(phone.network.value)
        assertEquals(ShareWay.Other, phone.way.value)
        assertEquals(ShareState.Off(), engine.state.value)
    }

    /** The user's own hotspot joins a computer that stays past the VPN: starting it anew would only switch it off. */
    @Test
    fun aHotspotByHandBesideAComputerPastTheVpnIsLeftOn() = car { engine, phone ->
        phone.next.alive.value = true
        phone.takesCables = false
        phone.cableWay = ShareWay.Other
        phone.usb(true)
        // the phone may find it the way by itself
        advanceTimeBy(7_000)
        assertTrue(engine.cableStuck.value)
        phone.done.clear()
        phone.strays = ShareWay.Other
        phone.byHand(true)
        advanceTimeBy(60_000)
        assertEquals(emptyList<String>(), phone.done)
        assertEquals(true, phone.hotspotOn.value)
        assertEquals(ShareState.Off(), engine.state.value)
    }

    /** Switched on before the computer was taken in, it joined that one past the VPN: where a computer can be taken out, both are brought in. */
    @Test
    fun aHotspotByHandBesideAComputerNotYetTakenIn() = rules { engine, phone ->
        phone.speaks = true
        phone.runAsked.value = true
        phone.usb(true)
        phone.byHand(true)
        phone.goes(ShareWay.Other)
        phone.helper.value = phone.next
        phone.next.hotspot.value = HotspotView(true, 0, ShareWay.Other)
        advanceTimeBy(5_000)
        assertFalse(engine.isWanted)
        // off and on again, faster than the computer is taken in
        phone.hotspotOn.value = false
        phone.next.hotspot.value = HotspotView()
        phone.strays = ShareWay.Other
        phone.network.first { it }
        phone.byHand(true)
        phone.strays = null
        advanceTimeBy(20_000)
        assertTrue("${engine.state.value}", engine.state.value is ShareState.On)
        assertEquals(ShareWay.Ours, phone.way.value)
        assertTrue(phone.carried)
    }

    /** What is shared already, past the VPN, says nothing of the phone. */
    @Test
    fun aCheckBesideAComputerIsNoWordOnThePhone() = rules { engine, phone ->
        phone.takesCables = false
        phone.usb(true)
        phone.next.way = ShareWay.Other
        engine.trial()
        ends(engine, ShareEnd.NotOursBeside, 20_000)
    }

    /** A network lost with nobody sharing is made again, and a success starts the pauses anew. */
    @Test
    fun aWayLostAtRestIsMadeAgain() = car { _, phone ->
        phone.network.value = false
        advanceTimeBy(5_000)
        assertTrue(phone.network.value)
        phone.first = false
        phone.phoneNetworks.value = setOf("mobile")
        advanceTimeBy(100_000)
        assertFalse(phone.network.value)
        phone.first = true
        phone.phoneNetworks.value = setOf("another")
        advanceTimeBy(3_000)
        assertTrue(phone.network.value)
    }

    /** From home onto the road: mobile data may stand before the network that was first at home. */
    @Test
    fun aWayIsLookedAtAgainAsThePhonesNetworksChange() = rules { engine, phone ->
        phone.speaks = true
        phone.runAsked.value = true
        phone.helper.value = phone.next
        advanceTimeBy(5_000)
        assertEquals(listOf("network"), phone.done)
        // it stands first among the new ones too
        phone.phoneNetworks.value = setOf("home", "mobile")
        advanceTimeBy(5_000)
        assertEquals(listOf("network"), phone.done)
        // it does not, and is made anew until it does
        phone.first = false
        phone.phoneNetworks.value = setOf("mobile")
        advanceTimeBy(1_500)
        assertEquals(listOf("network", "network off", "network", "network off"), phone.done)
        phone.first = true
        advanceTimeBy(15_000)
        assertEquals(listOf("network", "network off", "network", "network off", "network"), phone.done)
        assertTrue(phone.network.value)
        phone.phoneNetworks.value = setOf("mobile", "another")
        advanceTimeBy(600_000)
        assertEquals(5, phone.done.size)
        // never under a sharing, nor without a helper
        phone.byHand(true)
        advanceTimeBy(20_000)
        assertTrue(engine.state.value is ShareState.On)
        phone.first = false
        val done = phone.done.size
        phone.phoneNetworks.value = setOf("another")
        advanceTimeBy(60_000)
        assertEquals(done, phone.done.size)
        phone.cable()
        phone.phoneNetworks.value = setOf("mobile")
        advanceTimeBy(60_000)
        assertEquals(emptyList<String>(), phone.done)
        assertTrue(engine.state.value is ShareState.On)
    }

    /** The helper goes before the way is made: a hotspot by hand is not taken for a shared one. */
    @Test
    fun theHelperGoesBeforeAWayIsMade() = rules { engine, phone ->
        phone.speaks = true
        phone.first = false
        phone.runAsked.value = true
        phone.helper.value = phone.next
        advanceTimeBy(5_000)
        phone.cable()
        phone.byHand(true)
        advanceTimeBy(60_000)
        assertEquals(ShareState.Off(), engine.state.value)
    }

    @Test
    fun theNetworkLostWithoutTheHelper() = car { engine, phone ->
        sharing(engine, phone)
        phone.cable()
        phone.network.value = false
        advanceTimeBy(1_000)
        // its devices go past the VPN now, and nothing says they get nothing
        assertEquals(ShareState.Off(ShareEnd.NetworkLost), engine.state.value)
        assertFalse(engine.isWanted)
    }

    @Test
    fun aCoreThatTakesItsTime() = car { engine, phone ->
        phone.coreTakes = 120_000
        engine.on()
        advanceTimeBy(60_000)
        assertEquals(ShareState.Starting, engine.state.value)
        assertFalse(phone.next.hotspot.value.on)
        advanceTimeBy(62_000)
        assertTrue(engine.state.value is ShareState.On)
        engine.off()
        ends(engine, null)
        engine.on()
        advanceTimeBy(60_000)
        engine.off()
        ends(engine, null)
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

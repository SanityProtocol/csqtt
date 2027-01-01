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

/** The rules of «Раздать VPN» against an access point as Android runs it: slow on, slow off, a start refused in between. */
@OptIn(ExperimentalCoroutinesApi::class)
class ShareHotspotTest {
    private enum class Ap { Off, Starting, On, Stopping }

    private class Phone(private val scope: TestScope) : ShareWorld {
        override val vpn = MutableStateFlow(true)
        override val runAsked = MutableStateFlow(false)
        override val helper = MutableStateFlow<Hands?>(null)
        override val network = MutableStateFlow(false)
        override val hotspotOn = MutableStateFlow<Boolean?>(null)
        override val way = MutableStateFlow(ShareWay.None)
        override val phoneNetworks = MutableStateFlow<Set<Any>>(setOf("home"))
        override val cable = MutableStateFlow<String?>(null)
        override fun cableTaken() = Unit
        override fun cableLost() = Unit
        override val others = MutableStateFlow(false)
        override val stopWhenIdle = MutableStateFlow(true)
        val next = Hands(this)
        var ap = Ap.Off
        var name = "сеть"
        /** Accepted, and then the access point does not come on: before Android 16 that is not said. */
        var fails = false
        /** Android tells of the new interface before the hotspot is on: a word of «no hotspot». */
        var interfaceFirst = false
        /** How long the access point still reads «off» after its start was accepted. */
        var cold = 0L
        /** A guest could go out past the VPN: the hotspot was on and our network was not there. */
        var past = false
        private var turn = 0

        override suspend fun bringHelper(): ShareEnd? {
            if (helper.value?.alive?.value == true) return null
            delay(1_000)
            helper.value = next
            return null
        }

        override suspend fun openNetwork(patient: Boolean): Boolean {
            network.value = true
            return true
        }

        override suspend fun standsFirst() = true
        override suspend fun giveCore() = true
        override suspend fun dropCore() {}
        override suspend fun closeNetwork() {
            network.value = false
            look()
        }

        override suspend fun keepMayBeOn(may: Boolean) {}
        override suspend fun leftOn() = false
        override suspend fun sleepThrough(ms: Long) = delay(ms)
        override fun changed(state: ShareState) {}

        private fun look() { if (ap == Ap.On && !network.value) past = true }
        fun later(ms: Long, action: () -> Unit) { scope.backgroundScope.launch { delay(ms); action() } }

        private fun say(on: Boolean) {
            hotspotOn.value = on
            way.value = if (!on) ShareWay.None else if (network.value) ShareWay.Ours else ShareWay.Other
            if (next.alive.value) next.hotspot.value = HotspotView(on, 0, way.value)
        }

        fun begin() {
            val mine = ++turn
            if (cold == 0L) ap = Ap.Starting else later(cold) { if (turn == mine) ap = Ap.Starting }
            if (interfaceFirst) later(1_400) { if (turn == mine) hotspotOn.value = false }
            later(cold + 1_500) {
                if (turn != mine) return@later
                ap = if (fails) Ap.Off else Ap.On
                look()
                if (!fails) say(true)
            }
        }

        fun end() {
            if (ap == Ap.Off) return
            val was = ap
            ap = Ap.Stopping
            val mine = ++turn
            later(1_500) {
                if (turn != mine) return@later
                ap = Ap.Off
                if (was == Ap.On) say(false)
            }
        }
    }

    private class Hands(private val phone: Phone) : ShareHands {
        override val alive = MutableStateFlow(true)
        override val hotspot = MutableStateFlow(HotspotView())
        val bands = mutableListOf<Boolean>()
        var refused = 0

        override suspend fun start(band24: Boolean): Int {
            bands += band24
            if (phone.ap != Ap.Off) return 5.also { refused++ }
            phone.begin()
            return 0
        }

        override suspend fun stop() = phone.end()
        override suspend fun cableAgain() = false
        override suspend fun cable(name: String, shared: Boolean) = false
        override suspend fun idle() = alive.value && phone.ap == Ap.Off
        override suspend fun name() = phone.name to "пароль"
    }

    private fun rules(test: suspend TestScope.(ShareEngine, Phone) -> Unit) = runTest {
        val phone = Phone(this)
        val engine = ShareEngine(phone)
        backgroundScope.launch { engine.run() }
        runCurrent()
        test(engine, phone)
        assertFalse("a guest could go past the VPN", phone.past)
    }

    private fun TestScope.shares(engine: ShareEngine) {
        engine.on()
        advanceTimeBy(6_000)
        assertTrue("${engine.state.value}", engine.state.value is ShareState.On)
    }

    /** The helper dies between the start and the hotspot's «on»: an old or a passing «no hotspot» does not take the network away. */
    @Test
    fun theHelperDiesInAStart() {
        for (interfaceFirst in listOf(false, true)) for (earlier in listOf(false, true)) rules { engine, phone ->
            phone.interfaceFirst = interfaceFirst
            if (earlier) {
                shares(engine)
                engine.off()
                advanceTimeBy(6_000)
                assertEquals(ShareState.Off(null), engine.state.value)
                assertEquals(false, phone.hotspotOn.value)
            }
            engine.on()
            advanceTimeBy(if (earlier) 100 else 1_100)
            assertEquals(Ap.Starting, phone.ap)
            phone.next.alive.value = false
            advanceTimeBy(60_000)
            assertEquals(Ap.On, phone.ap)
            // the hotspot it had begun to switch on is shared without it
            assertTrue("${engine.state.value}", (engine.state.value as? ShareState.On)?.let { it.devices == null } == true)
            assertTrue(phone.network.value)
            phone.end()
            advanceTimeBy(20_000)
            assertEquals(ShareState.Off(ShareEnd.HotspotOff), engine.state.value)
            assertFalse(phone.network.value)
        }
    }

    /** A name, a password or a band saved in the phone's settings: they switch the hotspot off and on again. */
    @Test
    fun theHotspotRestartedByThePhonesSettings() = rules { engine, phone ->
        shares(engine)
        phone.name = "другая"
        phone.end()
        phone.later(1_600) { phone.begin() }
        advanceTimeBy(20_000)
        assertEquals(Ap.On, phone.ap)
        assertEquals(ShareState.On(0, "другая", "пароль"), engine.state.value)
        engine.off()
        advanceTimeBy(6_000)
        assertEquals(ShareState.Off(null), engine.state.value)
    }

    @Test
    fun onOffAndOnWithinAStart() = rules { engine, phone ->
        engine.on()
        advanceTimeBy(1_100)
        engine.off()
        advanceTimeBy(100)
        shares(engine)
        assertEquals(0, phone.next.refused)
    }

    @Test
    fun anAccessPointThatFailsAfterItsStartWasAccepted() = rules { engine, phone ->
        phone.fails = true
        engine.trial()
        advanceTimeBy(20_000)
        assertEquals(listOf(false, true), phone.next.bands)
        assertEquals(ShareState.Off(ShareEnd.Refused), engine.state.value)
    }

    @Test
    fun aColdRadioIsWaitedFor() = rules { engine, phone ->
        phone.cold = 3_000
        engine.on()
        advanceTimeBy(8_000)
        assertTrue("${engine.state.value}", engine.state.value is ShareState.On)
        assertEquals(listOf(false), phone.next.bands)
    }

    @Test
    fun aTapWhileTheTrialRuns() = rules { engine, _ ->
        assertTrue(engine.trial())
        advanceTimeBy(1_100)
        engine.on()
        assertFalse(engine.trial())
        advanceTimeBy(20_000)
        assertTrue("${engine.state.value}", engine.state.value is ShareState.On)
    }
}

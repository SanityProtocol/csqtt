package com.csqtt.client

import android.content.Context
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.Mockito.mock
import java.io.DataInputStream
import java.io.File
import java.lang.reflect.Modifier
import java.net.InetAddress
import java.net.ServerSocket
import kotlin.concurrent.thread

/** The helper's start over the phone's own Wireless debugging (card p3-share-helper), against a phone of the test's. */
class ShareStartTest {
    /** The unit tests' Android has the number 0: a phone below 13, whose VPN's notification asks for the state as well. */
    @Test
    fun aPhoneThatCannotShareSaysSoAndNothingFails() {
        val asked = mutableMapOf<String, String>()
        fun ask(name: String, what: suspend () -> Unit) {
            runCatching { runBlocking { what() } }.onFailure { asked[name] = it.toString() }.onSuccess { asked[name] = "" }
        }
        val context = mock(Context::class.java)
        ask("getSupported") { assertFalse(ShareManager.supported) }
        ask("begin") { ShareManager.begin(context) }
        ask("getState") { assertEquals(ShareState.Off(), ShareManager.state.value) }
        ask("getTrial") { assertNull(ShareManager.trial.value) }
        ask("getOutside") { assertFalse(ShareManager.outside.first()) }
        ask("getHoldsVpn") { assertFalse(ShareManager.holdsVpn) }
        ask("getForgot") { assertFalse(ShareManager.forgot) }
        ask("getUsbDebugging") { assertEquals(Told.Off, ShareManager.usbDebugging) }
        ask("wireless") { assertEquals(Told.Off, ShareManager.wireless()) }
        ask("getDebuggingPort") { assertNull(ShareManager.debuggingPort) }
        ask("nearbyGranted") { assertTrue(ShareManager.nearbyGranted(context)) }
        ask("watchDebugging") { ShareManager.watchDebugging() }
        ask("on") { ShareManager.on() }
        ask("off") { ShareManager.off() }
        ask("tryPhone") { ShareManager.tryPhone(); assertNull(ShareManager.trial.value) }
        ask("forgetTrial") { ShareManager.forgetTrial() }
        ask("vpnMayBeAsked") { ShareManager.vpnMayBeAsked() }
        ask("facts") { assertFalse(ShareManager.facts().paired) }
        ask("missing") { assertEquals(ShareStep.DeveloperOptions, ShareManager.missing()) }
        ask("enable") { ShareManager.enable(true); ShareManager.enable(false) }
        ask("pair") { assertEquals(AdbAnswer.Result.Failed, ShareManager.pair(1, "000000").result) }
        ask("wakeHelper") { assertEquals(ShareEnd.NotSetUp, ShareManager.wakeHelper()) }
        ask("wakeAfterBoot") { ShareManager.wakeAfterBoot() }
        // write a line of «Логи» and nothing else; the log's owner needs a real Android
        asked["notWoken"] = ""
        asked["codeByButtons"] = ""
        ask("helperArrived") { ShareManager.helperArrived(context, mock(IShareHelper::class.java)) }
        ask("coreStarted") { assertNull(ShareManager.coreStarted()) }
        ask("resolvers") { ShareManager.resolvers(listOf("192.0.2.1")) }
        ask("startsAgain") { ShareManager.startsAgain(true, true, true, true, null) }
        ask("waitForHelper") { assertFalse(ShareManager.waitForHelper(0, flowOf(0), flowOf(null))) }
        ask("wifiIsShared") { ShareManager.wifiIsShared(emptyList()) }
        ask("offers") { ShareManager.offers(enabled = true, proxy = false, hears = true) }
        ask("cableOf") { ShareManager.cableOf(emptyList()) }
        ask("getCableLook") { assertEquals(CableLook.Off, ShareManager.cableLook.first()) }
        ask("getCablePast") { assertFalse(ShareManager.cablePast.first()) }
        ask("cableOn") { assertFalse(ShareManager.cableOn()) }
        ask("getHotspotIsOff") { assertFalse(ShareManager.hotspotIsOff.first()) }
        ask("getCanStart") { assertFalse(ShareManager.canStart.first()) }
        ask("othersAreShared") { ShareManager.othersAreShared(emptyList()) }
        ask("goesPast") { ShareManager.goesPast(true, ShareState.Off(), vpn = true, enabled = true, paired = true) }
        ask("vpnEnds") { ShareManager.vpnEnds() }
        ask("helpsAgain") { assertFalse(ShareManager.helpsAgain()) }
        ask("helpsSoon") { assertFalse(ShareManager.helpsSoon()) }
        ask("asksForWay") { ShareManager.asksForWay(running = true, starting = false, stopping = false, paused = false, offered = true) }
        assertEquals(emptyMap<String, String>(), asked.filterValues { it.isNotEmpty() })
        // a member that comes later is asked here too
        val all = ShareManager::class.java.declaredMethods.filter { Modifier.isPublic(it.modifiers) && !it.isSynthetic }.map { it.name.substringBefore('$') }
        assertEquals(emptySet<String>(), all.toSet() - asked.keys)
    }

    @Test
    fun aWifiHotspotAmongWhatThePhoneShares() {
        for (name in listOf("wlan0", "wlan1", "wlan2", "swlan0", "ap0", "ap_br_wlan1", "softap0"))
            assertEquals(name, true, ShareManager.wifiIsShared(listOf(name)))
        for (name in listOf("rndis0", "usb0", "ncm0", "bt-pan", "eth0", "avf_tap_fixed")) {
            assertEquals(name, false, ShareManager.wifiIsShared(listOf(name)))
            assertEquals(name, true, ShareManager.othersAreShared(listOf("wlan1", name)))
        }
        assertEquals(false, ShareManager.othersAreShared(listOf("wlan1", "ap0")))
        for (name in listOf("rndis0", "usb0", "ncm0")) assertEquals(name, ShareManager.cableOf(listOf("wlan1", "bt-pan", name)))
        assertEquals("none but a cable's is taken out and in", null, ShareManager.cableOf(listOf("wlan1", "bt-pan", "eth0", "avf_tap_fixed")))
        assertEquals(true, ShareManager.wifiIsShared(listOf("ncm0", "wlan2")))
        assertEquals(false, ShareManager.wifiIsShared(emptyList()))
    }

    private class Phone(vararg answers: AdbAnswer.Result) : ShareStartWorld {
        private val answers = answers.toMutableList()
        var key: String? = "ключ"
        var pairedNow = false
        var wifi = true
        var ports = generateSequence(40_000) { it + 1 }.iterator()
        var debugging = true
        var arrives = true
        /** Each settling: whether the helper outlives it. */
        var survives = mutableListOf(true)
        val asked = mutableListOf<Int>()
        var waited = 0L

        override suspend fun key() = key
        override suspend fun dropKey() { key = null }
        override var attended = true
        override fun justPaired() = pairedNow
        override fun onWifi() = wifi
        var wireless = false
        /** The phone does not say whether it is on. */
        var silent = false
        override fun debugging() = if (silent) Told.Unknown else if (debugging) Told.On else Told.Off
        override suspend fun wirelessOn() { wireless = true }
        override fun wirelessBack() { wireless = false }
        /** The debugging is on and nothing of it is found. */
        var hidden = false
        override suspend fun connectPort() = if (debugging && wifi && !hidden) ports.next() else null
        override suspend fun start(port: Int, key: String): AdbAnswer {
            asked += port
            return AdbAnswer(if (answers.size > 1) answers.removeAt(0) else answers.single())
        }
        override suspend fun arrived() = arrives
        override suspend fun settled() = if (survives.size > 1) survives.removeAt(0) else survives.single()
        override suspend fun pause(ms: Long) { waited += ms }
    }

    @Test
    fun theCodeByButtons() {
        fun CodeEntry.all(keys: String) = keys.fold(this) { entry, key -> entry.tapped(key.digitToInt()) }
        assertEquals("the phone gave no text to type", null, CodeEntry.typed(null))
        assertEquals("typed as before", "123456", CodeEntry.typed("123 456"))
        assertEquals("sent with nothing typed: a wrong code, as before", "", CodeEntry.typed(""))
        val empty = CodeEntry(buttons = true)
        val five = empty.all("00748")
        assertEquals("00748", five.digits)
        assertFalse(five.full)
        assertEquals("007489", five.tapped(9).digits)
        assertTrue("the sixth starts the pairing", five.tapped(9).full)
        assertEquals("no seventh", "007489", five.all("912").digits)
        assertEquals("0074", five.tapped(CodeEntry.DELETE).digits)
        assertEquals("nothing left to delete", empty, empty.tapped(CodeEntry.DELETE))
        assertEquals("no such key", five, five.tapped(-1))
        assertEquals("the sixth digit gives the code and empties the places", empty to "007489", five.tap(9, PairingState.Asking, busy = false))
        assertEquals("a digit after a wrong code", empty.copy(digits = "1") to null, empty.tap(1, PairingState.WrongCode, busy = false))
        assertNull("the last code is being checked", five.tap(9, PairingState.Asking, busy = true))
        for (state in PairingState.entries - PairingState.Asking - PairingState.WrongCode) assertNull("$state", five.tap(9, state, busy = false))
        assertEquals("the same window", five, five.at(port = 1, last = 1))
        assertEquals("another window has other digits, and the buttons stay", empty, five.at(port = 2, last = 1))
    }

    /** Android draws these itself and takes few kinds of views from an app; another one ends the app that sent it. */
    @Test
    fun whatNotificationsAndTheWidgetMayHold() {
        val app = listOf(File("app"), File(".")).first { File(it, "src/main/AndroidManifest.xml").isFile }
        val layouts = File(app, "src/main/res/layout").listFiles { it -> it.name.startsWith("notice_") || it.name.startsWith("vpn_widget") }!!
        assertTrue(layouts.size >= 5)
        val may = setOf("LinearLayout", "FrameLayout", "RelativeLayout", "GridLayout", "TextView", "ImageView", "Button", "ImageButton", "ProgressBar", "Chronometer")
        for (layout in layouts) {
            val views = Regex("<([A-Z][A-Za-z.]*)").findAll(layout.readText()).map { it.groupValues[1] }.toSet()
            assertEquals(layout.name, emptySet<String>(), views - may)
        }
    }

    @Test
    fun whoseTheSwitchIs() {
        var on = false
        assertEquals("off before: csqtt switches it off again", true, switchOn({ on }) { on = true; true })
        assertEquals("on before: it stays the user's", false, switchOn({ on }) { on = true; true })
        assertEquals("without the right", null, switchOn({ false }) { false })
    }

    @Test
    fun aStart() = runTest {
        val phone = Phone(AdbAnswer.Result.Done)
        assertNull(startShareHelper(phone))
        assertEquals(1, phone.asked.size)
        assertTrue(phone.wireless)
        // no helper came of it: Wireless debugging is not left on
        for (failed in listOf(Phone(AdbAnswer.Result.Failed), Phone(AdbAnswer.Result.Done).apply { debugging = false })) {
            startShareHelper(failed)
            assertFalse(failed.wireless)
        }
    }

    @Test
    fun aSamsungTakesTheFirstHelperWithIt() = runTest {
        // USB debugging switched on starts the debugging over: the helper dies, the port is another
        val phone = Phone(AdbAnswer.Result.Done, AdbAnswer.Result.Refused, AdbAnswer.Result.Done).apply { survives = mutableListOf(false, true) }
        assertNull(startShareHelper(phone))
        assertEquals(listOf(40_000, 40_001, 40_002), phone.asked)
    }

    @Test
    fun aPairingTheSamePhoneHasNotWrittenDown() = runTest {
        val phone = Phone(AdbAnswer.Result.NotPaired, AdbAnswer.Result.Done).apply { pairedNow = true }
        assertNull(startShareHelper(phone))
        assertEquals("ключ", phone.key)
        assertTrue(phone.waited > 0)
    }

    @Test
    fun aPairingThePhoneForgot() = runTest {
        val phone = Phone(AdbAnswer.Result.NotPaired)
        assertEquals(ShareEnd.NotSetUp, startShareHelper(phone))
        assertNull(phone.key)
        assertTrue("on for the code that is asked for next", phone.wireless)
        val alone = Phone(AdbAnswer.Result.NotPaired).apply { attended = false }
        assertEquals(ShareEnd.NotSetUp, startShareHelper(alone))
        assertFalse("nobody is there to type one", alone.wireless)
        assertEquals(ShareEnd.NotSetUp, startShareHelper(phone))
        assertEquals(1, phone.asked.size)
    }

    @Test
    fun aSlowFirstAnswerAfterAReboot() = runTest {
        assertNull(startShareHelper(Phone(AdbAnswer.Result.NoAnswer, AdbAnswer.Result.Done)))
    }

    @Test
    fun whatStandsInTheWay() = runTest {
        assertEquals(ShareEnd.NeedsWifi, startShareHelper(Phone(AdbAnswer.Result.Done).apply { wifi = false }))
        assertEquals(ShareEnd.NeedsDebugging, startShareHelper(Phone(AdbAnswer.Result.Done).apply { debugging = false }))
        assertEquals(ShareEnd.NoPort, startShareHelper(Phone(AdbAnswer.Result.Done).apply { hidden = true }))
        // a phone that does not say: the port alone counts
        assertEquals(ShareEnd.DebuggingUnseen, startShareHelper(Phone(AdbAnswer.Result.Done).apply { debugging = false; silent = true }))
        assertNull(startShareHelper(Phone(AdbAnswer.Result.Done).apply { silent = true }))
        assertEquals(ShareEnd.HelperFailed, startShareHelper(Phone(AdbAnswer.Result.Done).apply { arrives = false }))
        assertEquals(ShareEnd.HelperFailed, startShareHelper(Phone(AdbAnswer.Result.Failed)))
        val refusing = Phone(AdbAnswer.Result.Refused)
        assertEquals(ShareEnd.NoAnswer, startShareHelper(refusing))
        assertEquals(4, refusing.asked.size)
    }

    /** What listens on this computer as things on a phone do; [says]: its answer to the first message, null for none. */
    private fun listener(says: String?): ServerSocket = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1")).also { server ->
        thread(isDaemon = true) {
            while (true) {
                val guest = runCatching { server.accept() }.getOrNull() ?: break
                val head = ByteArray(24 + 7)
                runCatching { DataInputStream(guest.getInputStream()).readFully(head) }
                if (says != null && String(head, 0, 4) == "CNXN") runCatching { guest.getOutputStream().write(says.toByteArray() + ByteArray(20)) }
            }
        }
    }

    @Test
    fun aPortThePhoneNoLongerAnnounces() = runBlocking {
        // Android 13 forgets the announcement 10 s after a search; the port stays open
        val others = listOf(listener("CNXN"), listener("AUTH"), listener(null))
        val debugging = listener("STLS")
        try {
            val all = (others + debugging).map { it.localPort }
            val among = all.min()..all.max()
            val seen = ShareAdb.Seen()
            assertEquals(debugging.localPort, ShareAdb.debuggingPort(emptyFlow(), seen, among))
            assertTrue(seen.unannounced.get())
            // an announced one is asked too, and comes without a look at the others
            val quick = ShareAdb.Seen()
            assertEquals(debugging.localPort, ShareAdb.debuggingPort((others + debugging).map { it.localPort }.asFlow(), quick, among))
            assertEquals(0, quick.taken.get())
            // announced while the look goes on: the log does not say that it was not
            val late = ShareAdb.Seen()
            val taken = others.map { it.localPort }
            assertEquals(debugging.localPort, ShareAdb.debuggingPort(flow { delay(2_500); emit(debugging.localPort) }, late, among) { it in taken })
            assertEquals(3, late.taken.get())
            assertFalse(late.unannounced.get())
            // off: nothing answers as it does
            debugging.close()
            assertNull(ShareAdb.debuggingPort(others.map { it.localPort }.asFlow(), ShareAdb.Seen(), among))
        } finally {
            (others + debugging).forEach { it.close() }
        }
    }

    @Test
    fun aPhoneSlowToSayWhichPortsAreTaken() = runBlocking {
        // the set-up on a Galaxy S20, behind the phone's settings: 8 s for all its ports, one by one
        val debugging = listener("STLS")
        try {
            val port = debugging.localPort
            assertEquals(port, ShareAdb.debuggingPort(emptyFlow(), ShareAdb.Seen(), port - 999..port) {
                Thread.sleep(9)
                it == port
            })
        } finally {
            debugging.close()
        }
    }

    @Test
    fun aHelperThePhoneEndedIsStartedAgain() {
        val hour = 3_600_000L
        assertTrue(ShareManager.startsAgain(idle = true, granted = true, debugging = true, sameWifi = true, since = null))
        assertTrue(ShareManager.startsAgain(idle = true, granted = true, debugging = true, sameWifi = true, since = hour))
        // a phone that ends each one is not fought with
        assertFalse(ShareManager.startsAgain(idle = true, granted = true, debugging = true, sameWifi = true, since = 60_000))
        assertFalse(ShareManager.startsAgain(idle = false, granted = true, debugging = true, sameWifi = true, since = null))
        assertFalse(ShareManager.startsAgain(idle = true, granted = false, debugging = true, sameWifi = true, since = null))
        // the user switched the developer options or USB debugging off, and the helper with them
        assertFalse(ShareManager.startsAgain(idle = true, granted = true, debugging = false, sameWifi = true, since = null))
        // another network: Android would ask about it out of nowhere
        assertFalse(ShareManager.startsAgain(idle = true, granted = true, debugging = true, sameWifi = false, since = null))
    }

    /** With the VPN off, or sharing never set up, a hotspot is the user's own business. */
    @Test
    fun whichHotspotIsSaidToGoPast() {
        fun past(out: Boolean = true, state: ShareState = ShareState.Off(), vpn: Boolean = true, enabled: Boolean = true, paired: Boolean = true) =
            ShareManager.goesPast(out, state, vpn, enabled, paired)
        assertTrue(past())
        assertTrue(past(state = ShareState.ByHand(alone = true, strayed = true)))
        assertFalse(past(out = false))
        assertFalse(past(vpn = false))
        assertFalse(past(enabled = false))
        assertFalse(past(paired = false))
        for (state in listOf(ShareState.Starting, ShareState.ByHand(alone = true), ShareState.On(null, null, null), ShareState.Stopping, ShareState.Lost())) assertFalse("$state", past(state = state))
    }

    /** The Wi-Fi is lost during a start: the next try must not switch the debugging on over mobile data. */
    @Test
    fun aStartThatLosesTheWifi() = runTest {
        val phone = Phone(AdbAnswer.Result.NoAnswer)
        var on = 0
        val leaving = object : ShareStartWorld by phone {
            override suspend fun wirelessOn() { on++ }
            override suspend fun start(port: Int, key: String) = phone.start(port, key).also { phone.wifi = false }
        }
        assertEquals(ShareEnd.NeedsWifi, startShareHelper(leaving))
        assertEquals(1, on)
        assertEquals(1, phone.asked.size)
    }

    /** Home from a drive: in a Wi-Fi network where a helper was started before. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun theHelperComesBackAtHome() = runTest {
        val lacks = MutableStateFlow<String?>(null)
        var waits = 3_000L
        var comes = false
        val starts = mutableListOf<Long>()
        val work = launch { bringHelperBack(lacks, { waits }, { it.startsWith("home") }) { starts += testScheduler.currentTime; comes } }
        advanceTimeBy(60_000)
        lacks.value = "home 1"
        advanceTimeBy(2_000)
        assertEquals(emptyList<Long>(), starts)
        // gone again at once, or the helper came another way
        lacks.value = null
        advanceTimeBy(60_000)
        assertEquals(emptyList<Long>(), starts)
        lacks.value = "home 1"
        advanceTimeBy(3_100)
        assertEquals(1, starts.size)
        // none came: a phone that wants none is not fought with
        lacks.value = null
        advanceTimeBy(1_000)
        lacks.value = "home 1"
        advanceTimeBy(3_600_000)
        assertEquals(1, starts.size)
        // a network where none was started, then home again, sooner than another start may come
        lacks.value = "cafe"
        advanceTimeBy(60_000)
        assertEquals(1, starts.size)
        waits = 300_000
        lacks.value = "home 2"
        advanceTimeBy(299_000)
        assertEquals(1, starts.size)
        advanceTimeBy(2_000)
        assertEquals(2, starts.size)
        // one came, and the cable was pulled out soon after: another, as soon as one may be started again
        comes = true
        lacks.value = "home 3"
        advanceTimeBy(301_000)
        assertEquals(3, starts.size)
        lacks.value = null
        advanceTimeBy(1_000)
        lacks.value = "home 3"
        advanceTimeBy(299_000)
        assertEquals(3, starts.size)
        advanceTimeBy(2_000)
        assertEquals(4, starts.size)
        work.cancel()
    }

    @Test
    fun whatTellsAWifiFromAnother() {
        val home = wifiMark(listOf("192.168.1.1"), "192.168.1.1", "lan")
        assertEquals(home, wifiMark(listOf("192.168.1.1"), "192.168.1.1", "lan"))
        assertEquals(4, setOf(home, wifiMark(listOf("192.168.0.1"), "192.168.1.1", "lan"), wifiMark(listOf("192.168.1.1"), "192.168.1.2", "lan"), wifiMark(listOf("192.168.1.1"), "192.168.1.1", null)).size)
        assertEquals(null, wifiMark(emptyList(), "192.168.1.1", null))
        assertFalse(home!!.contains("192"))
    }

    /** Nothing is made ready in a run of «Только прокси», from its start to its end. */
    @Test
    fun whichRunsAskForTheWay() {
        fun asks(running: Boolean = false, starting: Boolean = false, stopping: Boolean = false, paused: Boolean = false, enabled: Boolean = true, proxy: Boolean = false) =
            ShareManager.asksForWay(running, starting, stopping, paused, ShareManager.offers(enabled, proxy, hears = true))
        for (proxy in listOf(false, true)) {
            assertEquals(!proxy, asks(starting = true, proxy = proxy))
            assertEquals(!proxy, asks(running = true, proxy = proxy))
            assertEquals(!proxy, asks(paused = true, proxy = proxy))
            assertEquals(!proxy, asks(running = true, stopping = true, paused = true, proxy = proxy))
        }
        assertFalse(asks())
        assertFalse(asks(running = true, stopping = true))
        assertFalse(asks(running = true, enabled = false))
        // a phone that does not say where a hotspot goes
        assertFalse(ShareManager.offers(enabled = true, proxy = false, hears = false))
    }

    @Test
    fun theCoresAnswer() {
        fun of(json: String) = AdbAnswer.of("__CSQTT_EVENT__|ADB|$json")
        for (result in AdbAnswer.Result.entries) assertEquals(result, of("""{"job":"start","result":"${result.word}"}""")?.result)
        assertEquals("abc", of("""{"job":"pair","result":"done","key":"abc"}""")?.key)
        assertEquals("обмен", of("""{"job":"start","result":"failed","why":"обмен"}""")?.why)
        // a word of a newer core
        assertEquals(AdbAnswer.Result.Failed, of("""{"job":"start","result":"иное"}""")?.result)
        assertNull(AdbAnswer.of("__CSQTT_EVENT__|STATS|{}"))
        assertNull(AdbAnswer.of("adb: неверная строка"))
        assertNull(of("{"))
        // every word the core has is known here
        val core = File(listOf(File(".."), File(".")).first { File(it, "rust-client/adb.rs").isFile }, "rust-client/adb.rs").readText()
        val words = Regex("""Self::\w+(?:\(_\))? => "([a-z_]+)"""").findAll(core).map { it.groupValues[1] }.toSet()
        assertEquals(words + "done", AdbAnswer.Result.entries.map { it.word }.toSet())
        assertTrue("the core starts another class", core.contains("\"${ShareHelper::class.java.name}\""))
    }

    /** Card p3-share-update: after an update of csqtt a quick tap asked for a Wi-Fi network, the living helper being a moment behind it. */
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Test
    fun aHelperOnItsWayIsWaitedFor() = runTest {
        val arriving = MutableStateFlow(0)
        val helper = MutableStateFlow<Any?>(null)
        fun comes(after: Long, taking: Long, stays: Boolean = true) = launch {
            delay(after)
            arriving.value = 1
            delay(taking)
            if (stays) helper.value = this
            arriving.value = 0
        }
        // a csqtt that has just started: the helper hands itself over, and one from before an update brings its successor
        comes(after = 700, taking = 4_000)
        assertTrue(ShareManager.waitForHelper(5_000, arriving, helper))
        assertEquals(4_700, currentTime)
        // there already
        assertTrue(ShareManager.waitForHelper(0, arriving, helper))
        assertEquals(4_700, currentTime)
        // on its way, whatever csqtt's age
        helper.value = null
        arriving.value = 1
        launch { delay(100); helper.value = this; arriving.value = 0 }
        assertTrue(ShareManager.waitForHelper(-60_000, arriving, helper))
        assertEquals(4_800, currentTime)
        // none: a csqtt that has run for a while does not wait, a young one does for the rest of its first seconds
        helper.value = null
        assertFalse(ShareManager.waitForHelper(-60_000, arriving, helper))
        assertEquals(4_800, currentTime)
        assertFalse(ShareManager.waitForHelper(3_000, arriving, helper))
        assertEquals(7_800, currentTime)
        // one that was sent away
        comes(after = 100, taking = 50, stays = false)
        assertFalse(ShareManager.waitForHelper(1_000, arriving, helper))
        // a taking that never ends holds nobody for ever
        arriving.value = 1
        val from = currentTime
        assertFalse(ShareManager.waitForHelper(0, arriving, helper))
        assertEquals(25_000, currentTime - from)
    }

    @Test
    fun theResolversInTheMessage() {
        assertEquals("none", ShareLink.message(emptyList()))
        assertEquals("10.66.67.1,1.1.1.1", ShareLink.message(listOf("10.66.67.1", "1.1.1.1", "8.8.8.8")))
        assertTrue(ShareLink.message(List(3) { "255.255.255.255" }).length <= 64)
        fun guests(override: String, lan: Boolean) = VpnPlan.guestResolvers(
            VpnPlan.of(33, "own", "10.66.67.5", "10.66.67.1", null, VpnSettings(dnsOverride = override, lanBypass = lan)) { true }, "10.66.67.1",
        )
        assertEquals(listOf("10.66.67.1"), guests("", false))
        assertEquals(listOf("9.9.9.9"), guests("9.9.9.9", true))
        // a resolver of the phone's home network cannot be reached through the tunnel
        assertEquals(listOf("10.66.67.1"), guests("192.168.1.1", true))
    }

    @Test
    fun whatTheAppDeclares() {
        val app = listOf(File("app"), File(".")).first { File(it, "src/main/AndroidManifest.xml").isFile }
        val manifest = File(app, "src/main/AndroidManifest.xml").readText()
        fun part(name: String, tag: String) = manifest.substringAfter("android:name=\".$name\"").substringBefore("</$tag>").substringBefore("/>")
        val provider = part("ShareProvider", "provider")
        assertTrue(provider.contains("android:permission=\"android.permission.INTERACT_ACROSS_USERS_FULL\""))
        assertTrue(provider.contains("\${applicationId}${ShareProvider.AUTHORITY_SUFFIX}\""))
        // a phone never set up starts nothing at its boot
        assertTrue(part("ShareBoot", "receiver").contains("android:enabled=\"false\""))
        // nor one without «Подключаться после перезагрузки»
        assertTrue(part("AfterRestart", "receiver").contains("android:enabled=\"false\""))
        assertTrue(File(app, "proguard-rules.pro").readText().contains("-keep class ${ShareHelper::class.java.name} {"))
        assertTrue("the trial screen is in a release", !manifest.contains("ShareTry"))
        val command = coreBaseCommand("core", TunnelParams(peer = "203.0.113.7:56000", vkHashes = "a", workersPerHash = 10, port = 9000), 10, "vkcalls", ShareLink.SOCKET)
        assertEquals(ShareLink.SOCKET, command[command.indexOf("-share-uds") + 1])
    }
}

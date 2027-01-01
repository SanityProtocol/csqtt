package com.csqtt.client

import androidx.datastore.preferences.core.mutablePreferencesOf
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import com.csqtt.client.ui.share.qrOf
import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.MultiFormatReader
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.client.result.ResultParser
import com.google.zxing.client.result.WifiParsedResult
import com.google.zxing.common.HybridBinarizer
import com.csqtt.client.ui.share.ShareAsk
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** What the screens of «Раздать VPN» show and say (card p3-share-screens). */
class ShareScreensTest {
    private val on = ShareState.On(0, "сеть", "пароль12")

    @Test
    fun theIcon() {
        assertEquals(ShareLook.Off, shareLook(ShareState.Off(), outside = false))
        assertEquals(ShareLook.Outside, shareLook(ShareState.Off(ShareEnd.Idle), outside = true))
        for (state in listOf(ShareState.Starting, ShareState.ByHand(), ShareState.ByHand(alone = true), ShareState.Stopping)) assertEquals(ShareLook.Turning, shareLook(state, outside = true))
        assertEquals(ShareLook.On(3), shareLook(on.copy(devices = 3), outside = false))
        // without the helper nobody counts the devices
        assertEquals(ShareLook.On(null), shareLook(on.copy(devices = null), outside = false))
        // a hotspot left on in our network is no sharing; the one of a csqtt that died goes past the VPN
        assertEquals(ShareLook.Off, shareLook(ShareState.Off(left = true), outside = false))
        assertEquals(ShareLook.Outside, shareLook(ShareState.Lost(), outside = false))
        assertEquals(ShareLook.CableOutside, shareLook(ShareState.Off(), outside = false, cable = true))
        assertEquals(ShareLook.Outside, shareLook(ShareState.Off(), outside = true, cable = true))
        assertEquals(ShareLook.Turning, shareLook(ShareState.Starting, outside = false, cable = true))
    }

    /** The rows of the plan's table. */
    @Test
    fun whereAComputerAtTheCableGoes() {
        fun look(cable: Boolean = true, stands: Boolean = true, way: ShareWay = ShareWay.Ours, vpn: Boolean = true, ready: Boolean = true, stuck: Boolean = false, hears: Boolean = true) =
            cableLook(cable, stands, way, vpn, ready, stuck, hears)
        assertEquals(CableLook.Off, look(cable = false, way = ShareWay.Other, stuck = true))
        assertEquals(CableLook.Plain, look(vpn = false, way = ShareWay.Other, stuck = true))
        assertEquals(CableLook.Vpn, look())
        assertEquals("the VPN is not connected yet", CableLook.Coming, look(ready = false))
        assertEquals("the phone does not say where: it is never taken in", CableLook.Past, look(stands = false, way = ShareWay.None, hears = false))
        assertEquals(CableLook.Plain, look(stands = false, way = ShareWay.None, vpn = false, hears = false))
        assertEquals("one on its way out of the VPN is not said to be in it", CableLook.Coming, look(stands = false))
        assertEquals(CableLook.Coming, look(way = ShareWay.Other))
        assertEquals(CableLook.Coming, look(way = ShareWay.None, stuck = true))
        assertEquals(CableLook.Past, look(way = ShareWay.Other, stuck = true))
    }

    /** «Выключите «USB-модем»» stood for 3 s, counted anew at each return to csqtt, after it was off (the operator, 2027-01-01). */
    @Test
    fun aMessageOfTheCableGoesAtOnceAsItIsOver() {
        for (look in listOf(CableLook.Off, CableLook.Vpn, CableLook.Plain)) assertEquals("$look", 0L, cableWordAfter(past = false, look))
        for (look in listOf(CableLook.Coming, CableLook.Past)) assertEquals("the phone changes its network: $look", 3_000L, cableWordAfter(past = false, look))
        for (look in CableLook.entries) assertEquals("$look", 1_000L, cableWordAfter(past = true, look))
    }

    private fun said(vararg states: ShareState, trial: Boolean = false) = ShareTeller().let { teller -> states.map { teller.next(it, trial) } }

    @Test
    fun aSharingIsSaidOnce() {
        assertEquals(
            listOf(null, ShareWord.Shared, null, null, null, null, ShareWord.Shared),
            said(ShareState.Starting, on, on.copy(devices = 1), ShareState.Stopping, ShareState.Off(), ShareState.Starting, on),
        )
        // the helper goes and comes: nothing is said
        assertEquals(listOf(ShareWord.Shared, null, null), said(on, on.copy(devices = null), on.copy(devices = 2)))
        assertEquals(listOf(ShareWord.ByHand, ShareWord.ByHandAlone), said(ShareState.ByHand()) + said(ShareState.ByHand(alone = true)))
    }

    @Test
    fun everyEndIsSaid() {
        // before it was on, and after
        val ends = mapOf(
            null to (null to null),
            ShareEnd.Worked to (null to null),
            ShareEnd.VpnOff to (ShareWord.NotStarted to null),
            ShareEnd.Idle to (ShareWord.Idle to ShareWord.Idle),
            ShareEnd.HotspotOff to (ShareWord.HotspotOff to ShareWord.HotspotOff),
            ShareEnd.NeedsWifi to (ShareWord.NeedsWifi to ShareWord.NeedsWifi),
            ShareEnd.NeedsDebugging to (ShareWord.SetUp to ShareWord.SetUp),
            ShareEnd.DebuggingUnseen to (ShareWord.SetUp to ShareWord.SetUp),
            ShareEnd.NoPort to (ShareWord.SetUp to ShareWord.SetUp),
            ShareEnd.NoAnswer to (ShareWord.SetUp to ShareWord.SetUp),
            ShareEnd.NotSetUp to (ShareWord.SetUp to ShareWord.SetUp),
        )
        for (end in ShareEnd.entries + null) {
            val (before, after) = ends[end] ?: (ShareWord.NotStarted to ShareWord.Stopped)
            assertEquals("$end", before, said(ShareState.Starting, ShareState.Off(end)).last())
            assertEquals("$end", after, said(ShareState.Starting, on, ShareState.Stopping, ShareState.Off(end)).last())
        }
    }

    @Test
    fun aHotspotLeftOn() {
        val left = ShareState.Off(left = true)
        assertEquals(ShareWord.Left, said(on, ShareState.Stopping, left).last())
        assertEquals("whatever ended it", ShareWord.Left, said(on, ShareState.Stopping, left.copy(why = ShareEnd.VpnOff)).last())
        assertEquals("a check too: nobody else says it", ShareWord.Left, said(ShareState.Starting, ShareState.Stopping, left, trial = true).last())
        assertEquals(ShareWord.LeftPast, said(ShareState.Lost()).last())
        // the user has switched it off by hand, or takes it back with a tap
        assertNull(said(on, left, ShareState.Off()).last())
        assertNull(said(ShareState.Lost(), ShareState.Off(ShareEnd.HelperGone)).last())
        for (before in listOf(left, ShareState.Lost())) assertEquals(ShareWord.Shared, said(before, ShareState.Starting, on).last())
        // and the next end is said again
        for (before in listOf(left, ShareState.Lost())) {
            assertEquals(ShareWord.NotStarted, said(before, ShareState.Off(), ShareState.Starting, ShareState.Off(ShareEnd.NoCore)).last())
            assertEquals(ShareWord.Left, said(before, ShareState.Starting, on, ShareState.Stopping, left).last())
        }
    }

    @Test
    fun aHotspotLeftOnThatCannotBeTakenBackSaysWhy() {
        for ((lacks, word) in mapOf(
            ShareEnd.NeedsWifi to ShareWord.NeedsWifi, ShareEnd.NeedsDebugging to ShareWord.SetUp, ShareEnd.NotSetUp to ShareWord.SetUp,
        )) {
            val again = arrayOf(ShareState.Lost(), ShareState.Starting, ShareState.Stopping, ShareState.Lost(lacks))
            assertEquals("$lacks", word, said(*again).last())
            // each time it is asked for
            assertEquals("$lacks", word, said(*again, ShareState.Starting, ShareState.Stopping, ShareState.Lost(lacks)).last())
        }
        // the set-up's check of such a phone: the set-up says it
        val teller = ShareTeller()
        teller.next(ShareState.Lost(), trial = false)
        teller.next(ShareState.Starting, trial = true)
        assertNull(teller.next(ShareState.Lost(ShareEnd.NeedsWifi), trial = true))
    }

    @Test
    fun theCheckLeavesItsEndsToTheSetUp() {
        for (end in ShareEnd.entries + null) assertNull("$end", said(ShareState.Starting, ShareState.Off(end), trial = true).last())
    }

    @Test
    fun aPhoneIsGivenUpAfterTwoChecksPastTheVpn() {
        fun checks(vararg ends: ShareEnd?) = said(*ends.flatMap { listOf(ShareState.Starting, ShareState.Off(it)) }.toTypedArray(), trial = true).last()
        assertNull(checks(ShareEnd.NotOurs))
        assertEquals(ShareWord.NotAllowed, checks(ShareEnd.NotOurs, ShareEnd.NotOurs))
        // one that says nothing of the way is no check between them
        assertEquals(ShareWord.NotAllowed, checks(ShareEnd.NotOurs, ShareEnd.NeedsWifi, null, ShareEnd.NotOurs))
        assertNull(checks(ShareEnd.NotOurs, ShareEnd.Worked, ShareEnd.NotOurs))
        assertNull("said once", checks(ShareEnd.NotOurs, ShareEnd.NotOurs, ShareEnd.NeedsWifi))
    }

    private val fresh = ShareFacts(developer = Told.Off, wifi = true, wireless = Told.Off, paired = false, notifications = true, nearby = true)
    private fun marks(setup: ShareSetup) = listOf(setup.developer, setup.wireless, setup.code)
    private val done = SetupMark.Done
    private val current = SetupMark.Current
    private val waiting = SetupMark.Waiting

    @Test
    fun theSetUpStepByStep() {
        fun at(facts: ShareFacts, trial: ShareTrial? = null) = shareSetup(facts, trial)
        assertEquals(ShareSetup(current, waiting, waiting), at(fresh))
        val second = fresh.copy(developer = Told.On)
        assertEquals(ShareSetup(done, current, waiting), at(second))
        assertEquals(SetupEnd.NoWifi, at(second.copy(wifi = false)).end)
        val third = second.copy(wireless = Told.On)
        assertEquals(ShareSetup(done, done, current), at(third))
        assertEquals(CodeNeeds.Notifications, at(third.copy(notifications = false, nearby = false)).needs)
        assertEquals(CodeNeeds.Nearby, at(third.copy(nearby = false)).needs)
        val paired = third.copy(paired = true)
        assertEquals(ShareSetup(done, done, done, SetupEnd.Checking), at(paired))
        assertEquals(SetupEnd.Checking, at(paired, ShareTrial()).end)
        assertEquals(SetupEnd.Ready, at(paired, ShareTrial(over = true, end = ShareEnd.Worked)).end)
        assertEquals(SetupEnd.ReadyByHand, at(paired, ShareTrial(over = true, end = ShareEnd.Refused)).end)
    }

    /** Android 17 tells an app «0» whatever the switch is, and a «1» too early; every older one tells the truth. */
    @Test
    fun whatThePhoneTellsOfItsSwitches() {
        for (sdk in listOf(33, 36)) {
            assertEquals(Told.On, told(true, sdk))
            assertEquals(Told.Off, told(false, sdk))
        }
        for (sdk in listOf(37, 38)) {
            assertEquals(Told.Unknown, told(true, sdk))
            assertEquals(Told.Unknown, told(false, sdk))
        }
    }

    private val hidden = fresh.copy(developer = Told.Unknown, wireless = Told.Unknown)

    /** The developer options have been on for years, and the phone does not say so. */
    @Test
    fun theFirstStepOnAPhoneThatDoesNotSay() {
        assertEquals(ShareSetup(current, waiting, waiting, unseen = true), shareSetup(hidden, null))
        assertFalse("a phone that says is not asked", shareSetup(fresh, null, passed = true).unseen)
        assertEquals("and is not passed by a word", current, shareSetup(fresh, null, passed = true).developer)
        // on by the user's word, then the debugging's port and the code
        assertEquals(ShareSetup(done, current, waiting, unseen = true), shareSetup(hidden, null, passed = true))
        assertEquals("and back", ShareSetup(current, waiting, waiting, unseen = true), shareSetup(hidden, null, passed = false))
        assertEquals(ShareSetup(done, done, current), shareSetup(hidden.copy(wireless = Told.On), null))
        assertEquals(SetupEnd.Checking, shareSetup(hidden.copy(developer = Told.On, wireless = Told.On, paired = true), null).end)
        assertEquals(SetupEnd.NoWifi, shareSetup(hidden.copy(wifi = false), null, passed = true).end)
    }

    @Test
    fun aPhoneThatWasSetUpIsNotSentBackToTheFirstStep() {
        val paired = hidden.copy(paired = true)
        assertEquals(ShareSetup(done, current, done, again = true, unseen = true), shareSetup(paired, null))
        assertEquals("unless the user says so", current, shareSetup(paired, null, passed = false).developer)
        assertEquals("a port that is there knows better", done, shareSetup(paired.copy(wireless = Told.On), null, passed = false).developer)
        assertEquals("csqtt switches it on itself", SetupEnd.Checking, shareSetup(paired.copy(itself = true), null).end)
        for (trial in ShareEnd.entries.map { ShareTrial(over = true, end = it) }) assertEquals("$trial", done, shareSetup(paired, trial).developer)
        // the phone forgot csqtt: the start has just found the debugging's port, and the code is what is missing
        assertEquals(ShareSetup(done, done, current, forgot = true), shareSetup(hidden.copy(wireless = Told.On, forgot = true), null))
        assertEquals(done, shareSetup(hidden.copy(forgot = true), null).developer)
        assertEquals("one that says it is off is", current, shareSetup(paired.copy(developer = Told.Off), null).developer)
    }

    @Test
    fun theDebuggingsPortIsNotFoundWithoutThePermission() {
        val without = hidden.copy(nearby = false)
        assertEquals(ShareSetup(done, current, waiting, needs = CodeNeeds.Nearby), shareSetup(without, null, passed = true))
        assertEquals("first the first step", ShareSetup(current, waiting, waiting, unseen = true), shareSetup(without, null))
        assertNull("a phone that says it is off", shareSetup(without.copy(wireless = Told.Off), null, passed = true).needs)
    }

    /** csqtt switched it on, the port did not come in time; the user's late «yes» brings it. */
    @Test
    fun aPortThatComesLate() {
        val off = hidden.copy(paired = true, itself = true)
        val trial = ShareTrial(over = true, end = ShareEnd.DebuggingUnseen)
        assertEquals(listOf(done, current, done), marks(shareSetup(off, trial)))
        assertFalse(trialIsStale(off, trial))
        assertTrue(trialIsStale(off.copy(wireless = Told.On), trial))
    }

    @Test
    fun whatIsSaidOfUsbDebuggingOnceTheSharingIsOff() {
        assertEquals(ShareAsk.OFF, ShareAsk.off(Told.On))
        assertEquals(ShareAsk.OFF_UNSEEN, ShareAsk.off(Told.Unknown))
        assertNull(ShareAsk.off(Told.Off))
        assertEquals(
            "кабель не подключён, отладка по USB — не видно, режим разработчика — не видно, экран включён",
            HelperEnd(cable = false, usbDebugging = Told.Unknown, developer = Told.Unknown, screen = true).words(),
        )
    }

    @Test
    fun aCheckThatFailedIsNoAnswer() {
        val paired = ShareFacts(developer = Told.On, wifi = true, wireless = Told.On, paired = true, notifications = true, nearby = true)
        // null: the user broke it off
        for (end in ShareEnd.entries - ShareEnd.Worked - ShareEnd.Refused + null) {
            assertEquals("$end", SetupEnd.Again, shareSetup(paired, ShareTrial(over = true, end = end)).end)
        }
        fun miss(end: ShareEnd) = shareSetup(paired, ShareTrial(over = true, end = end)).miss
        for (end in listOf(ShareEnd.NoPort, ShareEnd.NoAnswer)) assertEquals("$end", CheckMiss.Debugging, miss(end))
        assertEquals(CheckMiss.PastVpn, miss(ShareEnd.NotOurs))
        for (end in listOf(ShareEnd.NoWay, ShareEnd.HelperFailed, ShareEnd.NoNetwork)) assertEquals("$end", CheckMiss.Other, miss(end))
        // what it lacked is asked for again, where the phone says it is missing
        assertEquals(listOf(done, current, done), marks(shareSetup(paired.copy(wireless = Told.Off), ShareTrial(over = true, end = ShareEnd.NeedsDebugging))))
        assertEquals(listOf(done, done, current), marks(shareSetup(paired.copy(paired = false), ShareTrial(over = true, end = ShareEnd.NotSetUp))))
    }

    @Test
    fun aStepDoneAgainIsCheckedAnew() {
        val paired = ShareFacts(developer = Told.On, wifi = true, wireless = Told.On, paired = true, notifications = true, nearby = true)
        for ((end, lacking) in mapOf(
            ShareEnd.NeedsDebugging to paired.copy(wireless = Told.Off), ShareEnd.NeedsWifi to paired.copy(wireless = Told.Off, wifi = false),
            ShareEnd.NotSetUp to paired.copy(paired = false),
            ShareEnd.NoPort to paired.copy(wireless = Told.Off), ShareEnd.NoAnswer to paired.copy(wireless = Told.Off),
        )) {
            val trial = ShareTrial(over = true, end = end)
            assertTrue("$end", trialIsStale(lacking, trial))
            assertFalse("$end: nothing is missing, so the user asks", trialIsStale(paired, trial))
        }
        // one that had its hotspot on may have taken the Wi-Fi itself
        for (end in ShareEnd.entries - DEBUGGING_ENDS - ShareEnd.NeedsWifi - ShareEnd.NotSetUp + null) {
            val trial = ShareTrial(over = true, end = end)
            assertFalse("$end", trialIsStale(paired.copy(wireless = Told.Off), trial))
        }
        assertFalse(trialIsStale(paired.copy(wireless = Told.Off), null))
        assertFalse(trialIsStale(paired, ShareTrial()))
    }

    @Test
    fun aPhoneThatWasSetUpAndLacksThePermission() {
        // Android 17: as an update to it leaves the phone, or the user's own hand
        val setup = shareSetup(ShareFacts(developer = Told.On, wifi = true, wireless = Told.On, paired = true, notifications = false, nearby = false), null)
        assertEquals(ShareSetup(done, done, current, needs = CodeNeeds.Nearby), setup)
    }

    @Test
    fun theCheckTakesTheWifiAndSaysItsOwn() {
        // a phone that cannot be in a Wi-Fi and be one: its debugging goes with the network while the hotspot is tried
        val without = ShareFacts(developer = Told.On, wifi = false, wireless = Told.Off, paired = true, notifications = true, nearby = true)
        assertEquals(SetupEnd.Checking, shareSetup(without, ShareTrial()).end)
        assertEquals(SetupEnd.Ready, shareSetup(without, ShareTrial(over = true, end = ShareEnd.Worked)).end)
    }

    @Test
    fun afterARestartOfThePhone() {
        val setup = shareSetup(ShareFacts(developer = Told.On, wifi = true, wireless = Told.Off, paired = true, notifications = true, nearby = true), null)
        assertEquals(ShareSetup(done, current, done, again = true), setup)
    }

    @Test
    fun aPhoneThatKeepsTheRightIsToldHowToGiveIt() {
        val off = ShareFacts(developer = Told.On, wifi = true, wireless = Told.Off, paired = true, notifications = true, nearby = true, keeps = true)
        assertTrue(shareSetup(off, null).hint)
        // not where csqtt has the right, not in the first set-up, not on another maker's phone, and not once the debugging is on
        val on = ShareTrial(over = true, end = ShareEnd.NoAnswer)
        assertFalse(shareSetup(off.copy(itself = true), on).hint)
        assertEquals(current, shareSetup(off.copy(itself = true), on).wireless)
        assertFalse(shareSetup(off.copy(paired = false), null).hint)
        assertFalse(shareSetup(off.copy(keeps = false), null).hint)
        assertFalse(shareSetup(off.copy(wireless = Told.On), null).hint)
        for (maker in listOf("OnePlus", "OPPO", "realme")) assertTrue(maker, keepsRight(maker))
        for (maker in listOf("Google", "samsung", "Xiaomi", "")) assertFalse(maker, keepsRight(maker))
    }

    @Test
    fun theHelpersEndIsSaidWithThePhoneAsItWas() {
        assertEquals(
            "кабель подключён, отладка по USB выключена, режим разработчика включён, экран выключен",
            HelperEnd(cable = true, usbDebugging = Told.Off, developer = Told.On, screen = false).words(),
        )
        assertEquals(
            "кабель не подключён, отладка по USB включена, режим разработчика выключен, экран включён",
            HelperEnd(cable = false, usbDebugging = Told.On, developer = Told.Off, screen = true).words(),
        )
        assertEquals(
            "кабель подключён, отладка по USB включена, режим разработчика выключен, экран выключен",
            HelperEnd(cable = true, usbDebugging = Told.On, developer = Told.Off, screen = false).words(),
        )
    }

    @Test
    fun whatCsqttSwitchesOnItselfIsNotAskedFor() {
        val off = ShareFacts(developer = Told.On, wifi = true, wireless = Told.Off, paired = true, notifications = true, nearby = true, itself = true)
        assertEquals(SetupEnd.Checking, shareSetup(off, null).end)
        // not without a network, a pairing or the developer options
        assertEquals(current, shareSetup(off.copy(wifi = false), null).wireless)
        assertEquals(current, shareSetup(off.copy(paired = false), null).wireless)
        assertEquals(current, shareSetup(off.copy(developer = Told.Off), null).developer)
        // it did not come on: the user is asked, and csqtt does not go on trying meanwhile
        for (end in DEBUGGING_ENDS) {
            val trial = ShareTrial(over = true, end = end)
            assertEquals("$end", listOf(done, current, done), marks(shareSetup(off, trial)))
            assertFalse("$end", trialIsStale(off, trial))
            // switched on after all, by a late «yes» to the phone's question: looked at again. One that is on and silent waits for the user
            assertEquals("$end", end == ShareEnd.NeedsDebugging || end == ShareEnd.DebuggingUnseen, trialIsStale(off.copy(wireless = Told.On), trial))
        }
        // what failed was something else: the debugging is not to blame
        assertEquals(SetupEnd.Again, shareSetup(off, ShareTrial(over = true, end = ShareEnd.HelperFailed)).end)
        val noWifi = ShareTrial(over = true, end = ShareEnd.NeedsWifi)
        assertTrue("tried again as the Wi-Fi is back", trialIsStale(off.copy(wifi = false), noWifi))
    }

    @Test
    fun aPhoneThatForgotCsqtt() {
        val facts = ShareFacts(developer = Told.On, wifi = true, wireless = Told.On, paired = false, notifications = true, nearby = true, forgot = true)
        val setup = shareSetup(facts, ShareTrial(over = true, end = ShareEnd.NotSetUp))
        assertEquals(ShareSetup(done, done, current, forgot = true), setup)
        assertFalse("paired again", shareSetup(facts.copy(paired = true), null).forgot)
    }

    @Test
    fun theHotspotsName() {
        assertEquals(ShareNet("сеть", "пароль12"), phoneNet(on))
        assertEquals(ShareNet("сеть", ""), phoneNet(on.copy(password = null)))
        for (name in listOf(null, "", "<unknown ssid>")) assertNull(phoneNet(on.copy(name = name)))
        assertTrue(sharePasswordFits(""))
        assertFalse(sharePasswordFits("1234567"))
        assertTrue(sharePasswordFits("12345678"))
        assertFalse(sharePasswordFits("1".repeat(64)))
        assertFalse("a log line of it holds no password", ShareNet("a", "секрет-пароль").toString().contains("секрет"))
    }

    @Test
    fun theTypedNetworkIsInNoCopyOfTheSettings() {
        val kept = mutablePreferencesOf(stringPreferencesKey("share_net") to "enc:MyPhone\nk7mw4qzt", stringSetPreferencesKey("share_wifis") to setOf("a1b2c3"), stringPreferencesKey("theme_mode") to "dark")
        val json = StoreBackup.encode(kept, serverSecrets = true, decrypt = { it?.removePrefix("enc:") }, exportedAt = 1L)
        assertTrue("theme_mode" in json)
        for (part in listOf("share_net", "k7mw4qzt", "MyPhone", "share_wifis", "a1b2c3")) assertFalse(part, part in json)
    }

    @Test
    fun theTunnelsNoticeIsPostedAgainAsDevicesComeAndGo() {
        val notice = tunnelNoticeFor(ConnectionState.Connected(20), "", 20, 20)
        assertFalse(NoticeParts(notice, "Дом", 1L, "раздача: 1 устройство").said == NoticeParts(notice, "Дом", 1L, "раздача: 2 устройства").said)
        assertFalse(NoticeParts(notice, "Дом", 1L, "раздача включена").said == NoticeParts(notice, "Дом", 1L).said)
    }

    @Test
    fun theQrCodeIsReadBack() {
        for (net in listOf(
            ShareNet("MyPhone", "k7mw4qzt"), ShareNet("Мой телефон", "k7mw4qzt"), ShareNet("""a;b,c:"d\e""", """p;,:"\ w8 $1"""), ShareNet("Открытая", ""),
            ShareNet("я".repeat(16), "x".repeat(63)),
        )) {
            val code = checkNotNull(qrOf(wifiQrText(net)))
            // 4 dots a square and the border the screen leaves
            val side = (code.width + 6) * 4
            val dots = IntArray(side * side) { at ->
                val x = at % side / 4 - 3
                val y = at / side / 4 - 3
                if (x in 0 until code.width && y in 0 until code.height && code.get(x, y).toInt() == 1) 0x101216 else 0xFFFFFF
            }
            val read = MultiFormatReader().decode(
                BinaryBitmap(HybridBinarizer(RGBLuminanceSource(side, side, dots))),
                mapOf(DecodeHintType.POSSIBLE_FORMATS to listOf(BarcodeFormat.QR_CODE), DecodeHintType.TRY_HARDER to true),
            )
            val wifi = ResultParser.parseResult(read) as WifiParsedResult
            assertEquals(net.name, wifi.ssid)
            assertEquals(net.password, wifi.password.orEmpty())
            assertEquals(if (net.password.isEmpty()) "nopass" else "WPA", wifi.networkEncryption)
        }
    }
}

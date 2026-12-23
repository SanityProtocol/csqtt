package com.csqtt.client

import androidx.datastore.preferences.core.mutablePreferencesOf
import androidx.datastore.preferences.core.stringPreferencesKey
import com.csqtt.client.ui.share.qrOf
import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.MultiFormatReader
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.client.result.ResultParser
import com.google.zxing.client.result.WifiParsedResult
import com.google.zxing.common.HybridBinarizer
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
        for (state in listOf(ShareState.Starting, ShareState.ByHand, ShareState.Stopping)) assertEquals(ShareLook.Turning, shareLook(state, outside = true))
        assertEquals(ShareLook.On(3), shareLook(on.copy(devices = 3), outside = false))
        // with csqtt alive the devices of a lost hotspot are in the VPN; with csqtt gone they were not
        assertEquals(ShareLook.Left, shareLook(ShareState.Lost(past = false), outside = false))
        assertEquals(ShareLook.Outside, shareLook(ShareState.Lost(past = true), outside = false))
    }

    private fun said(vararg states: ShareState, trial: Boolean = false) = ShareTeller().let { teller -> states.map { teller.next(it, trial) } }

    @Test
    fun aSharingIsSaidOnce() {
        assertEquals(
            listOf(null, ShareWord.Shared, null, null, null, null, ShareWord.Shared),
            said(ShareState.Starting, on, on.copy(devices = 1), ShareState.Stopping, ShareState.Off(), ShareState.Starting, on),
        )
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
        assertEquals(ShareWord.Left, said(on, ShareState.Stopping, ShareState.Lost(past = false)).last())
        assertEquals(ShareWord.LeftPast, said(ShareState.Lost(past = true)).last())
        // the user has switched it off by hand, or takes it back with a tap
        assertNull(said(on, ShareState.Lost(past = false), ShareState.Off(ShareEnd.HelperGone)).last())
        assertEquals(ShareWord.Shared, said(ShareState.Lost(past = true), ShareState.Starting, on).last())
        // and the next end is said again
        assertEquals(ShareWord.NotStarted, said(ShareState.Lost(past = true), ShareState.Off(ShareEnd.HelperGone), ShareState.Starting, ShareState.Off(ShareEnd.NoCore)).last())
    }

    @Test
    fun aHotspotLeftOnThatCannotBeTakenBackSaysWhy() {
        for (past in listOf(true, false)) for ((lacks, word) in mapOf(
            ShareEnd.NeedsWifi to ShareWord.NeedsWifi, ShareEnd.NeedsDebugging to ShareWord.SetUp, ShareEnd.NotSetUp to ShareWord.SetUp,
        )) {
            val again = arrayOf(ShareState.Lost(past), ShareState.Starting, ShareState.Stopping, ShareState.Lost(past, lacks))
            assertEquals("$lacks", word, said(*again).last())
            // each time it is asked for
            assertEquals("$lacks", word, said(*again, ShareState.Starting, ShareState.Stopping, ShareState.Lost(past, lacks)).last())
        }
        // the set-up's check of such a phone: the set-up says it, unless the check itself lost the hotspot
        val teller = ShareTeller()
        teller.next(ShareState.Lost(past = false), trial = false)
        teller.next(ShareState.Starting, trial = true)
        assertNull(teller.next(ShareState.Lost(past = false, lacks = ShareEnd.NeedsWifi), trial = true))
        assertEquals(ShareWord.Left, said(ShareState.Starting, ShareState.Stopping, ShareState.Lost(past = false), trial = true).last())
    }

    @Test
    fun theCheckLeavesItsEndsToTheSetUp() {
        for (end in ShareEnd.entries + null) {
            assertEquals("$end", ShareWord.NotAllowed.takeIf { end == ShareEnd.NotOurs }, said(ShareState.Starting, ShareState.Off(end), trial = true).last())
        }
    }

    private val fresh = ShareFacts(developer = false, wifi = true, wireless = false, paired = false, notifications = true, nearby = true)
    private fun marks(setup: ShareSetup) = listOf(setup.developer, setup.wireless, setup.code)
    private val done = SetupMark.Done
    private val current = SetupMark.Current
    private val waiting = SetupMark.Waiting

    @Test
    fun theSetUpStepByStep() {
        fun at(facts: ShareFacts, trial: ShareTrial? = null) = shareSetup(facts, trial)
        assertEquals(ShareSetup(current, waiting, waiting), at(fresh))
        val second = fresh.copy(developer = true)
        assertEquals(ShareSetup(done, current, waiting), at(second))
        assertEquals(SetupEnd.NoWifi, at(second.copy(wifi = false)).end)
        val third = second.copy(wireless = true)
        assertEquals(ShareSetup(done, done, current), at(third))
        assertEquals(CodeNeeds.Notifications, at(third.copy(notifications = false, nearby = false)).needs)
        assertEquals(CodeNeeds.Nearby, at(third.copy(nearby = false)).needs)
        val paired = third.copy(paired = true)
        assertEquals(ShareSetup(done, done, done, SetupEnd.Checking), at(paired))
        assertEquals(SetupEnd.Checking, at(paired, ShareTrial()).end)
        assertEquals(SetupEnd.Ready, at(paired, ShareTrial(over = true, end = ShareEnd.Worked)).end)
        assertEquals(SetupEnd.ReadyByHand, at(paired, ShareTrial(over = true, end = ShareEnd.Refused)).end)
    }

    @Test
    fun aCheckThatFailedIsNoAnswer() {
        val paired = ShareFacts(developer = true, wifi = true, wireless = true, paired = true, notifications = true, nearby = true)
        // null: the user broke it off
        for (end in ShareEnd.entries - ShareEnd.Worked - ShareEnd.Refused + null) {
            assertEquals("$end", SetupEnd.Again, shareSetup(paired, ShareTrial(over = true, end = end)).end)
        }
        // what it lacked is asked for again, where the phone says it is missing
        assertEquals(listOf(done, current, done), marks(shareSetup(paired.copy(wireless = false), ShareTrial(over = true, end = ShareEnd.NeedsDebugging))))
        assertEquals(listOf(done, done, current), marks(shareSetup(paired.copy(paired = false), ShareTrial(over = true, end = ShareEnd.NotSetUp))))
    }

    @Test
    fun aStepDoneAgainIsCheckedAnew() {
        val paired = ShareFacts(developer = true, wifi = true, wireless = true, paired = true, notifications = true, nearby = true)
        for ((end, lacking) in mapOf(
            ShareEnd.NeedsDebugging to paired.copy(wireless = false), ShareEnd.NeedsWifi to paired.copy(wireless = false, wifi = false),
            ShareEnd.NotSetUp to paired.copy(paired = false),
        )) {
            val trial = ShareTrial(over = true, end = end)
            assertTrue("$end", trialIsStale(shareSetup(lacking, trial), trial))
            assertFalse("$end: nothing is missing, so the user asks", trialIsStale(shareSetup(paired, trial), trial))
        }
        // one that had its hotspot on may have taken the Wi-Fi itself
        for (end in ShareEnd.entries - ShareEnd.NeedsDebugging - ShareEnd.NeedsWifi - ShareEnd.NotSetUp + null) {
            val trial = ShareTrial(over = true, end = end)
            assertFalse("$end", trialIsStale(shareSetup(paired.copy(wireless = false), trial), trial))
        }
        assertFalse(trialIsStale(shareSetup(paired.copy(wireless = false), null), null))
        assertFalse(trialIsStale(shareSetup(paired, ShareTrial()), ShareTrial()))
    }

    @Test
    fun aPhoneThatWasSetUpAndLacksThePermission() {
        // Android 17: as an update to it leaves the phone, or the user's own hand
        val setup = shareSetup(ShareFacts(developer = true, wifi = true, wireless = true, paired = true, notifications = false, nearby = false), null)
        assertEquals(ShareSetup(done, done, current, needs = CodeNeeds.Nearby), setup)
    }

    @Test
    fun theCheckTakesTheWifiAndSaysItsOwn() {
        // a phone that cannot be in a Wi-Fi and be one: its debugging goes with the network while the hotspot is tried
        val without = ShareFacts(developer = true, wifi = false, wireless = false, paired = true, notifications = true, nearby = true)
        assertEquals(SetupEnd.Checking, shareSetup(without, ShareTrial()).end)
        assertEquals(SetupEnd.Ready, shareSetup(without, ShareTrial(over = true, end = ShareEnd.Worked)).end)
    }

    @Test
    fun afterARestartOfThePhone() {
        val setup = shareSetup(ShareFacts(developer = true, wifi = true, wireless = false, paired = true, notifications = true, nearby = true), null)
        assertEquals(ShareSetup(done, current, done, again = true), setup)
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
        val kept = mutablePreferencesOf(stringPreferencesKey("share_net") to "enc:MyPhone\nk7mw4qzt", stringPreferencesKey("theme_mode") to "dark")
        val json = StoreBackup.encode(kept, serverSecrets = true, decrypt = { it?.removePrefix("enc:") }, exportedAt = 1L)
        assertTrue("theme_mode" in json)
        for (part in listOf("share_net", "k7mw4qzt", "MyPhone")) assertFalse(part, part in json)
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

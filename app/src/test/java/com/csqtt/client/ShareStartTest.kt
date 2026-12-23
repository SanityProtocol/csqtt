package com.csqtt.client

import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** The helper's start over the phone's own Wireless debugging (card p3-share-helper), against a phone of the test's. */
class ShareStartTest {
    @Test
    fun aWifiHotspotAmongWhatThePhoneShares() {
        for (name in listOf("wlan0", "wlan1", "wlan2", "swlan0", "ap0", "ap_br_wlan1", "softap0"))
            assertEquals(name, true, ShareManager.wifiIsShared(listOf(name)))
        for (name in listOf("rndis0", "usb0", "ncm0", "bt-pan", "eth0"))
            assertEquals(name, false, ShareManager.wifiIsShared(listOf(name)))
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
        override fun justPaired() = pairedNow
        override fun onWifi() = wifi
        var wireless = false
        override fun wirelessOn() { wireless = true }
        override fun wirelessBack() { wireless = false }
        override suspend fun connectPort() = if (debugging && wifi) ports.next() else null
        override suspend fun start(port: Int, key: String): AdbAnswer {
            asked += port
            return AdbAnswer(if (answers.size > 1) answers.removeAt(0) else answers.single())
        }
        override suspend fun arrived() = arrives
        override suspend fun settled() = if (survives.size > 1) survives.removeAt(0) else survives.single()
        override suspend fun pause(ms: Long) { waited += ms }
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
        assertEquals(ShareEnd.HelperFailed, startShareHelper(Phone(AdbAnswer.Result.Done).apply { arrives = false }))
        assertEquals(ShareEnd.HelperFailed, startShareHelper(Phone(AdbAnswer.Result.Failed)))
        val refusing = Phone(AdbAnswer.Result.Refused)
        assertEquals(ShareEnd.NeedsDebugging, startShareHelper(refusing))
        assertEquals(4, refusing.asked.size)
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
        assertTrue(File(app, "proguard-rules.pro").readText().contains("-keep class ${ShareHelper::class.java.name} {"))
        assertTrue("the trial screen is in a release", !manifest.contains("ShareTry"))
        val command = coreBaseCommand("core", TunnelParams(peer = "203.0.113.7:56000", vkHashes = "a", workersPerHash = 10, port = 9000), 10, "vkcalls", ShareLink.SOCKET)
        assertEquals(ShareLink.SOCKET, command[command.indexOf("-share-uds") + 1])
    }
}

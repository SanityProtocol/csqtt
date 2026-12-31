package com.csqtt.client

import com.csqtt.client.Store253Snapshots.load
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File

/** Card p3-proxy-run: a run of «Только прокси» leaves the phone's VPN to another app. */
class ProxyRunTest {
    private val encrypt = { value: String -> "enc:$value" }
    private val decrypt = { stored: String? -> stored?.takeIf { it.startsWith("enc:") }?.removePrefix("enc:") }
    private val proxy = ProxyAccess(27788, "proxy-password-1")
    private val empty = """{"strings": {}, "ints": {}, "booleans": {}, "longs": {}}"""

    private fun params(proxy: ProxyAccess?) =
        TunnelParams(peer = "203.0.113.7:56000", vkHashes = "a", workersPerHash = 10, port = 9000, connectionPassword = "tunnel", proxy = proxy)

    // ---- the phone's VPN is not touched

    @Test
    fun `a proxy run tells its core and starts no VPN service`() {
        for (next in listOf(false, true)) {
            var told: ProxyAccess? = null
            ProxyMode.open(proxy, next, configured = true, tellCore = { told = it }, startVpn = { fail("the VPN service was started") })
            assertEquals(proxy, told)
            // before its own config the core does not know its address in the tunnel: the port stays shut
            ProxyMode.open(proxy, next, configured = false, tellCore = { fail("too early") }, startVpn = { fail("the VPN service was started") })
        }
    }

    @Test
    fun `a VPN run on its way to the proxy asks for no interface again`() {
        ProxyMode.open(null, next = true, configured = true, tellCore = { fail("the old core is no proxy") }, startVpn = { fail("the other app's VPN was taken") })
    }

    @Test
    fun `a VPN run starts its service as before`() {
        var started = 0
        for (configured in listOf(true, false)) ProxyMode.open(null, next = false, configured, tellCore = { fail("no proxy") }, startVpn = { started++ })
        assertEquals(2, started)
    }

    /** The manager with a run that took [proxy], put there as a start puts it. */
    private fun withRun(proxy: ProxyAccess?, then: () -> Unit) {
        val install = TunnelManager::class.java.getDeclaredMethod("installRun", RunRead::class.java, TunnelParams::class.java).apply { isAccessible = true }
        install.invoke(TunnelManager, null, params(proxy))
        try {
            then()
        } finally {
            install.invoke(TunnelManager, null, null)
            TunnelManager.vpnReady.value = false
        }
    }

    /** Everything our VPN service can say of an interface that went: nothing of it may stop the run or make it look off. */
    private fun interfaceGoes() {
        TunnelManager.onVpnTerminalFailure("отозвано", VpnFailureKind.PermissionRevoked)
        TunnelManager.onVpnTerminalFailure("не построен")
        for (kind in VpnFailureKind.entries) TunnelManager.onVpnRecoverableFailure("нет", kind)
        assertNull(TunnelManager.failure.value)
    }

    @Test
    fun `the late words of our interface do not reach a proxy run`() = withRun(proxy) {
        TunnelManager.vpnReady.value = true
        TunnelManager.onVpnInterfaceStopped()
        interfaceGoes()
        assertTrue("the port listens", TunnelManager.vpnReady.value)
        TunnelManager.vpnReady.value = false
        TunnelManager.onVpnInterfaceReady("10.8.0.1")
        TunnelManager.onRoutingUpdated()
        assertFalse("an interface is not the port", TunnelManager.vpnReady.value)
    }

    @Test
    fun `the other app takes the VPN while the switch to the proxy is under way`() = withRun(null) {
        TunnelManager.switchesTo(proxy)
        TunnelManager.vpnReady.value = true
        interfaceGoes()
        TunnelManager.onVpnInterfaceStopped()
        assertFalse("the old run's interface is gone, and it says so", TunnelManager.vpnReady.value)
        TunnelManager.onVpnInterfaceReady("10.8.0.1")
        assertFalse(TunnelManager.vpnReady.value)
    }

    @Test
    fun `Android's VPN question is not even prepared for a proxy`() {
        assertNull(ProxyMode.vpnQuestion(proxy = true) { fail("prepare() takes the VPN from the other app") })
        assertEquals("ask", ProxyMode.vpnQuestion(proxy = false) { "ask" })
        assertNull(ProxyMode.vpnQuestion<String>(proxy = false) { null })
    }

    @Test
    fun `nothing goes round the door and the question`() {
        val sources = listOf(File("app/src/main/java/com/csqtt/client"), File("src/main/java/com/csqtt/client")).first(File::isDirectory)
        fun lines(what: String) = sources.walk().filter { it.extension == "kt" }.flatMap { file ->
            file.readLines().map(String::trim).filter { it.contains(what) && !it.startsWith("*") && !it.startsWith("/") }.map { file.name to it }
        }.toList()

        val prepares = lines("VpnService.prepare(")
        assertEquals(prepares.toString(), setOf("VpnStart.kt", "TunVpnService.kt", "TunnelQuickActions.kt"), prepares.map { it.first }.toSet())
        assertEquals(3, prepares.size)
        assertTrue(prepares.single { it.first == "TunnelQuickActions.kt" }.second.contains("ProxyMode.vpnQuestion("))
        val asked = lines("vpnConsent(context)").filter { it.first == "VpnStart.kt" }
        // the start's, and the look at the answer to a question that was asked
        assertEquals(asked.toString(), 2, asked.size)
        assertEquals(1, asked.count { it.second.contains("ProxyMode.vpnQuestion(") })

        val manager = File(sources, "TunnelManager.kt").readText()
        // three makers of an interface and one stop; each maker goes through the door
        assertEquals(4, Regex("TunVpnService::class").findAll(manager).count())
        assertEquals(3, Regex("""startTunVpnService\(ctx, """).findAll(manager).count())
        assertEquals(1, Regex("""startVpn = \{ context\.startService\(intent\) \}""").findAll(manager).count())
        assertTrue(manager.contains("stopVpn = { if (!proxyRun) stopVpnInterface("))
        assertTrue("our interface goes before the core starts", manager.contains("        if (params.proxy != null) {\n            leaveVpn(context)\n"))
        assertTrue(manager.contains("event.error == null -> onProxyListening()\n                    else -> handleCriticalError(StopCause.proxyPort("))
        assertTrue(manager.contains("configured = tunconfThisProcess.value,"))
        assertTrue("a core that starts during the wait is paused", manager.contains("ProxyMode.startPaused(waits = { waitsFor.value != null }, gate = pausedForNoNetwork)"))

        val service = File(sources, "TunnelService.kt").readText()
        // a start, and what a restore begins: each follows this app's own network by the mode it read
        assertEquals(2, Regex("""followOwnNetwork\(read\.proxy != null\)""").findAll(service).count())
        assertEquals(2, Regex("""followOwnNetwork\(false\)""").findAll(service).count())
        // the first start waits before it has a run: its notice changes its reason all the same
        assertTrue(service.contains("foregroundStarted && TunnelManager.proxyShown.value) updateNotification("))
        assertTrue(service.contains("if (switching) TunnelManager.switchesTo(read.proxy)"))
        assertTrue(service.contains("Boolean = !capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)"))
    }

    // ---- the core's start

    @Test
    fun `the core gets the proxy in place of the interface and its password in the environment alone`() {
        val command = coreBaseCommand("core", params(proxy), 10, "vkcalls", ShareLink.SOCKET)
        assertTrue("-proxy" in command)
        assertFalse("-tun-uds" in command)
        assertFalse("its guests need the interface", "-share-uds" in command)
        assertFalse(command.any { it.contains(proxy.password) })
        assertEquals(proxy.password, coreSecretEnv("tunnel", listOf("a"), "", proxy.password)["CSQTT_PROXY_PASSWORD"])

        val vpn = coreBaseCommand("core", params(null), 10, "vkcalls")
        assertFalse("-proxy" in vpn)
        assertEquals("csqtt_tun_uds", vpn[vpn.indexOf("-tun-uds") + 1])
        assertFalse("CSQTT_PROXY_PASSWORD" in coreSecretEnv("tunnel", listOf("a")))
    }

    @Test
    fun `the core is told the port and only resolvers in the tunnel`() {
        assertEquals("PROXY|27788|10.8.0.1,1.1.1.1", ProxyMode.command(27788, listOf("10.8.0.1", "1.1.1.1")))
        fun asks(settings: VpnSettings, server: String = "10.8.0.1") = ProxyMode.resolvers("10.8.0.2", server, null, settings)
        assertEquals(listOf("10.8.0.1"), asks(VpnSettings()))
        assertEquals("the user's own", listOf("9.9.9.9"), asks(VpnSettings(dnsOverride = "9.9.9.9")))
        // a resolver of the home network is not behind the tunnel: the server's then
        assertEquals(listOf("10.8.0.1"), asks(VpnSettings(dnsOverride = "192.168.1.1", lanBypass = true)))
        assertTrue("never a line the core refuses", asks(VpnSettings(), server = "").isNotEmpty())
    }

    @Test
    fun `the core's words`() {
        assertEquals(TunnelEventParser.Event.Proxy(), TunnelEventParser.parse(event("""{"listening":27788}""")))
        assertEquals(TunnelEventParser.Event.Proxy("port_busy"), TunnelEventParser.parse(event("""{"error":"port_busy"}""")))
        assertEquals(TunnelEventParser.Event.Proxy(client = true), TunnelEventParser.parse(event("""{"client":true}""")))
        assertNull(TunnelEventParser.parse(event("""{"client":false}""")))
        assertEquals("Порт 27788 занят другим приложением", StopCause.proxyPort("port_busy", 27788))
        assertEquals("Порт 27788 не открылся", StopCause.proxyPort("invalid", 27788))
    }

    private fun event(payload: String) = "${CsqttConstants.General.CSQTT_EVENT_PREFIX}PROXY|$payload"

    // ---- the phone's store

    @Test
    fun `the switch makes one password and keeps it`() {
        val prefs = load(empty)
        assertNull(SettingsStore.readProxy(prefs, decrypt))
        SettingsStore.writeProxyMode(prefs, on = true, encrypt, decrypt)
        val first = SettingsStore.readProxy(prefs, decrypt)!!
        assertEquals(27788, first.port)
        assertTrue(first.password, first.password.matches(Regex("[A-Za-z0-9]{16}")))
        SettingsStore.writeProxyMode(prefs, on = false, encrypt, decrypt)
        assertNull(SettingsStore.readProxy(prefs, decrypt))
        SettingsStore.writeProxyMode(prefs, on = true, encrypt, decrypt)
        assertEquals("the other app was set up with it", first, SettingsStore.readProxy(prefs, decrypt))

        val unreadable = { _: String? -> null }
        assertEquals("", SettingsStore.readProxy(prefs, unreadable)!!.password)
        SettingsStore.writeProxyMode(prefs, on = true, encrypt, unreadable)
        assertNotEquals(first.password, SettingsStore.readProxy(prefs, decrypt)!!.password)
        assertNotEquals(ProxyMode.newPassword(), ProxyMode.newPassword())
    }

    @Test
    fun `a copy of the settings carries none of it`() {
        val prefs = load("""{"strings": {"peer": "203.0.113.5", "proxy_password": "enc:proxy-password-1"}, "ints": {"proxy_port": 27790}, "booleans": {"proxy_mode": true}, "longs": {}}""")
        assertEquals(ProxyAccess(27790, "proxy-password-1"), SettingsStore.readProxy(prefs, decrypt))
        val copy = StoreBackup.encode(prefs, serverSecrets = true, decrypt = decrypt, exportedAt = 1L, wifi = true)
        assertFalse(copy, copy.contains("proxy"))
        val other = load(empty)
        StoreBackup.restore(other, copy, encrypt, decrypt)
        assertNull(SettingsStore.readProxy(other, decrypt))
    }

    @Test
    fun `the password is in no line made of a run`() {
        assertEquals("ProxyAccess(port=27788)", proxy.toString())
        assertFalse(params(proxy).toString().contains(proxy.password))
    }

    // ---- a change waits for «Переподключить»

    @Test
    fun `the mode, the port and the password wait for a reconnect`() {
        fun read(proxy: ProxyAccess?) = RunRead(
            profile = 3, source = SourceRead(address = "203.0.113.5", port = 46000, password = "p"),
            settings = TunnelStartSettings(
                secondaryVkHash = "", workersPerHash = 20, sni = "", protocol = "udp", vkAuthMode = CsqttConstants.VkAuth.MODE_ACCOUNT,
                captchaMode = "auto", captchaSolveMethod = "auto", fingerprint = "firefox",
                clientIds = CsqttConstants.Tunnel.DEFAULT_CLIENT_IDS, obfsMode = CsqttConstants.Tunnel.DEFAULT_OBFS_MODE,
                turnTransport = CsqttConstants.Tunnel.DEFAULT_TURN_TRANSPORT, dpiSplit = DpiSplitMode.OFF,
                srtpMode = CsqttConstants.SrtpMode.AUTO, customTurnIps = "",
            ),
            hashMode = CsqttConstants.VkAutoHash.MODE_MANUAL, proxy = proxy,
        )
        fun waits(was: ProxyAccess?, now: ProxyAccess?) = RunPending.of(RunTaken(read(was), VkAccess.Hashes, ""), read(now), "")
        assertEquals(emptySet<RunKey>(), waits(null, null))
        assertEquals(emptySet<RunKey>(), waits(proxy, proxy.copy()))
        for ((was, now) in listOf(null to proxy, proxy to null, proxy to proxy.copy(port = 27789), proxy to proxy.copy(password = "new"))) {
            assertEquals(setOf(RunKey.PROXY), waits(was, now))
        }
    }

    // ---- «Ожидание сети» for the other app's VPN

    @Test
    fun `another VPN over csqtt is no network, and the run goes on when csqtt is excluded`() {
        val networks = PhysicalNetworkTracker<String>()
        val own = OwnNetwork()
        assertEquals(PhysicalNetworkTransition.AVAILABLE, networks.update("wifi", true))
        own.sees(vpn = true)
        assertEquals(PhysicalNetworkTransition.UNAVAILABLE, networks.hold(own.waitsFor))
        assertEquals(PhysicalNetworkPauseReason.OTHER_VPN, networks.held)
        assertFalse(networks.hasUsableNetwork())
        assertFalse("a start waits on this", networks.usable.value)
        assertTrue("VK did answer through it", networks.isUsable("wifi"))
        // another network does not end the wait
        assertEquals(PhysicalNetworkTransition.NONE, networks.update("mobile", true))
        assertFalse(networks.usable.value)
        own.sees(vpn = false)
        assertEquals(PhysicalNetworkTransition.AVAILABLE, networks.hold(own.waitsFor))
        assertTrue(networks.usable.value)
    }

    @Test
    fun `a core that starts during the wait is paused, whatever the run was told before`() {
        for (already in listOf(false, true)) {
            val gate = NetworkPauseGate().apply { if (already) pause() }
            val told = mutableListOf<String>()
            ProxyMode.startPaused({ true }, gate, told::add)
            assertEquals(listOf("PAUSE"), told)
            assertTrue("the end of the wait resumes it", gate.resume())
        }
        ProxyMode.startPaused({ false }, NetworkPauseGate()) { fail("no wait, no word: $it") }
    }

    @Test
    fun `a wait that ends while the core is told to pause leaves it running`() {
        val gate = NetworkPauseGate()
        val told = mutableListOf<String>()
        var waits = true
        ProxyMode.startPaused({ waits }, gate) {
            told += it
            waits = false
        }
        assertEquals(listOf("PAUSE", "RESUME"), told)
        assertFalse(gate.isPaused())
    }

    @Test
    fun `a blocked network waits too, and each reason has its words`() {
        val own = OwnNetwork()
        own.blocks(true)
        assertEquals(PhysicalNetworkPauseReason.BLOCKED, own.waitsFor)
        own.sees(vpn = true)
        assertEquals("the one to mend first", PhysicalNetworkPauseReason.OTHER_VPN, own.waitsFor)
        own.lost()
        assertNull(own.waitsFor)
        assertEquals("CSQTT идёт через другой VPN. Исключите CSQTT в его настройках", PhysicalNetworkPauseReason.OTHER_VPN.said)
        assertTrue(PhysicalNetworkPauseReason.BLOCKED.said!!.contains("«Блокировать соединения без VPN»"))
        assertNull(PhysicalNetworkPauseReason.OFFLINE.said)
    }

    @Test
    fun `a hold with no network under it changes nothing until there is one`() {
        val networks = PhysicalNetworkTracker<String>()
        assertEquals(PhysicalNetworkTransition.NONE, networks.hold(PhysicalNetworkPauseReason.OTHER_VPN))
        assertEquals(PhysicalNetworkTransition.NONE, networks.update("wifi", true))
        assertEquals(PhysicalNetworkTransition.AVAILABLE, networks.hold(null))
        networks.hold(PhysicalNetworkPauseReason.BLOCKED)
        networks.clear()
        assertNull(networks.held)
    }
}

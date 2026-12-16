package com.csqtt.client

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Card p3-teams-guests (card A of plan CALL-PROVIDERS; the operator, 2026-12-08, D4–D18): «Авторизация» of a connection —
 * a VK Teams guest, the phone's VK account, or the guest first — and what follows from it in the app: the one rule of the
 * account ([VkAccess.accountNeed]), the T6 stop, the plain streams line, the core's `-vk-identity` and `VK_IDENTITY`, the
 * «Без входа» stops and «С сервера»'s fallback under the connection's «Авторизация».
 */
class TeamsGuestsTest {
    @Test
    fun `the account is needed by one rule over the way and «Авторизация»`() {
        val want = mapOf(
            (VkAccess.Around to VkIdentity.Auto) to AccountNeed.Reserve,
            (VkAccess.Around to VkIdentity.Guest) to AccountNeed.None,
            (VkAccess.Around to VkIdentity.Account) to AccountNeed.Required,
            // the links are VK's: only the account joins them, «Авто» goes straight to it (Round 8)
            (VkAccess.Hashes to VkIdentity.Auto) to AccountNeed.Required,
            (VkAccess.Hashes to VkIdentity.Account) to AccountNeed.Required,
            (VkAccess.Hashes to VkIdentity.Guest) to AccountNeed.None,
            // the server enters: «Авторизация» rules only the fallback
            (VkAccess.Server to VkIdentity.Auto) to AccountNeed.None,
            (VkAccess.Server to VkIdentity.Guest) to AccountNeed.None,
            (VkAccess.Server to VkIdentity.Account) to AccountNeed.None,
        )
        for ((pair, need) in want) {
            val (way, identity) = pair
            // a profile with no VK Teams link (card p3-teams-links: TeamsLinksTest has those that hold one)
            assertEquals("$way $identity", need, way.accountNeed(identity, teamsHeld = false))
            assertEquals("$way $identity", need == AccountNeed.Required, way.needsAccount(identity, teamsHeld = false))
            assertEquals("$way $identity", way == VkAccess.Hashes && identity == VkIdentity.Guest, way.guestCannotJoin(identity, teamsHeld = false))
        }
        // the core is started as the account for VK links whatever «Авто» says, else with the connection's choice
        assertEquals("account", VkAccess.Hashes.coreIdentity(VkIdentity.Auto, teamsHeld = false))
        assertEquals("guest", VkAccess.Around.coreIdentity(VkIdentity.Guest, teamsHeld = false))
        assertEquals("auto", VkAccess.Around.coreIdentity(VkIdentity.Auto, teamsHeld = false))
    }

    @Test
    fun `«Авторизация» is «Авто» unless the store says another it knows, and is never in a link`() {
        assertEquals(VkIdentity.Auto, VkIdentity.of(null))
        assertEquals(VkIdentity.Auto, VkIdentity.of("vkcalls"))
        assertEquals(VkIdentity.Guest, VkIdentity.of("guest"))
        assertEquals(VkIdentity.Account, VkIdentity.of("account"))
        assertEquals(listOf("auto", "guest", "account"), VkIdentity.entries.map { it.stored })
        val link = com.csqtt.client.ui.legacy.utils.formatCsqttLink("home.example.net", 46000, "pw", emptyList(), calls = "server")
        assertFalse(link.contains("auto") || link.contains("guest") || link.contains("identity"))
    }

    @Test
    fun `a start needs the account only where the pair needs it, and «По ссылкам» as a guest stops before it begins`() {
        val check = StartCheck(
            linkMode = false, link = "", peer = "203.0.113.5", manualPorts = false, peerPort = 46000, password = "pw-1234567890",
            passwordReadable = true, ownHashes = "h".repeat(20), hashChecks = "{}", access = VkAccess.Around, tokenPresent = false,
            removedOwner = emptySet(), received = emptyList(), identity = VkIdentity.Auto,
        )
        // a fresh install's «Свой звонок» + «Авто» connects with no sign-in (plan §4.4); so does «Без входа»
        assertNull(startBlocker(check))
        assertNull(startBlocker(check.copy(identity = VkIdentity.Guest)))
        assertEquals(ConnectionStartBlocker.Account, startBlocker(check.copy(identity = VkIdentity.Account)))
        // «По ссылкам»: «Авто» goes straight to the account (Round 8); «Без входа» is the T6 stop, account or none
        assertEquals(ConnectionStartBlocker.Account, startBlocker(check.copy(access = VkAccess.Hashes)))
        assertEquals(ConnectionStartBlocker.GuestLinks, startBlocker(check.copy(access = VkAccess.Hashes, identity = VkIdentity.Guest)))
        assertEquals(
            ConnectionStartBlocker.GuestLinks,
            startBlocker(check.copy(access = VkAccess.Hashes, identity = VkIdentity.Guest, tokenPresent = true)),
        )
        assertNull(startBlocker(check.copy(access = VkAccess.Hashes, tokenPresent = true)))
    }

    @Test
    fun `«Без входа» has no warning zones on the streams line, the others keep theirs`() {
        assertTrue(StreamsPlan.plain(VkAccess.Around, VkIdentity.Guest))
        assertFalse(StreamsPlan.plain(VkAccess.Around, VkIdentity.Auto))
        assertFalse(StreamsPlan.plain(VkAccess.Around, VkIdentity.Account))
        // under «Авто» and «Аккаунт VK» 70 is still orange (D7, D13)
        assertEquals(StreamZone.Orange, StreamsPlan.zone(70, 1))
    }

    @Test
    fun `VK_IDENTITY is read, and «Логи» says the identity and why an «Авто» run moved, never a token`() {
        val guest = TunnelEventParser.parse("""__CSQTT_EVENT__|VK_IDENTITY|{"identity":"guest","reason":""}""")
        assertEquals(TunnelEventParser.Event.Identity("guest", ""), guest)
        val moved = TunnelEventParser.parse("""__CSQTT_EVENT__|VK_IDENTITY|{"identity":"account","reason":"closed"}""")
            as TunnelEventParser.Event.Identity
        assertNull(TunnelEventParser.parse("""__CSQTT_EVENT__|VK_IDENTITY|{"identity":"vk1.a.token"}"""))
        assertEquals("[VK] Вход: гость", vkIdentityLine(guest as TunnelEventParser.Event.Identity, ""))
        assertEquals("[VK] Вход: аккаунт id 1234567 — VK не пустил гостя", vkIdentityLine(moved, "1234567"))
        assertEquals("[VK] Вход: аккаунт — из этой сети нет входа гостем", vkIdentityLine(moved.copy(reason = "no_answer"), ""))
        assertEquals("[VK] Вход: аккаунт id 1234567", vkIdentityLine(moved.copy(reason = ""), "1234567"))
    }

    private fun read(identity: VkIdentity) = RunRead(
        profile = 3,
        source = SourceRead(address = "203.0.113.5", port = 46000, password = "p"),
        settings = TunnelStartSettings(
            secondaryVkHash = "", workersPerHash = 30, sni = "", protocol = "udp", vkAuthMode = CsqttConstants.VkAuth.MODE_AUTO_JS,
            vkIdentity = identity.stored, captchaMode = "auto", captchaSolveMethod = "auto", fingerprint = "firefox",
            clientIds = CsqttConstants.Tunnel.DEFAULT_CLIENT_IDS, obfsMode = CsqttConstants.Tunnel.DEFAULT_OBFS_MODE,
            turnTransport = "udp", dpiSplit = DpiSplitMode.OFF, srtpMode = CsqttConstants.SrtpMode.AUTO, customTurnIps = "",
        ),
        hashMode = CsqttConstants.VkAutoHash.MODE_AUTO_JS,
    )

    private fun params(identity: VkIdentity, account: String = "1234567") = TunnelParams(
        peer = "203.0.113.5:46000", vkHashes = "", workersPerHash = 30, port = 9000,
        vkAuthMode = CsqttConstants.VkAuth.MODE_AUTO_JS, vkHashMode = CsqttConstants.VkAutoHash.MODE_AUTO_JS,
        vkAccount = account, vkIdentity = identity.stored,
    )

    @Test
    fun `the run names its account only while it enters as the account — the run view reads the core's word`() {
        // «Авто» holds the selected account's key for its reserve: not the run's account until VK_IDENTITY says it moved
        assertEquals("", RunTaken.of(read(VkIdentity.Auto), params(VkIdentity.Auto)).account)
        assertEquals("", RunTaken.of(read(VkIdentity.Guest), params(VkIdentity.Guest, account = "")).account)
        assertEquals("1234567", RunTaken.of(read(VkIdentity.Auto), params(VkIdentity.Account)).account)
        // what the run started with is in its record (RunUses), and a change of it waits for a reconnect
        assertEquals(VkIdentity.Auto, RunUses.of(RunTaken.of(read(VkIdentity.Auto), params(VkIdentity.Auto)), "").identity)
        val taken = RunTaken.of(read(VkIdentity.Auto), params(VkIdentity.Auto))
        assertTrue(RunKey.IDENTITY in RunPending.of(taken, read(VkIdentity.Guest), ""))
        // «По ссылкам» enters as the account under «Авто» and «Аккаунт VK» alike: that change waits for nothing (N7)
        val links = read(VkIdentity.Auto).let { it.copy(settings = it.settings.copy(vkAuthMode = CsqttConstants.VkAuth.MODE_ACCOUNT), hashMode = CsqttConstants.VkAutoHash.MODE_MANUAL) }
        val linksTaken = RunTaken(links, access = VkAccess.Hashes, account = "1234567")
        val linksAccount = links.copy(settings = links.settings.copy(vkIdentity = VkIdentity.Account.stored))
        assertFalse(RunKey.IDENTITY in RunPending.of(linksTaken, linksAccount, "1234567"))
        // …but «Без входа» there cannot start (T6): that change waits for the reconnect that will refuse it (V1)
        val linksGuest = links.copy(settings = links.settings.copy(vkIdentity = VkIdentity.Guest.stored))
        assertTrue(RunKey.IDENTITY in RunPending.of(linksTaken, linksGuest, "1234567"))
        assertFalse(RunKey.IDENTITY in RunPending.of(taken, read(VkIdentity.Auto), ""))
        // the phone's selected account is no change for a run that does not enter as it: a guest «Авто» run, a «С сервера»
        // run — the bar never stood there for ever (the operator's report, 2026-12-08)
        assertTrue(RunPending.of(taken, read(VkIdentity.Auto), "1234567").isEmpty())
        assertTrue(RunPending.of(taken, read(VkIdentity.Auto), "7654321").isEmpty())
        val server = RunTaken(read(VkIdentity.Auto), access = VkAccess.Server, account = "")
        assertTrue(RunPending.of(server, read(VkIdentity.Auto), "1234567").isEmpty())
        // a run on the account still waits for another one selected
        val onAccount = RunTaken.of(read(VkIdentity.Account), params(VkIdentity.Account))
        assertEquals(setOf(RunKey.ACCOUNT), RunPending.of(onAccount, read(VkIdentity.Account), "7654321"))
        assertTrue(RunPending.of(onAccount, read(VkIdentity.Account), "1234567").isEmpty())
    }

    @Test
    fun `the core is told who enters, and the start record says the choice`() {
        val command = coreBaseCommand("/native/libclient.so", params(VkIdentity.Guest, account = ""), 30, CsqttConstants.VkAuth.MODE_AUTO_JS)
        val at = command.indexOf("-vk-identity")
        assertTrue(at > 0)
        assertEquals("guest", command[at + 1])
        assertEquals(
            "[ЗАПУСК] UDP · потоки: 30 · SRTP: DTLS-SRTP · звонки: свой звонок · авторизация: авто",
            runStartLine(params(VkIdentity.Auto), 30),
        )
    }

    @Test
    fun `a «Без входа» run the guest path cannot carry stops with what helps, «Авто» with a sign-in`() {
        assertEquals(CoreFatal.Stop(StopCause.GUEST_CLOSED), RunKeeps.onFatal("VK_GUEST_CLOSED", "VK закрыл вход гостям", VkIdentity.Guest))
        assertEquals(CoreFatal.Stop(StopCause.GUEST_UNREACHABLE), RunKeeps.onFatal("VK_GUEST_UNREACHABLE", "x", VkIdentity.Guest))
        assertTrue(StopCause.toAutoHelps(StopCause.GUEST_CLOSED) && StopCause.toAutoHelps(StopCause.GUEST_UNREACHABLE))
        assertFalse(StopCause.toAutoHelps(StopCause.VK_SIGN_IN))
        // «Авто» says the guest path's reason only when the phone gave no account: the sign-in is what helps
        val auto = RunKeeps.onFatal("VK_GUEST_CLOSED", "VK закрыл вход гостям", VkIdentity.Auto) as CoreFatal.Stop
        assertEquals(StopCause.VK_SIGN_IN, auto.cause)
        assertTrue(StopCause.signInHelps(auto.cause))
        // the notice on «Главная»
        val notice = homeNotices(ConnectionState.Failed(StopCause.GUEST_CLOSED), notificationsEnabled = true, wifi = null,
            linkMissing = false, subscription = null).filterIsInstance<HomeNotice.Stopped>().single()
        assertTrue(notice.toAuto)
        assertFalse(notice.vkSignIn)
    }

    @Test
    fun `«С сервера» that gives nothing falls back to «Свой звонок» under the connection's «Авторизация»`() {
        val unreachable = CoreFatal.ServerCalls(ServerCallsWord.UNREACHABLE, "x")
        // a guest needs no account: it never stops for one
        assertEquals("", (RunKeeps.serverCallsExit(unreachable, "", VkIdentity.Guest) as ServerCallsExit.OwnCall).account)
        assertEquals("", (RunKeeps.serverCallsExit(unreachable, "1234567", VkIdentity.Guest) as ServerCallsExit.OwnCall).account)
        // «Авто»: the selected account as its reserve, none — the guest alone
        assertEquals("1234567", (RunKeeps.serverCallsExit(unreachable, "1234567", VkIdentity.Auto) as ServerCallsExit.OwnCall).account)
        assertEquals("", (RunKeeps.serverCallsExit(unreachable, "", VkIdentity.Auto) as ServerCallsExit.OwnCall).account)
        // «Аккаунт VK» as before: the account, or the stop
        assertEquals(ServerCallsExit.Stop(StopCause.SERVER_UNREACHABLE), RunKeeps.serverCallsExit(unreachable, "", VkIdentity.Account))
    }

    @Test
    fun `the server's account is its reserve — unused while guests get in, in use when VK closes them`() {
        val spare = ServerVkAccount.statusOf(JSONObject("""{"state":"ok","user_id":"7654321","issued":0,"guests":"ok"}"""), "server")
        assertTrue(spare.works)
        assertFalse(spare.inUse)
        val used = ServerVkAccount.statusOf(JSONObject("""{"state":"ok","user_id":"7654321","issued":18,"guests":"closed"}"""), "server")
        assertTrue(used.inUse)
        // a panel older than the card says nothing of guests
        assertEquals(ServerVkAccount.GUESTS_OK, ServerVkAccount.statusOf(JSONObject("""{"state":"none"}"""), "").guests)
        assertTrue(ServerVkAccount.statusOf(JSONObject("""{"state":"none","guests":"ok"}"""), "server").offersServerCalls)
    }
}

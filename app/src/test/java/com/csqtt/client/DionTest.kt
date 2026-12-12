package com.csqtt.client

import androidx.datastore.preferences.core.MutablePreferences
import com.csqtt.client.Store253Snapshots.load
import com.csqtt.client.ui.legacy.utils.parseCsqttLink
import com.csqtt.client.ui.tunnel.hashesToStore
import com.csqtt.client.ui.tunnel.notDionRoom
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Card p3-dion (plan CALL-PROVIDERS §17.4; the operator's D33–D38): Dion rooms beside VK's links — their kind, how a link
 * and the push carry them, «Провайдер» as two keys a profile, what a run gives its core and says, the stops when Dion or
 * both providers refuse, and the owner's server account.
 */
class DionTest {
    private val room = "https://dion.vc/event/kqz-mtr-wpa"
    private val teams = "https://calls.myteam.mail.ru/join/${"T".repeat(56)}"
    private val vk = "vkhashAAAAAAAAAAAAAA1"
    private val enc = { value: String -> java.net.URLEncoder.encode(value, "UTF-8") }

    @Test
    fun `a room is told by its site, as the core tells it`() {
        // the core's examples (shared/dion.rs a_room_link_is_dions_own_shape_only)
        assertEquals("kqz-mtr-wpa", CallLinks.dionSlug(room))
        assertEquals("Ab_9x", CallLinks.dionSlug(" HTTPS://DION.VC/event/Ab_9x "))
        for (other in listOf(
            "http://dion.vc/event/kqz-mtr-wpa",
            "https://dion.vc/kqz-mtr-wpa",
            "https://www.dion.vc/event/kqz-mtr-wpa",
            "https://dion.vc.evil/event/kqz-mtr-wpa",
            "https://dion.vc:443/event/kqz-mtr-wpa",
            "https://dion.vc/event/kqz-mtr-wpa?x=1",
            "https://dion.vc/event/kqz/mtr",
            "https://dion.vc/event/abc",
            teams,
            "kqz-mtr-wpa",
        )) {
            assertNull(other, CallLinks.dionSlug(other))
        }
        assertTrue(CallLinks.isVk(vk) && !CallLinks.isVk(room) && !CallLinks.isVk(teams))
        assertFalse("a room is no VK Teams link", CallLinks.held("$vk,$room"))
        assertEquals(Held(teams = false, vk = true, dion = true, dionFirst = true), Held.of("$vk,$room", Provider.DION))
        assertTrue(CallLinks.dionHeld(room) && !CallLinks.dionHeld("$vk,$teams"))
    }

    @Test
    fun `a run gives its core the rooms whatever VK's identity, six at most`() {
        val links = listOf(vk, teams, room)
        assertEquals(listOf(teams, room), CallLinks.forIdentity(links, VkIdentity.Guest))
        assertEquals(listOf(vk, room), CallLinks.forIdentity(links, VkIdentity.Account))
        assertEquals(listOf(teams, vk, room), CallLinks.forIdentity(links, VkIdentity.Auto))
        val rooms = (0 until 8).map { "https://dion.vc/event/room-$it" }
        assertEquals(6, CallLinks.capped(rooms + vk).count(CallLinks::isDion))
        assertEquals(1, CallLinks.capped(rooms + vk).count(CallLinks::isVk))
    }

    @Test
    fun `a link and the push carry the room under keys of their own, and the provider`() {
        val link = parseCsqttLink("csqtt://connect?v=2&host=home.example.net&peer=56000&hashes=$vk&calls=hashes&teams=${enc(teams)}&dion=${enc(room)}+${enc("https://evil.example/x")}&prov=dion")!!
        assertEquals(listOf(room), link.dion)
        assertEquals("dion", link.prov)
        assertEquals(listOf(vk, teams, room), link.serverSet)
        val plain = parseCsqttLink("csqtt://connect?v=2&host=home.example.net&peer=56000&hashes=$vk&prov=teams")!!
        assertEquals(emptyList<String>(), plain.dion)
        assertNull("a value it does not know is VK", plain.prov)
        assertEquals(listOf(vk, teams, room), ReceivedHashes.parse("""{"version":1,"hashes":["$vk"],"teams":["$teams"],"dion":["$room","garbage"]}"""))
        assertEquals(listOf(room), ReceivedHashes.parse("""{"version":1,"hashes":[],"dion":["$room"]}"""))
        // the review's F15: the push names Dion first; none is VK
        assertEquals(Provider.DION, ReceivedHashes.provOf("""{"version":1,"hashes":[],"dion":["$room"],"prov":"dion"}"""))
        assertEquals(Provider.VK, ReceivedHashes.provOf("""{"version":1,"hashes":["$vk"]}"""))
        assertNull(ReceivedHashes.parse("""{"version":1,"hashes":[],"dion":["https://dion.vc/kqz"]}"""))
    }

    @Test
    fun `the provider is the server's until the user picks, and a pick holds through a refresh`() {
        val prefs: MutablePreferences = load("""{"ints": {"active_profile": 3, "store_schema_version": 16}, "booleans": {"default_role_decided": true}}""")
        assertEquals(Provider.VK, SettingsStore.providerOf(prefs, 3))
        SettingsStore.writeServerProv(prefs, 3, "dion")
        assertEquals(Provider.DION to false, SettingsStore.serverProvOf(prefs, 3))
        assertEquals(Provider.DION, SettingsStore.providerOf(prefs, 3))
        prefs[androidx.datastore.preferences.core.stringPreferencesKey(SettingsStore.slotKeyName("prov_user", 3))] = Provider.VK
        SettingsStore.writeServerProv(prefs, 3, "dion")
        assertEquals("the user's pick holds", Provider.VK, SettingsStore.providerOf(prefs, 3))
        assertEquals(Provider.DION to true, SettingsStore.serverProvOf(prefs, 3))
        SettingsStore.writeServerProv(prefs, 3, null)
        assertEquals("none is VK", Provider.VK to true, SettingsStore.serverProvOf(prefs, 3))
        assertEquals(Provider.VK, Provider.of("teams"))
    }

    @Test
    fun `the push's provider is kept as the server's for the run's link, the user's pick still winning`() {
        // the review's F15: a phone on a plain link follows the owner's «Провайдер» through the push
        val runLink = Store253Snapshots.participantLink
        val prefs = load(Store253Snapshots.participant)   // profile 3 is a link profile
        SettingsStore.receivedHashesKeys(prefs, 3, listOf(room), runLink, prov = Provider.DION)
        assertEquals(Provider.DION to false, SettingsStore.serverProvOf(prefs, 3))
        SettingsStore.receivedHashesKeys(prefs, 3, listOf(room), runLink, prov = Provider.VK)
        assertEquals(Provider.VK, SettingsStore.providerOf(prefs, 3))
        // another link by now: the old server's word is not written
        SettingsStore.receivedHashesKeys(prefs, 3, listOf(room), runLink.replace("198.51.100.9", "198.51.100.10"), prov = Provider.DION)
        assertEquals(Provider.VK, SettingsStore.providerOf(prefs, 3))
        prefs[androidx.datastore.preferences.core.stringPreferencesKey(SettingsStore.slotKeyName("prov_user", 3))] = Provider.VK
        SettingsStore.receivedHashesKeys(prefs, 3, listOf(room), runLink, prov = Provider.DION)
        assertEquals("the user's pick holds", Provider.VK, SettingsStore.providerOf(prefs, 3))
    }

    private fun params(provider: String = Provider.VK, links: List<String> = listOf(vk, room), identity: String = "auto") = TunnelParams(
        peer = "203.0.113.7:56000", vkHashes = links.joinToString(","), workersPerHash = 40, port = 9000,
        connectionPassword = "pw-1234567890", vkHashMode = CsqttConstants.VkAutoHash.MODE_MANUAL,
        vkAuthMode = CsqttConstants.VkAuth.MODE_ACCOUNT, vkIdentity = identity, provider = provider,
    )

    @Test
    fun `a Dion run's core is told its provider, and «Логи» say it where Dion is in the run`() {
        val dion = params(Provider.DION)
        val command = coreBaseCommand("/native/libclient.so", dion, coreStreams(dion), coreAuthMode(dion))
        assertEquals("dion", command[command.indexOf("-provider") + 1])
        assertTrue("Dion first: a guest's run — «Потоки»", coreTeamsRun(dion))
        // the review's F2: a room as VK's reserve leaves the account's run its «Потоки на ссылку» (×links, not 3)
        assertFalse(coreTeamsRun(params(Provider.VK)))
        assertTrue(coreTeamsRun(params(Provider.DION, identity = "account")))
        val vkFirst = params(Provider.VK)
        assertFalse("VK, the default, is said by nothing", "-provider" in coreBaseCommand("/native/libclient.so", vkFirst, 20, coreAuthMode(vkFirst)))
        assertTrue(runStartLine(dion, 40).contains("провайдер: Dion, запасной VK"))
        assertTrue(runStartLine(vkFirst, 40).contains("провайдер: VK, запасной Dion"))
        assertFalse(runStartLine(params(Provider.VK, listOf(vk)), 40).contains("провайдер"))
        // the review's F9: a run of rooms alone — Dion, a guest whatever is stored; the guest's line names Dion
        val only = runStartLine(params(Provider.VK, listOf(room), identity = "account"), 40)
        assertTrue(only, only.contains("провайдер: Dion ·") && only.contains("авторизация: только гостем"))
        assertEquals("[DION] Вход: гость Dion", vkIdentityLine(TunnelEventParser.Event.Identity("guest", ""), "", dion = true))
        assertTrue(coreOnDion(dion, switched = false) && !coreOnDion(dion, switched = true) && coreOnDion(vkFirst, switched = true))
    }

    @Test
    fun `what a profile holds decides the account, the count and the reserve, as the core decides its start`() {
        val vkFirst = Held(teams = false, vk = true, dion = true, dionFirst = false)
        val dionFirst = vkFirst.copy(dionFirst = true)
        val roomsOnly = Held(teams = false, vk = false, dion = true, dionFirst = true)
        // the review's F3: nothing for the account to join — never needed, never minted, «Только гостем»
        for (identity in VkIdentity.entries) assertEquals(identity.name, AccountNeed.None, VkAccess.Hashes.accountNeed(identity, roomsOnly))
        assertTrue(roomsOnly.dionOnly && !dionFirst.dionOnly)
        // Dion first: the account is VK's reserve path; VK first: its role as before — but a start with a room never needs it
        assertEquals(AccountNeed.Reserve, VkAccess.Hashes.accountNeed(VkIdentity.Account, dionFirst))
        assertEquals(AccountNeed.Required, VkAccess.Hashes.accountNeed(VkIdentity.Account, vkFirst))
        assertFalse("the review's F4: Dion carries a start VK's account cannot", VkAccess.Hashes.needsAccount(VkIdentity.Account, vkFirst))
        assertTrue("no room: as before", VkAccess.Hashes.needsAccount(VkIdentity.Account, vkFirst.copy(dion = false)))
        // the core defers the first token whenever a room is in the run, so it is told the user's choice
        assertEquals("auto", VkAccess.Hashes.coreIdentity(VkIdentity.Auto, vkFirst))
        assertEquals("account", VkAccess.Hashes.coreIdentity(VkIdentity.Auto, vkFirst.copy(dion = false)))
        // the review's F2: the count is «Потоки» where the run starts as a guest — Dion's or VK Teams'
        assertFalse(VkAccess.Hashes.teamsRun(VkIdentity.Auto, vkFirst))
        assertTrue(VkAccess.Hashes.teamsRun(VkIdentity.Account, dionFirst))
        assertTrue("VK with nothing for «Без входа»: Dion's guest", VkAccess.Hashes.teamsRun(VkIdentity.Guest, vkFirst))
        // the review's F10: VK's reserve is a link the identity joins — «Без входа» has none in VK links
        assertFalse(dionFirst.vkHas(VkIdentity.Guest))
        assertTrue(dionFirst.copy(teams = true).vkHas(VkIdentity.Guest) && dionFirst.vkHas(VkIdentity.Auto))
        assertFalse(VkAccess.Hashes.guestCannotJoin(VkIdentity.Guest, roomsOnly))
    }

    @Test
    fun `a run starts without the account's token exactly where the core asks it later`() {
        // the verify's V1: «Аккаунт VK» on «По ссылкам» with a room starts with no token — the core defers it (rust-client
        // deferred_first_token), so the app's start gate lets it through; without a room it needs its token, as before
        assertTrue(coreStartsWithoutToken(params(Provider.VK, listOf(vk, room), identity = "account")))
        assertTrue(coreStartsWithoutToken(params(Provider.DION, listOf(room), identity = "account")))
        assertFalse(coreStartsWithoutToken(params(Provider.VK, listOf(vk), identity = "account")))
        assertTrue(coreStartsWithoutToken(params(Provider.VK, listOf(vk), identity = "auto")))
        assertTrue(coreStartsWithoutToken(params(Provider.VK, listOf(teams), identity = "guest")))
        // card p3-dion-account (§20.6 P2, reversing card C's rule): «Свой звонок» under «Свой аккаунт» with the phone's own
        // room starts with no token too — the core defers it (rust-client own_room_of → deferred_first_token); with no room
        // it needs its token at the start, as before
        val ownCall = params(Provider.VK, listOf(room), identity = "account")
            .copy(vkHashMode = CsqttConstants.VkAutoHash.MODE_AUTO_JS, vkAuthMode = CsqttConstants.VkAuth.MODE_AUTO_JS)
        assertTrue(coreStartsWithoutToken(ownCall))
        assertFalse(coreStartsWithoutToken(ownCall.copy(vkHashes = "")))
        assertFalse(VkAccess.Around.needsAccount(VkIdentity.Account, Held(dion = true)))
        assertTrue(VkAccess.Around.needsAccount(VkIdentity.Account, Held(dion = false)))
    }

    @Test
    fun `VK's account path ending in a run with a room moves it to Dion, once`() {
        // the review's F4 (plan §17.3 K5): a VK-first run with a room restarts with Dion first
        assertEquals(DionAfterVk.Move, dionAfterVk(params(Provider.VK)))
        // Dion first already: VK was its reserve — both give nothing; no room: VK's own stop
        assertEquals(DionAfterVk.Both, dionAfterVk(params(Provider.DION)))
        assertEquals(DionAfterVk.None, dionAfterVk(params(Provider.VK, listOf(vk))))
    }

    @Test
    fun `the core's words are the stops the operator approved`() {
        assertEquals(CoreFatal.Stop(StopCause.PROVIDERS_BOTH), RunKeeps.onFatal("PROVIDERS_REFUSED", "closed", providerSwitched = true))
        assertEquals(CoreFatal.Stop(StopCause.DION_ROOMS_DEAD), RunKeeps.onFatal("PROVIDERS_REFUSED", "rooms"))
        assertEquals(CoreFatal.Stop(StopCause.DION_CLOSED), RunKeeps.onFatal("PROVIDERS_REFUSED", "closed"))
        assertEquals(CoreFatal.Stop(StopCause.DION_UNREACHABLE), RunKeeps.onFatal("DION_UNREACHABLE", "Из этой сети Dion не отвечает"))
        // the review's F5, F6: after a switch the reserve's own stop — its no answer too — is both giving nothing
        assertEquals(CoreFatal.Stop(StopCause.PROVIDERS_BOTH), RunKeeps.onFatal("DION_UNREACHABLE", "x", providerSwitched = true))
        assertEquals(CoreFatal.Stop(StopCause.PROVIDERS_BOTH), RunKeeps.onFatal(RunKeeps.GUEST_CLOSED_EVENT, "x", VkIdentity.Guest, providerSwitched = true))
        assertEquals(CoreFatal.Stop(StopCause.PROVIDERS_BOTH), RunKeeps.onFatal(RunKeeps.GUEST_UNREACHABLE_EVENT, "x", VkIdentity.Guest, providerSwitched = true))
        assertEquals(CoreFatal.Stop(StopCause.GUEST_CLOSED), RunKeeps.onFatal(RunKeeps.GUEST_CLOSED_EVENT, "x", VkIdentity.Guest))
        // «Выбрать VK» only where the profile holds a VK link its «Авторизация» joins
        val failed = ConnectionState.Failed(StopCause.DION_ROOMS_DEAD)
        val vkLess = homeNotices(failed, true, null, false, null, vkHas = false).filterIsInstance<HomeNotice.Stopped>().single()
        val withVk = homeNotices(failed, true, null, false, null, vkHas = true).filterIsInstance<HomeNotice.Stopped>().single()
        assertTrue(!vkLess.toVk && withVk.toVk)
        // D42: with no VK link to choose — «Включить «С сервера»» where the server hands out calls, else «Включить «Свой
        // звонок»»; with one, «Выбрать VK» alone. Each with the line for its button
        assertTrue(vkLess.toOwnCall && !vkLess.toServer && !withVk.toOwnCall && !withVk.toServer)
        val offered = homeNotices(failed, true, null, false, null, vkHas = false, serverOffers = true).filterIsInstance<HomeNotice.Stopped>().single()
        assertTrue(offered.toServer && !offered.toOwnCall && !offered.toVk)
        assertEquals(R.string.home_dion_rooms_text, providerStopText(withVk))
        assertEquals(R.string.home_dion_rooms_text_server, providerStopText(offered))
        assertEquals(R.string.home_dion_rooms_text_own, providerStopText(vkLess))
        val closed = homeNotices(ConnectionState.Failed(StopCause.DION_CLOSED), true, null, false, null, vkHas = false)
            .filterIsInstance<HomeNotice.Stopped>().single()
        assertTrue(closed.toOwnCall && !closed.toVk && providerStopText(closed) == R.string.home_dion_closed_text_own)
        val both = homeNotices(ConnectionState.Failed(StopCause.PROVIDERS_BOTH), true, null, false, null).filterIsInstance<HomeNotice.Stopped>().single()
        assertTrue(both.toOwnCall && !both.toServer && providerStopText(both) == R.string.home_providers_both_text_own)
        val bothOffered = homeNotices(ConnectionState.Failed(StopCause.PROVIDERS_BOTH), true, null, false, null, serverOffers = true)
            .filterIsInstance<HomeNotice.Stopped>().single()
        assertTrue(bothOffered.toServer && !bothOffered.toOwnCall && providerStopText(bothOffered) == R.string.home_providers_both_text)
        // the one rule «Туннель» and «Главная» read: a «По ссылкам» link (the only kind a server gives a room) never offers it
        assertFalse(serverCallsOffered(VkAccess.Hashes, linkMode = true, linkCalls = VkAccess.CALLS_HASHES, ownServerOffers = true))
        assertTrue(serverCallsOffered(VkAccess.Hashes, linkMode = true, linkCalls = VkAccess.CALLS_SERVER, ownServerOffers = false))
        assertTrue(serverCallsOffered(VkAccess.Hashes, linkMode = false, linkCalls = null, ownServerOffers = true))
        assertTrue(serverCallsOffered(VkAccess.Server, linkMode = true, linkCalls = null, ownServerOffers = false))
        // no other stop gets a provider line
        assertNull(providerStopText(homeNotices(ConnectionState.Failed(StopCause.NO_VK_LINKS), true, null, false, null).filterIsInstance<HomeNotice.Stopped>().single()))
        assertTrue(StopCause.toServerHelps(StopCause.PROVIDERS_BOTH) && !StopCause.toVkHelps(StopCause.PROVIDERS_BOTH))
        for (cause in listOf(StopCause.DION_UNREACHABLE, StopCause.DION_ROOMS_DEAD, StopCause.DION_CLOSED)) assertTrue(cause, StopCause.toVkHelps(cause))
        assertEquals(
            TunnelEventParser.Event.Provider("dion", "VK закрыл вход гостям"),
            TunnelEventParser.parse(CsqttConstants.General.CSQTT_EVENT_PREFIX + """PROVIDER|{"provider":"dion","reason":"VK закрыл вход гостям"}"""),
        )
        assertEquals("[Dion] Провайдер: Dion — VK не пустил (VK закрыл вход гостям)", providerLine(TunnelEventParser.Event.Provider("dion", "VK закрыл вход гостям")))
        assertEquals("[Dion] Комната Dion «с сервера 1» не работает · 404 — комнаты нет", dionDeadLine(room, listOf(vk, room), 404))
    }

    @Test
    fun `the sheet keeps a room whole and refuses a line of Dion's site that is none`() {
        assertEquals("$vk,$room", hashesToStore(listOf(vk, room, "https://dion.vc/kqz-mtr-wpa")))
        assertTrue(notDionRoom("https://dion.vc/kqz-mtr-wpa"))
        assertFalse(notDionRoom(room))
        assertFalse(notDionRoom(vk))
    }

    @Test
    fun `the owner's server account is read as its panel says it, never a token`() {
        val status = ServerDionAccount.statusOf(
            JSONObject("""{"state":"ok","guests":"closed","unwritten":true}"""),
            JSONObject("""{"url":"$room","checked":1765000000}"""),
        )
        assertEquals(ServerDionAccount.Status("ok", "closed", 1765000000L, unwritten = true, room = true), status)
        assertTrue(status.works && status.held)
        // the review's F8: a panel that says nothing of Dion is a server older than the card — no block for it
        assertEquals(ServerDionAccount.Status("none", known = false), ServerDionAccount.statusOf(null, null))
        assertTrue(ServerDionAccount.statusOf(JSONObject("""{"state":"none"}"""), null).known)
        // the review's F7: with Dion first the server's VK account is VK's reserve, not «используется» — as its panel says
        val vkAccount = ServerVkAccount.statusOf(JSONObject("""{"state":"ok","guests":"closed"}"""), "server")
        assertTrue(vkAccount.inUse && !vkAccount.copy(prov = Provider.DION).inUse)
        assertEquals("vc-access-token=A; vc-refresh-token=R", ServerDionAccount.cookiesOf("A", " R "))
        assertNull(ServerDionAccount.cookiesOf("A", null))
        assertEquals("A.b", ServerDionAccount.cookieValue("x=1; vc-access-token=A.b; y=2", "vc-access-token"))
        assertNull(ServerDionAccount.cookieValue("vc-access-token=", "vc-access-token"))
    }
}

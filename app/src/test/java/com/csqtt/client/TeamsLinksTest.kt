package com.csqtt.client

import com.csqtt.client.ui.legacy.utils.parseCsqttLink
import com.csqtt.client.ui.tunnel.hashesToStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Card p3-teams-links (card B of plan CALL-PROVIDERS, §13; the operator's D19–D26): VK Teams links, joined by guests —
 * their kind, how a link and the server's push carry them, the one rule of the account as a function of the links held,
 * what a run gives its core and counts, the stop when none works and «Логи»'s line of a dead one.
 */
class TeamsLinksTest {
    private val code = "AbCdEfGhIjKlMnOpQrStUvWxYz0123456789-_AbCdEfGhIjKlMnOpQr"
    private val teams1 = "https://calls.myteam.mail.ru/join/$code"
    private val teams2 = "https://calls.myteam.mail.ru/join/${"B".repeat(56)}"
    private val vk1 = "vkhashAAAAAAAAAAAAAA1"
    private val vk2 = "vkhashAAAAAAAAAAAAAA2"

    @Test
    fun `a Teams link is told by its host, as the core tells it`() {
        // the core's examples (shared/vk_teams.rs a_teams_link_is_told_by_its_host_and_kept_whole)
        assertEquals(code, CallLinks.teamsCode(teams1))
        assertEquals(code, CallLinks.teamsCode("  HTTPS://Calls.MyTeam.Mail.Ru/join/$code "))
        for (other in listOf(
            "http://calls.myteam.mail.ru/join/$code",
            "https://www.calls.myteam.mail.ru/join/$code",
            "https://calls.myteam.mail.ru:443/join/$code",
            "https://user@calls.myteam.mail.ru/join/$code",
            "https://calls.myteam.mail.ru/join/$code?x=1",
            "https://calls.myteam.mail.ru/join/$code#x",
            "https://calls.myteam.mail.ru/join/$code/",
            "https://calls.myteam.mail.ru/call/join/$code",
            "https://calls.myteam.mail.ru/join/short",
            "https://calls.myteam.mail.ru/join/${"a".repeat(129)}",
            "https://calls.myteam.mail.ru/join/abcdefghijklmnop%20",
            "https://vk.com/call/join/$code",
            code,
            "",
        )) {
            assertNull(other, CallLinks.teamsCode(other))
        }
        assertEquals(128, CallLinks.teamsCode("https://calls.myteam.mail.ru/join/${"a".repeat(128)}")?.length)
    }

    @Test
    fun `a run uses the links its «Авторизация» joins, six of each kind`() {
        val links = listOf(vk1, teams1, vk2, teams2)
        assertEquals(listOf(teams1, teams2), CallLinks.forIdentity(links, VkIdentity.Guest))
        assertEquals(listOf(vk1, vk2), CallLinks.forIdentity(links, VkIdentity.Account))
        assertEquals(listOf(teams1, teams2, vk1, vk2), CallLinks.forIdentity(links, VkIdentity.Auto))
        val many = (0 until 8).map { "https://calls.myteam.mail.ru/join/${"t$it".padEnd(20, 'x')}" } + (0 until 8).map { "vkhash${it}".padEnd(20, 'x') }
        assertEquals(6 to 6, CallLinks.capped(many).partition(CallLinks::isTeams).let { (t, v) -> t.size to v.size })
        assertTrue(CallLinks.held("$vk1,$teams1"))
        assertFalse(CallLinks.held("$vk1, $vk2"))
    }

    @Test
    fun `the account is needed by one rule over the way, «Авторизация» and the links held`() {
        // «По ссылкам» with a VK Teams link: the guest first, the account «Авто»'s reserve; «Без входа» needs none
        assertEquals(AccountNeed.Reserve, VkAccess.Hashes.accountNeed(VkIdentity.Auto, teamsHeld = true))
        assertEquals(AccountNeed.None, VkAccess.Hashes.accountNeed(VkIdentity.Guest, teamsHeld = true))
        assertEquals(AccountNeed.Required, VkAccess.Hashes.accountNeed(VkIdentity.Account, teamsHeld = true))
        // with none: as before card B
        assertEquals(AccountNeed.Required, VkAccess.Hashes.accountNeed(VkIdentity.Auto, teamsHeld = false))
        assertTrue(VkAccess.Hashes.guestCannotJoin(VkIdentity.Guest, teamsHeld = false))
        assertFalse(VkAccess.Hashes.guestCannotJoin(VkIdentity.Guest, teamsHeld = true))
        // the core is told the user's choice once a Teams link is held, the account's otherwise
        assertEquals("auto", VkAccess.Hashes.coreIdentity(VkIdentity.Auto, teamsHeld = true))
        assertEquals("guest", VkAccess.Hashes.coreIdentity(VkIdentity.Guest, teamsHeld = true))
        assertEquals("account", VkAccess.Hashes.coreIdentity(VkIdentity.Auto, teamsHeld = false))
        // the other ways do not read the links
        for (held in listOf(true, false)) {
            assertEquals(AccountNeed.Reserve, VkAccess.Around.accountNeed(VkIdentity.Auto, held))
            assertEquals(AccountNeed.None, VkAccess.Server.accountNeed(VkIdentity.Account, held))
        }
        // a Teams run counts «Потоки», plain (D23)
        assertTrue(VkAccess.Hashes.teamsRun(VkIdentity.Auto, teamsHeld = true))
        assertFalse(VkAccess.Hashes.teamsRun(VkIdentity.Account, teamsHeld = true))
        assertFalse(VkAccess.Hashes.teamsRun(VkIdentity.Guest, teamsHeld = false))
        assertTrue(StreamsPlan.plain(VkAccess.Hashes, VkIdentity.Auto, teamsHeld = true))
        assertFalse(StreamsPlan.plain(VkAccess.Hashes, VkIdentity.Account, teamsHeld = true))
    }

    @Test
    fun `a start checks the links its «Авторизация» uses`() {
        val teamsOnly = SourceCalls(listOf(teams1))
        assertTrue(teamsOnly.teamsHeld)
        assertTrue("a guest needs no token", teamsOnly.ready(VkAccess.Hashes, storedToken = false, identity = VkIdentity.Guest))
        assertTrue("«Авто» keeps the account as the reserve", teamsOnly.ready(VkAccess.Hashes, storedToken = false, identity = VkIdentity.Auto))
        assertFalse("«Аккаунт VK» has no VK link", teamsOnly.ready(VkAccess.Hashes, storedToken = true, identity = VkIdentity.Account))
        val vkOnly = SourceCalls(listOf(vk1))
        assertFalse("T6b", vkOnly.ready(VkAccess.Hashes, storedToken = true, identity = VkIdentity.Guest))
        assertFalse(vkOnly.ready(VkAccess.Hashes, storedToken = false, identity = VkIdentity.Auto))
    }

    @Test
    fun `a link carries the server's Teams links under their own key, and a bad one never refuses the link`() {
        val enc = { value: String -> java.net.URLEncoder.encode(value, "UTF-8") }
        val link = parseCsqttLink("csqtt://connect?v=2&host=home.example.net&peer=56000&hashes=$vk1&calls=hashes&teams=${enc(teams1)}+${enc("https://evil.example/x")}+${enc(teams2)}")!!
        assertEquals(listOf(vk1), link.hashes)
        assertEquals(listOf(teams1, teams2), link.teams)
        assertEquals(listOf(vk1, teams1, teams2), link.serverSet)
        assertEquals(emptyList<String>(), parseCsqttLink("csqtt://connect?v=2&host=home.example.net&peer=56000&hashes=$vk1")!!.teams)
    }

    @Test
    fun `the push is the server's whole set, a Teams-only one included`() {
        assertEquals(listOf(vk1, teams1), ReceivedHashes.parse("""{"version":1,"hashes":["$vk1"],"teams":["$teams1","garbage"]}"""))
        assertEquals(listOf(teams1), ReceivedHashes.parse("""{"version":1,"hashes":[],"teams":["$teams1"]}"""))
        // today's message is read as today
        assertEquals(listOf(vk1, vk2), ReceivedHashes.parse("""{"version":1,"hashes":["$vk1","$vk2"]}"""))
        assertNull("nothing replaces a working set", ReceivedHashes.parse("""{"version":1,"hashes":[],"teams":["garbage"]}"""))
        assertNull(ReceivedHashes.parse("""{"version":1,"hashes":["short"],"teams":["$teams1"]}"""))
    }

    @Test
    fun `a Teams run gives its core «Потоки» and both kinds, and its account 3 a VK link`() {
        val params = TunnelParams(
            peer = "203.0.113.7:56000", vkHashes = listOf(teams1, vk1).joinToString(","), workersPerHash = 40, port = 9000,
            connectionPassword = "pw-1234567890", vkHashMode = CsqttConstants.VkAutoHash.MODE_MANUAL,
            vkAuthMode = CsqttConstants.VkAuth.MODE_ACCOUNT, vkIdentity = "auto", streamsPerHash = 8,
        )
        assertTrue(coreTeamsRun(params))
        assertEquals(40, coreStreams(params))
        val command = coreBaseCommand("/native/libclient.so", params, coreStreams(params), coreAuthMode(params))
        val perHash = command.indexOf("-streams-per-hash")
        assertEquals("3", command[perHash + 1])
        assertEquals("auto", command[command.indexOf("-vk-identity") + 1])
        // with the account's identity the run is the VK links' as before
        val account = params.copy(vkIdentity = "account", vkHashes = vk1)
        assertFalse(coreTeamsRun(account))
        assertEquals(8, coreStreams(account))
    }

    @Test
    fun `no working Teams link is a stop with «Включить «Авто»» and «Ссылки на звонки»`() {
        val stop = RunKeeps.onFatal(RunKeeps.TEAMS_LINKS_DEAD_EVENT, "Нет рабочих ссылок VK Teams", VkIdentity.Guest)
        assertEquals(CoreFatal.Stop(StopCause.TEAMS_LINKS_DEAD), stop)
        assertTrue(StopCause.toAutoHelps(StopCause.TEAMS_LINKS_DEAD))
        assertTrue(StopCause.linksHelp(StopCause.TEAMS_LINKS_DEAD))
        assertFalse(StopCause.linksHelp(StopCause.GUEST_CLOSED))
        assertEquals("Нет ссылок VK Teams — добавьте свою, выберите «Авто» или «Свой звонок».", StopCause.GUEST_NO_LINKS)
    }

    @Test
    fun `«Логи» name a dead Teams link by its place, or its code's start, and never mask other addresses`() {
        val server = listOf(vk1, teams1, teams2)
        assertEquals(
            "[VK] Ссылка VK Teams «с сервера 2» не работает · ошибка 951 — звонок не найден · берём следующую ✓",
            teamsDeadLine(teams2, server, 951, "звонок не найден", nextWorks = true),
        )
        assertEquals(
            "[VK] Ссылка VK Teams «AbCdEfGhIj…» не работает · ошибка 951 — звонок не найден",
            teamsDeadLine(teams1, listOf(vk1), 951, "звонок не найден", nextWorks = false),
        )
        val masked = maskOwnerHashes("join $teams1 then https://example.com/page", server)
        assertFalse(masked, masked.contains(code))
        assertTrue(masked, masked.contains("https://example.com/page"))
    }

    @Test
    fun `the sheet keeps a Teams link whole and drops a Teams address that is no call link`() {
        assertEquals("$teams1,$vk1", hashesToStore(listOf(teams1, "calls.myteam.mail.ru/meet/42mQNvXk7pLr2", vk1, "")))
    }
}

package com.csqtt.client

import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.mutablePreferencesOf
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import com.csqtt.client.Store253Snapshots.load
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Card p3-controls-app: a forced routing rule with the user's additions, and the client settings the server's owner fixed. */
class OwnerControlsTest {
    private fun link(host: String, more: String = "") = "csqtt://connect?v=2&host=$host&peer=46000&password=pw&hashes=${"E".repeat(20)}$more"

    /** A link profile in 1, its server's way «По ссылкам» or as [more] says. */
    private fun store(more: String = "&calls=hashes"): MutablePreferences = load(Store253Snapshots.owner).also { prefs ->
        SettingsStore.importLinkKeys(prefs, link("198.51.100.77", more), target = null, name = "Дом")
    }

    private fun MutablePreferences.text(name: String) = this[stringPreferencesKey("${name}_1")]
    private fun MutablePreferences.put(name: String, value: String) { this[stringPreferencesKey("${name}_1")] = value }
    private fun MutablePreferences.put(name: String, value: Boolean) { this[booleanPreferencesKey("${name}_1")] = value }
    private fun view(prefs: MutablePreferences) = SettingsStore.routesViewOf(prefs, 1)
    private fun MutablePreferences.held() = asMap().filterKeys { it.name != "profile_records_epoch" }.mapKeys { it.key.name }

    private val exceptJson = """{"mode":"blacklist","packages":["ru.bank"],"domains":["gov.ru","!bad.gov.ru"],"ips":["10.1.0.0/16"],
        |"domains_mode":"blacklist","ip_mode":"blacklist","template_domains":true,"forced":true}""".trimMargin()
    private val except = parseServerRoutingRule(exceptJson)!!
    private val only = ServerRoutingRule(
        isWhite = true, packages = listOf("org.video"), domains = listOf("video.org"), templateDomains = false,
        ipIsWhite = true, ips = listOf("8.8.8.8"), forced = true,
    )

    // ---- the rule in force

    @Test fun `only a true forced mark forces`() {
        assertTrue(except.forced)
        for (mark in listOf("false", "1", "\"true\"", "null")) {
            assertFalse(mark, parseServerRoutingRule("""{"domains":["a.ru"],"forced":$mark}""")!!.forced)
        }
        assertFalse("an older server's rule", parseServerRoutingRule("""{"domains":["a.ru"]}""")!!.forced)
    }

    @Test fun `a forced rule holds over the profile's own rules, another one does not`() {
        assertEquals(except, ruleInForce(except, own = true, ForcedAdditions.NONE))
        assertEquals(except, ruleInForce(except, own = false, ForcedAdditions.NONE))
        val free = except.copy(forced = false)
        assertNull(ruleInForce(free, own = true, ForcedAdditions(blackDomains = listOf("a.ru"))))
        assertEquals("additions belong to a forced rule", free, ruleInForce(free, own = false, ForcedAdditions(blackDomains = listOf("a.ru"))))
        assertNull(ruleInForce(null, own = false, ForcedAdditions(blackDomains = listOf("a.ru"))))
    }

    @Test fun `the additions join the owner's list in the owner's mode, the other mode's wait`() {
        val added = ForcedAdditions(
            blackApps = listOf("my.bank", "ru.bank"), whiteApps = listOf("my.video"),
            blackDomains = listOf("shop.ru", "gov.ru"), whiteDomains = listOf("news.org"),
            blackIps = listOf("10.2.0.0/16"), whiteIps = listOf("1.1.1.1"),
        )
        val direct = except.with(added)
        assertEquals(listOf("ru.bank", "my.bank"), direct.packages)
        assertEquals("the owner's «!» entry stays the owner's", listOf("gov.ru", "!bad.gov.ru", "shop.ru"), direct.domains)
        assertEquals(listOf("10.1.0.0/16", "10.2.0.0/16"), direct.ips)
        assertTrue(direct.templateDomains && direct.forced && !direct.isWhite && !direct.domainsIsWhite && !direct.ipIsWhite)

        val tunnel = only.with(added)
        assertEquals(listOf("org.video", "my.video"), tunnel.packages)
        assertEquals(listOf("video.org", "news.org"), tunnel.domains)
        assertEquals(listOf("8.8.8.8", "1.1.1.1"), tunnel.ips)
        assertTrue(tunnel.isWhite && tunnel.domainsIsWhite && tunnel.ipIsWhite)
    }

    @Test fun `a kind the owner left empty is every one but the added, whatever its flag says`() {
        // «Только выбранные» with nothing listed runs as everything through the tunnel; an addition must not turn it into «only this»
        val bare = ServerRoutingRule(isWhite = true, packages = emptyList(), domains = emptyList(), templateDomains = true, ipIsWhite = true, forced = true)
        val got = bare.with(ForcedAdditions(blackApps = listOf("my.bank"), whiteApps = listOf("x.y"), blackDomains = listOf("shop.ru"), blackIps = listOf("10.2.0.0/16")))
        assertEquals(false to listOf("my.bank"), got.isWhite to got.packages)
        assertTrue(got.packagesListed)
        assertEquals(false to listOf("shop.ru"), got.domainsIsWhite to got.domains)
        assertFalse("the RU list, idle under «только», does not start by an addition", got.templateDomains)
        assertEquals(false to listOf("10.2.0.0/16"), got.ipIsWhite to got.ips)
        assertEquals("nothing added: as it came", bare, bare.with(ForcedAdditions(whiteApps = listOf("x.y"))))
    }

    @Test fun `an app white list whose every name was refused still refuses to start`() {
        val broken = ServerRoutingRule(isWhite = true, packages = emptyList(), domains = emptyList(), templateDomains = false, packagesListed = true, forced = true)
        assertTrue(broken.with(ForcedAdditions(blackApps = listOf("my.bank"))).let { it.isWhite && it.packages.isEmpty() && it.packagesListed })
        assertEquals("the user's own app through the tunnel", listOf("my.video"), broken.with(ForcedAdditions(whiteApps = listOf("my.video"))).packages)
    }

    // ---- what is stored of it

    private fun ownRules(prefs: MutablePreferences) {
        prefs.put("routing_own", true)
        prefs.put("excluded_apps", "my.bank")
        prefs.put("whitelist_apps", "my.video")
        prefs.put("direct_domains_black", "shop.ru,!never.ru")
        prefs.put("ip_is_whitelist", true)
        prefs.put("direct_ips_white", "1.1.1.1")
        prefs.put("direct_ips_black", "10.9.0.0/16")
    }

    @Test fun `the first forced rule over own rules starts from the lists that acted in its mode, and leaves them alone`() {
        val prefs = store()
        ownRules(prefs)
        val before = prefs.held()
        SettingsStore.noteServerRuleKey(prefs, 1, exceptJson)
        assertEquals(ForcedAdditions(blackApps = listOf("my.bank"), blackDomains = listOf("shop.ru")), view(prefs).added)
        assertEquals(before, prefs.held() - "server_routing_rule_1" - "forced_additions_1")
        assertTrue("the server's rows, though the choice is «Свои правила»", view(prefs).onServer && view(prefs).own)
        assertEquals("ru.bank,my.bank".split(',').toSet(), view(prefs).inForce.rules.blackApps)

        // once: what the user took out stays out
        prefs.put("forced_additions", "{}")
        SettingsStore.noteServerRuleKey(prefs, 1, exceptJson.replace("gov.ru\"", "mos.ru\""))
        assertEquals(ForcedAdditions.NONE, view(prefs).added)

        // the mark goes: own rules again, untouched
        SettingsStore.noteServerRuleKey(prefs, 1, exceptJson.replace(",\"forced\":true", ""))
        assertFalse(view(prefs).onServer)
        assertEquals(setOf("my.bank"), view(prefs).inForce.rules.blackApps)
        assertEquals("shop.ru,!never.ru", view(prefs).inForce.rules.blackDomains)
    }

    @Test fun `a profile on the server's rules starts with nothing added`() {
        val prefs = store()
        ownRules(prefs)
        prefs.put("routing_own", false)
        SettingsStore.noteServerRuleKey(prefs, 1, exceptJson)
        assertNull(prefs.text("forced_additions"))
        assertEquals(except, ruleInForce(view(prefs).serverRule, false, view(prefs).added))
    }

    @Test fun `stored additions are read as checked as typed ones`() {
        val held = ForcedAdditions.stored(
            """{"black_domains":["ok.ru","!no.ru","bad;ips=1","ok.ru",5],"black_ips":["10.0.0.0/8","x"],"black_apps":["a.b","com.vkontakte.android","-"],"white_apps":"no"}""",
        )
        assertEquals(ForcedAdditions(blackApps = listOf("a.b"), blackDomains = listOf("ok.ru"), blackIps = listOf("10.0.0.0/8")), held)
        assertEquals(held, ForcedAdditions.stored(held.toJson()))
        assertEquals(ForcedAdditions.NONE, ForcedAdditions.stored("not json"))
        assertEquals(ForcedAdditions.NONE, ForcedAdditions.stored(null))
    }

    @Test fun `what is typed beside a forced rule is added, or stays with its reason`() {
        assertEquals(Adding(listOf("shop.ru", "bank.ru"), "", null), addEntries("https://shop.ru/x, bank.ru", ips = false, listOf("gov.ru")))
        assertEquals(Adding(listOf("ok.ru"), "!gov.ru", AddRefusal.Forced), addEntries("! gov.ru ok.ru", ips = false, listOf("gov.ru")))
        assertEquals("nothing to put right", Adding(emptyList(), "", AddRefusal.Listed), addEntries("gov.ru", ips = false, listOf("gov.ru")))
        assertEquals(Adding(emptyList(), "слово", AddRefusal.Unread), addEntries("слово", ips = false, emptyList()))
        assertEquals(Adding(listOf("1.2.3.4", "10.0.0.0/8"), "1.2.3", AddRefusal.Unread), addEntries("1.2.3.4 10.0.0.0/8 1.2.3", ips = true, emptyList()))
        val full = (1..RoutingEntries.MAX_LOCAL_ENTRIES).map { "d$it.ru" }
        assertEquals(Adding(emptyList(), "one.ru", AddRefusal.Full), addEntries("one.ru", ips = false, full))
    }

    // ---- the client settings

    @Test fun `the set of a push is read whole, a value it cannot take is the user's`() {
        val all = ClientSet.ofHashes("""{"version":1,"hashes":[],"set":{"calls":true,"prov":true,"streams":25,"dns":true,"lan":false},"calls":"server","prov":"dion"}""")
        assertEquals(ClientSet(calls = "server", prov = Provider.DION, streams = 25, dns = true, lan = false), all)
        assertEquals(all, ClientSet.stored(all!!.toJson()))
        assertEquals("said, and nothing fixed", ClientSet.NONE, ClientSet.ofHashes("""{"version":1,"hashes":[],"set":{}}"""))
        assertNull("a server before 2.6.1", ClientSet.ofHashes("""{"version":1,"hashes":["${"H".repeat(20)}"]}"""))
        for ((streams, read) in listOf("0" to 0, "3" to 3, "100" to 100, "2" to null, "101" to null, "-1" to null, "\"5\"" to null)) {
            assertEquals(streams, read, ClientSet.ofHashes("""{"set":{"streams":$streams}}""")!!.streams)
        }
    }

    @Test fun `a push with no links still brings the set, and one with neither brings nothing`() {
        fun parse(hashes: String) = TunnelEventParser.parse("__CSQTT_EVENT__|HASHES|" + org.json.JSONObject().put("hashes", hashes))
        val event = parse("""{"version":1,"hashes":[],"set":{"lan":true}}""")
        assertEquals(TunnelEventParser.Event.Hashes(emptyList(), Provider.VK, ClientSet(lan = true)), event)
        assertNull(parse("""{"version":1,"hashes":[]}"""))
    }

    @Test fun `the owner's settings lie over the user's own, which are back when they go`() {
        val prefs = store()
        SettingsStore.pickWayKeys(prefs, 1, VkAccess.Around)
        prefs.put("prov_user", Provider.VK)
        prefs.put("lan_bypass", true)
        prefs.put("dns_override", "9.9.9.9")
        val before = prefs.held()

        SettingsStore.noteClientSetKeys(prefs, 1, ClientSet(calls = "hashes", prov = Provider.DION, streams = 25, dns = true, lan = false))
        assertEquals(VkAccess.Hashes, SettingsStore.wayOf(prefs, 1))
        assertEquals(Provider.DION, SettingsStore.providerOf(prefs, 1))
        assertEquals("" to false, view(prefs).dnsOverride to view(prefs).lanBypass)
        assertEquals("nothing of the user's is written, nor of the link's", before, prefs.held() - "client_set_1")

        SettingsStore.noteClientSetKeys(prefs, 1, null)
        assertEquals(VkAccess.Around, SettingsStore.wayOf(prefs, 1))
        assertEquals(Provider.VK, SettingsStore.providerOf(prefs, 1))
        assertEquals("9.9.9.9" to true, view(prefs).dnsOverride to view(prefs).lanBypass)
        assertEquals(before, prefs.held())
    }

    @Test fun `a way the server does not name is not fixed`() {
        for (json in listOf("""{"set":{"calls":true}}""", """{"set":{},"calls":"server"}""", """{"set":{"calls":true},"calls":1}""")) {
            val prefs = store()
            SettingsStore.pickWayKeys(prefs, 1, VkAccess.Around)
            SettingsStore.noteClientSetKeys(prefs, 1, ClientSet.ofHashes(json))
            assertEquals(json, VkAccess.Around, SettingsStore.wayOf(prefs, 1))
            assertNull("nor shown locked", SettingsStore.fixedOf(prefs, 1).set.calls)
        }
    }

    @Test fun `a pick of the failure screen holds under a lock until the owner sends another set`() {
        val prefs = store("&calls=server")
        val set = ClientSet(calls = "server", streams = 20)
        SettingsStore.noteClientSetKeys(prefs, 1, set)
        assertEquals(VkAccess.Server, SettingsStore.wayOf(prefs, 1))

        SettingsStore.pickWayKeys(prefs, 1, VkAccess.Around)
        assertEquals(VkAccess.Around, SettingsStore.wayOf(prefs, 1))
        assertEquals("the row stays locked and says the owner's", FixedSettings(set, callsLeft = true), SettingsStore.fixedOf(prefs, 1))
        SettingsStore.noteClientSetKeys(prefs, 1, set)
        assertEquals("the same set on every connection", VkAccess.Around, SettingsStore.wayOf(prefs, 1))

        SettingsStore.noteClientSetKeys(prefs, 1, set.copy(streams = 30))
        assertEquals(VkAccess.Server, SettingsStore.wayOf(prefs, 1))

        SettingsStore.pickWayKeys(prefs, 1, VkAccess.Around)
        SettingsStore.noteClientSetKeys(prefs, 1, set.copy(calls = "hashes", streams = 30))
        assertEquals("the server's way itself changed", VkAccess.Hashes, SettingsStore.wayOf(prefs, 1))
    }

    @Test fun `another server's link drops what the first one's owner fixed, a new title does not`() {
        val prefs = store()
        SettingsStore.noteClientSetKeys(prefs, 1, ClientSet(dns = true))
        SettingsStore.writeLinkKeys(prefs, 1, link("198.51.100.77", "&calls=server&name=Новое"))
        assertTrue(SettingsStore.clientSetOf(prefs, 1).dns)
        SettingsStore.writeLinkKeys(prefs, 1, link("198.51.100.99"))
        assertEquals(ClientSet.NONE, SettingsStore.clientSetOf(prefs, 1))
    }

    @Test fun `a way the owner changes later reaches a phone on a plain link, and leaves nothing behind when the lock goes`() {
        for (picked in listOf(null, VkAccess.Hashes, VkAccess.Server)) {
            val prefs = store("") // «Свой звонок»: such a link names no way
            picked?.let { SettingsStore.pickWayKeys(prefs, 1, it) }
            val before = prefs.held()
            fun push(json: String) {
                val event = TunnelEventParser.parse("__CSQTT_EVENT__|HASHES|" + org.json.JSONObject().put("hashes", json)) as TunnelEventParser.Event.Hashes
                SettingsStore.noteClientSetKeys(prefs, 1, event.set)
            }
            push("""{"version":1,"hashes":[],"set":{"calls":true,"prov":true},"calls":"server","prov":"dion"}""")
            assertEquals("$picked", VkAccess.Server to Provider.DION, SettingsStore.wayOf(prefs, 1) to SettingsStore.providerOf(prefs, 1))
            assertEquals("server", SettingsStore.fixedOf(prefs, 1).set.calls)
            // the owner lifts the lock and goes back to «Свой звонок» and VK in one save: the server says no way any more
            push("""{"version":1,"hashes":[],"set":{}}""")
            assertEquals("$picked", (picked ?: VkAccess.Around) to Provider.VK, SettingsStore.wayOf(prefs, 1) to SettingsStore.providerOf(prefs, 1))
            assertEquals(before, prefs.held())
        }
    }

    @Test fun `a fixed way no run can start on is the user's to change`() {
        val links = Held(teams = false, vk = true)
        assertTrue("no account for VK links", wayCannotStart(VkAccess.Hashes, VkIdentity.Auto, links, tokenPresent = false, stopped = null))
        assertTrue("a guest", wayCannotStart(VkAccess.Hashes, VkIdentity.Guest, links, tokenPresent = true, stopped = null))
        assertTrue("no link", wayCannotStart(VkAccess.Hashes, VkIdentity.Auto, Held(vk = false), tokenPresent = true, stopped = null))
        assertFalse(wayCannotStart(VkAccess.Hashes, VkIdentity.Auto, links, tokenPresent = true, stopped = null))
        assertFalse(wayCannotStart(VkAccess.Hashes, VkIdentity.Auto, Held(teams = true, vk = false), tokenPresent = false, stopped = null))
        assertFalse(wayCannotStart(VkAccess.Server, VkIdentity.Auto, Held(vk = false), tokenPresent = false, stopped = null))
        // «Свой звонок» under «Авто» starts with no account, and VK can want one: that stop never reached the server
        val own = Held(vk = false)
        assertFalse(wayCannotStart(VkAccess.Around, VkIdentity.Auto, own, tokenPresent = false, stopped = null))
        assertTrue(wayCannotStart(VkAccess.Around, VkIdentity.Auto, own, tokenPresent = false, stopped = StopCause.VK_SIGN_IN))
        val prefs = mutablePreferencesOf()
        SettingsStore.noteStopKeys(prefs, StopCause.VK_SIGN_IN, 1)
        assertEquals("the profile's that stopped, no other's", listOf(null, StopCause.VK_SIGN_IN, null), (0..2).map { SettingsStore.fixedOf(prefs, it).stopped })
        SettingsStore.noteStopKeys(prefs, null, -1)
        assertNull("a new start", SettingsStore.fixedOf(prefs, 1).stopped)
        assertFalse("signed in", wayCannotStart(VkAccess.Around, VkIdentity.Auto, own, tokenPresent = true, stopped = StopCause.VK_SIGN_IN))
        assertFalse("another stop", wayCannotStart(VkAccess.Around, VkIdentity.Auto, own, tokenPresent = false, stopped = StopCause.DEVICE_BOUND))
    }

    @Test fun `rules imported under a forced rule wait, they do not become additions`() {
        val prefs = store()
        SettingsStore.noteServerRuleKey(prefs, 1, exceptJson)
        assertNull("«Правила сервера»: nothing to start from", prefs.text("forced_additions"))
        ownRules(prefs)
        SettingsStore.noteServerRuleKey(prefs, 1, exceptJson)
        assertEquals(ForcedAdditions.NONE, view(prefs).added)
    }

    @Test fun `another server's link drops a forced rule, and leaves one that is not forced`() {
        val prefs = store()
        SettingsStore.noteServerRuleKey(prefs, 1, exceptJson)
        SettingsStore.writeLinkKeys(prefs, 1, link("198.51.100.77", "&name=Новое"))
        assertTrue("the same server", view(prefs).forced)
        SettingsStore.writeLinkKeys(prefs, 1, link("198.51.100.99"))
        assertFalse(view(prefs).forced)
        SettingsStore.noteServerRuleKey(prefs, 1, exceptJson.replace(",\"forced\":true", ""))
        SettingsStore.writeLinkKeys(prefs, 1, link("198.51.100.77"))
        assertTrue("as before the card", prefs.text("server_routing_rule") != null)
    }

    // ---- «Потоки»: the owner's total

    private fun params(streams: Int?, links: Int = 1, access: VkAccess = VkAccess.Hashes, user: Int = 40) = TunnelParams(
        peer = "198.51.100.77:46000", vkHashes = (1..links).joinToString(",") { "$it".padStart(20, 'h') }, workersPerHash = user, port = 0,
        vkAuthMode = access.authMode, vkHashMode = access.hashMode, streamsPerHash = 7, ownerStreams = streams,
    )

    @Test fun `an owner's total runs exactly, within the way's own top`() {
        for (total in listOf(3, 25, 47, 70)) assertEquals(total, coreStreams(params(total, access = VkAccess.Around)))
        assertEquals(70, coreStreams(params(100, access = VkAccess.Around)))
        assertEquals(25, coreStreams(params(25, access = VkAccess.Server)))
        assertEquals("the user's own, in tens", 40, coreStreams(params(null, access = VkAccess.Around, user = 47)))
        val command = coreBaseCommand("/core", params(47, access = VkAccess.Around), 47, coreAuthMode(params(47, access = VkAccess.Around)))
        assertEquals("47", command[command.indexOf("-n") + 1])
        assertTrue("-exact-workers" in command && "-dynamic-workers" !in command)
    }

    @Test fun `by links it is what gives no more than the total, over no more links than streams`() {
        data class Row(val total: Int, val links: Int, val perLink: Int, val used: Int)
        for (row in listOf(Row(25, 3, 8, 3), Row(3, 5, 1, 3), Row(3, 1, 3, 1), Row(100, 2, 10, 2), Row(47, 6, 7, 6), Row(4, 3, 1, 3))) {
            val run = params(row.total, row.links)
            assertEquals("$row", row.perLink, corePerLink(run))
            assertEquals("$row", row.used, runLinks(run).size)
            assertEquals("$row", row.perLink * row.used, coreStreams(run))
            assertTrue("$row", coreStreams(run) <= row.total)
        }
        assertEquals("the user's own count per link", 7 * 5, coreStreams(params(null, 5)))
        assertEquals(5, runLinks(params(null, 5)).size)
    }

    @Test fun `«Динамически» of the owner is «Динамически» on every way`() {
        for (access in VkAccess.entries) assertTrue("$access", coreDynamic(params(0, 2, access)))
        assertEquals(20, coreStreams(params(0, access = VkAccess.Around)))
        assertEquals(6, coreStreams(params(0, 2)))
        assertFalse("a number of the owner's over a user on «Динамически»", coreDynamic(params(25, access = VkAccess.Around, user = 0)))
    }

    // ---- the refusal

    @Test fun `a device with no place stops the run with its own words`() {
        val line = "FATAL_AUTH: у этого ключа нет места для этого устройства: его освобождает владелец сервера, а отвязанное устройство принимается снова через 10 минут"
        assertEquals(StopCause.DEVICE_BOUND, StopCause.deviceBound(line))
        assertEquals(CoreFatal.Stop(StopCause.DEVICE_BOUND), RunKeeps.onFatal("handshake_rejected", line))
        assertNull(StopCause.deviceBound("FATAL_AUTH: достигнут лимит устройств для этого пароля"))
        assertEquals("said whole on «Главная»", StopCause.DEVICE_BOUND, StopCause.masked(StopCause.DEVICE_BOUND, listOf("H".repeat(20))))
    }
}

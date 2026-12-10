package com.csqtt.client

import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import com.csqtt.client.Store253Snapshots.load
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Card p3-b5b-server-rules (P3 plan §0 item 21, «B5b — DESIGN»): «Правила сервера | Свои правила» per profile, the rule a
 * profile's server last sent kept for the screens, «Скопировать правила» with «Вернуть», the rules' file over the server's.
 */
class ServerRulesChoiceTest {
    private val url = "https://sub.example.net/c/1"

    private fun link(host: String) = "csqtt://connect?v=2&host=$host&peer=46000&password=pw&hashes=${"E".repeat(20)}"
    private fun node(profile: Int, name: String) = SubscriptionProfileWrite(
        profile, "csqtt://connect?v=2&host=$name.example.net&peer=56000&password=pw", 20, name, "Мой VPN", url, "uuid-$name",
    )

    /** What the panel sends: apps through the tunnel only, two RU domains direct, one address through the tunnel. */
    private val serverJson = """{"is_whitelist": true, "packages": ["com.example.a", "com.example.b"], "domains_is_whitelist": false,
        |"domains": ["x.ru", "y.ru"], "template_domains": true, "ip_is_whitelist": true, "ips": ["8.8.8.8"]}""".trimMargin()

    /** The owner's profile 0; link profiles «Дом» in 1 and «Офис» in 2; two subscription nodes in 5 and 6. */
    private fun store(): MutablePreferences = load(Store253Snapshots.owner).also { prefs ->
        SettingsStore.importLinkKeys(prefs, link("198.51.100.77"), target = null, name = "Дом")
        SettingsStore.importLinkKeys(prefs, link("198.51.100.78"), target = null, name = "Офис")
        SettingsStore.writeSubscriptionNode(prefs, node(5, "msk-1"), now = 1L)
        SettingsStore.writeSubscriptionNode(prefs, node(6, "ams-1"), now = 1L)
    }

    private fun key(name: String, profile: Int) = if (profile == 0) name else "${name}_$profile"
    private fun MutablePreferences.put(name: String, profile: Int, value: String) { this[stringPreferencesKey(key(name, profile))] = value }
    private fun MutablePreferences.put(name: String, profile: Int, value: Boolean) { this[booleanPreferencesKey(key(name, profile))] = value }

    /** Profile 1's own rules: two apps direct, one domain through the tunnel only, an address direct, the RU list off. */
    private fun ownRules(prefs: MutablePreferences, profile: Int = 1) {
        prefs.put("is_whitelist", profile, false)
        prefs.put("excluded_apps", profile, "org.example.bank,org.example.gov")
        prefs.put("whitelist_apps", profile, "org.example.chat")
        prefs.put("domain_is_whitelist", profile, true)
        prefs.put("direct_domains_black", profile, "a.example")
        prefs.put("direct_domains_white", profile, "b.example")
        prefs.put("template_domains_enabled", profile, false)
        prefs.put("ip_is_whitelist", profile, false)
        prefs.put("direct_ips_black", profile, "10.1.0.0/16")
        prefs.put("lan_bypass", profile, false)
        prefs.put("dns_override", profile, "9.9.9.9")
    }

    private fun view(prefs: MutablePreferences, profile: Int) = SettingsStore.routesViewOf(prefs, profile)
    private fun MutablePreferences.held() = asMap().filterKeys { it.name != "profile_records_epoch" }
    private fun changed(before: Map<*, *>, prefs: MutablePreferences) =
        (before.keys + prefs.held().keys).filter { before[it] != prefs.held()[it] }.map { (it as androidx.datastore.preferences.core.Preferences.Key<*>).name }.toSet()

    @Test fun `the choice goes there and back and leaves the own rules byte for byte`() {
        val prefs = store()
        ownRules(prefs)
        SettingsStore.noteServerRuleKey(prefs, 1, serverJson)
        val before = HashMap(prefs.held())
        assertTrue("a stored rule, the server's chosen by the key's absence", view(prefs, 1).onServer)

        SettingsStore.chooseRulesKeys(prefs, 1, own = true)
        assertEquals(setOf("routing_own_1"), changed(before, prefs))
        assertFalse(view(prefs, 1).onServer)
        assertEquals("the own rules are what is in force", view(prefs, 1).ownRules, view(prefs, 1).inForce)

        SettingsStore.chooseRulesKeys(prefs, 1, own = false)
        assertEquals(before, prefs.held())
        assertEquals(RuleSet.of(parseServerRoutingRule(serverJson)!!), view(prefs, 1).inForce)
    }

    @Test fun `the first own rules of a profile that has none are empty, and the choice is all that is written`() {
        val prefs = store()
        SettingsStore.noteServerRuleKey(prefs, 2, serverJson)
        val before = HashMap(prefs.held())
        SettingsStore.chooseRulesKeys(prefs, 2, own = true)
        assertEquals(setOf("routing_own_2"), changed(before, prefs))
        val own = view(prefs, 2).inForce.rules
        assertTrue(own.blackApps.isEmpty() && own.whiteApps.isEmpty() && !own.appsWhitelist)
        assertEquals("" to "", own.blackDomains to own.blackIps)
    }

    @Test fun `the stored rule is written, replaced by a push, and removed by a connect that brings none`() {
        val prefs = store()
        assertNull("no rule: no choice to show", view(prefs, 1).serverRule)
        SettingsStore.noteServerRuleKey(prefs, 1, serverJson)
        assertEquals(parseServerRoutingRule(serverJson), view(prefs, 1).serverRule)

        val held = HashMap(prefs.held())
        SettingsStore.noteServerRuleKey(prefs, 1, serverJson)
        assertEquals("the same rule again writes nothing", held, prefs.held())

        val pushed = serverJson.replace("\"y.ru\"", "\"z.ru\"")
        SettingsStore.noteServerRuleKey(prefs, 1, pushed)
        assertEquals(listOf("x.ru", "z.ru"), view(prefs, 1).serverRule!!.domains)
        assertNull("another profile's is its own", view(prefs, 2).serverRule)

        SettingsStore.chooseRulesKeys(prefs, 1, own = true)
        SettingsStore.noteServerRuleKey(prefs, 1, null)
        assertNull(view(prefs, 1).serverRule)
        assertFalse(view(prefs, 1).onServer)
        assertEquals("the choice stays the user's, for a rule sent again", true, view(prefs, 1).own)
    }

    @Test fun `a copy puts what the source uses in place of each target's own, and «Вернуть» gives every target back`() {
        val prefs = store()
        ownRules(prefs, 1)
        ownRules(prefs, 6)
        prefs.put("direct_domains_white", 6, "c.example")
        SettingsStore.noteServerRuleKey(prefs, 5, serverJson)
        val before = HashMap(prefs.held())
        val source = view(prefs, 1).inForce

        val done = SettingsStore.copyRulesKeys(prefs, source, listOf(2, 5, 6, 9))
        assertEquals("9 is no profile: passed over", 3, done.profiles)
        for (target in listOf(2, 5, 6)) {
            assertEquals("profile $target", source, view(prefs, target).inForce)
            assertTrue(view(prefs, target).own)
        }
        assertEquals("DNS and the local networks are not copied", "" to true, view(prefs, 2).dnsOverride to view(prefs, 2).lanBypass)
        assertEquals("nor the stored rule", parseServerRoutingRule(serverJson), view(prefs, 5).serverRule)
        assertNull(prefs[stringPreferencesKey("excluded_apps_9")])

        assertTrue(SettingsStore.restoreRemovedKeys(prefs, done.removed))
        assertEquals(before, prefs.held())
    }

    @Test fun `«Вернуть» after a copy is refused once a rule it wrote was changed since`() {
        val prefs = store()
        ownRules(prefs, 1)
        val done = SettingsStore.copyRulesKeys(prefs, view(prefs, 1).inForce, listOf(2))
        prefs.put("direct_ips_black", 2, "10.9.0.0/16")
        assertFalse(SettingsStore.restoreRemovedKeys(prefs, done.removed))
        assertEquals("10.9.0.0/16", prefs[stringPreferencesKey("direct_ips_black_2")])
    }

    @Test fun `a copy from a profile on its server's rule takes the server's lists as own rules`() {
        val prefs = store()
        SettingsStore.noteServerRuleKey(prefs, 5, serverJson)
        ownRules(prefs, 5)
        SettingsStore.copyRulesKeys(prefs, view(prefs, 5).inForce, listOf(2))
        val got = view(prefs, 2).inForce.rules
        assertEquals(true to setOf("com.example.a", "com.example.b"), got.appsWhitelist to got.whiteApps)
        assertTrue("the other mode's list is empty", got.blackApps.isEmpty())
        assertEquals(false to "x.ru,y.ru", got.domainsWhitelist to got.blackDomains)
        assertEquals("", got.whiteDomains)
        assertEquals(true to "8.8.8.8", got.ipsWhitelist to got.whiteIps)
        assertEquals("" to true, got.blackIps to got.templateDomains)
        assertFalse(view(prefs, 2).allApps)
    }

    @Test fun `a server list past the own lists' cap is cut there and the rest counted`() {
        val rule = ServerRoutingRule(
            isWhite = false, packages = emptyList(), domains = (1..1030).map { "d$it.example" }, templateDomains = false,
            ips = (1..1025).map { "10.0.${it / 250}.${it % 250}" },
        )
        val set = RuleSet.of(rule)
        assertEquals(7, set.overCap)
        assertEquals(RoutingEntries.MAX_LOCAL_ENTRIES, set.rules.blackDomains.split(',').size)
        assertEquals(RoutingEntries.MAX_LOCAL_ENTRIES, set.rules.blackIps.split(',').size)
    }

    @Test fun `a server's apps list that names none is every app through the tunnel as own rules too`() {
        // what the run reads as every app through the tunnel (VpnPlan, packagesListed) — an own white list with nothing
        // chosen would refuse to start (the max review's F2)
        val rule = ServerRoutingRule(isWhite = true, packages = emptyList(), domains = emptyList(), templateDomains = false, packagesListed = false)
        val own = RuleSet.of(rule).rules
        assertFalse(own.appsWhitelist)
        assertTrue(own.blackApps.isEmpty() && own.whiteApps.isEmpty())
        // a white list that names packages stays one
        assertTrue(RuleSet.of(rule.copy(packages = listOf("com.example.a"), packagesListed = true)).rules.appsWhitelist)
    }

    @Test fun `each profile says what it uses now`() {
        val prefs = store()
        SettingsStore.noteServerRuleKey(prefs, 5, serverJson)
        assertEquals(RulesUse.Server, view(prefs, 5).use)
        SettingsStore.chooseRulesKeys(prefs, 5, own = true)
        // nothing listed, but the RU list on by default: its domains go direct
        assertEquals(RulesUse.Own, view(prefs, 5).use)
        prefs.put("template_domains_enabled", 5, false)
        assertEquals(RulesUse.AllTunnel, view(prefs, 5).use)
        ownRules(prefs, 1)
        assertEquals(RulesUse.Own, view(prefs, 1).use)
    }

    @Test fun `an import over the server's rule starts from it, and the profile goes on its own rules`() {
        val prefs = store()
        SettingsStore.noteServerRuleKey(prefs, 5, serverJson)
        val shown = view(prefs, 5).inForce
        val plan = RoutingImportPlan(domains = ListsImport(black = listOf("z.ru"), white = null, isWhitelist = false))
        SettingsStore.applyRoutingImportKeys(prefs, 5, plan, base = shown)
        val got = view(prefs, 5)
        assertTrue(got.own)
        assertEquals("the server's apps, as shown", shown.rules.whiteApps, got.whiteApps)
        assertEquals("the file's domains over them", "z.ru", got.routing.directDomainsBlack)
        assertEquals("the server's addresses", "8.8.8.8", got.routing.directIpsWhite)
    }
}

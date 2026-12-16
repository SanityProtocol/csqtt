package com.csqtt.client

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** M-63: the rules' file (and the clipboard's text) is read back whole as it was written. */
class RulesFileRoundTripTest {
    private val rules = RoutingImportCurrent(
        appsWhitelist = true, blackApps = setOf("com.example.bank"), whiteApps = setOf("org.telegram.messenger", "com.android.chrome"),
        domainsWhitelist = false, blackDomains = "mine.example,b.example", whiteDomains = "white.example",
        ipsWhitelist = false, blackIps = "10.0.0.0/8,1.2.3.4-1.2.3.9", whiteIps = "8.8.8.8",
        templateDomains = false,
    )

    private fun ready(text: String, current: RoutingImportCurrent = RoutingImportCurrent()): RoutingImportPlan =
        (RoutingRulesImport.parse(text, apps = true, domains = true, ips = true, current = current) as RoutingImportResult.Ready).plan

    @Test fun everyPartComesBackAsItWasWritten() {
        val plan = ready(RoutingRulesExport.json(rules, apps = true, domains = true, ips = true))
        assertEquals(AppsImport(black = listOf("com.example.bank"), white = listOf("com.android.chrome", "org.telegram.messenger"), isWhitelist = true), plan.apps)
        assertEquals(ListsImport(black = listOf("mine.example", "b.example"), white = listOf("white.example"), isWhitelist = false, templateDomains = false), plan.domains)
        assertEquals(ListsImport(black = listOf("10.0.0.0/8", "1.2.3.4-1.2.3.9"), white = listOf("8.8.8.8"), isWhitelist = false), plan.ips)
        assertEquals(0, plan.skipped)
        assertEquals(Triple(3, 3, 3), Triple(plan.appCount, plan.domainCount, plan.ipCount))
    }

    @Test fun onlyThePartsAskedForAreWrittenAndRead() {
        val text = RoutingRulesExport.json(rules, apps = false, domains = true, ips = false)
        val plan = ready(text)
        assertNull(plan.apps)
        assertNull(plan.ips)
        assertEquals(false, plan.domains?.templateDomains)
    }

    @Test fun aFileWithoutTheRuListsFlagLeavesItAsItIs() {
        // an older file, or one written by hand: «Список RU доменов» is ON when not held, and the import does not turn it off
        val plan = ready("""{"domains": {"active_mode": "blacklist", "blacklist": ["a.example"]}}""")
        assertNull(plan.domains?.templateDomains)
    }

    @Test fun theEntriesLeftOutAreCounted() {
        val plan = ready(
            """{"apps": {"blacklist": ["com.ok.app", "not a package", "x"]},
                "domains": {"blacklist": ["ok.example", "not a domain", "!"]},
                "ips": {"blacklist": ["1.2.3.4", "999.1.1.1"]}}""",
        )
        assertEquals(5, plan.skipped)
        assertTrue(plan.apps?.black == listOf("com.ok.app"))
    }

    @Test fun aForcedDomainKeepsItsMarkAsTheCoreReadsIt() {
        // M-31: «!домен» goes through the tunnel; written apart, the mark is the next entry's, never left out
        assertEquals(
            listOf("!cdn.example.org", "!b.example", "a.example"),
            RoutingEntries.parseDomainsFromText("!cdn.example.org ! b.example, https://www.a.example/x !"),
        )
        val plan = ready("""{"domains": {"active_mode": "blacklist", "blacklist": ["!keep.example", "plain.example"]}}""")
        assertEquals(listOf("!keep.example", "plain.example"), plan.domains?.black)
    }

    @Test fun aClassicFilesFalseForTheRuListIsNotHeldAndAFileOfThisBuildsIs() {
        // classic's export (version 2) wrote false for a switch never touched: the update reads the list ON (F4)
        val classic = ready("""{"version": 2, "domains": {"active_mode": "blacklist", "template_domains": false, "blacklist": []}}""")
        assertNull(classic.domains?.templateDomains)
        val ours = ready(RoutingRulesExport.json(rules, apps = false, domains = true, ips = false))
        assertEquals(false, ours.domains?.templateDomains)
        assertTrue(RoutingRulesExport.json(rules, apps = true, domains = false, ips = false).contains("\"version\": 3"))
    }

    @Test fun plainTextSaysWhatItAddedAndAFileSaysWhatItIs() {
        // F5: a domain added to a list of three is one brought, not four; what the cap leaves out is counted
        val current = RoutingImportCurrent(blackDomains = "a.example,b.example,c.example")
        val plan = ready("d.example a.example", current)
        assertEquals(1, plan.domainCount)
        val many = (1..1030).joinToString(",") { "\"d$it.example\"" }
        val capped = ready("""{"domains": {"blacklist": [$many]}}""")
        // said apart from the malformed: they were only past the cap (the verify's V2)
        assertEquals(0 to 6, capped.skipped to capped.overCap)
        val empty = RoutingRulesImport.parse(" ", true, true, true, RoutingImportCurrent(), ImportSource.File)
        assertEquals(RoutingImportResult.Refused("Файл пуст"), empty)
        val none = RoutingRulesImport.parse("nothing here", false, false, true, RoutingImportCurrent(), ImportSource.File)
        assertEquals(RoutingImportResult.Refused("В файле нет подходящих данных"), none)
    }
}

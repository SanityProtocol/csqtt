package com.csqtt.client

import android.content.Context

/**
 * «Список RU доменов» (P3 plan §0 item 21): the domains of Russian services the core sends direct while the list is on,
 * `assets/domains.txt` — the root `domains.txt` the core embeds, byte for byte (a test holds them equal, so the page on
 * GitHub the dialog opens is this list). Read once a process.
 */
internal object RuDomains {
    /** The fork's public copy, opened by the dialog's «Открыть на GitHub». */
    const val URL = "https://github.com/SanityProtocol/csqtt/blob/main/domains.txt"

    @Volatile
    private var text: String? = null

    private fun read(context: Context): String = text ?: runCatching {
        context.applicationContext.assets.open("domains.txt").bufferedReader().use { it.readText() }
    }.getOrDefault("").also { if (it.isNotEmpty()) text = it }

    /** The list's entries as the core reads them (sni.rs `TEMPLATE_DOMAINS_SET`): each line not empty and not a comment. */
    fun entriesOf(text: String): List<String> = text.lines().map(String::trim).filter { it.isNotEmpty() && !it.startsWith("#") }.distinct()

    /**
     * The entries classic's switch copied into a profile's own black list: those it read as domains — all but the whole
     * zones (a name with no dot), which a profile's own list cannot hold.
     */
    fun copiedOf(text: String): List<String> = RoutingEntries.parseDomainsFromText(text)

    /** How many entries the list holds: what the screens say of it. */
    fun count(context: Context): Int = entriesOf(read(context)).size

    /** What store step 16 and its restore lines take back out of the profiles' own lists. */
    fun of(context: Context): List<String> = copiedOf(read(context))
}

/** A DNS provider by name: the pairs that are it, the first one the one the app sets. */
internal data class DnsProvider(val name: String, val pairs: List<String>) {
    val pair: String get() = pairs.first()
}

/**
 * The one table of DNS providers (plan §0 item 21): [dnsProfileName] names a pair by it, and «Маршруты»'s DNS list offers
 * [SHORT] — the operator's «short list (it will grow later)», by these names.
 */
internal object DnsProviders {
    val ALL = listOf(
        DnsProvider("Yandex DNS", listOf("77.88.8.8,77.88.8.1")),
        DnsProvider("Cloudflare DNS", listOf("1.1.1.1,1.0.0.1")),
        DnsProvider("Google DNS", listOf("8.8.8.8,8.8.4.4")),
        DnsProvider("AdGuard DNS", listOf("94.140.14.14,94.140.15.14")),
        DnsProvider("Xbox DNS", listOf("111.88.96.54,111.88.96.55", "111.88.96.50,111.88.96.51")),
        DnsProvider("Comms DNS", listOf("83.220.169.155,212.109.195.93")),
        DnsProvider("Geohide DNS", listOf("193.233.112.67,193.233.112.88", "95.182.120.241,37.230.192.51")),
        DnsProvider("Quad9 DNS", listOf("9.9.9.9,149.112.112.112")),
        DnsProvider("OpenDNS", listOf("208.67.222.222,208.67.220.220")),
        DnsProvider("Rostelecom DNS", listOf("95.189.32.74,195.208.5.1")),
        DnsProvider("NextDNS", listOf("45.90.28.181,45.90.30.181")),
        DnsProvider("BI.ZONE DNS", listOf("195.208.6.1,195.208.7.1")),
        DnsProvider("НСДИ DNS", listOf("195.208.4.1,195.208.5.1")),
    )

    /** What the list offers between «С сервера» and «Ручной DNS». */
    val SHORT = ALL.take(4)

    /** The provider a stored or sent pair is, as written («a, b» and «a,b» alike); null for any other. */
    fun of(dns: String): DnsProvider? {
        val pair = dns.split(',', ' ', ';').map(String::trim).filter(String::isNotEmpty).joinToString(",")
        return ALL.firstOrNull { pair in it.pairs }
    }
}

/** Why «Ручной DNS» cannot use what was typed, said at the field (D26); null when it can. */
internal enum class DnsRefusal { Count, NotIpv4, Unusable, PrivateNeedsLan }

/**
 * The field's check, the same rule the VPN is built by ([VpnPlan.dnsOverride]): one or two IPv4 addresses, none of them
 * 0.x, 127.x or multicast, and a private one only while «Локальная сеть напрямую» is on (it is then reached directly).
 */
internal fun dnsRefusal(text: String, lanBypass: Boolean): DnsRefusal? {
    val entries = text.split(',', ' ', ';', '\n').map(String::trim).filter(String::isNotEmpty).distinct()
    if (entries.isEmpty() || entries.size > 2) return DnsRefusal.Count
    if (!entries.all(RoutingEntries::isValidIpv4)) return DnsRefusal.NotIpv4
    val firsts = entries.map { it.substringBefore('.').toInt() }
    if (firsts.any { it == 0 || it == 127 || it >= 224 }) return DnsRefusal.Unusable
    if (!lanBypass && entries.any(VpnPlan::isLan)) return DnsRefusal.PrivateNeedsLan
    return null
}

/**
 * What «Маршруты» shows of a profile, read at once ([SettingsStore.routesView]): its own rules (VK's apps are never listed),
 * and since B5b the rule its server last sent ([serverRule]) and the choice between the two ([own]).
 */
internal data class RoutesView(
    val appsWhitelist: Boolean = false,
    val blackApps: Set<String> = emptySet(),
    val whiteApps: Set<String> = emptySet(),
    val allApps: Boolean = false,
    val routing: RoutingSnapshot = RoutingSnapshot(templateDomainsEnabled = true),
    val lanBypass: Boolean = true,
    val dnsOverride: String = "",
    val serverRule: ServerRoutingRule? = null,
    val own: Boolean = false,
    /** Card p3-controls-app: what the user added to a forced rule, and the settings the owner fixed (DNS, the local network). */
    val added: ForcedAdditions = ForcedAdditions.NONE,
    val fixed: ClientSet = ClientSet.NONE,
) {
    /** The owner forced the server's rule: it holds whatever [own] says, and the user adds to it. */
    val forced: Boolean get() = serverRule?.forced == true

    /** «Правила сервера» is the choice, or forced, and there is a rule to follow: the tab shows the server's. */
    val onServer: Boolean get() = serverRule != null && (!own || forced)

    /** The profile's own rules, whole. */
    val ownRules: RuleSet get() = RuleSet(allApps, asImportCurrent)

    /** What the profile uses now — its server's rule or its own: what a copy takes and an export writes (B5b). */
    val inForce: RuleSet get() = ruleInForce(serverRule, own, added)?.let(RuleSet::of) ?: ownRules

    /** What «Скопировать правила» says the profile uses. */
    val use: RulesUse get() = when {
        onServer -> RulesUse.Server
        ownRules.allTunnel -> RulesUse.AllTunnel
        else -> RulesUse.Own
    }

    /** The rules as an import merges into them and an export writes them ([RoutingRulesImport], [RoutingRulesExport]). */
    val asImportCurrent: RoutingImportCurrent
        get() = RoutingImportCurrent(
            appsWhitelist = appsWhitelist, blackApps = blackApps, whiteApps = whiteApps,
            domainsWhitelist = routing.domainIsWhitelist, blackDomains = routing.directDomainsBlack, whiteDomains = routing.directDomainsWhite,
            ipsWhitelist = routing.ipIsWhitelist, blackIps = routing.directIpsBlack, whiteIps = routing.directIpsWhite,
            templateDomains = routing.templateDomainsEnabled,
        )
}

/** «DNS»'s choice for a stored override: «С сервера» (blank), one of [DnsProviders.SHORT] by its pair, else «Ручной DNS». */
internal sealed interface DnsChoice {
    data object Server : DnsChoice
    data class Provider(val provider: DnsProvider) : DnsChoice
    data object Manual : DnsChoice

    companion object {
        fun of(stored: String): DnsChoice = when {
            stored.isBlank() -> Server
            else -> DnsProviders.of(stored)?.takeIf { it in DnsProviders.SHORT }?.let(::Provider) ?: Manual
        }
    }
}

/**
 * A profile's routing rules whole — apps (with «Все с VPN»), domains (with «Список RU доменов»), IPs; not DNS, not the local
 * networks: what «Скопировать правила» takes from a source and writes to its targets (B5b, P3 plan §0 item 21).
 * [overCap]: the entries a server's list held past the own lists' cap, left out.
 */
internal data class RuleSet(val allApps: Boolean, val rules: RoutingImportCurrent, val overCap: Int = 0) {
    /** Nothing goes direct: no app, domain or address listed (or «Все с VPN»), the RU list off or not acting. */
    val allTunnel: Boolean get() {
        val apps = allApps || (!rules.appsWhitelist && rules.blackApps.isEmpty())
        val routing = RoutingSnapshot(
            domainIsWhitelist = rules.domainsWhitelist, directDomainsBlack = rules.blackDomains, directDomainsWhite = rules.whiteDomains,
            templateDomainsEnabled = rules.templateDomains, ipIsWhitelist = rules.ipsWhitelist, directIpsBlack = rules.blackIps,
            directIpsWhite = rules.whiteIps,
        )
        return apps && !routing.hasDomainRules && !routing.hasIpRules
    }

    companion object {
        /**
         * A server's rule as own rules: each kind's mode and list (the other mode's list empty), its RU list choice. An apps
         * white list the server named no package in is every app through the tunnel, as the run reads it (VpnPlan,
         * `packagesListed`) — never an own white list with nothing chosen, which refuses to start (the max review's F2).
         */
        fun of(rule: ServerRoutingRule): RuleSet {
            var over = 0
            fun capped(list: List<String>): String {
                over += (list.size - RoutingEntries.MAX_LOCAL_ENTRIES).coerceAtLeast(0)
                return list.take(RoutingEntries.MAX_LOCAL_ENTRIES).joinToString(",")
            }
            val apps = rule.packages.filter { it !in VpnPlan.DIRECT_PACKAGES }.toSet()
            val white = rule.isWhite && rule.packagesListed
            val domains = capped(rule.domains)
            val ips = capped(rule.ips)
            return RuleSet(
                allApps = false,
                rules = RoutingImportCurrent(
                    appsWhitelist = white,
                    blackApps = if (white) emptySet() else apps,
                    whiteApps = if (white) apps else emptySet(),
                    domainsWhitelist = rule.domainsIsWhite,
                    blackDomains = if (rule.domainsIsWhite) "" else domains,
                    whiteDomains = if (rule.domainsIsWhite) domains else "",
                    ipsWhitelist = rule.ipIsWhite,
                    blackIps = if (rule.ipIsWhite) "" else ips,
                    whiteIps = if (rule.ipIsWhite) ips else "",
                    templateDomains = rule.templateDomains,
                ),
                overCap = over,
            )
        }
    }
}

/** What a profile uses now, as «Скопировать правила» says it of each row. */
internal enum class RulesUse { Server, Own, AllTunnel }

/** Where a copy takes its rules from: a profile — what it uses now — or the rule a profile's server last sent. */
internal sealed interface RulesSource {
    data class Profile(val profile: Int) : RulesSource
    data class Server(val profile: Int) : RulesSource
}

/** A copy done: what it changed (for «Вернуть»), how many profiles took it, the entries left out past the cap. */
internal class CopyDone(val removed: Removed, val profiles: Int, val overCap: Int) {
    companion object {
        val NOTHING = CopyDone(Removed.NOTHING, 0, 0)
    }
}

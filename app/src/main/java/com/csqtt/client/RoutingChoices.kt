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

/** What «Маршруты» shows of a profile's own rules, read at once ([SettingsStore.routesView]); VK's apps are never listed. */
internal data class RoutesView(
    val appsWhitelist: Boolean = false,
    val blackApps: Set<String> = emptySet(),
    val whiteApps: Set<String> = emptySet(),
    val allApps: Boolean = false,
    val routing: RoutingSnapshot = RoutingSnapshot(templateDomainsEnabled = true),
    val lanBypass: Boolean = true,
    val dnsOverride: String = "",
) {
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

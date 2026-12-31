package com.csqtt.client

/** An IPv4 prefix, as the VPN builder takes it. */
internal data class Ipv4Prefix(val address: String, val length: Int) {
    val start: Long get() = ipv4ToLong(address)
    val size: Long get() = 1L shl (32 - length)
    override fun toString() = "$address/$length"

    companion object {
        fun parse(text: String): Ipv4Prefix? {
            val parts = text.trim().split('/', limit = 2)
            val ip = parts[0]
            val length = if (parts.size == 2) parts[1].toIntOrNull() ?: return null else 32
            if (!RoutingEntries.isValidIpv4(ip) || length !in 0..32) return null
            // the network address, so 10.1.2.3/8 and 10.0.0.0/8 are one prefix
            val mask = if (length == 0) 0L else (0xFFFFFFFFL shl (32 - length)) and 0xFFFFFFFFL
            return Ipv4Prefix(longToIpv4(ipv4ToLong(ip) and mask), length)
        }
    }
}

internal fun ipv4ToLong(ip: String): Long = ip.split('.').fold(0L) { acc, part -> (acc shl 8) or part.toLong() }
internal fun longToIpv4(value: Long): String = (3 downTo 0).joinToString(".") { ((value shr (it * 8)) and 0xFF).toString() }

/** What one profile asks of the VPN interface, beside the server's TUNCONF and rule. */
internal data class VpnSettings(
    val appsWhitelist: Boolean = false,
    val whitelistApps: Set<String> = emptySet(),
    val excludedApps: Set<String> = emptySet(),
    /** M-59: «Все с VPN» — every app but the transport ones, both lists kept. */
    val allApps: Boolean = false,
    /** M-64: local networks bypass the tunnel. */
    val lanBypass: Boolean = false,
    /** M-67: one or two IPv4 resolvers in place of the server's. */
    val dnsOverride: String = "",
    val ipsWhitelist: Boolean = false,
    val ips: String = "",
    /** P1 Bt part 2: the interface's MTU, [VpnMtu]. */
    val mtu: Int = CsqttConstants.Vpn.DEFAULT_MTU,
)

/**
 * P1 Bt part 2 (the operator, 2026-11-22): the VPN interface's MTU, per profile. 1500 is the default; at 1280 nothing an
 * app sends is split by the core (the split doubles a packet's exposure to loss); a custom value is any IPv4 MTU up to
 * the server's 1500.
 */
internal object VpnMtu {
    val PRESETS = listOf(CsqttConstants.Vpn.DEFAULT_MTU, CsqttConstants.Vpn.MTU_NO_SPLIT)
    val RANGE = CsqttConstants.Vpn.MIN_MTU..CsqttConstants.Vpn.MAX_MTU

    /** What the interface is built with: a stored value in [RANGE], else the default. */
    fun effective(stored: Int?): Int = stored?.takeIf { it in RANGE } ?: CsqttConstants.Vpn.DEFAULT_MTU

    /** A custom value as typed: digits only, in [RANGE]. */
    fun parse(text: String): Int? = text.trim().takeIf { it.isNotEmpty() && it.all(Char::isDigit) && it.length <= 5 }
        ?.toInt()?.takeIf { it in RANGE }
}

/**
 * Everything the VPN interface is built from (M-59, M-62, M-64, M-66, M-67), decided in one pure function so a test can
 * read it; `TunVpnService` only applies it to a `Builder`. An interface is reused only for an equal plan.
 *
 * IPv6 (M-66 / D25): the plan never holds an IPv6 address or route and the service never calls `allowFamily`, so Android
 * blocks IPv6 for every tunnelled app — an immediate "network unreachable" that apps fall back from, never a leak.
 */
internal data class VpnPlan(
    val clientIp: String,
    val routes: List<Ipv4Prefix>,
    /** API 33+ only: the routes left out of the tunnel. */
    val excludedRoutes: List<Ipv4Prefix>,
    val dnsServers: List<String>,
    /** The DNS servers reached through the tunnel (a /32 route each). */
    val tunnelledDns: List<String>,
    /** Whitelist mode: only these apps. Empty in every other mode. */
    val allowedApps: List<String>,
    /** Blacklist and all-apps modes: these apps bypass (CSQTT itself first). */
    val disallowedApps: List<String>,
    val dnsOverridden: Boolean = false,
    val dnsOverrideRefused: Boolean = false,
    val lanBypass: Boolean = false,
    val mtu: Int = CsqttConstants.Vpn.DEFAULT_MTU,
    val failure: String? = null,
) {
    /** The server's DNS for the «[SERVER] DNS применён» line — none when the device's DNS replaced it (review F3). */
    fun serverDnsForLog(serverDns: String): String? = serverDns.takeUnless { dnsOverridden }

    companion object {
        /** M-62 / D24: VK's own apps — VK Teams' too — never go through the tunnel that VK carries; shown locked. */
        val VK_PACKAGES = listOf(
            CsqttConstants.General.PACKAGE_VK,
            "com.vk.im",
            "com.vk.vkvideo",
            "com.vk.music",
            CsqttConstants.General.PACKAGE_VK_CALLS,
            // VK Teams (now VK WorkSpace; RuStore ru.mail.biz.avocado, the Play listing's id): the tunnel can go through its
            // calls too — cards p3-teams-guests, p3-teams-links (the operator, 2026-12-11)
            "ru.mail.biz.avocado",
        )

        /** Dion's own app (the operator, 2026-12-11: «same as VK»): the tunnel can go through Dion too — card p3-dion. */
        val DION_PACKAGES = listOf("center.basis.dion")

        /**
         * Every app that never goes through the tunnel because the tunnel itself may go through its calls: VK's and Dion's.
         * The one list the plan, the lists, the presets and the server's rule read; each provider's own row names its own.
         */
        val DIRECT_PACKAGES = VK_PACKAGES + DION_PACKAGES

        /** M-64: private, link-local, CGNAT, multicast and reserved IPv4 (PR #52's 224/3 included). */
        val LAN_PREFIXES = listOf("10.0.0.0/8", "100.64.0.0/10", "169.254.0.0/16", "172.16.0.0/12", "192.168.0.0/16", "224.0.0.0/3")
            .map { requireNotNull(Ipv4Prefix.parse(it)) }

        private const val FALLBACK_DNS = "77.88.8.8"
        private const val TIRAMISU = 33

        fun isLan(ip: String): Boolean {
            val value = ipv4ToLong(ip)
            return LAN_PREFIXES.any { value >= it.start && value < it.start + it.size }
        }

        /**
         * M-67 / D26: one or two IPv4 resolvers, comma or space separated. A public address goes through the tunnel; a
         * private one only with LAN bypass on (it is then reached directly). Null = no usable override.
         */
        fun dnsOverride(text: String, lanBypass: Boolean): List<String>? =
            if (dnsRefusal(text, lanBypass) != null) null
            else text.split(',', ' ', ';', '\n').map(String::trim).filter(String::isNotEmpty).distinct()

        /** The IPv4 space minus [excluded]: below API 33 the routes themselves leave the excluded ranges out. */
        fun complement(excluded: List<Ipv4Prefix>): List<Ipv4Prefix> {
            var pieces = listOf(Ipv4Prefix("0.0.0.0", 0))
            for (cut in excluded) {
                pieces = pieces.flatMap { piece -> subtract(piece, cut) }
            }
            return pieces.sortedBy { it.start }
        }

        private fun subtract(piece: Ipv4Prefix, cut: Ipv4Prefix): List<Ipv4Prefix> {
            val pieceEnd = piece.start + piece.size
            val cutEnd = cut.start + cut.size
            if (cutEnd <= piece.start || cut.start >= pieceEnd) return listOf(piece)   // apart
            if (cut.start <= piece.start && cutEnd >= pieceEnd) return emptyList()     // covered
            // the cut lies inside: split the piece in halves and keep going
            val half = piece.length + 1
            val low = Ipv4Prefix(piece.address, half)
            val high = Ipv4Prefix(longToIpv4(piece.start + (piece.size / 2)), half)
            return subtract(low, cut) + subtract(high, cut)
        }

        /** The local app rules as the interface takes them: the mode, and that mode's list — none under «Все с VPN». */
        private fun localApps(settings: VpnSettings): Pair<Boolean, Set<String>> = when {
            settings.allApps -> false to emptySet()
            settings.appsWhitelist -> true to settings.whitelistApps
            else -> false to settings.excludedApps
        }

        /**
         * An IP rule's prefixes: an address, an address/prefix, or a range `a-b` cut into the prefixes that cover it
         * exactly. Nothing for a malformed entry.
         */
        fun rulePrefixes(entry: String): List<Ipv4Prefix> {
            val item = entry.trim()
            if (!item.contains('-')) return listOfNotNull(Ipv4Prefix.parse(item))
            val (low, high) = item.split('-', limit = 2).map(String::trim)
            if (!RoutingEntries.isValidIpv4(low) || !RoutingEntries.isValidIpv4(high)) return emptyList()
            var start = ipv4ToLong(low)
            val end = ipv4ToLong(high)
            val out = mutableListOf<Ipv4Prefix>()
            while (start <= end) {
                // the largest block that starts here and ends within the range
                var length = 32
                while (length > 0) {
                    val size = 1L shl (32 - (length - 1))
                    if (start % size != 0L || start + size - 1 > end) break
                    length--
                }
                out += Ipv4Prefix(longToIpv4(start), length)
                start += 1L shl (32 - length)
            }
            return out
        }

        /**
         * What of a list «through the tunnel» lies in the local networks: those parts keep a route into the tunnel while
         * the local networks go direct («Сети VPN-сервера остаются в туннеле», plan §0 item 21 — a list that says
         * «through the tunnel» says it of a private address too). Prefixes nest or are apart, so the part is the smaller.
         */
        fun lanParts(entries: List<String>): List<Ipv4Prefix> = entries.flatMap(::rulePrefixes).flatMap { entry ->
            LAN_PREFIXES.mapNotNull { lan ->
                when {
                    entry.start >= lan.start && entry.start + entry.size <= lan.start + lan.size -> entry
                    lan.start >= entry.start && lan.start + lan.size <= entry.start + entry.size -> lan
                    else -> null
                }
            }
        }.distinct()

        /**
         * The tunnel's own /24, the client address's: every csqtt server hands its pool out of one /24
         * (`rust-server/model.rs` `ip_in_pool`), where the server's own address, its DNS and its panel are.
         */
        fun tunnelSubnet(clientIp: String): Ipv4Prefix? = Ipv4Prefix.parse("$clientIp/24")

        /** The white IP list of [settings] when it is the one in force; nothing in blacklist mode. */
        private fun localWhiteIps(settings: VpnSettings): List<String> =
            if (settings.ipsWhitelist) settings.ips.split(",", " ", "\n", "\t").map(String::trim).filter(String::isNotEmpty) else emptyList()

        /** The local IP rules as the interface takes them: the black list's prefixes, and nothing from a white list. */
        private fun localIpExclusions(settings: VpnSettings): List<Ipv4Prefix> =
            if (settings.ipsWhitelist) emptyList()
            else settings.ips.split(",", " ", "\n", "\t").map(String::trim).filter(String::isNotEmpty).mapNotNull(Ipv4Prefix::parse)

        /**
         * [settings] with everything the interface does not take from them left out: the app list of the other mode
         * (both under «Все с VPN»), a white IP list, and either IP list before Android 13 — the interface takes the
         * black one alone, as routes left out of the tunnel, and the core routes by both.
         */
        private fun asTaken(settings: VpnSettings, sdk: Int): VpnSettings {
            val (whitelist, selected) = localApps(settings)
            return settings.copy(
                appsWhitelist = whitelist,
                whitelistApps = if (whitelist) selected else emptySet(),
                excludedApps = if (whitelist) emptySet() else selected,
                allApps = false,
                ipsWhitelist = false,
                ips = if (sdk >= TIRAMISU) localIpExclusions(settings).map(Ipv4Prefix::toString).distinct().sorted().joinToString(",") else "",
            )
        }

        /**
         * Whether an edit of a profile's settings changes the interface built from them, so that a tunnel running on
         * that profile has its interface made again (card p3-apply-bar: the IP list's dialog and a config file's
         * import, which stored and made nothing again). An edit of what the interface does not take ([asTaken]) builds
         * the same interface and makes nothing again: the core takes its own part by the routing observer's push.
         */
        fun settingsDiffer(before: VpnSettings, after: VpnSettings, sdk: Int): Boolean =
            asTaken(before, sdk) != asTaken(after, sdk) || keptWhite(before) != keptWhite(after)

        /** What a white IP list adds to the interface: its private parts' routes, while the local networks go direct. */
        private fun keptWhite(settings: VpnSettings): List<Ipv4Prefix> =
            if (settings.lanBypass) lanParts(localWhiteIps(settings)) else emptyList()

        private fun serverResolvers(serverDns: String): List<String> = serverDns.split(",").map(String::trim)
            // IPv4 only (M-66); Android refuses a loopback or any-address resolver, so those fall back too (review F1)
            .filter { it.isNotEmpty() && !it.contains(":") && RoutingEntries.isValidIpv4(it) }
            .filter { it.substringBefore('.').toInt() !in setOf(0, 127) }
            .ifEmpty { listOf(FALLBACK_DNS) }

        /**
         * The resolvers of «Раздать VPN»'s guests: those [plan] reaches through the tunnel, the one way a guest has. A
         * resolver of the phone's own local network is none of them: the server's then.
         */
        fun guestResolvers(plan: VpnPlan, serverDns: String): List<String> = plan.tunnelledDns.ifEmpty { serverResolvers(serverDns) }

        fun of(
            sdk: Int,
            ownPackage: String,
            clientIp: String,
            serverDns: String,
            serverRule: ServerRoutingRule?,
            settings: VpnSettings,
            installed: (String) -> Boolean,
        ): VpnPlan {
            val transport = (listOf(ownPackage) + DIRECT_PACKAGES).toSet()
            val override = settings.dnsOverride.takeIf { it.isNotBlank() }?.let { dnsOverride(it, settings.lanBypass) }
            val serverDnsList = serverResolvers(serverDns)
            val dns = override ?: serverDnsList
            // a private override (only allowed with LAN bypass) is reached directly; every other resolver — the server's
            // too, even a private one on the server's side — through the tunnel, by its own /32 route
            val tunnelledDns = override?.filterNot { isLan(it) } ?: serverDnsList

            val excluded = mutableListOf<Ipv4Prefix>()
            if (settings.lanBypass) excluded += LAN_PREFIXES
            // a local IP blacklist (no server rule) or the server's: excluded routes, API 33+ only, as before
            val ipBlacklist = when {
                serverRule != null -> if (!serverRule.ipIsWhite) serverRule.ips.mapNotNull(Ipv4Prefix::parse) else emptyList()
                else -> localIpExclusions(settings)
            }
            // with the local networks direct, the server's own network stays in the tunnel: the tunnel's /24 and the
            // private parts of an IP list in force that says «through the tunnel» — more specific than the local
            // network they lie in, so they win over it (as the server DNS's /32 does)
            val kept = if (!settings.lanBypass) emptyList() else {
                val white = when {
                    serverRule != null -> if (serverRule.ipIsWhite) serverRule.ips else emptyList()
                    else -> localWhiteIps(settings)
                }
                (listOfNotNull(tunnelSubnet(clientIp)) + lanParts(white)).distinct()
            }
            val routes: List<Ipv4Prefix>
            val excludedRoutes: List<Ipv4Prefix>
            if (sdk >= TIRAMISU) {
                routes = listOf(Ipv4Prefix("0.0.0.0", 0)) + kept
                // a local network kept in the tunnel whole (a white list's «10.0.0.0/8») is not excluded too: Android's
                // excludeRoute overrides an addRoute of the same destination (the review's F1)
                excludedRoutes = (excluded + ipBlacklist).distinct()
                    .filterNot { cut -> kept.any { it.start <= cut.start && cut.start + cut.size <= it.start + it.size } }
            } else {
                routes = (if (settings.lanBypass) complement(LAN_PREFIXES) else listOf(Ipv4Prefix("0.0.0.0", 0))) + kept
                excludedRoutes = emptyList()
            }

            val (whitelist, selected) = if (serverRule != null) serverRule.isWhite to serverRule.packages.toSet() else localApps(settings)
            fun plan(allowed: List<String> = emptyList(), disallowed: List<String> = emptyList(), failure: String? = null) = VpnPlan(
                clientIp = clientIp,
                routes = routes,
                excludedRoutes = excludedRoutes,
                dnsServers = dns,
                tunnelledDns = tunnelledDns,
                allowedApps = allowed,
                disallowedApps = disallowed,
                dnsOverridden = override != null,
                dnsOverrideRefused = settings.dnsOverride.isNotBlank() && override == null,
                lanBypass = settings.lanBypass,
                mtu = VpnMtu.effective(settings.mtu),
                failure = failure,
            )
            val bypassing = { extra: Set<String> ->
                listOf(ownPackage) + (transport + extra).filter { it != ownPackage && installed(it) }.sorted()
            }
            if (!whitelist) return plan(disallowed = bypassing(selected))
            val included = selected.filter { it !in transport && installed(it) }.sorted()
            if (included.isNotEmpty()) return plan(allowed = included)
            // a server's empty package list is a device-wide domain/IP rule; a list that named apps never broadens
            return if (serverRule == null || serverRule.packagesListed) {
                plan(failure = "Whitelist пуст: выберите хотя бы одно установленное приложение")
            } else {
                plan(disallowed = bypassing(emptySet()))
            }
        }
    }
}

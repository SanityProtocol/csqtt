package com.csqtt.client

import org.json.JSONArray
import org.json.JSONObject

/*
 * Card p3-controls-app (swg docs/OWNER-CONTROLS-PLAN.md §3, §4): what a server's owner decides for the apps of the
 * server's users — client settings that are theirs to set (the `set` of the HASHES message) and a routing rule marked
 * `forced`, with what the user adds to it.
 */

/**
 * The client settings the owner fixed, as the server last sent them; a field that is not fixed is the user's. It is laid
 * over the user's values where the store is read and never written over them, so they are back once a field goes.
 */
data class ClientSet(
    /** «Звонки»: the server's own way, as a link's `calls` names it ("own" too); null — the user's. */
    val calls: String? = null,
    /** «Провайдер»: the server's own ([Provider]); null — the user's. */
    val prov: String? = null,
    /** «Потоки»: the run's total, 0 — «Динамически»; null — the user's. */
    val streams: Int? = null,
    /** «DNS»: the server's. */
    val dns: Boolean = false,
    /** «Локальная сеть напрямую»; null — the user's. */
    val lan: Boolean? = null,
) {
    val isEmpty: Boolean get() = this == NONE

    fun toJson(): String = JSONObject().apply {
        calls?.let { put("calls", it) }
        prov?.let { put("prov", it) }
        streams?.let { put("streams", it) }
        if (dns) put("dns", true)
        lan?.let { put("lan", it) }
    }.toString()

    companion object {
        val NONE = ClientSet()

        /** The fewest streams an owner can set, the core's own floor of an exact count (rust-client `run_streams`). */
        private const val MIN_STREAMS = 3

        /** A field this build does not know, or one whose value it cannot take, is the user's. */
        fun of(json: JSONObject): ClientSet = ClientSet(
            calls = (json.opt("calls") as? String)?.takeIf { it.isNotBlank() },
            prov = (json.opt("prov") as? String)?.let(Provider::of),
            streams = (json.opt("streams") as? Int)?.takeIf { it == CsqttConstants.Tunnel.DYNAMIC_STREAMS || it in MIN_STREAMS..CsqttConstants.Tunnel.MAX_WORKERS },
            dns = json.opt("dns") == true,
            lan = json.opt("lan") as? Boolean,
        )

        /** As the store holds it; absent or unreadable: nothing fixed. */
        fun stored(json: String?): ClientSet = json?.let { runCatching { of(JSONObject(it)) }.getOrNull() } ?: NONE

        /**
         * The `set` of a HASHES message; null where the message has none (a server before 2.6.1). Its `calls` and
         * `prov` say only that the way and the provider are fixed; which ones is beside the set, as a plain link names those of the
         * day it was made. Not said: not fixed.
         */
        fun ofHashes(json: String): ClientSet? = runCatching {
            val message = JSONObject(json)
            val set = message.optJSONObject("set") ?: return@runCatching null
            fun beside(name: String) = (message.opt(name) as? String)?.takeIf { it.isNotBlank() && set.opt(name) == true }
            of(set).copy(calls = beside("calls"), prov = beside("prov")?.let(Provider::of))
        }.getOrNull()
    }
}

/**
 * What the screens lock: the [set], and the two of it the failure screen's buttons can go over — a server or a provider that
 * does not answer from this network never strands the user. Such a pick runs until the owner sends another set; its row
 * stays locked and says what the owner set.
 */
internal data class FixedSettings(val set: ClientSet = ClientSet.NONE, val callsLeft: Boolean = false, val provLeft: Boolean = false, val stopped: String? = null)

/**
 * Whether no run can start on the way [access] with what the profile and the phone hold ([startBlocker]'s last three): no
 * account for the calls that need one, or no link; or the profile's last start ended ([stopped]) with a cause a sign-in resolves
 * ([StopCause.signInHelps]) and the phone has none. A way the owner fixed is then the user's to change: with no run no other set ever comes, nor would the lock's end.
 */
internal fun wayCannotStart(access: VkAccess, identity: VkIdentity, held: Held, tokenPresent: Boolean, stopped: String?): Boolean =
    access.guestCannotJoin(identity, held) || (access.needsAccount(identity, held) && !tokenPresent) ||
        (access == VkAccess.Hashes && !held.vk && !held.teams && !held.dion) ||
        (!tokenPresent && stopped != null && StopCause.signInHelps(stopped))

/**
 * The owner's «Потоки» is a TOTAL (planning, 2026-12-23): it runs exactly, never rounded to tens as a user's own count
 * is, within the way's own top and a subscription's power. By links with the account the core counts streams per link,
 * so there it is what gives no more than the total: 1–10 a link, over no more VK links than there are streams.
 */
internal object OwnerStreams {
    /** The VK links a by-account run uses of [vkLinks]. */
    fun links(total: Int, vkLinks: Int): Int = if (total == CsqttConstants.Tunnel.DYNAMIC_STREAMS) vkLinks else minOf(vkLinks, total)

    /** What each link gets: «Динамически» as it is, else [total] over the links, rounded down. */
    fun perLink(total: Int, vkLinks: Int): Int =
        if (total == PerHashStreams.DYNAMIC) total else (total / links(total, vkLinks).coerceAtLeast(1)).coerceIn(PerHashStreams.MIN, PerHashStreams.MAX)

    /** The total a run by links with the account has. */
    fun onLinks(total: Int, vkLinks: Int): Int = PerHashStreams.perLink(perLink(total, vkLinks)) * links(total, vkLinks).coerceAtLeast(1)

    /** The total of every other way: at most [top]. */
    fun capped(total: Int, top: Int): Int = if (total == CsqttConstants.Tunnel.DYNAMIC_STREAMS) total else minOf(total, top)
}

/**
 * What the user adds to the owner's forced rule, two lists a kind: one made in «Всё, кроме выбранных» (`black`), one made in
 * «Только выбранные» (`white`). Only the list of the mode the owner's rule is in acts; the other waits. The profile's own
 * rules («Свои правила») are another set, which nothing here writes.
 */
internal data class ForcedAdditions(
    val blackApps: List<String> = emptyList(),
    val whiteApps: List<String> = emptyList(),
    val blackDomains: List<String> = emptyList(),
    val whiteDomains: List<String> = emptyList(),
    val blackIps: List<String> = emptyList(),
    val whiteIps: List<String> = emptyList(),
) {
    fun apps(white: Boolean) = if (white) whiteApps else blackApps
    fun domains(white: Boolean) = if (white) whiteDomains else blackDomains
    fun ips(white: Boolean) = if (white) whiteIps else blackIps

    fun withApps(white: Boolean, list: List<String>) = list.sorted().let { if (white) copy(whiteApps = it) else copy(blackApps = it) }
    fun withDomains(white: Boolean, list: List<String>) = if (white) copy(whiteDomains = list) else copy(blackDomains = list)
    fun withIps(white: Boolean, list: List<String>) = if (white) copy(whiteIps = list) else copy(blackIps = list)

    fun toJson(): String = JSONObject().apply {
        for ((name, list) in lists()) if (list.isNotEmpty()) put(name, JSONArray(list))
    }.toString()

    private fun lists() = listOf(
        "black_apps" to blackApps, "white_apps" to whiteApps, "black_domains" to blackDomains,
        "white_domains" to whiteDomains, "black_ips" to blackIps, "white_ips" to whiteIps,
    )

    companion object {
        val NONE = ForcedAdditions()

        /** As stored — a restored file's too, so every entry is checked as one typed is; «!домен» is never an addition. */
        fun stored(json: String?): ForcedAdditions {
            val root = json?.let { runCatching { JSONObject(it) }.getOrNull() } ?: return NONE
            fun list(name: String, valid: (String) -> Boolean): List<String> {
                val array = root.optJSONArray(name) ?: return emptyList()
                return (0 until array.length()).mapNotNull { array.opt(it) as? String }.filter(valid).distinct().take(RoutingEntries.MAX_LOCAL_ENTRIES)
            }
            return ForcedAdditions(
                blackApps = list("black_apps", ::addableApp), whiteApps = list("white_apps", ::addableApp),
                blackDomains = list("black_domains", RoutingEntries::isValidDomain), whiteDomains = list("white_domains", RoutingEntries::isValidDomain),
                blackIps = list("black_ips", RoutingEntries::isValidIpRule), whiteIps = list("white_ips", RoutingEntries::isValidIpRule),
            )
        }

        private fun addableApp(name: String) = isRoutingPackageName(name) && name !in VpnPlan.DIRECT_PACKAGES

        /**
         * What a profile on «Свои правила» starts with when its server's rule is first forced: its own list of each kind
         * that is in the owner's mode, so what went direct still does.
         */
        fun startingFrom(own: RoutesView, rule: ServerRoutingRule): ForcedAdditions {
            val mine = own.asImportCurrent
            var made = NONE
            if (mine.appsWhitelist == rule.appsOnlyListed && !own.allApps) {
                made = made.withApps(mine.appsWhitelist, (if (mine.appsWhitelist) mine.whiteApps else mine.blackApps).filter(::addableApp))
            }
            if (mine.domainsWhitelist == rule.domainsOnlyListed) {
                made = made.withDomains(mine.domainsWhitelist, RoutingEntries.parseDomainsFromText(own.routing.activeDomains).filterNot { it.startsWith("!") })
            }
            if (mine.ipsWhitelist == rule.ipsOnlyListed) {
                made = made.withIps(mine.ipsWhitelist, RoutingEntries.parseIpsFromText(own.routing.activeIps))
            }
            return made
        }
    }
}

/** Why an entry typed beside a forced rule was not added. */
internal enum class AddRefusal {
    /** «!домен»: it would undo the owner's entry in «Всё, кроме выбранных», and is needless in «Только выбранные». */
    Forced,

    /** The owner or the user listed it already. */
    Listed,

    /** No domain, or no address. */
    Unread,

    /** The list holds as many as the own lists do. */
    Full,
}

/** What [addEntries] took of a text: the new [entries]; what it did not take, [left] to the field, and why ([refusal], the first one's). */
internal data class Adding(val entries: List<String>, val left: String, val refusal: AddRefusal?)

/** Domains, or addresses ([ips]), typed or pasted beside a forced rule whose list and the user's hold [held] already. */
internal fun addEntries(text: String, ips: Boolean, held: Collection<String>): Adding {
    val taken = mutableListOf<String>()
    val left = mutableListOf<String>()
    var refusal: AddRefusal? = null
    val known = held.toHashSet()
    // «! домен», written apart, is one entry (RoutingEntries.parseDomainsFromText reads it so)
    for (raw in text.replace(Regex("!\\s+"), "!").split(Regex("[,;\\s]+")).filter(String::isNotEmpty)) {
        val entry = if (ips) RoutingEntries.cleanIpRule(raw) else RoutingEntries.cleanDomain(raw)
        val why = when {
            !ips && raw.startsWith("!") -> AddRefusal.Forced
            !(if (ips) RoutingEntries.isValidIpRule(entry) else RoutingEntries.isValidDomain(entry)) -> AddRefusal.Unread
            entry in known -> AddRefusal.Listed
            known.size >= RoutingEntries.MAX_LOCAL_ENTRIES -> AddRefusal.Full
            else -> null
        }
        if (why == null) {
            taken += entry
            known += entry
        } else {
            // one already listed needs nothing put right
            if (why != AddRefusal.Listed) left += raw
            refusal = refusal ?: why
        }
    }
    return Adding(taken, left.joinToString(" "), refusal)
}

/** The owner's mode of each kind: a kind they left empty is «Всё, кроме выбранных» with nothing chosen, whatever its flag says. */
internal val ServerRoutingRule.appsOnlyListed: Boolean get() = isWhite && packagesListed
internal val ServerRoutingRule.domainsOnlyListed: Boolean get() = domainsIsWhite && domains.isNotEmpty()
internal val ServerRoutingRule.ipsOnlyListed: Boolean get() = ipIsWhite && ips.isNotEmpty()

/** A forced rule with the user's [added] beside the owner's entries, in the owner's mode; with nothing to add, the rule as it came. */
internal fun ServerRoutingRule.with(added: ForcedAdditions): ServerRoutingRule {
    var rule = this
    val apps = added.apps(appsOnlyListed) - packages.toSet()
    if (apps.isNotEmpty()) rule = rule.copy(isWhite = appsOnlyListed, packages = packages + apps, packagesListed = true)
    val more = added.domains(domainsOnlyListed) - domains.toSet()
    if (more.isNotEmpty()) {
        rule = rule.copy(
            domainsIsWhite = domainsOnlyListed,
            domains = domains + more,
            // the RU list acts in «кроме» alone: an owner's empty «только» becomes one here, and its list stays idle
            templateDomains = templateDomains && domainsIsWhite == domainsOnlyListed,
        )
    }
    val addresses = added.ips(ipsOnlyListed) - ips.toSet()
    if (addresses.isNotEmpty()) rule = rule.copy(ipIsWhite = ipsOnlyListed, ips = ips + addresses)
    return rule
}

/** The rule in force: a forced one whatever the profile chose, with the user's additions; any other unless «Свои правила». */
internal fun ruleInForce(sent: ServerRoutingRule?, own: Boolean, added: ForcedAdditions): ServerRoutingRule? =
    if (sent?.forced == true) sent.with(added) else sent?.takeUnless { own }

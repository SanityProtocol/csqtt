package com.csqtt.client

import org.json.JSONArray
import org.json.JSONObject

/** One section of a rules import; a null field leaves the stored value as it is. */
internal data class AppsImport(val black: List<String>?, val white: List<String>?, val isWhitelist: Boolean?)
internal data class ListsImport(
    val black: List<String>?,
    val white: List<String>?,
    val isWhitelist: Boolean?,
    val templateDomains: Boolean? = null,
)

/**
 * Everything an import writes, validated as a whole before the one write (M-63). [skipped]: the entries of a file's
 * lists left out as malformed, for the result's line (W20).
 */
internal data class RoutingImportPlan(
    val apps: AppsImport? = null,
    val domains: ListsImport? = null,
    val ips: ListsImport? = null,
    val skipped: Int = 0,
    /** The entries past a list's cap ([RoutingEntries.MAX_LOCAL_ENTRIES]), left out: said apart from the malformed (V2). */
    val overCap: Int = 0,
    /** Plain text adds to a list: what it brought there that the list did not hold. Null: a file's whole lists. */
    val added: Triple<Int, Int, Int>? = null,
) {
    val isEmpty: Boolean get() = apps == null && domains == null && ips == null

    /** What the import brings, by kind: a file's lists as they replace the stored ones, or what plain text added. */
    val appCount: Int get() = added?.first ?: apps?.let { (it.black.orEmpty() + it.white.orEmpty()).distinct().size } ?: 0
    val domainCount: Int get() = added?.second ?: domains?.let { (it.black.orEmpty() + it.white.orEmpty()).distinct().size } ?: 0
    val ipCount: Int get() = added?.third ?: ips?.let { (it.black.orEmpty() + it.white.orEmpty()).distinct().size } ?: 0
}

/** Where an import's text came from: what a refusal says of it (the review's F5). */
internal enum class ImportSource { Clipboard, File }

/** The stored rules an import merges into or falls back on (the active profile). */
internal data class RoutingImportCurrent(
    val appsWhitelist: Boolean = false,
    val blackApps: Set<String> = emptySet(),
    val whiteApps: Set<String> = emptySet(),
    val domainsWhitelist: Boolean = false,
    val blackDomains: String = "",
    val whiteDomains: String = "",
    val ipsWhitelist: Boolean = false,
    val blackIps: String = "",
    val whiteIps: String = "",
    /** «Список RU доменов» (ON when absent); travels in the domains section. */
    val templateDomains: Boolean = true,
)

internal sealed interface RoutingImportResult {
    data class Ready(val plan: RoutingImportPlan) : RoutingImportResult
    data class Refused(val reason: String) : RoutingImportResult
}

/**
 * The classic screen's rules import (M-63): every selected section is parsed and checked before anything is written; a
 * section of the wrong shape refuses the whole import with its name, so nothing half-applies. Two inputs, as before:
 * the JSON export (each section replaces the stored one) and plain text (entries added to the active lists).
 */
internal object RoutingRulesImport {
    private const val MAX_TEXT = 1 shl 20

    /** 3 since B5a: «Список RU доменов» is ON when not held, and a file says only what it holds (F4). */
    const val FILE_VERSION = 3

    fun parse(
        text: String,
        apps: Boolean,
        domains: Boolean,
        ips: Boolean,
        current: RoutingImportCurrent,
        source: ImportSource = ImportSource.Clipboard,
    ): RoutingImportResult {
        if (!apps && !domains && !ips) return RoutingImportResult.Refused("Выберите хотя бы один пункт")
        val file = source == ImportSource.File
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return RoutingImportResult.Refused(if (file) "Файл пуст" else "Буфер обмена пуст")
        if (trimmed.length > MAX_TEXT) return RoutingImportResult.Refused("Слишком большой текст: больше 1 МБ")
        val root = if (trimmed.startsWith("{")) {
            runCatching { JSONObject(trimmed) }.getOrNull()
                ?: return RoutingImportResult.Refused("Повреждённый JSON: правила не импортированы")
        } else {
            null
        }
        val plan = try {
            if (root != null) {
                val skipped = intArrayOf(0, 0)
                fromJson(root, apps, domains, ips, current, skipped).copy(skipped = skipped[0], overCap = skipped[1])
            } else {
                val skipped = intArrayOf(0, 0)
                fromText(trimmed, apps, domains, ips, current, skipped).copy(skipped = skipped[0], overCap = skipped[1])
            }
        } catch (e: SectionError) {
            return RoutingImportResult.Refused("Раздел «${e.section}» повреждён: правила не импортированы")
        }
        return if (plan.isEmpty) {
            RoutingImportResult.Refused(if (file) "В файле нет подходящих данных" else "В буфере обмена нет подходящих данных")
        } else {
            RoutingImportResult.Ready(plan)
        }
    }

    private class SectionError(val section: String) : Exception(section)

    private fun JSONObject.section(name: String): JSONObject? {
        if (!has(name)) return null
        return get(name) as? JSONObject ?: throw SectionError(name)
    }

    /** A list key: absent → null; present, it must be an array of strings. */
    private fun JSONObject.strings(section: String, key: String): List<String>? {
        if (!has(key)) return null
        val array = get(key) as? JSONArray ?: throw SectionError(section)
        return (0 until array.length()).map { index -> array.get(index) as? String ?: throw SectionError(section) }
    }

    private fun JSONObject.mode(section: String): Boolean? = when {
        has("active_mode") -> when (opt("active_mode")) {
            "whitelist" -> true
            "blacklist" -> false
            else -> throw SectionError(section)
        }
        has("is_whitelist") -> when (val value = opt("is_whitelist")) {
            is Boolean -> value
            "true" -> true
            "false" -> false
            else -> throw SectionError(section)
        }
        else -> null
    }

    private fun fromJson(
        root: JSONObject,
        apps: Boolean,
        domains: Boolean,
        ips: Boolean,
        current: RoutingImportCurrent,
        skipped: IntArray,
    ): RoutingImportPlan {
        fun packages(list: List<String>?): List<String> {
            val entries = list.orEmpty()
            return entries.filter(RoutingEntries::isValidPackage).distinct().also { skipped[0] += entries.count { !RoutingEntries.isValidPackage(it) } }
        }
        val appsPart = if (apps) root.section("apps")?.let { obj ->
            AppsImport(
                // as before: a JSON apps section replaces both lists (a missing list empties it)
                black = packages(obj.strings("apps", "blacklist")),
                white = packages(obj.strings("apps", "whitelist")),
                isWhitelist = obj.mode("apps"),
            )
        } else {
            null
        }
        val domainsPart = if (domains) root.section("domains")?.let { obj ->
            val white = obj.mode("domains") ?: current.domainsWhitelist
            val template = obj.opt("template_domains")
            if (template != null && template !is Boolean) throw SectionError("domains")
            // a file without the key leaves «Список RU доменов» as it is: it is ON when not held (store step 16); a file of
            // version 2 or older (classic's export) wrote false for a switch never touched — not held either (F4)
            val held = (template as? Boolean)?.takeUnless { !it && root.optInt("version", 0) < FILE_VERSION }
            lists(
                obj, "domains", "direct_domains", white,
                clean = RoutingEntries::cleanDomainEntry, valid = RoutingEntries::isValidDomainEntry, skipped = skipped,
            ).copy(isWhitelist = white, templateDomains = held)
        } else {
            null
        }
        val ipsPart = if (ips) root.section("ips")?.let { obj ->
            val white = obj.mode("ips") ?: current.ipsWhitelist
            lists(
                obj, "ips", "direct_ips", white,
                clean = RoutingEntries::cleanIpRule, valid = RoutingEntries::isValidIpRule, skipped = skipped,
            ).copy(isWhitelist = white)
        } else {
            null
        }
        return RoutingImportPlan(appsPart, domainsPart, ipsPart)
    }

    /** The black and white lists of a domains or IPs section; the flat legacy key fills the active one when both are empty. */
    private fun lists(
        obj: JSONObject,
        section: String,
        flatKey: String,
        white: Boolean,
        clean: (String) -> String,
        valid: (String) -> Boolean,
        skipped: IntArray,
    ): ListsImport {
        fun checked(entries: List<String>?): List<String> {
            val cleaned = entries.orEmpty().map(clean)
            return cleaned.filter(valid).also { skipped[0] += cleaned.size - it.size }
        }
        var black = checked(obj.strings(section, "blacklist"))
        var whiteList = checked(obj.strings(section, "whitelist"))
        val flat = checked(obj.strings(section, flatKey))
        if (black.isEmpty() && whiteList.isEmpty() && flat.isNotEmpty()) {
            if (white) whiteList = flat else black = flat
        }
        // what is past a list's cap is left out, and counted apart from the malformed (F5, V2): skipped[1]
        black = black.distinct().also { skipped[1] += (it.size - RoutingEntries.MAX_LOCAL_ENTRIES).coerceAtLeast(0) }.take(RoutingEntries.MAX_LOCAL_ENTRIES)
        whiteList = whiteList.distinct().also { skipped[1] += (it.size - RoutingEntries.MAX_LOCAL_ENTRIES).coerceAtLeast(0) }.take(RoutingEntries.MAX_LOCAL_ENTRIES)
        // as before: a list is written when it has entries or is the section's active one (an empty active list clears it)
        return ListsImport(
            black = black.takeIf { it.isNotEmpty() || !white },
            white = whiteList.takeIf { it.isNotEmpty() || white },
            isWhitelist = white,
        )
    }

    private fun fromText(
        text: String,
        apps: Boolean,
        domains: Boolean,
        ips: Boolean,
        current: RoutingImportCurrent,
        skipped: IntArray,
    ): RoutingImportPlan {
        var appsAdded = 0
        var domainsAdded = 0
        var ipsAdded = 0
        val appsPart = if (apps) appExport(text)?.let { (black, white) ->
            appsAdded = (black - current.blackApps).size + (white - current.whiteApps).size
            if (black.isEmpty() && white.isEmpty()) {
                null
            } else {
                AppsImport(
                    black = if (black.isNotEmpty()) (current.blackApps + black).toList() else null,
                    white = if (white.isNotEmpty()) (current.whiteApps + white).toList() else null,
                    isWhitelist = null,
                )
            }
        } else {
            null
        }
        val domainsPart = if (domains) {
            val imported = RoutingEntries.parseDomainsFromText(text)
            if (imported.isEmpty()) null else merged(current.domainsWhitelist, current.blackDomains, current.whiteDomains, imported, RoutingEntries::parseDomainsFromText, skipped)
                .also { domainsAdded = it.second }.first
        } else {
            null
        }
        val ipsPart = if (ips) {
            val imported = RoutingEntries.parseIpsFromText(text)
            if (imported.isEmpty()) null else merged(current.ipsWhitelist, current.blackIps, current.whiteIps, imported, RoutingEntries::parseIpsFromText, skipped)
                .also { ipsAdded = it.second }.first
        } else {
            null
        }
        return RoutingImportPlan(appsPart, domainsPart, ipsPart, added = Triple(appsAdded, domainsAdded, ipsAdded))
    }

    /** Plain text adds to the list of the active mode; the mode itself is kept. With it: how many it added. */
    private fun merged(
        white: Boolean,
        blackStored: String,
        whiteStored: String,
        imported: List<String>,
        parse: (String) -> List<String>,
        skipped: IntArray,
    ): Pair<ListsImport, Int> {
        val stored = parse(if (white) whiteStored else blackStored)
        val all = (stored + imported).distinct()
        skipped[1] += (all.size - RoutingEntries.MAX_LOCAL_ENTRIES).coerceAtLeast(0)
        val combined = all.take(RoutingEntries.MAX_LOCAL_ENTRIES)
        return ListsImport(black = combined.takeUnless { white }, white = combined.takeIf { white }, isWhitelist = null) to
            (combined.size - stored.distinct().size).coerceAtLeast(0)
    }

    /** The text app export: «Чёрный список:» / «Белый список:» (or English) headers, packages after them; null without a header. */
    fun appExport(text: String): Pair<Set<String>, Set<String>>? {
        val black = linkedSetOf<String>()
        val white = linkedSetOf<String>()
        var section: MutableSet<String>? = null
        var headerFound = false
        fun packages(s: String) = s.split(Regex("[,;\\s\\t]+"))
            .map { it.trim().trim(',', ';', '"', '\'') }
            .filter(RoutingEntries::isValidPackage)
        for (line in text.lines()) {
            val trimmed = line.trim()
            if (trimmed.isEmpty()) continue
            val lower = trimmed.lowercase()
            val header = when {
                listOf("чёрный-список:", "черный-список:", "чёрный список:", "черный список:", "blacklist:", "black:")
                    .any(lower::startsWith) -> black
                listOf("белый-список:", "белый список:", "whitelist:", "white:").any(lower::startsWith) -> white
                else -> null
            }
            if (header != null) {
                headerFound = true
                section = header
                header.addAll(packages(trimmed.substringAfter(':')))
            } else {
                section?.addAll(packages(trimmed))
            }
        }
        return if (headerFound) black to white else null
    }
}

/**
 * M-63's file and the clipboard's text: the open profile's own rules, the sections asked for, in the shape [RoutingRulesImport]
 * reads back whole (a test holds the round trip). The domains' black list is the user's own: «Список RU доменов» travels
 * as its flag.
 */
internal object RoutingRulesExport {
    fun json(current: RoutingImportCurrent, apps: Boolean, domains: Boolean, ips: Boolean): String {
        fun mode(white: Boolean) = if (white) "whitelist" else "blacklist"
        fun array(entries: Collection<String>) = JSONArray().apply { entries.forEach(::put) }
        val root = JSONObject().put("version", RoutingRulesImport.FILE_VERSION)
        if (apps) {
            root.put(
                "apps",
                JSONObject()
                    .put("is_whitelist", current.appsWhitelist)
                    .put("active_mode", mode(current.appsWhitelist))
                    .put("blacklist", array(current.blackApps.sorted()))
                    .put("whitelist", array(current.whiteApps.sorted())),
            )
        }
        if (domains) {
            val black = RoutingEntries.parseDomainsFromText(current.blackDomains)
            val white = RoutingEntries.parseDomainsFromText(current.whiteDomains)
            root.put(
                "domains",
                JSONObject()
                    .put("is_whitelist", current.domainsWhitelist)
                    .put("active_mode", mode(current.domainsWhitelist))
                    .put("template_domains", current.templateDomains)
                    .put("blacklist", array(black))
                    .put("whitelist", array(white)),
            )
        }
        if (ips) {
            root.put(
                "ips",
                JSONObject()
                    .put("is_whitelist", current.ipsWhitelist)
                    .put("active_mode", mode(current.ipsWhitelist))
                    .put("blacklist", array(RoutingEntries.parseIpsFromText(current.blackIps)))
                    .put("whitelist", array(RoutingEntries.parseIpsFromText(current.whiteIps))),
            )
        }
        return root.toString(2)
    }
}

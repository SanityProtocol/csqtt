// SPDX-FileCopyrightText: 2026 SanityProtocol
// SPDX-License-Identifier: PolyForm-Noncommercial-1.0.0
package com.csqtt.client

import android.content.Context

/**
 * One licence a component is used under: its name, its copyright lines, and the text to show for it. [includes]: for a file
 * that carries several licences («Several licences in one file»), their names, which the search finds it by.
 */
internal data class ThirdPartyLicence(val title: String, val lines: List<String>, val text: String, val includes: List<String> = emptyList())

/**
 * A third-party component of the app or the server, as assets/THIRD-PARTY.txt lists it (card p3-third-party): [name] is its
 * name and version («aes 0.9.2»), [source] where it comes from («crates.io», «Maven»…), [where] «app», «server» or both. A
 * component under several licences that all apply (unicode-ident: MIT and Unicode) has one entry per licence.
 */
internal data class ThirdPartyComponent(
    val name: String,
    val source: String,
    val where: Set<String>,
    val licences: List<ThirdPartyLicence>,
    val notes: List<String>,
    val notices: List<String>,
) {
    val key: String get() = "$name|$source"
}

/**
 * Reads THIRD-PARTY.txt, which ci/third-party.py writes: «# <licence> · <n>» opens a licence's list, «- <name> <version> ·
 * <from> · <where>» a component, a line indented by 4 is the content of what is above it (a component's copyright lines and
 * notes, or a text), «= <title>» a text: the licence's own (titled as the licence), a component's own wording or a NOTICE.
 */
internal object ThirdParty {
    const val ASSET = "THIRD-PARTY.txt"
    const val SEVERAL = "Several licences in one file"
    private const val OWN_WORDING = "(its own wording, below)"
    private const val OWN_FILES = "(its licence files, below)"
    private const val HAS_NOTICE = "(its NOTICE, below)"
    private const val NOTE = "Note: "
    private const val CARRIES = "Licences: "

    @Volatile private var list: List<ThirdPartyComponent>? = null

    /** The app's list, read once per process; empty where the asset cannot be read. */
    fun load(context: Context): List<ThirdPartyComponent> = list ?: runCatching {
        context.assets.open(ASSET).bufferedReader().use { parse(it.readText()) }
    }.getOrDefault(emptyList()).also { if (it.isNotEmpty()) list = it }

    /**
     * The list once [load] has read it: a screen drawn again (Back from a component, a rotation) starts from it in its first
     * frame, so that its scroll position, which is restored then, finds its rows (the review's F3).
     */
    fun cached(): List<ThirdPartyComponent>? = list

    private class Entry(val name: String, val source: String, val where: String) {
        val content = mutableListOf<String>()
    }

    private class Group(val title: String) {
        val entries = mutableListOf<Entry>()
        val texts = linkedMapOf<String, MutableList<String>>()
    }

    fun parse(text: String): List<ThirdPartyComponent> {
        val groups = mutableListOf<Group>()
        var content: MutableList<String>? = null
        for (line in text.replace("\r\n", "\n").split('\n')) {
            val group = groups.lastOrNull()
            when {
                line.startsWith("# ") -> {
                    groups += Group(line.removePrefix("# ").substringBeforeLast(" · "))
                    content = null
                }
                group == null -> Unit // the header
                line.startsWith("- ") -> {
                    val parts = line.removePrefix("- ").split(" · ")
                    if (parts.size != 3) error("a component line that is not «name version · from · where»: $line")
                    val entry = Entry(parts[0], parts[1], parts[2])
                    group.entries += entry
                    content = entry.content
                }
                line.startsWith("= ") -> content = mutableListOf<String>().also { group.texts[line.removePrefix("= ")] = it }
                line.startsWith("    ") -> content?.add(line.removePrefix("    "))
                line.isEmpty() -> content?.add("")
                else -> error("a line the list does not know: $line")
            }
        }
        val byKey = linkedMapOf<String, ThirdPartyComponent>()
        for (group in groups) {
            val main = group.texts[group.title]?.joined()
            for (entry in group.entries) {
                val lines = entry.content.filter { it.isNotBlank() }
                val own = if (OWN_WORDING in lines || OWN_FILES in lines) group.texts[entry.name]?.joined() else null
                val shown = own ?: main ?: error("${entry.name}: no text under ${group.title}")
                val licence = ThirdPartyLicence(
                    group.title,
                    lines.filter { it != OWN_WORDING && it != OWN_FILES && it != HAS_NOTICE && !it.startsWith(NOTE) && !it.startsWith(CARRIES) },
                    shown,
                    lines.firstOrNull { it.startsWith(CARRIES) }?.removePrefix(CARRIES)?.split(", ").orEmpty(),
                )
                val notes = lines.filter { it.startsWith(NOTE) }.map { it.removePrefix(NOTE) }
                val notices = if (HAS_NOTICE in lines) listOfNotNull(group.texts["NOTICE of ${entry.name}"]?.joined()) else emptyList()
                val key = "${entry.name}|${entry.source}"
                val was = byKey[key]
                byKey[key] = ThirdPartyComponent(
                    entry.name, entry.source, entry.where.split(", ").toSet(),
                    (was?.licences ?: emptyList()) + licence,
                    ((was?.notes ?: emptyList()) + notes).distinct(),
                    ((was?.notices ?: emptyList()) + notices).distinct(),
                )
            }
        }
        return byKey.values.sortedWith(compareBy({ it.name.lowercase() }, { it.source }))
    }

    /**
     * What «Лицензии»'s search leaves: a name, or a licence's name, that holds [query] — the licences inside a file of several
     * included; every component for a blank one.
     */
    fun filter(components: List<ThirdPartyComponent>, query: String): List<ThirdPartyComponent> {
        val q = query.trim()
        if (q.isEmpty()) return components
        return components.filter { c ->
            c.name.contains(q, ignoreCase = true) ||
                c.licences.any { l -> l.title.contains(q, ignoreCase = true) || l.includes.any { it.contains(q, ignoreCase = true) } }
        }
    }

    private fun List<String>.joined(): String = joinToString("\n").trim('\n')
}

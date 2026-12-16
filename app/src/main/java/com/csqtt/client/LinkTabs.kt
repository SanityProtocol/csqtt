package com.csqtt.client

/**
 * «Ссылки на звонки» as three tabs (card p3-phone-2, D6; the operator, 2026-12-15 point 2(4), 2026-12-16 «Build as drawn»):
 * VK Teams · VK · Dion — the order «Авто» tries them under «Провайдер: VK». A view over the profile's ONE stored list: the
 * kind is read from the host as it always was ([CallLinks]); nothing is stored per tab, no link format or core changes.
 */
internal enum class LinkKind(val key: String) {
    Teams("teams"),
    Vk("vk"),
    Dion("dion");

    companion object {
        fun of(link: String): LinkKind = when {
            CallLinks.isTeams(link) -> Teams
            CallLinks.isDion(link) -> Dion
            else -> Vk
        }

        /** A route's argument: a kind's [key], or null for none named. */
        fun ofKey(key: String): LinkKind? = entries.firstOrNull { it.key == key }
    }
}

internal object LinkTabs {
    /** Each tab's fields at the least: the core takes this many of a kind ([CallLinks.PER_KIND]). */
    const val PER_TAB = CallLinks.PER_KIND

    /** A stored list's links by kind, in their order, each tab filled out to [PER_TAB] fields (every link kept). */
    fun split(links: List<String>): Map<LinkKind, List<String>> = LinkKind.entries.associateWith { kind ->
        links.filter { LinkKind.of(it) == kind }.let { own -> own + List((PER_TAB - own.size).coerceAtLeast(0)) { "" } }
    }

    /** What is stored of the three tabs: Teams, VK, Dion, each in its order — a link typed into another kind's tab is stored by its host. */
    fun join(tabs: Map<LinkKind, List<String>>): List<String> = LinkKind.entries.flatMap { tabs[it].orEmpty() }

    /**
     * The same links of each kind in the same order: what a run reads of a list ([CallLinks] takes a kind's first ones; no
     * kind is read by its place among the others). A list kept in another order of kinds is left as it is when the tabs give
     * back the same — a run compares its list as stored (RunTaken), and a sheet opened and closed asks for no reconnect.
     */
    fun sameByKind(a: List<String>, b: List<String>): Boolean =
        LinkKind.entries.all { kind -> a.filter { LinkKind.of(it) == kind } == b.filter { LinkKind.of(it) == kind } }

    /**
     * The tab the sheet opens on: the one [asked] for (a «Главная» stop that wants a kind), else the first holding a link —
     * the profile's own or the server's in use ([held]) — else VK Teams (the operator's default).
     */
    fun start(asked: LinkKind?, held: Set<LinkKind>): LinkKind = asked ?: LinkKind.entries.firstOrNull { it in held } ?: LinkKind.Teams

    /**
     * The own fields a tab shows: every one filled, and room up to [PER_TAB] with the server's of that kind in use
     * ([serverInUse]); one at least, so there is always somewhere to paste.
     */
    fun rows(serverInUse: Int, fields: List<String>): Int {
        val filled = fields.indexOfLast { it.isNotBlank() } + 1
        return maxOf(filled, PER_TAB - serverInUse, 1).coerceAtMost(fields.size)
    }

    /** The kind a tab's field belongs to when it is not the tab's: where it will be after «Сохранить»; null when it is the tab's or empty. */
    fun elsewhere(tab: LinkKind, value: String): LinkKind? = value.trim().takeIf { it.isNotEmpty() }?.let(LinkKind::of)?.takeIf { it != tab }
}

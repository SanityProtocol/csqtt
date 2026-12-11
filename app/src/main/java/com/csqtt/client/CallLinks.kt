package com.csqtt.client

/**
 * A call link's kind (card p3-teams-links, plan CALL-PROVIDERS §13 A1) — the one place every reader asks. A VK call link
 * («хеш», kept as its code) is joined by the phone's VK account only; a VK Teams link
 * (`https://calls.myteam.mail.ru/join/<code>`, kept WHOLE) by a guest only (M-T4: a guest cannot join a VK call). The
 * rule is anton48's and the core's (`vk_teams::link_code`): https, the host as written in any case and with no `www.`, no
 * user, port, query or fragment, a code of 16–128 characters of `A–Z a–z 0–9 - _`. Tests hold it to the core's examples.
 */
internal object CallLinks {
    const val TEAMS_HOST = "calls.myteam.mail.ru"

    /** At most this many of each kind go to a run (the core's cap: six VK hashes, six Teams links). */
    const val PER_KIND = 6

    /** The code of a VK Teams link, or null for anything else. */
    fun teamsCode(link: String): String? {
        val value = link.trim()
        if (!value.regionMatches(0, "https://", 0, 8, ignoreCase = true)) return null
        val rest = value.substring(8)
        val slash = rest.indexOf('/').takeIf { it >= 0 } ?: return null
        if (!rest.substring(0, slash).equals(TEAMS_HOST, ignoreCase = true)) return null
        val path = rest.substring(slash)
        if (!path.startsWith("/join/")) return null
        val code = path.removePrefix("/join/")
        return code.takeIf { it.length in 16..128 && it.all { c -> c in 'a'..'z' || c in 'A'..'Z' || c in '0'..'9' || c == '-' || c == '_' } }
    }

    fun isTeams(link: String): Boolean = teamsCode(link) != null

    /** A run's list as it travels (comma-, space- or line-separated): its entries, each once, in order. */
    fun split(links: String): List<String> = links.split(Regex("[,\\s\\n]+")).map(String::trim).filter(String::isNotEmpty).distinct()

    /** The list holds a VK Teams link a guest can join. */
    fun held(links: String): Boolean = split(links).any(::isTeams)

    /** A line that names the Teams host — a link the sheet refuses when it is not a Teams call link ([isTeams]). */
    fun namesTeams(line: String): Boolean = line.contains(TEAMS_HOST, ignoreCase = true)

    /**
     * The links a «По ссылкам» run under [identity] uses (§13 A4): a guest («Без входа») the Teams links, the account
     * («Аккаунт VK») the VK hashes, «Авто» both — the Teams ones first for the guest, the VK ones for the account if VK
     * refuses the guest. In the order given, at most [PER_KIND] of each kind.
     */
    fun forIdentity(links: List<String>, identity: VkIdentity): List<String> {
        val teams = links.filter(::isTeams).take(PER_KIND)
        val vk = links.filterNot(::isTeams).take(PER_KIND)
        return when (identity) {
            VkIdentity.Guest -> teams
            VkIdentity.Account -> vk
            VkIdentity.Auto -> teams + vk
        }
    }

    /**
     * The core's list (TunnelManager's coreHashes, the one reading): both kinds kept, in order — at most [PER_KIND] VK
     * Teams links (the core's cap) and today's count of VK hashes (MAX_VK_HASHES: one more than the core takes, as before
     * this card).
     */
    fun capped(links: List<String>): List<String> {
        var teams = 0
        var vk = 0
        return links.filter { if (isTeams(it)) teams++ < PER_KIND else vk++ < CsqttConstants.Tunnel.MAX_VK_HASHES }
    }
}

package com.csqtt.client.ui.tunnel

import androidx.compose.runtime.mutableStateMapOf

/**
 * The readings of the own servers' panels, by profile (csqtt 2.6.1 item 43): each opening of «Аккаунты VK» and «Аккаунты
 * Dion» asks anew, so an answer may come after a newer one, or after a sign-in, a move or a removal. Such an answer is
 * dropped: it says what was before. Main thread only.
 */
internal class PanelReadings {
    private val asking = mutableStateMapOf<Int, Int>()
    private val settled = HashMap<Int, Long>()
    private val servers = HashMap<Int, Any>()
    private var clock = 0L

    /**
     * [profile]'s server is [server] (its panel, or its place on swgPanel) from now on. True when it was another one: a
     * profile's place goes to a new server once the old one is deleted, and a server can be made anew. Nothing read or
     * said before is this one's, nor is an answer still on its way.
     */
    fun another(profile: Int, server: Any): Boolean {
        val before = servers.put(profile, server)
        if (before == null || before == server) return false
        settled[profile] = ++clock
        return true
    }

    /** [profile]'s panel is being asked now. */
    fun asking(profile: Int): Boolean = (asking[profile] ?: 0) > 0

    suspend fun <T> read(profile: Int, ask: suspend () -> T, keep: suspend (T) -> Unit) {
        val mine = ++clock
        asking[profile] = (asking[profile] ?: 0) + 1
        try {
            val answer = ask()
            if (mine > (settled[profile] ?: 0L)) {
                settled[profile] = mine
                keep(answer)
            }
        } finally {
            asking[profile] = (asking[profile] ?: 1) - 1
        }
    }

    /** A sign-in, a move or a removal on [profile]'s server: what was read before its start or its end is old. */
    suspend fun <T> act(profile: Int, act: suspend () -> T): T {
        settled[profile] = ++clock
        try {
            return act()
        } finally {
            settled[profile] = ++clock
        }
    }
}

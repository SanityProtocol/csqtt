package com.csqtt.client

/**
 * D2 (card p3-dtls-password-binding; the operator, 2026-12-05: «remember per profile»): the servers and passwords this
 * phone has had a session from with keys bound to the password. The core never sends such a server its password under
 * a DTLS handshake's own keys again (`-require-bind`), which a man-in-the-middle on the relay path could hold. One entry
 * a server and password, as the logins' cache keys them (`sha256(peer|password)`, never the password); a link imported
 * by hand drops its entry — the way back after its server was taken back to 2.5. Stored one entry a line.
 */
internal object BoundServers {
    fun has(stored: String?, peer: String, password: String): Boolean =
        ServerLoginsCache.key(peer, password) in entries(stored)

    fun with(stored: String?, peer: String, password: String): String =
        (entries(stored) + ServerLoginsCache.key(peer, password)).joinToString("\n")

    fun without(stored: String?, peer: String, password: String): String =
        (entries(stored) - ServerLoginsCache.key(peer, password)).joinToString("\n")

    private fun entries(stored: String?): Set<String> =
        stored.orEmpty().lineSequence().map(String::trim).filter(String::isNotEmpty).toCollection(LinkedHashSet())
}

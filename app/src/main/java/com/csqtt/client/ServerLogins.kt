package com.csqtt.client

import org.json.JSONObject
import java.security.MessageDigest

/**
 * «С сервера» (card p3-vk-server-calls; plan VK-ACCOUNT-ENTRY §4c D5b): the TURN logins a server gave this phone, kept so
 * that a start within their life needs nothing but VK's relays — the server is reached only at a first start and after
 * ~7.5 h with no connection. One entry a server and password (`sha256(peer|password)`, never the password), the logins
 * encrypted, with the end of the last of them so that an ended entry goes at the next write. Stored as one JSON object:
 * `{"<key>": {"l": "<encrypted JSON>", "u": <unix s>}}`.
 */
internal object ServerLoginsCache {
    fun key(peer: String, password: String): String =
        MessageDigest.getInstance("SHA-256").digest("${peer.trim()}|$password".toByteArray(Charsets.UTF_8))
            .take(16).joinToString("") { "%02x".format(it) }

    fun read(stored: String?, peer: String, password: String, decrypt: (String?) -> String?): String {
        val entry = runCatching { JSONObject(stored ?: return "").optJSONObject(key(peer, password)) }.getOrNull() ?: return ""
        return runCatching { decrypt(entry.optString("l")) }.getOrNull().orEmpty()
    }

    fun write(stored: String?, peer: String, password: String, json: String, encrypt: (String) -> String, nowSecs: Long): String {
        val root = runCatching { JSONObject(stored ?: "{}") }.getOrElse { JSONObject() }
        root.keys().asSequence().toList().forEach { name ->
            if ((root.optJSONObject(name)?.optLong("u") ?: 0L) <= nowSecs) root.remove(name)
        }
        // card p3-dns-question: the owner's «no DNS» holds after the logins have ended, whichever server is used meanwhile
        val until = if (noDns(json)) Long.MAX_VALUE else lastEnd(json)
        if (until > nowSecs) root.put(key(peer, password), JSONObject().put("l", encrypt(json)).put("u", until))
        return root.toString()
    }

    /**
     * Card p3-dns-word: the word the server's settings said of the way through DNS ([closed]), to a run that reads no logins too
     * («Свой звонок», or a server that has none now): kept with the logins, or in their place. Null: what is kept says so already.
     */
    fun told(stored: String?, peer: String, password: String, closed: Boolean, encrypt: (String) -> String, decrypt: (String?) -> String?, nowSecs: Long): String? {
        val kept = read(stored, peer, password, decrypt)
        val json = withWord(kept, closed)
        if (json == kept) return null
        // the entry goes first: with the way open again and its logins ended there is nothing left to keep
        val others = runCatching { JSONObject(stored ?: "{}") }.getOrElse { JSONObject() }.apply { remove(key(peer, password)) }
        return write(others.toString(), peer, password, json, encrypt, nowSecs)
    }

    /** [json], the server's logins or "" for none, with the owner's word [closed] on the way through DNS. */
    fun withWord(json: String, closed: Boolean): String {
        if (noDns(json) == closed) return json
        val logins = runCatching { JSONObject(json) }.getOrElse { JSONObject().put("v", 1) }
        return logins.apply { if (closed) put("no_dns", true) else remove("no_dns") }.toString()
    }

    /** Whether the owner closed the way through the network's DNS: the core reads it from the logins it is given back. */
    private fun noDns(json: String): Boolean = runCatching { JSONObject(json).optBoolean("no_dns") }.getOrDefault(false)

    /** When the last login of the server's JSON ends (unix s); 0 for none. */
    fun lastEnd(json: String): Long = runCatching {
        val groups = JSONObject(json).optJSONArray("groups") ?: return 0L
        var last = 0L
        for (g in 0 until groups.length()) {
            val group = groups.optJSONArray(g) ?: continue
            for (l in 0 until group.length()) last = maxOf(last, group.optJSONObject(l)?.optLong("e") ?: 0L)
        }
        last
    }.getOrDefault(0L)

    /** Whether the server's JSON holds a login still usable at [nowSecs]: a start may go without the server. */
    fun usable(json: String, nowSecs: Long): Boolean = lastEnd(json) > nowSecs
}

/**
 * «С сервера»'s refusals and its unreachable server, as the core says them (rust-client server_logins.rs): `ERROR` with
 * `TURN_LOGINS_UNREACHABLE`, or `TURN_LOGINS_<OFF|NO_ACCOUNT|BUSY|DENIED>` when the server answered with why not.
 */
internal object ServerCallsWord {
    const val UNREACHABLE = "TURN_LOGINS_UNREACHABLE"
    private const val PREFIX = "TURN_LOGINS_"
    const val DENIED = "TURN_LOGINS_DENIED"
    const val DEVICES = "TURN_LOGINS_DEVICES"

    fun isServerCalls(code: String): Boolean = code.startsWith(PREFIX)

    /**
     * Whether «Свой звонок» on the phone's account is the way on (D6): the server could not be reached, or it answered
     * without logins for its own reason. Not for a refused password nor the password's device limit — the server refuses
     * the run on any way then.
     */
    fun fallsBack(code: String): Boolean = isServerCalls(code) && code != DENIED && code != DEVICES
}

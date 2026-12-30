package com.csqtt.client

import org.json.JSONObject
import java.net.URLDecoder

/** What a sign-in does with the token VK gave it (M-82 / D30). */
internal enum class VkTokenDecision { Accept, Retry, RefuseExpiring }

internal object VkTokenPolicy {
    /**
     * A permanent token (expires_in 0) is taken. VK now and then hands out an expiring one, so the sign-in asks once
     * more; a second expiring token is refused (D30), on both sign-in paths: it would stop working within a day, mid-use.
     */
    fun decide(expiresIn: Long, retried: Boolean): VkTokenDecision = when {
        expiresIn <= 0L -> VkTokenDecision.Accept
        !retried -> VkTokenDecision.Retry
        else -> VkTokenDecision.RefuseExpiring
    }

    const val EXPIRING_REFUSED =
        "VK выдал временный токен — он перестал бы работать через сутки. Войдите ещё раз позже или используйте свои ссылки на звонки"
}

/** A token pasted by hand: a `vk1.a.…` token, or the whole `…blank.html#access_token=…` address the sign-in ends on. */
internal data class VkTokenInput(val token: String, val userId: String, val expiresIn: Long)

internal object VkTokenParse {
    private val tokenShape = Regex("^vk1\\.a\\.[A-Za-z0-9_.-]{20,}$")

    /** The parser behind P3's paste field (M-82); null for anything that is not one of the two forms. */
    fun parse(text: String): VkTokenInput? {
        val trimmed = text.trim()
        if (tokenShape.matches(trimmed)) return VkTokenInput(trimmed, userId = "", expiresIn = 0L)
        val fragment = trimmed.substringAfter('#', missingDelimiterValue = "")
        if (fragment.isEmpty()) return null
        val params = fragment.split('&').associate { part ->
            val key = part.substringBefore('=')
            key to runCatching { URLDecoder.decode(part.substringAfter('=', ""), "UTF-8") }.getOrDefault("")
        }
        val token = params["access_token"]?.takeIf(tokenShape::matches) ?: return null
        val expiresIn = params["expires_in"]?.toLongOrNull() ?: 0L
        return VkTokenInput(token, params["user_id"].orEmpty().filter(Char::isDigit), expiresIn)
    }

    /**
     * What a settings file's token is taken as (the operator, 2026-12-01: «Проверять, как вставку»): read as a paste
     * is, and under the paste's rule — a text that is no token is none, and neither is a token that expires (D30).
     */
    fun permanent(text: String): VkTokenInput? = parse(text)?.takeIf { it.expiresIn <= 0L }
}

/**
 * The VK accounts of this phone (M-79; card p3-vk-phone-account, the operator, 2026-12-01: «vk profiles are per phone,
 * not per server or per connection»): one list for every connection, each token encrypted on its own. An account is
 * kept under its numeric user id; a token that names none — pasted bare, with no address around it — under a key made
 * for it ([tokenKey]). A link's token is never kept here. Stored as one JSON object:
 * `{"<key>": {"t": "<encrypted token>", "e": <expiry ms, 0 = permanent>, "r": <when VK refused it, ms>, "c": "<encrypted
 * cookies>"}}`, with `"p"`, the token as it was, in place of `"t"` for one the store kept from before tokens were
 * encrypted (the store's step 13 cannot encrypt). An account a sign-in made holds its `login.vk.ru` cookies (`"c"`, card
 * p3-vk-account-entry, plan VK-ACCOUNT-ENTRY §3.2): its token is VK's web token, minted from them at every start and
 * whenever the core asks (VkWebToken), so `"t"` is only the last one minted; a pasted token holds no cookies and is used
 * as it is. Never in a backup.
 */
internal object VkAccounts {
    /**
     * An account of the list: its [key], when VK refused it ([refusedAt], ms; 0 when it did not, or not since it was last
     * chosen), and whether a sign-in made it ([signedIn]: it holds the sign-in's cookies; a pasted token's holds none —
     * and so does a sign-in an earlier build made, which runs as a token too).
     */
    data class Entry(val key: String, val refusedAt: Long, val signedIn: Boolean = false) {
        /** The account's VK user id; "" for a token that names none. */
        val userId: String get() = userId(key)
    }

    /**
     * A new account, or a new token of one the list holds: it takes the place of the old entry, and of its refusal.
     * [encryptedCookies]: a sign-in's cookies; none for a pasted token.
     */
    fun put(json: String, key: String, encryptedToken: String, expiresAtMs: Long, encryptedCookies: String? = null): String {
        if (!isKey(key)) return json
        val root = parse(json)
        root.put(key, JSONObject().put("t", encryptedToken).put("e", expiresAtMs).apply { encryptedCookies?.let { put("c", it) } })
        return root.toString()
    }

    /**
     * A mint from the account [key]'s cookies: its token, when it ends, and its cookies with what the mint rotated; the
     * entry keeps everything else. Nothing when the list no longer holds the account (deleted meanwhile).
     */
    fun minted(json: String, key: String, encryptedToken: String, expiresAtMs: Long, encryptedCookies: String): String {
        val root = parse(json)
        val entry = root.optJSONObject(key) ?: return json
        entry.put("t", encryptedToken).put("e", expiresAtMs).put("c", encryptedCookies)
        entry.remove("p")
        return root.toString()
    }

    /** The account [key]'s cookies with what a mint for another of VK's apps rotated: its own token stays the one it held. */
    fun rotated(json: String, key: String, encryptedCookies: String): String {
        val root = parse(json)
        val entry = root.optJSONObject(key) ?: return json
        entry.put("c", encryptedCookies)
        return root.toString()
    }

    /** The cookies of the account [key], as [decrypt] reads them; "" for a pasted token, an account not there, or one unreadable. */
    fun cookies(json: String, key: String, decrypt: (String?) -> String?): String {
        val sealed = parse(json).optJSONObject(key)?.optString("c").orEmpty().ifEmpty { return "" }
        return runCatching { decrypt(sealed) }.getOrNull().orEmpty()
    }

    /** As [put], for a token the store held unencrypted (step 13 alone). */
    fun putPlain(json: String, key: String, token: String): String {
        if (!isKey(key)) return json
        val root = parse(json)
        root.put(key, JSONObject().put("p", token).put("e", 0L))
        return root.toString()
    }

    fun remove(json: String, keys: Collection<String>): String {
        val root = parse(json)
        val there = keys.filter(root::has)
        if (there.isEmpty()) return json
        there.forEach { root.remove(it) }
        return root.toString()
    }

    /** The keys of the list, in one order for every screen: the accounts by their id, then the tokens that name none. */
    fun ids(json: String): List<String> = parse(json).keys().asSequence().toList().sorted()

    fun entries(json: String): List<Entry> {
        val root = parse(json)
        return root.keys().asSequence().toList().sorted().map {
            val entry = root.optJSONObject(it)
            Entry(it, entry?.optLong("r") ?: 0L, signedIn = entry?.optString("c").orEmpty().isNotEmpty())
        }
    }

    /** The token of the account [key], as [decrypt] reads it; "" when the account is not there or its token cannot be read. */
    fun token(json: String, key: String, decrypt: (String?) -> String?): String {
        val entry = parse(json).optJSONObject(key) ?: return ""
        return resolveStoredSecret(
            entry.optString("t").takeIf { it.isNotEmpty() }, entry.optString("p").takeIf { it.isNotEmpty() },
        ) { runCatching { decrypt(it) }.getOrNull() }.value
    }

    /** The keys of the accounts whose token is [token]; an entry that cannot be read holds nothing. */
    fun holding(json: String, token: String, decrypt: (String?) -> String?): List<String> =
        if (token.isBlank()) emptyList() else ids(json).filter { token(json, it, decrypt) == token }

    /** VK refused the accounts [keys] at [atMs]: each stays in the list, and says so. */
    fun refused(json: String, keys: Collection<String>, atMs: Long): String = marked(json, keys) { it.put("r", atMs) }

    /** The account [key] is chosen again: what VK said of it before is no longer said. */
    fun chosen(json: String, key: String): String = marked(json, listOf(key)) { if (it.has("r")) it.remove("r") else null }

    private fun marked(json: String, keys: Collection<String>, mark: (JSONObject) -> Any?): String {
        val root = parse(json)
        val changed = keys.count { key -> root.optJSONObject(key)?.let(mark) != null }
        return if (changed == 0) json else root.toString()
    }

    /**
     * The account the list took last, null for an empty list. On a phone the list keeps the order its accounts came in
     * (Android's JSONObject), so this is the one signed in to last for the first time; where the order is not kept (a
     * unit test's JSON) it is one of them.
     */
    fun last(json: String): String? = parse(json).keys().asSequence().lastOrNull()

    /** The key of a token that names no account: made of [seed], the token or what stands for it, and never a user id. */
    fun tokenKey(seed: String): String = TOKEN_KEY +
        java.security.MessageDigest.getInstance("SHA-256").digest(seed.toByteArray()).take(5).joinToString("") { "%02x".format(it) }

    /** The VK user id [key] is; "" for a token's key. */
    fun userId(key: String): String = key.takeIf { it.isNotEmpty() && it.all(Char::isDigit) }.orEmpty()

    private fun isKey(key: String): Boolean = userId(key).isNotEmpty() || (key.startsWith(TOKEN_KEY) && key.length > TOKEN_KEY.length)

    private const val TOKEN_KEY = "t"

    private fun parse(json: String): JSONObject = runCatching { JSONObject(json) }.getOrElse { JSONObject() }
}

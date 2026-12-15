package com.csqtt.client.ui.legacy.utils

import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

data class CsqttLink(
    val host: String,
    val port: Int,
    val password: String = "",
    val hashes: List<String> = emptyList(),
    val power: Int? = null,
    /**
     * «Звонки VK» of the server (plan VK-ACCOUNT-ENTRY §4a.1): `hashes` for «По хешам», null for «Свой звонок» — what a
     * link with none means, an older server's too. Read only when a profile is MADE from the link (VkAccess.ofCalls).
     */
    val calls: String? = null,
    /**
     * The server's VK Teams links (card p3-teams-links, `teams=`): whole, at most six; joined by guests. A key of their
     * own — an app before the card ignores it, as it ignores any key it does not know.
     */
    val teams: List<String> = emptyList(),
    /** The server's Dion room (card p3-dion, `dion=`): whole, joined by guests; a key of its own, as `teams`. */
    val dion: List<String> = emptyList(),
    /**
     * The server's main call provider (card p3-dion, `prov=`, D37): `dion`, or null for VK — what a link with none means.
     * The other is the reserve. Only a «По ссылкам» server's link says it.
     */
    val prov: String? = null,
    /**
     * The connection's title (card p3-link-titles, S11, `name=`), cleaned as [cleanLinkTitle]; null when the link has none
     * or nothing is left of it. A malformed escape in it refuses the link, as in any key (java.net.URI, as before the card).
     * It names a profile an import makes.
     */
    val name: String? = null,
) {
    /** The server's set a link gives (card p3-teams-links): its VK hashes, its VK Teams links, its Dion room — the one reading. */
    val serverSet: List<String> get() = hashes + teams + dion
}

/** A connection's title is at most this many characters (code points): the panels cut theirs the same way (S11). */
const val LINK_TITLE_MAX = 40

private const val LINK_TITLE_ENDS = " ·-–—|/,:"

/**
 * The one clean-up of a connection's title (card p3-link-titles, S11), csqttPanel's and swg-panel's too: whitespace runs
 * (line breaks included) become one space first, then the control characters left go; spaces and `· - – — | / , :` come
 * off both ends; the rest is cut to [LINK_TITLE_MAX] characters, never inside a pair, and its end trimmed again. Null when
 * nothing is left.
 */
fun cleanLinkTitle(raw: String): String? {
    val squeezed = buildString {
        var gap = false
        for (c in raw) {
            if (c.isWhitespace()) {
                gap = true
                continue
            }
            if (gap && isNotEmpty()) append(' ')
            gap = false
            append(c)
        }
    }
    val kept = squeezed.filterNot(Char::isISOControl).trim { it in LINK_TITLE_ENDS }
    val cut = if (kept.codePointCount(0, kept.length) > LINK_TITLE_MAX) kept.substring(0, kept.offsetByCodePoints(0, LINK_TITLE_MAX)) else kept
    return cut.trim { it in LINK_TITLE_ENDS }.ifEmpty { null }
}

/** Power/thread limit from an untrusted link or subscription. */
fun normalizeCsqttPower(value: Int?): Int? =
    value?.takeIf { it > 0 }?.coerceIn(10, 100)

private const val CSQTT_CIPHER_KEY_SEED = "csqtt-chiper-key"

private val cipherKey: SecretKeySpec by lazy {
    val digest = MessageDigest.getInstance("SHA-256")
    val keyBytes = digest.digest(CSQTT_CIPHER_KEY_SEED.toByteArray(Charsets.UTF_8))
    SecretKeySpec(keyBytes, "AES")
}

fun decodeBase64Safe(input: String): ByteArray? {
    val clean = input.replace("\n", "").replace("\r", "").replace(" ", "").trim()
    return runCatching {
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
            runCatching { java.util.Base64.getUrlDecoder().decode(clean) }
                .getOrElse { java.util.Base64.getDecoder().decode(clean) }
        } else {
            android.util.Base64.decode(clean, android.util.Base64.DEFAULT or android.util.Base64.URL_SAFE)
        }
    }.recoverCatching {
        runCatching { java.util.Base64.getUrlDecoder().decode(clean) }
            .getOrElse { java.util.Base64.getDecoder().decode(clean) }
    }.getOrNull()
}

fun decryptCsqttPayload(rawPayload: String): String? {
    val bytes = decodeBase64Safe(rawPayload) ?: return null
    if (bytes.size >= 28) {
        val decrypted = runCatching {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            val spec = GCMParameterSpec(128, bytes, 0, 12)
            cipher.init(Cipher.DECRYPT_MODE, cipherKey, spec)
            val plaintext = cipher.doFinal(bytes, 12, bytes.size - 12)
            String(plaintext, Charsets.UTF_8)
        }.getOrNull()
        if (decrypted != null) {
            return decrypted
        }
    }
    return null
}

fun encryptCsqttPayload(plaintext: String): String {
    val iv = runCatching {
        val mac = javax.crypto.Mac.getInstance("HmacSHA256")
        mac.init(cipherKey)
        val hmacBytes = mac.doFinal(plaintext.toByteArray(Charsets.UTF_8))
        ByteArray(12).apply { System.arraycopy(hmacBytes, 0, this, 0, 12) }
    }.getOrElse {
        ByteArray(12).apply { java.security.SecureRandom().nextBytes(this) }
    }
    val cipher = Cipher.getInstance("AES/GCM/NoPadding")
    val spec = GCMParameterSpec(128, iv)
    cipher.init(Cipher.ENCRYPT_MODE, cipherKey, spec)
    val ciphertextAndTag = cipher.doFinal(plaintext.toByteArray(Charsets.UTF_8))
    val combined = ByteArray(12 + ciphertextAndTag.size)
    System.arraycopy(iv, 0, combined, 0, 12)
    System.arraycopy(ciphertextAndTag, 0, combined, 12, ciphertextAndTag.size)
    return runCatching {
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
            java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(combined)
        } else {
            android.util.Base64.encodeToString(
                combined,
                android.util.Base64.URL_SAFE or android.util.Base64.NO_PADDING or android.util.Base64.NO_WRAP
            ).trim()
        }
    }.recoverCatching {
        java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(combined)
    }.getOrElse { "" }
}

fun parseCsqttLink(raw: String): CsqttLink? {
    val trimmed = raw.trim()
    if (!trimmed.startsWith("csqtt://", ignoreCase = true)) return null
    val payload = trimmed.substring(8).trim()
    if (payload.isEmpty()) return null
    // Open formats never need decryption: v2 connect query and legacy password@host:port.
    if (payload.startsWith("connect?", ignoreCase = true)) return parseOpenCsqttLink(payload)
    if (payload.contains('@')) return parseLegacyCsqttLink(payload)
    val decoded = decryptCsqttPayload(payload) ?: return null
    return parseDecodedCsqttLink(decoded)
}

private fun parseDecodedCsqttLink(decodedRaw: String): CsqttLink? {
    val decoded = decodedRaw.trim()
    if (decoded.isEmpty()) return null
    val body = if (decoded.startsWith("csqtt://", ignoreCase = true)) {
        decoded.substring(8).trim()
    } else {
        decoded
    }
    if (body.isEmpty()) return null
    return when {
        body.startsWith("connect?", ignoreCase = true) -> parseOpenCsqttLink(body)
        body.contains('@') -> parseLegacyCsqttLink(body)
        body.contains("host=") -> parseOpenCsqttLink("connect?$body")
        else -> null
    }
}

private fun parseOpenCsqttLink(body: String): CsqttLink? {
    if (!body.startsWith("connect?", ignoreCase = true)) return null
    val uri = runCatching { java.net.URI("csqtt://$body") }.getOrNull() ?: return null
    return parseCsqttV2(uri)
}

private fun parseLegacyCsqttLink(body: String): CsqttLink? {
    val raw = body.trim().substringAfter("csqtt://", body.trim())
    if (raw.isEmpty()) return null
    val at = raw.lastIndexOf('@')
    if (at <= 0 || at >= raw.length - 1) return null
    val password = decodeQueryComponent(raw.substring(0, at)) ?: return null
    if (!isValidTunnelPassword(password)) return null
    val address = raw.substring(at + 1)
    val host: String
    val port: Int
    if (address.startsWith('[')) {
        val close = address.indexOf(']')
        if (close <= 1) return null
        host = address.substring(1, close)
        if (close + 1 >= address.length || address[close + 1] != ':') return null
        port = address.substring(close + 2).toIntOrNull() ?: return null
    } else {
        val colon = address.lastIndexOf(':')
        if (colon <= 0) return null
        host = address.substring(0, colon)
        port = address.substring(colon + 1).toIntOrNull() ?: return null
    }
    if (!isUsableLinkHost(host) || port !in 1..65535) return null
    return CsqttLink(host = host, port = port, password = password)
}

private fun isUsableLinkHost(host: String): Boolean {
    if (host.isBlank() || host.any(Char::isWhitespace)) return false
    return host != "0.0.0.0" &&
        host != "127.0.0.1" &&
        host != "::1" &&
        !host.equals("localhost", ignoreCase = true)
}

fun CsqttLink.peerAddress(): String {
    val formattedHost = if (host.contains(':') && !host.startsWith('[')) "[$host]" else host
    return "$formattedHost:$port"
}

private fun parseCsqttV2(uri: java.net.URI): CsqttLink? {
    if (uri.rawUserInfo != null || uri.port != -1 || uri.rawPath.orEmpty().isNotEmpty()) return null
    val parameters = parseRawQuery(uri.rawQuery ?: return null) ?: return null
    if (parameters["v"]?.let(::decodeQueryComponent) != "2") return null
    val host = parameters["host"]?.let(::decodeQueryComponent)?.takeIf { it.isNotBlank() } ?: return null
    if (!isUsableLinkHost(host)) return null
    val port = parameters["peer"]?.let(::decodeQueryComponent)?.toIntOrNull()?.takeIf { it in 1..65535 } ?: return null
    val password = parameters["password"]?.let(::decodeQueryComponent)?.trim().orEmpty()
    // one rule for every field (M-99): a password GETCONF cannot carry is refused at import, not at every connect
    if (password.isNotEmpty() && !isValidTunnelPassword(password)) return null
    val hashes = parameters["hashes"]?.let(::parseLinkHashes) ?: emptyList()
    if (parameters.containsKey("hashes") && hashes.isEmpty()) return null
    // a link's own VK token (S1) is ignored since VK closed guest entry: the profile runs on the phone's account like any
    // link (plan VK-ACCOUNT-ENTRY §3.1)
    val power = normalizeCsqttPower(
        (parameters["power"] ?: parameters["workers"])
            ?.let(::decodeQueryComponent)
            ?.toIntOrNull(),
    )
    val calls = parameters["calls"]?.let(::decodeQueryComponent)?.takeIf { it == "hashes" || it == "server" }
    // card p3-teams-links: an entry that is not a Teams link is dropped, never the link (a `hashes=` that fails refuses it)
    val teams = parameters["teams"].orEmpty().split('+').mapNotNull(::decodeQueryComponent).map(String::trim)
        .filter(com.csqtt.client.CallLinks::isTeams).distinct().take(com.csqtt.client.CallLinks.PER_KIND)
    // card p3-dion: the server's Dion room, kept the same way; `prov` one of its two values, anything else ignored
    val dion = parameters["dion"].orEmpty().split('+').mapNotNull(::decodeQueryComponent).map(String::trim)
        .filter(com.csqtt.client.CallLinks::isDion).distinct().take(com.csqtt.client.CallLinks.PER_KIND)
    val prov = parameters["prov"]?.let(::decodeQueryComponent)?.takeIf { it == "dion" }
    // card p3-link-titles: the connection's title, by the panels' one clean-up; a title of nothing but separators is none
    val name = parameters["name"]?.let(::decodeQueryComponent)?.let(::cleanLinkTitle)
    return CsqttLink(host, port, password, hashes, power, calls, teams, dion, prov, name)
}

private fun parseRawQuery(rawQuery: String): Map<String, String>? {
    if (rawQuery.isEmpty()) return null
    val sanitized = rawQuery.replace("&amp;", "&")
    val result = linkedMapOf<String, String>()
    if (sanitized.contains('&') || sanitized.contains(';')) {
        for (part in sanitized.split(Regex("[&;]"))) {
            if (part.isBlank()) continue
            val separator = part.indexOf('=')
            if (separator <= 0) continue
            val key = decodeQueryComponent(part.substring(0, separator)) ?: continue
            val value = part.substring(separator + 1)
            if (key.isNotBlank()) {
                if (result.containsKey(key)) return null
                result[key] = value
            }
        }
        if (result.isNotEmpty() && result.containsKey("v") && result.containsKey("host") && result.containsKey("peer")) {
            return result
        }
    }

    val pattern = Regex("(?:^|[&;]|(?<=[a-zA-Z0-9_]))(v|host|peer|password|client|hashes|token|workers|power)=([^&?]*?)(?=(?:v|host|peer|password|client|hashes|token|workers|power)=|$)", RegexOption.IGNORE_CASE)
    val matches = pattern.findAll(sanitized).toList()
    if (matches.isNotEmpty()) {
        val extracted = linkedMapOf<String, String>()
        for (match in matches) {
            val key = decodeQueryComponent(match.groupValues[1].lowercase()) ?: continue
            val value = match.groupValues[2]
            if (extracted.containsKey(key)) return null
            extracted[key] = value
        }
        if (extracted.isNotEmpty() && extracted.containsKey("v") && extracted.containsKey("host") && extracted.containsKey("peer")) {
            return extracted
        }
    }

    return if (result.isNotEmpty()) result else null
}

private fun parseLinkHashes(rawHashes: String): List<String> {
    val parts = rawHashes.split('+')
    if (parts.size !in 1..6 || parts.any { it.isEmpty() }) return emptyList()
    val hashes = parts.map { encoded ->
        decodeQueryComponent(encoded)?.let(::stripVkUrlStatic).orEmpty()
    }
    if (hashes.any { it.length < 16 || it.any(Char::isWhitespace) }) return emptyList()
    return hashes.distinct().takeIf { it.size == hashes.size }.orEmpty()
}

private fun decodeQueryComponent(value: String): String? {
    return runCatching {
        java.net.URLDecoder.decode(value.replace("+", "%2B"), Charsets.UTF_8.name())
    }.getOrNull()
}

fun stripVkUrlStatic(input: String): String {
    var s = input.trim()
    val lower = s.lowercase()
    val prefixes = listOf(
        "https://vk.com/call/join/",
        "http://vk.com/call/join/",
        "https://m.vk.com/call/join/",
        "http://m.vk.com/call/join/",
        "m.vk.com/call/join/",
        "vk.com/call/join/",
        "https://vk.ru/call/join/",
        "http://vk.ru/call/join/",
        "https://m.vk.ru/call/join/",
        "http://m.vk.ru/call/join/",
        "m.vk.ru/call/join/",
        "vk.ru/call/join/"
    )
    for (prefix in prefixes) {
        if (lower.startsWith(prefix)) {
            s = s.substring(prefix.length)
            break
        }
    }
    val qIdx = s.indexOf('?')
    if (qIdx != -1) s = s.substring(0, qIdx)
    val hIdx = s.indexOf('#')
    if (hIdx != -1) s = s.substring(0, hIdx)
    return s.trimEnd('/')
}

// The server takes the password out of "GETCONF:port|password|…" (split on '|', each field trimmed) and accepts 1..128
// bytes; the rest of the way it is only bytes (HKDF, the TURN digest), so any other character is fine, Cyrillic too.
const val TUNNEL_PASSWORD_MAX_BYTES = 128

fun isValidTunnelPassword(password: String): Boolean =
    password.isNotEmpty() &&
        password.toByteArray(Charsets.UTF_8).size <= TUNNEL_PASSWORD_MAX_BYTES &&
        password.none { it == '|' || it.isWhitespace() || it.isISOControl() }

const val TUNNEL_PASSWORD_RULE = "Без пробелов и «|», не длиннее 128 байт (64 буквы кириллицей)"

fun generate16CharPassword(): String {
    val chars = "0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz"
    val random = java.security.SecureRandom()
    val sb = StringBuilder(16)
    for (i in 0 until 16) {
        sb.append(chars[random.nextInt(chars.length)])
    }
    return sb.toString()
}

private fun encodeLinkComponent(value: String): String =
    runCatching {
        java.net.URLEncoder.encode(value, Charsets.UTF_8.name()).replace("+", "%20")
    }.getOrDefault(value)

fun formatCsqttLink(
    host: String,
    peer: Int,
    password: String,
    hashes: List<String> = emptyList(),
    token: String = "",
    power: Int? = null,
    /** «Звонки VK» of the server: `hashes`, `server`, or null for «Свой звонок», which a link says by saying nothing. */
    calls: String? = null,
): String {
    val queryParts = mutableListOf(
        "v=2",
        "host=${encodeLinkComponent(host)}",
        "peer=$peer",
        "password=${encodeLinkComponent(password)}",
    )
    if (hashes.isNotEmpty()) {
        queryParts.add("hashes=" + hashes.joinToString("+") { encodeLinkComponent(it) })
    } else if (token.isNotEmpty()) {
        queryParts.add("token=${encodeLinkComponent(token)}")
    }
    normalizeCsqttPower(power)?.let { queryParts.add("power=$it") }
    calls?.let { queryParts.add("calls=${encodeLinkComponent(it)}") }
    val plain = "connect?" + queryParts.joinToString("&")
    return "csqtt://" + encryptCsqttPayload(plain)
}

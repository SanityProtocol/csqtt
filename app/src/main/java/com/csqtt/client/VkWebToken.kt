package com.csqtt.client

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/**
 * VK's own web token (plan VK-ACCOUNT-ENTRY §2.1, §3.2; measured M4, M5): `login.vk.ru/?act=web_token` of VK's web app
 * (6287487), asked with the account's `login.vk.ru` cookies, answers a token that lives 900 s and works for
 * `messages.getCallToken` — what both ways of «Звонки VK» enter calls with. The answer rotates some of the cookies
 * (`httoken`, `remixir`, `remixlns`), which the account keeps ([merge]). The cookies stay in the app: the core holds only
 * a token, and asks for a fresh one when VK calls it stale (`VK_TOKEN_NEEDED`).
 */
internal object VkWebToken {
    const val URL = "https://login.vk.ru/?act=web_token"
    const val APP_ID = "6287487"

    /** The web app of VK's a token is minted for, and its page: VK's site, or VK's Calls site, whose token alone plans a call (card p3-vk-link). */
    enum class App(val id: String, val origin: String) {
        Site(APP_ID, "https://vk.ru"),
        Calls("51542479", "https://calls.vk.ru"),
    }

    private const val TIMEOUT_MS = 15_000

    sealed class Mint {
        /** A token, its account's VK user id, when it ends (ms), and the cookies the answer set ([merge] them). */
        data class Minted(val token: String, val userId: String, val expiresAtMs: Long, val setCookies: List<String>) : Mint() {
            override fun toString(): String = "Minted(userId=$userId, expiresAtMs=$expiresAtMs)"
        }

        /** VK says the cookies sign no one in: the web session ended (`unauthorized`); the account is to sign in again. */
        data class Refused(val reason: String) : Mint()

        /** No answer, or one that says nothing of the session: a failure that may pass. */
        data class Failed(val reason: String) : Mint()
    }

    /** One mint with [cookies], the account's `login.vk.ru` cookie header. */
    suspend fun mint(cookies: String, app: App = App.Site, nowMs: Long = System.currentTimeMillis()): Mint = withContext(Dispatchers.IO) {
        if (cookies.isBlank()) return@withContext Mint.Refused("нет cookies")
        var connection: HttpURLConnection? = null
        try {
            connection = (URL(URL).openConnection() as HttpURLConnection).apply {
                connectTimeout = TIMEOUT_MS
                readTimeout = TIMEOUT_MS
                instanceFollowRedirects = false
                useCaches = false
                requestMethod = "POST"
                doOutput = true
                setRequestProperty("Cookie", cookies)
                setRequestProperty("Origin", app.origin)
                setRequestProperty("Referer", "${app.origin}/")
                setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
                setRequestProperty("User-Agent", USER_AGENT)
            }
            val body = "version=1&app_id=${app.id}&access_token="
            connection.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            val code = connection.responseCode
            val text = runCatching {
                (if (code in 200..299) connection.inputStream else connection.errorStream)?.bufferedReader()?.use { it.readText() }
            }.getOrNull().orEmpty()
            if (code !in 200..299) return@withContext Mint.Failed("HTTP $code")
            val setCookies = connection.headerFields.entries
                .filter { (name, _) -> name.equals("Set-Cookie", ignoreCase = true) }
                .flatMap { it.value.orEmpty() }
            answer(text, setCookies, nowMs)
        } catch (e: Exception) {
            Mint.Failed(e.message ?: e.javaClass.simpleName)
        } finally {
            runCatching { connection?.disconnect() }
        }
    }

    /** What VK's answer [text] means (pure, for the tests). */
    fun answer(text: String, setCookies: List<String>, nowMs: Long): Mint {
        val root = runCatching { JSONObject(text) }.getOrNull() ?: return Mint.Failed("неверный ответ VK")
        val data = root.optJSONObject("data")
        val token = data?.optString("access_token").orEmpty()
        if (root.optString("type") == "okay" && token.isNotBlank()) {
            val expires = data?.optLong("expires", 0L) ?: 0L
            return Mint.Minted(
                token = token,
                userId = data?.opt("user_id")?.toString().orEmpty().filter(Char::isDigit),
                expiresAtMs = if (expires > 0) expires * 1000 else nowMs + 900_000L,
                setCookies = setCookies,
            )
        }
        val info = root.optString("error_info").ifEmpty { root.optString("error") }.ifEmpty { root.optString("type") }
        return if (info.contains("unauthorized", ignoreCase = true)) {
            Mint.Refused(info)
        } else {
            Mint.Failed(info.ifEmpty { "нет токена" })
        }
    }

    /**
     * [cookies] (a `Cookie` header) with what a mint's `Set-Cookie` lines [set]: a cookie it names takes the new value, one it
     * expires leaves, any other stays as it was. Two mints at once each merge their own into what is stored by then
     * (SettingsStore.freshVkToken does it inside one store edit), so neither loses the other's.
     */
    fun merge(cookies: String, set: List<String>): String {
        val pairs = LinkedHashMap<String, String>()
        cookies.split(';').map(String::trim).filter { '=' in it }.forEach { pairs[it.substringBefore('=').trim()] = it.substringAfter('=') }
        for (line in set) {
            val parts = line.split(';').map(String::trim)
            val first = parts.firstOrNull()?.takeIf { '=' in it } ?: continue
            val name = first.substringBefore('=').trim().takeIf { it.isNotEmpty() } ?: continue
            val value = first.substringAfter('=')
            val gone = value.isEmpty() || value.equals("DELETED", ignoreCase = true) ||
                parts.any { it.equals("Max-Age=0", ignoreCase = true) || it.startsWith("Max-Age=-") } ||
                parts.any { it.startsWith("expires=", ignoreCase = true) && it.contains("1970") }
            if (gone) pairs.remove(name) else pairs[name] = value
        }
        return pairs.entries.joinToString("; ") { "${it.key}=${it.value}" }
    }

    /** Where a sign-in's WebView holds the cookies a mint is asked with. */
    const val COOKIE_ORIGIN = "https://login.vk.ru/"

    private val USER_AGENT = "Mozilla/5.0 (Linux; Android 13; Mobile) AppleWebKit/537.36 (KHTML, like Gecko) " +
        "Chrome/124.0 Mobile Safari/537.36"
}

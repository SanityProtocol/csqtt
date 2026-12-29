package com.csqtt.client

import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/**
 * «Аккаунт VK сервера» (card p3-vk-server-calls; plan VK-ACCOUNT-ENTRY §4c D2): the owner's app gives its server the VK
 * account the server hands out TURN logins under, over the server panel's API — the path the pool's hand-over had
 * (`x-api-key` = the web password; TLS by B5c1's rule: a CA certificate always, a self-signed one on first use, then only
 * it). `GET api/settings` (the way and the account's state), `POST api/vk-account` (cookies or a token), `DELETE
 * api/vk-account`. The panel answers with the account's state, never its cookies.
 */
internal object ServerVkAccount {
    private const val TIMEOUT_MS = 15_000

    /** The server's account as its panel says it; [vkCalls] is the server's «Звонки VK». */
    data class Status(
        val state: String,
        val userId: String,
        val via: String,
        val issued: Int,
        val refused: String,
        val vkCalls: String,
        /**
         * Card p3-teams-guests: whether VK lets the server's VK Teams guests in (`ok`, or none tried yet) or not
         * (`closed`: the account, when it holds one, makes the logins); a panel older than the card says nothing — `ok`.
         */
        val guests: String = GUESTS_OK,
        /** Card p3-dion: the server's «Провайдер» (`dion`, else VK's), as its panel says it. */
        val prov: String = "",
    ) {
        /**
         * The account is making the server's logins: VK lets no guest in, on «С сервера» — the one way that uses it (card
         * p3-teams-links, verify 2's W1: the server's own panel says the same since the verify's V2) — and VK is the main
         * provider (card p3-dion, the review's F7: with Dion first the account is VK's reserve, as the panel says)
         */
        val inUse: Boolean get() = works && guests == GUESTS_CLOSED && offersServerCalls && prov != Provider.DION

        val works: Boolean get() = state == STATE_OK
        val held: Boolean get() = state != STATE_NONE

        /** The server hands out «С сервера»'s logins. */
        val offersServerCalls: Boolean get() = vkCalls == VkAccess.CALLS_SERVER
    }

    sealed class Outcome {
        data class Ok(val status: Status) : Outcome()
        data class Refused(val code: Int, val message: String) : Outcome()
        data object CertificateChanged : Outcome()
        /** The panel's API key header carries visible ASCII only; another password is never sent. */
        data object PasswordNotAscii : Outcome()
        data class Failed(val reason: String) : Outcome()
    }

    /** [observed]: the leaf trusted by a successful call, to be recorded. */
    data class Result(val outcome: Outcome, val observed: SubscriptionCertRecord?)

    const val STATE_NONE = "none"
    const val STATE_OK = "ok"
    const val STATE_BROKEN = "broken"
    const val GUESTS_OK = "ok"
    const val GUESTS_CLOSED = "closed"

    fun status(panel: ServerPanel, cert: SubscriptionCertRecord?): Result =
        call(panel, cert, "GET", "api/settings", null) { body ->
            statusOf(body.optJSONObject("vk_account"), body.optString("vk_calls")).copy(prov = body.optString("prov"))
        }

    /** Gives the server an account: a sign-in's or a pasted [cookies], or a permanent [token]. [via]: sign-in, move, paste. */
    fun give(panel: ServerPanel, cert: SubscriptionCertRecord?, cookies: String, token: String, via: String): Result {
        val body = JSONObject().put("via", via)
        if (cookies.isNotBlank()) body.put("cookies", cookies) else body.put("token", token)
        return call(panel, cert, "POST", "api/vk-account", body.toString()) { statusOf(it, "") }
    }

    fun remove(panel: ServerPanel, cert: SubscriptionCertRecord?): Result =
        call(panel, cert, "DELETE", "api/vk-account", null) { statusOf(it, "") }

    internal fun statusOf(account: JSONObject?, vkCalls: String): Status = Status(
        state = account?.optString("state").orEmpty().ifEmpty { STATE_NONE },
        userId = account?.optString("user_id").orEmpty(),
        via = account?.optString("via").orEmpty(),
        issued = account?.optInt("issued", 0) ?: 0,
        refused = account?.optString("refused").orEmpty(),
        vkCalls = vkCalls,
        guests = account?.optString("guests").orEmpty().ifEmpty { GUESTS_OK },
    )

    private fun call(
        panel: ServerPanel,
        cert: SubscriptionCertRecord?,
        method: String,
        path: String,
        body: String?,
        read: (JSONObject) -> Status,
    ): Result = when (val answer = panelCall(panel, cert, method, path, body)) {
        is PanelAnswer.Ok -> Result(Outcome.Ok(read(answer.body)), answer.observed)
        is PanelAnswer.Refused -> Result(Outcome.Refused(answer.code, answer.message), null)
        PanelAnswer.CertificateChanged -> Result(Outcome.CertificateChanged, null)
        PanelAnswer.PasswordNotAscii -> Result(Outcome.PasswordNotAscii, null)
        is PanelAnswer.Failed -> Result(Outcome.Failed(answer.reason), null)
    }

    /** What the server's panel answered a call (card p3-dion: the Dion account's calls take the same way). */
    sealed class PanelAnswer {
        data class Ok(val body: JSONObject, val observed: SubscriptionCertRecord?) : PanelAnswer()
        data class Refused(val code: Int, val message: String) : PanelAnswer()
        data object CertificateChanged : PanelAnswer()
        data object PasswordNotAscii : PanelAnswer()
        data class Failed(val reason: String) : PanelAnswer()
    }

    /** Why a call of the panel failed, for «Логи»: never the exception's own words, which name the server's address. */
    internal fun failureReason(e: Exception): String {
        val said = generateSequence<Throwable>(e) { it.cause }.take(5).joinToString(" ") { it.message.orEmpty() }.lowercase()
        return when {
            e is java.net.SocketTimeoutException -> "нет ответа за отведённое время"
            e is java.net.UnknownHostException -> "имя сервера не найдено"
            e is java.net.ConnectException || e is java.net.NoRouteToHostException -> "соединиться не удалось"
            e is org.json.JSONException -> "ответ не похож на ответ панели"
            listOf("closed", "reset", "eof", "end of stream", "end of file", "terminated", "broken pipe").any { it in said } -> "соединение оборвалось"
            e is javax.net.ssl.SSLException -> "ошибка TLS"
            else -> e.javaClass.simpleName
        }
    }

    /** One call of the panel's API, its key and its TLS by B5c1's rule. */
    internal fun panelCall(panel: ServerPanel, cert: SubscriptionCertRecord?, method: String, path: String, body: String?): PanelAnswer {
        if (panel.webPassword.any { it !in ' '..'~' }) return PanelAnswer.PasswordNotAscii
        // it listens on its server's 127.0.0.1 alone: nothing from here reaches it, and a wait of several seconds would say no more
        if (panel.localOnly) return PanelAnswer.Failed("local only")
        val url = runCatching { URL(panel.url + path) }.getOrElse { return PanelAnswer.Failed("неверный адрес") }
        val pin = SubscriptionCertPin(url.host.trim('[', ']'), panel.webPort, cert, System.currentTimeMillis())
        var connection: HttpURLConnection? = null
        return try {
            connection = (TunnelDial.open(url, TunnelDial.PANEL) as javax.net.ssl.HttpsURLConnection).apply {
                sslSocketFactory = pin.socketFactory
                hostnameVerifier = pin.hostnameVerifier
                connectTimeout = TIMEOUT_MS
                readTimeout = TIMEOUT_MS
                instanceFollowRedirects = false
                useCaches = false
                requestMethod = method
                setRequestProperty("x-api-key", panel.webPassword)
                setRequestProperty("User-Agent", "csqtt-client")
                if (body != null) {
                    doOutput = true
                    setRequestProperty("Content-Type", "application/json")
                }
            }
            if (body != null) connection.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            val code = connection.responseCode
            if (code == 200) {
                val text = connection.inputStream.bufferedReader().use { it.readText() }
                PanelAnswer.Ok(JSONObject(text), pin.observed)
            } else {
                val text = runCatching { connection.errorStream?.bufferedReader()?.use { it.readText() } }.getOrNull().orEmpty()
                PanelAnswer.Refused(code, text.trim().take(200))
            }
        } catch (e: Exception) {
            if (pin.refusedByPin) PanelAnswer.CertificateChanged
            else {
                // with the VPN on, the way it went is TunnelDial's line before this one
                TunnelDial.core?.say("panel_failed", "[СЕТЬ] ${TunnelDial.PANEL}: не ответила (${failureReason(e)})", noVpn = false)
                PanelAnswer.Failed(e.message ?: e.javaClass.simpleName)
            }
        } finally {
            runCatching { connection?.disconnect() }
        }
    }
}

/**
 * One account, one place (card p3-vk-server-calls; the operator, 2026-12-03, Q26): an account a server of this phone holds
 * is never on the phone, and the reverse; «Перенести» is the one way between. Checked by VK user id against the servers
 * whose panel this phone holds — the ids last read from them (SettingsStore.serverVkIds). Trade-off, said: a server this
 * phone does not manage, or one changed elsewhere since, is not known here.
 */
internal object OneAccountOnePlace {
    /** The name of a server of this phone that holds [userId], for the phone's refusal; null when none does. */
    fun serverHolding(userId: String, serverIds: Map<Int, String>, names: Map<Int, String>): String? {
        val id = VkAccounts.userId(userId).ifEmpty { return null }
        val profile = serverIds.entries.firstOrNull { it.value == id }?.key ?: return null
        return names[profile].orEmpty()
    }

    /** Whether the phone holds [userId]: a sign-in or a paste FOR a server with it is refused, «Перенести» is the way. */
    fun phoneHolds(userId: String, phoneKeys: List<String>): Boolean {
        val id = VkAccounts.userId(userId).ifEmpty { return false }
        return phoneKeys.any { it == id }
    }
}

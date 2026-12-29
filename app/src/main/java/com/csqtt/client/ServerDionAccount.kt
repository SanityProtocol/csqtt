package com.csqtt.client

import kotlinx.coroutines.delay
import org.json.JSONObject

/**
 * «Аккаунт Dion сервера» (card p3-dion; plan CALL-PROVIDERS §17.4 A8, the operator's D29, D35 — `variants/dion/out/owner.png`):
 * the owner's app gives its server the Dion account the server makes its one room with, over the panel's API, the way the
 * VK account goes ([ServerVkAccount.panelCall]). `GET api/settings` (the account's state and the room), `POST
 * api/dion-account` (the two cookies), `DELETE api/dion-account`. The panel answers with the state, never a token; the
 * phone keeps no Dion session (§2.3).
 */
internal object ServerDionAccount {
    /** The server's Dion account as its panel says it, and its room. */
    data class Status(
        val state: String,
        /** `ok` while Dion lets the server's guests in (or none tried yet), `closed` since one was refused. */
        val guests: String = ServerVkAccount.GUESTS_OK,
        /** When a guest last joined the server's room (unix s), 0 for not yet. */
        val checked: Long = 0L,
        /** The rotated session is in the server's memory only (its write failed). */
        val unwritten: Boolean = false,
        /** The server holds a room. */
        val room: Boolean = false,
        /** The server's panel knows Dion at all: one older than card p3-dion says nothing of it (the review's F8). */
        val known: Boolean = true,
    ) {
        val works: Boolean get() = state == ServerVkAccount.STATE_OK
        val held: Boolean get() = state != ServerVkAccount.STATE_NONE
    }

    sealed class Outcome {
        data class Ok(val status: Status) : Outcome()
        data class Refused(val code: Int, val message: String) : Outcome()
        data object CertificateChanged : Outcome()
        data object PasswordNotAscii : Outcome()
        /** [local]: the panel is open only on its server, and SSH is no way to it here. */
        data class Failed(val reason: String, val local: Boolean = false) : Outcome()
    }

    data class Result(val outcome: Outcome, val observed: SubscriptionCertRecord?)

    /** [overSsh]: the server's SSH may be signed in to for it (item 45): never by «Туннель» on its own, whose reading nobody asked for. */
    fun status(panel: ServerPanel, cert: SubscriptionCertRecord?, overSsh: Boolean = true): Result =
        call(panel, cert, "GET", "api/settings", null, overSsh) { body -> statusOf(body.optJSONObject("dion_account"), body.optJSONObject("dion_room")) }

    /** Gives the server its Dion account: the two cookies of a sign-in or a paste. */
    fun give(panel: ServerPanel, cert: SubscriptionCertRecord?, cookies: String): Result =
        call(panel, cert, "POST", "api/dion-account", JSONObject().put("cookies", cookies).toString()) { statusOf(it, null) }

    fun remove(panel: ServerPanel, cert: SubscriptionCertRecord?): Result =
        call(panel, cert, "DELETE", "api/dion-account", null) { statusOf(it, null) }

    /** A moved account's give: [taken] — the server holds it; [unsure] — it did not say, and the phone cannot tell. */
    data class Moved(val result: Result, val taken: Boolean, val unsure: Boolean = false)

    /**
     * The give of an account that leaves the phone (csqtt 2.6.1 item 4). The server is read first: one that does not
     * answer is sent nothing. With no answer to the [give] it is read again — an account that works where none did is the
     * one sent; one still without it did not take it; no answer, or one that worked before too, leaves it unknown.
     */
    suspend fun moved(read: suspend () -> Result, give: suspend () -> Result): Moved {
        val before = read()
        val worked = (before.outcome as? Outcome.Ok ?: return Moved(before, taken = false)).status.works
        val given = give()
        if (given.outcome !is Outcome.Failed) return Moved(given, taken = given.outcome is Outcome.Ok)
        delay(READ_BACK_MS)
        val after = read()
        val works = (after.outcome as? Outcome.Ok ?: return Moved(given, taken = false, unsure = true)).status.works
        return if (works && !worked) Moved(after, taken = true) else Moved(given, taken = false, unsure = works)
    }

    /** The server checks the account with Dion for 15 s, as long as the phone waits for its answer: it ends in this. */
    private const val READ_BACK_MS = 2_000L

    internal fun statusOf(account: JSONObject?, room: JSONObject?): Status = Status(
        state = account?.optString("state").orEmpty().ifEmpty { ServerVkAccount.STATE_NONE },
        guests = account?.optString("guests").orEmpty().ifEmpty { ServerVkAccount.GUESTS_OK },
        checked = room?.optLong("checked", 0L) ?: 0L,
        unwritten = account?.optBoolean("unwritten", false) == true,
        room = room?.optString("url").orEmpty().isNotEmpty(),
        known = account != null,
    )

    private fun call(panel: ServerPanel, cert: SubscriptionCertRecord?, method: String, path: String, body: String?, overSsh: Boolean = true, read: (JSONObject) -> Status): Result =
        when (val answer = ServerVkAccount.panelCall(panel, cert, method, path, body, overSsh)) {
            is ServerVkAccount.PanelAnswer.Ok -> Result(Outcome.Ok(read(answer.body)), answer.observed)
            is ServerVkAccount.PanelAnswer.Refused -> Result(Outcome.Refused(answer.code, answer.message), null)
            ServerVkAccount.PanelAnswer.CertificateChanged -> Result(Outcome.CertificateChanged, null)
            ServerVkAccount.PanelAnswer.PasswordNotAscii -> Result(Outcome.PasswordNotAscii, null)
            is ServerVkAccount.PanelAnswer.Failed -> Result(Outcome.Failed(answer.reason, answer.local), null)
        }

    /** The two cookies a sign-in's page holds, as the panel takes them; null until both are there. */
    fun cookiesOf(access: String?, refresh: String?): String? {
        val a = access?.trim().orEmpty()
        val r = refresh?.trim().orEmpty()
        return if (a.isEmpty() || r.isEmpty()) null else "vc-access-token=$a; vc-refresh-token=$r"
    }

    /**
     * The access JWT of a sign-in's page, under either of its names: Dion's page sets `vc-authentication-token` now
     * (card p3-dion-account's D-M7, 2026-12-12: the same JWT, the same claims) and set `vc-access-token` until 2026-12-08.
     */
    fun accessOf(header: String?): String? = cookieValue(header, "vc-authentication-token") ?: cookieValue(header, "vc-access-token")

    /** A cookie's value from a `Cookie` header as CookieManager gives it. */
    fun cookieValue(header: String?, name: String): String? =
        header.orEmpty().split(';').map(String::trim).firstOrNull { it.startsWith("$name=") }?.substringAfter('=')?.takeIf { it.isNotEmpty() }
}

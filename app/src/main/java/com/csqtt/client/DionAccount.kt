package com.csqtt.client

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.UUID

/**
 * The phone's own Dion account's requests (card p3-dion-account, plan CALL-PROVIDERS §20.3 A3): a refresh, `whoami`, a
 * generated slug and a REGULAR room — four of `shared/dion.rs`'s calls, sent from the app as VK's web token is
 * (VkWebToken): the account's session stays in the app, the core gets the room's link only. The same paths, bodies, cookie
 * and d-* headers as the Rust copy, held to it by the same literal examples in a test of each (DionAccountTest,
 * dion.rs `the_phones_account_calls_are_these_literal_requests`); the headers are those of the measured probe (D-M1), a
 * desktop Chrome on macOS.
 */
internal object DionApi {
    const val API = "https://api.dion.vc"
    private const val TIMEOUT_MS = 15_000
    const val USER_AGENT = "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/537.36 (KHTML, like Gecko) " +
        "Chrome/131.0.0.0 Safari/537.36"

    /** One request: GET or POST, its address, a JSON body, and the token or the cookies it carries. */
    data class Call(val get: Boolean, val url: String, val body: String?, val bearer: String?, val cookie: String?) {
        override fun toString(): String = "Call(get=$get, url=$url)"
    }

    /**
     * The refresh: both tokens as the page's cookies, no body; the answer rotates the refresh token. The access token under
     * both of its names (dion.rs `refresh`: `vc-access-token` until 2026-12-08, `vc-authentication-token` by 2026-12-12).
     */
    fun refresh(access: String, refresh: String) = Call(
        false, "$API/platform/v1/auth/refresh/web", null, null,
        "vc-access-token=$access; vc-authentication-token=$access; vc-refresh-token=$refresh",
    )

    /** Who the access token is — an account, its email under `profile`. */
    fun whoami(access: String) = Call(true, "$API/platform/v1/whoami", null, access, null)

    fun slugGenerate(access: String) = Call(true, "$API/conference/v1/events/slug/generate", null, access, null)

    /** A REGULAR room on [slug], guests let in: the body as serde writes it (its keys in order), whatever JSONObject's order. */
    fun roomCreate(slug: String, access: String) = Call(
        false, "$API/conference/v1/events",
        """{"event_params":["guest_access"],"is_impersonal_slug":true,"is_on_cloud":true,"slug":${JSONObject.quote(slug)}}""",
        access, null,
    )

    /** The d-* headers of the browser the requests come from, after the request id (the Rust copy's order). */
    val BROWSER: List<Pair<String, String>> = listOf(
        "d-platform" to "web", "d-browser-type" to "Chrome", "d-browser-version" to "131.0.0.0",
        "d-device-type" to "desktop", "d-os" to "Mac OS", "d-os-version" to "10.15.7",
    )

    /** Every header of [call], as the probe sent them. */
    fun headers(call: Call, requestId: String): List<Pair<String, String>> = buildList {
        add("User-Agent" to USER_AGENT)
        add("Origin" to "https://dion.vc")
        add("Referer" to "https://dion.vc/")
        add("Accept" to "application/json")
        add("x-request-id" to requestId)
        addAll(BROWSER)
        if (call.body != null) add("Content-Type" to "application/json")
        call.bearer?.let { add("Authorization" to "Bearer $it") }
        call.cookie?.let { add("Cookie" to it) }
    }

    /** An answer: its status, its body as text, its `Set-Cookie` lines. */
    data class Answer(val status: Int, val body: String, val setCookies: List<String> = emptyList()) {
        override fun toString(): String = "Answer(status=$status)"
    }

    /** One request sent; an exception is no answer (no connection, a timeout). */
    fun interface Transport {
        suspend fun send(call: Call): Answer
    }

    val http = Transport { call ->
        withContext(Dispatchers.IO) {
            val connection = (URL(call.url).openConnection() as HttpURLConnection).apply {
                connectTimeout = TIMEOUT_MS
                readTimeout = TIMEOUT_MS
                instanceFollowRedirects = false
                useCaches = false
                requestMethod = if (call.get) "GET" else "POST"
                headers(call, UUID.randomUUID().toString()).forEach { (name, value) -> setRequestProperty(name, value) }
            }
            try {
                if (!call.get) {
                    connection.doOutput = true
                    connection.outputStream.use { it.write(call.body.orEmpty().toByteArray(Charsets.UTF_8)) }
                }
                val code = connection.responseCode
                val text = runCatching {
                    (if (code in 200..299) connection.inputStream else connection.errorStream)?.bufferedReader()?.use { it.readText() }
                }.getOrNull().orEmpty()
                val setCookies = connection.headerFields.entries
                    .filter { (name, _) -> name.equals("Set-Cookie", ignoreCase = true) }
                    .flatMap { it.value.orEmpty() }
                Answer(code, text, setCookies)
            } finally {
                runCatching { connection.disconnect() }
            }
        }
    }

    private fun json(text: String): JSONObject? = runCatching { JSONObject(text) }.getOrNull()

    private fun text(value: JSONObject?, key: String): String? = value?.optString(key)?.trim()?.takeIf { it.isNotEmpty() && it != "null" }

    /** What a refresh's answer means (dion.rs `refreshed`). */
    sealed class Refreshed {
        /** The new access token, and the ROTATED refresh token (its `Set-Cookie`, else the body's) — null: none named. */
        data class Ok(val access: String, val refresh: String?) : Refreshed() {
            override fun toString(): String = "Ok"
        }

        /** 401/403: the session is over. */
        data class Lost(val why: String) : Refreshed()

        /** Anything else: may pass, nothing changes. */
        data class Failed(val why: String) : Refreshed()
    }

    fun refreshed(answer: Answer): Refreshed {
        if (answer.status == 401 || answer.status == 403) return Refreshed.Lost("refresh: HTTP ${answer.status}")
        if (answer.status !in 200..299) return Refreshed.Failed("refresh: HTTP ${answer.status}")
        val body = json(answer.body)
        val access = text(body, "access_token") ?: return Refreshed.Failed("refresh: нет access_token")
        val rotated = answer.setCookies.asSequence()
            .mapNotNull { it.substringBefore(';').takeIf { pair -> '=' in pair } }
            .firstOrNull { it.substringBefore('=').trim() == "vc-refresh-token" && it.substringAfter('=').trim().isNotEmpty() }
            ?.substringAfter('=')?.trim()?.trim('"')
            ?: text(body, "refresh_token")
        return Refreshed.Ok(access, rotated)
    }

    /** What `whoami` says (dion.rs `is_account`), with the account's email where its `profile` names one. */
    sealed class Who {
        data class Account(val email: String) : Who()
        data class Lost(val why: String) : Who()
        data class Failed(val why: String) : Who()
    }

    fun who(answer: Answer): Who {
        if (answer.status == 401 || answer.status == 403) return Who.Lost("whoami: HTTP ${answer.status}")
        if (answer.status !in 200..299) return Who.Failed("whoami: HTTP ${answer.status}")
        val body = json(answer.body) ?: return Who.Failed("whoami: не JSON")
        val authorized = body.opt("is_authorized") == true
        val guest = body.opt("is_guest") != false
        if (!authorized || guest) return Who.Lost("whoami: не аккаунт")
        return Who.Account(text(body.optJSONObject("profile"), "email") ?: text(body, "email").orEmpty())
    }

    /** A generated slug; null for any other answer. 401/403 is told apart by [lost]. */
    fun slugOf(answer: Answer): String? =
        if (answer.status in 200..299) text(json(answer.body), "slug")?.takeIf(::slugOk) else null

    /** A room made on [slug]. */
    fun created(answer: Answer, slug: String): Boolean = answer.status in 200..299 && text(json(answer.body), "slug") == slug

    /** The account's session is refused by this answer. */
    fun lost(answer: Answer): Boolean = answer.status == 401 || answer.status == 403

    fun slugOk(slug: String): Boolean = slug.length in 4..64 && slug.all { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it == '-' || it == '_' }

    fun link(slug: String): String = "https://${CallLinks.DION_HOST}/event/$slug"

    private fun claims(token: String): JSONObject? {
        val payload = token.split('.').getOrNull(1) ?: return null
        val bytes = runCatching { java.util.Base64.getUrlDecoder().decode(payload.trimEnd('=')) }.getOrNull() ?: return null
        return json(String(bytes, Charsets.UTF_8))
    }

    /** When a JWT ends (its `exp`, unix s); null when it says none. Never its other claims. */
    fun expiry(token: String): Long? = claims(token)?.optDouble("exp")?.takeIf { !it.isNaN() && it > 0 }?.toLong()

    /** The account a session is (the access JWT's `user_id`, measured 2026-12-08 D-M1): the key of its entry, never shown. */
    fun userId(token: String): String? = claims(token)?.let { text(it, "user_id") ?: text(it, "sub") }
}

/**
 * The phone's Dion accounts (card p3-dion-account, plan CALL-PROVIDERS §20.3 A2, §20.13 O1): a list, one selected — VK's
 * shape ([VkAccounts]) — every connection's. `{"<key>": {"a": "<encrypted access>", "r": "<encrypted refresh>", "x":
 * <the refresh token's end, unix s>, "room": "<slug>", "e": "<email>"}}`, keyed by the account's Dion user id. The two
 * tokens are encrypted on their own; `x` is the JWT's own `exp`, kept beside it so a screen can say a lapsed sign-in with
 * no key-store read; the room's slug is not secret to the phone (masked in every log line). Dion refusing the session
 * strikes the tokens and keeps the room — a room with no session IS «вход закончился»; the room still serves guests until
 * it dies. Never in a backup, never in the settings file; sent to a server by «Перенести» alone, which takes it from the
 * phone ([DionSession.move]).
 */
internal object DionAccounts {
    /** An account of the list, as a screen and a start read it — no secret. */
    data class Entry(val key: String, val email: String, val room: String, val session: Boolean, val sessionEnds: Long) {
        /** The sign-in still renews: tokens held and the refresh token's end not passed ([nowS], unix s). */
        fun signedIn(nowS: Long): Boolean = session && (sessionEnds == 0L || sessionEnds > nowS)

        /** It can serve an own call: a room, or a sign-in to make one. */
        fun usable(nowS: Long): Boolean = room.isNotEmpty() || signedIn(nowS)
    }

    /** The two tokens as stored (sealed) — what a compare-and-set holds to. */
    data class Sealed(val access: String, val refresh: String) {
        override fun toString(): String = "Sealed"
    }

    private fun parse(json: String): JSONObject = runCatching { JSONObject(json) }.getOrElse { JSONObject() }

    fun entries(json: String): List<Entry> {
        val root = parse(json)
        return root.keys().asSequence().toList().sorted().mapNotNull { key ->
            val entry = root.optJSONObject(key) ?: return@mapNotNull null
            Entry(
                key = key,
                email = entry.optString("e"),
                room = entry.optString("room").takeIf(DionApi::slugOk).orEmpty(),
                session = entry.optString("a").isNotEmpty() && entry.optString("r").isNotEmpty(),
                sessionEnds = entry.optLong("x"),
            )
        }
    }

    fun ids(json: String): List<String> = parse(json).keys().asSequence().toList().sorted()

    fun sealed(json: String, key: String): Sealed? {
        val entry = parse(json).optJSONObject(key) ?: return null
        val access = entry.optString("a")
        val refresh = entry.optString("r")
        return if (access.isEmpty() || refresh.isEmpty()) null else Sealed(access, refresh)
    }

    /** A sign-in: the account [key] with its new session; one signed in before keeps its room (the same account, D46). */
    fun put(json: String, key: String, access: String, refresh: String, refreshEnds: Long, email: String): String {
        if (key.isBlank()) return json
        val root = parse(json)
        val room = root.optJSONObject(key)?.optString("room").orEmpty()
        root.put(key, JSONObject().put("a", access).put("r", refresh).put("x", refreshEnds).put("room", room).put("e", email))
        return root.toString()
    }

    /**
     * A refresh's rotated pair, written only while the stored refresh token is still [sent] (the one the refresh was sent
     * with): a sign-in meanwhile wins and the rotated old session is dropped (§20.3 A4). Null when it was not written.
     */
    fun rotated(json: String, key: String, sent: String, access: String, refresh: String, refreshEnds: Long): String? {
        val root = parse(json)
        val entry = root.optJSONObject(key) ?: return null
        if (entry.optString("r") != sent) return null
        entry.put("a", access).put("r", refresh).put("x", refreshEnds)
        return root.toString()
    }

    /** Dion refused the session: the tokens go, the room stays (A2) — while they are still the ones refused ([sent]). */
    fun struck(json: String, key: String, sent: String): String {
        val root = parse(json)
        val entry = root.optJSONObject(key) ?: return json
        if (entry.optString("r") != sent) return json
        entry.remove("a")
        entry.remove("r")
        entry.remove("x")
        return root.toString()
    }

    fun roomMade(json: String, key: String, slug: String): String {
        val root = parse(json)
        val entry = root.optJSONObject(key) ?: return json
        entry.put("room", slug)
        return root.toString()
    }

    /** The room [slug] is dead: whichever account held it no longer does. */
    fun roomGone(json: String, slug: String): String {
        val root = parse(json)
        var changed = false
        root.keys().asSequence().toList().forEach { key ->
            val entry = root.optJSONObject(key) ?: return@forEach
            if (entry.optString("room") == slug) {
                entry.put("room", "")
                changed = true
            }
        }
        return if (changed) root.toString() else json
    }

    /** The account that holds the room [slug]; null for none. */
    fun holding(json: String, slug: String): String? = entries(json).firstOrNull { it.room == slug && slug.isNotEmpty() }?.key

    fun remove(json: String, key: String): String {
        val root = parse(json)
        if (!root.has(key)) return json
        root.remove(key)
        return root.toString()
    }
}

/** A session's two tokens, read for one request, and the refresh token as it is stored (a compare-and-set's mark). */
internal class DionTokens(val access: String, val refresh: String, val sealedRefresh: String) {
    override fun toString(): String = "DionTokens"
}

/** What [DionSession] keeps its accounts in: the phone's store (SettingsStore), a test's map. */
internal interface DionKeep {
    suspend fun dionSelectedAccount(): String?
    suspend fun dionEntry(key: String): DionAccounts.Entry?
    suspend fun dionRoomOf(key: String): String = dionEntry(key)?.room.orEmpty()
    suspend fun dionTokens(key: String): DionTokens?
    suspend fun saveDionAccount(key: String, access: String, refresh: String, refreshEnds: Long, email: String)
    suspend fun dionRotated(key: String, sealedRefresh: String, access: String, refresh: String, refreshEnds: Long): Boolean
    suspend fun dionStrike(key: String, sealedRefresh: String)
    suspend fun dionRoomMade(key: String, slug: String)
    suspend fun dionRoomGone(slug: String): String?
    suspend fun removeDionAccount(key: String)
}

/** The phone's store as [DionSession] keeps its accounts in it. */
internal fun SettingsStore.dionKeep(): DionKeep {
    val store = this
    return object : DionKeep {
        override suspend fun dionSelectedAccount() = store.dionSelectedAccount()
        override suspend fun dionEntry(key: String) = store.dionEntry(key)
        override suspend fun dionTokens(key: String) = store.dionTokens(key)
        override suspend fun saveDionAccount(key: String, access: String, refresh: String, refreshEnds: Long, email: String) =
            store.saveDionAccount(key, access, refresh, refreshEnds, email)
        override suspend fun dionRotated(key: String, sealedRefresh: String, access: String, refresh: String, refreshEnds: Long) =
            store.dionRotated(key, sealedRefresh, access, refresh, refreshEnds)
        override suspend fun dionStrike(key: String, sealedRefresh: String) = store.dionStrike(key, sealedRefresh)
        override suspend fun dionRoomMade(key: String, slug: String) = store.dionRoomMade(key, slug)
        override suspend fun dionRoomGone(slug: String) = store.dionRoomGone(slug)
        override suspend fun removeDionAccount(key: String) = store.removeDionAccount(key)
    }
}

/**
 * The phone's Dion session at work (card p3-dion-account, plan CALL-PROVIDERS §20.3 A4, §20.4): one request at a time for
 * every account (a keep-alive, a remake and a move to a server never overlap), a refresh only when a room must be made with
 * an access token that has under an hour left, before a move with under two ([move]), or — the keep-alive — when the
 * refresh token has under 7 days left; its rotated pair is
 * written in one store edit before the new access token is used, and only while the stored refresh token is the one
 * sent; the old one is never sent again. 401/403 strikes the tokens, keeps the room; no answer changes nothing.
 * Stated limits: an app killed between Dion's answer and the write strands the session (sign in again); a phone that
 * starts no tunnel for 30 days loses it — its room still works, only a dead room then asks for a sign-in.
 *
 * The work runs to its end whatever happens to its caller ([detached], the review's F1): a caller's bound (a start's
 * 15 s, a remake's 30 s) or its own end (a new START, the service's stop) only stops its WAIT — a refresh Dion has answered
 * is always written, so the spent refresh token is never sent again, and a room made late is the account's next start's.
 */
internal object DionSession {
    private val lock = Mutex()
    private val work = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** [block] under the one lock, in the session's own scope: cancelling the caller never cancels it. */
    private suspend fun <T> detached(block: suspend () -> T): T = work.async { lock.withLock { block() } }.await()

    /** The transport (a test's fake in its place). */
    @Volatile
    var transport: DionApi.Transport = DionApi.http

    /** Where its «Логи» lines go (a test's list in its place): key, line, whether it is an error. */
    @Volatile
    var log: (String, String, Boolean) -> Unit = { key, line, error -> TunnelManager.updateLog(key, line, 30, error) }

    /** The clock, unix s (a test's in its place). */
    @Volatile
    var now: () -> Long = { System.currentTimeMillis() / 1000 }

    /** A room the start needs, made before the core starts (VK's mint's bound, §20.4). */
    const val START_MS = 15_000L

    /** The recovery's remake, whole: under the core's 60 s start guard (§20.4, §22 Round 4). */
    const val REMAKE_MS = 30_000L

    private const val REFRESH_UNDER_S = 3_600L
    private const val KEEP_ALIVE_UNDER_S = 7 * 24 * 3_600L

    /**
     * A moved session's access token has at least this left when it is sent: a server refreshes one with under an hour (dion_server.rs
     * `give`), and with no answer the phone could not know whether its refresh token was spent. An hour more is for the
     * two clocks and for a swgPanel's relay.
     */
    private const val MOVE_UNDER_S = 2 * 3_600L

    private fun nowS(): Long = now()

    /** What a sign-in became: the account's key and its room's link ("" when none could be made yet). */
    sealed class SignIn {
        data class Done(val key: String, val room: String) : SignIn()
        data class Failed(val why: String) : SignIn()
    }

    /**
     * A sign-in's two cookies (the phone's own, A1): `whoami` (the account, its email), the entry written and selected, then
     * its room made with the fresh access token (60 h: no refresh) — a room that cannot be made now is made at the next
     * start that uses Dion.
     */
    suspend fun signIn(store: DionKeep, access: String, refresh: String): SignIn = detached sign@{
        val who = runCatching { DionApi.who(transport.send(DionApi.whoami(access))) }.getOrElse { DionApi.Who.Failed(it.message ?: "нет ответа") }
        val email = when (who) {
            is DionApi.Who.Account -> who.email
            is DionApi.Who.Lost -> return@sign SignIn.Failed(who.why)
            // no answer from whoami: the session is taken all the same, the list names it «Аккаунт N» alone
            is DionApi.Who.Failed -> ""
        }
        val key = DionApi.userId(access) ?: ("d" + VkAccounts.tokenKey(refresh).removePrefix("t"))
        store.saveDionAccount(key, access, refresh, DionApi.expiry(refresh) ?: 0L, email)
        val room = store.dionRoomOf(key).ifEmpty { makeRoomLocked(store, key) }
        SignIn.Done(key, room.takeIf(DionApi::slugOk)?.let(DionApi::link).orEmpty())
    }

    /** The selected account's room for a start that uses Dion: kept, or made now within [START_MS]. "" for none. */
    suspend fun roomForStart(store: DionKeep): String {
        val key = store.dionSelectedAccount() ?: return ""
        store.dionRoomOf(key).takeIf(DionApi::slugOk)?.let { return DionApi.link(it) }
        val made = withTimeoutOrNull(START_MS) { detached { store.dionRoomOf(key).ifEmpty { makeRoomLocked(store, key) } } }.orEmpty()
        return made.takeIf(DionApi::slugOk)?.let(DionApi::link).orEmpty()
    }

    /**
     * The own room [deadLink] died (the core's CALL_UNAVAILABLE, §20.4): it is struck from the account that held it — the
     * selected one when none did — and a new room is made within [REMAKE_MS]. The new room's link, or "" (VK alone).
     */
    suspend fun remake(store: DionKeep, deadLink: String): String {
        val slug = CallLinks.dionSlug(deadLink).orEmpty()
        val key = store.dionRoomGone(slug) ?: store.dionSelectedAccount() ?: return ""
        // an account that holds another room already (the dead one was a deleted account's) runs on it: none is made
        val made = withTimeoutOrNull(REMAKE_MS) {
            detached { store.dionRoomOf(key).takeIf { it.isNotEmpty() && it != slug } ?: makeRoomLocked(store, key) }
        }.orEmpty()
        return made.takeIf(DionApi::slugOk)?.let(DionApi::link).orEmpty()
    }

    /** The own room [deadLink] died again in a run that remade it once (§20.4): struck from its account, none made now. */
    suspend fun roomDied(store: DionKeep, deadLink: String) {
        CallLinks.dionSlug(deadLink)?.let { slug -> detached { store.dionRoomGone(slug) } }
    }

    /** The keep-alive (A4 b), after a tunnel start: the selected account's refresh token with under 7 days left is renewed. */
    suspend fun keepAlive(store: DionKeep) {
        val key = store.dionSelectedAccount() ?: return
        detached {
            val ends = store.dionEntry(key)?.takeIf { it.session }?.sessionEnds ?: return@detached
            if (ends != 0L && ends - nowS() < KEEP_ALIVE_UNDER_S) refreshLocked(store, key)
        }
    }

    /** What «Перенести» became. */
    enum class Moved {
        /** The server took it; the account left the phone. */
        Done,

        /** The server did not take it, or did not say: the account stays. */
        Kept,

        /** Dion did not answer the refresh before the move: nothing was sent, the account stays. */
        NoAnswer,

        /** The sign-in has ended: there is no session to move. */
        Ended,
    }

    /**
     * «Перенести» (csqtt 2.6.1 item 4): the session of [key] is handed to [give] (its two cookies; true: the server took
     * it) and leaves the phone after that yes only. Whole under the one lock: the refresh token is spent once, so no
     * keep-alive and no room being made may send it while it is on its way.
     */
    suspend fun move(store: DionKeep, key: String, give: suspend (String) -> Boolean): Moved = detached move@{
        val held = store.dionTokens(key) ?: return@move Moved.Ended
        if ((DionApi.expiry(held.access) ?: 0L) - nowS() < MOVE_UNDER_S && refreshLocked(store, key) == null) {
            return@move if (store.dionTokens(key) == null) Moved.Ended else Moved.NoAnswer
        }
        val tokens = store.dionTokens(key) ?: return@move Moved.Ended
        val cookies = ServerDionAccount.cookiesOf(tokens.access, tokens.refresh) ?: return@move Moved.Ended
        if (!give(cookies)) return@move Moved.Kept
        store.removeDionAccount(key)
        Moved.Done
    }

    /** What asking Dion for a room became. */
    sealed class Room {
        data class Made(val slug: String) : Room() {
            override fun toString(): String = "Made"
        }

        /** No answer: a room asked for may be there, and is not asked for again. */
        data object NoAnswer : Room()

        /** Dion answered with no room. */
        data object Refused : Room()

        /** No session to ask with: none held, or Dion refused it. */
        data object Lost : Room()
    }

    /**
     * «Создать ссылку» on the Dion tab (card p3-create-links): one more room in the selected account, for the link the user
     * keeps. The account's own room («Свой звонок») stays what it is, and is never this one.
     */
    suspend fun extraRoom(store: DionKeep): Room = detached { store.dionSelectedAccount()?.let { newRoomLocked(store, it) } ?: Room.Lost }

    /** [key]'s own room («Свой звонок»), made and kept as its room. The slug, or "". */
    private suspend fun makeRoomLocked(store: DionKeep, key: String): String {
        val slug = (newRoomLocked(store, key) as? Room.Made)?.slug ?: return ""
        store.dionRoomMade(key, slug)
        log("dion_room_made", "[DION] Комната Dion создана", false)
        return slug
    }

    /** A new room with [key]'s access token (refreshed first when it has under an hour): a slug, then the room, each asked for once. */
    private suspend fun newRoomLocked(store: DionKeep, key: String): Room {
        val tokens = store.dionTokens(key) ?: return Room.Lost
        val access = if ((DionApi.expiry(tokens.access) ?: 0L) - nowS() < REFRESH_UNDER_S) {
            refreshLocked(store, key) ?: return if (store.dionTokens(key) == null) Room.Lost else Room.NoAnswer
        } else {
            tokens.access
        }
        val slugAnswer = runCatching { transport.send(DionApi.slugGenerate(access)) }.getOrNull() ?: return Room.NoAnswer
        if (DionApi.lost(slugAnswer)) {
            strike(store, key, tokens.sealedRefresh)
            return Room.Lost
        }
        val slug = DionApi.slugOf(slugAnswer) ?: return Room.Refused
        val made = runCatching { transport.send(DionApi.roomCreate(slug, access)) }.getOrNull() ?: return Room.NoAnswer
        if (DionApi.lost(made)) {
            strike(store, key, tokens.sealedRefresh)
            return Room.Lost
        }
        return if (DionApi.created(made, slug)) Room.Made(slug) else Room.Refused
    }

    /** One refresh of [key]: the new access token once the rotated pair is written; null otherwise. */
    private suspend fun refreshLocked(store: DionKeep, key: String): String? {
        val tokens = store.dionTokens(key) ?: return null
        val answer = runCatching { transport.send(DionApi.refresh(tokens.access, tokens.refresh)) }.getOrNull() ?: return null
        return when (val refreshed = DionApi.refreshed(answer)) {
            is DionApi.Refreshed.Ok -> {
                val refresh = refreshed.refresh ?: tokens.refresh
                if (!store.dionRotated(key, tokens.sealedRefresh, refreshed.access, refresh, DionApi.expiry(refresh) ?: 0L)) return null
                log("dion_refreshed", "[DION] Вход Dion обновлён", false)
                refreshed.access
            }
            is DionApi.Refreshed.Lost -> {
                strike(store, key, tokens.sealedRefresh)
                null
            }
            is DionApi.Refreshed.Failed -> null
        }
    }

    private suspend fun strike(store: DionKeep, key: String, sealedRefresh: String) {
        store.dionStrike(key, sealedRefresh)
        log("dion_lost", "[DION] Вход Dion закончился — войдите в Dion снова", true)
    }
}

/** The Dion sign-in page's line in «Логи» (card p3-phone-fixes): a page that could not be shown, and why. */
internal object DionPageLog {
    fun failed(cause: String, webView: String) =
        TunnelManager.updateLog("dion_page", "[DION] Страница входа не открылась: $cause · WebView $webView", 30, true)
}

package com.csqtt.client

import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Card p3-dion-account (plan CALL-PROVIDERS §20, D43–D48): the phone's own Dion account — the four requests the app sends
 * (held to the Rust copy by the same literals), the answers' readers, the list of accounts, the session's one-at-a-time
 * refresh with its compare-and-set, the room made and made again; «Свой звонок»'s providers ([ownCall]); whose account each
 * «Туннель» row names (D47); and what an own call with the phone's room gives its core.
 */
class DionAccountTest {
    // ------------------------------------------------------------ the requests (shared/dion.rs the_phones_account_calls_are_these_literal_requests)

    @Test
    fun `the four account calls are the Rust copy's literal requests`() {
        assertEquals(
            DionApi.Call(false, "https://api.dion.vc/platform/v1/auth/refresh/web", null, null, "vc-access-token=A1; vc-authentication-token=A1; vc-refresh-token=R1"),
            DionApi.refresh("A1", "R1"),
        )
        assertEquals(DionApi.Call(true, "https://api.dion.vc/platform/v1/whoami", null, "A1", null), DionApi.whoami("A1"))
        assertEquals(DionApi.Call(true, "https://api.dion.vc/conference/v1/events/slug/generate", null, "A1", null), DionApi.slugGenerate("A1"))
        assertEquals(
            DionApi.Call(
                false, "https://api.dion.vc/conference/v1/events",
                """{"event_params":["guest_access"],"is_impersonal_slug":true,"is_on_cloud":true,"slug":"abc-def-ghi"}""", "A1", null,
            ),
            DionApi.roomCreate("abc-def-ghi", "A1"),
        )
        assertEquals(
            listOf("d-platform: web", "d-browser-type: Chrome", "d-browser-version: 131.0.0.0", "d-device-type: desktop", "d-os: Mac OS", "d-os-version: 10.15.7"),
            DionApi.BROWSER.map { (name, value) -> "$name: $value" },
        )
    }

    @Test
    fun `the headers are the measured probe's, the token and the cookies only where the call carries them`() {
        val names = { call: DionApi.Call -> DionApi.headers(call, "id-1").map { it.first } }
        val get = DionApi.headers(DionApi.slugGenerate("A1"), "id-1").toMap()
        assertEquals("Bearer A1", get["Authorization"])
        assertEquals("https://dion.vc", get["Origin"])
        assertTrue(get["User-Agent"]!!.contains("Macintosh") && get["User-Agent"]!!.contains("Chrome/131.0.0.0"))
        assertFalse("a GET has no body", "Content-Type" in names(DionApi.slugGenerate("A1")))
        assertTrue("Content-Type" in names(DionApi.roomCreate("abc-def-ghi", "A1")))
        val refresh = DionApi.headers(DionApi.refresh("A1", "R1"), "id-1").toMap()
        assertEquals("vc-access-token=A1; vc-authentication-token=A1; vc-refresh-token=R1", refresh["Cookie"])
        assertNull("the refresh carries no bearer", refresh["Authorization"])
        val order = names(DionApi.whoami("A1"))
        assertTrue("the request id before the browser's lines, as the Rust copy", order.indexOf("x-request-id") < order.indexOf("d-platform"))
        // the Rust copy's Display of a call never prints a token
        assertFalse(DionApi.refresh("A1", "R1").toString().contains("R1"))
    }

    @Test
    fun `a sign-in's page gives the access token under its new name or its old one`() {
        // D-M7 (2026-12-12): Dion's page set vc-authentication-token and vc-refresh-token — no vc-access-token
        assertEquals("A.b.c", ServerDionAccount.accessOf("dion-web-theme-mode=dark; vc-authentication-token=A.b.c; vc-refresh-token=R.s.t"))
        assertEquals("A.b.c", ServerDionAccount.accessOf("vc-access-token=A.b.c; vc-refresh-token=R.s.t"))
        assertNull(ServerDionAccount.accessOf("vc-refresh-token=R.s.t"))
        assertNull(ServerDionAccount.accessOf(null))
    }

    // ------------------------------------------------------------ the answers

    @Test
    fun `a refresh takes the rotated token from its cookie first, and 401 is the session lost`() {
        val ok = DionApi.refreshed(DionApi.Answer(200, """{"access_token":"A2","refresh_token":"Rbody"}""", listOf("vc-refresh-token=R2; Path=/; HttpOnly")))
        assertEquals(DionApi.Refreshed.Ok("A2", "R2"), ok)
        assertEquals(DionApi.Refreshed.Ok("A2", "Rbody"), DionApi.refreshed(DionApi.Answer(200, """{"access_token":"A2","refresh_token":"Rbody"}""")))
        assertEquals(DionApi.Refreshed.Ok("A2", null), DionApi.refreshed(DionApi.Answer(200, """{"access_token":"A2"}""")))
        assertTrue(DionApi.refreshed(DionApi.Answer(401, "")) is DionApi.Refreshed.Lost)
        assertTrue(DionApi.refreshed(DionApi.Answer(403, "{}")) is DionApi.Refreshed.Lost)
        assertTrue("may pass: nothing changes", DionApi.refreshed(DionApi.Answer(502, "")) is DionApi.Refreshed.Failed)
        assertTrue(DionApi.refreshed(DionApi.Answer(200, "{}")) is DionApi.Refreshed.Failed)
    }

    @Test
    fun `whoami names an account and its email, a guest is the session lost`() {
        assertEquals(
            DionApi.Who.Account("anna@example.ru"),
            DionApi.who(DionApi.Answer(200, """{"is_authorized":true,"is_guest":false,"profile":{"email":"anna@example.ru"}}""")),
        )
        assertEquals(DionApi.Who.Account(""), DionApi.who(DionApi.Answer(200, """{"is_authorized":true,"is_guest":false}""")))
        assertTrue(DionApi.who(DionApi.Answer(200, """{"is_authorized":true,"is_guest":true}""")) is DionApi.Who.Lost)
        assertTrue(DionApi.who(DionApi.Answer(401, "")) is DionApi.Who.Lost)
        assertTrue(DionApi.who(DionApi.Answer(500, "")) is DionApi.Who.Failed)
        assertEquals("abc-def-ghi", DionApi.slugOf(DionApi.Answer(200, """{"slug":"abc-def-ghi"}""")))
        assertNull(DionApi.slugOf(DionApi.Answer(200, """{"slug":"a b"}""")))
        assertTrue(DionApi.created(DionApi.Answer(201, """{"slug":"abc-def-ghi","status":"active"}"""), "abc-def-ghi"))
        assertFalse(DionApi.created(DionApi.Answer(201, """{"slug":"other-one"}"""), "abc-def-ghi"))
    }

    @Test
    fun `a JWT says its end and its account, never anything printed`() {
        val access = jwt(JSONObject().put("exp", 2_000_000_000L).put("user_id", "u-42").put("sid", "s"))
        assertEquals(2_000_000_000L, DionApi.expiry(access))
        assertEquals("u-42", DionApi.userId(access))
        assertNull(DionApi.expiry("not.a.jwt"))
        assertNull(DionApi.userId("x"))
    }

    // ------------------------------------------------------------ the list

    @Test
    fun `the list keeps a room across a new sign-in, writes a rotation only over the token it was sent with, and strikes a refused session`() {
        var list = DionAccounts.put("", "u1", "encA", "encR", 2_000_000_000L, "anna@example.ru")
        list = DionAccounts.roomMade(list, "u1", "room-one")
        list = DionAccounts.put(list, "u1", "encA2", "encR2", 2_000_000_000L, "anna@example.ru")
        val entry = DionAccounts.entries(list).single()
        assertEquals("the same account keeps its room (D46)", "room-one", entry.room)
        assertTrue(entry.session && entry.signedIn(1_900_000_000L) && !entry.signedIn(2_100_000_000L))
        assertNull("sent with another refresh token: dropped", DionAccounts.rotated(list, "u1", "encR", "a", "r", 1L))
        val rotated = DionAccounts.rotated(list, "u1", "encR2", "encA3", "encR3", 2_000_000_100L)!!
        assertEquals(DionAccounts.Sealed("encA3", "encR3"), DionAccounts.sealed(rotated, "u1"))
        assertEquals("a strike of another session is no strike", rotated, DionAccounts.struck(rotated, "u1", "encR2"))
        val struck = DionAccounts.struck(rotated, "u1", "encR3")
        val gone = DionAccounts.entries(struck).single()
        assertTrue("the room stays: a room with no session IS «вход закончился»", !gone.session && gone.room == "room-one" && gone.usable(0))
        assertNull(DionAccounts.sealed(struck, "u1"))
        assertEquals("u1", DionAccounts.holding(struck, "room-one"))
        val dead = DionAccounts.roomGone(struck, "room-one")
        assertFalse("neither a room nor a session: nothing to serve with", DionAccounts.entries(dead).single().usable(0))
        assertEquals(emptyList<String>(), DionAccounts.ids(DionAccounts.remove(dead, "u1")))
    }

    // ------------------------------------------------------------ the session

    private class FakeKeep : DionKeep {
        var json = ""
        var selected: String? = null
        /** A sign-in that lands between a refresh's read and its write (the compare-and-set's case). */
        var beforeRotate: (() -> Unit)? = null

        override suspend fun dionSelectedAccount() = selected?.takeIf { it in DionAccounts.ids(json) }
        override suspend fun dionEntry(key: String) = DionAccounts.entries(json).firstOrNull { it.key == key }
        override suspend fun dionTokens(key: String): DionTokens? {
            val sealed = DionAccounts.sealed(json, key) ?: return null
            return DionTokens(sealed.access.removePrefix("enc:"), sealed.refresh.removePrefix("enc:"), sealed.refresh)
        }
        override suspend fun saveDionAccount(key: String, access: String, refresh: String, refreshEnds: Long, email: String) {
            json = DionAccounts.put(json, key, "enc:$access", "enc:$refresh", refreshEnds, email)
            selected = key
        }
        override suspend fun dionRotated(key: String, sealedRefresh: String, access: String, refresh: String, refreshEnds: Long): Boolean {
            beforeRotate?.invoke()
            return DionAccounts.rotated(json, key, sealedRefresh, "enc:$access", "enc:$refresh", refreshEnds)?.also { json = it } != null
        }
        override suspend fun dionStrike(key: String, sealedRefresh: String) {
            json = DionAccounts.struck(json, key, sealedRefresh)
        }
        override suspend fun dionRoomMade(key: String, slug: String) {
            json = DionAccounts.roomMade(json, key, slug)
        }
        override suspend fun dionRoomGone(slug: String): String? = DionAccounts.holding(json, slug).also { json = DionAccounts.roomGone(json, slug) }
        override suspend fun removeDionAccount(key: String) {
            json = DionAccounts.remove(json, key)
        }
    }

    /** Dion as a fake: each path answered from a queue, else as a healthy Dion; every call recorded. */
    private class FakeDion : DionApi.Transport {
        val sent = mutableListOf<DionApi.Call>()
        val queued = mutableMapOf<String, ArrayDeque<DionApi.Answer>>()
        var slugs = 0
        fun answer(path: String, answer: DionApi.Answer) = queued.getOrPut(path) { ArrayDeque() }.addLast(answer)
        fun paths() = sent.map { it.url.removePrefix(DionApi.API) }
        override suspend fun send(call: DionApi.Call): DionApi.Answer {
            sent += call
            val path = call.url.removePrefix(DionApi.API)
            queued[path]?.removeFirstOrNull()?.let { return it }
            return when (path) {
                "/platform/v1/whoami" -> DionApi.Answer(200, """{"is_authorized":true,"is_guest":false,"profile":{"email":"anna@example.ru"}}""")
                "/conference/v1/events/slug/generate" -> DionApi.Answer(200, """{"slug":"new-room-${++slugs}"}""")
                "/conference/v1/events" -> DionApi.Answer(201, JSONObject().put("slug", JSONObject(call.body!!).getString("slug")).toString())
                "/platform/v1/auth/refresh/web" -> DionApi.Answer(200, """{"access_token":"${jwt(JSONObject().put("exp", NOW + 60 * 3600).put("user_id", "u1"))}"}""",
                    listOf("vc-refresh-token=${jwt(JSONObject().put("exp", NOW + 30 * 86400).put("refresh_id", "r2"))}; Path=/"))
                else -> error("no answer for $path")
            }
        }
    }

    private val dion = FakeDion()
    private val lines = mutableListOf<String>()

    @Before
    fun fakes() {
        DionSession.transport = dion
        DionSession.log = { _, line, _ -> lines += line }
        DionSession.now = { NOW }
    }

    @After
    fun real() {
        DionSession.transport = DionApi.http
        DionSession.log = { key, line, error -> TunnelManager.updateLog(key, line, 30, error) }
        DionSession.now = { System.currentTimeMillis() / 1000 }
    }

    private fun access(hours: Long, user: String = "u1") = jwt(JSONObject().put("exp", NOW + hours * 3600).put("user_id", user))
    private fun refresh(days: Long) = jwt(JSONObject().put("exp", NOW + days * 86400).put("refresh_id", "r"))

    @Test
    fun `a sign-in names the account, selects it and makes its one room with the fresh token`() = runBlocking {
        val keep = FakeKeep()
        val done = DionSession.signIn(keep, access(60), refresh(30))
        assertEquals(DionSession.SignIn.Done("u1", "https://dion.vc/event/new-room-1"), done)
        assertEquals(listOf("/platform/v1/whoami", "/conference/v1/events/slug/generate", "/conference/v1/events"), dion.paths())
        val entry = keep.dionEntry("u1")!!
        assertEquals("anna@example.ru" to "new-room-1", entry.email to entry.room)
        assertEquals("u1", keep.dionSelectedAccount())
        assertEquals(listOf("[DION] Комната Dion создана"), lines)
        // the same account again: its room kept, none made
        dion.sent.clear()
        assertEquals(DionSession.SignIn.Done("u1", "https://dion.vc/event/new-room-1"), DionSession.signIn(keep, access(60), refresh(30)))
        assertEquals(listOf("/platform/v1/whoami"), dion.paths())
        // whoami refusing: nothing kept
        val refused = FakeKeep()
        dion.answer("/platform/v1/whoami", DionApi.Answer(401, ""))
        assertTrue(DionSession.signIn(refused, access(60, "u2"), refresh(30)) is DionSession.SignIn.Failed)
        assertNull(refused.dionSelectedAccount())
    }

    @Test
    fun `a start takes the kept room with no request, and makes one only with a token refreshed first when it has under an hour`() = runBlocking {
        val keep = FakeKeep()
        keep.saveDionAccount("u1", access(60), refresh(30), NOW + 30 * 86400, "")
        keep.dionRoomMade("u1", "kept-room")
        assertEquals("https://dion.vc/event/kept-room", DionSession.roomForStart(keep))
        assertTrue("a kept room asks nothing", dion.sent.isEmpty())
        // no room, an access token with 30 minutes left: the refresh first, its rotated pair written, the room on the NEW token
        val fresh = FakeKeep()
        fresh.saveDionAccount("u1", jwt(JSONObject().put("exp", NOW + 1800).put("user_id", "u1")), refresh(30), NOW + 30 * 86400, "")
        val room = DionSession.roomForStart(fresh)
        assertEquals("https://dion.vc/event/new-room-1", room)
        assertEquals(listOf("/platform/v1/auth/refresh/web", "/conference/v1/events/slug/generate", "/conference/v1/events"), dion.paths())
        val rotated = fresh.dionTokens("u1")!!
        assertEquals("the slug is asked with the refreshed token", rotated.access, dion.sent[1].bearer)
        assertTrue("[DION] Вход Dion обновлён" in lines)
    }

    @Test
    fun `a rotation is dropped when a sign-in came between, and a refused session strikes the tokens and keeps the room`() = runBlocking {
        val keep = FakeKeep()
        keep.saveDionAccount("u1", jwt(JSONObject().put("exp", NOW + 60).put("user_id", "u1")), refresh(30), NOW + 30 * 86400, "")
        keep.beforeRotate = { keep.json = DionAccounts.put(keep.json, "u1", "enc:signed-again", "enc:signed-again-r", 1L, "") }
        assertEquals("", DionSession.roomForStart(keep))
        assertEquals("nothing more is sent with a session that lost", listOf("/platform/v1/auth/refresh/web"), dion.paths())
        assertEquals("the sign-in's pair stands", "signed-again-r", keep.dionTokens("u1")!!.refresh)
        // 401 on the refresh: the tokens struck (the list's test holds that a room stays)
        val lost = FakeKeep()
        lost.saveDionAccount("u1", jwt(JSONObject().put("exp", NOW + 60).put("user_id", "u1")), refresh(30), NOW + 30 * 86400, "")
        dion.answer("/platform/v1/auth/refresh/web", DionApi.Answer(401, ""))
        assertEquals("", DionSession.roomForStart(lost))
        assertNull(lost.dionTokens("u1"))
        assertTrue("[DION] Вход Dion закончился — войдите в Dion снова" in lines)
        // 401 on the slug: struck too
        val slugLost = FakeKeep()
        slugLost.saveDionAccount("u1", access(60), refresh(30), NOW + 30 * 86400, "")
        dion.answer("/conference/v1/events/slug/generate", DionApi.Answer(403, "{}"))
        assertEquals("", DionSession.roomForStart(slugLost))
        assertNull(slugLost.dionTokens("u1"))
    }

    @Test
    fun `the keep-alive renews only a sign-in with under 7 days left`() = runBlocking {
        val keep = FakeKeep()
        keep.saveDionAccount("u1", access(60), refresh(10), NOW + 10 * 86400, "")
        DionSession.keepAlive(keep)
        assertTrue("10 days left: nothing", dion.sent.isEmpty())
        keep.saveDionAccount("u1", access(60), refresh(6), NOW + 6 * 86400, "")
        DionSession.keepAlive(keep)
        assertEquals(listOf("/platform/v1/auth/refresh/web"), dion.paths())
        assertTrue("renewed to 30 days", keep.dionEntry("u1")!!.sessionEnds >= NOW + 29 * 86400)
    }

    @Test
    fun `a dead own room is struck from its account and made again, and an account with another room keeps it`() = runBlocking {
        val keep = FakeKeep()
        keep.saveDionAccount("u1", access(60), refresh(30), NOW + 30 * 86400, "")
        keep.dionRoomMade("u1", "dead-room")
        assertEquals("https://dion.vc/event/new-room-1", DionSession.remake(keep, "https://dion.vc/event/dead-room"))
        assertEquals("new-room-1", keep.dionRoomOf("u1"))
        // the dead room was a deleted account's: the selected account runs on its own room, nothing made
        dion.sent.clear()
        assertEquals("https://dion.vc/event/new-room-1", DionSession.remake(keep, "https://dion.vc/event/someone-elses"))
        assertTrue(dion.sent.isEmpty())
        // no session and the room dead: no room — VK alone
        val lapsed = FakeKeep()
        lapsed.saveDionAccount("u1", access(60), refresh(30), NOW + 30 * 86400, "")
        lapsed.dionRoomMade("u1", "dead-room")
        lapsed.dionStrike("u1", lapsed.dionTokens("u1")!!.sealedRefresh)
        assertEquals("", DionSession.remake(lapsed, "https://dion.vc/event/dead-room"))
    }

    @Test
    fun `a refresh whose caller is cancelled still writes the pair Dion rotated, and the spent token is never sent again`() = runBlocking {
        // the review's F1: a start's 15 s, a remake's 30 s, a new START or the service's stop end only the WAIT
        val asked = kotlinx.coroutines.CompletableDeferred<Unit>()
        val answer = kotlinx.coroutines.CompletableDeferred<Unit>()
        val slow = DionApi.Transport { call ->
            if (call.url.endsWith("/auth/refresh/web")) {
                asked.complete(Unit)
                answer.await()
            }
            dion.send(call)
        }
        DionSession.transport = slow
        val keep = FakeKeep()
        keep.saveDionAccount("u1", jwt(JSONObject().put("exp", NOW + 60).put("user_id", "u1")), refresh(30), NOW + 30 * 86400, "")
        val spent = keep.dionTokens("u1")!!.refresh
        val caller = launch(kotlinx.coroutines.Dispatchers.Default) { DionSession.roomForStart(keep) }
        try {
            kotlinx.coroutines.withTimeout(5_000) { asked.await() }
            caller.cancel()
            caller.join()
        } finally {
            // Dion answers after the caller is gone (and the session's lock is never left held for the next test)
            answer.complete(Unit)
        }
        kotlinx.coroutines.withTimeout(5_000) { while (keep.dionTokens("u1")!!.refresh == spent) kotlinx.coroutines.delay(10) }
        // the job's last act is its «Логи» line, after the room: waited for, so no line of it lands in the next test (the verify)
        kotlinx.coroutines.withTimeout(5_000) { while ("[DION] Комната Dion создана" !in lines) kotlinx.coroutines.delay(10) }
        assertEquals("the room was made too, for the next start", "new-room-1", keep.dionRoomOf("u1"))
        // the next start takes the kept room: nothing more is sent, the spent token never
        dion.sent.clear()
        assertEquals("https://dion.vc/event/new-room-1", DionSession.roomForStart(keep))
        assertTrue(dion.sent.isEmpty())
    }

    // ------------------------------------------------------------ «Перенести» to the server (csqtt 2.6.1 item 4)

    @Test
    fun `a moved account's two cookies go to the server, and it leaves the phone only after the server's yes`() = runBlocking {
        val keep = FakeKeep()
        val (access, refresh) = access(60) to refresh(30)
        keep.saveDionAccount("u1", access, refresh, NOW + 30 * 86400, "")
        val given = mutableListOf<String>()
        assertEquals(DionSession.Moved.Kept, DionSession.move(keep, "u1") { given += it; false })
        assertEquals("the server did not take it: the account stays, its session unspent", refresh, keep.dionTokens("u1")!!.refresh)
        assertEquals(DionSession.Moved.Done, DionSession.move(keep, "u1") { given += it; assertTrue("still held while it is on its way", keep.dionTokens("u1") != null); true })
        assertEquals(List(2) { "vc-access-token=$access; vc-refresh-token=$refresh" }, given)
        assertNull(keep.dionEntry("u1"))
        assertTrue("60 h left: Dion is asked nothing", dion.sent.isEmpty())
    }

    @Test
    fun `a session with under two hours is refreshed before the move, so the server never spends the phone's refresh token`() = runBlocking {
        val soon = { FakeKeep().also { runBlocking { it.saveDionAccount("u1", jwt(JSONObject().put("exp", NOW + 7100).put("user_id", "u1")), refresh(30), NOW + 30 * 86400, "") } } }
        val keep = soon()
        val spent = keep.dionTokens("u1")!!.refresh
        var given = ""
        assertEquals(DionSession.Moved.Kept, DionSession.move(keep, "u1") { given = it; false })
        assertEquals(listOf("/platform/v1/auth/refresh/web"), dion.paths())
        val rotated = keep.dionTokens("u1")!!
        assertTrue("the rotated pair is kept and sent", rotated.refresh != spent && given == "vc-access-token=${rotated.access}; vc-refresh-token=${rotated.refresh}")
        // Dion gives no refresh: nothing is sent, the account stays
        val silent = soon()
        dion.answer("/platform/v1/auth/refresh/web", DionApi.Answer(502, ""))
        assertEquals(DionSession.Moved.NoAnswer, DionSession.move(silent, "u1") { error("nothing to send") })
        assertEquals(spent, silent.dionTokens("u1")!!.refresh)
        // Dion refuses it: the sign-in has ended, and an ended one is not sent either
        val lost = soon()
        dion.answer("/platform/v1/auth/refresh/web", DionApi.Answer(401, ""))
        repeat(2) { assertEquals(DionSession.Moved.Ended, DionSession.move(lost, "u1") { error("nothing to send") }) }
        assertTrue("it stays in the list, its session struck", !lost.dionEntry("u1")!!.session)
    }

    @Test
    fun `a keep-alive waits for a move on its way and finds the account gone`() = runBlocking {
        val keep = FakeKeep()
        keep.saveDionAccount("u1", access(60), refresh(6), NOW + 6 * 86400, "")
        val sent = kotlinx.coroutines.CompletableDeferred<Unit>()
        val yes = kotlinx.coroutines.CompletableDeferred<Unit>()
        val move = launch(kotlinx.coroutines.Dispatchers.Default) { DionSession.move(keep, "u1") { sent.complete(Unit); yes.await(); true } }
        kotlinx.coroutines.withTimeout(5_000) { sent.await() }
        val renew = launch(kotlinx.coroutines.Dispatchers.Default) { DionSession.keepAlive(keep) }
        kotlinx.coroutines.delay(200)
        val during = dion.paths()
        yes.complete(Unit)
        kotlinx.coroutines.withTimeout(5_000) { move.join(); renew.join() }
        assertEquals("nothing refreshed while the session was on its way", emptyList<String>(), during)
        assertEquals("nor after it: the account is the server's", emptyList<String>(), dion.paths())
    }

    @Test
    fun `no answer to the give is settled by reading the server again, and what cannot be told is said`() = runBlocking {
        fun ok(state: String) = ServerDionAccount.Result(ServerDionAccount.Outcome.Ok(ServerDionAccount.Status(state)), null)
        val silent = ServerDionAccount.Result(ServerDionAccount.Outcome.Failed("timeout"), null)
        val refused = ServerDionAccount.Result(ServerDionAccount.Outcome.Refused(422, "Вход Dion закончился"), null)
        fun moved(before: ServerDionAccount.Result, given: ServerDionAccount.Result?, after: ServerDionAccount.Result?): Triple<ServerDionAccount.Result, Boolean, Boolean> = runBlocking {
            val reads = ArrayDeque(listOfNotNull(before, after))
            val done = ServerDionAccount.moved({ reads.removeFirst() }, { given ?: error("nothing may be sent") })
            assertTrue("every read expected was made", reads.isEmpty())
            Triple(done.result, done.taken, done.unsure)
        }
        assertEquals("a server that does not answer is sent nothing", Triple(silent, false, false), moved(silent, null, null))
        assertEquals(Triple(ok("ok"), true, false), moved(ok("none"), ok("ok"), null))
        assertEquals(Triple(refused, false, false), moved(ok("none"), refused, null))
        assertEquals("the server has it after all", Triple(ok("ok"), true, false), moved(ok("broken"), silent, ok("ok")))
        assertEquals("it does not", Triple(silent, false, false), moved(ok("none"), silent, ok("none")))
        assertEquals("nobody says", Triple(silent, false, true), moved(ok("none"), silent, silent))
        assertEquals("one that worked before may be the old one", Triple(silent, false, true), moved(ok("ok"), silent, ok("ok")))
    }

    @Test
    fun `a room for a link is one more room, never the account's own, and says why there is none`() = runBlocking {
        val keep = FakeKeep()
        assertEquals("no account", DionSession.Room.Lost, DionSession.extraRoom(keep))
        keep.saveDionAccount("u1", access(60), refresh(30), NOW + 30 * 86400, "")
        keep.dionRoomMade("u1", "own-room")
        assertEquals(DionSession.Room.Made("new-room-1"), DionSession.extraRoom(keep))
        assertEquals("the own room stays", "own-room", keep.dionRoomOf("u1"))
        assertEquals(listOf("/conference/v1/events/slug/generate", "/conference/v1/events"), dion.paths())
        // refused: asked for once, the session kept
        dion.sent.clear()
        dion.answer("/conference/v1/events", DionApi.Answer(500, ""))
        assertEquals(DionSession.Room.Refused, DionSession.extraRoom(keep))
        assertEquals("the room is asked for once", 1, dion.paths().count { it == "/conference/v1/events" })
        // no answer to the creation: not asked again
        dion.sent.clear()
        DionSession.transport = DionApi.Transport { call -> if (call.url.endsWith("/events")) { dion.sent += call; error("timeout") } else dion.send(call) }
        assertEquals(DionSession.Room.NoAnswer, DionSession.extraRoom(keep))
        assertEquals(1, dion.paths().count { it == "/conference/v1/events" })
        DionSession.transport = dion
        // the session refused: struck, the own room kept
        dion.answer("/conference/v1/events/slug/generate", DionApi.Answer(401, ""))
        assertEquals(DionSession.Room.Lost, DionSession.extraRoom(keep))
        assertNull(keep.dionTokens("u1"))
        assertEquals("own-room", keep.dionRoomOf("u1"))
    }

    @Test
    fun `a twice-dead room leaves its account`() = runBlocking {
        // the review's F6: no third room in the run, and the next start does not take the dead one again
        val keep = FakeKeep()
        keep.saveDionAccount("u1", access(60), refresh(30), NOW + 30 * 86400, "")
        keep.dionRoomMade("u1", "dead-twice")
        DionSession.roomDied(keep, "https://dion.vc/event/dead-twice")
        assertEquals("", keep.dionRoomOf("u1"))
        assertTrue(dion.sent.isEmpty())
    }

    @Test
    fun `an own call's recovery keeps, remakes or drops the room, and VK alone under «Свой аккаунт» gets its token`() {
        val dead = "https://dion.vc/event/own-room"
        // the room died: made again once, marked; Dion stays the main
        val remade = ownCallRestart(own(), dead, "https://dion.vc/event/new-room")
        assertTrue(remade.roomRemade && remade.vkHashes == "https://dion.vc/event/new-room" && remade.provider == Provider.DION)
        // not made again (or a second death): VK alone, no room, never Dion
        val alone = ownCallRestart(own(), dead, "")
        assertTrue(alone.vkHashes.isEmpty() && alone.provider == Provider.VK && !coreOwnRoom(alone))
        // a VK own call died: the room stays, nothing marked
        assertEquals(own(), ownCallRestart(own(), "deadvkhash", ""))
        // a run with no room: as before the card
        assertEquals("", ownCallRestart(own(hashes = ""), "deadvkhash", "x").vkHashes)
        // the review's F2: «Свой аккаунт» on VK alone enters as the account at once — a run that started on the room held
        // no token, so the restart's is minted; «Авто» asks it later, and a room still in the run defers it
        assertTrue(restartNeedsToken(ownCallRestart(own(identity = "account"), dead, "")))
        assertFalse(restartNeedsToken(ownCallRestart(own(identity = "account"), dead, "https://dion.vc/event/new-room")))
        assertFalse(restartNeedsToken(ownCallRestart(own(identity = "auto"), dead, "")))
        assertFalse(restartNeedsToken(ownCallRestart(own(identity = "account"), dead, "").copy(vkAccessToken = "vk1.a.held")))
    }

    @Test
    fun `VK closing its guests in the middle of an own call that holds the room moves it to Dion, never no answer`() {
        // the review's F4 (§20.7): VK the main, the phone's room the reserve, no VK account to go on with
        assertTrue(ownCallMovesToDion(own(Provider.VK), RunKeeps.GUEST_CLOSED_EVENT))
        assertFalse("rule 2: no answer is the network's", ownCallMovesToDion(own(Provider.VK), "VK_GUEST_UNREACHABLE"))
        assertFalse("Dion was the main: VK was its reserve — both gave nothing", ownCallMovesToDion(own(Provider.DION), RunKeeps.GUEST_CLOSED_EVENT))
        assertFalse("no room: VK's own stop", ownCallMovesToDion(own(Provider.VK, hashes = ""), RunKeeps.GUEST_CLOSED_EVENT))
        assertFalse(ownCallMovesToDion(null, RunKeeps.GUEST_CLOSED_EVENT))
    }

    @Test
    fun `the provider field's line names the reserve, in orange only where the user's pick cannot serve (D48)`() {
        // Dion picked and usable: «Запасной: VK», grey
        assertEquals(OwnLine(Provider.VK, warn = false), ownProviderLine(Provider.DION, VkIdentity.Auto, vkSelected = false, dionUsable = true))
        // Dion picked, no usable Dion account, or «Без входа»: VK serves it — «Запасной: VK» in orange
        assertEquals(OwnLine(Provider.VK, warn = true), ownProviderLine(Provider.DION, VkIdentity.Auto, vkSelected = false, dionUsable = false))
        assertEquals(OwnLine(Provider.VK, warn = true), ownProviderLine(Provider.DION, VkIdentity.Guest, vkSelected = true, dionUsable = true))
        // VK picked under «Свой аккаунт» with no VK account, Dion usable: Dion serves it — orange
        assertEquals(OwnLine(Provider.DION, warn = true), ownProviderLine(Provider.VK, VkIdentity.Account, vkSelected = false, dionUsable = true))
        // the review's F10: neither can serve — no line (the start says «Войдите в VK»)
        assertEquals(OwnLine(null, warn = false), ownProviderLine(Provider.DION, VkIdentity.Account, vkSelected = false, dionUsable = false))
        // VK picked, no Dion account: no reserve at all
        assertEquals(OwnLine(null, warn = false), ownProviderLine(Provider.VK, VkIdentity.Auto, vkSelected = false, dionUsable = false))
        // the review's F3: the orange choices are the user's own — «Как на сервере» (null) never, whatever the server set
        assertEquals(setOf<String?>(Provider.DION), ownWarnChoices(VkIdentity.Auto, vkSelected = true, dionUsable = false))
        assertEquals(emptySet<String?>(), ownWarnChoices(VkIdentity.Auto, vkSelected = true, dionUsable = true))
        assertFalse(null in ownWarnChoices(VkIdentity.Guest, vkSelected = false, dionUsable = false))
    }

    // ------------------------------------------------------------ «Свой звонок»'s providers and «Туннель»'s rows

    @Test
    fun `an own call's main is the pick when it can, the other its reserve when it can, and one that cannot is skipped`() {
        // Dion picked, the phone's Dion usable: Dion, VK the reserve
        assertEquals(OwnProviders(Provider.DION, Provider.VK), ownCall(Provider.DION, VkIdentity.Auto, vkSelected = false, dionUsable = true))
        // no Dion account, or «Без входа»: VK alone (the field's line is orange, D48)
        assertEquals(OwnProviders(Provider.VK, null), ownCall(Provider.DION, VkIdentity.Auto, vkSelected = true, dionUsable = false))
        assertEquals(OwnProviders(Provider.VK, null), ownCall(Provider.DION, VkIdentity.Guest, vkSelected = true, dionUsable = true))
        // VK picked: Dion the reserve where usable
        assertEquals(OwnProviders(Provider.VK, Provider.DION), ownCall(Provider.VK, VkIdentity.Auto, vkSelected = false, dionUsable = true))
        // «Свой аккаунт» with no VK account: VK cannot — Dion alone; with neither, VK (the start says «Войдите в VK»)
        assertEquals(OwnProviders(Provider.DION, null), ownCall(Provider.VK, VkIdentity.Account, vkSelected = false, dionUsable = true))
        assertEquals(OwnProviders(Provider.DION, null), ownCall(Provider.DION, VkIdentity.Account, vkSelected = false, dionUsable = true))
        assertEquals(OwnProviders(Provider.VK, null), ownCall(Provider.VK, VkIdentity.Account, vkSelected = false, dionUsable = false))
        // what the rules read: the account is required only where VK is the main with no Dion to carry the start
        val dionMain = ownCall(Provider.DION, VkIdentity.Account, vkSelected = true, dionUsable = true).held(true, VkIdentity.Account)
        assertEquals(AccountNeed.Reserve, VkAccess.Around.accountNeed(VkIdentity.Account, dionMain))
        assertFalse(VkAccess.Around.needsAccount(VkIdentity.Account, dionMain))
        val vkMain = ownCall(Provider.VK, VkIdentity.Account, vkSelected = true, dionUsable = true).held(true, VkIdentity.Account)
        assertEquals(AccountNeed.Required, VkAccess.Around.accountNeed(VkIdentity.Account, vkMain))
        assertFalse("Dion carries a start VK's account cannot", VkAccess.Around.needsAccount(VkIdentity.Account, vkMain))
        val vkAlone = ownCall(Provider.VK, VkIdentity.Account, vkSelected = false, dionUsable = false).held(false, VkIdentity.Account)
        assertTrue(VkAccess.Around.needsAccount(VkIdentity.Account, vkAlone))
        // the start blocker reads the same rule: «Свой аккаунт» with no VK account starts on the phone's Dion
        val calls = SourceCalls(emptyList())
        assertTrue(calls.ready(VkAccess.Around, storedToken = false, identity = VkIdentity.Account, provider = Provider.VK, dionUsable = true))
        assertFalse(calls.ready(VkAccess.Around, storedToken = false, identity = VkIdentity.Account, provider = Provider.VK, dionUsable = false))
    }

    @Test
    fun `a row names the account that does its provider's part of the run (D47)`() {
        assertEquals(AccountRows(Whose.Phone, Whose.Phone), accountRows(VkAccess.Around, ownServer = true, dionShown = true))
        assertEquals(AccountRows(Whose.Phone, Whose.None), accountRows(VkAccess.Around, ownServer = true, dionShown = false))
        assertEquals(AccountRows(Whose.Server, Whose.Server), accountRows(VkAccess.Server, ownServer = true, dionShown = true))
        assertEquals("a link's «С сервера»: D7's line alone", AccountRows(Whose.None, Whose.None), accountRows(VkAccess.Server, ownServer = false, dionShown = true))
        assertEquals(AccountRows(Whose.Phone, Whose.Server), accountRows(VkAccess.Hashes, ownServer = true, dionShown = false))
        assertEquals("a link's «По ссылкам» on Dion: no server row", AccountRows(Whose.Phone, Whose.None), accountRows(VkAccess.Hashes, ownServer = false, dionShown = true))
    }

    // ------------------------------------------------------------ what an own call gives its core

    private val room = "https://dion.vc/event/own-room"

    private fun own(provider: String = Provider.DION, identity: String = "auto", hashes: String = room) = TunnelParams(
        peer = "203.0.113.7:56000", vkHashes = hashes, workersPerHash = 20, port = 9000, connectionPassword = "pw-1234567890",
        vkHashMode = CsqttConstants.VkAutoHash.MODE_AUTO_JS, vkAuthMode = CsqttConstants.VkAuth.MODE_AUTO_JS, vkIdentity = identity,
        provider = provider,
    )

    @Test
    fun `an own call with the phone's room tells its core the provider, starts without a token, and moves as a links run does`() {
        assertTrue(coreOwnRoom(own()))
        assertFalse("«Без входа» holds no room (the core's own_room_of)", coreOwnRoom(own(identity = "guest")))
        assertFalse(coreOwnRoom(own(hashes = "")))
        val dion = coreBaseCommand("/native/libclient.so", own(), 20, coreAuthMode(own()))
        assertEquals("dion", dion[dion.indexOf("-provider") + 1])
        assertFalse("VK first is said by nothing", "-provider" in coreBaseCommand("/native/libclient.so", own(Provider.VK), 20, coreAuthMode(own())))
        assertFalse("no room: today's own call", "-provider" in coreBaseCommand("/native/libclient.so", own(hashes = ""), 20, coreAuthMode(own())))
        assertTrue(coreStartsWithoutToken(own(identity = "account")))
        assertEquals(DionAfterVk.Move, dionAfterVk(own(Provider.VK)))
        assertEquals(DionAfterVk.Both, dionAfterVk(own(Provider.DION)))
        assertEquals(DionAfterVk.None, dionAfterVk(own(Provider.VK, hashes = "")))
        assertTrue(coreOnDion(own(), switched = false) && !coreOnDion(own(Provider.VK), switched = false) && coreOnDion(own(Provider.VK), switched = true))
        assertTrue(runStartLine(own(), 20).contains("звонки: свой звонок · провайдер: Dion, запасной VK · авторизация: авто"))
        assertTrue(runStartLine(own(Provider.VK), 20).contains("провайдер: VK, запасной Dion"))
        assertTrue("«Свой аккаунт» with no VK account: Dion alone", runStartLine(own(identity = "account"), 20).contains("провайдер: Dion · авторизация: свой аккаунт"))
        assertFalse(runStartLine(own(hashes = ""), 20).contains("провайдер"))
    }

    companion object {
        const val NOW = 1_900_000_000L

        fun jwt(claims: JSONObject): String {
            val encode = { bytes: ByteArray -> java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(bytes) }
            return encode("""{"alg":"HS256"}""".toByteArray()) + "." + encode(claims.toString().toByteArray()) + ".sig"
        }
    }
}

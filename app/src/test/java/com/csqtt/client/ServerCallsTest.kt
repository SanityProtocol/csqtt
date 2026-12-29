package com.csqtt.client

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Card p3-vk-server-calls («С сервера»; plan VK-ACCOUNT-ENTRY §4c): the logins the phone keeps, the link's `calls=server`,
 * the start that needs no account, D6's fallback and stops, the core's TURN_LOGINS event, the server's account as its
 * panel says it, and one account in one place (Q26).
 */
class ServerCallsTest {
    private fun logins(vararg ends: Long): String = JSONObject()
        .put("v", 1)
        .put("streams", 10 * ends.size)
        .put(
            "groups",
            org.json.JSONArray(ends.map { end ->
                org.json.JSONArray().put(JSONObject().put("u", "u$end").put("p", "c").put("a", org.json.JSONArray().put("turn:1.2.3.4:3478")).put("e", end))
            }),
        ).toString()

    private val encrypt: (String) -> String = { "enc:" + it.reversed() }
    private val decrypt: (String?) -> String? = { it?.removePrefix("enc:")?.reversed() }

    @Test
    fun `the logins are kept by server and password, encrypted, and an ended entry goes at the next write`() {
        val now = 1_000_000L
        val a = logins(now + 3600, now + 7200)
        val stored = ServerLoginsCache.write(null, "203.0.113.5:46000", "pw-1", a, encrypt, now)
        assertFalse("never in clear", stored.contains("u${now + 3600}"))
        assertEquals(a, ServerLoginsCache.read(stored, "203.0.113.5:46000", "pw-1", decrypt))
        assertEquals("another password of the server", "", ServerLoginsCache.read(stored, "203.0.113.5:46000", "pw-2", decrypt))
        assertEquals("another server", "", ServerLoginsCache.read(stored, "203.0.113.6:46000", "pw-1", decrypt))
        // a second server's entry, then time passes the first's last login: the next write drops it
        val two = ServerLoginsCache.write(stored, "198.51.100.7:46000", "pw-9", logins(now + 100_000), encrypt, now)
        val later = ServerLoginsCache.write(two, "198.51.100.7:46000", "pw-9", logins(now + 100_000), encrypt, now + 7201)
        assertEquals("", ServerLoginsCache.read(later, "203.0.113.5:46000", "pw-1", decrypt))
        assertTrue(ServerLoginsCache.read(later, "198.51.100.7:46000", "pw-9", decrypt).isNotEmpty())
        // usable: a login with life left; logins all ended are not kept at all
        assertTrue(ServerLoginsCache.usable(a, now))
        assertFalse(ServerLoginsCache.usable(a, now + 7200))
        assertEquals("", ServerLoginsCache.read(ServerLoginsCache.write(null, "p", "w", logins(now - 1), encrypt, now), "p", "w", decrypt))
        assertEquals("", ServerLoginsCache.read("not json", "p", "w", decrypt))
    }

    @Test
    fun `the owner's word against the DNS way outlives the logins it came with, until the server takes it back`() {
        val now = 1_000_000L
        val closed = JSONObject(logins(now + 3600)).put("no_dns", true).toString()
        val stored = ServerLoginsCache.write(null, "a:1", "pw", closed, encrypt, now)
        val later = ServerLoginsCache.write(stored, "b:1", "pw", logins(now + 900_000), encrypt, now + 7200)
        assertTrue(JSONObject(ServerLoginsCache.read(later, "a:1", "pw", decrypt)).getBoolean("no_dns"))
        assertFalse(ServerLoginsCache.usable(ServerLoginsCache.read(later, "a:1", "pw", decrypt), now + 7200))
        val open = ServerLoginsCache.write(later, "a:1", "pw", logins(now + 8000), encrypt, now + 7200)
        assertEquals("", ServerLoginsCache.read(ServerLoginsCache.write(open, "b:1", "pw", logins(now + 900_000), encrypt, now + 9000), "a:1", "pw", decrypt))
    }

    @Test
    fun `the word on the DNS way said with the settings is kept with no logins, there and back`() {
        val now = 1_000_000L
        fun told(stored: String?, closed: Boolean, at: Long = now, peer: String = "a:1") = ServerLoginsCache.told(stored, peer, "pw", closed, encrypt, decrypt, at)
        fun kept(stored: String?, peer: String = "a:1") = ServerLoginsCache.read(stored, peer, "pw", decrypt)
        fun closed(stored: String?, peer: String = "a:1") = kept(stored, peer).let { it.isNotEmpty() && JSONObject(it).optBoolean("no_dns") }

        assertNull("open and nothing kept: nothing is written", told(null, closed = false))
        val off = told(null, closed = true)!!
        assertTrue(closed(off))
        assertEquals("what the core needs of a set of logins", 1, JSONObject(kept(off)).getInt("v"))
        assertFalse(ServerLoginsCache.usable(kept(off), now))
        assertNull("said again: nothing is written", told(off, closed = true))
        assertFalse("another server starts open", closed(off, "b:1"))
        assertEquals("open again, and nothing else to keep", "", kept(told(off, closed = false)))

        // logins that still run stay, with the word; and they say it themselves, none being open
        val some = ServerLoginsCache.write(null, "a:1", "pw", logins(now + 3600), encrypt, now)
        val both = told(some, closed = true)!!
        assertTrue(closed(both) && ServerLoginsCache.usable(kept(both), now))
        val back = kept(told(both, closed = false))
        assertTrue(ServerLoginsCache.usable(back, now) && !JSONObject(back).has("no_dns"))
        assertFalse(closed(ServerLoginsCache.write(off, "a:1", "pw", logins(now + 3600), encrypt, now)))
        assertEquals("open again after the logins have ended", "", kept(told(both, closed = false, at = now + 3601)))
        val two = told(off, closed = true, peer = "b:1")!!
        assertTrue("one server's word leaves another's", closed(told(two, closed = false), "b:1"))
        assertEquals("a run's own logins, none", "", ServerLoginsCache.withWord("", closed = false))
    }

    @Test
    fun `the settings message is read with the word, both ways, and without it`() {
        fun parse(json: String) = TunnelEventParser.parse("__CSQTT_EVENT__|HASHES|" + JSONObject().put("hashes", json)) as TunnelEventParser.Event.Hashes?
        assertEquals(true, parse("""{"version":1,"hashes":[],"set":{},"no_dns":true}""")!!.noDns)
        assertEquals(false, parse("""{"version":1,"hashes":[],"set":{},"no_dns":false}""")!!.noDns)
        assertNull("a server that says nothing of it changes nothing", parse("""{"version":1,"hashes":[],"set":{}}""")!!.noDns)
        assertNull(parse("""{"version":1,"hashes":[],"set":{},"no_dns":"true"}""")!!.noDns)
        val hash = "H".repeat(20)
        assertEquals("the links are read as before", listOf(hash), ReceivedHashes.parse("""{"version":1,"hashes":["$hash"],"set":{},"no_dns":true}"""))
    }

    @Test
    fun `a link says «С сервера» with calls=server and no panel port`() {
        val link = com.csqtt.client.ui.legacy.utils.formatCsqttLink("203.0.113.5", 46000, "pw-1234567890", calls = "server")
        assertEquals("server", com.csqtt.client.ui.legacy.utils.parseCsqttLink(link)?.calls)
        val own = com.csqtt.client.ui.legacy.utils.formatCsqttLink("203.0.113.5", 46000, "pw-1234567890")
        assertNull(com.csqtt.client.ui.legacy.utils.parseCsqttLink(own)?.calls)
        assertEquals(VkAccess.Server, VkAccess.ofCalls(com.csqtt.client.ui.legacy.utils.parseCsqttLink(link)?.calls))
    }

    @Test
    fun `with no logins D6 goes on as «Свой звонок» on the phone's selected account, else stops saying what to do`() {
        val unreachable = CoreFatal.ServerCalls(ServerCallsWord.UNREACHABLE, "Сервер недоступен из этой сети: звонки VK не получить")
        val own = RunKeeps.serverCallsExit(unreachable, "12345")
        assertTrue(own is ServerCallsExit.OwnCall && own.account == "12345")
        assertEquals(ServerCallsExit.Stop(StopCause.SERVER_UNREACHABLE), RunKeeps.serverCallsExit(unreachable, ""))
        // the server answered without logins: its own words, and what helps
        val noAccount = CoreFatal.ServerCalls("TURN_LOGINS_NO_ACCOUNT", "Аккаунт VK сервера не работает")
        val stop = RunKeeps.serverCallsExit(noAccount, "") as ServerCallsExit.Stop
        assertTrue(stop.cause, stop.cause.startsWith("Аккаунт VK сервера не работает."))
        // Home's «Войти в VK» under both stops: a sign-in is the way on for either
        assertTrue(StopCause.signInHelps(StopCause.SERVER_UNREACHABLE))
        assertTrue(StopCause.signInHelps(stop.cause))
        assertFalse(StopCause.signInHelps(StopCause.PASSWORD_REFUSED))
        // the line says why: out of reach, or the server's own no (the review's F16)
        assertEquals(RunKeeps.SERVER_FALLBACK_LOG, (own as ServerCallsExit.OwnCall).said)
        val refused = RunKeeps.serverCallsExit(noAccount, "12345") as ServerCallsExit.OwnCall
        assertEquals(RunKeeps.SERVER_REFUSED_FALLBACK_LOG, refused.said)
        // the password's device limit: no way to the server works, never «Свой звонок»
        assertFalse(ServerCallsWord.fallsBack(ServerCallsWord.DEVICES))
    }

    @Test
    fun `a run that fell back from «С сервера» keeps the server's logins for the next start, a chosen «Свой звонок» does not`() {
        fun flagged(params: TunnelParams) = "-keep-server-logins" in coreBaseCommand("/native/libclient.so", params, 10, params.vkAuthMode)
        val server = TunnelParams(
            peer = "198.51.100.77:46000", vkHashes = "", workersPerHash = 10, port = 9000, connectionPassword = "pw-one",
            vkHashMode = CsqttConstants.VkAutoHash.MODE_SERVER,
        )
        val fallback = serverFallbackParams(server, "12345", "")
        assertTrue(flagged(fallback) && keepsServerLogins(fallback))
        // «С сервера» itself: its core reads them anyway
        assertTrue(!flagged(server) && keepsServerLogins(server))
        val chosen = fallback.copy(serverFallback = false)
        assertFalse(flagged(chosen) || keepsServerLogins(chosen))
    }

    @Test
    fun `the core's words of «С сервера» are held for the exit, a refused password is not`() {
        for (code in listOf("TURN_LOGINS_UNREACHABLE", "TURN_LOGINS_OFF", "TURN_LOGINS_NO_ACCOUNT", "TURN_LOGINS_BUSY")) {
            assertTrue(code, RunKeeps.onFatal(code, "x") is CoreFatal.ServerCalls)
        }
        // no way to the server works with a refused password: the run stops with it
        assertTrue(RunKeeps.onFatal("TURN_LOGINS_DENIED", "Пароль подключения отключён или истёк") is CoreFatal.Stop)
        assertFalse(ServerCallsWord.fallsBack("VK_ACCOUNT_5"))
    }

    @Test
    fun `the core's TURN_LOGINS event carries the server's JSON, and one with no group is none`() {
        val json = logins(5)
        val line = CsqttConstants.General.CSQTT_EVENT_PREFIX + "TURN_LOGINS|" + JSONObject().put("logins", json)
        val event = TunnelEventParser.parse(line) as TunnelEventParser.Event.ServerLogins
        assertEquals(json, event.json)
        assertEquals(1, event.groups)
        assertFalse("never in a log's words", event.toString().contains("u5"))
        val empty = CsqttConstants.General.CSQTT_EVENT_PREFIX + "TURN_LOGINS|" + JSONObject().put("logins", "{\"v\":1,\"groups\":[]}")
        assertNull(TunnelEventParser.parse(empty))
        // the core packs them (gzip + base64): seven groups run past a log line's 4096 bytes (the review's F15)
        val packed = java.io.ByteArrayOutputStream().also { out ->
            java.util.zip.GZIPOutputStream(out).use { it.write(json.toByteArray()) }
        }.toByteArray()
        val gz = CsqttConstants.General.CSQTT_EVENT_PREFIX + "TURN_LOGINS|" +
            JSONObject().put("logins_gz", java.util.Base64.getEncoder().encodeToString(packed))
        assertEquals(json, (TunnelEventParser.parse(gz) as TunnelEventParser.Event.ServerLogins).json)
    }

    @Test
    fun `a deleted profile takes the server account id its panel said along`() {
        val ids = androidx.datastore.preferences.core.stringPreferencesKey("server_vk_ids_v1")
        val prefs = androidx.datastore.preferences.core.mutablePreferencesOf()
        prefs[ids] = JSONObject().put("2", "111").put("4", "222").toString()
        SettingsStore.deleteProfileKeys(prefs, 2)
        val left = JSONObject(prefs[ids]!!)
        assertFalse(left.has("2"))
        assertEquals("222", left.optString("4"))
    }

    @Test
    fun `the server's account reads from its panel's answer, never its cookies`() {
        val ok = ServerVkAccount.statusOf(JSONObject().put("state", "ok").put("user_id", "777").put("via", "move").put("issued", 18), "server")
        assertTrue(ok.works && ok.held && ok.offersServerCalls)
        assertEquals(18, ok.issued)
        val broken = ServerVkAccount.statusOf(JSONObject().put("state", "broken").put("user_id", "777"), "own")
        assertTrue(broken.held && !broken.works && !broken.offersServerCalls)
        val none = ServerVkAccount.statusOf(null, "")
        assertFalse(none.held)
        assertEquals(ServerVkAccount.STATE_NONE, none.state)
    }

    @Test
    fun `one account, one place — a server's account is refused on the phone, the phone's for the server`() {
        val ids = mapOf(3 to "777", 5 to "888")
        val names = mapOf(3 to "Хельсинки", 5 to "Дом")
        assertEquals("Хельсинки", OneAccountOnePlace.serverHolding("777", ids, names))
        assertNull(OneAccountOnePlace.serverHolding("999", ids, names))
        assertNull("a token that names no account cannot be checked", OneAccountOnePlace.serverHolding("", ids, names))
        assertTrue(OneAccountOnePlace.phoneHolds("777", listOf("777", "t0a1b2c3d4e")))
        assertFalse(OneAccountOnePlace.phoneHolds("888", listOf("777")))
        assertFalse(OneAccountOnePlace.phoneHolds("", listOf("777")))
    }

    @Test
    fun `a start of «С сервера» needs no VK account and no hashes`() {
        val check = StartCheck(
            linkMode = false, link = "", peer = "203.0.113.5", manualPorts = false, peerPort = 46000, password = "pw-1234567890",
            passwordReadable = true, ownHashes = "", hashChecks = "{}", access = VkAccess.Server, tokenPresent = false,
            removedOwner = emptySet(), received = emptyList(),
        )
        assertNull(startBlocker(check))
        assertEquals(ConnectionStartBlocker.Account, startBlocker(check.copy(access = VkAccess.Around)))
        // where to connect still comes first
        assertEquals(ConnectionStartBlocker.Server, startBlocker(check.copy(peer = "")))
    }
}

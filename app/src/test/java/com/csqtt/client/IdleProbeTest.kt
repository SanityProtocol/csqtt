package com.csqtt.client

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.io.StringReader
import java.util.concurrent.TimeUnit

/**
 * Card p3-b9-ping (P3 plan B9-3, B9-5): a check's core, read line by line — PROBE once the server gave the tunnel address
 * and a stream is up, the run's token answered, a captcha never asked, the run's two hand-overs once, its fatal words as
 * the start's own; the reader cut at its cap and at its time; and the core ended as a user's stop ends it.
 */
class IdleProbeTest {
    private val causes = PingCauses("VK просит капчу", "Нет активных потоков", "Не удалось проверить")
    private val sent = mutableListOf<String>()
    private val tokens = mutableListOf<Pair<String, Boolean>>()

    private fun params(
        mode: String = CsqttConstants.VkAutoHash.MODE_MANUAL,
        identity: String = "account",
        account: String = "k1",
        token: String = "t1",
        links: String = "https://vk.com/call/join/abcdefghijklmnopqrstuvwxyz",
    ) = TunnelParams(
        peer = "203.0.113.7:56000", vkHashes = links, workersPerHash = 40, port = 0,
        connectionPassword = "pw-1234567890", vkHashMode = mode, vkAuthMode = CsqttConstants.VkAuth.MODE_ACCOUNT,
        vkIdentity = identity, vkAccount = account, vkAccessToken = token,
    )

    private fun check(p: TunnelParams = params(), handOver: Boolean = true, selected: String = "k1") =
        CoreCheck(p, causes, handOver, selected, { line -> sent += line; true }) { account, first ->
            tokens += account to first
            TokenAnswer("k2", "fresh")
        }

    private fun event(type: String, json: String) = "${CsqttConstants.General.CSQTT_EVENT_PREFIX}$type|$json"

    private val tunconf = event("CONFIG", """{"config":"TUNCONF:10.66.67.5:77.88.8.8,1.1.1.1:1280"}""")
    private val ready = event("READY", """{"worker":1}""")

    @Test
    fun probeIsSentOnceTheAddressAndAStreamAreThereAndItsAnswerEndsTheCheck() = runBlocking {
        val core = check()
        assertNull(core.read(ready))
        assertTrue("no address yet", sent.isEmpty())
        assertNull(core.read(tunconf))
        assertEquals(listOf("PROBE|10.66.67.5|77.88.8.8|53"), sent)
        assertNull(core.read(event("READY", """{"worker":2}""")))
        assertEquals("once", 1, sent.size)
        val end = core.read("2026/12/12 15:00:00 " + event("PROBE", """{"target":"77.88.8.8","port":53,"ms":84,"result":"synack"}"""))
        assertEquals(CoreEnd.Answer(TunnelProbe("synack", 84, "77.88.8.8")), end)
        assertEquals(PingFigure.of(entry(), ms = 84), IdleProbe.figureOf(entry(), end!!, causes))
        // the address before any stream: no PROBE until a stream is up (the core would answer «no_workers» at once)
        sent.clear()
        val early = check()
        assertNull(early.read(tunconf))
        assertTrue("no stream yet", sent.isEmpty())
        assertNull(early.read(ready))
        assertEquals(listOf("PROBE|10.66.67.5|77.88.8.8|53"), sent)
    }

    private fun entry() = ProfileEntry(index = 1, name = "p1", peer = "203.0.113.7", port = 56000, addedAt = 5)

    @Test
    fun theTokenIsAnsweredAsTheRunAnswersIt() = runBlocking {
        // a run that started with no token asks its first: the answer's account is the check's from then on
        val core = check(params(identity = "auto", token = ""))
        assertNull(core.read("VK_TOKEN_NEEDED"))
        assertEquals(listOf("k1" to true), tokens)
        assertEquals(1, sent.size)
        assertTrue(sent[0].startsWith("VK_TOKEN:"))
        val json = String(java.util.Base64.getDecoder().decode(sent[0].removePrefix("VK_TOKEN:")))
        assertEquals("fresh", org.json.JSONObject(json).getString("token"))
        // a stale one later is the renewal of that account's token
        assertNull(core.read("VK_TOKEN_NEEDED"))
        assertEquals("k2" to false, tokens[1])
    }

    @Test
    fun aCaptchaIsNeverAskedForACheck() = runBlocking {
        assertEquals(CoreEnd.Cause("VK просит капчу"), check().read(event("CAPTCHA_REQUEST", """{"mode":"wv","redirect_uri":"https://id.vk.com/x","session_token":"s"}""")))
        assertEquals(CoreEnd.Cause("VK просит капчу"), check().read("CAPTCHA_SOLVE|https://id.vk.com/x"))
    }

    @Test
    fun aDeadOwnDionRoomEndsTheCheckAtOnce() = runBlocking {
        val room = "https://dion.vc/event/kqz-mtr-wpa"
        val own = params(mode = CsqttConstants.VkAutoHash.MODE_AUTO_JS, links = room, token = "")
            .copy(vkAuthMode = CsqttConstants.VkAuth.MODE_AUTO_JS, provider = Provider.DION)
        assertTrue(coreOwnRoom(own))
        val dead = event("CALL_UNAVAILABLE", """{"hash":"$room","code":951}""")
        assertEquals(CoreEnd.Cause(StopCause.DION_ROOMS_DEAD), check(own).read(dead))
        // «По ссылкам» holding a server's room beside VK links goes on without it, as its run does
        assertNull(check(params(links = "$room,https://vk.com/call/join/${"v".repeat(24)}")).read(dead))
    }

    @Test
    fun aFatalWordReadsAsTheStartsOwnCause() = runBlocking {
        val end = check().read(event("ERROR", """{"code":"PROVIDERS_REFUSED","message":"rooms","fatal":true}"""))
        assertEquals(CoreEnd.Cause(StopCause.DION_ROOMS_DEAD), end)
        // a word that is not fatal reads on
        assertNull(check().read(event("ERROR", """{"code":"VK_TEAMS_RESTART","message":"x","fatal":false}""")))
    }

    @Test
    fun autoMovingToTheAccountGoesOnInItsOwnCore() = runBlocking {
        // at a start the core moves «Авто» to the account itself and asks its first token here: nothing to hand over
        val core = check(params(identity = "auto", token = ""))
        assertNull(core.read(event("VK_IDENTITY", """{"identity":"account","reason":"closed"}""")))
        assertNull(core.read("VK_TOKEN_NEEDED"))
        assertEquals(listOf("k1" to true), tokens)
        // a core that ends with nothing said is a check that could not be made
        assertEquals(CoreEnd.Cause("Не удалось проверить"), core.atEnd())
    }

    @Test
    fun fromTheServerWithNoLoginsGoesOnAsTheOwnCallOfThePhonesAccountOrSaysWhy() = runBlocking {
        // «С сервера» as storedRunParams gives it: no account of its own; the phone's selected one is what the run goes on with
        val server = params(mode = CsqttConstants.VkAutoHash.MODE_SERVER, links = "", account = "", token = "")
        val core = check(server, selected = "k1")
        assertNull(core.read(event("ERROR", """{"code":"${ServerCallsWord.UNREACHABLE}","message":"x","fatal":true}""")))
        assertEquals(CoreEnd.Next(serverFallbackParams(server, "k1", "")), core.atEnd())
        // the second core does not hand over again
        val second = check(server, handOver = false, selected = "k1")
        second.read(event("ERROR", """{"code":"${ServerCallsWord.UNREACHABLE}","message":"x","fatal":true}"""))
        assertEquals(CoreEnd.Cause("Не удалось проверить"), second.atEnd())
        // no account on the phone: the run would stop, and so the row says why
        val none = check(server, selected = "")
        none.read(event("ERROR", """{"code":"${ServerCallsWord.UNREACHABLE}","message":"x","fatal":true}"""))
        assertEquals(CoreEnd.Cause(StopCause.SERVER_UNREACHABLE), none.atEnd())
    }

    @Test(timeout = 20_000)
    fun theReaderEndsAtTheCoresEndOrAtItsTime() = runBlocking {
        val ended = check().run(ByteArrayInputStream("$ready\n".toByteArray()), 5_000)
        assertEquals(CoreEnd.Cause("Не удалось проверить"), ended)
        val silent = PipedInputStream(PipedOutputStream())
        val started = System.nanoTime()
        assertEquals(CoreEnd.NoAnswer, check().run(silent, 200))
        assertTrue(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started) < 3_000)
        silent.close()
    }

    @Test
    fun aLineIsCutAtItsCap() {
        val reader = StringReader("x".repeat(100) + "\nnext\nlast")
        assertEquals("x".repeat(10), cappedLine(reader, 10))
        assertEquals("next", cappedLine(reader, 10))
        assertEquals("last", cappedLine(reader, 10))
        assertNull(cappedLine(reader, 10))
    }

    @Test
    fun theChecksCoreHasOneStreamNoTunAndNoRoutingWhateverTheProfileHolds() {
        val ways = listOf(
            params(),
            params(mode = CsqttConstants.VkAutoHash.MODE_AUTO_JS, links = "").copy(vkAuthMode = CsqttConstants.VkAuth.MODE_AUTO_JS),
            params(mode = CsqttConstants.VkAutoHash.MODE_SERVER, links = "", account = "", token = ""),
            params(links = (1..3).joinToString(",") { "https://vk.com/call/join/${"abcdefghijklmnopqrstuvw"}$it" }).copy(streamsPerHash = 5),
            // «Динамически» on both sliders, and a routing rule
            params().copy(workersPerHash = 0, streamsPerHash = 0, domainRoutingEnabled = true, directDomains = "example.org"),
            // VK Teams links under «Авто», and a Dion room first: a run of either takes 3 a VK link once on the account
            params(identity = "auto", token = "", links = "https://calls.myteam.mail.ru/join/${"t".repeat(20)},https://vk.com/call/join/${"v".repeat(24)}"),
            params(links = "https://dion.vc/event/kqz-mtr-wpa,https://vk.com/call/join/${"v".repeat(24)}").copy(provider = Provider.DION),
        )
        for (way in ways) {
            val line = IdleProbe.checkCommand("/bin/core", way)
            assertEquals(line.toString(), "1", line[line.indexOf("-n") + 1])
            assertFalse(line.toString(), "-tun-uds" in line)
            assertFalse(line.toString(), "-dynamic-workers" in line)
            assertFalse(line.toString(), line.any { it.startsWith("--domain") || it.startsWith("--ip") })
            val perLink = line.indexOf("-streams-per-hash")
            if (perLink >= 0) assertEquals(line.toString(), "1", line[perLink + 1])
            // the run's own command for the same profile, to be sure the way is the one meant
            assertTrue(way.toString(), perLink >= 0 || coreAuthMode(way) != CsqttConstants.VkAuth.MODE_ACCOUNT)
        }
        // the two ways whose run's command fixes 3 a link itself (coreBaseCommand): the check's says 1 there too (the verify's V1)
        assertTrue("a VK Teams run", coreTeamsRun(ways[5]))
        assertTrue("a Dion-first run", coreTeamsRun(ways[6]))
        assertEquals("3", coreBaseCommand("/bin/core", ways[5], 1, coreAuthMode(ways[5])).let { it[it.indexOf("-streams-per-hash") + 1] })
    }

    @Test
    fun theCoresFirstLinesCarryWhatTheRunGives() {
        val account = accountBootstrapLine("t1", "dev-9").removePrefix("VK_JS_BOOTSTRAP:")
        val json = org.json.JSONObject(String(java.util.Base64.getDecoder().decode(account)))
        assertEquals("t1", json.getString("token"))
        assertEquals("dev-9", json.getString("device_id"))
        assertEquals("TURN_LOGINS_BOOTSTRAP:", serverLoginsBootstrapLine(""))
        val logins = serverLoginsBootstrapLine("""{"a":1}""").removePrefix("TURN_LOGINS_BOOTSTRAP:")
        assertEquals("""{"a":1}""", String(java.util.Base64.getDecoder().decode(logins)))
        assertFalse(account.contains('\n'))
    }

    /** A core that ends when told, or never; a killed one is reaped only when waited for, as a real process is. */
    private class FakeCore(private val endsOnStop: Boolean) : Process() {
        val input = ByteArrayOutputStream()
        var alive = true
        var destroyed = false
        override fun getOutputStream(): OutputStream = input
        override fun getInputStream(): InputStream = ByteArrayInputStream(ByteArray(0))
        override fun getErrorStream(): InputStream = ByteArrayInputStream(ByteArray(0))
        override fun waitFor(): Int = 0
        override fun waitFor(timeout: Long, unit: TimeUnit): Boolean {
            if (destroyed || (endsOnStop && input.toString().contains("STOP"))) alive = false
            return !alive
        }
        override fun exitValue(): Int = 0
        override fun isAlive(): Boolean = alive
        override fun destroy() { destroyed = true }
        override fun destroyForcibly(): Process { destroy(); return this }
    }

    @Test
    fun theCoreIsEndedAsAUsersStopEndsIt() = runBlocking {
        val polite = FakeCore(endsOnStop = true)
        IdleProbe.close(polite, IdleProbe.kills)
        assertEquals("FINISH_VK_CALLS\nSTOP\n", polite.input.toString())
        assertFalse(polite.destroyed)
        // a tunnel start killed it: still alive until reaped, it is told nothing, so no DISCONNECT drops the new run's sessions
        val killed = FakeCore(endsOnStop = true)
        val epoch = IdleProbe.kills
        IdleProbe.current = killed
        IdleProbe.kill()
        assertTrue(killed.destroyed && killed.isAlive)
        IdleProbe.close(killed, epoch)
        assertEquals("", killed.input.toString())
        assertNull(IdleProbe.current)
    }
}

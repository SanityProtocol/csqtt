package com.csqtt.client

import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream

/**
 * Card p3-ping-light (P3 plan PL-3, PL-5): what the app gives the core's press of a row — its server, and where its relays'
 * login comes from, as its run would start — and how it reads the core's answers.
 */
class PingCoreTest {
    private val prefix = CsqttConstants.General.CSQTT_EVENT_PREFIX
    private val causes = PingCauses("Нет доступа к VK для пинга", "Нет доступа к Dion для пинга", "Не удалось проверить")
    private val vk = "vkhashAAAAAAAAAAAAAA1"
    private val room = "https://dion.vc/event/kqz-mtr-wpa"
    private val teams = "https://calls.myteam.mail.ru/join/" + "A".repeat(56)
    private val own = "https://dion.vc/event/own-room-1"

    private fun logins(kind: String?) =
        """{"v":1,"groups":[[{"u":"1:a","p":"x","a":["turn:192.0.2.1:3478?transport=udp"],"e":1${kind?.let { ",\"k\":\"$it\"" }.orEmpty()}}]]}"""

    @Test
    fun aRowsRelaysAreItsRunsProviders() {
        // «С сервера»: the logins' own kind, no room (its logins are its way)
        assertEquals(true to "", pingFamily(VkAccess.Server, Provider.VK, VkIdentity.Auto, emptyList(), logins("d"), ""))
        assertEquals(false to "", pingFamily(VkAccess.Server, Provider.DION, VkIdentity.Auto, emptyList(), logins("t"), ""))
        assertEquals(false to "", pingFamily(VkAccess.Server, Provider.VK, VkIdentity.Auto, emptyList(), "", ""))
        // «Свой звонок»: Dion only with the phone's own room, under an «Авторизация» that may enter it
        assertEquals(true to own, pingFamily(VkAccess.Around, Provider.DION, VkIdentity.Account, emptyList(), "", own))
        assertEquals(false to "", pingFamily(VkAccess.Around, Provider.DION, VkIdentity.Guest, emptyList(), "", own))
        assertEquals(false to "", pingFamily(VkAccess.Around, Provider.DION, VkIdentity.Auto, emptyList(), "", ""))
        assertEquals(false to "", pingFamily(VkAccess.Around, Provider.VK, VkIdentity.Auto, emptyList(), "", own))
        // «По ссылкам»: rule 2's main, and the first room for a Dion guest
        assertEquals(true to room, pingFamily(VkAccess.Hashes, Provider.DION, VkIdentity.Auto, listOf(vk, room), "", ""))
        assertEquals(false to room, pingFamily(VkAccess.Hashes, Provider.VK, VkIdentity.Auto, listOf(vk, room), "", ""))
        assertEquals("rooms alone are Dion's whatever is stored", true to room, pingFamily(VkAccess.Hashes, Provider.VK, VkIdentity.Account, listOf(room), "", ""))
        assertEquals(false to "", pingFamily(VkAccess.Hashes, Provider.VK, VkIdentity.Guest, listOf(teams), "", ""))
    }

    @Test
    fun aRowGoesToTheCoreAsOneLine() {
        val plain = PingTarget(4, "203.0.113.9:46400", "pw\"1\n", dion = false).line()
        assertTrue(plain, plain.startsWith("PING_TARGET:") && !plain.contains('\n'))
        val json = JSONObject(plain.removePrefix("PING_TARGET:"))
        assertEquals("4", json.getString("row"))
        assertEquals("pw\"1\n", json.getString("password"))
        assertFalse(json.has("dion") || json.has("room") || json.has("logins"))
        val server = JSONObject(PingTarget(5, "h:1", "p", dion = true, logins = logins("d"), room = room).line().removePrefix("PING_TARGET:"))
        assertTrue(server.getBoolean("dion"))
        assertEquals(room, server.getString("room"))
        assertEquals("d", server.getJSONObject("logins").getJSONArray("groups").getJSONArray(0).getJSONObject(0).getString("k"))
        // logins that are no JSON are left out: the row goes through its family's guest
        assertFalse(JSONObject(PingTarget(6, "h:1", "p", dion = false, logins = "{broken").line().removePrefix("PING_TARGET:")).has("logins"))
    }

    @Test
    fun theCoresAnswersAreTheRowsFigures() {
        val entry = ProfileEntry(index = 7, name = "p", peer = "203.0.113.7", port = 46400, addedAt = 1L)
        fun of(json: String) = PingEvent.of("$prefix" + "PING|" + json)
        val answer = of("""{"row":"7","result":"answer","ms":84,"by":"check"}""")!!
        assertEquals(PingEvent(7, "answer", 84, ""), answer)
        assertEquals(84, answer.figure(entry, dion = false, causes).ms)
        assertEquals(79, of("""{"row":"7","result":"answer","ms":79,"by":"hello"}""")!!.figure(entry, false, causes).ms)
        val none = of("""{"row":"7","result":"no_answer"}""")!!.figure(entry, false, causes)
        assertTrue(none.ms == null && none.cause == null)
        val access = of("""{"row":"7","result":"no_access","why":"VK Teams: 403"}""")!!
        assertEquals("VK Teams: 403", access.why)
        assertEquals(causes.noAccessVk, access.figure(entry, dion = false, causes).cause)
        assertEquals(causes.noAccessDion, access.figure(entry, dion = true, causes).cause)
        assertEquals(causes.failed, of("""{"row":"7","result":"failed","why":"адрес сервера не найден"}""")!!.figure(entry, false, causes).cause)
        // not a ping's event, or no row: nothing
        assertNull(PingEvent.of("${prefix}PROBE|{\"result\":\"synack\"}"))
        assertNull(of("""{"result":"answer","ms":5}"""))
        assertNull(of("not json"))
        assertNull(PingEvent.of("[ПИНГ] Аллокация не удалась"))
    }

    @Test
    fun theReaderTakesEachPingUntilTheCoresEndAndCutsALongLine() = runBlocking {
        val lines = listOf(
            "[ПИНГ] Нет входа VK: x",
            "${prefix}PING|{\"row\":\"1\",\"result\":\"answer\",\"ms\":40,\"by\":\"check\"}",
            "x".repeat(PingCore.LINE_CAP + 10),
            "${prefix}PING|{\"row\":\"2\",\"result\":\"no_answer\"}",
        ).joinToString("\n", postfix = "\n")
        val seen = mutableListOf<PingEvent>()
        assertTrue(PingCore.read(ByteArrayInputStream(lines.toByteArray()), 5_000) { seen += it })
        assertEquals(listOf(1, 2), seen.map { it.row })
    }

    @Test
    fun aCoreThatSaysNothingIsLeftAtTheCap() = runBlocking {
        val silent = PipedInputStream(PipedOutputStream())
        val started = System.nanoTime()
        assertFalse(PingCore.read(silent, 300) { error("nothing was said") })
        assertTrue((System.nanoTime() - started) / 1_000_000 < 3_000)
    }

    @Test
    fun aPressSaysEachRowOnceAndWhatTheCoreLeftUnsaidHasNoAnswer() = runBlocking {
        val rows = (1..3).map { ProfileEntry(index = it, name = "p$it", peer = "203.0.113.$it", port = 46400, addedAt = 1L) }
        val targets = rows.map { PingTarget(it.index, "${it.peer}:46400", "pw", dion = it.index == 3) }
        val out = listOf(
            "${prefix}PING|{\"row\":\"1\",\"result\":\"answer\",\"ms\":40,\"by\":\"check\"}",
            // said twice, or of a row not in the press: once, and nothing
            "${prefix}PING|{\"row\":\"1\",\"result\":\"answer\",\"ms\":99,\"by\":\"check\"}",
            "${prefix}PING|{\"row\":\"9\",\"result\":\"answer\",\"ms\":5,\"by\":\"check\"}",
            "${prefix}PING|{\"row\":\"3\",\"result\":\"no_access\",\"why\":\"нет комнаты Dion на телефоне\"}",
        ).joinToString("\n", postfix = "\n")
        val said = mutableListOf<Triple<Int, PingFigure, String>>()
        PingCore.follow(ByteArrayInputStream(out.toByteArray()), targets, rows.associateBy { it.index }, causes, 5_000) { e, f, why ->
            said += Triple(e.index, f, why)
        }
        assertEquals(listOf(1, 3, 2), said.map { it.first })
        assertEquals(40, said[0].second.ms)
        assertEquals(causes.noAccessDion, said[1].second.cause)
        assertEquals("нет комнаты Dion на телефоне", said[1].third)
        // the core ended saying nothing of row 2: no answer, not left loading
        assertTrue(said[2].second.ms == null && said[2].second.cause == null)
        // a core that says nothing until the press's end: every row has no answer then
        val late = mutableListOf<Int>()
        PingCore.follow(PipedInputStream(PipedOutputStream()), targets, rows.associateBy { it.index }, causes, 200) { e, _, _ -> late += e.index }
        assertEquals(listOf(1, 2, 3), late)
    }

    @Test
    fun aLineIsCutAtItsCapAndTheRestReadPast() {
        val reader = ("a".repeat(10) + "\nb\n").reader()
        assertEquals("a".repeat(4), cappedLine(reader, 4))
        assertEquals("b", cappedLine(reader, 4))
        assertNull(cappedLine(reader, 4))
    }
}

package com.csqtt.client

import com.csqtt.client.ui.profiles.PingCell
import com.csqtt.client.ui.profiles.ProfileLine
import com.csqtt.client.ui.profiles.withPing
import com.csqtt.client.ui.profiles.withPings
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.util.Collections

/**
 * Card p3-b9-ping (P3 plan B9-2, B9-5), card p3-ping-light (PL-3, PL-5): the lists' «Пинг» — one owner, one press at a
 * time, every row of the press at once, the VPN on or off; «Отменить» keeps the rows said; a tunnel start ends nothing; a
 * figure is shown only for the profile it was taken of.
 */
class PingOwnerTest {
    private val causes = PingCauses("Нет доступа к VK для пинга", "Нет доступа к Dion для пинга", "Не удалось проверить")
    private val pressed = Collections.synchronizedList(mutableListOf<List<Int>>())
    private val logged = Collections.synchronizedList(mutableListOf<String>())

    private fun entry(index: Int, peer: String = "203.0.113.$index", added: Long = 1000L + index, hidden: Boolean = false) =
        ProfileEntry(index = index, name = "p$index", peer = peer, port = 56000, addedAt = added, hidden = hidden)

    private fun work(
        online: Boolean = true,
        press: suspend (List<ProfileEntry>, (ProfileEntry, PingFigure, String) -> Unit) -> Unit = { rows, said ->
            rows.forEach { e -> said(e, PingFigure.of(e, ms = 10 * e.index), "") }
        },
    ) = PingWork(causes, { online }, { rows, said -> pressed += rows.map { it.index }; press(rows, said) }, { line -> logged += line })

    private fun settled() = runBlocking {
        withTimeout(5_000) { while (PingOwner.state.value.running) yield() }
    }

    @Before
    @After
    fun clean() = PingOwner.reset()

    @Test
    fun onePressGoesThroughEveryRowOfItsListAtOnceAndLogsEach() {
        val rows = listOf(entry(3), entry(1), entry(2))
        assertEquals(PingStart.Started, PingOwner.start(rows, work()))
        settled()
        // one press for all the rows, never one a row
        assertEquals(listOf(listOf(3, 1, 2)), pressed.toList())
        val state = PingOwner.state.value
        assertEquals(30, state.figure(rows[0])?.ms)
        assertEquals(10, state.figure(rows[1])?.ms)
        assertTrue(state.checking.isEmpty())
        assertFalse(state.running)
        assertEquals(setOf("[ПИНГ] p3: 30 мс", "[ПИНГ] p1: 10 мс", "[ПИНГ] p2: 20 мс"), logged.toSet())
    }

    @Test
    fun everyRowLoadsUntilItsOwnAnswerAndTheCoresReasonGoesToLogs() {
        val hold = CompletableDeferred<Unit>()
        val rows = listOf(entry(1), entry(2))
        PingOwner.start(rows, work(press = { all, said ->
            said(all[0], PingFigure.of(all[0], cause = causes.noAccessVk), "VK Teams: 403")
            hold.await()
            said(all[1], PingFigure.of(all[1]), "")
        }))
        runBlocking { withTimeout(5_000) { while (PingOwner.state.value.figure(rows[0]) == null) yield() } }
        assertEquals(setOf(2), PingOwner.state.value.checking)
        hold.complete(Unit)
        settled()
        assertEquals(listOf("[ПИНГ] p1: Нет доступа к VK для пинга (VK Teams: 403)", "[ПИНГ] p2: нет ответа"), logged.toList())
    }

    @Test
    fun withNoNetworkThePressDoesNotStart() {
        assertEquals(PingStart.NoNetwork, PingOwner.start(listOf(entry(1)), work(online = false)))
        assertTrue(pressed.isEmpty())
        assertFalse(PingOwner.state.value.running)
        assertEquals(PingStart.Nothing, PingOwner.start(emptyList(), work()))
    }

    @Test
    fun onePressAtATimeAndCancelKeepsTheRowsSaid() {
        val hold = CompletableDeferred<Unit>()
        val rows = listOf(entry(1), entry(2), entry(3))
        PingOwner.start(rows, work(press = { all, said ->
            said(all[0], PingFigure.of(all[0], ms = 5), "")
            hold.await()
            all.drop(1).forEach { said(it, PingFigure.of(it, ms = 9), "") }
        }))
        runBlocking { withTimeout(5_000) { while (PingOwner.state.value.figure(rows[0]) == null) yield() } }
        // started on the other list meanwhile: the same press, so the second does nothing
        assertEquals(PingStart.Busy, PingOwner.start(rows, work()))
        PingOwner.cancel()
        settled()
        assertEquals(5, PingOwner.state.value.figure(rows[0])?.ms)
        assertNull(PingOwner.state.value.figure(rows[1]))
        assertNull(PingOwner.state.value.figure(rows[2]))
        assertTrue(PingOwner.state.value.checking.isEmpty())
    }

    /**
     * V47's three reasons are gone (no session, no call of the profile's): a tunnel start ends no press, and nothing in its
     * path reaches for one any more. Read from the source, as TunnelNoticeCallSitesTest reads.
     */
    @Test
    fun aTunnelStartLeavesAPressAlone() {
        fun read(name: String) = listOf(File("app/src/main/java/com/csqtt/client/$name"), File("src/main/java/com/csqtt/client/$name"))
            .first(File::isFile).readText()
        val manager = read("TunnelManager.kt")
        val begin = manager.substringAfter("internal fun beginStartRequest(context: Context) {", "").substringBefore("\n    }\n", "")
        assertTrue("not found: beginStartRequest", begin.isNotBlank())
        assertFalse(begin, begin.contains("PingOwner"))
    }

    @Test
    fun aFigureShowsOnlyForTheProfileItWasTakenOf() {
        val taken = entry(4)
        val state = PingState(figures = mapOf(4 to PingFigure.of(taken, ms = 30)))
        assertEquals(30, state.figure(taken)?.ms)
        // the slot taken by another profile after a deletion, or the profile pointed at another server
        assertNull(state.figure(entry(4, added = 9999L)))
        assertNull(state.figure(entry(4, peer = "198.51.100.9")))
    }

    @Test
    fun theRowsLineCarriesTheLoaderTheFigureOrTheCause() {
        val a = entry(1)
        val b = entry(2)
        val c = entry(3)
        val state = PingState(
            figures = mapOf(1 to PingFigure.of(a, ms = 38), 2 to PingFigure.of(b, cause = "Нет доступа к VK для пинга"), 3 to PingFigure.of(c)),
            checking = setOf(1),
        )
        val line = ProfileLine(null, null, "host")
        assertEquals(PingCell.Checking, line.withPing(a, state).ping)
        assertEquals("host", line.withPing(a, state).text)
        assertEquals(PingCell.Figure(null, failed = true), line.withPing(b, state).ping)
        assertEquals("Нет доступа к VK для пинга", line.withPing(b, state).text)
        assertEquals(PingCell.Figure(null), line.withPing(c, state).ping)
        assertEquals("host", line.withPing(c, state).text)
        assertNull(line.withPing(entry(5), state).ping)
    }

    @Test
    fun byPingTheFiguresComeFirstAndTheRestKeepTheOwnOrder() {
        val rows = listOf(entry(1), entry(2), entry(3), entry(4))
        val state = PingState(
            figures = mapOf(2 to PingFigure.of(rows[1], ms = 150), 3 to PingFigure.of(rows[2], ms = 40), 4 to PingFigure.of(rows[3])),
        )
        val listed = ProfileOrder.listed(rows.withPings(state), ProfileSort.Ping, listOf(1, 2, 3, 4))
        assertEquals(listOf(3, 2, 1, 4), listed.map { it.index })
    }
}

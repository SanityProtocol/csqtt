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
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.util.Collections

/**
 * Card p3-b9-ping (P3 plan B9-2, B9-5): the lists' «Пинг» — one owner, one check at a time; with the VPN off every
 * profile on the main screen in turn, connected the connection alone through the tunnel, nothing while the tunnel is not
 * ready; «Отменить» and a tunnel start end it, and a figure is shown only for the profile it was taken of.
 */
class PingOwnerTest {
    private val causes = PingCauses("VK просит капчу", "Нет активных потоков", "Не удалось проверить")
    private val asked = Collections.synchronizedList(mutableListOf<Int>())
    private var probes = 0
    private val logged = Collections.synchronizedList(mutableListOf<String>())

    private fun entry(index: Int, peer: String = "203.0.113.$index", added: Long = 1000L + index, hidden: Boolean = false) =
        ProfileEntry(index = index, name = "p$index", peer = peer, port = 56000, addedAt = added, hidden = hidden)

    private fun work(
        online: Boolean = true,
        tunnel: TunnelProbe? = TunnelProbe("synack", 42, "10.0.0.1"),
        idle: suspend (ProfileEntry) -> PingFigure = { e -> PingFigure.of(e, ms = 10 * e.index) },
    ) = PingWork(
        causes, { online },
        { e -> asked += e.index; idle(e) },
        { probes++; tunnel },
        { line -> logged += line },
    )

    private fun settled() = runBlocking {
        withTimeout(5_000) { while (PingOwner.state.value.run != null) yield() }
    }

    @Before
    @After
    fun clean() = PingOwner.reset()

    @Test
    fun withTheVpnOffEveryProfileIsCheckedInTurnAndLogged() {
        val rows = listOf(entry(3), entry(1), entry(2))
        assertEquals(PingStart.Started, PingOwner.start(PingAsk.Idle, rows, null, work()))
        settled()
        assertEquals(listOf(3, 1, 2), asked.toList())
        assertEquals(0, probes)
        val state = PingOwner.state.value
        assertEquals(30, state.figure(rows[0])?.ms)
        assertEquals(10, state.figure(rows[1])?.ms)
        assertEquals(20, state.figure(rows[2])?.ms)
        assertNull(state.checking)
        assertEquals(listOf("[ПИНГ] p3: 30 мс", "[ПИНГ] p1: 10 мс", "[ПИНГ] p2: 20 мс"), logged.toList())
    }

    @Test
    fun connectedOneProbeForTheConnectionAloneTheOtherRowsKeepTheirs() {
        val rows = listOf(entry(1), entry(2))
        PingOwner.start(PingAsk.Idle, rows, null, work())
        settled()
        asked.clear()
        assertEquals(PingStart.Started, PingOwner.start(PingAsk.Tunnel, rows, rows[1], work()))
        settled()
        assertEquals(1, probes)
        assertTrue("no idle check while connected", asked.isEmpty())
        assertEquals(10, PingOwner.state.value.figure(rows[0])?.ms)
        assertEquals(42, PingOwner.state.value.figure(rows[1])?.ms)
    }

    @Test
    fun theTunnelsAnswerReadsAsTheRowsFigure() {
        val e = entry(1)
        assertEquals(PingFigure.of(e, ms = 41), tunnelFigure(TunnelProbe("rst", 41, "x"), e, causes))
        assertEquals(PingFigure.of(e), tunnelFigure(TunnelProbe("timeout", null, "x"), e, causes))
        assertEquals(PingFigure.of(e, cause = "Нет активных потоков"), tunnelFigure(TunnelProbe("no_workers", null, "x"), e, causes))
        assertEquals(PingFigure.of(e, cause = "Не удалось проверить"), tunnelFigure(TunnelProbe("busy", null, "x"), e, causes))
        // a probe that was not made (another core, no run) writes nothing
        PingOwner.start(PingAsk.Tunnel, listOf(e), e, work(tunnel = null))
        settled()
        assertNull(PingOwner.state.value.figure(e))
    }

    @Test
    fun whileTheTunnelIsNotReadyNothingIsAsked() {
        for (state in listOf(
            ConnectionState.Preparing, ConnectionState.Connecting, ConnectionState.Reconnecting, ConnectionState.WaitingForNetwork,
            ConnectionState.CaptchaNeeded, ConnectionState.Stopping, ConnectionState.ServerNotResponding,
        )) assertEquals(state.toString(), PingAsk.Off, pingAsk(state))
        assertEquals(PingAsk.Idle, pingAsk(ConnectionState.Idle))
        // a pause stopped the run's core: the VPN-off check (the operator, 2026-12-13)
        assertEquals(PingAsk.Idle, pingAsk(ConnectionState.PausedOnWifi))
        assertEquals(PingAsk.Idle, pingAsk(ConnectionState.PausedForWork))
        assertEquals(PingAsk.Idle, pingAsk(ConnectionState.Failed("x")))
        assertEquals(PingAsk.Tunnel, pingAsk(ConnectionState.Connected(10)))
        assertEquals(PingStart.Nothing, PingOwner.start(PingAsk.Off, listOf(entry(1)), entry(1), work()))
        assertTrue(asked.isEmpty())
        assertEquals(0, probes)
        assertNull(PingOwner.state.value.run)
    }

    @Test
    fun withNoNetworkTheCheckDoesNotStart() {
        assertEquals(PingStart.NoNetwork, PingOwner.start(PingAsk.Idle, listOf(entry(1)), null, work(online = false)))
        assertTrue(asked.isEmpty())
        assertNull(PingOwner.state.value.run)
    }

    @Test
    fun oneCheckAtATimeAndCancelKeepsTheRowsDone() {
        val hold = CompletableDeferred<PingFigure>()
        val rows = listOf(entry(1), entry(2), entry(3))
        PingOwner.start(PingAsk.Idle, rows, null, work(idle = { e -> if (e.index == 2) hold.await() else PingFigure.of(e, ms = 5) }))
        runBlocking { withTimeout(5_000) { while (PingOwner.state.value.checking != 2) yield() } }
        // started on the other list meanwhile: the same check, so the second press does nothing
        assertEquals(PingStart.Busy, PingOwner.start(PingAsk.Idle, rows, null, work()))
        PingOwner.cancel()
        settled()
        assertEquals(listOf(1, 2), asked.toList())
        assertEquals(5, PingOwner.state.value.figure(rows[0])?.ms)
        assertNull(PingOwner.state.value.figure(rows[1]))
        assertNull(PingOwner.state.value.figure(rows[2]))
    }

    @Test
    fun aTunnelStartEndsTheIdleCheckAndItWritesNoRow() {
        val hold = CompletableDeferred<PingFigure>()
        val rows = listOf(entry(1), entry(2))
        PingOwner.start(PingAsk.Idle, rows, null, work(idle = { e -> if (e.index == 1) hold.await() else PingFigure.of(e, ms = 5) }))
        runBlocking { withTimeout(5_000) { while (asked.isEmpty()) yield() } }
        PingOwner.tunnelStarting()
        // at once, not when the check's core has ended
        assertNull(PingOwner.state.value.run)
        hold.complete(PingFigure.of(rows[0], ms = 77))
        runBlocking { repeat(50) { yield() } }
        Thread.sleep(100)
        assertNull(PingOwner.state.value.figure(rows[0]))
        assertEquals(listOf(1), asked.toList())
    }

    /**
     * A pause's check runs beside a paused run (the operator, 2026-12-13); its end — «Возобновить», a server's work done, the
     * Wi-Fi left — is a tunnel start: resumeFromWifiAutoPause → restoreTunnel → beginStartRequest, which kills an idle check's
     * core before the run's first session (V47). Read from the source, as TunnelNoticeCallSitesTest reads.
     */
    @Test
    fun aPausesEndIsATunnelStartThatKillsTheCheckFirst() {
        fun read(name: String) = listOf(File("app/src/main/java/com/csqtt/client/$name"), File("src/main/java/com/csqtt/client/$name"))
            .first(File::isFile).readText()
        val service = read("TunnelService.kt")
        val manager = read("TunnelManager.kt")
        // a marker not found reads as nothing, never as the whole file (the review's F2)
        fun body(source: String, start: String, end: String) = source.substringAfter(start, "").substringBefore(end, "").also {
            assertTrue("not found: $start", it.isNotBlank())
        }
        val resume = body(service, "private fun resumeFromWifiAutoPause() {", "\n    }\n")
        assertTrue(resume, resume.contains("if (!restoreTunnel()) stopTunnel()"))
        val restore = body(service, "private fun restoreTunnel(switching: Boolean = false): Boolean {", "startJob = serviceScope.launch")
        assertTrue(restore, restore.contains("TunnelManager.beginStartRequest(applicationContext)"))
        val begin = body(manager, "internal fun beginStartRequest(context: Context) {", "\n    }\n")
        assertTrue(begin, begin.lineSequence().map { it.trim() }.first { it.isNotEmpty() && !it.startsWith("//") } == "PingOwner.tunnelStarting()")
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
            figures = mapOf(1 to PingFigure.of(a, ms = 38), 2 to PingFigure.of(b, cause = "VK просит капчу"), 3 to PingFigure.of(c)),
            checking = 1,
        )
        val line = ProfileLine(null, null, "host")
        assertEquals(PingCell.Checking, line.withPing(a, state).ping)
        assertEquals("host", line.withPing(a, state).text)
        assertEquals(PingCell.Figure(null, failed = true), line.withPing(b, state).ping)
        assertEquals("VK просит капчу", line.withPing(b, state).text)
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

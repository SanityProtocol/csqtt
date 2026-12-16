package com.csqtt.client

import com.csqtt.client.ui.settings.clock
import com.csqtt.client.ui.settings.licenceHeading
import com.csqtt.client.ui.settings.megabyteFigure
import com.csqtt.client.ui.settings.percent
import com.csqtt.client.ui.settings.signedFigure
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** «Монитор ресурсов» (P3 B6b-1): the reads of /proc, the CPU share, a period's figures and how the sheet writes them. */
class MonitorSamplesTest {
    private val share = { a: CpuRead?, b: CpuRead? -> cpuShare(a, b, ticksPerSecond = 100, cores = 8) }

    @Test
    fun `the cpu ticks are read after the name, whatever the name holds`() {
        // a name with a space and a closing bracket of its own: the fields are counted from the last «)»
        val stat = "4242 (csqtt) core)) S 1 4242 0 0 -1 4194560 900 0 12 0 1234 567 0 0 20 0 9 0 5000 0 0"
        assertEquals(1234L + 567L, ProcStat.cpuTicks(stat))
        assertNull(ProcStat.cpuTicks("4242 (short) S 1"))
        assertEquals(13_312L, ProcStat.rssKb("Name:\tcsqtt\nVmPeak:\t  20000 kB\nVmRSS:\t   13312 kB\nThreads:\t9\n"))
        assertNull(ProcStat.rssKb("Name:\tcsqtt\n"))
    }

    @Test
    fun `the share is of the whole processor and none across two processes`() {
        // 40 ticks of 10 ms in 5 s on 8 cores: 400 ms of 40 000 ms = 1 %
        assertEquals(1.0, share(CpuRead(7, 1000, 0), CpuRead(7, 1040, 5_000))!!, 1e-9)
        assertNull("a restarted core: another process", share(CpuRead(7, 1000, 0), CpuRead(8, 10, 5_000)))
        // a young core restarted: the new one has more ticks than the old had — still two processes, no share
        assertNull(share(CpuRead(7, 10, 0), CpuRead(8, 50, 5_000)))
        assertNull(share(CpuRead(7, 1000, 5_000), CpuRead(7, 1040, 5_000)))
        assertNull(share(null, CpuRead(7, 1040, 5_000)))
        // never past 100, whatever the clock says
        assertEquals(100.0, share(CpuRead(7, 0, 0), CpuRead(7, 1_000_000, 1_000))!!, 1e-9)
    }

    private fun read(at: Long, app: Long, core: Pair<Int, Long>? = null, pss: Long = 30_000, rss: Long? = null) = MonitorRead(
        atMs = at, app = CpuRead(1, app, at), core = core?.let { CpuRead(it.first, it.second, at) },
        appPssKb = pss, parts = MemoryParts(3_000, 10_000, 6_000, 9_000, stackKb = 500, otherKb = 1_500, systemKb = 1_500, swapKb = 500), coreRssKb = rss,
    )

    @Test
    fun `a period sums the app and the core, and a restarted core gives no figure`() {
        val p = MonitorPeriod(share)
        p.start(0)
        p.add(read(0, 1000, 50 to 500, pss = 33_000))
        assertNull("one look is no share yet", p.figures.cpuNow)
        p.add(read(5_000, 1040, 50 to 580, pss = 33_400))
        // app 1 %, core 2 %
        assertEquals(3.0, p.figures.cpuNow!!, 1e-9)
        assertEquals(400L, p.figures.pssDeltaKb)
        // the core restarted: no figure from this look, the last one stays, the peak and the average untouched
        p.add(read(10_000, 1080, 51 to 5, pss = 33_000))
        assertEquals(3.0, p.figures.cpuNow!!, 1e-9)
        assertEquals(3.0, p.figures.cpuAverage!!, 1e-9)
        p.add(read(15_000, 1120, 51 to 165))
        assertEquals(5.0, p.figures.cpuNow!!, 1e-9)
        assertEquals(5.0, p.figures.cpuPeak!!, 1e-9)
        assertEquals(4.0, p.figures.cpuAverage!!, 1e-9)
        // no core before or after (the tunnel off): the app alone
        val off = MonitorPeriod(share)
        off.start(0)
        off.add(read(0, 1000))
        off.add(read(5_000, 1080))
        assertEquals(2.0, off.figures.cpuNow!!, 1e-9)
    }

    @Test
    fun `a halt keeps its figures, its clock counts the running time, and no share is taken across it`() {
        val p = MonitorPeriod(share)
        p.start(0)
        p.add(read(0, 1000))
        p.add(read(5_000, 1040))
        p.stop(6_000)
        assertFalse(p.running)
        p.add(read(9_000, 1400))
        assertEquals("a look while halted is not taken", 1.0, p.figures.cpuNow!!, 1e-9)
        assertEquals(6_000L, p.elapsedMs(20_000))
        p.start(20_000)
        // the first look after the halt is a fresh start: 1 400 ticks over the halt make no share
        p.add(read(20_000, 2000))
        assertEquals(1.0, p.figures.cpuNow!!, 1e-9)
        p.add(read(25_000, 2080))
        assertEquals(2.0, p.figures.cpuNow!!, 1e-9)
        assertEquals(11_000L, p.elapsedMs(25_000))
        // «Сброс»: a new period from now, still running
        p.reset(30_000)
        assertTrue(p.running)
        assertNull(p.figures.cpuNow)
        assertEquals(1_000L, p.elapsedMs(31_000))
    }

    @Test
    fun `the sheet writes figures as the board does`() {
        assertEquals("00:42", clock(42_900))
        assertEquals("1:02:05", clock(3_725_000))
        assertEquals("3,1 %", percent(3.14))
        assertEquals("33", megabyteFigure(33 * 1024 + 100))
        assertEquals("3,0", megabyteFigure(3 * 1024))
        assertEquals("+0,4", signedFigure(410))
        assertEquals("−1,2", signedFigure(-1229))
        assertEquals("Gooby · NOTICE", licenceHeading("Gooby-NOTICE.txt"))
        assertEquals("CSQTT · LICENSE", licenceHeading("CSQTT-LICENSE"))
        // a component's own name keeps its hyphens (card p3-prepublish)
        assertEquals("primp-rustls · LICENSE", licenceHeading("primp-rustls-LICENSE"))
        assertEquals("netstack-smoltcp · LICENSE", licenceHeading("netstack-smoltcp-LICENSE"))
    }

    @Test
    fun `the core is named at every look - its memory, running unread, or not running`() {
        // card p3-phone-2 (R1; the operator's shot of 2026-12-15 had no «ядро» line at all)
        val p = MonitorPeriod(share)
        p.start(0)
        p.add(read(0, 1000, 50 to 500, rss = 18_000))
        assertEquals(18_000L, p.figures.coreRssKb)
        assertEquals(true, p.figures.coreRunning)
        p.add(MonitorRead(5_000, CpuRead(1, 1100, 5_000), CpuRead(50, 600, 5_000), 30_000, null, coreRssKb = null, coreRunning = true))
        assertNull(p.figures.coreRssKb)
        assertEquals("a core whose memory /proc did not give", true, p.figures.coreRunning)
        p.add(read(10_000, 1200))
        assertNull(p.figures.coreRssKb)
        assertEquals("no core process", false, p.figures.coreRunning)
    }
}

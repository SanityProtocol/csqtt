package com.csqtt.client

import android.app.ActivityManager
import android.content.Context
import android.os.Debug
import android.os.Process
import android.os.SystemClock
import android.system.Os
import android.system.OsConstants
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

/**
 * «Монитор ресурсов» (P3 B6b-1, board F-Monitor, APP-PLAN K3): what the app and its core take, sampled only while the
 * sheet is open — no overlay, no switch, nothing sampled while nobody looks. The reads are here, the period's figures in
 * [MonitorPeriod]; the sheet runs [MonitorSampler.sample] every [MonitorSampler.EVERY_MS] while it is composed.
 */
internal object MonitorSampler {
    const val EVERY_MS = 5_000L

    /** Samples taken in this process: a device test reads that sampling stops with the sheet. */
    @androidx.annotation.VisibleForTesting
    val taken = AtomicInteger()

    private val ticksPerSecond: Long by lazy { runCatching { Os.sysconf(OsConstants._SC_CLK_TCK) }.getOrDefault(100L).coerceAtLeast(1L) }
    private val cores: Int by lazy {
        runCatching { Os.sysconf(OsConstants._SC_NPROCESSORS_CONF).toInt() }.getOrDefault(0).takeIf { it > 0 }
            ?: Runtime.getRuntime().availableProcessors()
    }

    /**
     * The CPU time the monitor's own memory reads took, in clock ticks, taken out of the app's figure (the review's F3 of
     * B6b-1): the sheet measures the app, not itself.
     */
    @Volatile
    private var ownTicks = 0L

    /**
     * The period of the open sheet, held here across a recreate of the activity (a theme or a font change: the review's
     * F2); the sheet drops it when it closes. A process death ends it, as the plan says.
     */
    @Volatile
    private var sheetPeriod: MonitorPeriod? = null

    fun periodOfTheSheet(): MonitorPeriod = sheetPeriod ?: MonitorPeriod(::share).also { sheetPeriod = it }

    fun sheetClosed() {
        sheetPeriod = null
    }

    /** One look at both processes. Slow ([Debug.getMemoryInfo] takes tens of milliseconds): call it off the main thread. */
    fun sample(context: Context): MonitorRead {
        taken.incrementAndGet()
        val app = Process.myPid()
        val core = TunnelManager.corePid
        val cpuBefore = SystemClock.currentThreadTimeMillis()
        val memory = Debug.MemoryInfo().also { Debug.getMemoryInfo(it) }
        ownTicks += (SystemClock.currentThreadTimeMillis() - cpuBefore) * ticksPerSecond / 1000
        // the clock right before the CPU times, so a slow memory read moves neither
        val nowMs = SystemClock.elapsedRealtime()
        fun stat(name: String): Long = memory.getMemoryStat(name)?.toLongOrNull() ?: 0L
        // the swapped-out pages, proportional: the total PSS counts them past the three public PSS fields
        val swapPssKb = (memory.totalPss - memory.dalvikPss - memory.nativePss - memory.otherPss).toLong().coerceAtLeast(0)
        val parts = MemoryParts(
            javaKb = stat("summary.java-heap"),
            nativeKb = stat("summary.native-heap"),
            graphicsKb = stat("summary.graphics"),
            codeKb = stat("summary.code"),
            // card p3-phone-2 (R1; the operator, 2026-12-15 point 3): the three buckets apart, and the swapped pages out of
            // «Система» — Android's system is the total PSS less the private pages, and the total counts the swapped ones
            stackKb = stat("summary.stack"),
            otherKb = stat("summary.private-other"),
            systemKb = (stat("summary.system") - swapPssKb).coerceAtLeast(0),
            swapKb = swapPssKb,
        )
        return MonitorRead(
            atMs = nowMs,
            app = cpuOf(app, nowMs)?.let { it.copy(ticks = (it.ticks - ownTicks).coerceAtLeast(0)) },
            core = core?.let { cpuOf(it, nowMs) },
            appPssKb = memory.totalPss.toLong().takeIf { it > 0 } ?: pssOf(context),
            parts = parts,
            coreRssKb = core?.let { pid -> readText("/proc/$pid/status")?.let(ProcStat::rssKb) },
            coreRunning = core != null,
        )
    }

    /** [cpuShare] on this phone's clock tick and cores. */
    fun share(earlier: CpuRead?, later: CpuRead?): Double? = cpuShare(earlier, later, ticksPerSecond, cores)

    private fun cpuOf(pid: Int, nowMs: Long): CpuRead? =
        readText("/proc/$pid/stat")?.let(ProcStat::cpuTicks)?.let { CpuRead(pid, it, nowMs) }

    private fun pssOf(context: Context): Long? = runCatching {
        context.getSystemService(ActivityManager::class.java)
            .getProcessMemoryInfo(intArrayOf(Process.myPid())).firstOrNull()?.totalPss?.toLong()
    }.getOrNull()

    private fun readText(path: String): String? = runCatching { File(path).readText() }.getOrNull()
}

/** The CPU time a process had used at [atMs] (elapsedRealtime), in clock ticks. */
internal data class CpuRead(val pid: Int, val ticks: Long, val atMs: Long)

/**
 * The parts of the app's PSS, as Android sums them, in KB: they add up to it. [systemKb] is Android's shared pages without
 * [swapKb], the app's pages swapped out (compressed in memory on a phone), which Android counts in its «system».
 */
internal data class MemoryParts(
    val javaKb: Long,
    val nativeKb: Long,
    val graphicsKb: Long,
    val codeKb: Long,
    val stackKb: Long,
    val otherKb: Long,
    val systemKb: Long,
    val swapKb: Long,
)

/** One look: each process's CPU time (null where it could not be read or the core does not run) and the memory. */
internal data class MonitorRead(
    val atMs: Long,
    val app: CpuRead?,
    val core: CpuRead?,
    val appPssKb: Long?,
    val parts: MemoryParts?,
    val coreRssKb: Long?,
    /** The core runs (its process is known), whether or not its memory could be read. */
    val coreRunning: Boolean = coreRssKb != null,
)

internal object ProcStat {
    /** utime + stime of a /proc/<pid>/stat line: fields 14 and 15, counted after the name, which may hold spaces. */
    fun cpuTicks(stat: String): Long? {
        val rest = stat.substringAfterLast(')', "").trim().split(' ')
        // after «)»: state is field 3, so utime (14) and stime (15) are at 11 and 12
        val user = rest.getOrNull(11)?.toLongOrNull() ?: return null
        val system = rest.getOrNull(12)?.toLongOrNull() ?: return null
        return user + system
    }

    /** VmRSS of a /proc/<pid>/status, in KB. */
    fun rssKb(status: String): Long? =
        status.lineSequence().firstOrNull { it.startsWith("VmRSS:") }?.split(Regex("\\s+"))?.getOrNull(1)?.toLongOrNull()
}

/**
 * The share of the whole processor — every core counted, so it never passes 100 — a process took between two reads.
 * Null where the two reads are not of the same process (the core restarted between them: its ticks start again from
 * zero) or no time passed.
 */
internal fun cpuShare(earlier: CpuRead?, later: CpuRead?, ticksPerSecond: Long, cores: Int): Double? {
    if (earlier == null || later == null || earlier.pid != later.pid) return null
    val wallMs = later.atMs - earlier.atMs
    if (wallMs <= 0 || later.ticks < earlier.ticks || ticksPerSecond <= 0 || cores <= 0) return null
    val cpuMs = (later.ticks - earlier.ticks) * 1000.0 / ticksPerSecond
    return (100.0 * cpuMs / (wallMs * cores)).coerceIn(0.0, 100.0)
}

/**
 * A measuring period of «Монитор ресурсов»: «Сброс» begins a new one, «Стоп» halts it and «Продолжить» goes on with it.
 * Its clock counts only the time it ran; no CPU share is taken across a halt (the first look after it is a fresh start).
 */
internal class MonitorPeriod(private val share: (CpuRead?, CpuRead?) -> Double?) {
    private var last: MonitorRead? = null
    private var runMs = 0L
    private var runningSince: Long? = null
    private var cpuSum = 0.0
    private var cpuCount = 0
    private var firstPssKb: Long? = null

    var figures: MonitorFigures = MonitorFigures()
        private set

    val running: Boolean get() = runningSince != null

    fun start(nowMs: Long) {
        if (runningSince == null) runningSince = nowMs
    }

    fun stop(nowMs: Long) {
        runningSince?.let { runMs += (nowMs - it).coerceAtLeast(0) }
        runningSince = null
        last = null
    }

    /** A new period, running from [nowMs] if this one was. */
    fun reset(nowMs: Long) {
        val wasRunning = running
        last = null
        runMs = 0
        runningSince = if (wasRunning) nowMs else null
        cpuSum = 0.0
        cpuCount = 0
        firstPssKb = null
        figures = MonitorFigures()
    }

    fun elapsedMs(nowMs: Long): Long = runMs + (runningSince?.let { (nowMs - it).coerceAtLeast(0) } ?: 0)

    /**
     * Takes [read] into the period. The CPU figure is the app's and the core's together; a look where the core ran
     * before and after but as another process (restarted) gives none, rather than the app's alone, so a peak or an
     * average never mixes the two.
     */
    fun add(read: MonitorRead) {
        if (!running) return
        val before = last
        last = read
        val appShare = share(before?.app, read.app)
        val coreRan = before?.core != null || read.core != null
        val coreShare = share(before?.core, read.core)
        val cpu = when {
            appShare == null -> null
            !coreRan -> appShare
            coreShare == null -> null
            else -> appShare + coreShare
        }
        if (cpu != null) {
            cpuSum += cpu
            cpuCount++
        }
        if (firstPssKb == null) firstPssKb = read.appPssKb
        val old = figures
        figures = MonitorFigures(
            cpuNow = cpu ?: old.cpuNow,
            cpuPeak = listOfNotNull(old.cpuPeak, cpu).maxOrNull(),
            cpuAverage = if (cpuCount > 0) cpuSum / cpuCount else null,
            appPssKb = read.appPssKb ?: old.appPssKb,
            pssDeltaKb = read.appPssKb?.let { now -> firstPssKb?.let { now - it } } ?: old.pssDeltaKb,
            coreRssKb = read.coreRssKb,
            coreRunning = read.coreRunning,
            parts = read.parts ?: old.parts,
        )
    }
}

/** What the sheet shows of a period; null where nothing was measured yet. */
internal data class MonitorFigures(
    val cpuNow: Double? = null,
    val cpuPeak: Double? = null,
    val cpuAverage: Double? = null,
    val appPssKb: Long? = null,
    val pssDeltaKb: Long? = null,
    val coreRssKb: Long? = null,
    /** Card p3-phone-2 (R1): the core ran at the last look — with no memory read of it, «не прочитать», else «не запущено». */
    val coreRunning: Boolean = false,
    val parts: MemoryParts? = null,
)

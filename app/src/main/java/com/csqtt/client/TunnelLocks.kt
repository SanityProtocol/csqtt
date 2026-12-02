package com.csqtt.client

import android.content.Context
import android.net.wifi.WifiManager
import android.os.PowerManager
import android.os.SystemClock

/**
 * P3 §1.9: what the app holds the phone awake for. The 2.5 app held the CPU and the Wi-Fi radio for the whole
 * connection, because the relay path died within minutes of the phone's sleep, and the phone's battery service said
 * «CSQTT is draining battery in the background». The 2.6 core keeps that path on the phone's own wakes (clock.rs), so
 * the locks are held only while they buy something:
 * - the CPU while a start or a repair is under way, and for a deploy or a check;
 * - the Wi-Fi radio out of its power save for a start or a repair, and while the screen is on (a tap is answered
 *   without the radio's wake-up delay).
 * A tunnel behind a dark screen holds neither, whatever it carries, and the phone sleeps as it does without the app.
 * Neither lock follows a transfer (card p3-battery-locks; until 2026-12-01 both did, from 64 KB in 10 s): an app that
 * plays or downloads behind a dark screen holds the phone awake itself, and the tunnel's lock beside it buys nothing
 * and is counted against the app. That night the lock was held beside a player's while an audiobook played, and the
 * battery service's warning came back. An app with no lock of its own gets its traffic at the phone's wakes, as it
 * does without the VPN. The CPU is not held for the screen: a lit screen keeps it awake by itself.
 *
 * Not thread-safe: the service calls it under its own lock.
 */
internal class TunnelLockPolicy(
    private val workMaxMs: Long = WORK_HOLD_MAX_MS,
) {
    data class Locks(val cpu: Boolean, val wifi: Boolean)

    private var workSinceMs = Long.MIN_VALUE

    /**
     * [nowMs] counts the phone's sleep (elapsedRealtime). [run]: a tunnel run is on and not paused on Wi-Fi. [work]: a
     * start or a repair is under way ([ConnectionState.isWork]). [deploying]: a server's check or a run on it goes on.
     */
    fun decide(
        nowMs: Long,
        run: Boolean,
        screenOn: Boolean,
        work: Boolean,
        deploying: Boolean,
    ): Locks {
        // followed whatever [run] says: a start right after a Wi-Fi pause has its own two minutes
        val working = worksOn(nowMs, work && run)
        return Locks(
            cpu = deploying || working,
            wifi = run && (screenOn || working),
        )
    }

    /**
     * A start or a repair holds the phone awake until it is done, but not for long: a server that is down, or a Wi-Fi
     * that is connected and has no internet, keeps the state at «Переподключение…», and after [workMaxMs] of it the
     * phone may sleep. The core then waits for the tunnel to be wanted (a packet, the screen) before it tries again.
     */
    private fun worksOn(nowMs: Long, work: Boolean): Boolean {
        if (!work) {
            workSinceMs = Long.MIN_VALUE
            return false
        }
        if (workSinceMs == Long.MIN_VALUE) workSinceMs = nowMs
        return nowMs - workSinceMs < workMaxMs
    }

    companion object {
        /** The slowest start or repair seen on a phone took about 45 s (card p3-battery-locks; ten minutes until then). */
        const val WORK_HOLD_MAX_MS = 2 * 60_000L
    }
}

/** The night's record of the CPU lock behind a dark screen: whether it is [held] after a change, and what for. */
internal fun sleepLockLine(held: Boolean, deploying: Boolean): String = when {
    !held -> "[СОН] Туннель в покое: телефон может спать"
    deploying -> "[СОН] Телефон не засыпает: идёт проверка сервера или работа на нём"
    // held, and no check of a server: a start or a repair (TunnelLockPolicy holds the CPU for nothing else)
    else -> "[СОН] Телефон не засыпает: идёт подключение"
}

/**
 * The two locks themselves (P3 §1.9), for the tunnel service: the CPU's and the Wi-Fi radio's. One holder where the
 * 2.5 app had four locks in two services. The CPU's is taken with a time limit and taken again while it is wanted, so
 * a lock never outlives a service that died without letting go by more than the limit.
 */
internal class TunnelLocks(context: Context) {
    private val appContext = context.applicationContext
    private var cpu: PowerManager.WakeLock? = null
    private var cpuExpiresAtMs = 0L
    private var wifi: WifiManager.WifiLock? = null

    val holdsCpu: Boolean
        @Synchronized get() = cpu?.isHeld == true

    val holdsWifi: Boolean
        @Synchronized get() = wifi?.isHeld == true

    /** Takes and lets go so that what is held is [want]. */
    @Synchronized
    fun hold(want: TunnelLockPolicy.Locks) {
        if (want.cpu) holdCpu() else dropCpu()
        if (want.wifi) holdWifi() else dropWifi()
    }

    fun release() = hold(TunnelLockPolicy.Locks(cpu = false, wifi = false))

    private fun holdCpu() {
        val now = SystemClock.elapsedRealtime()
        if (cpu?.isHeld == true && now < cpuExpiresAtMs - CPU_RENEWAL_WINDOW_MS) return
        dropCpu()
        cpu = appContext.getSystemService(PowerManager::class.java)
            ?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, CPU_TAG)
            ?.apply {
                setReferenceCounted(false)
                acquire(CPU_TIMEOUT_MS)
            }
        cpuExpiresAtMs = now + CPU_TIMEOUT_MS
    }

    private fun dropCpu() {
        runCatching { if (cpu?.isHeld == true) cpu?.release() }
        cpu = null
        cpuExpiresAtMs = 0L
    }

    // LOW_LATENCY acts only with the screen on and the app in front, so the deprecated HIGH_PERF mode is kept: it is the
    // one that acts with another app in front, and for a start or a repair behind a dark screen
    @Suppress("DEPRECATION")
    private fun holdWifi() {
        if (wifi?.isHeld == true) return
        wifi = appContext.getSystemService(WifiManager::class.java)
            ?.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, WIFI_TAG)
            ?.apply {
                setReferenceCounted(false)
                acquire()
            }
    }

    private fun dropWifi() {
        runCatching { if (wifi?.isHeld == true) wifi?.release() }
        wifi = null
    }

    companion object {
        const val CPU_TAG = "csqtt:tunnel_cpu"
        const val WIFI_TAG = "csqtt:wifi_perf"
        private const val CPU_TIMEOUT_MS = 10 * 60_000L
        private const val CPU_RENEWAL_WINDOW_MS = 60_000L
    }
}

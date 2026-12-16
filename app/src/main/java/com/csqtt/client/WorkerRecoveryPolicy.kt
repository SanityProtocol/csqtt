package com.csqtt.client

internal class WorkerRecoveryPolicy(
    private val minimumPeak: Int = CsqttConstants.Tunnel.WORKERS_PER_GROUP,
) {
    companion object {
        /** A fall to zero: the core's own repair has this long before the app restarts it. */
        const val CONFIRMATION_MS = 4_000L

        /**
         * Card p3-server-gone (review B's F1): a wake with no stream left — the core makes them again, and a server that went
         * silent in the sleep is said (STATS `waiting`) only once a new stream's handshake met the core's 4 s of silence
         * (session.rs DTLS_SILENT_SERVER) after its allocation: the check waits past both, so the app restarts no core (new
         * VK logins) that would have waited for its server.
         */
        const val AFTER_WAKE_MS = 10_000L

        fun confirmationMs(afterWake: Boolean): Long = if (afterWake) AFTER_WAKE_MS else CONFIRMATION_MS
    }

    private var peak = 0
    private var armedTarget = 0

    @Synchronized
    fun observe(active: Int): Boolean {
        val bounded = active.coerceAtLeast(0)
        peak = maxOf(peak, bounded)
        if (armedTarget != 0 && bounded >= armedTarget) {
            armedTarget = 0
            return true
        }
        return false
    }

    /**
     * Arms the recovery once the run has had its first whole group of streams up — or all of [runCount], for a run of
     * fewer than a group (the slider's first stop is 5; a server may allow as few as 3).
     */
    /**
     * [atMostRuns]: «Динамически» (card p3-dynamic-streams, review F4) — the run holds [runCount] now (its quiet 3, or
     * the most up in this loading), not the most it ever held: armed at that, so a quiet run back at its 3 is never
     * restarted, and one that never grew is armed too.
     */
    @Synchronized
    fun armAtZero(runCount: Int = minimumPeak, atMostRuns: Boolean = false): Int? {
        if (armedTarget != 0) return armedTarget
        if (peak < minOf(minimumPeak, runCount.coerceAtLeast(1))) return null
        armedTarget = if (atMostRuns) minOf(peak, runCount.coerceAtLeast(1)) else peak
        return armedTarget
    }

    /** [holds]: what the run holds when the recovery is due (under «Динамически» it may have gone quiet meanwhile). */
    @Synchronized
    fun shouldRecover(active: Int, target: Int, holds: Int = target): Boolean =
        armedTarget == target && active.coerceAtLeast(0) < minOf(target, holds.coerceAtLeast(1))

    @Synchronized
    fun reset() {
        peak = 0
        armedTarget = 0
    }
}

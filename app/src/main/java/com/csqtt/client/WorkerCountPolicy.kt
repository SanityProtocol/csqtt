package com.csqtt.client

internal object WorkerCountPolicy {
    /**
     * The slider's step, and the fewest streams a profile runs: ten, the core's group — each ten is one VK entry on
     * one hash (the operator, 2026-12-01: «make the step by 10, not by 5»; five, of 2026-11-27, ran half a group).
     */
    const val STEP = 10

    /** Whether [count], as a profile holds it, is «Динамически» (card p3-dynamic-streams). */
    fun dynamic(count: Int): Boolean = count == CsqttConstants.Tunnel.DYNAMIC_STREAMS

    /**
     * «Динамически»'s top for a profile whose subscription gives [power] (review F8): what the slider's line says it
     * grows to (StreamsSlider.dynamicReach, whole tens) — 20, or the power below it (10…100, anything else none).
     */
    fun dynamicTop(power: Int?): Int =
        StreamsSlider.dynamicReach(power?.takeIf { it in STEP..CsqttConstants.Tunnel.MAX_WORKERS } ?: CsqttConstants.Tunnel.MAX_WORKERS)

    /**
     * What a profile may hold: «Динамически» (0, kept as it is), or a whole number of tens, from ten up to [maximum]. The core is started with
     * `-exact-workers`, so the count held is the count that runs. A count stored off the tens — a 5 or a 15 of the
     * builds that stepped by five — reads as the ten under it, ten at least, wherever it is read (the operator,
     * 2026-12-01: «Doesn't matter, nobody using the app yet»): no store step rewrites it.
     */
    fun normalize(
        requested: Int,
        maximum: Int = CsqttConstants.Tunnel.MAX_WORKERS,
    ): Int {
        // «Динамически» is kept as it is held: 0, never a count (card p3-dynamic-streams)
        if (requested == CsqttConstants.Tunnel.DYNAMIC_STREAMS) return requested
        val top = (maximum.coerceAtLeast(STEP) / STEP) * STEP
        return (requested.coerceIn(STEP, top) / STEP) * STEP
    }

    /**
     * What a count ran as before the core was given exact counts: 2.5.3 ran the rest in whole tens, so 18, its
     * stored default, ran as 10 — and fewer than ten as five, which no profile holds any more: ten, the fewest. The
     * store's first step and everything that takes in a count stored then (step 9, an older backup, an older settings
     * file) keep to it: a profile runs what it ran.
     */
    fun wholeGroups(requested: Int): Int {
        val group = CsqttConstants.Tunnel.WORKERS_PER_GROUP
        return if (requested < group) STEP else (requested.coerceAtMost(CsqttConstants.Tunnel.MAX_WORKERS) / group) * group
    }

    fun maximumForHashes(hashCount: Int): Int {
        val count = hashCount.coerceIn(1, CsqttConstants.Tunnel.MAX_VK_HASHES)
        return (count * CsqttConstants.Tunnel.WORKERS_PER_GROUP).coerceAtMost(CsqttConstants.Tunnel.MAX_WORKERS)
    }

    fun maximumForSources(
        linkMode: Boolean,
        linkHashCount: Int,
        autoHashMode: Boolean,
        manualHashCount: Int,
    ): Int = CsqttConstants.Tunnel.MAX_WORKERS

    /**
     * The most streams a profile runs: what the core takes, and in «Свой звонок» ([accountAutoVk]) that way's own limit.
     * Below it nothing caps a count: the zones of [StreamsPlan] colour the slider and warn.
     */
    fun maximum(accountAutoVk: Boolean): Int =
        if (accountAutoVk) CsqttConstants.Tunnel.AUTO_VK_MAX_WORKERS else CsqttConstants.Tunnel.MAX_WORKERS

    fun normalizeForHashes(requested: Int, hashCount: Int): Int =
        normalize(requested, maximumForHashes(hashCount))

    fun normalizeForHashValues(
        requested: Int,
        hashes: Iterable<String>,
        allowRedistribution: Boolean = false,
    ): Int {
        return normalize(requested, CsqttConstants.Tunnel.MAX_WORKERS)
    }

}

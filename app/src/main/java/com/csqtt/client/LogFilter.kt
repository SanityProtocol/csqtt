package com.csqtt.client

/** Which records of «Логи» are shown (APP-PLAN K6; P3 plan «B6a-1 — DESIGN»). */
internal enum class LogLevelFilter { Errors, Normal, Detailed }

/** Where a record of «Логи» comes from: the tunnel and the app, a deploy, VK, Dion (card p3-phone-2, D7). */
internal enum class LogSource { Tunnel, Deploy, Vk, Dion }

/**
 * «Логи»'s filters, pure: a record's source and whether it is a heartbeat, and what a level and a source leave of the log.
 * The source and the heartbeat are read off the record's key and tag, which every writer sets (TunnelManager.updateLog).
 */
internal object LogFilter {
    /**
     * The lines a working connection repeats: the TURN status, the stream probes (TunnelManager's four probe keys — every
     * other «[ПОТОКИ]» line is news: the review's F2 —, and «Динамически»'s grow and shrink at each load and each quiet
     * minute: the operator, 2026-12-11, «Hide under «Обычные»»), the stream count, a stream ready, a stream's DTLS status, the
     * captcha WebView's steps but its result and its hand-over to the manual one (F5), the phone's sleeps and the locks,
     * VK's network probe, the TUN interface's MTU and local network, the core's key, the count of packets the downlink
     * queue let go (item 24 of 2.6.1; that it happened is said once a run and is news), the core's own text on a handshake
     * made again (HandshakeRetries: the calm line beside it is news). Shown under «Подробные» alone. An error is never one.
     */
    private val heartbeatKeys = setOf(
        "stats", "ready", "dtls_status", "sleep", "sleep_lock", "vk_probe", "vpn_mtu", "vpn_lan_bypass", "wrap_status",
        "stream_probe_ping", "stream_probe_ack", "stream_probe_rebind", "stream_probe_all", "stream_load", "stream_idle",
        // the curtain's tile shown again at every change of the state (card p3-samsung-tile); a tap on it is news
        "tile_state",
        "downlink_evicted",
        // «С сервера» asked through the network's DNS (card p3-dns-question): that the answer came that way is news
        "server_dns_ask",
    )
    private val heartbeatPrefixes =
        listOf("turn_permission", "turn_channel", "turn_ready", "turn_refresh", "captcha_wv_", HandshakeRetries.DETAIL_KEY)
    private val captchaNews = setOf("captcha_wv_step_4", "captcha_wv_fallback")

    /** VK's own words that its keys do not say (the review's F4): a refusal at a restore, the server's hashes. */
    private val vkKeys = setOf("err_vk_dns", "server_logins", "connection_credentials_error", "server_hashes")

    fun source(entry: LogEntry): LogSource = when {
        entry.separator -> if (entry.message == LogBook.DEPLOY_LABEL) LogSource.Deploy else LogSource.Tunnel
        entry.key.startsWith("deploy_") -> LogSource.Deploy
        // card p3-phone-2 (D7; the operator, 2026-12-15 point 8, 2026-12-16 «A»): a Dion line is Dion's, before VK's keys — the
        // run's identity line is written under `vk_identity` whichever provider it names
        entry.key.startsWith("dion_") || entry.message.startsWith("[DION") -> LogSource.Dion
        entry.key.startsWith("vk_") || entry.key.startsWith("captcha") || entry.key in vkKeys ||
            entry.message.startsWith("[VK") || entry.message.startsWith("[КАПЧА") -> LogSource.Vk
        else -> LogSource.Tunnel
    }

    fun heartbeat(entry: LogEntry): Boolean =
        !entry.isError && !entry.separator && entry.key !in captchaNews &&
            (entry.key in heartbeatKeys || heartbeatPrefixes.any(entry.key::startsWith))

    private fun levelShows(entry: LogEntry, level: LogLevelFilter): Boolean = when (level) {
        LogLevelFilter.Errors -> entry.isError
        LogLevelFilter.Normal -> !heartbeat(entry)
        LogLevelFilter.Detailed -> true
    }

    /** A record that stands whatever is chosen: the heading of a new process and the reason the one before it ended. */
    private fun always(entry: LogEntry) =
        (entry.separator && entry.message == LogBook.RESTART_LABEL) || entry.key == LogBook.EXIT_KEY

    /**
     * What [level] and [source] (null: every source) leave of [entries], in order. A record is shown under its own heading —
     * a deploy's under the last «Деплой», the tunnel's and VK's under the last «Подключение #N» — put before it when the
     * heading shown last is another (a deploy runs inside a connection: the book's next lines after its heading may be the
     * connection's — the review's F1); a heading shown again is a copy keyed by the record it is put before (`-id`: unique,
     * as a record gets one copy at most, and stable while that record stays in the book — the verify's V3). So «Ошибки» reads
     * as errors under their connection. «Перезапуск приложения» and the reason under it are always kept, and no heading of
     * the process before them is carried past them. Two things are left as the book has them, said (the verify's V1, V2):
     * a record with no heading of its own kind before it — a start refused before any connection began, written after a
     * deploy's lines — stays where it is, its tag naming its source; and «Подробные» with every source is the book itself,
     * where the heartbeat runs between a deploy's lines and a heading put back before each would be every other line.
     */
    fun shown(entries: List<LogEntry>, level: LogLevelFilter, source: LogSource?): List<LogEntry> {
        if (level == LogLevelFilter.Detailed && source == null) return entries
        val out = ArrayList<LogEntry>(entries.size)
        var connection: LogEntry? = null
        var deploy: LogEntry? = null
        var last: LogEntry? = null
        val put = HashSet<Long>()
        for (entry in entries) {
            when {
                always(entry) -> {
                    connection = null
                    deploy = null
                    last = null
                    out += entry
                }
                entry.separator -> if (source(entry) == LogSource.Deploy) deploy = entry else connection = entry
                levelShows(entry, level) && (source == null || source(entry) == source) -> {
                    val heading = if (source(entry) == LogSource.Deploy) deploy else connection
                    if (heading != null && heading !== last) {
                        out += if (put.add(heading.id)) heading else heading.copy(id = -entry.id)
                        last = heading
                    }
                    out += entry
                }
            }
        }
        return out
    }

    /** The record's text as «Логи» shows it beside its source's tag: a bracket tag that only repeats the source goes. */
    fun text(entry: LogEntry): String =
        if (source(entry) == LogSource.Deploy) entry.message.removePrefix(DEPLOY_TAG).trimStart() else entry.message

    private const val DEPLOY_TAG = "[ДЕПЛОЙ]"
}

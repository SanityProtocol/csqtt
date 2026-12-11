package com.csqtt.client

/** Which records of «Логи» are shown (APP-PLAN K6; P3 plan «B6a-1 — DESIGN»). */
internal enum class LogLevelFilter { Errors, Normal, Detailed }

/** Where a record of «Логи» comes from: the tunnel and the app, a deploy, VK. */
internal enum class LogSource { Tunnel, Deploy, Vk }

/**
 * «Логи»'s filters, pure: a record's source and whether it is a heartbeat, and what a level and a source leave of the log.
 * The source and the heartbeat are read off the record's key and tag, which every writer sets (TunnelManager.updateLog).
 */
internal object LogFilter {
    /**
     * The lines a working connection repeats: the TURN status, the stream probes, the stream count, a stream ready, a
     * stream's DTLS status, the captcha WebView's steps, the phone's sleeps and the locks, VK's network probe, the TUN
     * interface's MTU and local network, the core's key. Shown under «Подробные» alone. An error is never one.
     */
    private val heartbeatKeys = setOf(
        "stats", "ready", "dtls_status", "sleep", "sleep_lock", "vk_probe", "vpn_mtu", "vpn_lan_bypass", "wrap_status",
    )
    private val heartbeatPrefixes = listOf("turn_permission", "turn_channel", "turn_ready", "turn_refresh", "stream_probe_", "captcha_wv_")

    fun source(entry: LogEntry): LogSource = when {
        entry.separator -> if (entry.message == LogBook.DEPLOY_LABEL) LogSource.Deploy else LogSource.Tunnel
        entry.key.startsWith("deploy_") -> LogSource.Deploy
        entry.key.startsWith("vk_") || entry.key.startsWith("captcha") || entry.key == "err_vk_dns" ||
            entry.key == "server_logins" || entry.message.startsWith("[VK") || entry.message.startsWith("[КАПЧА") -> LogSource.Vk
        else -> LogSource.Tunnel
    }

    fun heartbeat(entry: LogEntry): Boolean =
        !entry.isError && !entry.separator && (entry.key in heartbeatKeys || heartbeatPrefixes.any(entry.key::startsWith))

    private fun levelShows(entry: LogEntry, level: LogLevelFilter): Boolean = when (level) {
        LogLevelFilter.Errors -> entry.isError
        LogLevelFilter.Normal -> !heartbeat(entry)
        LogLevelFilter.Detailed -> true
    }

    /** A record that stands whatever is chosen: the heading of a new process and the reason the one before it ended. */
    private fun always(entry: LogEntry) =
        (entry.separator && entry.message == LogBook.RESTART_LABEL) || entry.key == LogBook.EXIT_KEY

    /**
     * What [level] and [source] (null: every source) leave of [entries], in order. A heading («Подключение #N»,
     * «Деплой») is kept when a record under it is — up to the next heading — so «Ошибки» reads as errors under their
     * connection; «Перезапуск приложения» and the reason under it are always kept.
     */
    fun shown(entries: List<LogEntry>, level: LogLevelFilter, source: LogSource?): List<LogEntry> {
        if (level == LogLevelFilter.Detailed && source == null) return entries
        val out = ArrayList<LogEntry>(entries.size)
        var heading: LogEntry? = null
        for (entry in entries) {
            when {
                always(entry) -> {
                    heading = null
                    out += entry
                }
                // a heading is its source's: «Деплой» over a deploy's lines, «Подключение #N» over the tunnel's and VK's
                entry.separator -> if (source == null || (source(entry) == LogSource.Deploy) == (source == LogSource.Deploy)) heading = entry
                levelShows(entry, level) && (source == null || source(entry) == source) -> {
                    heading?.let {
                        out += it
                        heading = null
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

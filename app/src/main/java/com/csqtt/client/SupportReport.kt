package com.csqtt.client

import android.os.Build

/**
 * What «Логи» copies and shares: the whole log under a header that says what wrote it and when; no secret is in it (B5g,
 * M-173: every line is redacted as it is recorded).
 */
internal fun logExportText(entries: List<LogEntry>, nowMs: Long = System.currentTimeMillis()): String = LogText.export(
    entries,
    LogText.header(
        appVersion = BuildConfig.VERSION_NAME,
        versionCode = BuildConfig.VERSION_CODE.toLong(),
        androidRelease = Build.VERSION.RELEASE,
        sdk = Build.VERSION.SDK_INT,
        device = "${Build.MANUFACTURER} ${Build.MODEL}",
        nowMs = nowMs,
    ),
)

/**
 * «Собрать отчёт для разработчиков» (P3 B6b-1, F-About): the phone's lines ([deviceLines]), then the log exactly as «Логи»
 * copies it — one way of taking the log, so the report carries no password, token, csqtt link or call hash either —, its
 * oldest records left out where the whole would not fit in an issue (the review's F5).
 */
internal fun supportReport(
    device: String,
    entries: List<LogEntry>,
    limit: Int = REPORT_LIMIT,
    export: (List<LogEntry>) -> String = { logExportText(it) },
): String {
    val whole = device + "\n\n" + export(entries)
    if (whole.length <= limit) return whole
    // the newest records that fit, each measured once (the verify's V2: the whole log was formatted again at every step):
    // a GitHub issue's body takes 65 536 characters, the issue the report is pasted into
    val bare = export(emptyList()).length
    var room = limit - device.length - 2 - leftOut(entries.size).length - bare
    var kept = 0
    for (entry in entries.asReversed()) {
        val size = export(listOf(entry)).length - bare
        if (size > room) break
        room -= size
        kept++
    }
    // a record's size alone and inside the log can differ by its heading: one more out until it fits
    var dropped = entries.size - kept
    while (true) {
        val text = device + "\n\n" + leftOut(dropped) + export(entries.drop(dropped))
        if (text.length <= limit || dropped >= entries.size) return text
        dropped++
    }
}

private fun leftOut(count: Int): String = "… ранние записи лога не вошли: $count. Весь лог — «Логи» → «Поделиться файлом».\n\n"

/** Under GitHub's 65 536 characters of an issue's body, with room for what the user writes above it. */
internal const val REPORT_LIMIT = 60_000

/** The phone and the build, as classic's «Собрать отчёт» wrote them. */
internal fun deviceLines(): String {
    fun known(value: String?) = value.orEmpty().ifBlank { "unknown" }
    val soc = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) "${known(Build.SOC_MANUFACTURER)} / ${known(Build.SOC_MODEL)}" else "n/a"
    return buildString {
        appendLine("Версия приложения: ${BuildConfig.VERSION_NAME}")
        appendLine("Андроид: ${Build.VERSION.RELEASE ?: "?"} (SDK ${Build.VERSION.SDK_INT})")
        appendLine("Устройство: ${known(Build.MANUFACTURER)} / ${known(Build.BRAND)} / ${known(Build.MODEL)}")
        appendLine("Код устройства: ${known(Build.DEVICE)}")
        appendLine("Продукт: ${known(Build.PRODUCT)}")
        appendLine("ABI: ${known(Build.SUPPORTED_ABIS.firstOrNull())}")
        appendLine("Все ABI: ${known(Build.SUPPORTED_ABIS.joinToString())}")
        appendLine("SoC: $soc")
        appendLine("Hardware: ${known(Build.HARDWARE)}")
        appendLine("Board: ${known(Build.BOARD)}")
        appendLine("ROM: ${known(Build.DISPLAY)}")
        appendLine("Build ID: ${known(Build.ID)}")
        appendLine("Build type: ${known(Build.TYPE)}")
        appendLine("Fingerprint: ${known(Build.FINGERPRINT)}")
    }.trim()
}

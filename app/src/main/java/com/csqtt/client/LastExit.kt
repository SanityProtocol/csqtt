package com.csqtt.client

import android.app.ActivityManager
import android.app.Application
import android.app.ApplicationExitInfo
import android.content.Context
import android.os.Build

/**
 * Card p3-battery-locks: why the app's last process ended, as Android recorded it (API 30+), for the one record under
 * «Перезапуск приложения». The app's own crash leaves its line in «Логи»; a process ended any other way left nothing,
 * and a restart behind a dark screen could not be told from another (the night of 2026-12-01: two of them).
 */
internal object LastExit {
    const val MAX_DESCRIPTION = 200
    private val SPACES = Regex("\\s+")

    // Android 17 names two more reasons (SDK 37.2); the SDK this is built with has no constants for them yet
    private const val REASON_MEMORY_LIMITER = 17
    private const val REASON_ANOMALY = 18

    /** One end of a process, as Android keeps it. */
    data class Exit(val process: String, val timeMs: Long, val reason: Int, val status: Int, val description: String?)

    /**
     * The record's text for the process that left a log whose newest record is of [sinceMs]; null when Android keeps
     * no end of that process (and on an Android older than 11).
     */
    fun read(context: Context, sinceMs: Long): String? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null
        return runCatching {
            val exits = context.getSystemService(ActivityManager::class.java)
                .getHistoricalProcessExitReasons(context.packageName, 0, 0)
                .map { Exit(it.processName, it.timestamp, it.reason, it.status, it.description) }
            pick(exits, Application.getProcessName(), sinceMs)
                ?.let { line(it.reason, it.status, it.description, Build.VERSION.SDK_INT) }
        }.getOrNull()
    }

    /**
     * [exits] are Android's records for the package, the newest first. The end of the process that wrote the log is
     * the newest end of the app's [own] process, and only if it came at [sinceMs] or later:
     * - Android files other processes under the package too — a WebView's renderer (the captcha's, the VK sign-in's),
     *   which outlives the app's process by a moment, so its end is the newest record;
     * - a phone that is switched off or restarted ends the process with no record at all, and the newest one left is
     *   then an older process's, from before the log's last records.
     */
    fun pick(exits: List<Exit>, own: String, sinceMs: Long): Exit? =
        exits.firstOrNull { it.process == own }?.takeIf { it.timeMs >= sinceMs }

    /**
     * [reason] and [status] are ApplicationExitInfo's (the status is an exit code or a signal's number); [description]
     * is Android's own word for it, when it gives one: the phone maker's services name themselves there. It is
     * redacted like every record, and cut to [MAX_DESCRIPTION]. [sdk] is the phone's Android.
     */
    fun line(reason: Int, status: Int, description: String?, sdk: Int): String {
        val cause = when (reason) {
            ApplicationExitInfo.REASON_EXIT_SELF -> "приложение завершилось само (код $status)"
            ApplicationExitInfo.REASON_SIGNALED -> "процесс остановлен сигналом $status"
            ApplicationExitInfo.REASON_LOW_MEMORY -> "системе не хватило памяти"
            ApplicationExitInfo.REASON_CRASH -> "сбой приложения"
            ApplicationExitInfo.REASON_CRASH_NATIVE -> "сбой приложения (нативный код)"
            ApplicationExitInfo.REASON_ANR -> "приложение не отвечало"
            ApplicationExitInfo.REASON_INITIALIZATION_FAILURE -> "приложение не запустилось"
            ApplicationExitInfo.REASON_PERMISSION_CHANGE -> "изменились разрешения"
            ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE -> "остановлено системой за расход ресурсов"
            // «Остановить» in the system settings and a swipe out of the recents, whoever asked: a maker's battery
            // service stops an app the same way, and Android records it the same. Before Android 14 it recorded an
            // update of the app so too (and a change of its components' state, which this app never makes)
            ApplicationExitInfo.REASON_USER_REQUESTED ->
                if (sdk >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                    "остановлено или закрыто в недавних"
                } else {
                    "остановлено, закрыто в недавних или обновлено"
                }
            ApplicationExitInfo.REASON_USER_STOPPED -> "остановлен профиль пользователя"
            ApplicationExitInfo.REASON_DEPENDENCY_DIED -> "остановлен связанный процесс"
            ApplicationExitInfo.REASON_OTHER -> "остановлено системой"
            ApplicationExitInfo.REASON_FREEZER -> "остановлено системой при заморозке"
            ApplicationExitInfo.REASON_PACKAGE_STATE_CHANGE -> "приложение отключено или изменено"
            ApplicationExitInfo.REASON_PACKAGE_UPDATED -> "приложение обновлено"
            REASON_MEMORY_LIMITER -> "превышен предел памяти"
            REASON_ANOMALY -> "остановлено системой за аномальный расход ресурсов"
            ApplicationExitInfo.REASON_UNKNOWN -> "неизвестна"
            else -> "неизвестна (код $reason)"
        }
        val said = LogRedaction.redact(description.orEmpty().replace(SPACES, " ").trim()).take(MAX_DESCRIPTION)
        return if (said.isEmpty()) "Причина: $cause" else "Причина: $cause · Android: $said"
    }
}

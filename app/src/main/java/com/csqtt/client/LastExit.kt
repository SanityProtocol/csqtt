package com.csqtt.client

import android.app.ActivityManager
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

    /** The record's text; null when Android has nothing to say (or is older than 11). */
    fun read(context: Context): String? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null
        return runCatching {
            context.getSystemService(ActivityManager::class.java)
                .getHistoricalProcessExitReasons(context.packageName, 0, 1).firstOrNull()
                ?.let { line(it.reason, it.status, it.description) }
        }.getOrNull()
    }

    /**
     * [reason] and [status] are ApplicationExitInfo's (the status is an exit code or a signal's number); [description]
     * is Android's own word for it, when it gives one: the phone maker's services name themselves there. It is
     * redacted like every record, and cut to [MAX_DESCRIPTION].
     */
    fun line(reason: Int, status: Int, description: String?): String {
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
            // service stops an app the same way, and Android records it the same
            ApplicationExitInfo.REASON_USER_REQUESTED -> "остановлено или закрыто в недавних"
            ApplicationExitInfo.REASON_USER_STOPPED -> "остановлен пользователь устройства"
            ApplicationExitInfo.REASON_DEPENDENCY_DIED -> "остановлен связанный процесс"
            ApplicationExitInfo.REASON_OTHER -> "остановлено системой"
            ApplicationExitInfo.REASON_FREEZER -> "остановлено системой при заморозке"
            ApplicationExitInfo.REASON_PACKAGE_STATE_CHANGE -> "приложение отключено или изменено"
            ApplicationExitInfo.REASON_PACKAGE_UPDATED -> "приложение обновлено"
            ApplicationExitInfo.REASON_UNKNOWN -> "неизвестна"
            else -> "неизвестна (код $reason)"
        }
        val said = LogRedaction.redact(description.orEmpty().replace(SPACES, " ").trim()).take(MAX_DESCRIPTION)
        return if (said.isEmpty()) "Причина: $cause" else "Причина: $cause · Android: $said"
    }
}

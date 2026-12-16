package com.csqtt.client

import android.app.ApplicationExitInfo
import com.csqtt.client.LastExit.Exit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Card p3-battery-locks: the record under «Перезапуск приложения» — why Android says the last process ended. */
class LastExitTest {
    private val android17 = 37
    private val own = "com.csqtt.client"
    private val renderer = "com.google.android.webview:sandboxed_process0:org.chromium.content.app.SandboxedProcessService0:0"

    private fun line(reason: Int, status: Int = 0, description: String? = null, sdk: Int = android17) =
        LastExit.line(reason, status, description, sdk)

    private fun exit(process: String, timeMs: Long, reason: Int = ApplicationExitInfo.REASON_OTHER) =
        Exit(process, timeMs, reason, 0, null)

    @Test
    fun `every reason Android names, word for word`() {
        // the Android reference of 2026-12 names nineteen; 17 and 18 came with SDK 37.2 and have no constant here yet
        val words = mapOf(
            ApplicationExitInfo.REASON_UNKNOWN to "неизвестна",
            ApplicationExitInfo.REASON_EXIT_SELF to "приложение завершилось само (код 0)",
            ApplicationExitInfo.REASON_SIGNALED to "процесс остановлен сигналом 0",
            ApplicationExitInfo.REASON_LOW_MEMORY to "системе не хватило памяти",
            ApplicationExitInfo.REASON_CRASH to "сбой приложения",
            ApplicationExitInfo.REASON_CRASH_NATIVE to "сбой приложения (нативный код)",
            ApplicationExitInfo.REASON_ANR to "приложение не отвечало",
            ApplicationExitInfo.REASON_INITIALIZATION_FAILURE to "приложение не запустилось",
            ApplicationExitInfo.REASON_PERMISSION_CHANGE to "изменились разрешения",
            ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE to "остановлено системой за расход ресурсов",
            ApplicationExitInfo.REASON_USER_REQUESTED to "остановлено или закрыто в недавних",
            ApplicationExitInfo.REASON_USER_STOPPED to "остановлен профиль пользователя",
            ApplicationExitInfo.REASON_DEPENDENCY_DIED to "остановлен связанный процесс",
            ApplicationExitInfo.REASON_OTHER to "остановлено системой",
            ApplicationExitInfo.REASON_FREEZER to "остановлено системой при заморозке",
            ApplicationExitInfo.REASON_PACKAGE_STATE_CHANGE to "приложение отключено или изменено",
            ApplicationExitInfo.REASON_PACKAGE_UPDATED to "приложение обновлено",
            17 to "превышен предел памяти",
            18 to "остановлено системой за аномальный расход ресурсов",
        )
        assertEquals((0..18).toList(), words.keys.sorted())
        assertEquals("two reasons read the same", words.size, words.values.distinct().size)
        for ((reason, text) in words) assertEquals("reason $reason", "Причина: $text", line(reason))
        // one Android does not name yet is said by its number
        assertEquals("Причина: неизвестна (код 19)", line(19))
    }

    @Test
    fun `before Android 14 a stop by the user's request was an update's record too`() {
        val reason = ApplicationExitInfo.REASON_USER_REQUESTED
        assertEquals("Причина: остановлено, закрыто в недавних или обновлено", line(reason, sdk = 33))
        assertEquals("Причина: остановлено, закрыто в недавних или обновлено", line(reason, sdk = 30))
        assertEquals("Причина: остановлено или закрыто в недавних", line(reason, sdk = 34))
        // no other reason reads differently there
        for (other in (0..18) - reason) assertEquals("reason $other", line(other, sdk = 37), line(other, sdk = 30))
    }

    @Test
    fun `an exit code and a signal are said with their number`() {
        assertEquals("Причина: приложение завершилось само (код 2)", line(ApplicationExitInfo.REASON_EXIT_SELF, 2))
        assertEquals("Причина: процесс остановлен сигналом 9", line(ApplicationExitInfo.REASON_SIGNALED, 9))
        // elsewhere the status says nothing
        assertEquals("Причина: остановлено системой", line(ApplicationExitInfo.REASON_OTHER, 9))
    }

    @Test
    fun `Android's own description follows, on one line and no longer than its limit`() {
        assertEquals(
            "Причина: остановлено или закрыто в недавних · Android: stop com.csqtt.client due to from pid 1234",
            line(ApplicationExitInfo.REASON_USER_REQUESTED, 0, "  stop com.csqtt.client\n\tdue to   from pid 1234 "),
        )
        for (blank in listOf(null, "", " \n ")) {
            assertEquals("Причина: остановлено системой", line(ApplicationExitInfo.REASON_OTHER, 0, blank))
        }
        val long = line(ApplicationExitInfo.REASON_OTHER, 0, "x".repeat(1_000))
        assertEquals("Причина: остановлено системой · Android: " + "x".repeat(LastExit.MAX_DESCRIPTION), long)
        assertTrue(long.length < LogBook.MAX_TEXT)
    }

    @Test
    fun `the description is redacted like every record`() {
        val said = line(ApplicationExitInfo.REASON_OTHER, 0, "kill: token=vk1.a.SECRET by csqtt://LINK")
        assertFalse(said, "SECRET" in said || "LINK" in said)
        assertTrue(said, LogRedaction.HIDDEN in said)
    }

    @Test
    fun `the end said is the app's own process's, not a WebView renderer's that ended after it`() {
        // the captcha's renderer outlives the app's process by a moment: its record is the newest
        val exits = listOf(
            exit(renderer, 5_010, ApplicationExitInfo.REASON_DEPENDENCY_DIED),
            exit(own, 5_000, ApplicationExitInfo.REASON_LOW_MEMORY),
            exit(own, 1_000, ApplicationExitInfo.REASON_USER_REQUESTED),
        )
        assertEquals(exits[1], LastExit.pick(exits, own, sinceMs = 4_000))
        assertEquals(exits[1], LastExit.pick(exits, own, sinceMs = 5_000))
        // nothing of the app's own among them, or nothing at all
        assertNull(LastExit.pick(listOf(exits[0]), own, sinceMs = 0))
        assertNull(LastExit.pick(emptyList(), own, sinceMs = 0))
    }

    @Test
    fun `an end older than the log's last record is another process's, and is not said`() {
        // the phone was restarted: Android recorded no end for the process that wrote the log up to 9 000, and the
        // newest it keeps is from before
        val exits = listOf(exit(renderer, 5_010), exit(own, 5_000), exit(own, 1_000))
        assertNull(LastExit.pick(exits, own, sinceMs = 9_000))
        assertNull(LastExit.pick(exits, own, sinceMs = 5_001))
        // the first of the app's own in Android's list (its newest, as Android sorts it) is the one judged: no other
        // is taken in its place
        assertNull(LastExit.pick(listOf(exit(own, 100), exit(own, 500)), own, sinceMs = 200))
    }
}

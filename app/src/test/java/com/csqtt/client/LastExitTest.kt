package com.csqtt.client

import android.app.ApplicationExitInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Card p3-battery-locks: the record under «Перезапуск приложения» — why Android says the last process ended. */
class LastExitTest {
    private val reasons = listOf(
        ApplicationExitInfo.REASON_UNKNOWN,
        ApplicationExitInfo.REASON_EXIT_SELF,
        ApplicationExitInfo.REASON_SIGNALED,
        ApplicationExitInfo.REASON_LOW_MEMORY,
        ApplicationExitInfo.REASON_CRASH,
        ApplicationExitInfo.REASON_CRASH_NATIVE,
        ApplicationExitInfo.REASON_ANR,
        ApplicationExitInfo.REASON_INITIALIZATION_FAILURE,
        ApplicationExitInfo.REASON_PERMISSION_CHANGE,
        ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE,
        ApplicationExitInfo.REASON_USER_REQUESTED,
        ApplicationExitInfo.REASON_USER_STOPPED,
        ApplicationExitInfo.REASON_DEPENDENCY_DIED,
        ApplicationExitInfo.REASON_OTHER,
        ApplicationExitInfo.REASON_FREEZER,
        ApplicationExitInfo.REASON_PACKAGE_STATE_CHANGE,
        ApplicationExitInfo.REASON_PACKAGE_UPDATED,
    )

    @Test
    fun `the reasons a night is read for, word for word`() {
        assertEquals("Причина: системе не хватило памяти", LastExit.line(ApplicationExitInfo.REASON_LOW_MEMORY, 0, null))
        assertEquals(
            "Причина: остановлено системой за расход ресурсов",
            LastExit.line(ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE, 0, ""),
        )
        assertEquals(
            "Причина: остановлено или закрыто в недавних",
            LastExit.line(ApplicationExitInfo.REASON_USER_REQUESTED, 0, "  "),
        )
        assertEquals("Причина: остановлено системой", LastExit.line(ApplicationExitInfo.REASON_OTHER, 0, null))
        assertEquals("Причина: сбой приложения", LastExit.line(ApplicationExitInfo.REASON_CRASH, 0, null))
        assertEquals("Причина: приложение не отвечало", LastExit.line(ApplicationExitInfo.REASON_ANR, 0, null))
        assertEquals("Причина: неизвестна", LastExit.line(ApplicationExitInfo.REASON_UNKNOWN, 0, null))
    }

    @Test
    fun `every reason Android names has words of its own`() {
        val lines = reasons.map { LastExit.line(it, 0, null) }
        assertEquals(17, reasons.distinct().size)
        assertEquals("two reasons read the same: $lines", lines.size, lines.distinct().size)
        assertTrue(lines.all { it.startsWith("Причина: ") && it.length > "Причина: ".length })
        // only the unnamed one carries a number in place of words
        assertFalse(lines.any { "(код" in it && "само" !in it })
        assertEquals("Причина: неизвестна (код 99)", LastExit.line(99, 0, null))
    }

    @Test
    fun `an exit code and a signal are said with their number`() {
        assertEquals("Причина: приложение завершилось само (код 2)", LastExit.line(ApplicationExitInfo.REASON_EXIT_SELF, 2, null))
        assertEquals("Причина: процесс остановлен сигналом 9", LastExit.line(ApplicationExitInfo.REASON_SIGNALED, 9, null))
        // elsewhere the status says nothing
        assertEquals("Причина: остановлено системой", LastExit.line(ApplicationExitInfo.REASON_OTHER, 9, null))
    }

    @Test
    fun `Android's own description follows, on one line and no longer than its limit`() {
        assertEquals(
            "Причина: остановлено или закрыто в недавних · Android: stop com.csqtt.client due to from pid 1234",
            LastExit.line(ApplicationExitInfo.REASON_USER_REQUESTED, 0, "  stop com.csqtt.client\n\tdue to   from pid 1234 "),
        )
        val long = LastExit.line(ApplicationExitInfo.REASON_OTHER, 0, "x".repeat(1_000))
        assertEquals("Причина: остановлено системой · Android: " + "x".repeat(LastExit.MAX_DESCRIPTION), long)
        assertTrue(long.length < LogBook.MAX_TEXT)
    }

    @Test
    fun `the description is redacted like every record`() {
        val line = LastExit.line(ApplicationExitInfo.REASON_OTHER, 0, "kill: token=vk1.a.SECRET by csqtt://LINK")
        assertFalse(line, "SECRET" in line || "LINK" in line)
        assertTrue(line, LogRedaction.HIDDEN in line)
    }
}

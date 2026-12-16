package com.csqtt.client

import com.csqtt.client.ui.settings.UpdateLine
import com.csqtt.client.ui.settings.updateLine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** «Проверять автоматически»'s line (P3 B6a-2; the review's F2): a failed check is said as such, never as the last version. */
class UpdateLineTest {
    @Test
    fun `the line says what the last check found`() {
        assertNull(updateLine("2.6.0", "", "", checkedAt = 0L))
        assertEquals(UpdateLine.Latest, updateLine("2.6.0", "v2.6.0", "", checkedAt = 1L))
        assertEquals(UpdateLine.Newer("2.6.1"), updateLine("2.6.0", "v2.6.1", "", checkedAt = 1L))
        // a failed check keeps the version found before it: the failure is said, not «последняя версия»
        assertEquals(UpdateLine.Failed, updateLine("2.6.0", "v2.6.0", "Не удалось проверить", checkedAt = 2L))
        assertEquals(UpdateLine.Failed, updateLine("2.6.0", "", "Не удалось проверить", checkedAt = 2L))
        // a newer release known before the failure is still said
        assertEquals(UpdateLine.Newer("2.6.1"), updateLine("2.6.0", "v2.6.1", "Не удалось проверить", checkedAt = 2L))
    }
}

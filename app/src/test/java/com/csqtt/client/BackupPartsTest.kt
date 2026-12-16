package com.csqtt.client

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** «Все профили (полная копия)» as the master of the four parts (P3 B6a-3; the operator, 2026-11-25 evening). */
class BackupPartsTest {
    @Test
    fun `the master is checked with all four, unchecked with none, «—» between`() {
        assertEquals(true, BackupParts().master)
        assertTrue(BackupParts().all)
        assertEquals(false, BackupParts(false, false, false, false).master)
        assertTrue(BackupParts(false, false, false, false).none)
        for (one in 0 until 4) {
            val parts = BackupParts(one != 0, one != 1, one != 2, one != 3)
            assertNull("one part off", parts.master)
            assertFalse(parts.all || parts.none)
        }
        assertNull(BackupParts(tunnel = true, deploy = false, routes = false, settings = false).master)
    }

    @Test
    fun `a tap on the master checks all four from «—» or none, and clears them from all`() {
        assertEquals(BackupParts(), BackupParts(tunnel = false).masterTapped())
        assertEquals(BackupParts(), BackupParts(false, false, false, false).masterTapped())
        assertEquals(BackupParts(false, false, false, false), BackupParts().masterTapped())
    }
}

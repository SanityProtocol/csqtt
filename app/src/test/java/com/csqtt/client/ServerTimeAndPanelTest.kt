package com.csqtt.client

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Card p3-phone-2: a server's running time from its check (D9, point 7) and a local-only panel's address (D11, point 6). */
class ServerTimeAndPanelTest {
    @Test
    fun `the age is counted on from the check, never frozen at it`() {
        val checkedAt = 1_795_501_700L
        // read as 30 s at the check, looked at two days later: «2 дня», not «меньше минуты»
        assertEquals(30L + 2 * 86_400L, ServerTexts.ageNow(30L, checkedAt, checkedAt + 2 * 86_400L))
        assertEquals("2 дня", ServerTexts.uptime(ServerTexts.ageNow(30L, checkedAt, checkedAt + 2 * 86_400L)!!))
        assertEquals("a clock behind the check takes nothing off", 30L, ServerTexts.ageNow(30L, checkedAt, checkedAt - 600))
        assertEquals("no check time: the age as read", 30L, ServerTexts.ageNow(30L, 0L, checkedAt))
        assertNull(ServerTexts.ageNow(null, checkedAt, checkedAt))
        assertEquals(checkedAt - 30L, ServerTexts.startedAt(30L, checkedAt))
        assertNull(ServerTexts.startedAt(30L, 0L))
    }

    @Test
    fun `«Подробнее» says when the server started, with its restarts`() {
        val box = Reports.box(Reports.fixture("ours-byhand-noble"))
        val install = box.entries.single { it.installation.name == "sanity-csqtt-vkcard.service" }.installation
        val up = checkNotNull(install.uptimeSeconds) { "the fixture's server has its age" }
        val details = instanceDetails(install, box.checkedAt) { ms -> "at ${ms / 1000}" }.toMap()
        assertEquals("at ${box.checkedAt - up}", details["Запущен"]?.substringBefore(" ·"))
        // no time given: the age, as before
        assertEquals(ServerTexts.uptime(up), instanceDetails(install).toMap()["Запущен"]?.substringBefore(" ·"))
    }

    @Test
    fun `a panel on its server alone is opened at 127_0_0_1 with its port and secret path`() {
        assertEquals("https://127.0.0.1:57223/ja5qaz3o8lpm/", PanelAccess("https://157.228.66.67:57223/ja5qaz3o8lpm/", "admin", "x").localUrl())
        assertEquals("https://127.0.0.1:443/p/", PanelAccess("https://[2001:db8::1]:443/p/", "admin", "x").localUrl())
        assertEquals("not a URL: left as it is", "panel", PanelAccess("panel", "admin", "x").localUrl())
    }
}

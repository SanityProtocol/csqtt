package com.csqtt.client

import android.service.quicksettings.Tile
import com.csqtt.client.ui.design.Tone
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The tile, the widget and the tunnel's notice follow one state (P3 B6b-3, F-TileWidget, F-Notifications; §1.3): the tile's
 * state and icon, the widget's words and tone, the notice's words and tone, per connection state.
 */
class TileWidgetStateTest {
    private val all = listOf(
        ConnectionState.Idle, ConnectionState.Preparing, ConnectionState.Connecting, ConnectionState.Connected(20),
        ConnectionState.Reconnecting, ConnectionState.WaitingForNetwork, ConnectionState.PausedOnWifi, ConnectionState.PausedForWork,
        ConnectionState.Stopping, ConnectionState.CaptchaNeeded, ConnectionState.ServerNotResponding, ConnectionState.Failed("x"),
    )

    @Test
    fun `the tile is on while the power is, unavailable while it stops, and shows the pause in its icon`() {
        for (state in all) {
            val expected = when {
                state is ConnectionState.Stopping -> Tile.STATE_UNAVAILABLE
                state.powerIsOn -> Tile.STATE_ACTIVE
                else -> Tile.STATE_INACTIVE
            }
            assertEquals("$state", expected, tileStateFor(state))
            assertEquals("$state", if (state.paused) R.drawable.ic_stat_pause else R.drawable.ic_stat_c, tileIconFor(state))
        }
    }

    @Test
    fun `the widget says the state's word and the button what a tap does`() {
        assertEquals(WidgetLook("Отключено", "Включить", true, Tone.Off), widgetLook(ConnectionState.Idle))
        assertEquals(WidgetLook("Подключено", "Отключить", false, Tone.Working), widgetLook(ConnectionState.Connected(20)))
        assertEquals(WidgetLook("Нужна капча", "Решить", false, Tone.NeedsYou), widgetLook(ConnectionState.CaptchaNeeded))
        assertEquals(WidgetLook("Пауза Wi-Fi", "Возобновить", true, Tone.NeedsYou), widgetLook(ConnectionState.PausedOnWifi))
        assertEquals(WidgetLook("Пауза", "Возобновить", true, Tone.NeedsYou), widgetLook(ConnectionState.PausedForWork))
        assertEquals("a failed run is off, its cause on the stop notice and Home", widgetLook(ConnectionState.Idle), widgetLook(ConnectionState.Failed("x")))
    }

    @Test
    fun `two states with one word draw the widget alike`() {
        // the widget is redrawn when the state's word changes (TunnelManager): what it draws must follow the word alone
        for ((_, states) in all.groupBy { it.label }) {
            assertEquals(states.toString(), 1, states.map(::widgetLook).toSet().size)
        }
    }

    @Test
    fun `a state's tone is its disc's, one mapping with Home's C`() {
        assertEquals(Tone.Off, noticeTone(ConnectionState.Idle))
        assertEquals(Tone.Off, noticeTone(ConnectionState.Failed("x")))
        for (working in listOf(ConnectionState.Preparing, ConnectionState.Connecting, ConnectionState.Connected(3), ConnectionState.Reconnecting,
            ConnectionState.WaitingForNetwork, ConnectionState.ServerNotResponding, ConnectionState.Stopping)) {
            assertEquals("$working", Tone.Working, noticeTone(working))
        }
        for (needsYou in listOf(ConnectionState.CaptchaNeeded, ConnectionState.PausedOnWifi, ConnectionState.PausedForWork)) {
            assertEquals("$needsYou", Tone.NeedsYou, noticeTone(needsYou))
        }
    }

    @Test
    fun `the tunnel's notice says each state as the board does`() {
        val connected = tunnelNoticeFor(ConnectionState.Connected(18), "↓ 1 МБ/с", shown = 18, running = 20)
        assertEquals(TunnelNotice("Подключено · потоки 18 / 20", "↓ 1 МБ/с", Tone.Working, captcha = false, paused = false), connected)
        assertEquals("all up, still said (the operator, Q2: «always»)", "Подключено · потоки 20 / 20",
            tunnelNoticeFor(ConnectionState.Connected(20), "", 20, 20).title)
        val wifi = tunnelNoticeFor(ConnectionState.PausedOnWifi, "anything", 0, 20)
        assertEquals(TunnelNotice("Пауза Wi-Fi", WIFI_PAUSE_LINE, Tone.NeedsYou, captcha = false, paused = true), wifi)
        val work = tunnelNoticeFor(ConnectionState.PausedForWork, "", 0, 20, "Пауза · работа на сервере" to "VPN вернётся…")
        assertEquals(TunnelNotice("Пауза · работа на сервере", "VPN вернётся…", Tone.NeedsYou, captcha = false, paused = true), work)
        val captcha = tunnelNoticeFor(ConnectionState.CaptchaNeeded, "", 0, 20)
        assertTrue(captcha.captcha && !captcha.paused && captcha.text == CAPTCHA_LINE)
        // card p3-server-gone (Q2 «A»): the word, Home's line, the working tone (nothing needs the user), «Отключить»
        assertEquals(
            TunnelNotice("Ожидание сервера", SERVER_WAIT_LINE, Tone.Working, captcha = false, paused = false),
            tunnelNoticeFor(ConnectionState.WaitingForServer, "anything", 0, 20),
        )
        // the operator chose one line for both (Q2 «A»): the notice's is Home's string, word for word
        val home = Regex("""<string name="home_hint_server_waiting">([^<]*)</string>""")
            .find(java.io.File("src/main/res/values/strings.xml").readText())?.groupValues?.get(1)
        assertEquals(SERVER_WAIT_LINE, home)
        val start = tunnelNoticeFor(ConnectionState.Preparing, "", 0, 20)
        assertEquals("a start says the state it enters", "Подключение…", start.title)
        assertFalse(start.captcha || start.paused)
        // with no network known (no list rule: the app reads no name), the pause names none and needs no lock-screen copy
        assertEquals("Пауза Wi-Fi", wifi.title)
        assertEquals(null, wifi.publicTitle)
    }

    @Test
    fun `a Wi-Fi pause names its network, and the lock screen's copy does not`() {
        // card p3-notices-look (the operator, 2026-12-13: «Пауза Wi-Fi · home wifi»; «Name it, Android decides»)
        val named = tunnelNoticeFor(ConnectionState.PausedOnWifi, "", 0, 20, wifi = "home wifi")
        assertEquals(TunnelNotice("Пауза Wi-Fi · home wifi", WIFI_PAUSE_LINE, Tone.NeedsYou, false, true, publicTitle = "Пауза Wi-Fi"), named)
        assertEquals(null, tunnelNoticeFor(ConnectionState.PausedOnWifi, "", 0, 20, wifi = " ").publicTitle)
        // only the Wi-Fi's pause names it: a connected run, a server's pause or a captcha on the same network do not
        // a check while paused: a name read later, another listed network or none any more posts the notice again
        assertEquals("home wifi" to true, pausedNetworkAfter(null, "home wifi"))
        assertEquals("office" to true, pausedNetworkAfter("home wifi", "office"))
        assertEquals(null to true, pausedNetworkAfter("home wifi", null))
        assertEquals("home wifi" to false, pausedNetworkAfter("home wifi", "home wifi"))
        for (state in listOf(ConnectionState.Connected(20), ConnectionState.PausedForWork, ConnectionState.CaptchaNeeded, ConnectionState.Preparing)) {
            val notice = tunnelNoticeFor(state, "", 20, 20, wifi = "home wifi")
            assertFalse("$state", notice.title.contains("home wifi"))
            assertEquals("$state", null, notice.publicTitle)
        }
    }

    @Test
    fun `a notice is posted again when its body or its run's start changes, not only its title and line`() {
        // the review's F4: the throttle compares what tells two notices apart; the profile's name is in the body alone
        val notice = tunnelNoticeFor(ConnectionState.Connected(20), "↓ 1 МБ/с", 20, 20)
        val a = NoticeParts(notice, "Хельсинки", 1_000L)
        assertFalse(a.said == NoticeParts(notice, "Дом", 1_000L).said)
        assertFalse(a.said == NoticeParts(notice, "Хельсинки", 9_000L).said)
        assertEquals(a.said, NoticeParts(notice, "Хельсинки", 1_000L).said)
    }

    @Test
    fun `the widget's whole row needs more room at a larger font`() {
        // the verify's V2: «Сервер не отвечает» beside «Отключить» and the fixed parts, at the font's size
        assertEquals(298, widgetFullFromDp(1.0f))
        assertEquals(355, widgetFullFromDp(1.3f))
    }
}

package com.csqtt.client

import com.csqtt.client.Store253Snapshots.load
import com.csqtt.client.ui.design.Tone
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Card p3-proxy-screens: what the screens and the notification say of «Только прокси». */
class ProxyScreensTest {
    private val access = ProxyAccess(27789, "proxy-password-1")
    private val connected = ConnectionState.Connected(3)

    private fun install(params: TunnelParams?) = TunnelManager::class.java
        .getDeclaredMethod("installRun", RunRead::class.java, TunnelParams::class.java).apply { isAccessible = true }
        .invoke(TunnelManager, null, params)

    private fun params(proxy: ProxyAccess?) =
        TunnelParams(peer = "203.0.113.7:56000", vkHashes = "a", workersPerHash = 10, port = 9000, connectionPassword = "tunnel", proxy = proxy)

    // ---- the line under «Подключено»

    @Test
    fun `it waits for another app until one logs in`() {
        val run = RunFront(access)
        assertEquals(ProxyNote.Waits, ProxyMode.note(connected, run, client = false, news = null))
        assertNull(ProxyMode.note(connected, run, client = true, news = null))
        assertNull("the VPN mode says nothing of it", ProxyMode.note(connected, RunFront(null), client = false, news = null))
        assertNull(ProxyMode.note(connected, null, client = false, news = null))
        for (state in listOf(ConnectionState.Connecting, ConnectionState.WaitingForNetwork, ConnectionState.PausedOnWifi, ConnectionState.Idle)) {
            assertNull(state.toString(), ProxyMode.note(state, run, client = false, news = null))
        }
    }

    @Test
    fun `a new port or password is said by the run that opened with it`() {
        val run = RunFront(access)
        assertEquals(ProxyNote.NewPort(27789), ProxyMode.note(connected, run, client = false, news = ProxyNews(access, port = true)))
        assertEquals(ProxyNote.NewPassword, ProxyMode.note(connected, run, client = false, news = ProxyNews(access, port = false)))
        // «Новый пароль» during a run: this one still opens with the old password
        val next = ProxyNews(access.copy(password = "proxy-password-2"), port = false)
        assertEquals(ProxyNote.Waits, ProxyMode.note(connected, run, client = false, news = next))
        assertNull(ProxyMode.note(connected, run, client = true, news = next))
    }

    @Test
    fun `the run's mode is shown while it is on`() {
        try {
            install(params(access))
            assertEquals(RunFront(access), TunnelManager.front.value)
            assertTrue(TunnelManager.proxyShown.value)
            TunnelManager.proxyClient.value = true
            install(params(null))
            assertFalse(TunnelManager.proxyShown.value)
            assertFalse("a new run has had no app yet", TunnelManager.proxyClient.value)
        } finally {
            install(null)
        }
        assertNull(TunnelManager.front.value)
        assertFalse("with no run, the stored switch: off here", TunnelManager.proxyShown.value)
    }

    @Test
    fun `one line carries all four`() {
        assertEquals("socks5://csqtt:proxy-password-1@127.0.0.1:27789", ProxyMode.line(access))
        assertFalse(ProxyNews(access, port = true).toString().contains(access.password))
        assertFalse(RunFront(access).toString().contains(access.password))
    }

    // ---- the stops

    private fun stop(cause: String, proxy: Boolean = true) =
        homeNotices(ConnectionState.Failed(cause), true, null, false, null, proxy = proxy).filterIsInstance<HomeNotice.Stopped>().single()

    @Test
    fun `each stop has the button that ends it`() {
        val taken = stop(StopCause.proxyPort("port_busy", 27788))
        assertEquals(27789, taken.takePort)
        assertTrue(taken.portTaken)
        assertEquals(R.string.proxy_stop_taken_text, proxyStopText(taken))
        val closed = stop(StopCause.proxyPort("invalid", 27788))
        assertEquals(27789, closed.takePort)
        assertFalse(closed.portTaken)
        assertEquals(R.string.proxy_stop_closed_text, proxyStopText(closed))
        val lost = stop(StopCause.PROXY_PASSWORD)
        assertTrue(lost.newPassword)
        assertNull(lost.takePort)
        assertEquals(R.string.proxy_stop_password_text, proxyStopText(lost))

        assertNull(proxyStopText(stop(StopCause.VPN_REVOKED)))
        // the mode was switched off after the stop: its button would start a VPN
        for (cause in listOf(taken, closed, lost).map { it.cause }) {
            val vpn = stop(cause, proxy = false)
            assertNull(proxyStopText(vpn))
            assertFalse(vpn.portTaken || vpn.newPassword || vpn.takePort != null)
        }
    }

    @Test
    fun `the offered port is always one a run may open`() {
        assertEquals(27789, ProxyMode.nextPort(27788))
        assertEquals(27788, ProxyMode.nextPort(65535))
        assertEquals(27788, ProxyMode.nextPort(80))
        assertEquals(65535, ProxyMode.nextPort(65534))
    }

    @Test
    fun `a new password takes the place of one that cannot be read`() {
        val prefs = load("""{"strings": {"proxy_password": "lost"}, "ints": {"proxy_port": 27790}, "booleans": {"proxy_mode": true}, "longs": {}}""")
        val decrypt = { stored: String? -> stored?.takeIf { it.startsWith("enc:") }?.removePrefix("enc:") }
        assertEquals("", SettingsStore.readProxy(prefs, decrypt)!!.password)
        SettingsStore.renewProxyPassword(prefs) { "enc:$it" }
        val first = SettingsStore.readProxy(prefs, decrypt)!!
        assertEquals(27790, first.port)
        assertEquals(16, first.password.length)
        SettingsStore.renewProxyPassword(prefs) { "enc:$it" }
        assertNotEquals(first.password, SettingsStore.readProxy(prefs, decrypt)!!.password)
    }

    // ---- the wait

    @Test
    fun `a wait says whose network it is`() {
        fun waits(state: ConnectionState, reason: PhysicalNetworkPauseReason?, proxy: Boolean = true) =
            homeNotices(state, true, null, false, null, proxy = proxy, proxyWaits = reason).filterIsInstance<HomeNotice.ProxyWaits>()
        val waiting = ConnectionState.WaitingForNetwork
        assertEquals(listOf(HomeNotice.ProxyWaits(ProxyWait.OtherVpn)), waits(waiting, PhysicalNetworkPauseReason.OTHER_VPN))
        assertEquals(listOf(HomeNotice.ProxyWaits(ProxyWait.Blocked)), waits(waiting, PhysicalNetworkPauseReason.BLOCKED))
        assertTrue("no network at all", waits(waiting, null).isEmpty())
        assertTrue(waits(connected, PhysicalNetworkPauseReason.OTHER_VPN).isEmpty())
        assertTrue(waits(waiting, PhysicalNetworkPauseReason.OTHER_VPN, proxy = false).isEmpty())
    }

    /** The operator, 2026-12-30: «Ожидание сети» is wrong when the phone has a network and the other VPN is in the way. */
    @Test
    fun `every place that says the state says what to do instead`() {
        val waiting = ConnectionState.WaitingForNetwork
        assertNull(ProxyWait.of(waiting, null))
        assertNull(ProxyWait.of(waiting, PhysicalNetworkPauseReason.OFFLINE))
        assertNull("the wait is over", ProxyWait.of(connected, PhysicalNetworkPauseReason.OTHER_VPN))
        assertEquals("Ожидание сети", widgetLook(waiting, null).word)
        assertEquals("Ожидание сети", TunnelLook.of(waiting).label)
        for (reason in listOf(PhysicalNetworkPauseReason.OTHER_VPN, PhysicalNetworkPauseReason.BLOCKED)) {
            val wait = ProxyWait.of(waiting, reason)!!
            assertEquals(widgetLook(waiting).copy(word = wait.short), widgetLook(waiting, wait))
            assertEquals(TunnelLook.of(waiting).copy(label = wait.short), TunnelLook.of(waiting, wait))
            assertFalse(wait.short, wait.short.contains("сет"))
        }
        assertEquals("Исключите CSQTT из другого VPN", ProxyWait.OtherVpn.word)
        assertEquals("Выключите «Блокировать соединения без VPN»", ProxyWait.Blocked.word)
    }

    // ---- the notification

    @Test
    fun `the notification of a proxy names it and keeps the VPN's words out`() {
        fun notice(state: ConnectionState, proxy: Boolean, waits: PhysicalNetworkPauseReason? = null) = tunnelNoticeFor(
            state, "", 3, 3, work = WorkPause.NOTICE_TITLE to WorkPause("обновление", "Хельсинки").notice, wifi = "Дом", proxy = proxy, waits = waits,
        )
        val states = listOf(
            ConnectionState.Connecting, connected, ConnectionState.WaitingForServer, ConnectionState.WaitingForNetwork, ConnectionState.PausedOnWifi,
            ConnectionState.PausedForWork, ConnectionState.CaptchaNeeded, ConnectionState.Stopping,
        )
        for (state in states) {
            val vpn = notice(state, proxy = false)
            val proxy = notice(state, proxy = true)
            assertEquals("Прокси · ${vpn.title}", proxy.title)
            assertEquals(vpn.publicTitle?.let { "Прокси · $it" }, proxy.publicTitle)
            assertFalse("$state: ${proxy.text}", proxy.text.contains("VPN"))
            assertEquals(vpn.tone, proxy.tone)
            assertTrue(proxy.proxy && !vpn.proxy)
            assertNull(proxy.guide)
        }
        assertEquals("Прокси вернётся, когда телефон уйдёт из этой сети", notice(ConnectionState.PausedOnWifi, proxy = true).text)
        assertEquals("VPN вернётся, когда телефон уйдёт из этой сети", notice(ConnectionState.PausedOnWifi, proxy = false).text)

        val other = notice(ConnectionState.WaitingForNetwork, proxy = true, waits = PhysicalNetworkPauseReason.OTHER_VPN)
        assertEquals("Исключите CSQTT из другого VPN", other.title)
        assertEquals("Сейчас CSQTT идёт через него и не может подключиться. Когда исключите, подключится сам.", other.text)
        assertEquals("Как исключить", other.guide)
        assertEquals(Tone.NeedsYou, other.tone)
        val blocked = notice(ConnectionState.WaitingForNetwork, proxy = true, waits = PhysicalNetworkPauseReason.BLOCKED)
        assertEquals("Выключите «Блокировать соединения без VPN»", blocked.title)
        assertEquals("Как настроить", blocked.guide)
        assertTrue(other.proxy && blocked.proxy)
    }
}

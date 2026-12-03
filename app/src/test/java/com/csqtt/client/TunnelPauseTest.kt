package com.csqtt.client

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * P3 B4b-2: «Приостановить туннель» and the paused «Главная» (the operator, 2026-12-02 and 2026-12-03): a pause holds
 * while either of its causes does; the switch is offered only over the server the tunnel connects to; «Главная» says
 * what a pause is for; the server's refusal of the password is the one refusal «Обновить с сервера» answers.
 */
class TunnelPauseTest {
    @Test
    fun `a pause holds while the Wi-Fi or a server's work wants it, and ends only when neither does`() {
        val (none, pause, resume) = Triple(WifiAutoPauseAction.NONE, WifiAutoPauseAction.PAUSE, WifiAutoPauseAction.RESUME)
        // the phone left its Wi-Fi during the server's work: the work's pause stays
        assertEquals(none, pauseAction(wifi = false, work = true, desiredRunning = true, paused = true))
        // the work ended on a Wi-Fi that pauses: the Wi-Fi's pause stays
        assertEquals(none, pauseAction(wifi = true, work = false, desiredRunning = true, paused = true))
        assertEquals(resume, pauseAction(wifi = false, work = false, desiredRunning = true, paused = true))
        assertEquals(pause, pauseAction(wifi = false, work = true, desiredRunning = true, paused = false))
        assertEquals(pause, pauseAction(wifi = true, work = false, desiredRunning = true, paused = false))
        assertEquals(none, pauseAction(wifi = false, work = false, desiredRunning = true, paused = false))
        // a stop asks nothing back, whatever either wants
        for (paused in listOf(false, true)) assertEquals(none, pauseAction(wifi = true, work = true, desiredRunning = false, paused = paused))
    }

    @Test
    fun `a server's work is said by its work and its VPS`() {
        val update = WorkPause.of(Work.Update, "Хельсинки")
        assertEquals("Работа на сервере «Хельсинки»", update.home)
        assertEquals("VPN вернётся, когда обновление на «Хельсинки» закончится", update.notice)
        assertEquals("Пауза · работа на сервере", WorkPause.NOTICE_TITLE)
        assertEquals(
            listOf("перезапуск", "удаление", "удаление", "восстановление", "починка"),
            listOf(Work.Restart, Work.Remove, Work.RemoveWithStore, Work.Restore, Work.Repair).map { WorkPause.of(it, "x").work },
        )
    }

    @Test
    fun `the switch is offered over the server the tunnel runs on, or while the run holds it paused`() {
        assertTrue(pauseRowShown(listOf(2, 5), runsOn = 5, asked = false))
        assertFalse("another server of the VPS", pauseRowShown(listOf(2, 5), runsOn = 7, asked = false))
        assertFalse("«Создать новый», «Исправить»: no profile is on what they work on", pauseRowShown(emptyList(), runsOn = 5, asked = false))
        assertFalse("off, or paused for the Wi-Fi", pauseRowShown(listOf(5), runsOn = null, asked = false))
        assertTrue("paused for this run: the switch to bring it back", pauseRowShown(listOf(5), runsOn = null, asked = true))
    }

    @Test
    fun `the tunnel runs on its profile while it is on, and neither paused nor stopping`() {
        for (state in listOf(ConnectionState.Connected(2), ConnectionState.Connecting, ConnectionState.WaitingForNetwork, ConnectionState.Reconnecting)) {
            assertEquals("$state", 3, tunnelRunsOn(state, 3))
        }
        for (state in listOf(
            ConnectionState.Idle, ConnectionState.Stopping, ConnectionState.PausedOnWifi, ConnectionState.PausedForWork, ConnectionState.Failed("x"),
        )) {
            assertNull("$state", tunnelRunsOn(state, 3))
        }
        assertNull("no run's profile yet", tunnelRunsOn(ConnectionState.Connected(2), -1))
    }

    @Test
    fun `«имя сети неизвестно» is said only once it lasts - never in the moment a Wi-Fi joins or is left`() {
        val rules = WifiRules(enabled = true, rule = WifiRule.ONLY_CHECKED, checked = setOf("Дом"), saved = setOf("Дом"))
        assertFalse(wifiStatusOf(rules, WifiDecision.NAME_UNKNOWN, null, null, lasting = false).nameUnknown)
        assertTrue(wifiStatusOf(rules, WifiDecision.NAME_UNKNOWN, null, null, lasting = true).nameUnknown)
        assertFalse(wifiStatusOf(rules, WifiDecision.PAUSE, "Дом", null, lasting = true).nameUnknown)
        assertEquals(WifiRule.ONLY_CHECKED, wifiStatusOf(rules, WifiDecision.NONE, null, null, lasting = false).rule)
        assertEquals(WifiRule.ALL, wifiStatusOf(rules.copy(enabled = false), WifiDecision.NONE, null, null, lasting = false).rule)
        assertEquals("Кафе", wifiStatusOf(rules, WifiDecision.STAY, "Кафе", "Кафе", lasting = false).offer)

        // the operator's reports on 2.6.0 (2026-12-03): a saved Wi-Fi joining is reported before Android gives its name, and
        // a Wi-Fi left is Android's default a moment after the callback lost it — neither is said
        val settle = NameUnknownSettle()
        val wait = NameUnknownSettle.SETTLE_MS
        assertEquals("the first moment: not said, asked again in a while", false to true, settle.update(unknown = true, nowMs = 1_000))
        assertEquals(false to false, settle.update(unknown = true, nowMs = 1_000 + wait - 1))
        assertEquals("the name came: nothing said, the moment forgotten", false to false, settle.update(unknown = false, nowMs = 2_000))
        assertEquals(false to true, settle.update(unknown = true, nowMs = 10_000))
        // it lasted: said, and from then on while it lasts
        assertEquals(true to false, settle.update(unknown = true, nowMs = 10_000 + wait))
        assertEquals(true to false, settle.update(unknown = true, nowMs = 60_000))
        assertEquals(false to false, settle.update(unknown = false, nowMs = 61_000))
    }

    @Test
    fun `only the server's refusal of the password is answered from the server`() {
        assertEquals(StopCause.PASSWORD_REFUSED, StopCause.passwordRefused("FATAL_AUTH: неверный пароль подключения"))
        assertEquals(
            StopCause.PASSWORD_REFUSED,
            StopCause.passwordRefused("[ВОРКЕР #3] Ошибка подключения, изолированный повтор через 1s: AUTH_RETRY: неверный пароль подключения"),
        )
        for (other in listOf("FATAL_AUTH: срок действия пароля истёк", "FATAL_AUTH: аккаунт деактивирован", "FATAL_AUTH: достигнут лимит устройств для этого пароля")) {
            assertNull(other, StopCause.passwordRefused(other))
        }
        val fix = PasswordFix.FromServer(3, 7)
        fun stopped(state: ConnectionState, fix: PasswordFix?) =
            homeNotices(state, true, null, false, null, null, passwordFix = fix).filterIsInstance<HomeNotice.Stopped>().single()
        assertEquals(fix, stopped(ConnectionState.Failed(StopCause.PASSWORD_REFUSED), fix).fix)
        assertEquals(PasswordFix.NoSsh, stopped(ConnectionState.Failed(StopCause.PASSWORD_REFUSED), PasswordFix.NoSsh).fix)
        assertNull("another stop's cause is not the password's", stopped(ConnectionState.Failed(StopCause.DEVICE_LIMIT), fix).fix)
    }

    @Test
    fun `the core's own refusal of the password is the run's cause in the app's words - the event comes first`() {
        // the core says it by its fatal event before any line of its log (rust-client session.rs: handshake_rejected), and
        // the run keeps its first cause: the review's F1 of p3-b4b2-pause
        for (mode in listOf(null, CsqttConstants.VkAutoHash.MODE_AUTO_JS, CsqttConstants.VkAutoHash.MODE_MANUAL)) {
            assertEquals(
                "$mode", CoreFatal.Stop(StopCause.PASSWORD_REFUSED),
                RunKeeps.onFatal("handshake_rejected", "FATAL_AUTH: неверный пароль подключения", mode, tokenFromLink = false),
            )
        }
        assertEquals(CoreFatal.Stop(StopCause.DEVICE_LIMIT), RunKeeps.onFatal("handshake_rejected", "FATAL_AUTH: достигнут лимит устройств для этого пароля", null, false))
        assertEquals(CoreFatal.Stop("FATAL_AUTH: срок действия пароля истёк"), RunKeeps.onFatal("handshake_rejected", "FATAL_AUTH: срок действия пароля истёк", null, false))
    }

    @Test
    fun `«Возобновить» holds on a Wi-Fi until the phone has left it - by the callback and by the default network`() {
        val marks = setOf("wifi-1")
        assertEquals(marks, marksKept(marks, reported = setOf("wifi-1"), default = null))
        // the callback lost it, and Android still gives it as the default: not left yet (the review's F2)
        assertEquals(marks, marksKept(marks, reported = emptySet(), default = "wifi-1"))
        assertEquals(emptySet<String>(), marksKept(marks, reported = emptySet(), default = null))
        // the next visit is another network: it is not marked
        assertEquals(emptySet<String>(), marksKept(marks, reported = setOf("wifi-2"), default = "wifi-2"))
    }

    @Test
    fun `«Главная» says what a pause is for`() {
        val work = WorkPause("обновление", "Хельсинки")
        assertEquals(listOf<HomeNotice>(HomeNotice.PausedFor(work)), homeNotices(ConnectionState.PausedForWork, true, null, false, null, null, pausedFor = work))
        // a Wi-Fi's pause says its network, as before; a cause left over says nothing over another state
        val wifi = WifiStatus(WifiRule.ONLY_CHECKED, name = "Дом")
        assertEquals(listOf<HomeNotice>(HomeNotice.PausedOn("Дом")), homeNotices(ConnectionState.PausedOnWifi, true, wifi, false, null, null, pausedFor = null))
        assertEquals(emptyList<HomeNotice>(), homeNotices(ConnectionState.Connected(3), true, null, false, null, null, pausedFor = work))
    }
}

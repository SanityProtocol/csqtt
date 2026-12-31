package com.csqtt.client

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/** «Логи»'s filters (P3 B6a-1, APP-PLAN K6): the source and the heartbeat of a record, what a level and a source leave. */
class LogFilterTest {
    private var id = 0L
    private fun line(key: String, message: String, isError: Boolean = false, level: LogLevel? = null) =
        LogEntry(++id, id, key, message, isError = isError, level = level)
    private fun heading(label: String) = LogEntry(++id, id, LogBook.SECTION_KEY, label, separator = true)

    @Test
    fun `a record's source is read off its key and its tag`() {
        assertEquals(LogSource.Deploy, LogFilter.source(line("deploy_3_00001", "[ДЕПЛОЙ] Проверка сервера")))
        assertEquals(LogSource.Deploy, LogFilter.source(heading(LogBook.DEPLOY_LABEL)))
        assertEquals(LogSource.Vk, LogFilter.source(line("vk_identity", "Вход: гость")))
        assertEquals(LogSource.Vk, LogFilter.source(line("captcha_done", "[КАПЧА] Капча решена ✓")))
        assertEquals(LogSource.Vk, LogFilter.source(line("general_error_1", "[VK JS] Звонок VK создан ✓")))
        assertEquals(LogSource.Vk, LogFilter.source(line("err_vk_dns", "[СЕТЬ] DNS до VK недоступен: login.vk.ru", isError = true)))
        assertEquals(LogSource.Vk, LogFilter.source(line("server_logins", "[OK] Логины с сервера получены · групп 2")))
        // the same VK refusal at a restore as at a start, and the server's hashes (the review's F4)
        assertEquals(LogSource.Vk, LogFilter.source(line("connection_credentials_error", "Не удалось получить доступ VK", isError = true)))
        assertEquals(LogSource.Vk, LogFilter.source(line("server_hashes", "Хеши с сервера получены: 3")))
        assertEquals(LogSource.Tunnel, LogFilter.source(line("run_start", "[ЗАПУСК] UDP · потоки: 20")))
        assertEquals(LogSource.Tunnel, LogFilter.source(line("turn_refresh_status", "[TURN] Refresh")))
        assertEquals(LogSource.Tunnel, LogFilter.source(heading("Подключение #3")))
    }

    @Test
    fun `every Dion line is Dion's, the identity line under VK's key too, and a VK line stays VK's`() {
        // card p3-phone-2 (D7; the operator, 2026-12-15 point 8: «[VK] [DION] Вход: гость Dion»)
        assertEquals(LogSource.Dion, LogFilter.source(line("vk_identity", vkIdentityLine(TunnelEventParser.Event.Identity("guest", ""), "", dion = true))))
        assertEquals(LogSource.Vk, LogFilter.source(line("vk_identity", vkIdentityLine(TunnelEventParser.Event.Identity("guest", ""), "", dion = false))))
        for (key in listOf("dion_room_made", "dion_refreshed", "dion_lost", "dion_page", "dion_no_room", "dion_own_room_dead")) {
            assertEquals(key, LogSource.Dion, LogFilter.source(line(key, "[DION] …")))
        }
        // the core's lines and the app's move, written under keys of their own
        assertEquals(LogSource.Dion, LogFilter.source(line("event_error_VK_TEAMS_RESTART", "[DION] Dion не пустил гостя — переподключение через VK", isError = true)))
        assertEquals(LogSource.Dion, LogFilter.source(line("process_restart", "[DION] Переподключение через Dion")))
        assertEquals(LogSource.Dion, LogFilter.source(line("provider_dion", providerLine(TunnelEventParser.Event.Provider("dion", "")))))
        assertEquals(LogSource.Vk, LogFilter.source(line("provider_vk", providerLine(TunnelEventParser.Event.Provider("vk", "")))))
        assertEquals(LogSource.Tunnel, LogFilter.source(heading(LogBook.RESTART_LABEL)))
    }

    @Test
    fun `the heartbeat is what a working connection repeats, never an error or a heading`() {
        for (key in listOf("stats", "ready", "dtls_status", "sleep", "sleep_lock", "vk_probe", "vpn_mtu", "vpn_lan_bypass",
            "wrap_status", "turn_permission_status", "turn_channel_status", "turn_ready_status", "turn_refresh_status",
            "stream_probe_ping", "stream_probe_ack", "stream_probe_rebind", "stream_probe_all", "stream_load", "stream_idle", "captcha_wv_step_1",
            "captcha_wv_auto_step", "tile_state", "downlink_evicted", "dtls_try_7")) {
            assertTrue(key, LogFilter.heartbeat(line(key, "x")))
        }
        // every other «[ПОТОКИ]» line is news (the review's F2): it says why «Динамически» does not shrink
        assertFalse(LogFilter.heartbeat(line("stream_probe_${"Сервер старше 2.6.0 не закрыв".hashCode()}", "[ПОТОКИ] Сервер старше 2.6.0 не закрывает отпущенные потоки")))
        // the captcha WebView's result and its hand-over to the manual one are news too (F5)
        assertFalse(LogFilter.heartbeat(line("captcha_wv_step_4", "[КАПЧА WBV] Капча решена ✓")))
        assertFalse(LogFilter.heartbeat(line("captcha_wv_fallback", "[КАПЧА WBV] 2 таймаута авто, открыт ручной WebView")))
        assertFalse(LogFilter.heartbeat(line("stream_probe_restart", "[ПОТОКИ] Перезапуск", isError = true)))
        assertFalse(LogFilter.heartbeat(line("captcha_wv_err", "[КАПЧА WBV] Таймаут WebView", isError = true)))
        assertFalse(LogFilter.heartbeat(line("turn_error_77", "[TURN] allocation failed", isError = true)))
        // a stream's try made again is news under «Обычные» (card p3-calm-retries); a log kept by an older app reads as it was
        assertFalse(LogFilter.heartbeat(line("stream_retry_7", "Поток 7: нет ответа, пробуем ещё раз")))
        assertFalse(LogFilter.heartbeat(line("dtls_err_7", "[DTLS] Поток 7: рукопожатие не состоялось", isError = true)))
        for (key in listOf("run_start", "probe", "network_pause", "vk_identity", "deploy_1_00001", "circuit_breaker",
            "server_call", "server_ice", "tile_tap", "tile_added", "tile_removed", "downlink_burst")) {
            assertFalse(key, LogFilter.heartbeat(line(key, "x")))
        }
        assertFalse(LogFilter.heartbeat(heading("Подключение #1")))
    }

    @Test
    fun `everything shown is the log itself`() {
        val log = listOf(heading("Подключение #1"), line("stats", "[СЕТЬ] Активных: 3"), line("run_start", "UDP"))
        assertSame(log, LogFilter.shown(log, LogLevelFilter.Detailed, null))
    }

    @Test
    fun `«Обычные» leaves the heartbeat out and keeps the story`() {
        val c1 = heading("Подключение #1")
        val start = line("run_start", "[ЗАПУСК] UDP")
        val refresh = line("turn_refresh_status", "[TURN] Refresh")
        val stats = line("stats", "[СЕТЬ] Активных: 20")
        val stop = line("circuit_breaker", "[СТОП] Войдите в VK заново", isError = true)
        assertEquals(listOf(c1, start, stop), LogFilter.shown(listOf(c1, start, refresh, stats, stop), LogLevelFilter.Normal, null))
    }

    @Test
    fun `«Ошибки» reads as the errors under their headings, and a heading with none under it goes`() {
        val c1 = heading("Подключение #1")
        val ok1 = line("run_start", "UDP")
        val c2 = heading("Подключение #2")
        val ok2 = line("run_start", "TCP")
        val error = line("circuit_breaker", "[СТОП] Сервер не отвечает", isError = true)
        val c3 = heading("Подключение #3")
        val log = listOf(c1, ok1, c2, ok2, error, c3, line("ready", "[ВОРКЕР] Поток готов ✓"))
        assertEquals(listOf(c2, error), LogFilter.shown(log, LogLevelFilter.Errors, null))
    }

    @Test
    fun `a record is shown under its own heading, a deploy run inside a connection whatever the source chosen (the review's F1)`() {
        val c1 = heading("Подключение #1")
        val deploy = heading(LogBook.DEPLOY_LABEL)
        val checkFailed = line("deploy_1_00002", "[ДЕПЛОЙ] SSH: вход не удался", isError = true)
        val stop = line("circuit_breaker", "[СТОП] Сервер не отвечает", isError = true)
        val refused = line("vk_account_refused", "VK не принял аккаунт", isError = true)
        val log = listOf(c1, line("run_start", "UDP"), deploy, line("deploy_1_00001", "[ДЕПЛОЙ] Проверка"), checkFailed, stop, refused)
        // the connection's errors after the deploy's heading are under the connection's — never under «Деплой»
        assertEquals(listOf(deploy, checkFailed, c1, stop, refused), LogFilter.shown(log, LogLevelFilter.Errors, null))
        // the connection's heading shown before the deploy's comes again after it: a copy, its id its own
        val early = line("vpn_start_error", "Ошибка запуска VPN", isError = true)
        val again = LogFilter.shown(listOf(c1, early, deploy, checkFailed, stop), LogLevelFilter.Errors, null)
        assertEquals(listOf(c1.id, early.id, deploy.id, checkFailed.id, -stop.id, stop.id), again.map { it.id })
        assertEquals(c1.message, again[4].message)
        assertTrue(again[4].separator)
        assertEquals("the list's keys are unique", again.size, again.map { it.id }.toSet().size)
    }

    @Test
    fun `a new process's heading and the reason the one before ended stand under any filter`() {
        val restart = heading(LogBook.RESTART_LABEL)
        val exit = line(LogBook.EXIT_KEY, "Приложение закрыто системой: не хватило памяти")
        val c1 = heading("Подключение #1")
        val log = listOf(line("deploy_1_00001", "[ДЕПЛОЙ] Проверка"), restart, exit, c1, line("run_start", "UDP"))
        assertEquals(listOf(restart, exit), LogFilter.shown(log, LogLevelFilter.Errors, LogSource.Vk))
        assertEquals(listOf(restart, exit), LogFilter.shown(log, LogLevelFilter.Errors, null))
    }

    @Test
    fun `a source keeps its own headings — «Деплой» over a deploy's lines, a connection's over the tunnel's and VK's`() {
        val c1 = heading("Подключение #1")
        val start = line("run_start", "UDP")
        val deploy = heading(LogBook.DEPLOY_LABEL)
        val check = line("deploy_1_00001", "[ДЕПЛОЙ] Проверка сервера 203.0.113.5")
        // the connection goes on while the deploy runs: its lines come under the deploy's heading in the book
        val vk = line("vk_identity", "Вход: гость")
        val pause = line("network_pause", "Ожидание сети")
        val log = listOf(c1, start, deploy, check, vk, pause)
        assertEquals(listOf(deploy, check), LogFilter.shown(log, LogLevelFilter.Normal, LogSource.Deploy))
        assertEquals(listOf(c1, start, pause), LogFilter.shown(log, LogLevelFilter.Normal, LogSource.Tunnel))
        assertEquals(listOf(c1, vk), LogFilter.shown(log, LogLevelFilter.Normal, LogSource.Vk))
        // every source: the connection's lines after the deploy's come under the connection's heading again
        assertEquals(
            listOf(c1.id, start.id, deploy.id, check.id, -vk.id, vk.id, pause.id),
            LogFilter.shown(log, LogLevelFilter.Normal, null).map { it.id },
        )
    }

    @Test
    fun `a deploy's own tag is not said twice beside its source's, every other tag stays`() {
        assertEquals("Проверка сервера", LogFilter.text(line("deploy_1_00001", "[ДЕПЛОЙ] Проверка сервера")))
        assertEquals("[TURN] Refresh", LogFilter.text(line("turn_refresh_status", "[TURN] Refresh")))
        assertEquals("[VK JS] Звонок VK создан ✓", LogFilter.text(line("vk_js_call_progress", "[VK JS] Звонок VK создан ✓")))
    }
}

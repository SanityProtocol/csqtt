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
        assertEquals(LogSource.Tunnel, LogFilter.source(line("run_start", "[ЗАПУСК] UDP · потоки: 20")))
        assertEquals(LogSource.Tunnel, LogFilter.source(line("turn_refresh_status", "[TURN] Refresh")))
        assertEquals(LogSource.Tunnel, LogFilter.source(heading("Подключение #3")))
        assertEquals(LogSource.Tunnel, LogFilter.source(heading(LogBook.RESTART_LABEL)))
    }

    @Test
    fun `the heartbeat is what a working connection repeats, never an error or a heading`() {
        for (key in listOf("stats", "ready", "dtls_status", "sleep", "sleep_lock", "vk_probe", "vpn_mtu", "vpn_lan_bypass",
            "wrap_status", "turn_permission_status", "turn_channel_status", "turn_ready_status", "turn_refresh_status",
            "stream_probe_ping", "stream_probe_123", "captcha_wv_step_1")) {
            assertTrue(key, LogFilter.heartbeat(line(key, "x")))
        }
        assertFalse(LogFilter.heartbeat(line("stream_probe_restart", "[ПОТОКИ] Перезапуск", isError = true)))
        assertFalse(LogFilter.heartbeat(line("captcha_wv_err", "[КАПЧА WBV] Таймаут WebView", isError = true)))
        assertFalse(LogFilter.heartbeat(line("turn_error_77", "[TURN] allocation failed", isError = true)))
        for (key in listOf("run_start", "probe", "network_pause", "vk_identity", "deploy_1_00001", "circuit_breaker")) {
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
        assertEquals(log, LogFilter.shown(log, LogLevelFilter.Normal, null))
    }

    @Test
    fun `a deploy's own tag is not said twice beside its source's, every other tag stays`() {
        assertEquals("Проверка сервера", LogFilter.text(line("deploy_1_00001", "[ДЕПЛОЙ] Проверка сервера")))
        assertEquals("[TURN] Refresh", LogFilter.text(line("turn_refresh_status", "[TURN] Refresh")))
        assertEquals("[VK JS] Звонок VK создан ✓", LogFilter.text(line("vk_js_call_progress", "[VK JS] Звонок VK создан ✓")))
    }
}

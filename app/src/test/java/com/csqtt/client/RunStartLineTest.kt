package com.csqtt.client

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Card p3-apply-bar: «Логи» say what each connection started with, so that a log can show which settings a connection
 * ran on (the operator changed TCP to UDP without reconnecting, travelled, and the log could not say the trip was still
 * on TCP). And the two rules the service and the picker ask: when a change of the VPN settings is the running tunnel's
 * to take, and what the notification says of a reconnect.
 */
class RunStartLineTest {
    private val tcp = CsqttConstants.Tunnel.TURN_TRANSPORT_TCP_TLS
    private val hash = "h".repeat(20)

    private fun params(
        transport: String = CsqttConstants.Tunnel.DEFAULT_TURN_TRANSPORT,
        dpi: DpiSplitMode = DpiSplitMode.OFF,
        srtp: String = CsqttConstants.SrtpMode.AUTO,
        authMode: String = CsqttConstants.VkAuth.MODE_CALLS,
        hashMode: String = CsqttConstants.VkAutoHash.MODE_MANUAL,
        hashes: String = hash,
        streams: Int = 20,
    ) = TunnelParams(
        peer = "203.0.113.5:46000", vkHashes = hashes, workersPerHash = streams, port = 0, turnTransport = transport,
        dpiSplit = dpi, srtpMode = srtp, vkAuthMode = authMode, vkHashMode = hashMode,
    )

    @Test
    fun `the server's new hashes are for the next connection, and a run of the own call says it does not use them`() {
        val js = CsqttConstants.VkAutoHash.MODE_AUTO_JS
        val next = "[СЕРВЕР] Новые ссылки на звонки с сервера: 3 — применятся при следующем подключении"
        assertEquals(next, ownerHashesLine(3, params()))
        assertEquals(next, ownerHashesLine(3, params(authMode = CsqttConstants.VkAuth.MODE_ACCOUNT)))
        assertEquals(next, ownerHashesLine(3, null))
        assertEquals(
            "[СЕРВЕР] Новые ссылки на звонки с сервера: 1 — свой звонок их не использует",
            ownerHashesLine(1, params(hashMode = js, authMode = CsqttConstants.VkAuth.MODE_AUTO_JS)),
        )
    }

    @Test
    fun `a UDP connection says its transport, streams, SRTP and way to VK`() {
        assertEquals("[ЗАПУСК] UDP · потоки: 20 · SRTP: DTLS-SRTP · звонки: по ссылкам · авторизация: свой аккаунт", runStartLine(params(), 20))
    }

    @Test
    fun `a TCP connection says its DPI level too, whichever it is`() {
        assertEquals(
            "[ЗАПУСК] TCP · обход DPI: средняя · потоки: 40 · SRTP: DTLS-SRTP · звонки: по ссылкам · авторизация: свой аккаунт",
            runStartLine(params(transport = tcp, dpi = DpiSplitMode.MEDIUM), 40),
        )
        assertTrue(runStartLine(params(transport = tcp), 20).contains("обход DPI: выкл"))
        assertTrue(runStartLine(params(transport = tcp, dpi = DpiSplitMode.LIGHT), 20).contains("обход DPI: лёгкая"))
        assertTrue(runStartLine(params(transport = tcp, dpi = DpiSplitMode.HEAVY), 20).contains("обход DPI: тяжёлая"))
        // over UDP nothing is split, whatever level the profile holds: the line does not name one
        assertFalse(runStartLine(params(dpi = DpiSplitMode.HEAVY), 20).contains("DPI"))
    }

    @Test
    fun `SRTP and the way to VK are named as the screen names them`() {
        assertTrue(runStartLine(params(srtp = CsqttConstants.SrtpMode.WRAP), 20).contains("SRTP: WRAP-SRTP"))
        assertTrue(runStartLine(params(srtp = CsqttConstants.SrtpMode.DTLS), 20).contains("SRTP: DTLS-SRTP"))
        // the creds of «Капча», a way until the store's step 14, are «По хешам»: no line says «капча» of a way
        assertTrue(runStartLine(params(authMode = CsqttConstants.VkAuth.MODE_CAPTCHA), 20).endsWith("звонки: по ссылкам · авторизация: свой аккаунт"))
        assertTrue(runStartLine(params(), 20).endsWith("звонки: по ссылкам · авторизация: свой аккаунт"))
        assertTrue(runStartLine(params(hashMode = CsqttConstants.VkAutoHash.MODE_AUTO_API), 20).endsWith("звонки: по ссылкам · авторизация: свой аккаунт"))
        val around = params(authMode = CsqttConstants.VkAuth.MODE_AUTO_JS, hashMode = CsqttConstants.VkAutoHash.MODE_AUTO_JS)
        assertTrue(runStartLine(around, 20).endsWith("звонки: свой звонок · авторизация: свой аккаунт"))
        // the creds of «Свой звонок» over hashes of another kind are started as the plain calls (coreAuthMode), and said so
        assertTrue(runStartLine(params(authMode = CsqttConstants.VkAuth.MODE_AUTO_JS), 20).endsWith("звонки: по ссылкам · авторизация: свой аккаунт"))
    }

    @Test
    fun `the line carries no address, password or hash`() {
        val line = runStartLine(params(), 20)
        assertFalse(line.contains("203.0.113.5"))
        assertFalse(line.contains(hash))
        // and nothing the log's redaction would cut out of it
        assertEquals(line, LogRedaction.redact(line))
    }

    @Test
    fun `the streams said are the ones the core is asked for`() {
        // the count on the command line and the count in the log are one reading
        val two = params(hashes = "$hash,${"g".repeat(20)}", streams = 40)
        assertEquals(listOf(hash, "g".repeat(20)), coreHashes(two))
        assertEquals(
            WorkerCountPolicy.normalizeForHashValues(40, coreHashes(two), false),
            coreStreams(two),
        )
        // «Свой звонок» has one call of its own, whatever the list holds
        val autoVk = params(hashes = "", hashMode = CsqttConstants.VkAutoHash.MODE_AUTO_JS, streams = 30)
        assertEquals(WorkerCountPolicy.normalizeForHashValues(30, emptyList(), true), coreStreams(autoVk))
        assertEquals(CsqttConstants.Tunnel.MAX_VK_HASHES, coreHashes(params(hashes = (1..12).joinToString(",") { "hash$it".padEnd(20, 'x') })).size)
    }

    // ---- «Переподключить»

    @Test
    fun `the notification names a reconnect onto the run's own profile, and a switch onto another`() {
        assertEquals("Переподключение…", ProfileSwitch.notice(target = 2, runProfile = 2))
        assertEquals("Переключение профиля…", ProfileSwitch.notice(target = 3, runProfile = 2))
        assertEquals("Переключение профиля…", ProfileSwitch.notice(target = null, runProfile = 2))
    }

    /**
     * Card p3-dynamic-streams: «Динамически» (0 in the slider's key) starts the core with its top and `-dynamic-workers`
     * — 20 on «Потоки», 3 a link on «Потоки на ссылку» — and the log says so; a number starts it as before.
     */
    @Test
    fun `a dynamic profile starts the core at its top with the flag, and the log says it`() {
        val dynamic = params(streams = CsqttConstants.Tunnel.DYNAMIC_STREAMS)
        assertTrue(coreDynamic(dynamic))
        assertEquals(20, coreStreams(dynamic))
        val command = coreBaseCommand("/native/libclient.so", dynamic, coreStreams(dynamic), CsqttConstants.VkAuth.MODE_CALLS)
        assertEquals(listOf("-n", "20", "-exact-workers", "-dynamic-workers"), command.subList(command.indexOf("-n"), command.indexOf("-n") + 4))
        assertTrue(runStartLine(dynamic, coreStreams(dynamic)).contains("потоки: динамически, до 20"))
        // review F8: a subscription node's power below 20 is the top
        val node = dynamic.copy(dynamicTop = 10)
        assertEquals(10, coreStreams(node))
        assertEquals(20, coreStreams(dynamic.copy(dynamicTop = 40)))
        // a number: no flag, the count as held
        val fixed = params(streams = 40)
        assertFalse(coreDynamic(fixed))
        assertFalse(coreBaseCommand("/native/libclient.so", fixed, coreStreams(fixed), CsqttConstants.VkAuth.MODE_CALLS).contains("-dynamic-workers"))
        // «По ссылкам»: «Потоки на ссылку» decides, 3 a link at the top; «Потоки» does not
        val links = "a".repeat(20) + "," + "b".repeat(20)
        val account = params(authMode = CsqttConstants.VkAuth.MODE_ACCOUNT, hashes = links, streams = 40).copy(streamsPerHash = 0)
        assertTrue(coreDynamic(account))
        assertEquals(6, coreStreams(account))
        val accountCommand = coreBaseCommand("/native/libclient.so", account, coreStreams(account), CsqttConstants.VkAuth.MODE_ACCOUNT)
        assertTrue(accountCommand.contains("-dynamic-workers"))
        assertEquals("3", accountCommand[accountCommand.indexOf("-streams-per-hash") + 1])
        val accountFixed = account.copy(streamsPerHash = 5, workersPerHash = 0)
        assertFalse(coreDynamic(accountFixed))
        assertEquals(10, coreStreams(accountFixed))
    }
}

package com.csqtt.client

import com.csqtt.deploy.ssh.HostKeyPins
import com.csqtt.deploy.ssh.SshAuth
import com.csqtt.deploy.ssh.SshError
import com.csqtt.deploy.ssh.SshSession
import com.csqtt.deploy.ssh.SshTarget
import com.sun.net.httpserver.HttpsServer
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.Collections
import kotlin.concurrent.thread

/** Card p3-ssh-via-vpn: which way the app's own connections go, with a test in the core's place (its port and its CONNECT). */
class TunnelDialTest {
    private val asked = Collections.synchronizedList(mutableListOf<String>())
    private val dialler = TunnelDial.dialler
    private val servers = mutableListOf<HttpsServer>()

    @After
    fun back() {
        TunnelDial.dialler = dialler
        TunnelDial.core = null
        TunnelDial.forget()
        servers.forEach { it.stop(0) }
    }

    private fun answers(answer: (host: String, port: Int) -> Dialled) {
        TunnelDial.dialler = { host, port -> asked += "$host:$port"; answer(host, port) }
    }

    private fun head(input: InputStream): String {
        val head = StringBuilder()
        while (!head.endsWith("\r\n\r\n")) head.append(input.read().also { check(it >= 0) }.toChar())
        return head.toString()
    }

    /** The core's port: one connection, a CONNECT, a 200, then [to]. */
    private fun pipe(to: Int, ip: String = "203.0.113.7", firstWordAfterMs: Long = 0): Dialled.Open {
        val door = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        thread(isDaemon = true) {
            runCatching {
                door.accept().use { app ->
                    door.close()
                    check(head(app.getInputStream()).startsWith("CONNECT "))
                    app.getOutputStream().write("HTTP/1.1 200 OK\r\n\r\n".toByteArray())
                    Socket("127.0.0.1", to).use { server ->
                        val up = thread(isDaemon = true) { runCatching { app.getInputStream().copyTo(server.getOutputStream()); server.shutdownOutput() } }
                        runCatching {
                            val word = ByteArray(16 * 1024).let { it.copyOf(server.getInputStream().read(it)) }
                            Thread.sleep(firstWordAfterMs)
                            app.getOutputStream().write(word)
                            server.getInputStream().copyTo(app.getOutputStream()); app.shutdownOutput()
                        }
                        up.join(5_000)
                    }
                }
            }
        }
        return Dialled.Open(ip, door.localPort)
    }

    private fun https(answer: (path: String) -> Pair<Int, String>): Pair<Int, MutableList<String>> {
        val paths = Collections.synchronizedList(mutableListOf<String>())
        val server = SubscriptionTestServers.https()
        server.createContext("/") { exchange ->
            exchange.requestBody.readBytes()
            paths += exchange.requestMethod + " " + exchange.requestURI.path
            val (status, text) = answer(exchange.requestURI.path)
            if (status in 300..399) exchange.responseHeaders.add("Location", text)
            val bytes = text.toByteArray()
            exchange.sendResponseHeaders(status, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()
        servers += server
        return server.address.port to paths
    }

    private val body = """{"ok": true, "group": {"name": "Pinned", "items": [
        {"name": "N", "link": "csqtt://connect?v=2&host=203.0.113.40&peer=46000&password=secret"}]}}"""

    private fun fetch(url: String, trust: SubscriptionTrust = SubscriptionTestServers.pinnedOnFirstUse) = runBlocking { SubscriptionImporter.fetch(url, trust) }

    @Test
    fun `a subscription whose server is silent through the tunnel waits for it once, not for each of its five addresses`() {
        val (port, paths) = https { 404 to "" }
        answers { _, _ -> Dialled.Failed("timeout") }
        assertTrue(fetch("https://127.0.0.1:$port/s/token") is SubscriptionFetchResult.Failure)
        assertEquals(paths.toString(), 5, paths.size)
        assertEquals(listOf("127.0.0.1:$port"), asked)
        // the next refresh asks again
        fetch("https://127.0.0.1:$port/s/token")
        assertEquals(2, asked.size)
    }

    @Test
    fun `a redirect to another host is dialled for itself`() {
        val (last, lastPaths) = https { 200 to body }
        val (first, _) = https { 302 to "https://panel.fixture.invalid:$last/sub" }
        // the first server answers only directly, the second only through the tunnel (its name is nowhere in the DNS)
        answers { host, port -> if (host == "panel.fixture.invalid") pipe(port) else Dialled.Failed("refused") }
        // the pin covers the subscription's own server alone, so the second one's certificate is the platform's to refuse
        val result = fetch("https://127.0.0.1:$first/json")
        assertTrue(result.toString(), (result as SubscriptionFetchResult.Failure).message.startsWith("Ошибка TLS"))
        assertEquals(listOf("127.0.0.1:$first", "panel.fixture.invalid:$last"), asked.take(2))
        assertEquals("nothing is asked of a server whose certificate was refused", emptyList<String>(), lastPaths)
    }

    @Test
    fun `the pin of a self-signed server holds through the tunnel, under the server's own name`() {
        val (port, paths) = https { 200 to body }
        answers { _, to -> pipe(to) }
        val url = "https://panel.fixture.invalid:$port/json"
        val first = fetch(url)
        assertTrue(first.toString(), first is SubscriptionFetchResult.Success)
        assertEquals(SubscriptionTestServers.fixtureSha256, (first as SubscriptionFetchResult.Success).cert!!.sha256)
        assertEquals(listOf("GET /json"), paths)
        val changed = fetch(url, SubscriptionTrust(true, SubscriptionCertRecord("ab".repeat(32), System.currentTimeMillis() + 86_400_000L)))
        assertTrue(changed.toString(), (changed as SubscriptionFetchResult.Failure).message.startsWith("Сертификат сервера подписки изменился"))
        assertEquals("a changed certificate got a request", 1, paths.size)
    }

    @Test
    fun `a panel's call goes once, whichever way`() {
        val answer = """{"ok":true,"panel":{"version":"1.8.14","url":"https://p"},"data":{}}"""
        for (way in listOf<(Int) -> Dialled>({ pipe(it) }, { Dialled.Failed("timeout") }, { Dialled.NoVpn })) {
            val (port, paths) = https { 200 to answer }
            answers { _, to -> way(to) }
            val got = SwgApi.call(SwgWay.Https("https://127.0.0.1:$port", SubscriptionTestServers.fixtureSha256), "t", "POST", "servers", org.json.JSONObject())
            assertTrue(got.toString(), got is SwgAnswer.Ok)
            assertEquals(listOf("POST /api/app/v1/servers"), paths)
        }
    }

    @Test
    fun `SSH takes the tunnel's socket, asks anew at each attempt, and knows the server's own address`() {
        val greetings = Collections.synchronizedList(mutableListOf<String>())
        val ssh = ServerSocket(0, 5, InetAddress.getByName("127.0.0.1"))
        thread(isDaemon = true) {
            runCatching {
                while (true) ssh.accept().use { client ->
                    client.getOutputStream().write("SSH-2.0-test\r\n".toByteArray())
                    greetings += client.getInputStream().bufferedReader().readLine().orEmpty()
                }
            }
        }
        answers { _, _ -> pipe(ssh.localPort) }
        TunnelDial.socket("vps.fixture.invalid", 22)!!.use { socket ->
            assertEquals("203.0.113.7", socket.inetAddress.hostAddress)
            assertEquals("SSH-2.0-test", socket.getInputStream().bufferedReader().readLine())
            socket.getOutputStream().write("SSH-2.0-me\r\n".toByteArray())
        }
        asked.clear()
        val pins = object : HostKeyPins {
            override fun pinned(host: String, port: Int): String? = null
            override fun pin(host: String, port: Int, fingerprint: String) = Unit
        }
        // an address nothing answers at: only the tunnel's socket can have brought the greeting
        val failed = runCatching { SshSession.open(SshTarget("192.0.2.7", 22, "root", SshAuth.Password("p")), pins, through = TunnelDial::socket) }.exceptionOrNull()
        assertTrue(failed.toString(), failed is SshError)
        assertEquals(listOf("192.0.2.7:22", "192.0.2.7:22"), asked)
        assertEquals(greetings.toString(), 3, greetings.count { it.startsWith("SSH-2.0-") })
        ssh.close()
    }

    /** The core's port of a server whose own proxy cannot come back to it: the connection is taken, then nothing, or its end. */
    private fun mute(closes: Boolean): Dialled.Open {
        val door = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        thread(isDaemon = true) {
            runCatching {
                door.accept().use { app ->
                    door.close()
                    head(app.getInputStream())
                    app.getOutputStream().write("HTTP/1.1 200 OK\r\n\r\n".toByteArray())
                    if (closes) app.getInputStream().read() else while (app.getInputStream().read() >= 0) Unit
                }
            }
        }
        return Dialled.Open("127.0.0.1", door.localPort)
    }

    @Test
    fun `a panel mute through the tunnel is asked directly, once, and directly first from then on`() {
        val answer = """{"ok":true,"panel":{"version":"1.8.14","url":"https://p"},"data":{}}"""
        val (port, paths) = https { 200 to answer }
        val said = mutableListOf<String>()
        TunnelDial.core = object : TunnelDial.Core {
            override fun ask(command: String) = false
            override fun say(key: String, line: String, noVpn: Boolean) { said += line }
        }
        answers { _, _ -> mute(closes = true) }
        fun call(pin: String = SubscriptionTestServers.fixtureSha256) = SwgApi.call(SwgWay.Https("https://127.0.0.1:$port", pin), "t", "POST", "servers", org.json.JSONObject())
        assertTrue(call().toString(), call() is SwgAnswer.Ok)
        assertEquals("the tunnel was tried for the first alone", 1, asked.size)
        assertEquals("each call landed once", 2, paths.size)
        assertEquals(listOf("[СЕТЬ] Панель: через VPN", "[СЕТЬ] Панель: напрямую (через VPN сервер не ответил)"), said)
        assertEquals("another certificate is an answer on the direct way too", SwgAnswer.CertificateChanged, call("ab".repeat(32)))
        assertEquals(1 to 2, asked.size to paths.size)
        // the direct way gone meanwhile (another network): the tunnel is tried again
        servers.last().stop(0)
        assertTrue((call() as SwgAnswer.Unreachable).unsent)
        assertEquals(2, asked.size)
        TunnelDial.forget()
    }

    @Test
    fun `a certificate refused through the tunnel is an answer, with no second way`() {
        val (port, paths) = https { 200 to "" }
        answers { _, to -> pipe(to) }
        repeat(2) { assertEquals(SwgAnswer.CertificateChanged, SwgApi.call(SwgWay.Https("https://127.0.0.1:$port", "ab".repeat(32)), "t", "GET", "nodes")) }
        assertEquals("the tunnel each time", 2, asked.size)
        assertEquals(emptyList<String>(), paths)
    }

    @Test
    fun `an SSH server mute through the tunnel is reached directly, and directly first from then on`() {
        val ssh = ServerSocket(0, 5, InetAddress.getByName("127.0.0.1"))
        thread(isDaemon = true) { runCatching { while (true) ssh.accept().use { it.getOutputStream().write("SSH-2.0-test\r\n".toByteArray()); it.getInputStream().read() } } }
        answers { _, _ -> mute(closes = false) }
        val start = System.nanoTime()
        assertNull("go directly", TunnelDial.socket("127.0.0.1", ssh.localPort))
        assertTrue("a person waits for it", (System.nanoTime() - start) / 1_000_000 in 5_000..8_000)
        TunnelDial.socket("127.0.0.1", ssh.localPort)!!.use { socket ->
            assertTrue(socket.isConnected)
            assertEquals("127.0.0.1", socket.inetAddress.hostAddress)
            assertEquals("SSH-2.0-test", socket.getInputStream().bufferedReader().readLine())
        }
        assertEquals("the second did not ask the tunnel", 1, asked.size)
        // no longer reachable directly: the tunnel again, and when that is no way either, what the direct one said, not a second try of it
        ssh.close()
        answers { _, _ -> Dialled.NoVpn }
        assertTrue(runCatching { TunnelDial.socket("127.0.0.1", ssh.localPort) }.exceptionOrNull() is java.net.ConnectException)
        assertEquals(2, asked.size)
        assertNull("and as ever from then on", TunnelDial.socket("127.0.0.1", ssh.localPort))
    }

    /** The VPN mute and the server shut directly as well (its hoster drops the port): each way is waited for once in a visit. */
    @Test
    fun `a server shut on both ways is not tried directly twice`() {
        val held = Socket().apply { bind(java.net.InetSocketAddress("127.0.0.1", 0)) } // never listening
        val gone = held.localPort
        answers { _, _ -> mute(closes = true) }
        assertNull("the first time the caller goes directly itself", TunnelDial.socket("127.0.0.1", gone))
        assertTrue("then it has been tried", runCatching { TunnelDial.socket("127.0.0.1", gone) }.exceptionOrNull() is java.net.ConnectException)
        assertEquals(2, asked.size)
        val (port, _) = https { 200 to "" }
        servers.last().stop(0)
        val url = java.net.URL("https://127.0.0.1:$port/")
        var made = 0
        fun tries(): Int { made = 0; assertTrue(runCatching { TunnelDial.connect(url, TunnelDial.PANEL) { made++ } }.isFailure); return made }
        assertEquals("the tunnel, then directly", 2, tries())
        assertEquals("directly, then the tunnel", 2, tries())
    }

    /** A phone on a bad network: the server's first word takes 5 s through the tunnel, and that is still the way. */
    @Test
    fun `a slow way through the tunnel is a good one`() {
        val ssh = ServerSocket(0, 5, InetAddress.getByName("127.0.0.1"))
        thread(isDaemon = true) { runCatching { ssh.accept().use { it.getOutputStream().write("SSH-2.0-test\r\n".toByteArray()); it.getInputStream().read() } } }
        answers { _, _ -> pipe(ssh.localPort, firstWordAfterMs = 5_000) }
        TunnelDial.socket("vps.fixture.invalid", 22)!!.use { assertEquals("SSH-2.0-test", it.getInputStream().bufferedReader().readLine()) }
        ssh.close()
        val (port, paths) = https { 200 to """{"ok":true,"panel":{"version":"1.8.14","url":"https://p"},"data":{}}""" }
        answers { _, to -> pipe(to, firstWordAfterMs = 5_000) }
        val got = SwgApi.call(SwgWay.Https("https://panel.fixture.invalid:$port", SubscriptionTestServers.fixtureSha256), "t", "GET", "nodes")
        assertTrue("its name is nowhere in the DNS: only the tunnel leads there: $got", got is SwgAnswer.Ok)
        assertEquals(1, paths.size)
    }

    @Test
    fun `with the VPN off nothing is waited for and nothing remembered`() {
        val ssh = ServerSocket(0, 5, InetAddress.getByName("127.0.0.1"))
        answers { _, _ -> Dialled.NoVpn }
        val start = System.nanoTime()
        repeat(3) { assertNull(TunnelDial.socket("127.0.0.1", ssh.localPort)) }
        assertTrue((System.nanoTime() - start) / 1_000_000 < 1_000)
        assertEquals("asked each time, as before", 3, asked.size)
        ssh.soTimeout = 200
        assertTrue("and no connection made for a look", runCatching { ssh.accept() }.isFailure)
        ssh.close()
    }

    @Test
    fun `GitHub's too many requests to the VPN's address sends the update's question directly, once`() {
        for (refusal in listOf(403, 429)) {
            val (limited, first) = https { refusal to "" }
            val (free, second) = https { 200 to "[]" }
            answers { _, _ -> pipe(limited) }
            fun ask() = askGitHubApi { setup ->
                TunnelDial.connect(java.net.URL("https://127.0.0.1:$free/releases"), TunnelDial.UPDATE) {
                    setup()
                    (this as javax.net.ssl.HttpsURLConnection).sslSocketFactory = SubscriptionTestServers.trusting
                }
            }
            val before = javax.net.ssl.HttpsURLConnection.getDefaultSSLSocketFactory()
            javax.net.ssl.HttpsURLConnection.setDefaultSSLSocketFactory(SubscriptionTestServers.trusting)
            try {
                assertEquals("$refusal", "[]", ask())
            } finally {
                javax.net.ssl.HttpsURLConnection.setDefaultSSLSocketFactory(before)
            }
            assertEquals("$refusal: once through the VPN, once directly", 1 to 1, first.size to second.size)
        }
    }

    @Test
    fun `a port that closes leaves the direct way`() {
        val door = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        door.close()
        answers { _, _ -> Dialled.Open("203.0.113.7", door.localPort) }
        assertNull(TunnelDial.socket("203.0.113.7", 22))
        TunnelDial.forget()
        answers { _, _ -> Dialled.NoVpn }
        assertNull(TunnelDial.socket("203.0.113.7", 22))
    }

    @Test
    fun `the core's answer is read, and with no VPN it is not asked`() {
        fun read(json: String) = TunnelEventParser.parse(CsqttConstants.General.CSQTT_EVENT_PREFIX + "DIAL|" + json)
        assertEquals(TunnelEventParser.Event.Dial(7, Dialled.Open("203.0.113.7", 40001)), read("""{"id":7,"ip":"203.0.113.7","port":40001}"""))
        assertEquals(TunnelEventParser.Event.Dial(7, Dialled.Failed("timeout")), read("""{"id":7,"error":"timeout"}"""))
        // the app's core: what it is asked, its answer, and what «Логи» says of the way
        val said = mutableListOf<String>()
        fun core(connected: Boolean, answer: Dialled) = object : TunnelDial.Core {
            override fun ask(command: String): Boolean {
                said += command.replace(Regex("\\d{6,}"), "id")
                if (connected) TunnelDial.answered(TunnelEventParser.Event.Dial(command.split('|')[1].toLong(), answer))
                return connected
            }
            override fun say(key: String, line: String, noVpn: Boolean) { said += line + if (noVpn) " (no VPN)" else "" }
        }
        for ((connected, answer, way) in listOf(
            Triple(false, Dialled.NoVpn, "напрямую (VPN сейчас не подключён) (no VPN)"),
            Triple(true, Dialled.Failed("timeout"), "напрямую (через VPN сервер не ответил)"),
            Triple(true, Dialled.Failed("private"), "напрямую (сервер в локальной сети)"),
        )) {
            said.clear()
            TunnelDial.core = core(connected, answer)
            assertNull(TunnelDial.socket("203.0.113.7", 22))
            assertEquals(listOf("DIAL|id|203.0.113.7|22", "[СЕТЬ] SSH: $way"), said)
        }
    }

    @Test
    fun `the app gives its core from its start`() {
        val source = listOf(java.io.File("src/main/java/com/csqtt/client/CsqttApplication.kt"), java.io.File("app/src/main/java/com/csqtt/client/CsqttApplication.kt")).first { it.exists() }
        assertTrue("without it every connection goes past the VPN", source.readText().contains("TunnelDial.core = TunnelDial.Running"))
    }
}

package com.csqtt.client

import com.csqtt.deploy.ssh.HostKeyPins
import com.csqtt.deploy.ssh.LocalRefused
import com.csqtt.deploy.ssh.SshError
import com.csqtt.deploy.ssh.SshFailure
import com.sun.net.httpserver.HttpsServer
import java.io.IOException
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** Item 45: the panel's requests over the server's own SSH — when, how often it is signed in to, and that nothing goes twice. */
class PanelSshTest {
    private object Pins : HostKeyPins {
        override fun pinned(host: String, port: Int): String? = null
        override fun pin(host: String, port: Int, fingerprint: String) = Unit
    }

    /** What the panel was asked, on the server's side: method, path, key, body. */
    private val asked = CopyOnWriteArrayList<String>()
    private lateinit var panel: HttpsServer
    private var access: VpsAccess? = VpsAccess(host = "203.0.113.5", login = "root", password = "one")
    private val signedIn = AtomicInteger()
    private val dialled = AtomicInteger()
    private val links = CopyOnWriteArrayList<Fake>()
    private var clock = 0L
    private val dialler = TunnelDial.dialler

    /** A session to the server the panel is on: its streams go to the test's panel, whatever port they are asked for. */
    private inner class Fake : PanelSsh.Link {
        @Volatile override var alive = true
        @Volatile var broken: Exception? = null
        override fun local(port: Int): PanelSsh.Stream {
            broken?.let { throw it }
            assertEquals(PORT, port)
            val socket = Socket("127.0.0.1", panel.address.port)
            return object : PanelSsh.Stream {
                override val input = socket.getInputStream()
                override val output = socket.getOutputStream()
                override fun close() = socket.close()
            }
        }
        override fun close() { alive = false }
    }

    @Before
    fun start() {
        panel = SubscriptionTestServers.https().apply {
            createContext("/") { exchange ->
                asked += listOf(exchange.requestMethod, exchange.requestURI.path, exchange.requestHeaders.getFirst("x-api-key"),
                    exchange.requestBody.bufferedReader().readText()).joinToString(" ").trim()
                val answer = """{"vk_account":{"state":"ok","user_id":"7"},"dion_account":{"state":"ok"},"state":"ok"}""".toByteArray()
                exchange.sendResponseHeaders(200, answer.size.toLong())
                exchange.responseBody.use { it.write(answer) }
            }
            start()
        }
        PanelSsh.reset()
        PanelSsh.phone = object : PanelSsh.Phone {
            override val pins = Pins
            override fun access(profile: Int) = access
        }
        PanelSsh.signIn = { _, _ -> signedIn.incrementAndGet(); Fake().also { links += it } }
        PanelSsh.now = { clock }
        TunnelDial.dialler = { _, _ -> dialled.incrementAndGet(); Dialled.NoVpn }
    }

    @After
    fun back() {
        PanelSsh.reset()
        PanelSsh.phone = null
        TunnelDial.dialler = dialler
        TunnelDial.forget()
        panel.stop(0)
    }

    private fun server(local: Boolean, port: Int = PORT) = ServerPanel(3, "127.0.0.1", port, "secret", "web", localOnly = local)
    private val failed get() = ServerVkAccount.status(server(local = false), null).outcome as ServerVkAccount.Outcome.Failed

    @Test
    fun `a panel open only on its server is read, given and rid of both accounts over one sign-in, with no try from the phone`() {
        val at = server(local = true)
        val read = ServerVkAccount.status(at, null)
        assertEquals("7", (read.outcome as ServerVkAccount.Outcome.Ok).status.userId)
        // the certificate is the direct way's: seen under the panel's own address, and held to from then on
        assertEquals(SubscriptionTestServers.fixtureSha256, read.observed!!.sha256)
        assertTrue(ServerVkAccount.give(at, read.observed, "", "vk1.a.made-up", "paste").outcome is ServerVkAccount.Outcome.Ok)
        assertTrue(ServerVkAccount.remove(at, read.observed).outcome is ServerVkAccount.Outcome.Ok)
        assertTrue(ServerDionAccount.status(at, read.observed).outcome is ServerDionAccount.Outcome.Ok)
        assertTrue(ServerDionAccount.give(at, read.observed, "a=1; b=2").outcome is ServerDionAccount.Outcome.Ok)
        assertTrue(ServerDionAccount.remove(at, read.observed).outcome is ServerDionAccount.Outcome.Ok)
        assertEquals(
            listOf(
                "GET /secret/api/settings web", """POST /secret/api/vk-account web {"via":"paste","token":"vk1.a.made-up"}""", "DELETE /secret/api/vk-account web",
                "GET /secret/api/settings web", """POST /secret/api/dion-account web {"cookies":"a=1; b=2"}""", "DELETE /secret/api/dion-account web",
            ),
            asked.toList(),
        )
        assertEquals("one sign-in, no dial of the panel's port", 1 to 0, signedIn.get() to dialled.get())
    }

    @Test
    fun `a panel no connection could be made to is asked over SSH, once`() {
        assertTrue(ServerVkAccount.give(server(local = false), null, "", "vk1.a.made-up", "paste").outcome is ServerVkAccount.Outcome.Ok)
        assertEquals(Triple(1, 1, 1), Triple(dialled.get(), signedIn.get(), asked.size))
    }

    /** A port that is dropped on the way costs a whole wait, so it is tried once and not before each request of a visit. */
    @Test
    fun `while the session lives a silent panel is not tried from the phone again`() {
        val at = server(local = false)
        repeat(3) { assertTrue(ServerVkAccount.status(at, null).outcome is ServerVkAccount.Outcome.Ok) }
        assertEquals(Triple(1, 1, 3), Triple(dialled.get(), signedIn.get(), asked.size))
        assertTrue("«Туннель» asks as the phone goes", ServerVkAccount.status(at, null, overSsh = false).outcome is ServerVkAccount.Outcome.Failed)
        assertEquals(2, dialled.get())
        links.single().close()
        assertTrue(ServerVkAccount.status(at, null).outcome is ServerVkAccount.Outcome.Ok)
        assertEquals("a new session: the phone's own way first", 3 to 2, dialled.get() to signedIn.get())
    }

    /** «Туннель» reads the accounts when it is opened: no sign-in to the server comes of a change of tabs. */
    @Test
    fun `a reading nobody asked for signs in to nothing`() {
        for (local in listOf(false, true)) {
            assertEquals(local, (ServerVkAccount.status(server(local), null, overSsh = false).outcome as ServerVkAccount.Outcome.Failed).local)
            assertEquals(local, (ServerDionAccount.status(server(local), null, overSsh = false).outcome as ServerDionAccount.Outcome.Failed).local)
        }
        assertEquals("asked as the phone goes, where it can answer", 2 to 0, dialled.get() to signedIn.get())
        assertTrue(ServerVkAccount.status(server(local = false, port = panel.address.port), null, overSsh = false).outcome is ServerVkAccount.Outcome.Ok)
    }

    @Test
    fun `a panel that answers from the phone needs no SSH`() {
        assertTrue(ServerVkAccount.status(server(local = false, port = panel.address.port), null).outcome is ServerVkAccount.Outcome.Ok)
        assertEquals(0, signedIn.get())
    }

    /** The request may have been taken: a second one would give the account twice. */
    @Test
    fun `a request that left and got no answer does not go again over SSH`() {
        val cut = SubscriptionTestServers.https().apply {
            createContext("/") { exchange -> asked += "cut"; exchange.requestBody.readBytes(); exchange.close() }
            start()
        }
        try {
            assertTrue(ServerDionAccount.give(server(local = false, port = cut.address.port), null, "a=1").outcome is ServerDionAccount.Outcome.Failed)
            assertEquals(0, signedIn.get())
            assertTrue(asked.isNotEmpty() && asked.all { it == "cut" })
        } finally {
            cut.stop(0)
        }
    }

    @Test
    fun `another certificate at the other end of SSH gets nothing`() {
        val other = SubscriptionCertRecord("ab".repeat(32), System.currentTimeMillis() + 86_400_000L * 365)
        assertEquals(ServerVkAccount.Outcome.CertificateChanged, ServerVkAccount.give(server(local = true), other, "", "vk1.a.made-up", "paste").outcome)
        assertEquals(emptyList<String>(), asked.toList())
    }

    @Test
    fun `with no access to the server, or none it lets through, the panel's own words stand`() {
        access = null
        assertEquals(true, (ServerVkAccount.status(server(local = true), null).outcome as ServerVkAccount.Outcome.Failed).local)
        assertEquals(true, (ServerDionAccount.status(server(local = true), null).outcome as ServerDionAccount.Outcome.Failed).local)
        assertEquals("one that is open and silent is only silent", false, failed.local)
        access = VpsAccess(host = "203.0.113.5", login = "root", password = "one")
        fun refusing(forbidden: Boolean) {
            PanelSsh.reset()
            PanelSsh.signIn = { _, _ -> Fake().also { it.broken = LocalRefused(forbidden, IOException("open failed")) } }
        }
        refusing(forbidden = true)
        assertEquals(true, (ServerVkAccount.status(server(local = true), null).outcome as ServerVkAccount.Outcome.Failed).local)
        refusing(forbidden = false)
        assertEquals("the panel is down on the server", false, (ServerVkAccount.status(server(local = true), null).outcome as ServerVkAccount.Outcome.Failed).local)
    }

    @Test
    fun `a refused sign-in is not repeated for ten minutes, nor another failure for ten seconds, but a new password is tried`() {
        fun failing(kind: SshFailure) { PanelSsh.signIn = { _, _ -> signedIn.incrementAndGet(); throw SshError(kind, "no") } }
        failing(SshFailure.TIMEOUT)
        failed; failed
        assertEquals(1, signedIn.get())
        clock += 10_001
        failing(SshFailure.AUTH)
        failed; clock += 9 * 60_000; failed
        assertEquals(2, signedIn.get())
        access = access!!.copy(password = "two")
        failed
        assertEquals(3, signedIn.get())
        clock += 10 * 60_000 + 1
        failed
        assertEquals(4, signedIn.get())
    }

    /** sshj reports a login that ran out of time, or whose link went, as a refused one. */
    @Test
    fun `a sign-in cut short is no refused password`() {
        for (cause in listOf(java.util.concurrent.TimeoutException("Timeout expired"), net.schmizz.sshj.transport.TransportException("Broken transport; encountered EOF"))) {
            PanelSsh.reset()
            signedIn.set(0)
            PanelSsh.signIn = { _, _ ->
                signedIn.incrementAndGet()
                throw SshError(SshFailure.AUTH, "sign in", net.schmizz.sshj.userauth.UserAuthException("Exhausted available authentication methods", net.schmizz.sshj.userauth.UserAuthException(cause)))
            }
            failed; failed
            assertEquals(1, signedIn.get())
            clock += 10_001
            failed
            assertEquals("tried again after ten seconds: $cause", 2, signedIn.get())
        }
        val hungUp = net.schmizz.sshj.transport.TransportException(net.schmizz.sshj.common.DisconnectReason.NO_MORE_AUTH_METHODS_AVAILABLE, "Too many authentication failures")
        assertEquals("the server's own word", false, com.csqtt.deploy.ssh.SshFailures.cutShort(net.schmizz.sshj.userauth.UserAuthException(hungUp)))
    }

    /** An account moved to one server while another one's list is opened: the first answer still comes. */
    @Test
    fun `another server's request does not cut the one that waits for its answer`() {
        val first = PanelSsh.open(3, PORT) as PanelSsh.Way.Open
        access = VpsAccess(host = "203.0.113.6", login = "root", password = "one")
        val second = PanelSsh.open(4, PORT) as PanelSsh.Way.Open
        assertEquals(2, signedIn.get())
        assertTrue("its stream is still in use", links[0].alive)
        for (way in listOf(first, second)) Socket("127.0.0.1", way.port).use { s ->
            s.soTimeout = 5_000
            s.getOutputStream().write("CONNECT x HTTP/1.1\r\n\r\n".toByteArray())
            assertEquals('H'.code, s.getInputStream().read())
        }
        val end = System.currentTimeMillis() + 5_000
        while (links[0].alive && System.currentTimeMillis() < end) Thread.sleep(20)
        assertTrue("closed with its last stream", !links[0].alive)
        assertTrue(links[1].alive)
    }

    @Test
    fun `two asked at once sign in once, an idle session goes, and a dead one is made anew`() {
        val at = server(local = true)
        (1..2).map { thread { ServerVkAccount.status(at, null) } }.forEach { it.join() }
        assertEquals(2 to 1, asked.size to signedIn.get())
        clock += 29_000; PanelSsh.sweep()
        assertTrue(links.single().alive)
        ServerVkAccount.status(at, null)
        // the stream's end is noted by its own thread
        val end = System.currentTimeMillis() + 5_000
        while (links.single().alive && System.currentTimeMillis() < end) { clock += 30_000; PanelSsh.sweep(); Thread.sleep(50) }
        assertTrue("closed once idle", !links.single().alive)
        ServerVkAccount.status(at, null)
        assertEquals(2, signedIn.get())
        links.last().broken = SshError(SshFailure.TIMEOUT, "no answer")
        assertTrue(ServerVkAccount.status(at, null).outcome is ServerVkAccount.Outcome.Ok)
        assertEquals(3, signedIn.get())
    }

    /** What does not ask as the app does gets nothing of the server. */
    @Test
    fun `the port takes one connection and only a CONNECT`() {
        val way = PanelSsh.open(3, PORT) as PanelSsh.Way.Open
        Socket("127.0.0.1", way.port).use { s ->
            s.soTimeout = 5_000
            s.getOutputStream().write("GET / HTTP/1.1\r\n\r\n".toByteArray())
            assertEquals(-1, runCatching { s.getInputStream().read() }.getOrDefault(-1))
        }
        assertTrue(runCatching { Socket("127.0.0.1", way.port).close() }.isFailure)
    }

    private companion object {
        /** The panel's port as the profile has it: nothing answers there on the phone's side. */
        private val taken = Socket().apply { bind(java.net.InetSocketAddress("127.0.0.1", 0)) } // held, never listening: no other test's server gets it
        val PORT: Int = taken.localPort
    }
}

package com.csqtt.client

import com.csqtt.deploy.ssh.HostKeyPins
import com.csqtt.deploy.ssh.LocalRefused
import com.csqtt.deploy.ssh.LocalStream
import com.csqtt.deploy.ssh.SshFailure
import com.csqtt.deploy.ssh.SshFailures
import com.csqtt.deploy.ssh.SshSession
import com.csqtt.deploy.ssh.SshTimeouts
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * csqtt 2.6.1 item 45: a server's panel over the app's own SSH, to 127.0.0.1 on the server. The way for a panel open only
 * there («Панель только для своего прокси»), and for one no connection could be made to; the request itself, its password
 * and the check of the panel's certificate are the same as on the direct way (ServerVkAccount.panelCall).
 *
 * One sign-in serves every request until it has been idle for [IDLE_MS]: «Туннель» asks for two accounts at once and a move
 * asks three times, and a server may limit how often SSH is signed in to. A refused sign-in is not repeated for
 * [REFUSED_MS], for the same server's fail2ban would take the phone's address; another failure not for [FAILED_MS].
 */
internal object PanelSsh {
    private const val IDLE_MS = 30_000L
    private const val FAILED_MS = 10_000L
    private const val REFUSED_MS = 10 * 60_000L
    private const val OPEN_MS = 8_000
    private const val LOCAL_MS = 5_000
    /** The request before the stream: `CONNECT` and the platform's own headers. */
    private const val HEAD_BYTES = 8 * 1024

    sealed interface Way {
        /** [port] on the phone's 127.0.0.1 takes one connection, which is the way to the panel after a CONNECT. */
        data class Open(val port: Int) : Way
        /** The app has no SSH access to the profile's server, or the server lets no stream through SSH. */
        data object None : Way
        /** The server did not answer, or did not let the app in. */
        data class Failed(val reason: String) : Way
    }

    /** What the phone keeps of a profile's server: its sign-in (null: none that could be used). */
    interface Phone {
        val pins: HostKeyPins
        fun access(profile: Int): VpsAccess?
    }

    /** One SSH session, as this object uses it; a test has its own. */
    internal interface Link : Closeable {
        val alive: Boolean
        fun local(port: Int): Stream
    }

    internal interface Stream : Closeable {
        val input: InputStream
        val output: OutputStream
    }

    /** From the app's start on (CsqttApplication); null in a JVM test. */
    @Volatile var phone: Phone? = null

    @Volatile internal var signIn: (VpsAccess, HostKeyPins) -> Link = ::link
    @Volatile internal var now: () -> Long = { System.nanoTime() / 1_000_000 }

    private class Held(val access: VpsAccess, val link: Link) {
        /** The panels' ports that made no connection from the phone and answered here. */
        val instead: MutableSet<Int> = java.util.concurrent.ConcurrentHashMap.newKeySet()
        var streams = 0
    }
    private class Refusal(val access: VpsAccess, val until: Long, val error: Exception)

    @Volatile private var held: Held? = null
    private var refusal: Refusal? = null
    private var usedAt = 0L
    private val sweeper by lazy { Executors.newSingleThreadScheduledExecutor { Thread(it, "panel-ssh-idle").apply { isDaemon = true } } }

    /** The way to the panel at [webPort] of [profile]'s server, said in «Логи» when it is taken or fails. */
    fun open(profile: Int, webPort: Int): Way {
        val phone = phone ?: return Way.None
        val access = phone.access(profile) ?: return Way.None
        return try {
            val (session, stream) = stream(access, phone.pins, webPort)
            Way.Open(serve(session, stream)).also { say("через SSH сервера") }
        } catch (refused: LocalRefused) {
            if (refused.forbidden) {
                say("через SSH не вышло (сервер не пропускает соединения через SSH)")
                Way.None
            } else {
                say("через SSH не вышло (на сервере панель не отвечает)")
                Way.Failed("not listening")
            }
        } catch (error: Exception) {
            say("через SSH не вышло (${reason(kind(error))})")
            Way.Failed(error.javaClass.simpleName)
        }
    }

    /**
     * The panel at [webPort] of [profile]'s server made no connection from the phone, and the session that served it instead
     * is still there: a next request takes it at once, for a dropped port costs a whole wait each time.
     */
    fun serves(profile: Int, webPort: Int): Boolean {
        val now = held?.takeIf { it.link.alive && webPort in it.instead } ?: return false
        return phone?.access(profile) == now.access
    }

    fun served(webPort: Int) { held?.instead?.add(webPort) }

    private fun say(words: String) { TunnelDial.core?.say("panel_ssh", "[СЕТЬ] ${TunnelDial.PANEL}: $words", noVpn = false) }

    /** A sign-in that ran out of time or was cut off is no word of the server on the password. */
    private fun kind(error: Exception): SshFailure =
        SshFailures.classify(error).let { if (it == SshFailure.AUTH && SshFailures.cutShort(error)) SshFailure.TIMEOUT else it }

    /** Never the error's own words: they name the server's address. */
    private fun reason(kind: SshFailure): String = when (kind) {
        SshFailure.DNS -> "имя сервера не найдено"
        SshFailure.REFUSED -> "сервер отказал в соединении"
        SshFailure.NO_ROUTE, SshFailure.TIMEOUT -> "сервер не ответил"
        SshFailure.AUTH -> "сервер не принял вход"
        SshFailure.HOST_KEY_CHANGED -> "SSH-ключ сервера изменился"
        SshFailure.KEY_FORMAT, SshFailure.KEY_PASSPHRASE -> "ключ для входа не читается"
        else -> "соединение оборвалось"
    }

    private val loopback get() = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))

    /** One at a time: a second request waits for the first one's sign-in and takes it. */
    @Synchronized
    private fun stream(access: VpsAccess, pins: HostKeyPins, port: Int): Pair<Held, Stream> {
        held?.takeIf { it.access == access && it.link.alive }?.let { had ->
            try {
                return used(had, port)
            } catch (refused: LocalRefused) {
                idle()
                throw refused
            } catch (_: Exception) {
                // the link went away meanwhile (another network): a new one below
            }
        }
        drop()
        refusal?.takeIf { it.access == access && now() < it.until }?.let { throw it.error }
        val link = try {
            signIn(access, pins)
        } catch (error: Exception) {
            val pause = if (kind(error) == SshFailure.AUTH) REFUSED_MS else FAILED_MS
            refusal = Refusal(access, now() + pause, error)
            throw error
        }
        refusal = null
        val session = Held(access, link).also { held = it }
        return try {
            used(session, port)
        } catch (error: Exception) {
            idle()
            throw error
        }
    }

    private fun used(session: Held, port: Int): Pair<Held, Stream> {
        val stream = session.link.local(port)
        session.streams++
        return session to stream
    }

    @Synchronized
    private fun ended(session: Held) {
        session.streams--
        if (session === held) idle() else if (session.streams == 0) close(session)
    }

    /** The session goes once nothing has used it for [IDLE_MS]. */
    private fun idle() {
        usedAt = now()
        sweeper.schedule({ sweep() }, IDLE_MS + 100, TimeUnit.MILLISECONDS)
    }

    @Synchronized
    internal fun sweep() {
        if (held?.streams == 0 && now() - usedAt >= IDLE_MS) drop()
    }

    private fun drop() {
        val gone = held ?: return
        held = null
        // another server's request makes way for no answer still awaited: its last stream closes it then
        if (gone.streams == 0 || !gone.link.alive) close(gone)
    }

    private fun close(gone: Held) {
        // a close may wait on a dead path: never here, where the next request waits
        thread(isDaemon = true, name = "panel-ssh-close") { runCatching { gone.link.close() } }
    }

    /** Tests begin from nothing. */
    @Synchronized
    internal fun reset() {
        held?.let { runCatching { it.link.close() } }
        held = null
        refusal = null
    }

    /** A port of the phone's own that takes one connection, answers its CONNECT and carries it over [stream]. */
    private fun serve(session: Held, stream: Stream): Int {
        val door = try {
            ServerSocket(0, 1, loopback).apply { soTimeout = LOCAL_MS }
        } catch (error: Exception) {
            stream.close()
            ended(session)
            throw error
        }
        thread(isDaemon = true, name = "panel-ssh") {
            try {
                val socket = door.use { it.accept() }
                socket.use {
                    socket.soTimeout = LOCAL_MS
                    answerConnect(socket)
                    socket.soTimeout = 0
                    val up = thread(isDaemon = true, name = "panel-ssh-up") {
                        runCatching { carry(socket.getInputStream(), stream.output) }
                        // the app is done with it: the other half ends with the stream
                        stream.close()
                    }
                    runCatching { carry(stream.input, socket.getOutputStream()) }
                    runCatching { socket.close() }
                    up.join(LOCAL_MS.toLong())
                }
            } catch (_: IOException) {
                // nobody came, or the connection ended: the request says so itself
            } finally {
                stream.close()
                ended(session)
            }
        }
        return door.localPort
    }

    private fun answerConnect(socket: Socket) {
        val input = socket.getInputStream()
        val head = StringBuilder()
        // a byte at a time: what follows the head is the panel's
        while (!head.endsWith("\r\n\r\n")) {
            val next = input.read()
            if (next < 0 || head.length >= HEAD_BYTES) throw IOException("no CONNECT")
            head.append(next.toChar())
        }
        if (!head.startsWith("CONNECT ")) throw IOException("no CONNECT")
        socket.getOutputStream().write("HTTP/1.1 200 OK\r\n\r\n".toByteArray(Charsets.US_ASCII))
    }

    private fun carry(from: InputStream, to: OutputStream) {
        val buffer = ByteArray(16 * 1024)
        while (true) {
            val n = from.read(buffer)
            if (n < 0) return
            to.write(buffer, 0, n)
            to.flush()
        }
    }

    private fun link(access: VpsAccess, pins: HostKeyPins): Link {
        EngineChecker.fullBouncyCastle()
        // somebody waits on the screen: one try, and shorter bounds than a deploy's
        val session = SshSession.open(
            EngineChecker.target(access), pins, SshTimeouts(connectMs = OPEN_MS, handshakeMs = OPEN_MS), tries = 1, through = TunnelDial::socket,
        )
        return object : Link {
            override val alive get() = session.isConnected
            override fun local(port: Int): Stream = object : Stream {
                private val channel: LocalStream = session.local(port, OPEN_MS)
                override val input get() = channel.input
                override val output get() = channel.output
                override fun close() = channel.close()
            }
            override fun close() = session.close()
        }
    }
}

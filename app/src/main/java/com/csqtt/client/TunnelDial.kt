package com.csqtt.client

import java.io.IOException
import java.io.InputStream
import java.io.PushbackInputStream
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.Socket
import java.net.SocketAddress
import java.net.URL
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLSocketFactory

/** What the core said of a connection through the tunnel. */
sealed interface Dialled {
    /** The target ([ip]) answered; [port] on 127.0.0.1 takes one connection, which is the way to it after a CONNECT. */
    data class Open(val ip: String, val port: Int) : Dialled
    /** The VPN is on, but the target did not answer through it. */
    data class Failed(val error: String) : Dialled
    /** The VPN is not connected. */
    data object NoVpn : Dialled
}

/**
 * Card p3-ssh-via-vpn: the app's own connections to the user's servers — SSH, csqttPanel, swgPanel, subscriptions — and to
 * its own updates through the VPN. The app is excluded from its own VPN (its tunnel would run through itself), and Android lets no such app bind a
 * socket to it, so the core dials (rust-client/dial.rs). One rule for each connection: the VPN is connected → through it;
 * no VPN, no answer through it, or an address of a local network → directly, as before. A way through it that took the
 * connection and brought no word of the server (item 45) counts as no answer. The way is chosen before a byte of the request is
 * sent, so nothing is ever asked twice. Trade-off, said to the operator: a server that answers only the user's own address costs 4 s more.
 */
internal object TunnelDial {
    /** The core answers within its own 4 s; past this it is gone. */
    private const val ANSWER_MS = 5_000L
    private const val LOCAL_MS = 5_000
    /** The server's first word through the VPN, once it took the connection. */
    private const val GREETING_MS = 6_000
    private const val DIRECT_MS = 8_000
    private const val MUTE_MS = 5 * 60_000L

    const val SSH = "SSH"
    const val PANEL = "Панель"
    const val SUBSCRIPTION = "Подписка"
    const val UPDATE = "Обновление"

    private val ids = AtomicLong(System.currentTimeMillis())
    private val waiting = ConcurrentHashMap<Long, CompletableFuture<Dialled>>()

    /** The app's own core and log. */
    interface Core {
        fun ask(command: String): Boolean
        fun say(key: String, line: String, noVpn: Boolean)
    }

    object Running : Core {
        override fun ask(command: String) = TunnelManager.askConnected(command)
        override fun say(key: String, line: String, noVpn: Boolean) {
            // with the VPN off there is one way, and nothing to say of it
            if (!noVpn || TunnelManager.running.value) TunnelManager.updateLog(key, line, 30, level = LogLevel.NET)
        }
    }

    /**
     * [Running] from the app's start on (CsqttApplication); null in a JVM test, whose connections go directly: TunnelManager,
     * once touched, reads Android's clock in the background, and that fails a later test.
     */
    @Volatile var core: Core? = null

    /** Tests answer in the core's place. */
    @Volatile internal var dialler: (host: String, port: Int) -> Dialled = ::askCore

    private fun askCore(host: String, port: Int): Dialled {
        val id = ids.incrementAndGet()
        val answer = CompletableFuture<Dialled>()
        waiting[id] = answer
        return try {
            if (host.any { it == '|' || it.isWhitespace() }) Dialled.Failed("invalid")
            else if (core?.ask("DIAL|$id|$host|$port") != true) Dialled.NoVpn
            else runCatching { answer.get(ANSWER_MS, TimeUnit.MILLISECONDS) }.getOrDefault(Dialled.Failed("timeout"))
        } finally {
            waiting.remove(id)
        }
    }

    /** The core's DIAL event. */
    fun answered(event: TunnelEventParser.Event.Dial) {
        waiting[event.id]?.complete(event.answer)
    }

    /**
     * The way to [host], said in «Логи». [silent]: the servers that did not answer through the tunnel in the work this
     * connection is a part of (one refresh of a subscription asks up to five addresses of one): they are not dialled again.
     */
    private fun way(what: String, host: String, port: Int, silent: MutableSet<String>?): Dialled.Open? {
        val server = name(host, port)
        if (silent != null && server in silent) return null
        val answer = dialler(host.trim('[', ']'), port)
        val said = when (answer) {
            is Dialled.Open -> through()
            Dialled.NoVpn -> "напрямую (${if (TunnelManager.proxyRun) "туннель" else "VPN"} сейчас не подключён)"
            is Dialled.Failed -> "напрямую (${reason(answer.error)})"
        }
        core?.say("dial_$what", "[СЕТЬ] $what: $said", answer == Dialled.NoVpn)
        if (answer is Dialled.Failed) silent?.add(server)
        return answer as? Dialled.Open
    }

    /** In a run of «Только прокси» the phone's VPN is another app's. */
    private fun through(): String = if (TunnelManager.proxyRun) "через туннель" else "через VPN"

    internal fun reason(error: String): String = when (error) {
        "timeout" -> "${through()} сервер не ответил"
        "refused" -> "${through()} сервер отказал в соединении"
        "name" -> "${through()} имя сервера не найдено"
        "no_ipv4" -> "у сервера только адрес IPv6"
        "private" -> "сервер в локальной сети"
        else -> "${through()} не вышло"
    }

    private fun name(host: String, port: Int) = "${host.lowercase()}:$port"

    /**
     * Item 45: the servers whose way through the VPN took the connection and then said nothing, by the time until which they
     * are tried directly first. A server that sends its users through its own proxy takes a connection to its own address
     * itself, and only then finds that the proxy cannot come back to it. The VPN is tried again as soon as the direct way fails.
     */
    private val mute = ConcurrentHashMap<String, Long>()

    @Volatile internal var now: () -> Long = { System.nanoTime() / 1_000_000 }

    private fun isMute(server: String) = mute[server]?.let { now() < it } == true

    private fun muted(what: String, server: String) {
        mute[server] = now() + MUTE_MS
        core?.say("dial_$what", "[СЕТЬ] $what: напрямую (${reason("timeout")})", noVpn = false)
    }

    /** Tests begin from nothing. */
    internal fun forget() = mute.clear()

    /**
     * A connected socket to an SSH server, through the VPN; null: go directly. It has the server's greeting already, which SSH
     * sends first and unasked: a way that brings none is no way, and nothing of the sign-in has left on it.
     */
    fun socket(host: String, port: Int, what: String = SSH): Socket? {
        val server = name(host, port)
        var direct: IOException? = null
        if (isMute(server)) {
            try {
                return Ready(null).greeted { connect(InetSocketAddress(host.trim('[', ']'), port)) }
            } catch (error: IOException) {
                direct = error
                mute.remove(server)
            }
        }
        val way = way(what, host, port, null) ?: return direct?.let { throw it }
        return try {
            Ready(InetAddress.getByName(way.ip)).greeted { enter(way.port, "$host:$port") }
        } catch (_: IOException) {
            muted(what, server)
            direct?.let { throw it }
        }
    }

    /**
     * An HTTPS [url]'s connection, made and with its TLS done, by [setup] and before a byte of the request: through the VPN, or
     * as the phone goes. A way through the VPN that dies before that is followed by the direct one; the server's certificate
     * is held to the same rule on both, and one that is refused ([refused], or the platform's own word) is an answer.
     */
    fun connect(
        url: URL, what: String, silent: MutableSet<String>? = null, refused: () -> Boolean = { false }, setup: HttpURLConnection.() -> Unit,
    ): HttpURLConnection {
        val port = if (url.port == -1) url.defaultPort else url.port
        val server = name(url.host, port)
        fun straight() = made(url.openConnection() as HttpURLConnection, setup)
        if (url.protocol != "https") return straight()
        fun answered(error: IOException) = refused() || generateSequence<Throwable>(error) { it.cause }.take(8)
            .any { it is java.security.cert.CertificateException || it is javax.net.ssl.SSLPeerUnverifiedException }
        var direct: IOException? = null
        if (isMute(server)) {
            try {
                return straight()
            } catch (error: IOException) {
                if (answered(error)) throw error
                direct = error
                mute.remove(server)
            }
        }
        // (what failed directly a moment ago is not tried that way again)
        val way = way(what, url.host, port, silent) ?: return direct?.let { throw it } ?: straight()
        try {
            return through(url, way.port, setup)
        } catch (error: IOException) {
            if (answered(error)) throw error
            silent?.add(server)
            muted(what, server)
        }
        return direct?.let { throw it } ?: straight()
    }

    /** [url] over a port of the phone's own that takes one connection, which is the way after a CONNECT (the core's, PanelSsh's). */
    fun through(url: URL, port: Int, setup: HttpURLConnection.() -> Unit): HttpURLConnection {
        val proxy = Proxy(Proxy.Type.HTTP, InetSocketAddress(InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1)), port))
        var tls: Handshake? = null
        return made(url.openConnection(proxy) as HttpURLConnection) {
            setup()
            // kept for a next call it could never serve (the port is this one's), it would hold the way open
            setRequestProperty("Connection", "close")
            (this as? HttpsURLConnection)?.let { sslSocketFactory = Handshake(sslSocketFactory).also { own -> tls = own } }
        }.also { tls?.done(it.readTimeout) }
    }

    private fun made(connection: HttpURLConnection, setup: HttpURLConnection.() -> Unit): HttpURLConnection = try {
        connection.apply(setup).apply { connect() }
    } catch (error: IOException) {
        runCatching { connection.disconnect() }
        throw error
    }

    /** TLS whose handshake waits for the server no longer than [GREETING_MS]; the request after it has its own wait. */
    private class Handshake(private val of: SSLSocketFactory) : SSLSocketFactory() {
        @Volatile private var socket: Socket? = null

        fun done(readMs: Int) { runCatching { socket?.soTimeout = readMs } }

        override fun createSocket(s: Socket, host: String?, port: Int, autoClose: Boolean): Socket =
            of.createSocket(s, host, port, autoClose).also { it.soTimeout = GREETING_MS; socket = it }
        override fun getDefaultCipherSuites(): Array<String> = of.defaultCipherSuites
        override fun getSupportedCipherSuites(): Array<String> = of.supportedCipherSuites
        override fun createSocket(host: String?, port: Int): Socket = of.createSocket(host, port)
        override fun createSocket(host: String?, port: Int, localHost: InetAddress?, localPort: Int): Socket = of.createSocket(host, port, localHost, localPort)
        override fun createSocket(host: InetAddress?, port: Int): Socket = of.createSocket(host, port)
        override fun createSocket(address: InetAddress?, port: Int, localAddress: InetAddress?, localPort: Int): Socket = of.createSocket(address, port, localAddress, localPort)
    }

    /**
     * A socket that is connected already when sshj asks it to connect. [server]: its other end is the core's port, and it says
     * the server's address as its own, which is what the deploy reads (SshSession.reachedAt); null: a socket like any other.
     */
    private class Ready(private val server: InetAddress?) : Socket() {
        private var input: PushbackInputStream? = null

        fun enter(port: Int, target: String) {
            // an upload waits in the app, where the deploy sees how it goes, and not in the socket (LOCAL_BUFFER of dial.rs)
            sendBufferSize = 64 * 1024
            super.connect(InetSocketAddress(InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1)), port), LOCAL_MS)
            soTimeout = LOCAL_MS
            getOutputStream().write("CONNECT $target HTTP/1.1\r\nHost: $target\r\n\r\n".toByteArray(Charsets.UTF_8))
            val input = super.getInputStream()
            val head = StringBuilder()
            // a byte at a time: what follows the head is the server's
            while (!head.endsWith("\r\n\r\n")) {
                val next = input.read()
                if (next < 0 || head.length > 1024) throw IOException("the core closed the port")
                head.append(next.toChar())
            }
            if (!head.startsWith("HTTP/1.1 200")) throw IOException("the core refused the port")
        }

        /** This socket once [reach] brought it to the server and the server spoke. */
        fun greeted(reach: Ready.() -> Unit): Ready = try {
            apply { reach(); greeting() }
        } catch (error: IOException) {
            runCatching { close() }
            throw error
        }

        /** The server's first byte, put back for its reader. */
        private fun greeting() {
            soTimeout = GREETING_MS
            val first = PushbackInputStream(super.getInputStream(), 1)
            val byte = first.read()
            if (byte < 0) throw IOException("closed with no greeting")
            first.unread(byte)
            input = first
            soTimeout = 0
        }

        override fun getInputStream(): InputStream = input ?: super.getInputStream()

        override fun connect(endpoint: SocketAddress?, timeout: Int) { if (!isConnected) super.connect(endpoint, timeout) }
        override fun connect(endpoint: SocketAddress?) = connect(endpoint, DIRECT_MS)
        override fun getInetAddress(): InetAddress? = server ?: super.getInetAddress()
    }
}

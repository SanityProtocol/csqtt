package com.csqtt.client

import java.io.IOException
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
 * Card p3-ssh-via-vpn: the app's own connections to the user's servers — SSH, csqttPanel, swgPanel, subscriptions — through
 * the VPN. The app is excluded from its own VPN (its tunnel would run through itself), and Android lets no such app bind a
 * socket to it, so the core dials (rust-client/dial.rs). One rule for each connection: the VPN is connected → through it;
 * no VPN, no answer through it, or an address of a local network → directly, as before. A dial fails before a byte of the request is sent, so nothing is
 * ever asked twice. Trade-off, said to the operator: a server that answers only the user's own address costs 4 s more.
 */
internal object TunnelDial {
    /** The core answers within its own 4 s; past this it is gone. */
    private const val ANSWER_MS = 5_000L
    private const val LOCAL_MS = 5_000

    const val SSH = "SSH"
    const val PANEL = "Панель"
    const val SUBSCRIPTION = "Подписка"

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
        val server = "${host.lowercase()}:$port"
        if (silent != null && server in silent) return null
        val answer = dialler(host.trim('[', ']'), port)
        val said = when (answer) {
            is Dialled.Open -> "через VPN"
            Dialled.NoVpn -> "напрямую (VPN сейчас не подключён)"
            is Dialled.Failed -> "напрямую (${reason(answer.error)})"
        }
        core?.say("dial_$what", "[СЕТЬ] $what: $said", answer == Dialled.NoVpn)
        if (answer is Dialled.Failed) silent?.add(server)
        return answer as? Dialled.Open
    }

    internal fun reason(error: String): String = when (error) {
        "timeout" -> "через VPN сервер не ответил"
        "refused" -> "через VPN сервер отказал в соединении"
        "name" -> "через VPN имя сервера не найдено"
        "no_ipv4" -> "у сервера только адрес IPv6"
        "private" -> "сервер в локальной сети"
        else -> "через VPN не вышло"
    }

    /** A connected socket to [host] through the VPN, or null: go directly. */
    fun socket(host: String, port: Int, what: String = SSH): Socket? {
        val way = way(what, host, port, null) ?: return null
        val socket = Through(InetAddress.getByName(way.ip))
        return try {
            socket.enter(way.port, "$host:$port")
            socket
        } catch (_: IOException) {
            runCatching { socket.close() }
            null
        }
    }

    /** An HTTPS [url]'s connection, not yet made: through the VPN, or as the phone goes. */
    fun open(url: URL, what: String, silent: MutableSet<String>? = null): HttpURLConnection {
        val port = if (url.port == -1) url.defaultPort else url.port
        val way = if (url.protocol == "https") way(what, url.host, port, silent) else null
        if (way == null) return url.openConnection() as HttpURLConnection
        val proxy = Proxy(Proxy.Type.HTTP, InetSocketAddress(InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1)), way.port))
        return (url.openConnection(proxy) as HttpURLConnection).apply {
            // kept for a next call it could never serve (the port is this one's), it would hold the core's connection open
            setRequestProperty("Connection", "close")
        }
    }

    /**
     * A socket whose other end is the core's port. It says the server's address as its own, which is what the deploy reads
     * (SshSession.reachedAt), and it is connected already when sshj asks it to connect.
     */
    private class Through(private val server: InetAddress) : Socket() {
        fun enter(port: Int, target: String) {
            // an upload waits in the app, where the deploy sees how it goes, and not in the socket (LOCAL_BUFFER of dial.rs)
            sendBufferSize = 64 * 1024
            super.connect(InetSocketAddress(InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1)), port), LOCAL_MS)
            soTimeout = LOCAL_MS
            getOutputStream().write("CONNECT $target HTTP/1.1\r\nHost: $target\r\n\r\n".toByteArray(Charsets.UTF_8))
            val input = getInputStream()
            val head = StringBuilder()
            // a byte at a time: what follows the head is the server's
            while (!head.endsWith("\r\n\r\n")) {
                val next = input.read()
                if (next < 0 || head.length > 1024) throw IOException("the core closed the port")
                head.append(next.toChar())
            }
            if (!head.startsWith("HTTP/1.1 200")) throw IOException("the core refused the port")
            soTimeout = 0
        }

        override fun connect(endpoint: SocketAddress?, timeout: Int) = Unit
        override fun connect(endpoint: SocketAddress?) = Unit
        override fun getInetAddress(): InetAddress = server
    }
}

// SPDX-FileCopyrightText: 2026 SanityProtocol
// SPDX-License-Identifier: PolyForm-Noncommercial-1.0.0
//
// The engine's check from outside (P2-PLAN C4; P2 B8): after a run says ok on the box, the engine itself, from where the
// phone is, sends the server a DTLS ClientHello on its UDP port and opens its panel over HTTPS with the certificate pinned.
// A box's own check cannot see a hoster's firewall; this one can, and a run that passed only on the box is reported as
// ok-unreachable-from-outside with what did not answer. The through-TURN check is not here: one scripted run at P2's end,
// and the app's own TURN probe with P3.
package com.csqtt.deploy.run

import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.PortUnreachableException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.security.SecureRandom
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLException
import javax.net.ssl.SSLSocket
import javax.net.ssl.X509TrustManager

sealed interface PanelAnswer {
    /** The panel answered with this HTTP status, over the pinned certificate. */
    data class Status(val code: Int) : PanelAnswer {
        val ok: Boolean get() = code in setOf(200, 301, 302, 401)
    }

    /** Something answered with another certificate: not this server's panel, or something in the way. */
    data object WrongCertificate : PanelAnswer

    /** No HTTP answer, and why. [connected]: a connection was made all the same, so no firewall keeps the port closed.
     *  [noName]: the address is a name nothing resolves from here, so no port was asked at all. */
    data class NoAnswer(val reason: String, val connected: Boolean = false, val noName: Boolean = false) : PanelAnswer
}

/**
 * What the outside check found; [panel] is null when the panel is local only (behind the user's own proxy). [unresolved]: an
 * address of the two that is a name nothing resolves from here; it was then asked nowhere, and no port is to blame.
 */
data class OutsideCheck(val udp: Boolean, val panel: PanelAnswer?, val unresolved: String? = null) {
    val ok: Boolean get() = udp && (panel == null || (panel is PanelAnswer.Status && panel.ok))

    /** The server answers, so phones connect to it, and its panel alone did not open. */
    val panelOnly: Boolean get() = udp && !ok

    /** Why the instance is not reachable from outside, in the user's words; null when it is. */
    fun cause(connection: Connection): String? = when {
        unresolved != null -> "Домен $unresolved не найден"
        // (through the addresses as they are set, each named: one typed by the user may lead elsewhere, CREATE-NEW-PLAN §1.3)
        !udp && panel is PanelAnswer.NoAnswer ->
            "${connection.host}, UDP ${connection.udpPort} и панель (${connection.panelHost}, TCP ${connection.webPort}) не отвечают снаружи: " +
                "откройте оба порта в файрволе хостера"
        !udp -> "${connection.host}, UDP ${connection.udpPort} не отвечает снаружи: откройте порт в файрволе хостера"
        panel is PanelAnswer.WrongCertificate -> "панель отвечает с другим сертификатом"
        // (a port that took the connection is open: what came after it is the cause)
        panel is PanelAnswer.NoAnswer && panel.connected ->
            "панель (${connection.panelHost}, TCP ${connection.webPort}) не отвечает снаружи: ${panel.reason}"
        panel is PanelAnswer.NoAnswer ->
            "панель (${connection.panelHost}, TCP ${connection.webPort}) не отвечает снаружи: откройте порт в файрволе хостера"
        panel is PanelAnswer.Status && !panel.ok -> "панель ответила HTTP ${panel.code}"
        else -> null
    }
}

object Outside {
    fun check(connection: Connection, all: (String) -> Array<InetAddress> = InetAddress::getAllByName): OutsideCheck {
        // a name that does not resolve from here is said as that, never as a closed port (the review's F6)
        val unresolved = listOfNotNull(connection.host, connection.panelHost.takeUnless { connection.panelLocalOnly }).firstOrNull { host ->
            try {
                addressOf(host, all)
                false
            } catch (_: UnknownHostException) {
                true
            }
        }
        return OutsideCheck(
            udp = (unresolved != connection.host) && udp(connection.host, connection.udpPort, password = connection.mainPassword, all = all),
            panel = when {
                connection.panelLocalOnly -> null
                unresolved == connection.panelHost -> PanelAnswer.NoAnswer("$unresolved does not resolve")
                else -> panel(connection.panelHost, connection.webPort, connection.panelPath, connection.certSha256, all = all)
            },
            unresolved = unresolved,
        )
    }

    /**
     * The address a host is tried at: of a name's, an IPv4 one first. The server and its panel listen on IPv4 (`--listen
     * 0.0.0.0`), and the client's own resolver asks for A records; a phone on an IPv6 network would otherwise try a name's
     * IPv6 address first and call a working server silent.
     */
    internal fun addressOf(host: String, all: (String) -> Array<InetAddress> = InetAddress::getAllByName): InetAddress =
        all(host).let { found -> found.firstOrNull { it is Inet4Address } ?: found.first() }

    /**
     * Whether the server answers on its UDP port: any DTLS handshake record back (ServerHello, or a HelloVerifyRequest) to a
     * ClientHello is an answer, and so (card p3-server-panel-fixes) is a Binding success to the opening ICE check sent before
     * it with [password] — a server under «Защита от сканеров», on by default, answers that and is silent to a bare hello;
     * an older server answers the hello. Sent three times, 2 s apart, each from a socket of its own; an ICMP
     * port-unreachable ends it at once.
     */
    fun udp(
        host: String, port: Int, tries: Int = 3, waitMs: Int = 2_000, password: String = "",
        all: (String) -> Array<InetAddress> = InetAddress::getAllByName,
    ): Boolean {
        val random = SecureRandom()
        val hello = clientHello(ByteArray(32).also { random.nextBytes(it) })
        val buffer = ByteArray(4_096)
        repeat(tries) {
            // a socket of its own each try (B8 review F2): the server answers one ClientHello per source endpoint and holds that
            // handshake for 10 s, so a retry from the same port would go unanswered after a lost answer
            DatagramSocket().use { socket ->
                try {
                    socket.connect(InetSocketAddress(addressOf(host, all), port))
                    socket.soTimeout = waitMs
                    val check = password.takeIf { it.isNotEmpty() }?.let { IceProbe.check(it, random) }
                    check?.let { socket.send(DatagramPacket(it.bytes, it.bytes.size)) }
                    socket.send(DatagramPacket(hello, hello.size))
                    val deadline = System.nanoTime() + waitMs * 1_000_000L
                    while (System.nanoTime() < deadline) {
                        val packet = DatagramPacket(buffer, buffer.size)
                        try {
                            socket.receive(packet)
                        } catch (_: SocketTimeoutException) {
                            break
                        }
                        if (isHandshakeAnswer(buffer, packet.length)) return true
                        if (check != null && IceProbe.answers(buffer, packet.length, check.transaction)) return true
                    }
                } catch (_: PortUnreachableException) {
                    return false
                } catch (_: IOException) {
                    return false
                }
            }
        }
        return false
    }

    /** A DTLS 1.2 record from the server's first flight: a handshake record whose first message is 2 or 3. */
    internal fun isHandshakeAnswer(datagram: ByteArray, length: Int): Boolean =
        length >= 14 && datagram[0] == 22.toByte() && datagram[1] == 0xfe.toByte() && datagram[2] == 0xfd.toByte() &&
            (datagram[13] == 2.toByte() || datagram[13] == 3.toByte())

    /**
     * A ClientHello holding what the server's validate_client_hello requires (shared/dtls.rs): DTLS 1.2,
     * TLS_ECDHE_ECDSA_WITH_AES_128_GCM_SHA256, null compression, extended_master_secret, use_srtp with
     * SRTP_AES128_CM_HMAC_SHA1_80, secp256r1 among the groups, ecdsa_secp256r1_sha256 among the signature algorithms.
     */
    internal fun clientHello(random: ByteArray): ByteArray {
        require(random.size == 32)
        val extensions = Bytes()
            .u16(23).u16(0) // extended_master_secret
            .u16(10).u16(4).u16(2).u16(23) // supported_groups: secp256r1
            .u16(11).u16(2).u8(1).u8(0) // ec_point_formats: uncompressed
            .u16(13).u16(4).u16(2).u16(0x0403) // signature_algorithms: ecdsa_secp256r1_sha256
            .u16(14).u16(5).u16(2).u16(0x0001).u8(0) // use_srtp: SRTP_AES128_CM_HMAC_SHA1_80, no MKI
            .array()
        val body = Bytes()
            .u8(0xfe).u8(0xfd).raw(random)
            .u8(0) // session id
            .u8(0) // cookie
            .u16(2).u16(0xc02b) // cipher suites
            .u8(1).u8(0) // compression: null
            .u16(extensions.size).raw(extensions)
            .array()
        val handshake = Bytes().u8(1).u24(body.size).u16(0).u24(0).u24(body.size).raw(body).array()
        return Bytes().u8(22).u8(0xfe).u8(0xfd).u16(0).u16(0).u16(0).u16(0).u16(handshake.size).raw(handshake).array()
    }

    /** A panel is asked [TRIES] times, [PAUSE_MS] apart, each waiting [CONNECT_MS] for the connection: 8 s for a closed port. */
    private const val TRIES = 3
    private const val CONNECT_MS = 2_000
    private const val PAUSE_MS = 1_000L

    /** No try starts later than this: one that connected and then waited its [panel] `timeoutMs` out was the last. */
    private const val LAST_TRY_MS = 7_000L

    /** [ask] until its answer is one that [ends] it, or the tries or their time are over; the last answer. */
    private fun <T> tried(ends: (T) -> Boolean, ask: () -> T): T {
        val until = System.nanoTime() + LAST_TRY_MS * 1_000_000L
        repeat(TRIES - 1) {
            val answer = ask()
            if (ends(answer) || System.nanoTime() + PAUSE_MS * 1_000_000L > until) return answer
            Thread.sleep(PAUSE_MS)
        }
        return ask()
    }

    /** Why [port] takes no connection from here (a new swgPanel's panel), asked as [panel] is; null when it does. */
    fun tcp(host: String, port: Int): PanelAnswer.NoAnswer? = tried({ it == null }) {
        try {
            java.net.Socket().use { it.connect(InetSocketAddress(addressOf(host), port), CONNECT_MS) }
            null
        } catch (error: Exception) {
            noAnswer(error, connected = false)
        }
    }

    private fun noAnswer(error: Exception, connected: Boolean) =
        PanelAnswer.NoAnswer(why(error, connected), connected, noName = error is UnknownHostException)

    /**
     * GET of the panel's path over TLS, the certificate checked against [pinSha256] (the read-back's): the HTTP status, or
     * why there was none. No credential is sent; with no pin (the box's certificate was not readable) any certificate does,
     * since all this asks is whether the panel answers from outside. Only silence is asked again.
     */
    fun panel(host: String, port: Int, path: String, pinSha256: String?, timeoutMs: Int = 8_000,
        all: (String) -> Array<InetAddress> = InetAddress::getAllByName): PanelAnswer =
        tried({ it !is PanelAnswer.NoAnswer }) { askPanel(host, port, path, pinSha256, timeoutMs, all) }

    private fun askPanel(host: String, port: Int, path: String, pinSha256: String?, timeoutMs: Int,
        all: (String) -> Array<InetAddress>): PanelAnswer {
        var connected = false
        var pinMismatch = false
        val trust = object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) =
                throw CertificateException("no client certificates here")

            override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
                val leaf = chain?.firstOrNull() ?: throw CertificateException("no certificate")
                if (pinSha256 != null && sha256Hex(leaf.encoded) != pinSha256.lowercase()) {
                    pinMismatch = true
                    throw CertificateException("the panel's certificate is not the one read back")
                }
            }

            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
        }
        return try {
            val context = SSLContext.getInstance("TLS").apply { init(null, arrayOf(trust), SecureRandom()) }
            (context.socketFactory.createSocket() as SSLSocket).use { socket ->
                socket.connect(InetSocketAddress(addressOf(host, all), port), minOf(CONNECT_MS, timeoutMs))
                connected = true
                socket.soTimeout = timeoutMs
                socket.startHandshake()
                val hostHeader = if (':' in host) "[$host]:$port" else "$host:$port"
                socket.outputStream.write("GET $path HTTP/1.1\r\nHost: $hostHeader\r\nUser-Agent: csqtt-deploy\r\nConnection: close\r\n\r\n"
                    .toByteArray(Charsets.US_ASCII))
                socket.outputStream.flush()
                val line = socket.inputStream.bufferedReader(Charsets.ISO_8859_1).readLine()
                    ?: return PanelAnswer.NoAnswer("соединение закрыто без ответа", connected = true)
                val code = Regex("^HTTP/\\d(?:\\.\\d)? (\\d{3})").find(line)?.groupValues?.get(1)?.toInt()
                    ?: return PanelAnswer.NoAnswer("ответ не HTTP", connected = true)
                PanelAnswer.Status(code)
            }
        } catch (error: IOException) {
            if (pinMismatch) PanelAnswer.WrongCertificate else noAnswer(error, connected)
        }
    }

    /** Why there was no answer, for «Логи». Before the connection never the system's own words: they name the phone's address. */
    private fun why(error: Exception, connected: Boolean): String = when {
        error is UnknownHostException -> "домен не найден"
        !connected && error is SocketTimeoutException -> "соединения нет, порт молчит"
        !connected && error.message.orEmpty().contains("refused", ignoreCase = true) -> "соединение отклонено"
        !connected -> "соединения нет (${error.javaClass.simpleName})"
        error is SocketTimeoutException -> "соединение есть, ответа нет"
        error is SSLException -> "TLS не установлен (${error.message ?: error.javaClass.simpleName})"
        else -> "соединение оборвалось (${error.message ?: error.javaClass.simpleName})"
    }

    private class Bytes {
        private val out = java.io.ByteArrayOutputStream()
        fun u8(v: Int) = apply { out.write(v and 0xff) }
        fun u16(v: Int) = apply { u8(v shr 8); u8(v) }
        fun u24(v: Int) = apply { u8(v shr 16); u8(v shr 8); u8(v) }
        fun raw(b: ByteArray) = apply { out.write(b) }
        fun array(): ByteArray = out.toByteArray()
    }
}

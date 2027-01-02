// SPDX-FileCopyrightText: 2026 SanityProtocol
// SPDX-License-Identifier: PolyForm-Noncommercial-1.0.0
package com.csqtt.deploy.ssh

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.DataInputStream
import java.io.DataOutputStream
import java.math.BigInteger
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.Signature
import java.security.interfaces.RSAPublicKey
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.concurrent.thread

/**
 * A sign-in that was cut short is no refused password (card p3-ssh-cut-signin): sshj itself signs in at a server that greets
 * and agrees on keys, and then does as the test says.
 */
class SignInTest {
    private val servers = mutableListOf<LoginServer>()

    @After
    fun down() = servers.forEach { it.close() }

    private fun failure(server: LoginServer, tries: Int = 2, auth: SshAuth = SshAuth.Password("right")): SshError {
        servers += server
        val pins = object : HostKeyPins {
            override fun pinned(host: String, port: Int): String? = null
            override fun pin(host: String, port: Int, fingerprint: String) {}
        }
        val target = SshTarget("127.0.0.1", server.port, "root", auth)
        return try {
            SshSession.open(target, pins, SshTimeouts(connectMs = 5_000, handshakeMs = 1_500), tries).close()
            throw AssertionError("signed in")
        } catch (error: SshError) {
            error
        }
    }

    @Test
    fun aServerSilentInTheSignInRanOutOfTimeAndIsTriedOnceMore() {
        val server = LoginServer { null }
        val error = failure(server)
        assertEquals(error.message, SshFailure.TIMEOUT, error.kind)
        assertTrue("the server had answered", error.signingIn)
        assertEquals("no loop above tries it again", SshFailure.TIMEOUT, SshFailures.cutSignIn(error))
        assertEquals(2, server.connections)
        // (somebody waits at the screen: once)
        val once = LoginServer { null }
        assertEquals(SshFailure.TIMEOUT, failure(once, tries = 1).kind)
        assertEquals(1, once.connections)
    }

    @Test
    fun aServerThatHangsUpInTheSignInIsALostLinkAndIsTriedOnceMore() {
        val server = LoginServer { HANG_UP }
        val error = failure(server)
        // (sshj may ask the second method before it has closed its socket, and then waits for the answer: TIMEOUT)
        assertTrue(error.message, error.kind == SshFailure.CLOSED || error.kind == SshFailure.TIMEOUT)
        assertTrue(error.signingIn)
        assertEquals(2, server.connections)
        assertEquals(listOf("password", "password"), server.asked)
        // with a key sshj has no second method to fail on, and calls it a refused login
        val pem = Base64.getMimeEncoder().encodeToString(KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair().private.encoded)
        val byKey = LoginServer { HANG_UP }
        val cut = failure(byKey, auth = SshAuth.Key("-----BEGIN PRIVATE KEY-----\n$pem\n-----END PRIVATE KEY-----\n"))
        assertEquals(cut.message, SshFailure.CLOSED, cut.kind)
        assertEquals(SshFailure.CLOSED, SshFailures.cutSignIn(cut))
        assertEquals(listOf("publickey", "publickey"), byKey.asked)
    }

    @Test
    fun aRefusedPasswordStaysRefusedAndIsNeverTriedAgain() {
        val server = LoginServer { "publickey,password,keyboard-interactive" }
        val error = failure(server)
        assertEquals(error.message, SshFailure.AUTH, error.kind)
        assertNull(SshFailures.cutSignIn(error))
        assertEquals(1, server.connections)
        assertEquals(listOf("password", "keyboard-interactive"), server.asked)
    }

    /** fail2ban drops the packets from the refused password on: the second method's silence changes nothing of the answer. */
    @Test
    fun aRefusedPasswordStaysRefusedWhenTheServerFallsSilentOrHangsUpAfterIt() {
        for (then in listOf(null, HANG_UP)) {
            val server = LoginServer { method -> if (method == "password") "publickey,password,keyboard-interactive" else then }
            val error = failure(server)
            assertEquals(error.message, SshFailure.AUTH, error.kind)
            assertEquals(1, server.connections)
        }
    }

    /** MaxAuthTries 1: no refusal comes, the server ends the connection and says why. */
    @Test
    fun aServerThatEndsTheConnectionWithAReasonRefusedThePassword() {
        val server = LoginServer { TOO_MANY }
        val error = failure(server)
        assertEquals(error.message, SshFailure.AUTH, error.kind)
        assertEquals(1, server.connections)
    }

    /** One that takes no password method at all said nothing of the password yet. */
    @Test
    fun aMethodTheServerDoesNotTakeIsNoRefusedPassword() {
        val server = LoginServer { method -> if (method == "password") "publickey,keyboard-interactive" else null }
        val error = failure(server)
        assertEquals(error.message, SshFailure.TIMEOUT, error.kind)
        assertEquals(2, server.connections)
    }

    private companion object {
        const val HANG_UP = ""
        const val TOO_MANY = "Too many authentication failures"
    }
}

/**
 * The server's half of SSH as far as a login, with one algorithm of each kind. [answer]: what a method asked for gets — the
 * methods a refusal lists, "" to hang up, a sentence to end the connection with that reason, null for silence.
 */
private class LoginServer(private val answer: (String) -> String?) : Closeable {
    private val socket = ServerSocket(0, 5, InetAddress.getByName("127.0.0.1"))
    private val open = CopyOnWriteArrayList<Socket>()
    val port: Int get() = socket.localPort
    val asked = CopyOnWriteArrayList<String>()

    /** SSH clients alone: the app's tests run beside these, and one of theirs may still dial a port that was its own before. */
    val connections: Int get() = greeted.get()
    private val greeted = AtomicInteger()

    init {
        thread(isDaemon = true) {
            runCatching {
                while (true) {
                    val one = socket.accept().also { open += it }
                    thread(isDaemon = true) { runCatching { serve(one) } }
                }
            }
        }
    }

    override fun close() {
        socket.close()
        open.forEach { it.close() }
    }

    private fun serve(client: Socket) {
        val input = DataInputStream(client.getInputStream())
        val output = DataOutputStream(client.getOutputStream())
        output.write("$GREETING\r\n".toByteArray())
        val theirs = generateSequence { input.read().takeIf { it != '\n'.code } }.map { it.toChar() }.joinToString("").trim()
        if (!theirs.startsWith("SSH-")) return client.close()
        greeted.incrementAndGet()
        var sent = 0
        var received = 0
        var seal: Cipher? = null
        var unseal: Cipher? = null
        var signs: ByteArray? = null
        var checks: ByteArray? = null

        fun send(payload: ByteArray) {
            val block = if (seal == null) 8 else 16
            val pad = (block - (5 + payload.size) % block).let { if (it < 4) it + block else it }
            val packet = bytes { writeInt(1 + payload.size + pad); writeByte(pad); write(payload); write(ByteArray(pad)) }
            output.write(seal?.update(packet) ?: packet)
            signs?.let { output.write(mac(it, sent, packet)) }
            output.flush()
            sent++
        }

        fun receive(): ByteArray {
            while (true) {
                val first = ByteArray(if (unseal == null) 8 else 16).also(input::readFully).let { unseal?.update(it) ?: it }
                val rest = ByteArray(ByteBuffer.wrap(first).int + 4 - first.size).also(input::readFully)
                    .let { if (it.isEmpty()) it else unseal?.update(it) ?: it }
                val packet = first + rest
                checks?.let { key -> check(ByteArray(32).also(input::readFully).contentEquals(mac(key, received, packet))) }
                received++
                val payload = packet.copyOfRange(5, packet.size - packet[4])
                // ignore, unimplemented, debug
                if (payload[0].toInt() !in 2..4) return payload
            }
        }

        val offer = bytes {
            writeByte(20)
            write(ByteArray(16))
            for (names in listOf("diffie-hellman-group14-sha256", "rsa-sha2-256", "aes128-ctr", "aes128-ctr", "hmac-sha2-256", "hmac-sha2-256",
                "none", "none", "", "")) text(names.toByteArray())
            writeByte(0)
            writeInt(0)
        }
        send(offer)
        val theirOffer = receive()
        // group 14 (RFC 3526), a fresh secret; e is their half, f ours
        val e = BigInteger(receive().let { it.copyOfRange(5, it.size) })
        val secret = BigInteger(256, SecureRandom())
        val f = BigInteger.TWO.modPow(secret, GROUP_14)
        val shared = bytes { text(e.modPow(secret, GROUP_14).toByteArray()) }
        val public = HOST_KEY.public as RSAPublicKey
        val hostKey = bytes { text("ssh-rsa".toByteArray()); text(public.publicExponent.toByteArray()); text(public.modulus.toByteArray()) }
        val hash = sha256(bytes {
            for (part in listOf(theirs.toByteArray(), GREETING.toByteArray(), theirOffer, offer, hostKey, e.toByteArray(), f.toByteArray())) text(part)
            write(shared)
        })
        val signature = Signature.getInstance("SHA256withRSA").run { initSign(HOST_KEY.private); update(hash); sign() }
        send(bytes {
            writeByte(31); text(hostKey); text(f.toByteArray())
            text(bytes { text("rsa-sha2-256".toByteArray()); text(signature) })
        })
        send(byteArrayOf(21))
        check(receive()[0].toInt() == 21)
        fun key(letter: Char) = sha256(shared + hash + letter.code.toByte() + hash)
        fun aes(mode: Int, iv: Char, key: Char) = Cipher.getInstance("AES/CTR/NoPadding").apply {
            init(mode, SecretKeySpec(key(key).copyOf(16), "AES"), IvParameterSpec(key(iv).copyOf(16)))
        }
        unseal = aes(Cipher.DECRYPT_MODE, 'A', 'C')
        seal = aes(Cipher.ENCRYPT_MODE, 'B', 'D')
        checks = key('E')
        signs = key('F')

        while (true) {
            val message = receive()
            when (message[0].toInt()) {
                // the service asked for is granted
                5 -> send(message.also { it[0] = 6 })
                50 -> {
                    val fields = DataInputStream(message.inputStream(1, message.size - 1))
                    val method = List(3) { String(ByteArray(fields.readInt()).also(fields::readFully)) }.last()
                    asked += method
                    val said = answer(method) ?: continue
                    if (said.isEmpty()) return client.close()
                    if (' ' in said) {
                        send(bytes { writeByte(1); writeInt(2); text(said.toByteArray()); text(ByteArray(0)) })
                        return client.close()
                    }
                    send(bytes { writeByte(51); text(said.toByteArray()); writeByte(0) })
                }
            }
        }
    }

    private companion object {
        const val GREETING = "SSH-2.0-test"
        val HOST_KEY: KeyPair by lazy { KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair() }
        val GROUP_14 = BigInteger(
            "FFFFFFFFFFFFFFFFC90FDAA22168C234C4C6628B80DC1CD129024E088A67CC74020BBEA63B139B22514A08798E3404DDEF9519B3CD3A431B" +
                "302B0A6DF25F14374FE1356D6D51C245E485B576625E7EC6F44C42E9A637ED6B0BFF5CB6F406B7EDEE386BFB5A899FA5AE9F24117C4B1FE6" +
                "49286651ECE45B3DC2007CB8A163BF0598DA48361C55D39A69163FA8FD24CF5F83655D23DCA3AD961C62F356208552BB9ED529077096966D" +
                "670C354E4ABC9804F1746C08CA18217C32905E462E36CE3BE39E772C180E86039B2783A2EC07A28FB5C55DF06F4C52C9DE2BCBF695581718" +
                "3995497CEA956AE515D2261898FA051015728E5A8AACAA68FFFFFFFFFFFFFFFF", 16,
        )

        fun bytes(write: DataOutputStream.() -> Unit): ByteArray = ByteArrayOutputStream().also { DataOutputStream(it).write() }.toByteArray()
        fun DataOutputStream.text(value: ByteArray) { writeInt(value.size); write(value) }
        fun sha256(of: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(of)
        fun mac(key: ByteArray, number: Int, packet: ByteArray): ByteArray =
            Mac.getInstance("HmacSHA256").run { init(SecretKeySpec(key, "HmacSHA256")); update(bytes { writeInt(number) }); doFinal(packet) }
    }
}

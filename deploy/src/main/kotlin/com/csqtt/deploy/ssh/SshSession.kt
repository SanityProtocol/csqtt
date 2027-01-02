// SPDX-FileCopyrightText: 2026 SanityProtocol
// SPDX-License-Identifier: PolyForm-Noncommercial-1.0.0
//
// deploy v3's SSH transport (CSQTT-APP-PLAN §6.2 step 1, §6.3; P2 B1). What today's createSSHClient got wrong, and this does:
// - the keepalive is configured BEFORE connect (sshj starts its keepalive thread inside connect only if an interval is set
//   then; today's code sets it after, so a dead link hung for minutes: M-140, DE-T1), and it is KEEP_ALIVE's rule, which
//   expects replies and drops a link that stops answering — unless the server keeps taking an upload (UploadAwareKeepAlive);
// - connecting and the handshake are bounded (15 s each) and retried once for a transient failure, never for a refused login
//   (fail2ban) or a changed host key (the user's question);
// - every failure path closes the transport: a refused login no longer leaks a connected client;
// - a key is read before any connection, so a wrong key or passphrase never costs a login attempt;
// - certificates work everywhere (M-144): a key and its OpenSSH certificate go together into the public-key login. sshj 0.38
//   reads a certificate given as text only beside a PEM key and drops the one beside an OpenSSH-format key, today's default
//   (so the shipped app's certificate login never offered its certificate); the engine pairs them itself.
package com.csqtt.deploy.ssh

import com.hierynomus.sshj.key.KeyAlgorithms
import com.hierynomus.sshj.userauth.certificate.Certificate
import com.hierynomus.sshj.userauth.keyprovider.OpenSSHKeyFileUtil
import net.schmizz.concurrent.Promise
import net.schmizz.keepalive.KeepAlive
import net.schmizz.keepalive.KeepAliveProvider
import net.schmizz.sshj.common.DisconnectReason
import net.schmizz.sshj.common.SSHPacket
import net.schmizz.sshj.connection.ConnectionException
import net.schmizz.sshj.connection.ConnectionImpl
import net.schmizz.sshj.connection.channel.OpenFailException
import net.schmizz.sshj.connection.channel.direct.DirectConnection
import net.schmizz.sshj.DefaultConfig
import net.schmizz.sshj.SSHClient
import net.schmizz.sshj.common.KeyType
import net.schmizz.sshj.connection.channel.direct.Session
import net.schmizz.sshj.signature.SignatureRSA
import net.schmizz.sshj.transport.DisconnectListener
import net.schmizz.sshj.userauth.keyprovider.KeyProvider
import net.schmizz.sshj.userauth.method.AuthKeyboardInteractive
import net.schmizz.sshj.userauth.method.AuthPassword
import net.schmizz.sshj.userauth.method.PasswordResponseProvider
import net.schmizz.sshj.userauth.password.PasswordFinder
import net.schmizz.sshj.userauth.password.PasswordUtils
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.io.StringReader
import java.net.InetAddress
import java.net.Socket
import java.security.PrivateKey
import java.security.PublicKey
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import javax.net.SocketFactory
import kotlin.concurrent.thread

/** What one remote command left: its stdout bytes (marker lines live here), its stderr text, and its exit status. */
class ExecResult(val stdout: ByteArray, val stderr: String, val exitStatus: Int?) {
    val stdoutText: String get() = String(stdout, Charsets.UTF_8)
}

/** The server answered that it opens no stream to its port: [forbidden] by its sshd's settings, or nothing took it there. */
class LocalRefused(val forbidden: Boolean, cause: Throwable) : IOException("no stream to the server's own port: ${cause.message}", cause)

/** A stream to a port of the server's own 127.0.0.1 ([SshSession.local]). */
class LocalStream internal constructor(private val channel: DirectConnection) : Closeable {
    val input: InputStream get() = channel.inputStream
    val output: OutputStream get() = channel.outputStream
    override fun close() { runCatching { channel.close() } }
}

data class SshTimeouts(
    val connectMs: Int = 15_000,
    /** The server's banner, the key exchange and the login (a port that accepts and stays silent waits this long). */
    val handshakeMs: Int = 15_000,
    val keepAliveSeconds: Int = 10,
    /** Unanswered keepalives before the link is dropped (~30–40 s for a link that went away), with no upload taken meanwhile. */
    val keepAliveMisses: Int = 3,
)

/**
 * [moved]: when the server last took more of an upload (System.nanoTime; 0: never), as exec's watchdog sees the channel's
 * window grow — what the keepalive reads before it calls the link lost (UploadAwareKeepAlive; 2.6.1 item 13).
 */
class SshSession private constructor(private val client: SSHClient, private val moved: AtomicLong) : Closeable {
    /**
     * The address this session's connection reached: what leads to the box from where the engine is, whatever name it was
     * given. Behind NAT the box holds no such address itself (Addresses.panelProblem's `here`); null once closed.
     */
    val reachedAt: String? get() = client.socket?.inetAddress?.hostAddress?.substringBefore('%')

    val isConnected: Boolean get() = client.isConnected

    /**
     * Runs [command] with [stdin] and returns when the command exits. stdin is written in chunks no larger than the remote
     * window, then closed, so a script on stdin ends where its bytes end, and a command that exits before taking all of it
     * (dd on a full disk) returns its own status and stderr at once, which say why (review F2: one large write held sshj's
     * stream through the transport's 30 s window wait, with the reader thread queued behind it).
     *
     * [deadlineMs] bounds the whole call, stdin included (review F1). Past it the call ends with SshError(TIMEOUT) and the
     * channel is asked to close without waiting for the answer, since OpenSSH holds a session channel's close until its
     * command exits (session.c's "delay detach of session"); the session stays usable. Only when the deadline finds a
     * write in progress, which on a dead path holds sshj's locks inside a socket write, is the socket itself closed. A
     * chunk that makes no progress for 30 s means the link is lost and ends the call as CLOSED, since the keepalive cannot
     * run behind that lock (verify N1). While [stdin] (more than one chunk) goes up, every growth of the window the server
     * grants is kept in [moved]: the server took more of it, and the keepalive reads that as a live link (2.6.1 item 13).
     */
    fun exec(command: RemoteCommand, stdin: ByteArray? = null, deadlineMs: Long = 60_000): ExecResult {
        val session = try {
            client.startSession()
        } catch (error: Exception) {
            throw SshError(SshFailures.classify(error), "start a session: ${error.message}", error)
        }
        session.use {
            val cmd = try {
                session.exec(command.toString())
            } catch (error: Exception) {
                throw SshError(SshFailures.classify(error), "exec: ${error.message}", error)
            }
            val stdout = ByteArrayOutputStream()
            val stderr = ByteArrayOutputStream()
            val readers = listOf(drain(cmd.inputStream, stdout), drain(cmd.errorStream, stderr))
            val writing = AtomicLong(0)
            val written = AtomicLong(0)
            var writeError: Throwable? = null
            val writer = thread(isDaemon = true, name = "ssh-stdin") {
                writeError = runCatching { writeStdin(cmd, stdin, writing, written) }.exceptionOrNull()
            }
            val cut = AtomicReference<SshFailure?>(null)
            // the call ends on whichever comes first: the channel's close (the command exited, or the link failed) or
            // the watchdog's verdict, which does not wait for sshd's close
            val done = CountDownLatch(1)
            var joinError: Throwable? = null
            thread(isDaemon = true, name = "ssh-join") {
                joinError = runCatching { cmd.join() }.exceptionOrNull()
                done.countDown()
            }
            val watch = watchdog(cmd, deadlineMs, writing, cut, done, written.takeIf { stdin != null && stdin.size > CHUNK })
            fun cutError(cause: Throwable?): SshError? = cut.get()?.let { kind ->
                SshError(kind, if (kind == SshFailure.TIMEOUT) "\"$command\" did not finish in ${deadlineMs / 1000} s"
                else "\"$command\": the link stopped carrying data for ${STALL_MS / 1000} s", cause)
            }
            try {
                // the watchdog acts at the deadline; this bound only stops the wait if it could not
                done.await(deadlineMs + 10_000, TimeUnit.MILLISECONDS)
            } finally {
                watch.interrupt()
            }
            cutError(joinError)?.let { throw it }
            joinError?.let { error ->
                throw SshError(SshFailures.classify(error), "\"$command\": ${error.message}", error)
            }
            writer.join(5_000)
            readers.forEach { it.join(5_000) }
            val status = cmd.exitStatus
            if (status == null) {
                // the channel closed with no exit status (a signal, or a lost link): the write's error, if any, says more
                writeError?.let { throw SshError(SshFailures.classify(it), "write the command's stdin: ${it.message}", it) }
            }
            return ExecResult(stdout.toByteArray(), String(stderr.toByteArray(), Charsets.UTF_8), status)
        }
    }

    /**
     * A stream to [port] on the server's own 127.0.0.1, as `ssh -L` makes one: nothing runs on the server for it, and no root is
     * needed. [LocalRefused] when the server says no; an SshError when it does not answer in [openMs], which then is the
     * session's bound for every channel it opens.
     */
    fun local(port: Int, openMs: Int): LocalStream {
        client.connection.timeoutMs = openMs
        return try {
            LocalStream(client.newDirectConnection("127.0.0.1", port))
        } catch (error: Exception) {
            val said = generateSequence<Throwable>(error) { it.cause }.take(8).filterIsInstance<OpenFailException>().firstOrNull()
            if (said != null) throw LocalRefused(said.reason == OpenFailException.Reason.ADMINISTRATIVELY_PROHIBITED, error)
            throw SshError(SshFailures.classify(error), "a stream to the server's own port: ${error.message}", error)
        }
    }

    /** Never more than the remote window at once, so a write never waits inside sshj's stream for the window to open. */
    private fun writeStdin(cmd: Session.Command, stdin: ByteArray?, writing: AtomicLong, written: AtomicLong) {
        val out = cmd.outputStream
        val data = stdin ?: ByteArray(0)
        var offset = 0
        while (offset < data.size && cmd.isOpen && cmd.exitStatus == null) {
            val window = cmd.remoteWinSize
            if (window <= 0) {
                Thread.sleep(5)
                continue
            }
            val size = minOf(CHUNK.toLong(), window, (data.size - offset).toLong()).toInt()
            writing.set(System.nanoTime())
            out.write(data, offset, size)
            out.flush()
            writing.set(0)
            offset += size
            written.set(offset.toLong())
        }
        // the end of stdin; a command that already exited closed its channel, and with it this stream
        if (cmd.isOpen && cmd.exitStatus == null) out.close()
    }

    /**
     * The deadline and the stalled write (see [exec]). [written]: an upload's bytes sent so far, null when the call has none to
     * speak of; with the window the server still grants, the most it ever let us send — which grows only when the server
     * took more (sshj gives the window back on its SSH_MSG_CHANNEL_WINDOW_ADJUST). Read [written] FIRST: a write in between
     * then only lowers the sum, so a growth seen after the first sample is the server's (the first, read in the middle of a
     * write, may be low by a chunk: one early mark, ~0.5 s into the upload — the review's N1).
     */
    private fun watchdog(cmd: Session.Command, deadlineMs: Long, writing: AtomicLong, cut: AtomicReference<SshFailure?>,
        done: CountDownLatch, written: AtomicLong?): Thread =
        thread(isDaemon = true, name = "ssh-watch") {
            val end = System.nanoTime() + deadlineMs * 1_000_000
            var granted = -1L
            try {
                while (true) {
                    Thread.sleep(250)
                    val now = System.nanoTime()
                    if (written != null) {
                        val sum = written.get() + cmd.remoteWinSize
                        if (sum > granted) {
                            if (granted >= 0) moved.set(now)
                            granted = sum
                        }
                    }
                    val since = writing.get()
                    val kind = when {
                        since != 0L && now - since > STALL_MS * 1_000_000 -> SshFailure.CLOSED
                        now > end -> SshFailure.TIMEOUT
                        else -> null
                    } ?: continue
                    cut.set(kind)
                    if (kind == SshFailure.TIMEOUT && writing.get() == 0L) {
                        // no write holds sshj's locks: the channel is asked to close and the session stays; sshd answers
                        // once the command exits, and the closer's own wait is bounded by the connection's timeout
                        thread(isDaemon = true, name = "ssh-close") { runCatching { cmd.close() } }
                    } else {
                        // a write in progress on a dead path holds sshj's locks: the socket, which takes none, is closed and
                        // every wait on the transport ends
                        runCatching { client.socket?.close() }
                    }
                    done.countDown()
                    return@thread
                }
            } catch (_: InterruptedException) {
                // the call ended first
            }
        }

    /**
     * Ends the session at once, even from another thread while an exec waits on a dead path (an app's Cancel): the socket
     * first, which takes no sshj lock, then sshj's own teardown.
     */
    override fun close() {
        runCatching { client.socket?.close() }
        runCatching { client.disconnect() }
        runCatching { client.close() }
    }

    companion object {
        /** stdin's chunk: no more than this, nor than the remote window, per write. */
        private const val CHUNK = 32 * 1024

        /** A chunk that makes no progress this long: the link is lost (the keepalive's own bound, which cannot run then). */
        private const val STALL_MS = 30_000L

        /** Before the one retry of a transient failure: a provider's brief refusal is often over a second later. */
        private const val RETRY_PAUSE_MS = 1_500L

        /**
         * Connects to [target], checks its host key against [pins] (TOFU), and signs in. Throws [HostKeyChanged] for a new
         * key, SshError for everything else; nothing is left open on a failure. [through]: asked before each attempt for a
         * connected socket to the host and port by another way (the app's VPN, card p3-ssh-via-vpn), which takes sshj's own
         * connect as done; null: directly. [tries]: 1 for a caller that somebody waits for on the screen.
         */
        fun open(target: SshTarget, pins: HostKeyPins, timeouts: SshTimeouts = SshTimeouts(), tries: Int = 2, through: (String, Int) -> Socket? = { _, _ -> null }): SshSession {
            val keys = (target.auth as? SshAuth.Key)?.let { loadKey(it) }
            var lastError: Exception? = null
            for (attempt in 1..tries) {
                val verifier = TofuVerifier(pins, target)
                val moved = AtomicLong(0)
                val client = newClient(timeouts, moved)
                client.addHostKeyVerifier(verifier)
                val ended = AtomicReference<DisconnectReason?>()
                client.transport.disconnectListener = DisconnectListener { reason, _ -> ended.compareAndSet(null, reason) }
                try {
                    through(target.host, target.port)?.let { ready ->
                        client.socketFactory = object : SocketFactory() {
                            override fun createSocket(): Socket = ready
                            override fun createSocket(host: String?, port: Int): Socket = ready
                            override fun createSocket(host: String?, port: Int, localHost: InetAddress?, localPort: Int): Socket = ready
                            override fun createSocket(host: InetAddress?, port: Int): Socket = ready
                            override fun createSocket(address: InetAddress?, port: Int, localAddress: InetAddress?, localPort: Int): Socket = ready
                        }
                    }
                    client.connect(target.host, target.port)
                } catch (error: Exception) {
                    runCatching { client.close() }
                    verifier.change?.let { throw it }
                    val kind = SshFailures.classify(error)
                    val failure = SshError(kind, "connect to ${target.host}:${target.port}: ${error.message}", error)
                    lastError = failure
                    if (kind.retryable && attempt < tries) {
                        Thread.sleep(RETRY_PAUSE_MS)
                        continue
                    }
                    throw failure
                }
                try {
                    signIn(client, target, keys)
                    return SshSession(client, moved)
                } catch (error: Exception) {
                    // (read before our own goodbye below, which is an end with a reason too)
                    val kind = if (passwordRefused(client, target, ended.get())) SshFailure.AUTH else SshFailures.classify(error)
                    runCatching { client.disconnect() }
                    runCatching { client.close() }
                    // a refused login is never retried; one cut short, which the server may have counted, is, once
                    val failure = SshError(kind, "sign in as ${target.user}: ${error.message}", error, signingIn = true)
                    lastError = failure
                    if (kind.retryable && attempt < tries) {
                        Thread.sleep(RETRY_PAUSE_MS)
                        continue
                    }
                    throw failure
                }
            }
            throw lastError ?: SshError(SshFailure.OTHER, "no attempt made")
        }

        private fun newClient(timeouts: SshTimeouts, moved: AtomicLong): SSHClient {
            val config = DefaultConfig().apply {
                keepAliveProvider = object : KeepAliveProvider() {
                    override fun provide(connection: ConnectionImpl): KeepAlive = UploadAwareKeepAlive(connection, timeouts.keepAliveMisses, moved)
                }
                // sshj 0.38 offers an RSA certificate only as ssh-rsa-cert-v01, signed with SHA-1, which OpenSSH 8.8 and
                // later refuse (review F3): the SHA-2 forms go just before it, so nothing else in the order moves (the
                // host-key preference included, which the pins follow)
                val at = keyAlgorithms.indexOfFirst { it.name == "ssh-rsa-cert-v01@openssh.com" }.let { if (it < 0) keyAlgorithms.size else it }
                keyAlgorithms = keyAlgorithms.toMutableList().apply {
                    addAll(at, listOf(
                        KeyAlgorithms.Factory("rsa-sha2-512-cert-v01@openssh.com", SignatureRSA.FactoryRSASHA512(), KeyType.RSA_CERT),
                        KeyAlgorithms.Factory("rsa-sha2-256-cert-v01@openssh.com", SignatureRSA.FactoryRSASHA256(), KeyType.RSA_CERT),
                    ))
                }
            }
            return SSHClient(config).apply {
                connectTimeout = timeouts.connectMs
                // the socket's read bound only matters for the banner (sshj's reader carries on past a timeout after
                // connect): the handshake's, not 60 s twice over (review F5)
                timeout = timeouts.handshakeMs
                transport.timeoutMs = timeouts.handshakeMs
                // before connect: sshj starts the keepalive thread in connect, and only if an interval is set by then
                connection.keepAlive.keepAliveInterval = timeouts.keepAliveSeconds
            }
        }

        private fun signIn(client: SSHClient, target: SshTarget, keys: KeyProvider?) {
            when (val auth = target.auth) {
                is SshAuth.Key -> client.authPublickey(target.user, requireNotNull(keys) { "the key was not loaded" })
                is SshAuth.Password -> {
                    // password, then keyboard-interactive with the same password for servers that allow only that
                    val finder = PasswordUtils.createOneOff(auth.password.toCharArray())
                    val interactive = PasswordUtils.createOneOff(auth.password.toCharArray())
                    client.auth(target.user, AuthPassword(finder), AuthKeyboardInteractive(PasswordResponseProvider(interactive)))
                }
            }
        }

        /**
         * The server refused the password itself, whatever became of keyboard-interactive after it (fail2ban drops the packets
         * from there on): it still lists the method it refused. One that takes no passwords at all does not list it. Or it
         * [ended] the connection with a reason of its own instead (MaxAuthTries 1), which sshj forgets over the second method.
         */
        private fun passwordRefused(client: SSHClient, target: SshTarget, ended: DisconnectReason?): Boolean =
            target.auth is SshAuth.Password &&
                ("password" in client.userAuth.allowedMethods || ended != null && ended !in SshFailures.LINK_GONE)

        /** Parses the key (and its certificate) now, with no network: SshError(KEY_FORMAT or KEY_PASSPHRASE) otherwise. */
        fun loadKey(key: SshAuth.Key): KeyProvider {
            val passphrase = key.passphrase?.takeIf { it.isNotEmpty() }
            val finder: PasswordFinder? = passphrase?.let { PasswordUtils.createOneOff(it.toCharArray()) }
            val encrypted = encryptedKeyText(key.privateKey)
            val provider = try {
                SSHClient(DefaultConfig()).loadKeys(key.privateKey, null, finder)
            } catch (error: Exception) {
                throw keyError(error, passphrase != null, encrypted)
            }
            try {
                // sshj reads a key lazily; read it now so a bad key fails here, not at the server
                check(provider.public != null && provider.private != null) { "the key file holds no key" }
            } catch (error: Exception) {
                throw keyError(error, passphrase != null, encrypted)
            }
            val certificate = key.certificate?.takeIf { it.isNotBlank() } ?: return provider
            return withCertificate(provider, certificate)
        }

        /** The key's login offers [certificate] in place of its plain public key; a certificate of another key is refused. */
        private fun withCertificate(key: KeyProvider, certificate: String): KeyProvider {
            val parsed = try {
                OpenSSHKeyFileUtil.initPubKey(StringReader(certificate.trim() + "\n"))
            } catch (error: Exception) {
                throw SshError(SshFailure.KEY_FORMAT, "read the certificate: ${error.message}", error)
            }
            val cert = parsed.pubKey as? Certificate<*>
                ?: throw SshError(SshFailure.KEY_FORMAT, "the certificate file holds a plain public key, not a certificate")
            val ownKey = key.public
            if (HostKeys.fingerprint(cert.key) != HostKeys.fingerprint(ownKey)) {
                throw SshError(SshFailure.KEY_FORMAT, "the certificate is for another key")
            }
            val private = key.private
            return object : KeyProvider {
                override fun getPrivate(): PrivateKey = private
                override fun getPublic(): PublicKey = cert
                override fun getType(): KeyType = parsed.type
            }
        }

        /**
         * A legacy PEM key that says it is encrypted (`Proc-Type: 4,ENCRYPTED`). A wrong passphrase decrypts it to bytes whose CBC
         * padding passes by chance about once in 255 tries, and those then fail in the key's own parser («problem creating … private
         * key»), not as a passphrase (CI, 2026-11-24). PKCS#8 (BouncyCastle wraps every failure of its decryption) and PuTTY files
         * (sshj checks their MAC) name a wrong passphrase already (B1 fix review F1).
         */
        private fun encryptedKeyText(text: String): Boolean = "Proc-Type: 4,ENCRYPTED" in text

        private fun keyError(error: Exception, hadPassphrase: Boolean, encrypted: Boolean): SshError {
            val message = error.message.orEmpty().lowercase()
            // a passphrase given for a legacy PEM key that says it is encrypted, and its decrypted bytes failing as a key: the
            // passphrase is wrong (a file damaged in its structure fails before, as a format; damage inside the encrypted body
            // cannot be told from a wrong passphrase: B1 fix review F1 and its verify)
            val passphraseProblem = SshFailures.classify(error) == SshFailure.KEY_PASSPHRASE ||
                (hadPassphrase && encrypted && "problem creating" in message) ||
                "passphrase" in message || "password" in message || "decrypt" in message || "encrypted" in message
            val kind = if (passphraseProblem) SshFailure.KEY_PASSPHRASE else SshFailure.KEY_FORMAT
            val what = if (kind == SshFailure.KEY_PASSPHRASE && !hadPassphrase) "the key is encrypted and no passphrase was given"
            else "read the key: ${error.message}"
            return SshError(kind, what, error)
        }

        private fun drain(input: InputStream, into: ByteArrayOutputStream): Thread =
            thread(isDaemon = true, name = "ssh-drain") {
                runCatching { input.copyTo(into) }
            }
    }
}

/**
 * sshj's KEEP_ALIVE (its KeepAliveRunner: a keepalive@openssh.com ping each interval once signed in, the link lost after
 * [misses] of them unanswered), except that unanswered pings are no lost link while the server keeps taking an upload
 * (2.6.1 item 13). A ping waits behind the upload's data, up to a whole window (2 MB): at 70 KB/s that is 30 s, and every
 * try of a working 17 MB upload was cut as dead (zoo guest, 2026-12-21: the box's file still grew after the app had quit).
 * The link counts as lost when the pings go unanswered AND the server took nothing for as long ([moved]): a dead link
 * still in ~30–40 s, a slow one never.
 */
private class UploadAwareKeepAlive(connection: ConnectionImpl, private val misses: Int, private val moved: AtomicLong) :
    KeepAlive(connection, "sshj-KeepAliveRunner") {
    private val pings = java.util.ArrayDeque<Promise<SSHPacket, ConnectionException>>()

    override fun doKeepAlive() {
        // (as sshj's own: nothing before the connection's service is the one running, i.e. before the sign-in)
        if (conn != conn.transport.service) return
        while (pings.peekFirst()?.isFulfilled == true) pings.removeFirst()
        if (linkLost(pings.size, misses, keepAliveInterval, moved.get(), System.nanoTime())) {
            throw ConnectionException(DisconnectReason.CONNECTION_LOST, "Did not receive any keep-alive response for ${misses * keepAliveInterval} seconds")
        }
        pings.addLast(conn.sendGlobalRequest("keepalive@openssh.com", true, ByteArray(0)))
    }
}

/**
 * UploadAwareKeepAlive's verdict: [unanswered] pings, at least [misses] of them, and the server took nothing of an upload
 * for the same [misses] intervals ([moved]: System.nanoTime of the last time it did; 0: never) — [now] the same clock's.
 */
internal fun linkLost(unanswered: Int, misses: Int, intervalSeconds: Int, moved: Long, now: Long): Boolean =
    unanswered >= misses && (moved == 0L || now - moved > misses * intervalSeconds * 1_000_000_000L)

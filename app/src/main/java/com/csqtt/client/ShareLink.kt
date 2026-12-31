package com.csqtt.client

import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.os.ParcelFileDescriptor
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * The guests' packets to the core (rust-client dispatcher.rs run_share, card p3-share-path): the shared network's
 * descriptor and the resolvers a guest's names go to, in one message on a connection of its own. The core serves the
 * network for as long as that connection is open. A second message takes over before the first connection closes.
 */
internal class ShareLink(private val tun: ParcelFileDescriptor) {
    private val turn = Mutex()
    private var socket: LocalSocket? = null

    /** Set before the turn is waited for: a [give] that waits for its core ends on it. */
    @Volatile
    private var closed = false

    /** The core is to have the network: a core that starts again is given it anew. */
    @Volatile
    var carried = false
        private set

    /**
     * Hands the network to the core that runs now, asking until it answers: with «Свой звонок» a core opens its door only
     * once it is signed in to VK. False: the network was closed or let go meanwhile.
     */
    suspend fun give(resolvers: List<String>): Boolean {
        carried = true
        return again(resolvers)
    }

    /** [give] for a core that has started again, where one is to have the network at all. */
    suspend fun again(resolvers: List<String>): Boolean = withContext(Dispatchers.IO) {
        turn.withLock {
            var pause = FIRST_PAUSE_MS
            while (!closed && carried) {
                val next = LocalSocket()
                if (runCatching { send(next, resolvers) }.getOrDefault(false)) {
                    socket?.let { runCatching { it.close() } }
                    socket = next
                    return@withLock true
                }
                runCatching { next.close() }
                delay(pause)
                pause = (pause * 5 / 4).coerceAtMost(LAST_PAUSE_MS)
            }
            false
        }
    }

    /** The guests' packets go nowhere from now on; the network stands. */
    suspend fun letGo() {
        carried = false
        turn.withLock {
            // given again meanwhile
            if (!carried) hangUp()
        }
    }

    private fun hangUp() {
        socket?.let { runCatching { it.close() } }
        socket = null
    }

    private fun send(socket: LocalSocket, resolvers: List<String>): Boolean {
        socket.connect(LocalSocketAddress(SOCKET, LocalSocketAddress.Namespace.ABSTRACT))
        socket.setFileDescriptorsForSend(arrayOf(tun.fileDescriptor))
        socket.outputStream.write(message(resolvers).toByteArray(Charsets.US_ASCII))
        socket.outputStream.flush()
        socket.soTimeout = 1_000
        return socket.inputStream.read() == 1
    }

    /** The core lets the network go, and so does csqtt: with the last descriptor its interface goes too. */
    suspend fun close() {
        closed = true
        turn.withLock {
            hangUp()
            runCatching { tun.close() }
        }
    }

    companion object {
        private const val FIRST_PAUSE_MS = 50L
        private const val LAST_PAUSE_MS = 500L

        /** The core's `-share-uds`. */
        const val SOCKET = "csqtt_share_uds"

        /** The core reads 64 bytes, the VPN has two resolvers at most, and a message is never empty. */
        fun message(resolvers: List<String>): String = resolvers.take(2).joinToString(",").ifEmpty { "none" }
    }
}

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
    private var closed = false

    /** Hands the network to the core that runs now, asking for [forMs] until it answers. */
    suspend fun give(resolvers: List<String>, forMs: Long): Boolean = withContext(Dispatchers.IO) {
        turn.withLock {
            val until = System.nanoTime() + forMs * 1_000_000
            while (!closed) {
                val next = LocalSocket()
                if (runCatching { send(next, resolvers) }.getOrDefault(false)) {
                    socket?.let { runCatching { it.close() } }
                    socket = next
                    return@withLock true
                }
                runCatching { next.close() }
                if (System.nanoTime() >= until) break
                delay(50)
            }
            false
        }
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
    suspend fun close() = turn.withLock {
        closed = true
        socket?.let { runCatching { it.close() } }
        socket = null
        runCatching { tun.close() }
        Unit
    }

    companion object {
        /** The core's `-share-uds`. */
        const val SOCKET = "csqtt_share_uds"

        /** The core reads 64 bytes, the VPN has two resolvers at most, and a message is never empty. */
        fun message(resolvers: List<String>): String = resolvers.take(2).joinToString(",").ifEmpty { "none" }
    }
}

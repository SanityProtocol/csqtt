// SPDX-FileCopyrightText: 2026 SanityProtocol
// SPDX-License-Identifier: PolyForm-Noncommercial-1.0.0
package com.csqtt.deploy.run

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import kotlin.concurrent.thread

/** Card p3-server-panel-fixes: the check from outside opens a server under «Защита от сканеров» with an ICE check of its own. */
class IceProbeTest {
    @Test
    fun theCheckIsTheBytesTheServersOwnCodeMakes() {
        // shared/ice.rs `the_outside_checks_vector`: the same inputs, the same bytes
        val check = IceProbe.check("outside-check-password", "Out1".toByteArray(), byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8), 29_500_000,
            ByteArray(8) { 9 }, 7)
        assertEquals(
            "000100502112a44242434445464748494c51776f000600094c4d72763a4f757431000000c05700040007000a802a0008090909090909090900250000002400046e7f21ff000800147fb3c550fff9810a566300c837314e3d6bfe2eb6802800046d9381c2",
            check.bytes.joinToString("") { "%02x".format(it) },
        )
        assertEquals("BCDEFGHIL", String(check.transaction, 0, 9))
    }

    @Test
    fun aLockedServerThatAnswersOnlyTheCheckIsHeard() {
        // a server under the lock: silent to a bare hello, a Binding success to the opening check
        DatagramSocket(0, InetAddress.getLoopbackAddress()).use { server ->
            val responder = thread {
                val buffer = ByteArray(2_048)
                repeat(2) {
                    val packet = DatagramPacket(buffer, buffer.size)
                    server.receive(packet)
                    if (buffer[0] == 0.toByte() && buffer[1] == 1.toByte()) {
                        val answer = ByteArray(20).also { it[0] = 1; it[1] = 1; buffer.copyInto(it, 4, 4, 20) }
                        server.send(DatagramPacket(answer, answer.size, packet.socketAddress))
                    }
                }
            }
            server.soTimeout = 5_000
            assertTrue(Outside.udp("127.0.0.1", server.localPort, tries = 1, waitMs = 1_000, password = "a-password-0001"))
            responder.join(5_000)
        }
        // without a password, a locked server is silent: the hello alone goes unanswered, as before this card
        DatagramSocket(0, InetAddress.getLoopbackAddress()).use { server ->
            val responder = thread {
                val buffer = ByteArray(2_048)
                try {
                    val packet = DatagramPacket(buffer, buffer.size)
                    server.soTimeout = 2_000
                    server.receive(packet)
                } catch (_: Exception) {
                }
            }
            assertFalse(Outside.udp("127.0.0.1", server.localPort, tries = 1, waitMs = 300))
            responder.join(5_000)
        }
    }

    @Test
    fun anOlderServerStillAnswersTheHelloThatFollowsTheCheck() {
        // a server from before the checks drops the STUN and answers the ClientHello
        DatagramSocket(0, InetAddress.getLoopbackAddress()).use { server ->
            val kinds = mutableListOf<Int>()
            val responder = thread {
                val buffer = ByteArray(2_048)
                repeat(2) {
                    val packet = DatagramPacket(buffer, buffer.size)
                    server.receive(packet)
                    kinds += buffer[0].toInt()
                    if (buffer[0] == 22.toByte()) {
                        val answer = ByteArray(40).also { it[0] = 22; it[1] = 0xfe.toByte(); it[2] = 0xfd.toByte(); it[13] = 2 }
                        server.send(DatagramPacket(answer, answer.size, packet.socketAddress))
                    }
                }
            }
            server.soTimeout = 5_000
            assertTrue(Outside.udp("127.0.0.1", server.localPort, tries = 1, waitMs = 1_000, password = "a-password-0001"))
            responder.join(5_000)
            assertEquals("the check first, then the hello, from one socket", listOf(0, 22), kinds)
        }
    }

    @Test
    fun anAnswerToAnotherCheckIsNoAnswer() {
        val check = IceProbe.check("a-password-0001", java.security.SecureRandom())
        val other = ByteArray(20).also { it[0] = 1; it[1] = 1 }
        assertFalse(IceProbe.answers(other, other.size, check.transaction))
        val mine = ByteArray(20).also { it[0] = 1; it[1] = 1; check.transaction.copyInto(it, 8) }
        assertTrue(IceProbe.answers(mine, mine.size, check.transaction))
        assertFalse(IceProbe.answers(mine, 19, check.transaction))
    }
}

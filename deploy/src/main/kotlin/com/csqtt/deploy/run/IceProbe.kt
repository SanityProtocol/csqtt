// SPDX-FileCopyrightText: 2026 SanityProtocol
// SPDX-License-Identifier: PolyForm-Noncommercial-1.0.0
//
// Card p3-server-panel-fixes: the opening ICE check a phone's stream starts with (shared/ice.rs, card 6), in its browser look,
// for the engine's check from outside. A server under «Защита от сканеров» — on by default since this card — answers a bare
// ClientHello from an address no check opened with silence, so the check from outside sends this first: the server answers
// it with a Binding success (lock on or off), which is the UDP answer wanted, and its address is then open for the hello.
// From the connection's password to the bytes, as shared/ice.rs makes them; `the_outside_checks_vector` there and IceProbeTest
// here hold the same bytes, so the two cannot drift apart unseen.
package com.csqtt.deploy.run

import java.util.zip.CRC32
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

internal object IceProbe {
    private const val B64 = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"
    private const val MAGIC_COOKIE = 0x2112_A442
    private const val BINDING_REQUEST = 0x0001
    private const val BINDING_SUCCESS = 0x0101
    private const val ATTR_USERNAME = 0x0006
    private const val ATTR_MESSAGE_INTEGRITY = 0x0008
    private const val ATTR_PRIORITY = 0x0024
    private const val ATTR_USE_CANDIDATE = 0x0025
    private const val ATTR_FINGERPRINT = 0x8028
    private const val ATTR_ICE_CONTROLLING = 0x802A
    private const val ATTR_NETWORK_INFO = 0xC057
    private const val FINGERPRINT_XOR = 0x5354_554EL

    /** A browser's checks' PRIORITY (shared/ice.rs `PEER_PRIORITY`). */
    private const val PEER_PRIORITY = (110 shl 24) or (32_545 shl 8) or 255

    /** GOOG-NETWORK-INFO's cost (shared/ice.rs `NETWORK_COST`). */
    private const val NETWORK_COST = 10

    /** One check and the transaction id its answer echoes. */
    class Check(val bytes: ByteArray, val transaction: ByteArray)

    /**
     * The check of [password]'s server for the client ufrag [c] (4 base64 characters), the id's 8 [drawn] random bytes, the
     * phone's minute [slot] (Unix time / 60), a [tieBreaker] of 8 bytes and a [networkId].
     */
    fun check(password: String, c: ByteArray, drawn: ByteArray, slot: Long, tieBreaker: ByteArray, networkId: Int): Check {
        val key = hkdf("csqtt ice v1".toByteArray(), wrapKey(password), "key".toByteArray())
        val serverUfrag = b64(mac(key, "su", c), 16).copyOf(4)
        val ps = b64(mac(key, "sp", c), 24)
        val id = ByteArray(12)
        for (index in 0 until 8) id[index] = B64[drawn[index].toInt() and 63].code.toByte()
        val stream = mac(key, "t", id.copyOf(8))
        val sealed = (slot.toInt() and 0xFF_FFFF) xor
            (((stream[0].toInt() and 0xFF) shl 16) or ((stream[1].toInt() and 0xFF) shl 8) or (stream[2].toInt() and 0xFF))
        b64(byteArrayOf((sealed shr 16).toByte(), (sealed shr 8).toByte(), sealed.toByte()), 4).copyInto(id, 8)
        val message = Stun(BINDING_REQUEST, id)
            .attribute(ATTR_USERNAME, serverUfrag + ":".toByteArray() + c)
            .attribute(ATTR_NETWORK_INFO, u16(networkId) + u16(NETWORK_COST))
            .attribute(ATTR_ICE_CONTROLLING, tieBreaker)
            .attribute(ATTR_USE_CANDIDATE, ByteArray(0))
            .attribute(ATTR_PRIORITY, u32(PEER_PRIORITY.toLong()))
            .signed(ps)
        return Check(message, id)
    }

    /** A check with fresh random parts, for now. */
    fun check(password: String, random: java.security.SecureRandom, nowMs: Long = System.currentTimeMillis()): Check {
        val c = ByteArray(4).also { random.nextBytes(it) }.map { B64[it.toInt() and 63].code.toByte() }.toByteArray()
        return check(password, c, ByteArray(8).also { random.nextBytes(it) }, nowMs / 60_000, ByteArray(8).also { random.nextBytes(it) }, 1)
    }

    /** Whether [datagram] is a Binding success answering [transaction]. */
    fun answers(datagram: ByteArray, length: Int, transaction: ByteArray): Boolean =
        length >= 20 && ((datagram[0].toInt() and 0xFF) shl 8 or (datagram[1].toInt() and 0xFF)) == BINDING_SUCCESS &&
            (8 until 20).all { datagram[it] == transaction[it - 8] }

    /** The password's wrap key, as the server derives it (`derive_wrap_key`): HKDF-SHA256. */
    internal fun wrapKey(password: String): ByteArray =
        hkdf("CSQTT-WRAP-v1".toByteArray(), password.toByteArray(), "rtp-obfs/chacha20poly1305".toByteArray())

    /** HKDF-SHA256, 32 bytes out (one block). */
    private fun hkdf(salt: ByteArray, ikm: ByteArray, info: ByteArray): ByteArray {
        val prk = hmac("HmacSHA256", salt, ikm)
        return hmac("HmacSHA256", prk, info + byteArrayOf(1))
    }

    private fun mac(key: ByteArray, label: String, data: ByteArray): ByteArray = hmac("HmacSHA256", key, label.toByteArray() + data)

    private fun hmac(algorithm: String, key: ByteArray, data: ByteArray): ByteArray =
        Mac.getInstance(algorithm).run {
            init(SecretKeySpec(key, algorithm))
            doFinal(data)
        }

    /** shared/ice.rs `b64_into`: 3 bytes → 4 characters, [count] characters from as many whole groups as they need. */
    private fun b64(input: ByteArray, count: Int): ByteArray = ByteArray(count) { index ->
        val group = index / 4
        val bits = ((input[group * 3].toInt() and 0xFF) shl 16) or ((input[group * 3 + 1].toInt() and 0xFF) shl 8) or
            (input[group * 3 + 2].toInt() and 0xFF)
        B64[(bits shr (18 - 6 * (index % 4))) and 63].code.toByte()
    }

    private fun u16(value: Int) = byteArrayOf((value shr 8).toByte(), value.toByte())

    private fun u32(value: Long) = byteArrayOf((value shr 24).toByte(), (value shr 16).toByte(), (value shr 8).toByte(), value.toByte())

    /** shared/ice.rs `Builder`: the header, attributes padded to 4, then MESSAGE-INTEGRITY and FINGERPRINT. */
    private class Stun(type: Int, transaction: ByteArray) {
        private var bytes = u16(type) + byteArrayOf(0, 0) + u32(MAGIC_COOKIE.toLong()) + transaction

        fun attribute(kind: Int, value: ByteArray): Stun {
            bytes += u16(kind) + u16(value.size) + value + ByteArray((4 - value.size % 4) % 4)
            return this
        }

        private fun setLength(trailing: Int) {
            u16(bytes.size - 20 + trailing).copyInto(bytes, 2)
        }

        fun signed(pwd: ByteArray): ByteArray {
            setLength(24)
            attribute(ATTR_MESSAGE_INTEGRITY, hmac("HmacSHA1", pwd, bytes))
            setLength(8)
            val crc = CRC32().apply { update(bytes) }.value xor FINGERPRINT_XOR
            attribute(ATTR_FINGERPRINT, u32(crc))
            return bytes
        }
    }
}

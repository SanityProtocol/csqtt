// SPDX-FileCopyrightText: 2026 SanityProtocol
// SPDX-License-Identifier: PolyForm-Noncommercial-1.0.0
//
// A backup of csqttPanel on its way to a new server (card p3-backup; rust-server/backup.rs has the format). The client opens the
// owner's file itself and sends what is in it sealed again, with a key of this one run that travels last, in the run's secrets:
// what an upload that was cut leaves on the box opens nothing, and the owner's password never leaves the client.
package com.csqtt.deploy.run

import org.bouncycastle.crypto.digests.SHA256Digest
import org.bouncycastle.crypto.generators.PKCS5S2ParametersGenerator
import org.bouncycastle.crypto.params.KeyParameter
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

object BackupSeal {
    /** The format's own words, the same for every reader. */
    const val PRODUCT = "csqttPanel"
    const val FORMAT = 1
    /** The newest number a file may have (backup.rs `FORMAT`): 2 where a key or a group has a binding to a device of its own. */
    const val NEWEST = 2
    private val AAD = "csqttPanel backup 1".toByteArray()
    private const val TAG_BITS = 128
    private const val KEY_BITS = 256

    /** What goes to the box: the sealed file, and the key it opens with ([RunPlan.secrets]). */
    class OnTheWay(val bytes: ByteArray, val key: String) {
        override fun toString() = "OnTheWay(${bytes.size} bytes)"
    }

    /** PBKDF2-HMAC-SHA256, 32 bytes, over the password's UTF-8 bytes. */
    fun key(password: String, salt: ByteArray, iterations: Int): ByteArray =
        (PKCS5S2ParametersGenerator(SHA256Digest()).apply { init(password.toByteArray(), salt, iterations) }.generateDerivedParameters(KEY_BITS) as KeyParameter).key

    private fun cipher(mode: Int, key: ByteArray, nonce: ByteArray): Cipher = Cipher.getInstance("AES/GCM/NoPadding").apply {
        init(mode, SecretKeySpec(key, "AES"), GCMParameterSpec(TAG_BITS, nonce))
        updateAAD(AAD)
    }

    /** Throws (AEADBadTagException) when the key is not the one it was sealed with. */
    fun open(sealed: ByteArray, key: ByteArray, nonce: ByteArray): ByteArray = cipher(Cipher.DECRYPT_MODE, key, nonce).doFinal(sealed)

    /** [plain], the content of a backup or an old export, sealed for one run. The key is random, so one round makes it. */
    fun forTheWay(plain: ByteArray, random: SecureRandom = SecureRandom()): OnTheWay {
        fun bytes(n: Int) = ByteArray(n).also(random::nextBytes)
        val base64 = Base64.getEncoder()
        val password = bytes(32).joinToString("") { "%02x".format(it) }
        val (salt, nonce) = bytes(16) to bytes(12)
        val data = base64.encodeToString(cipher(Cipher.ENCRYPT_MODE, key(password, salt, 1), nonce).doFinal(plain))
        val sha = MessageDigest.getInstance("SHA-256").digest(data.toByteArray()).joinToString("") { "%02x".format(it) }
        val file = """{"product":"$PRODUCT","backup":$FORMAT,"locked":{"iter":1,"salt":"${base64.encodeToString(salt)}",""" +
            """"nonce":"${base64.encodeToString(nonce)}"},"sha256":"$sha","data":"$data"}"""
        return OnTheWay(file.toByteArray(), password)
    }
}

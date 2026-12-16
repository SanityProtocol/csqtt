package com.csqtt.client

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** M-172: no VK hash and no tunnel password on the core's command line; both travel in its environment. */
class CoreArgsCarryNoSecretTest {
    private val hashes = listOf("-WhashOne1234567890", "hashTwo1234567890ab")
    private val password = "tunnel-password-42"

    private fun assertNoSecret(command: List<String>) {
        val line = command.joinToString(" ")
        hashes.forEach { assertFalse("hash in argv: $line", line.contains(it)) }
        assertFalse("password in argv: $line", line.contains(password))
        assertFalse("-vk" in command)
        assertFalse("--vk" in command)
    }

    @Test
    fun tunnelCommandCarriesNoHashOrPassword() {
        val params = TunnelParams(
            peer = "203.0.113.7:56000",
            vkHashes = hashes.joinToString(","),
            workersPerHash = 10,
            port = 9000,
            connectionPassword = password,
            sessionSalt = "salt",
            generationId = 3,
        )
        val command = coreBaseCommand("/native/libclient.so", params, 10, "vkcalls")
        assertNoSecret(command)
        assertEquals("/native/libclient.so", command.first())
        assertTrue("-peer" in command && "-vk-hash-mode" in command && "-captcha-mode" in command)
    }

    @Test
    fun theCoreIsToldToRunTheCountAsItIsHeld() {
        // P3 B3: the slider moves in fives; without the flag the core rounds a count down to whole tens
        val params = TunnelParams(
            peer = "203.0.113.7:56000", vkHashes = hashes.joinToString(","), workersPerHash = 15, port = 9000,
            connectionPassword = password, sessionSalt = "salt", generationId = 3,
        )
        val command = coreBaseCommand("/native/libclient.so", params, 15, "vkcalls")
        val count = command.indexOf("-n")
        assertEquals(listOf("-n", "15", "-exact-workers"), command.subList(count, count + 3))
    }

    @Test
    fun secretsTravelInTheEnvironment() {
        val env = coreSecretEnv(password, hashes)
        assertEquals(password, env["CSQTT_PASSWORD"])
        assertEquals(hashes.joinToString(","), env["CSQTT_VK_HASHES"])
        assertEquals(emptyMap<String, String>(), coreSecretEnv("", emptyList()))
        assertEquals(setOf("CSQTT_VK_HASHES"), coreSecretEnv("", hashes).keys)
        // B6: the install's device key too; none given, none set (the core then sends no device id)
        val key = "000102030405060708090a0b0c0d0e0f"
        assertEquals(key, coreSecretEnv(password, hashes, key)["CSQTT_DEVICE_KEY"])
        assertFalse("CSQTT_DEVICE_KEY" in coreSecretEnv(password, hashes).keys)
    }

    @Test
    fun thePhonesLanguagesTravelInTheEnvironment() {
        // card p3-request-shape-like-web: the core's Accept-Language to VK is built from them
        assertEquals(mapOf("CSQTT_LOCALES" to "ru-RU,en-US"), coreLocaleEnv("ru-RU,en-US"))
        assertEquals(emptyMap<String, String>(), coreLocaleEnv(""))
    }

    @Test
    fun hashValidatorCommandCarriesNoHash() {
        assertNoSecret(VkHashValidator.buildCommand("/native/libclient.so", "firefox", "8202606,6287487"))
    }
}

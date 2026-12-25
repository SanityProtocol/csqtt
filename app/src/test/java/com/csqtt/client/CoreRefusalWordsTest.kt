package com.csqtt.client

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** Card p3-last-fixes (the operator, 2026-12-25): the core's marks («FATAL_AUTH: …») stay in the core, no screen shows one. */
class CoreRefusalWordsTest {
    /** Every refusal of the server's as the core words it (rust-client/protocol.rs, parse_config_response). */
    private val refusals: List<String> = run {
        val core = listOf(File("rust-client/protocol.rs"), File("../rust-client/protocol.rs")).first(File::isFile).readText()
        val body = core.substringAfter("pub fn parse_config_response").substringBefore("\n}\n")
        Regex("bail!\\(\\s*\"([^\"]+)\"").findAll(body).map { it.groupValues[1] }.toList()
    }
    private val marked = refusals.filter { it.startsWith("FATAL_") }
    private val programWord = Regex("[A-Z]+_[A-Z_]+")

    private fun assertPlain(shown: String) {
        assertFalse("a program word in «$shown»", programWord.containsMatchIn(shown))
        assertTrue("«$shown» says something", shown.any(Char::isLetter))
    }

    @Test
    fun `every refusal of the core's reads as words in all three places`() {
        assertEquals(marked.toString(), 6, marked.size)
        for (refusal in refusals) {
            // the worker's copy of it, which may reach «Логи» as it is (worker.rs)
            val copy = "[ВОРКЕР #3] Ошибка подключения, изолированный повтор через 5s: " +
                refusal.replace("FATAL_AUTH", "AUTH_RETRY").replace("FATAL_PROTOCOL", "PROTOCOL_RETRY")
            assertPlain(withoutLogStickers(copy))
            assertPlain(withoutLogStickers("GETCONF: $refusal"))
            // «Главная» and the notification show the cause; «Логи» says it after [СТОП]
            val cause = (RunKeeps.onFatal("handshake_rejected", refusal) as CoreFatal.Stop).cause
            assertPlain(StopCause.masked(cause, emptyList()))
            assertPlain(withoutLogStickers("[СТОП] $cause"))
        }
        for (refusal in marked) {
            assertNotNull("«$refusal» has words of its own", StopCause.refused(refusal))
            assertTrue(StopCause.refused(refusal)!!.first().isUpperCase())
        }
    }

    @Test
    fun `a key switched off and a key whose days are over`() {
        assertEquals("Ваш ключ деактивирован", StopCause.refused("FATAL_AUTH: аккаунт деактивирован"))
        assertEquals("Срок действия вашего ключа истёк", StopCause.refused("FATAL_AUTH: срок действия пароля истёк"))
        assertNull("another line is no refusal", StopCause.refused("Пароль подключения отключён или истёк"))
        assertNull(StopCause.refused(StopCause.VK_ACCOUNT_REFUSED))
    }

    @Test
    fun `what an earlier version stored reads well after the update`() {
        fun restored(stored: String) = StopCause.restored(stored, running = false, starting = false, current = null)
        assertEquals(StopCause.KEY_DISABLED, restored("FATAL_AUTH: аккаунт деактивирован"))
        assertEquals(StopCause.KEY_EXPIRED, restored("FATAL_AUTH: срок действия пароля истёк"))
        for (refusal in marked) assertPlain(restored(refusal)!!)
        assertPlain(restored("FATAL_OTHER: что-то новое")!!)
        for (own in listOf(StopCause.DEVICE_LIMIT, StopCause.DEVICE_BOUND, StopCause.PASSWORD_REFUSED, StopCause.VK_SIGN_IN)) {
            assertEquals("the app's own words stay", own, restored(own))
        }
        val tail = LogTail.encode(listOf(LogEntry(1, 1, "circuit_breaker", "[СТОП] FATAL_AUTH: аккаунт деактивирован", isError = true)))
        assertEquals("[СТОП] аккаунт деактивирован", LogTail.decode(tail).single().message)
    }
}

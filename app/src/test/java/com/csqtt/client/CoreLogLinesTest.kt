package com.csqtt.client

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Card p3-captcha-more, the review's F1: «Логи» show a line of the core only when the app's reader takes it by how it
 * begins, and the line the core prints when a stream of «В обход API» goes on to the captcha's entry began as none the
 * reader knew. The two beginnings the reader takes for that way are the ones the core prints.
 */
class CoreLogLinesTest {
    private val core = listOf(File("rust-client/auth.rs"), File("../rust-client/auth.rs")).first(File::isFile).readText()

    @Test
    fun `the core prints the lines of the way around the API as the reader takes them`() {
        // to the guest entry: begun, done, not done
        for (said in listOf(" выполнен", " не выполнен: ")) {
            assertTrue(said, core.contains("\"$CORE_GUEST_ENTRY #{credential_id}$said"))
        }
        assertTrue(core.contains("· переход на гостевой вход"))
        // and on to the entry with the captcha
        assertTrue(core.contains("\"$CORE_CAPTCHA_ENTRY #{credential_id}\""))
        // the two are told apart: neither begins as the other
        assertFalse(CORE_CAPTCHA_ENTRY.startsWith(CORE_GUEST_ENTRY) || CORE_GUEST_ENTRY.startsWith(CORE_CAPTCHA_ENTRY))
    }
}

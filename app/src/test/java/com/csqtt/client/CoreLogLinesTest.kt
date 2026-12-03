package com.csqtt.client

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Card p3-captcha-more, the review's F1: «Логи» show a line of the core only when the app's reader takes it by how it
 * begins. Card p3-vk-account-entry: the lines of the VK account the reader takes are the ones the core prints.
 */
class CoreLogLinesTest {
    private val core = listOf(File("rust-client/vk_account.rs"), File("../rust-client/vk_account.rs")).first(File::isFile).readText()

    @Test
    fun `the core prints the account's lines as the reader takes them`() {
        for (begins in listOf(CORE_TOKEN_STALE, CORE_TOKEN_FRESH, CORE_RATE_LIMIT)) {
            assertTrue(begins, core.contains("crate::log_error!(\"$begins"))
        }
    }
}

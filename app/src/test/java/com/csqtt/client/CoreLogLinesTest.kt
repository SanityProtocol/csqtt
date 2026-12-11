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

    /** Card p3-b6a-logs: «Динамически»'s grow and shrink reach «Логи» under keys of their own, the reader's heartbeat. */
    @Test
    fun `the core prints the streams' load and quiet lines as the reader takes them`() {
        val demand = listOf(File("rust-client/stream_demand.rs"), File("../rust-client/stream_demand.rs")).first(File::isFile).readText()
        for (begins in listOf(CORE_STREAM_LOAD, CORE_STREAM_IDLE)) {
            assertTrue(begins, demand.contains("crate::log_error!(\"[ПОТОКИ] $begins"))
        }
    }
}

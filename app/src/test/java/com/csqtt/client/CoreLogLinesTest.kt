package com.csqtt.client

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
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

    /** Item 24 of 2.6.1: the core's two lines on a download burst, each under its own key, and no other line's. */
    @Test
    fun `the core prints the downlink burst and its count as the reader takes them`() {
        val queue = listOf(File("rust-client/dispatcher.rs"), File("../rust-client/dispatcher.rs")).first(File::isFile).readText()
        for (begins in listOf(CORE_DOWNLINK_BURST, CORE_DOWNLINK_COUNT)) assertTrue(begins, queue.contains("\"$begins"))
        assertEquals("downlink_burst", downlinkRecordKey(CORE_DOWNLINK_BURST + ", чем телефон успел их принять"))
        assertEquals("downlink_evicted", downlinkRecordKey(CORE_DOWNLINK_COUNT + " за подключение: 1000 (очередь 320)"))
        assertNull(downlinkRecordKey("[ПОТОКИ] Отправлен ping"))
    }
}

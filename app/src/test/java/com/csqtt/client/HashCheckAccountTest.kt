package com.csqtt.client

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * The account the hash check asks VK with (the operator, 2026-12-03: «hash health check must use the vk account user is
 * currently connected to»; VkHashValidator.check).
 */
class HashCheckAccountTest {
    private val phone = listOf("111", "222")

    @Test
    fun `with the tunnel on, the account it is connected on, though another is selected for the next connection`() {
        assertEquals("111", hashCheckAccount(connected = "111", onPhone = phone, selected = "222"))
    }

    @Test
    fun `with no tunnel, the phone's selected account`() {
        assertEquals("222", hashCheckAccount(connected = null, onPhone = phone, selected = "222"))
        assertEquals("222", hashCheckAccount(connected = "", onPhone = phone, selected = "222"))
    }

    @Test
    fun `a connected account the phone no longer holds gives way to the selected one`() {
        assertEquals("222", hashCheckAccount(connected = "333", onPhone = phone, selected = "222"))
        assertEquals("", hashCheckAccount(connected = "333", onPhone = emptyList(), selected = ""))
    }
}

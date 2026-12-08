package com.csqtt.client

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Card p3-https-hello-like-chrome: «Отпечаток» is Chrome unless the user picked another, the phone's list is Chrome,
 * Firefox, Edge, Opera (Safari would claim an iPhone), and a stored value the list no longer has — Safari, picked before —
 * reads as the default, so the core never gets it from the phone.
 */
class FingerprintChoiceTest {
    @Test
    fun `nothing picked reads as Chrome`() {
        assertEquals("chrome", CsqttConstants.Tunnel.DEFAULT_FINGERPRINT)
        assertEquals("chrome", CsqttConstants.Tunnel.fingerprintOf(null))
    }

    @Test
    fun `the phone offers Chrome, Firefox, Edge and Opera`() {
        assertEquals(listOf("chrome", "firefox", "edge", "opera"), CsqttConstants.Tunnel.FINGERPRINTS)
    }

    @Test
    fun `a pick on the list is kept and one off it reads as Chrome`() {
        for (picked in CsqttConstants.Tunnel.FINGERPRINTS) assertEquals(picked, CsqttConstants.Tunnel.fingerprintOf(picked))
        assertEquals("chrome", CsqttConstants.Tunnel.fingerprintOf("safari"))
        assertEquals("chrome", CsqttConstants.Tunnel.fingerprintOf(""))
    }
}

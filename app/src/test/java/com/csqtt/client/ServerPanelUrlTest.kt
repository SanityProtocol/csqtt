package com.csqtt.client

import org.junit.Assert.assertEquals
import org.junit.Test

/** «Панель управления» opens the server's panel at the address the profile holds (the pool's hand-over went, plan VK-ACCOUNT-ENTRY §3.7). */
class ServerPanelUrlTest {
    @Test fun thePanelsPageIsItsAddressPortAndSecretPath() {
        assertEquals("https://203.0.113.2:46002/p/", ServerPanel(0, "203.0.113.2", 46002, "p", "x").url)
    }

    @Test fun anIpv6HostIsBracketed() {
        assertEquals("https://[2001:db8::1]:46002/p/", ServerPanel(0, "2001:db8::1", 46002, "p", "x").url)
    }
}

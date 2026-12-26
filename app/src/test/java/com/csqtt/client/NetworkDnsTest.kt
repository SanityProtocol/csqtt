package com.csqtt.client

import java.net.InetAddress
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Card p3-dns-question: whose DNS the core is given at the start of «С сервера». */
class NetworkDnsTest {
    private fun seen(vararg dns: String, default: Boolean = false, own: Boolean = true, wifi: Boolean = false) =
        NetworkDns.Seen(default, own, wifi, dns.map(InetAddress::getByName))

    @Test
    fun theNetworkTheSystemUsesGivesItsAddresses() {
        val mobile = seen("10.0.0.1", "10.0.0.2", default = true)
        assertEquals("10.0.0.1,10.0.0.2", NetworkDns.of(listOf(seen("192.168.1.1", wifi = true), mobile)))
    }

    @Test
    fun underAVpnTheNetworkBelowIsTaken() {
        val vpn = seen("10.66.67.1", default = true, own = false)
        assertEquals("192.168.1.1", NetworkDns.of(listOf(vpn, seen("10.0.0.1"), seen("192.168.1.1", wifi = true))))
        assertEquals("10.0.0.1", NetworkDns.of(listOf(vpn, seen("10.0.0.1"))))
    }

    @Test
    fun onlyAddressesTheCoreCanUse() {
        assertEquals("2001:db8:0:0:0:0:0:53", NetworkDns.of(listOf(seen("fe80::1", "::1", "0.0.0.0", "2001:db8::53", default = true))))
        assertNull(NetworkDns.of(listOf(seen("fe80::1", default = true))))
        assertNull(NetworkDns.of(listOf(seen("10.66.67.1", default = true, own = false))))
        assertNull(NetworkDns.of(emptyList()))
    }

    @Test
    fun theCoresTwoLinesReachTheLog() {
        assertEquals("server_dns_ask", serverDnsKey("[С СЕРВЕРА] Прямого ответа нет, запрос через DNS сети"))
        assertEquals("server_dns", serverDnsKey("[С СЕРВЕРА] Ответ сервера пришёл через DNS сети"))
        assertNull(serverDnsKey("[С СЕРВЕРА] Запрос логинов напрямую к серверу"))
        val asked = LogEntry(id = 1, timeMs = 0, key = "server_dns_ask", message = "")
        assertTrue("the question alone is for «Подробные»", LogFilter.heartbeat(asked))
        assertTrue("its answer is news", !LogFilter.heartbeat(asked.copy(key = "server_dns")))
    }
}

package com.csqtt.client

import androidx.datastore.preferences.core.stringPreferencesKey
import com.csqtt.client.Store253Snapshots.load
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * D2 + D10 (card p3-dtls-password-binding; the operator, 2026-12-05): the phone keeps the servers that answered with
 * keys bound to the password and tells the core so; a link imported by hand asks afresh; «Авто» reads DTLS-SRTP.
 */
class PasswordBindingTest {
    private val bound = stringPreferencesKey("bound_servers_v1")
    private val link = "csqtt://connect?v=2&host=198.51.100.77&peer=46000&password=pw-one"

    @Test fun `a server is kept by its address and password, never the password itself`() {
        val stored = BoundServers.with(null, "198.51.100.77:46000", "pw-one")
        assertTrue(BoundServers.has(stored, "198.51.100.77:46000", "pw-one"))
        assertFalse(BoundServers.has(stored, "198.51.100.77:46000", "pw-two"))
        assertFalse(BoundServers.has(stored, "198.51.100.78:46000", "pw-one"))
        assertFalse(stored.contains("pw-one"))
        // kept once, and another one beside it
        val two = BoundServers.with(BoundServers.with(stored, "198.51.100.77:46000", "pw-one"), "203.0.113.5:46000", "x")
        assertEquals(2, two.lines().size)
        assertEquals(stored, BoundServers.without(two, "203.0.113.5:46000", "x"))
        assertFalse(BoundServers.has(null, "198.51.100.77:46000", "pw-one"))
    }

    @Test fun `a link imported by hand drops its server's entry and keeps the others`() {
        val prefs = load(Store253Snapshots.owner)
        prefs[bound] = BoundServers.with(BoundServers.with(null, "198.51.100.77:46000", "pw-one"), "203.0.113.5:46000", "x")
        assertEquals(1, SettingsStore.importLinkKeys(prefs, link, target = null))
        assertFalse(BoundServers.has(prefs[bound], "198.51.100.77:46000", "pw-one"))
        assertTrue(BoundServers.has(prefs[bound], "203.0.113.5:46000", "x"))
    }

    @Test fun `the core's BIND words are read, anything else is not`() {
        fun parse(state: String) = TunnelEventParser.parse(CsqttConstants.General.CSQTT_EVENT_PREFIX + "BIND|{\"state\":\"$state\"}")
        assertEquals(TunnelEventParser.Event.Bind("bound"), parse("bound"))
        assertEquals(TunnelEventParser.Event.Bind("unbound"), parse("unbound"))
        assertEquals(TunnelEventParser.Event.Bind("refused"), parse("refused"))
        assertNull(parse("maybe"))
    }

    @Test fun `a server that bound before starts the core with -require-bind`() {
        val params = TunnelParams(peer = "198.51.100.77:46000", vkHashes = "", workersPerHash = 10, port = 9000, connectionPassword = "pw-one")
        assertFalse("-require-bind" in coreBaseCommand("/native/libclient.so", params, 10, "vkcalls"))
        assertTrue("-require-bind" in coreBaseCommand("/native/libclient.so", params.copy(serverBinds = true), 10, "vkcalls"))
    }

    @Test fun `DTLS-SRTP is the default and the first choice, and «Авто» is no choice`() {
        assertEquals(CsqttConstants.SrtpMode.DTLS, CsqttConstants.SrtpMode.DEFAULT)
        assertEquals(CsqttConstants.SrtpMode.DTLS, TunnelParams(peer = "p:1", vkHashes = "", workersPerHash = 10, port = 9000).srtpMode)
        assertFalse(com.csqtt.client.ui.tunnel.SrtpChoices.any { it.mode == CsqttConstants.SrtpMode.AUTO })
    }
}

package com.csqtt.client

import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import com.csqtt.client.Store253Snapshots.load
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A profile is written only from a server's read-back (D2, M-148; P3 B4b-1): the profile that is for that server is
 * updated, else one is added, named by the VPS; the connection and the shown profile are never switched (I15) — but a
 * new install's empty connection takes its first server; a profile's own address stays; and written twice it writes
 * the same.
 */
class RecordFromReadBackTest {
    private fun key(name: String, index: Int) = stringPreferencesKey(SettingsStore.slotKeyName(name, index))
    private fun intKey(name: String, index: Int) = intPreferencesKey(SettingsStore.slotKeyName(name, index))
    private fun flag(name: String, index: Int) = booleanPreferencesKey(SettingsStore.slotKeyName(name, index))

    private val record = ServerRecord(
        host = "203.0.113.5", udpPort = 41111, webPort = 41222, panelHost = "panel.example.net", mainPassword = "MainPass16chars00",
        webLogin = "admin", webPassword = "WebPass20characters0", secretPath = "abcdef123456", certSha256 = "ab".repeat(32),
    )

    /** What stands for the keystore: a value is kept as «enc:value», so a test sees that it went through it. */
    private fun write(prefs: MutablePreferences, vps: Int, into: Int?, with: ServerRecord = record, fresh: Boolean = true) =
        SettingsStore.recordFromReadBack(prefs, vps, into, with, fresh, encrypt = { "enc:$it" }, decrypt = { it?.removePrefix("enc:") }, now = 1_700_000_000_000)

    /** VPS record 4 «Хельсинки»; profile 2 is a participant's link and is the connection and the open profile. */
    private fun phone(): MutablePreferences = load(
        """{"strings": {"deploy_ip_4": "203.0.113.5", "deploy_server_name_4": "Хельсинки", "deploy_login_4": "root",
                        "csqtt_link_2": "${Store253Snapshots.participantLink}"},
            "ints": {"active_profile": 2, "connection_profile": 2},
            "booleans": {"csqtt_link_mode_2": true}}""",
    )

    @Test
    fun `a server gets a new profile named by its VPS, with everything of the read-back, and nothing is switched`() {
        val prefs = phone()
        val written = write(prefs, 4, into = null)!!
        assertTrue(written.made)
        assertEquals("Хельсинки", written.name)
        val p = written.profile
        assertTrue("a slot of its own: neither the open profile's nor the connection's", p != 2)
        assertEquals(2, prefs[intPreferencesKey("active_profile")])
        assertEquals(2, prefs[intPreferencesKey("connection_profile")])
        assertEquals("203.0.113.5", prefs[key("peer", p)])
        assertEquals(41111, prefs[intKey("server_peer_port", p)])
        assertEquals(41222, prefs[intKey("server_web_port", p)])
        assertEquals("MainPass16chars00", prefs[key("connection_password_local", p)])
        assertEquals("panel.example.net", prefs[key("server_panel_host", p)])
        assertEquals("admin", prefs[key("server_web_login", p)])
        assertEquals("abcdef123456", prefs[key("server_secret_path_uuid", p)])
        assertEquals(true, prefs[flag("server_secret_path_enabled", p)])
        assertEquals(false, prefs[flag("csqtt_link_mode", p)])
        assertEquals(4, prefs[intKey("vps_ref", p)])
        // the two passwords the profile keeps for its server go through the keystore, and no plain copy is left
        assertEquals("enc:WebPass20characters0", prefs[key("server_web_password_encrypted", p)])
        assertEquals("enc:MainPass16chars00", prefs[key("server_main_password_encrypted", p)])
        assertNull(prefs[key("server_web_password", p)])
        // the leaf the box holds is what the panel is trusted with
        assertEquals("ab".repeat(32), SettingsStore.decodePanelCert(prefs[key("server_panel_cert", p)])!!.sha256)
        // the server's panel reads as the profile's own
        val panel = SettingsStore.serverPanelOf(prefs, p) { "WebPass20characters0" }!!
        assertEquals(listOf<Any>("panel.example.net", 41222, "abcdef123456"), listOf(panel.host, panel.webPort, panel.secretPath))
    }

    /**
     * «Звонки VK» of the server (plan VK-ACCOUNT-ENTRY §4a.5): a profile made for it takes the server's way, a server older
     * than the setting giving the default; «Создать новый» and «Восстановить» ([ServerRecord.takesWay]) write it into the
     * profile they keep too; any other run leaves the profile's own.
     */
    @Test
    fun `a profile made for a server, and one a create or a restore writes, take the server's way`() {
        fun way(prefs: MutablePreferences, p: Int) = prefs[key("vk_hash_mode", p)] to prefs[key("vk_auth_mode", p)]
        val prefs = phone()
        val byHashes = write(prefs, 4, null, ServerRecord(record.host, record.udpPort, record.webPort, record.panelHost, record.mainPassword,
            record.webLogin, record.webPassword, record.secretPath, record.certSha256, vkCalls = "hashes"))!!
        assertEquals("manual" to "account", way(prefs, byHashes.profile))
        // an older server says nothing: the default, «Свой звонок»
        val older = phone()
        assertEquals("auto_js" to "auto_js", way(older, write(older, 4, null)!!.profile))
        // a profile kept by «Подключиться» or «Обновить» keeps the way it holds, whatever the server says
        SettingsStore.writeWayKeys(prefs, byHashes.profile, VkAccess.Around)
        val ownServer = ServerRecord(record.host, record.udpPort, record.webPort, record.panelHost, record.mainPassword,
            record.webLogin, record.webPassword, record.secretPath, record.certSha256, vkCalls = "hashes", takesWay = false)
        assertEquals(byHashes.profile, write(prefs, 4, byHashes.profile, ownServer, fresh = false)!!.profile)
        assertEquals("auto_js" to "auto_js", way(prefs, byHashes.profile))
        // «Восстановить» writes the restored server's way
        val restored = ServerRecord(record.host, record.udpPort, record.webPort, record.panelHost, record.mainPassword,
            record.webLogin, record.webPassword, record.secretPath, record.certSha256, vkCalls = "hashes", takesWay = true)
        assertEquals(byHashes.profile, write(prefs, 4, byHashes.profile, restored)!!.profile)
        assertEquals("manual" to "account", way(prefs, byHashes.profile))
    }

    @Test
    fun `a second server of one VPS is named with a number, and a VPS without a name by its address`() {
        val prefs = phone()
        val first = write(prefs, 4, null)!!
        val second = write(prefs, 4, null, ServerRecord("203.0.113.5", 42000, 42002, "203.0.113.5", "MainPass16chars01", "admin", "w", "p", null))!!
        assertEquals("Хельсинки" to "Хельсинки 2", first.name to second.name)
        assertTrue(first.profile != second.profile)
        prefs[key("deploy_ip", 9)] = "198.51.100.20"
        assertEquals("198.51.100.20", write(prefs, 9, null)!!.name)
    }

    @Test
    fun `a new install's empty connection takes its first server, and stays the connection`() {
        // nothing on the phone but the VPS record: the connection is slot 0, which holds nothing, in link mode
        val prefs = load("""{"strings": {"deploy_ip_3": "203.0.113.5"}, "ints": {}, "booleans": {"csqtt_link_mode": true}}""")
        val written = write(prefs, 3, null)!!
        assertEquals(0 to true, written.profile to written.made)
        assertEquals("203.0.113.5", written.name)
        assertEquals("203.0.113.5", prefs[key("peer", 0)])
        assertEquals(false, prefs[flag("csqtt_link_mode", 0)])
        assertEquals(0, SettingsStore.connectionOf(prefs))
        // a connection that holds a profile is left alone: the next server gets a slot of its own
        val next = write(prefs, 3, null, ServerRecord("203.0.113.5", 42000, 42002, "203.0.113.5", "MainPass16chars01", "admin", "w", "p", null))!!
        assertTrue(next.profile != 0)
        assertEquals(0, SettingsStore.connectionOf(prefs))
    }

    @Test
    fun `the profile that is for the server is updated, its own name and the address it dials kept`() {
        val prefs = phone()
        prefs[key("peer", 6)] = "vpn.example.net"
        prefs[key("profile_name", 6)] = "Мой сервер"
        prefs[intKey("server_peer_port", 6)] = 46000
        prefs[key("connection_password_local", 6)] = "old-password-here"
        prefs[intKey("vps_ref", 6)] = 4
        val written = write(prefs, 4, into = 6)!!
        assertEquals(RecordWritten(6, "Мой сервер", made = false), written)
        // the address is the user's (a name of their own for the box); the port, the password and the panel are the server's
        assertEquals("vpn.example.net", prefs[key("peer", 6)])
        assertEquals(41111, prefs[intKey("server_peer_port", 6)])
        assertEquals("MainPass16chars00", prefs[key("connection_password_local", 6)])
        assertEquals("panel.example.net", prefs[key("server_panel_host", 6)])
    }

    @Test
    fun `a slot that dials nothing takes the server's address`() {
        // 2.5.3's deploy-only slot: it links the record, holds the panel's sign-in, and connects nowhere
        val prefs = phone()
        prefs[intKey("vps_ref", 7)] = 4
        prefs[key("server_panel_host", 7)] = "203.0.113.5"
        val written = write(prefs, 4, into = 7)!!
        assertEquals(7 to false, written.profile to written.made)
        assertEquals("203.0.113.5", prefs[key("peer", 7)])
    }

    @Test
    fun `written twice it writes the same - no second profile`() {
        val prefs = phone()
        val first = write(prefs, 4, null)!!
        val again = write(prefs, 4, null)!!
        assertEquals(first.profile, again.profile)
        assertFalse("the second write found the first one's profile", again.made)
        assertEquals(1, SettingsStore.vpsEntries(prefs).single().profiles.size)
    }

    @Test
    fun `a profile deleted meanwhile is not brought back, one that links another VPS is not taken, a participant's never`() {
        val deleted = phone()
        val made = write(deleted, 4, into = 9)!!
        assertTrue("the named slot holds no profile: the server gets one that is added for it", made.made)

        val other = phone()
        other[key("deploy_ip", 8)] = "198.51.100.8"
        other[key("peer", 6)] = "198.51.100.8"
        other[intKey("vps_ref", 6)] = 8
        val beside = write(other, 4, into = 6)!!
        assertTrue(beside.made && beside.profile != 6)
        assertEquals("198.51.100.8", other[key("peer", 6)])
        assertEquals(8, other[intKey("vps_ref", 6)])

        // the participant's link profile (2) is named by mistake: it keeps its link, and its mode
        val link = phone()
        val third = write(link, 4, into = 2)!!
        assertTrue(third.made && third.profile != 2)
        assertEquals(Store253Snapshots.participantLink, link[key("csqtt_link", 2)])
        assertEquals(true, link[flag("csqtt_link_mode", 2)])
    }

    @Test
    fun `the panel's leaf is the one the box holds - a recorded one that is the same stays as it was recorded`() {
        val prefs = phone()
        val p = write(prefs, 4, null)!!.profile
        // a hand-over learned more of this very leaf: its names, when it ends, how it was shown
        val learned = SettingsStore.encodePanelCert(SubscriptionCertRecord("AB".repeat(32), 1_900_000_000_000, CertKind.CA, setOf("panel.example.net")))
        prefs[key("server_panel_cert", p)] = learned
        write(prefs, 4, into = p, fresh = false)
        assertEquals(learned, prefs[key("server_panel_cert", p)])
        // another leaf on the box (a certificate issued since): that one is trusted from here, as one read over SSH
        write(prefs, 4, into = p, with = ServerRecord("203.0.113.5", 41111, 41222, "panel.example.net", "MainPass16chars00", "admin", "w", "p", "cd".repeat(32)), fresh = false)
        val now = SettingsStore.decodePanelCert(prefs[key("server_panel_cert", p)])!!
        assertEquals("cd".repeat(32) to CertKind.SELF, now.sha256 to now.kind)
        // a leaf the box could not show: after a new install nothing of the old one is trusted; a read-back alone keeps it
        val unread = ServerRecord("203.0.113.5", 41111, 41222, "panel.example.net", "MainPass16chars00", "admin", "w", "p", null)
        write(prefs, 4, into = p, with = unread, fresh = false)
        assertEquals("cd".repeat(32), SettingsStore.decodePanelCert(prefs[key("server_panel_cert", p)])!!.sha256)
        write(prefs, 4, into = p, with = unread, fresh = true)
        assertNull(prefs[key("server_panel_cert", p)])
    }

    /** Item 43: a panel on its server's 127.0.0.1 alone is known as such until a read-back finds it open again. */
    @Test
    fun `a panel open only on its server is told from one that does not answer`() {
        fun read(local: Boolean) = ServerRecord("203.0.113.5", 41111, 41222, "203.0.113.5", "MainPass16chars00", "admin", "w", "p", null, panelLocal = local)
        val prefs = phone()
        val p = write(prefs, 4, into = null, with = read(local = true))!!.profile
        assertEquals(true, SettingsStore.serverPanelOf(prefs, p) { "w" }!!.localOnly)
        write(prefs, 4, into = p, with = read(local = false), fresh = false)
        assertEquals(false, SettingsStore.serverPanelOf(prefs, p) { "w" }!!.localOnly)
    }

    @Test
    fun `a password the tunnel cannot carry is not the connection's, and a server with no secret path has none`() {
        val prefs = phone()
        val odd = ServerRecord("203.0.113.5", 41111, 41222, "203.0.113.5", "bad|pass", "admin", "w", "", null)
        val p = write(prefs, 4, null, odd)!!.profile
        assertNull(prefs[key("connection_password_local", p)])
        assertNull(prefs[key("server_secret_path_uuid", p)])
        assertEquals(false, prefs[flag("server_secret_path_enabled", p)])
    }

    @Test
    fun `nothing is written for a record that is gone, or with no slot free`() {
        val gone = phone()
        assertNull(write(gone, 11, null))
        val full = phone()
        for (slot in 0..31) full[key("peer", slot)] = "198.51.100.$slot"
        full[key("csqtt_link", 2)] = Store253Snapshots.participantLink
        assertNull(write(full, 4, null))
    }
}

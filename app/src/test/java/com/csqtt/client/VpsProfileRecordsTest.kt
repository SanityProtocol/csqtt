package com.csqtt.client

import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import com.csqtt.client.Store253Snapshots.asMap
import com.csqtt.client.Store253Snapshots.load
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * B5b2: VPS records and profiles are separate (M-41, M-104): deleting either deletes only its own data; a deploy-form write
 * creates a record; a deploy's end writes nothing into a profile deleted or relinked meanwhile; drafts never move the port
 * the tunnel dials (B5b1 backlog B1).
 */
class VpsProfileRecordsTest {
    private fun key(name: String, index: Int) = stringPreferencesKey(SettingsStore.slotKeyName(name, index))
    private fun intKey(name: String, index: Int) = intPreferencesKey(SettingsStore.slotKeyName(name, index))

    /** Profiles 2 (owner, record 2) and 5 (participant link); record 2 also linked from profile 6. */
    private fun twoProfilesOneVps(): MutablePreferences = load(
        """{"strings": {"peer_2": "203.0.113.2", "connection_password_local_2": "pw2", "vk_hashes_2": "${"H".repeat(20)}",
                        "deploy_ip_2": "203.0.113.2", "deploy_login_2": "root", "deploy_password_encrypted_2": "c",
                        "csqtt_link_5": "${Store253Snapshots.participantLink}", "peer_6": "203.0.113.2"},
            "ints": {"server_peer_port_2": 46100, "server_web_port_2": 46102, "vps_ref_2": 2, "vps_ref_6": 2,
                     "server_peer_port_6": 46000, "active_profile": 2},
            "booleans": {"manual_ports_enabled_2": true, "csqtt_link_mode_5": true}}""",
    )

    private fun groupKeys(index: Int, group: ProfileKeyGroup) = SettingsStore.perProfileKeyGroups
        .filterValues { it == group }.keys.map { SettingsStore.slotKeyName(it, index) }.toSet()

    @Test
    fun `deleting a profile keeps its VPS record and every other profile, and moves the active one`() {
        val prefs = twoProfilesOneVps()
        val before = asMap(prefs)
        SettingsStore.deleteProfileKeys(prefs, 2)
        val after = asMap(prefs)
        val vpsKeys = groupKeys(2, ProfileKeyGroup.VPS)
        assertEquals(before.filterKeys { it in vpsKeys }, after.filterKeys { it in vpsKeys })
        assertTrue(after.keys.none { it in groupKeys(2, ProfileKeyGroup.CONNECTION) })
        assertEquals(5, after["active_profile"])
        for (name in listOf("csqtt_link_5", "peer_6", "vps_ref_6", "server_peer_port_6")) assertEquals(before[name], after[name])
    }

    @Test
    fun `deleting a VPS keeps every profile that linked it connecting`() {
        val prefs = twoProfilesOneVps()
        val before = asMap(prefs)
        SettingsStore.deleteVpsKeys(prefs, 2)
        val after = asMap(prefs)
        assertTrue(after.keys.none { it in groupKeys(2, ProfileKeyGroup.VPS) })
        assertNull(after["vps_ref_2"])
        assertNull(after["vps_ref_6"])
        assertEquals(before - groupKeys(2, ProfileKeyGroup.VPS) - setOf("vps_ref_2", "vps_ref_6"), after)
        for (name in listOf("peer_2", "connection_password_local_2", "server_peer_port_2", "server_web_port_2", "vk_hashes_2")) {
            assertEquals(name, before[name], after[name])
        }
    }

    @Test
    fun `«Сервер» lists the records with an address, each with who signs in and the profiles that link it`() {
        val prefs = twoProfilesOneVps()
        // a slot that holds only what an older form left, and no address: not a VPS to list
        prefs[key("deploy_login", 9)] = "root"
        prefs[key("deploy_server_name", 2)] = " Хельсинки "
        prefs[key("deploy_ssh_port", 2)] = "2222"
        assertEquals(
            listOf(VpsEntry(2, "Хельсинки", "203.0.113.2", 2222, "root", byKey = false, profiles = listOf(2, 6))),
            SettingsStore.vpsEntries(prefs),
        )
        assertEquals("Хельсинки", SettingsStore.vpsEntries(prefs).single().title)
        prefs.remove(key("deploy_server_name", 2))
        prefs.remove(key("deploy_ssh_port", 2))
        // no name of its own: called by its address; no port stored: 22
        assertEquals("203.0.113.2", SettingsStore.vpsEntries(prefs).single().title)
        assertEquals(22, SettingsStore.vpsEntries(prefs).single().sshPort)
    }

    @Test
    fun `a new VPS takes a slot that holds no record and that no profile links`() {
        val prefs = twoProfilesOneVps()
        // 0 and 1 are free; 2 holds the record
        assertEquals(0, SettingsStore.freeVpsIndex(prefs))
        prefs[key("deploy_ip", 0)] = "198.51.100.1"
        // a profile's link to a slot whose record is not written yet keeps the slot
        prefs[intKey("vps_ref", 9)] = 1
        assertEquals(3, SettingsStore.freeVpsIndex(prefs))
        for (index in 0 until CsqttConstants.Profiles.MAX_INDEX + 1) prefs[key("deploy_login", index)] = "root"
        assertNull(SettingsStore.freeVpsIndex(prefs))
    }

    @Test
    fun `«Удалить VPS» forgets the sign-in, and the profiles that connect by themselves stay`() {
        val prefs = twoProfilesOneVps()
        val before = asMap(prefs)
        assertEquals(VpsDeletePreview(keep = listOf(2, 6), shadows = emptyList()), SettingsStore.vpsDeletePreview(prefs, 2))
        assertEquals(emptySet<Int>(), SettingsStore.deleteVpsKeysAndProfiles(prefs, 2, withProfiles = false))
        val after = asMap(prefs)
        assertTrue(after.keys.none { it in groupKeys(2, ProfileKeyGroup.VPS) })
        assertEquals(before - groupKeys(2, ProfileKeyGroup.VPS) - setOf("vps_ref_2", "vps_ref_6"), after)
        assertTrue(SettingsStore.vpsEntries(prefs).isEmpty())
    }

    @Test
    fun `«Удалить и профили» takes the profiles that linked the VPS, and no other`() {
        val prefs = twoProfilesOneVps()
        assertEquals(setOf(2, 6), SettingsStore.deleteVpsKeysAndProfiles(prefs, 2, withProfiles = true))
        val after = asMap(prefs)
        for (gone in listOf(2, 6)) assertTrue("profile $gone", after.keys.none { it in groupKeys(gone, ProfileKeyGroup.CONNECTION) })
        assertEquals(Store253Snapshots.participantLink, after["csqtt_link_5"])
        assertEquals("the connection moved to the profile that is left", 5, after["active_profile"])
    }

    @Test
    fun `a profile that held nothing but the record stays, by its server's name, with its server's data`() {
        // 2.5.3's deploy-only slot: no address to dial, no link, no name — only the record's link and, since the
        // store's step 15, the panel's sign-in and the pool. «Удалить VPS» forgets the SSH sign-in and nothing else
        // (the operator, 2026-12-01): the slot stays a profile — named, so it is one by itself — and what it holds is
        // neither lost nor left in an empty slot for the next profile to take (card p3-server-data's carry)
        fun slot(recordName: String) = load(
            """{"strings": {"deploy_ip_3": "203.0.113.3", "deploy_login_3": "root", "deploy_server_name_3": "$recordName",
                            "server_panel_host_3": "203.0.113.3", "server_web_password_encrypted_3": "w",
                            "server_vk_pool_3": "${"P".repeat(20)}", "peer_4": "203.0.113.3", "connection_password_local_4": "pw4"},
                "ints": {"vps_ref_3": 3, "vps_ref_4": 3, "active_profile": 4}, "booleans": {}}""",
        )
        val prefs = slot("Дача")
        assertEquals(VpsDeletePreview(keep = listOf(4), shadows = listOf(3)), SettingsStore.vpsDeletePreview(prefs, 3))
        assertEquals("Дача", SettingsStore.profileDisplayName(prefs, 3))
        assertEquals(emptySet<Int>(), SettingsStore.deleteVpsKeysAndProfiles(prefs, 3, withProfiles = false))
        val after = asMap(prefs)
        assertTrue(after.keys.none { it in groupKeys(3, ProfileKeyGroup.VPS) })
        assertTrue("the slot is a profile by itself", SettingsStore.profileInUse(prefs, 3))
        assertEquals("Дача", SettingsStore.profileDisplayName(prefs, 3))
        for (name in listOf("server_panel_host_3", "server_web_password_encrypted_3", "server_vk_pool_3")) assertNotNull(name, after[name])
        // a profile that was called by the record's name keeps the name too
        assertEquals("Дача", SettingsStore.profileDisplayName(prefs, 4))
        assertEquals("203.0.113.3", after["peer_4"])

        // a record without a name of its own: the slot that dials nothing is called by the server's address, and a
        // profile that dials by itself is left as it was
        val bare = slot("")
        SettingsStore.deleteVpsKeysAndProfiles(bare, 3, withProfiles = false)
        assertEquals("203.0.113.3", SettingsStore.profileDisplayName(bare, 3))
        assertNull(asMap(bare)["profile_name_4"])

        // «Удалить и профили» takes both, and their servers' data with them
        val gone = slot("Дача")
        assertEquals(setOf(3, 4), SettingsStore.deleteVpsKeysAndProfiles(gone, 3, withProfiles = true))
        assertTrue(asMap(gone).keys.none { it in groupKeys(3, ProfileKeyGroup.CONNECTION) || it in groupKeys(4, ProfileKeyGroup.CONNECTION) })
    }

    @Test
    fun `a deleted VPS comes back whole by «Вернуть», with the profiles that went with it`() {
        val prefs = twoProfilesOneVps()
        val before = HashMap(asMap(prefs)).apply { remove("profile_records_epoch") }
        val gone = setOf(2, 6)
        val removed = SettingsStore.removing(prefs, gone) { SettingsStore.deleteVpsKeysAndProfiles(it, 2, withProfiles = true) }
        assertTrue(SettingsStore.vpsEntries(prefs).isEmpty())
        assertTrue(SettingsStore.restoreRemovedKeys(prefs, removed))
        assertEquals(before, HashMap(asMap(prefs)).apply { remove("profile_records_epoch") })

        // a profile added into a slot the deletion emptied since: nothing is written over it
        val again = SettingsStore.removing(prefs, gone) { SettingsStore.deleteVpsKeysAndProfiles(it, 2, withProfiles = true) }
        prefs[key("peer", 6)] = "198.51.100.66"
        assertFalse(SettingsStore.restoreRemovedKeys(prefs, again))
        assertTrue(SettingsStore.vpsEntries(prefs).isEmpty())
    }

    // vpsForWrite: where a settings file's server goes (classic's deploy form wrote through it too, until P3 B4b-1)
    @Test
    fun `the first deploy write creates a record, the profile's own index, else the first free one, leftovers cleared`() {
        val prefs = load("""{"strings": {"peer_3": "198.51.100.3", "deploy_secret_path_uuid_3": "old"}, "ints": {}}""")
        assertNull(SettingsStore.linkedVps(prefs, 3))
        assertEquals(3, SettingsStore.vpsForWrite(prefs, 3))
        assertEquals(3, SettingsStore.linkedVps(prefs, 3))
        assertNull("a leftover of the slot is cleared", prefs[key("deploy_secret_path_uuid", 3)])
        // the profile is to hold a server: its panel gets a secret path, the profile's own (the store's step 15)
        val path = prefs[key("server_secret_path_uuid", 3)]
        assertTrue(path, path!!.length == 36)
        assertEquals(3, SettingsStore.vpsForWrite(prefs, 3))
        assertEquals("a second write makes no second path", path, prefs[key("server_secret_path_uuid", 3)])

        // profile 0 links record 3, so profile 3's next write needs another index: record 0 holds only a secret path
        val taken = load(
            """{"strings": {"deploy_ip_3": "203.0.113.3", "server_secret_path_uuid_3": "kept", "deploy_ip_1": "x"},
                "ints": {"vps_ref": 3}}""",
        )
        assertEquals(0, SettingsStore.vpsForWrite(taken, 3))
        // a profile that holds a path already — its server's, whose VPS record was forgotten — keeps it
        assertEquals("kept", taken[key("server_secret_path_uuid", 3)])
        assertEquals(3, SettingsStore.linkedVps(taken, 0))

        val full = load("""{"strings": {}, "ints": {}}""")
        for (i in 0..31) full[key("deploy_ip", i)] = "h$i"
        assertNull(SettingsStore.vpsForWrite(full, 4))
        assertNull(SettingsStore.linkedVps(full, 4))
    }

    @Test
    fun `a record with no address goes with the last profile that linked it, one with an address stays`() {
        // an older build's half-filled form: a login and a password, no address — in no list of «Сервер»
        val prefs = load(
            """{"strings": {"peer_2": "203.0.113.2", "peer_6": "203.0.113.2", "deploy_login_4": "root", "deploy_password_encrypted_4": "c",
                            "peer_7": "203.0.113.7", "deploy_ip_8": "203.0.113.8", "deploy_login_8": "root"},
                "ints": {"vps_ref_2": 4, "vps_ref_6": 4, "vps_ref_7": 8, "active_profile": 2}}""",
        )
        SettingsStore.deleteProfileKeys(prefs, 2)
        assertEquals("another profile still links it", "c", prefs[key("deploy_password_encrypted", 4)])
        SettingsStore.deleteProfileKeys(prefs, 6)
        assertNull(prefs[key("deploy_password_encrypted", 4)])
        assertNull(prefs[key("deploy_login", 4)])
        assertTrue("the slot is free for a VPS again", SettingsStore.freeVpsIndex(prefs) != null && !SettingsStore.vpsRecordExists(prefs, 4))
        // a record that «Сервер» lists is deleted there, never with a profile (M-41)
        SettingsStore.deleteProfileKeys(prefs, 7)
        assertEquals("203.0.113.8", prefs[key("deploy_ip", 8)])
    }

    @Test
    fun `what is hidden on a VPS is that VPS's alone, and goes with its record`() {
        val prefs = twoProfilesOneVps()
        SettingsStore.hideLeftovers(prefs, 2, setOf("csqtt", "sanity-0a1b2c"))
        SettingsStore.hideLeftovers(prefs, 12, setOf("csqtt"))
        assertEquals(setOf("csqtt", "sanity-0a1b2c"), SettingsStore.hiddenLeftovers(prefs, 2))
        SettingsStore.hideLeftovers(prefs, 2, setOf("csqtt"))
        assertEquals("the other VPS keeps its own", listOf(setOf("csqtt"), setOf("csqtt")), listOf(2, 12).map { SettingsStore.hiddenLeftovers(prefs, it) })
        SettingsStore.deleteVpsKeys(prefs, 2)
        assertEquals("the slot is the next VPS's", emptySet<String>() to setOf("csqtt"), SettingsStore.hiddenLeftovers(prefs, 2) to SettingsStore.hiddenLeftovers(prefs, 12))
    }
}

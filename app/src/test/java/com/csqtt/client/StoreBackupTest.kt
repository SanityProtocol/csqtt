package com.csqtt.client

import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import com.csqtt.client.Store253Snapshots.asMap
import com.csqtt.client.Store253Snapshots.load
import java.io.File
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** B5b2, M-42: the full backup (BackupRoundTripTest and BackupWithoutSecretsTest of the plan, in one class). */
class StoreBackupTest {
    // a fake keystore: "enc:<value>"; another phone's key cannot read this one's ("other:")
    private val encrypt = { value: String -> "enc:$value" }
    private val decrypt = { stored: String? -> stored?.takeIf { it.startsWith("enc:") }?.removePrefix("enc:") }
    private val hash = "H".repeat(20)

    /**
     * 3 profiles (an owner with a VPS, a participant, a subscription node), 2 VPS records (one VPS-only), settings —
     * with the owner's server data in its VPS record, as every store held it until the store's step 15.
     */
    private fun phoneBeforeStep15(): MutablePreferences = load(
        """{"strings": {"peer": "203.0.113.5", "connection_password_encrypted": "enc:owner-pass", "vk_hashes": "$hash",
                        "vk_accounts_v1": "{\"42\":{\"t\":\"enc:vk-token\",\"e\":0}}", "vk_account_selected": "42",
                        "deploy_ip": "203.0.113.5", "deploy_login": "root", "deploy_password_encrypted": "enc:ssh-pass",
                        "ssh_private_key_encrypted": "enc:KEY", "deploy_main_password_encrypted": "enc:owner-pass",
                        "deploy_web_password_encrypted": "enc:web-pass", "deploy_server_name": "Main",
                        "csqtt_link_3": "${Store253Snapshots.participantLink}", "profile_name_3": "Друг",
                        "peer_5": "192.0.2.10", "subscription_url_5": "https://sub.example.invalid/s",
                        "connection_password_local_5": "sub-pass",
                        "deploy_ip_9": "198.51.100.9", "deploy_server_name_9": "Запас",
                        "theme_mode": "dark", "subscription_meta_v1": "{}",
                        "update_latest_version": "2.6.0", "client_id_check_results": "{}"},
            "ints": {"server_peer_port": 46100, "server_web_port": 46102, "vps_ref": 0, "vps_ref_9": 9,
                     "workers_per_hash_3": 30, "vpn_mtu_3": 1280, "active_profile": 3, "update_check_interval_hours": 12, "store_schema_version": 2},
            "booleans": {"manual_ports_enabled": true, "csqtt_link_mode_3": true, "auto_pause_on_wifi": true,
                         "default_role_decided": true},
            "longs": {"deploy_last_inspection_at": 1761000000000, "connection_generation": 7}}""",
    )

    /** The same phone as this build holds it: the server's own data on the profile that connects to it. */
    private fun phone(): MutablePreferences = phoneBeforeStep15().also(SettingsStore::serverDataToProfiles)

    /** Another phone with data of its own, which a restore replaces. */
    private fun otherPhone(): MutablePreferences = load(
        """{"strings": {"peer_12": "192.0.2.99", "vk_hashes_12": "${"X".repeat(20)}", "deploy_ip_20": "h",
                        "vk_accounts_v1": "{\"7\":{\"t\":\"enc:other-token\",\"e\":0}}", "vk_account_selected": "7",
                        "theme_mode": "light", "update_latest_version": "2.5.3"},
            "ints": {"active_profile": 12, "vps_ref_12": 20, "store_schema_version": 2},
            "booleans": {"default_role_decided": true}}""",
    )

    @Test
    fun `a backup with server secrets restores every profile, record and setting on another phone`() {
        val source = phone()
        // the panel's address is the profile's own: it need not be the address the phone signs in to the VPS at
        source[stringPreferencesKey("server_panel_host")] = "panel.example.net"
        val json = StoreBackup.encode(source, serverSecrets = true, decrypt = decrypt, exportedAt = 1L)
        assertTrue(StoreBackup.isBackup(json))
        val target = otherPhone()
        StoreBackup.restore(target, json, encrypt, decrypt)
        val restored = asMap(target)

        // nothing of the other phone's profiles or settings is left; its own state keys stay
        assertNull(restored["peer_12"])
        assertNull(restored["vk_hashes_12"])
        assertNull(restored["deploy_ip_20"])
        assertEquals("2.5.3", restored["update_latest_version"])
        assertEquals(2, restored["store_schema_version"])

        val sourceMap = asMap(source)
        for (name in listOf("peer", "vk_hashes", "deploy_ip", "deploy_login", "deploy_server_name", "server_peer_port",
            "server_web_port", "vps_ref", "manual_ports_enabled", "deploy_last_inspection_at", "csqtt_link_3",
            "profile_name_3", "workers_per_hash_3", "vpn_mtu_3", "csqtt_link_mode_3", "peer_5", "subscription_url_5",
            "connection_password_local_5", "deploy_ip_9", "vps_ref_9", "theme_mode", "update_check_interval_hours",
            "auto_pause_on_wifi", "active_profile", "subscription_meta_v1", "server_panel_host", "server_panel_host_9")) {
            assertEquals(name, sourceMap[name], restored[name])
        }
        assertEquals("panel.example.net", restored["server_panel_host"])
        assertEquals("203.0.113.5", restored["deploy_ip"])
        // secrets come back encrypted with this phone's key; the connection password as a local value
        assertEquals("owner-pass", restored["connection_password_local"])
        assertEquals("enc:ssh-pass", restored["deploy_password_encrypted"])
        assertEquals("enc:KEY", restored["ssh_private_key_encrypted"])
        // the server's own two are the profile's (card p3-server-data), in the file's profile and back on the profile
        assertEquals("enc:web-pass", restored["server_web_password_encrypted"])
        assertEquals("enc:owner-pass", restored["server_main_password_encrypted"])
        val file = JSONObject(json)
        val owner = (0 until file.getJSONArray("profiles").length()).map { file.getJSONArray("profiles").getJSONObject(it) }.single { it.getInt("index") == 0 }
        assertEquals("web-pass" to "owner-pass", owner.getString("server_web_password") to owner.getString("server_main_password"))
        assertFalse("no VPS record holds a server's data", "deploy_web_password" in json || "deploy_main_password" in json)
        // never: the VK accounts and the selected one — this phone's own stay as they were — and this device's state
        assertEquals(listOf("7"), VkAccounts.ids(restored["vk_accounts_v1"] as String))
        assertEquals("7", restored["vk_account_selected"])
        assertFalse("vk_account" in json)
        assertNull(restored["connection_generation"])
        assertNull(restored["client_id_check_results"])
        assertEquals(setOf(0, 3, 5, 9), (0..31).filter { SettingsStore.profileInUse(target, it) }.toSet())
    }

    @Test
    fun `a backup from before the store's step 15 restores a server's data to the profiles that link its record`() {
        // card p3-server-data: the numbered steps do not run on a restore, so the step's move runs there
        val file = JSONObject(StoreBackup.encode(phoneBeforeStep15(), serverSecrets = true, decrypt = decrypt, exportedAt = 1L))
        file.put("store_schema", 14)
        val record = (0 until file.getJSONArray("vps").length()).map { file.getJSONArray("vps").getJSONObject(it) }.single { it.getInt("index") == 0 }
        assertEquals("such a file holds them in the record", "web-pass", record.getString("deploy_web_password"))
        val restored = otherPhone().also { StoreBackup.restore(it, file.toString(), encrypt, decrypt) }
        assertEquals("enc:web-pass", restored[stringPreferencesKey("server_web_password_encrypted")])
        assertEquals("enc:owner-pass", restored[stringPreferencesKey("server_main_password_encrypted")])
        assertEquals("203.0.113.5", restored[stringPreferencesKey("server_panel_host")])
        assertEquals("198.51.100.9", restored[stringPreferencesKey("server_panel_host_9")])
        for (gone in listOf("deploy_web_password_encrypted", "deploy_main_password_encrypted", "deploy_web_password", "deploy_main_password")) {
            assertNull(gone, restored[stringPreferencesKey(gone)])
        }
        // the record keeps the SSH access
        assertEquals("enc:ssh-pass", restored[stringPreferencesKey("deploy_password_encrypted")])
        assertEquals("203.0.113.5", restored[stringPreferencesKey("deploy_ip")])
        // …and it is the same store a restore of this build's own file gives
        val own = otherPhone().also { StoreBackup.restore(it, StoreBackup.encode(phone(), serverSecrets = true, decrypt = decrypt, exportedAt = 1L), encrypt, decrypt) }
        // but for step 17's 3 on each «По ссылкам» profile that held no «Потоки на ссылку» (card p3-dynamic-streams):
        // the older app ran 3 there, this build's own file holds none and runs «Динамически»; and for step 18's «Пауза»
        // (card p3-b6a-settings): the older file's switch on paused on every Wi-Fi, this build's leaves the phone's value
        val ownMap = asMap(own)
        assertEquals(WifiUnknown.Pause.stored, restored[stringPreferencesKey("wifi_unknown")])
        assertNull(own[stringPreferencesKey("wifi_unknown")])
        assertEquals(ownMap, asMap(restored).filterKeys { !Store253Snapshots.step17PerLink(it, ownMap, asMap(restored)) && it != "wifi_unknown" })
    }

    @Test
    fun `a file from before the store's step 9 restores a count of streams as it ran`() {
        // P3 B3: «Экстра потоки» went with the limit of 70 it lifted, and the numbered steps do not run on a restore
        val source = phone()
        source[intPreferencesKey("workers_per_hash_3")] = 100
        source[intPreferencesKey("workers_per_hash_5")] = 90
        source[intPreferencesKey("workers_per_hash_9")] = 18
        source[stringPreferencesKey("peer_9")] = "192.0.2.9"
        val file = JSONObject(StoreBackup.encode(source, serverSecrets = false, decrypt = decrypt, exportedAt = 1L))
        assertEquals(SettingsStore.STORE_SCHEMA, file.getInt("store_schema"))
        // this build's own file: the counts are the user's own, and a profile that holds none starts as a new one does
        val same = otherPhone().also { StoreBackup.restore(it, file.toString(), encrypt, decrypt) }
        assertEquals(100, same[intPreferencesKey("workers_per_hash_3")])
        assertEquals(90, same[intPreferencesKey("workers_per_hash_5")])
        assertNull(same[intPreferencesKey("workers_per_hash")])

        // an older build's file names no schema, and the switch where it was ever touched
        file.remove("store_schema")
        val profiles = file.getJSONArray("profiles")
        for (i in 0 until profiles.length()) profiles.getJSONObject(i).let { if (it.getInt("index") == 5) it.put("extra_workers", true) }
        val old = otherPhone().also { StoreBackup.restore(it, file.toString(), encrypt, decrypt) }
        assertEquals("the switch never touched: the count ran as 70", 70, old[intPreferencesKey("workers_per_hash_3")])
        assertEquals("the switch on: the count ran as stored", 90, old[intPreferencesKey("workers_per_hash_5")])
        assertEquals("no count in the file: the profile ran 10", 10, old[intPreferencesKey("workers_per_hash")])
        assertEquals("2.5.3's default of 18 ran as 10, and would now run as 15", 10, old[intPreferencesKey("workers_per_hash_9")])
        assertEquals("this build's own file keeps a count as it is held", 18, same[intPreferencesKey("workers_per_hash_9")])
        assertNull("the switch itself is not restored", asMap(old)["extra_workers_5"])
    }

    @Test
    fun `a backup of either age is restored with its ways as they were stored`() {
        // card p3-vk-account-entry: no migration of any kind (the operator, 2026-12-03) — a restore rewrites no pair, and
        // each reads as one of the two ways
        val source = phone()
        source[stringPreferencesKey("vk_hash_mode_3")] = "auto_api"
        source[stringPreferencesKey("vk_hash_mode")] = "auto_api"
        source[stringPreferencesKey("vk_auth_mode")] = "legacy"
        source[stringPreferencesKey("vk_auth_mode_5")] = "legacy"
        source[stringPreferencesKey("captcha_mode_5")] = "wv"
        val file = JSONObject(StoreBackup.encode(source, serverSecrets = false, decrypt = decrypt, exportedAt = 1L))
        val same = otherPhone().also { StoreBackup.restore(it, file.toString(), encrypt, decrypt) }
        file.put("store_schema", 11)
        val old = otherPhone().also { StoreBackup.restore(it, file.toString(), encrypt, decrypt) }
        for (restored in listOf(same, old)) {
            assertEquals("auto_api", restored[stringPreferencesKey("vk_hash_mode_3")])
            assertEquals("auto_api" to "legacy", restored[stringPreferencesKey("vk_hash_mode")] to restored[stringPreferencesKey("vk_auth_mode")])
            assertEquals("legacy", restored[stringPreferencesKey("vk_auth_mode_5")])
            assertEquals("wv", restored[stringPreferencesKey("captcha_mode_5")])
        }
        assertEquals(VkAccess.Hashes, VkAccess.of("auto_api", "legacy"))
    }

    @Test
    fun `a backup without server secrets carries no keystore secret, ciphertext or VK token`() {
        val json = StoreBackup.encode(phone(), serverSecrets = false, decrypt = decrypt, exportedAt = 1L)
        for (secret in listOf("ssh-pass", "KEY", "web-pass", "vk-token", "enc:")) assertFalse(secret, secret in json)
        val root = JSONObject(json)
        val names = listOf("profiles", "vps").flatMap { section ->
            root.getJSONArray(section).let { a -> (0 until a.length()).flatMap { a.getJSONObject(it).keys().asSequence().toList() } }
        }
        assertTrue(names.none { it.endsWith("_encrypted") })
        assertFalse("the phone's VK accounts are no part of a backup", "vk_account" in json)
        for (name in listOf("deploy_password", "ssh_private_key", "server_web_password", "server_main_password", "deploy_web_password", "deploy_main_password")) {
            assertFalse(name, name in names)
        }
        // the connection data are the profile: always in
        assertTrue("owner-pass" in json)
        assertTrue("sub-pass" in json)
        assertTrue(Store253Snapshots.participantLink.substringAfter("password=").substringBefore('&') in json)

        val target = otherPhone()
        StoreBackup.restore(target, json, encrypt, decrypt)
        assertNull(target[stringPreferencesKey("deploy_password_encrypted")])
        assertNull(target[stringPreferencesKey("ssh_private_key_encrypted")])
        assertEquals("root", target[stringPreferencesKey("deploy_login")])
        assertEquals("owner-pass", target[stringPreferencesKey("connection_password_local")])
        // the profile's server: its panel's address comes, its panel's password and the main password do not
        assertEquals("203.0.113.5", target[stringPreferencesKey("server_panel_host")])
        assertNull(target[stringPreferencesKey("server_web_password_encrypted")])
        assertNull(target[stringPreferencesKey("server_main_password_encrypted")])
    }

    @Test
    fun `an edited file can only skip a value, and a file that is not a backup changes nothing`() {
        val root = JSONObject(StoreBackup.encode(phone(), serverSecrets = false, decrypt = decrypt, exportedAt = 1L))
        val owner = root.getJSONArray("profiles").let { a -> (0 until a.length()).map(a::getJSONObject).first { it.getInt("index") == 0 } }
        owner.put("server_peer_port", "46100")            // a string for an Int key
        owner.put("unknown_key", "x")
        owner.put("connection_password_local", "bad|pass") // breaks the password rule
        owner.put("vps_ref", 17)                           // no record 17 in the file
        root.getJSONObject("settings").put("update_check_interval_hours", true)
        // P3 B0s: a backup an earlier build made still names «Экономия батареи»: it is not a setting any more
        root.getJSONObject("settings").put("battery_saver_mode", "below").put("battery_saver_percent", 30)
        // card p3-b3-notes: and one made before the TCP question was removed still names its answer
        root.getJSONObject("settings").put("tcp_transport_risk_acknowledged", true)
        val target = otherPhone()
        StoreBackup.restore(target, root.toString(), encrypt, decrypt)
        assertNull(target[intPreferencesKey("server_peer_port")])
        assertNull(target[stringPreferencesKey("unknown_key")])
        assertNull(target[stringPreferencesKey("connection_password_local")])
        assertNull(target[intPreferencesKey("vps_ref")])
        assertNull(target[intPreferencesKey("update_check_interval_hours")])
        assertNull(target[stringPreferencesKey("battery_saver_mode")])
        assertNull(target[intPreferencesKey("battery_saver_percent")])
        assertNull(target[booleanPreferencesKey("tcp_transport_risk_acknowledged")])
        assertEquals("203.0.113.5", target[stringPreferencesKey("peer")])
        assertEquals(1761000000000L, target[longPreferencesKey("deploy_last_inspection_at")])
        assertEquals(true, target[booleanPreferencesKey("manual_ports_enabled")])

        val untouched = otherPhone()
        val before = asMap(untouched)
        assertFalse(StoreBackup.isBackup("""{"version": 1, "tunnel": {}}"""))
        assertThrows(IllegalArgumentException::class.java) { StoreBackup.restore(untouched, """{"tunnel": {}}""", encrypt, decrypt) }
        assertThrows(IllegalArgumentException::class.java) {
            StoreBackup.restore(untouched, """{"format": "csqtt-backup", "version": 99}""", encrypt, decrypt)
        }
        assertEquals(before, asMap(untouched))
    }

    /** «Сети Wi-Fi» of a full copy (P3 B6a-3): in the file only when asked; a restore takes the file's or leaves the phone's. */
    @Test
    fun `the Wi-Fi's networks go in only when asked, and a restore replaces the phone's only with a file that has them`() {
        fun withWifi(prefs: MutablePreferences, pause: String, noPause: String, unknown: String) = prefs.also {
            it[stringPreferencesKey("wifi_pause_ssids")] = pause
            it[stringPreferencesKey("wifi_no_pause_ssids")] = noPause
            it[stringPreferencesKey("wifi_unknown")] = unknown
        }
        val source = withWifi(phone(), "Дом", "Офис", WifiUnknown.Pause.stored)
        val without = StoreBackup.encode(source, serverSecrets = false, decrypt = decrypt, exportedAt = 1L)
        assertFalse(StoreBackup.hasWifi(without))
        assertFalse("a network's name in a file not asked to carry it", "Офис" in without)
        val with = StoreBackup.encode(source, serverSecrets = false, decrypt = decrypt, exportedAt = 1L, wifi = true)
        assertTrue(StoreBackup.hasWifi(with))

        // «Спрашивать» left at its default travels as such: the source's value, never no value
        val asking = StoreBackup.encode(withWifi(phone(), "Дом", "", WifiUnknown.Ask.stored).also { it.remove(stringPreferencesKey("wifi_unknown")) },
            serverSecrets = false, decrypt = decrypt, exportedAt = 1L, wifi = true)
        assertEquals(WifiUnknown.Ask.stored, JSONObject(asking).getJSONObject("wifi").getString("wifi_unknown"))
        // a file without them leaves this phone's lists as they are
        val kept = withWifi(otherPhone(), "Дача", "", WifiUnknown.Ask.stored).also { StoreBackup.restore(it, without, encrypt, decrypt) }
        assertEquals(WifiRules(enabled = SettingsStore.readWifiRules(kept).enabled, pause = setOf("Дача"), unknown = WifiUnknown.Ask), SettingsStore.readWifiRules(kept))
        // a file with them replaces them, the keys it lacks too
        val replaced = withWifi(otherPhone(), "Дача", "Кафе", WifiUnknown.Ask.stored).also { StoreBackup.restore(it, with, encrypt, decrypt) }
        SettingsStore.readWifiRules(replaced).let {
            assertEquals(setOf("Дом"), it.pause)
            assertEquals(setOf("Офис"), it.noPause)
            assertEquals(WifiUnknown.Pause, it.unknown)
        }
        val partial = withWifi(otherPhone(), "Дача", "Кафе", WifiUnknown.NoPause.stored).also {
            val root = JSONObject(with)
            root.getJSONObject("wifi").remove("wifi_no_pause_ssids")
            root.getJSONObject("wifi").put("wifi_pause_ssids", "\"Дом\"\n<unknown ssid>")
            StoreBackup.restore(it, root.toString(), encrypt, decrypt)
        }
        SettingsStore.readWifiRules(partial).let {
            assertEquals("an edited name is read as the store reads names", setOf("Дом"), it.pause)
            assertEquals(emptySet<String>(), it.noPause)
        }
    }

    @Test
    fun `every app setting is either backed up or listed as left out`() {
        val source = listOf(
            File("app/src/main/java/com/csqtt/client/SettingsStore.kt"),
            File("src/main/java/com/csqtt/client/SettingsStore.kt"),
        ).first(File::isFile).readText()
        val globals = Regex("""private val [A-Z_]+ =\s*(?:string|int|boolean|long)PreferencesKey\("([a-z0-9_]+)"\)""")
            .findAll(source).map { it.groupValues[1] }.toSet()
        assertTrue("no global key found", globals.size > 30)
        assertEquals(emptySet<String>(), globals - SettingsStore.backupGlobalKeys.keys - SettingsStore.notBackedUpGlobalKeys)
        assertEquals(emptySet<String>(), SettingsStore.backupGlobalKeys.keys intersect SettingsStore.notBackedUpGlobalKeys)
    }
}

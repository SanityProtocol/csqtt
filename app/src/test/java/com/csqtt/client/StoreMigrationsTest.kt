package com.csqtt.client

import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import com.csqtt.client.Store253Snapshots.asMap
import com.csqtt.client.Store253Snapshots.changedKeys
import com.csqtt.client.Store253Snapshots.load
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** B5b1: the version-1 steps on stores as 2.5.3 left them; every key a step does not name stays as it was. */
class StoreMigrationsTest {
    private fun migrate(json: String): Pair<Map<String, Any>, Map<String, Any>> {
        val prefs = load(json)
        val before = asMap(prefs)
        SettingsStore.migrateStore(prefs)
        return before to asMap(prefs)
    }

    @Test
    fun `an owner keeps its role, port and secrets, while the design key goes and 18 workers become 10`() {
        val (before, after) = migrate(Store253Snapshots.owner)
        assertEquals(
            // vps_ref: step 2 (B5b2) links its deploy data as record 0; the battery saver's two: step 8 (P3 B0s);
            // «Экстра потоки»: step 9 (P3 B3)
            setOf("ui_design", "workers_per_hash", "vk_hash_mode", "store_schema_version", "vps_ref",
                "battery_saver_mode", "battery_saver_percent", "extra_workers"),
            changedKeys(before, after),
        )
        assertNull(after["ui_design"])
        assertEquals(10, after["workers_per_hash"])
        assertEquals(CsqttConstants.VkAutoHash.MODE_AUTO_API, after["vk_hash_mode"])
        assertEquals(SettingsStore.STORE_SCHEMA, after["store_schema_version"])
        // owner: no link mode appears, the port and the switch stay
        assertNull(after["csqtt_link_mode"])
        assertEquals(46100, after["server_peer_port"])
        assertEquals(true, after["manual_ports_enabled"])
        assertEquals(0, after["vps_ref"])
    }

    @Test
    fun `a participant's own hashes lose the link's copies, so a taken-out owner hash stays out`() {
        val (before, after) = migrate(Store253Snapshots.participant)
        // its count of five stays five: 2.5.3 ran fewer than ten as five, and five is a stop of the slider again
        assertEquals(setOf("vk_hashes_3", "store_schema_version"), changedKeys(before, after))
        assertEquals(Store253Snapshots.ownHash, after["vk_hashes_3"])
        assertEquals(5, after["workers_per_hash_3"])
        // what the tunnel then uses: the owner's B (A was taken out), then the participant's C
        val link = com.csqtt.client.ui.legacy.utils.parseCsqttLink(Store253Snapshots.participantLink)!!
        assertEquals(
            "${Store253Snapshots.linkHashB},${Store253Snapshots.ownHash}",
            participantHashes(link.hashes, setOf(Store253Snapshots.linkHashA), after["vk_hashes_3"] as String),
        )
    }

    @Test
    fun `own hashes that are only the link's are removed outright`() {
        val prefs = load(Store253Snapshots.participant)
        prefs[stringPreferencesKey("vk_hashes_3")] = "${Store253Snapshots.linkHashB},${Store253Snapshots.linkHashA}"
        SettingsStore.migrateStore(prefs)
        assertNull(prefs[stringPreferencesKey("vk_hashes_3")])
    }

    @Test
    fun `an owner slot's hashes are never touched, nor a participant's whose link has none`() {
        val prefs = load(Store253Snapshots.participant)
        prefs[booleanPreferencesKey("csqtt_link_mode_3")] = false
        SettingsStore.migrateStore(prefs)
        assertEquals(
            "${Store253Snapshots.linkHashA}, ${Store253Snapshots.ownHash},${Store253Snapshots.linkHashB}",
            prefs[stringPreferencesKey("vk_hashes_3")],
        )
        val noHashes = load(Store253Snapshots.participant)
        noHashes[stringPreferencesKey("csqtt_link_3")] = "csqtt://connect?v=2&host=198.51.100.9&peer=46000&password=p"
        val before = asMap(noHashes)
        SettingsStore.migrateStore(noHashes)
        assertEquals(setOf("store_schema_version"), changedKeys(before, asMap(noHashes)))
    }

    @Test
    fun `a subscription slot and a token account keep everything but the modes' and workers' spelling`() {
        val (before, after) = migrate(Store253Snapshots.subscriptionAndToken)
        // step 3 (B5c1, M-170): the subscription slot becomes the participant link it came from
        assertEquals(
            setOf(
                "vk_auth_mode_2", "workers_per_hash_2", "store_schema_version",
                "peer_5", "connection_password_local_5", "csqtt_link_5", "csqtt_link_mode_5",
            ),
            changedKeys(before, after),
        )
        assertEquals(CsqttConstants.VkAuth.MODE_CALLS, after["vk_auth_mode_2"])
        assertEquals(70, after["workers_per_hash_2"])
        assertEquals(40, after["workers_per_hash_5"])
        assertEquals("c3", after["vk_access_token_encrypted_2"])
        assertEquals(true, after["csqtt_link_mode_5"])
        val link = com.csqtt.client.ui.legacy.utils.parseCsqttLink(after["csqtt_link_5"] as String)!!
        assertEquals("192.0.2.10", link.host)
        assertEquals(CsqttConstants.Network.DEFAULT_SERVER_PEER_PORT, link.port)
        assertEquals("s", link.password)
        assertEquals(40, link.power)
        assertEquals("https://sub.example.invalid/s/abc", after["subscription_url_5"])
    }

    @Test
    fun `all 32 slots are migrated, and nothing else in them changes`() {
        val (before, after) = migrate(Store253Snapshots.allSlots)
        val expected = (CsqttConstants.Profiles.MIN_INDEX..CsqttConstants.Profiles.MAX_INDEX)
            .map { if (it == 0) "workers_per_hash" else "workers_per_hash_$it" }
            .toSet() + "store_schema_version"
        assertEquals(expected, changedKeys(before, after))
        assertEquals(setOf(10), expected.minus("store_schema_version").map { after[it] }.toSet())
    }

    @Test
    fun `a value of an unexpected type skips its step and never stops the migration`() {
        val prefs = load(Store253Snapshots.owner)
        prefs[stringPreferencesKey("workers_per_hash_4")] = "18"
        prefs[intPreferencesKey("vk_hash_mode_4")] = 7
        SettingsStore.migrateStore(prefs)
        assertEquals("18", prefs[stringPreferencesKey("workers_per_hash_4")])
        assertEquals(10, prefs[intPreferencesKey("workers_per_hash")])
        assertEquals(SettingsStore.STORE_SCHEMA, prefs[intPreferencesKey("store_schema_version")])
    }

    @Test
    fun `workers become what the core runs`() {
        // 2.5.3 ran fewer than ten as five and the rest in whole tens: 18, its default, as 10. Above 70 only «Экстра
        // потоки» ran: with the switch off, or never touched, such a count ran as 70 (P3 B3, step 9)
        for ((stored, runs) in listOf(0 to 5, 5 to 5, 9 to 5, 10 to 10, 18 to 10, 20 to 20, 70 to 70, 75 to 70, 100 to 70, 250 to 70)) {
            val prefs = load("""{"ints": {"workers_per_hash_9": $stored}, "booleans": {"default_role_decided": true}}""")
            SettingsStore.migrateStore(prefs)
            assertEquals("stored $stored", runs, prefs[intPreferencesKey("workers_per_hash_9")])
        }
        for ((stored, runs) in listOf(75 to 70, 100 to 100, 250 to 100)) {
            val prefs = load("""{"ints": {"workers_per_hash_9": $stored}, "booleans": {"default_role_decided": true, "extra_workers_9": true}}""")
            SettingsStore.migrateStore(prefs)
            assertEquals("stored $stored with the switch on", runs, prefs[intPreferencesKey("workers_per_hash_9")])
        }
    }

    @Test
    fun `step 9 alone takes a count as it ran`() {
        // a store that had the first eight steps under an earlier 2.6 build: its counts were kept as stored then
        fun after(stored: Int, switch: Boolean?): Int? {
            val booleans = if (switch == null) "" else """, "extra_workers_9": $switch"""
            val prefs = load(
                """{"strings": {"peer_9": "203.0.113.9"}, "ints": {"store_schema_version": 8, "workers_per_hash_9": $stored},
                    "booleans": {"default_role_decided": true$booleans}}""",
            )
            SettingsStore.migrateStore(prefs)
            return prefs[intPreferencesKey("workers_per_hash_9")]
        }
        for ((stored, runs) in listOf(5 to 5, 8 to 5, 10 to 10, 18 to 10, 25 to 20, 70 to 70, 75 to 70, 100 to 70)) {
            assertEquals("stored $stored, the switch never touched", runs, after(stored, null))
            assertEquals("stored $stored, the switch off", runs, after(stored, false))
        }
        for ((stored, runs) in listOf(18 to 10, 75 to 70, 95 to 90, 100 to 100)) {
            assertEquals("stored $stored, the switch on", runs, after(stored, true))
        }
    }

    @Test
    fun `step 10 takes the answered TCP question out of the store, and nothing else`() {
        val (before, after) = migrate(
            """{"strings": {"peer_4": "203.0.113.4", "turn_transport_4": "tcp"},
                "ints": {"store_schema_version": 9, "workers_per_hash_4": 20},
                "booleans": {"default_role_decided": true, "tcp_transport_risk_acknowledged": true, "auto_js_risk_acknowledged": true}}""",
        )
        assertEquals(setOf("tcp_transport_risk_acknowledged", "store_schema_version"), changedKeys(before, after))
        assertNull(after["tcp_transport_risk_acknowledged"])
        assertEquals("the transport itself is the profile's still", "tcp", after["turn_transport_4"])
        assertEquals(true, after["auto_js_risk_acknowledged"])
    }

    @Test
    fun `step 12 makes every profile's two VK modes one way, and a link with an owner's set keeps what it ran`() {
        // card p3-vk-access (the operator, 2026-11-29: «One field»; 2026-12-01: «Как работает сейчас»)
        fun link(hashes: List<String> = emptyList(), token: String = "") =
            com.csqtt.client.ui.legacy.utils.formatCsqttLink("home.example.net", 46000, "pw", hashes, token)
        val withHashes = link(hashes = listOf("o".repeat(20)))
        val withToken = link(token = "vk1.a." + "T".repeat(40))
        val (before, after) = migrate(
            """{"strings": {
                "peer_1": "203.0.113.1", "vk_hash_mode_1": "auto_api", "vk_auth_mode_1": "legacy",
                "peer_2": "203.0.113.2", "vk_hash_mode_2": "manual", "vk_auth_mode_2": "auto_js",
                "csqtt_link_3": "$withHashes", "vk_hash_mode_3": "auto_api", "vk_auth_mode_3": "vkcalls",
                "csqtt_link_4": "$withHashes", "vk_hash_mode_4": "auto_js", "vk_auth_mode_4": "auto_js",
                "csqtt_link_5": "$withHashes", "vk_hash_mode_5": "auto_api", "vk_auth_mode_5": "legacy",
                "csqtt_link_6": "${link()}", "received_hashes_6": "${"s".repeat(20)}", "vk_hash_mode_6": "auto_api",
                "csqtt_link_7": "$withToken", "vk_hash_mode_7": "auto_api", "vk_auth_mode_7": "auto_js",
                "csqtt_link_8": "${link()}", "vk_hash_mode_8": "auto_api", "vk_auth_mode_8": "vkcalls",
                "peer_9": "203.0.113.9", "vk_hash_mode_9": "manual",
                "peer_10": "203.0.113.10",
                "peer_11": "203.0.113.11", "vk_hash_mode_11": "auto_js", "vk_auth_mode_11": "vkcalls",
                "peer_12": "203.0.113.12", "csqtt_link_12": "$withHashes", "vk_hash_mode_12": "auto_api", "vk_auth_mode_12": "vkcalls",
                "peer_13": "203.0.113.13", "vk_auth_mode_13": "auto_js",
                "peer_14": "203.0.113.14", "vk_hash_mode_14": "auto_js", "vk_auth_mode_14": "legacy",
                "peer_31": "203.0.113.31", "vk_hash_mode_31": "auto_api", "vk_auth_mode_31": "legacy"},
                "ints": {"store_schema_version": 11},
                "booleans": {"default_role_decided": true, "auto_js_risk_acknowledged": true,
                    "csqtt_link_mode_3": true, "csqtt_link_mode_4": true, "csqtt_link_mode_5": true, "csqtt_link_mode_6": true,
                    "csqtt_link_mode_7": true, "csqtt_link_mode_8": true}}""",
        )
        fun way(profile: Int) = (after["vk_hash_mode_$profile"] to after["vk_auth_mode_$profile"])
        // the user's own server: the way its keys are — an account's calls with a captcha's creds are the API's, and
        // the creds of «В обход API» bring its hash mode, as every start had run them
        assertEquals("auto_api" to "vkcalls", way(1))
        assertEquals("auto_js" to "auto_js", way(2))
        // the hash mode of «Авто ВК» under other creds — the old «Режим кредов» could leave «Капча» there — ran the
        // account's one call with a guest's entry: «Через API», whose entry is a guest's too, and not the account's
        // own sessions, which that user had left (the operator, 2026-12-01)
        assertEquals("auto_api" to "vkcalls", way(11))
        assertEquals("auto_api" to "vkcalls", way(14))
        // the last slot is a profile like any other
        assertEquals("auto_api" to "vkcalls", way(31))
        // a link with its owner's hashes ran them whatever hash mode it held, and «В обход API» as the plain calls
        assertEquals("manual" to "vkcalls", way(3))
        assertEquals("manual" to "vkcalls", way(4))
        assertEquals("manual" to "legacy", way(5))
        // the owner's set can be the one the server sent; a key the profile never held is not made up
        assertEquals("manual" to null, way(6))
        // an old link's own token: what it runs once the server's hashes replace it
        assertEquals("manual" to "vkcalls", way(7))
        // a link with neither goes by its keys, as an own server does
        assertEquals("auto_api" to "vkcalls", way(8))
        // a profile of the user's own server that holds a link too is an own server
        assertEquals("auto_api" to "vkcalls", way(12))
        assertEquals("auto_js" to "auto_js", way(13))
        assertEquals(
            setOf(
                "vk_auth_mode_1", "vk_hash_mode_2", "vk_hash_mode_3", "vk_hash_mode_4", "vk_auth_mode_4", "vk_hash_mode_5",
                "vk_hash_mode_6", "vk_hash_mode_7", "vk_auth_mode_7", "vk_hash_mode_11", "vk_hash_mode_13", "vk_hash_mode_14",
                "vk_auth_mode_14", "vk_auth_mode_31", "store_schema_version",
            ),
            changedKeys(before, after),
        )
        // the question before «В обход API» stays answered: its key is the app's, not a profile's
        assertEquals(true, after["auto_js_risk_acknowledged"])
        // every profile is one of the four now, and reads back as the pair it holds
        for (profile in (1..14) + 31) {
            val (hash, auth) = way(profile)
            val read = VkAccess.of(hash as String?, auth as String?)
            assertEquals("profile $profile", read.hashMode to read.authMode, (hash ?: "manual") to (auth ?: "vkcalls"))
        }
    }

    @Test
    fun `step 12 runs once, so a way picked on a link since is the user's own`() {
        val link = com.csqtt.client.ui.legacy.utils.formatCsqttLink("home.example.net", 46000, "pw", listOf("o".repeat(20)), "")
        val prefs = load(
            """{"strings": {"csqtt_link_3": "$link", "vk_hash_mode_3": "auto_api", "vk_auth_mode_3": "vkcalls"},
                "ints": {"store_schema_version": 11}, "booleans": {"csqtt_link_mode_3": true, "default_role_decided": true}}""",
        )
        SettingsStore.migrateStore(prefs)
        assertEquals("manual", prefs[stringPreferencesKey("vk_hash_mode_3")])
        // «Через API» picked on the link's profile (item 19): the participant's own account makes the calls
        prefs[stringPreferencesKey("vk_hash_mode_3")] = "auto_api"
        SettingsStore.migrateStore(prefs)
        assertEquals("auto_api", prefs[stringPreferencesKey("vk_hash_mode_3")])
        // a file of this build names its keys as a way: they are settled as such, never «as it ran»
        SettingsStore.settleVkAccess(prefs, 3, asItRan = false)
        assertEquals("auto_api", prefs[stringPreferencesKey("vk_hash_mode_3")])
        SettingsStore.settleVkAccess(prefs, 3, asItRan = true)
        assertEquals("manual", prefs[stringPreferencesKey("vk_hash_mode_3")])
    }

    @Test
    fun `a profile that never held a count keeps the 10 it ran, and only a new one starts at 20`() {
        // P3 B3 (the operator, 2026-11-27): a new profile starts at 20 from now on; until then none stored meant 10
        val prefs = load(
            """{"strings": {"peer_4": "203.0.113.4", "csqtt_link_6": "${Store253Snapshots.participantLink}"},
                "ints": {"store_schema_version": 8, "active_profile": 9},
                "booleans": {"csqtt_link_mode_6": true, "default_role_decided": true}}""",
        )
        SettingsStore.migrateStore(prefs)
        assertEquals(10, prefs[intPreferencesKey("workers_per_hash_4")])
        assertEquals(10, prefs[intPreferencesKey("workers_per_hash_6")])
        // a slot nobody uses holds nothing: the profile made in it later is a new one
        assertNull(prefs[intPreferencesKey("workers_per_hash_9")])
        assertNull(prefs[intPreferencesKey("workers_per_hash_5")])
        assertEquals(20, CsqttConstants.Tunnel.DEFAULT_WORKERS)
        // a new install has no profile to keep anything for
        val fresh = load("""{"booleans": {"default_role_decided": true}}""")
        SettingsStore.migrateStore(fresh)
        assertEquals(emptySet<String>(), Store253Snapshots.asMap(fresh).keys.filter { it.startsWith("workers_per_hash") }.toSet())
    }

    @Test
    fun `a 2_5_3 store gets no role and no tab switch, and its owner has a server by what it holds`() {
        for (snapshot in listOf(Store253Snapshots.owner, Store253Snapshots.participant, Store253Snapshots.subscriptionAndToken)) {
            val after = migrate(snapshot).second
            assertNull(after["ui_owner_mode"])
            assertNull(after["show_deploy_tab"])
            assertNull(after["show_logs_tab"])
        }
        assertEquals(true, SettingsStore.userHasServer(load(Store253Snapshots.owner).also(SettingsStore::migrateStore)))
        assertEquals(false, SettingsStore.userHasServer(load(Store253Snapshots.participant).also(SettingsStore::migrateStore)))
    }

    @Test
    fun `a 2_5_3 subscription slot is no server of the user's, converted by step 3 or left for its refresh`() {
        // 2.5.3 kept a subscription node in owner mode with its address. Step 3 (M-170) makes a link profile of one that
        // never refreshes; one with auto-update stays as it is until its next refresh converts it
        val never = load(
            """{"strings": {"peer_5": "192.0.2.10", "subscription_url_5": "https://sub.example.invalid/s/abc",
                            "connection_password_local_5": "s"},
                "ints": {"active_profile": 5}, "booleans": {"default_role_decided": true}}""",
        )
        SettingsStore.migrateStore(never)
        assertEquals(true, asMap(never)["csqtt_link_mode_5"])
        assertEquals(false, SettingsStore.userHasServer(never))

        val refreshing = load(
            """{"strings": {"peer_5": "192.0.2.10", "subscription_url_5": "https://sub.example.invalid/s/abc",
                            "connection_password_local_5": "s",
                            "subscription_meta_v1": "{\"https://sub.example.invalid/s/abc\":{\"autoUpdateMinutes\":60}}"},
                "ints": {"active_profile": 5}, "booleans": {"default_role_decided": true}}""",
        )
        SettingsStore.migrateStore(refreshing)
        assertNull("left for its refresh", asMap(refreshing)["csqtt_link_mode_5"])
        assertEquals(false, SettingsStore.userHasServer(refreshing))
    }

    @Test
    fun `step 6 removes the logging switch and the never-read detailed flag`() {
        val prefs = load(
            """{"ints": {"store_schema_version": 5, "active_profile": 2},
               "booleans": {"logging_enabled": false, "detailed_logs": true, "show_logs_tab": true}}""",
        )
        val before = asMap(prefs)
        SettingsStore.migrateStore(prefs)
        val after = asMap(prefs)
        // show_logs_tab: step 7 (P3 B0) takes the tab switches out
        assertEquals(setOf("logging_enabled", "detailed_logs", "show_logs_tab", "store_schema_version"), changedKeys(before, after))
        assertNull(after["logging_enabled"])
        assertNull(after["detailed_logs"])
        assertEquals(SettingsStore.STORE_SCHEMA, after["store_schema_version"])
    }
}

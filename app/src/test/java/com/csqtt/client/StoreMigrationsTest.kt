package com.csqtt.client

import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import com.csqtt.client.Store253Snapshots.asMap
import com.csqtt.client.Store253Snapshots.changedKeys
import com.csqtt.client.Store253Snapshots.load
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** B5b1: the version-1 steps on stores as 2.5.3 left them; every key a step does not name stays as it was. */
class StoreMigrationsTest {
    private companion object {
        val POOL_A = "a".repeat(20)
        val POOL_B = "b".repeat(20)
    }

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
            // «Экстра потоки»: step 9 (P3 B3); the server's main password and its address as the panel's, on the
            // profile: step 15 (card p3-server-data)
            setOf("ui_design", "workers_per_hash", "vk_hash_mode", "store_schema_version", "vps_ref",
                "battery_saver_mode", "battery_saver_percent", "extra_workers",
                "deploy_main_password_encrypted", "server_main_password_encrypted", "server_panel_host"),
            changedKeys(before, after),
        )
        assertEquals("c2" to "203.0.113.5", after["server_main_password_encrypted"] to after["server_panel_host"])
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
        // its count of five becomes ten: 2.5.3 ran fewer than ten as five, and ten is the fewest a profile runs now
        // (the operator, 2026-12-01: «make the step by 10, not by 5»)
        assertEquals(setOf("vk_hashes_3", "workers_per_hash_3", "store_schema_version"), changedKeys(before, after))
        assertEquals(Store253Snapshots.ownHash, after["vk_hashes_3"])
        assertEquals(10, after["workers_per_hash_3"])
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
        // (its count of five becomes ten, as above)
        assertEquals(setOf("workers_per_hash_3", "store_schema_version"), changedKeys(before, asMap(noHashes)))
    }

    @Test
    fun `a subscription slot and a token account keep everything but the modes' and workers' spelling`() {
        val (before, after) = migrate(Store253Snapshots.subscriptionAndToken)
        // step 3 (B5c1, M-170): the subscription slot becomes the participant link it came from
        assertEquals(
            setOf(
                "vk_auth_mode_2", "workers_per_hash_2", "store_schema_version",
                "peer_5", "connection_password_local_5", "csqtt_link_5", "csqtt_link_mode_5",
                // step 13 (card p3-vk-phone-account): the profile's token is the phone's account from here
                "vk_access_token_encrypted_2", "vk_access_token_user_id_2", "vk_accounts_v1", "vk_account_selected",
            ),
            changedKeys(before, after),
        )
        assertEquals(CsqttConstants.VkAuth.MODE_CALLS, after["vk_auth_mode_2"])
        assertEquals(70, after["workers_per_hash_2"])
        assertEquals(40, after["workers_per_hash_5"])
        // the token as it was stored, under its id, and the only account there is: the phone's selected one
        assertEquals("c3", org.json.JSONObject(after["vk_accounts_v1"] as String).getJSONObject("42").getString("t"))
        assertEquals("42", after["vk_account_selected"])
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
        // 2.5.3 ran a count in whole tens: 18, its default, as 10 — and fewer than ten as five, which is ten now, the
        // fewest a profile runs. Above 70 only «Экстра потоки» ran: with the switch off, or never touched, such a
        // count ran as 70 (P3 B3, step 9)
        for ((stored, runs) in listOf(0 to 10, 5 to 10, 9 to 10, 10 to 10, 18 to 10, 20 to 20, 70 to 70, 75 to 70, 100 to 70, 250 to 70)) {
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
        for ((stored, runs) in listOf(5 to 10, 8 to 10, 10 to 10, 18 to 10, 25 to 20, 70 to 70, 75 to 70, 100 to 70)) {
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
        // … and the creds of «Капча», a way until step 14, are «По хешам»'s (card p3-captcha-more)
        assertEquals("manual" to "vkcalls", way(5))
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
                "vk_auth_mode_5",
                "vk_hash_mode_6", "vk_hash_mode_7", "vk_auth_mode_7", "vk_hash_mode_11", "vk_hash_mode_13", "vk_hash_mode_14",
                "vk_auth_mode_14", "vk_auth_mode_31", "store_schema_version",
            ),
            changedKeys(before, after),
        )
        // the question before «В обход API» stays answered: its key is the app's, not a profile's
        assertEquals(true, after["auto_js_risk_acknowledged"])
        // every profile is one of the three now, and reads back as the pair it holds
        for (profile in (1..14) + 31) {
            val (hash, auth) = way(profile)
            val read = VkAccess.of(hash as String?, auth as String?)
            assertEquals("profile $profile", read.hashMode to read.authMode, (hash ?: "manual") to (auth ?: "vkcalls"))
        }
    }

    @Test
    fun `step 14 puts a profile of the way «Капча» on «По хешам», and how it solved a captcha stays`() {
        // card p3-captcha-more (the operator, 2026-12-01: «we will have 3 options - hashes, via api and bypass api»,
        // «Да, становятся «По хешам»»): a store past step 12 holds the creds «legacy» only beside the hash mode «manual»
        val (before, after) = migrate(
            """{"strings": {
                "peer_1": "203.0.113.1", "vk_hash_mode_1": "manual", "vk_auth_mode_1": "legacy",
                "captcha_mode_1": "wv", "captcha_solve_method_1": "manual", "captcha_wbv_solve_method_1": "manual",
                "peer_2": "203.0.113.2", "vk_auth_mode_2": "legacy", "captcha_mode_2": "rjs", "captcha_solve_method_2": "auto",
                "peer_3": "203.0.113.3", "vk_hash_mode_3": "manual", "vk_auth_mode_3": "vkcalls", "captcha_mode_3": "wv",
                "peer_4": "203.0.113.4", "vk_hash_mode_4": "auto_api", "vk_auth_mode_4": "vkcalls",
                "peer_5": "203.0.113.5", "vk_hash_mode_5": "auto_js", "vk_auth_mode_5": "auto_js",
                "peer_6": "203.0.113.6",
                "peer_31": "203.0.113.31", "vk_hash_mode_31": "manual", "vk_auth_mode_31": "legacy"},
                "ints": {"store_schema_version": 13}, "booleans": {"default_role_decided": true}}""",
        )
        fun way(profile: Int) = (after["vk_hash_mode_$profile"] to after["vk_auth_mode_$profile"])
        assertEquals("manual" to "vkcalls", way(1))
        // a key the profile never held is not made up
        assertEquals(null to "vkcalls", way(2))
        assertEquals("manual" to "vkcalls", way(31))
        // the three ways stay as they are, and a profile that holds neither key
        assertEquals("manual" to "vkcalls", way(3))
        assertEquals("auto_api" to "vkcalls", way(4))
        assertEquals("auto_js" to "auto_js", way(5))
        assertEquals(null to null, way(6))
        // nothing else moved: the captcha keys are «Капча» of «Дополнительно» now, as they were held
        assertEquals(setOf("vk_auth_mode_1", "vk_auth_mode_2", "vk_auth_mode_31", "store_schema_version"), changedKeys(before, after))
        assertEquals(listOf("wv", "manual", "manual"), listOf("captcha_mode_1", "captcha_solve_method_1", "captcha_wbv_solve_method_1").map { after[it] })
        assertEquals("rjs" to "auto", after["captcha_mode_2"] to after["captcha_solve_method_2"])
        for (profile in listOf(1, 2, 31)) assertEquals("profile $profile", VkAccess.Hashes, VkAccess.of(way(profile).first as String?, way(profile).second as String?))
    }

    /** A store at step 14: the VPS records hold their servers' data, as every build until card p3-server-data kept it. */
    private fun recordsWithServers() = load(
        """{"strings": {
            "peer_1": "203.0.113.1", "deploy_ip_1": " 203.0.113.1 ", "deploy_login_1": "root",
            "deploy_password_encrypted_1": "ssh1", "deploy_server_name_1": "Main",
            "deploy_main_password_encrypted_1": "main1", "deploy_web_login_1": "admin",
            "deploy_web_password_encrypted_1": "web1", "deploy_secret_path_uuid_1": "path-1",
            "deploy_vk_pool_1": "$POOL_A,$POOL_B", "deploy_vk_pool_sent_1": "$POOL_A",
            "deploy_panel_cert_1": "{\"sha256\":\"ab\",\"notAfter\":5,\"kind\":\"self\",\"names\":\"\"}",
            "deploy_vk_pool_handover_1": "{\"ok\":true,\"text\":\"sent\",\"at\":7}",
            "vk_hash_mode_1": "auto_api", "vk_auth_mode_1": "vkcalls",
            "peer_4": "203.0.113.7", "csqtt_link_5": "${Store253Snapshots.participantLink}",
            "deploy_ip_7": "203.0.113.7", "deploy_web_password_7": "plain", "deploy_main_password_7": "plain-main",
            "deploy_secret_path_uuid_7": "path-7",
            "deploy_ip_9": "203.0.113.9", "deploy_web_login_9": "nobody", "deploy_secret_path_uuid_9": "path-9",
            "deploy_vk_pool_9": "$POOL_A",
            "deploy_secret_path_uuid_11": "path-11",
            "peer_12": "203.0.113.12", "deploy_login_13": "root", "deploy_main_password_encrypted_13": "main13"},
            "ints": {"store_schema_version": 14, "vps_ref_1": 1, "vps_ref_4": 7, "vps_ref_5": 7, "vps_ref_12": 13,
                     "server_web_port_1": 46102},
            "booleans": {"default_role_decided": true, "deploy_secret_path_enabled_1": true, "manual_ports_enabled_1": true,
                         "csqtt_link_mode_5": true}}""",
    )

    @Test
    fun `step 15 gives a profile its server's data from the VPS record it links, and the record keeps its SSH access`() {
        // card p3-server-data (the operator, 2026-12-01, of «Удалить VPS из приложения»: the phone forgets how to sign
        // in to the box by SSH, and the profiles and their pool go on working)
        val prefs = recordsWithServers()
        val before = asMap(prefs)
        SettingsStore.migrateStore(prefs)
        val after = asMap(prefs)
        // profile 1 holds what record 1 held of its server, each value as it was stored — a ciphertext too
        val moved = listOf(
            "main_password_encrypted", "web_login", "web_password_encrypted", "secret_path_uuid", "secret_path_enabled",
            "vk_pool", "vk_pool_sent", "panel_cert", "vk_pool_handover",
        )
        for (name in moved) {
            assertEquals(name, before["deploy_${name}_1"], after["server_${name}_1"])
            assertNull(name, after["deploy_${name}_1"])
        }
        // …and the record's address as its panel's, trimmed as every reader of it trimmed it
        assertEquals("203.0.113.1", after["server_panel_host_1"])
        // the record is the SSH access and the form's drafts: all there
        for (name in listOf("deploy_ip_1", "deploy_login_1", "deploy_password_encrypted_1", "deploy_server_name_1", "manual_ports_enabled_1", "vps_ref_1")) {
            assertEquals(name, before[name], after[name])
        }
        // what the app reads of the server is what it read before the step
        assertEquals(PoolPanel(1, "203.0.113.1", 46102, "path-1", "web-pass"), SettingsStore.poolPanelOf(prefs, 1) { "web-pass" })
        assertEquals(listOf(POOL_A, POOL_B), SettingsStore.vkPoolOf(prefs, 1))
        assertEquals(listOf(POOL_A), SettingsStore.handOverStateOf(prefs, 1).first)
        assertEquals("ab", SettingsStore.handOverStateOf(prefs, 1).second?.sha256)
        assertEquals(HandOverResult(true, "sent", 7L), SettingsStore.handOverNoticeOf(prefs, 1))

        // two profiles of one record each hold a copy — a link's profile too, which has no panel of its own to show
        for (profile in listOf(4, 5)) {
            assertEquals("203.0.113.7", after["server_panel_host_$profile"])
            // the two secrets from before the keystore move as they are (the eleventh key: the review's F1)
            assertEquals("plain", after["server_web_password_$profile"])
            assertEquals("plain-main", after["server_main_password_$profile"])
            assertEquals("path-7", after["server_secret_path_uuid_$profile"])
        }
        assertNull(after["deploy_web_password_7"])
        assertNull(after["deploy_main_password_7"])
        assertEquals("203.0.113.7", after["deploy_ip_7"])
        assertEquals(PoolPanel(4, "203.0.113.7", 46002, "path-7", "w"), SettingsStore.poolPanelOf(prefs, 4) { "w" })
        assertNull(SettingsStore.poolPanelOf(prefs, 5) { "w" })

        // a record no profile links has no profile to hold its server: the data is dropped, the SSH access stays
        assertEquals("203.0.113.9", after["deploy_ip_9"])
        for (name in listOf("deploy_web_login_9", "deploy_secret_path_uuid_9", "deploy_vk_pool_9", "deploy_secret_path_uuid_11")) assertNull(name, after[name])
        assertTrue(after.keys.none { it.startsWith("server_") && (it.endsWith("_9") || it.endsWith("_11")) })
        // a record with no address gives its profile no panel address, and its server's password all the same
        assertNull(after["server_panel_host_12"])
        assertEquals("main13", after["server_main_password_encrypted_12"])
        assertNull(after["deploy_main_password_encrypted_13"])

        assertEquals(
            (moved.map { "deploy_${it}_1" } + moved.map { "server_${it}_1" } + listOf("server_panel_host_1") +
                listOf(4, 5).flatMap { listOf("server_panel_host_$it", "server_web_password_$it", "server_main_password_$it", "server_secret_path_uuid_$it") } +
                listOf("deploy_web_password_7", "deploy_main_password_7", "deploy_secret_path_uuid_7", "deploy_web_login_9", "deploy_secret_path_uuid_9",
                    "deploy_vk_pool_9", "deploy_secret_path_uuid_11", "deploy_main_password_encrypted_13",
                    "server_main_password_encrypted_12", "store_schema_version")).toSet(),
            changedKeys(before, after),
        )
        // the step runs once
        SettingsStore.migrateStore(prefs)
        assertEquals(after, asMap(prefs))
    }

    @Test
    fun `after step 15 a VPS forgotten leaves the profile its server, and a profile deleted takes its server's data along`() {
        val prefs = recordsWithServers().also(SettingsStore::migrateStore)
        SettingsStore.deleteVpsKeys(prefs, 1)
        assertNull(prefs[stringPreferencesKey("deploy_ip_1")])
        assertNull(SettingsStore.linkedVps(prefs, 1))
        assertEquals(PoolPanel(1, "203.0.113.1", 46102, "path-1", "web-pass"), SettingsStore.poolPanelOf(prefs, 1) { "web-pass" })
        assertEquals(listOf(POOL_A, POOL_B), SettingsStore.vkPoolOf(prefs, 1))
        assertEquals("main1", prefs[stringPreferencesKey("server_main_password_encrypted_1")])
        // «Удалить профиль» and «Вернуть»: the server's data goes with the profile and comes back with it
        val names = listOf(
            "panel_host", "main_password_encrypted", "web_login", "web_password_encrypted", "secret_path_uuid",
            "secret_path_enabled", "vk_pool", "vk_pool_sent", "panel_cert", "vk_pool_handover",
        ).map { "server_${it}_1" }
        val held = asMap(prefs).filterKeys { it in names }
        assertEquals(names.toSet(), held.keys)
        val removed = SettingsStore.removing(prefs, setOf(1)) { SettingsStore.deleteProfileWithLoneVps(it, 1) }
        assertTrue(asMap(prefs).keys.none { it in names })
        assertTrue(SettingsStore.restoreRemovedKeys(prefs, removed))
        assertEquals(held, asMap(prefs).filterKeys { it in names })
    }

    @Test
    fun `step 14 leaves a link's profile on the way its user picked since step 12`() {
        // the review's F5 of p3-captcha-more: step 12 put a link with an owner's set on «По хешам», as it ran; a way
        // picked on it since is the user's own, and step 14 is not step 12 again — only the creds of «Капча» move
        val link = com.csqtt.client.ui.legacy.utils.formatCsqttLink("home.example.net", 46000, "pw", listOf("o".repeat(20)), "")
        val (before, after) = migrate(
            """{"strings": {
                "csqtt_link_3": "$link", "vk_hash_mode_3": "auto_api", "vk_auth_mode_3": "vkcalls",
                "csqtt_link_4": "$link", "vk_hash_mode_4": "auto_js", "vk_auth_mode_4": "auto_js",
                "csqtt_link_5": "$link", "vk_hash_mode_5": "manual", "vk_auth_mode_5": "legacy"},
                "ints": {"store_schema_version": 13},
                "booleans": {"default_role_decided": true, "csqtt_link_mode_3": true, "csqtt_link_mode_4": true, "csqtt_link_mode_5": true}}""",
        )
        assertEquals("auto_api" to "vkcalls", after["vk_hash_mode_3"] to after["vk_auth_mode_3"])
        assertEquals("auto_js" to "auto_js", after["vk_hash_mode_4"] to after["vk_auth_mode_4"])
        assertEquals("manual" to "vkcalls", after["vk_hash_mode_5"] to after["vk_auth_mode_5"])
        assertEquals(setOf("vk_auth_mode_5", "store_schema_version"), changedKeys(before, after))
    }

    @Test
    fun `«Капча» stores its choice with the path a run takes, and «WBV» keeps its own`() {
        val prefs = load("""{"strings": {"captcha_wbv_solve_method_3": "manual"}, "ints": {"store_schema_version": 14}}""")
        fun held(profile: Int) = listOf("captcha_mode", "captcha_solve_method", "captcha_wbv_solve_method")
            .map { prefs[stringPreferencesKey("${it}_$profile")] }
        // «WBV» runs with its «Путь обхода»; «Авто» and «RJS» solve by themselves, and the path stays the profile's
        SettingsStore.captchaChoiceKeys(prefs, 3, CaptchaChoice.Wbv)
        assertEquals(listOf("wv", "manual", "manual"), held(3))
        SettingsStore.captchaChoiceKeys(prefs, 3, CaptchaChoice.Rjs)
        assertEquals(listOf("rjs", "auto", "manual"), held(3))
        SettingsStore.captchaChoiceKeys(prefs, 3, CaptchaChoice.Auto)
        assertEquals(listOf("auto", "auto", "manual"), held(3))
        SettingsStore.captchaChoiceKeys(prefs, 3, CaptchaChoice.Wbv)
        assertEquals(listOf("wv", "manual", "manual"), held(3))
        // a profile that never set a path: «WBV» by the browser itself
        SettingsStore.captchaChoiceKeys(prefs, 5, CaptchaChoice.Wbv)
        assertEquals(listOf("wv", "auto", null), held(5))
        assertEquals(listOf(null, null, null), held(4))
    }

    /** A store at step 12: the profiles' own tokens as given, and the list of accounts the phone holds. */
    private fun atStep12(strings: String, ints: String = "", list: String? = null) = load(
        """{"strings": {$strings}, "ints": {"store_schema_version": 12${if (ints.isEmpty()) "" else ", $ints"}}}""",
    ).also { prefs -> list?.let { prefs[stringPreferencesKey("vk_accounts_v1")] = it } }

    private val twoAccounts = VkAccounts.put(VkAccounts.put("", "12345", "c-a", 0L), "777", "c-b", 0L)

    @Test
    fun `step 13 makes the connection's account the phone's, and every profile's own token goes`() {
        // the connection (profile 4) is on 777; profile 0 on 12345, profile 9 on 777 too
        val prefs = atStep12(
            """"vk_access_token_encrypted": "c-a", "vk_access_token_user_id": "12345",
               "vk_access_token_encrypted_4": "c-b-older", "vk_access_token_user_id_4": "777",
               "vk_access_token_encrypted_9": "c-b", "vk_access_token_user_id_9": "777", "peer_9": "192.0.2.9"""",
            ints = """"connection_profile": 4, "active_profile": 0""", list = twoAccounts,
        )
        val before = asMap(prefs)
        SettingsStore.migrateStore(prefs)
        val after = asMap(prefs)
        assertEquals(
            setOf(
                "vk_access_token_encrypted", "vk_access_token_user_id", "vk_access_token_encrypted_4", "vk_access_token_user_id_4",
                "vk_access_token_encrypted_9", "vk_access_token_user_id_9", "vk_account_selected", "store_schema_version",
            ),
            changedKeys(before, after),
        )
        assertEquals("777", after["vk_account_selected"])
        assertEquals("777", SettingsStore.selectedVkAccount(prefs))
        // the list's own token of the account, the newer sign-in, is the one kept
        assertEquals("c-b", VkAccounts.token(after["vk_accounts_v1"] as String, "777") { it })
        assertEquals(SettingsStore.STORE_SCHEMA, after["store_schema_version"])
        assertEquals("nothing else of a profile changes", "192.0.2.9", after["peer_9"])
    }

    @Test
    fun `step 13 puts a token no list entry names into the list - one pasted with no id, an account taken off the list`() {
        // the connection (profile 0) holds a token pasted bare; profile 3 an account the list no longer names; profile 5
        // a token from before tokens were encrypted
        val prefs = atStep12(
            """"vk_access_token_encrypted": "c-bare",
               "vk_access_token_encrypted_3": "c-gone", "vk_access_token_user_id_3": "555",
               "vk_access_token_5": "plain-old", "vk_access_token_user_id_5": "888"""",
            list = twoAccounts,
        )
        SettingsStore.migrateStore(prefs)
        val after = asMap(prefs)
        val list = after["vk_accounts_v1"] as String
        val bare = VkAccounts.tokenKey("c-bare")
        assertEquals(setOf("12345", "777", "555", "888", bare), VkAccounts.ids(list).toSet())
        assertEquals("the connection's is the phone's", bare, after["vk_account_selected"])
        assertEquals("c-bare", VkAccounts.token(list, bare) { it })
        assertEquals("c-gone", VkAccounts.token(list, "555") { it })
        assertEquals("read as it was stored, with no key to read it by", "plain-old", VkAccounts.token(list, "888") { null })
        assertTrue(after.keys.none { it.startsWith("vk_access_token") })
    }

    @Test
    fun `step 13 on a store with no list keeps both tokens two profiles hold of one account, the connection's under its id`() {
        // 2.5.3 kept no list: each profile signed in by itself. Which of two tokens of one account is the newer the
        // step cannot know, so neither leaves the phone (the review's F2). And an id that is no VK id names nothing
        fun stores(connection: Int) = atStep12(
            """"vk_access_token_encrypted": "c-first", "vk_access_token_user_id": "42",
               "vk_access_token_encrypted_2": "c-second", "vk_access_token_user_id_2": "42",
               "vk_access_token_encrypted_5": "c-odd", "vk_access_token_user_id_5": "not-an-id"""",
            ints = """"connection_profile": $connection""",
        ).also(SettingsStore::migrateStore)
        val first = asMap(stores(connection = 0))
        val list = first["vk_accounts_v1"] as String
        assertEquals(setOf("42", VkAccounts.tokenKey("c-second"), VkAccounts.tokenKey("c-odd")), VkAccounts.ids(list).toSet())
        assertEquals("c-first", VkAccounts.token(list, "42") { it })
        assertEquals("c-second", VkAccounts.token(list, VkAccounts.tokenKey("c-second")) { it })
        assertEquals("c-odd", VkAccounts.token(list, VkAccounts.tokenKey("c-odd")) { it })
        assertEquals("42", first["vk_account_selected"])

        // the connection's profile first: its token is the one under the id, and the selected one
        val second = asMap(stores(connection = 2))
        assertEquals("c-second", VkAccounts.token(second["vk_accounts_v1"] as String, "42") { it })
        assertEquals("c-first", VkAccounts.token(second["vk_accounts_v1"] as String, VkAccounts.tokenKey("c-first")) { it })
        assertEquals("42", second["vk_account_selected"])

        // a profile on the odd token as the connection: its own key is the selected one
        assertEquals(VkAccounts.tokenKey("c-odd"), asMap(stores(connection = 5))["vk_account_selected"])
    }

    @Test
    fun `step 13 with no account on the connection selects the one the list took last`() {
        // one account on the phone, used by no profile (the connection goes by hashes): it is the phone's
        val listed = atStep12(""""peer": "192.0.2.1"""", list = VkAccounts.put("", "12345", "c-a", 0L))
        SettingsStore.migrateStore(listed)
        assertEquals("12345", asMap(listed)["vk_account_selected"])
        assertEquals(VkAccounts.put("", "12345", "c-a", 0L), asMap(listed)["vk_accounts_v1"])

        // another profile's account, which no list names: put into the list, and so the one it took last
        val other = atStep12(""""peer": "192.0.2.1", "vk_access_token_encrypted_7": "c-x", "vk_access_token_user_id_7": "42"""")
        SettingsStore.migrateStore(other)
        assertEquals("42", asMap(other)["vk_account_selected"])
        assertEquals(listOf("42"), VkAccounts.ids(asMap(other)["vk_accounts_v1"] as String))

        // one of the list's, whichever the list names last
        val two = atStep12(""""peer": "192.0.2.1"""", list = twoAccounts)
        SettingsStore.migrateStore(two)
        assertEquals(VkAccounts.last(twoAccounts), asMap(two)["vk_account_selected"])
    }

    @Test
    fun `step 13 on a phone with no VK account writes nothing of one, and runs once`() {
        val none = atStep12(""""peer": "192.0.2.1"""")
        val before = asMap(none)
        SettingsStore.migrateStore(none)
        assertEquals(setOf("store_schema_version"), changedKeys(before, asMap(none)))

        // a store past the step: a profile key of that name is nobody's, and the phone's account stays as picked
        val past = load("""{"strings": {"vk_access_token_encrypted_4": "c-b", "vk_access_token_user_id_4": "777"},
                            "ints": {"store_schema_version": 13, "connection_profile": 4}}""")
        past[stringPreferencesKey("vk_accounts_v1")] = twoAccounts
        past[stringPreferencesKey("vk_account_selected")] = "12345"
        val pastBefore = asMap(past)
        SettingsStore.migrateStore(past)
        // only the later steps' own mark moves (step 14 finds no profile on «Капча» here)
        assertEquals(setOf("store_schema_version"), changedKeys(pastBefore, asMap(past)))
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

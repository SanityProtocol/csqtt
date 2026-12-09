package com.csqtt.client

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith

/**
 * B5b1: a store file as 2.5.3 wrote it, through the real serializer, is migrated before the first read of a DataStore
 * that carries the store's migrations (an install of the release 2.5.3 cannot be seeded without root).
 */
@RunWith(AndroidJUnit4::class)
class UpgradeFrom253Test {
    private val hashA = "A".repeat(20)
    private val hashC = "C".repeat(20)

    @Test
    fun theFirstReadSeesTheMigratedStore() = runBlocking {
        val dir = InstrumentationRegistry.getInstrumentation().targetContext.cacheDir
        val file = File(dir, "upgrade-253-${System.nanoTime()}.preferences_pb")
        try {
            val oldScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
            val old = PreferenceDataStoreFactory.create(scope = oldScope) { file }
            old.edit { prefs ->
                prefs[stringPreferencesKey("peer")] = "203.0.113.5"
                prefs[intPreferencesKey("server_peer_port")] = 46100
                prefs[stringPreferencesKey("deploy_ip")] = "203.0.113.5"
                prefs[stringPreferencesKey("deploy_ip_7")] = "203.0.113.7"
                // the server's own data, the slot's in 2.5.3: the panel's sign-in and path, the main password
                prefs[stringPreferencesKey("deploy_web_login")] = "admin"
                prefs[stringPreferencesKey("deploy_web_password_encrypted")] = "cipher-web"
                prefs[stringPreferencesKey("deploy_main_password_encrypted")] = "cipher-main"
                prefs[stringPreferencesKey("deploy_secret_path_uuid")] = "0f0e-uuid"
                prefs[intPreferencesKey("workers_per_hash")] = 18
                prefs[stringPreferencesKey("vk_hash_mode")] = "auto"
                prefs[stringPreferencesKey("ui_design")] = "v2"
                prefs[booleanPreferencesKey("default_role_decided")] = true
                prefs[booleanPreferencesKey("csqtt_link_mode_3")] = true
                prefs[stringPreferencesKey("csqtt_link_3")] =
                    "csqtt://connect?v=2&host=198.51.100.9&peer=46000&password=p&hashes=$hashA"
                prefs[stringPreferencesKey("vk_hashes_3")] = "$hashA,$hashC"
                // a 2.5.3 subscription slot in owner mode, holding the node's hashes as its own (B5c1, M-170)
                prefs[stringPreferencesKey("peer_8")] = "192.0.2.80"
                prefs[stringPreferencesKey("subscription_url_8")] = "https://sub.example.invalid/s"
                prefs[stringPreferencesKey("connection_password_local_8")] = "subpw"
                prefs[stringPreferencesKey("vk_hashes_8")] = hashA
                // «Экономия батареи», the battery prompt's flag and the intro's flag (P3 B0s takes them out)
                prefs[stringPreferencesKey("battery_saver_mode")] = "level"
                prefs[intPreferencesKey("battery_saver_percent")] = 30
                prefs[booleanPreferencesKey("battery_optimization_prompt_handled")] = true
                prefs[booleanPreferencesKey("permission_intro_shown")] = true
            }
            oldScope.coroutineContext[kotlinx.coroutines.Job]!!.cancelAndJoin()

            val newScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
            val upgraded = PreferenceDataStoreFactory.create(
                migrations = listOf(SettingsStore.storeMigrations(InstrumentationRegistry.getInstrumentation().targetContext)),
                scope = newScope,
            ) { file }
            val prefs = upgraded.data.first()
            newScope.coroutineContext[kotlinx.coroutines.Job]!!.cancelAndJoin()

            assertNull(prefs[stringPreferencesKey("ui_design")])
            assertEquals(10, prefs[intPreferencesKey("workers_per_hash")])
            assertEquals(CsqttConstants.VkAutoHash.MODE_AUTO_API, prefs[stringPreferencesKey("vk_hash_mode")])
            assertEquals(46100, prefs[intPreferencesKey("server_peer_port")])
            assertNull(prefs[booleanPreferencesKey("csqtt_link_mode")])
            assertEquals(hashC, prefs[stringPreferencesKey("vk_hashes_3")])
            assertEquals(SettingsStore.STORE_SCHEMA, prefs[intPreferencesKey("store_schema_version")])
            // B5b2: each slot's deploy data is a VPS record its profile links, a VPS-only slot too
            assertEquals(0, prefs[intPreferencesKey("vps_ref")])
            // B5c1: the subscription slot is the participant link it came from; the owner's hash is no longer its own
            assertEquals(true, prefs[booleanPreferencesKey("csqtt_link_mode_8")])
            assertNull(prefs[stringPreferencesKey("vk_hashes_8")])
            val subscriptionLink = com.csqtt.client.ui.legacy.utils.parseCsqttLink(prefs[stringPreferencesKey("csqtt_link_8")]!!)!!
            assertEquals(listOf(hashA), subscriptionLink.hashes)
            assertEquals("subpw", subscriptionLink.password)
            assertEquals(7, prefs[intPreferencesKey("vps_ref_7")])
            assertNull(prefs[intPreferencesKey("vps_ref_3")])
            // card p3-server-data (step 15): the server's own data is the profile's, the record keeps the SSH address
            assertEquals("203.0.113.5", prefs[stringPreferencesKey("deploy_ip")])
            assertEquals("203.0.113.5", prefs[stringPreferencesKey("server_panel_host")])
            assertEquals("203.0.113.7", prefs[stringPreferencesKey("server_panel_host_7")])
            assertEquals("admin", prefs[stringPreferencesKey("server_web_login")])
            assertEquals("cipher-web", prefs[stringPreferencesKey("server_web_password_encrypted")])
            assertEquals("cipher-main", prefs[stringPreferencesKey("server_main_password_encrypted")])
            assertEquals("0f0e-uuid", prefs[stringPreferencesKey("server_secret_path_uuid")])
            for (gone in listOf("deploy_web_login", "deploy_web_password_encrypted", "deploy_main_password_encrypted", "deploy_secret_path_uuid")) {
                assertNull(gone, prefs[stringPreferencesKey(gone)])
            }
            assertEquals(
                ServerPanel(0, "203.0.113.5", CsqttConstants.Network.DEFAULT_SERVER_WEB_PORT, "0f0e-uuid", "web-pass"),
                SettingsStore.serverPanelOf(prefs, 0) { "web-pass" },
            )
            // the role and the tab switches are gone (the roles batch, P3 B0): «Сервер» follows what the store holds
            assertNull(prefs[booleanPreferencesKey("ui_owner_mode")])
            assertNull(prefs[booleanPreferencesKey("show_deploy_tab")])
            assertNull(prefs[booleanPreferencesKey("show_logs_tab")])
            // P3 B0s (§1.9): «Экономия батареи», the battery prompt's flag and the intro's flag are gone
            assertNull(prefs[stringPreferencesKey("battery_saver_mode")])
            assertNull(prefs[intPreferencesKey("battery_saver_percent")])
            assertNull(prefs[booleanPreferencesKey("battery_optimization_prompt_handled")])
            assertNull(prefs[booleanPreferencesKey("permission_intro_shown")])
            assertEquals(true, SettingsStore.userHasServer(prefs))
        } finally {
            file.delete()
        }
    }
}

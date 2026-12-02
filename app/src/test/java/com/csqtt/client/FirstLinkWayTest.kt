package com.csqtt.client

import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.stringPreferencesKey
import com.csqtt.client.Store253Snapshots.load
import com.csqtt.client.ui.legacy.utils.formatCsqttLink
import com.csqtt.client.ui.legacy.utils.parseCsqttLink
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Card p3-vk-access, the review's F2: a way to VK picked while a profile held no link — on the empty form of «Ввести
 * сервер вручную» — is not the way of the link the profile then takes. A link that brings its owner's hashes starts
 * by them, as it did before the field was on every profile; a link's profile that takes a new link keeps its way.
 */
class FirstLinkWayTest {
    private val owners = formatCsqttLink("home.example.net", 46000, "pw", listOf("o".repeat(20)), "")
    private val bare = formatCsqttLink("home.example.net", 46000, "pw", emptyList(), "")

    /** Profile 3, open and empty, with [hash] and [auth] picked on its own-server form (null: a key it never held). */
    private fun empty(hash: String?, auth: String?): MutablePreferences {
        val keys = listOfNotNull(hash?.let { "\"vk_hash_mode_3\": \"$it\"" }, auth?.let { "\"vk_auth_mode_3\": \"$it\"" })
        return load(
            """{"strings": {${keys.joinToString()}}, "ints": {"active_profile": 3, "store_schema_version": 12},
                "booleans": {"default_role_decided": true}}""",
        )
    }

    private fun way(prefs: MutablePreferences, profile: Int = 3) =
        prefs[stringPreferencesKey("vk_hash_mode_$profile")] to prefs[stringPreferencesKey("vk_auth_mode_$profile")]

    /** «Подключиться по ссылке» on the empty form, then the link pasted into its field. */
    private fun taken(prefs: MutablePreferences, link: String): MutablePreferences = prefs.also {
        assertTrue(SettingsStore.switchEmptyProfileModeKeys(it, 3, linkMode = true))
        assertEquals(3, SettingsStore.importLinkKeys(it, link, target = 3))
    }

    @Test
    fun `an account's way picked on the empty form gives place to the hashes of the link taken there`() {
        assertEquals("manual" to "vkcalls", way(taken(empty("auto_api", "vkcalls"), owners)))
        assertEquals("manual" to "vkcalls", way(taken(empty("auto_js", "auto_js"), owners)))
        // the profile then starts: the check that refused it for an account passes it on the link's hashes
        val prefs = taken(empty("auto_api", "vkcalls"), owners)
        val calls = SourceCalls.ofLink(
            parseCsqttLink(owners)!!.hashes, linkToken = false, received = emptyList(), removed = emptySet(), own = "", results = emptyMap(),
        )
        assertTrue(calls.ready(VkAccess.of(way(prefs).first, way(prefs).second), storedToken = false))
    }

    @Test
    fun `the creds of the way «Капча» that is gone are «По хешам»'s, and a profile that picked nothing holds no key after`() {
        assertEquals("manual" to "vkcalls", way(taken(empty("manual", "legacy"), owners)))
        assertEquals(null to null, way(taken(empty(null, null), owners)))
    }

    @Test
    fun `a link with neither hashes nor a token needs the account, so the way picked stays`() {
        assertEquals("auto_api" to "vkcalls", way(taken(empty("auto_api", "vkcalls"), bare)))
    }

    @Test
    fun `a link's profile that takes a new link keeps the way picked on it`() {
        val prefs = taken(empty(null, null), owners)
        prefs[stringPreferencesKey("vk_hash_mode_3")] = "auto_api"
        prefs[stringPreferencesKey("vk_auth_mode_3")] = "vkcalls"
        val other = formatCsqttLink("other.example.net", 46000, "pw", listOf("n".repeat(20)), "")
        assertEquals(3, SettingsStore.importLinkKeys(prefs, other, target = 3))
        assertEquals("auto_api" to "vkcalls", way(prefs))
    }

    @Test
    fun `an own server's profile that becomes its link's starts by the link's hashes`() {
        // «Обновить «…»»: the profile already on this server is the user's own one, on «Через API»
        val prefs = load(
            """{"strings": {"peer_3": "home.example.net", "vk_hash_mode_3": "auto_api", "vk_auth_mode_3": "vkcalls"},
                "ints": {"active_profile": 3, "store_schema_version": 12}, "booleans": {"default_role_decided": true}}""",
        )
        assertEquals(3, SettingsStore.importLinkKeys(prefs, owners, target = 3))
        assertEquals("manual" to "vkcalls", way(prefs))
    }
}

package com.csqtt.client

import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.stringPreferencesKey
import com.csqtt.client.Store253Snapshots.load
import com.csqtt.client.ui.legacy.utils.formatCsqttLink
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Card p3-vk-account-entry (plan VK-ACCOUNT-ENTRY §3.1, §4a.4, §4a.5): the way of «Звонки VK» is WRITTEN when a profile
 * is made — «Свой звонок» by default; from a link, a subscription's node or a server's read-back, the way its `calls`
 * names — and a later link or refresh keeps the stored way.
 */
class ProfileWayTest {
    private val hash = "o".repeat(20)
    private val own = formatCsqttLink("home.example.net", 46000, "pw", listOf(hash))
    private val byHashes = formatCsqttLink("home.example.net", 46000, "pw", listOf(hash), calls = "hashes")
    private val other = formatCsqttLink("other.example.net", 46001, "pw2", listOf(hash))

    private val around = "auto_js" to "auto_js"
    private val hashes = "manual" to "account"

    private fun way(prefs: MutablePreferences, profile: Int) =
        prefs[stringPreferencesKey(SettingsStore.slotKeyName("vk_hash_mode", profile))] to
            prefs[stringPreferencesKey(SettingsStore.slotKeyName("vk_auth_mode", profile))]

    private fun empty(): MutablePreferences = load(
        """{"ints": {"active_profile": 3, "store_schema_version": 16}, "booleans": {"default_role_decided": true}}""",
    )

    @Test
    fun `a profile made by hand starts on its own call`() {
        val prefs = empty()
        val added = SettingsStore.addProfileKeys(prefs, linkMode = false)!!
        assertEquals(around, way(prefs, added))
        assertEquals(VkAccess.Around, VkAccess.of(way(prefs, added).first, way(prefs, added).second))
        // «Вручную» on the open, empty profile makes it there
        val open = empty()
        assertEquals(3, SettingsStore.manualProfileKeys(open))
        assertEquals(around, way(open, 3))
    }

    @Test
    fun `a profile made from a link takes the link's calls, none being its own call`() {
        for ((link, want) in listOf(own to around, byHashes to hashes)) {
            // a new profile
            val prefs = empty()
            val made = SettingsStore.importLinkKeys(prefs, link, target = null)!!
            assertEquals(link, want, way(prefs, made))
            // the open, empty profile the link is taken into
            val open = empty()
            assertTrue(SettingsStore.switchEmptyProfileModeKeys(open, 3, linkMode = true))
            assertEquals(3, SettingsStore.importLinkKeys(open, link, target = 3))
            assertEquals(link, want, way(open, 3))
        }
    }

    @Test
    fun `a later link on a profile keeps the way it holds`() {
        val prefs = empty()
        val made = SettingsStore.importLinkKeys(prefs, byHashes, target = null)!!
        SettingsStore.writeWayKeys(prefs, made, VkAccess.Around)
        // the user's pick stands when the server's link is pasted over it, «По хешам» or not
        assertEquals(made, SettingsStore.importLinkKeys(prefs, byHashes, target = made))
        assertEquals(around, way(prefs, made))
        SettingsStore.writeWayKeys(prefs, made, VkAccess.Hashes)
        assertEquals(made, SettingsStore.importLinkKeys(prefs, other, target = made))
        assertEquals(hashes, way(prefs, made))
    }

    @Test
    fun `a subscription's new node takes its link's calls, and a refresh keeps the stored way`() {
        val prefs = empty()
        SettingsStore.writeSubscriptionNode(prefs, SubscriptionProfileWrite(5, byHashes, null, "Node", "Sub", "https://sub.example/x", null))
        assertEquals(hashes, way(prefs, 5))
        SettingsStore.writeWayKeys(prefs, 5, VkAccess.Around)
        SettingsStore.writeSubscriptionNode(prefs, SubscriptionProfileWrite(5, byHashes, null, "Node", "Sub", "https://sub.example/x", null))
        assertEquals(around, way(prefs, 5))
        SettingsStore.writeSubscriptionNode(prefs, SubscriptionProfileWrite(6, own, null, "Node 2", "Sub", "https://sub.example/x", null))
        assertEquals(around, way(prefs, 6))
    }

    @Test
    fun `a link's calls reads the hashes way and the server's, anything else is the own call`() {
        assertEquals(VkAccess.Hashes, VkAccess.ofCalls("hashes"))
        assertEquals(VkAccess.Server, VkAccess.ofCalls("server"))
        for (calls in listOf(null, "", "own", "SERVER", "HASHES")) assertEquals("$calls", VkAccess.Around, VkAccess.ofCalls(calls))
    }
}

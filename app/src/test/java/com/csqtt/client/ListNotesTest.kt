package com.csqtt.client

import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.mutablePreferencesOf
import androidx.datastore.preferences.core.stringPreferencesKey
import com.csqtt.client.Store253Snapshots.load
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Card p3-list-notes (the operator's notes on the lists, 2026-11-28 and 29): a deletion's message has «Вернуть», which
 * writes back whole what went — a profile, a subscription, a VK account; a refused action is told from one that was
 * taken; a subscription has its own eye; a row added while the list is open is marked.
 */
class ListNotesTest {
    private val url = "https://sub.example.net/c/1"
    private val archive = stringPreferencesKey("vk_accounts_v1")

    private fun link(host: String) = "csqtt://connect?v=2&host=$host&peer=46000&password=pw&hashes=${"E".repeat(20)}"
    private fun node(profile: Int, name: String) = SubscriptionProfileWrite(
        profile, "csqtt://connect?v=2&host=$name.example.net&peer=56000&password=pw", 20, name, "Мой VPN", url, "uuid-$name",
    )
    private fun enc(value: String) = "enc($value)"
    private fun dec(value: String?) = value?.removePrefix("enc(")?.removeSuffix(")")

    /** The owner's profile 0 with its server record; link profiles «Дом» in 1 and «Офис» in 2; two nodes in 5 and 6. */
    private fun store(): MutablePreferences = load(Store253Snapshots.owner).also { prefs ->
        SettingsStore.importLinkKeys(prefs, link("198.51.100.77"), target = null, name = "Дом")
        SettingsStore.importLinkKeys(prefs, link("198.51.100.78"), target = null, name = "Офис")
        SettingsStore.writeSubscriptionNode(prefs, node(5, "msk-1"), now = 1L)
        SettingsStore.writeSubscriptionNode(prefs, node(6, "ams-1"), now = 1L)
    }

    /** Every key and value, but the epoch: a deletion and its way back each move it on. */
    private fun MutablePreferences.held() = asMap().filterKeys { it.name != "profile_records_epoch" }

    @Test fun `a deleted profile comes back whole - its keys, its pin, its place, the connection`() {
        val prefs = store()
        SettingsStore.pickProfileKeys(prefs, 1)
        prefs[booleanPreferencesKey("profile_pinned_1")] = true
        prefs[stringPreferencesKey("profile_order")] = "2,1,0"
        val before = HashMap(prefs.held())
        val epoch = SettingsStore.epochOf(prefs)

        val removed = SettingsStore.removing(prefs) { SettingsStore.deleteProfileWithLoneVps(it, 1) }
        assertNull(prefs[stringPreferencesKey("csqtt_link_1")])
        assertEquals("2,0", prefs[stringPreferencesKey("profile_order")])
        assertEquals("2 stood before it", 2, SettingsStore.connectionOf(prefs))

        assertTrue(SettingsStore.restoreRemovedKeys(prefs, removed))
        assertEquals(before, prefs.held())
        assertEquals(1, SettingsStore.connectionOf(prefs))
        assertEquals("the profiles changed twice: a form drawn in between is nobody's", epoch + 2, SettingsStore.epochOf(prefs))
    }

    @Test fun `the server record that went with a profile comes back with it`() {
        val prefs = store()
        // the owner's profile links its server's record, as a store of this build holds it
        prefs[intPreferencesKey("vps_ref")] = 0
        assertTrue(SettingsStore.isOnlyLinkToVps(prefs, 0))
        val before = HashMap(prefs.held())
        val removed = SettingsStore.removing(prefs) { SettingsStore.deleteProfileWithLoneVps(it, 0) }
        assertNull(prefs[stringPreferencesKey("deploy_ip")])
        assertNull(prefs[stringPreferencesKey("peer")])
        assertTrue(SettingsStore.restoreRemovedKeys(prefs, removed))
        assertEquals(before, prefs.held())
        assertEquals("203.0.113.5", prefs[stringPreferencesKey("deploy_ip")])
    }

    @Test fun `a deleted subscription comes back whole - its nodes and what was known of it`() {
        val prefs = store()
        SettingsStore.pickProfileKeys(prefs, 6)
        prefs[stringPreferencesKey("subscription_meta_v1")] = """{"$url": {"url": "$url", "title": "Мой VPN", "autoUpdateMinutes": 60}}"""
        SettingsStore.setProfileHiddenKeys(prefs, 5, hidden = true)
        val before = HashMap(prefs.held())

        val removed = SettingsStore.removing(prefs) { SettingsStore.clearSubscriptionKeys(it, url) }
        assertEquals(listOf(0, 1, 2), SettingsStore.profileEntries(prefs).map { it.index })
        assertFalse(prefs[stringPreferencesKey("subscription_meta_v1")].orEmpty().contains("sub.example.net"))
        assertEquals("the row before its nodes", 2, SettingsStore.connectionOf(prefs))

        assertTrue(SettingsStore.restoreRemovedKeys(prefs, removed))
        assertEquals(before, prefs.held())
        assertEquals(6, SettingsStore.connectionOf(prefs))
    }

    @Test fun `a deleted VK account comes back to the list and to every profile that held it`() {
        val prefs = mutablePreferencesOf()
        prefs[archive] = VkAccounts.put(VkAccounts.put("", "12345", enc("token-a"), 0L), "777", enc("token-b"), 0L)
        SettingsStore.selectVkAccountKeys(prefs, 4, "777", ::enc, ::dec)
        SettingsStore.selectVkAccountKeys(prefs, 5, "777", ::enc, ::dec)
        SettingsStore.selectVkAccountKeys(prefs, 6, "12345", ::enc, ::dec)
        val before = HashMap(prefs.asMap())

        val removed = SettingsStore.removing(prefs) { SettingsStore.removeVkAccountKeys(it, "777", "", ::dec) }
        assertEquals(listOf("12345"), VkAccounts.ids(prefs[archive]!!))
        assertNull(prefs[stringPreferencesKey("vk_access_token_encrypted_4")])

        assertTrue(SettingsStore.restoreRemovedKeys(prefs, removed))
        assertEquals(before, prefs.asMap())
        assertEquals(enc("token-b"), prefs[stringPreferencesKey("vk_access_token_encrypted_5")])
    }

    @Test fun `what a deletion left has changed since - nothing is written back`() {
        // another profile took the slot
        val taken = store()
        val removed = SettingsStore.removing(taken) { SettingsStore.deleteProfileWithLoneVps(it, 1) }
        assertEquals(1, SettingsStore.importLinkKeys(taken, link("203.0.113.99"), target = null, name = "Новый"))
        val after = HashMap(taken.asMap())
        assertFalse(SettingsStore.restoreRemovedKeys(taken, removed))
        assertEquals("the new profile is as it was written", after, taken.asMap())

        // the order was moved since
        val moved = store()
        moved[stringPreferencesKey("profile_order")] = "2,1,0"
        val gone = SettingsStore.removing(moved) { SettingsStore.deleteProfileWithLoneVps(it, 1) }
        SettingsStore.moveProfileKeys(moved, listOf(0, 2))
        assertFalse(SettingsStore.restoreRemovedKeys(moved, gone))
        assertNull(moved[stringPreferencesKey("csqtt_link_1")])

        // another connection was picked since: the user's later choice is not written over
        val picked = store()
        SettingsStore.pickProfileKeys(picked, 1)
        val was = SettingsStore.removing(picked) { SettingsStore.deleteProfileWithLoneVps(it, 1) }
        SettingsStore.pickProfileKeys(picked, 2)
        assertFalse(SettingsStore.restoreRemovedKeys(picked, was))
        assertEquals(2, SettingsStore.connectionOf(picked))
    }

    @Test fun `a run's own record is not written back`() {
        // a run paused on Wi-Fi whose profile is deleted follows the connection from then on: «Вернуть» leaves that
        val prefs = store()
        prefs[intPreferencesKey("run_profile")] = 2
        val removed = SettingsStore.removing(prefs) { SettingsStore.deleteProfileWithLoneVps(it, 2) }
        assertNull(prefs[intPreferencesKey("run_profile")])
        assertTrue(SettingsStore.restoreRemovedKeys(prefs, removed))
        assertNull(prefs[intPreferencesKey("run_profile")])
        assertTrue(prefs[stringPreferencesKey("csqtt_link_2")]!!.contains("198.51.100.78"))
    }

    @Test fun `a deletion that changed nothing has nothing to write back`() {
        val prefs = store()
        val before = HashMap(prefs.asMap())
        val removed = SettingsStore.removing(prefs) { }
        assertTrue(removed.before.isEmpty())
        assertTrue(SettingsStore.restoreRemovedKeys(prefs, removed))
        assertEquals(before, prefs.asMap())
        assertTrue(SettingsStore.restoreRemovedKeys(prefs, Removed.NOTHING))
    }

    @Test fun `a subscription's own eye takes all its nodes off the main screen but the connection, and puts all on`() {
        val prefs = store()
        fun offMain() = SettingsStore.profileEntries(prefs).filter { it.hidden }.map { it.index }
        SettingsStore.setSubscriptionOnMainKeys(prefs, url, onMain = false)
        assertEquals(listOf(5, 6), offMain())
        SettingsStore.setSubscriptionOnMainKeys(prefs, url, onMain = true)
        assertEquals(emptyList<Int>(), offMain())
        // the connection is one of its nodes: it stays on the main screen
        SettingsStore.pickProfileKeys(prefs, 6)
        SettingsStore.setSubscriptionOnMainKeys(prefs, url, onMain = false)
        assertEquals(listOf(5), offMain())
        // the user's own profiles are not its to move
        SettingsStore.setProfileHiddenKeys(prefs, 1, hidden = true)
        SettingsStore.setSubscriptionOnMainKeys(prefs, url, onMain = true)
        assertEquals(listOf(1), offMain())
    }

    @Test fun `a delete is refused for the profile the tunnel is on, and while a server is installed`() {
        assertNull(deleteRefusal(runsOnIt = false, deploying = false))
        assertEquals(DeleteRefusal.Running, deleteRefusal(runsOnIt = true, deploying = false))
        assertEquals(DeleteRefusal.Deploying, deleteRefusal(runsOnIt = false, deploying = true))
        assertEquals("the tunnel's own profile is said first", DeleteRefusal.Running, deleteRefusal(runsOnIt = true, deploying = true))
    }

    @Test fun `the rows a list did not have at its last look are new, and none is new at its first`() {
        assertEquals(emptySet<Int>(), FreshRows.added(before = null, now = setOf(0, 1, 2)))
        assertEquals(setOf(3), FreshRows.added(before = setOf(0, 1, 2), now = setOf(0, 1, 2, 3)))
        assertEquals(setOf(3, 4), FreshRows.added(before = setOf(0), now = setOf(0, 3, 4)))
        assertEquals(emptySet<Int>(), FreshRows.added(before = setOf(0, 1, 2), now = setOf(0, 2)))
        assertEquals(emptySet<Int>(), FreshRows.added(before = setOf(0), now = setOf(0)))
        assertEquals(2_000L, FreshRows.MARK_MS)
    }

    @Test fun `the SRTP modes stand in the order auto tries them, in the list and under the question mark`() {
        // the operator, 2026-11-29: «the items in the dropdown and in the information popup … in the order they will be
        // attempted in auto». Both are drawn from this one list; the core's auto tries DTLS, then goes on with WRAP
        assertEquals(
            listOf(CsqttConstants.SrtpMode.AUTO, CsqttConstants.SrtpMode.DTLS, CsqttConstants.SrtpMode.WRAP),
            com.csqtt.client.ui.tunnel.SrtpChoices.map { it.mode },
        )
        assertEquals(
            listOf(R.string.info_srtp_auto, R.string.info_srtp_dtls, R.string.info_srtp_wrap),
            com.csqtt.client.ui.tunnel.SrtpChoices.map { it.info },
        )
        assertEquals(listOf(null, "DTLS-SRTP", "WRAP-SRTP"), com.csqtt.client.ui.tunnel.SrtpChoices.map { it.name })
    }

    @Test fun `the line under a participant's hashes says when the server sent them`() {
        assertEquals(R.string.tunnel_hashes_received_at, com.csqtt.client.ui.tunnel.receivedLine("12:40"))
        assertEquals(R.string.tunnel_hashes_received_on, com.csqtt.client.ui.tunnel.receivedLine("25.11 12:40"))
    }

    @Test fun `a new profile is on the main screen`() {
        val prefs = store()
        val added = SettingsStore.importLinkKeys(prefs, link("203.0.113.99"), target = null, name = "Новый")!!
        assertFalse(SettingsStore.profileEntries(prefs).first { it.index == added }.hidden)
        assertTrue(added in ProfileOrder.shown(SettingsStore.profileEntries(prefs), ProfileSort.Custom, emptyList()).map { it.index })
    }
}

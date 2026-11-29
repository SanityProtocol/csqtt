package com.csqtt.client

import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.mutablePreferencesOf
import androidx.datastore.preferences.core.stringPreferencesKey
import com.csqtt.client.Store253Snapshots.load
import com.csqtt.client.ui.tunnel.shownIsNotConnection
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Card p3-list-notes (the operator, 2026-11-29): the connection — the profile a start connects, the row the lists show as
 * chosen — is a thing of its own. A pick writes it; a look at another profile («Туннель»'s own list, «Открыть в
 * «Туннеле»», «Вручную») writes only what the screens show. «when changing connection in tunnel - don't reconnect me»,
 * and the next start still connects the one chosen on «Главная»: «looking never chooses».
 */
class ConnectionProfileTest {
    private val active = intPreferencesKey("active_profile")
    private val connection = intPreferencesKey("connection_profile")
    private val url = "https://sub.example.net/c/1"

    private fun link(host: String) = "csqtt://connect?v=2&host=$host&peer=46000&password=pw&hashes=${"E".repeat(20)}"
    private fun node(profile: Int, name: String) = SubscriptionProfileWrite(
        profile, "csqtt://connect?v=2&host=$name.example.net&peer=56000&password=pw", 20, name, "Мой VPN", url, "uuid-$name",
    )

    /** The owner's profile 0, open; link profiles «Дом» in 1 and «Офис» in 2. */
    private fun three(): MutablePreferences = load(Store253Snapshots.owner).also { prefs ->
        SettingsStore.importLinkKeys(prefs, link("198.51.100.77"), target = null, name = "Дом")
        SettingsStore.importLinkKeys(prefs, link("198.51.100.78"), target = null, name = "Офис")
    }

    /** The same, and two nodes of one subscription in 5 and 6. */
    private fun withNodes(): MutablePreferences = three().also { prefs ->
        SettingsStore.writeSubscriptionNode(prefs, node(5, "msk-1"), now = 1L)
        SettingsStore.writeSubscriptionNode(prefs, node(6, "ams-1"), now = 1L)
    }

    private fun reads(prefs: Preferences, scope: ProfileScope) = SettingsStore.selectedProfileOf(prefs, scope)

    @Test fun `a store from before the two were kept apart has the open profile as its connection`() {
        val prefs = load(Store253Snapshots.owner)
        assertNull(prefs[connection])
        assertEquals(0, SettingsStore.connectionOf(prefs))
        prefs[active] = 2
        assertEquals("an upgrade keeps what it had: the open one", 2, SettingsStore.connectionOf(prefs))
        assertEquals(0, SettingsStore.connectionOf(mutablePreferencesOf()))
    }

    @Test fun `a pick is the connection and what the screens show`() {
        val prefs = three()
        SettingsStore.pickProfileKeys(prefs, 2)
        assertEquals(2, prefs[connection])
        assertEquals(2, prefs[active])
        assertEquals(2, SettingsStore.connectionOf(prefs))
    }

    @Test fun `a look changes what the screens show and leaves the connection`() {
        val prefs = three()
        SettingsStore.lookProfileKeys(prefs, 1)
        assertEquals(1, prefs[active])
        assertEquals("written down at the first look, or the look would have moved it", 0, prefs[connection])
        assertEquals(0, SettingsStore.connectionOf(prefs))
        // a second look, and a look back at the connection itself
        SettingsStore.lookProfileKeys(prefs, 2)
        assertEquals(0, SettingsStore.connectionOf(prefs))
        SettingsStore.lookProfileKeys(prefs, 0)
        assertEquals(0, SettingsStore.connectionOf(prefs))
        assertEquals(0, prefs[active])
    }

    @Test fun `a look after a pick keeps the picked one`() {
        val prefs = three()
        SettingsStore.pickProfileKeys(prefs, 2)
        SettingsStore.lookProfileKeys(prefs, 1)
        assertEquals(2, SettingsStore.connectionOf(prefs))
        assertEquals(1, prefs[active])
    }

    @Test fun `a start reads the connection, the screens the profile looked at, a run with no record the connection`() {
        val prefs = three()
        SettingsStore.pickProfileKeys(prefs, 2)
        SettingsStore.lookProfileKeys(prefs, 1)
        assertEquals(2, reads(prefs, ProfileScope.Connection))
        assertEquals(1, reads(prefs, ProfileScope.Active))
        assertEquals("no run_profile: what a restart would run is the connection, not the profile looked at", 2, reads(prefs, ProfileScope.Run))
        prefs[intPreferencesKey("run_profile")] = 0
        assertEquals(0, reads(prefs, ProfileScope.Run))
    }

    @Test fun `the screens go back to the connection`() {
        val prefs = three()
        SettingsStore.lookProfileKeys(prefs, 1)
        SettingsStore.showConnectionKeys(prefs)
        assertEquals(0, prefs[active])
        assertEquals(0, SettingsStore.connectionOf(prefs))
        // and nothing is written where they show it already
        val untouched = load(Store253Snapshots.owner)
        SettingsStore.showConnectionKeys(untouched)
        assertNull(untouched[connection])
        assertEquals(0, untouched[active])
    }

    @Test fun `a profile added by hand is shown and not picked`() {
        val prefs = three()
        val added = SettingsStore.manualProfileKeys(prefs)!!
        assertEquals(3, added)
        assertEquals(added, prefs[active])
        assertEquals("«Вручную» only shows the new profile", 0, SettingsStore.connectionOf(prefs))
        assertTrue(added in SettingsStore.profileEntries(prefs).map { it.index })
    }

    @Test fun `a link imported as a new profile leaves both the connection and what the screens show`() {
        val prefs = three()
        SettingsStore.lookProfileKeys(prefs, 1)
        assertEquals(3, SettingsStore.importLinkKeys(prefs, link("198.51.100.79"), target = null, name = "Дача"))
        assertEquals(1, prefs[active])
        assertEquals(0, SettingsStore.connectionOf(prefs))
    }

    @Test fun `the profile looked at is deleted - the screens show the connection`() {
        val prefs = three()
        SettingsStore.lookProfileKeys(prefs, 2)
        SettingsStore.deleteProfileKeys(prefs, 2)
        assertEquals(0, prefs[active])
        assertEquals(0, SettingsStore.connectionOf(prefs))
    }

    @Test fun `the connection is deleted - the row before it on the main screen takes its place`() {
        val prefs = three()
        SettingsStore.pickProfileKeys(prefs, 1)
        SettingsStore.deleteProfileKeys(prefs, 1)
        assertEquals("0 stood before 1", 0, SettingsStore.connectionOf(prefs))
        assertEquals(0, prefs[active])
        // the last row: still the one before it
        val last = three()
        SettingsStore.pickProfileKeys(last, 2)
        SettingsStore.deleteProfileKeys(last, 2)
        assertEquals(1, SettingsStore.connectionOf(last))
    }

    @Test fun `the first row is the connection and is deleted - the row after it takes its place`() {
        val prefs = three()
        SettingsStore.deleteProfileKeys(prefs, 0)
        assertEquals(1, SettingsStore.connectionOf(prefs))
        assertEquals(1, prefs[connection])
        assertEquals(1, prefs[active])
    }

    @Test fun `the row before is counted in the order the main screen shows`() {
        // the user's own order: 2, 0, 1 — so 2 stands before 0
        val own = three()
        own[stringPreferencesKey("profile_order")] = "2,0,1"
        SettingsStore.deleteProfileKeys(own, 0)
        assertEquals(2, SettingsStore.connectionOf(own))
        // a pinned profile stands first: 2 pinned, so before 0 again
        val pinned = three()
        pinned[booleanPreferencesKey("profile_pinned_2")] = true
        SettingsStore.deleteProfileKeys(pinned, 0)
        assertEquals(2, SettingsStore.connectionOf(pinned))
        // by name: «Дом», «Офис», «Профиль 1» — «Офис» (2) stands before the owner's profile (0)
        val byName = three()
        byName[stringPreferencesKey("profile_sort")] = ProfileSort.Name.stored
        SettingsStore.deleteProfileKeys(byName, 0)
        assertEquals(2, SettingsStore.connectionOf(byName))
    }

    @Test fun `a profile off the main screen is passed over, and comes onto it only when nothing else is left there`() {
        val prefs = three()
        SettingsStore.pickProfileKeys(prefs, 2)
        assertTrue(SettingsStore.setProfileHiddenKeys(prefs, 1, hidden = true))
        SettingsStore.deleteProfileKeys(prefs, 2)
        assertEquals("1 is off the main screen: the row before 2 there is 0", 0, SettingsStore.connectionOf(prefs))
        assertEquals(true, prefs[booleanPreferencesKey("profile_hidden_1")])
        // nothing else on the main screen: the first profile of the lists, which comes onto it
        val alone = three()
        SettingsStore.setProfileHiddenKeys(alone, 1, hidden = true)
        SettingsStore.setProfileHiddenKeys(alone, 2, hidden = true)
        SettingsStore.deleteProfileKeys(alone, 0)
        assertEquals(1, SettingsStore.connectionOf(alone))
        assertNull("the connection is always on the main screen", alone[booleanPreferencesKey("profile_hidden_1")])
        assertEquals(true, alone[booleanPreferencesKey("profile_hidden_2")])
    }

    @Test fun `the connection is deleted while another profile is looked at - the screens stay on that one`() {
        val prefs = three()
        SettingsStore.pickProfileKeys(prefs, 1)
        SettingsStore.lookProfileKeys(prefs, 2)
        SettingsStore.deleteProfileKeys(prefs, 1)
        assertEquals(0, SettingsStore.connectionOf(prefs))
        assertEquals("the profile looked at is still there", 2, prefs[active])
    }

    @Test fun `the only profile is deleted - its emptied slot stays the connection`() {
        val single = load("""{"strings": {"csqtt_link": "${Store253Snapshots.participantLink}"}, "ints": {"active_profile": 0}, "booleans": {"csqtt_link_mode": true}}""")
        SettingsStore.deleteProfileKeys(single, 0)
        assertEquals(0, SettingsStore.connectionOf(single))
        assertEquals(0, single[active])
        assertEquals("still a participant's", true, single[booleanPreferencesKey("csqtt_link_mode")])
    }

    @Test fun `a subscription deleted with the connection among its nodes - a row that stays takes its place`() {
        val prefs = withNodes()
        SettingsStore.pickProfileKeys(prefs, 6)
        val nodes = setOf(5, 6)
        for (slot in nodes) SettingsStore.deleteProfileKeys(prefs, slot, gone = nodes)
        assertEquals("5 stood before 6 and goes with it: the row before them is 2", 2, SettingsStore.connectionOf(prefs))
        assertEquals(2, prefs[active])
        assertEquals(listOf(0, 1, 2), SettingsStore.profileEntries(prefs).map { it.index })
    }

    @Test fun `the heir of a deleted connection`() {
        assertEquals(2, ProfileOrder.heir(main = listOf(1, 2, 3), rest = emptyList(), connection = 3, gone = setOf(3)))
        assertEquals(2, ProfileOrder.heir(main = listOf(1, 2, 3), rest = emptyList(), connection = 1, gone = setOf(1)))
        assertEquals(1, ProfileOrder.heir(main = listOf(1, 2, 3), rest = emptyList(), connection = 3, gone = setOf(2, 3)))
        assertEquals(3, ProfileOrder.heir(main = listOf(1, 2, 3), rest = emptyList(), connection = 2, gone = setOf(1, 2)))
        assertEquals(9, ProfileOrder.heir(main = listOf(1), rest = listOf(9, 8), connection = 1, gone = setOf(1)))
        assertNull(ProfileOrder.heir(main = listOf(1), rest = emptyList(), connection = 1, gone = setOf(1)))
        // a connection the main screen does not list (it held nothing): the first row that stays
        assertEquals(1, ProfileOrder.heir(main = listOf(1, 2), rest = emptyList(), connection = 7, gone = setOf(7)))
    }

    @Test fun `the connection is never taken off the main screen, a profile looked at can be`() {
        val prefs = three()
        SettingsStore.pickProfileKeys(prefs, 1)
        SettingsStore.lookProfileKeys(prefs, 2)
        assertFalse(SettingsStore.setProfileHiddenKeys(prefs, 1, hidden = true))
        assertNull(prefs[booleanPreferencesKey("profile_hidden_1")])
        assertTrue("looking at a profile does not hold it on the main screen", SettingsStore.setProfileHiddenKeys(prefs, 2, hidden = true))
    }

    @Test fun `a pick brings a profile onto the main screen, a look does not`() {
        val prefs = three()
        SettingsStore.setProfileHiddenKeys(prefs, 1, hidden = true)
        SettingsStore.setProfileHiddenKeys(prefs, 2, hidden = true)
        SettingsStore.lookProfileKeys(prefs, 1)
        assertEquals(true, prefs[booleanPreferencesKey("profile_hidden_1")])
        SettingsStore.pickProfileKeys(prefs, 2)
        assertNull(prefs[booleanPreferencesKey("profile_hidden_2")])
    }

    @Test fun `the connection stays the connection when it holds nothing, and a slot that is none is not one`() {
        // its address cleared in its own form, then another profile looked at: still the connection, still listed
        val prefs = three()
        prefs.remove(stringPreferencesKey("peer"))
        prefs.remove(stringPreferencesKey("deploy_ip"))
        prefs.remove(intPreferencesKey("vps_ref"))
        SettingsStore.lookProfileKeys(prefs, 1)
        assertEquals(0, SettingsStore.connectionOf(prefs))
        assertTrue(0 in SettingsStore.profileEntries(prefs).map { it.index })
        // a number that is no slot
        val wild = three()
        wild[connection] = 99
        assertEquals(0, SettingsStore.connectionOf(wild))
    }

    @Test fun `the lists keep a connection that holds nothing while another profile is looked at`() {
        // a participant who has not pasted a link yet, and a second profile added and looked at
        val prefs = load("""{"booleans": {"csqtt_link_mode": true}, "ints": {"active_profile": 0}}""")
        val added = SettingsStore.addProfileKeys(prefs, linkMode = true)!!
        assertEquals(added, prefs[active])
        assertEquals(0, SettingsStore.connectionOf(prefs))
        assertEquals(listOf(0, added), SettingsStore.profileEntries(prefs).map { it.index })
        assertEquals(listOf(0, added), SettingsStore.profileList(prefs).map { it.first })
    }

    @Test fun `a full backup carries the connection`() {
        assertEquals(StoredKind.INT, SettingsStore.backupGlobalKeys["connection_profile"])
    }

    @Test fun `the list opened from the tunnel tab has no item that opens a profile there - a tap is that`() {
        val entry = ProfileEntry(index = 1, name = "Дом", kind = ProfileKind.Link)
        assertTrue(ProfileAction.OpenTunnel in ProfileMenu.items(entry))
        assertFalse(ProfileAction.OpenTunnel in ProfileMenu.items(entry, look = true))
        assertEquals(ProfileMenu.items(entry) - ProfileAction.OpenTunnel, ProfileMenu.items(entry, look = true))
    }

    @Test fun `the tunnel tab says which profile the connection is only while it shows another one`() {
        assertTrue(shownIsNotConnection(shown = 2, connection = 0))
        assertFalse(shownIsNotConnection(shown = 2, connection = 2))
        assertFalse("not before the store has said who the connection is", shownIsNotConnection(shown = 2, connection = null))
    }

    @Test fun `a new profile never takes the slot of a connection that holds nothing`() {
        // the connection holds nothing and is not in use; another profile is looked at (the review's F11)
        val prefs = load("""{"booleans": {"csqtt_link_mode": true}, "ints": {"active_profile": 0}}""")
        val first = SettingsStore.addProfileKeys(prefs, linkMode = true)!!
        SettingsStore.importLinkKeys(prefs, link("198.51.100.77"), target = first, name = "Дом")
        assertEquals(0, SettingsStore.connectionOf(prefs))
        assertEquals(first, prefs[active])
        // «Вручную»: a new profile, in a slot of its own — the connection's row does not turn into it
        val added = SettingsStore.manualProfileKeys(prefs)!!
        assertFalse("the connection's own slot", added == 0)
        assertEquals("a look never chooses", 0, SettingsStore.connectionOf(prefs))
        assertEquals(added, prefs[active])
        // a profile added for a link is found its slot the same way
        val other = load("""{"booleans": {"csqtt_link_mode": true}, "ints": {"active_profile": 0}}""")
        SettingsStore.lookProfileKeys(other, 1)
        assertFalse(0 == SettingsStore.addProfileKeys(other, linkMode = true))
    }

    @Test fun `the service reads the run's profile, a switch's pick, and with no pick the connection`() {
        assertEquals(ProfileScope.Run, ProfileSwitch.restoreScope(switching = false, target = null))
        assertEquals("a resume is the run's, whatever was picked", ProfileScope.Run, ProfileSwitch.restoreScope(switching = false, target = 3))
        assertEquals(ProfileScope.Fixed(3), ProfileSwitch.restoreScope(switching = true, target = 3))
        assertEquals(ProfileScope.Connection, ProfileSwitch.restoreScope(switching = true, target = null))
    }

    @Test fun `a pick from the form keeps a tunnel it would end`() {
        // «Выбрать» on «Туннель», the form not whole yet: the tunnel is kept, and the form shows what is missing
        assertTrue(ProfileSwitch.pickKeepsTunnel(movesTunnel = true, blocker = ConnectionStartBlocker.Hashes))
        assertFalse("nothing is missing: the pick moves the tunnel", ProfileSwitch.pickKeepsTunnel(movesTunnel = true, blocker = null))
        assertFalse("no tunnel to end: the start that follows says what is missing", ProfileSwitch.pickKeepsTunnel(movesTunnel = false, blocker = ConnectionStartBlocker.Hashes))
    }

    @Test fun `a new install's first subscription takes the connection's empty slot - its first node is the connection`() {
        // The connection of a new install is the first slot and holds nothing. A subscription's nodes take the lowest
        // slots no profile uses, that one first: the C connects the first node with nothing picked by hand, as a link
        // and «Вручную» fill the empty open profile. (The second round of this card left the connection's slot out, and
        // «Главная» said «Нужна ссылка csqtt://» after an import: the check's K1.)
        val prefs = load("""{"booleans": {"default_role_decided": true}}""")
        assertEquals(0, SettingsStore.connectionOf(prefs))
        val occupied = (0..31).filter { SettingsStore.profileInUse(prefs, it) }.toSet()
        val free = freeNodeSlots(occupied)
        assertEquals(listOf(0, 1, 2), free.take(3))
        for ((n, slot) in free.take(3).withIndex()) SettingsStore.writeSubscriptionNode(prefs, node(slot, "узел-$n"), now = 1L)
        val connection = SettingsStore.profileEntries(prefs).first { it.index == SettingsStore.connectionOf(prefs) }
        assertEquals(ProfileKind.Subscription, connection.kind)
        assertEquals("узел-0", connection.name)
        // a slot a profile uses is never one of them
        assertEquals(listOf(3, 4), freeNodeSlots((0..31).filter { SettingsStore.profileInUse(prefs, it) }.toSet()).take(2))
    }
}

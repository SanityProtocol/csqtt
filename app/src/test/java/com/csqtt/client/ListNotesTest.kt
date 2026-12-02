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

    /** A profile's deletion as the store makes it (deleteProfile): the slot it empties is watched whole. */
    private fun deleting(prefs: MutablePreferences, profile: Int) =
        SettingsStore.removing(prefs, setOf(profile)) { SettingsStore.deleteProfileKeys(it, profile) }

    /** Every key and value, but the epoch: a deletion and its way back each move it on. */
    private fun MutablePreferences.held() = asMap().filterKeys { it.name != "profile_records_epoch" }

    @Test fun `a deleted profile comes back whole - its keys, its pin, its place, the connection`() {
        val prefs = store()
        SettingsStore.pickProfileKeys(prefs, 1)
        prefs[booleanPreferencesKey("profile_pinned_1")] = true
        prefs[stringPreferencesKey("profile_order")] = "2,1,0"
        val before = HashMap(prefs.held())
        val epoch = SettingsStore.epochOf(prefs)

        val removed = deleting(prefs, 1)
        assertNull(prefs[stringPreferencesKey("csqtt_link_1")])
        assertEquals("2,0", prefs[stringPreferencesKey("profile_order")])
        assertEquals("1 stood first, pinned: the row after it takes its place", 2, SettingsStore.connectionOf(prefs))

        assertTrue(SettingsStore.restoreRemovedKeys(prefs, removed))
        assertEquals(before, prefs.held())
        assertEquals(1, SettingsStore.connectionOf(prefs))
        assertEquals("the profiles changed twice: a form drawn in between is nobody's", epoch + 2, SettingsStore.epochOf(prefs))
    }

    @Test fun `a deleted profile leaves its server record in place, and comes back linked to it`() {
        val prefs = store()
        // the owner's profile links its server's record, as a store of this build holds it
        prefs[intPreferencesKey("vps_ref")] = 0
        val before = HashMap(prefs.held())
        val removed = deleting(prefs, 0)
        // the record is «Сервер»'s to list and to delete (P3 B4a): the profile's deletion takes the link alone
        assertEquals(before[stringPreferencesKey("deploy_ip")], prefs[stringPreferencesKey("deploy_ip")])
        assertNull(prefs[intPreferencesKey("vps_ref")])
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

        val removed = SettingsStore.removing(prefs, SettingsStore.subscriptionSlots(prefs, url)) { SettingsStore.clearSubscriptionKeys(it, url) }
        assertEquals(listOf(0, 1, 2), SettingsStore.profileEntries(prefs).map { it.index })
        assertFalse(prefs[stringPreferencesKey("subscription_meta_v1")].orEmpty().contains("sub.example.net"))
        assertEquals("the row before its nodes", 2, SettingsStore.connectionOf(prefs))

        assertTrue(SettingsStore.restoreRemovedKeys(prefs, removed))
        assertEquals(before, prefs.held())
        assertEquals(6, SettingsStore.connectionOf(prefs))
    }

    @Test fun `a deleted VK account comes back to the list, selected again when it was`() {
        val prefs = mutablePreferencesOf()
        prefs[archive] = VkAccounts.put(VkAccounts.put("", "12345", enc("token-a"), 0L), "777", enc("token-b"), 0L)
        SettingsStore.selectVkAccountKeys(prefs, "777", ::dec)
        val before = HashMap(prefs.asMap())

        val removed = SettingsStore.removing(prefs, emptySet()) { SettingsStore.removeVkAccountKeys(it, "777", ::dec) }
        assertEquals(listOf("12345"), VkAccounts.ids(prefs[archive]!!))
        assertNull(SettingsStore.selectedVkAccount(prefs))

        assertTrue(SettingsStore.restoreRemovedKeys(prefs, removed))
        assertEquals(before, prefs.asMap())
        assertEquals("777", SettingsStore.selectedVkAccount(prefs))
    }

    @Test fun `an account picked since the deletion stays the phone's - the deleted one is not written back`() {
        val prefs = mutablePreferencesOf()
        prefs[archive] = VkAccounts.put(VkAccounts.put("", "12345", enc("token-a"), 0L), "777", enc("token-b"), 0L)
        SettingsStore.selectVkAccountKeys(prefs, "777", ::dec)
        val removed = SettingsStore.removing(prefs, emptySet()) { SettingsStore.removeVkAccountKeys(it, "777", ::dec) }
        SettingsStore.selectVkAccountKeys(prefs, "12345", ::dec)
        assertFalse(SettingsStore.restoreRemovedKeys(prefs, removed))
        assertEquals("12345", SettingsStore.selectedVkAccount(prefs))
    }

    @Test fun `what a deletion left has changed since - nothing is written back`() {
        // another profile took the slot
        val taken = store()
        val removed = deleting(taken, 1)
        assertEquals(1, SettingsStore.importLinkKeys(taken, link("203.0.113.99"), target = null, name = "Новый"))
        val after = HashMap(taken.asMap())
        assertFalse(SettingsStore.restoreRemovedKeys(taken, removed))
        assertEquals("the new profile is as it was written", after, taken.asMap())

        // the order was moved since
        val moved = store()
        moved[stringPreferencesKey("profile_order")] = "2,1,0"
        val gone = deleting(moved, 1)
        SettingsStore.moveProfileKeys(moved, listOf(0, 2))
        assertFalse(SettingsStore.restoreRemovedKeys(moved, gone))
        assertNull(moved[stringPreferencesKey("csqtt_link_1")])

        // another connection was picked since: the user's later choice is not written over
        val picked = store()
        SettingsStore.pickProfileKeys(picked, 1)
        val was = deleting(picked, 1)
        SettingsStore.pickProfileKeys(picked, 2)
        assertFalse(SettingsStore.restoreRemovedKeys(picked, was))
        assertEquals(2, SettingsStore.connectionOf(picked))
    }

    @Test fun `a slot filled since by a writer that moves no epoch is not written over`() {
        // a subscription's refresh puts a new node into the slot while the message stands (the review's T2)
        val prefs = store()
        val removed = deleting(prefs, 1)
        val epoch = SettingsStore.epochOf(prefs)
        SettingsStore.writeSubscriptionNode(prefs, node(1, "hel-1"), now = 2L)
        assertEquals("a refresh's node moves no epoch", epoch, SettingsStore.epochOf(prefs))
        val after = HashMap(prefs.asMap())
        assertFalse(SettingsStore.restoreRemovedKeys(prefs, removed))
        assertEquals(after, prefs.asMap())
    }

    @Test fun `what was written into the emptied slot since is seen, also a key the deletion did not touch`() {
        // the only profile, a link's: its emptied slot stays the connection in the mode it had, and «Вручную» turns that
        // mode — the profile would come back as an own server's with no address, its link out of sight (the review's F8)
        val prefs = load(Store253Snapshots.participant)
        val was = SettingsStore.profileEntries(prefs).single()
        assertEquals(ProfileKind.Link, was.kind)
        val removed = deleting(prefs, was.index)
        assertEquals(was.index, SettingsStore.manualProfileKeys(prefs))
        val after = HashMap(prefs.asMap())
        assertFalse(SettingsStore.restoreRemovedKeys(prefs, removed))
        assertEquals(after, prefs.asMap())
        // and a pin set on the emptied row
        val pinned = load(Store253Snapshots.participant)
        val gone = deleting(pinned, was.index)
        pinned[booleanPreferencesKey(SettingsStore.slotKeyName("profile_pinned", was.index))] = true
        assertFalse(SettingsStore.restoreRemovedKeys(pinned, gone))
    }

    @Test fun `in a store from before the connection was kept apart, the way back leaves no connection key behind`() {
        // no connection_profile yet: the deletion of the connection writes its heir down, and «Вернуть» takes that away
        // again (the review's T1 — every store from the build before is such a store)
        val prefs = load(Store253Snapshots.owner)
        SettingsStore.writeSubscriptionNode(prefs, node(5, "msk-1"), now = 1L)
        val connection = intPreferencesKey("connection_profile")
        assertNull(prefs[connection])
        val removed = deleting(prefs, 0)
        assertEquals(5, prefs[connection])
        assertTrue(SettingsStore.restoreRemovedKeys(prefs, removed))
        assertNull(prefs[connection])
        assertEquals(0, SettingsStore.connectionOf(prefs))
        assertEquals(0, prefs[intPreferencesKey("active_profile")])
    }

    @Test fun `a look at another profile since the deletion does not refuse the way back`() {
        // the profile «Туннель» showed is deleted, the screens show the connection; then another row is looked at
        val prefs = store()
        SettingsStore.lookProfileKeys(prefs, 2)
        val removed = deleting(prefs, 2)
        assertEquals(0, prefs[intPreferencesKey("active_profile")])
        SettingsStore.lookProfileKeys(prefs, 1)
        assertTrue(SettingsStore.restoreRemovedKeys(prefs, removed))
        assertTrue(prefs[stringPreferencesKey("csqtt_link_2")]!!.contains("198.51.100.78"))
        assertEquals("the screens stay on what is looked at now", 1, prefs[intPreferencesKey("active_profile")])
        assertEquals(0, SettingsStore.connectionOf(prefs))
        // with no look since, the screens go back to the profile they showed
        val still = store()
        SettingsStore.lookProfileKeys(still, 2)
        val gone = deleting(still, 2)
        assertTrue(SettingsStore.restoreRemovedKeys(still, gone))
        assertEquals(2, still[intPreferencesKey("active_profile")])
    }

    @Test fun `the connection a deletion took comes back with it, whatever is looked at since`() {
        // A store from before the connection was kept apart: the connection is the open profile, no key says so. It is
        // deleted, another row is looked at, «Вернуть»: the connection is the profile that came back — not the one
        // looked at, which taking the key away again would make it (the verify's N1)
        val connection = intPreferencesKey("connection_profile")
        val active = intPreferencesKey("active_profile")
        val prefs = load(Store253Snapshots.owner)
        SettingsStore.writeSubscriptionNode(prefs, node(5, "msk-1"), now = 1L)
        SettingsStore.writeSubscriptionNode(prefs, node(6, "ams-1"), now = 1L)
        assertNull(prefs[connection])
        val removed = deleting(prefs, 0)
        val other = if (SettingsStore.connectionOf(prefs) == 5) 6 else 5
        SettingsStore.lookProfileKeys(prefs, other)
        assertTrue(SettingsStore.restoreRemovedKeys(prefs, removed))
        assertEquals(0, SettingsStore.connectionOf(prefs))
        assertEquals("the screens stay on what is looked at", other, prefs[active])
        assertFalse("the connection is on the main screen", SettingsStore.profileEntries(prefs).first { it.index == 0 }.hidden)

        // the same with the key written, as any store is after its first pick or look
        val written = load(Store253Snapshots.owner)
        SettingsStore.writeSubscriptionNode(written, node(5, "msk-1"), now = 1L)
        SettingsStore.writeSubscriptionNode(written, node(6, "ams-1"), now = 1L)
        SettingsStore.pickProfileKeys(written, 0)
        val gone = deleting(written, 0)
        val elsewhere = if (SettingsStore.connectionOf(written) == 5) 6 else 5
        SettingsStore.lookProfileKeys(written, elsewhere)
        assertTrue(SettingsStore.restoreRemovedKeys(written, gone))
        assertEquals(0, SettingsStore.connectionOf(written))
        assertEquals(elsewhere, written[active])

        // A store that never wrote which profile is open either: the first one always was (the check's N1 — the
        // connection before the deletion was read from two keys, and both can be absent)
        val bare = load(Store253Snapshots.owner)
        bare.remove(active)
        SettingsStore.writeSubscriptionNode(bare, node(5, "msk-1"), now = 1L)
        SettingsStore.writeSubscriptionNode(bare, node(6, "ams-1"), now = 1L)
        assertNull(bare[connection])
        assertEquals(0, SettingsStore.connectionOf(bare))
        val first = deleting(bare, 0)
        SettingsStore.lookProfileKeys(bare, if (SettingsStore.connectionOf(bare) == 5) 6 else 5)
        assertTrue(SettingsStore.restoreRemovedKeys(bare, first))
        assertEquals(0, SettingsStore.connectionOf(bare))
        // and with no look since, such a store is as it was: no key is left behind
        val untouched = load(Store253Snapshots.owner)
        untouched.remove(active)
        SettingsStore.writeSubscriptionNode(untouched, node(5, "msk-1"), now = 1L)
        val whole = HashMap(untouched.held())
        assertTrue(SettingsStore.restoreRemovedKeys(untouched, deleting(untouched, 0)))
        assertEquals(whole, untouched.held())

        // The last profile, in a slot that is not the first: its emptied slot stays the connection. A refresh's node
        // comes into another slot while the message stands and is looked at — the profile that comes back is the
        // connection, not the node
        val last = load("""{"ints": {"active_profile": 3}, "booleans": {"csqtt_link_mode_3": true}}""")
        SettingsStore.importLinkKeys(last, link("198.51.100.3"), target = 3, name = "Один")
        assertNull(last[connection])
        val only = deleting(last, 3)
        assertEquals(3, SettingsStore.connectionOf(last))
        SettingsStore.writeSubscriptionNode(last, node(5, "msk-1"), now = 2L)
        SettingsStore.lookProfileKeys(last, 5)
        assertTrue(SettingsStore.restoreRemovedKeys(last, only))
        assertEquals(3, SettingsStore.connectionOf(last))
        assertTrue(last[stringPreferencesKey("csqtt_link_3")]!!.contains("198.51.100.3"))

        // and through a subscription's deletion, the connection one of its nodes
        val sub = load(Store253Snapshots.owner)
        SettingsStore.writeSubscriptionNode(sub, node(5, "msk-1"), now = 1L)
        SettingsStore.writeSubscriptionNode(sub, node(6, "ams-1"), now = 1L)
        sub[active] = 5
        assertNull(sub[connection])
        val nodes = SettingsStore.removing(sub, SettingsStore.subscriptionSlots(sub, url)) { SettingsStore.clearSubscriptionKeys(it, url) }
        assertEquals(0, SettingsStore.connectionOf(sub))
        SettingsStore.lookProfileKeys(sub, 0)
        assertTrue(SettingsStore.restoreRemovedKeys(sub, nodes))
        assertEquals(5, SettingsStore.connectionOf(sub))
    }

    @Test fun `the first profile's keys carry no number, and are watched all the same`() {
        // the only profile, in slot 0: its emptied slot stays the connection and is listed; a pin set on that row since
        // is seen by the way back (the verify's S3)
        val prefs = load(Store253Snapshots.owner)
        assertEquals(listOf(0), SettingsStore.profileEntries(prefs).map { it.index })
        val removed = deleting(prefs, 0)
        prefs[booleanPreferencesKey("profile_pinned")] = true
        val after = HashMap(prefs.asMap())
        assertFalse(SettingsStore.restoreRemovedKeys(prefs, removed))
        assertEquals(after, prefs.asMap())
    }

    @Test fun `a run's own record is not written back`() {
        // a run paused on Wi-Fi whose profile is deleted follows the connection from then on: «Вернуть» leaves that
        val prefs = store()
        prefs[intPreferencesKey("run_profile")] = 2
        val removed = deleting(prefs, 2)
        assertNull(prefs[intPreferencesKey("run_profile")])
        assertTrue(SettingsStore.restoreRemovedKeys(prefs, removed))
        assertNull(prefs[intPreferencesKey("run_profile")])
        assertTrue(prefs[stringPreferencesKey("csqtt_link_2")]!!.contains("198.51.100.78"))
    }

    @Test fun `a deletion that changed nothing has nothing to write back`() {
        val prefs = store()
        val before = HashMap(prefs.asMap())
        val removed = SettingsStore.removing(prefs, emptySet()) { }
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

    @Test fun `a subscription's eye reads the nodes other than the connection, so its second tap puts them back`() {
        // the connection is one of the nodes — the usual state of a subscription's user (the review's F1)
        val prefs = store()
        SettingsStore.pickProfileKeys(prefs, 6)
        fun nodes() = SettingsStore.profileEntries(prefs).filter { it.kind == ProfileKind.Subscription }
        fun offMain() = nodes().filter { it.hidden }.map { it.index }
        // a tap, as the heading makes it: the eye's state is asked, and its opposite is written
        fun tap() = SettingsStore.setSubscriptionOnMainKeys(prefs, url, onMain = !ProfileOrder.subscriptionOnMain(nodes(), SettingsStore.connectionOf(prefs)))
        assertTrue(ProfileOrder.subscriptionOnMain(nodes(), SettingsStore.connectionOf(prefs)))
        tap()
        assertEquals(listOf(5), offMain())
        assertFalse("the connection alone is left on the main screen: the eye is shut", ProfileOrder.subscriptionOnMain(nodes(), SettingsStore.connectionOf(prefs)))
        tap()
        assertEquals(emptyList<Int>(), offMain())
        // with the connection elsewhere every node counts
        SettingsStore.pickProfileKeys(prefs, 0)
        SettingsStore.setProfileHiddenKeys(prefs, 5, hidden = true)
        assertTrue(ProfileOrder.subscriptionOnMain(nodes(), 0))
        SettingsStore.setProfileHiddenKeys(prefs, 6, hidden = true)
        assertFalse(ProfileOrder.subscriptionOnMain(nodes(), 0))
    }

    @Test fun `a subscription whose one node is the connection - its eye has nothing to move`() {
        // the eye reads what is so — the node is on the main screen — and its tap says why nothing changes (the
        // verify's N5: it read «off» there, and did nothing)
        val prefs = load(Store253Snapshots.owner)
        SettingsStore.writeSubscriptionNode(prefs, node(5, "msk-1"), now = 1L)
        SettingsStore.pickProfileKeys(prefs, 5)
        fun nodes() = SettingsStore.profileEntries(prefs).filter { it.kind == ProfileKind.Subscription }
        assertFalse(ProfileOrder.subscriptionEyeMoves(nodes(), SettingsStore.connectionOf(prefs)))
        assertFalse(nodes().single().hidden)
        // with a second node, or with the connection elsewhere, it has
        SettingsStore.writeSubscriptionNode(prefs, node(6, "ams-1"), now = 1L)
        assertTrue(ProfileOrder.subscriptionEyeMoves(nodes(), SettingsStore.connectionOf(prefs)))
        assertTrue(ProfileOrder.subscriptionEyeMoves(nodes().take(1), connection = 0))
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

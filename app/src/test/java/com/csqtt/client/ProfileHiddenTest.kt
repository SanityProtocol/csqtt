package com.csqtt.client

import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import com.csqtt.client.Store253Snapshots.load
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A profile is on the main screen or off it (the operator, 2026-11-29; the stored mark is the one «Скрыть» wrote on
 * 2026-11-26, so what was hidden stays off the main screen): one that is off it stays on the device, is left out of
 * «Главная» and listed in «Профили» after those that are on it; the connection is always on it; a profile comes back
 * onto it when it is picked and when an import lands on it; a subscription's refresh keeps the mark; a subscription's
 * node has no delete among its actions.
 */
class ProfileHiddenTest {
    private val link = "csqtt://connect?v=2&host=198.51.100.77&peer=46000&password=pw&hashes=${"E".repeat(20)}"
    private val url = "https://sub.example.net/c/1"
    private fun node(profile: Int, name: String, host: String) = SubscriptionProfileWrite(
        profile, "csqtt://connect?v=2&host=$host&peer=56000&password=pw", 20, name, "Мой VPN", url, "uuid-$name",
    )

    /** The owner's profile 0, open; a link profile in 1; two nodes of one subscription in 5 and 6. */
    private fun store() = load(Store253Snapshots.owner).also { prefs ->
        SettingsStore.importLinkKeys(prefs, link, target = null, name = "Дом")
        SettingsStore.writeSubscriptionNode(prefs, node(5, "msk-1", "msk1.example.net"), now = 1L)
        SettingsStore.writeSubscriptionNode(prefs, node(6, "ams-1", "ams1.example.net"), now = 1L)
    }

    private fun shown(prefs: androidx.datastore.preferences.core.Preferences, sort: ProfileSort = ProfileSort.Custom) =
        ProfileOrder.shown(SettingsStore.profileEntries(prefs), sort, emptyList()).map { it.index }

    @Test fun aProfileOffTheMainScreenIsOutOfItsRowsAndStaysInProfiles() {
        val prefs = store()
        assertTrue(SettingsStore.setProfileHiddenKeys(prefs, 1, hidden = true))
        for (sort in ProfileSort.entries) assertEquals("$sort", setOf(0, 5, 6), shown(prefs, sort).toSet())
        // «Профили» lists it, after those that are on the main screen
        assertEquals(listOf(0, 5, 6, 1), ProfileOrder.listed(SettingsStore.profileEntries(prefs), ProfileSort.Custom, emptyList()).map { it.index })
        // it is still a profile: its link is there
        assertEquals(link, prefs[stringPreferencesKey("csqtt_link_1")])
        assertEquals(listOf(1), SettingsStore.profileEntries(prefs).filter { it.hidden }.map { it.index })
        // classic's picker leaves it out too
        assertEquals(listOf(0, 5, 6), SettingsStore.profileList(prefs).map { it.first })
        assertTrue(SettingsStore.setProfileHiddenKeys(prefs, 1, hidden = false))
        assertEquals(listOf(0, 1, 5, 6), shown(prefs))
        assertEquals(listOf(0, 1, 5, 6), SettingsStore.profileList(prefs).map { it.first })
    }

    @Test fun theSheetsRowsHaveWhatTheirLinesAndGroupsAreMadeOf() {
        val entries = SettingsStore.profileEntries(store()).associateBy { it.index }
        // a node: its subscription (the sheet's group), the streams it is set to
        assertEquals(url, entries.getValue(5).subscriptionUrl)
        assertEquals(url, entries.getValue(6).subscriptionUrl)
        assertEquals(CsqttConstants.Tunnel.DEFAULT_WORKERS, entries.getValue(5).workers)
        assertEquals("", entries.getValue(1).subscriptionUrl)
        // the owner's server: the port beside its address
        assertEquals(46100, entries.getValue(0).port)
    }

    @Test fun theConnectionIsNeverOffTheMainScreen() {
        val prefs = store()
        assertFalse(SettingsStore.setProfileHiddenKeys(prefs, 0, hidden = true))
        assertNull(prefs[booleanPreferencesKey("profile_hidden")])
        assertEquals(listOf(0, 1, 5, 6), shown(prefs))
    }

    @Test fun aProfileComesOntoTheMainScreenWhenItIsPickedAndWhenAnImportLandsOnIt() {
        val prefs = store()
        SettingsStore.setProfileHiddenKeys(prefs, 1, hidden = true)
        SettingsStore.setProfileHiddenKeys(prefs, 5, hidden = true)
        SettingsStore.pickProfileKeys(prefs, 5)   // chosen for a connection
        assertEquals(5, prefs[intPreferencesKey("active_profile")])
        assertEquals(listOf(0, 5, 6), shown(prefs))
        SettingsStore.importLinkKeys(prefs, link, target = 1)   // «Обновить «Дом»»
        assertEquals(listOf(0, 1, 5, 6), shown(prefs))
    }

    @Test fun aRefreshKeepsANodeOffTheMainScreen() {
        val prefs = store()
        SettingsStore.setProfileHiddenKeys(prefs, 6, hidden = true)
        SettingsStore.writeSubscriptionNode(prefs, node(6, "ams-1", "ams1.example.net"), now = 2L)
        assertEquals(true, prefs[booleanPreferencesKey("profile_hidden_6")])
        assertEquals(listOf(0, 1, 5), shown(prefs))
    }

    @Test fun whenTheConnectionIsDeletedARowOfTheMainScreenTakesItsPlaceBeforeOneThatIsOffIt() {
        val prefs = store()
        SettingsStore.setProfileHiddenKeys(prefs, 1, hidden = true)
        SettingsStore.deleteProfileKeys(prefs, 0)
        assertEquals(5, prefs[intPreferencesKey("active_profile")])
        assertEquals(true, prefs[booleanPreferencesKey("profile_hidden_1")])
        // with none left on the main screen, the one that takes the connection's place comes onto it
        val only = store()
        listOf(1, 5, 6).forEach { SettingsStore.setProfileHiddenKeys(only, it, hidden = true) }
        SettingsStore.deleteProfileKeys(only, 0)
        assertEquals(1, only[intPreferencesKey("active_profile")])
        assertNull(only[booleanPreferencesKey("profile_hidden_1")])
    }

    @Test fun aSubscriptionsNodeHasNoDeleteAmongItsActions() {
        val entries = SettingsStore.profileEntries(store()).associateBy { it.index }
        // «Главная», whose rows have no eye: «Убрать с главной» is among the actions
        val own = ProfileMenu.items(entries.getValue(1))
        assertEquals(
            listOf(ProfileAction.Rename, ProfileAction.Pin, ProfileAction.OffMain, ProfileAction.OpenTunnel, ProfileAction.Delete), own,
        )
        assertEquals(own - ProfileAction.Delete, ProfileMenu.items(entries.getValue(5)))
        // the connection is always on the main screen, so that is not offered for it
        assertFalse(ProfileAction.OffMain in ProfileMenu.items(entries.getValue(0), selected = true))
        // a pinned one is offered «Открепить»
        assertEquals(ProfileAction.Unpin, ProfileMenu.items(entries.getValue(1).copy(pinned = true))[1])
    }

    @Test fun inProfilesTheEyeTakesAProfileOffTheMainScreenAndNoActionDoes() {
        val entries = SettingsStore.profileEntries(store()).associateBy { it.index }
        val onMain = ProfileMenu.items(entries.getValue(1), eye = true)
        assertEquals(listOf(ProfileAction.Rename, ProfileAction.Pin, ProfileAction.OpenTunnel, ProfileAction.Delete), onMain)
        // a profile that is off the main screen is an ordinary row there: the same actions, no «Показать»
        assertEquals(onMain, ProfileMenu.items(entries.getValue(1).copy(hidden = true), eye = true))
        assertEquals(onMain - ProfileAction.Delete, ProfileMenu.items(entries.getValue(5).copy(hidden = true), eye = true))
        // the list opened from «Туннель»: a tap is «Открыть в «Туннеле»»
        assertEquals(listOf(ProfileAction.Rename, ProfileAction.Pin, ProfileAction.Delete), ProfileMenu.items(entries.getValue(1), look = true, eye = true))
    }
}

package com.csqtt.client

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * The canvas, F-ProfilesReorder: a row dragged in the profiles sheet makes the order the user's own, starting from the
 * order the lists were in; a row moves among the rows of its own card, and the other cards' rows keep their places.
 */
class ReorderSwitchesToCustomTest {
    // two of the user's own profiles and three nodes of a subscription, as the sheet groups them
    private val hel = ProfileEntry(0, "Хельсинки")
    private val dom = ProfileEntry(1, "Дом")
    private val msk1 = ProfileEntry(5, "msk-1", kind = ProfileKind.Subscription)
    private val msk2 = ProfileEntry(6, "msk-2", kind = ProfileKind.Subscription)
    private val ams = ProfileEntry(7, "ams-1", kind = ProfileKind.Subscription)
    private val all = listOf(hel, dom, msk1, msk2, ams)

    @Test fun aMoveStartsFromTheOrderTheListsWereIn() {
        // the lists were by name: ams-1, msk-1, msk-2, Дом, Хельсинки (which script comes first is the platform's)
        val byName = ProfileOrder.shown(all, ProfileSort.Name, emptyList())
        val nodes = byName.filter { it.kind == ProfileKind.Subscription }.map { it.index }
        assertEquals(listOf(7, 5, 6), nodes)
        // msk-2 is dragged to the top of its card
        val order = ProfileOrder.movedInGroup(byName, emptyList(), nodes, moved = 6, position = 0)!!
        val after = ProfileOrder.shown(all, ProfileSort.Custom, order)
        assertEquals(listOf(6, 7, 5), after.filter { it.kind == ProfileKind.Subscription }.map { it.index })
        // the other card's rows are where the name order had them
        assertEquals(byName.filter { it.kind != ProfileKind.Subscription }, after.filter { it.kind != ProfileKind.Subscription })
    }

    @Test fun aRowGoesBeforeTheRowThatFollowsItOrAfterTheLastOfItsCard() {
        val shown = ProfileOrder.shown(all, ProfileSort.Custom, emptyList())
        val nodes = listOf(5, 6, 7)
        assertEquals(listOf(0, 1, 6, 5, 7), ProfileOrder.movedInGroup(shown, emptyList(), nodes, moved = 5, position = 1))
        assertEquals(listOf(0, 1, 6, 7, 5), ProfileOrder.movedInGroup(shown, emptyList(), nodes, moved = 5, position = 2))
        assertEquals(listOf(0, 1, 6, 7, 5), ProfileOrder.movedInGroup(shown, emptyList(), nodes, moved = 5, position = 9))
        assertEquals(listOf(1, 0, 5, 6, 7), ProfileOrder.movedInGroup(shown, emptyList(), listOf(0, 1), moved = 0, position = 1))
        // dropped where it was: the same order, written out
        assertEquals(listOf(0, 1, 5, 6, 7), ProfileOrder.movedInGroup(shown, emptyList(), nodes, moved = 6, position = 1))
    }

    @Test fun profilesTheListsDoNotShowKeepTheirPlaceInTheOrder() {
        val hidden = ProfileEntry(9, "Скрытый", hidden = true)
        val shown = ProfileOrder.shown(all + hidden, ProfileSort.Custom, listOf(9, 0, 1, 5, 6, 7))
        assertEquals(listOf(1, 0, 5, 6, 7, 9), ProfileOrder.movedInGroup(shown, listOf(9, 0, 1, 5, 6, 7), listOf(0, 1), moved = 0, position = 1))
    }

    @Test fun aCardOfOneRowHasNothingToMove() {
        val shown = ProfileOrder.shown(all, ProfileSort.Custom, emptyList())
        assertNull(ProfileOrder.movedInGroup(shown, emptyList(), listOf(0), moved = 0, position = 0))
    }

    @Test fun homeShowsEveryProfileThatIsOnTheMainScreen() {
        // no limit of three (the operator, 2026-11-29): all five, and six, and a profile taken off it is not among them
        assertEquals(listOf(0, 1, 5, 6, 7), ProfileOrder.shown(all, ProfileSort.Custom, emptyList()).map { it.index })
        val more = all + ProfileEntry(8, "Дача") + ProfileEntry(9, "Не на главной", hidden = true)
        assertEquals(listOf(0, 1, 5, 6, 7, 8), ProfileOrder.shown(more, ProfileSort.Custom, emptyList()).map { it.index })
    }

    @Test fun profilesListsThoseOnTheMainScreenFirstAndPinnedOnesFirstInEachPart() {
        val off = ProfileEntry(2, "Офис", hidden = true)
        val offPinned = ProfileEntry(3, "Работа", hidden = true, pinned = true)
        val pinned = dom.copy(pinned = true)
        val listed = ProfileOrder.listed(listOf(hel, pinned, off, offPinned, msk1), ProfileSort.Custom, emptyList())
        assertEquals("on it and pinned, on it, off it and pinned, off it", listOf(1, 0, 5, 3, 2), listed.map { it.index })
        assertEquals(listOf(0, 1, 1, 2, 3), listed.map(ProfileOrder::part))
        // the chosen order holds inside each part: by name, «Офис» before «Работа» only where neither is pinned
        val byName = ProfileOrder.listed(listOf(hel, dom, off, offPinned.copy(pinned = false)), ProfileSort.Name, emptyList())
        assertEquals(listOf(1, 0, 2, 3), byName.map { it.index })
    }

    @Test fun aRowOfProfilesMovesAmongTheRowsOfItsCardWhateverTheirEye() {
        // «Профили» lists every profile: the stored order is made from all of them, on the main screen or not
        val off = ProfileEntry(2, "Офис", hidden = true)
        val listed = ProfileOrder.listed(all + off, ProfileSort.Custom, emptyList())
        assertEquals(listOf(0, 1, 5, 6, 7, 2), listed.map { it.index })
        // the rows of its part of the card, «Мои профили» that are on the main screen: 0 goes after 1 — and stays before
        // the subscription's nodes, so its place on «Главная» moves by that one row and no more
        assertEquals(listOf(1, 0, 5, 6, 7, 2), ProfileOrder.movedInGroup(listed, emptyList(), listOf(0, 1), moved = 0, position = 1))
        // put before the card's next row of ANOTHER part it would land after every row that is on the main screen: the
        // drag never asks for that (ProfileGroup passes the part's own rows)
        assertEquals(listOf(1, 5, 6, 7, 0, 2), ProfileOrder.movedInGroup(listed, emptyList(), listOf(0, 1, 2), moved = 0, position = 1))
    }

    @Test fun aMoveMakesTheOrderTheUsersOwn() {
        val sortKey = androidx.datastore.preferences.core.stringPreferencesKey("profile_sort")
        val orderKey = androidx.datastore.preferences.core.stringPreferencesKey("profile_order")
        // the lists were by name, with an order of the user's from before
        val prefs = Store253Snapshots.load(Store253Snapshots.owner)
        prefs[sortKey] = "name"
        prefs[orderKey] = "0,1"
        SettingsStore.moveProfileKeys(prefs, listOf(6, 7, 5, 1, 0))
        assertEquals("custom", prefs[sortKey])
        assertEquals("6,7,5,1,0", prefs[orderKey])
    }

    @Test fun aDeletedProfileLeavesTheOrder() {
        val prefs = Store253Snapshots.load(Store253Snapshots.owner)
        prefs[androidx.datastore.preferences.core.stringPreferencesKey("profile_order")] = "3,0,1"
        SettingsStore.deleteProfileKeys(prefs, 0)
        assertEquals("3,1", prefs[androidx.datastore.preferences.core.stringPreferencesKey("profile_order")])
    }

    @Test fun aRowIsDroppedAmongTheRowsOfItsOwnPartOfItsCard() {
        // one card of «Профили»: two rows that are on the main screen, then one that is off it; a subscription's node,
        // on the main screen, follows them in the lists' order
        val a = ProfileEntry(0, "Альфа")
        val b = ProfileEntry(1, "Бета")
        val off = ProfileEntry(2, "Гамма", hidden = true)
        val listed = ProfileOrder.listed(listOf(a, b, off, msk1), ProfileSort.Custom, emptyList())
        assertEquals(listOf(0, 1, 5, 2), listed.map { it.index })
        val card = listed.filter { it.kind != ProfileKind.Subscription }
        // «Альфа» put last among those on the main screen: it stays before the node. Handed the whole card, the row
        // would be stored before «Гамма» — after the node, and so in another place on «Главная» (what the card's own
        // test found before its commit, and no test held: the review's T3)
        assertEquals(listOf(1, 0, 5, 2), ProfileOrder.dropped(listed, emptyList(), card, moved = 0, to = 1))
        // no drop past a row whose eye differs, none where it stands, none for a row of another card
        assertNull(ProfileOrder.dropped(listed, emptyList(), card, moved = 0, to = 2))
        assertNull(ProfileOrder.dropped(listed, emptyList(), card, moved = 0, to = 0))
        assertNull(ProfileOrder.dropped(listed, emptyList(), card, moved = 5, to = 0))
        assertNull(ProfileOrder.dropped(listed, emptyList(), card, moved = 0, to = 3))
    }

    @Test fun aDropOnTheMainScreenKeepsTheRowsThatAreOffItInTheOrderTheyWereShown() {
        // the lists by name; «Яблоко» and «Дыня» are off the main screen, and «Профили» shows them «Дыня», «Яблоко»
        val all = listOf(
            ProfileEntry(0, "Альфа"), ProfileEntry(1, "Бета"), ProfileEntry(2, "Гамма"),
            ProfileEntry(3, "Яблоко", hidden = true), ProfileEntry(4, "Дыня", hidden = true),
        )
        val listed = ProfileOrder.listed(all, ProfileSort.Name, emptyList())
        assertEquals(listOf(0, 1, 2, 4, 3), listed.map { it.index })
        // a drag on «Главная», which draws the three that are on it: the order is the user's own from now on, made of
        // every row as the lists had it — not of the main screen's rows alone (the review's F5)
        val next = ProfileOrder.dropped(listed, emptyList(), listed.filterNot { it.hidden }, moved = 0, to = 1)!!
        assertEquals(listOf(1, 0, 2, 4, 3), next)
        assertEquals(listOf(4, 3), ProfileOrder.listed(all, ProfileSort.Custom, next).filter { it.hidden }.map { it.index })
    }

    @Test fun aDropIsCountedFromWhereTheRowsPartBeginsInTheCard() {
        // a pinned row stands before the rows that are not: the part of a row that is not pinned begins at the card's
        // second place (the verify's D4 — every other case moved a row in a card whose first row was of its own part)
        val pinned = ProfileEntry(3, "Закреплённый", pinned = true)
        val listed = ProfileOrder.listed(listOf(ProfileEntry(0, "А"), ProfileEntry(1, "Б"), ProfileEntry(2, "В"), pinned), ProfileSort.Custom, emptyList())
        assertEquals(listOf(3, 0, 1, 2), listed.map { it.index })
        // «В», the card's fourth row, dropped on the second place — the first among those that are not pinned
        assertEquals(listOf(3, 2, 0, 1), ProfileOrder.dropped(listed, emptyList(), listed, moved = 2, to = 1))
        // and «А» dropped last
        assertEquals(listOf(3, 1, 2, 0), ProfileOrder.dropped(listed, emptyList(), listed, moved = 0, to = 3))
    }
}

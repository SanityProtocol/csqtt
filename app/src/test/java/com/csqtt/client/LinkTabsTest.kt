package com.csqtt.client

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Card p3-phone-2 (D6): «Ссылки на звонки»'s three tabs are a view over the one stored list. */
class LinkTabsTest {
    private val teams = "https://calls.myteam.mail.ru/join/42mQNvXk7pLr2Abc"
    private val teams2 = "https://calls.myteam.mail.ru/join/77mQNvXk7pLr2Xyz"
    private val vk = "Vv2Ww3Xx4Yy5Zz6Aa7Bb8"
    private val vk2 = "Qq9Rr8Ss7Tt6Uu5Vv4Ww3"
    private val dion = "https://dion.vc/event/lpd-fen-muy"

    @Test
    fun `a mixed list is split by kind, each tab six fields, and joined back with nothing lost`() {
        val tabs = LinkTabs.split(listOf(vk, teams, dion, vk2, teams2))
        assertEquals(listOf(teams, teams2, "", "", "", ""), tabs[LinkKind.Teams])
        assertEquals(listOf(vk, vk2, "", "", "", ""), tabs[LinkKind.Vk])
        assertEquals(listOf(dion, "", "", "", "", ""), tabs[LinkKind.Dion])
        // stored by kind: Teams, VK, Dion — each kind in its order
        assertEquals("$teams,$teams2,$vk,$vk2,$dion", com.csqtt.client.ui.tunnel.hashesToStore(LinkTabs.join(tabs)))
        // the same links of each kind in their order: a list stored in another order of kinds is not written again (a run
        // compares its list as stored: the sheet opened and closed would ask for a reconnect — the card review's F1)
        val back = com.csqtt.client.ui.tunnel.hashesToStore(LinkTabs.join(tabs)).split(',')
        assertEquals(true, LinkTabs.sameByKind(listOf(vk, teams, dion, vk2, teams2), back))
        // a kind's own order, a link more or less, is a change
        assertEquals(false, LinkTabs.sameByKind(listOf(vk2, vk, teams, teams2, dion), back))
        assertEquals(false, LinkTabs.sameByKind(listOf(vk, teams, dion, vk2), back))
    }

    @Test
    fun `a kind past six keeps every link and shows every one`() {
        val seven = List(7) { "https://calls.myteam.mail.ru/join/42mQNvXk7pLr2Ab$it" }
        assertEquals(seven, LinkTabs.split(seven)[LinkKind.Teams])
        assertEquals(7, LinkTabs.rows(serverInUse = 0, fields = seven))
    }

    @Test
    fun `a link typed into another kind's tab is stored by its host`() {
        val tabs = LinkTabs.split(listOf(vk)).toMutableMap()
        tabs[LinkKind.Vk] = listOf(vk, teams, "", "", "", "")
        assertEquals(LinkKind.Teams, LinkTabs.elsewhere(LinkKind.Vk, teams))
        assertNull(LinkTabs.elsewhere(LinkKind.Vk, vk))
        assertNull(LinkTabs.elsewhere(LinkKind.Vk, ""))
        assertEquals(LinkTabs.split(listOf(teams, vk)), LinkTabs.split(LinkTabs.join(tabs).filter(String::isNotEmpty)))
    }

    @Test
    fun `the sheet opens on the asked tab, else the first holding a link, else VK Teams`() {
        assertEquals(LinkKind.Vk, LinkTabs.start(LinkKind.Vk, setOf(LinkKind.Teams)))
        assertEquals(LinkKind.Vk, LinkTabs.start(null, setOf(LinkKind.Vk, LinkKind.Dion)))
        assertEquals(LinkKind.Teams, LinkTabs.start(null, setOf(LinkKind.Dion, LinkKind.Teams)))
        assertEquals(LinkKind.Dion, LinkTabs.start(null, setOf(LinkKind.Dion)))
        assertEquals(LinkKind.Teams, LinkTabs.start(null, emptySet()))
        assertEquals(LinkKind.Teams, LinkKind.ofKey("teams"))
        // a «Главная» stop opens the tab its cause asks for: no VK link → VK, dead Teams links → VK Teams
        assertEquals(LinkKind.Vk, StopCause.linksKind(StopCause.NO_VK_LINKS))
        assertEquals(LinkKind.Teams, StopCause.linksKind(StopCause.TEAMS_LINKS_DEAD))
        assertNull(LinkKind.ofKey(""))
    }

    @Test
    fun `a tab's own fields are the filled ones and room up to six with the server's of its kind`() {
        val none = List(6) { "" }
        assertEquals(6, LinkTabs.rows(serverInUse = 0, fields = none))
        assertEquals(3, LinkTabs.rows(serverInUse = 3, fields = none))
        assertEquals("one at least, to paste into", 1, LinkTabs.rows(serverInUse = 6, fields = none))
        assertEquals(1, LinkTabs.rows(serverInUse = 7, fields = none))
        assertEquals("a filled one is never out of sight", 5, LinkTabs.rows(serverInUse = 6, fields = listOf("", "", "", "", "x".repeat(16), "")))
    }
}

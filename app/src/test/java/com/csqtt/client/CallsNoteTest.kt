package com.csqtt.client

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Card p3-phone-2 (D1–D3; the operator, 2026-12-15 points 2(1)–2(3), 2026-12-16 «A», «Shorter»): the one line under
 * «Звонки / Провайдер / Авторизация», every row of the plan's two tables, and «По ссылкам»'s orange choices.
 */
class CallsNoteTest {
    private fun own(provider: String, identity: VkIdentity, vk: Boolean, dion: Boolean, picked: Boolean = true, links: Boolean = false) =
        callsNote(VkAccess.Around, provider, picked, identity, vk, dion, ownCall(provider, identity, vk, dion).held(vk, identity), links)

    private fun links(provider: String, identity: VkIdentity, held: Held, picked: Boolean = true, vk: Boolean = true) =
        callsNote(VkAccess.Hashes, provider, picked, identity, vkSelected = vk, dionUsable = true, held = held, holdsLinks = true)

    @Test
    fun `an own call says why a pick does not serve, in orange`() {
        assertEquals(CallsNote.DionNoGuest, own(Provider.DION, VkIdentity.Guest, vk = true, dion = true))
        assertEquals(CallsNote.DionNotSignedIn, own(Provider.DION, VkIdentity.Auto, vk = false, dion = false))
        assertEquals(CallsNote.DionNotSignedIn, own(Provider.DION, VkIdentity.Account, vk = true, dion = false))
        assertEquals(CallsNote.VkNotSignedIn, own(Provider.VK, VkIdentity.Account, vk = false, dion = true))
        listOf(CallsNote.DionNoGuest, CallsNote.DionNotSignedIn, CallsNote.VkNotSignedIn).forEach { assertEquals(true, it.warn) }
    }

    @Test
    fun `an own call on Dion says the phone enters its room as a guest`() {
        assertEquals(CallsNote.DionGuest, own(Provider.DION, VkIdentity.Auto, vk = true, dion = true))
        assertEquals(CallsNote.DionGuest, own(Provider.DION, VkIdentity.Account, vk = false, dion = true))
        // the server's Dion (D18: never orange), usable: the guest line, grey
        assertEquals(CallsNote.DionGuest, own(Provider.DION, VkIdentity.Auto, vk = false, dion = true, picked = false))
        assertEquals(false, CallsNote.DionGuest.warn)
    }

    @Test
    fun `the server's choice colours no phone, and a call that serves as picked says nothing`() {
        // «Как на сервере» on Dion with no Dion sign-in: the run goes VK, the field stays grey and no line says it (D18)
        assertNull(own(Provider.DION, VkIdentity.Auto, vk = false, dion = false, picked = false))
        assertNull(own(Provider.DION, VkIdentity.Guest, vk = false, dion = true, picked = false))
        assertNull(own(Provider.VK, VkIdentity.Auto, vk = false, dion = false))
        assertNull(own(Provider.VK, VkIdentity.Auto, vk = true, dion = true))
        assertNull(own(Provider.VK, VkIdentity.Account, vk = true, dion = false))
        // nothing can serve: no line, «Нужен вход в VK.» says it
        assertNull(own(Provider.VK, VkIdentity.Account, vk = false, dion = false))
    }

    @Test
    fun `an own call on a profile that holds links says they are not used, last`() {
        assertEquals(CallsNote.LinksUnused, own(Provider.VK, VkIdentity.Auto, vk = false, dion = false, links = true))
        assertEquals(CallsNote.LinksUnused, own(Provider.VK, VkIdentity.Guest, vk = false, dion = false, links = true))
        // an orange line and the guest line come first: one line at most
        assertEquals(CallsNote.DionNoGuest, own(Provider.DION, VkIdentity.Guest, vk = true, dion = true, links = true))
        assertEquals(CallsNote.DionGuest, own(Provider.DION, VkIdentity.Auto, vk = true, dion = true, links = true))
    }

    @Test
    fun `links with Dion rooms alone say a guest enters them, whatever is picked`() {
        val rooms = Held(teams = false, vk = false, dion = true)
        assertEquals(CallsNote.LinksDionOnly, links(Provider.VK, VkIdentity.Auto, rooms))
        assertEquals(CallsNote.LinksDionOnly, links(Provider.VK, VkIdentity.Auto, rooms, picked = false))
        assertEquals(CallsNote.LinksDionOnly, links(Provider.DION, VkIdentity.Guest, rooms.copy(dionFirst = true)))
        assertEquals(setOf<String?>(Provider.VK), linksWarnChoices(VkIdentity.Auto, rooms, vkSelected = true))
    }

    @Test
    fun `links with no room say a Dion pick goes VK, only where VK can serve and only on the user's pick`() {
        val vkOnly = Held(teams = true, vk = true, dion = false, dionFirst = true)
        assertEquals(CallsNote.LinksNoDion, links(Provider.DION, VkIdentity.Auto, vkOnly))
        assertNull(links(Provider.DION, VkIdentity.Auto, vkOnly, picked = false))
        assertEquals(setOf<String?>(Provider.DION), linksWarnChoices(VkIdentity.Auto, vkOnly, vkSelected = true))
        // «Без входа» with VK links alone: nothing serves — no orange, the red line says what to do
        val vkLinks = Held(teams = false, vk = true, dion = false, dionFirst = true)
        assertNull(links(Provider.DION, VkIdentity.Guest, vkLinks))
        assertEquals(emptySet<String?>(), linksWarnChoices(VkIdentity.Guest, vkLinks, vkSelected = true))
        // VK links alone and no VK account on the phone: VK cannot carry it either — no orange, the start says «Войдите в VK»
        // (the card review's F3)
        assertNull(links(Provider.DION, VkIdentity.Auto, vkLinks, vk = false))
        assertNull(links(Provider.DION, VkIdentity.Account, vkLinks, vk = false))
        assertEquals(emptySet<String?>(), linksWarnChoices(VkIdentity.Auto, vkLinks, vkSelected = false))
        assertEquals(setOf<String?>(Provider.DION), linksWarnChoices(VkIdentity.Account, vkLinks, vkSelected = true))
        // a Teams link's guest needs no account: the orange stands
        assertEquals(setOf<String?>(Provider.DION), linksWarnChoices(VkIdentity.Auto, vkOnly, vkSelected = false))
        // both providers held: nothing to say
        val both = Held(teams = true, vk = true, dion = true)
        assertNull(links(Provider.VK, VkIdentity.Auto, both))
        assertNull(links(Provider.DION, VkIdentity.Auto, both.copy(dionFirst = true)))
        assertEquals(emptySet<String?>(), linksWarnChoices(VkIdentity.Auto, both, vkSelected = true))
    }

    @Test
    fun `from the server nothing is said here`() {
        assertNull(callsNote(VkAccess.Server, Provider.DION, true, VkIdentity.Guest, false, false, Held(), true))
    }
}

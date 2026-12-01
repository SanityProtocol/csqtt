package com.csqtt.client

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Card p3-list-pick (the operator, 2026-11-29: «Count hashes as the switch does»): the calls a profile connects through
 * are read once — by a start and a switch (resolveConnectionSource, then TunnelService's choice of how the calls are
 * made), by the check before them and by the form's marks. Each case names what the service does with such a profile.
 */
class SourceCallsTest {
    private val owner = "o".repeat(20)
    private val owner2 = "p".repeat(20)
    private val sent = "s".repeat(20)
    private val own = "h".repeat(20)
    private val none = emptyMap<String, VkHashValidationStatus>()

    private fun link(
        hashes: List<String> = emptyList(),
        token: Boolean = false,
        received: List<String> = emptyList(),
        removed: Set<String> = emptySet(),
        own: String = "",
        results: Map<String, VkHashValidationStatus> = none,
    ) = SourceCalls.ofLink(hashes, token, received, removed, own, results)

    @Test
    fun `a link's set is the server's once one came, else the link's own`() {
        assertEquals(listOf(owner), link(hashes = listOf(owner)).hashes)
        assertEquals("the server's set takes the link's place", listOf(sent), link(hashes = listOf(owner), received = listOf(sent)).hashes)
        // the ones taken out are not used, the participant's own come after the owner's
        assertEquals(listOf(owner2, own), link(hashes = listOf(owner, owner2), removed = setOf(owner), own = own).hashes)
        // one taken out of the link's set is back in use only if the server's set holds it and it was not taken out
        assertEquals(listOf(sent), link(hashes = listOf(owner), received = listOf(sent), removed = setOf(owner)).hashes)
        assertTrue(link(hashes = listOf(owner), received = listOf(sent), removed = setOf(sent)).hashes.isEmpty())
    }

    @Test
    fun `a link with an owner's set connects with its list as it stands, and with nothing else`() {
        // the service hands the list to the core as it is (hashesFromLink, no token, not «Авто ВК»)
        assertTrue(link(hashes = listOf(owner)).ready(autoMode = false, storedToken = false))
        val emptied = link(hashes = listOf(owner), removed = setOf(owner))
        assertTrue("the set is the owner's even with every hash of it taken out", emptied.hashesFromLink)
        assertFalse(emptied.ready(autoMode = false, storedToken = false))
        // a stored account is never used beside an owner's set: the switch ends with «нет действующих VK-хэшей»
        assertFalse(emptied.ready(autoMode = true, storedToken = true))
        // the participant's own hash is part of the list
        assertTrue(link(hashes = listOf(owner), removed = setOf(owner), own = own).ready(autoMode = false, storedToken = false))
        // the set the server sent, with the link's own all taken out
        assertTrue(link(hashes = listOf(owner), removed = setOf(owner), received = listOf(sent)).ready(autoMode = false, storedToken = false))
        assertFalse(link(hashes = listOf(owner), removed = setOf(sent), received = listOf(sent)).ready(autoMode = true, storedToken = true))
    }

    @Test
    fun `an old link's token makes the calls only until the server has sent hashes`() {
        val old = link(token = true)
        assertTrue(old.tokenFromLink)
        assertTrue("the calls are made with the link's token: nothing of the profile's is needed", old.ready(autoMode = false, storedToken = false))
        assertTrue("with the token no hash is handed over", link(hashes = listOf(owner), token = true, own = own).hashes.isEmpty())
        // the server's set replaces the token
        val replaced = link(token = true, received = listOf(sent))
        assertFalse(replaced.tokenFromLink)
        assertEquals(listOf(sent), replaced.hashes)
        assertFalse(link(token = true, received = listOf(sent), removed = setOf(sent)).ready(autoMode = true, storedToken = true))
    }

    @Test
    fun `a link with no set of its owner's goes by the modes, as the user's own server does`() {
        for (calls in listOf(link(own = own), SourceCalls.ofOwn(own, none))) {
            assertFalse(calls.hashesFromLink)
            assertFalse(calls.tokenFromLink)
            assertTrue("the manual mode connects with the hashes", calls.ready(autoMode = false, storedToken = false))
            // an auto mode makes its calls with the stored account: the hashes beside it are not what it connects with
            assertFalse(calls.ready(autoMode = true, storedToken = false))
            assertTrue(calls.ready(autoMode = true, storedToken = true))
        }
        for (calls in listOf(link(), SourceCalls.ofOwn("", none))) {
            assertFalse(calls.ready(autoMode = false, storedToken = false))
            assertFalse("a stored account is not used in the manual mode", calls.ready(autoMode = false, storedToken = true))
            assertTrue(calls.ready(autoMode = true, storedToken = true))
        }
    }

    @Test
    fun `the hashes are the ones a start uses`() {
        // typed with spaces, commas and new lines; a short one is none; one typed twice is one
        assertEquals(listOf(own, owner), SourceCalls.ofOwn(" $own,\n$owner  short $own", none).hashes)
        // one a check found dead is left out — unless the check found them all dead: a start then tries them all
        val oneDead = mapOf(own to VkHashValidationStatus.Invalid)
        assertEquals(listOf(owner), SourceCalls.ofOwn("$own $owner", oneDead).hashes)
        assertEquals(listOf(own), SourceCalls.ofOwn(own, oneDead).hashes)
        assertEquals(listOf(owner), link(hashes = listOf(owner), own = own, results = oneDead).hashes)
        assertTrue(link(hashes = listOf(own), results = oneDead).ready(autoMode = false, storedToken = false))
    }
}

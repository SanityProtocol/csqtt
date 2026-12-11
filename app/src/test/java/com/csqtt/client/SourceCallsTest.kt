package com.csqtt.client

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Card p3-list-pick (the operator, 2026-11-29: «Count hashes as the switch does»): the calls a profile connects through
 * are read once — by a start and a switch (resolveConnectionSource), by the check before them and by the form's marks.
 * Card p3-vk-account-entry: VK lets only a signed-in account into its calls, so both ways of «Звонки VK» need the
 * phone's account, and «По хешам» a hash a start uses besides; «Свой звонок» needs no hash.
 */
class SourceCallsTest {
    private val owner = "o".repeat(20)
    private val owner2 = "p".repeat(20)
    private val sent = "s".repeat(20)
    private val own = "h".repeat(20)
    private val none = emptyMap<String, VkHashValidationStatus>()

    private fun link(
        hashes: List<String> = emptyList(),
        received: List<String> = emptyList(),
        removed: Set<String> = emptySet(),
        own: String = "",
        results: Map<String, VkHashValidationStatus> = none,
    ) = SourceCalls.ofLink(hashes, received, removed, own, results)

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
    fun `no way on the phone's account runs without it, whatever the hashes, and «С сервера» needs neither`() {
        for (calls in listOf(link(hashes = listOf(owner)), link(own = own), SourceCalls.ofOwn(own, none), link(), SourceCalls.ofOwn("", none))) {
            for (way in VkAccess.entries.filter { it.needsAccount(VkIdentity.Account, teamsHeld = false) }) assertFalse("$way", calls.ready(way, storedToken = false))
            // card p3-vk-server-calls: the server's logins — no account, no hash
            assertTrue(calls.ready(VkAccess.Server, storedToken = false))
            // card p3-teams-guests: «Свой звонок» as a guest, or «Авто» with its reserve, needs no account; «По ссылкам»
            // as a guest never runs (a guest cannot join a VK call)
            assertTrue(calls.ready(VkAccess.Around, storedToken = false, identity = VkIdentity.Guest))
            assertTrue(calls.ready(VkAccess.Around, storedToken = false, identity = VkIdentity.Auto))
            assertFalse(calls.ready(VkAccess.Hashes, storedToken = true, identity = VkIdentity.Guest))
        }
    }

    @Test
    fun `by hashes a profile needs a hash a start uses, as the list stands`() {
        val emptied = link(hashes = listOf(owner), removed = setOf(owner))
        assertTrue(link(hashes = listOf(owner)).ready(VkAccess.Hashes, storedToken = true))
        assertFalse("every owner hash taken out", emptied.ready(VkAccess.Hashes, storedToken = true))
        // the participant's own hash is part of the list, and so is the set the server sent
        assertTrue(link(hashes = listOf(owner), removed = setOf(owner), own = own).ready(VkAccess.Hashes, storedToken = true))
        assertTrue(link(hashes = listOf(owner), removed = setOf(owner), received = listOf(sent)).ready(VkAccess.Hashes, storedToken = true))
        assertFalse(link(hashes = listOf(owner), removed = setOf(sent), received = listOf(sent)).ready(VkAccess.Hashes, storedToken = true))
        assertTrue(SourceCalls.ofOwn(own, none).ready(VkAccess.Hashes, storedToken = true))
        assertFalse(SourceCalls.ofOwn("", none).ready(VkAccess.Hashes, storedToken = true))
    }

    @Test
    fun `the own call needs no hash at all`() {
        for (calls in listOf(link(), link(hashes = listOf(owner), removed = setOf(owner)), SourceCalls.ofOwn("", none), link(hashes = listOf(owner)))) {
            assertTrue(calls.ready(VkAccess.Around, storedToken = true))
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
        assertTrue(link(hashes = listOf(own), results = oneDead).ready(VkAccess.Hashes, storedToken = true))
    }
}

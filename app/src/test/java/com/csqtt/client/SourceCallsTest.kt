package com.csqtt.client

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Card p3-list-pick (the operator, 2026-11-29: «Count hashes as the switch does»): the calls a profile connects through
 * are read once — by a start and a switch (resolveConnectionSource, then TunnelService's choice of how the calls are
 * made), by the check before them and by the form's marks. Card p3-vk-access: the reading goes by the ways of «Доступ к
 * VK». Each case names what the service does with such a profile.
 */
class SourceCallsTest {
    private val owner = "o".repeat(20)
    private val owner2 = "p".repeat(20)
    private val sent = "s".repeat(20)
    private val own = "h".repeat(20)
    private val none = emptyMap<String, VkHashValidationStatus>()
    private val byHashes = listOf(VkAccess.Hashes, VkAccess.Captcha)
    private val byAccount = listOf(VkAccess.Api, VkAccess.Around)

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
    fun `by hashes a link connects with its list as it stands, and with nothing else`() {
        val emptied = link(hashes = listOf(owner), removed = setOf(owner))
        for (way in byHashes) {
            // the service hands the list to the core as it is
            assertTrue("$way", link(hashes = listOf(owner)).ready(way, storedToken = false))
            assertFalse("$way: every owner hash taken out", emptied.ready(way, storedToken = false))
            assertFalse("$way: a stored account is not what a way by hashes connects with", emptied.ready(way, storedToken = true))
            // the participant's own hash is part of the list
            assertTrue("$way", link(hashes = listOf(owner), removed = setOf(owner), own = own).ready(way, storedToken = false))
            // the set the server sent, with the link's own all taken out
            assertTrue("$way", link(hashes = listOf(owner), removed = setOf(owner), received = listOf(sent)).ready(way, storedToken = false))
            assertFalse("$way", link(hashes = listOf(owner), removed = setOf(sent), received = listOf(sent)).ready(way, storedToken = true))
        }
    }

    @Test
    fun `by an account a link connects with the participant's own account, and the owner's hashes count for nothing`() {
        // item 19 (the operator, 2026-11-29): «If a user chooses auto VK - he will need to login and instead of using
        // hashes, he will use that»
        val sets = listOf(
            link(hashes = listOf(owner)),
            link(hashes = listOf(owner), removed = setOf(owner)),
            link(hashes = listOf(owner), received = listOf(sent)),
            link(hashes = listOf(owner), received = listOf(sent), removed = setOf(sent), own = own),
        )
        for (way in byAccount) for ((index, calls) in sets.withIndex()) {
            assertTrue("$way, set $index: the account makes the calls", calls.ready(way, storedToken = true))
            assertFalse("$way, set $index: no account, and the hashes are not used", calls.ready(way, storedToken = false))
            assertFalse("a link's profile has no pool", calls.pool)
        }
    }

    @Test
    fun `an old link's token makes the calls only until the server has sent hashes`() {
        val old = link(token = true)
        assertTrue(old.tokenFromLink)
        // the calls are made with the link's token, through the API, whatever the profile holds (VkAccess.ofRun)
        for (way in VkAccess.entries) assertTrue("$way", old.ready(way, storedToken = false))
        assertTrue("with the token no hash is handed over", link(hashes = listOf(owner), token = true, own = own).hashes.isEmpty())
        // the server's set replaces the token: from then on the profile runs what it holds
        val replaced = link(token = true, received = listOf(sent))
        assertFalse(replaced.tokenFromLink)
        assertEquals(listOf(sent), replaced.hashes)
        assertTrue(replaced.ready(VkAccess.Hashes, storedToken = false))
        assertFalse(replaced.ready(VkAccess.Api, storedToken = false))
        assertFalse(link(token = true, received = listOf(sent), removed = setOf(sent)).ready(VkAccess.Hashes, storedToken = true))
    }

    @Test
    fun `a link with no set of its owner's and the user's own server go by the way alike`() {
        for (calls in listOf(link(own = own), SourceCalls.ofOwn(own, none))) {
            assertFalse(calls.tokenFromLink)
            for (way in byHashes) assertTrue("$way connects with the hashes", calls.ready(way, storedToken = false))
            // an account's way makes its calls with the stored account: the hashes beside it are not what it connects with
            for (way in byAccount) {
                assertFalse("$way", calls.ready(way, storedToken = false))
                assertTrue("$way", calls.ready(way, storedToken = true))
            }
        }
        for (calls in listOf(link(), SourceCalls.ofOwn("", none))) {
            for (way in byHashes) {
                assertFalse("$way", calls.ready(way, storedToken = false))
                assertFalse("$way: a stored account is not used by hashes", calls.ready(way, storedToken = true))
            }
            for (way in byAccount) assertTrue("$way", calls.ready(way, storedToken = true))
        }
    }

    @Test
    fun `an own server's pool that holds calls connects through the API with no account`() {
        // the review's F1 of p3-list-pick (the operator, 2026-12-01: «Pool counts»): the run fills the pool with no
        // token, keeps its live calls and connects (TunnelService.resolveAutoHashes); only an empty pool ends it
        val pool = SourceCalls.ofOwn("", none, pool = true)
        assertTrue(pool.ready(VkAccess.Api, storedToken = false))
        assertTrue(pool.ready(VkAccess.Api, storedToken = true))
        // «В обход API» has one call, the account's own: a pool is nothing to it; nor to a way by hashes
        assertFalse(pool.ready(VkAccess.Around, storedToken = false))
        for (way in byHashes) assertFalse("$way", pool.ready(way, storedToken = false))
        // no pool, or an empty one: an account's way needs its account, as ever
        assertFalse(SourceCalls.ofOwn("", none, pool = false).ready(VkAccess.Api, storedToken = false))
        // the hashes do not depend on the pool
        assertEquals(SourceCalls.ofOwn(own, none).hashes, SourceCalls.ofOwn(own, none, pool = true).hashes)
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
        assertTrue(link(hashes = listOf(own), results = oneDead).ready(VkAccess.Hashes, storedToken = false))
    }
}

package com.csqtt.client

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Card p3-vk-access (the operator, 2026-11-29: «One field», «По хешам, Через API, В обход API, Капча»): «Доступ к VK»
 * is four ways; the store and the core still hold two keys, and a way is a pair of them.
 */
class VkModePolicyTest {
    private val manual = CsqttConstants.VkAutoHash.MODE_MANUAL
    private val api = CsqttConstants.VkAutoHash.MODE_AUTO_API
    private val js = CsqttConstants.VkAutoHash.MODE_AUTO_JS
    private val calls = CsqttConstants.VkAuth.MODE_CALLS
    private val captcha = CsqttConstants.VkAuth.MODE_CAPTCHA
    private val autoJs = CsqttConstants.VkAuth.MODE_AUTO_JS

    @Test
    fun `the four ways stand in the order the operator gave, each a pair of the two keys`() {
        assertEquals(listOf(VkAccess.Hashes, VkAccess.Api, VkAccess.Around, VkAccess.Captcha), VkAccess.entries.toList())
        assertEquals(manual to calls, VkAccess.Hashes.hashMode to VkAccess.Hashes.authMode)
        assertEquals(api to calls, VkAccess.Api.hashMode to VkAccess.Api.authMode)
        assertEquals(js to autoJs, VkAccess.Around.hashMode to VkAccess.Around.authMode)
        assertEquals(manual to captcha, VkAccess.Captcha.hashMode to VkAccess.Captcha.authMode)
        // a way's pair is read back as that way
        for (way in VkAccess.entries) assertEquals(way, VkAccess.of(way.hashMode, way.authMode))
        assertEquals(listOf(false, true, true, false), VkAccess.entries.map { it.account })
    }

    @Test
    fun `every pair the two keys can hold is one of the four`() {
        val expected = mapOf(
            (manual to calls) to VkAccess.Hashes,
            (manual to captcha) to VkAccess.Captcha,
            // the creds of «В обход API» without its hash mode: the app started the hash mode with them
            (manual to autoJs) to VkAccess.Around,
            (api to calls) to VkAccess.Api,
            // an account's calls entered with a captcha are gone
            (api to captcha) to VkAccess.Api,
            (api to autoJs) to VkAccess.Around,
            // the hash mode of «Авто ВК» under other creds — the old «Режим кредов» left it under «Капча» — ran the
            // account's call with a guest's entry: the API's way, not the account's own sessions (the operator, 2026-12-01)
            (js to calls) to VkAccess.Api,
            (js to captcha) to VkAccess.Api,
            (js to autoJs) to VkAccess.Around,
        )
        for ((pair, way) in expected) assertEquals("$pair", way, VkAccess.of(pair.first, pair.second))
        // a profile that holds neither key, a value no build wrote, and 2.5.3's «auto»
        assertEquals(VkAccess.Hashes, VkAccess.of(null, null))
        assertEquals(VkAccess.Hashes, VkAccess.of("other", "other"))
        assertEquals(VkAccess.Captcha, VkAccess.of(null, captcha))
        assertEquals(VkAccess.Api, VkAccess.of("auto", null))
        assertEquals(VkAccess.Api, VkAccess.of(js, null))
        assertEquals(VkAccess.Around, VkAccess.of(null, autoJs))
    }

    @Test
    fun `the store's step keeps a link with an owner's set or token on what it ran`() {
        for (hash in listOf(manual, api, js, null)) {
            // such a link ran its hashes whatever hash mode it held, and «В обход API» as plain calls
            assertEquals("$hash", VkAccess.Hashes, VkAccess.settled(hash, calls, ownerLink = true))
            assertEquals("$hash", VkAccess.Hashes, VkAccess.settled(hash, autoJs, ownerLink = true))
            assertEquals("$hash", VkAccess.Hashes, VkAccess.settled(hash, null, ownerLink = true))
            assertEquals("$hash", VkAccess.Captcha, VkAccess.settled(hash, captcha, ownerLink = true))
        }
        // every other profile is the way its keys are
        for (hash in listOf(manual, api, js, null)) for (auth in listOf(calls, captcha, autoJs, null)) {
            assertEquals("$hash $auth", VkAccess.of(hash, auth), VkAccess.settled(hash, auth, ownerLink = false))
        }
    }

    @Test
    fun `an old link's own token runs through the API whatever its profile holds`() {
        for (stored in VkAccess.entries) {
            assertEquals(VkAccess.Api, VkAccess.ofRun(stored, tokenFromLink = true))
            assertEquals(stored, VkAccess.ofRun(stored, tokenFromLink = false))
        }
    }

    @Test
    fun `only the first pick of the way around the API is asked about`() {
        for (current in VkAccess.entries) for (requested in VkAccess.entries) {
            val asked = shouldAskBeforeAround(current, requested, acknowledged = false)
            assertEquals("$current to $requested", requested == VkAccess.Around && current != VkAccess.Around, asked)
            assertFalse("answered once for the app", shouldAskBeforeAround(current, requested, acknowledged = true))
        }
    }

    @Test
    fun unavailableManualHashStaysInCurrentProcessWhileAutoHashIsReplaced() {
        assertFalse(shouldReplaceUnavailableVkHash(manual))
        assertTrue(shouldReplaceUnavailableVkHash(api))
        assertTrue(shouldReplaceUnavailableVkHash(js))
    }
}

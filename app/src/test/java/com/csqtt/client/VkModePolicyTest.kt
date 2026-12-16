package com.csqtt.client

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Card p3-vk-account-entry (the operator, 2026-12-03): «Звонки VK» is two ways, «Свой звонок» first; the store and the
 * core hold two keys, and a way is a pair of them. No pair is rewritten (no migration): every pair but the creds
 * `auto_js` reads as «По хешам». «Капча» is a setting of «Дополнительно», three choices of its own.
 */
class VkModePolicyTest {
    private val manual = CsqttConstants.VkAutoHash.MODE_MANUAL
    private val js = CsqttConstants.VkAutoHash.MODE_AUTO_JS
    private val calls = CsqttConstants.VkAuth.MODE_CALLS
    private val captcha = CsqttConstants.VkAuth.MODE_CAPTCHA
    private val autoJs = CsqttConstants.VkAuth.MODE_AUTO_JS
    private val account = CsqttConstants.VkAuth.MODE_ACCOUNT

    @Test
    fun `the three ways stand in the order the operator gave, the own call first, each a pair of the two keys`() {
        // «С сервера» third (card p3-vk-server-calls, D7): after «Свой звонок» and «По хешам»
        assertEquals(listOf(VkAccess.Around, VkAccess.Hashes, VkAccess.Server), VkAccess.entries.toList())
        assertEquals(js to autoJs, VkAccess.Around.hashMode to VkAccess.Around.authMode)
        assertEquals(manual to account, VkAccess.Hashes.hashMode to VkAccess.Hashes.authMode)
        assertEquals("server" to "server", VkAccess.Server.hashMode to VkAccess.Server.authMode)
        // under «Аккаунт VK» only the two on the phone's own account need one (§4c.3: «С сервера» needs no account); the
        // other «Авторизация» choices are TeamsGuestsTest's
        assertEquals(listOf(true, true, false), VkAccess.entries.map { it.needsAccount(VkIdentity.Account, teamsHeld = false) })
        // a way's pair is read back as that way
        for (way in VkAccess.entries) assertEquals(way, VkAccess.of(way.hashMode, way.authMode))
    }

    @Test
    fun `every pair the two keys can hold is one of the three`() {
        // the creds auto_js are the own call whatever the hash mode; either key `server` is «С сервера»; everything else —
        // the ways that are gone included («Через API»'s auto_api, 2.5.3's «auto», the guests' vkcalls, «Капча»'s legacy) —
        // reads as «По хешам»
        for (hash in listOf(manual, js, "auto_api", "auto", "other", null)) {
            assertEquals("$hash", VkAccess.Around, VkAccess.of(hash, autoJs))
            assertEquals("$hash", VkAccess.Server, VkAccess.of(hash, "server"))
            for (auth in listOf(calls, captcha, account, "other", null)) assertEquals("$hash $auth", VkAccess.Hashes, VkAccess.of(hash, auth))
        }
        for (auth in listOf(calls, account, "other", null)) assertEquals("$auth", VkAccess.Server, VkAccess.of("server", auth))
    }

    @Test
    fun `a link's calls makes a profile's way for the hashes and the server's, anything else the own call`() {
        assertEquals(VkAccess.Hashes, VkAccess.ofCalls(VkAccess.CALLS_HASHES))
        assertEquals(VkAccess.Server, VkAccess.ofCalls(VkAccess.CALLS_SERVER))
        for (calls in listOf(null, "", "own", "Server", "guest")) assertEquals("$calls", VkAccess.Around, VkAccess.ofCalls(calls))
    }

    @Test
    fun `«Капча» has three choices in the order of its list, and a stored mode that names none runs as «Авто»`() {
        assertEquals(listOf(CaptchaChoice.Auto, CaptchaChoice.Rjs, CaptchaChoice.Wbv), CaptchaChoice.entries.toList())
        assertEquals(listOf("auto", "rjs", "wv"), CaptchaChoice.entries.map { it.mode })
        for (choice in CaptchaChoice.entries) assertEquals(choice, CaptchaChoice.of(choice.mode))
        // TunnelService.sanitizeCaptchaMode and the core's CaptchaSolver::new both start such a value as «auto»
        for (other in listOf(null, "", "other", "WV")) assertEquals("$other", CaptchaChoice.Auto, CaptchaChoice.of(other))
    }

    @Test
    fun `a dead call is made again only for the own call, and a server's dead hash is taken out`() {
        assertFalse(shouldReplaceUnavailableVkHash(manual))
        assertFalse("«Через API» is gone: its 9005 loop with it", shouldReplaceUnavailableVkHash("auto_api"))
        assertTrue(shouldReplaceUnavailableVkHash(js))
    }
}

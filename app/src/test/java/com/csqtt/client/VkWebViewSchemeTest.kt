package com.csqtt.client

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File

/**
 * M-80 / L-59: the VK login WebView loads web pages only, and an aborted redirect is not a failed login; a link asking for
 * an app never leaves the page (plan VK-ACCOUNT-ENTRY §3.2, the operator 2026-12-04).
 */
class VkWebViewSchemeTest {
    @Test
    fun onlyWebSchemesLoad() {
        assertTrue(VkLoginNavigation.isWebScheme("https"))
        assertTrue(VkLoginNavigation.isWebScheme("HTTP"))
        listOf("vk", "intent", "vkontakte", "market", "javascript", "file", "", null).forEach {
            assertFalse("$it", VkLoginNavigation.isWebScheme(it))
        }
    }

    @Test
    fun anErrorFailsOnlyWhileTheFailedPageIsStillShown() {
        val failed = "https://id.vk.ru/auth?step=1"
        assertTrue(VkLoginNavigation.failsAfterGrace(failed, failed))
        assertTrue(VkLoginNavigation.failsAfterGrace(null, failed))
        assertFalse(VkLoginNavigation.failsAfterGrace("https://m.vk.ru/feed", failed))
    }

    /**
     * «Войти через приложение VK» stays in the page (the operator, 2026-12-04: «Stay in the page»): an `intent://`'s https
     * page for a browser without the app loads here; nothing else a link asking for an app names does.
     */
    @Test
    fun anAppLinkLoadsOnlyItsHttpsPageForABrowserWithoutTheApp() {
        val page = "https://id.vk.ru/auth?app_id=7913379&redirect_uri=https%3A%2F%2Fm.vk.ru"
        val encoded = java.net.URLEncoder.encode(page, "UTF-8")
        assertEquals(page, VkLoginNavigation.fallbackFor(
            "intent://auth?x=1#Intent;scheme=vkontakte;package=com.vkontakte.android;S.browser_fallback_url=$encoded;end"))
        assertEquals(page, VkLoginNavigation.fallbackFor("INTENT://a#Intent;S.browser_fallback_url=$encoded;end"))
        listOf(
            "intent://auth#Intent;scheme=vkontakte;package=com.vkontakte.android;end",
            "intent://a#Intent;S.browser_fallback_url=http%3A%2F%2Fid.vk.ru%2Fauth;end",
            "intent://a#Intent;S.browser_fallback_url=javascript%3Aalert(1);end",
            "intent://a#Intent;S.browser_fallback_url=https%3A%2F%2F;end",
            "intent://a#Intent;S.browser_fallback_url=;end",
            "vkontakte://auth?x=1",
            "vk://auth#Intent;S.browser_fallback_url=$encoded;end",
            "https://id.vk.ru/auth",
        ).forEach { assertNull(it, VkLoginNavigation.fallbackFor(it)) }
    }

    /** The page loads an app link's https page and nothing else (the review of d1966a8, F5: the load itself held). */
    @Test
    fun anAppLinkGivesThePageItsHttpsPageAndNeverLoadsItself() {
        val page = "https://id.vk.ru/auth?x=1"
        val loaded = mutableListOf<String>()
        listOf(
            "intent://auth#Intent;scheme=vkontakte;package=com.vkontakte.android;S.browser_fallback_url=" +
                java.net.URLEncoder.encode(page, "UTF-8") + ";end",
            "intent://auth#Intent;scheme=vkontakte;package=com.vkontakte.android;end",
            "vkontakte://auth?x=1",
            "market://details?id=com.vkontakte.android",
        ).forEach { assertTrue(it, VkLoginNavigation.followAppLink(it) { url -> loaded += url }) }
        assertEquals(listOf(page), loaded)
    }

    /** The sign-in finishes in the page or not at all: the login WebView never opens another app (VK's included). */
    @Test
    fun theLoginWebViewNeverOpensAnotherApp() {
        val code = listOf(File("src/main"), File("app/src/main")).first { it.isDirectory }
            .resolve("java/com/csqtt/client/VkAuthWebViewManager.kt").readText()
            .replace(Regex("/\\*[\\s\\S]*?\\*/"), "").replace(Regex("(?m)(^|\\s)//.*$"), "")
        Regex("startActivit|getLaunchIntentForPackage|Intent\\.parseUri|\\bIntent\\(").find(code)?.let { fail(it.value) }
    }

    @Test
    fun theLoginStartsOnTheMobileSite() {
        assertEquals("https://m.vk.ru/login", CsqttConstants.VkAutoHash.VK_LOGIN_URL)
    }
}

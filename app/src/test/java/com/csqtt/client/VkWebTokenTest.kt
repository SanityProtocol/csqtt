package com.csqtt.client

import androidx.datastore.preferences.core.mutablePreferencesOf
import androidx.datastore.preferences.core.stringPreferencesKey
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

/**
 * Card p3-vk-account-entry (plan VK-ACCOUNT-ENTRY §2.1, §3.2; measured M4): an account a sign-in made holds its
 * `login.vk.ru` cookies, and VK's web token is minted from them; the mint rotates some cookies, which the account keeps.
 */
class VkWebTokenTest {
    private val now = 1_764_700_000_000L

    @Test
    fun `VK's answer is read as a token, a session that ended, or a failure that may pass`() {
        val minted = VkWebToken.answer(
            """{"type":"okay","data":{"access_token":"vk1.a.web","expires":1764700900,"user_id":1234567,"logout_hash":"x"}}""",
            listOf("remixir=new; Path=/"), now,
        ) as VkWebToken.Mint.Minted
        assertEquals("vk1.a.web", minted.token)
        assertEquals("1234567", minted.userId)
        assertEquals(1_764_700_900_000L, minted.expiresAtMs)
        assertEquals(listOf("remixir=new; Path=/"), minted.setCookies)
        // no expiry given: VK's 900 s
        assertEquals(now + 900_000L, (VkWebToken.answer("""{"type":"okay","data":{"access_token":"t"}}""", emptyList(), now) as VkWebToken.Mint.Minted).expiresAtMs)
        // the cookies sign no one in: the account is to sign in again
        assertTrue(VkWebToken.answer("""{"type":"error","error_info":"unauthorized"}""", emptyList(), now) is VkWebToken.Mint.Refused)
        // anything else may pass: never read as the account refused
        for (text in listOf("""{"type":"error","error_info":"too many requests"}""", """{"type":"okay","data":{}}""", "<html>", "")) {
            assertTrue(text, VkWebToken.answer(text, emptyList(), now) is VkWebToken.Mint.Failed)
        }
        // the token never shows in a log line made of the answer
        assertTrue("vk1.a.web" !in minted.toString())
    }

    /** Card p3-vk-link-retry: the token of a «+», on a network that cuts connections for some seconds. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `a connection is tried again for ten seconds, and nothing else is`() = runTest {
        suspend fun tries(cut: Int, error: Exception = IOException("Connection reset")): Triple<Result<Int>, Int, Long> {
            var asked = 0
            val began = currentTime
            val (said, tries) = VkWebToken.untilConnected({ currentTime }) { if (++asked <= cut) throw error else asked }
            return Triple(said, tries, currentTime - began)
        }
        assertEquals(Triple(Result.success(1), 1, 0L), tries(0))
        assertEquals(Triple(Result.success(3), 3, 1_500L), tries(2))
        assertEquals(Triple(Result.success(5), 5, 7_500L), tries(4))
        val (said, tries, took) = tries(100)
        assertEquals("Connection reset", said.exceptionOrNull()?.message)
        assertEquals(5 to 7_500L, tries to took)
        assertTrue(runCatching { tries(1, IllegalStateException()) }.exceptionOrNull() is IllegalStateException)
    }

    @Test
    fun `a mint's cookies are merged into the account's, the others kept`() {
        val stored = "p=1; sui=2; httoken=old; remixir=old; remixsid=s"
        val merged = VkWebToken.merge(stored, listOf("httoken=new; Path=/; Secure", "remixlns=added; Domain=.vk.ru", "remixir=DELETED; Max-Age=0"))
        assertEquals("p=1; sui=2; httoken=new; remixsid=s; remixlns=added", merged)
        // a cookie expired by date leaves too; a line with no value is not one
        assertEquals("p=1", VkWebToken.merge("p=1; sua=2", listOf("sua=x; expires=Thu, 01 Jan 1970 00:00:00 GMT", "junk")))
        assertEquals(stored, VkWebToken.merge(stored, emptyList()))
    }

    @Test
    fun `the account holds its cookies, encrypted, and a mint updates its token and cookies alone`() {
        fun enc(value: String) = "enc($value)"
        fun dec(value: String?) = value?.removePrefix("enc(")?.removeSuffix(")")
        var list = VkAccounts.put("", "777", enc("t1"), 5L, enc("p=1"))
        assertEquals("p=1", VkAccounts.cookies(list, "777", ::dec))
        assertEquals("t1", VkAccounts.token(list, "777", ::dec))
        list = VkAccounts.refused(list, listOf("777"), 9L)
        list = VkAccounts.minted(list, "777", enc("t2"), 6L, enc("p=2"))
        assertEquals("t2", VkAccounts.token(list, "777", ::dec))
        assertEquals("p=2", VkAccounts.cookies(list, "777", ::dec))
        assertEquals("a mint changes nothing else of the entry", 9L, VkAccounts.entries(list).single().refusedAt)
        // the Calls site's mint rotates the cookies alone: the token it gave is not the account's (card p3-vk-link)
        val rotated = VkAccounts.rotated(list, "777", enc("p=3"))
        assertEquals("p=3" to "t2", VkAccounts.cookies(rotated, "777", ::dec) to VkAccounts.token(rotated, "777", ::dec))
        assertEquals(list, VkAccounts.rotated(list, "999", enc("p=4")))
        // a pasted token holds no cookies; an account gone meanwhile is not brought back by a mint
        val pasted = VkAccounts.put("", "888", enc("t"), 0L)
        assertEquals("", VkAccounts.cookies(pasted, "888", ::dec))
        assertEquals(pasted, VkAccounts.minted(pasted, "777", enc("x"), 1L, enc("y")))
        // the selected account's cookies follow a sign-in's store path (the store's own edit, SettingsStore.saveVkCookieAccount)
        assertTrue(stringPreferencesKey("vk_accounts_v1").name in SettingsStore.notBackedUpGlobalKeys)
        assertTrue(mutablePreferencesOf().asMap().isEmpty())
    }
}

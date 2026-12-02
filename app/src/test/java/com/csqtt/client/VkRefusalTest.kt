package com.csqtt.client

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Card p3-vk-refusal-codes (the operator, 2026-11-28): what VK says of an account means the same in «Через API», where
 * the app asks VK, and in «В обход API», where the core does. One table: the account of a dead token, and of a page
 * that is deleted or blocked (18; the operator, 2026-12-01: «Красным, как недействительный»), is marked in the list
 * and unselected (card p3-vk-phone-account), and the stop asks for another account; an account to confirm (17) stays
 * as it is, and says what to do.
 */
class VkRefusalTest {
    /** The six codes, as the table reads them. */
    private val table = mapOf(
        4 to VkRefusal.TokenDead, 5 to VkRefusal.TokenDead, 27 to VkRefusal.TokenDead, 28 to VkRefusal.TokenDead,
        17 to VkRefusal.ConfirmNeeded, 18 to VkRefusal.Blocked,
    )

    @Test
    fun `VK's six answers about the account, and no other code`() {
        for (code in -1..3700) assertEquals("code $code", table[code], VkRefusal.of(code))
        // what passes by itself is asked again: flood control, too many requests, a captcha, a server error
        for (code in listOf(1, 6, 9, 10, 14, 29)) assertNull("code $code", VkRefusal.of(code))
    }

    @Test
    fun `a dead token and a blocked page unselect their account, and an account to confirm stays`() {
        assertTrue(VkRefusal.TokenDead.dead)
        // the operator, 2026-12-01: 18 «Красным, как недействительный»; on 17 never
        assertTrue(VkRefusal.Blocked.dead)
        assertFalse(VkRefusal.ConfirmNeeded.dead)
        assertEquals(setOf(4, 5, 18, 27, 28), (-1..3700).filter { VkRefusal.of(it)?.dead == true }.toSet())
        // no account to ask with is no answer of VK's: nothing to mark
        assertFalse(VkRefusal.NoAccount.dead)
        assertFalse(VkRefusal.NotSelected.dead)
        for (code in -1..3700) assertFalse("code $code", VkRefusal.of(code) in setOf(VkRefusal.NoAccount, VkRefusal.NotSelected))
    }

    @Test
    fun `each says what to do, and a link's token is its owner's to renew`() {
        assertEquals("VK не принял аккаунт: выберите другой аккаунт VK", VkRefusal.TokenDead.cause)
        assertEquals("Войдите в VK заново", VkRefusal.NoAccount.cause)
        // accounts on the phone and none selected (the operator, 2026-12-01: «Выберите аккаунт VK»)
        assertEquals("Выберите аккаунт VK", VkRefusal.NotSelected.cause)
        assertEquals("VK требует подтвердить аккаунт: откройте VK и подтвердите вход", VkRefusal.ConfirmNeeded.cause)
        // a blocked page stops the run in the dead token's words (the operator, 2026-12-01: «Как у недействительного»)
        assertEquals(VkRefusal.TokenDead.cause, VkRefusal.Blocked.cause)
        for (refusal in VkRefusal.entries) {
            assertEquals(refusal.cause, StopCause.vkCallsNotCreated(refusal, tokenFromLink = false))
            assertEquals(StopCause.LINK_TOKEN_EXPIRED, StopCause.vkCallsNotCreated(refusal, tokenFromLink = true))
            // stored and announced as it is: the mask leaves it alone, so the screen finds it again by its text
            assertEquals(refusal.cause, StopCause.masked(refusal.cause, listOf("AbCdEfGh12345678ijklmn")))
        }
        // VK said nothing of the account: no instruction to give, with a link or without
        assertEquals(StopCause.VK_CALLS_NOT_CREATED, StopCause.vkCallsNotCreated(null, tokenFromLink = false))
        assertEquals(StopCause.VK_CALLS_NOT_CREATED, StopCause.vkCallsNotCreated(null, tokenFromLink = true))
    }

    @Test
    fun `the log's line names the reason and the instruction`() {
        assertEquals("[ERR] Токен VK недействителен · выберите другой аккаунт VK", VkRefusal.TokenDead.logLine)
        assertEquals("[ERR] ${StopCause.VK_SIGN_IN_AGAIN}", VkRefusal.NoAccount.logLine)
        assertEquals("[ERR] ${StopCause.VK_CHOOSE_ACCOUNT}", VkRefusal.NotSelected.logLine)
        assertEquals("[ERR] ${StopCause.VK_CONFIRM_ACCOUNT}", VkRefusal.ConfirmNeeded.logLine)
        // the stop's words are the dead token's; which of the two it was stays in «Логи»
        assertEquals("[ERR] Аккаунт VK удалён или заблокирован · выберите другой аккаунт VK", VkRefusal.Blocked.logLine)
        assertEquals("each refusal has a line of its own", VkRefusal.entries.size, VkRefusal.entries.map { it.logLine }.toSet().size)
    }

    @Test
    fun `a sign-in is offered where it is the way out`() {
        // a dead token, a blocked page: the account stays on the phone, and the list is where another is picked — not a sign-in
        for (refusal in listOf(VkRefusal.TokenDead, VkRefusal.Blocked)) {
            assertFalse(refusal.name, StopCause.signInHelps(refusal.cause))
            assertTrue(refusal.name, StopCause.accountChoiceHelps(refusal.cause))
        }
        // accounts on the phone and none selected: the list too, and no sign-in
        assertTrue(StopCause.accountChoiceHelps(VkRefusal.NotSelected.cause))
        assertFalse(StopCause.signInHelps(VkRefusal.NotSelected.cause))
        for (refusal in listOf(VkRefusal.ConfirmNeeded, VkRefusal.NoAccount)) assertFalse(refusal.name, StopCause.accountChoiceHelps(refusal.cause))
        assertTrue("no account on the phone: a sign-in gives one", StopCause.signInHelps(VkRefusal.NoAccount.cause))
        // the cause a build before this one stored for a blocked page reads as it was, and offers no sign-in
        assertFalse(StopCause.signInHelps("Аккаунт VK удалён или заблокирован: войдите в другой аккаунт"))
        assertFalse("to confirm is done at VK, not by a new sign-in", StopCause.signInHelps(VkRefusal.ConfirmNeeded.cause))
        for (cause in listOf(StopCause.LINK_TOKEN_EXPIRED, StopCause.VK_CALLS_NOT_CREATED, StopCause.NO_HASHES_LEFT, "")) {
            assertFalse(cause, StopCause.signInHelps(cause))
        }
    }

    @Test
    fun `calls VK refused the account at are another account's to make`() {
        // what «go on with the stored account» asks of an attempt (RunKeeps.mint's question, as the service puts it)
        for (refusal in VkRefusal.entries) {
            assertEquals(refusal, VkAutoCallsManager.StartAttempt(null, refusal).refusedWith)
            // calls were made: there is nothing to take over
            assertNull(VkAutoCallsManager.StartAttempt(VkAutoCallsManager.StartResult("h", 1, 1), refusal).refusedWith)
        }
        // a failure that may pass is asked again by the same account, later
        assertNull(VkAutoCallsManager.StartAttempt(null, error = "timeout").refusedWith)
    }

    @Test
    fun `an empty pool says what VK said of the account, and with no account that a sign-in is needed`() {
        val account = "vk1.a." + "A".repeat(40)
        for (refusal in VkRefusal.entries) {
            assertEquals(refusal, emptyPoolRefusal(refusal, account))
            assertEquals(refusal, emptyPoolRefusal(refusal, ""))
        }
        // nobody to ask: no account is selected, and no account is called refused
        assertEquals(VkRefusal.NoAccount, emptyPoolRefusal(null, ""))
        assertEquals(VkRefusal.NoAccount, emptyPoolRefusal(null, "  "))
        // a failure that may pass (flood control, the network) with an account to ask again: no word of the account,
        // so the run waits and asks again instead of stopping with «Войдите в VK заново»
        assertNull(emptyPoolRefusal(null, account))
    }

    @Test
    fun `a deletion waits while a tunnel is on, being started or paused on its Wi-Fi, and not while it stops`() {
        fun waits(running: Boolean = false, starting: Boolean = false, paused: Boolean = false, stopping: Boolean = false) =
            RunKeeps.deletionWaits(running, starting, paused, stopping)
        assertFalse(waits())
        assertTrue(waits(running = true))
        assertTrue(waits(starting = true))
        // the operator, 2026-11-28: a tunnel paused on its Wi-Fi comes back by itself — «Make it wait»
        assertTrue(waits(paused = true))
        // the run is ending: a deletion is asked about
        assertFalse(waits(running = true, stopping = true))
        assertFalse(waits(starting = true, stopping = true))
        assertFalse(waits(stopping = true))
        // the pause's own stop of the tunnel reads as «stopping» for its few seconds, and is no ending: the tunnel
        // comes back from it (the verify's N1)
        assertTrue(waits(paused = true, stopping = true))
        assertTrue(waits(running = true, paused = true, stopping = true))
        // …also a pause that arrives while a start is in flight (the phone is on a Wi-Fi it pauses on): the same stop
        assertTrue(waits(starting = true, paused = true, stopping = true))
    }

    @Test
    fun `the core's word is read by the same table`() {
        for ((code, refusal) in table) assertEquals(refusal, VkRefusal.ofEvent("VK_ACCOUNT_$code"))
        for (other in listOf("VK_ACCOUNT_6", "VK_ACCOUNT_", "VK_ACCOUNT_x", "VK_ACCOUNT_18x", "VK_ACCOUNT_-5", "VK_ACCOUNT_-18", "XVK_ACCOUNT_18", "FATAL_AUTH", "18", "")) {
            assertNull(other, VkRefusal.ofEvent(other))
        }
    }

    @Test
    fun `the core holds the same six codes`() {
        val core = listOf(File("rust-client/vk_js_calls.rs"), File("../rust-client/vk_js_calls.rs")).first(File::isFile).readText()
        val listed = Regex("""matches!\(code, ([0-9 |]+)\)""").findAll(core).map { it.groupValues[1] }.toList()
        assertEquals("one list of account codes in the core", 1, listed.size)
        assertEquals(table.keys.sorted(), listed.single().split("|").map { it.trim().toInt() }.sorted())
        // and it names them in its ERROR event as the app reads them
        assertTrue(core.contains("""format!("VK_ACCOUNT_{}", self.code)"""))
    }
}

package com.csqtt.client

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Card p3-vk-run-account: a run keeps what it started with. VK refusing the run's own account, the run goes on with the
 * account stored by now when that is another (the operator, 2026-11-28), at the exit of the core that said so. Card
 * p3-vk-account-entry: both ways run on the phone's account, and an account is named by its KEY in the phone's list.
 */
class RunKeepsTest {
    private val own = "777"
    private val other = "888"

    // ---- VK refuses the run's own account

    @Test
    fun `VK refusing the run's own account, the run goes on with another one stored by now`() {
        assertEquals(other, RunKeeps.next(refused = own, stored = other))
        // nothing selected: the refused account was the selected one and went with the refusal
        assertNull(RunKeeps.next(refused = own, stored = ""))
        assertNull(RunKeeps.next(refused = own, stored = " "))
        // the same account: no other to go on with, the run ends as it always did, and no second try is made
        assertNull(RunKeeps.next(refused = own, stored = own))
    }

    // ---- the core says its account is refused (both ways)

    private val word = "Аккаунт VK недоступен: вход в аккаунт VK больше не действует — войдите в VK заново (API 5: User authorization failed)"

    private fun fatal(code: String, message: String = word) = RunKeeps.onFatal(code, message)

    @Test
    fun `the core's refused account is held for the exit, in both ways`() {
        val codes = mapOf(
            "VK_ACCOUNT_4" to VkRefusal.TokenDead, "VK_ACCOUNT_5" to VkRefusal.TokenDead, "VK_ACCOUNT_27" to VkRefusal.TokenDead,
            "VK_ACCOUNT_28" to VkRefusal.TokenDead, "VK_ACCOUNT_17" to VkRefusal.ConfirmNeeded, "VK_ACCOUNT_18" to VkRefusal.Blocked,
        )
        for ((code, refusal) in codes) {
            assertEquals(code, CoreFatal.Hold(refusal), fatal(code))
        }
    }

    @Test
    fun `any other fatal word of the core ends the run with what the core said`() {
        // VK_CAPTCHA is not fatal (the core sends it so); were it, it would be a plain stop, never a refused account
        for (code in listOf("", "FATAL_AUTH", "DEVICE_LIMIT", "ACCOUNT_5", "XVK_ACCOUNT_5", "VK_ACCOUNT_6", "VK_ACCOUNT_", "VK_CAPTCHA")) {
            assertEquals(code, CoreFatal.Stop(word), fatal(code))
        }
        // the server's device limit keeps its own cause
        val limit = "FATAL_AUTH: достигнут лимит устройств для этого пароля"
        assertEquals(CoreFatal.Stop(StopCause.DEVICE_LIMIT), fatal("FATAL_AUTH", message = limit))
    }

    private fun exit(
        refused: VkRefusal? = VkRefusal.TokenDead, wanted: Boolean = true, fatal: Boolean = false, runAccount: String = own, stored: String = other,
    ) = RunKeeps.atExit(refused, wanted, fatal, runAccount, stored)

    @Test
    fun `the exit of a core whose account VK refused goes on with the stored account`() {
        // a dead token is marked — the run's own, the refused one, never the account the run goes on with
        assertEquals(AccountExit.GoOn(other, dead = own), exit())
        assertEquals(AccountExit.GoOn(own, dead = other), exit(runAccount = other, stored = own))
        // a blocked page is marked as a dead token is (the operator, 2026-12-01)
        assertEquals(AccountExit.GoOn(other, dead = own), exit(refused = VkRefusal.Blocked))
        // an account to confirm goes on the same, and is not marked (the operator, 2026-11-28)
        assertEquals(AccountExit.GoOn(other, dead = null), exit(refused = VkRefusal.ConfirmNeeded))
    }

    @Test
    fun `with no other account the run stops with what VK said`() {
        for (stored in listOf(own, "", "  ")) {
            assertEquals(AccountExit.Stop("VK не принял аккаунт: выберите другой аккаунт VK", dead = own), exit(stored = stored))
            assertEquals(
                AccountExit.Stop("VK требует подтвердить аккаунт: откройте VK и подтвердите вход", dead = null),
                exit(refused = VkRefusal.ConfirmNeeded, stored = stored),
            )
            // a blocked page: the dead token's words, and its account marked
            assertEquals(
                AccountExit.Stop("VK не принял аккаунт: выберите другой аккаунт VK", dead = own),
                exit(refused = VkRefusal.Blocked, stored = stored),
            )
        }
    }

    @Test
    fun `the run goes on once - the stored account refused too stops it`() {
        // after a go-on the stored account is the run's own: the same exit again finds no other
        val first = exit(runAccount = own, stored = other) as AccountExit.GoOn
        assertEquals(AccountExit.Stop("VK не принял аккаунт: выберите другой аккаунт VK", dead = other), exit(runAccount = first.account, stored = other))
    }

    @Test
    fun `an exit that is not the word's to decide decides nothing, and marks nothing`() {
        // the core said no such word: an ordinary exit
        assertEquals(AccountExit.None, exit(refused = null))
        // the run is no longer wanted: a stop, a switch
        assertEquals(AccountExit.None, exit(wanted = false))
        // another cause ended it meanwhile: the first cause is the one that counts
        assertEquals(AccountExit.None, exit(fatal = true))
        assertEquals(AccountExit.None, exit(fatal = true, stored = own))
        assertNull(AccountExit.None.dead)
    }

    @Test
    fun `the exit of a core the run answers with another account does not count as a crash`() {
        fun plan(accountChange: Boolean, streak: Int) = exitPlan(
            wantsRestart = true, fatal = false, canRestart = true, uptimeMs = 400L, streak = streak,
            offline = false, stableMs = 30_000L, accountChange = accountChange,
        )
        // the core ended within half a second, as it does when VK refuses its account: with another account to go on
        // with, the count of early exits stays, and the run restarts and keeps its calls
        assertEquals(ExitPlan(nextStreak = 3, crashLoop = false, restarts = true, endCalls = false), plan(accountChange = true, streak = 3))
        // also the eighth early exit in a row, which otherwise ends the run
        val last = CRASH_LOOP_STOP_STREAK - 1
        assertEquals(ExitPlan(last, crashLoop = false, restarts = true, endCalls = false), plan(accountChange = true, streak = last))
        assertEquals(ExitPlan(CRASH_LOOP_STOP_STREAK, crashLoop = true, restarts = false, endCalls = true), plan(accountChange = false, streak = last))
    }

    @Test
    fun `the log names the change of account in one line for both modes`() {
        assertEquals("[VK] Аккаунт туннеля отклонён VK · продолжаем с выбранным аккаунтом", RunKeeps.NEXT_LOG)
    }
}

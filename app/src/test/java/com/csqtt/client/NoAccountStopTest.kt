package com.csqtt.client

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * «Главная»'s card of a start refused for no VK account (card p3-vk-account-entry, plan §3.4): it goes once the phone has a
 * selected account — the sign-in it asked for is done (the operator, 2026-12-03, on the built app: «I logged in, it said
 * "Аккаунт подключён", but I still see the login to vk message on the main screen»).
 */
class NoAccountStopTest {
    private fun cards(reason: String, selected: Boolean) =
        homeNotices(ConnectionState.Failed(reason), true, null, false, null, accountSelected = selected).filterIsInstance<HomeNotice.Stopped>().size

    @Test
    fun `a stop for no account, or none selected, goes once an account is selected`() {
        assertEquals(1, cards(StopCause.VK_SIGN_IN, selected = false))
        assertEquals(0, cards(StopCause.VK_SIGN_IN, selected = true))
        assertEquals(1, cards(StopCause.VK_CHOOSE_ACCOUNT, selected = false))
        assertEquals(0, cards(StopCause.VK_CHOOSE_ACCOUNT, selected = true))
    }

    @Test
    fun `every other stop stays until the next start`() {
        for (reason in listOf(StopCause.ALL_HASHES_DEAD, StopCause.NO_HASHES, StopCause.VK_ACCOUNT_REFUSED, StopCause.PASSWORD_REFUSED)) {
            assertEquals(reason, 1, cards(reason, selected = true))
        }
    }
}

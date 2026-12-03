package com.csqtt.client

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A start refused for no VK account (card p3-vk-account-entry, plan §3.4) is a stop a selected account ends (the operator,
 * 2026-12-03, on the built app: «I logged in, it said "Аккаунт подключён", but I still see the login to vk message on the
 * main screen»). The stop itself ends where it is held (TunnelManager.endStopAnAccountResolves, from CsqttApplication) —
 * «Главная» shows what the state is and filters nothing.
 */
class NoAccountStopTest {
    @Test
    fun `a stop for no account, or none selected, is one a selected account ends`() {
        assertTrue(StopCause.accountResolves(StopCause.VK_SIGN_IN))
        assertTrue(StopCause.accountResolves(StopCause.VK_CHOOSE_ACCOUNT))
    }

    @Test
    fun `every other stop stays until the next start`() {
        for (reason in listOf(StopCause.ALL_HASHES_DEAD, StopCause.NO_HASHES, StopCause.VK_ACCOUNT_REFUSED, StopCause.PASSWORD_REFUSED, StopCause.VK_CONFIRM_ACCOUNT)) {
            assertFalse(reason, StopCause.accountResolves(reason))
        }
    }

    @Test
    fun `Home shows the stop while it is the state, whatever the account`() {
        fun cards(selected: Boolean) =
            homeNotices(ConnectionState.Failed(StopCause.VK_SIGN_IN), true, null, false, null, accountSelected = selected)
                .filterIsInstance<HomeNotice.Stopped>().size
        assertEquals(1, cards(selected = false))
        assertEquals(1, cards(selected = true))
    }
}

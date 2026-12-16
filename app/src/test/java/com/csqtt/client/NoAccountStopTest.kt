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
    fun `a stop for no account, none selected, or a refused account is one a selected account ends`() {
        assertTrue(StopCause.accountResolves(StopCause.VK_SIGN_IN))
        assertTrue(StopCause.accountResolves(StopCause.VK_CHOOSE_ACCOUNT))
        // the operator, 2026-12-03, of the refused account's card: «End the stop»
        assertTrue(StopCause.accountResolves(StopCause.VK_ACCOUNT_REFUSED))
    }

    @Test
    fun `every other stop stays until the next start`() {
        for (reason in listOf(StopCause.ALL_HASHES_DEAD, StopCause.NO_HASHES, StopCause.PASSWORD_REFUSED, StopCause.VK_CONFIRM_ACCOUNT)) {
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

    @Test
    fun `with no account on the phone Home says so before a tap - with the link on the first run - and not over its own stop`() {
        fun notices(state: ConnectionState, linkMissing: Boolean, noAccount: Boolean) =
            homeNotices(state, true, null, linkMissing, null, noAccount = noAccount)
                .filter { it == HomeNotice.NeedLink || it == HomeNotice.NeedAccount || it == HomeNotice.NeedLinkAndAccount }
        assertEquals(listOf(HomeNotice.NeedLinkAndAccount), notices(ConnectionState.Idle, linkMissing = true, noAccount = true))
        assertEquals(listOf(HomeNotice.NeedLink), notices(ConnectionState.Idle, linkMissing = true, noAccount = false))
        assertEquals(listOf(HomeNotice.NeedAccount), notices(ConnectionState.Idle, linkMissing = false, noAccount = true))
        assertEquals(emptyList<HomeNotice>(), notices(ConnectionState.Idle, linkMissing = false, noAccount = false))
        // a start refused for no account (the tile, the widget) says it in its own card: the standing one would repeat it
        assertEquals(emptyList<HomeNotice>(), notices(ConnectionState.Failed(StopCause.VK_SIGN_IN), linkMissing = false, noAccount = true))
        // another stop leaves it said
        assertEquals(listOf(HomeNotice.NeedAccount), notices(ConnectionState.Failed(StopCause.NO_HASHES), linkMissing = false, noAccount = true))
    }

    @Test
    fun `nothing of what is missing is said before the account list is read`() {
        // the review of 4b72f5a, F2: a cold first run showed «Нужна ссылка» for a frame, then «Чтобы подключиться»
        val said = homeNotices(ConnectionState.Idle, true, null, true, null, noAccount = null)
            .filter { it == HomeNotice.NeedLink || it == HomeNotice.NeedAccount || it == HomeNotice.NeedLinkAndAccount }
        assertEquals(emptyList<HomeNotice>(), said)
    }
}

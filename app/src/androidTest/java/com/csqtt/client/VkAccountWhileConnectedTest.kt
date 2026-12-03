package com.csqtt.client

import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isSelected
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onLast
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.BeforeClass
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * «Аккаунты VK» with the tunnel on (card p3-vk-run-account; the operator, 2026-11-27 «Pick/paste allowed» and 2026-11-28
 * «Allow sign-in, keep deletion guarded»). A run keeps the VK account it started with, so another saved account is
 * picked, a token is pasted and a new sign-in is opened while it runs, each stored for the next connection. What says
 * so is the apply bar, on the sheet's own foot since the sheet covers the tabs, and the line under the list that names
 * the account the tunnel is on now (card p3-apply-bar; the operator, 2026-11-28: «The same bar on the sheet») — not a
 * message that goes after four seconds, and not a line that stood there before anything was touched. A deletion asks
 * for the tunnel to be stopped, on whichever profile it is: the accounts are the phone's, and the run would go on using
 * an account the phone no longer has. Not while it stops. And a deletion takes the account from the phone (card
 * p3-vk-refusal-codes; the operator, 2026-11-28). The selected account is the phone's, one for every connection (card
 * p3-vk-phone-account; the operator, 2026-12-01): a pick made from one profile's sheet is every profile's, and waits for
 * a tunnel on whichever profile.
 */
@RunWith(AndroidJUnit4::class)
class VkAccountWhileConnectedTest {
    companion object {
        @JvmStatic
        @BeforeClass
        fun noSystemPromptsOverTheApp() = ShellTestKit.noSystemPromptsOverTheApp()

        private const val SLOT = 21
        private const val OTHER = 24
        private const val FIRST = "910000001"
        private const val SECOND = "910000002"
        private const val STANDING = "Туннель включён: изменения применятся при следующем подключении."
        private const val NEXT = "Аккаунт применится при следующем подключении"
        private const val NOW_SECOND = "Сейчас: Аккаунт 2 · id $SECOND"
        private const val STOP_TO_DELETE = "Чтобы удалить аккаунт, остановите туннель"
        private const val DELETE_QUESTION = "Удалить аккаунт VK?"
        private const val SIGN_IN = "Войдите в аккаунт VK"
        private const val REMOVED = "Аккаунт VK удалён с этого телефона"
    }

    @get:Rule
    val compose = createEmptyComposeRule()

    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val store by lazy { SettingsStore(context) }
    private val slot by lazy { SettingsStore(context, ProfileScope.Fixed(SLOT)) }
    private val other by lazy { SettingsStore(context, ProfileScope.Fixed(OTHER)) }
    private fun token(tail: Char) = "vk1.a." + tail.toString().repeat(40)

    // an owner on «Свой звонок» with two accounts signed in on the phone, on the second of them
    private var answeredBefore = false

    @Before
    fun twoAccounts() = runBlocking {
        // the question before the first sign-in is RiskDialogSurvivesTest's: answered here
        answeredBefore = store.autoJsRiskAcknowledged.first()
        store.saveAutoJsRiskAcknowledged(true)
        store.clearProfile(SLOT)
        store.clearProfile(OTHER)
        store.pickConnection(SLOT)
        store.saveCsqttLinkMode(false)
        slot.saveVkAccess(VkAccess.Around)
        slot.saveVkAccessToken(token('a'), FIRST)
        slot.saveVkAccessToken(token('b'), SECOND)
    }

    @After
    fun restore(): Unit = runBlocking {
        ShellTestKit.tunnelOff()
        TunnelManager.autoPausedForWifi.value = false
        TunnelManager.stopping.value = false
        slot.removeVkAccount(FIRST)
        slot.removeVkAccount(SECOND)
        slot.removeVkAccount(VkAccounts.tokenKey(token('c')))
        store.pickConnection(0)
        store.deleteProfile(SLOT)
        store.deleteProfile(OTHER)
        store.saveAutoJsRiskAcknowledged(answeredBefore)
    }

    private fun count(text: String): Int = compose.onAllNodes(hasText(text)).fetchSemanticsNodes().size
    private fun shown(text: String, substring: Boolean = false): Boolean =
        compose.onAllNodes(hasText(text, substring = substring)).fetchSemanticsNodes().isNotEmpty()

    /** Whether a row with [text] is read to TalkBack as one item that is the selected one. */
    private fun saidSelected(text: String): Boolean =
        compose.onAllNodes(hasText(text, substring = true) and isSelected()).fetchSemanticsNodes().isNotEmpty()

    private fun account(): String = runBlocking { slot.vkAccessTokenUserId.first() }
    private fun stored(): String = runBlocking { slot.vkAccessToken.first() }
    private fun accounts(): List<String> = runBlocking { slot.vkAccounts.first() }.map { it.key }.filter { it == FIRST || it == SECOND }.sorted()

    /**
     * An account's row in the list, by its own line — the id and how it came (card p3-vk-account-entry: «постоянный
     * токен» went; the operator, 2026-12-03: «через вход, через токен»): «Сейчас: … id …» names an account too, and is no row.
     */
    private fun row(id: String) = compose.onNodeWithText("id $id · через токен")

    /** The apply bars on screen: the one over the tabs, and with a sheet open the one on its foot too. */
    private fun bars(): Int = count(ShellTestKit.BAR)

    private fun tapTheLastTrash() =
        compose.onAllNodes(hasContentDescription("Удалить", substring = true)).onLast().performScrollTo().performClick()

    @Test
    fun anAccountIsTakenForTheNextConnectionAndADeletionWaitsForTheStop() {
        ActivityScenario.launch(MainActivity::class.java).use {
            compose.waitUntil(10_000) { shown("Туннель") }
            compose.onNodeWithText("Туннель").performClick()
            compose.waitUntil(10_000) { shown("Аккаунт VK") }

            // the tunnel on for this profile, on the account the profile holds: nothing waits, and nothing is said of
            // a change that was not made — on the tab or on the sheet
            ShellTestKit.tunnelOn(SLOT, account = SECOND)
            compose.waitForIdle()
            compose.onNodeWithText("Аккаунт VK").performScrollTo().performClick()
            compose.waitUntil(5_000) { shown("Аккаунты VK") && shown("id $FIRST", substring = true) }
            assertEquals(0, bars())
            assertFalse(shown(STANDING))
            assertFalse(shown("Сейчас", substring = true))
            assertEquals(SECOND, account())

            // the other account, saved on this phone: taken, for the next connection. The sheet says which account the
            // tunnel is on, and carries the bar on its own foot (the tab's is under it); the tab's row says it too
            row(FIRST).performScrollTo().performClick()
            compose.waitUntil(5_000) { account() == FIRST }
            compose.waitUntil(5_000) { shown(NOW_SECOND) && bars() == 2 }
            compose.waitUntil(5_000) { shown("Сейчас: id $SECOND") }
            assertEquals(token('a'), stored())
            assertFalse("the message that went after four seconds", shown(NEXT))
            // the chosen account is its row alone, with no mark and no word: TalkBack hears it from the row
            compose.waitUntil(5_000) { saidSelected("id $FIRST") }
            assertFalse(saidSelected("id $SECOND"))

            // a deletion would leave the running tunnel on an account the phone no longer has: it waits for the stop,
            // nothing is asked and nothing goes
            tapTheLastTrash()
            compose.waitUntil(5_000) { shown(STOP_TO_DELETE) }
            assertFalse(shown(DELETE_QUESTION))
            assertEquals(listOf(FIRST, SECOND), accounts())
            assertEquals(FIRST, account())

            // a token pasted by hand: stored, for the next connection — the tunnel is still on the second account
            compose.onAllNodes(hasSetTextAction()).onLast().performScrollTo().performTextReplacement(token('c'))
            compose.onNodeWithText("Подключить").performScrollTo().performClick()
            compose.waitUntil(5_000) { stored() == token('c') }
            compose.waitUntil(5_000) { shown("Аккаунт VK подключён") }
            assertFalse(shown(NEXT))
            assertEquals(2, bars())
            assertTrue(shown(NOW_SECOND))
            // a token pasted with no address around it names no id: it is an account of the list all the same, the
            // chosen one, and the two signed in to stay beside it
            compose.waitUntil(5_000) { saidSelected("через токен") }
            assertFalse(saidSelected("id $FIRST"))
            assertEquals(listOf(FIRST, SECOND), accounts())

            // a new sign-in is opened with the tunnel on: the run keeps the account it started with, whatever is signed
            // in to meanwhile
            compose.onNodeWithText("Войти в другой аккаунт").performScrollTo().performClick()
            compose.waitUntil(10_000) { shown(SIGN_IN) }
            compose.onAllNodes(hasContentDescription("Закрыть")).onLast().performClick()
            compose.waitUntil(5_000) { !shown(SIGN_IN) }
            assertEquals(token('c'), stored())

            // the account the tunnel is on, picked back: nothing waits any more, and both bars and the line go
            row(SECOND).performScrollTo().performClick()
            compose.waitUntil(5_000) { account() == SECOND }
            compose.waitUntil(5_000) { bars() == 0 && !shown("Сейчас", substring = true) }

            // the tunnel on for ANOTHER profile, on the second account: the account is the phone's, so the one taken
            // here waits for that tunnel too — the line and the bar say so on this profile's sheet. And a deletion
            // waits: that tunnel may be on the one to delete
            ShellTestKit.tunnelOff()
            runBlocking { other.saveVkAccess(VkAccess.Around) }
            ShellTestKit.tunnelOn(OTHER, account = SECOND)
            row(FIRST).performScrollTo().performClick()
            compose.waitUntil(5_000) { account() == FIRST }
            assertEquals("one account for every connection", token('a'), runBlocking { other.vkAccessToken.first() })
            compose.waitUntil(5_000) { shown(NOW_SECOND) && bars() == 2 }
            // and the form's row, of that other profile's tunnel
            compose.waitUntil(5_000) { shown("Сейчас: id $SECOND") }

            // a tunnel on the token pasted with no id: the row names no id for it — the list's own key for such a
            // token is never shown (the review's F1) — and the sheet says which row it is
            ShellTestKit.tunnelOff()
            ShellTestKit.tunnelOn(OTHER, account = VkAccounts.tokenKey(token('c')))
            compose.waitUntil(5_000) { shown("Сейчас: Аккаунт 3") && shown("Сейчас: прежний аккаунт") }
            assertFalse(shown("Сейчас: id t", substring = true))
            ShellTestKit.tunnelOff()
            ShellTestKit.tunnelOn(OTHER, account = SECOND)
            compose.waitUntil(5_000) { shown(NOW_SECOND) }
            compose.waitUntil(8_000) { !shown(STOP_TO_DELETE) }
            tapTheLastTrash()
            compose.waitUntil(5_000) { shown(STOP_TO_DELETE) }
            assertFalse(shown(DELETE_QUESTION))
            assertEquals(listOf(FIRST, SECOND), accounts())

            // while that tunnel stops it is no longer asked for: the run is ending, and a deletion is asked about
            TunnelManager.stopping.value = true
            tapTheLastTrash()
            compose.waitUntil(5_000) { shown(DELETE_QUESTION) }
            compose.onNodeWithText("Отмена").performClick()
            compose.waitUntil(5_000) { !shown(DELETE_QUESTION) }
            TunnelManager.stopping.value = false

            // a tunnel paused on its Wi-Fi comes back by itself, and would then find its account gone: a deletion waits
            // for it as for one that is on (the operator, 2026-11-28: «Make it wait»)
            ShellTestKit.tunnelOff()
            TunnelManager.autoPausedForWifi.value = true
            compose.waitUntil(8_000) { !shown(STOP_TO_DELETE) }
            tapTheLastTrash()
            compose.waitUntil(5_000) { shown(STOP_TO_DELETE) }
            assertFalse(shown(DELETE_QUESTION))
            assertEquals(listOf(FIRST, SECOND), accounts())
            // and in the seconds in which the pause itself stops the tunnel, which read as «stopping»: it waits still
            TunnelManager.stopping.value = true
            compose.waitUntil(8_000) { !shown(STOP_TO_DELETE) }
            tapTheLastTrash()
            compose.waitUntil(5_000) { shown(STOP_TO_DELETE) }
            assertFalse(shown(DELETE_QUESTION))
            TunnelManager.stopping.value = false
            TunnelManager.autoPausedForWifi.value = false

            // the tunnel off: a pick is a pick
            ShellTestKit.tunnelOff()
            row(SECOND).performScrollTo().performClick()
            compose.waitUntil(5_000) { account() == SECOND }
            compose.waitForIdle()
            Thread.sleep(300)
            assertEquals(0, bars())
            assertEquals(token('b'), stored())

            // «Удалить» takes the account from the phone, as its message says: from the list, and — it was the selected
            // one — from every connection: none is selected after it, and the app picks no other by itself
            assertEquals(token('b'), runBlocking { other.vkAccessToken.first() })
            val second = runBlocking { slot.vkAccounts.first() }.indexOfFirst { it.key == SECOND } + 1
            compose.onNode(hasContentDescription("Удалить: Аккаунт $second")).performScrollTo().performClick()
            compose.waitUntil(5_000) { shown(DELETE_QUESTION) }
            compose.onNodeWithText("Удалить").performClick()
            compose.waitUntil(5_000) { shown(REMOVED) }
            compose.waitUntil(5_000) { accounts() == listOf(FIRST) }
            assertEquals("", stored())
            assertEquals("", account())
            assertEquals("every connection", "", runBlocking { other.vkAccessToken.first() })
            assertEquals("", runBlocking { other.vkAccessTokenUserId.first() })
            // a pick of the account that is left works as before
            row(FIRST).performScrollTo().performClick()
            compose.waitUntil(5_000) { stored() == token('a') }

            // the account of the token pasted with no id is deleted as any other of the list: by its own row's
            // «Удалить». The account signed in to is not touched, and stays the selected one
            val pasted = runBlocking { slot.vkAccounts.first() }.indexOfFirst { it.key == VkAccounts.tokenKey(token('c')) } + 1
            assertTrue("it stayed in the list through the picks of other accounts", pasted > 0)
            // the message has «Вернуть» since card p3-list-notes, and one with a button stays 8 s of the test's clock
            compose.waitUntil(20_000) { !shown(REMOVED) }
            compose.onNode(hasContentDescription("Удалить: Аккаунт $pasted")).performScrollTo().performClick()
            compose.waitUntil(5_000) { shown(DELETE_QUESTION) }
            compose.onNodeWithText("Удалить").performClick()
            compose.waitUntil(5_000) { shown(REMOVED) }
            compose.waitUntil(5_000) { runBlocking { slot.vkAccounts.first() }.map { it.key } .none { it == VkAccounts.tokenKey(token('c')) } }
            assertEquals("the listed account is as it was", listOf(FIRST), accounts())
            assertEquals(token('a'), stored())
        }
    }
}

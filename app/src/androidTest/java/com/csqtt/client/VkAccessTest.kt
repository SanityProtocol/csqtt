package com.csqtt.client

import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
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
import com.csqtt.client.ui.legacy.utils.formatCsqttLink
import com.csqtt.client.ui.shell.Routes
import com.csqtt.client.ui.tunnel.storeSignIn
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.BeforeClass
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Card p3-vk-access (plan §0 items 19 and 20; the operator, 2026-11-29 and 2026-12-01): «Доступ к VK» is one field of
 * three ways on every profile (four until card p3-captcha-more: «Капча» is a row of «Дополнительно» now,
 * CaptchaMoreTest), in the profile's card — an own server's and a link's — with what the chosen way works from under
 * it. The canvas: F-Tunnel, F-TunnelParticipant, F-TunnelParticipantAccount, F-TunnelAccessList, F-TunnelAccessInfo,
 * F-TunnelAccessSignIn, F-TunnelPoolNoAccount, F-TunnelLinkStates.
 */
@RunWith(AndroidJUnit4::class)
class VkAccessTest {
    companion object {
        @JvmStatic
        @BeforeClass
        fun noSystemPromptsOverTheApp() = ShellTestKit.noSystemPromptsOverTheApp()

        private const val OWN = 25
        private const val LINK = 26
        private const val FIELD = "Доступ к VK"
        private const val SIGN_IN = "Войти в VK"
        private const val TOKEN = "Токен"
        private const val PASTE = "Вставить токен"
        private const val ACCOUNT = "Аккаунт VK"
        private const val UNUSED = "Хеши владельца не используются."
        private const val POOL_ALONE = "Подключение идёт через пул, пока в нём есть звонки: без входа в VK новые не создаются."
        private const val REMOVED = "Все хеши владельца убраны"
        private const val ID = "7700077"
        private val WAYS = listOf("По хешам", "Через API", "В обход API")
        private val OWNER = "o".repeat(20)
    }

    @get:Rule
    val compose = createEmptyComposeRule()

    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val store by lazy { SettingsStore(context) }
    private val own by lazy { SettingsStore(context, ProfileScope.Fixed(OWN)) }
    private val link by lazy { SettingsStore(context, ProfileScope.Fixed(LINK)) }
    private var answeredBefore = false
    private var accountsBefore = emptyList<Removed>()

    private fun linkOf(hashes: List<String> = listOf(OWNER), token: String = "") = formatCsqttLink("home.example.net", 56000, "pw", hashes, token)
    private fun token(tail: Char) = "vk1.a." + tail.toString().repeat(40)

    @Before
    fun anOwnServerAndALinkWithNoAccountOnThePhone() = runBlocking {
        answeredBefore = store.autoJsRiskAcknowledged.first()
        // the phone holds no signed-in account: what a test needs of them it signs in itself
        accountsBefore = store.vkAccounts.first().map { store.removeVkAccount(it.key) }
        store.clearProfile(OWN)
        store.clearProfile(LINK)
        store.saveProfileConnectionSettings(OWN, peer = "203.0.113.25", serverPeerPort = 46000, connectionPassword = "pw-twenty-five", workersPerHash = 20)
        own.saveVkHashesOnly("H".repeat(20))
        link.saveCsqttParticipantLink(linkOf())
        store.pickConnection(OWN)
    }

    @After
    fun restore(): Unit = runBlocking {
        ShellTestKit.tunnelOff()
        store.pickConnection(0)
        store.deleteProfile(OWN)
        store.deleteProfile(LINK)
        store.vkAccounts.first().forEach { store.removeVkAccount(it.key) }
        // the last one taken comes back first: each comes back onto what its own deletion left
        accountsBefore.asReversed().forEach { store.restoreRemoved(it) }
        store.saveAutoJsRiskAcknowledged(answeredBefore)
    }

    private fun shown(text: String, substring: Boolean = false): Boolean =
        compose.onAllNodes(hasText(text, substring = substring)).fetchSemanticsNodes().isNotEmpty()

    /** Where the one node that says [text] stands, from the top of the screen. */
    private fun top(text: String): Float = compose.onNodeWithText(text).fetchSemanticsNode().boundsInRoot.top
    private fun bounds(text: String) = compose.onNodeWithText(text).fetchSemanticsNode().boundsInRoot

    private fun openTunnel(wait: String = FIELD) {
        compose.waitUntil(10_000) { shown("Туннель") }
        compose.onNodeWithText("Туннель").performClick()
        compose.waitUntil(10_000) { shown(wait) }
    }

    /** The open list's choices, top to bottom, and which of them is marked as the chosen one. */
    private fun menu(): Pair<List<String>, String?> {
        fun name(node: androidx.compose.ui.semantics.SemanticsNode) = node.config.getOrNull(SemanticsProperties.Text)?.joinToString("") { it.text }.orEmpty()
        // a choice says whether it is the chosen one (as the bottom bar's tabs do, which are no choices of this list)
        val items = compose.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsProperties.Selected)).fetchSemanticsNodes()
            .filter { name(it) in WAYS }.sortedBy { it.boundsInRoot.top }
        return items.map(::name) to items.firstOrNull { it.config.getOrNull(SemanticsProperties.Selected) == true }?.let(::name)
    }

    /** Opens the list that shows [current] and picks [label]: the menu's item is the last node with the text. */
    private fun pick(current: String, label: String) {
        compose.onNodeWithText(current).performScrollTo().performClick()
        compose.waitUntil(5_000) { menu().first.size == WAYS.size }
        assertEquals("the list's order", WAYS, menu().first)
        assertEquals(current, menu().second)
        compose.onAllNodes(hasText(label)).onLast().performClick()
    }

    @Test
    fun anOwnServerHasTheFieldInItsCardWithTheThreeWaysAndWhatEachWorksFrom() {
        runBlocking { store.saveAutoJsRiskAcknowledged(true) }
        ActivityScenario.launch(MainActivity::class.java).use {
            openTunnel()
            // «По хешам»: the hashes' button under the field; the two old fields are gone, with their names
            assertTrue(shown("Хеши звонков VK · 1 из 6"))
            for (old in listOf("Режим хешей", "Режим кредов", "Ручной", "Авто API", "Авто ВК")) assertFalse(old, shown(old, substring = true))
            assertTrue("«Дополнительно» no longer names it", shown("SRTP, транспорт, потоки, MTU, отпечаток, капча, TURN-подсети") || shown("Свернуть «Дополнительно»") || shown("MTU"))
            assertTrue(top(FIELD) < top("Хеши звонков VK · 1 из 6"))
            assertTrue(top("Хеши звонков VK · 1 из 6") < top("Дополнительно"))

            // «Капча» is no way, and the card holds none of its settings: they are a row of «Дополнительно»
            for (gone in listOf("Авто капча", "Метод обхода капчи", "Режим обхода")) assertFalse(gone, shown(gone))

            // «Через API» with no account on the phone: the sign-in is one tap, right under the field
            pick("По хешам", "Через API")
            compose.waitUntil(5_000) { runBlocking { own.vkAccess.first() } == VkAccess.Api && shown(SIGN_IN) }
            assertFalse(shown(ACCOUNT))
            assertFalse(shown("Хеши звонков VK", substring = true))
            assertEquals(ConnectionStartBlocker.Hashes, runBlocking { own.startBlocker() })
            // «Токен» beside the button — on the same line, to its right, and TalkBack says what it does — opens the
            // token's field alone (card p3-vk-phone-account; the canvas, F-VkToken): no list, no sentence, no sign-in
            val signInBox = bounds(SIGN_IN)
            val tokenBox = bounds(TOKEN)
            assertTrue("one line", tokenBox.top < signInBox.bottom && signInBox.top < tokenBox.bottom)
            assertTrue("to the right", signInBox.right <= tokenBox.left)
            assertTrue(tokenBox.width < signInBox.width)
            compose.onNode(hasContentDescription(PASTE) and hasText(TOKEN)).assertExists()
            compose.onNodeWithText(TOKEN).performScrollTo().performClick()
            compose.waitUntil(5_000) { shown("Токен VK") && shown("Вставьте токен") }
            assertTrue(shown("Временные токены не принимаются"))
            for (gone in listOf("Аккаунты VK", "Или вставьте токен", "На этом телефоне нет аккаунтов VK.", "Войти в аккаунт VK", "Войти в другой аккаунт")) {
                assertFalse(gone, shown(gone))
            }
            assertEquals("the sign-in is the button behind the sheet, and no second one", 1, compose.onAllNodes(hasText(SIGN_IN)).fetchSemanticsNodes().size)
            // «Готово» only closes
            compose.onNodeWithText("Готово").performScrollTo().performClick()
            compose.waitUntil(5_000) { !shown("Токен VK") && shown(SIGN_IN) }
            assertEquals(emptyList<VkAccounts.Entry>(), runBlocking { store.vkAccounts.first() })
            // a text that is no token says so and stays; a token taken closes the sheet, and the card shows the row
            compose.onNodeWithText(TOKEN).performScrollTo().performClick()
            compose.waitUntil(5_000) { shown("Вставьте токен") }
            compose.onAllNodes(hasSetTextAction()).onLast().performTextReplacement("not-a-token")
            compose.onNodeWithText("Подключить").performScrollTo().performClick()
            compose.waitUntil(5_000) { shown("Это не токен VK и не адрес со страницы входа") }
            assertTrue(shown("Токен VK"))
            compose.onAllNodes(hasSetTextAction()).onLast()
                .performTextReplacement("https://oauth.vk.com/blank.html#access_token=${token('a')}&expires_in=0&user_id=$ID")
            compose.onNodeWithText("Подключить").performScrollTo().performClick()
            compose.waitUntil(5_000) { !shown("Токен VK") && shown(ACCOUNT) && shown("id $ID · подключён") }
            assertFalse(shown(SIGN_IN))
            assertFalse(shown(TOKEN))
            assertNull(runBlocking { own.startBlocker() })
            runBlocking { store.removeVkAccount(ID) }
            compose.waitUntil(5_000) { shown(SIGN_IN) && !shown(ACCOUNT) }

            // «В обход API»: the same two buttons
            pick("Через API", "В обход API")
            compose.waitUntil(5_000) { runBlocking { own.vkAccess.first() } == VkAccess.Around }
            assertTrue(shown(SIGN_IN))
            // ONE account for the phone: signed in to from another profile, it is this connection's too — the row
            // names it, and the profile can start
            runBlocking { link.saveVkAccessToken(token('a'), ID) }
            compose.waitUntil(5_000) { shown(ACCOUNT) && shown("id $ID · подключён") }
            assertFalse(shown(SIGN_IN))
            assertFalse(shown(TOKEN))
            assertFalse("«Не подключён» is said nowhere", shown("Не подключён"))
            assertNull(runBlocking { own.startBlocker() })
            assertEquals(token('a'), runBlocking { link.vkAccessToken.first() })
            // a token with no id is the phone's account too; the row names no id for it
            runBlocking { own.saveVkAccessToken(token('z'), "") }
            compose.waitUntil(5_000) { shown("Подключён") && !shown("id $ID · подключён") }
            assertEquals("", runBlocking { own.vkAccessTokenUserId.first() })
            assertNull(runBlocking { own.startBlocker() })
        }
    }

    @Test
    fun anAccountVkRefusedStaysInTheListInRedAndTheUserPicksAnother() {
        // card p3-vk-phone-account (the operator, 2026-12-01: «keep it, flag red … ask the user to select a different
        // account»; the canvas, F-TunnelAccountChoose, F-VkAccountsRefused)
        val second = "7700078"
        runBlocking {
            store.saveAutoJsRiskAcknowledged(true)
            own.saveVkAccess(VkAccess.Api)
            own.saveVkAccessToken(token('b'), second)
            own.saveVkAccessToken(token('a'), ID)
        }
        ActivityScenario.launch(MainActivity::class.java).use {
            openTunnel()
            compose.waitUntil(5_000) { shown("id $ID · подключён") }
            assertNull(runBlocking { own.startBlocker() })

            // VK calls the selected account's token dead: it stays on the phone, none is selected, and the row says to
            // choose — the two buttons do not come back, the phone still holds accounts
            assertEquals(ID, runBlocking { own.refuseVkToken(token('a')) })
            // a start that asks nobody (the tile, the widget): with accounts on the phone and none selected the list
            // is the way out, not a sign-in (the review's F3; the operator, 2026-12-01: «Выберите аккаунт VK»)
            assertEquals(VkRefusal.NotSelected, runBlocking { VkAutoCallsManager.startAutoCalls(context, "", 20, own) }.refusal)
            assertEquals(VkRefusal.NotSelected, runBlocking { link.noAccountRefusal() })
            compose.waitUntil(5_000) { shown("Выберите аккаунт") }
            assertTrue(shown(ACCOUNT))
            assertFalse(shown(SIGN_IN))
            assertFalse(shown("Не подключён"))
            assertEquals(ConnectionStartBlocker.Hashes, runBlocking { own.startBlocker() })
            assertEquals("", runBlocking { own.vkAccessToken.first() })
            assertEquals("for every connection", "", runBlocking { link.vkAccessToken.first() })

            // the list: the refused account is there, its line says so with the time, and no row is the chosen one
            compose.onNodeWithText(ACCOUNT).performScrollTo().performClick()
            compose.waitUntil(5_000) { shown("Аккаунты VK") && shown("id $ID · VK не принял, ", substring = true) }
            assertTrue(shown("id $second · постоянный токен"))
            assertTrue(compose.onAllNodes(hasText("id ", substring = true) and isSelected()).fetchSemanticsNodes().isEmpty())
            assertEquals(listOf(ID, second), runBlocking { store.vkAccounts.first() }.map { it.key })

            // another account picked: it is the phone's from here, and the refused one keeps its mark
            compose.onNodeWithText("id $second · постоянный токен").performClick()
            compose.waitUntil(5_000) { runBlocking { link.vkAccessToken.first() } == token('b') }
            assertTrue(shown("id $ID · VK не принял, ", substring = true))
            assertNull(runBlocking { own.startBlocker() })

            // the refused one may be picked again, and is then no longer marked
            compose.onNodeWithText("id $ID · VK не принял, ", substring = true).performClick()
            compose.waitUntil(5_000) { runBlocking { own.vkAccessToken.first() } == token('a') && shown("id $ID · постоянный токен") }
            assertFalse(shown("VK не принял", substring = true))

            // the last account deleted from the open list: the sheet has nothing left to show and closes, and the card
            // offers the sign-in and the token again
            runBlocking { store.removeVkAccount(second) }
            compose.waitUntil(5_000) { !shown("id $second", substring = true) }
            compose.onNode(hasContentDescription("Удалить: Аккаунт 1")).performClick()
            compose.waitUntil(5_000) { shown("Удалить аккаунт VK?") }
            compose.onNodeWithText("Удалить").performClick()
            compose.waitUntil(5_000) { !shown("Аккаунты VK") && shown(SIGN_IN) && shown(TOKEN) }
            assertFalse(shown("На этом телефоне нет аккаунтов VK."))
            // and with no account on the phone a start that asks nobody is told to sign in
            assertEquals(VkRefusal.NoAccount, runBlocking { VkAutoCallsManager.startAutoCalls(context, "", 20, own) }.refusal)
        }
    }

    @Test
    fun aStopNamesOnlyTheAccountItWasForAndNoneOnceThatOneIsDeleted() {
        // the verify's N1 of p3-vk-phone-account (the operator, 2026-12-01: «Починить сейчас»): VK had refused another
        // account earlier, which is still in the list, marked; the stop is for the one refused now. That one deleted
        // before the next start, the card names no account — never the earlier one, with its older time
        val earlier = "8800088"
        val layoutBefore = runBlocking { store.homeLayout.first() }
        runBlocking {
            own.saveVkAccess(VkAccess.Api)
            own.saveVkAccessToken(token('b'), earlier)
            own.refuseVkToken(token('b'))
            own.saveVkAccessToken(token('a'), ID)
            own.refuseVkToken(token('a'))
            store.saveHomeLayout(HomeLayout.List)
        }
        try {
            TunnelManager.beginStartRequest(context)
            TunnelManager.starting.value = false
            TunnelManager.recordRunFailure(StopCause.VK_ACCOUNT_REFUSED, context)
            ActivityScenario.launch(MainActivity::class.java).use {
                compose.waitUntil(10_000) { shown("Выбрать аккаунт") && shown("VK не принял аккаунт id $ID. Туннель остановлен сам, ", substring = true) }
                assertFalse(shown("id $earlier", substring = true))
                runBlocking { store.removeVkAccount(ID) }
                compose.waitUntil(5_000) { !shown("VK не принял аккаунт id", substring = true) }
                compose.waitForIdle()
                assertTrue("the stop is still said, with the way to the list", shown("Выберите другой аккаунт VK") && shown("Выбрать аккаунт"))
                assertTrue(shown("Туннель остановлен сам.", substring = true))
                assertFalse("the earlier refusal is not this stop's", shown("id $earlier", substring = true))
            }
            // and the earlier one is in the list still, marked
            assertEquals(listOf(earlier), runBlocking { store.vkAccounts.first() }.filter { it.refusedAt > 0L }.map { it.key })
        } finally {
            TunnelManager.beginStartRequest(context)
            TunnelManager.starting.value = false
            runBlocking { store.saveHomeLayout(layoutBefore) }
        }
    }

    @Test
    fun aStopForARefusedAccountSaysOnHomeToChooseAnotherAndOpensTheList() {
        // the canvas, F-HomeStoppedChoose: what to do, which account VK refused and when, and the way to the list — in
        // both layouts of «Главная»; «Войти в VK» is not what is offered, the phone still holds the account
        val layoutBefore = runBlocking { store.homeLayout.first() }
        runBlocking {
            own.saveVkAccess(VkAccess.Api)
            own.saveVkAccessToken(token('a'), ID)
            own.refuseVkToken(token('a'))
        }
        try {
            for (layout in listOf(HomeLayout.List, HomeLayout.One)) {
                runBlocking { store.saveHomeLayout(layout) }
                TunnelManager.beginStartRequest(context)
                TunnelManager.starting.value = false
                TunnelManager.recordRunFailure(StopCause.VK_ACCOUNT_REFUSED, context)
                ActivityScenario.launch(MainActivity::class.java).use {
                    compose.waitUntil(10_000) { shown("Выбрать аккаунт") }
                    if (layout == HomeLayout.List) {
                        assertTrue(shown("Выберите другой аккаунт VK"))
                        assertTrue(shown("VK не принял аккаунт id $ID. Туннель остановлен сам, ", substring = true))
                    } else {
                        assertTrue(shown(StopCause.VK_ACCOUNT_REFUSED))
                    }
                    assertFalse("$layout", shown(SIGN_IN))
                    compose.onNodeWithText("Выбрать аккаунт").performClick()
                    compose.waitUntil(5_000) { shown("Аккаунты VK") && shown("id $ID · VK не принял, ", substring = true) }
                }
                // the next start, from the tile: VK is not asked, and the stop says to choose an account — its own
                // words in both layouts, the way to the list, no account named and no sign-in offered
                TunnelManager.beginStartRequest(context)
                TunnelManager.starting.value = false
                TunnelManager.recordRunFailure(StopCause.VK_CHOOSE_ACCOUNT, context)
                ActivityScenario.launch(MainActivity::class.java).use {
                    compose.waitUntil(10_000) { shown("Выбрать аккаунт") && shown("Выберите аккаунт VK") }
                    assertFalse("$layout", shown("Выберите другой аккаунт VK"))
                    assertFalse("$layout", shown("VK не принял", substring = true))
                    assertFalse("$layout", shown(SIGN_IN))
                }
            }
        } finally {
            TunnelManager.beginStartRequest(context)
            TunnelManager.starting.value = false
            runBlocking { store.saveHomeLayout(layoutBefore) }
        }
    }

    @Test
    fun theQuestionMarkSaysTheThreeWaysInTheListsOrderAndNamesNoOtherField() {
        ActivityScenario.launch(MainActivity::class.java).use {
            openTunnel()
            compose.onNode(hasContentDescription("Подробнее: $FIELD")).performScrollTo().performClick()
            compose.waitUntil(5_000) { shown("Понятно") }
            val starts = WAYS.map { way -> top(compose.onAllNodes(hasText("$way. ", substring = true)).fetchSemanticsNodes().single().config[SemanticsProperties.Text].first().text) }
            assertEquals("one order in the list and under «?»", starts.sorted(), starts)
            for (gone in listOf("режимом хешей", "до 100 потоков", "Авто ВК", "Авто API", "второстепенный")) assertFalse(gone, shown(gone, substring = true))
            // «Капча»'s paragraph is gone with the way (card p3-captcha-more): three paragraphs, each a way's
            for (gone in listOf("Капча. ", "по самой старой схеме")) assertFalse(gone, shown(gone, substring = true))
            assertTrue(shown("создать отдельный аккаунт VK для этих целей", substring = true))
        }
    }

    @Test
    fun aLinksProfileHasTheFieldTooAndOnAnAccountsWayTheOwnersHashesAreNotUsed() {
        runBlocking { store.pickConnection(LINK) }
        ActivityScenario.launch(MainActivity::class.java).use {
            openTunnel()
            // «По хешам»: the owner's hashes with the participant's own, as before the card
            assertTrue(shown("от владельца — 1 (скрыты), свои — 0"))
            assertFalse(shown(UNUSED))
            assertNull(runBlocking { link.startBlocker() })

            // «Через API» (item 19; the operator, 2026-11-29: «he will need to login and instead of using hashes, he
            // will use that»): the participant's own account makes the calls
            pick("По хешам", "Через API")
            compose.waitUntil(5_000) { runBlocking { link.vkAccess.first() } == VkAccess.Api && shown(UNUSED) }
            assertFalse("the hashes row is the account's place now", shown("от владельца", substring = true))
            assertTrue(shown(SIGN_IN))
            assertEquals("no account yet", ConnectionStartBlocker.Hashes, runBlocking { link.startBlocker() })
            runBlocking { link.saveVkAccessToken(token('b'), ID) }
            compose.waitUntil(5_000) { shown(ACCOUNT) && shown("id $ID · подключён") }
            assertTrue(shown(UNUSED))
            assertNull(runBlocking { link.startBlocker() })
            // a start is sent out as the API's, with nothing of a link's token: the service makes the calls with the
            // participant's account (a link's profile has no pool)
            val start = runBlocking { buildTunnelStartIntent(context, link) }!!
            assertEquals(VkAccess.Api, start.runRead()!!.access)
            assertFalse(start.getBooleanExtra("vk_token_from_link", true))
            assertNull(runBlocking { link.activePoolPanel(LINK) })
            ShellTestKit.tunnelOff()

            // back by hashes: the row again, the line gone
            pick("Через API", "По хешам")
            compose.waitUntil(5_000) { runBlocking { link.vkAccess.first() } == VkAccess.Hashes && shown("от владельца — 1 (скрыты), свои — 0") }
            assertFalse(shown(UNUSED))
        }
    }

    @Test
    fun withEveryOwnerHashTakenOutTheNoteSaysSoAndItsSignInPutsTheProfileOnTheApi() {
        runBlocking {
            link.saveLinkHashesRemoved(setOf(OWNER))
            store.pickConnection(LINK)
        }
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            openTunnel()
            // not «a link without hashes»: the owner's come back where they went
            compose.waitUntil(5_000) { shown(REMOVED) }
            assertFalse(shown("Ссылка без хешей и токена"))
            assertTrue(shown("Верните их, добавьте свои или войдите в VK — иначе подключение не начнётся."))
            assertTrue(shown("Свои хеши"))
            assertEquals(ConnectionStartBlocker.Hashes, runBlocking { link.startBlocker() })

            // the note's «Войти в VK»: the sign-in opens for this profile, with «Через API» to follow it
            compose.onNodeWithText(SIGN_IN).performScrollTo().performClick()
            var route: Pair<String, String>? = null
            compose.waitUntil(10_000) {
                scenario.onActivity { activity -> route = activity.nav.stack.lastOrNull()?.let { it.route to it.arg } }
                route?.first == Routes.VK_SIGN_IN
            }
            assertEquals(LINK to true, Routes.vkSignInArg(route!!.second))
            compose.onAllNodes(hasContentDescription("Закрыть")).onLast().performClick()
            compose.waitUntil(5_000) { shown(REMOVED) }
            assertEquals("a sign-in that was left stores nothing", VkAccess.Hashes, runBlocking { link.vkAccess.first() })

            // the sign-in through (VK's page is not this test's to drive): what it stores for that argument
            runBlocking { storeSignIn(link, VkAuthPayload(token('c'), ID, 0L), Routes.vkSignInArg(route!!.second).second) }
            compose.waitUntil(5_000) { !shown(REMOVED) && shown(ACCOUNT) && shown("id $ID · подключён") }
            assertEquals(VkAccess.Api, runBlocking { link.vkAccess.first() })
            assertTrue(shown(UNUSED))
            assertNull("the connection can start now", runBlocking { link.startBlocker() })
            // a sign-in from anywhere else stores the account and leaves the way alone
            assertEquals(LINK to false, Routes.vkSignInArg(Routes.vkSignIn(LINK).arg))
            runBlocking {
                link.saveVkAccess(VkAccess.Hashes)
                storeSignIn(link, VkAuthPayload(token('d'), ID, 0L), thenApi = false)
            }
            assertEquals(VkAccess.Hashes, runBlocking { link.vkAccess.first() })

            // the profile holds an account now and is by hashes, with none: the note is back, and its «Войти в VK»
            // asks for no second sign-in — the profile goes to «Через API» on the account it holds (the review's F4)
            compose.waitUntil(5_000) { shown(REMOVED) }
            compose.onNodeWithText(SIGN_IN).performScrollTo().performClick()
            compose.waitUntil(5_000) { !shown(REMOVED) && shown(ACCOUNT) }
            assertEquals(VkAccess.Api, runBlocking { link.vkAccess.first() })
            scenario.onActivity { activity -> assertFalse(activity.nav.stack.any { it.route == Routes.VK_SIGN_IN }) }
            assertNull(runBlocking { link.startBlocker() })
        }
    }

    @Test
    fun aLinkWithNoHashesSaysSoAndAnOldLinksOwnTokenHasNoFieldAtAll() {
        runBlocking {
            link.saveCsqttParticipantLink(linkOf(hashes = emptyList()))
            store.pickConnection(LINK)
        }
        ActivityScenario.launch(MainActivity::class.java).use {
            openTunnel()
            compose.waitUntil(5_000) { shown("Ссылка без хешей и токена") }
            assertFalse(shown(REMOVED))
            // by an account's way nothing is said of hashes: the field's own «Войти в VK» is what is missing
            runBlocking { link.saveVkAccess(VkAccess.Api) }
            compose.waitUntil(5_000) { !shown("Ссылка без хешей и токена") }
            assertTrue(shown(SIGN_IN))
            assertFalse("no owner's set: nothing of the owner's to say", shown(UNUSED))

            // an old link with its owner's token: the token makes the calls through the API whatever the profile
            // holds, so nothing is chosen, and the note says so
            runBlocking {
                link.saveVkAccess(VkAccess.Around)
                link.saveCsqttParticipantLink(linkOf(hashes = emptyList(), token = token('t')))
            }
            compose.waitUntil(5_000) { shown("VK-токен владельца в ссылке") }
            assertTrue(shown("доступ к VK не выбирается", substring = true))
            assertFalse(shown(FIELD))
            assertFalse(shown(SIGN_IN))
            assertNull(runBlocking { link.startBlocker() })
            val start = runBlocking { buildTunnelStartIntent(context, link) }!!
            assertTrue(start.getBooleanExtra("vk_token_from_link", false))
            // what the service runs it as: the API, though the profile holds «В обход API»
            assertEquals(VkAccess.Around, start.runRead()!!.access)
            assertEquals(VkAccess.Api, VkAccess.ofRun(start.runRead()!!.access, tokenFromLink = true))
            ShellTestKit.tunnelOff()
            // once the server has sent hashes they replace the token, and the field is there
            runBlocking { store.saveReceivedHashes(LINK, listOf("s".repeat(20)), link.csqttLink.first()) }
            compose.waitUntil(5_000) { shown(FIELD) && !shown("VK-токен владельца в ссылке") }
        }
    }

    @Test
    fun anOwnServersPoolThatHoldsCallsConnectsThroughTheApiWithNoAccountAndTheCardSaysSo() {
        // the review's F1 of p3-list-pick (the operator, 2026-12-01: «Pool counts + line»; the canvas, F-TunnelPoolNoAccount)
        val holder = runBlocking {
            store.saveDeploy("203.0.113.25")
            store.saveDeploySecrets(mainPass = "pw-twenty-five", sshLogin = "root", sshPass = "ssh", webLogin = "admin", webPass = "web-pass")
            own.saveVkAccess(VkAccess.Api)
            own.activePoolPanel(OWN)!!.profile.also { store.saveVkPool(it, listOf("p".repeat(20), "q".repeat(20))) }
        }
        // the pool is the profile's own (card p3-server-data)
        assertEquals(OWN, holder)
        ActivityScenario.launch(MainActivity::class.java).use {
            openTunnel()
            compose.waitUntil(5_000) { shown(POOL_ALONE) }
            // «Войти в VK» where the account's row was, the pool's button under it, then the line
            assertTrue(shown("Пул звонков · 2"))
            assertTrue(top(SIGN_IN) < top("Пул звонков · 2"))
            assertTrue(top("Пул звонков · 2") < top(POOL_ALONE))
            assertNull("the run connects through the pool, so the check passes it", runBlocking { own.startBlocker() })
            // and what a tap on «Главная», the tile or the widget checks with before the store is read
            compose.waitUntil(5_000) { ConnectionStartCache.pool == true }

            // «В обход API» has one call of its own: the pool is nothing to it
            runBlocking {
                store.saveAutoJsRiskAcknowledged(true)
                own.saveVkAccess(VkAccess.Around)
            }
            compose.waitUntil(5_000) { !shown(POOL_ALONE) }
            assertFalse(shown("Пул звонков", substring = true))
            assertEquals(ConnectionStartBlocker.Hashes, runBlocking { own.startBlocker() })
            runBlocking { own.saveVkAccess(VkAccess.Api) }
            compose.waitUntil(5_000) { shown(POOL_ALONE) }

            // with an account the line goes: the pool is refilled as ever
            runBlocking { own.saveVkAccessToken(token('e'), ID) }
            compose.waitUntil(5_000) { !shown(POOL_ALONE) && shown(ACCOUNT) }
            assertTrue(shown("Пул звонков · 2"))
            // VK refused it: the pool's sheet asks for an account to be chosen, not for a sign-in (the review's F4)
            runBlocking { own.refuseVkToken(token('e')) }
            compose.waitUntil(5_000) { shown("Выберите аккаунт") }
            compose.onNodeWithText("Пул звонков · 2").performScrollTo().performClick()
            compose.waitUntil(5_000) { shown("Пул звонков VK") && shown("Обновить") }
            compose.onNodeWithText("Обновить").performClick()
            compose.waitUntil(5_000) { shown("Сначала выберите аккаунт VK") }
            assertFalse(shown("Сначала войдите в аккаунт VK"))
            compose.onNodeWithText("Закрыть").performClick()
            compose.waitUntil(5_000) { !shown("Пул звонков VK") }
            runBlocking { store.removeVkAccount(ID) }
            compose.waitUntil(5_000) { shown(POOL_ALONE) }

            // an empty pool ends a run, and the check refuses it, as with no account at all
            runBlocking { store.saveVkPool(holder, emptyList()) }
            compose.waitUntil(5_000) { !shown(POOL_ALONE) }
            assertTrue(shown("Пул звонков · 0"))
            assertEquals(ConnectionStartBlocker.Hashes, runBlocking { own.startBlocker() })
            compose.waitUntil(5_000) { ConnectionStartCache.pool == false }
        }
    }

    /**
     * Card p3-server-data: what the classic form and a settings file write of a server — its address, its panel's
     * sign-in and secret path — is the profile's own: the pool's panel is read from it, and a file brings it back.
     */
    @Test
    fun theFormsAddressAndSecretsAndASettingsFilesAreTheProfilesPanel() = runBlocking {
        assertNull("no server on the profile yet", own.activePoolPanel(OWN))
        // opening classic's form on a profile with no record writes nothing: no path is made for it (the review's F1)
        store.ensureDeploySecretPathUuid()
        assertEquals("", store.deploySettingsSnapshot.first().secretPathUuid)
        store.saveDeploy("203.0.113.25")
        store.saveDeploySecrets(mainPass = "pw-twenty-five", sshLogin = "root", sshPass = "ssh", webLogin = "admin", webPass = "web-pass")
        val panel = own.activePoolPanel(OWN)!!
        assertEquals(listOf<Any>(OWN, "203.0.113.25", "web-pass"), listOf(panel.profile, panel.host, panel.webPassword))
        assertEquals("the path the profile was given with its record", 36, panel.secretPath.length)
        val form = store.deploySettingsSnapshot.first()
        assertEquals(listOf("203.0.113.25", "admin", "web-pass", "pw-twenty-five", panel.secretPath), listOf(form.ip, form.webLogin, form.webPassword, form.mainPassword, form.secretPathUuid))
        // «перегенерировать»
        store.regenerateDeploySecretPathUuid()
        val again = own.activePoolPanel(OWN)!!.secretPath
        assertTrue(again != panel.secretPath && again.length == 36)

        // a settings file names the path, and takes another server's address and path into the profile
        val file = JSONObject(store.exportConfigJson(false, true, false, false))
        assertEquals(again, file.getJSONObject("deploy").getString("secret_path_uuid"))
        file.getJSONObject("deploy").put("deploy_ip", "203.0.113.99").put("secret_path_uuid", "other-path")
        assertTrue(store.importConfigJson(file.toString(), false, true, false, false))
        val imported = own.activePoolPanel(OWN)!!
        assertEquals("203.0.113.99" to "other-path", imported.host to imported.secretPath)
        assertEquals("203.0.113.99", store.deploySettingsSnapshot.first().ip)

        // the address taken out of the form: no panel, and nothing of a pool is written for it
        store.saveDeploy("")
        assertNull(own.activePoolPanel(OWN))
        store.saveVkPool(OWN, listOf("p".repeat(20)))
        assertTrue(store.vkPool(OWN).isEmpty())
    }

    @Test
    fun aSettingsFileOfThisBuildBringsItsWayBackAndOneFromBeforeTheFieldIsSettledAsItRan() = runBlocking {
        // the open profile is the link's, with its owner's hashes, on the participant's own account
        store.pickConnection(LINK)
        link.saveVkAccess(VkAccess.Api)
        suspend fun import(json: String) = assertTrue(store.importConfigJson(json, false, true, false, false))
        val file = store.exportConfigJson(false, true, false, false)
        assertTrue("the file names the store's step it was written at", JSONObject(file).getInt("store_schema") >= 12)
        link.saveVkAccess(VkAccess.Hashes)
        import(file)
        assertEquals("this build's file names a way, and the way comes back", VkAccess.Api, link.vkAccess.first())

        // the same keys in a file from before the field: such a link ran its owner's hashes whatever hash mode it
        // held — and with the creds of «Капча», a way until card p3-captcha-more, it is on «По хешам» too
        val before = JSONObject(file).apply { remove("store_schema") }
        import(before.toString())
        assertEquals(VkAccess.Hashes, link.vkAccess.first())
        link.saveVkAccess(VkAccess.Api)
        import(before.apply { getJSONObject("deploy").put("vk_auth_mode", "legacy") }.toString())
        assertEquals(VkAccess.Hashes, link.vkAccess.first())
        assertEquals("the creds of the way that is gone are not stored", CsqttConstants.VkAuth.MODE_CALLS, link.vkAuthMode.first())

        // a file that names a token (a build before the exports stopped carrying one): its account is the phone's,
        // for every connection; a file that names none leaves the phone's account alone
        assertEquals("", own.vkAccessToken.first())
        import(before.apply { getJSONObject("deploy").put("vk_access_token", token('f')) }.toString())
        assertEquals(token('f'), own.vkAccessToken.first())
        assertEquals(listOf(VkAccounts.tokenKey(token('f'))), store.vkAccounts.first().map { it.key })
        import(file)
        assertEquals(token('f'), link.vkAccessToken.first())

        // a file's token is checked as a paste is (the operator, 2026-12-01: «Проверять, как вставку»): a text that is
        // no token, and a token that expires, are passed over — the phone's account stays, the rest of the file is taken
        val expiring = "https://oauth.vk.com/blank.html#access_token=${token('x')}&expires_in=86400&user_id=5500055"
        for (bad in listOf("not-a-token", token('y') + " and more", expiring)) {
            link.saveVkAccess(VkAccess.Hashes)
            import(JSONObject(file).apply { getJSONObject("deploy").put("vk_access_token", bad) }.toString())
            assertEquals(bad, token('f'), own.vkAccessToken.first())
            assertEquals(bad, listOf(VkAccounts.tokenKey(token('f'))), store.vkAccounts.first().map { it.key })
            assertEquals("the rest of the file is taken: $bad", VkAccess.Api, link.vkAccess.first())
        }
        // and a sign-in's address is read as a paste reads it: the token, under the id it names
        import(JSONObject(file).apply {
            getJSONObject("deploy").put("vk_access_token", "https://oauth.vk.com/blank.html#access_token=${token('g')}&expires_in=0&user_id=4400044")
        }.toString())
        assertEquals(token('g'), own.vkAccessToken.first())
        assertEquals("4400044", store.vkSelectedAccount.first())
    }
}

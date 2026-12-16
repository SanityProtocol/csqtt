package com.csqtt.client

import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isSelectable
import androidx.compose.ui.test.isSelected
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onFirst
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
 * Card p3-vk-account-entry (plan VK-ACCOUNT-ENTRY §3; the operator, 2026-12-03): «Звонки VK» is one field of two ways on
 * every profile — «Свой звонок» first, the default — in the profile's card, an own server's and a link's. VK lets only a
 * signed-in account into its calls, so under both ways stands the phone's VK account, and «По хешам» has its hashes
 * besides. With no account the start is refused, and «Главная» says why. The canvas: vk-account-entry/final, noaccount.
 */
@RunWith(AndroidJUnit4::class)
class VkAccessTest {
    companion object {
        @JvmStatic
        @BeforeClass
        fun noSystemPromptsOverTheApp() = ShellTestKit.noSystemPromptsOverTheApp()

        private const val OWN = 25
        private const val LINK = 26
        private const val FIELD = "Звонки"
        private const val SIGN_IN = "Войти в VK"
        private const val TOKEN = "Токен"
        private const val PASTE = "Вставить токен"
        private const val ACCOUNT = "Аккаунт VK"
        private const val UNUSED = "Ссылки на звонки здесь не используются."
        private const val NEEDED = "Нужен вход в VK."
        private const val REMOVED = "Все ссылки сервера убраны"
        private const val ID = "7700077"
        private val WAYS = listOf("Свой звонок", "По ссылкам")

        // «?» says all three, «С сервера» third (card p3-vk-server-calls); in these profiles' lists it is shown off with its
        // reason, a choice no one picks, so [WAYS] is what the lists offer
        private val INFO_WAYS = WAYS + "С сервера"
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
    private var vps = -1
    private var dionBefore: Pair<String?, String?> = null to null

    private fun linkOf(hashes: List<String> = listOf(OWNER), token: String = "") = formatCsqttLink("home.example.net", 56000, "pw", hashes, token)
    private fun token(tail: Char) = "vk1.a." + tail.toString().repeat(40)

    @Before
    fun anOwnServerAndALinkWithNoAccountOnThePhone() = runBlocking {
        answeredBefore = store.autoJsRiskAcknowledged.first()
        // the phone holds no signed-in account: what a test needs of them it signs in itself
        accountsBefore = store.vkAccounts.first().map { store.removeVkAccount(it.key) }
        // card p3-dion-account: nor a Dion account (the bench's own sign-in is put back after)
        dionBefore = store.dionAccountsStash()
        store.dionAccountsRestore(null to null)
        store.clearProfile(OWN)
        store.clearProfile(LINK)
        store.saveProfileConnectionSettings(OWN, peer = "203.0.113.25", serverPeerPort = 46000, connectionPassword = "pw-twenty-five", workersPerHash = 20)
        own.saveVkHashesOnly("H".repeat(20))
        link.saveCsqttParticipantLink(linkOf())
        // card p3-teams-guests: these tests are of the ways on the phone's account — «Аккаунт VK»; «Авто» and «Без входа»,
        // which start without one, are [autoAndNoEntryNeedNoAccount]'s
        own.saveVkIdentity(VkIdentity.Account)
        link.saveVkIdentity(VkIdentity.Account)
        store.pickConnection(OWN)
    }

    @After
    fun restore(): Unit = runBlocking {
        ShellTestKit.tunnelOff()
        store.pickConnection(0)
        store.deleteProfile(OWN)
        store.deleteProfile(LINK)
        if (vps >= 0) store.deleteVps(vps, withProfiles = false)
        store.vkAccounts.first().forEach { store.removeVkAccount(it.key) }
        store.dionAccountsRestore(dionBefore)
        // the last one taken comes back first: each comes back onto what its own deletion left
        accountsBefore.asReversed().forEach { store.restoreRemoved(it) }
        store.saveAutoJsRiskAcknowledged(answeredBefore)
    }

    /** «Ссылки на звонки»'s VK tab, «VK» or «VK N» — never «VK Teams». */
    private val vkTab = isSelectable() and SemanticsMatcher("the VK tab") { node ->
        node.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == "VK" || Regex("VK \\d+").matches(it.text) }
    }

    private fun shown(text: String, substring: Boolean = false): Boolean =
        compose.onAllNodes(hasText(text, substring = substring)).fetchSemanticsNodes().isNotEmpty()

    /**
     * The account's row: «Аккаунт VK» is also a choice of «Авторизация», which these tests keep, so the row is the
     * one below that field (card p3-teams-guests).
     */
    private fun accountRow() = compose.onAllNodes(hasText(ACCOUNT)).fetchSemanticsNodes().maxBy { it.boundsInRoot.top }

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
    fun anOwnServerHasTheFieldWithTheTwoWaysAndTheAccountUnderBoth() {
        runBlocking { store.saveAutoJsRiskAcknowledged(true) }
        ActivityScenario.launch(MainActivity::class.java).use {
            openTunnel()
            // «По хешам» (the profile holds no way keys, which read so): the account's place, then the hashes' button
            compose.waitUntil(5_000) { shown(SIGN_IN) && shown(NEEDED) }
            assertTrue(shown("Ссылки на звонки · 1"))
            assertTrue(top(FIELD) < top(SIGN_IN))
            assertTrue(top(SIGN_IN) < top("Ссылки на звонки · 1"))
            for (old in listOf("Доступ к VK", "Через API", "В обход API", "Пул звонков")) assertFalse(old, shown(old, substring = true))
            // no account: no way starts (plan VK-ACCOUNT-ENTRY §3.4)
            assertEquals(ConnectionStartBlocker.Account, runBlocking { own.startBlocker() })
            // «Токен» beside the button, on the same line, to its right; TalkBack says what it does
            val signInBox = bounds(SIGN_IN)
            val tokenBox = bounds(TOKEN)
            assertTrue("one line", tokenBox.top < signInBox.bottom && signInBox.top < tokenBox.bottom)
            assertTrue("to the right", signInBox.right <= tokenBox.left)
            compose.onNode(hasContentDescription(PASTE) and hasText(TOKEN)).assertExists()

            // «Свой звонок»: the account alone — no hashes are needed
            pick("По ссылкам", "Свой звонок")
            // (its links stay stored: the line under the fields may say they are not used here — card p3-phone-2, D1)
            compose.waitUntil(5_000) { runBlocking { own.vkAccess.first() } == VkAccess.Around && !shown("Ссылки на звонки ·", substring = true) }
            assertTrue(shown(SIGN_IN))
            assertEquals(ConnectionStartBlocker.Account, runBlocking { own.startBlocker() })

            // a token taken closes its sheet, and the card shows the account's row: both ways can start
            compose.onNodeWithText(TOKEN).performScrollTo().performClick()
            compose.waitUntil(5_000) { shown("Токен VK") && shown("Вставьте токен") }
            compose.onAllNodes(hasSetTextAction()).onLast().performTextReplacement("not-a-token")
            compose.onNodeWithText("Подключить").performScrollTo().performClick()
            compose.waitUntil(10_000) { shown("Это не токен VK и не адрес со страницы входа") }
            compose.onAllNodes(hasSetTextAction()).onLast()
                .performTextReplacement("https://oauth.vk.com/blank.html#access_token=${token('a')}&expires_in=0&user_id=$ID")
            compose.onNodeWithText("Подключить").performScrollTo().performClick()
            compose.waitUntil(5_000) { !shown("Токен VK") && shown(ACCOUNT) && shown("id $ID · подключён") }
            assertFalse(shown(SIGN_IN))
            assertFalse(shown(NEEDED))
            assertNull("the own call needs no hash", runBlocking { own.startBlocker() })
            pick("Свой звонок", "По ссылкам")
            compose.waitUntil(5_000) { runBlocking { own.vkAccess.first() } == VkAccess.Hashes && shown("Ссылки на звонки · 1") }
            assertTrue(shown(ACCOUNT))
            assertNull(runBlocking { own.startBlocker() })
            // with no hash «По хешам» cannot start; the own call can
            runBlocking { own.saveVkHashesOnly("") }
            assertEquals(ConnectionStartBlocker.Hashes, runBlocking { own.startBlocker() })
            runBlocking { own.saveVkAccess(VkAccess.Around) }
            assertNull(runBlocking { own.startBlocker() })
        }
    }

    @Test
    fun withNoAccountHomeSaysSoBeforeATapAndTheTapOpensTheSignIn() {
        // the operator, 2026-12-03, on the built app: «Why don't we also show that it needs a vk login»; «Войдите в VK»;
        // a tap on the C «Open the sign-in»; a stop a selected account ends goes when one is (plan VK-ACCOUNT-ENTRY §3.4)
        val needed = "Этому подключению нужен вход в VK. Войдите в VK или вставьте токен."
        val refused = "Этому подключению нужен вход в VK. Туннель не запущен."
        val layoutBefore = runBlocking { store.homeLayout.first() }
        runBlocking {
            store.saveHomeLayout(HomeLayout.List)
            store.saveAutoJsRiskAcknowledged(true)
            own.saveVkAccess(VkAccess.Around)
        }
        TunnelManager.beginStartRequest(context)
        TunnelManager.starting.value = false
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                // said before any tap, with «Токен» and «Войти в VK»; no hint that a tap connects
                compose.waitUntil(10_000) { shown("Войдите в VK") && shown(needed) }
                assertTrue(shown("Токен"))
                assertFalse(shown("Нажмите, чтобы подключиться"))
                // the tap opens the sign-in: nothing starts, no stop is recorded
                compose.onNode(hasContentDescription("Включить VPN")).performClick()
                var route: String? = null
                compose.waitUntil(10_000) {
                    scenario.onActivity { activity -> route = activity.nav.stack.lastOrNull()?.route }
                    route == Routes.VK_SIGN_IN
                }
                assertFalse(TunnelManager.running.value)
                assertEquals(null, TunnelManager.failure.value)
                compose.waitUntil(10_000) { shown("Войдите в аккаунт VK") }
                compose.onAllNodes(hasContentDescription("Закрыть")).onLast().performClick()
                compose.waitUntil(5_000) { shown(needed) }
            }
            // «Одно подключение»: a line under the time, and its two buttons
            runBlocking { store.saveHomeLayout(HomeLayout.One) }
            ActivityScenario.launch(MainActivity::class.java).use {
                compose.waitUntil(10_000) { shown("Войдите в VK") && shown("Токен") && shown(SIGN_IN) }
                assertFalse(shown(needed))
            }
            runBlocking { store.saveHomeLayout(HomeLayout.List) }

            // a start from the tile refused for no account: its own card, which the standing one does not repeat; once an
            // account is selected the stop itself ends, and «Главная» is ready to connect in both layouts
            TunnelManager.recordRunFailure(StopCause.VK_SIGN_IN, context)
            ActivityScenario.launch(MainActivity::class.java).use {
                compose.waitUntil(10_000) { shown(refused) }
                assertFalse(shown(needed))
                assertEquals(1, compose.onAllNodes(hasText("Войдите в VK")).fetchSemanticsNodes().size)
            }
            runBlocking { own.saveVkAccessToken(token('a'), ID) }
            val waited = System.currentTimeMillis()
            while (TunnelManager.failure.value != null && System.currentTimeMillis() - waited < 5_000) Thread.sleep(50)
            assertEquals(null, TunnelManager.failure.value)
            for (layout in listOf(HomeLayout.List, HomeLayout.One)) {
                runBlocking { store.saveHomeLayout(layout) }
                ActivityScenario.launch(MainActivity::class.java).use {
                    // «Список профилей» says a tap connects; «Одно подключение» has no such hint, only the state
                    compose.waitUntil(10_000) { shown(if (layout == HomeLayout.List) "Нажмите, чтобы подключиться" else "Отключено") }
                    assertFalse("$layout", shown(refused) || shown(needed))
                    assertFalse("$layout", shown("Войдите в VK"))
                }
            }
            runBlocking { store.saveHomeLayout(HomeLayout.List) }

            // with accounts on the phone and none selected, the tap says to choose one, and the list is the way out —
            // and that stop too ends once one is chosen
            runBlocking { own.refuseVkAccount(ID) }
            TunnelManager.beginStartRequest(context)
            TunnelManager.starting.value = false
            ActivityScenario.launch(MainActivity::class.java).use {
                compose.waitUntil(10_000) { compose.onAllNodes(hasContentDescription("Включить VPN")).fetchSemanticsNodes().isNotEmpty() }
                assertFalse("the phone holds an account: nothing says to sign in", shown(needed))
                compose.onNode(hasContentDescription("Включить VPN")).performClick()
                compose.waitUntil(10_000) { shown("Выбрать аккаунт") && shown(StopCause.VK_CHOOSE_ACCOUNT) }
                assertFalse(shown(SIGN_IN))
                runBlocking { own.saveVkAccessToken(token('b'), "7700099") }
                compose.waitUntil(10_000) { !shown(StopCause.VK_CHOOSE_ACCOUNT) && shown("Нажмите, чтобы подключиться") }
            }
            // a stop that asks to choose an account, and then no account is left: it ends, and «Войдите в VK» says the
            // rest — never both cards (the review of 4b72f5a, F4)
            runBlocking { store.vkAccounts.first().forEach { store.removeVkAccount(it.key) } }
            TunnelManager.recordRunFailure(StopCause.VK_CHOOSE_ACCOUNT, context)
            val waitedNone = System.currentTimeMillis()
            while (TunnelManager.failure.value != null && System.currentTimeMillis() - waitedNone < 5_000) Thread.sleep(50)
            assertEquals(null, TunnelManager.failure.value)
            ActivityScenario.launch(MainActivity::class.java).use {
                compose.waitUntil(10_000) { shown(needed) }
                assertFalse(shown("Выбрать аккаунт"))
            }
        } finally {
            TunnelManager.beginStartRequest(context)
            TunnelManager.starting.value = false
            runBlocking { store.saveHomeLayout(layoutBefore) }
        }
    }

    /** The first run, with neither a link nor an account: one card in «Список профилей», one line in «Одно подключение». */
    @Test
    fun aFirstRunSaysTheLinkAndTheSignInInOne() {
        val layoutBefore = runBlocking { store.homeLayout.first() }
        val empty = runBlocking {
            val added = store.addManualProfile()!!
            store.pickConnection(added)
            store.saveCsqttLinkMode(true)
            added
        }
        try {
            // card p3-teams-guests: under the default «Авто» a first run needs the link alone (plan §4.4)
            runBlocking { store.saveHomeLayout(HomeLayout.List) }
            ActivityScenario.launch(MainActivity::class.java).use {
                compose.waitUntil(10_000) { shown("Нужна ссылка csqtt://", substring = true) }
                assertFalse(shown("Чтобы подключиться"))
                assertFalse(shown(SIGN_IN))
            }
            // a connection that enters as the account says both in one card, as before
            runBlocking { SettingsStore(context, ProfileScope.Fixed(empty)).saveVkIdentity(VkIdentity.Account) }
            ActivityScenario.launch(MainActivity::class.java).use {
                compose.waitUntil(10_000) { shown("Чтобы подключиться") }
                assertTrue(shown("1. Ссылка csqtt:// — её даёт владелец сервера.", substring = true))
                assertTrue(shown("QR-код или буфер") && shown(SIGN_IN))
                assertFalse("one card for both", shown("Нужна ссылка csqtt://"))
                assertFalse(shown("Войдите в VK"))
            }
            runBlocking { store.saveHomeLayout(HomeLayout.One) }
            ActivityScenario.launch(MainActivity::class.java).use {
                compose.waitUntil(10_000) { shown("Нужна ссылка csqtt:// и вход в VK") }
                assertTrue(shown("QR-код или буфер") && shown(SIGN_IN))
            }
        } finally {
            runBlocking {
                store.saveHomeLayout(layoutBefore)
                store.pickConnection(OWN)
                store.deleteProfile(empty)
            }
        }
    }

    @Test
    fun anAccountVkRefusedStaysInTheListInRedAndTheUserPicksAnother() {
        // card p3-vk-phone-account (the operator, 2026-12-01: «keep it, flag red … ask the user to select a different
        // account»; the canvas, F-TunnelAccountChoose, F-VkAccountsRefused); since card p3-vk-account-entry by its key
        val second = "7700078"
        runBlocking {
            store.saveAutoJsRiskAcknowledged(true)
            own.saveVkAccess(VkAccess.Around)
            own.saveVkAccessToken(token('b'), second)
            own.saveVkAccessToken(token('a'), ID)
        }
        ActivityScenario.launch(MainActivity::class.java).use {
            openTunnel()
            compose.waitUntil(5_000) { shown("id $ID · подключён") }
            assertNull(runBlocking { own.startBlocker() })

            // VK refuses the selected account: it stays on the phone, none is selected, and the row says to choose —
            // the two buttons do not come back, the phone still holds accounts
            assertEquals(ID, runBlocking { own.refuseVkAccount(ID) })
            assertEquals(VkRefusal.NotSelected, runBlocking { link.noAccountRefusal() })
            compose.waitUntil(5_000) { shown("Выберите аккаунт") }
            assertTrue(shown(ACCOUNT))
            assertFalse(shown(SIGN_IN))
            assertEquals(ConnectionStartBlocker.Account, runBlocking { own.startBlocker() })
            assertEquals("for every connection", "", runBlocking { link.vkAccessToken.first() })

            // the list: the refused account is there, its line says so with the time, and no row is the chosen one
            compose.onAllNodes(hasText(ACCOUNT)).let { rows ->
                val nodes = rows.fetchSemanticsNodes()
                rows[nodes.indices.maxBy { nodes[it].boundsInRoot.top }]
            }.performScrollTo().performClick()
            compose.waitUntil(5_000) { shown("Аккаунты VK") && shown("id $ID · VK не принял, ", substring = true) }
            assertTrue(shown("Для всех подключений"))
            assertTrue(shown("id $second · через токен"))
            assertTrue(compose.onAllNodes(hasText("id ", substring = true) and isSelected()).fetchSemanticsNodes().isEmpty())

            // another account picked: it is the phone's from here, and the refused one keeps its mark
            compose.onNodeWithText("id $second · через токен").performClick()
            compose.waitUntil(5_000) { runBlocking { link.vkAccessToken.first() } == token('b') }
            assertTrue(shown("id $ID · VK не принял, ", substring = true))
            assertNull(runBlocking { own.startBlocker() })

            // the refused one may be picked again, and is then no longer marked
            compose.onNodeWithText("id $ID · VK не принял, ", substring = true).performClick()
            compose.waitUntil(5_000) { runBlocking { own.vkAccessToken.first() } == token('a') && shown("id $ID · через токен") }
            assertFalse(shown("VK не принял", substring = true))

            // an account a sign-in made says so (the operator, 2026-12-03: «через вход, через токен»)
            val signedIn = "5550555"
            runBlocking { store.saveVkCookieAccount("p=1; sui=2", VkWebToken.Mint.Minted(token('s'), signedIn, 0L, emptyList())) }
            compose.waitUntil(5_000) { shown("id $signedIn · через вход") }
            runBlocking { store.removeVkAccount(signedIn) }
            compose.waitUntil(5_000) { !shown("id $signedIn", substring = true) }

            // the last account deleted from the open list: the sheet closes, and the card offers the sign-in again
            runBlocking { store.removeVkAccount(second) }
            compose.waitUntil(5_000) { !shown("id $second", substring = true) }
            compose.onNode(hasContentDescription("Удалить: Аккаунт 1")).performClick()
            compose.waitUntil(5_000) { shown("Удалить аккаунт VK?") }
            compose.onNodeWithText("Удалить").performClick()
            compose.waitUntil(5_000) { !shown("Аккаунты VK") && shown(SIGN_IN) && shown(TOKEN) }
            assertEquals(VkRefusal.NoAccount, runBlocking { own.noAccountRefusal() })
        }
    }

    @Test
    fun aStopNamesOnlyTheAccountItWasForAndNoneOnceThatOneIsDeleted() {
        // the verify's N1 of p3-vk-phone-account: the stop is for the account refused now, never an earlier one
        val earlier = "8800088"
        val layoutBefore = runBlocking { store.homeLayout.first() }
        runBlocking {
            own.saveVkAccessToken(token('b'), earlier)
            own.refuseVkAccount(earlier)
            own.saveVkAccessToken(token('a'), ID)
            own.refuseVkAccount(ID)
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
                assertFalse("the earlier refusal is not this stop's", shown("id $earlier", substring = true))
            }
            assertEquals(listOf(earlier), runBlocking { store.vkAccounts.first() }.filter { it.refusedAt > 0L }.map { it.key })
        } finally {
            TunnelManager.beginStartRequest(context)
            TunnelManager.starting.value = false
            runBlocking { store.saveHomeLayout(layoutBefore) }
        }
    }

    @Test
    fun theQuestionMarkSaysWhatTheFieldIsAndTheThreeWaysInTheListsOrder() {
        // card p3-teams-guests (M4, approved with the boards): who enters is «Авторизация»'s, and so is the account's risk
        ActivityScenario.launch(MainActivity::class.java).use {
            openTunnel()
            compose.onNode(hasContentDescription("Подробнее: $FIELD")).performScrollTo().performClick()
            compose.waitUntil(5_000) { shown("Понятно") }
            val intro = top("Как телефон входит в звонки VK, VK Teams или Dion. Гостем или через аккаунт — решает «Авторизация».")
            val starts = INFO_WAYS.map { way -> top(compose.onAllNodes(hasText("$way. ", substring = true)).fetchSemanticsNodes().single().config[SemanticsProperties.Text].first().text) }
            assertEquals("one order in the list and under «?»", starts.sorted(), starts)
            assertTrue(intro < starts.first())
            assertTrue(shown("Подходит большинству", substring = true))
            for (gone in listOf("Через API", "В обход API", "Авто ВК", "неофициальные", "хеш")) assertFalse(gone, shown(gone, substring = true))
        }
    }

    @Test
    fun providerIsAFieldOfPoSsylkamAloneAndDionAloneEntersAsAGuest() {
        // card p3-dion (D33, D36, D37; variants/dion/out/one-tunnel.png): «Провайдер» under «По ссылкам» only, «Как на
        // сервере» with the server's under it; the reserve said while the profile holds its links; on Dion with no VK link
        // to go on with, «Авторизация» reads «Только гостем» (D4)
        val room = java.net.URLEncoder.encode("https://dion.vc/event/kqz-mtr-wpa", "UTF-8")
        runBlocking {
            link.saveCsqttParticipantLink("csqtt://connect?v=2&host=home.example.net&peer=56000&password=pw&hashes=$OWNER&calls=hashes&dion=$room&prov=dion")
            link.saveVkIdentity(VkIdentity.Auto)
            store.pickConnection(LINK)
        }
        ActivityScenario.launch(MainActivity::class.java).use {
            openTunnel("Провайдер")
            compose.waitUntil(5_000) { shown("Как на сервере") && shown("Dion · запасной: VK") }
            assertEquals("the run takes the server's Dion", "dion", runBlocking { link.provider.first() })
            // the user picks VK: the reserve under it is Dion's room
            // «Провайдер» is the field below «Звонки», so its «Как на сервере» is the last one before the list opens
            compose.onAllNodes(hasText("Как на сервере")).onLast().performScrollTo().performClick()
            compose.waitUntil(5_000) { shown("Dion") && shown("VK") }
            compose.onAllNodes(hasText("VK")).onLast().performClick()
            compose.waitUntil(5_000) { shown("Запасной: Dion") }
            assertEquals("vk", runBlocking { link.provider.first() })
            // card p3-dion-account (D43, D48): «Свой звонок» keeps the field — with no Dion account on the phone the user's VK has
            // no reserve, and the server's Dion, which cannot serve the own call, reads «запасной: VK» — grey: the server's
            // choice colours no phone (D18, §22 Round 7; the review's F3)
            runBlocking { link.saveVkAccess(VkAccess.Around) }
            compose.waitUntil(5_000) { shown("Провайдер") && !shown("Запасной: Dion") }
            runBlocking { link.followServerProvider() }
            compose.waitUntil(5_000) { shown("Dion · запасной: VK") }
            // Dion with no VK link: «Только гостем»
            runBlocking {
                link.saveCsqttParticipantLink("csqtt://connect?v=2&host=home.example.net&peer=56000&password=pw&calls=hashes&dion=$room&prov=dion")
                link.followServerProvider()
                link.saveVkAccess(VkAccess.Hashes)
            }
            compose.waitUntil(5_000) { shown("Только гостем") && shown("В ссылках только Dion — вход гостем.") }
            assertNull("a guest of Dion's room starts with no account", runBlocking { link.startBlocker() })
        }
    }

    @Test
    fun autoAndNoEntryNeedNoAccount() {
        // card p3-teams-guests (T1, T4, T6; D12): «Авто» with no account — the sign-in secondary, its line, a start
        // not refused; «Без входа» — no account row at all; «По ссылкам» + «Без входа» — the red line and a refused start
        runBlocking {
            store.saveAutoJsRiskAcknowledged(true)
            own.saveVkAccess(VkAccess.Around)
            own.saveVkIdentity(VkIdentity.Auto)
        }
        ActivityScenario.launch(MainActivity::class.java).use {
            openTunnel("Авторизация")
            compose.waitUntil(5_000) { shown(SIGN_IN) && shown("Необязательно: запасной путь.") }
            assertFalse(shown(NEEDED))
            assertNull("a guest's own call starts with no account", runBlocking { own.startBlocker() })
            runBlocking { own.saveVkIdentity(VkIdentity.Guest) }
            compose.waitUntil(5_000) { !shown(SIGN_IN) && !shown("Необязательно: запасной путь.") }
            assertFalse(shown(ACCOUNT))
            assertNull(runBlocking { own.startBlocker() })
            runBlocking { own.saveVkAccess(VkAccess.Hashes) }
            compose.waitUntil(5_000) { shown("Нет ссылок VK Teams и комнат Dion — добавьте свою, выберите «Авто» или «Свой звонок».") }
            assertEquals(ConnectionStartBlocker.GuestLinks, runBlocking { own.startBlocker() })
        }
    }

    @Test
    fun theAuthorisationQuestionMarkSaysTheOperatorsText() {
        ActivityScenario.launch(MainActivity::class.java).use {
            openTunnel()
            compose.onNode(hasContentDescription("Подробнее: Авторизация")).performScrollTo().performClick()
            compose.waitUntil(5_000) { shown("Понятно") }
            // card p3-dion-account (variants/dion2/out/info.png): «Свой аккаунт», for both providers
            val tops = listOf("Как телефон входит в звонки:", "Авто. ", "Без входа. ", "Свой аккаунт. ", "Вход через аккаунт неофициальный")
                .map { top(compose.onAllNodes(hasText(it, substring = true)).fetchSemanticsNodes().single().config[SemanticsProperties.Text].first().text) }
            assertEquals("the list's order, the risk last", tops.sorted(), tops)
        }
    }

    @Test
    fun aLinksProfileHasTheFieldTooAndOnTheOwnCallTheServersHashesAreNotUsed() {
        runBlocking {
            store.pickConnection(LINK)
            own.saveVkAccessToken(token('b'), ID)
            link.saveVkAccess(VkAccess.Hashes)
        }
        ActivityScenario.launch(MainActivity::class.java).use {
            openTunnel()
            // «По хешам»: the account, then the server's hashes with the participant's own
            compose.waitUntil(5_000) { shown("с сервера — 1 (скрыты), свои — 0") && shown(ACCOUNT) }
            assertTrue(accountRow().boundsInRoot.top < top("Ссылки на звонки"))
            assertFalse(shown(UNUSED))
            assertNull(runBlocking { link.startBlocker() })
            // «Свой звонок»: the server's hashes are not used, and a start is sent out as the own call
            pick("По ссылкам", "Свой звонок")
            compose.waitUntil(5_000) { runBlocking { link.vkAccess.first() } == VkAccess.Around && shown(UNUSED) }
            assertFalse(shown("с сервера —", substring = true))
            val start = runBlocking { buildTunnelStartIntent(context, link) }!!
            assertEquals(VkAccess.Around, start.runRead()!!.access)
            ShellTestKit.tunnelOff()
            pick("Свой звонок", "По ссылкам")
            compose.waitUntil(5_000) { runBlocking { link.vkAccess.first() } == VkAccess.Hashes && shown("с сервера — 1 (скрыты), свои — 0") }
            assertFalse(shown(UNUSED))
        }
    }

    @Test
    fun withEveryServerHashTakenOutTheNoteSaysSoAndItsSignInChangesNoWay() {
        runBlocking {
            store.saveAutoJsRiskAcknowledged(true)
            link.saveVkAccess(VkAccess.Hashes)
            link.saveLinkHashesRemoved(setOf(OWNER))
            store.pickConnection(LINK)
        }
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            openTunnel()
            compose.waitUntil(5_000) { shown(REMOVED) }
            assertTrue(shown("Верните их, добавьте свои или выберите «Свой звонок» — иначе подключение не начнётся."))
            assertTrue(shown("Свои ссылки"))
            // the note's «Войти в VK» opens the sign-in for this profile, and the way stays (plan §3.1)
            compose.onAllNodes(hasText(SIGN_IN)).onLast().performScrollTo().performClick()
            var route: Pair<String, String>? = null
            compose.waitUntil(10_000) {
                scenario.onActivity { activity -> route = activity.nav.stack.lastOrNull()?.let { it.route to it.arg } }
                route?.first == Routes.VK_SIGN_IN
            }
            assertEquals(LINK, Routes.vkSignInArg(route!!.second))
            // its own ✕ closes it (the question before the first sign-in is answered in this test's setup)
            compose.waitUntil(10_000) { shown("Войдите в аккаунт VK") }
            compose.onAllNodes(hasContentDescription("Закрыть")).onLast().performClick()
            compose.waitUntil(5_000) { shown(REMOVED) }
            assertEquals(VkAccess.Hashes, runBlocking { link.vkAccess.first() })
            // with an account on the phone the note has no sign-in: only «Свои хеши»
            runBlocking { own.saveVkAccessToken(token('c'), ID) }
            compose.waitUntil(5_000) { shown(ACCOUNT) }
            assertEquals("the field's own button is gone too", 0, compose.onAllNodes(hasText(SIGN_IN)).fetchSemanticsNodes().size)
            assertEquals(ConnectionStartBlocker.Hashes, runBlocking { link.startBlocker() })
        }
    }

    @Test
    fun aLinkWithNoHashesSaysSoInTheHashesWayAndNothingInTheOwnCall() {
        runBlocking {
            link.saveCsqttParticipantLink(linkOf(hashes = emptyList()))
            link.saveVkAccess(VkAccess.Hashes)
            store.pickConnection(LINK)
        }
        ActivityScenario.launch(MainActivity::class.java).use {
            openTunnel()
            compose.waitUntil(5_000) { shown("Нет ссылок на звонки") }
            runBlocking { link.saveVkAccess(VkAccess.Around) }
            compose.waitUntil(5_000) { !shown("Нет ссылок на звонки") }
            assertTrue(shown(SIGN_IN))
            assertFalse("no server's set: nothing of the server's to say", shown(UNUSED))
            // an old link with its owner's token: the token is ignored, and the field stands as on any link
            runBlocking { link.saveCsqttParticipantLink(linkOf(hashes = emptyList(), token = token('t'))) }
            compose.waitUntil(5_000) { shown(FIELD) }
            assertFalse(shown("VK-токен владельца в ссылке"))
            assertEquals(ConnectionStartBlocker.Account, runBlocking { link.startBlocker() })
        }
    }

    /**
     * The hashes sheet's hint (plan VK-ACCOUNT-ENTRY §3.1.8; the canvas, vk-account-entry/hint): under «Свои хеши», above
     * the fields, on a link's sheet and on an own server's — «Свой сервер без хешей — та же строка».
     */
    @Test
    fun theHashesSheetSaysWhereToGetAHashUnderTheOwnHashesOnBothSheets() {
        runBlocking { own.saveVkAccess(VkAccess.Hashes) }
        val hint = "Как получить: в VK — Звонки → Создать звонок → Скопировать ссылку."
        ActivityScenario.launch(MainActivity::class.java).use {
            for (profile in listOf(OWN, LINK)) {
                runBlocking {
                    store.pickConnection(profile)
                    if (profile == LINK) link.saveVkAccess(VkAccess.Hashes)
                }
                openTunnel()
                compose.onAllNodes(hasText("Ссылки на звонки", substring = true)).onFirst().performScrollTo().performClick()
                // card p3-phone-2 (D6): how to get a link is the VK tab's — the one it opens on when the profile holds a VK link
                // («VK 1»), a tap away when not
                compose.waitUntil(5_000) { compose.onAllNodes(vkTab).fetchSemanticsNodes().isNotEmpty() }
                compose.onNode(vkTab).performClick()
                compose.waitUntil(5_000) { compose.onAllNodes(vkTab and isSelected()).fetchSemanticsNodes().isNotEmpty() }
                compose.waitUntil(5_000) { shown(hint, substring = true) }
                // the check asks VK as the account: with none on the phone its button is the sign-in (plan §3.1.8)
                assertTrue("$profile", shown("Войдите в VK, чтобы проверить", substring = true))
                assertTrue("$profile", top("Свои ссылки") < top(compose.onAllNodes(hasText(hint, substring = true)).fetchSemanticsNodes().single().config[SemanticsProperties.Text].first().text))
                assertTrue("$profile: above the first field", bounds("Свои ссылки").bottom <= compose.onAllNodes(hasText("Ссылка 1", substring = true)).fetchSemanticsNodes().first().boundsInRoot.top)
                androidx.test.espresso.Espresso.pressBack()
                compose.waitUntil(5_000) { !shown(hint, substring = true) }
                compose.onNodeWithText("Главная").performClick()
            }
        }
    }

    /** Card p3-server-data, since P3 B4b-1 from a read-back: the server's panel is the profile's own, a file brings it back. */
    @Test
    fun aReadBacksAndASettingsFilesServerAreTheProfilesPanel() = runBlocking {
        assertNull("no server on the profile yet", own.panelAccess(OWN))
        vps = ShellTestKit.aServerFor(store, OWN, "203.0.113.25", mainPassword = "pw-twenty-five")
        val panel = own.panelAccess(OWN)!!
        assertEquals("https://203.0.113.25:${CsqttConstants.Network.DEFAULT_SERVER_WEB_PORT}/secret-path-0000/", panel.url)
        assertEquals("web-pass", panel.password)
        val file = JSONObject(store.exportConfigJson(false, true, false, false))
        file.getJSONObject("deploy").put("deploy_ip", "203.0.113.99").put("secret_path_uuid", "other-path")
        assertTrue(store.importConfigJson(file.toString(), false, true, false, false))
        assertTrue(own.panelAccess(OWN)!!.url.contains("203.0.113.99"))
        store.deleteVps(vps, withProfiles = false)
        vps = -1
        assertTrue("the panel stays the profile's", own.panelAccess(OWN)!!.url.contains("other-path"))
    }

    /** The install's VK device id (plan VK-ACCOUNT-ENTRY §2.1): made the first time it is asked, the same ever after. */
    @Test
    fun theInstallHasOneVkDeviceIdMadeOnce() = runBlocking {
        val first = store.vkDeviceId()
        assertTrue(first, Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}").matches(first))
        assertEquals(first, store.vkDeviceId())
        assertEquals("every profile's store reads the one id", first, own.vkDeviceId())
    }

    @Test
    fun aSettingsFileBringsItsWayBackAndATokenIsCheckedAsAPaste() = runBlocking {
        store.pickConnection(LINK)
        link.saveVkAccess(VkAccess.Around)
        link.saveStreamsPerHash(8)
        suspend fun import(json: String) = assertTrue(store.importConfigJson(json, false, true, false, false))
        val file = store.exportConfigJson(false, true, false, false)
        link.saveVkAccess(VkAccess.Hashes)
        link.saveStreamsPerHash(2)
        import(file)
        assertEquals("the file names a way, and the way comes back", VkAccess.Around, link.vkAccess.first())
        // «Потоки на хеш» too (the review's F5)
        assertEquals(8, link.streamsPerHash.first())
        // a file that names a token: its account is the phone's, for every connection
        assertEquals("", own.vkAccessToken.first())
        import(JSONObject(file).apply { getJSONObject("deploy").put("vk_access_token", token('f')) }.toString())
        assertEquals(token('f'), own.vkAccessToken.first())
        // a text that is no token, and a token that expires, are passed over
        val expiring = "https://oauth.vk.com/blank.html#access_token=${token('x')}&expires_in=86400&user_id=5500055"
        for (bad in listOf("not-a-token", expiring)) {
            import(JSONObject(file).apply { getJSONObject("deploy").put("vk_access_token", bad) }.toString())
            assertEquals(bad, token('f'), own.vkAccessToken.first())
        }
    }
}

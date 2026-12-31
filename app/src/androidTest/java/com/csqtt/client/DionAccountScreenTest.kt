package com.csqtt.client

import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.csqtt.client.ui.tunnel.ServerAccountUi
import com.csqtt.client.ui.tunnel.ServerAccounts
import com.csqtt.client.ui.tunnel.ServerDionAccounts
import com.csqtt.client.ui.tunnel.ServerDionUi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.BeforeClass
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Card p3-dion-account (plan CALL-PROVIDERS §20.6, §20.13; boards variants/dion2/out/provider-d48.png, lists.png, accounts.png):
 * «Свой звонок» on Dion on «Туннель» — «Провайдер» with its reserve in the field (D48), the phone's «Аккаунт Dion» row and
 * its list «Аккаунты Dion» with the delete question, a lapsed sign-in with a working room said in grey (D45), and the start
 * that runs on the phone's Dion with no VK account under «Свой аккаунт». The bench's own Dion sign-in is stashed and put back.
 */
@RunWith(AndroidJUnit4::class)
class DionAccountScreenTest {
    companion object {
        @JvmStatic
        @BeforeClass
        fun noSystemPromptsOverTheApp() = ShellTestKit.noSystemPromptsOverTheApp()

        private const val OWN = 27
        private const val EMAIL = "anna@example.ru"

        fun jwt(claims: JSONObject): String {
            val encode = { bytes: ByteArray -> android.util.Base64.encodeToString(bytes, android.util.Base64.URL_SAFE or android.util.Base64.NO_PADDING or android.util.Base64.NO_WRAP) }
            return encode("""{"alg":"HS256"}""".toByteArray()) + "." + encode(claims.toString().toByteArray()) + ".sig"
        }
    }

    @get:Rule
    val compose = createEmptyComposeRule()

    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val store by lazy { SettingsStore(context) }
    private val own by lazy { SettingsStore(context, ProfileScope.Fixed(OWN)) }
    private var vkBefore = emptyList<Removed>()
    private var dionBefore: Pair<String?, String?> = null to null
    private val now get() = System.currentTimeMillis() / 1000

    @Before
    fun anOwnServerOnTheOwnCallWithDionPicked() = runBlocking {
        vkBefore = store.vkAccounts.first().map { store.removeVkAccount(it.key) }
        dionBefore = store.dionAccountsStash()
        store.dionAccountsRestore(null to null)
        store.clearProfile(OWN)
        store.saveProfileConnectionSettings(OWN, peer = "203.0.113.27", serverPeerPort = 46000, connectionPassword = "pw-twenty-seven", workersPerHash = 20)
        own.saveVkAccess(VkAccess.Around)
        own.saveVkIdentity(VkIdentity.Auto)
        own.saveProvider(Provider.DION)
        store.pickConnection(OWN)
    }

    @After
    fun restore(): Unit = runBlocking {
        ShellTestKit.tunnelOff()
        store.pickConnection(0)
        store.deleteProfile(OWN)
        store.vkAccounts.first().forEach { store.removeVkAccount(it.key) }
        vkBefore.asReversed().forEach { store.restoreRemoved(it) }
        store.dionAccountsRestore(dionBefore)
    }

    private fun shown(text: String, substring: Boolean = false): Boolean =
        compose.onAllNodes(hasText(text, substring = substring)).fetchSemanticsNodes().isNotEmpty()

    private fun openTunnel() {
        compose.waitUntil(10_000) { shown("Туннель") }
        compose.onNodeWithText("Туннель").performClick()
        compose.waitUntil(10_000) { shown("Провайдер") }
    }

    private suspend fun signedIn(room: String = "own-room", refreshEnds: Long = now + 30 * 86400) {
        val access = jwt(JSONObject().put("exp", now + 60 * 3600).put("user_id", "u-27"))
        val refresh = jwt(JSONObject().put("exp", refreshEnds).put("refresh_id", "r"))
        store.saveDionAccount("u-27", access, refresh, refreshEnds, EMAIL)
        if (room.isNotEmpty()) store.dionRoomMade("u-27", room)
    }

    @Test
    fun withNoDionAccountTheFieldSaysVkCarriesItAndTheSignInIsOffered() {
        ActivityScenario.launch(MainActivity::class.java).use {
            openTunnel()
            // D48: Dion picked, nothing to make its room with — «Запасной: VK» in the field itself, the sign-in under the rows
            compose.waitUntil(5_000) { shown("Запасной: VK") && shown("Войти в Dion") }
            assertTrue("no Dion account row without an account", !shown("Аккаунт Dion"))
        }
    }

    @Test
    fun theSignedInAccountIsTheRowAndItsListDeletesIt() {
        runBlocking { signedIn() }
        ActivityScenario.launch(MainActivity::class.java).use {
            openTunnel()
            compose.waitUntil(5_000) { shown("$EMAIL · комната готова") && shown("Запасной: VK") }
            compose.onNodeWithText("Аккаунт Dion").performScrollTo().performClick()
            compose.waitUntil(5_000) { shown("Аккаунты Dion") && shown("Аккаунт 1") }
            assertTrue(shown("Войти в другой аккаунт Dion"))
            compose.onNode(hasContentDescription("Удалить: Аккаунт 1")).performClick()
            compose.waitUntil(5_000) { shown("Удалить аккаунт Dion?") }
            assertTrue("what stays is said", shown("Встреча в вашем Dion — удалите её там, если не нужна"))
            compose.onNodeWithText("Удалить").performClick()
            compose.waitUntil(5_000) { shown("Аккаунт Dion удалён с этого телефона") }
            assertEquals(emptyList<DionAccounts.Entry>(), runBlocking { store.dionAccounts.first() })
        }
    }

    @Test
    fun aLapsedSignInWithAWorkingRoomIsNothingRed() {
        // D45: the room still serves guests — the row says the sign-in ended, grey, and the run is still Dion's
        runBlocking { signedIn(refreshEnds = now - 60) }
        ActivityScenario.launch(MainActivity::class.java).use {
            openTunnel()
            compose.waitUntil(5_000) { shown("$EMAIL · вход закончился · комната готова") && shown("Запасной: VK") }
            assertTrue("usable: its room", runBlocking { store.dionUsable.first() })
        }
    }

    /**
     * csqtt 2.6.1 item 4: an own server's third button offers the phone's accounts whose sign-in still renews, says what is
     * left on the phone, and with no answer from the server's panel sends nothing and keeps the account.
     */
    @Test
    fun theMoveToTheServerOffersOnlyALiveSignInAndKeepsItWhenTheServerIsSilent() {
        val vps = runBlocking {
            signedIn()
            store.saveDionAccount("a-lapsed", jwt(JSONObject().put("exp", now - 90)), jwt(JSONObject().put("exp", now - 60)), now - 60, "boris@example.ru")
            store.selectDionAccount("u-27")
            ShellTestKit.aServerFor(store, OWN, "127.0.0.1", "MainPass16chars00")
        }
        val none = ServerDionUi(ServerDionAccount.Status(ServerVkAccount.STATE_NONE))
        try {
            ServerDionAccounts.states[OWN] = none
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                compose.waitUntil(10_000) { shown("Главная") }
                scenario.onActivity { it.nav.open(com.csqtt.client.ui.shell.Routes.dionAccounts(OWN)) }
                val move = hasContentDescription("Перенести аккаунт с телефона")
                compose.waitUntil(10_000) { compose.onAllNodes(move).fetchSemanticsNodes().isNotEmpty() }
                compose.onNode(move).performScrollTo().performClick()
                compose.waitUntil(5_000) { shown("Аккаунт с телефона") }
                // (the lists' own reading of the silent panel is over, and what it said is not the move's)
                compose.waitUntil(20_000) { ServerDionAccounts.states[OWN]?.line != null }
                scenario.onActivity { ServerDionAccounts.states[OWN] = none }
                compose.waitUntil(5_000) { shown("$EMAIL · выбран на этом телефоне") }
                // (the lapsed one is still in «Аккаунты Dion» under this sheet, with what is wrong with it)
                assertTrue("a sign-in that ended is not offered", !shown("boris@example.ru"))
                assertTrue(shown("Встреча телефона останется в вашем Dion", substring = true) && shown("«Свой звонок» на телефоне не пойдёт через Dion", substring = true))
                compose.onNodeWithText("Перенести").performClick()
                compose.waitUntil(20_000) { shown("Панель сервера не ответила") }
                assertEquals(listOf("a-lapsed", "u-27"), runBlocking { store.dionAccounts.first() }.map { it.key })
            }
        } finally {
            ServerDionAccounts.states.remove(OWN)
            runBlocking { store.deleteVps(vps, withProfiles = false) }
        }
    }

    /**
     * csqtt 2.6.1 item 43: the server's section stands in both lists whatever its panel does — asked, silent, too old for
     * Dion — with no button that could not land, and each opening asks again.
     */
    @Test
    fun theServersSectionStandsWhateverItsPanelDoesAndEachOpeningAsksAgain() {
        val section = "Сервер «"
        val asking = "Спрашиваем панель сервера…"
        val silent = "Панель сервера не ответила"
        val move = hasContentDescription("Перенести аккаунт с телефона")
        // holds what connects until it is let go: a panel that has not answered yet
        val door = java.net.ServerSocket(46002, 16, java.net.InetAddress.getByName("127.0.0.1"))
        val held = java.util.concurrent.LinkedBlockingQueue<java.net.Socket>()
        val taking = kotlin.concurrent.thread { runCatching { while (true) held.put(door.accept()) } }
        val vps = runBlocking {
            signedIn()
            ShellTestKit.aServerFor(store, OWN, "127.0.0.1", "MainPass16chars00")
        }
        fun letGo() = checkNotNull(held.poll(10, java.util.concurrent.TimeUnit.SECONDS)) { "the panel was not asked" }.close()
        try {
            ServerDionAccounts.states.remove(OWN)
            ServerAccounts.states.remove(OWN)
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                compose.waitUntil(10_000) { shown("Главная") }
                for (route in listOf(com.csqtt.client.ui.shell.Routes.dionAccounts(OWN), com.csqtt.client.ui.shell.Routes.vkAccounts(OWN))) repeat(2) { opening ->
                    scenario.onActivity { it.nav.open(route) }
                    compose.waitUntil(10_000) { shown(asking) }
                    assertTrue("$route, opening $opening", shown(section, substring = true) && !shown(silent))
                    letGo()
                    // (the platform may try the TLS once more)
                    compose.waitUntil(10_000) { held.poll()?.close(); shown(silent) }
                    assertEquals("said once", 1, compose.onAllNodes(hasText(silent)).fetchSemanticsNodes().size)
                    assertTrue("no button that could not land", compose.onAllNodes(move).fetchSemanticsNodes().isEmpty())
                    scenario.onActivity { it.nav.closeRoutes(route.route) }
                    compose.waitUntil(5_000) { !shown(section, substring = true) }
                }
                scenario.onActivity {
                    ServerDionAccounts.states[OWN] = ServerDionUi(ServerDionAccount.Status(ServerVkAccount.STATE_NONE, known = false))
                    it.nav.open(com.csqtt.client.ui.shell.Routes.dionAccounts(OWN))
                }
                compose.waitUntil(10_000) { shown("Эта версия сервера не знает Dion — обновите сервер") }
                assertTrue(shown(section, substring = true) && compose.onAllNodes(move).fetchSemanticsNodes().isEmpty())
                letGo()
            }
        } finally {
            door.close()
            taking.join(5_000)
            held.forEach { it.close() }
            ServerDionAccounts.states.remove(OWN)
            ServerAccounts.states.remove(OWN)
            runBlocking { store.deleteVps(vps, withProfiles = false) }
        }
    }

    /** A server made anew for its owner's proxy alone, then one on swgPanel in the profile's place: neither shows the old one's account (item 43's review). */
    @Test
    fun anotherServerInTheProfilesPlaceShowsNothingOfTheOldOne() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext
        // (nothing listens on the panel's port: its answer is a failure at once)
        val vps = ShellTestKit.aServerFor(store, OWN, "127.0.0.1", "MainPass16chars00")
        try {
            withContext(Dispatchers.Main) {
                ServerDionAccounts.refresh(store, OWN, context)
                ServerAccounts.refresh(store, OWN, context)
                ServerDionAccounts.states[OWN] = ServerDionUi(ServerDionAccount.Status(ServerVkAccount.STATE_NONE, known = true))
                ServerAccounts.states[OWN] = ServerAccountUi(ServerVkAccount.Status(ServerVkAccount.STATE_OK, "7007", "paste", 0, "", ""))
                ServerDionAccounts.refresh(store, OWN, context)
                assertTrue("the same server's stays through a silence", ServerDionAccounts.states[OWN]?.status != null)
                store.savePanelsLocal(mapOf(OWN to true))
                // «Туннель»'s own reading: such a panel is not asked, and its rows say nothing of it (item 45)
                ServerDionAccounts.refresh(store, OWN, context, asked = false)
                ServerAccounts.refresh(store, OWN, context, asked = false)
                assertNull(ServerDionAccounts.states[OWN])
                assertNull(ServerAccounts.states[OWN])
                // the lists' reading goes over the server's SSH, where nothing listens either
                ServerDionAccounts.refresh(store, OWN, context)
                ServerAccounts.refresh(store, OWN, context)
                val silent = context.getString(R.string.server_account_unreachable)
                assertEquals(ServerDionUi(unreachable = true, line = silent), ServerDionAccounts.states[OWN])
                assertEquals(ServerAccountUi(unreachable = true, line = silent), ServerAccounts.states[OWN])
                // the server is deleted, and one on swgPanel takes the profile's place
                store.deleteProfile(OWN)
                val link = SwgDevice("203.0.113.63", 56002, "DevPass16chars000", listOf("E".repeat(20)), emptyList(), emptyList(), "", "", false).link("Тестовый csqtt0")
                checkNotNull(store.saveSwgProfile(link, OWN, "Тестовый csqtt0", vps, SwgRef("vps:$vps", "n1", "csqtt0")))
                ServerDionAccounts.refresh(store, OWN, context)
                ServerAccounts.refresh(store, OWN, context)
                assertEquals(ServerDionUi(swg = true), ServerDionAccounts.states[OWN])
                assertEquals(ServerAccountUi(swg = true), ServerAccounts.states[OWN])
            }
        } finally {
            ServerDionAccounts.states.remove(OWN)
            ServerAccounts.states.remove(OWN)
            store.deleteProfile(OWN)
            store.deleteVps(vps, withProfiles = false)
        }
    }

    /** csqtt 2.6.1 item 16: a start still being prepared (no run has its parameters) names the profile's Dion, not VK. */
    @Test
    fun aStartsFirstLineOnHomeIsDions() {
        runBlocking { signedIn() }
        ActivityScenario.launch(MainActivity::class.java).use {
            compose.waitUntil(10_000) { shown("Главная") }
            compose.waitForIdle()
            TunnelManager.starting.value = true
            compose.waitUntil(5_000) { shown("Получение доступа Dion…") }
            assertTrue("VK is not named", !shown("Получение доступа VK…"))
            // VK picked: the same moment of the start is VK's
            runBlocking { own.saveProvider(Provider.VK) }
            compose.waitUntil(5_000) { shown("Получение доступа VK…") }
        }
    }

    /** The same line «По ссылкам» after a check found the VK link dead (the start leaves it out), and «С сервера» by the kept logins. */
    @Test
    fun theFirstLineFollowsTheLinksAStartUsesAndTheServersLogins() {
        val link = "D".repeat(20)
        runBlocking {
            own.saveVkAccess(VkAccess.Hashes)
            own.saveProvider(Provider.VK)
            own.saveVkHashesOnly("$link,https://dion.vc/event/kqz-mtr-wpa")
        }
        ActivityScenario.launch(MainActivity::class.java).use {
            compose.waitUntil(10_000) { shown("Главная") }
            compose.waitForIdle()
            TunnelManager.starting.value = true
            compose.waitUntil(5_000) { shown("Получение доступа VK…") }
            runBlocking { own.mergeVkHashCheckResults(mapOf(link to VkHashValidationStatus.Invalid)) }
            compose.waitUntil(5_000) { shown("Получение доступа Dion…") }
            runBlocking { own.saveVkAccess(VkAccess.Server) }
            compose.waitUntil(5_000) { shown("Получение доступа VK…") }
            runBlocking {
                own.saveServerLogins("203.0.113.27:46000", "pw-twenty-seven", """{"groups": [[{"k": "d", "e": ${now + 600}}]]}""")
            }
            compose.waitUntil(5_000) { shown("Получение доступа Dion…") }
        }
    }

    @Test
    fun ownAccountWithNoVkAccountStartsOnThePhonesDion() = runBlocking {
        own.saveVkIdentity(VkIdentity.Account)
        assertEquals("no Dion, no VK: «Войдите в VK»", ConnectionStartBlocker.Account, own.startBlocker())
        signedIn()
        assertNull("the phone's Dion carries the start (§20.6 P2)", own.startBlocker())
        // «Без входа» uses no account: the phone's Dion cannot serve it, and no Dion row stands
        own.saveVkIdentity(VkIdentity.Guest)
        assertNull(own.startBlocker())
    }
}

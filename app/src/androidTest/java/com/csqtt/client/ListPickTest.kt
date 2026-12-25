package com.csqtt.client

import android.content.Intent
import android.net.Uri
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isSelected
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onLast
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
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
 * Card p3-list-pick (the operator, 2026-11-29: «Keep the tunnel»): with the tunnel on, a tap on a row of «Главная» or of
 * «Профили» opened from it — and «Выбрать» of the message after a link is added — picks nothing when the profile cannot
 * connect: the switch onto it would have ended the tunnel. The connection stays, no reconnect is asked, a message says
 * «Профиль не выбран: не хватает настроек», and its «Открыть» shows that profile on «Туннель» with what it lacks marked
 * under «Профиль не выбран: исправьте поля ниже». With no tunnel to end the pick is made.
 *
 * «Гамма» is the profile the old check and the form's marks read differently from the switch (the check's K4 of card
 * p3-list-notes): a link whose owner's hashes were all taken out, with a VK account stored in an auto mode. The switch
 * never uses a stored account beside an owner's set; the form marked nothing for it.
 */
@RunWith(AndroidJUnit4::class)
class ListPickTest {
    companion object {
        @JvmStatic
        @BeforeClass
        fun noSystemPromptsOverTheApp() = ShellTestKit.noSystemPromptsOverTheApp()

        private const val SLOT = 9
        private const val SHEET = "Мои профили"
        private const val ALL = "Все профили и подписки"
        private const val REFUSED = "Профиль не выбран: не хватает настроек"
        private const val OPEN = "Открыть"
        private const val OVER_FORM = "Профиль не выбран: исправьте поля ниже"
        private const val CONNECTION = "Подключение: Альфа"
        private const val READY = "Нажмите С, чтобы подключиться"
        private val ACCOUNT_TOKEN = "vk1.a." + "g".repeat(40)
        private const val ZETA = "zeta.example.net"
        private val HASH = "E".repeat(20)
        private val SENT = "S".repeat(20)
    }

    @get:Rule
    val compose = createEmptyComposeRule()

    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val store by lazy { SettingsStore(context) }
    private lateinit var layoutBefore: HomeLayout
    private lateinit var orderBefore: List<Int>
    private var beta = -1
    private var gamma = -1
    private var delta = -1
    private val sent = mutableListOf<Intent>()
    private val sendBefore = reconnectSend

    // a server on «По хешам» says so in its links (card p3-vk-account-entry, plan §4a): a profile made from one connects by
    // the hashes, so one without a hash of its server's cannot connect — what these picks are refused for
    private fun link(host: String, hashes: String = "&hashes=$HASH") = "csqtt://connect?v=2&host=$host.example.net&peer=46000&password=pw$hashes&calls=hashes"
    private fun slot(profile: Int) = SettingsStore(context, ProfileScope.Fixed(profile))
    private fun shown(text: String): Boolean = compose.onAllNodes(hasText(text, substring = true)).fetchSemanticsNodes().isNotEmpty()
    private fun last(text: String): SemanticsNodeInteraction = compose.onAllNodes(hasText(text, substring = true)).onLast()
    private fun row(name: String): SemanticsNodeInteraction = compose.onAllNodes(hasText(name, substring = true) and hasClickAction()).onLast()
    private fun tinted(name: String): Boolean = compose.onAllNodes(isSelected() and hasText(name, substring = true)).fetchSemanticsNodes().isNotEmpty()
    private fun connection() = runBlocking { store.connectionProfile.first() }
    private fun onScreen() = runBlocking { store.activeProfile.first() }
    private fun nothingAskedOfTheTunnel() {
        assertTrue("the tunnel was asked to move: ${sent.map { it.action }}", sent.isEmpty())
        assertNull(TunnelManager.switchTarget)
    }

    @Before
    fun profiles() = runBlocking {
        layoutBefore = store.homeLayout.first()
        orderBefore = store.profileOrder.first()
        store.saveHomeLayout(HomeLayout.List)
        (context.applicationContext as CsqttApplication).owners.messages.let { messages ->
            messages.current.value?.let { messages.dismiss(it.id) }
        }
        store.clearProfile(SLOT)
        store.pickConnection(SLOT)
        store.importLink(link("alpha"), target = SLOT, name = "Альфа")
        beta = store.importLink(link("beta"), target = null, name = "Бета")!!.first
        // every hash of its server taken out: on «По хешам» the switch has nothing to connect it with, though the phone
        // holds the account both ways need (stored here)
        gamma = store.importLink(link("gamma"), target = null, name = "Гамма")!!.first
        slot(gamma).saveLinkHashesRemoved(setOf(HASH))
        slot(gamma).saveVkAccessToken(ACCOUNT_TOKEN, "")
        // the link's own hashes taken out too — and a set its server sent since, which is the one a run counts
        delta = store.importLink(link("delta"), target = null, name = "Дельта")!!.first
        slot(delta).saveLinkHashesRemoved(setOf(HASH))
        store.saveReceivedHashes(delta, listOf(SENT), link("delta"))
        store.saveProfileMove(listOf(SLOT, beta, gamma, delta))
        // there is no tunnel to reconnect: what a pick sends to the service is recorded
        reconnectSend = { _, intent -> sent += intent }
    }

    @After
    fun restore(): Unit = runBlocking {
        reconnectSend = sendBefore
        TunnelManager.autoPausedForWifi.value = false
        ShellTestKit.tunnelOff()
        store.removeVkAccount(VkAccounts.tokenKey(ACCOUNT_TOKEN))
        store.pickConnection(0)
        listOf(SLOT, beta, gamma, delta).forEach { store.deleteProfile(it) }
        store.profileEntries.first().filter { it.name == ZETA }.forEach { store.deleteProfile(it.index) }
        store.saveProfileMove(orderBefore)
        store.saveHomeLayout(layoutBefore)
    }

    @Test
    fun aTapOnARowThatCannotConnectKeepsTheTunnelAndItsMessageOpensTheForm() {
        LogBook.app.clear()
        ShellTestKit.tunnelOn(SLOT)
        ActivityScenario.launch(MainActivity::class.java).use {
            compose.waitUntil(10_000) { shown("Гамма") && tinted("Альфа") }
            row("Гамма").performScrollTo().performClick()
            compose.waitUntil(5_000) { shown(REFUSED) && shown(OPEN) }
            compose.waitForIdle()
            // nothing was picked: the connection and its tint stay, the tunnel was asked nothing
            assertEquals(SLOT, connection())
            assertEquals("the screens were moved onto the profile", SLOT, onScreen())
            assertTrue(tinted("Альфа") && !tinted("Гамма"))
            nothingAskedOfTheTunnel()
            assertTrue(
                "«Логи» do not say why the pick was not made",
                LogBook.app.snapshot().any { it.key == "pick_configuration_Hashes" && "Профиль не выбран" in it.message },
            )

            // «Открыть»: «Туннель» on that profile — a look — with what it lacks marked under the pick's own line
            last(OPEN).performClick()
            compose.waitUntil(5_000) { shown("Дополнительно") && onScreen() == gamma && shown(OVER_FORM) }
            assertEquals(1, compose.onAllNodes(hasText(OVER_FORM)).fetchSemanticsNodes().size)
            assertFalse("the line is a start's, which nobody asked for", shown("Запуск не начат"))
            assertTrue(shown(CONNECTION) && shown("Сменить"))
            assertEquals(SLOT, connection())
            nothingAskedOfTheTunnel()

            // With no tunnel to end the same tap is a pick. Made on «Главная», with the form out of sight, it ends the
            // refusal all the same: the connection moves on, the profile is looked at again, and nothing of the
            // refusal comes back with its form (the review's F2)
            ShellTestKit.tunnelOff()
            compose.onNodeWithText("Главная").performClick()
            compose.waitUntil(5_000) { shown("Гамма") && tinted("Альфа") }
            row("Гамма").performScrollTo().performClick()
            compose.waitUntil(5_000) { connection() == gamma && tinted("Гамма") }
            compose.waitForIdle()
            assertFalse("a pick that was made is said as refused", shown(REFUSED))
            assertTrue(sent.isEmpty())
            row("Альфа").performScrollTo().performClick()
            compose.waitUntil(5_000) { connection() == SLOT && tinted("Альфа") }
            runBlocking { store.saveActiveProfile(gamma) }
            compose.onNodeWithText("Туннель").performClick()
            compose.waitUntil(5_000) { shown("Дополнительно") && onScreen() == gamma && shown("Сменить") }
            compose.waitForIdle()
            assertFalse("the refusal came back with the profile's form", shown("исправьте поля ниже"))
        }
    }

    @Test
    fun inTheSheetOpenedFromHomeARefusedPickLeavesTheSheetOpen() {
        ShellTestKit.tunnelOn(SLOT)
        ActivityScenario.launch(MainActivity::class.java).use {
            compose.waitUntil(10_000) { shown(ALL) }
            last(ALL).performScrollTo().performClick()
            compose.waitUntil(5_000) { shown(SHEET) }
            row("Гамма").performClick()
            compose.waitUntil(5_000) { shown(REFUSED) && shown(OPEN) }
            compose.waitForIdle()
            // the sheet stays: nothing was chosen, and the message stands in it
            assertTrue("the sheet closed on a pick that was not made", shown(SHEET))
            assertEquals(SLOT, connection())
            nothingAskedOfTheTunnel()

            // «Открыть» closes the sheet and shows the profile on «Туннель»
            last(OPEN).performClick()
            compose.waitUntil(5_000) { !shown(SHEET) && shown("Дополнительно") && onScreen() == gamma && shown(OVER_FORM) }
            assertEquals(SLOT, connection())
            nothingAskedOfTheTunnel()

            // with no tunnel to end the same tap is a pick, and the form it leads back to has no line of a refusal
            ShellTestKit.tunnelOff()
            compose.onNodeWithText("Главная").performClick()
            compose.waitUntil(5_000) { shown("Гамма") && tinted("Альфа") }
            row("Гамма").performScrollTo().performClick()
            compose.waitUntil(5_000) { connection() == gamma && tinted("Гамма") }
            compose.onNodeWithText("Туннель").performClick()
            compose.waitUntil(5_000) { shown("Дополнительно") && onScreen() == gamma }
            compose.waitForIdle()
            assertFalse("a refusal's line is left over the form of a profile that was picked since", shown("исправьте поля ниже"))
        }
    }

    /**
     * A refusal is taken by the screen once and kept no longer: the app opened anew under the same tunnel — swiped
     * away and started again, the process still there — does not mark the form for it a second time.
     */
    @Test
    fun aRefusalTakenIsNotTakenAgainByTheAppOpenedAnew() {
        ShellTestKit.tunnelOn(SLOT)
        ActivityScenario.launch(MainActivity::class.java).use {
            compose.waitUntil(10_000) { shown("Гамма") && tinted("Альфа") }
            row("Гамма").performScrollTo().performClick()
            compose.waitUntil(5_000) { shown(REFUSED) && shown(OPEN) }
            last(OPEN).performClick()
            compose.waitUntil(5_000) { shown("Дополнительно") && onScreen() == gamma && shown(OVER_FORM) }
        }
        ActivityScenario.launch(MainActivity::class.java).use {
            compose.waitUntil(10_000) { shown("Главная") }
            runBlocking { store.saveActiveProfile(gamma) }
            compose.onNodeWithText("Туннель").performClick()
            compose.waitUntil(5_000) { shown("Дополнительно") && onScreen() == gamma && shown("Сменить") }
            compose.waitForIdle()
            assertFalse("the refusal of before was taken again", shown("исправьте поля ниже"))
        }
    }

    /**
     * «Главная» counts the set the server sent, as a start does: a connection whose link's own hashes were all taken
     * out is ready to start on the server's — and one with nothing to connect with is not.
     */
    @Test
    fun homeCountsTheSetTheServerSentForItsConnection() {
        runBlocking { store.pickConnection(delta) }
        ActivityScenario.launch(MainActivity::class.java).use {
            compose.waitUntil(10_000) { tinted("Дельта") && shown(READY) }
            runBlocking { store.pickConnection(gamma) }
            compose.waitUntil(5_000) { tinted("Гамма") && !shown(READY) }
        }
    }

    @Test
    fun aProfileThatCanConnectIsPickedAndTheTunnelIsAskedOntoIt() {
        ShellTestKit.tunnelOn(SLOT)
        ActivityScenario.launch(MainActivity::class.java).use {
            compose.waitUntil(10_000) { shown("Бета") && tinted("Альфа") }
            row("Бета").performScrollTo().performClick()
            compose.waitUntil(5_000) { connection() == beta && sent.size == 1 }
            assertEquals(CsqttConstants.General.ACTION_SWITCH_PROFILE, sent.single().action)
            assertEquals(beta, TunnelManager.switchTarget)
            // the set the server sent is the one counted: with the link's own hashes all taken out the profile connects
            row("Дельта").performScrollTo().performClick()
            compose.waitUntil(5_000) { connection() == delta && sent.size == 2 }
            assertEquals(delta, TunnelManager.switchTarget)
            assertFalse(shown(REFUSED))
        }
    }

    @Test
    fun pausedOnWifiTheRunWouldComeBackOnThePickSoOneThatCannotConnectIsNotMade() {
        TunnelManager.sourceProfile = SLOT
        TunnelManager.autoPausedForWifi.value = true
        ActivityScenario.launch(MainActivity::class.java).use {
            compose.waitUntil(10_000) { shown("Гамма") && tinted("Альфа") }
            row("Гамма").performScrollTo().performClick()
            compose.waitUntil(5_000) { shown(REFUSED) }
            compose.waitForIdle()
            assertEquals(SLOT, connection())
            assertEquals("the paused run was moved onto a profile that cannot connect", SLOT, TunnelManager.sourceProfile)
            // one that can connect is picked, and the run resumes on it
            row("Бета").performScrollTo().performClick()
            compose.waitUntil(5_000) { connection() == beta && TunnelManager.sourceProfile == beta }
            assertTrue("a paused run was asked to reconnect", sent.isEmpty())
        }
    }

    /** «Выбрать» of the message after a link is added takes the same rule: a link with no hash of its owner's cannot connect. */
    @Test
    fun theMessageAfterALinkIsAddedPicksByTheSameRule() {
        ShellTestKit.tunnelOn(SLOT)
        val bare = link("zeta", hashes = "")
        val opened = Intent(Intent.ACTION_VIEW, Uri.parse(bare)).setClass(context, MainActivity::class.java)
        ActivityScenario.launch<MainActivity>(opened).use {
            // the new profile is named after its server
            compose.waitUntil(10_000) { shown("Добавить") && shown(ZETA) }
            compose.onNodeWithText("Добавить").performClick()
            compose.waitUntil(5_000) { shown("Добавлен профиль «$ZETA»") && shown("Выбрать") }
            last("Выбрать").performClick()
            compose.waitUntil(5_000) { shown(REFUSED) && shown(OPEN) }
            assertEquals(SLOT, connection())
            nothingAskedOfTheTunnel()
            val zeta = runBlocking { store.profileEntries.first() }.first { it.name == ZETA }.index
            last(OPEN).performClick()
            compose.waitUntil(5_000) { shown("Дополнительно") && onScreen() == zeta && shown(OVER_FORM) }
            assertEquals(SLOT, connection())
        }
    }

    /**
     * The one reading (SourceCalls), on a device's store: what the check passes is what a start is given hashes for, and
     * what it refuses is what a start would be sent out with none — for the three profiles the old check got wrong or
     * right by luck.
     */
    @Test
    fun theCheckPassesWhatAStartHasHashesForAndRefusesWhatItHasNoneFor() = runBlocking {
        for ((profile, connects) in listOf(beta to true, gamma to false, delta to true)) {
            val store = slot(profile)
            val start = buildTunnelStartIntent(context, store)!!
            val hashes = start.getStringExtra("vk_hashes").orEmpty()

            assertEquals("profile $profile: the start's hashes", connects, hashes.isNotEmpty())
            assertEquals("profile $profile: the check", connects, store.startBlocker() == null)
        }
        assertEquals(SENT, buildTunnelStartIntent(context, slot(delta))!!.getStringExtra("vk_hashes"))
        // «Свой звонок» on the same profile: its stored account makes the call, and the check passes it
        slot(gamma).saveVkAccess(VkAccess.Around)
        assertNull(slot(gamma).startBlocker())
        assertEquals(CsqttConstants.VkAutoHash.MODE_AUTO_JS, buildTunnelStartIntent(context, slot(gamma))!!.runRead()!!.hashMode)
        slot(gamma).saveVkAccess(VkAccess.Hashes)
        // resolving a start's source names its profile as the run's: put back, as no run is on
        ShellTestKit.tunnelOff()
    }
}

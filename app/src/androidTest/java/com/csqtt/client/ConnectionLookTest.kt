package com.csqtt.client

import android.content.Intent
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.hasClickAction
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
import org.junit.AfterClass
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
 * Card p3-list-notes (the operator, 2026-11-29: «when changing connection in tunnel - don't reconnect me, I am selecting
 * a new one in tunnel screen to configure or check config», «Still A — looking never chooses»): a profile opened on
 * «Туннель» is looked at. The connection — the row «Главная» tints, what a start connects, what a running tunnel is on —
 * changes only by a pick; «Сменить» in the tab's top row is one. And the tab shows the connection again when the profile
 * it showed is deleted, and at a fresh start of the app.
 */
@RunWith(AndroidJUnit4::class)
class ConnectionLookTest {
    companion object {
        @JvmStatic
        @BeforeClass
        fun noSystemPromptsOverTheApp() = ShellTestKit.noSystemPromptsOverTheApp()

        @JvmStatic
        @BeforeClass
        fun aVkAccountOnThePhone() = ShellTestKit.aVkAccountOnThePhone()

        @JvmStatic
        @AfterClass
        fun noTestAccount() = ShellTestKit.noTestAccount()

        private const val SLOT = 9
        private const val SHEET = "Мои профили"
        private const val LOOK = "Подключение не изменится"
        private const val CONNECTION = "Подключение: Альфа"
    }

    @get:Rule
    val compose = createEmptyComposeRule()

    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val store by lazy { SettingsStore(context) }
    private lateinit var layoutBefore: HomeLayout
    private var beta = -1
    private val sent = mutableListOf<Intent>()
    private val sendBefore = reconnectSend

    private fun link(host: String) = "csqtt://connect?v=2&host=$host.example.net&peer=46000&password=pw&hashes=${"E".repeat(20)}"
    private fun shown(text: String): Boolean = compose.onAllNodes(hasText(text, substring = true)).fetchSemanticsNodes().isNotEmpty()
    private fun last(text: String): SemanticsNodeInteraction = compose.onAllNodes(hasText(text, substring = true)).onLast()
    private fun connection() = runBlocking { store.connectionProfile.first() }
    private fun onScreen() = runBlocking { store.activeProfile.first() }

    /** What can be tapped under [name], on top: a row of a list, or «Туннель»'s own top row. */
    private fun row(name: String): SemanticsNodeInteraction = compose.onAllNodes(hasText(name, substring = true) and hasClickAction()).onLast()
    private fun tinted(name: String): Boolean = compose.onAllNodes(isSelected() and hasText(name, substring = true)).fetchSemanticsNodes().isNotEmpty()

    /** The profile a start would be built for: by the tile and the widget (the builder's own store), and by «Главная». */
    private fun startsFor(): List<Int> = runBlocking {
        listOf(buildTunnelStartIntent(context), buildTunnelStartIntent(context, connectionStore(context)))
            .map { it!!.getIntExtra(CsqttConstants.General.EXTRA_RUN_PROFILE, -1) }
    }

    private fun openTunnelTab() {
        compose.waitUntil(10_000) { shown("Главная") }
        compose.onNodeWithText("Туннель").performClick()
        compose.waitUntil(5_000) { shown("Дополнительно") }
    }

    /** Opens «Профили» from «Туннель»'s top row, which shows [name], and taps [pick] there. */
    private fun lookAt(name: String, pick: String) {
        row(name).performClick()
        compose.waitUntil(5_000) { shown(SHEET) && shown(LOOK) }
        row(pick).performClick()
        compose.waitUntil(5_000) { !shown(SHEET) }
    }

    @Before
    fun profiles() = runBlocking {
        layoutBefore = store.homeLayout.first()
        store.saveHomeLayout(HomeLayout.List)
        (context.applicationContext as CsqttApplication).owners.messages.let { messages ->
            messages.current.value?.let { messages.dismiss(it.id) }
        }
        store.clearProfile(SLOT)
        store.pickConnection(SLOT)
        store.importLink(link("alpha"), target = SLOT, name = "Альфа")
        beta = store.importLink(link("beta"), target = null, name = "Бета")!!.first
        // there is no tunnel to reconnect: what a pick sends to the service is recorded
        reconnectSend = { _, intent -> sent += intent }
    }

    @After
    fun restore(): Unit = runBlocking {
        reconnectSend = sendBefore
        ShellTestKit.tunnelOff()
        store.pickConnection(0)
        listOf(SLOT, beta).forEach { store.deleteProfile(it) }
        store.saveHomeLayout(layoutBefore)
    }

    @Test
    fun aProfileOpenedOnTheTunnelTabIsLookedAtAndOnlyAPickChangesTheConnection() {
        ShellTestKit.tunnelOn(SLOT)
        ActivityScenario.launch(MainActivity::class.java).use {
            openTunnelTab()
            // the tab shows the connection: its top row says nothing of another
            compose.waitUntil(5_000) { shown("Альфа") }
            assertFalse(shown("Подключение:"))

            // its top row opens «Профили» to look: said under the title, and no line under the list promises a switch
            row("Альфа").performClick()
            compose.waitUntil(5_000) { shown(SHEET) && shown(LOOK) }
            assertFalse(shown("Выбор профиля переключает туннель"))
            assertTrue("the tinted row of the sheet is not the connection", tinted("Альфа") && !tinted("Бета"))
            row("Бета").performClick()
            compose.waitUntil(5_000) { !shown(SHEET) }

            // «Туннель» shows «Бета»; the tunnel was asked nothing, and the connection is where it was
            compose.waitUntil(5_000) { onScreen() == beta && shown(CONNECTION) && shown("Сменить") }
            assertEquals(SLOT, connection())
            assertTrue("a look asked the tunnel to reconnect: ${sent.map { it.action }}", sent.isEmpty())
            assertNull(TunnelManager.switchTarget)
            // a start — by the tile and the widget, and by «Главная» — is still built for the connection
            assertEquals(listOf(SLOT, SLOT), startsFor())

            // «Главная» tints the connection, not the profile that is looked at
            compose.onNodeWithText("Главная").performClick()
            compose.waitUntil(5_000) { tinted("Альфа") }
            assertFalse(tinted("Бета"))

            // «Сменить» in the tab's top row is a pick: the connection is «Бета», and the tunnel is asked onto it
            compose.onNodeWithText("Туннель").performClick()
            compose.waitUntil(5_000) { shown("Сменить") }
            last("Сменить").performClick()
            compose.waitUntil(5_000) { connection() == beta && sent.size == 1 }
            assertEquals(CsqttConstants.General.ACTION_SWITCH_PROFILE, sent.single().action)
            assertEquals(beta, TunnelManager.switchTarget)
            compose.waitUntil(5_000) { !shown("Подключение:") }
            assertEquals(listOf(beta, beta), startsFor())
        }
    }

    @Test
    fun openInTheTunnelTabFromAListIsALook() {
        ActivityScenario.launch(MainActivity::class.java).use {
            compose.waitUntil(10_000) { shown("Бета") }
            compose.onAllNodes(hasContentDescription("Действия: Бета")).onLast().performClick()
            compose.waitUntil(5_000) { shown("Открыть в «Туннеле»") }
            last("Открыть в «Туннеле»").performClick()
            compose.waitUntil(5_000) { shown("Дополнительно") && onScreen() == beta && shown(CONNECTION) }
            assertEquals(SLOT, connection())
            assertFalse("the message of before is back", shown("Туннель остаётся"))
            assertEquals(listOf(SLOT, SLOT), startsFor())
        }
    }

    @Test
    fun theProfileLookedAtIsDeletedAndTheTabShowsTheConnection() {
        ActivityScenario.launch(MainActivity::class.java).use {
            openTunnelTab()
            lookAt("Альфа", pick = "Бета")
            compose.waitUntil(5_000) { onScreen() == beta && shown(CONNECTION) }
            // deleted from the list the tab opens
            row("Бета").performClick()
            compose.waitUntil(5_000) { shown(SHEET) && shown(LOOK) }
            compose.onAllNodes(hasContentDescription("Действия: Бета")).onLast().performClick()
            compose.waitUntil(5_000) { shown("Удалить") }
            last("Удалить").performClick()
            compose.waitUntil(5_000) { shown("Удалить профиль «Бета»?") }
            last("Удалить").performClick()
            compose.waitUntil(5_000) { runBlocking { store.profileEntries.first() }.none { it.index == beta } }
            // the tab is on the connection again, with nothing to say of another
            compose.waitUntil(5_000) { onScreen() == SLOT }
            assertEquals(SLOT, connection())
            // the question's window gone first, or it takes the Back meant for the sheet
            compose.waitUntil(5_000) { !shown("Удалить профиль «Бета»?") }
            ShellTestKit.shell("input keyevent 4")
            compose.waitUntil(5_000) { !shown(SHEET) }
            compose.waitUntil(5_000) { shown("Альфа") && !shown("Подключение:") }
        }
    }

    @Test
    fun aFreshStartOfTheAppShowsTheConnectionOnTheTunnelTab() {
        // a look left from the last time the app was used
        runBlocking { store.saveActiveProfile(beta) }
        assertEquals(beta, onScreen())
        ActivityScenario.launch(MainActivity::class.java).use {
            compose.waitUntil(10_000) { onScreen() == SLOT }
            assertEquals(SLOT, connection())
            openTunnelTab()
            compose.waitUntil(5_000) { shown("Альфа") }
            assertFalse(shown("Подключение:"))
        }
    }

    /**
     * The review's F3: «Сменить» stands on the form of a profile that need not be whole yet. With the tunnel on, a pick
     * of a profile that cannot start would end the tunnel: it is kept, and the form says what is missing — as for
     * «Переподключить» (the operator, 2026-11-28: «Keep the tunnel, show what is missing»). With no tunnel it is a pick.
     */
    @Test
    fun chooseOnAFormThatIsNotWholeKeepsTheTunnel() {
        // «Вручную»: a profile that holds nothing yet
        val empty = runBlocking { store.addManualProfile()!! }
        ShellTestKit.tunnelOn(SLOT)
        try {
            ActivityScenario.launch(MainActivity::class.java).use {
                openTunnelTab()
                // a fresh start shows the connection: the new profile is looked at from here
                runBlocking { store.saveActiveProfile(empty) }
                compose.waitUntil(5_000) { onScreen() == empty && shown(CONNECTION) && shown("Сменить") }
                last("Сменить").performClick()
                compose.waitUntil(5_000) { shown("Профиль не выбран: исправьте поля ниже") }
                compose.waitForIdle()
                // said once, over the form — not in a message as well
                assertEquals(1, compose.onAllNodes(hasText("Профиль не выбран: исправьте поля ниже")).fetchSemanticsNodes().size)
                assertEquals("the connection moved onto a profile that cannot start", SLOT, connection())
                assertTrue("the tunnel was asked to move: ${sent.map { it.action }}", sent.isEmpty())
                assertNull(TunnelManager.switchTarget)

                // with no tunnel the same tap is a pick: the start that follows says what the profile lacks — and no
                // line of the refusal, nor of a start nobody asked for, is left over the form
                ShellTestKit.tunnelOff()
                last("Сменить").performClick()
                compose.waitUntil(5_000) { connection() == empty }
                compose.waitUntil(5_000) { !shown("исправьте поля ниже") }
                assertTrue(sent.isEmpty())
            }
        } finally {
            runBlocking {
                store.pickConnection(SLOT)
                store.deleteProfile(empty)
            }
        }
    }

    /**
     * The verify's N2: the last field of the form is typed and still in focus — not stored yet — when «Сменить» is
     * tapped. What the form holds is part of what is asked: it is stored first, and the pick is made.
     */
    @Test
    fun chooseTakesAFieldThatIsTypedAndNotLeft() {
        val empty = runBlocking {
            val added = store.addManualProfile()!!
            val slot = SettingsStore(context, ProfileScope.Fixed(added))
            slot.saveFormAddress("203.0.113.9", null, store.profileEpoch.first())
            slot.saveVkHashesOnly("H".repeat(20))
            added
        }
        ShellTestKit.tunnelOn(SLOT)
        try {
            ActivityScenario.launch(MainActivity::class.java).use {
                openTunnelTab()
                runBlocking { store.saveActiveProfile(empty) }
                compose.waitUntil(5_000) { onScreen() == empty && shown(CONNECTION) && shown("Сменить") }
                // all it lacks is the password: typed, and the field not left
                compose.onNode(hasSetTextAction() and hasText("Пароль подключения")).performScrollTo().performTextReplacement("pw-typed")
                compose.waitForIdle()
                assertEquals("typed and not left: not stored yet", "", runBlocking { SettingsStore(context, ProfileScope.Fixed(empty)).connectionPassword.first() })
                last("Сменить").performScrollTo().performClick()
                compose.waitUntil(5_000) { connection() == empty && sent.size == 1 }
                assertEquals(CsqttConstants.General.ACTION_SWITCH_PROFILE, sent.single().action)
                assertFalse(shown("Профиль не выбран"))
            }
        } finally {
            runBlocking {
                store.pickConnection(SLOT)
                store.deleteProfile(empty)
            }
        }
    }

    /**
     * A tap on the C starts the connection, whichever profile «Туннель» is looking at (the review's C3, the verify's
     * W10): the START the tap sends is built for the connection's profile.
     */
    @Test
    fun aTapOnTheCStartsTheConnectionWhicheverProfileIsLookedAt() {
        // Android's own question about the VPN would stop the test: it is answered beforehand
        ShellTestKit.shell("appops set ${context.packageName} ACTIVATE_VPN allow")
        val started = mutableListOf<Intent>()
        val startBefore = startSend
        startSend = { _, intent -> started += intent }
        try {
            ActivityScenario.launch(MainActivity::class.java).use {
                compose.waitUntil(10_000) { shown("Главная") }
                runBlocking { store.saveActiveProfile(beta) }
                compose.waitUntil(5_000) { onScreen() == beta && shown("Нажмите С, чтобы подключиться") }
                // TalkBack hears the logo named, not a lone letter
                assertTrue(compose.onAllNodes(hasContentDescription("Нажмите на логотип, чтобы подключиться")).fetchSemanticsNodes().isNotEmpty())
                compose.onNode(hasContentDescription("Включить VPN")).performClick()
                compose.waitUntil(5_000) { started.isNotEmpty() }
                assertEquals(SLOT, started.single().getIntExtra(CsqttConstants.General.EXTRA_RUN_PROFILE, -1))
            }
        } finally {
            startSend = startBefore
            ShellTestKit.shell("appops set ${context.packageName} ACTIVATE_VPN default")
        }
    }

    /**
     * What «Главная» says and does is the connection's, whichever profile «Туннель» shows (the review's C3, F9): its
     * hint, the way from its «Нужна ссылка» card, and where a start it refused leads.
     */
    @Test
    fun homeSpeaksOfTheConnectionWhicheverProfileTheTunnelTabShows() {
        // a profile that waits for its link: nothing to connect to
        val empty = runBlocking {
            val added = store.addManualProfile()!!
            store.saveCsqttLinkMode(true)
            added
        }
        try {
            ActivityScenario.launch(MainActivity::class.java).use {
                compose.waitUntil(10_000) { shown("Главная") }
                // the connection is ready and the profile looked at is not: a tap on the C connects, and Home says so
                runBlocking { store.saveActiveProfile(empty) }
                compose.waitUntil(5_000) { onScreen() == empty }
                compose.waitUntil(5_000) { shown("Нажмите С, чтобы подключиться") }
                assertFalse(shown("Нужна ссылка csqtt://"))

                // the other way round: the connection waits for its link, «Туннель» looks at a profile that is ready
                runBlocking {
                    store.pickConnection(empty)
                    store.saveActiveProfile(SLOT)
                }
                compose.waitUntil(5_000) { connection() == empty && onScreen() == SLOT && shown("Нужна ссылка csqtt://") }
                assertFalse(shown("Нажмите С, чтобы подключиться"))
                // the card's own way to «Туннель» shows the profile the card is about
                last("Открыть «Туннель»").performScrollTo().performClick()
                compose.waitUntil(5_000) { shown("Дополнительно") && onScreen() == empty }
                assertFalse(shown("Подключение:"))

                // and a start «Главная» refuses leads there too
                runBlocking { store.saveActiveProfile(SLOT) }
                compose.onNodeWithText("Главная").performClick()
                compose.waitUntil(5_000) { onScreen() == SLOT && shown("Нужна ссылка csqtt://") }
                compose.onNode(hasContentDescription("Включить VPN")).performClick()
                compose.waitUntil(5_000) { shown("Дополнительно") && onScreen() == empty }
                assertFalse(shown("Подключение:"))
                // and the connection's form marks what the start was refused for
                compose.waitUntil(5_000) { shown("Запуск не начат: исправьте поля ниже") }
            }
        } finally {
            runBlocking {
                store.pickConnection(SLOT)
                store.deleteProfile(empty)
            }
        }
    }
}

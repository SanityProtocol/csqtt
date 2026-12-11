package com.csqtt.client

import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isSelectable
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onLast
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextReplacement
import androidx.test.core.app.ActivityScenario
import androidx.test.espresso.Espresso
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.csqtt.client.ui.shell.Layer
import com.csqtt.client.ui.shell.Routes
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.BeforeClass
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * «Настройки» (P3 B6a-2): the header's gear opens the shell's screen over the tabs, Back closes it; «Оформление» and
 * «Проверять автоматически» are stored at once; a «Туннель» field left by the gear is stored, and its draft does not come
 * back over what the store holds when the screen is closed (the drafts' notes above the tabs page).
 */
@RunWith(AndroidJUnit4::class)
class SettingsScreenTest {
    companion object {
        @JvmStatic
        @BeforeClass
        fun noSystemPromptsOverTheApp() = ShellTestKit.noSystemPromptsOverTheApp()

        private const val SLOT = 16
        private const val PORT = "Порт"
    }

    @get:Rule
    val compose = createEmptyComposeRule()

    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val store by lazy { SettingsStore(context) }
    private val slot by lazy { SettingsStore(context, ProfileScope.Fixed(SLOT)) }
    private lateinit var themeBefore: String
    private var intervalBefore = 0
    private lateinit var layoutBefore: HomeLayout

    @Before
    fun anOwnServerProfile() = runBlocking {
        themeBefore = store.themeMode.first()
        intervalBefore = store.updateCheckIntervalHours.first()
        layoutBefore = store.homeLayout.first()
        store.saveHomeLayout(HomeLayout.One)
        store.saveThemeMode(CsqttConstants.Theme.MODE_SYSTEM)
        store.clearProfile(SLOT)
        store.pickConnection(SLOT)
        store.saveCsqttLinkMode(false)
        slot.saveFormAddress("203.0.113.1", null, store.profileEpoch.first())
    }

    @After
    fun restore() = runBlocking<Unit> {
        store.pickConnection(0)
        store.deleteProfile(SLOT)
        store.saveThemeMode(themeBefore)
        store.saveUpdateCheckIntervalHours(intervalBefore)
        store.saveHomeLayout(layoutBefore)
    }

    private fun shown(text: String): Boolean = compose.onAllNodes(hasText(text)).fetchSemanticsNodes().isNotEmpty()
    private fun typed(label: String): String? = compose.onAllNodes(hasSetTextAction() and hasText(label))
        .fetchSemanticsNodes().firstOrNull()?.config?.getOrNull(SemanticsProperties.EditableText)?.text
    private fun port() = runBlocking { slot.serverPeerPort.first() }
    private fun screenOpen(scenario: ActivityScenario<MainActivity>): Boolean {
        var open = false
        scenario.onActivity { activity -> open = activity.nav.stack.any { it.route == Routes.SETTINGS && it.layer == Layer.Screen } }
        return open
    }

    @Test
    fun theGearOpensTheScreenItsRowsStoreAtOnceAndAFieldLeftByItDoesNotComeBack() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            // «Туннель»: the port typed, the focus still in it
            compose.waitUntil(10_000) { shown("Туннель") }
            compose.onNode(hasText("Туннель") and isSelectable()).performClick()
            compose.waitUntil(10_000) { typed(PORT) == "46000" }
            compose.onNode(hasSetTextAction() and hasText(PORT)).performTextReplacement("46100")

            // the gear: the screen over the tabs; the field left with the page is stored
            compose.onNode(hasContentDescription("Настройки")).performClick()
            compose.waitUntil(5_000) { shown("Оформление") && shown("Проверять автоматически") && shown("Автопауза при Wi-Fi") }
            assertTrue(screenOpen(scenario))
            compose.waitUntil(5_000) { port() == 46100 }
            // meanwhile another screen stores the field again (a deploy's end writes the server's own port)
            runBlocking { slot.saveFormPort(46000, store.profileEpoch.first()) }

            // «Оформление» at once
            compose.onNode(hasContentDescription("Оформление")).performClick()
            compose.waitUntil(5_000) { shown("Тёмная") }
            compose.onAllNodes(hasText("Тёмная")).onLast().performClick()
            compose.waitUntil(5_000) { runBlocking { store.themeMode.first() } == CsqttConstants.Theme.MODE_DARK }
            // «Проверять автоматически»: off is the hourly check's «never», on its hour again
            compose.onNode(hasText("Проверять автоматически")).performClick()
            compose.waitUntil(5_000) { runBlocking { store.updateCheckIntervalHours.first() } == CsqttConstants.Update.CHECK_NEVER }
            compose.onNode(hasText("Проверять автоматически")).performClick()
            compose.waitUntil(5_000) {
                runBlocking { store.updateCheckIntervalHours.first() } == CsqttConstants.Update.DEFAULT_CHECK_INTERVAL_HOURS
            }

            // Back: the tab it was opened over, the field as the store holds it, and nothing written over it at the next leave
            Espresso.pressBack()
            compose.waitUntil(5_000) { !screenOpen(scenario) && typed(PORT) != null }
            compose.waitUntil(5_000) { typed(PORT) == "46000" }
            compose.onNode(hasText("Главная") and isSelectable()).performClick()
            compose.waitForIdle()
            Thread.sleep(1_000)
            assertEquals("the draft left by the gear came back over the store", 46000, port())
        }
    }
}

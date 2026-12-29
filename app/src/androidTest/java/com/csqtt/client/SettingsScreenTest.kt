package com.csqtt.client

import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isSelectable
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onLast
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.click
import androidx.compose.ui.geometry.Offset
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
import androidx.compose.ui.unit.dp
import kotlin.math.abs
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
        private const val WIFI = "Автопауза при Wi-Fi"
        private const val RESTART = "Подключаться после перезагрузки"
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
    private fun stackHas(scenario: ActivityScenario<MainActivity>, route: String): Boolean {
        var has = false
        scenario.onActivity { activity -> has = activity.nav.stack.any { it.route == route } }
        return has
    }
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

    /** «Подключаться после перезагрузки»: stored at once, and the boot's receiver is on only with it. */
    @Test
    fun theBootReceiverFollowsItsSwitch() {
        val receiver = android.content.ComponentName(context, AfterRestart::class.java)
        fun on() = context.packageManager.getComponentEnabledSetting(receiver) == android.content.pm.PackageManager.COMPONENT_ENABLED_STATE_ENABLED
        val before = runBlocking { store.connectAfterRestart.first() }
        try {
            runBlocking { store.saveConnectAfterRestart(false) }
            ActivityScenario.launch(MainActivity::class.java).use {
                compose.waitUntil(10_000) { compose.onAllNodes(hasContentDescription("Настройки")).fetchSemanticsNodes().isNotEmpty() }
                compose.onNode(hasContentDescription("Настройки")).performClick()
                compose.waitUntil(5_000) { shown(RESTART) && shown("если до перезагрузки было подключено") && !on() }
                compose.onNode(hasText(RESTART)).performClick()
                compose.waitUntil(5_000) { runBlocking { store.connectAfterRestart.first() } && on() }
                compose.onNode(hasText(RESTART)).performClick()
                compose.waitUntil(5_000) { !runBlocking { store.connectAfterRestart.first() } && !on() }
            }
        } finally {
            runBlocking { store.saveConnectAfterRestart(before) }
        }
    }

    /**
     * «Автопауза при Wi-Fi» (the operator, 2026-12-11, «A»): its line right under the title, as much space above the title as
     * under the line — the «?»'s 48 dp box once made the title line that tall, ~15 dp between them and the line pressed to
     * the card's edge — and the «?» as easy to tap as before (a tap just above its circle opens the explanation), a tap on
     * the line the networks' sheet.
     */
    @Test
    fun theWifiRowsLineSitsUnderItsTitleWithEvenSpaceAndBothTapsStillWork() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            compose.waitUntil(10_000) { shown("Главная") }
            scenario.onActivity { it.nav.open(Routes.settings()) }
            compose.waitUntil(5_000) { shown(WIFI) }
            val row = compose.onNode(hasText(WIFI) and hasClickAction())
            val line = row.fetchSemanticsNode().config[SemanticsProperties.Text].map { it.text }.first { it != WIFI }
            val r = row.getUnclippedBoundsInRoot()
            val t = compose.onNode(hasText(WIFI), useUnmergedTree = true).getUnclippedBoundsInRoot()
            val l = compose.onNode(hasText(line), useUnmergedTree = true).getUnclippedBoundsInRoot()
            assertTrue("title to line: ${l.top - t.bottom}", l.top - t.bottom <= 4.dp)
            val above = t.top - r.top
            val below = r.bottom - l.bottom
            assertTrue("above the title $above, under the line $below", abs((above - below).value) <= 3f)
            // the «?» drawn on the title line, its middle on the title's (the review's F1: a box hung from the line's middle
            // instead would cover the sub-line, and every measure above would still hold)
            val q = compose.onNode(hasContentDescription("Подробнее: $WIFI")).getUnclippedBoundsInRoot()
            assertTrue("the «?»'s middle ${(q.top + q.bottom) / 2}, the title's ${(t.top + t.bottom) / 2}",
                abs(((q.top + q.bottom) / 2 - (t.top + t.bottom) / 2).value) <= 1f)
            // the «?» is a 36 dp circle whose touch Compose widens to 48 dp: a tap 4 dp above the circle still takes it
            compose.onNode(hasContentDescription("Подробнее: $WIFI")).performTouchInput { click(Offset(centerX, -4.dp.toPx())) }
            compose.waitUntil(5_000) { stackHas(scenario, Routes.INFO) && shown("Понятно") }
            // closed by its own button: Back into the dialog's window failed in Espresso on the bench
            compose.onNode(hasText("Понятно")).performClick()
            compose.waitUntil(5_000) { !stackHas(scenario, Routes.INFO) }
            compose.onNode(hasText(line), useUnmergedTree = true).performClick()
            compose.waitUntil(5_000) { stackHas(scenario, Routes.WIFI_RULES) }
        }
    }
}

package com.csqtt.client

import android.app.PendingIntent
import android.content.Intent
import android.os.SystemClock
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.click
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isSelectable
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeLeft
import androidx.compose.ui.unit.DpRect
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.csqtt.client.ShellTestKit.recreateFromSavedStateAlone
import com.csqtt.client.ShellTestKit.savedStateBytes
import com.csqtt.client.ui.shell.Routes
import com.csqtt.client.ui.shell.Tab
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.BeforeClass
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * «Раздать VPN» on the screen (card p3-share-screens), its state set by hand: no hotspot is started and nothing of the phone's
 * settings is touched. What it says and when is ShareScreensTest's.
 */
@RunWith(AndroidJUnit4::class)
class ShareScreensUiTest {
    companion object {
        @JvmStatic
        @BeforeClass
        fun noSystemPromptsOverTheApp() = ShellTestKit.noSystemPromptsOverTheApp()

        private const val TITLE = "Раздать VPN"
        private const val PASSWORD = "очень-тайный-пароль"

        /** The state the screens read, as if the phone had come to it. */
        @Suppress("UNCHECKED_CAST")
        internal fun show(state: ShareState) {
            val engine = ShareManager::class.java.getDeclaredMethod("getEngine").apply { isAccessible = true }.invoke(ShareManager)
            (ShareEngine::class.java.getDeclaredField("mutableState").apply { isAccessible = true }.get(engine) as MutableStateFlow<ShareState>).value = state
        }
    }

    @get:Rule
    val compose = createEmptyComposeRule()

    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val store by lazy { SettingsStore(context) }
    private lateinit var layoutBefore: HomeLayout

    @Before
    fun aPhoneThatWasNeverSetUp() = runBlocking {
        assumeTrue(ShareManager.supported)
        layoutBefore = store.homeLayout.first()
        store.saveHomeLayout(HomeLayout.One)
        store.saveShareEnabled(true)
        store.saveShareKey(null)
        store.saveShareNet(null)
        show(ShareState.Off())
    }

    @After
    fun restore() = runBlocking<Unit> {
        show(ShareState.Off())
        ShareNews.changed(context, ShareState.Off(), trial = false)
        store.saveShareEnabled(true)
        store.saveShareNet(null)
        store.saveHomeLayout(layoutBefore)
    }

    private fun shown(text: String) = compose.onAllNodes(hasText(text)).fetchSemanticsNodes().isNotEmpty()
    private fun wait(text: String) = compose.waitUntil(10_000) { shown(text) }
    private fun gone(text: String) = compose.waitUntil(10_000) { !shown(text) }
    private val icon get() = compose.onNode(hasContentDescription(TITLE) and hasClickAction())
    private fun iconIsThere() = compose.onAllNodes(hasContentDescription(TITLE) and hasClickAction()).fetchSemanticsNodes().isNotEmpty()
    private fun iconSays() = icon.fetchSemanticsNode().config.getOrNull(SemanticsProperties.StateDescription)
    private fun ActivityScenario<MainActivity>.open(block: (MainActivity) -> Unit) = onActivity(block)

    /** A change of the sharing as the engine tells it: the state, then what is said of it. */
    private fun comes(state: ShareState) {
        show(state)
        ShareNews.changed(context, state, trial = false)
    }

    @Test
    fun theIconStandsInBothLayoutsAndTheCNeverMovesForIt() {
        ActivityScenario.launch(MainActivity::class.java).use {
            for (layout in HomeLayout.entries) {
                runBlocking { store.saveHomeLayout(layout) }
                compose.waitUntil(10_000) { iconIsThere() }
                fun c(): DpRect = compose.onNode(hasContentDescription("Включить VPN")).getUnclippedBoundsInRoot()
                compose.waitForIdle()
                val before = c()
                for ((state, says) in listOf(
                    ShareState.On(0, "сеть", "12345678") to "Раздаётся, никто не подключён",
                    ShareState.On(2, "сеть", "12345678") to "Раздаётся, подключено 2 устройства",
                    ShareState.On(5, "сеть", "12345678") to "Раздаётся, подключено 5 устройств",
                    ShareState.On(null, "сеть", "12345678") to "Раздаётся",
                    ShareState.Lost() to "Точка доступа раздаёт интернет без VPN",
                    ShareState.Off(left = true) to "Раздача выключена",
                    ShareState.Off() to "Раздача выключена",
                )) {
                    show(state)
                    compose.waitUntil(5_000) { iconSays() == says }
                    assertEquals("$layout $state", before, c())
                }
                val at = icon.getUnclippedBoundsInRoot()
                val touches = at.left < before.right && before.left < at.right && at.top < before.bottom && before.top < at.bottom
                assertFalse("$layout: the icon stands over the C", touches)
                if (layout == HomeLayout.List) {
                    val gear = compose.onNode(hasContentDescription("Настройки")).getUnclippedBoundsInRoot()
                    assertEquals("$layout: under the gear", (gear.left + gear.right).value / 2, (at.left + at.right).value / 2, 1f)
                    assertTrue("$layout: below the header", at.top >= gear.bottom - 4.dp)
                } else {
                    assertTrue("$layout: under the C, in the row at the bottom", at.top > before.bottom)
                    // what is said of the sharing lies on the row: swiped aside it goes, and the tab under it stays
                    val words = "VPN раздаётся. Чтобы настроить, удерживайте значок"
                    (context.applicationContext as CsqttApplication).owners.messages.show(words, "Настроить") {}
                    wait(words)
                    compose.onNode(hasText(words)).performTouchInput { swipeLeft() }
                    compose.waitUntil(2_000) { compose.onAllNodes(hasText(words)).fetchSemanticsNodes().isEmpty() }
                    assertEquals("$layout: the swipe went to the tabs", before, c())
                }
            }
        }
    }

    @Test
    fun theFirstTapOpensTheSetUpAndTheSwitchTakesTheIconAway() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            compose.waitUntil(10_000) { iconIsThere() }
            icon.performClick()
            wait("Настроить нужно один раз. Телефон должен быть в сети Wi-Fi.")
            // the list outlives the activity
            scenario.recreateFromSavedStateAlone()
            wait("Настроить нужно один раз. Телефон должен быть в сети Wi-Fi.")
            compose.onNode(hasContentDescription("Назад")).performClick()
            compose.waitUntil(10_000) { iconIsThere() }
            icon.performTouchInput { longClick() }
            wait("Настроить нужно один раз. Телефон должен быть в сети Wi-Fi.")
            compose.onNode(hasContentDescription("Назад")).performClick()

            compose.onNode(hasContentDescription("Настройки")).performClick()
            wait("значок точки доступа на «Главной»")
            compose.onNode(hasText(TITLE)).performClick()
            wait("через точку доступа этого телефона")
            compose.onNode(hasContentDescription("Назад")).performClick()
            wait("Главная")
            compose.waitForIdle()
            assertFalse(iconIsThere())
            runBlocking { store.saveShareEnabled(true) }
            compose.waitUntil(10_000) { iconIsThere() }
        }
    }

    /** A message lies on the row of icons for seconds: a hold or a tap there is the icon's, and at the end with its button the button's. */
    @Test
    fun theIconUnderAMessageIsHeldAndTapped() {
        runBlocking { store.saveHomeLayout(HomeLayout.One) }
        val messages = (context.applicationContext as CsqttApplication).owners.messages
        ActivityScenario.launch(MainActivity::class.java).use {
            compose.waitUntil(10_000) { iconIsThere() }
            show(ShareState.On(2, "Мой телефон", "k7mw4qzt"))
            compose.waitUntil(5_000) { iconSays() == "Раздаётся, подключено 2 устройства" }
            /** Shows a message, and gives the part of the icon's height it lies on, from the icon's top: the icon stands out over a short one. */
            fun over(button: String?, pressed: () -> Unit = {}): ClosedFloatingPointRange<Float> {
                messages.show("Сообщение", button, pressed)
                wait("Сообщение")
                val strip = compose.onNode(hasText("Сообщение")).getUnclippedBoundsInRoot()
                val at = icon.getUnclippedBoundsInRoot()
                assertTrue("the message does not lie on the icon: the test proves nothing", strip.top < (at.top + at.bottom) / 2 && (at.top + at.bottom) / 2 < strip.bottom)
                val whole = at.bottom - at.top
                return ((strip.top - at.top) / whole).coerceAtLeast(0f)..((strip.bottom - at.top) / whole).coerceAtMost(1f)
            }
            over(null)
            icon.performTouchInput { longClick() }
            wait("Мой телефон")
            compose.onNode(hasContentDescription("Закрыть")).performClick()
            gone("Мой телефон")

            // wherever it lies on the icon the button's end of the strip is the button's: the sharing is not switched off beside its word
            for (part in listOf(0.1f, 0.5f, 0.9f)) {
                var pressed = 0
                val on = over("Настроить") { pressed++ }
                val y = on.start + (on.endInclusive - on.start) * part
                icon.performTouchInput { click(Offset(centerX, height * y)) }
                compose.waitForIdle()
                assertEquals("tapped at $y of the icon, $part of what the button covers ($on)", 1, pressed)
                assertEquals("the icon under the button was tapped", "Раздаётся, подключено 2 устройства", iconSays())
            }

            // the choice beside it, which opens «Профили»
            over(null)
            compose.onNode(hasContentDescription("Выбрать подключение") or hasContentDescription("Добавить подключение")).performClick()
            compose.waitUntil(5_000) { shown("Профили") || shown("Вручную") }
        }
    }

    @Test
    fun theSheetShowsTheCodeTheNameAndThePassword() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            compose.waitUntil(10_000) { iconIsThere() }
            show(ShareState.On(2, "Мой телефон", "k7mw4qzt"))
            compose.waitUntil(5_000) { iconSays() == "Раздаётся, подключено 2 устройства" }
            icon.performTouchInput { longClick() }
            wait("Мой телефон")
            assertTrue(shown("k7mw4qzt") && shown("Изменить имя и пароль"))
            compose.onNode(hasContentDescription("QR-код сети Wi-Fi")).assertExists()
            // an open hotspot has no password to show, and a sharing that is off no network to join
            show(ShareState.On(0, "Открытая", ""))
            wait("Открытая")
            assertFalse(shown("Пароль"))
            // without the helper: nothing to count, and the switch that needs the count is away
            val alone = "Точку доступа сейчас можно включить и выключить только в настройках телефона."
            assertTrue(shown("Выключать без устройств") && !shown(alone))
            show(ShareState.On(null, "Открытая", ""))
            wait(alone)
            assertTrue(shown("Остановить раздачу") && !shown("Выключать без устройств"))
            show(ShareState.Off())
            wait("Выключено")
            assertTrue(compose.onAllNodes(hasContentDescription("QR-код сети Wi-Fi")).fetchSemanticsNodes().isEmpty())
            show(ShareState.On(2, "Мой телефон", "k7mw4qzt"))
            wait("k7mw4qzt")
            // last: a save by hand leaves the activity as if stopped
            assertFalse("the hotspot's password in the saved state", ShellTestKit.holds(scenario.savedStateBytes(), "k7mw4qzt"))
        }
    }

    @Test
    fun aPhoneThatKeepsItsNameIsToldItOnce() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            compose.waitUntil(10_000) { iconIsThere() }
            show(ShareState.On(0, null, null))
            scenario.open { it.nav.open(Routes.share()) }
            wait("Показать QR-код")
            compose.onNode(hasSetTextAction() and hasText("Сеть Wi-Fi")).performScrollTo().performTextInput("Мой телефон")
            compose.onNode(hasSetTextAction() and hasText("Пароль")).performScrollTo().performTextInput(PASSWORD)
            val typing = scenario.savedStateBytes()
            assertFalse("a password being typed in the saved state", ShellTestKit.holds(typing, PASSWORD))
            assertTrue("the name beside it is saved", ShellTestKit.holds(typing, "Мой телефон"))
            // a save by hand leaves the activity as if stopped: made again, with what was typed
            scenario.recreate()
            wait("Показать QR-код")
            compose.onNode(hasSetTextAction() and hasText("Сеть Wi-Fi")).assert(hasText("Мой телефон"))
            val button = compose.onNode(hasText("Показать QR-код") and hasClickAction())
            button.performScrollTo().assertIsEnabled()
            // the keyboard goes with the old activity, and the sheet comes down after it: a tap on the way misses the button
            var stood = button.getUnclippedBoundsInRoot()
            var since = SystemClock.uptimeMillis()
            compose.waitUntil(10_000) {
                val now = button.getUnclippedBoundsInRoot()
                if (now != stood) {
                    android.util.Log.i("ShareScreensUiTest", "the button moved from $stood to $now")
                    stood = now
                    since = SystemClock.uptimeMillis()
                }
                SystemClock.uptimeMillis() - since > 700
            }
            button.performClick()
            compose.waitUntil(10_000) { runBlocking { store.shareNet.first().net } == ShareNet("Мой телефон", PASSWORD) }
            wait("Исправить имя и пароль")
            compose.onNode(hasContentDescription("QR-код сети Wi-Fi")).assertExists()
            assertTrue(shown("Мой телефон") && shown(PASSWORD))
            scenario.recreateFromSavedStateAlone()
            wait("Исправить имя и пароль")
            assertFalse("the kept password in the saved state", ShellTestKit.holds(scenario.savedStateBytes(), PASSWORD))
            // on the disk it is not to be read
            val files = context.filesDir.walkTopDown().filter { it.isFile }.map { it.readBytes() }
            assertTrue(files.none { bytes -> bytes.toString(Charsets.ISO_8859_1).contains(PASSWORD.toByteArray().toString(Charsets.ISO_8859_1)) })
        }
    }

    @Test
    fun whatIsSaidAndAsked() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            compose.waitUntil(10_000) { iconIsThere() }
            comes(ShareState.Starting)
            comes(ShareState.On(0, "сеть", "12345678"))
            wait("VPN раздаётся. Чтобы настроить, удерживайте значок")
            compose.onNode(hasText("Настроить") and hasClickAction()).performClick()
            wait("Остановить раздачу")
            // switched off without the helper: the sheet goes, the question stands through a recreate, and goes when the hotspot does
            val left = "Осталось выключить точку доступа в настройках телефона: сам CSQTT сейчас этого не может. Подключённые к ней устройства уже без интернета."
            comes(ShareState.Stopping)
            comes(ShareState.Off(left = true))
            wait(left)
            assertFalse("the sheet of a sharing that is over", shown("Остановить раздачу"))
            scenario.recreateFromSavedStateAlone()
            wait(left)
            comes(ShareState.Off())
            gone(left)
            comes(ShareState.Stopping)
            comes(ShareState.Off(left = true))
            wait(left)
            compose.onNode(hasText("Позже") and hasClickAction()).performClick()
            gone(left)
            val alone = "Сам CSQTT сейчас этого не может. Включите её в настройках телефона, и она будет раздавать VPN."
            comes(ShareState.ByHand(alone = true))
            wait(alone)
            // it is on and goes past the VPN: the same question asks for the other thing
            comes(ShareState.ByHand(alone = true, strayed = true))
            wait("Выключите её в настройках телефона и включите снова.")
            wait("Точка доступа раздаёт интернет без VPN")
            gone(alone)
            comes(ShareState.ByHand(alone = true))
            wait(alone)
            comes(ShareState.On(null, null, null))
            gone(alone)
            comes(ShareState.Off())
            comes(ShareState.Lost())
            wait("Она раздаёт интернет без VPN: CSQTT закрылся, а точка доступа осталась включённой.")
            comes(ShareState.Off(ShareEnd.HelperGone))
            gone("Она раздаёт интернет без VPN: CSQTT закрылся, а точка доступа осталась включённой.")
            comes(ShareState.ByHand())
            wait("Включите точку доступа")
            compose.onNode(hasText("Отмена") and hasClickAction()).performClick()
            gone("Включите точку доступа")
            comes(ShareState.Off(ShareEnd.NeedsWifi))
            wait("Нужна сеть Wi-Fi")
            compose.onNode(hasText("Понятно") and hasClickAction()).performClick()
            comes(ShareState.Off(ShareEnd.NoCore))
            wait("Раздача не включилась")
            compose.onNode(hasText("Подробнее") and hasClickAction()).performClick()
            compose.waitUntil(5_000) { compose.onAllNodes(hasText("Логи") and isSelectable()).fetchSemanticsNodes().any { it.config.getOrNull(SemanticsProperties.Selected) == true } }
        }
    }

    @Test
    fun theSetUpsNotificationOpensItOverHome() {
        val tap = SharePairing.opensSetup(context)
        // the VPN's notification opens csqtt as well: one intent for both would take the set-up from the one or give it to the other
        val vpn = PendingIntent.getActivity(
            context, 0, Intent(context, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        assertNotEquals(vpn, tap)
        val lead = "Настроить нужно один раз. Телефон должен быть в сети Wi-Fi."
        // the scenario knows its activity by the intent: the tap's own shape
        ActivityScenario.launch<MainActivity>(
            Intent(context, MainActivity::class.java).setAction(MainActivity.EXTRA_SHARE_SETUP).putExtra(MainActivity.EXTRA_SHARE_SETUP, true),
        ).use { scenario ->
            wait(lead)
            // tapped with the set-up open, and with another tab in front
            for (tab in listOf(null, Tab.Logs)) {
                scenario.open {
                    if (tab != null) it.nav.select(tab)
                    tap.send()
                }
                compose.waitUntil(10_000) {
                    var there = false
                    scenario.open { there = it.nav.tab == Tab.Home && it.nav.stack.map { dest -> dest.route } == listOf(Routes.SHARE_SETUP) }
                    there
                }
            }
            // read once: a recreate does not open it again
            compose.onNode(hasContentDescription("Назад")).performClick()
            compose.waitUntil(10_000) { iconIsThere() }
            scenario.recreate()
            compose.waitUntil(10_000) { iconIsThere() }
            assertFalse(shown(lead))
        }
    }

    /** A computer at the cable: its row stands in the sheet always, and what it lacks is asked for with the way there. */
    @Test
    fun theComputerAtTheCable() {
        @Suppress("UNCHECKED_CAST")
        val cable = ShareManager::class.java.getDeclaredField("cable").apply { isAccessible = true }.get(ShareManager) as MutableStateFlow<String?>
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                show(ShareState.On(0, "сеть", "12345678"))
                compose.waitUntil(10_000) { iconIsThere() && iconSays() == "Раздаётся, никто не подключён" }
                icon.performTouchInput { longClick() }
                wait("Компьютер по кабелю")
                assertTrue(shown("нажмите, чтобы включить «USB-модем»"))
                cable.value = "rndis0"
                wait("выходит в интернет, VPN выключен")
                cable.value = null
                wait("нажмите, чтобы включить «USB-модем»")
                scenario.open { ShareNews.cableLost(it) }
                wait("Компьютер по кабелю без интернета")
                assertTrue(shown("Включите «USB-модем» в настройках телефона."))
                assertTrue(shown("Открыть настройку"))
            }
        } finally {
            cable.value = null
        }
    }

    /** The hotspot is off by the phone's word: the question goes at once, not after the 10 s the engine counts, and stands again if it was only saved anew. */
    @Test
    fun theQuestionOfALeftHotspotGoesAsItIsOff() {
        @Suppress("UNCHECKED_CAST")
        val hotspot = ShareManager::class.java.getDeclaredField("hotspotOn").apply { isAccessible = true }.get(ShareManager) as MutableStateFlow<Boolean?>
        val text = "Осталось выключить точку доступа в настройках телефона: сам CSQTT сейчас этого не может. Подключённые к ней устройства уже без интернета."
        try {
            ActivityScenario.launch(MainActivity::class.java).use {
                compose.waitUntil(10_000) { iconIsThere() }
                hotspot.value = true
                comes(ShareState.Off(ShareEnd.VpnOff, left = true))
                wait(text)
                hotspot.value = false
                compose.waitUntil(2_000) { !shown(text) }
                hotspot.value = true
                compose.waitUntil(2_000) { shown(text) }
                comes(ShareState.Off(ShareEnd.VpnOff))
                gone(text)
            }
        } finally {
            hotspot.value = null
        }
    }

    /** One that goes past the VPN is said once, and no more as it is over. */
    @Test
    fun aHotspotPastTheVpnIsANotificationWhileTheAppIsAway() = runBlocking {
        val manager = context.getSystemService(android.app.NotificationManager::class.java)
        fun notice() = manager.activeNotifications.firstOrNull { it.notification.channelId == ShareNews.CHANNEL_ID }?.notification
        val past = MutableStateFlow(true)
        val watch = launch(Dispatchers.Default) { ShareNews.watch(context, past) }
        try {
            ShareNews.hotspotGone()
            compose.waitUntil(8_000) { notice() != null }
            assertEquals("Точка доступа раздаёт интернет без VPN", notice()?.extras?.getCharSequence(android.app.Notification.EXTRA_TITLE)?.toString())
            assertEquals(listOf("Открыть настройку"), notice()?.actions?.map { it.title.toString() })
            past.value = false
            compose.waitUntil(5_000) { notice() == null }
            past.value = true
            SystemClock.sleep(5_000)
            assertNull("said of this hotspot already", notice())
            past.value = false
            SystemClock.sleep(500)
            ShareNews.hotspotGone()
            past.value = true
            compose.waitUntil(8_000) { notice() != null }
        } finally {
            past.value = false
            compose.waitUntil(5_000) { notice() == null }
            watch.cancel()
        }
    }

    @Test
    fun aHotspotLeftOnIsANotificationWhileTheAppIsAway() {
        val manager = context.getSystemService(android.app.NotificationManager::class.java)
        fun notice() = manager.activeNotifications.firstOrNull { it.notification.channelId == ShareNews.CHANNEL_ID }?.notification
        fun says(extra: String) = notice()?.extras?.getCharSequence(extra)?.toString()
        comes(ShareState.Off(left = true))
        compose.waitUntil(5_000) { says(android.app.Notification.EXTRA_TITLE) == "Раздача выключена" }
        assertTrue(says(android.app.Notification.EXTRA_TEXT).orEmpty().startsWith("Осталось выключить точку доступа"))
        assertEquals(listOf("Открыть настройку"), notice()?.actions?.map { it.title.toString() })
        comes(ShareState.Off())
        compose.waitUntil(5_000) { notice() == null }
        comes(ShareState.Lost())
        compose.waitUntil(5_000) { notice() != null }
        assertEquals("Точка доступа раздаёт интернет без VPN", says(android.app.Notification.EXTRA_TITLE))
        assertEquals(listOf("Открыть настройку"), notice()?.actions?.map { it.title.toString() })
        // the app says it itself as it comes to the front
        ActivityScenario.launch(MainActivity::class.java).use {
            wait("Выключите точку доступа")
            compose.waitUntil(5_000) { notice() == null }
        }
    }
}

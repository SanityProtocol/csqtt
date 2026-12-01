package com.csqtt.client

import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onLast
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.csqtt.client.ShellTestKit.recreateFromSavedStateAlone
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
 * The question before «В обход API» (the canvas's F-RiskDialog, U4; card p3-vk-access — the operator, 2026-11-29: «Keep
 * it once, but change the text»; 2026-12-01: once for the app): asked the first time the way is picked; still there,
 * with the choice it was asked for, after the screen is made again; «Отмена» leaves everything as it was; «Продолжить»
 * stores the way and the answer, so it is not asked again. There is no «Не напоминать». TCP is taken with no question
 * (the operator, 2026-11-27: the pop-up made the transport read as unstable), and the line under «Обход DPI» says what
 * the picked level does.
 */
@RunWith(AndroidJUnit4::class)
class RiskDialogSurvivesTest {
    companion object {
        @JvmStatic
        @BeforeClass
        fun noSystemPromptsOverTheApp() = ShellTestKit.noSystemPromptsOverTheApp()

        private const val SLOT = 18
        private const val QUESTION = "входит в звонки от имени вашего аккаунта"
        private const val HASHES = "По хешам"
        private const val AROUND = "В обход API"
    }

    @get:Rule
    val compose = createEmptyComposeRule()

    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val store by lazy { SettingsStore(context) }
    private val slot by lazy { SettingsStore(context, ProfileScope.Fixed(SLOT)) }
    private var autoVkBefore = false

    @Before
    fun aProfileThatWasNeverWarned() = runBlocking {
        autoVkBefore = store.autoJsRiskAcknowledged.first()
        store.saveAutoJsRiskAcknowledged(false)
        store.clearProfile(SLOT)
        store.pickConnection(SLOT)
        store.saveCsqttLinkMode(false)
    }

    @After
    fun restore() = runBlocking {
        store.pickConnection(0)
        store.deleteProfile(SLOT)
        store.saveAutoJsRiskAcknowledged(autoVkBefore)
    }

    private fun shown(text: String, substring: Boolean = false): Boolean =
        compose.onAllNodes(hasText(text, substring = substring)).fetchSemanticsNodes().isNotEmpty()
    private fun asked() = shown(QUESTION, substring = true)
    private fun access() = runBlocking { slot.vkAccess.first() }
    private fun answered() = runBlocking { store.autoJsRiskAcknowledged.first() }
    private fun transport() = runBlocking { slot.turnTransport.first() }

    /** Opens the select that shows [current] and picks [label]: the menu's item is the last node with the text. */
    private fun pick(current: String, label: String) {
        compose.onNodeWithText(current).performScrollTo().performClick()
        compose.waitUntil(5_000) { shown(label) }
        compose.onAllNodes(hasText(label)).onLast().performClick()
    }

    @Test
    fun theWarningAndItsChoiceOutliveTheScreenAndOnlyTheAnswerStores() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            compose.waitUntil(10_000) { shown("Туннель") }
            compose.onNodeWithText("Туннель").performClick()
            compose.waitUntil(10_000) { shown("Доступ к VK") }

            // «В обход API» is asked about first; the screen is made again; nothing is stored until the answer
            pick(HASHES, AROUND)
            compose.waitUntil(5_000) { asked() }
            assertEquals(VkAccess.Hashes, access())
            // «once» has nothing to remember by a tick, and the answer is «Продолжить»
            assertFalse(shown("Не напоминать"))
            assertFalse(shown("Понятно"))
            scenario.recreateFromSavedStateAlone()
            compose.waitUntil(10_000) { asked() }
            assertEquals(VkAccess.Hashes, access())

            // «Отмена» leaves the way as it was, and the question unanswered
            compose.onNodeWithText("Отмена").performClick()
            compose.waitUntil(5_000) { !asked() }
            assertEquals(VkAccess.Hashes, access())
            assertFalse(answered())

            // «Продолжить»: the way is taken — both of its keys — and the answer kept
            pick(HASHES, AROUND)
            compose.waitUntil(5_000) { asked() }
            compose.onNodeWithText("Продолжить").performClick()
            compose.waitUntil(5_000) { access() == VkAccess.Around && answered() }
            assertEquals(CsqttConstants.VkAutoHash.MODE_AUTO_JS, runBlocking { slot.vkHashMode.first() })
            assertEquals(CsqttConstants.VkAuth.MODE_AUTO_JS, runBlocking { slot.vkAuthMode.first() })
            compose.waitUntil(5_000) { !asked() }

            // asked once: the way left and picked again is taken at once
            pick(AROUND, HASHES)
            compose.waitUntil(5_000) { access() == VkAccess.Hashes }
            pick(HASHES, AROUND)
            compose.waitUntil(5_000) { access() == VkAccess.Around }
            assertFalse(asked())
            pick(AROUND, HASHES)
            compose.waitUntil(5_000) { access() == VkAccess.Hashes }

            // TCP is a transport like the other: taken at once, with nothing asked
            compose.onNodeWithText("Дополнительно").performScrollTo().performClick()
            compose.waitUntil(5_000) { shown("Транспорт") }
            pick("UDP", "TCP")
            compose.waitUntil(5_000) { transport() == CsqttConstants.Tunnel.TURN_TRANSPORT_TCP_TLS }
            assertFalse(shown("Внимание!"))
            // and its DPI split says what the picked level does
            compose.waitUntil(5_000) { shown("Обход DPI") }
            assertTrue(shown("Выключено: начало соединения отправляется как есть."))
            // each level in its own words, and what it costs
            for ((level, does, costs) in listOf(
                Triple("Лёгкая", "на несколько частей", "почти не замедляется"),
                Triple("Средняя", "Части мельче", "чуть дольше"),
                Triple("Тяжёлая", "Самые мелкие части", "заметно дольше"),
            )) {
                compose.onNodeWithText(level).performScrollTo().performClick()
                compose.waitUntil(5_000) { shown(does, substring = true) }
                assertTrue(level, shown(costs, substring = true))
            }
            assertFalse(shown("Выключено", substring = true))
        }
    }
}

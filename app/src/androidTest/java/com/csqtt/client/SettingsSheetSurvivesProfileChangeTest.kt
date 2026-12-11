package com.csqtt.client

import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.csqtt.client.ShellTestKit.recreateFromSavedStateAlone
import com.csqtt.client.ui.shell.Routes
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.BeforeClass
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * U6 (P3 plan §2, B6a-2): «Настройки», its Wi-Fi sheet and «Добавить вручную» with a name typed stay through a change of
 * the profile (a pick made elsewhere), a recreate and a return from the saved state alone; the name added lands in its list.
 */
@RunWith(AndroidJUnit4::class)
class SettingsSheetSurvivesProfileChangeTest {
    companion object {
        @JvmStatic
        @BeforeClass
        fun noSystemPromptsOverTheApp() = ShellTestKit.noSystemPromptsOverTheApp()

        private const val SLOT = 16
        private const val OTHER = 17
        private const val NETWORK = "B6a-Дача"
    }

    @get:Rule
    val compose = createEmptyComposeRule()

    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val store by lazy { SettingsStore(context) }
    private var switchBefore = false
    private var unknownBefore = WifiUnknown.Ask

    @Before
    fun twoProfilesAndThePauseOn() = runBlocking {
        switchBefore = store.autoPauseOnWifi.first()
        unknownBefore = store.wifiRules.first().unknown
        for (slot in listOf(SLOT, OTHER)) {
            store.clearProfile(slot)
            store.pickConnection(slot)
            store.saveCsqttLinkMode(false)
        }
        store.pickConnection(SLOT)
        // «Пауза» with nothing let through: no name decides, so no location card asks over the sheet
        store.saveWifiUnknown(WifiUnknown.Pause)
        store.saveAutoPauseOnWifi(true)
    }

    @After
    fun putBack() {
        runBlocking {
            store.forgetWifiNetwork(NETWORK)
            store.saveWifiUnknown(unknownBefore)
            store.saveAutoPauseOnWifi(switchBefore)
            store.pickConnection(0)
            store.deleteProfile(SLOT)
            store.deleteProfile(OTHER)
        }
    }

    private fun shown(text: String): Boolean = compose.onAllNodes(hasText(text)).fetchSemanticsNodes().isNotEmpty()

    private fun everythingIsStillThere(scenario: ActivityScenario<MainActivity>, step: String) {
        compose.waitUntil(10_000) { shown("Оформление") && shown("Неизвестные сети") && shown("Добавить сеть") && shown(NETWORK) }
        scenario.onActivity { activity ->
            assertEquals(step, listOf(Routes.settings(), Routes.wifiRules(), Routes.wifiAdd()), activity.nav.stack)
        }
    }

    @Test
    fun theScreenTheWifiSheetAndADraftOutliveAProfileChangeARecreateAndTheLossOfTheViewModels() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            compose.waitUntil(10_000) { shown("Главная") }
            scenario.onActivity { it.nav.open(Routes.settings()) }
            compose.waitUntil(5_000) { shown("Автопауза при Wi-Fi") }
            scenario.onActivity { it.nav.open(Routes.wifiRules()) }
            compose.waitUntil(5_000) { shown("Неизвестные сети") && shown("Добавить вручную") }
            compose.onNode(hasText("Добавить вручную")).performClick()
            compose.waitUntil(5_000) { shown("Добавить сеть") }
            compose.onNode(hasSetTextAction() and hasText("Имя сети")).performTextInput(NETWORK)
            everythingIsStillThere(scenario, "opened")

            // a pick made elsewhere (a link's import, the notification): the profile changes under the screen
            runBlocking {
                store.pickConnection(OTHER)
                store.saveActiveProfile(OTHER)
            }
            everythingIsStillThere(scenario, "after a profile change")

            scenario.recreate()
            everythingIsStillThere(scenario, "after a recreate")

            scenario.recreateFromSavedStateAlone()
            everythingIsStillThere(scenario, "from the saved state alone")

            // «Без паузы»: into that list, the dialog closes, the sheet shows it
            compose.onNode(hasText("Без паузы")).performClick()
            compose.waitUntil(5_000) { runBlocking { store.wifiRules.first() }.noPause.contains(NETWORK) }
            compose.waitUntil(5_000) { !shown("Добавить сеть") && shown(NETWORK) }
        }
    }
}

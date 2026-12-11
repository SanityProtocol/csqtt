package com.csqtt.client

import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * B5f2 (APP-PLAN §4.2 rules 8 and 11), P3 B6a-2: «Новая сеть Wi-Fi «…»» is the service's question, held above the screens.
 * It stays on «Главная» across a tab switch and a recreate, with its three answers, and the answer is stored from the
 * app's scope.
 */
@RunWith(AndroidJUnit4::class)
class WifiOfferPersistsTest {
    private companion object {
        const val NETWORK = "B5f2-Дом"
    }

    @get:Rule
    val compose = createEmptyComposeRule()

    private val store get() = SettingsStore(InstrumentationRegistry.getInstrumentation().targetContext)
    private var unknownBefore = WifiUnknown.Ask

    @Before
    fun askingOn() = runBlocking {
        unknownBefore = store.wifiRules.first().unknown
        store.saveAutoPauseOnWifi(true)
        store.saveWifiUnknown(WifiUnknown.Ask)
    }

    @After
    fun backToDefaults() = runBlocking {
        TunnelManager.wifiStatus.value = null
        store.forgetWifiNetwork(NETWORK)
        store.saveWifiUnknown(unknownBefore)
        store.saveAutoPauseOnWifi(false)
    }

    private fun shown(text: String): Boolean = compose.onAllNodes(hasText(text)).fetchSemanticsNodes().isNotEmpty()

    @Test
    fun theOfferOutlivesTheTabAndTheScreenAndItsAnswerIsStored() {
        // what the service publishes for a run on a Wi-Fi the list does not know yet (no service here)
        TunnelManager.wifiStatus.value = WifiStatus(namesNeeded = true, name = NETWORK, offer = NETWORK)
        val question = WifiCopy.offer(NETWORK)

        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            compose.waitUntil(10_000) { shown(question) && shown(WifiCopy.OFFER_QUESTION) && shown("Пауза здесь") && shown("Не сейчас") }

            compose.onNodeWithText("Туннель").performClick()
            compose.waitUntil(5_000) { !shown(question) }
            compose.onNodeWithText("Главная").performClick()
            compose.waitUntil(5_000) { shown(question) }

            scenario.recreate()
            compose.waitUntil(10_000) { shown(question) }

            // «Без паузы»: the network into that list, out of the other (B6a-2)
            compose.onNodeWithText("Без паузы").performClick()
            compose.waitUntil(10_000) {
                runBlocking { store.wifiRules.first() }.let { NETWORK in it.noPause && NETWORK !in it.pause }
            }
        }
    }
}

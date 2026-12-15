package com.csqtt.client

import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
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
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.BeforeClass
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Card p3-dtls-password-binding, D10 (the operator, 2026-12-05: «rename auto to dtls, and when picking WRAP - show some
 * sort of warning», then «3. Both» on variants/dtls-binding/out/warn.png): «Режим SRTP» offers DTLS-SRTP, the default,
 * and WRAP-SRTP; WRAP-SRTP is asked about with «Внимание!» before it is stored, and an orange line stands under the row
 * while it is chosen. Its «?» says the two, in the list's order.
 */
@RunWith(AndroidJUnit4::class)
class SrtpWrapTest {
    companion object {
        @JvmStatic
        @BeforeClass
        fun noSystemPromptsOverTheApp() = ShellTestKit.noSystemPromptsOverTheApp()

        private const val SLOT = 30
        private const val SRTP = "Режим SRTP"
        private val CHOICES = listOf("DTLS-SRTP", "WRAP-SRTP")
        private const val LINE = "Без DTLS туннель меньше похож на звонок, а сервер с «Только DTLS» (так по умолчанию) его не примет. Выбирайте, только если с DTLS-SRTP он не подключается."
        private const val ASKED = "кто узнает пароль, прочтёт и записанный раньше трафик"
    }

    @get:Rule
    val compose = createEmptyComposeRule()

    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val store by lazy { SettingsStore(context) }
    private val slot by lazy { SettingsStore(context, ProfileScope.Fixed(SLOT)) }
    private var answeredBefore = false

    @Before
    fun anOwnServerProfile() = runBlocking {
        answeredBefore = store.autoJsRiskAcknowledged.first()
        store.saveAutoJsRiskAcknowledged(true)
        store.clearProfile(SLOT)
        store.saveProfileConnectionSettings(SLOT, peer = "203.0.113.30", serverPeerPort = 46000, connectionPassword = "pw-thirty", workersPerHash = 20)
        slot.saveVkHashesOnly("H".repeat(20))
        store.pickConnection(SLOT)
    }

    @After
    fun restore(): Unit = runBlocking {
        store.pickConnection(0)
        store.deleteProfile(SLOT)
        store.saveAutoJsRiskAcknowledged(answeredBefore)
    }

    private fun shown(text: String, substring: Boolean = false): Boolean =
        compose.onAllNodes(hasText(text, substring = substring)).fetchSemanticsNodes().isNotEmpty()

    private fun top(text: String): Float = compose.onNodeWithText(text).fetchSemanticsNode().positionInRoot.y

    private fun list(name: String) = compose.onNode(hasContentDescription(name))

    private fun value(name: String): String? = compose.onAllNodes(hasContentDescription(name)).fetchSemanticsNodes().firstOrNull()
        ?.config?.getOrNull(SemanticsProperties.Text)?.joinToString("") { it.text }

    private fun menu(of: List<String>): List<String> {
        fun name(node: androidx.compose.ui.semantics.SemanticsNode) = node.config.getOrNull(SemanticsProperties.Text)?.joinToString("") { it.text }.orEmpty()
        return compose.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsProperties.Selected)).fetchSemanticsNodes()
            .filter { name(it) in of }.sortedBy { it.boundsInRoot.top }.map(::name)
    }

    private fun pick(label: String) {
        list(SRTP).performScrollTo().performClick()
        compose.waitUntil(5_000) { menu(CHOICES).size == CHOICES.size }
        assertEquals("the list: two choices, DTLS-SRTP first", CHOICES, menu(CHOICES))
        compose.onAllNodes(hasText(label)).onLast().performClick()
    }

    private fun stored() = runBlocking { slot.srtpMode.first() }

    private fun openMore() {
        compose.waitUntil(10_000) { shown("Туннель") }
        compose.onNodeWithText("Туннель").performClick()
        compose.waitUntil(10_000) { shown("Дополнительно") }
        if (!shown("MTU")) compose.onNodeWithText("Дополнительно").performScrollTo().performClick()
        compose.waitUntil(5_000) { shown("MTU") }
        list(SRTP).performScrollTo()
    }

    @Test
    fun wrapIsAskedAboutBeforeItIsStoredAndSaidUnderTheRowWhileChosen() {
        ActivityScenario.launch(MainActivity::class.java).use {
            openMore()
            assertEquals(CsqttConstants.SrtpMode.DTLS, stored())
            assertEquals("DTLS-SRTP", value(SRTP))
            assertFalse(shown(LINE))

            // «Отмена»: nothing is stored, nothing said
            pick("WRAP-SRTP")
            compose.waitUntil(5_000) { shown("Внимание!") && shown(ASKED, substring = true) }
            compose.onNodeWithText("Отмена").performClick()
            compose.waitUntil(5_000) { !shown("Внимание!") }
            assertEquals(CsqttConstants.SrtpMode.DTLS, stored())
            assertFalse(shown(LINE))

            // «Понятно»: stored, and the line stands under the row
            pick("WRAP-SRTP")
            compose.waitUntil(5_000) { shown("Внимание!") }
            compose.onNodeWithText("Понятно").performClick()
            compose.waitUntil(5_000) { stored() == CsqttConstants.SrtpMode.WRAP && shown(LINE) }
            assertEquals("WRAP-SRTP", value(SRTP))
            assertTrue("the line is under the row", top(SRTP) < top(LINE))
            assertTrue("and over the next row", top(LINE) < top("Транспорт"))

            // back to DTLS-SRTP: no question, the line goes
            pick("DTLS-SRTP")
            compose.waitUntil(5_000) { stored() == CsqttConstants.SrtpMode.DTLS && !shown(LINE) }
            assertFalse(shown("Внимание!"))
        }
    }

    @Test
    fun theQuestionMarkSaysTheTwoInTheListsOrderAndNoAuto() {
        ActivityScenario.launch(MainActivity::class.java).use {
            openMore()
            compose.onNode(hasContentDescription("Подробнее: $SRTP")).performScrollTo().performClick()
            compose.waitUntil(5_000) { shown("Понятно") }
            val dtls = "DTLS-SRTP. Ключи шифрования согласуются по DTLS, как в обычном звонке, и новые при каждом подключении. Если сеть не пропускает DTLS, туннель не подключится."
            val wrap = "WRAP-SRTP. Без согласования: ключи получаются из пароля подключения и не меняются, пока не сменится пароль. Туннель меньше похож на звонок. Сервер с «Только DTLS» в его панели — так по умолчанию — WRAP не примет, и туннель не подключится. Выбирайте, только если с DTLS-SRTP туннель не подключается."
            assertTrue(shown(dtls) && shown(wrap))
            assertTrue("one order in the list and under «?»", top(dtls) < top(wrap))
            assertFalse(shown("Авто.", substring = true))
            compose.onNodeWithText("Понятно").performClick()
            compose.waitUntil(5_000) { !shown("Понятно") }
        }
    }
}

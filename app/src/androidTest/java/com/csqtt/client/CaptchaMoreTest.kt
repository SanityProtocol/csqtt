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
 * Card p3-captcha-more (plan §0 item 24; the operator, 2026-12-01: «the capcha goes into "dopolnitelno" and will have 3
 * options: auto, rjs and wbv. if wbv is selected - one more option - auto or manual», «add "?" information popup to
 * capcha»): «Капча» is a row of «Дополнительно» on every way of «Звонки VK», after «Отпечаток»; with «WBV» the row
 * «Путь обхода» stands under it; its «?» says what each choice does. The canvas: F-TunnelMore, F-TunnelMoreCaptcha,
 * F-TunnelCaptchaInfo.
 */
@RunWith(AndroidJUnit4::class)
class CaptchaMoreTest {
    companion object {
        @JvmStatic
        @BeforeClass
        fun noSystemPromptsOverTheApp() = ShellTestKit.noSystemPromptsOverTheApp()

        private const val SLOT = 28
        private const val CAPTCHA = "Капча"
        private const val PATH = "Путь обхода"
        private val CHOICES = listOf("Авто", "RJS", "WBV")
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
        store.saveProfileConnectionSettings(SLOT, peer = "203.0.113.28", serverPeerPort = 46000, connectionPassword = "pw-twenty-eight", workersPerHash = 20)
        slot.saveVkHashesOnly("H".repeat(20))
        store.pickConnection(SLOT)
    }

    @After
    fun restore(): Unit = runBlocking {
        ShellTestKit.tunnelOff()
        store.pickConnection(0)
        store.deleteProfile(SLOT)
        store.saveAutoJsRiskAcknowledged(answeredBefore)
    }

    private fun shown(text: String, substring: Boolean = false): Boolean =
        compose.onAllNodes(hasText(text, substring = substring)).fetchSemanticsNodes().isNotEmpty()

    /** Where the one node that says [text] stands in the form, from its top — also below the screen's end, where its bounds are cut to nothing. */
    private fun top(text: String): Float = compose.onNodeWithText(text).fetchSemanticsNode().positionInRoot.y

    /** The list of the row [name], which TalkBack reads by that name; the row's own label is a text beside it. */
    private fun list(name: String) = compose.onNode(hasContentDescription(name))

    /** What the list of the row [name] shows as chosen. */
    private fun value(name: String): String? = compose.onAllNodes(hasContentDescription(name)).fetchSemanticsNodes().firstOrNull()
        ?.config?.getOrNull(SemanticsProperties.Text)?.joinToString("") { it.text }

    /** The open list's choices, top to bottom, and which of them is marked as the chosen one. */
    private fun menu(of: List<String>): Pair<List<String>, String?> {
        fun name(node: androidx.compose.ui.semantics.SemanticsNode) = node.config.getOrNull(SemanticsProperties.Text)?.joinToString("") { it.text }.orEmpty()
        val items = compose.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsProperties.Selected)).fetchSemanticsNodes()
            .filter { name(it) in of }.sortedBy { it.boundsInRoot.top }
        return items.map(::name) to items.firstOrNull { it.config.getOrNull(SemanticsProperties.Selected) == true }?.let(::name)
    }

    /** Opens the list of the row [name] and picks [label]: the list's item is the last node with the text. */
    private fun pick(name: String, label: String, of: List<String>) {
        list(name).performScrollTo().performClick()
        compose.waitUntil(5_000) { menu(of).first.size == of.size }
        assertEquals("the list's order", of, menu(of).first)
        assertEquals("the chosen one is marked", value(name), menu(of).second)
        compose.onAllNodes(hasText(label)).onLast().performClick()
    }

    private fun held() = runBlocking { listOf(slot.captchaMode.first(), slot.captchaSolveMethod.first(), slot.captchaWbvSolveMethod.first()) }

    private fun openMore() {
        compose.waitUntil(10_000) { shown("Туннель") }
        compose.onNodeWithText("Туннель").performClick()
        compose.waitUntil(10_000) { shown("Дополнительно") }
        if (!shown("MTU")) {
            // folded, the card names what it holds, in the rows' order: «капча» after «отпечаток» (the review's F2)
            assertTrue(shown("SRTP, транспорт, потоки, MTU, отпечаток, капча, TURN-подсети"))
            compose.onNodeWithText("Дополнительно").performScrollTo().performClick()
        }
        compose.waitUntil(5_000) { shown("MTU") }
        list(CAPTCHA).performScrollTo()
    }

    @Test
    fun theRowStandsInMoreOnEveryWayAfterTheFingerprintAndWbvBringsItsPath() {
        ActivityScenario.launch(MainActivity::class.java).use {
            openMore()
            for (way in VkAccess.entries) {
                runBlocking { slot.saveVkAccess(way) }
                compose.waitUntil(5_000) { runBlocking { slot.vkAccess.first() } == way }
                compose.waitForIdle()
                list(CAPTCHA).performScrollTo()
                assertEquals("$way", "Авто", value(CAPTCHA))
                assertTrue("$way: after «Отпечаток»", top("Отпечаток") < top(CAPTCHA))
                assertTrue("$way: before the TURN subnets", top(CAPTCHA) < top("TURN-подсети"))
                assertFalse("$way: only «WBV» has a path", shown(PATH))
            }
            runBlocking { slot.saveVkAccess(VkAccess.Hashes) }
            // the card of the way holds none of it any more
            for (gone in listOf("Авто капча", "Метод обхода капчи", "Режим обхода")) assertFalse(gone, shown(gone))

            // «RJS» solves by itself: no path
            pick(CAPTCHA, "RJS", CHOICES)
            compose.waitUntil(5_000) { held() == listOf("rjs", "auto", "auto") && value(CAPTCHA) == "RJS" }
            assertFalse(shown(PATH))
            // «WBV»: the next row is its path, drawn as «Капча» is — a label and a list — by the browser itself at first
            pick(CAPTCHA, "WBV", CHOICES)
            compose.waitUntil(5_000) { held() == listOf("wv", "auto", "auto") && shown(PATH) }
            assertEquals("Авто", value(PATH))
            assertTrue(top(CAPTCHA) < top(PATH))
            assertTrue(top(PATH) < top("TURN-подсети"))
            pick(PATH, "Ручной", listOf("Авто", "Ручной"))
            compose.waitUntil(5_000) { held() == listOf("wv", "manual", "manual") && value(PATH) == "Ручной" }
            // on another choice the path is not shown, and is kept for «WBV»
            pick(CAPTCHA, "Авто", CHOICES)
            compose.waitUntil(5_000) { held() == listOf("auto", "auto", "manual") && !shown(PATH) }
            pick(CAPTCHA, "WBV", CHOICES)
            compose.waitUntil(5_000) { held() == listOf("wv", "manual", "manual") && value(PATH) == "Ручной" }
        }
    }

    @Test
    fun theQuestionMarkSaysWhatEachChoiceDoesInTheListsOrder() {
        ActivityScenario.launch(MainActivity::class.java).use {
            openMore()
            // «Путь обхода» has no «?» of its own: «WBV»'s paragraph says it
            runBlocking { slot.saveCaptchaChoice(CaptchaChoice.Wbv) }
            compose.waitUntil(5_000) { shown(PATH) }
            assertTrue(compose.onAllNodes(hasContentDescription("Подробнее: $PATH")).fetchSemanticsNodes().isEmpty())
            compose.onNode(hasContentDescription("Подробнее: $CAPTCHA")).performScrollTo().performClick()
            compose.waitUntil(5_000) { shown("Понятно") }
            assertTrue(shown("Только VK: если VK попросит капчу, приложение решает её так, как выбрано здесь."))
            val paragraphs = listOf(
                "Авто. Приложение пробует само, несколькими способами по очереди, и только если ни один не сработал, покажет капчу вам. Подходит большинству.",
                "RJS. Приложение решает капчу само, без браузера. Если не вышло — ещё одна попытка во встроенном браузере.",
                "WBV. Капча открывается во встроенном браузере. «Путь обхода»: «Авто» — браузер проходит её сам, «Ручной» — капчу решаете вы, на это есть две минуты.",
            )
            val starts = paragraphs.map(::top)
            assertEquals("one order in the list and under «?»", starts.sorted(), starts)
            assertTrue(top("Только VK: если VK попросит капчу, приложение решает её так, как выбрано здесь.") < starts.first())
            compose.onNodeWithText("Понятно").performClick()
            compose.waitUntil(5_000) { !shown("Понятно") }
        }
    }

    @Test
    fun underARunningTunnelEachRowSaysWhatTheTunnelUsesAndThePathOnlyOfARunOnWbv() {
        runBlocking {
            slot.saveWbvCaptchaSolveMethod("manual")
            slot.saveCaptchaChoice(CaptchaChoice.Wbv)
        }
        fun bars() = compose.onAllNodes(hasText(ShellTestKit.BAR)).fetchSemanticsNodes().size
        ActivityScenario.launch(MainActivity::class.java).use {
            openMore()
            // the tunnel is on «WBV», by the user: the path changed says the run's, under its own row
            ShellTestKit.tunnelOn(SLOT)
            compose.waitForIdle()
            assertFalse(shown("Сейчас", substring = true))
            pick(PATH, "Авто", listOf("Авто", "Ручной"))
            compose.waitUntil(5_000) { held() == listOf("wv", "auto", "auto") && shown("Сейчас: Ручной") && bars() == 1 }
            assertFalse("«Капча» itself is the run's still", shown("Сейчас: WBV"))
            assertTrue(top(PATH) < top("Сейчас: Ручной"))
            // another choice: the row says the run's, and the path's row is gone with its line
            pick(CAPTCHA, "RJS", CHOICES)
            compose.waitUntil(5_000) { shown("Сейчас: WBV") && !shown(PATH) && !shown("Сейчас: Ручной") }
            assertTrue(top(CAPTCHA) < top("Сейчас: WBV"))
            assertEquals(1, bars())
            ShellTestKit.tunnelOff()
            compose.waitUntil(5_000) { bars() == 0 && !shown("Сейчас", substring = true) }

            // a tunnel on «RJS» has no path: «WBV» picked under it, with the path «Ручной» — another than the run's own
            // way of solving, which is by itself — says the run's choice, and nothing of a path (the review's F4: with
            // the path «Авто» nothing of it would wait, and the line would be absent whatever the rule)
            runBlocking { slot.saveWbvCaptchaSolveMethod("manual") }
            ShellTestKit.tunnelOn(SLOT)
            compose.waitForIdle()
            pick(CAPTCHA, "WBV", CHOICES)
            compose.waitUntil(5_000) { held() == listOf("wv", "manual", "manual") && shown("Сейчас: RJS") && value(PATH) == "Ручной" && bars() == 1 }
            compose.waitForIdle()
            assertFalse(shown("Сейчас: Авто"))
            assertFalse(shown("Сейчас: Ручной"))
        }
    }
}

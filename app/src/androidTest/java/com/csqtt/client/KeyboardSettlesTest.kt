package com.csqtt.client

import android.graphics.Insets
import android.os.Build
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowInsetsAnimation
import androidx.annotation.RequiresApi
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isSelectable
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.csqtt.client.ui.design.keyboardProbe
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.BeforeClass
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The page comes down with the keyboard whatever the system says of its motion. The system's calls are given to the page's
 * view by hand, in the orders in which Compose keeps the old height: no end, an end of a motion with no length, and the
 * navigation bar's end before the keyboard's.
 */
@RunWith(AndroidJUnit4::class)
class KeyboardSettlesTest {
    companion object {
        @JvmStatic
        @BeforeClass
        fun noSystemPromptsOverTheApp() = ShellTestKit.noSystemPromptsOverTheApp()

        private const val KEYBOARD = 900
        private const val SLOT = 23
    }

    @get:Rule
    val compose = createEmptyComposeRule()

    @Before
    fun theCallsCameWithAndroid11() = assumeTrue(Build.VERSION.SDK_INT >= Build.VERSION_CODES.R)

    private val store by lazy { SettingsStore(InstrumentationRegistry.getInstrumentation().targetContext) }

    /** An own server's profile with no address: «Туннель» has the field, and «Переподключить» would be refused for it. */
    @Before
    fun aProfileWithNoAddress() = runBlocking {
        store.clearProfile(SLOT)
        store.pickConnection(SLOT)
        store.saveCsqttLinkMode(false)
    }

    @After
    fun restore() = runBlocking {
        store.pickConnection(0)
        store.deleteProfile(SLOT)
        Unit
    }

    private fun composeView(view: View): View? = when {
        view.javaClass.simpleName == "AndroidComposeView" -> view
        view is ViewGroup -> (0 until view.childCount).firstNotNullOfOrNull { composeView(view.getChildAt(it)) }
        else -> null
    }

    /** [ms] pass, on the app's clock too: the rule holds that one still, and the half second waited for is counted on it. */
    private fun pass(ms: Long) {
        val end = SystemClock.uptimeMillis() + ms
        while (SystemClock.uptimeMillis() < end) {
            val from = SystemClock.uptimeMillis()
            Thread.sleep(16)
            compose.mainClock.advanceTimeBy(SystemClock.uptimeMillis() - from)
        }
    }

    private fun bottom(): Float {
        compose.waitForIdle()
        return compose.onAllNodes(hasScrollAction()).onFirst().fetchSemanticsNode().boundsInRoot.bottom
    }

    @RequiresApi(Build.VERSION_CODES.R)
    private fun keyboard(view: View, height: Int) {
        val insets = WindowInsets.Builder(view.rootWindowInsets)
            .setInsets(WindowInsets.Type.ime(), Insets.of(0, 0, 0, height)).setVisible(WindowInsets.Type.ime(), height > 0).build()
        view.dispatchApplyWindowInsets(insets)
    }

    @RequiresApi(Build.VERSION_CODES.R)
    private fun begin(view: View, motion: WindowInsetsAnimation) = view.dispatchWindowInsetsAnimationPrepare(motion)

    @RequiresApi(Build.VERSION_CODES.R)
    private fun start(view: View, motion: WindowInsetsAnimation) {
        view.dispatchWindowInsetsAnimationStart(motion, WindowInsetsAnimation.Bounds(Insets.NONE, Insets.of(0, 0, 0, KEYBOARD)))
    }

    /** The page with no keyboard, lifted by one, and after [closing]: as it was. */
    @RequiresApi(Build.VERSION_CODES.R)
    private fun comesDown(closing: (View) -> Unit) {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            compose.waitUntil(15_000) { compose.onAllNodes(hasText("Туннель")).fetchSemanticsNodes().isNotEmpty() }
            compose.onNode(hasText("Туннель") and isSelectable()).performClick()
            val whole = bottom()
            scenario.onActivity { keyboard(composeView(it.window.decorView)!!, KEYBOARD) }
            assertTrue("the keyboard did not lift the page", bottom() < whole - 100)
            scenario.onActivity { closing(composeView(it.window.decorView)!!) }
            pass(1_500)
            assertEquals("the page stayed cut", whole, bottom(), 0.5f)
        }
    }

    @Test
    fun aMotionWhoseEndNeverComes() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
        comesDown { view ->
            val ime = WindowInsetsAnimation(WindowInsets.Type.ime(), null, 285)
            begin(view, ime)
            keyboard(view, 0)
            start(view, ime)
        }
    }

    @Test
    fun aMotionWithNoLength() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
        comesDown { view ->
            val ime = WindowInsetsAnimation(WindowInsets.Type.ime(), null, 0)
            begin(view, ime)
            keyboard(view, 0)
            start(view, ime)
            view.dispatchWindowInsetsAnimationEnd(ime)
        }
    }

    @Test
    fun theNavigationBarsEndBeforeTheKeyboards() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
        comesDown { view ->
            val bar = WindowInsetsAnimation(WindowInsets.Type.navigationBars(), null, 0)
            val ime = WindowInsetsAnimation(WindowInsets.Type.ime(), null, 285)
            begin(view, bar)
            begin(view, ime)
            keyboard(view, 0)
            start(view, bar)
            start(view, ime)
            view.dispatchWindowInsetsAnimationEnd(bar)
            view.dispatchWindowInsetsAnimationEnd(ime)
        }
    }

    /**
     * The system's own keyboard, put away by Back, by Back before it is up, by a refused «Переподключить» and by another
     * tab: the page is whole again each time, and nothing had to be settled where the system says its motion's end.
     */
    @Test
    fun theSystemsOwnKeyboard() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
        var settled = 0
        ShellTestKit.shell("settings put secure show_ime_with_hard_keyboard 1")
        keyboardProbe = { settled++ }
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                compose.waitUntil(15_000) { compose.onAllNodes(hasText("Туннель")).fetchSemanticsNodes().isNotEmpty() }
                val tunnel = compose.onNode(hasText("Туннель") and isSelectable())
                tunnel.performClick()
                compose.waitUntil(10_000) { compose.onAllNodes(hasSetTextAction() and hasText("Адрес сервера")).fetchSemanticsNodes().isNotEmpty() }
                val whole = bottom()
                fun up(): Boolean {
                    var height = 0
                    scenario.onActivity { height = it.window.decorView.rootWindowInsets.getInsets(WindowInsets.Type.ime()).bottom }
                    return height > 0
                }
                fun type() = compose.onNode(hasSetTextAction() and hasText("Адрес сервера")).performClick()
                fun whole(after: String) {
                    compose.waitUntil(5_000) { pass(50); !up() }
                    pass(1_500)
                    if (bottom() != whole) ShellTestKit.shell("screencap -p /data/local/tmp/logs-cut.png")
                    assertEquals("cut after $after", whole, bottom(), 0.5f)
                }
                fun open() {
                    type()
                    compose.waitUntil(20_000) { pass(50); up() && bottom() < whole - 100 }
                    pass(700)
                }
                fun back() = ShellTestKit.shell("input keyevent 4")
                repeat(3) {
                    open()
                    back()
                    whole("Back")
                }
                type()
                pass(120)
                back()
                pass(600)
                if (up()) back()
                whole("a quick Back")
                open()
                scenario.onActivity { activity ->
                    val owners = (activity.application as CsqttApplication).owners
                    owners.refusals.refuse(SLOT, RefusalKind.Reconnect)
                }
                pass(800)
                assertTrue("not refused", compose.onAllNodes(hasText("Укажите адрес сервера")).fetchSemanticsNodes().isNotEmpty())
                if (up()) back()
                whole("a refused «Переподключить»")
                open()
                compose.onNode(hasText("Маршруты") and isSelectable()).performClick()
                compose.waitUntil(5_000) { pass(50); !up() }
                tunnel.performClick()
                whole("another tab")
                assertEquals("settled where the system says the end", 0, settled)
            }
        } finally {
            keyboardProbe = null
            ShellTestKit.shell("settings put secure show_ime_with_hard_keyboard 0")
        }
    }
}

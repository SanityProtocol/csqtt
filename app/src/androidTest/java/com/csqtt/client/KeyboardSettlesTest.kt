package com.csqtt.client

import android.graphics.Insets
import android.os.Build
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowInsetsAnimation
import androidx.annotation.RequiresApi
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.ViewRootForTest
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
            compose.mainClock.advanceTimeBy(SystemClock.uptimeMillis() - from, ignoreFrameDuration = true)
        }
    }

    private fun bottom(): Float {
        compose.waitForIdle()
        return compose.onAllNodes(hasScrollAction()).onFirst().fetchSemanticsNode().boundsInRoot.bottom
    }

    @RequiresApi(Build.VERSION_CODES.R)
    private fun keyboard(view: View, height: Int) {
        view.dispatchApplyWindowInsets(insets(view, height))
    }

    @RequiresApi(Build.VERSION_CODES.R)
    private fun begin(view: View, motion: WindowInsetsAnimation) = view.dispatchWindowInsetsAnimationPrepare(motion)

    @RequiresApi(Build.VERSION_CODES.R)
    private fun start(view: View, motion: WindowInsetsAnimation) {
        view.dispatchWindowInsetsAnimationStart(motion, WindowInsetsAnimation.Bounds(Insets.NONE, Insets.of(0, 0, 0, KEYBOARD)))
    }

    @RequiresApi(Build.VERSION_CODES.R)
    private fun insets(view: View, height: Int): WindowInsets = WindowInsets.Builder(view.rootWindowInsets)
        .setInsets(WindowInsets.Type.ime(), Insets.of(0, 0, 0, height)).setVisible(WindowInsets.Type.ime(), height > 0).build()

    private var settled = 0

    /** «Туннель» with no keyboard up, and where its list ends. */
    private fun onTunnel(block: (ActivityScenario<MainActivity>, Float) -> Unit) {
        keyboardProbe = { settled++ }
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                compose.waitUntil(15_000) { compose.onAllNodes(hasText("Туннель")).fetchSemanticsNodes().isNotEmpty() }
                compose.onNode(hasText("Туннель") and isSelectable()).performClick()
                pass(500)
                block(scenario, bottom())
            }
        } finally {
            keyboardProbe = null
        }
    }

    /** The page with no keyboard, lifted by one, and after [closing]: as it was. */
    @RequiresApi(Build.VERSION_CODES.R)
    private fun comesDown(within: Long = 1_500, closing: (View) -> Unit) {
        onTunnel { scenario, whole ->
            scenario.onActivity { keyboard(composeView(it.window.decorView)!!, KEYBOARD) }
            assertTrue("the keyboard did not lift the page", bottom() < whole - 100)
            scenario.onActivity { closing(composeView(it.window.decorView)!!) }
            pass(within)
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

    /** What a phone with Android 17 sends (the log of 2027-01-02): a closing of -1 ms, no frame, and an end. At once. */
    @Test
    fun aClosingWithoutFramesOnAndroid17() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
        comesDown(within = 300) { view ->
            val ime = WindowInsetsAnimation(WindowInsets.Type.ime(), null, -1)
            begin(view.rootView, ime)
            keyboard(view, 0)
            start(view.rootView, ime)
            view.rootView.dispatchWindowInsetsAnimationEnd(ime)
        }
    }

    /** A motion ended because another takes over: the other one's frames are still waited for. */
    @Test
    fun anEndThatGivesWayToAnotherMotionSettlesNothing() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
        onTunnel { scenario, whole ->
            scenario.onActivity { keyboard(composeView(it.window.decorView)!!, KEYBOARD) }
            val next = WindowInsetsAnimation(WindowInsets.Type.ime(), null, -1)
            scenario.onActivity {
                val view = composeView(it.window.decorView)!!
                val first = WindowInsetsAnimation(WindowInsets.Type.ime(), null, 285)
                begin(view.rootView, first)
                view.rootView.dispatchWindowInsetsAnimationEnd(first)
                begin(view.rootView, next)
                keyboard(view, 0)
                start(view.rootView, next)
                view.rootView.dispatchWindowInsetsAnimationProgress(insets(view, KEYBOARD * 92 / 100), listOf(next))
            }
            pass(300)
            assertEquals(0, settled)
            assertTrue("the page is not over the keyboard", bottom() < whole - 100)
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

    /** The keyboard comes up and its motion is never told: the page is lifted over it all the same. */
    @Test
    fun anOpeningWhoseEndNeverComes() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
        onTunnel { scenario, whole ->
            scenario.onActivity {
                val view = composeView(it.window.decorView)!!
                val ime = WindowInsetsAnimation(WindowInsets.Type.ime(), null, 285)
                begin(view, ime)
                keyboard(view, KEYBOARD)
                start(view, ime)
            }
            pass(1_500)
            // the system is asked for its own insets, and it has no keyboard up: it is over the page no longer, so what is
            // looked at is that the height was settled, once
            assertEquals(1, settled)
            assertEquals(whole, bottom(), 0.5f)
        }
    }

    /** Back held half way with the keyboard open: it stands a little lowered, and the page stands on it until the end. */
    @Test
    fun aMotionHeldHalfWayIsLeftAlone() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
        onTunnel { scenario, whole ->
            val ime = WindowInsetsAnimation(WindowInsets.Type.ime(), null, -1)
            scenario.onActivity { keyboard(composeView(it.window.decorView)!!, KEYBOARD) }
            scenario.onActivity {
                val view = composeView(it.window.decorView)!!
                begin(view, ime)
                keyboard(view, 0)
                start(view, ime)
                view.dispatchWindowInsetsAnimationProgress(insets(view, KEYBOARD * 92 / 100), listOf(ime))
            }
            val held = bottom()
            assertTrue("the page is not over the keyboard", held < whole - 100)
            pass(2_000)
            assertEquals("the page left the keyboard", held, bottom(), 0.5f)
            // the finger turns back: the keyboard is all the way up again, and still on its way down for Android
            scenario.onActivity {
                composeView(it.window.decorView)!!.let { view -> view.dispatchWindowInsetsAnimationProgress(insets(view, KEYBOARD), listOf(ime)) }
            }
            val up = bottom()
            pass(2_000)
            assertEquals("the page left the keyboard, up again", up, bottom(), 0.5f)
            assertEquals(0, settled)
            scenario.onActivity {
                val view = composeView(it.window.decorView)!!
                view.dispatchWindowInsetsAnimationProgress(insets(view, 0), listOf(ime))
                view.dispatchWindowInsetsAnimationEnd(ime)
            }
            assertEquals(whole, bottom(), 0.5f)
        }
    }

    /** A sheet is a window of its own, and comes down the same way. */
    @Test
    fun aSheetComesDownToo() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
        ShellTestKit.installRoutes()
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                compose.waitUntil(15_000) { compose.onAllNodes(hasText("Туннель")).fetchSemanticsNodes().isNotEmpty() }
                scenario.onActivity { it.nav.open(ShellTestKit.sheet) }
                fun title() = compose.onNode(hasText(ShellTestKit.SHEET_TITLE)).fetchSemanticsNode()
                compose.waitUntil(10_000) { compose.onAllNodes(hasText(ShellTestKit.SHEET_TITLE)).fetchSemanticsNodes().isNotEmpty() }
                pass(1_000)
                val down = title().positionInRoot.y
                val view = (title().root as ViewRootForTest).view
                scenario.onActivity { keyboard(view, KEYBOARD) }
                pass(500)
                assertTrue("the keyboard did not lift the sheet", title().positionInRoot.y < down - 100)
                scenario.onActivity {
                    val ime = WindowInsetsAnimation(WindowInsets.Type.ime(), null, -1)
                    begin(view.rootView, ime)
                    keyboard(view, 0)
                    start(view.rootView, ime)
                    view.rootView.dispatchWindowInsetsAnimationEnd(ime)
                }
                pass(300)
                assertEquals("the sheet stayed up", down, title().positionInRoot.y, 0.5f)
            }
        } finally {
            ShellTestKit.removeRoutes()
        }
    }

    /**
     * The system's own keyboard, put away by Back, by Back at once, by a refused «Переподключить» and by another tab: the
     * page is whole again each time. Nothing had to be settled: the emulator tells its windows every frame.
     */
    @Test
    fun theSystemsOwnKeyboard() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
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
                compose.waitUntil(20_000) { up() }
                back()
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

package com.csqtt.client

import android.graphics.Color
import android.os.SystemClock
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onFirst
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.AfterClass
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.BeforeClass
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.math.abs

/**
 * How Home moves when the tunnel connects and disconnects (the operator, 2026-11-27, on the first build with the new
 * Home: «alot of flickering and moving», then «I don't mind moving, just make it smoother, not "flickering" and
 * "jumping"», «We must not solve "not moving" by adding fixed useless space» and «The content of that area must always
 * be closer to the bottom than to the top»). The button is where it was in every state; no room is kept for a line that
 * is not said; the state's block sits low in its place; what is under a line that comes or goes glides, frame by frame;
 * and a stop reads two words, one after the other.
 */
@RunWith(AndroidJUnit4::class)
class HomeMotionTest {
    companion object {
        @JvmStatic
        @BeforeClass
        fun noSystemPromptsOverTheApp() = ShellTestKit.noSystemPromptsOverTheApp()

        @JvmStatic
        @BeforeClass
        fun aVkAccountOnThePhone() = ShellTestKit.aVkAccountOnThePhone()

        @JvmStatic
        @AfterClass
        fun noTestAccount() = ShellTestKit.noTestAccount()

        private const val SLOT = 20
    }

    @get:Rule
    val compose = createEmptyComposeRule()

    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val store by lazy { SettingsStore(context) }
    private val slot by lazy { SettingsStore(context, ProfileScope.Fixed(SLOT)) }
    private lateinit var layoutBefore: HomeLayout

    private val density get() = context.resources.displayMetrics.density

    // a profile that can connect: one that cannot has its own card on Home while it is off, and no hint under the state
    @Before
    fun aProfileThatCanConnect() = runBlocking {
        layoutBefore = store.homeLayout.first()
        store.clearProfile(SLOT)
        store.pickConnection(SLOT)
        store.saveCsqttLinkMode(false)
        slot.saveFormAddress("203.0.113.20", null, store.profileEpoch.first())
        store.saveConnectionPassword("pw-server", forProfile = SLOT)
        slot.saveVkHashesOnly("H".repeat(20))
    }

    @After
    fun restore() {
        compose.mainClock.autoAdvance = true
        off()
        runBlocking {
            store.pickConnection(0)
            store.deleteProfile(SLOT)
            store.saveHomeLayout(layoutBefore)
        }
    }

    @Suppress("UNCHECKED_CAST")
    private fun <T> hidden(name: String): MutableStateFlow<T> =
        TunnelManager::class.java.getDeclaredField(name).apply { isAccessible = true }.get(TunnelManager) as MutableStateFlow<T>

    // the tunnel's states as the manager would say them, with no tunnel: the screen reads nothing else
    private fun off() {
        TunnelManager.running.value = false; TunnelManager.starting.value = false; TunnelManager.stopping.value = false
        TunnelManager.vpnReady.value = false; TunnelManager.activeWorkers.value = 0; TunnelManager.targetWorkers.value = 0
        TunnelManager.failure.value = null; TunnelManager.traffic.value = null; TunnelManager.startProgress.value = null
        TunnelManager.uptime.value = UptimeMark()
        hidden<Boolean>("tunconfThisProcess").value = false; hidden<Boolean>("everConnected").value = false
        hidden<Int>("readyAhead").value = 0
    }

    private fun connecting() {
        TunnelManager.starting.value = true; TunnelManager.running.value = true; TunnelManager.targetWorkers.value = 10
        TunnelManager.uptime.value = UptimeMark(startedAtMs = SystemClock.elapsedRealtime() - 3_000)
        TunnelManager.startProgress.value = TunnelStartupStage.WAITING_FOR_TURN_OR_PEER
        hidden<Int>("readyAhead").value = 3
    }

    private fun connectedWithStreamsComing() {
        TunnelManager.starting.value = false; hidden<Boolean>("tunconfThisProcess").value = true; TunnelManager.vpnReady.value = true
        hidden<Int>("readyAhead").value = 0; TunnelManager.activeWorkers.value = 9
        TunnelManager.traffic.value = TrafficSnapshot(downBytesPerSecond = 1_258_000, upBytesPerSecond = 245_000, totalDown = 80_000_000, totalUp = 10_200_000, hasSpeed = true)
    }

    private fun shown(text: String, substring: Boolean = false): Boolean =
        compose.onAllNodes(hasText(text, substring = substring)).fetchSemanticsNodes().isNotEmpty()

    private fun bounds(of: SemanticsMatcher): Rect = compose.onAllNodes(of).onFirst().fetchSemanticsNode().boundsInRoot

    /** Where a thing is: the middle of it, which a button drawn larger when the tunnel is on keeps. */
    private fun middle(of: SemanticsMatcher): Float = bounds(of).let { (it.top + it.bottom) / 2 }

    private val button = hasContentDescription("Включить VPN") or hasContentDescription("Отключить VPN") or
        hasContentDescription("Ожидание отключения VPN") or hasContentDescription("Остановка…")
    private val profiles = hasText("Профили")

    /** A connect and a disconnect, state by state, each waited for by what it shows and by the motion's end; [read] in each. */
    private fun <T> throughAConnection(read: (state: String) -> T): Map<String, T> {
        val seen = linkedMapOf<String, T>()
        fun at(state: String, shows: () -> Boolean) {
            compose.waitUntil(5_000) { shows() }
            compose.waitForIdle()
            seen[state] = read(state)
        }
        off(); at("off") { shown("Отключено") }
        connecting(); at("connecting") { shown("Подключение…") }
        connectedWithStreamsComing(); at("connected, streams coming") { shown("Подключено") && shown("9 / 10", substring = true) }
        // every stream is up: their count is news for a moment more, and then is not said
        TunnelManager.activeWorkers.value = 10
        at("connected") { shown("Подключено") && !shown("/ 10", substring = true) }
        TunnelManager.stopping.value = true; at("stopping") { shown("Остановка…") }
        off(); at("off again") { shown("Отключено") }
        return seen
    }

    @Test
    fun theButtonOfTheListIsWhereItWasInEveryStateOfAConnection() {
        runBlocking { store.saveHomeLayout(HomeLayout.List) }
        ActivityScenario.launch(MainActivity::class.java).use {
            compose.waitUntil(10_000) { shown("Профили") }
            val places = throughAConnection { middle(button) }
            assertEquals("the button moved: $places", 1, places.values.map { Math.round(it) }.toSet().size)
        }
    }

    /** On the bench's screen and text size; with a text so large that the connected card is higher than its reserve, it moves. */
    @Test
    fun theButtonOfOneConnectionIsWhereItWasInEveryStateOfAConnection() {
        runBlocking { store.saveHomeLayout(HomeLayout.One) }
        ActivityScenario.launch(MainActivity::class.java).use {
            compose.waitUntil(10_000) { shown("Отключено") }
            val places = throughAConnection { middle(button) }
            assertEquals("the button moved: $places", 1, places.values.map { Math.round(it) }.toSet().size)
        }
    }

    /**
     * Card p3-server-gone (the operator's Q2 «A»; the live proof found «Одно подключение» without it): the wait for the
     * server says, under the time, that the VPN comes back by itself — in both layouts.
     */
    @Test
    fun theWaitForTheServerSaysItsLineInBothLayouts() {
        for (layout in listOf(HomeLayout.One, HomeLayout.List)) {
            runBlocking { store.saveHomeLayout(layout) }
            ActivityScenario.launch(MainActivity::class.java).use {
                compose.waitUntil(10_000) { shown("Отключено") }
                try {
                    connecting(); connectedWithStreamsComing()
                    TunnelManager.activeWorkers.value = 0
                    hidden<Boolean>("serverWaiting").value = true
                    compose.waitUntil(5_000) { shown("Ожидание сервера") }
                    compose.waitForIdle()
                    assertTrue("$layout: the wait's line", shown("VPN вернётся, когда сервер ответит"))
                } finally {
                    hidden<Boolean>("serverWaiting").value = false
                    off()
                }
            }
        }
    }

    /**
     * The main screen has no ping (plan §0 items 22 and 24; the operator, 2026-12-01: «I will live without ping until
     * we build a proper one»): «Одно подключение», connected, has neither the «Пинг» action nor a line of its answer — the
     * ping is the lists' since card p3-b9-ping, and «Одно подключение» shows no list.
     */
    @Test
    fun oneConnectionHasNoPingOfItsOwn() {
        runBlocking { store.saveHomeLayout(HomeLayout.One) }
        ActivityScenario.launch(MainActivity::class.java).use {
            compose.waitUntil(10_000) { shown("Отключено") }
            try {
                connecting(); connectedWithStreamsComing()
                TunnelManager.activeWorkers.value = 10
                compose.waitUntil(5_000) { shown("Подключено") && shown("всего", substring = true) }
                compose.waitForIdle()
                assertFalse("the «Пинг» action", shown("Пинг", substring = true))
                assertFalse("the answer's line", shown("через туннель", substring = true))
            } finally {
                PingOwner.reset()
            }
        }
    }

    /**
     * The list follows the last line that is said, at one distance in every state: no room is kept for a line that is not
     * (the count of streams once it is no news, the speeds through a stop, the hint of a profile that cannot start). And the
     * block sits low in its place, more room above the button than under the last line.
     */
    @Test
    fun theListFollowsTheLastLineSaidAndTheBlockSitsLowInItsPlace() {
        runBlocking { store.saveHomeLayout(HomeLayout.List) }
        val hint = hasText("Нажмите С, чтобы подключиться")
        // the last line of the block in each state
        val last = mapOf(
            "off" to hint,
            "connecting" to hasText("Потоки: 3 / 10"),
            "connected, streams coming" to hasText("Потоки: 9 / 10"),
            "connected" to hasText("всего", substring = true),
            "off again" to hint,
        )
        ActivityScenario.launch(MainActivity::class.java).use {
            compose.waitUntil(10_000) { shown("Профили") && compose.onAllNodes(hint).fetchSemanticsNodes().isNotEmpty() }
            // TalkBack hears the logo named, not a lone letter
            assertTrue(compose.onAllNodes(hasContentDescription("Нажмите на логотип, чтобы подключиться")).fetchSemanticsNodes().isNotEmpty())
            class Seen(val list: Float, val under: Float?, val above: Float)
            val seen = throughAConnection { state ->
                // the line first: the hint comes back a moment after «Отключено», and the list is read once it has
                last[state]?.let { line ->
                    compose.waitUntil(5_000) { compose.onAllNodes(line).fetchSemanticsNodes().isNotEmpty() }
                    compose.waitForIdle()
                }
                val list = bounds(profiles).top
                Seen(
                    list = list,
                    under = last[state]?.let { list - bounds(it).bottom },
                    above = bounds(button).top - bounds(hasText("сборка", substring = true)).bottom,
                )
            }
            val said = seen.filterValues { it.under != null }
            // the hint stands in the time's room, which is a little more than a line's own
            val under = said.values.map { it.under!! }
            assertTrue("room is kept under the last line in some state: ${said.mapValues { it.value.under }}", under.max() - under.min() <= 2 * density)
            // the hint and the time are one place; the speeds are a line under it, the streams' line one more
            val places = seen.mapValues { Math.round(it.value.list) }
            assertEquals("$places", places.getValue("off"), places.getValue("off again"))
            assertEquals("room is kept for the speeds through a stop: $places", places.getValue("off"), places.getValue("stopping"))
            assertTrue("the speeds take no room: $places", places.getValue("connected") > places.getValue("off"))
            // a pixel apart: the arrows of the speeds come from another font, a little higher
            assertTrue("$places", abs(places.getValue("connecting") - places.getValue("connected, streams coming")) <= 1)
            assertTrue("the streams' line takes no room: $places", places.getValue("connected, streams coming") > places.getValue("connected"))
            for ((state, it) in said) {
                assertTrue("in «$state» the block is nearer the top: ${it.above} above the button, ${it.under} under the last line", it.above > it.under!!)
            }

            // a profile that cannot start says nothing there, not the time either: what is under it comes up, the button stays
            val place = middle(button)
            runBlocking { slot.saveVkHashesOnly("") }
            compose.waitUntil(5_000) { compose.onAllNodes(hint).fetchSemanticsNodes().isEmpty() }
            compose.waitForIdle()
            assertFalse(shown("00:00:00"))
            assertTrue("room is kept for a line that is not said: ${bounds(profiles).top} against ${places.getValue("off")}", bounds(profiles).top < places.getValue("off") - 20 * density)
            assertEquals("the button moved for a line that went", place, middle(button), 1f)
        }
    }

    /** What the screen shows at [dp] to the left of the button's middle. */
    private fun colourLeftOfTheButton(dp: Float): Int {
        val at = bounds(button)
        val shot = compose.onAllNodes(isRoot()).onFirst().captureToImage().asAndroidBitmap()
        return shot.getPixel(((at.left + at.right) / 2 - dp * density).toInt(), ((at.top + at.bottom) / 2).toInt())
    }

    /**
     * «Glow means everything is fine» (the operator, 2026-12-18): there is light around the C while connected and in no other
     * state — outside the ring of the list's button, and along the letter itself in «Одно подключение».
     */
    @Test
    fun theCGlowsOnlyWhileConnectedInBothLayouts() {
        // 8 dp outside the ring of 86 dp; 7 dp outside the letter, which is drawn 51 dp wide to that side
        for ((layout, away) in listOf(HomeLayout.List to 94f, HomeLayout.One to 58f)) {
            runBlocking { store.saveHomeLayout(layout) }
            ActivityScenario.launch(MainActivity::class.java).use {
                compose.waitUntil(10_000) { shown("Отключено") }
                val seen = throughAConnection { Color.red(colourLeftOfTheButton(away)) to Color.blue(colourLeftOfTheButton(away)) }
                fun apart(state: String) = seen.getValue("off").let { (r, b) -> abs(seen.getValue(state).first - r) + abs(seen.getValue(state).second - b) }
                for (state in listOf("connected, streams coming", "connected")) assertTrue("$layout: no glow in «$state»: $seen", apart(state) >= 20)
                for (state in listOf("connecting", "stopping", "off again")) assertTrue("$layout: a glow in «$state»: $seen", apart(state) <= 6)
            }
        }
    }

    /**
     * Before the store has said whether a tap connects, the time's place is empty: «00:00:00» is not drawn there for the
     * first frames each time «Главная» is opened.
     */
    @Test
    fun noTimeIsDrawnOnTheFirstFramesOfADisconnectedHome() {
        off()
        for (layout in listOf(HomeLayout.List, HomeLayout.One)) {
            runBlocking { store.saveHomeLayout(layout) }
            compose.mainClock.autoAdvance = false
            try {
                ActivityScenario.launch(MainActivity::class.java).use {
                    val seen = arrayListOf<String>()
                    var frames = 0
                    while (frames++ < 600 && !shown("Нажмите С, чтобы подключиться")) {
                        if (shown("Отключено")) seen += if (shown("00:00:00")) "time" else "empty"
                        Thread.sleep(2)
                        compose.mainClock.advanceTimeByFrame()
                    }
                    assertTrue("$layout: the hint never came", shown("Нажмите С, чтобы подключиться"))
                    assertFalse("$layout: the time was drawn first: $seen", "time" in seen)
                }
            } finally {
                compose.mainClock.autoAdvance = true
            }
        }
    }

    /**
     * A start that is given up before its run was on has no wait after it: Home still comes back to «Отключено», and is
     * not left on the «Остановка…» that bridges a run's end to its wait.
     */
    @Test
    fun aStartGivenUpComesBackToOff() {
        for (layout in listOf(HomeLayout.List, HomeLayout.One)) {
            runBlocking { store.saveHomeLayout(layout) }
            ActivityScenario.launch(MainActivity::class.java).use {
                compose.waitUntil(10_000) { shown("Отключено") }
                off()
                TunnelManager.starting.value = true
                compose.waitUntil(5_000) { shown("Подключение…") }
                TunnelManager.starting.value = false
                compose.waitUntil(5_000) { shown("Отключено") }
                compose.waitForIdle()
                assertTrue("$layout", shown("Отключено"))
            }
        }
    }

    /** The list's place, frame by frame with the clock held, from a [change] until it has stood still for a while. */
    private fun listThrough(change: () -> Unit): List<Float> {
        compose.waitForIdle()
        val seen = arrayListOf(bounds(profiles).top)
        compose.mainClock.autoAdvance = false
        try {
            change()
            var still = 0
            // what the screen reads comes on real threads: a moment of real time for it beside each frame of the clock
            while (seen.size < 400 && (still < 30 || seen.last() == seen.first())) {
                Thread.sleep(2)
                compose.mainClock.advanceTimeByFrame()
                val now = bounds(profiles).top
                still = if (now == seen.last()) still + 1 else 0
                seen += now
            }
        } finally {
            compose.mainClock.autoAdvance = true
        }
        return seen
    }

    /**
     * What is under a line that comes or goes glides to its place: with the clock held and the frames taken one by one,
     * the list moves over many of them, never back, and no frame takes it more than half the way.
     */
    @Test
    fun theListGlidesToItsPlaceWhenALineComesAndWhenItGoes() {
        runBlocking { store.saveHomeLayout(HomeLayout.List) }
        fun assertGlide(what: String, seen: List<Float>, down: Boolean) {
            val way = if (down) seen.last() - seen.first() else seen.first() - seen.last()
            val steps = seen.zipWithNext { a, b -> if (down) b - a else a - b }
            assertTrue("$what: the list did not move by a line: ${seen.first()} to ${seen.last()}", way > 20f)
            assertTrue("$what: it went back on its way: $steps", steps.all { it > -0.5f })
            assertTrue("$what: it jumped: $steps", steps.max() <= way / 2)
            assertTrue("$what: it took fewer than five frames: $steps", steps.count { it > 0.5f } >= 5)
        }
        ActivityScenario.launch(MainActivity::class.java).use {
            compose.waitUntil(10_000) { shown("Профили") }
            off()
            compose.waitUntil(5_000) { shown("Нажмите С, чтобы подключиться") }
            // a start: the time takes the hint's place, its stage and the streams' line come under it
            assertGlide("a line comes", listThrough { connecting() }, down = true)
            compose.waitUntil(5_000) { shown("Потоки: 3 / 10") }
            // the start is given up: both lines go
            assertGlide("a line goes", listThrough { off() }, down = false)
        }
    }

    /**
     * A stop reads «Остановка…» and then «Отключено», and nothing else: not «Отключено» for a frame before the wait after
     * the stop is seen (it is started by an effect, a frame late), and no third word for that wait. Every frame is read.
     */
    @Test
    fun aStopReadsTheStopAndThenOffWithNoWordBetween() {
        val words = listOf("Подключено", "Остановка…", "Отключено", "Ожидание")
        for (layout in listOf(HomeLayout.List, HomeLayout.One)) {
            runBlocking { store.saveHomeLayout(layout) }
            ActivityScenario.launch(MainActivity::class.java).use {
                compose.waitUntil(10_000) { shown("Отключено") }
                off(); connecting(); connectedWithStreamsComing()
                TunnelManager.activeWorkers.value = 10
                // the wait after a stop is the shell's, started when a run that was on is seen to end
                compose.waitUntil(5_000) { shown("Подключено") }
                compose.waitForIdle()
                val read = arrayListOf<String>()
                fun frames(count: Int) = repeat(count) {
                    // the wait is 300 ms of real time: the frames are given it
                    Thread.sleep(4)
                    compose.mainClock.advanceTimeByFrame()
                    val now = words.filter { shown(it) }.joinToString("+")
                    if (read.lastOrNull() != now) read += now
                }
                compose.mainClock.autoAdvance = false
                try {
                    TunnelManager.stopping.value = true
                    frames(12)
                    off()
                    frames(150)
                } finally {
                    compose.mainClock.autoAdvance = true
                }
                assertEquals("$layout", listOf("Подключено", "Остановка…", "Отключено"), listOf("Подключено") + read.dropWhile { it == "Подключено" })
            }
        }
    }
}

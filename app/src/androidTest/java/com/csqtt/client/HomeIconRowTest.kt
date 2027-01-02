package com.csqtt.client

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.SavedStateHandle
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.csqtt.client.ui.components.Header
import com.csqtt.client.ui.design.CsqTheme
import com.csqtt.client.ui.home.HomeActions
import com.csqtt.client.ui.home.HomeOne
import com.csqtt.client.ui.home.HomeStart
import com.csqtt.client.ui.home.HomeView
import com.csqtt.client.ui.share.HomeShareIcon
import com.csqtt.client.ui.shell.LocalNav
import com.csqtt.client.ui.shell.LocalOwners
import com.csqtt.client.ui.shell.LocalStore
import com.csqtt.client.ui.shell.NavModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.math.abs

/**
 * The icons of «Одно подключение» (the operator, 2027-01-01 and 2027-01-02): one row at the page's bottom right, sharing
 * at the edge, the choice of a connection beside it, a computer at the cable between the two while it is there. The page
 * alone, with no shell: its bottom is the bars' top.
 */
@RunWith(AndroidJUnit4::class)
class HomeIconRowTest {
    private enum class Sharing { Offered, NotKnown, NotOffered }

    private class Page(val width: Int, val height: Int, val font: Float)

    private companion object {
        const val STAGE = "stage"
        val SHARE = hasContentDescription("Раздать VPN")
        val SWITCH = hasContentDescription("Выбрать подключение")
        val PLUS = hasContentDescription("Добавить подключение")
        val PICK = SWITCH or PLUS
        val CABLE = hasContentDescription("Компьютер по кабелю")
        val C = hasContentDescription("Включить VPN") or hasContentDescription("Отключить VPN")
        val UPRIGHT = listOf(Page(412, 700, 1f), Page(360, 440, 1f), Page(360, 440, 2f))

        /** Where the card has room to spare, where it only just has, and where it has none, in small letters and in large. */
        val ROOMS = UPRIGHT + listOf(Page(360, 470, 1f), Page(360, 500, 1.3f), Page(412, 560, 2f), Page(412, 620, 1.5f), Page(360, 560, 1.15f), Page(360, 540, 1.3f), Page(360, 600, 2f))
    }

    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private var page by mutableStateOf(Page(412, 700, 1f))
    private var sharing by mutableStateOf(Sharing.Offered)
    private var state by mutableStateOf<ConnectionState>(ConnectionState.Idle)
    private var proxy by mutableStateOf(false)
    private var header by mutableStateOf(false)
    private var stage by mutableStateOf<StartStage?>(null)
    private var notices by mutableStateOf(emptyList<HomeNotice>())
    private var note by mutableStateOf<ProxyNote?>(null)
    private var moves by mutableStateOf(false)
    private var before: String? = null

    @Suppress("UNCHECKED_CAST")
    private val cable = ShareManager::class.java.getDeclaredField("cable").apply { isAccessible = true }.get(ShareManager) as MutableStateFlow<String?>

    @Before
    fun sharingIsPossible() = assumeTrue(ShareManager.supported)

    @After
    fun restore() = runBlocking {
        cable.value = null
        TunnelManager.traffic.value = null
        TunnelManager.targetWorkers.value = 0
        TunnelManager.activeWorkers.value = 0
        before?.let { SettingsStore(context).restoreBackupJson(it) }
        before = null
    }

    /** The phone with [count] connections, and what it had put back after the test. */
    private fun connections(count: Int) = runBlocking {
        val store = SettingsStore(context)
        if (before == null) before = store.exportBackupJson(serverSecrets = true)
        val profiles = (0 until count).joinToString { """{"index": $it, "peer": "192.0.2.${it + 1}", "profile_name": "Узел $it", "csqtt_link_mode": false}""" }
        store.restoreBackupJson("""{"format": "${StoreBackup.FORMAT}", "version": ${StoreBackup.VERSION}, "vps": [], "profiles": [$profiles], "settings": {"active_profile": 0}}""")
    }

    private fun show() {
        val store = SettingsStore(context)
        val owners = (context.applicationContext as CsqttApplication).owners
        val nav = NavModel(SavedStateHandle())
        val density = compose.density.density
        val start = HomeStart(blocker = null, linkMissing = false, loaded = true, tap = {}, accountSelected = true)
        val actions = HomeActions({}, {}, {}, {}, {}, {}, {}, {}, {}, {}, {}, { _, _ -> }, {})
        compose.setContent {
            val configuration = android.content.res.Configuration(LocalConfiguration.current).apply { screenWidthDp = page.width; screenHeightDp = page.height }
            CompositionLocalProvider(
                LocalStore provides store, LocalOwners provides owners, LocalNav provides nav,
                LocalConfiguration provides configuration, LocalDensity provides Density(density, page.font),
            ) {
                CsqTheme("light") {
                    Box(Modifier.testTag(STAGE).requiredSize(page.width.dp, page.height.dp)) {
                        // over the page, not above it: only what it says is asked
                        if (header) Header("2.6.1", Modifier.padding(horizontal = 16.dp)) { repeat(2) { Spacer(Modifier.size(48.dp)) } }
                        HomeOne(
                            HomeView(
                                state, connectionVisuals(state), stage = stage, notices = notices, actions = actions, moves = moves, loaded = true,
                                shareRoom = sharing != Sharing.NotOffered,
                                shareIcon = if (sharing == Sharing.Offered) { modifier -> HomeShareIcon(start, modifier) } else null,
                                proxy = proxy, proxyNote = note,
                            ),
                        )
                    }
                }
            }
        }
        // the choice is drawn once the store has said how many connections there are
        compose.waitUntil(10_000) { there(PICK) }
    }

    private fun there(what: SemanticsMatcher) = compose.onAllNodes(what).fetchSemanticsNodes().isNotEmpty()

    /** Of [what] on the page, in dp: how far from its right and its bottom edge it ends, and its left and its top. */
    private class Place(val fromRight: Float, val fromBottom: Float, val left: Float, val top: Float)

    private fun place(what: SemanticsMatcher): Place {
        compose.waitForIdle()
        val stage = compose.onNodeWithTag(STAGE).getUnclippedBoundsInRoot()
        val at = compose.onNode(what).getUnclippedBoundsInRoot()
        fun Dp.to(other: Dp) = (other - this).value
        return Place(at.right.to(stage.right), at.bottom.to(stage.bottom), stage.left.to(at.left), stage.top.to(at.top))
    }

    private fun stands(what: SemanticsMatcher, name: String, fromRight: Float) = place(what).let {
        val on = "$name on ${page.width}x${page.height} at ${page.font}"
        assertEquals("$on, from the edge", fromRight, it.fromRight, 1f)
        assertEquals("$on, over the bars", 28f, it.fromBottom, 1f)
        assertTrue("$on: past the left edge", it.left >= 0)
    }

    @Test
    fun theRowStandsAtTheBottomRightAndTheComputerMovesTheChoiceOnePlace() {
        show()
        for (one in UPRIGHT) {
            page = one
            stands(SHARE, "sharing", 16f)
            stands(PICK, "the choice", 64f)
            cable.value = "rndis0"
            compose.waitUntil(5_000) { there(CABLE) }
            stands(SHARE, "sharing beside a computer", 16f)
            stands(CABLE, "the computer", 64f)
            stands(PICK, "the choice beside a computer", 112f)
            // the ping's place, at the left of them all
            assertTrue(place(PICK).left >= 48)
            cable.value = null
            compose.waitUntil(5_000) { !there(CABLE) }
            stands(PICK, "the choice, the computer gone", 64f)
        }
    }

    @Test
    fun sharingsPlaceIsKeptUntilItIsKnownAndGivenUpWhereItIsNotOffered() {
        sharing = Sharing.NotKnown
        show()
        stands(PICK, "the choice before it is known", 64f)
        sharing = Sharing.Offered
        stands(PICK, "the choice beside sharing", 64f)
        sharing = Sharing.NotOffered
        stands(PICK, "the choice alone", 16f)
    }

    /** One connection: nothing to choose from, so the same place has «+»; with a second one it is the switch again. */
    @Test
    fun withOneConnectionThePlusStandsInTheSwitchsPlace() {
        connections(1)
        show()
        compose.waitUntil(5_000) { there(PLUS) }
        stands(PLUS, "«+»", 64f)
        assertTrue("both forms at once", !there(SWITCH))
        connections(2)
        compose.waitUntil(5_000) { there(SWITCH) }
        stands(SWITCH, "the switch", 64f)
        assertTrue("both forms at once", !there(PLUS))
    }

    /** What a connection may say: a stage of its start, a proxy's line in the speeds' place, and the [notices] that stand before it and through it. */
    private class Says(val stage: StartStage? = null, val notices: List<HomeNotice> = emptyList(), val note: ProxyNote? = null)

    @Test
    fun aConnectionDoesNotMoveTheCAndTheCStaysOverTheRow() {
        show()
        // all a connection says: the speeds, and a count of streams that is news
        val speeds = TrafficSnapshot(downBytesPerSecond = 1_258_000, upBytesPerSecond = 245_000, totalDown = 80_000_000, totalUp = 10_200_000, hasSpeed = true)
        TunnelManager.targetWorkers.value = 10
        TunnelManager.activeWorkers.value = 3
        val outcome = HomeNotice.Outcome("Подписка обновлена", bad = false, warn = false)
        val said = listOf(Says(), Says(stage = StartStage.Server), Says(notices = listOf(HomeNotice.NotificationsOff)), Says(notices = listOf(HomeNotice.NotificationsOff, outcome)))
        val proxySaid = said + Says(note = ProxyNote.Waits) + Says(note = ProxyNote.NewPort(65_535))
        for (one in ROOMS) for (violet in listOf(false, true)) for ((case, says) in (if (violet) proxySaid else said).withIndex()) {
            page = one
            proxy = violet
            // a proxy run has nothing to share
            sharing = if (violet) Sharing.NotOffered else Sharing.Offered
            notices = says.notices
            stage = null
            note = null
            TunnelManager.traffic.value = null
            val c = if (violet) hasContentDescription("Включить прокси") or hasContentDescription("Отключить прокси") else C
            state = ConnectionState.Idle
            val rest = place(c)
            for (next in listOf(ConnectionState.Connecting, ConnectionState.Connected(3))) {
                state = next
                val up = next is ConnectionState.Connected
                stage = says.stage.takeUnless { up }
                note = says.note.takeIf { up }
                TunnelManager.traffic.value = speeds.takeIf { up || says.stage == null }
                compose.waitForIdle()
                assertTrue("the count of streams is not said: the test proves less", compose.onAllNodes(hasText("Потоки", substring = true)).fetchSemanticsNodes().isNotEmpty())
                val now = place(c).top
                assertTrue("the C moved from ${rest.top} to $now at ${one.width}x${one.height}, ${one.font}, proxy $violet, case $case: $next", abs(now - rest.top) < 1f)
            }
            assertTrue("the C reaches into the row", rest.fromBottom >= 84)
        }
    }

    /** A note that goes takes the card to its new place with its own motion, and one that comes does: never in one frame. */
    @Test
    fun theCardGlidesWhenANoteComesOrGoes() {
        page = Page(360, 440, 1f)
        show()
        moves = true
        compose.waitForIdle()
        val alone = place(C).top
        for (there in listOf(true, false)) {
            val from = place(C).top
            compose.mainClock.autoAdvance = false
            notices = if (there) listOf(HomeNotice.NotificationsOff) else emptyList()
            val tops = mutableListOf(from)
            repeat(30) { compose.mainClock.advanceTimeByFrame(); tops += place(C).top }
            compose.mainClock.autoAdvance = true
            val to = place(C).top
            assertTrue("the note moved nothing: the test proves less ($from, $to)", abs(to - from) > 4f)
            val step = tops.zipWithNext { a, b -> abs(b - a) }.max()
            assertTrue("the C jumped by $step of ${abs(to - from)}: $tops", step < abs(to - from) * 0.6f)
            if (!there) assertEquals("the C is not back in its place", alone, to, 1f)
        }
    }

    /**
     * A wait for the calls is no part of a connection, as a captcha is none: no room is kept for its lines and its button, the card
     * goes up as far as it must, its button stands over the row, and it comes back. Where there is room the C stays.
     */
    @Test
    fun aWaitForTheCallsTakesTheCUpOnlyWhereItMustAndBack() {
        show()
        TunnelManager.targetWorkers.value = 10
        val waits = listOf(
            CallsWait(CallsWait.Whom.Vk, CallsWait.Way.SignIn) to "Войти в VK", CallsWait(CallsWait.Whom.Vk, CallsWait.Way.ToAuto) to "Включить «Авто»",
            CallsWait(CallsWait.Whom.Dion, CallsWait.Way.ToVk) to "Выбрать VK", CallsWait(CallsWait.Whom.Server) to null,
        )
        val captcha = ConnectionState.CaptchaNeeded to listOf<HomeNotice>(HomeNotice.Captcha)
        for (one in ROOMS + Page(412, 560, 1f)) {
            page = one
            state = ConnectionState.Idle
            notices = emptyList()
            val rest = place(C)
            val on = "${one.width}x${one.height} at ${one.font}"
            state = captcha.first
            notices = captcha.second
            // the C is named for what a tap on it does, and there it opens the captcha
            val asked = place(hasContentDescription(context.getString(R.string.home_captcha_solve))).top
            assertTrue("a captcha cuts the C at the top, $on: $asked", asked >= 0)
            for ((wait, button) in waits) {
                state = ConnectionState.WaitingForCalls(wait)
                notices = listOf(HomeNotice.CallsWaits(wait, wait.way))
                val now = place(C)
                if (one.height == 700) assertEquals("the C moved though there is room, $on, $wait", rest.top, now.top, 1f)
                assertTrue("the C is cut at the top, $on, $wait: ${now.top}", now.top >= 0)
                // it stays through the tries: what a try does in the core moves nothing
                for (at in TunnelStartupStage.entries + null) for (streams in listOf(0, 1)) {
                    stage = startStage(state, at, tunconf = false)
                    TunnelManager.activeWorkers.value = streams
                    assertEquals("a try moved the C, $on, $wait, $at, $streams", now.top, place(C).top, 0.5f)
                }
                stage = null
                TunnelManager.activeWorkers.value = 0
                // on the lowest page the card scrolls, and its button comes up over the row
                if (button != null) {
                    compose.onNode(hasText(button)).performScrollTo()
                    val at = place(hasText(button)).fromBottom
                    assertTrue("the button reaches into the row, $on, $wait: $at", at >= 84)
                    compose.onNode(hasScrollAction()).performSemanticsAction(SemanticsActions.ScrollBy) { it(0f, -10_000f) }
                }
                notices = emptyList()
                state = ConnectionState.Idle
                assertEquals("the C is not back at rest, $on, $wait", rest.top, place(C).top, 1f)
                state = ConnectionState.Connected(3)
                assertEquals("the C moved at the connection after it, $on, $wait", rest.top, place(C).top, 1f)
            }
        }
    }

    /** In large letters what would take a second line is left out, the build's name and the total; where they fit, and in normal ones, both stay. */
    @Test
    fun largeLettersLeaveOutTheBuildAndTheTotalWhereTheyDoNotFit() {
        TunnelManager.traffic.value = TrafficSnapshot(downBytesPerSecond = 1_258_000, upBytesPerSecond = 245_000, totalDown = 80_000_000, totalUp = 10_200_000, hasSpeed = true)
        state = ConnectionState.Connected(3)
        header = true
        show()
        fun said(words: String) = there(hasText(words, substring = true))
        for ((one, all) in listOf(Page(360, 640, 1f) to true, Page(320, 640, 1f) to true, Page(412, 700, 1.15f) to true, Page(360, 640, 2f) to false)) {
            page = one
            compose.waitForIdle()
            val on = "on ${one.width}x${one.height} at ${one.font}"
            assertTrue("the speeds $on", said("↓ 1.2 МБ/с ↑ 239 КБ/с"))
            assertEquals("the total $on", all, said("всего"))
            assertEquals("the build $on", all, said("сборка SanityProtocol"))
        }
    }

    @Test
    fun onItsSideNothingStandsAtTheBottom() {
        page = Page(720, 300, 1f)
        show()
        val share = place(SHARE)
        val pick = place(PICK)
        assertTrue("sharing is not at the top: ${share.top}", share.top < 10)
        assertTrue("the choice is not in the card's corner: ${pick.top}", pick.top in 10f..40f)
        assertTrue("sharing is not beside the card", pick.fromRight > share.fromRight + 44)
    }
}

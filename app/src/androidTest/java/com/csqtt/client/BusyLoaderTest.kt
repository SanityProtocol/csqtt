package com.csqtt.client

import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onLast
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.csqtt.client.ui.components.LOADER_TAG
import com.csqtt.client.ui.components.LOADER_TURN_MS
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.BeforeClass
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The loader that did not turn (card p3-vk-phone-account; the operator, 2026-12-01, of the build of 6a7d89d: «Not sure
 * if that circle is supposed to be animated, but now it is not circling»). Three buttons put the loader in their
 * icon's place while they worked and left it standing: «Проверяем…» in «Хеши звонков VK», a subscription's refresh in
 * «Профили», «Обновляем…» in «Пул звонков VK». A busy button now draws the one loader that turns (Btn and IconBtn's
 * `busy`): each of the three is looked at while it works.
 *
 * A test's clock stops an animation that never ends while it advances by itself, so each case stops the clock before
 * its button becomes busy and moves it by hand.
 */
@RunWith(AndroidJUnit4::class)
class BusyLoaderTest {
    companion object {
        @JvmStatic
        @BeforeClass
        fun noSystemPromptsOverTheApp() = ShellTestKit.noSystemPromptsOverTheApp()

        private const val SLOT = 27
        private const val HASH = "BusyLoaderCheck_01234"
        private const val URL = "https://sub.example.net/c/busy-loader"
    }

    @get:Rule
    val compose = createEmptyComposeRule()

    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val store by lazy { SettingsStore(context) }
    private val slot by lazy { SettingsStore(context, ProfileScope.Fixed(SLOT)) }
    private val realValidator = VkHashCheck.validator
    private val release = CompletableDeferred<Unit>()
    private val subscriptionLock = SubscriptionSync.lockFor(URL)
    private var layoutBefore: HomeLayout? = null
    private var vps = -1

    @After
    fun restore(): Unit = runBlocking {
        compose.mainClock.autoAdvance = true
        release.complete(Unit)
        VkHashCheck.validator = realValidator
        VkPoolHandOver.refreshing.value = false
        if (subscriptionLock.isLocked) subscriptionLock.unlock()
        store.pickConnection(0)
        store.clearSubscription(URL)
        store.deleteProfile(SLOT)
        if (vps >= 0) store.deleteVps(vps, withProfiles = false)
        layoutBefore?.let { store.saveHomeLayout(it) }
    }

    private fun shown(text: String): Boolean = compose.onAllNodes(hasText(text, substring = true)).fetchSemanticsNodes().isNotEmpty()
    private fun described(text: String): Boolean = compose.onAllNodes(hasContentDescription(text)).fetchSemanticsNodes().isNotEmpty()
    private fun loaders() = compose.onAllNodes(hasTestTag(LOADER_TAG), useUnmergedTree = true)

    /** The clock stands from here: frames come only when the test asks for them. */
    private fun stopTheClock() {
        compose.waitForIdle()
        compose.mainClock.autoAdvance = false
    }

    /** Frames by hand until [seen], for what a store or a flow brings to the screen. */
    private fun framesUntil(what: String, seen: () -> Boolean) {
        repeat(200) {
            if (seen()) return
            compose.mainClock.advanceTimeByFrame()
            Thread.sleep(25)
        }
        assertTrue(what, seen())
    }

    /**
     * The one loader on screen turns: with the clock standing its picture stays, and a sixth of a turn later it is
     * another. Looked at a second after the button became busy: a tap's ripple is Android's own, drawn in real time
     * whatever the test's clock does, and is over by then.
     */
    private fun assertTheLoaderTurns(where: String) {
        framesUntil("$where: no loader") { loaders().fetchSemanticsNodes().size == 1 }
        Thread.sleep(1_000)
        compose.mainClock.advanceTimeByFrame()
        val first = loaders().onLast().captureToImage().asAndroidBitmap()
        val standing = loaders().onLast().captureToImage().asAndroidBitmap()
        compose.mainClock.advanceTimeBy(LOADER_TURN_MS / 6L)
        val later = loaders().onLast().captureToImage().asAndroidBitmap()
        assertTrue("$where: the picture changes while the clock stands", first.sameAs(standing))
        assertFalse("$where: the loader stands still", first.sameAs(later))
    }

    private fun openTunnel(wait: String) {
        compose.waitUntil(10_000) { shown("Туннель") }
        compose.onNodeWithText("Туннель").performClick()
        compose.waitUntil(10_000) { shown(wait) }
    }

    @Test
    fun theHashCheckButtonTurnsItsLoaderWhileItChecks() {
        // the checker answers only when the test lets it
        VkHashCheck.validator = { _, hashes, _, _ ->
            release.await()
            hashes.associateWith { VkHashValidationStatus.Valid }
        }
        runBlocking {
            store.clearProfile(SLOT)
            store.pickConnection(SLOT)
            store.saveCsqttLinkMode(false)
            store.saveVkHashesOnly(HASH)
        }
        ActivityScenario.launch(MainActivity::class.java).use {
            openTunnel("Хеши звонков VK · 1 из 6")
            compose.onNodeWithText("Хеши звонков VK · 1 из 6").performClick()
            compose.waitUntil(5_000) { shown("Проверить актив") }
            assertTrue("nothing is busy yet", loaders().fetchSemanticsNodes().isEmpty())
            compose.onNodeWithText("Проверить актив").performScrollTo()
            stopTheClock()
            compose.onNodeWithText("Проверить актив").performClick()
            framesUntil("the check runs") { VkHashCheck.state.value == VkHashCheck.State.Running(SLOT) && shown("Проверяем…") }
            assertTheLoaderTurns("«Проверяем…»")
            // the check over, the button has its own icon again
            release.complete(Unit)
            compose.mainClock.autoAdvance = true
            compose.waitUntil(10_000) { VkHashCheck.state.value is VkHashCheck.State.Done && loaders().fetchSemanticsNodes().isEmpty() }
        }
    }

    @Test
    fun thePoolsRefreshButtonTurnsItsLoaderWhileThePoolIsFilled() {
        runBlocking {
            store.clearProfile(SLOT)
            store.saveProfileConnectionSettings(SLOT, peer = "203.0.113.27", serverPeerPort = 46000, connectionPassword = "pw-twenty-seven", workersPerHash = 20)
            store.pickConnection(SLOT)
            vps = ShellTestKit.aServerFor(store, SLOT, "203.0.113.27", mainPassword = "pw-twenty-seven")
            slot.saveVkAccess(VkAccess.Api)
            slot.activePoolPanel(SLOT)!!.profile.also { store.saveVkPool(it, listOf("p".repeat(20), "q".repeat(20))) }
        }
        ActivityScenario.launch(MainActivity::class.java).use {
            openTunnel("Пул звонков · 2")
            compose.onNodeWithText("Пул звонков · 2").performScrollTo().performClick()
            compose.waitUntil(5_000) { shown("Пул звонков VK") && shown("Обновить") }
            assertTrue("nothing is busy yet", loaders().fetchSemanticsNodes().isEmpty())
            stopTheClock()
            // a refresh under way, as VkPoolHandOver.refresh holds it while it makes the calls
            VkPoolHandOver.refreshing.value = true
            framesUntil("the refresh is under way") { shown("Обновляем…") }
            assertTheLoaderTurns("«Обновляем…»")
            VkPoolHandOver.refreshing.value = false
            compose.mainClock.autoAdvance = true
            compose.waitUntil(5_000) { shown("Обновить") && loaders().fetchSemanticsNodes().isEmpty() }
        }
    }

    @Test
    fun aSubscriptionsRefreshIconTurnsItsLoaderWhileItRefreshes() {
        runBlocking {
            layoutBefore = store.homeLayout.first()
            store.saveHomeLayout(HomeLayout.List)
            val free = (12..31).filter { it != SLOT && it !in store.occupiedProfiles.first() }.take(2)
            store.applySubscriptionImport(
                free.mapIndexed { n, profile ->
                    val link = "csqtt://connect?v=2&host=busy$n.example.net&peer=46000&password=pw&hashes=${"E".repeat(20)}"
                    SubscriptionProfileWrite(profile, link, 20, "узел-$n", "Подписка", URL, "uuid-busy-$n")
                },
            )
            store.recordSubscriptionImport(URL, "Подписка", allowHttp = true)
            store.pickConnection(free[0])
        }
        ActivityScenario.launch(MainActivity::class.java).use {
            compose.waitUntil(10_000) { shown("Все профили и подписки") }
            compose.onAllNodes(hasText("Все профили и подписки", substring = true)).onLast().performScrollTo().performClick()
            compose.waitUntil(5_000) { described("Обновить подписку") }
            assertTrue("nothing is busy yet", loaders().fetchSemanticsNodes().isEmpty())
            compose.onAllNodes(hasContentDescription("Обновить подписку")).onLast().performScrollTo()
            stopTheClock()
            // the refresh waits for the subscription's lock, which the test holds: it is under way and does not end
            runBlocking { subscriptionLock.lock() }
            compose.onAllNodes(hasContentDescription("Обновить подписку")).onLast().performClick()
            framesUntil("the refresh is under way") { described("Обновляется…") }
            assertTheLoaderTurns("«Обновляется…»")
            // let go, the refresh ends (the bench is offline: it fails at once), and the icon is the refresh's again
            subscriptionLock.unlock()
            compose.mainClock.autoAdvance = true
            compose.waitUntil(60_000) { described("Обновить подписку") && loaders().fetchSemanticsNodes().isEmpty() }
        }
    }
}

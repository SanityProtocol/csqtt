package com.csqtt.client

import android.content.ComponentName
import android.service.quicksettings.TileService
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleCallback
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.BeforeClass
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Card p3-samsung-tile: a tap on the curtain's tile reaches the app, and the app's own log says that Android asked the tile
 * and what the tap did. The phone has not given the VPN consent here, so the tap opens the app. One UI's own handling of
 * a tile, the cause of the Samsung reports, is on no emulator: TileManifestTest holds the manifest.
 */
@RunWith(AndroidJUnit4::class)
class TileTapTest {
    companion object {
        @JvmStatic
        @BeforeClass
        fun noSystemPromptsOverTheApp() = ShellTestKit.noSystemPromptsOverTheApp()
    }

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val tile = ComponentName(context, QuickToggleTileService::class.java).flattenToString()

    @Before
    fun theTileIsInTheCurtain() {
        ShellTestKit.shell("appops set ${context.packageName} ACTIVATE_VPN default")
        ShellTestKit.shell("cmd statusbar add-tile $tile")
    }

    @After
    fun theCurtainAsItWas() {
        ShellTestKit.shell("cmd statusbar remove-tile $tile")
        ShellTestKit.shell("cmd statusbar collapse")
        instrumentation.runOnMainSync {
            ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED).forEach { it.finish() }
        }
    }

    /** The log's lines written since [sinceMs] (a line said again is folded and carries the new time), once [enough]. */
    private fun linesSince(sinceMs: Long, enough: (List<LogEntry>) -> Boolean): List<LogEntry> {
        val deadline = System.currentTimeMillis() + 10_000
        while (true) {
            val lines = LogBook.app.snapshot().filter { it.timeMs >= sinceMs }
            if (enough(lines) || System.currentTimeMillis() > deadline) return lines
            Thread.sleep(100)
        }
    }

    @Test
    fun aTapReachesTheAppAndTheLogSaysWhatItDid() {
        val state = TunnelManager.currentConnectionState()
        assertEquals("no run before the tap", QuickTap.START, quickTapFor(state, TunnelManager.stopping.value))
        val shownAs = "[ПЛИТКА] Показана: ${tileWord(tileStateFor(state))} · ${state.label}"
        // the curtain shows the tile before it is tapped, as on a phone: the app asks, the tile is given the app's state —
        // a state the curtain would not take a tap in (unavailable) fails the tap below
        // the curtain adds the tile on its own thread, and a request before that finds no tile: asked again until shown
        val askedAt = System.currentTimeMillis()
        var lastAsk = 0L
        val shown = linesSince(askedAt) { lines ->
            lines.any { it.key == "tile_state" }.also { done ->
                if (!done && System.currentTimeMillis() - lastAsk >= 500) {
                    lastAsk = System.currentTimeMillis()
                    TileService.requestListeningState(context, ComponentName(context, QuickToggleTileService::class.java))
                }
            }
        }
        assertTrue(shown.joinToString("\n") { "${it.key}: ${it.message}" }, shown.any { it.key == "tile_state" && it.message == shownAs })
        Thread.sleep(1_000) // the curtain takes the state on its own thread
        val opened = CountDownLatch(1)
        val callback = ActivityLifecycleCallback { activity, stage ->
            if (activity is MainActivity && stage == Stage.RESUMED) opened.countDown()
        }
        instrumentation.runOnMainSync { ActivityLifecycleMonitorRegistry.getInstance().addLifecycleCallback(callback) }
        try {
            val since = System.currentTimeMillis()
            ShellTestKit.shell("cmd statusbar click-tile $tile")
            assertTrue("the tap opened the app for the VPN consent", opened.await(15, TimeUnit.SECONDS))
            val lines = linesSince(since) { lines -> lines.any { it.key == "tile_tap" } && lines.any { it.key == "tile_state" } }
            val said = lines.joinToString("\n") { "${it.key}: ${it.message}" }
            assertTrue(said, lines.any { it.key == "tile_tap" && it.message == "[ПЛИТКА] Нажатие: нет разрешения на VPN — открыто приложение" })
            // Android asked the tile at the tap: the curtain was given what the app is in
            assertTrue(said, lines.any { it.key == "tile_state" && it.message == shownAs })
            assertTrue(said, lines.none { it.isError })
        } finally {
            instrumentation.runOnMainSync { ActivityLifecycleMonitorRegistry.getInstance().removeLifecycleCallback(callback) }
        }
    }
}

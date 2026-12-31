package com.csqtt.client

import android.app.Notification
import android.app.NotificationManager
import android.content.Intent
import android.os.SystemClock
import androidx.core.content.ContextCompat
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.BeforeClass
import org.junit.Test
import org.junit.runner.RunWith

/**
 * «Остановить раздачу» in the VPN's own notification (card p3-share-small; the operator, 2026-12-25: «the button didn't disappear
 * immediately after i pressed it»): it goes with the tap and comes back with the next sharing, while the notification's status
 * loop runs as in a tunnel that is on. The service is the real one; it waits for a network, so the phone must have none. The
 * sharing's state is set by hand.
 */
@RunWith(AndroidJUnit4::class)
class ShareNoticeButtonTest {
    companion object {
        @JvmStatic
        @BeforeClass
        fun noSystemPromptsOverTheApp() = ShellTestKit.noSystemPromptsOverTheApp()

        private const val BUTTON = "Остановить раздачу"
        private const val AT_ONCE_MS = 1_000L
    }

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext
    private val store by lazy { SettingsStore(context) }
    private var profile = -1

    private fun notice(): Notification? = context.getSystemService(NotificationManager::class.java).activeNotifications
        .firstOrNull { it.id == CsqttConstants.Notifications.TUNNEL_NOTIFICATION_ID }?.notification
    private fun button(): Notification.Action? = notice()?.actions?.firstOrNull { it.title.toString() == BUTTON }

    private fun within(ms: Long, what: () -> Boolean): Boolean {
        val until = SystemClock.elapsedRealtime() + ms
        while (!what()) {
            if (SystemClock.elapsedRealtime() > until) return false
            Thread.sleep(50)
        }
        return true
    }

    @Before
    fun aTunnelWithNoNetwork() {
        assumeTrue(ShareManager.supported)
        profile = runBlocking { store.importLink("csqtt://connect?v=2&host=192.0.2.7&peer=46000&password=pw&hashes=${"E".repeat(20)}", target = null, name = "Хельсинки")!!.first }
    }

    @After
    fun restore() {
        if (!ShareManager.supported) return
        ShareScreensUiTest.show(ShareState.Off())
        context.startService(Intent(context, TunnelService::class.java).setAction("STOP"))
        within(10_000) { notice() == null }
        ShellTestKit.tunnelOff()
        runBlocking { store.deleteProfile(profile) }
    }

    @Test
    fun theButtonGoesWithItsTapAndComesWithTheNextSharing() {
        ActivityScenario.launch(MainActivity::class.java).use {
            ContextCompat.startForegroundService(
                context, Intent(context, TunnelService::class.java).setAction("START").putExtra(CsqttConstants.General.EXTRA_RUN_PROFILE, profile),
            )
            // past the service's own word of the wait, which posts for itself
            assertTrue("the service does not wait for a network: has the phone one?", within(20_000) { TunnelManager.awaitingNetwork.value && notice() != null })
            instrumentation.runOnMainSync {
                TunnelManager.running.value = true
                val service = TunnelService::class.java.getDeclaredField("instance").apply { isAccessible = true }.get(null)
                TunnelService::class.java.getDeclaredMethod("startStatsUpdater").apply { isAccessible = true }.invoke(service)
            }
            for (round in 1..2) {
                ShareScreensUiTest.show(ShareState.On(1, "CSQTT", "12345678"))
                val asked = SystemClock.elapsedRealtime()
                assertTrue("round $round: the button never came", within(15_000) { button() != null })
                val came = SystemClock.elapsedRealtime() - asked
                checkNotNull(button()).actionIntent.send()
                ShareScreensUiTest.show(ShareState.Stopping)
                val tapped = SystemClock.elapsedRealtime()
                val gone = within(15_000) { button() == null }
                val went = SystemClock.elapsedRealtime() - tapped
                android.util.Log.i("ShareNoticeButtonTest", "round $round: came after $came ms, went after $went ms")
                assertTrue("round $round: the button went $went ms after its tap", gone && went <= AT_ONCE_MS)
                assertTrue("round $round: the button came $came ms after the sharing", came <= AT_ONCE_MS)
                assertFalse("the notification went with its button", notice() == null)
            }
        }
    }
}

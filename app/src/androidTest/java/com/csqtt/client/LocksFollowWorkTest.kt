package com.csqtt.client

import android.os.ParcelFileDescriptor
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * P3 §1.9: what Android itself holds for the app (`dumpsys power`, `dumpsys wifi`) follows the lock policy. A tunnel
 * behind a dark screen holds no wake lock and no Wi-Fi lock, whatever it carries; a start and a repair hold both, for two
 * minutes at most; a lit screen holds the radio alone, a deploy the CPU alone. The 2.5 app held four locks for the whole
 * connection, which is what the phone's battery service reported; until card p3-battery-locks a transfer held both.
 */
@RunWith(AndroidJUnit4::class)
class LocksFollowWorkTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val locks = TunnelLocks(instrumentation.targetContext)
    private val policy = TunnelLockPolicy()

    private fun dumpsys(service: String): String =
        ParcelFileDescriptor.AutoCloseInputStream(instrumentation.uiAutomation.executeShellCommand("dumpsys $service"))
            .use { it.readBytes().decodeToString() }

    /** The locks held now: the lines under «Wake Locks: size=N» (the dump's log of past ones names the tag for good). */
    private fun cpuHeld() = dumpsys("power").lineSequence()
        .dropWhile { !it.startsWith("Wake Locks: size=") }.drop(1)
        .takeWhile { it.isNotBlank() }
        .any { TunnelLocks.CPU_TAG in it }

    /** `dumpsys wifi` lists the locks it holds for apps, each by its tag. */
    private fun wifiHeld() = dumpsys("wifi").lineSequence()
        .any { TunnelLocks.WIFI_TAG in it && "WifiLock{" in it }

    private fun at(seconds: Long, screenOn: Boolean = false, work: Boolean = false, deploying: Boolean = false) =
        locks.hold(policy.decide(seconds * 1_000L, run = true, screenOn = screenOn, work = work, deploying = deploying))

    @After
    fun letGo() = locks.release()

    @Test
    fun aTunnelHoldsNothingAndAStartOrARepairHoldsBoth() {
        // connected, screen off: Android holds nothing of ours
        at(0)
        assertFalse("a wake lock for a tunnel that is not at work", cpuHeld())
        assertFalse("a Wi-Fi lock for a tunnel that is not at work", wifiHeld())
        assertFalse(locks.holdsCpu || locks.holdsWifi)

        // the screen: the radio alone
        at(2, screenOn = true)
        assertFalse("a wake lock for a lit screen", cpuHeld())
        assertTrue("no Wi-Fi lock under a lit screen", wifiHeld())
        at(4)
        assertFalse(wifiHeld())

        // a repair that does not end: both, for two minutes
        at(6, work = true)
        assertTrue("no wake lock for a repair", cpuHeld())
        assertTrue("no Wi-Fi lock for a repair", wifiHeld())
        at(6 + 118, work = true)
        assertTrue(cpuHeld() && wifiHeld())
        at(6 + 120, work = true)
        assertFalse("the wake lock outlived the repair's two minutes", cpuHeld())
        assertFalse("the Wi-Fi lock outlived the repair's two minutes", wifiHeld())

        // connected, a new repair that is done in two seconds, then a deploy (the CPU alone), then nothing again
        at(130)
        at(132, work = true)
        assertTrue(cpuHeld() && wifiHeld())
        at(134)
        assertFalse(cpuHeld() || wifiHeld())
        at(136, deploying = true)
        assertTrue(cpuHeld())
        assertFalse(wifiHeld())
        locks.release()
        assertFalse(cpuHeld() || wifiHeld())
    }
}

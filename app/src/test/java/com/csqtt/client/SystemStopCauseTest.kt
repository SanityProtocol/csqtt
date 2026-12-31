package com.csqtt.client

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * B5f (rule 10): a run Android ended and never restarted says why on the next open — a kill, a reboot (the boot count),
 * an update (the install time) or the user's own «Остановить» (Android's exit reason) — and nothing is said while a run
 * or a start is on, after a stop, or over a cause already shown.
 */
class SystemStopCauseTest {
    private fun cause(
        wasRunning: Boolean = true,
        savedBoot: Int? = 7,
        bootNow: Int? = 7,
        savedUpdate: Long? = 1_000L,
        updateNow: Long? = 1_000L,
        userStopped: Boolean = false,
        runOn: Boolean = false,
        failure: String? = null,
        stopIsSure: Boolean = false,
    ) = StopCause.systemStop(wasRunning, savedBoot, bootNow, savedUpdate, updateNow, userStopped, runOn, failure, stopIsSure)

    @Test
    fun aKillTheSystemNeverRestartedIsNamed() {
        assertEquals(StopCause.SYSTEM_KILLED, cause())
        // no boot count where Android gives none: a kill
        assertEquals(StopCause.SYSTEM_KILLED, cause(savedBoot = null, bootNow = null))
    }

    @Test
    fun aRebootAnUpdateAndTheUsersOwnStopAreToldFromAKill() {
        assertEquals(StopCause.REBOOTED, cause(bootNow = 8))
        assertEquals(StopCause.UPDATED, cause(updateNow = 2_000L))
        // the flag set by a build before this one: the update that brought this build stopped it (review F1)
        assertEquals(StopCause.UPDATED, cause(savedUpdate = null))
        // a force-stop: Android's «Остановить», or a maker's battery cleaner recorded the same way (review F2, verify N2)
        assertEquals(StopCause.STOPPED_OUTSIDE, cause(userStopped = true))
        // before Android 14 an update's kill is recorded as «user requested» too: the update is read first (verify)
        assertEquals(StopCause.UPDATED, cause(updateNow = 2_000L, userStopped = true))
        // from Android 14 on an update's kill has a reason of its own: the user stopped it, and an APK installed later does not begin it
        assertEquals(StopCause.STOPPED_OUTSIDE, cause(updateNow = 2_000L, userStopped = true, stopIsSure = true))
    }

    /** «Подключаться после перезагрузки» begins the run again on [StopCause.REBOOTED] alone: the tunnel was on as the phone went down. */
    @Test
    fun aRunThatWasOffBeforeTheRestartIsNoRestartsWork() {
        // ended by the restart, then an APK installed by hand: the switch decides, as after the restart alone
        assertEquals(StopCause.REBOOTED, cause(bootNow = 8, updateNow = 2_000L))
        // stopped by the user in Android's own list, then the restart
        assertEquals(StopCause.STOPPED_OUTSIDE, cause(bootNow = 8, userStopped = true))
        // ended with a cause, or an earlier restart told already
        assertNull(cause(bootNow = 8, failure = StopCause.SYSTEM_KILLED))
        assertNull(cause(bootNow = 9, failure = StopCause.REBOOTED))
    }

    @Test
    fun aRestartIsAnsweredOnceHoweverManyThereWere() {
        // the user's tap came before Android said «booted»
        assertNull(cause(bootNow = 8, runOn = true))
        // the phone restarted twice before it was unlocked
        assertEquals(StopCause.REBOOTED, cause(bootNow = 9))
    }

    @Test
    fun nothingToSayOtherwise() {
        // the user's stop in the app cleared the flag
        assertNull(cause(wasRunning = false, bootNow = 8))
        // a run, or the sticky restart's start, is on
        assertNull(cause(runOn = true))
        // a cause is shown already (B5h1's stored one, or a failed restore's)
        assertNull(cause(failure = "Не удалось создать звонки VK"))
    }
}

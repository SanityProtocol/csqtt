package com.csqtt.client

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WorkerRecoveryPolicyTest {
    @Test
    fun startupZeroDoesNotArmRecovery() {
        val policy = WorkerRecoveryPolicy()
        assertNull(policy.armAtZero())
        assertFalse(policy.shouldRecover(0, 9))
    }

    @Test
    fun zeroAfterHealthyCohortArmsOneRecovery() {
        val policy = WorkerRecoveryPolicy()
        policy.observe(27)
        assertEquals(27, policy.armAtZero())
        assertEquals(27, policy.armAtZero())
        assertTrue(policy.shouldRecover(0, 27))
    }

    @Test
    fun partialRecoveryDoesNotHideFullOutage() {
        val policy = WorkerRecoveryPolicy()
        policy.observe(27)
        val target = policy.armAtZero()!!
        policy.observe(6)
        assertTrue(policy.shouldRecover(6, target))
    }

    @Test
    fun completeRecoveryDisarmsRestart() {
        val policy = WorkerRecoveryPolicy()
        policy.observe(27)
        val target = policy.armAtZero()!!
        assertTrue(policy.observe(27))
        assertFalse(policy.shouldRecover(27, target))
    }

    @Test
    fun resetRequiresAHealthyCohortAgain() {
        val policy = WorkerRecoveryPolicy()
        policy.observe(54)
        assertEquals(54, policy.armAtZero())
        policy.reset()
        assertNull(policy.armAtZero())
    }

    @Test
    fun aRunOfFewerThanTenArmsOnceAllOfItWasUp() {
        // P3 B3: the slider's first stop is five (and a server may allow as few as three): such a run never has a
        // whole group up, and was never brought back from zero
        val policy = WorkerRecoveryPolicy()
        policy.observe(3)
        assertNull("not all five were up yet", policy.armAtZero(runCount = 5))
        policy.observe(5)
        assertEquals(5, policy.armAtZero(runCount = 5))
        assertTrue(policy.shouldRecover(0, 5))
        // a run of ten and more still wants its first whole group
        val full = WorkerRecoveryPolicy()
        full.observe(9)
        assertNull(full.armAtZero(runCount = 40))
        full.observe(10)
        assertEquals(10, full.armAtZero(runCount = 40))
    }

    /**
     * Card p3-dynamic-streams (review F4): under «Динамически» the recovery counts against what the run holds now — a
     * quiet run back at its 3 after a blip is not restarted, one that never grew is armed, and one that went quiet before
     * the recovery was due is held to its 3.
     */
    @Test
    fun `a dynamic run is armed at what it holds now`() {
        val grown = WorkerRecoveryPolicy()
        grown.observe(20)
        grown.observe(0)
        val armed = grown.armAtZero(3, atMostRuns = true)
        assertEquals(3, armed)
        assertFalse("its quiet 3 came back", grown.shouldRecover(3, armed!!, holds = 3))
        assertTrue("still none after the wait", grown.shouldRecover(0, armed, holds = 3))

        val neverGrew = WorkerRecoveryPolicy()
        neverGrew.observe(3)
        neverGrew.observe(0)
        assertEquals("a run that stayed quiet is armed too", 3, neverGrew.armAtZero(3, atMostRuns = true))

        val busy = WorkerRecoveryPolicy()
        busy.observe(20)
        busy.observe(0)
        val busyArmed = busy.armAtZero(20, atMostRuns = true)
        assertEquals(20, busyArmed)
        assertFalse("it went quiet while the recovery waited: its 3 are all it holds", busy.shouldRecover(3, busyArmed!!, holds = 3))

        val fixed = WorkerRecoveryPolicy()
        fixed.observe(20)
        fixed.observe(0)
        assertEquals("a fixed count is armed at its peak, as before", 20, fixed.armAtZero(20))
        assertTrue(fixed.shouldRecover(3, 20))
    }

    /**
     * Card p3-server-gone (review B's F1): after a wake with no stream left, the app's check outlasts the core's 4 s of a
     * silent handshake (DTLS_SILENT_SERVER) with room for the stream's allocation before it, so a server that went silent
     * in the sleep is waited for by the core, not answered by a restart (new VK logins); a fall to zero keeps its 4 s.
     */
    @Test
    fun afterAWakeTheCheckWaitsPastASilentHandshake() {
        assertEquals(4_000L, WorkerRecoveryPolicy.confirmationMs(afterWake = false))
        assertTrue(WorkerRecoveryPolicy.confirmationMs(afterWake = true) >= 4_000L + 4_000L)
    }
}

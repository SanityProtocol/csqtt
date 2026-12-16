package com.csqtt.client

import com.csqtt.client.TunnelLockPolicy.Locks
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * P3 §1.9: the CPU and the Wi-Fi radio are held only while that buys something. A tunnel behind a dark screen holds
 * neither, whatever it carries, so the phone sleeps and its battery service has nothing to say about the app.
 */
class TunnelLocksPolicyTest {
    private val none = Locks(cpu = false, wifi = false)
    private val both = Locks(cpu = true, wifi = true)
    private val radio = Locks(cpu = false, wifi = true)

    private fun TunnelLockPolicy.at(
        seconds: Long,
        run: Boolean = true,
        screenOn: Boolean = false,
        work: Boolean = false,
        deploying: Boolean = false,
    ) = decide(seconds * 1_000L, run, screenOn, work, deploying)

    @Test
    fun `a connected tunnel behind a dark screen holds nothing, and a lit screen only keeps the radio awake`() {
        // card p3-battery-locks: the policy is not told what the tunnel carries, so a transfer takes no lock — a
        // player or a download holds the phone awake itself
        val policy = TunnelLockPolicy()
        for (second in 0L..3_600L step 2) assertEquals("at $second s", none, policy.at(second))
        // the CPU is awake under a lit screen anyway: a lock there buys nothing and is counted against the app
        assertEquals(radio, policy.at(3_602, screenOn = true))
        assertEquals(none, policy.at(3_604))
    }

    @Test
    fun `a start or a repair holds both until it is done`() {
        val policy = TunnelLockPolicy()
        assertEquals(none, policy.at(0))
        assertEquals(both, policy.at(2, work = true))
        assertEquals(both, policy.at(40, work = true))
        // connected: let go at once
        assertEquals(none, policy.at(42))
    }

    @Test
    fun `a start or a repair that does not end holds both for two minutes, then lets go`() {
        val policy = TunnelLockPolicy()
        assertEquals(both, policy.at(0, work = true))
        assertEquals(both, policy.at(118, work = true))
        // a server that stays down, a Wi-Fi with no internet: after two minutes the phone may sleep
        assertEquals(none, policy.at(120, work = true))
        assertEquals(none, policy.at(60 * 60, work = true))
        // the screen comes on during it: the radio, and the two minutes are not given again
        assertEquals(radio, policy.at(60 * 60 + 1, work = true, screenOn = true))
        assertEquals(none, policy.at(60 * 60 + 2, work = true))
        // connected, then a new repair: its own two minutes
        assertEquals(none, policy.at(60 * 60 + 4, work = false))
        assertEquals(both, policy.at(60 * 60 + 6, work = true))
        assertEquals(both, policy.at(60 * 60 + 6 + 118, work = true))
        assertEquals(none, policy.at(60 * 60 + 6 + 120, work = true))
    }

    @Test
    fun `a start that a Wi-Fi pause cut short has its own two minutes when the run comes back`() {
        val policy = TunnelLockPolicy()
        assertEquals(both, policy.at(0, work = true))
        // paused on Wi-Fi for an hour (no run), then the restore's start
        assertEquals(none, policy.at(30, run = false))
        assertEquals(none, policy.at(3_600, run = false))
        assertEquals(both, policy.at(3_602, work = true))
        assertEquals(both, policy.at(3_602 + 118, work = true))
        assertEquals(none, policy.at(3_602 + 120, work = true))
    }

    @Test
    fun `a deploy holds the CPU alone for as long as it runs, a paused or stopped run nothing`() {
        val policy = TunnelLockPolicy()
        assertEquals(Locks(cpu = true, wifi = false), policy.at(0, run = false, deploying = true))
        // a deploy has no time limit: the server's package manager may take longer than a repair's two minutes
        assertEquals(Locks(cpu = true, wifi = false), policy.at(30 * 60, run = false, deploying = true))
        assertEquals(none, policy.at(30 * 60 + 2, run = false, screenOn = true, work = true))
        // a run and a check of the server at once
        assertEquals(both, policy.at(30 * 60 + 4, deploying = true, screenOn = true))
    }

    @Test
    fun `the night's record says what the phone is kept awake for, and a transfer is not among it`() {
        assertEquals("[СОН] Туннель в покое: телефон может спать", sleepLockLine(held = false, deploying = false))
        assertEquals("[СОН] Туннель в покое: телефон может спать", sleepLockLine(held = false, deploying = true))
        assertEquals("[СОН] Телефон не засыпает: идёт проверка сервера или работа на нём", sleepLockLine(held = true, deploying = true))
        // held, and no deploy: the policy holds the CPU for a start or a repair alone
        assertEquals("[СОН] Телефон не засыпает: идёт подключение", sleepLockLine(held = true, deploying = false))
    }
}

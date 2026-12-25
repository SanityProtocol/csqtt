package com.csqtt.client

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** One mapping from the state to what Home says and shows (P3-PLAN §1.3): every state, both layouts, the tap. */
class ConnectionVisualsTest {
    private val states = listOf(
        ConnectionState.Idle, ConnectionState.Preparing, ConnectionState.Connecting, ConnectionState.Connected(10),
        ConnectionState.Reconnecting, ConnectionState.WaitingForNetwork, ConnectionState.PausedOnWifi, ConnectionState.PausedForWork,
        ConnectionState.Stopping, ConnectionState.CaptchaNeeded, ConnectionState.ServerNotResponding,
        ConnectionState.WaitingForServer, ConnectionState.Failed("VK не принял токен"),
    )

    @Test
    fun theWordIsTheStatesOwn() {
        // what the notification, the tile and the widget say is what Home says
        for (state in states) assertEquals("$state", state.label, connectionVisuals(state).label)
        // the boards' words
        assertEquals("Ожидание сети", ConnectionState.WaitingForNetwork.label)
        assertEquals("Пауза Wi-Fi", ConnectionState.PausedOnWifi.label)
        // P3 B4b-2: a server's work says «Пауза», and the line under it says which work and where
        assertEquals("Пауза", ConnectionState.PausedForWork.label)
        // a failed run is off; its cause is on a card, not in the state's place
        assertEquals("Отключено", ConnectionState.Failed("x").label)
        assertEquals("Отключено", ConnectionState.Idle.label)
    }

    @Test
    fun theListsDisc() {
        val disc = states.associate { it::class.simpleName to connectionVisuals(it).disc }
        assertEquals(
            mapOf(
                "Idle" to Disc.Off, "Failed" to Disc.Off, "Preparing" to Disc.Busy, "Connecting" to Disc.Busy,
                "Reconnecting" to Disc.Busy, "ServerNotResponding" to Disc.Busy, "Connected" to Disc.On,
                "WaitingForNetwork" to Disc.Dim, "WaitingForServer" to Disc.Dim, "Stopping" to Disc.Dim, "PausedOnWifi" to Disc.Paused,
                "PausedForWork" to Disc.Paused, "CaptchaNeeded" to Disc.Warn,
            ),
            disc,
        )
    }

    @Test
    fun theStatusColourOfOneConnectionIsTheClassicPanels() {
        val tone = states.associate { it::class.simpleName to connectionVisuals(it).status }
        assertEquals(
            mapOf(
                "Idle" to StatusTone.Muted, "Preparing" to StatusTone.Accent, "Connecting" to StatusTone.Accent,
                "Connected" to StatusTone.Accent, "Failed" to StatusTone.Danger, "ServerNotResponding" to StatusTone.Danger,
                "CaptchaNeeded" to StatusTone.Danger, "Reconnecting" to StatusTone.Warn,
                "WaitingForNetwork" to StatusTone.Warn, "WaitingForServer" to StatusTone.Warn, "PausedOnWifi" to StatusTone.Warn,
                "PausedForWork" to StatusTone.Warn,
                "Stopping" to StatusTone.Warn,
            ),
            tone,
        )
    }

    @Test
    fun aTapStartsStopsOrOpensTheCaptcha() {
        assertEquals(Tap.Start, connectionVisuals(ConnectionState.Idle).tap)
        assertEquals(Tap.Start, connectionVisuals(ConnectionState.Failed("x")).tap)
        // the captcha is opened, the run that waits for it is never stopped by the C
        assertEquals(Tap.Captcha, connectionVisuals(ConnectionState.CaptchaNeeded).tap)
        assertEquals(Tap.Nothing, connectionVisuals(ConnectionState.Stopping).tap)
        for (state in states.filter { it.powerIsOn && it != ConnectionState.CaptchaNeeded && !it.paused }) {
            assertEquals("$state", Tap.Stop, connectionVisuals(state).tap)
            // the wait after a stop refuses a start, never a stop
            assertEquals("$state", Tap.Stop, connectionVisuals(state, cooldown = true).tap)
        }
        // P3 B4b-2 (the operator, 2026-12-03): a tap resumes every pause; «Отключить VPN» is a button under it
        for (state in listOf(ConnectionState.PausedOnWifi, ConnectionState.PausedForWork)) {
            assertEquals("$state", Tap.Resume, connectionVisuals(state).tap)
            assertEquals("$state", Tap.Resume, connectionVisuals(state, cooldown = true).tap)
        }
        assertEquals(listOf(ConnectionState.PausedOnWifi, ConnectionState.PausedForWork), states.filter { it.paused })
    }

    @Test
    fun theWaitAfterAStopRefusesAStartOnlyWhenItWouldBeOne() {
        val waiting = connectionVisuals(ConnectionState.Idle, cooldown = true)
        // Home says it as the stop it ends: a disconnect reads «Остановка…» and then «Отключено», with no third word
        // between them (the notification, the tile and the widget know no wait, and keep the state's own)
        assertEquals(ConnectionState.Stopping.label, waiting.label)
        assertEquals("Остановка…", waiting.label)
        assertEquals("Отключено", connectionVisuals(ConnectionState.Idle).label)
        assertEquals(Tap.Nothing, waiting.tap)
        assertEquals(Disc.Dim, waiting.disc)
        assertEquals(StatusTone.Warn, waiting.status)
        assertEquals(Tap.Nothing, connectionVisuals(ConnectionState.Failed("x"), cooldown = true).tap)
        // settings that are not complete: the tap leads to them, so it is taken at once
        assertEquals(Tap.Start, connectionVisuals(ConnectionState.Idle, cooldown = true, configurationValid = false).tap)
        assertEquals(Tap.Start, connectionVisuals(ConnectionState.Idle, configurationValid = false).tap)
    }

    @Test
    fun theHintIsSaidOnlyWhereItIsTrue() {
        assertEquals(R.string.home_hint_start, connectionVisuals(ConnectionState.Idle).hint)
        // with settings missing a tap does not connect, and the card under the button says what to do
        assertNull(connectionVisuals(ConnectionState.Idle, configurationValid = false).hint)
        assertNull(connectionVisuals(ConnectionState.Idle, cooldown = true).hint)
        // a run that ended by itself: a tap connects again (the operator, 2026-12-18)
        assertEquals(R.string.home_hint_start, connectionVisuals(ConnectionState.Failed("x")).hint)
        assertNull(connectionVisuals(ConnectionState.Failed("x"), configurationValid = false).hint)
        assertEquals(R.string.home_hint_resume, connectionVisuals(ConnectionState.PausedOnWifi).hint)
        assertEquals(R.string.home_hint_resume, connectionVisuals(ConnectionState.PausedForWork).hint)
        // its button under the time says what to do
        assertNull(connectionVisuals(ConnectionState.CaptchaNeeded).hint)
        // card p3-server-gone (Q2 «A»): nothing to do — the line says the tunnel comes back by itself
        assertEquals(R.string.home_hint_server_waiting, connectionVisuals(ConnectionState.WaitingForServer).hint)
        for (state in listOf(ConnectionState.Connecting, ConnectionState.Connected(3), ConnectionState.Reconnecting, ConnectionState.Stopping)) {
            assertNull("$state", connectionVisuals(state).hint)
        }
    }
}

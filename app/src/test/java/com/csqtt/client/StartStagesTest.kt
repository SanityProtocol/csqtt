package com.csqtt.client

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** A start says what it is doing (P3-PLAN §1.3a; the operator, 2026-11-26). */
class StartStagesTest {
    private val connecting = ConnectionState.Connecting

    @Test
    fun theThreeStagesComeInOrderFromTheProgressModel() {
        val progress = TunnelStartupProgress()
        val seen = mutableListOf<StartStage?>()
        // the service prepares, no process yet: VK's access is what it is after
        seen += startStage(ConnectionState.Preparing, progress = null, tunconf = false)
        seen += startStage(connecting, progress.stage(), tunconf = false)
        progress.credentialReceived()
        seen += startStage(connecting, progress.stage(), tunconf = false)
        progress.streamReady()
        seen += startStage(connecting, progress.stage(), tunconf = false)
        assertEquals(listOf(StartStage.VkAccess, StartStage.VkAccess, StartStage.Server, StartStage.Vpn), seen)
        // never backwards: credentials for more streams, after one is ready, change nothing
        progress.credentialReceived()
        assertEquals(StartStage.Vpn, startStage(connecting, progress.stage(), tunconf = false))
    }

    /** Card p3-ping-light (the operator, 2026-12-15): a start on Dion says Dion's access, never VK's; the stages after it as any. */
    @Test
    fun aStartOnDionNamesDion() {
        assertEquals(StartStage.DionAccess, startStage(ConnectionState.Preparing, progress = null, tunconf = false, dion = true))
        assertEquals(StartStage.DionAccess, startStage(connecting, TunnelStartupStage.WAITING_FOR_CREDENTIALS, tunconf = false, dion = true))
        assertEquals(StartStage.Server, startStage(connecting, TunnelStartupStage.WAITING_FOR_TURN_OR_PEER, tunconf = false, dion = true))
        assertEquals(StartStage.Vpn, startStage(connecting, TunnelStartupStage.READY, tunconf = false, dion = true))
        assertEquals(StartStage.VkAccess, startStage(connecting, TunnelStartupStage.WAITING_FOR_CREDENTIALS, tunconf = false, dion = false))
        assertNull(startStage(ConnectionState.Idle, null, tunconf = false, dion = true))
    }

    /** «С сервера» is on Dion by its logins' kind (shared/turn_logins.rs `k`); every other way as the core decides. */
    @Test
    fun aRunIsOnDionByItsLoginsOrByTheCoresRule() {
        fun logins(kind: String?) =
            """{"v":1,"groups":[[{"u":"1:a","p":"x","a":["turn:192.0.2.1:3478"],"e":1${kind?.let { ",\"k\":\"$it\"" }.orEmpty()}}]]}"""
        assertTrue(loginsOnDion(logins("d")))
        assertFalse("a Teams guest's are VK's relays", loginsOnDion(logins("t")))
        assertFalse("none: VK, every login before card 6", loginsOnDion(logins(null)))
        assertFalse(loginsOnDion(""))
        assertFalse(loginsOnDion("{not json"))
        assertFalse(loginsOnDion("""{"v":1,"refused":"limit"}"""))
        val server = TunnelParams(
            peer = "203.0.113.7:56000", vkHashes = "", workersPerHash = 10, port = 9000, connectionPassword = "pw-1234567890",
            vkHashMode = CsqttConstants.VkAutoHash.MODE_SERVER, vkAuthMode = "server", serverLogins = logins("d"),
        )
        assertTrue(runStartsOnDion(server, switched = false))
        assertFalse(runStartsOnDion(server.copy(serverLogins = logins(null)), switched = false))
        val dionFirst = TunnelParams(
            peer = "203.0.113.7:56000", vkHashes = "vkhashAAAAAAAAAAAAAA1,https://dion.vc/event/kqz-mtr-wpa", workersPerHash = 40,
            port = 9000, connectionPassword = "pw-1234567890", vkHashMode = CsqttConstants.VkAutoHash.MODE_MANUAL,
            vkAuthMode = CsqttConstants.VkAuth.MODE_ACCOUNT, vkIdentity = "auto", provider = Provider.DION,
        )
        assertTrue(runStartsOnDion(dionFirst, switched = false))
        assertFalse("moved to VK, its reserve", runStartsOnDion(dionFirst, switched = true))
        assertTrue("VK first, moved to Dion", runStartsOnDion(dionFirst.copy(provider = Provider.VK), switched = true))
    }

    /** csqtt 2.6.1 item 16: the first line of a start is the profile's provider's, before the run has its parameters. */
    @Test
    fun theFirstStageIsTheProfilesProvider() {
        fun first(access: VkAccess, identity: VkIdentity, held: Held, serverOnDion: Boolean = false) = startStage(
            ConnectionState.Preparing, progress = null, tunconf = false, dion = profileStartsOnDion(access, identity, held, serverOnDion),
        )
        val both = "vkhashAAAAAAAAAAAAAA1,https://dion.vc/event/kqz-mtr-wpa"
        // «По ссылкам»: Dion picked with a room; VK picked; Dion picked and no room; a room alone, whatever is picked
        assertEquals(StartStage.DionAccess, first(VkAccess.Hashes, VkIdentity.Auto, Held.of(both, Provider.DION)))
        assertEquals(StartStage.VkAccess, first(VkAccess.Hashes, VkIdentity.Auto, Held.of(both, Provider.VK)))
        assertEquals(StartStage.VkAccess, first(VkAccess.Hashes, VkIdentity.Auto, Held.of("vkhashAAAAAAAAAAAAAA1", Provider.DION)))
        assertEquals(StartStage.DionAccess, first(VkAccess.Hashes, VkIdentity.Auto, Held.of("https://dion.vc/event/kqz-mtr-wpa", Provider.VK)))
        // «Свой звонок»: as the start decides it (ownCall) for every pick, «Авторизация» and account
        for (provider in listOf(Provider.VK, Provider.DION)) for (identity in VkIdentity.entries) {
            for (vkSelected in listOf(false, true)) for (dionUsable in listOf(false, true)) {
                val own = ownCall(provider, identity, vkSelected, dionUsable)
                assertEquals(
                    "$provider $identity vk=$vkSelected dion=$dionUsable",
                    if (own.main == Provider.DION) StartStage.DionAccess else StartStage.VkAccess,
                    first(VkAccess.Around, identity, own.held(vkSelected, identity)),
                )
            }
        }
        // «С сервера»: by the logins the phone keeps, whatever links the profile holds
        assertEquals(StartStage.DionAccess, first(VkAccess.Server, VkIdentity.Auto, Held(), serverOnDion = true))
        assertEquals(StartStage.VkAccess, first(VkAccess.Server, VkIdentity.Auto, Held.of(both, Provider.DION)))
    }

    @Test
    fun theTunconfAloneLeavesOnlyTheVpn() {
        assertEquals(StartStage.Vpn, startStage(connecting, TunnelStartupStage.WAITING_FOR_CREDENTIALS, tunconf = true))
        assertEquals(StartStage.Vpn, startStage(connecting, TunnelStartupStage.WAITING_FOR_TURN_OR_PEER, tunconf = true))
    }

    @Test
    fun onlyAStartHasAStage() {
        for (state in listOf(
            ConnectionState.Idle, ConnectionState.Connected(10), ConnectionState.Reconnecting,
            ConnectionState.WaitingForNetwork, ConnectionState.PausedOnWifi, ConnectionState.PausedForWork, ConnectionState.Stopping,
            ConnectionState.CaptchaNeeded, ConnectionState.ServerNotResponding, ConnectionState.Failed("x"),
        )) {
            assertNull("$state", startStage(state, TunnelStartupStage.READY, tunconf = true))
        }
    }

    @Test
    fun theStreamsAreSaidOnceTheCoreRuns() {
        assertTrue(StreamsLine.shown(connecting, dormant = false, active = 0, running = 10, fullSince = null, nowMs = 0))
        // while the service still prepares there is no core, and no count of its streams to say
        assertFalse(StreamsLine.shown(ConnectionState.Preparing, dormant = false, active = 0, running = 0, fullSince = null, nowMs = 0))
    }

    @Test
    fun aReadyRaisesTheCountAndTheNextReportSetsIt() {
        // three by the core's last report, one more said it is ready since
        assertEquals(4, streamsShown(active = 3, readySince = 1, running = 10))
        // the report that follows has it, and what was ahead of the report is dropped
        assertEquals(4, streamsShown(active = 4, readySince = 0, running = 10))
        // never above what the core runs, the server's limit when that is lower
        assertEquals(10, streamsShown(active = 9, readySince = 3, running = 10))
        assertEquals(6, streamsShown(active = 5, readySince = 4, running = StreamsLine.running(target = 10, serverLimit = 6)))
        // without a run there is nothing to raise
        assertEquals(0, streamsShown(active = 0, readySince = 2, running = 0))
    }
}

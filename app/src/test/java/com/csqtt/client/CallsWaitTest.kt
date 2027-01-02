package com.csqtt.client

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Card p3-small-262: a start the phone's network lets into no calls waits and tries again; a refusal stops as before. */
class CallsWaitTest {
    private val guest = RunKeeps.GUEST_UNREACHABLE_EVENT
    private val dion = RunKeeps.DION_UNREACHABLE_EVENT
    private val server = TunnelParams(
        peer = "203.0.113.7:56000", vkHashes = "", workersPerHash = 20, port = 9000,
        connectionPassword = "pw", vkHashMode = CsqttConstants.VkAutoHash.MODE_SERVER, vkIdentity = "auto", vkAuthMode = "server",
    )

    private fun wait(code: String, identity: VkIdentity, links: Boolean = true, before: BeforeFallback? = null) =
        (RunKeeps.onFatal(code, "x", identity, links, fallback = before) as CoreFatal.Wait).wait

    @Test
    fun `no answer waits, with the way out the person has`() {
        assertEquals(CallsWait(CallsWait.Whom.Vk, CallsWait.Way.SignIn), wait(guest, VkIdentity.Auto))
        assertEquals(CallsWait(CallsWait.Whom.Vk, CallsWait.Way.ToAuto), wait(guest, VkIdentity.Guest))
        assertEquals(CallsWait(CallsWait.Whom.Vk, CallsWait.Way.None), wait(guest, VkIdentity.Auto, links = false))
        for (identity in VkIdentity.entries) assertEquals(CallsWait(CallsWait.Whom.Dion, CallsWait.Way.ToVk), wait(dion, identity))
    }

    @Test
    fun `a refusal never waits, nor a run that has changed its provider`() {
        for (identity in VkIdentity.entries) {
            for (code in listOf(RunKeeps.GUEST_CLOSED_EVENT, RunKeeps.TEAMS_LINKS_DEAD_EVENT, RunKeeps.PROVIDERS_REFUSED_EVENT)) {
                assertTrue("$code $identity", RunKeeps.onFatal(code, "closed", identity) is CoreFatal.Stop)
            }
            for (code in listOf(guest, dion)) {
                assertEquals(CoreFatal.Stop(StopCause.PROVIDERS_BOTH), RunKeeps.onFatal(code, "x", identity, providerSwitched = true))
            }
        }
    }

    @Test
    fun `«С сервера» that went on as its own call names the server`() {
        val away = CoreFatal.ServerCalls(ServerCallsWord.UNREACHABLE, "нет ответа")
        val before = BeforeFallback(server, away = true, stop = RunKeeps.serverStop(away))
        assertEquals(CallsWait.Whom.Server, wait(guest, VkIdentity.Auto, before = before).whom)
        assertEquals(StopCause.SERVER_UNREACHABLE, (RunKeeps.onFatal(RunKeeps.GUEST_CLOSED_EVENT, "x", VkIdentity.Auto, fallback = before) as CoreFatal.Stop).cause)
        // the server answered, without logins: its own words, and the wait is the network's
        val said = CoreFatal.ServerCalls("TURN_LOGINS_DENIED", "Пароль подключения отключён")
        val refused = BeforeFallback(server, away = false, stop = RunKeeps.serverStop(said))
        assertEquals(CallsWait.Whom.Vk, wait(guest, VkIdentity.Auto, before = refused).whom)
        val stop = (RunKeeps.onFatal(RunKeeps.GUEST_CLOSED_EVENT, "x", VkIdentity.Auto, fallback = refused) as CoreFatal.Stop).cause
        assertEquals("Пароль подключения отключён. Войдите в VK или попросите владельца сервера.", stop)
        assertTrue(StopCause.signInHelps(stop))
        // the sign-in it asks for ends it
        for (cause in listOf(stop, StopCause.SERVER_UNREACHABLE)) assertTrue(StopCause.accountResolves(cause))
    }

    @Test
    fun `the next try of such a run asks the server first again, with what the run learnt`() {
        val before = BeforeFallback(server, away = true, stop = "x")
        val run = serverFallbackParams(server, "", "").copy(beforeFallback = before, serverBinds = true, generationId = 7L)
        assertEquals(server.copy(serverBinds = true, generationId = 7L), backToServer(run))
        assertEquals(server, backToServer(server))
    }

    @Test
    fun `the pauses grow to five minutes, and the screen hurries only a long one`() {
        assertEquals(listOf(5L, 15L, 30L, 60L, 120L, 300L, 300L), (0..6).map { CallsWait.pauseMs(it) / 1_000L })
        assertEquals(listOf(false, false, false, false, true, true), (0..5).map(CallsWait::screenHurries))
    }

    @Test
    fun `its tries are no crash loop`() {
        val plan = exitPlan(wantsRestart = true, fatal = false, canRestart = true, uptimeMs = 800, streak = 7, offline = false, stableMs = 30_000, accountChange = true)
        assertTrue(plan.restarts)
        assertEquals(7, plan.nextStreak)
    }

    @Test
    fun `the state is on, no work, and says whom it waits for`() {
        val waits = ConnectionInputs(running = true, waitingForCalls = CallsWait(CallsWait.Whom.Vk, CallsWait.Way.SignIn))
        val state = deriveConnectionState(waits)
        assertEquals("Ожидание VK", state.label)
        assertTrue(state.powerIsOn)
        assertFalse(state.isWork)
        assertFalse(StreamsLine.applies(state))
        assertEquals(Tap.Stop, connectionVisuals(state).tap)
        assertEquals(ConnectionState.WaitingForNetwork, deriveConnectionState(waits.copy(waitingForNetwork = true)))
        assertEquals(ConnectionState.CaptchaNeeded, deriveConnectionState(waits.copy(captchaNeeded = true)))
        assertEquals(ConnectionState.Idle, deriveConnectionState(waits.copy(running = false)))
        val notice = tunnelNoticeFor(state, "x", 0, 20)
        assertEquals("Ожидание VK" to "Эта сеть не пускает в звонки без входа в VK. CSQTT пробует снова сам.", notice.title to notice.text)
        assertEquals(noticeTone(ConnectionState.WaitingForServer), notice.tone)
        assertEquals(listOf("Ожидание VK", "Ожидание Dion", "Ожидание сервера"), CallsWait.Whom.entries.map { it.label })
    }

    @Test
    fun `«Главная» offers the way, and «Выбрать VK» only where the profile has VK`() {
        fun way(wait: CallsWait, vkHas: Boolean = true) =
            homeNotices(ConnectionState.WaitingForCalls(wait), true, null, false, null, vkHas = vkHas).filterIsInstance<HomeNotice.CallsWaits>().single().way
        assertEquals(CallsWait.Way.SignIn, way(CallsWait(CallsWait.Whom.Vk, CallsWait.Way.SignIn), vkHas = false))
        assertEquals(CallsWait.Way.ToVk, way(CallsWait(CallsWait.Whom.Dion, CallsWait.Way.ToVk)))
        assertEquals(CallsWait.Way.None, way(CallsWait(CallsWait.Whom.Dion, CallsWait.Way.ToVk), vkHas = false))
        // no sign-in is promised where it would not help
        assertFalse(CallsWait(CallsWait.Whom.Vk).line.contains("входа"))
    }
}

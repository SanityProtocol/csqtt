package com.csqtt.client

import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Card p3-ping-light (PL-9; the review's F9): what a run's parameters say of its provider reaches the line under
 * «Подключение…» (TunnelManager.startOnDion) — set with them, moved when they move, gone with the run. On the device: the
 * manager's flows read Android's clock, which a JVM test does not have.
 */
@RunWith(AndroidJUnit4::class)
class StartOnDionTest {
    private val dionFirst = TunnelParams(
        peer = "203.0.113.7:56000", vkHashes = "vkhashAAAAAAAAAAAAAA1,https://dion.vc/event/kqz-mtr-wpa", workersPerHash = 40,
        port = 9000, connectionPassword = "pw-1234567890", vkHashMode = CsqttConstants.VkAutoHash.MODE_MANUAL,
        vkAuthMode = CsqttConstants.VkAuth.MODE_ACCOUNT, vkIdentity = "auto", provider = Provider.DION,
    )

    @After
    fun noRun() = TunnelManager.fakeRun(null, null)

    @Test
    fun theRunsParametersSetTheLinesProvider() {
        TunnelManager.fakeRun(null, dionFirst)
        assertEquals(true, TunnelManager.startOnDion.value)
        TunnelManager.fakeRun(null, dionFirst.copy(provider = Provider.VK))
        assertEquals(false, TunnelManager.startOnDion.value)
        val serverDion = dionFirst.copy(
            vkHashes = "", vkHashMode = CsqttConstants.VkAutoHash.MODE_SERVER, vkAuthMode = "server",
            serverLogins = """{"v":1,"groups":[[{"u":"1:a","p":"x","a":["turn:192.0.2.1:3478?transport=udp"],"e":1,"k":"d"}]]}""",
        )
        TunnelManager.fakeRun(null, serverDion)
        assertEquals("«С сервера» by its logins' kind", true, TunnelManager.startOnDion.value)
        TunnelManager.fakeRun(null, null)
        assertNull("no run: the profile says it", TunnelManager.startOnDion.value)
    }
}

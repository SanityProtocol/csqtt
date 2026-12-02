package com.csqtt.client

import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.BeforeClass
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The roles batch (review F1), since P3 B4b-1 by a read-back: a server installed while the «Туннель» tab shows the
 * new install's empty link profile turns that profile into an own-server one on it — the empty connection takes its
 * first server — and the open tab shows the server just installed, so a later save of the form keeps it.
 */
@RunWith(AndroidJUnit4::class)
class DeployEndOnOpenTunnelTabTest {
    companion object {
        @JvmStatic
        @BeforeClass
        fun noSystemPromptsOverTheApp() {
            val instrumentation = InstrumentationRegistry.getInstrumentation()
            val pkg = instrumentation.targetContext.packageName
            instrumentation.uiAutomation.apply {
                executeShellCommand("pm grant $pkg android.permission.POST_NOTIFICATIONS").close()
            }
        }
    }

    @get:Rule
    val compose = createEmptyComposeRule()

    private fun shown(text: String): Boolean = compose.onAllNodes(hasText(text)).fetchSemanticsNodes().isNotEmpty()

    @Test
    fun theOpenTabShowsTheServerTheDeployInstalled() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val store = SettingsStore(context)
        val slot = 11
        val host = "203.0.113.44"
        val vps = runBlocking {
            store.clearProfile(slot)
            store.pickConnection(slot)
            store.saveCsqttLinkMode(true)
            checkNotNull(store.saveVpsAccess(null, VpsAccess(name = "Сервер 44", host = host, sshPort = "22", login = "root", password = "ssh")))
        }
        try {
            ActivityScenario.launch(MainActivity::class.java).use {
                compose.waitUntil(10_000) { shown("Туннель") }
                compose.onNodeWithText("Туннель").performClick()
                compose.waitUntil(10_000) { shown("Ввести сервер вручную") }

                // the run's end: the connection read back from the new server, with no profile named for it
                val written = runBlocking {
                    store.saveReadBack(vps, null, ServerRecord(host, 46000, 46002, host, "pw-forty-four", "admin", "web-pass", "secret-path-0044", null), fresh = true)
                }
                assertEquals("the empty connection is the profile the server takes", slot to true, written?.let { it.profile to it.made })
                compose.waitUntil(10_000) { shown(host) }
                assertFalse(runBlocking { store.csqttLinkMode.first() })
                assertFalse("the empty link profile's action is still shown", shown("Ввести сервер вручную"))
                assertFalse(shown("Подключиться по ссылке csqtt://"))
                assertEquals(host, runBlocking { store.peer.first() })
                assertEquals("the connection is the same profile", slot, runBlocking { store.connectionProfile.first() })
            }
        } finally {
            runBlocking {
                store.deleteProfile(slot)
                store.deleteVps(vps, withProfiles = false)
                store.pickConnection(0)
            }
        }
    }
}

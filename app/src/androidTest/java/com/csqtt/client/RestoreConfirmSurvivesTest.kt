package com.csqtt.client

import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isSelectable
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.csqtt.client.ShellTestKit.recreateFromSavedStateAlone
import com.csqtt.client.ShellTestKit.savedStateBytes
import com.csqtt.client.ui.shell.Routes
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.BeforeClass
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * U4 (P3 plan §2, B6a-3): «Восстановить полную копию?» stays through a tab change, a recreate and a return from the saved
 * state alone — its file kept encrypted by PendingRestore, never in what the system keeps of the activity; «Отмена» drops
 * the file; «Заменить» is refused while the VPN runs and restores once it is off.
 */
@RunWith(AndroidJUnit4::class)
class RestoreConfirmSurvivesTest {
    companion object {
        @JvmStatic
        @BeforeClass
        fun noSystemPromptsOverTheApp() = ShellTestKit.noSystemPromptsOverTheApp()

        private const val TITLE = "Восстановить полную копию?"
        private const val SECRET = "b6a3-connection-password-0001"
    }

    @get:Rule
    val compose = createEmptyComposeRule()

    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val store by lazy { SettingsStore(context) }
    private lateinit var before: String

    /** A full copy whose one profile carries a connection password the test can find (or not) in the saved state. */
    private val file = """{"format": "${StoreBackup.FORMAT}", "version": ${StoreBackup.VERSION}, "vps": [],
        "profiles": [{"index": 0, "csqtt_link_mode": false, "peer": "203.0.113.77", "connection_password_local": "$SECRET"}],
        "settings": {"active_profile": 0}, "wifi": {"wifi_unknown": "pause"}}"""

    @Before
    fun keepTheStore() = runBlocking { before = store.exportBackupJson(serverSecrets = true, wifi = true) }

    @After
    fun putTheStoreBack() {
        ShellTestKit.tunnelOff()
        PendingRestore.drop(context)
        runBlocking { assertTrue(store.restoreBackupJson(before)) }
    }

    private fun shown(text: String): Boolean = compose.onAllNodes(hasText(text)).fetchSemanticsNodes().isNotEmpty()

    private fun asked(scenario: ActivityScenario<MainActivity>, id: String, step: String) {
        compose.waitUntil(10_000) { shown(TITLE) && shown("Сети Wi-Fi тоже.") }
        scenario.onActivity { assertEquals(step, listOf(Routes.restoreConfirm(id)), it.nav.stack) }
    }

    @Test
    fun theQuestionOutlivesATabChangeARecreateAndAProcessDeathAndItsFileIsNeverInTheSavedState() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            compose.waitUntil(10_000) { shown("Главная") }
            // kept while the app runs, as an import keeps it (a fresh start drops what an earlier process kept)
            val id = PendingRestore.put(context, file)
            scenario.onActivity { it.nav.open(Routes.restoreConfirm(id)) }
            asked(scenario, id, "opened")
            scenario.onActivity { it.nav.select(com.csqtt.client.ui.shell.Tab.Tunnel) }
            asked(scenario, id, "after a tab change")

            // what the system keeps of the activity holds no word of the file; the save moves the activity's lifecycle
            // to CREATED, so the recreate comes right after it (NavRestoreTest's order)
            assertFalse("the file is in the saved state", ShellTestKit.holds(scenario.savedStateBytes(), SECRET))
            scenario.recreate()
            asked(scenario, id, "after a recreate")
            // as after a process death: the view models and the process's memory gone, the kept file read back
            PendingRestore.forget()
            scenario.recreateFromSavedStateAlone()
            asked(scenario, id, "from the saved state alone")

            // the VPN started while the question stood: «Заменить» is refused, nothing replaced
            ShellTestKit.tunnelOn(0)
            compose.onNode(hasText("Заменить")).performClick()
            compose.waitUntil(5_000) { shown("Отключите VPN, чтобы восстановить копию.") }
            assertTrue(shown(TITLE))
            ShellTestKit.tunnelOff()

            compose.onNode(hasText("Отмена")).performClick()
            compose.waitUntil(5_000) { !shown(TITLE) }
            assertNull("the kept file outlived «Отмена»", PendingRestore.get(context, id))
        }
    }

    /**
     * The sheet's own way in (the review's F11): a full copy from the clipboard is refused while a run owns the store — here
     * paused on its Wi-Fi (F2) — and asked about once it is off; «Заменить» closes the sheet under the question.
     */
    @Test
    fun aFullCopyFromTheClipboardIsRefusedWhileARunIsPausedAndAskedOnceItIsOff() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            compose.waitUntil(10_000) { shown("Главная") }
            scenario.onActivity {
                (it.getSystemService(android.content.Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager)
                    .setPrimaryClip(android.content.ClipData.newPlainText("csqtt", file))
                it.nav.open(Routes.settings())
                it.nav.open(Routes.backup())
            }
            compose.waitUntil(10_000) { shown("Все профили (полная копия)") }
            compose.onNode(hasText("Импорт")).performClick()
            compose.waitUntil(5_000) { shown("Из буфера") }

            TunnelManager.autoPausedForWifi.value = true
            try {
                compose.onNode(hasText("Из буфера")).performClick()
                compose.waitUntil(5_000) { shown("Отключите VPN, чтобы восстановить копию.") }
                assertFalse(shown(TITLE))
            } finally {
                TunnelManager.autoPausedForWifi.value = false
            }

            compose.onNode(hasText("Из буфера")).performClick()
            compose.waitUntil(10_000) { shown(TITLE) }
            compose.onNode(hasText("Заменить")).performClick()
            compose.waitUntil(10_000) { !shown(TITLE) && shown("Копия восстановлена") }
            scenario.onActivity { assertEquals(listOf(Routes.settings()), it.nav.stack) }
            runBlocking { assertEquals("203.0.113.77", SettingsStore(context, ProfileScope.Fixed(0)).peer.first()) }
        }
    }

    @Test
    fun replaceRestoresTheFileAndSaysSo() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            compose.waitUntil(10_000) { shown("Главная") }
            // kept while the app runs, as an import keeps it (a fresh start drops what an earlier process kept)
            val id = PendingRestore.put(context, file)
            scenario.onActivity { it.nav.open(Routes.restoreConfirm(id)) }
            asked(scenario, id, "opened")
            compose.onNode(hasText("Заменить")).performClick()
            compose.waitUntil(10_000) { !shown(TITLE) && shown("Копия восстановлена") }
            runBlocking {
                assertEquals("203.0.113.77", SettingsStore(context, ProfileScope.Fixed(0)).peer.first())
                assertEquals(WifiUnknown.Pause, store.wifiRules.first().unknown)
            }
            assertNull(PendingRestore.get(context, id))
            compose.onNode(hasText("Главная") and isSelectable()).performClick()
        }
    }
}

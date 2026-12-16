package com.csqtt.client

import android.content.Context
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.csqtt.client.ShellTestKit.recreateFromSavedStateAlone
import com.csqtt.deploy.ssh.HostKeyChanged
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.BeforeClass
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * D1 (P3 B4a; the canvas, F-HostKeyChanged, F-HostKeyCancelled): a server that presents another SSH key than the one
 * remembered for it is a question — both fingerprints, whole — that is still there after the screen is made again;
 * «Отмена» takes no key and says so; only «Доверять новому ключу» pins a key, exactly the one shown, and the check then
 * goes on.
 */
@RunWith(AndroidJUnit4::class)
class HostKeyChangeSurvivesTest {
    companion object {
        @JvmStatic
        @BeforeClass
        fun noSystemPromptsOverTheApp() = ShellTestKit.noSystemPromptsOverTheApp()

        private const val HOST = "203.0.113.62"
        private const val OLD = "SHA256:kT3fOldOldOldOldOldOldOldOldOldOldOldOldQ9xA"
        private const val NEW = "SHA256:7Lp2NewNewNewNewNewNewNewNewNewNewNewNewmN0c"
        private const val QUESTION = "SSH-ключ сервера изменился"
    }

    @get:Rule
    val compose = createEmptyComposeRule()

    private val context: Context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val store by lazy { SettingsStore(context) }
    private val deploy get() = (context.applicationContext as CsqttApplication).owners.deploy
    private val pins by lazy { SshHostKeyStore(context) }
    private var vps = -1

    @Before
    fun aVpsWhoseKeyChanged() = runBlocking {
        vps = checkNotNull(store.saveVpsAccess(null, VpsAccess(host = HOST, sshPort = "2222", login = "root", password = "pw")))
        pins.pin(HOST, 2222, OLD)
        val found = DeployChoiceSurvivesTest.report("noble")
        // the server presents NEW until it is the pinned key
        deploy.checker = Checker { _, keys, stage, _ ->
            stage(CheckStage.Connecting, null)
            val pinned = keys.pinned(HOST, 2222)
            if (pinned != NEW) throw HostKeyChanged(HOST, 2222, pinned.orEmpty(), NEW)
            stage(CheckStage.Inspecting, RootWay.Root)
            found
        }
        deploy.form.value = null
        deploy.picked.value = vps
    }

    @After
    fun restore() = runBlocking {
        deploy.checker = EngineChecker
        deploy.cancel(vps)
        deploy.refuseKey(vps)
        deploy.picked.value = null
        store.deleteVps(vps, withProfiles = false)
        context.getSharedPreferences("ssh_known_hosts", Context.MODE_PRIVATE).edit().remove("$HOST:2222").commit()
        Unit
    }

    private fun shown(text: String, substring: Boolean = false): Boolean =
        compose.onAllNodes(hasText(text, substring = substring)).fetchSemanticsNodes().isNotEmpty()

    @Test
    fun theKeyQuestionStaysUntilAnsweredAndOnlyTheShownKeyIsTrusted() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            compose.waitUntil(15_000) { shown("Сервер") }
            compose.onNodeWithText("Сервер").performClick()
            compose.waitUntil(10_000) { shown("Проверить сервер") }
            // a VPS without a name of its own is called by its address
            assertTrue(shown("VPS · ещё не проверен"))
            compose.onNodeWithText("Проверить сервер").performScrollTo().performClick()

            // the question opens by itself, with both fingerprints whole
            compose.waitUntil(10_000) { shown("Доверять новому ключу") }
            assertTrue(shown(OLD) && shown(NEW))
            assertTrue(shown("$HOST:2222", substring = true))
            assertEquals("the question alone pins nothing", OLD, pins.pinned(HOST, 2222))
            assertTrue(File(context.filesDir, "deploy/$vps.state").isFile)

            // the screen made again: the question is still asked
            scenario.recreateFromSavedStateAlone()
            compose.waitUntil(10_000) { shown("Доверять новому ключу") }
            assertTrue(shown(OLD) && shown(NEW))

            // «Отмена»: no key is taken, and the tab says what happened
            compose.onNodeWithText("Отмена").performClick()
            compose.waitUntil(10_000) { shown("SSH-ключ не принят") }
            assertEquals(OLD, pins.pinned(HOST, 2222))
            assertTrue(shown("VPS · проверка остановлена"))

            // «Проверить снова» asks again; «Доверять новому ключу» pins the key shown, and the check goes on to its list
            compose.onNodeWithText("Проверить снова").performClick()
            compose.waitUntil(10_000) { shown("Доверять новому ключу") }
            compose.onNodeWithText("Доверять новому ключу").performClick()
            compose.waitUntil(10_000) { shown("Создать новый") }
            assertEquals(NEW, pins.pinned(HOST, 2222))
            assertTrue(shown("серверов CSQTT нет · проверено", substring = true))
            assertTrue(!shown(QUESTION))
        }
    }
}

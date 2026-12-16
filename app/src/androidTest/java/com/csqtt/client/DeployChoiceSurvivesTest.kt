package com.csqtt.client

import android.content.Context
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onLast
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.csqtt.client.ShellTestKit.recreateFromSavedStateAlone
import com.csqtt.deploy.plan.Version
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.BeforeClass
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * «Сервер» (P3 B4a; K0, §4.2 rule 9; §0 item 26): «Проверить сервер» on a VPS ends in the list of what was found, and
 * the choice it leaves waits, after the screen is made again and in a new process; on «Главная» in both layouts, over
 * «Логи» and as «!» on the tab (§0 item 26a) it is a question only until the VPS was on the screen once. «Удалить из приложения» forgets the VPS, the question with it, and
 * «Вернуть» brings the record back. The check is a report the zoo recorded: there is no VPS to sign in to.
 */
@RunWith(AndroidJUnit4::class)
class DeployChoiceSurvivesTest {
    companion object {
        @JvmStatic
        @BeforeClass
        fun noSystemPromptsOverTheApp() = ShellTestKit.noSystemPromptsOverTheApp()

        private const val HOST = "203.0.113.61"
        private const val FOUND = "CSQTT 2.5.3 · сборка SanityProtocol"
        private const val ASKED = "Проверка «Хельсинки» готова"
        private const val WAITING = "На «Сервере» ждут вашего решения"

        /** A report of the engine's own test data, from the test APK's assets. */
        internal fun report(name: String): String =
            InstrumentationRegistry.getInstrumentation().context.assets.open("fixtures/$name.report").bufferedReader().use { it.readText() }

        internal fun answering(report: String) = Checker { _, _, stage, _ ->
            stage(CheckStage.Connecting, null)
            stage(CheckStage.Elevating, null)
            stage(CheckStage.Inspecting, RootWay.Root)
            report
        }
    }

    @get:Rule
    val compose = createEmptyComposeRule()

    private val context: Context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val store by lazy { SettingsStore(context) }
    private val owners get() = (context.applicationContext as CsqttApplication).owners
    private val deploy get() = owners.deploy
    private lateinit var layoutBefore: HomeLayout
    private lateinit var carriedBefore: () -> Version
    private var vps = -1

    @Before
    fun aVpsNeverChecked() = runBlocking {
        layoutBefore = store.homeLayout.first()
        store.saveHomeLayout(HomeLayout.List)
        vps = checkNotNull(store.saveVpsAccess(null, VpsAccess(name = "Хельсинки", host = HOST, sshPort = "22", login = "root", password = "pw")))
        deploy.checker = answering(report("v253main-systemd-noble"))
        // the build under test carries 2.6.0, whatever cores the worktree's assets hold
        carriedBefore = deploy.carried
        deploy.carried = { Version(2, 6, 0) }
        deploy.form.value = null
        deploy.picked.value = vps
    }

    @After
    fun restore() = runBlocking {
        deploy.checker = EngineChecker
        deploy.carried = carriedBefore
        deploy.cancel(vps)
        deploy.picked.value = null
        deploy.form.value = null
        store.deleteVps(vps, withProfiles = false)
        store.saveHomeLayout(layoutBefore)
    }

    private fun shown(text: String, substring: Boolean = false): Boolean =
        compose.onAllNodes(hasText(text, substring = substring)).fetchSemanticsNodes().isNotEmpty()

    private fun tab(name: String) = compose.onAllNodes(hasText(name)).onLast().performClick()

    /**
     * The «Сервер» tab's «!» for what waits there, as TalkBack reads it: «Сервер, <the question's title>» while its question
     * is asked (a question's badge comes over the tab's own), else «…ждут вашего решения».
     */
    private fun waiting(): Boolean = listOf(WAITING, "Сервер, $ASKED").any {
        compose.onAllNodes(hasContentDescription(it, substring = true)).fetchSemanticsNodes().isNotEmpty()
    }

    @Test
    fun theChoiceAfterACheckIsAQuestionEverywhereUntilTheVpsIsForgotten() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            compose.waitUntil(15_000) { shown("Сервер") }
            compose.onNodeWithText("Сервер").performClick()
            // a VPS nothing is known of: its access, as stored, and the one button
            compose.waitUntil(10_000) { shown("Проверить сервер") }
            assertTrue(shown("VPS · $HOST · ещё не проверен"))
            assertTrue(shown("Проверка ничего не меняет на сервере"))
            compose.onNodeWithText("Проверить сервер").performScrollTo().performClick()

            // the list: what was found, with the actions that fit it. It ended on the screen: seen at once — nothing is asked
            // anywhere else (§0 item 26, change 3), and the tab says no «!» (§0 item 26a: «Gone once seen»)
            compose.waitUntil(10_000) { shown(FOUND) }
            assertTrue(shown("1 сервер CSQTT · проверено", substring = true))
            assertTrue(shown("Обновить") && !shown("Подключиться"))
            assertTrue(shown("Создать новый"))
            assertTrue(owners.questions.pending.value.none { it.id == DeployOwner.questionId(vps) })
            compose.waitForIdle()
            assertFalse("a check watched to its end: no «!»", waiting())

            // the screen made again from its saved state alone
            scenario.recreateFromSavedStateAlone()
            compose.waitUntil(10_000) { shown(FOUND) }

            // a new process has the file alone: an owner made over the app's files holds the same choice, seen (Q5)
            assertTrue(File(context.filesDir, "deploy/$vps.state").isFile)
            val second = Questions()
            val later = DeployOwner(second, File(context.filesDir, "deploy"), SshHostKeyStore(context), store::vpsAccess, { Version(2, 6, 0) })
            later.records(runBlocking { store.vpsEntries.first() })
            assertEquals(1, (later.states.value[vps] as VpsState.Checked).box.entries.size)
            assertTrue("seen: nothing asked in the next process", second.pending.value.isEmpty())
            tab("Главная")
            compose.waitUntil(10_000) { shown("Хельсинки") || shown("Главная") }
            assertFalse(shown(ASKED))

            // a check that ends while its VPS is not on the screen: a question on «Главная» and over «Логи», until the VPS is
            // on the screen once
            val gate = java.util.concurrent.CountDownLatch(1)
            val answer = answering(report("v253main-systemd-noble"))
            deploy.checker = Checker { access, pins, stage, opened ->
                gate.await(20, java.util.concurrent.TimeUnit.SECONDS)
                answer.check(access, pins, stage, opened)
            }
            tab("Сервер")
            compose.waitUntil(10_000) { shown(FOUND) }
            compose.onNodeWithContentDescription("Действия с VPS").performClick()
            compose.waitUntil(5_000) { shown("Проверить заново") }
            compose.onNodeWithText("Проверить заново").performClick()
            compose.waitUntil(10_000) { deploy.states.value[vps] is VpsState.Checking }
            tab("Главная")
            // the tab is left once «Сервер» no longer marks its VPS as on the screen: a check that ended before that frame was
            // seen there
            compose.waitUntil(5_000) { deploy.onScreen.value == null }
            gate.countDown()

            // «Главная», the list: the question as a card, and its button leads to the choice — after «Логи» shows it too;
            // the tab says «!» until the VPS is on the screen (§0 item 26a)
            compose.waitUntil(10_000) { shown(ASKED) }
            compose.waitUntil(5_000) { waiting() }
            assertTrue(shown("Нашёлся 1 сервер CSQTT. Что с ним сделать?"))
            tab("Логи")
            compose.waitUntil(10_000) { shown(ASKED) }
            assertTrue(shown("Выбрать"))

            // «Главная», one connection: a line and «Перейти», which leads to the choice — and the VPS is seen there
            runBlocking { store.saveHomeLayout(HomeLayout.One) }
            tab("Главная")
            compose.waitUntil(10_000) { shown("Перейти") }
            assertTrue(shown(ASKED))
            compose.onNodeWithText("Перейти").performClick()
            compose.waitUntil(10_000) { shown(FOUND) }
            compose.waitUntil(5_000) { owners.questions.pending.value.none { it.id == DeployOwner.questionId(vps) } }
            compose.waitUntil(5_000) { !waiting() }
            tab("Главная")
            compose.waitUntil(10_000) { !shown("Перейти") }
            assertFalse(shown(ASKED))
            assertFalse("seen: no «!» on any tab", waiting())
            tab("Сервер")
            compose.waitUntil(10_000) { shown(FOUND) }

            // «Удалить из приложения»: the phone forgets the sign-in, and nothing else
            compose.onNodeWithContentDescription("Действия с VPS").performClick()
            compose.waitUntil(5_000) { shown("Удалить из приложения") }
            compose.onNodeWithText("Удалить из приложения").performClick()
            compose.waitUntil(5_000) { shown("Удалить «Хельсинки» из приложения?") }
            assertTrue(shown("Логин, пароль и ключ SSH") && shown("Сервер и всё, что на нём установлено"))
            compose.onAllNodes(hasText("Удалить")).onLast().performClick()
            compose.waitUntil(10_000) { shown("VPS «Хельсинки» удалён") }
            compose.waitUntil(10_000) { !shown(FOUND) }
            assertTrue(runBlocking { store.vpsEntries.first() }.none { it.index == vps })
            compose.waitUntil(10_000) { !File(context.filesDir, "deploy/$vps.state").exists() }
            assertFalse(deploy.states.value.containsKey(vps))

            // «Вернуть»: the record is back, and nothing is known of it
            compose.onNodeWithText("Вернуть").performClick()
            compose.waitUntil(10_000) { runBlocking { store.vpsEntries.first() }.any { it.index == vps && it.name == "Хельсинки" } }
            compose.waitUntil(10_000) { deploy.states.value[vps] == VpsState.Unchecked }
        }
    }
}

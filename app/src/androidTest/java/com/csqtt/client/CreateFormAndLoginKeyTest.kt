package com.csqtt.client

import android.content.Context
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onLast
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.csqtt.deploy.plan.Version
import com.csqtt.deploy.run.Attached
import com.csqtt.deploy.run.CancelOutcome
import com.csqtt.deploy.run.Connection
import com.csqtt.deploy.run.Core
import com.csqtt.deploy.run.NameFacts
import com.csqtt.deploy.run.OutsideCheck
import com.csqtt.deploy.run.PanelAnswer
import com.csqtt.deploy.run.RunEvent
import com.csqtt.deploy.run.RunInfo
import com.csqtt.deploy.run.RunPlan
import com.csqtt.deploy.run.RunResult
import com.csqtt.deploy.run.StartOutcome
import com.csqtt.deploy.ssh.HostKeyPins
import com.csqtt.deploy.ssh.LoginKey
import com.csqtt.deploy.ssh.LoginKeyState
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
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit

/**
 * P3 B4b-2 on the device (card p3-b4b2-create; the operator, 2026-12-03): «Создать новый»'s form waits for the server
 * when a domain is typed, and says the server's answer under that field with the form left open; «Вход без пароля» saves
 * the app's key, signs in by it and drops a root login's password; «Отключить» signs in with the password asked and only
 * then takes the key off; and the key leaves the server with the VPS deleted from the app.
 */
@RunWith(AndroidJUnit4::class)
class CreateFormAndLoginKeyTest {
    companion object {
        @JvmStatic
        @BeforeClass
        fun noSystemPromptsOverTheApp() = ShellTestKit.noSystemPromptsOverTheApp()

        private const val HOST = "203.0.113.63"
        private const val PANEL_NAME = "vpn.example.net"
    }

    /** The box: a clean VPS, whose resolver puts [PANEL_NAME] elsewhere; what was done on it is kept. */
    private class Server : Opener {
        @Volatile var created: RunPlan? = null
        val lines = CopyOnWriteArrayList<String>()
        val signIns = CopyOnWriteArrayList<String>()
        @Volatile var leadsTo = listOf("198.51.100.9")
        @Volatile var note: RunEvent.Note? = null
        /** Another program holds UDP 48111. */
        @Volatile var held = false

        override fun open(access: VpsAccess, pins: HostKeyPins, stage: (CheckStage, RootWay?) -> Unit): Box {
            signIns += if (access.byKey) "key" else "password ${access.password}"
            return object : Box {
                override fun inspect(reach: List<String>): String = DeployChoiceSurvivesTest.report("noble").let { if (held) it.replace("port=68|", "port=48111|") else it }
                override fun start(runId: String, plan: RunPlan): StartOutcome = StartOutcome.Started(runId).also { if (plan.action == "create") created = plan }
                override fun attach(runId: String, onEvent: (RunEvent) -> Unit): Attached {
                    val result = RunResult("ok", "done", "", "")
                    note?.let(onEvent)
                    onEvent(RunEvent.Result(result))
                    return Attached.Done(result)
                }

                override fun cancel(runId: String): CancelOutcome = CancelOutcome.Requested
                override fun runs(): List<RunInfo> = emptyList()
                override fun keptPlan(runId: String): String? = null
                override fun readBack(id: String, fallbackHost: String): Connection =
                    Connection(HOST, 41111, 41222, null, "MainPass16chars00", "admin", "WebPass20characters0", "abcdef123456", null, panelHost = HOST)

                override fun journal(id: String): List<String> = emptyList()
                override fun names(names: List<String>): NameFacts = NameFacts(true, emptySet(), mapOf(PANEL_NAME to leadsTo))
                override val root: Boolean get() = access.login == "root"
                override fun installKey(key: LoginKey): LoginKeyState = LoginKeyState.ADDED.also { lines += "add ${key.publicBlob}" }
                override fun removeKey(publicBlob: String): LoginKeyState = LoginKeyState.REMOVED.also { lines += "remove $publicBlob" }
                override fun close() {}
            }
        }
    }

    @get:Rule
    val compose = createEmptyComposeRule()

    private val context: Context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val store by lazy { SettingsStore(context) }
    private val deploy get() = (context.applicationContext as CsqttApplication).owners.deploy
    private lateinit var carriedBefore: () -> Version
    private lateinit var coreBefore: (String) -> Core?
    private val server = Server()
    private var vps = -1

    @Before
    fun aVpsSignedInToByPassword() = runBlocking {
        vps = checkNotNull(store.saveVpsAccess(null, VpsAccess(name = "Хельсинки", host = HOST, sshPort = "22", login = "root", password = "root-pw")))
        carriedBefore = deploy.carried
        coreBefore = deploy.core
        deploy.carried = { Version(2, 6, 0) }
        deploy.core = { Core(ByteArray(8), "2.6.0") }
        deploy.outside = { OutsideCheck(udp = true, panel = PanelAnswer.Status(200)) }
        deploy.opener = server
        deploy.checker = Checker { access, pins, stage, _ -> server.open(access, pins, stage).inspect(emptyList()) }
        deploy.form.value = null
        deploy.picked.value = vps
    }

    @After
    fun restore() = runBlocking {
        deploy.checker = EngineChecker
        deploy.opener = EngineOpener
        deploy.outside = { com.csqtt.deploy.run.Outside.check(it) }
        deploy.carried = carriedBefore
        deploy.core = coreBefore
        deploy.cancel(vps)
        val until = System.nanoTime() + TimeUnit.SECONDS.toNanos(20)
        while ((deploy.active.value != null || deploy.keyWork.value?.busy == true) && System.nanoTime() < until) Thread.sleep(20)
        deploy.closeResult(vps)
        deploy.keyWork.value = null
        com.csqtt.client.ui.server.CreateDrafts.clear(vps)
        deploy.picked.value = null
        store.deleteVps(vps, withProfiles = true)
        Unit
    }

    private fun shown(text: String, substring: Boolean = false): Boolean =
        compose.onAllNodes(hasText(text, substring = substring)).fetchSemanticsNodes().isNotEmpty()

    private fun menu(row: String) {
        compose.onNode(hasContentDescription("Действия с VPS")).performClick()
        compose.waitUntil(5_000) { shown(row) }
        compose.onNodeWithText(row).performClick()
    }

    @Test
    fun aDomainTheServerRefusesIsNotStartedAndChangeOpensTheFormWithItsReason() {
        ActivityScenario.launch(MainActivity::class.java).use {
            compose.waitUntil(15_000) { shown("Сервер") }
            compose.onNodeWithText("Сервер").performClick()
            compose.waitUntil(10_000) { shown("Проверить сервер") }
            compose.onNodeWithText("Проверить сервер").performScrollTo().performClick()
            compose.waitUntil(10_000) { shown("Создать новый") }
            compose.onNodeWithText("Создать новый").performScrollTo().performClick()
            compose.waitUntil(10_000) { shown("Установить отдельно") }
            fun passwords() = com.csqtt.client.ui.server.CreateDrafts.credentials(vps)?.let { listOf(it.mainPassword, it.webUser, it.webPass) }
            val drawn = passwords()

            // the panel's address typed as a name: only the server can say where it leads — the run's first step asks, the form
            // closed at once (card p3-alone-stays, the operator: the install screen at once)
            val panel = compose.onAllNodes(hasSetTextAction())[5]
            panel.performScrollTo()
            panel.performTextClearance()
            panel.performTextInput(PANEL_NAME)
            compose.onNodeWithText("Установить отдельно").performScrollTo().performClick()
            compose.waitUntil(15_000) { shown("Домен ведёт на другой адрес (198.51.100.9)", substring = true) && shown("Изменить") }
            assertFalse("the form is gone", shown("Установить отдельно"))
            assertNull("nothing was started on the server", server.created)
            assertNull(deploy.active.value)

            // «Изменить»: the form again, with the name typed, the reason under its field, and the same passwords
            compose.onAllNodes(hasText("Изменить") and hasClickAction()).onFirst().performScrollTo().performClick()
            compose.waitUntil(10_000) { shown("Установить отдельно") }
            assertTrue(shown(PANEL_NAME))
            assertTrue("the reason, under the field", shown("Домен ведёт на другой адрес (198.51.100.9)"))
            assertEquals(drawn, passwords())

            // the panel made one only the user's own proxy reaches: the name typed before is not sent, nor asked about (the
            // review's F2) — installs, and the form closes on the way
            server.leadsTo = emptyList()
            compose.onNodeWithText("Панель только для своего прокси").performScrollTo().performClick()
            compose.onNodeWithText("Установить отдельно").performScrollTo().performClick()
            compose.waitUntil(15_000) { shown("Установлено: CSQTT 2.6.0") }
            assertFalse("the form is gone", shown("Установить отдельно"))
            assertEquals(listOf(HOST, HOST, "127.0.0.1"), listOf("panel_host", "public_ip", "web_bind").map { server.created?.values?.get(it) })
            assertEquals("the form's passwords went with the run", drawn?.first(), server.created?.secrets?.get("main_password"))
        }
    }

    /** A copy's content, as csqttPanel writes it (rust-server/backup.rs). */
    private fun content(host: String, port: Int = 46000) = """{"made_at":1766000000,"made_by":"2.6.1","server":{"host":"$host","port":$port,"web_port":46002,"cert":""},""" +
        """"store":{"main_password":"CopyMain12345678","passwords":{"a":{},"b":{},"c":{}},"groups":{"g":{}},"routing_rules":{},"ice_lock_off":true}}"""

    @Test
    fun aServerStartsFromACopyWithItsPortsAndEverybodyInIt() {
        server.held = true
        ActivityScenario.launch(MainActivity::class.java).use {
            compose.waitUntil(15_000) { shown("Сервер") }
            compose.onNodeWithText("Сервер").performClick()
            compose.waitUntil(10_000) { shown("Проверить сервер") }
            compose.onNodeWithText("Проверить сервер").performScrollTo().performClick()
            compose.waitUntil(10_000) { shown("Создать новый") }
            compose.onNodeWithText("Создать новый").performScrollTo().performClick()
            compose.waitUntil(10_000) { shown("Из резервной копии") && shown("Выбрать файл") }

            // a file from another server: its links cannot lead here, and the ports stay the ones drawn
            fun pick(host: String, port: Int = 46000): com.csqtt.deploy.run.BackupSeal.OnTheWay {
                val file = com.csqtt.deploy.run.BackupSeal.forTheWay(content(host, port).toByteArray())
                compose.runOnUiThread { com.csqtt.client.ui.server.CreateCopies.take(vps, ServerCopy.read(file.bytes)) }
                compose.waitUntil(5_000) { shown("Копия с паролем") }
                return file
            }
            fun password(text: String) {
                compose.onAllNodes(hasSetTextAction()).onLast().performTextClearance()
                compose.onAllNodes(hasSetTextAction()).onLast().performTextInput(text)
                compose.onNodeWithText("Открыть").performClick()
            }
            val other = pick("198.51.100.77")
            password("not this one")
            compose.waitUntil(10_000) { shown("Пароль не подошёл.") }
            password(other.key)
            compose.waitUntil(10_000) { shown("3 клиента, 1 группа") }
            assertTrue(shown("Ссылки из копии ведут на 198.51.100.77. После установки раздайте клиентам новые."))
            assertFalse(shown("46000"))
            compose.onNode(hasContentDescription("Убрать копию")).performScrollTo().performClick()
            compose.waitUntil(5_000) { shown("Выбрать файл") }

            // this server's own: its address and its ports as in the copy, its connection password too
            password(pick(HOST).key)
            compose.waitUntil(10_000) { shown("46000") && shown("46002") }
            assertFalse(shown("У этого сервера другой адрес"))
            assertTrue(shown("пароль подключения из копии, вход в панель новый"))
            assertTrue(shown("Из копии вернутся: 3 клиента, 1 группа и настройки сервера."))
            assertFalse("what its server let in, this one lets in", shown("старые приложения не подключатся", substring = true))

            // «На swgPanel» looked at and left: the copy is still the form's, its ports with it (the review of card p3-backup-create)
            compose.onNodeWithText("На swgPanel").performScrollTo().performClick()
            compose.waitUntil(5_000) { !shown("Из резервной копии") && !shown("Из копии вернутся", substring = true) }
            compose.onNodeWithText("Отдельно").performScrollTo().performClick()
            compose.waitUntil(5_000) { shown("Из копии вернутся", substring = true) }
            assertTrue(shown("46000") && shown("46002"))

            // a port of the copy that another program holds: said, and once the program is stopped «Установить» goes with no new check
            compose.onNode(hasContentDescription("Убрать копию")).performScrollTo().performClick()
            password(pick(HOST, 48111).key)
            compose.waitUntil(10_000) { shown("Порт 48111 занят другой программой.", substring = true) }
            server.held = false

            server.note = RunEvent.Note("Сертификат панели здесь другой", "Подробности.")
            compose.onNodeWithText("Установить отдельно").performScrollTo().performClick()
            compose.waitUntil(15_000) { shown("Сертификат панели здесь другой. Подробности.") }
            val created = checkNotNull(server.created)
            assertEquals(listOf("1", "48111", "46002"), listOf("backup", "udp", "web").map { created.values[it] })
            val way = ServerCopy.read(checkNotNull(created.backup)) as ServerCopy.Read.Locked
            assertEquals(content(HOST, 48111), String((way.open(created.secrets.getValue("backup_key")) as ServerCopy.Read.Opened).copy.content))
        }
    }

    @Test
    fun passwordlessLoginGoesOnAndOffAndLeavesTheServerWithTheVps() {
        ActivityScenario.launch(MainActivity::class.java).use {
            compose.waitUntil(15_000) { shown("Сервер") }
            compose.onNodeWithText("Сервер").performClick()
            compose.waitUntil(10_000) { compose.onAllNodes(hasContentDescription("Действия с VPS")).fetchSemanticsNodes().isNotEmpty() }
            // while «Доступ по SSH» is the VPS's body, no key row: the form would write its sign-in back (the review's F1)
            compose.onNode(hasContentDescription("Действия с VPS")).performClick()
            compose.waitUntil(5_000) { shown("Проверить заново") }
            assertFalse(shown("Вход без пароля"))
            androidx.test.espresso.Espresso.pressBack()
            compose.waitUntil(5_000) { !shown("Проверить заново") }
            compose.onNodeWithText("Проверить сервер").performScrollTo().performClick()
            compose.waitUntil(10_000) { shown("Создать новый") }

            // on: a root login's password goes, once the key signed in by itself
            menu("Вход без пароля")
            compose.waitUntil(5_000) { shown("Пароль root на телефоне: больше не нужен") }
            compose.onNodeWithText("Включить").performClick()
            compose.waitUntil(15_000) { runBlocking { store.vpsAccess(vps) }!!.appKeyPub.isNotEmpty() }
            val on = runBlocking { store.vpsAccess(vps) }!!
            assertTrue(on.byKey)
            assertEquals("", on.password)
            assertEquals(listOf("add ${on.appKeyPub}"), server.lines)
            assertEquals("the key's work: by the password, then by the key alone", listOf("password root-pw", "key"), server.signIns.takeLast(2))
            assertTrue(runBlocking { store.vpsEntries.first() }.single { it.index == vps }.appKey)
            // the access form saved as it stands keeps the key the app's; another key makes it the user's own
            runBlocking { store.saveVpsAccess(vps, on) }
            assertTrue(runBlocking { store.vpsAccess(vps) }!!.appKeyPub.isNotEmpty())

            // off: the root password asked, signed in with, and only then the key's line taken off
            compose.waitUntil(10_000) { !shown("Пароль root на телефоне: больше не нужен") }
            menu("Отключить вход без пароля")
            compose.waitUntil(5_000) { shown("Пароль root") }
            compose.onAllNodes(hasSetTextAction()).onLast().performTextInput("new-root-pw")
            compose.onNodeWithText("Отключить").performClick()
            compose.waitUntil(15_000) { runBlocking { store.vpsAccess(vps) }!!.appKeyPub.isEmpty() }
            val off = runBlocking { store.vpsAccess(vps) }!!
            assertFalse(off.byKey)
            assertEquals("new-root-pw", off.password)
            assertEquals("remove ${on.appKeyPub}", server.lines.last())
            assertEquals("password new-root-pw", server.signIns.last())

            // on again, then the VPS deleted from the app: the key's line goes first, and the record with it
            compose.waitUntil(10_000) { !shown("Пароль root") }
            menu("Вход без пароля")
            compose.waitUntil(5_000) { shown("Включить") }
            compose.onNodeWithText("Включить").performClick()
            compose.waitUntil(15_000) { runBlocking { store.vpsAccess(vps) }!!.appKeyPub.isNotEmpty() }
            val again = runBlocking { store.vpsAccess(vps) }!!.appKeyPub
            compose.waitUntil(10_000) { !shown("Включить") }
            menu("Удалить из приложения")
            compose.waitUntil(5_000) { shown("На сервере уберётся только ключ приложения", substring = true) }
            compose.onAllNodes(hasText("Удалить")).onLast().performClick()
            compose.waitUntil(15_000) { runBlocking { store.vpsAccess(vps) } == null }
            assertEquals("remove $again", server.lines.last())
        }
    }
}

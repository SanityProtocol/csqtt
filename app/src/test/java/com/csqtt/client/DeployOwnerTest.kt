package com.csqtt.client

import com.csqtt.deploy.ssh.HostKeyChanged
import com.csqtt.deploy.ssh.HostKeyPins
import com.csqtt.deploy.ssh.PrivilegeError
import com.csqtt.deploy.ssh.PrivilegeFailure
import com.csqtt.deploy.ssh.SshError
import com.csqtt.deploy.ssh.SshFailure
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.Closeable
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * The deploy's owner (P3 B4a): a check ends in a question that is there again after the process died (rule 9), a
 * changed host key is asked about and only the key that was shown is ever trusted, a failed or cancelled check keeps
 * nothing, and what was kept for a VPS goes with its record.
 */
class DeployOwnerTest {
    private val dir = kotlin.io.path.createTempDirectory("csqtt-deploy").toFile()
    private val questions = Questions()
    private val pins = Pins()
    private val log = Lines()
    private val record = VpsEntry(3, "Хельсинки", "203.0.113.5", 22, "deploy", byKey = true, profiles = emptyList())
    private val access = VpsAccess(name = "Хельсинки", host = "203.0.113.5", sshPort = "22", login = "deploy", byKey = true,
        password = "sudo-secret-word", privateKey = "PRIVATE-KEY-TEXT", keyPassphrase = "key-pass-phrase",
    )

    @After
    fun clean() {
        dir.deleteRecursively()
    }

    private class Pins : HostKeyPins {
        val kept = HashMap<String, String>()
        override fun pinned(host: String, port: Int): String? = kept["$host:$port"]
        override fun pin(host: String, port: Int, fingerprint: String) {
            kept["$host:$port"] = fingerprint
        }
    }

    private class Lines : DeployLog {
        val all = ArrayList<String>()
        override fun begin(line: String) = all.add(line).let {}
        override fun info(line: String) = all.add(line).let {}
        override fun ok(line: String) = all.add(line).let {}
        override fun error(line: String) = all.add("ERR $line").let {}
    }

    /** An owner whose check runs to its end inside [DeployOwner.check]: what a process of the app holds, from [dir]. */
    private fun owner(scope: CoroutineScope = CoroutineScope(Dispatchers.Unconfined), check: Checker): DeployOwner =
        DeployOwner(questions, dir, pins, { access }, { Reports.CARRIED }, log, scope, now = { Reports.NOW * 1000 })
            .also {
                it.checker = check
                it.records(listOf(record))
            }

    private fun answering(report: String) = Checker { _, _, stage, _ ->
        stage(CheckStage.Connecting, null)
        stage(CheckStage.Elevating, null)
        stage(CheckStage.Inspecting, RootWay.Sudo)
        report
    }

    private val stateFile get() = File(dir, "3.state")
    private fun question() = questions.pending.value.singleOrNull { it.id == "deploy:3" }

    @Test
    fun `a check that finds servers ends in the list and a question, and both are there after the process died`() {
        val first = owner(check = answering(Reports.fixture("v253main-systemd-noble")))
        assertEquals(VpsState.Unchecked, first.states.value[3])
        assertTrue(first.ready.value)
        first.check(3)

        val checked = first.states.value[3] as VpsState.Checked
        assertEquals(1, checked.box.entries.size)
        assertEquals(Reports.NOW, checked.atSeconds)
        assertFalse(first.busy.value)
        assertEquals(
            Question(
                "deploy:3", QuestionPlace.Server, "Проверка «Хельсинки» готова", "Нашёлся 1 сервер CSQTT. Что с ним сделать?", "Перейти",
                // the notice's rows: the VPS is its header (card p3-notices-look, the review's F2)
                notice = "Проверка готова" to "Нашёлся 1 сервер CSQTT. Что с ним сделать?",
            ),
            question(),
        )
        assertTrue(stateFile.isFile)
        assertEquals("Проверка сервера 203.0.113.5", log.all.first())
        assertTrue(log.all.toString(), "Найдено серверов CSQTT: 1 · проблем сервера: 0" in log.all)
        for (secret in listOf(access.password, access.privateKey, access.keyPassphrase)) {
            assertFalse("nothing of the sign-in is kept with the choice", stateFile.readText().contains(secret))
        }

        // another process: nothing in memory, the file alone
        questions.settle("deploy:3")
        val second = owner(check = Checker { _, _, _, _ -> error("no check was asked for") })
        val restored = second.states.value[3] as VpsState.Checked
        assertEquals(checked.box.report, restored.box.report)
        assertEquals("the ports the check named are the ones kept", checked.box.draft, restored.box.draft)
        assertEquals(Reports.NOW, restored.atSeconds)
        assertEquals("Проверка «Хельсинки» готова", question()?.title)
    }

    @Test
    fun `a list an older app kept with no proposal offers a new server once this one can make it`() {
        // 2.6.1 item 11: 2.6.0 kept a VPS under a 10.0.0.0/8 route with no proposal; the update alone brings «Создать новый»
        owner(check = answering(Reports.report(more = listOf("CSQTT_INV|route|dst=10.0.0.0/8|dev=eth1|table=main")))).check(3)
        stateFile.writeText(stateFile.readText().lines().filterNot { it.startsWith("draft_") }.joinToString("\n"))
        val restored = owner(check = Checker { _, _, _, _ -> error("no check was asked for") }).states.value[3] as VpsState.Checked
        assertTrue(restored.box.canCreate)
        assertEquals("172.16.77.0/24", restored.box.draft?.subnet)
        assertEquals(Reports.NOW, restored.atSeconds)
    }

    @Test
    fun `the question follows the VPS's name, and goes with its record`() {
        val owner = owner(check = answering(Reports.report()))
        owner.check(3)
        assertEquals("Серверов CSQTT на нём нет. Можно создать новый.", question()?.text)
        owner.records(listOf(record.copy(name = "")))
        assertEquals("Проверка 203.0.113.5 готова", question()?.title)

        // the record signs in somewhere else now (a backup restored over it): what was found is not that VPS's
        owner.records(listOf(record.copy(host = "198.51.100.9")))
        assertEquals(VpsState.Unchecked, owner.states.value[3])
        assertNull(question())
        assertFalse(stateFile.exists())
        owner.check(3)
        assertTrue(owner.states.value[3] is VpsState.Checked)

        owner.records(emptyList())
        assertNull(question())
        assertFalse(stateFile.exists())
        assertTrue(owner.states.value.isEmpty())
        // the record back («Вернуть»): nothing is known of it
        owner.records(listOf(record))
        assertEquals(VpsState.Unchecked, owner.states.value[3])
    }

    @Test
    fun `a state kept for a record the store no longer has is dropped at the start`() {
        owner(check = answering(Reports.report())).check(3)
        assertTrue(stateFile.isFile)
        questions.settle("deploy:3")
        val later = DeployOwner(questions, dir, pins, { access }, { Reports.CARRIED }, log, CoroutineScope(Dispatchers.Unconfined))
        later.records(emptyList())
        assertFalse(stateFile.exists())
        assertNull(question())
    }

    @Test
    fun `a failed check keeps nothing, and takes the place of an older question`() {
        var answer: () -> String = { Reports.report(more = Reports.ours("0a1b2c", 1)) }
        val owner = owner(check = Checker { _, _, stage, _ ->
            stage(CheckStage.Connecting, null)
            answer()
        })
        owner.check(3)
        assertTrue(owner.states.value[3] is VpsState.Checked)

        answer = {
            // the older choice is gone from the moment the new check starts: a process that dies during it does not
            // come back with a list from before
            assertFalse("kept while the new check runs", stateFile.exists())
            assertNull(question())
            throw SshError(SshFailure.AUTH, "sign in as deploy: Exhausted available authentication methods")
        }
        owner.check(3)
        val failed = owner.states.value[3] as VpsState.Failed
        assertEquals(SshFailure.AUTH, failed.progress.ssh)
        assertEquals("deploy@203.0.113.5:22", failed.progress.login)
        assertNull("a question about the older inspection does not stand beside the failure", question())
        assertFalse(stateFile.exists())
        assertFalse(owner.busy.value)
        assertTrue(log.all.last(), log.all.last().startsWith("ERR deploy@203.0.113.5:22 отверг пароль или ключ"))

        answer = { throw PrivilegeError(PrivilegeFailure.SUDO_PASSWORD_WRONG, "sudo: 1 incorrect password attempt") }
        owner.check(3)
        assertEquals(PrivilegeFailure.SUDO_PASSWORD_WRONG, (owner.states.value[3] as VpsState.Failed).progress.privilege)

        // the sign-in cut short: no refused password, and no server that does not answer
        for ((cut, words) in listOf(SshFailure.TIMEOUT to "Сервер не ответил вовремя", SshFailure.CLOSED to "Соединение оборвалось")) {
            answer = { throw SshError(cut, "sign in as deploy: Exhausted available authentication methods", signingIn = true) }
            owner.check(3)
            val short = (owner.states.value[3] as VpsState.Failed).progress
            assertNull(short.ssh)
            assertEquals(cut to CheckStage.Connecting, short.lost to short.stage)
            assertTrue(log.all.last(), log.all.last().startsWith("ERR $words"))
        }
        // a login that is refused in the sign-in is said as ever
        answer = { throw SshError(SshFailure.AUTH, "sign in as deploy: Exhausted available authentication methods", signingIn = true) }
        owner.check(3)
        assertEquals(SshFailure.AUTH, (owner.states.value[3] as VpsState.Failed).progress.ssh)

        // the session lost after the sign-in: the server had answered, and it is said where the check stood
        answer = { throw SshError(SshFailure.TIMEOUT, "the command ran past its deadline") }
        val lost = owner(check = Checker { _, _, stage, _ ->
            stage(CheckStage.Connecting, null)
            stage(CheckStage.Elevating, null)
            stage(CheckStage.Inspecting, RootWay.Root)
            answer()
        })
        lost.check(3)
        val cut = (lost.states.value[3] as VpsState.Failed).progress
        assertNull(cut.ssh)
        assertEquals(SshFailure.TIMEOUT, cut.lost)
        assertEquals(CheckStage.Inspecting, cut.stage)
        assertTrue(log.all.last(), log.all.last().startsWith("ERR Сервер не ответил вовремя"))

        // a report cut short is no shorter truth
        answer = { Reports.report().lines().dropLast(2).joinToString("\n") }
        owner.check(3)
        assertTrue((owner.states.value[3] as VpsState.Failed).progress.broken)

        // a stop with nothing installed: the check's failure, on its row; with a server found the list opens
        answer = { Reports.debian10() }
        owner.check(3)
        val stopped = owner.states.value[3] as VpsState.Failed
        assertEquals(CheckStage.Ended, stopped.progress.stage)
        assertFalse(stopped.progress.box!!.opensList)
        assertNull(question())
        answer = { Reports.debian10(Reports.ours("0a1b2c", 1)) }
        owner.check(3)
        assertTrue(owner.states.value[3] is VpsState.Checked)
        assertFalse((owner.states.value[3] as VpsState.Checked).box.canCreate)
    }

    @Test
    fun `a changed host key is a question that outlives the process, and only the key that was shown is trusted`() {
        pins.pin("203.0.113.5", 22, "SHA256:old")
        var changed = true
        val check = Checker { _, _, stage, _ ->
            stage(CheckStage.Connecting, null)
            if (changed) throw HostKeyChanged("203.0.113.5", 22, "SHA256:old", "SHA256:new")
            Reports.report()
        }
        owner(check = check).check(3)
        assertEquals("SSH-ключ сервера изменился", question()?.title)
        // the notice's rows leave the address to the header, where a VPS with no name shows it (card p3-notices-look, V2)
        assertFalse(question()?.notice.toString(), question()?.notice?.toList().orEmpty().any { "203.0.113.5" in it })
        assertEquals("the question alone pins nothing", "SHA256:old", pins.kept["203.0.113.5:22"])

        questions.settle("deploy:3")
        val second = owner(check = check)
        assertEquals(VpsState.KeyChanged("203.0.113.5", 22, "SHA256:old", "SHA256:new"), second.states.value[3])
        assertEquals("Ответить", question()?.action)

        // «Отмена»: the key is not taken, and the question no longer stands
        second.refuseKey(3)
        assertEquals(VpsState.KeyRefused, second.states.value[3])
        assertNull(question())
        assertFalse(stateFile.exists())
        assertEquals("SHA256:old", pins.kept["203.0.113.5:22"])

        // asked again, «Доверять новому ключу»: the key shown is pinned, and the check goes on
        second.check(3)
        assertTrue(second.states.value[3] is VpsState.KeyChanged)
        changed = false
        second.trustKey(3)
        assertEquals("SHA256:new", pins.kept["203.0.113.5:22"])
        assertTrue(second.states.value[3] is VpsState.Checked)
        // an answer with no question standing pins nothing
        pins.kept.clear()
        second.trustKey(3)
        assertTrue(pins.kept.isEmpty())
    }

    @Test
    fun `a cancelled check closes its session, keeps nothing and tells of no failure`() {
        val entered = CountDownLatch(1)
        val closed = CountDownLatch(1)
        val ended = CountDownLatch(1)
        val owner = owner(scope = CoroutineScope(Dispatchers.IO)) { _, _, stage, opened ->
            stage(CheckStage.Connecting, null)
            opened(Closeable { closed.countDown() })
            stage(CheckStage.Elevating, null)
            entered.countDown()
            // the session is closed under the check: the engine's call ends in an error
            closed.await(10, TimeUnit.SECONDS)
            opened(null)
            ended.countDown()
            throw SshError(SshFailure.CLOSED, "the session was closed")
        }
        owner.check(3)
        assertTrue(entered.await(10, TimeUnit.SECONDS))
        assertTrue(owner.busy.value)
        assertEquals(CheckStage.Elevating, (owner.states.value[3] as VpsState.Checking).progress.stage)
        // a second «Проверить» while one runs starts nothing
        owner.check(3)

        owner.cancel(3)
        assertEquals(VpsState.Unchecked, owner.states.value[3])
        assertFalse(owner.busy.value)
        assertTrue(ended.await(10, TimeUnit.SECONDS))
        Thread.sleep(200)
        assertEquals(VpsState.Unchecked, owner.states.value[3])
        assertTrue(log.all.toString(), log.all.none { it.startsWith("ERR") })
        assertEquals("Проверка отменена", log.all.last())
        assertFalse(stateFile.exists())
    }

    @Test
    fun `a check cancelled before its session was open closes that session the moment it opens`() {
        val connecting = CountDownLatch(1)
        val cancelled = CountDownLatch(1)
        val closed = CountDownLatch(1)
        val owner = owner(scope = CoroutineScope(Dispatchers.IO)) { _, _, stage, opened ->
            stage(CheckStage.Connecting, null)
            connecting.countDown()
            // the connection is still being made when «Отменить проверку» is tapped
            cancelled.await(10, TimeUnit.SECONDS)
            opened(Closeable { closed.countDown() })
            stage(CheckStage.Elevating, null)
            Reports.report()
        }
        owner.check(3)
        assertTrue(connecting.await(10, TimeUnit.SECONDS))
        owner.cancel(3)
        cancelled.countDown()
        assertTrue("the session a cancelled check opens is closed at once", closed.await(10, TimeUnit.SECONDS))
        Thread.sleep(200)
        assertEquals(VpsState.Unchecked, owner.states.value[3])
        assertEquals("nothing is said of a check after its cancel", "Проверка отменена", log.all.last())
        assertFalse(stateFile.exists())
    }

    @Test
    fun `a record that lacks what its login signs in with is not dialled - its access form opens`() {
        var dialled = 0
        fun owner(access: VpsAccess) = DeployOwner(questions, dir, pins, { access }, { Reports.CARRIED }, log, CoroutineScope(Dispatchers.Unconfined))
            .also {
                it.checker = Checker { _, _, _, _ -> dialled++; Reports.report() }
                it.records(listOf(record))
            }
        // a password login with no password kept (an older form's half-filled slot): classic refused before connecting
        val noPassword = owner(access.copy(byKey = false, password = ""))
        noPassword.check(3)
        assertEquals(0, dialled)
        assertEquals(VpsState.Unchecked, noPassword.states.value[3])
        assertEquals("3", noPassword.form.value)
        assertFalse(noPassword.busy.value)
        val noKey = owner(access.copy(byKey = true, privateKey = " "))
        noKey.check(3)
        assertEquals(0, dialled)
        assertEquals("3", noKey.form.value)
        // a key login needs no password: sudo's is asked for only where sudo asks
        val keyOnly = owner(access.copy(byKey = true, password = ""))
        keyOnly.check(3)
        assertEquals(1, dialled)
        assertNull(keyOnly.form.value)
    }

    @Test
    fun `a record stored a moment ago is checked before the store's list has named it`() {
        val owner = DeployOwner(questions, dir, pins, { access }, { Reports.CARRIED }, log, CoroutineScope(Dispatchers.Unconfined), now = { Reports.NOW * 1000 })
        owner.checker = answering(Reports.report())
        owner.records(emptyList())
        owner.check(3)
        assertTrue(owner.states.value[3] is VpsState.Checked)
        assertEquals("Проверка «Хельсинки» готова", question()?.title)
        // the list that names it changes nothing of what the check found
        owner.records(listOf(record))
        assertTrue(owner.states.value[3] is VpsState.Checked)
        assertTrue(stateFile.isFile)
    }
}

package com.csqtt.client

import com.csqtt.deploy.inspect.Finding
import com.csqtt.deploy.inspect.Level
import com.csqtt.deploy.inspect.Verdict
import com.csqtt.deploy.plan.Version
import com.csqtt.deploy.ssh.PrivilegeFailure
import com.csqtt.deploy.ssh.SshFailure
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** The inspection's reports the zoo recorded (the engine's own test data), and boxes put together from them. */
internal object Reports {
    val CARRIED = Version(2, 6, 0)
    const val NOW = 1_795_501_700L

    fun fixture(name: String): String =
        File("../deploy/src/test/resources/com/csqtt/deploy/inspect/fixtures/$name.report").readText()

    /** [base]'s lines, each changed by [edit] (null: dropped), with [more] after them and the end line counted again. */
    fun report(base: String = "noble", more: List<String> = emptyList(), edit: (String) -> String? = { it }): String {
        val lines = fixture(base).lines().filter { it.startsWith("CSQTT_") && !it.startsWith("CSQTT_END") }.mapNotNull(edit) + more
        return lines.joinToString("\n") + "\nCSQTT_END|${lines.size}\n"
    }

    /** What is left of a server of ours that was removed with its base kept. */
    fun leftover(id: String): List<String> = listOf("CSQTT_INV|store|dir=/var/lib/sanityprotocol/csqtt/$id|files=csqtt.db,env,unit.saved,manifest.json|" +
        "lock=none|schema=table:client_groups|env_keys=CSQTT_WEB_PASS|public_ip=|domain=|kept_flags=--listen 0.0.0.0:41111 --web-port 41222 " +
        "--config-dir /var/lib/sanityprotocol/csqtt/$id --instance sqc-$id --iface sqc1 --instance-slot 1|kept_release=2.6.0-0a1b2c3d")

    /** An instance of ours, as the engine's own tests write one: its unit, its binary, its store. */
    fun ours(id: String, slot: Int, state: String = "active", version: String = "2.6.0", clients: Int? = null, title: String = ""): List<String> = listOf(
        "CSQTT_INV|exe|sha=${id}0000000000000000000000000000000000000000000000000000000000|path=/opt/sanityprotocol/csqtt/$id/current/csqtt-server|" +
            "size=1|label=v$version|caption=1|startup=$version|swg=1|mrtt=0",
        "CSQTT_INV|bin|path=/opt/sanityprotocol/csqtt/$id/current/csqtt-server|sha=${id}0000000000000000000000000000000000000000000000000000000000",
        "CSQTT_INV|unit|id=sanity-csqtt-$id.service|load=loaded|active=$state|sub=${if (state == "active") "running" else "dead"}|" +
            "result=success|status=0|restarts=${if (state == "activating") 7 else 0}|pid=0|file_state=enabled|" +
            "fragment=/etc/systemd/system/sanity-csqtt-$id.service|exec=/opt/sanityprotocol/csqtt/$id/current/csqtt-server|exec_ok=1|" +
            "flags=--listen 0.0.0.0:4${slot}111 --web-port 4${slot}222 --config-dir /var/lib/sanityprotocol/csqtt/$id --instance sqc-$id " +
            "--iface sqc$slot --instance-slot $slot|pre=|pre_status=|env=",
        "CSQTT_INV|store|dir=/var/lib/sanityprotocol/csqtt/$id|files=csqtt.db,env,manifest.json|lock=none|schema=table:client_groups|" +
            "env_keys=CSQTT_WEB_PASS|public_ip=|domain=" + (clients?.let { "|clients=$it" } ?: "") +
            (if (title.isEmpty()) "" else "|title=" + com.csqtt.deploy.inspect.ServerTitle.encode(title)),
    )

    fun box(report: String): ServerBox = checkNotNull(ServerBox.checked(report, CARRIED, NOW)) { "the report is not whole" }

    /** The same box on Debian 10: a system no new server is put on. */
    fun debian10(more: List<String> = emptyList()): String = report(more = more) { line ->
        if (line.startsWith("CSQTT_PRE|os|")) "CSQTT_PRE|os|id=debian|version=10|like=|name=Debian GNU/Linux 10 (buster)|kernel=4.19.0" else line
    }
}

class ServerCheckTest {
    private val login = "deploy@198.51.100.20:22"

    private fun rows(progress: CheckProgress) = checkRows(progress).map { Triple(it.id, it.state, it.fact) }

    @Test
    fun `the first two rows turn one after the other, the inspection's four together`() {
        val connecting = checkRows(CheckProgress(login, byKey = true, CheckStage.Connecting))
        assertEquals(listOf(RowState.Active) + List(5) { RowState.Pending }, connecting.map { it.state })
        assertEquals(CheckRowId.entries, connecting.map { it.id })

        val elevating = checkRows(CheckProgress(login, byKey = true, CheckStage.Elevating))
        assertEquals(listOf(RowState.Done, RowState.Active) + List(4) { RowState.Pending }, elevating.map { it.state })
        assertEquals("$login · ключ", elevating[0].fact)

        val inspecting = checkRows(CheckProgress(login, byKey = false, CheckStage.Inspecting, root = RootWay.Sudo))
        assertEquals(listOf(RowState.Done, RowState.Done) + List(4) { RowState.Active }, inspecting.map { it.state })
        assertEquals("$login · пароль", inspecting[0].fact)
        assertEquals("через sudo", inspecting[1].fact)
    }

    @Test
    fun `a failure is said on its own row, and the rows after it never started`() {
        val refused = CheckProgress(login, byKey = false, CheckStage.Connecting, ssh = SshFailure.AUTH)
        assertTrue(refused.failed)
        assertEquals(
            listOf(Triple(CheckRowId.Ssh, RowState.Failed, "$login отверг пароль или ключ")) +
                CheckRowId.entries.drop(1).map { Triple(it, RowState.Pending, null) },
            rows(refused),
        )
        assertTrue(checkHelp(refused)!!.startsWith("Повторять сами не будем"))
        assertTrue(checkAsksForAccess(refused))

        val sudo = CheckProgress(login, byKey = true, CheckStage.Elevating, privilege = PrivilegeFailure.SUDO_PASSWORD_NEEDED)
        assertEquals(RowState.Done, checkRows(sudo)[0].state)
        assertEquals(Triple(CheckRowId.Root, RowState.Failed, "sudo просит пароль"), rows(sudo)[1])
        assertEquals(List(4) { RowState.Pending }, checkRows(sudo).drop(2).map { it.state })
        assertTrue(checkAsksForAccess(sudo))

        val cut = CheckProgress(login, byKey = true, CheckStage.Ended, root = RootWay.Root, broken = true)
        assertEquals(Triple(CheckRowId.System, RowState.Failed, "Сервер ответил не полностью"), rows(cut)[2])
        assertEquals(listOf(RowState.Done, RowState.Done), checkRows(cut).take(2).map { it.state })
        assertFalse("the sign-in worked: the access is not what to change", checkAsksForAccess(cut))
        assertNotNull(checkHelp(cut))
    }

    @Test
    fun `a session lost after the sign-in is said where the check stood, never as a server that does not answer`() {
        // cut in the sign-in itself: on its own row, and no word of a server that is off or of a password to correct
        val signIn = CheckProgress(login, byKey = false, CheckStage.Connecting, lost = SshFailure.TIMEOUT)
        assertTrue(signIn.failed)
        assertEquals(listOf(RowState.Failed) + List(5) { RowState.Pending }, checkRows(signIn).map { it.state })
        assertEquals("Сервер не ответил вовремя", checkRows(signIn)[0].fact)
        assertEquals("Сервер занят или связь с ним медленная. Проверьте снова.", checkHelp(signIn))
        assertFalse(checkAsksForAccess(signIn))
        val sudo = CheckProgress(login, byKey = true, CheckStage.Elevating, lost = SshFailure.CLOSED)
        assertTrue(sudo.failed)
        assertEquals(
            listOf(RowState.Done, RowState.Failed) + List(4) { RowState.Pending }, checkRows(sudo).map { it.state },
        )
        assertEquals("Соединение оборвалось", checkRows(sudo)[1].fact)
        val inspecting = CheckProgress(login, byKey = true, CheckStage.Inspecting, root = RootWay.Sudo, lost = SshFailure.TIMEOUT)
        assertEquals(
            listOf(RowState.Done, RowState.Done, RowState.Failed) + List(3) { RowState.Pending }, checkRows(inspecting).map { it.state },
        )
        assertEquals("через sudo", checkRows(inspecting)[1].fact)
        assertEquals("Сервер не ответил вовремя", checkRows(inspecting)[2].fact)
        // the server answered and was signed in to: it is neither «выключен» nor to be reached by another access
        assertFalse(checkHelp(inspecting)!!.contains("выключен"))
        assertFalse(checkAsksForAccess(inspecting))
        assertFalse(checkAsksForAccess(sudo))
    }

    @Test
    fun `a box problem is said in words, with no English of the engine's inside them`() {
        for (code in listOf("B10", "B11", "B14", "B15", "B17", "B20", "B21", "B23", "B24", "S1")) {
            val (title, text) = ServerTexts.issue(com.csqtt.deploy.plan.BoxIssue(code, "UDP 46000 held by nginx did not finish", false, "csqtt-docker-prereq.service"))
            assertFalse("$code: $text", text.contains("held by") || text.contains("did not finish") || text.startsWith(code))
            assertTrue(code, title.isNotEmpty() && text.isNotEmpty())
        }
        // one the engine learns to name later is told by its code, never by a sentence that is not ours
        assertEquals("Код B99", ServerTexts.issue(com.csqtt.deploy.plan.BoxIssue("B99", "something new", false)).second)
    }

    @Test
    fun `who holds csqtt1 beside an old server is said by name, with what to do`() {
        fun said(detail: String) = ServerTexts.issue(com.csqtt.deploy.plan.BoxIssue("B17", detail, false))
        val swg = said("csqtt1 held by swgPanel (/opt/swg-csqtt/csqtt1/csqtt); the stock server may delete it at its next start")
        assertTrue(swg.first, swg.first.contains("swgPanel") && swg.second.contains("сервер swgPanel"))
        // the engine's own report of such a box, to the words
        val python = Reports.box(Reports.fixture("v253main-systemd-noble+B17")).issues.single { it.code == "B17" }.let(ServerTexts::issue)
        assertEquals("Интерфейс csqtt1 занят программой python3", python.first)
        assertEquals("Интерфейс csqtt1 занят другой программой", said("").first)
        val mrtt = said("csqtt1 held by python3 (/usr/bin/python3); the MRTT beta may delete it at its next start").second
        assertTrue(mrtt, "может удалить" in mrtt && "удалите" !in mrtt)
        for ((_, text) in listOf(swg, python, said(""))) {
            assertTrue(text, text.contains("удалите его ниже") && !Regex("[0-9]\\.[0-9]").containsMatchIn(text))
        }
    }

    @Test
    fun `at its end each row says its own result`() {
        val box = Reports.box(Reports.report())
        val done = checkRows(CheckProgress(login, byKey = true, CheckStage.Ended, root = RootWay.Root, box = box))
        assertEquals(List(6) { RowState.Done }, done.map { it.state })
        assertEquals("root", done[1].fact)
        assertEquals("Ubuntu 24.04 · x86_64 · свободно 12 ГБ", done[2].fact)
        assertEquals("не найдено", done[3].fact)
        val draft = checkNotNull(box.draft)
        assertEquals("UDP ${draft.udpPort} · панель ${draft.webPort}", done[4].fact)
        assertEquals("в порядке", done[5].fact)
    }

    @Test
    fun `a stop with nothing installed fails the check on its row, with what to do`() {
        val box = Reports.box(Reports.debian10())
        assertFalse(box.opensList)
        val progress = CheckProgress(login, byKey = false, CheckStage.Ended, root = RootWay.Root, box = box)
        assertTrue(progress.failed)
        val rows = checkRows(progress)
        assertEquals(RowState.Failed, rows[2].state)
        assertEquals("Debian GNU/Linux 10 (buster) не поддерживается", rows[2].fact)
        assertEquals(listOf(RowState.Done, RowState.Done, RowState.Failed, RowState.Done, RowState.Done, RowState.Done), rows.map { it.state })
        assertTrue(checkHelp(progress)!!.contains("Обновите систему"))
        assertFalse(checkAsksForAccess(progress))
    }

    @Test
    fun `a stop for a new server with servers found opens the list all the same`() {
        // the operator, 2026-12-02: what is installed is acted on whatever stops a new install, as the engine has it
        val box = Reports.box(Reports.debian10(Reports.ours("0a1b2c", 1)))
        assertEquals(1, box.entries.size)
        assertTrue(box.opensList)
        assertFalse("no new server on such a system", box.canCreate)
        assertTrue("nothing stops an update of what is there", box.coreStops.isEmpty())
        assertFalse(CheckProgress(login, byKey = false, CheckStage.Ended, box = box).failed)

        val clean = Reports.box(Reports.report(more = Reports.ours("0a1b2c", 1)))
        assertTrue(clean.opensList)
        assertTrue(clean.canCreate)
    }

    @Test
    fun `every finding has its row, and every stop its own words`() {
        for (finding in Finding.entries) assertNotNull(ServerTexts.rowOf(finding))
        assertEquals(CheckRowId.Root, ServerTexts.rowOf(Finding.NOT_ROOT))
        assertEquals(CheckRowId.System, ServerTexts.rowOf(Finding.DISK_LOW))
        assertEquals(CheckRowId.Ports, ServerTexts.rowOf(Finding.PORT80_TAKEN))
        assertEquals(CheckRowId.Environment, ServerTexts.rowOf(Finding.TUN_DEVICE_MISSING))
        for (finding in Finding.entries.filter { it.level == Level.FAIL }) {
            val said = ServerTexts.stop(Verdict(finding, "x"))
            assertFalse("$finding is named by its code", said.fact.startsWith(finding.name))
            assertTrue("$finding says nothing to do", said.help.isNotEmpty())
        }
        assertEquals("Мало места на диске: свободно 120 МБ", ServerTexts.stop(Verdict(Finding.DISK_LOW, "120 MB free")).fact)
        for (kind in SshFailure.entries) assertTrue("$kind", ServerTexts.ssh(kind, login).help.isNotEmpty())
        for (kind in PrivilegeFailure.entries) assertTrue("$kind", ServerTexts.privilege(kind, login).help.isNotEmpty())
        assertEquals("Адрес 198.51.100.20 не найден", ServerTexts.ssh(SshFailure.DNS, login).fact)
        assertEquals("Пользователю deploy sudo не разрешён", ServerTexts.privilege(PrivilegeFailure.NOT_IN_SUDOERS, login).fact)
    }

    @Test
    fun `the question names the VPS by its own name, else by its address, and says what was found`() {
        assertEquals("Проверка «Хельсинки» готова", serverQuestionTitle(" Хельсинки ", "203.0.113.5"))
        assertEquals("Проверка 203.0.113.5 готова", serverQuestionTitle("", "203.0.113.5"))

        val none = Reports.box(Reports.report())
        assertEquals("Серверов CSQTT на нём нет. Можно создать новый.", serverQuestionText(none))
        assertEquals("серверов нет", none.countText())

        val one = Reports.box(Reports.fixture("v253main-systemd-noble"))
        assertEquals("Нашёлся 1 сервер CSQTT. Что с ним сделать?", serverQuestionText(one))
        assertEquals("1 сервер", one.countText())

        val two = Reports.box(Reports.report(more = Reports.ours("0a1b2c", 1) + Reports.ours("0d4e5f", 2)))
        assertEquals("Нашлось 2 сервера CSQTT. Что с ними сделать?", serverQuestionText(two))
        assertEquals("2 сервера", two.countText())

        // another protocol's server is an entry of the list, and no server CSQTT to count
        val mixed = Reports.box(Reports.report("mrtt-systemd-noble", more = Reports.ours("0a1b2c", 1)))
        assertTrue(mixed.entries.size > mixed.servers)
        assertTrue(serverQuestionText(mixed), serverQuestionText(mixed).startsWith("Нашлось ${mixed.entries.size} запис"))
        // one entry that is no server CSQTT: «с ней», not «с ними»
        val other = Reports.box(Reports.fixture("mrtt-systemd-noble"))
        assertEquals(1, other.entries.size)
        assertEquals("Нашлась 1 запись. Что с ней сделать?", serverQuestionText(other))
        assertEquals("another protocol's is a server all the same", "2 сервера", mixed.countText())
        // what is left of a removed server is no server
        val left = Reports.box(Reports.report(more = Reports.leftover("0d4e5f") + Reports.ours("0a1b2c", 1)))
        assertEquals(2 to "1 сервер", left.entries.size to left.countText())
        assertEquals("серверов нет", Reports.box(Reports.report(more = Reports.leftover("0d4e5f"))).countText())
    }

    @Test
    fun `plurals and durations read as Russian`() {
        fun servers(n: Int) = ServerTexts.plural(n, "сервер", "сервера", "серверов")
        assertEquals(listOf("сервер", "сервера", "серверов", "серверов", "сервер", "сервера", "серверов"), listOf(1, 3, 5, 11, 21, 22, 112).map(::servers))
        assertEquals("3 дня", ServerTexts.uptime(3 * 86_400L + 4 * 3_600))
        assertEquals("1 день", ServerTexts.uptime(86_400))
        assertEquals("5 ч", ServerTexts.uptime(5 * 3_600L + 59))
        assertEquals("12 мин", ServerTexts.uptime(12 * 60L))
        assertEquals("меньше минуты", ServerTexts.uptime(59))
    }

    @Test
    fun `the tab opens on the VPS with a question, else the connection's, else the first, and stays where the user went`() {
        fun vps(index: Int) = VpsEntry(index, "", "203.0.113.$index", 22, "root", byKey = false, profiles = emptyList())
        val entries = listOf(vps(1), vps(4), vps(7))
        val checked = VpsState.Checked(Reports.box(Reports.report()), Reports.NOW)
        assertEquals(1, serverTabVps(entries, emptyMap(), picked = null, connectionVps = null)?.index)
        assertEquals(4, serverTabVps(entries, emptyMap(), picked = null, connectionVps = 4)?.index)
        assertEquals(7, serverTabVps(entries, mapOf(7 to checked), picked = null, connectionVps = 4)?.index)
        assertEquals(7, serverTabVps(entries, mapOf(7 to VpsState.KeyChanged("h", 22, "a", "b")), picked = null, connectionVps = 4)?.index)
        assertEquals("the picker's choice stands over a question elsewhere", 1, serverTabVps(entries, mapOf(7 to checked), picked = 1, connectionVps = 4)?.index)
        assertEquals("a picked VPS that is gone is no choice", 7, serverTabVps(entries, mapOf(7 to checked), picked = 9, connectionVps = 4)?.index)
        assertNull(serverTabVps(emptyList(), emptyMap(), picked = 1, connectionVps = 1))
    }

    @Test
    fun `«Все серверы» is the session's choice, else the phone's, and only over several VPS`() {
        fun vps(index: Int) = VpsEntry(index, "", "203.0.113.$index", 22, "root", byKey = false, profiles = emptyList())
        val two = listOf(vps(1), vps(4))
        assertEquals(listOf(false, true), listOf(false, true).map { serverTabAll(two, session = null, stored = it) })
        assertFalse("a question led to one VPS: this session alone", serverTabAll(two, session = false, stored = true))
        assertTrue(serverTabAll(two, session = true, stored = false))
        assertFalse("one VPS is its own screen", serverTabAll(listOf(vps(1)), session = true, stored = true))
    }

    @Test
    fun `a VPS of several is looked at where its head is whole on the screen, or it takes half of it`() {
        fun seen(vararg sections: Triple<Int, Int, Int>) = sectionsInSight(sections.toList(), start = 0, end = 1000, head = 50)
        assertEquals(setOf(1, 2), seen(Triple(1, 100, 400), Triple(2, 510, 900)))
        assertEquals("the next one's head is cut at the foot", setOf(1), seen(Triple(1, 100, 860), Triple(2, 970, 400)))
        assertEquals("one longer than the screen, its head above it", setOf(1), seen(Triple(1, -700, 3000)))
        assertEquals("the end of one that was scrolled past", setOf(2), seen(Triple(1, -500, 600), Triple(2, 110, 400)))
        assertEquals(emptySet<Int>(), seen())
    }

    @Test
    fun `where a new server can go, a tap opens the form, checks first, or is refused with why`() {
        val clean = VpsState.Checked(Reports.box(Reports.report()), 77)
        assertEquals(NewServerOn.Opens to null, newServerOn(clean))
        val failed = VpsState.Failed(CheckProgress("root@203.0.113.5:22", false, CheckStage.Connecting, ssh = SshFailure.TIMEOUT), atMs = 5_000, tookMs = 30_000)
        for (state in listOf(VpsState.Unchecked, failed, VpsState.KeyRefused)) assertEquals("$state", NewServerOn.Checks to null, newServerOn(state))
        assertEquals("a changed key is answered on its own VPS", NewServerOn.Off to null, newServerOn(VpsState.KeyChanged("h", 22, "a", "b")))
        val full = Reports.box(Reports.report(more = (2..7).flatMap { Reports.ours("0a1b2$it", it) }))
        val (on, why) = newServerOn(VpsState.Checked(full, 77))
        assertEquals(NewServerOn.Off to full.noDraft, on to why)
        assertTrue("the engine's own words", !why.isNullOrEmpty())
    }

    @Test
    fun `the line under a VPS's name says what is known of it, and its address only beside a name`() {
        val named = VpsEntry(1, "Хельсинки", "203.0.113.5", 22, "root", byKey = true, profiles = emptyList())
        val bare = named.copy(name = "")
        val time = { ms: Long -> "t${ms / 1000}" }
        assertEquals("203.0.113.5 · ещё не проверен", vpsLine(named, VpsState.Unchecked, counts = true, time))
        assertEquals("ещё не проверен", vpsLine(bare, VpsState.Unchecked, counts = true, time))
        val box = Reports.box(Reports.fixture("v253main-systemd-noble"))
        assertEquals("over its servers: when they were looked at", "203.0.113.5 · проверено t77", vpsLine(named, VpsState.Checked(box, 77), counts = false, time))
        assertEquals("in the list of VPS: how many they are", "203.0.113.5 · 1 сервер", vpsLine(named, VpsState.Checked(box, 77), counts = true, time))
        val failed = VpsState.Failed(CheckProgress("root@203.0.113.5:22", false, CheckStage.Connecting, ssh = SshFailure.TIMEOUT), atMs = 5_000, tookMs = 30_000)
        assertEquals("проверка не удалась t5", vpsLine(bare, failed, counts = true, time))
        assertEquals("проверка остановлена", vpsLine(bare, VpsState.KeyRefused, counts = true, time))
    }
}

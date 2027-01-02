package com.csqtt.client

import com.csqtt.deploy.plan.Action
import com.csqtt.deploy.run.Core
import com.csqtt.deploy.run.Credentials
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** «Какой сервер оставить?» (card p3-move-twice): when it is asked, what its rows say, what each answer runs. */
class KeepChoiceTest {
    private val host = "203.0.113.5"
    private val core = Core(ByteArray(16) { it.toByte() }, "2.6.0")
    private val cores: (String) -> Core? = { arch -> core.takeIf { arch == "amd64" } }
    private val credentials = { Credentials("MainPass16chars00", "admin", "WebPass20characters0", "abcdef123456") }
    private val a = "sanity-csqtt-aaaaaa.service"
    private val b = "sanity-csqtt-bbbbbb.service"

    /** Two servers of ours on slot 1's ports: a's as [state], b's running. */
    private fun two(state: String, enabled: Boolean = true) = Reports.box(Reports.report(
        more = Reports.ours("aaaaaa", 1, state, clients = 14).map { if (enabled) it else it.replace("file_state=enabled", "file_state=disabled") } +
            Reports.ours("bbbbbb", 1, clients = 1).map { it.replace("--iface sqc1 --instance-slot 1", "--iface sqc2 --instance-slot 2") },
    ))

    private fun views(box: ServerBox) = InstanceViews.of(box, 3, host, emptyList())

    @Test
    fun `two on one port are told of once, and each row has its clients`() {
        val box = two("activating")
        assertEquals(listOf(2), KeepChoice.notices(box).map { it.second })
        val rows = KeepChoice.rows(box, views(box), KeepChoice.notices(box).single().first)
        assertEquals(listOf(a to "14 клиентов", b to "1 клиент"), rows.map { it.key to it.clients })
        assertEquals(listOf("сейчас не работает", "работает"), rows.map { it.line })
        assertEquals(listOf<Action?>(Action.START, Action.RESTART), rows.map { it.action })
        assertTrue(rows.all { KeepChoice.atOnce(it.action!!) })
        // whichever is chosen, the run sets the other aside and says so
        for (row in rows) {
            val asked = Confirmations.of(box, views(box).single { it.key == row.key }, row.action!!, 1, host)!!
            val other = rows.single { it !== row }.key
            assertTrue(asked.will.joinToString(), asked.will.any { it.startsWith("Остановится $other") })
            assertFalse(asked.unchanged.joinToString(), asked.unchanged.any { other in it })
        }
    }

    @Test
    fun `one set aside is no notice, and its start asks again`() {
        val box = two("inactive", enabled = false)
        assertEquals(emptyList<Any>(), KeepChoice.notices(box))
        val (off, on) = views(box).let { v -> v.single { it.key == a } to v.single { it.key == b } }
        assertTrue(KeepChoice.asks(box, off.entry, Action.START))
        assertFalse("a removal starts nothing", KeepChoice.asks(box, off.entry, Action.REMOVE))
        assertFalse(KeepChoice.asks(box, on.entry, Action.RESTART))
        assertEquals(2, KeepChoice.rows(box, views(box), a).size)
        assertEquals("nothing to choose from the one that works", 0, KeepChoice.rows(box, views(box), b).size)
    }

    @Test
    fun `a 2_5 server's base is counted, or said not to be`() {
        fun stock(count: String) = Reports.box(Reports.fixture("v253main-systemd-noble").lines()
            .map { if (it.startsWith("CSQTT_INV|store|dir=/etc/csqtt|")) "$it|base_clients=$count" else it }.let { lines ->
                val body = lines.filter { it.startsWith("CSQTT_") && !it.startsWith("CSQTT_END") } +
                    Reports.ours("aaaaaa", 1, "activating", clients = 3).map { it.replace("0.0.0.0:41111 --web-port 41222", "0.0.0.0:46000 --web-port 46002") }
                body.joinToString("\n") + "\nCSQTT_END|${body.size}\n"
            })
        val box = stock("14")
        val row = KeepChoice.rows(box, views(box), a).single { it.key == "csqtt.service" }
        assertEquals("14 клиентов", row.clients)
        assertTrue(row.line, row.line.endsWith("обновится до ${Reports.CARRIED}"))
        assertFalse("a move asks in its own words", KeepChoice.atOnce(row.action!!))
        val unread = stock("").let { KeepChoice.rows(it, views(it), a).single { row -> row.key == "csqtt.service" } }
        assertNull(unread.clients)
        assertTrue(unread.line, unread.line.endsWith("число клиентов не прочиталось"))
    }

    @Test
    fun `a run that could not keep the chosen one says what the others are`() {
        val end = RunEnd(RunRequest(Work.Start, a), a, "failed-rolled-back", action = "restart")
        assertEquals("Выбранный сервер не заработал. Остальные возвращены такими, какими были.", RunTexts.left(end))
    }

    @Test
    fun `the one that works alone is kept with nothing to run`() {
        val off = two("inactive", enabled = false)
        assertEquals(listOf(false, true), KeepChoice.rows(off, views(off), a).map { it.settled })
        // nothing is updated by that answer, so the row promises no update
        val stock = Reports.box(Reports.fixture("v253main-systemd-noble").lines().let { lines ->
            val body = lines.filter { it.startsWith("CSQTT_") && !it.startsWith("CSQTT_END") } +
                Reports.ours("aaaaaa", 1, "inactive").map { it.replace("0.0.0.0:41111 --web-port 41222", "0.0.0.0:46000 --web-port 46002").replace("file_state=enabled", "file_state=disabled") }
            body.joinToString("\n") + "\nCSQTT_END|${body.size}\n"
        })
        val works = KeepChoice.rows(stock, views(stock), a).single { it.key == "csqtt.service" }
        assertTrue(works.settled)
        assertFalse(works.line, "обновится" in works.line)
        assertTrue("two that fight: each answer runs", two("activating").let { KeepChoice.rows(it, views(it), a) }.none { it.settled })
    }

    @Test
    fun `a run switches off only what the question named`() {
        fun planned(box: ServerBox, request: RunRequest) = DeployPlans.of(request, box, host, cores, null, credentials)
        val seen = two("activating")
        val asked = Confirmations.of(seen, views(seen).single { it.key == a }, Action.START, 1, host)!!
        assertEquals(listOf(b), asked.request.aside)
        assertEquals("bbbbbb", planned(seen, asked.request).plan!!.values["aside"])
        // they changed places since the list was read: the answer still holds
        val turned = Reports.box(Reports.report(more = Reports.ours("aaaaaa", 1, clients = 14) +
            Reports.ours("bbbbbb", 1, "activating", clients = 1).map { it.replace("--iface sqc1 --instance-slot 1", "--iface sqc2 --instance-slot 2") }))
        assertEquals("bbbbbb", planned(turned, asked.request).plan!!.values["aside"])
        // one nobody was told of is never switched off
        val refused = runCatching { planned(seen, asked.request.copy(aside = emptyList())) }.exceptionOrNull()
        assertTrue(refused.toString(), "Выберите, какой сервер оставить" in refused?.message.orEmpty())
    }

    @Test
    fun `a start that stops the phone's own server offers to pause the tunnel, a removal leaves its profile`() {
        val box = two("inactive", enabled = false)
        val udp = box.entries.first { it.installation.name == b }.installation.claims.udpPort!!
        val off = InstanceViews.of(box, 3, host, listOf(ServerProfile(6, "Мой сервер", host, udp, 3))).single { it.key == a }
        assertEquals(listOf(6), Confirmations.of(box, off, Action.START, 1, host)!!.request.tunnelProfiles)
        // a kept store has no profile of its own: the one it takes the port from has
        val kept = off.copy(profiles = emptyList())
        assertEquals(listOf(6), kept.beside.map { it.index })
        assertEquals(listOf(6), Confirmations.of(box, kept, Action.START, 1, host)!!.onServer.map { it.index })
        val removal = Confirmations.of(box, off, Action.REMOVE, 1, host)!!
        assertEquals(emptyList<Int>(), removal.request.tunnelProfiles)
        assertEquals(emptyList<Any>(), removal.onServer)
    }

    @Test
    fun `beside two servers the move's question does not say there is no other`() {
        val box = two("activating")
        val asked = Confirmations.of(box, views(box).single { it.key == a }, Action.START, 1, host)!!
        assertTrue(asked.unchanged.joinToString(), asked.unchanged.none { "нет" in it })
    }

    @Test
    fun `a new server beside one that is old or broken is said to start empty, with the button that keeps the clients`() {
        fun beside(vararg lines: List<String>) = Reports.box(Reports.report(more = lines.toList().flatten())).insteadOfNew
        assertEquals(null, beside())
        assertEquals("one that works, on the app's version", null, beside(Reports.ours("aaaaaa", 1)))
        assertEquals("one that was stopped", null, beside(Reports.ours("aaaaaa", 1, "inactive")))
        assertEquals("what is left of one", null, beside(Reports.leftover("aaaaaa")))
        assertEquals(Action.UPDATE, beside(Reports.ours("aaaaaa", 1, version = "2.5.9")))
        assertEquals(Action.REPAIR, beside(Reports.ours("aaaaaa", 1, "activating")))
        assertEquals("an old one that works", Action.UPDATE, Reports.box(Reports.fixture("v253main-systemd-noble")).insteadOfNew)
        // two on one port have their own notice and the choice: neither is updated or repaired before it
        assertEquals(null, two("activating").insteadOfNew)
        // the same with a stock server on the port, and once ours was chosen and the stock one switched off
        fun stockAnd(ours: String, edit: (String) -> String?) = Reports.box(Reports.report("v253main-systemd-noble", more = Reports.ours("aaaaaa", 1, ours)
            .map { it.replace("0.0.0.0:41111 --web-port 41222", "0.0.0.0:46000 --web-port 46002") }, edit = edit))
        assertEquals("they fight", null, stockAnd("activating") { it }.insteadOfNew)
        val off = stockAnd("active") { line ->
            if ("|unit|id=csqtt.service|" in line) line.replace("active=active|sub=running", "active=inactive|sub=dead").replace("pid=825", "pid=0").replace("file_state=enabled", "file_state=disabled")
            else line.takeIf { "|pid=825" !in it }
        }
        assertEquals("the stock one has its button all the same", listOf(Action.REPAIR), off.entries.flatMap { it.offers }.map { it.action }.filter { it == Action.REPAIR })
        assertEquals("ours was chosen", null, off.insteadOfNew)
    }
}

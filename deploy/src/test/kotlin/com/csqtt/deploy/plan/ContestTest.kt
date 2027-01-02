// SPDX-FileCopyrightText: 2026 SanityProtocol
// SPDX-License-Identifier: PolyForm-Noncommercial-1.0.0
package com.csqtt.deploy.plan

import com.csqtt.deploy.inspect.Classification
import com.csqtt.deploy.inspect.Classifier
import com.csqtt.deploy.inspect.Inventory
import com.csqtt.deploy.run.Core
import com.csqtt.deploy.run.Credentials
import com.csqtt.deploy.run.Maintenance
import com.csqtt.deploy.run.MoveRun
import com.csqtt.deploy.wire.LineCodec
import com.csqtt.deploy.wire.Report
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

/** Two servers on one port (card p3-move-twice): who counts, what each may do, and what a run sets aside. */
class ContestTest {
    private val carried = Version(2, 6, 2)
    private val core = Core(ByteArray(1), "2.6.2")

    private fun box(vararg lines: List<String>): Pair<Classification, Inventory> {
        val all = lines.toList().flatten()
        val inv = Inventory.from((LineCodec.parse(all.joinToString("\n") + "\nCSQTT_END|${all.size}\n") as Report.Complete).lines)
        return Classifier.classify(inv) to inv
    }

    private fun ours(id: String, slot: Int, state: String = "active", enabled: Boolean = true, udp: Int = 46000, web: Int = 46002, clients: Int = 0,
        kept: Boolean = false): List<String> {
        val flags = "--listen 0.0.0.0:$udp --web-port $web --config-dir /var/lib/sanityprotocol/csqtt/$id --instance sqc-$id --iface sqc$slot --instance-slot $slot"
        val exe = "/opt/sanityprotocol/csqtt/$id/current/csqtt-server"
        val store = "CSQTT_INV|store|dir=/var/lib/sanityprotocol/csqtt/$id|files=csqtt.db,env,manifest.json|lock=none|schema=table:client_groups|env_keys=|" +
            "public_ip=|domain=|clients=$clients" + if (kept) "|kept_flags=$flags|kept_release=2.6.1-00000000" else ""
        if (kept) return listOf(store)
        return listOf(
            "CSQTT_INV|exe|sha=${id.repeat(11).take(64)}|path=$exe|size=1|label=v2.6.1|caption=1|startup=2.6.1|swg=1|mrtt=0",
            "CSQTT_INV|bin|path=$exe|sha=${id.repeat(11).take(64)}",
            "CSQTT_INV|unit|id=sanity-csqtt-$id.service|load=loaded|active=$state|sub=${mapOf("active" to "running", "activating" to "auto-restart")[state] ?: "dead"}|" +
                "result=success|status=0|restarts=${if (state == "activating") 1505 else 0}|pid=0|file_state=${if (enabled) "enabled" else "disabled"}|" +
                "fragment=/etc/systemd/system/sanity-csqtt-$id.service|exec=$exe|exec_ok=1|flags=$flags|pre=|pre_status=|env=",
            store,
        )
    }

    /** A stock 2.5 on its own ports, 46000 and 46002, over a base a move of ours left. */
    private fun stock(state: String = "active", enabled: Boolean = true) = listOf(
        "CSQTT_INV|exe|sha=${"5".repeat(64)}|path=/usr/local/bin/csqtt|size=1|label=v2.5.3|caption=0|startup=2.5.3|swg=1|mrtt=0",
        "CSQTT_INV|bin|path=/usr/local/bin/csqtt|sha=${"5".repeat(64)}",
        "CSQTT_INV|unit|id=csqtt.service|load=loaded|active=$state|sub=${if (state == "active") "running" else "dead"}|result=success|status=0|restarts=0|pid=0|" +
            "file_state=${if (enabled) "enabled" else "disabled"}|fragment=/etc/systemd/system/csqtt.service|exec=/usr/local/bin/csqtt|exec_ok=1|flags=|pre=|pre_status=|env=",
        "CSQTT_INV|store|dir=/etc/csqtt|files=csqtt.db,csqtt.env|lock=none|schema=table:client_groups|env_keys=CSQTT_WEB_PASS|public_ip=|domain=|moved=sqc-aaaaaa|clients=99|base_clients=14",
    )

    private fun Classification.named(part: String) = installations.single { part in it.name }
    private fun entry(c: Classification, inv: Inventory, part: String) = Manager.entries(c, carried, inv).single { part in it.installation.name }

    @Test
    fun aMoveSetsAsideTheServerAnEarlierMoveMade() {
        val (c, inv) = box(stock(), ours("aaaaaa", 1, "activating", clients = 3))
        val entry = entry(c, inv, "csqtt.service")
        assertEquals("the base's own count, never a file of ours in it", 14, entry.installation.clients)
        val offer = entry.offers.single { it.action == Action.UPDATE }
        val plan = Proposer.offerPlan(entry, offer, c, inv, carried, Random(1))
        assertTrue(plan.will.joinToString(), plan.will.any { it.startsWith("Остановится sanity-csqtt-aaaaaa.service (клиентов: 3)") })
        assertEquals(emptyList<String>(), plan.unchanged)
        val run = MoveRun.plan(entry.installation, c, inv, plan.proposal!!, "203.0.113.5", core, Credentials.generate())!!
        assertEquals("aaaaaa", run.values["aside"])
        assertFalse("its own stock server is the move's to stop", "aside_units" in run.values)
    }

    @Test
    fun theUsersTwoServersAreOneQuestion() {
        val (c, inv) = box(ours("aaaaaa", 1, "activating", clients = 14), ours("bbbbbb", 2, clients = 1))
        assertEquals(listOf(listOf("sanity-csqtt-aaaaaa.service", "sanity-csqtt-bbbbbb.service")), Contest.groups(c).map { g -> g.map { it.name } })
        // the one that cannot start can be the one that stays; neither is rebuilt before the choice
        assertEquals(listOf(Action.START, Action.JOURNAL, Action.REMOVE, Action.REMOVE_WITH_STORE), entry(c, inv, "aaaaaa").offers.map { it.action })
        assertEquals("UDP 46000 занят: sanity-csqtt-bbbbbb.service", entry(c, inv, "aaaaaa").note)
        assertEquals(listOf(Action.CONNECT, Action.RESTART, Action.REMOVE, Action.REMOVE_WITH_STORE), entry(c, inv, "bbbbbb").offers.map { it.action })
        assertEquals("bbbbbb", Maintenance.restart(c.named("aaaaaa"), c).values["aside"])
        assertEquals("aaaaaa", Maintenance.restart(c.named("bbbbbb"), c).values["aside"])
    }

    @Test
    fun oneSetAsideIsNoTroubleAndCanComeBack() {
        val (c, inv) = box(ours("aaaaaa", 1, "inactive", enabled = false), ours("bbbbbb", 2), ours("cccccc", 3, kept = true))
        assertEquals("nothing to choose: one of them starts", emptyList<Any>(), Contest.groups(c))
        // the one that works is as free as any
        assertTrue(entry(c, inv, "bbbbbb").offers.any { it.action == Action.UPDATE })
        assertFalse("aside" in Maintenance.restart(c.named("bbbbbb"), c).values)
        // the other starts in its place, and a kept store comes back in its place
        assertTrue(entry(c, inv, "aaaaaa").offers.any { it.action == Action.START })
        assertEquals("bbbbbb", Maintenance.restart(c.named("aaaaaa"), c).values["aside"])
        assertEquals("bbbbbb", Maintenance.restore(c.named("cccccc"), c, core).values["aside"])
    }

    @Test
    fun aStockServerIsSetAsideWithItsCertificatesTimerAndMovedBack() {
        val (c, _) = box(stock(), ours("aaaaaa", 1, "activating"))
        val keys = Maintenance.restart(c.named("aaaaaa"), c).values
        assertEquals("csqtt.service,csqtt-letsencrypt.timer", keys["aside_units"])
        assertFalse("aside" in keys)
        // set aside, it is offered its move again
        val (after, inv) = box(stock("inactive", enabled = false), ours("aaaaaa", 1))
        assertEquals(emptyList<Any>(), Contest.groups(after))
        assertTrue(Manager.entries(after, carried, inv).single { it.installation.name == "csqtt.service" }.offers.any { it.action == Action.REPAIR })
    }

    @Test
    fun otherPortsAndOtherOwnersAreNoneOfIt() {
        val (c, _) = box(ours("aaaaaa", 1), ours("bbbbbb", 2, udp = 46010, web = 46012))
        assertEquals(emptyList<Any>(), Contest.groups(c))
        assertEquals(mapOf("id" to "aaaaaa"), Maintenance.restart(c.named("aaaaaa"), c).values)
        // the panel's port alone is enough
        assertEquals(1, box(ours("aaaaaa", 1), ours("bbbbbb", 2, udp = 46010)).first.let(Contest::groups).size)
        // swg-panel's server on the port: its own to start and stop, and nothing of ours is set over it
        val swg = listOf("CSQTT_INV|unit|id=swg-csqtt-csqtt1.service|load=loaded|active=active|sub=running|result=success|status=0|restarts=0|pid=70|" +
            "file_state=enabled|fragment=/etc/systemd/system/swg-csqtt-csqtt1.service|exec=/usr/local/bin/csqtt-swg|exec_ok=1|" +
            "flags=--listen 0.0.0.0:46000 --desired /x --config-dir /opt/swg-csqtt/csqtt1|pre=|pre_status=|env=")
        val (with, inv) = box(ours("aaaaaa", 1, "activating"), swg)
        assertEquals(emptyList<Any>(), Contest.groups(with))
        assertEquals(listOf(Action.REMOVE), entry(with, inv, "aaaaaa").offers.map { it.action })
    }

    /** A container: [name] on [udp], under [policy], in [state]. */
    private fun container(name: String, state: String, policy: String, udp: Int = 46000) = listOf(
        "CSQTT_INV|ctr|id=${name.hashCode().toUInt().toString(16)}|name=$name|image=csqtt:2.5.3|state=$state|pid=|restarts=0|exit=0|policy=$policy|network=host|labels=|" +
            "flags=--listen 0.0.0.0:$udp --web-port 46002 --config-dir /etc/csqtt|mounts=/etc/csqtt:/etc/csqtt|runtime=docker",
        "CSQTT_INV|store|dir=/etc/csqtt|files=csqtt.db,csqtt.env|lock=none|schema=table:client_groups|env_keys=CSQTT_WEB_PASS|public_ip=|domain=",
    )

    @Test
    fun aContainerStoppedByHandIsNoTrouble() {
        for ((state, policy, fights) in listOf(Triple("exited", "unless-stopped", false), Triple("exited", "always", true), Triple("restarting", "unless-stopped", true))) {
            val (c, _) = box(container("csqtt", state, policy), ours("aaaaaa", 1))
            assertEquals("$state $policy", if (fights) 1 else 0, Contest.groups(c).size)
        }
    }

    @Test
    fun oneUnderAnotherNameIsNotOursToSwitchOff() {
        val (c, inv) = box(container("csqtt-server", "restarting", "always"), ours("aaaaaa", 1))
        assertEquals(emptyList<Any>(), Contest.groups(c))
        assertTrue("the one that runs keeps its actions", Action.RESTART in entry(c, inv, "aaaaaa").offers.map { it.action })
    }

    @Test
    fun aMoveThatWasCutOffIsNoFight() {
        fun List<String>.moving() = map { if ("|unit|" in it) "$it|moving=1" else it }
        // cut before its switch the stock server serves and ours cannot start; after it, the other way round
        for (lines in listOf(stock() + ours("aaaaaa", 1, "inactive").moving(), stock("inactive").moving() + ours("aaaaaa", 1))) {
            val (c, _) = box(lines)
            assertEquals(emptyList<Any>(), Contest.groups(c))
        }
        // the one that can start is still chosen from, whether «Продолжить» was pressed or not: here against one set aside before
        val (c, _) = box(stock("inactive").moving(), ours("aaaaaa", 1), ours("bbbbbb", 2, "inactive", enabled = false))
        assertEquals(listOf("sanity-csqtt-aaaaaa.service"), Contest.rivals(c.named("bbbbbb"), c).map { it.name })
    }

    @Test
    fun theInspectionTellsWhichOfAMoveCannotStart() {
        val text = File("../deploy-bundle/inspect.sh").readText()
        val body = text.substringAfter("iu_moving=''\n").substringBefore("\t\tcsqtt_emit INV unit")
        val dir = java.nio.file.Files.createTempDirectory("moving").toFile()
        val units = File(dir, "units").apply { mkdirs() }
        File(units, "sanity-csqtt-aaaaaa.service").writeText("[Unit]\nConditionPathExists=${dir.path}/moved\n")
        File(units, "csqtt.service.d").mkdirs()
        File(units, "csqtt.service.d/sanity-move.conf").writeText("[Unit]\nConditionPathExists=!${dir.path}/moved\n")
        File(units, "sanity-csqtt-bbbbbb.service").writeText("[Unit]\nDescription=x\n")
        fun moving(): String {
            val script = "for iu in csqtt.service sanity-csqtt-aaaaaa.service sanity-csqtt-bbbbbb.service; do iu_moving=''\n" +
                body.replace("/etc/systemd/system", units.path) + "printf '%s ' \"\${iu_moving:-0}\"; done\n"
            return ProcessBuilder("sh", "-c", script).redirectErrorStream(true).start().inputStream.bufferedReader().readText().trim()
        }
        assertEquals("before its switch", "0 1 0", moving())
        File(dir, "moved").writeText("")
        assertEquals("after it", "1 0 0", moving())
        dir.deleteRecursively()
    }

    @Test
    fun aPortAnotherProgramHasIsSaidBeforeAnythingStops() {
        // the other server has the UDP port, a web server this one's panel port: it cannot start, so nobody is cut for a try
        val web = listOf("CSQTT_INV|listen|proto=tcp|addr=0.0.0.0|port=46009|pid=77|comm=nginx")
        val (c, inv) = box(ours("aaaaaa", 1, "inactive", enabled = false, web = 46009), ours("bbbbbb", 2), web)
        val off = entry(c, inv, "aaaaaa")
        assertEquals(listOf(Action.REMOVE), off.offers.map { it.action })
        assertEquals("TCP 46009 занят: nginx", off.note)
    }
}

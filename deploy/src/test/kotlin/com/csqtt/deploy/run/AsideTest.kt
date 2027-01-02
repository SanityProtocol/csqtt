// SPDX-FileCopyrightText: 2026 SanityProtocol
// SPDX-License-Identifier: PolyForm-Noncommercial-1.0.0
package com.csqtt.deploy.run

import com.csqtt.deploy.bundle.Bundle
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.concurrent.TimeUnit

/** run.sh's servers set aside (card p3-move-twice), run by sh with a systemctl that keeps its units in files. */
class AsideTest {
    private val script = Bundle.bytes("run.sh").toString(Charsets.UTF_8)

    private fun function(name: String) = "$name() {" + script.substringAfter("\n$name() {").substringBefore("\n}\n") + "\n}\n"

    /** One port for all: the unit that starts while nobody has it gets it (`serving`), any other tries on for ever. */
    private val stubs = """
        run_cmd() { "${'$'}@"; }
        sleep() { :; }
        dk_answers() { return 0; }
        plan() { sed -n "s/^${'$'}1=//p" "${'$'}RUN_DIR/plan" | head -n 1; }
        pid_of() { printf '%s' "${'$'}1" | cksum | cut -d' ' -f1; }
        ss() { for ss_f in "${'$'}U"/*; do ! grep -q serving "${'$'}ss_f" || echo "pid=${'$'}(pid_of "${'$'}{ss_f##*/}"),"; done; }
        systemctl() {
        	sc_verb=${'$'}1; shift; sc_now=0
        	while [ ${'$'}# -gt 1 ]; do [ "${'$'}1" != --now ] || sc_now=1; shift; done
        	[ -f "${'$'}U/${'$'}1" ] || return 1
        	read -r sc_on sc_run sc_has <"${'$'}U/${'$'}1"
        	case ${'$'}sc_verb in
        	cat) return 0 ;;
        	show) echo "MainPID=${'$'}(pid_of "${'$'}1")"; return 0 ;;
        	is-enabled) echo "${'$'}sc_on"; return 0 ;;
        	is-active) echo "${'$'}sc_run"; return 0 ;;
        	enable) sc_on=enabled ;;
        	disable) sc_on=disabled; [ ${'$'}sc_now = 0 ] || { sc_run=inactive sc_has=''; } ;;
        	start) [ "${'$'}sc_run" = active ] || if grep -q serving "${'$'}U"/*; then sc_run=activating; else sc_run=active sc_has=serving; fi ;;
        	stop) sc_run=inactive sc_has='' ;;
        	esac
        	[ "${'$'}1" != "${'$'}{STUCK:-}" ] || return 0
        	echo "${'$'}sc_on ${'$'}sc_run ${'$'}sc_has" >"${'$'}U/${'$'}1"
        }
    """.trimIndent() + "\n"

    /** What [body] leaves of [units] (name to «enabled active»), with [plan]. */
    private fun run(units: Map<String, String>, plan: String, body: String): Pair<Map<String, String>, String> {
        val dir = kotlin.io.path.createTempDirectory("aside").toFile()
        try {
            val u = File(dir, "units").apply { mkdir() }
            units.forEach { (name, state) -> File(u, name).writeText("$state\n") }
            File(dir, "plan").writeText(plan)
            val names = listOf("aside_serves", "aside_note", "aside_from", "aside_one", "aside_take", "aside_back", "aside_keep")
            val lines = script.lines().filter { l -> listOf("any", "done", "on", "off").any { l.startsWith("aside_$it() {") } }.joinToString("\n") + "\n"
            val sh = File(dir, "t.sh").apply { writeText("RUN_DIR=${dir.path} RUNS=${dir.path} U=${u.path}\n$stubs$lines${names.joinToString("") { function(it) }}$body\n") }
            val proc = ProcessBuilder("sh", sh.path).redirectErrorStream(true).start()
            assertTrue(proc.waitFor(30, TimeUnit.SECONDS))
            return u.listFiles()!!.associate { it.name to it.readText().trim() } to proc.inputStream.bufferedReader().readText()
        } finally {
            dir.deleteRecursively()
        }
    }

    private val a = "sanity-csqtt-aaaaaa.service"
    private val b = "sanity-csqtt-bbbbbb.service"
    private val fight = mapOf(a to "enabled activating", b to "enabled active serving")

    @Test
    fun theOneChosenStaysAndTheOthersAreOff() {
        val (after, _) = run(fight, "id=aaaaaa\naside=bbbbbb\naside_units=csqtt.service,csqtt-letsencrypt.timer\n",
            "aside_keep unit $a; aside_take && systemctl start $a && aside_done; aside_back")
        assertEquals(mapOf(a to "enabled active serving", b to "disabled inactive"), after)
    }

    @Test
    fun aRunThatFailsPutsEachBackAsItWas() {
        // the one chosen had been switched off before, a third is off and stays so
        val before = mapOf(a to "disabled inactive", b to "enabled active serving", "csqtt.service" to "disabled inactive")
        val (after, _) = run(before, "id=aaaaaa\naside=bbbbbb\naside_units=csqtt.service\n", "aside_keep unit $a; aside_take; systemctl start $a; aside_back; aside_back")
        assertEquals(before, after)
    }

    @Test
    fun oneThatWillNotStopIsSaid() {
        val (after, out) = run(fight, "id=aaaaaa\naside=bbbbbb\n", "STUCK=$b; aside_keep unit $a; aside_take || echo refused; STUCK=; aside_back")
        assertEquals("refused", out.trim())
        assertEquals("enabled active serving", after[b])
    }

    @Test
    fun theOneThatServedHasThePortFirstAgain() {
        // the one chosen had only been trying: it starts and takes the port, then the run finds it does not serve
        assertEquals(fight, run(fight, "id=aaaaaa\naside=bbbbbb\n", "aside_keep unit $a; aside_take; systemctl start $a; aside_back").first)
        // a move: its own undo starts the stock server on the free port, before the others are put back
        val stock = "csqtt.service"
        val before = mapOf(stock to "enabled activating", a to "enabled active serving")
        val (after, _) = run(before, "id=cccccc\naside=aaaaaa\n", "cr_mv_unit=$stock; aside_keep unit $stock; aside_take; systemctl stop $stock; systemctl start $stock; aside_back")
        assertEquals(before, after)
    }

    @Test
    fun aContinuedMoveKnowsWhatTheCutOneSetAside() {
        // the first run switched one off and was cut; the one that continues it fails: the servers are as before the first
        val before = mapOf("csqtt.service" to "disabled inactive", a to "enabled active serving")
        val (after, _) = run(before, "id=cccccc\naside=aaaaaa\n",
            "aside_keep unit csqtt.service; aside_take; mkdir \"\$RUN_DIR/cut\"; mv \"\$RUN_DIR/aside\" \"\$RUN_DIR/cut/aside\"; " +
                "aside_from cut; aside_keep unit csqtt.service; aside_take; aside_back")
        assertEquals(before, after)
    }

    @Test
    fun oneWhoseStateCannotBeKeptIsNotStopped() {
        // (a full disk: here a directory where the record goes)
        val (after, out) = run(fight, "id=aaaaaa\naside=bbbbbb\n", "mkdir \"\$RUN_DIR/aside\"; aside_take 2>/dev/null || echo refused")
        assertEquals("refused", out.trim().lines().last())
        assertEquals(fight, after)
    }

    @Test
    fun oneThatIsNotHereIsPassedOver() {
        val (after, _) = run(fight, "id=aaaaaa\naside=cccccc,bbbbbb\n", "aside_keep unit $a; aside_take || echo refused")
        assertEquals("disabled inactive", after[b])
    }

    @Test
    fun aRunWithNothingToSetAsideTouchesNothing() {
        assertEquals(fight, run(fight, "id=aaaaaa\n", "aside_keep unit $a; aside_take; aside_back").first)
    }

    @Test
    fun aSharedOpeningGoesToTheServerThatStays() {
        val dir = kotlin.io.path.createTempDirectory("handover").toFile()
        try {
            val state = File(dir, "state")
            fun server(id: String, udp: Int, more: String = "") = File(state, id).apply {
                mkdirs()
                File(this, "manifest.json").writeText("""{"schema":1,"id":"$id","run":"run-$id","objects":[{"kind":"dir","path":"/opt/$id"}],"host":[{"kind":"sysctl","key":"k"}]}""" + "\n")
                File(dir, "sanity-csqtt-$id.service").writeText("ExecStart=/opt/sanityprotocol/csqtt/$id/current/csqtt-server --listen 0.0.0.0:$udp --web-port ${udp + 2}$more\n")
            }
            server("aaaaaa", 46000)
            server("bbbbbb", 46000)
            server("cccccc", 46010)
            File(server("dddddd", 46000), "unit.saved").writeText("x\n")
            val hand = function("inst_hand_over").replace("/var/lib/sanityprotocol/csqtt/", "${state.path}/").replace("/etc/systemd/system/", "${dir.path}/")
            val sh = File(dir, "t.sh").apply {
                writeText("run_cmd() { echo \"\$*\"; }\n" + listOf("mf_write", "mf_host_of", "mf_objects_of").joinToString("") { function(it) } + hand +
                    "RUN_ID=now MF_HOST='ufw rule=46000/udp\nufw rule=46002/tcp\nufw rule=9/tcp\nsysctl key=x'\ninst_hand_over aaaaaa\necho \"left: \$MF_HOST\"\n")
            }
            val proc = ProcessBuilder("sh", sh.path).redirectErrorStream(true).start()
            assertTrue(proc.waitFor(30, TimeUnit.SECONDS))
            val out = proc.inputStream.bufferedReader().readText().lines().filter { it.isNotBlank() }
            assertEquals(listOf("ufw allow 46000/udp comment sqc-bbbbbb", "ufw allow 46002/tcp comment sqc-bbbbbb", "left: ", "ufw rule=9/tcp", "sysctl key=x"), out)
            val b = File(state, "bbbbbb/manifest.json").readText()
            assertTrue(b, "\"run\":\"run-bbbbbb\"" in b && "\"path\":\"/opt/bbbbbb\"" in b && "\"rule\":\"46000/udp\"" in b && "\"rule\":\"46002/tcp\"" in b && "\"key\":\"k\"" in b)
            for (other in listOf("cccccc", "dddddd")) assertTrue(other, "ufw" !in File(state, "$other/manifest.json").readText())
        } finally {
            dir.deleteRecursively()
        }
    }
}

// SPDX-FileCopyrightText: 2026 SanityProtocol
// SPDX-License-Identifier: PolyForm-Noncommercial-1.0.0
package com.csqtt.deploy.run

import com.csqtt.deploy.bundle.Bundle
import com.csqtt.deploy.inspect.Classifier
import com.csqtt.deploy.inspect.Inventory
import com.csqtt.deploy.plan.Action
import com.csqtt.deploy.plan.Manager
import com.csqtt.deploy.plan.Version
import com.csqtt.deploy.wire.LineCodec
import com.csqtt.deploy.wire.Report
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files
import java.util.concurrent.TimeUnit

/** A server moved between Docker and systemd (csqtt 2.6.1 item 10): who is offered it, its plan, and how a cut one is settled. */
class ConvertTest {
    private val runSh = Bundle.bytes("run.sh").toString(Charsets.UTF_8)

    private fun function(name: String): String {
        val at = runSh.indexOf("\n$name() {") + 1
        check(at > 0) { name }
        val line = runSh.substring(at, runSh.indexOf('\n', at) + 1)
        return if (line.trimEnd().endsWith("}")) line else runSh.substring(at, runSh.indexOf("\n}\n", at) + 3)
    }

    private fun sh(body: String): List<String> {
        val f = Files.createTempFile("convert", ".sh").toFile()
        try {
            f.writeText(body)
            val proc = ProcessBuilder("sh", f.path).redirectErrorStream(true).start()
            val out = proc.inputStream.bufferedReader().readText()
            assertTrue(proc.waitFor(30, TimeUnit.SECONDS))
            return out.lines().filter { it.isNotEmpty() }
        } finally {
            f.delete()
        }
    }

    private fun inventory(vararg lines: String): Inventory =
        Inventory.from((LineCodec.parse(lines.joinToString("\n") + "\nCSQTT_END|${lines.size}\n") as Report.Complete).lines)

    private val dir = "/var/lib/sanityprotocol/csqtt/0a1b2c"
    private val bin = "/opt/sanityprotocol/csqtt/0a1b2c/current/csqtt-server"
    private val flags = "--listen 0.0.0.0:41234 --web-port 41236 --config-dir $dir --instance sqc-0a1b2c --iface sqc0 --instance-slot 2"
    private val exe = "CSQTT_INV|exe|sha=ab12|path=$bin|size=1|label=v2.6.1|caption=1|startup=2.6.1|swg=1|mrtt=0"

    private fun store(files: String) = "CSQTT_INV|store|dir=$dir|files=$files|lock=held|schema=table:client_groups|env_keys=CSQTT_WEB_PASS|public_ip=|domain="

    private val asUnit = inventory("CSQTT_INV|unit|id=sanity-csqtt-0a1b2c.service|load=loaded|active=active|sub=running|result=success|status=0|restarts=0|" +
        "pid=0|file_state=enabled|fragment=/etc/systemd/system/sanity-csqtt-0a1b2c.service|exec=$bin|exec_ok=1|flags=$flags|pre=|pre_status=|env=",
        store("csqtt.db,env,manifest.json"), exe)
    private val inDocker = inventory("CSQTT_INV|ctr|id=c0ffee|name=sanity-csqtt-0a1b2c|image=sanity-csqtt:2.6.1-0123abcd|state=running|pid=4242|restarts=0|" +
        "exit=0|policy=unless-stopped|net=host|labels=|flags=$flags --host-tuning off|mounts=$dir:$dir|runtime=docker",
        store("csqtt.db,env,manifest.json,docker"), exe)

    private fun offers(inv: Inventory, carried: Version, docker: Boolean) =
        Manager.entries(Classifier.classify(inv), carried, inv, docker).single().offers.map { it.action }

    @Test
    fun aRunningServerOnTheAppsBuildIsOfferedTheOtherWayToRun() {
        val now = Version(2, 6, 1)
        assertTrue(Action.INTO_DOCKER in offers(asUnit, now, docker = true))
        // no Docker that suits: no row
        assertFalse(Action.INTO_DOCKER in offers(asUnit, now, docker = false))
        for (docker in listOf(true, false)) assertTrue(Action.OUT_OF_DOCKER in offers(inDocker, now, docker))
        // neither twice, nor on another build: that one is updated first, or is newer than the app
        assertFalse(Action.OUT_OF_DOCKER in offers(asUnit, now, docker = true) || Action.INTO_DOCKER in offers(inDocker, now, docker = true))
        for (other in listOf(Version(2, 6, 0), Version(2, 6, 2))) for (inv in listOf(asUnit, inDocker)) {
            assertTrue(offers(inv, other, docker = true).none { it == Action.INTO_DOCKER || it == Action.OUT_OF_DOCKER })
        }
    }

    @Test
    fun itsPlanNamesTheOtherModeAndWhatTheRunReChecks() {
        val pin = checkNotNull(Rootfs.pin("amd64"))
        val into = UpdateRun.convert(Classifier.classify(asUnit).installations.single(), asUnit, RootfsChoice(pin, DockerMode.Source.Fetch("https://x/f")))
        assertEquals(listOf("action=convert", "id=0a1b2c", "expect_unit=sanity-csqtt-0a1b2c.service", "expect_bin=$bin", "expect_sha=ab12", "mode=docker",
            "rootfs_sha256=${pin.sha256}", "rootfs_url=https://x/f"), into.planText().trim().lines())
        val out = UpdateRun.convert(Classifier.classify(inDocker).installations.single(), inDocker, null)
        assertEquals(listOf("action=convert", "id=0a1b2c", "expect_bin=$bin", "expect_sha=ab12", "mode=systemd"), out.planText().trim().lines())
    }

    /** cv_env on [env], from [from]: what it said, then the file it left. */
    private fun env(env: String, from: String): List<String> = sh(function("cv_env") +
        "in_state=\$(mktemp -d) cv_from=$from; trap 'rm -rf \"\$in_state\"' EXIT\ncat >\"\$in_state/env\" <<'EOF'\n$env\nEOF\n" +
        "echo \"said:\$(cv_env)\"\ncat \"\$in_state/env\"\nls \"\$in_state\" | grep new\n")

    @Test
    fun theEnvIsLeftAsBothReadIt() {
        val bare = "CSQTT_WEB_PASS=a-b_c.9\nCSQTT_PUBLIC_IP=203.0.113.5"
        for (from in listOf("systemd", "docker")) assertEquals(listOf("said:") + bare.lines(), env(bare, from))
        // a server moved from a stock install: quotes systemd takes off, and a password with what a shell would mind
        assertEquals(listOf("said:", "CSQTT_WEB_PASS=p @ss=#1\$x", "A=1", "E="), env("# kept\n\nCSQTT_WEB_PASS=\"p @ss=#1\$x\"\n  A=1  \nE=\"\"", "systemd"))
        // a value with no bare form: named, and the file untouched
        for (line in listOf("K=\"a\\\"b\"", "K='x'", "K=a\\b", "K=\" lead\"", "K=\"x\\\\y\"")) assertEquals(line, listOf("said:K", "A=\"1\"", line), env("A=\"1\"\n$line", "systemd"))
        // Docker keeps the quotes: there they are part of the value, which systemd would take off
        assertEquals(listOf("said:K", "K=\"v\""), env("K=\"v\"", "docker"))
    }

    /** cmd_settle on a convert to [to] cut off with the docker file [there] or not; [olds]: whether the old one starts. */
    private fun settle(to: String, there: Boolean, olds: Boolean = true, runs: Boolean = false): List<String> = sh(
        listOf("cmd_settle", "cv_load", "cv_mode", "cv_undo", "cv_finish").joinToString("") { function(it) } +
            "to=$to olds=$olds there=$there runs=$runs\n" + SETTLE)

    @Test
    fun aCutMoveIsFinishedAfterItsCommitAndUndoneBeforeIt() {
        // into Docker: the file is the commit
        assertEquals(listOf("undo", "sweep", "up systemd", "failed-rolled-back"), settle("docker", there = false))
        assertEquals(listOf("up docker", "manifest container", "ok"), settle("docker", there = true))
        // out of it: its going is
        assertEquals(listOf("undo", "sweep", "up docker", "failed-rolled-back"), settle("systemd", there = true))
        assertEquals(listOf("up systemd", "gone sanity-csqtt-0a1b2c", "manifest unit", "ok"), settle("systemd", there = false))
        // cut before the old one was down: it still runs, but is disabled by then, or its container's stop is under way
        assertEquals(listOf("undo", "up systemd", "failed-rolled-back"), settle("docker", there = false, runs = true))
        assertEquals(listOf("undo", "up docker", "failed-rolled-back"), settle("systemd", there = true, runs = true))
        // the old one cannot start yet (Docker down): the guard stays, and the next boot tries again
        assertEquals(listOf("undo", "sweep", "up docker", "failed-not-rolled-back", "guarded"), settle("systemd", there = true, olds = false))
    }

    @Test
    fun aRunThatDiesStartsTheGuardAndEveryRunSettlesFirst() {
        // the run's unit is up until the settling has ended, and is live to its followers till then: its result is still to come
        assertTrue("|| systemctl start \${CV_GUARD##*/}'" in function("cmd_start"))
        val live = mapOf("active" to "active", "deactivating" to "active", "inactive" to "ended", "failed" to "ended", "unknown" to "ended")
        for ((unit, said) in live) {
            val out = sh("run_dir() { echo \"\$d\"; }\nsystemctl() { echo $unit; }\nd=\$(mktemp -d); trap 'rm -rf \"\$d\"' EXIT; : >\"\$d/log\"\n" +
                function("run_live") + function("cmd_tail") + "cmd_tail r 0\n")
            assertEquals(unit, listOf("CSQTT_TAIL|$said|0"), out)
        }
        val exec = function("cmd_exec")
        assertTrue(exec.indexOf(" settle ") in 1 until exec.indexOf("run_recheck"))
        // the switch is after the last point a cancel is honoured at, and the guard before anything is made
        val convert = function("action_convert")
        assertTrue(convert.lastIndexOf("run_safe_point") < convert.indexOf(">\"\$RUN_DIR/switching\""))
        assertTrue(convert.indexOf("cv_guard ||") in 1 until convert.indexOf("dk_daemon"))
    }

    private companion object {
        /** A box in a temporary directory, its commands only said. */
        val SETTLE = """
            d=@(mktemp -d); trap 'rm -rf "@d"' EXIT
            CV_GUARD=@d/guard; : >"@CV_GUARD"; : >"@d/plan"; mkdir "@d/state"
            [ @there = false ] || : >"@d/state/docker"
            run_dir() { echo "@d"; }
            plan() { case @1 in id) echo 0a1b2c ;; mode) echo @to ;; esac; }
            inst_paths() { in_state=@d/state in_root=@d/root in_unit=u.service; }
            run_phase() { :; }
            run_cmd() { @*; }
            cv_bound() { :; }
            docker() { :; }
            systemctl() { :; }
            mf_undo() { echo undo; }
            host_undo() { :; }
            mf_host_of() { :; }
            mf_write() { echo "manifest @(echo "@MF_OBJECTS" | grep -o '^container\|^unit')"; }
            inst_sweep() { echo sweep; }
            inst_ctr_gone() { echo "gone @1"; }
            cv_lines() { echo no; }
            cv_running() { @runs; }
            cv_up() { echo "up @1"; @olds; }
            cv_verify() { :; }
            cv_guard_rm() { rm -f "@CV_GUARD"; }
            run_result() { echo "@1"; [ ! -e "@CV_GUARD" ] || echo guarded; exit 0; }
            cmd_settle r
        """.trimIndent().replace('@', '$') + "\n"
    }
}

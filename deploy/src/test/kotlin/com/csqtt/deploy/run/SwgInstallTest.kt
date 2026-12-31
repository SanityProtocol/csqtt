// SPDX-FileCopyrightText: 2026 SanityProtocol
// SPDX-License-Identifier: PolyForm-Noncommercial-1.0.0
package com.csqtt.deploy.run

import com.csqtt.deploy.bundle.Bundle
import com.csqtt.deploy.inspect.Inventory
import com.csqtt.deploy.inspect.Preflight
import com.csqtt.deploy.inspect.SwgHost
import com.csqtt.deploy.wire.LineCodec
import com.csqtt.deploy.wire.Report
import java.io.File
import java.util.Random
import java.util.concurrent.TimeUnit

import org.junit.Assert.assertEquals
import org.junit.Test

/** swgPanel installed and removed by the app (card p3-create-swg; CREATE-NEW-PLAN §1.5, §3.2, §3.3). */
class SwgInstallTest {
    private fun box(vararg lines: String): Pair<Preflight, Inventory> {
        val text = lines.joinToString("") { "CSQTT_$it\n" } + "CSQTT_END|${lines.size}\n"
        val l = (LineCodec.parse(text) as Report.Complete).lines
        return Preflight.from(l) to Inventory.from(l)
    }

    private val ubuntu = arrayOf("PRE|os|id=ubuntu|version=24.04|like=debian|name=Ubuntu 24.04.1 LTS|kernel=6.8", "PRE|arch|machine=x86_64",
        "PRE|init|systemd=1|version=255|pid1=systemd|systemd_run=1", "PRE|declarative|kind=|etc_ro=0", "PRE|port80|holder=",
        "PRE|ipv4|dev=eth0|via=203.0.113.1|src=203.0.113.77|addrs=203.0.113.77/24")

    @Test
    fun aMastersPlanCarriesItsInputsAndItsPasswordApart() {
        val m = SwgMaster("203.0.113.77", 443, true, "admin482", "testovyy", "203.0.113.77", docker = false)
        val plan = SwgInstall.masterPlan(m, "Wq3n-F8sL-x2Rk")
        val v = plan.planText().lines().filter { '=' in it }.associate { it.substringBefore('=') to it.substringAfter('=') }
        assertEquals("swg-install", v["action"])
        assertEquals(listOf("master", "bare", "main", "letsencrypt-ip", "443"), listOf(v["role"], v["method"], v["ref"], v["tls"], v["ports"]))
        assertEquals("testovyy", v["node_name"])
        // the password is the plan's secret, never in its readable file
        assertFalse("Wq3n-F8sL-x2Rk" in plan.planText())
        assertEquals("pass=Wq3n-F8sL-x2Rk\n", plan.secretsText())
        // the certificate word as swgPanel's installers take it
        assertEquals("letsencrypt", m.copy(address = "panel.example.net").tls)
        assertEquals("selfsigned", m.copy(letsEncrypt = false).tls)
        assertEquals("selfsigned", m.copy(address = "10.0.0.5").tls)
        assertEquals("docker", SwgInstall.masterPlan(m.copy(docker = true), "p").planText().lines().first { it.startsWith("method=") }.substringAfter('='))
        // a retry over a half-installed master: its own panel may hold the port, which run_recheck would refuse (V-ek-1)
        assertEquals("", SwgInstall.masterPlan(m, "pw", again = true).values["ports"])
    }

    @Test
    fun aNodeJoinsAtItsPanelsChannelTrustingItAsTheAppDoes() {
        val ca = SwgInstall.nodePlan(SwgNode("https://panel.example.net", "Сервер_2", "198.51.100.20", true, ref = "dev"), "tok")
        val v = ca.planText().lines().filter { '=' in it }.associate { it.substringBefore('=') to it.substringAfter('=') }
        assertEquals(listOf("node", "docker", "dev", "yes", ""), listOf(v["role"], v["method"], v["ref"], v["verify"], v["fp"]))
        assertEquals("token=tok\n", ca.secretsText())
        val pinned = SwgInstall.nodePlan(SwgNode("https://203.0.113.5", "n", "198.51.100.20", false, ref = "", pin = "ab".repeat(32)), "tok")
        val p = pinned.planText().lines().filter { '=' in it }.associate { it.substringBefore('=') to it.substringAfter('=') }
        assertEquals(listOf("main", "no", "ab".repeat(32)), listOf(p["ref"], p["verify"], p["fp"]))
        val auto = SwgInstall.nodePlan(SwgNode("https://203.0.113.5", "n", "x", false, ref = "", pin = null), "tok").planText()
        assertTrue("\nverify=\n" in auto && "\nfp=\n" in auto, auto)
        assertEquals("0", SwgInstall.uninstallPlan(false).planText().lines().first { it.startsWith("keep_data=") }.substringAfter('='))
    }

    @Test
    fun aMastersProposalTakesWhatIsFree() {
        val (pre, inv) = box(*ubuntu)
        val m = SwgInstall.proposeMaster(pre, inv, "203.0.113.77", "Тестовый", random = Random(1))
        assertEquals(Triple(443, true, "203.0.113.77"), Triple(m.port, m.letsEncrypt, m.endpoint))
        assertTrue(Regex("admin[1-9][0-9]{2}").matches(m.user), m.user)
        // 443 taken (nginx), 80 taken: 8443, and no Let's Encrypt
        val (pre2, inv2) = box(*ubuntu.map { if (it.startsWith("PRE|port80")) "PRE|port80|holder=nginx" else it }.toTypedArray(),
            "INV|listen|proto=tcp|addr=0.0.0.0|port=443|comm=nginx|pid=5")
        val m2 = SwgInstall.proposeMaster(pre2, inv2, "203.0.113.77", "x")
        assertEquals(8443 to false, m2.port to m2.letsEncrypt)
        // a WireGuard on UDP 443 is refused by run_recheck too (EK7); with 8443 taken as well, never swgPanel's own 8444/8445 (EK8)
        val (pre4, inv4) = box(*ubuntu, "INV|listen|proto=udp|addr=0.0.0.0|port=443|comm=|pid=",
            "INV|listen|proto=tcp|addr=0.0.0.0|port=8443|comm=caddy|pid=6")
        assertEquals(8446, SwgInstall.proposeMaster(pre4, inv4, "203.0.113.77", "x").port)
        assertEquals("testovyy", m.nodeName)
        // behind NAT (a private source address): the node's clients dial the address the app reached the box by
        val (pre3, inv3) = box(*ubuntu.map { if (it.startsWith("PRE|ipv4")) "PRE|ipv4|dev=eth0|via=10.0.0.1|src=10.0.0.5|addrs=10.0.0.5/24" else it }.toTypedArray())
        assertEquals("203.0.113.77", SwgInstall.proposeMaster(pre3, inv3, "203.0.113.77", "x").endpoint)
        assertTrue(Regex("[A-Za-z2-9]{4}-[A-Za-z2-9]{4}-[A-Za-z2-9]{4}").matches(SwgInstall.password(Random(2))))
    }

    @Test
    fun aNodesNameIsInThePanelsAlphabet() {
        // the installers' v_name takes ASCII only and names the node after the hostname otherwise (EK5): Russian transliterated
        assertEquals("khelsinki", SwgInstall.nodeName("Хельсинки"))
        assertEquals("server_2", SwgInstall.nodeName("Сервер 2"))
        assertEquals("shchelkovo", SwgInstall.nodeName("Щёлково"))
        assertTrue(SwgInstall.nodeNameOk(SwgInstall.nodeName("Объект №5")))
        assertFalse(SwgInstall.nodeNameOk("Хельсинки"))
        assertFalse(SwgInstall.nodeNameOk(""))
        assertEquals("msk-main", SwgInstall.nodeName("msk-main (old!)").removeSuffix("_old"))
        assertEquals("203-0-113-77", SwgInstall.nodeName("  ", "203.0.113.77"))
        // a VPS named by its address keeps its shape (the verify's EK12: the live run's node was «1572286667»)
        assertEquals("157-228-66-67", SwgInstall.nodeName("157.228.66.67"))
        assertEquals(40, SwgInstall.nodeName("x".repeat(60)).length)
        assertEquals("node", SwgInstall.nodeName("!!!", "..."))
    }

    @Test
    fun anInstallStopsBeforeItRunsWhereSwgPanelIsNotTested() {
        val (pre, inv) = box(*ubuntu)
        assertEquals(emptyList<Any>(), SwgInstall.stops(pre, SwgHost.from(pre, inv), docker = false))
        fun stops(vararg replace: Pair<String, String>, docker: Boolean = false, extra: Array<String> = emptyArray()): List<SwgStop> {
            val lines = ubuntu.map { l -> replace.firstOrNull { l.startsWith(it.first) }?.second ?: l }.toTypedArray() + extra
            val (p, i) = box(*lines)
            return SwgInstall.stops(p, SwgHost.from(p, i), docker).map { it.first }
        }
        assertEquals(listOf(SwgStop.OS), stops("PRE|os" to "PRE|os|id=debian|version=10|like=|name=Debian 10|kernel=4"))
        assertEquals(listOf(SwgStop.OS), stops("PRE|os" to "PRE|os|id=ubuntu|version=18.04|like=debian|name=Ubuntu 18.04|kernel=4"))
        assertEquals(listOf(SwgStop.OS), stops("PRE|os" to "PRE|os|id=almalinux|version=9.4|like=rhel|name=Alma 9|kernel=5"))
        assertEquals(listOf(SwgStop.OS), stops("PRE|os" to "PRE|os|id=debian|version=|like=|name=Debian trixie/sid|kernel=6"))
        assertEquals(emptyList<Any>(), stops("PRE|os" to "PRE|os|id=debian|version=12|like=|name=Debian 12|kernel=6"))
        assertEquals(listOf(SwgStop.ARCH), stops("PRE|arch" to "PRE|arch|machine=armv7l"))
        assertEquals(listOf(SwgStop.DECLARATIVE), stops("PRE|declarative" to "PRE|declarative|kind=nixos|etc_ro=1"))
        assertEquals(listOf(SwgStop.NO_SYSTEMD), stops("PRE|init" to "PRE|init|systemd=0|version=|pid1=init|systemd_run=0"))
        val swg = "PRE|swg|panel=|panel_state=|node=bare|node_state=failed|version=|domain=|port=|base=|panel_url=|node_key=|recovery="
        assertEquals(listOf(SwgStop.SWG_PRESENT), stops(extra = arrayOf(swg + "0")))
        // «Повторить» of the app's own install that did not finish goes over what it left (EK3); a recovery still stops it
        val (pa, ia) = box(*ubuntu, swg + "0")
        assertEquals(emptyList<Any>(), SwgInstall.stops(pa, SwgHost.from(pa, ia), docker = false, again = true))
        // a kept login is no swgPanel: an install is offered (R7)
        val (pk, ik) = box(*ubuntu, "PRE|swg|panel=|panel_state=|node=|node_state=|version=|domain=|port=|base=|panel_url=|node_key=|recovery=0|kept=bare|acme=0")
        assertEquals(emptyList<Any>(), SwgInstall.stops(pk, SwgHost.from(pk, ik), docker = false))
        assertEquals(listOf(SwgStop.SWG_PRESENT, SwgStop.RECOVERY), stops(extra = arrayOf(swg + "1")))
        assertEquals(listOf(SwgStop.UNREACHABLE), stops(extra = arrayOf("PRE|reach|host=raw.githubusercontent.com|dns=1|https=failed",
            "PRE|reach|host=acme-v02.api.letsencrypt.org|dns=0|https=skipped")))
        // a Docker install pulls its images from ghcr.io (EK13); bare-metal does not need it
        val ghcr = arrayOf("PRE|reach|host=ghcr.io|dns=1|https=failed")
        assertEquals(listOf(SwgStop.UNREACHABLE), stops(docker = true, extra = ghcr))
        assertEquals(emptyList<Any>(), stops(docker = false, extra = ghcr))
        val snap = "PRE|docker|bin=/snap/bin/docker|version=|flavour=snap|enabled=|active=|rootless=0"
        assertEquals(listOf(SwgStop.DOCKER_FLAVOUR), stops(docker = true, extra = arrayOf(snap)))
        assertEquals(emptyList<Any>(), stops(docker = false, extra = arrayOf(snap)))
    }

    // ---- run.sh's swgPanel parts, run on this machine's sh with the box's tools stubbed ---------------------------------------

    private val script = Bundle.bytes("run.sh").toString(Charsets.UTF_8)

    private fun fn(name: String) = "$name() {" + script.substringAfter("\n$name() {").substringBefore("\n}\n") + "\n}\n"

    /** swg_stream with what watches it (2.6.1 item 31); [quietAsk]: the seconds of silence after which a stop is taken. */
    private fun stream(quietAsk: Int = 600) = "SWG_QUIET_ASK=$quietAsk\n" +
        listOf("apt_lock_holder", "run_up", "swg_quiet", "swg_watch", "swg_cut", "swg_stream").joinToString("") { fn(it) }

    private fun sh(dir: File, body: String): Pair<Int, String> {
        val f = File(dir, "t.sh")
        f.writeText(Bundle.bytes("lib/marker.sh").toString(Charsets.UTF_8) + "RUN_DIR=${dir.path} RUN_LOG=${dir.path}/log RUN_STEP=\"swg install\"\n" +
            fn("run_redact") + fn("run_emit") + body)
        val proc = ProcessBuilder("sh", f.path).directory(dir).redirectErrorStream(true).start()
        assertTrue(proc.waitFor(60, TimeUnit.SECONDS))
        return proc.exitValue() to proc.inputStream.bufferedReader().readText()
    }

    @Test
    fun theInstallersOutputStreamsRedactedAndItsStatusComesBack() {
        val dir = kotlin.io.path.createTempDirectory("swg-stream").toFile()
        try {
            File(dir, "secrets").writeText("pass=S3CRET-pw\n")
            val (rc, out) = sh(dir, stream() +
                "swg_stream sh -c 'printf \"\\033[0;32m✓\\033[0m login admin482 / S3CRET-pw\\r\\nsecond\\n\"; exit 3'; echo \"rc=\$?\"\n")
            assertEquals(out, 0, rc)
            assertTrue("rc=3" in out, out)
            val log = File(dir, "log").readText()
            assertTrue("CSQTT_OUT|✓ login admin482 / ***\n" in log, log)
            assertTrue("CSQTT_OUT|second\n" in log, log)
            assertFalse("S3CRET" in log, log)
            // no secrets file at all (an uninstall carries none): every line still passes, none taken for a secret
            File(dir, "secrets").delete()
            File(dir, "log").delete()
            sh(dir, stream() + "swg_stream sh -c 'echo one; echo two'\n")
            assertEquals(listOf("CSQTT_STEP|swg install|sh -c echo one; echo two", "CSQTT_OUT|one", "CSQTT_OUT|two"), File(dir, "log").readLines())
        } finally {
            dir.deleteRecursively()
        }
    }

    /**
     * 2.6.1 item 31: a silent installer may be stopped by the user, and by nobody else — with all it started, one that ignores
     * the first signal too; never while a package manager works, nor by a cancel from before it was offered.
     */
    @Test
    fun aSilentInstallerIsStoppedWhenTheUserAsksAndNeverByItself() {
        fun run(body: String): Pair<String, File> {
            val dir = kotlin.io.path.createTempDirectory("swg-quiet").toFile()
            return sh(dir, stream(quietAsk = 4) + body).second to dir
        }
        val end = "rc=$?; [ ! -e \$RUN_DIR/cut ] || echo CUT; echo rc=\$rc\n"
        val asks = "(while [ ! -e \$RUN_DIR/stoppable ]; do sleep 1; done; : >\$RUN_DIR/cancel) &\n"
        fun later(body: String) = java.util.concurrent.CompletableFuture.supplyAsync({ run(body) }, java.util.concurrent.Executor { Thread(it).start() })
        // silent for longer than the offer and nobody asks: it goes on to its own end
        val slow = later("swg_stream sh -c 'echo a; sleep 12; echo b; exit 3'; $end")
        // asked: it ends, with the child it left in the background and the trap it set against the first signal
        val asked = later(asks + "swg_stream sh -c 'trap : TERM; sleep 987 & echo $! >$0; echo a; while :; do sleep 1; done' \$RUN_DIR/child; " +
            "$end kill -s 0 $(cat \$RUN_DIR/child) 2>/dev/null && echo ALIVE\n")
        // a cancel that came before the installer began: not taken, neither before the offer nor at it
        val early = later(": >\$RUN_DIR/cancel; swg_stream sh -c 'echo a; sleep 12; echo b'; $end")
        // the package lock is held once it was asked: only when the lock is free
        val lock = later("apt_lock_holder() { [ ! -e \$RUN_DIR/cancel ] || [ -e \$RUN_DIR/free ] || echo apt; }\n" + asks +
            "(while [ ! -e \$RUN_DIR/cancel ]; do sleep 1; done; sleep 8; [ ! -e \$RUN_DIR/cut ] && echo HELD; : >\$RUN_DIR/free) &\n" +
            "swg_stream sh -c 'echo a; sleep 987'; $end")
        assertEquals("rc=3\n", slow.get().first)
        assertTrue("CSQTT_OUT|b" in File(slow.get().second, "log").readText())
        assertEquals("CUT\nrc=137\n", asked.get().first)
        assertEquals("rc=0\n", early.get().first)
        assertEquals("HELD\nCUT\nrc=143\n", lock.get().first)
        for (d in listOf(slow, asked, early, lock)) d.get().second.deleteRecursively()
    }

    /** The heartbeat tells how long the installer has been silent, and a cancel is taken inside it only while that is offered. */
    @Test
    fun aSilentInstallerIsSaidAndACancelIsTakenOnlyWhileItIsOffered() {
        val dir = kotlin.io.path.createTempDirectory("swg-beat").toFile()
        try {
            fun beat(quiet: Int): String {
                File(dir, "log").delete()
                sh(dir, stream() + fn("run_beat_stop") + fn("run_beat_start") + "swg_quiet() { echo $quiet; }\nRUN_BEAT=''\n" +
                    "run_beat_start 'the swgPanel installer'; sleep 6; run_beat_stop\n")
                return File(dir, "log").readLines().first()
            }
            assertEquals("CSQTT_BEAT|the swgPanel installer", beat(299))
            assertEquals("CSQTT_BEAT|the swgPanel installer: quiet 5", beat(300))
            File(dir, "switching").writeText("")
            val cancel = "systemctl() { echo active; }\nrun_dir() { echo \$RUN_DIR; }\n" + fn("cmd_cancel") + "cmd_cancel r1\n"
            assertTrue("CSQTT_CANCEL|refused|" in sh(dir, cancel).second)
            assertFalse(File(dir, "cancel").exists())
            File(dir, "stoppable").writeText("")
            assertEquals("CSQTT_BEAT|the swgPanel installer: quiet 12, stoppable", beat(740))
            assertTrue("CSQTT_CANCEL|requested|" in sh(dir, cancel).second)
            assertTrue(File(dir, "cancel").exists())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun theInstallerGetsItsInputsByEnvironmentAndNoneOnItsCommandLine() {
        val dir = kotlin.io.path.createTempDirectory("swg-install").toFile()
        try {
            val plan = SwgInstall.masterPlan(SwgMaster("203.0.113.77", 8443, false, "admin482", "testovyy", "203.0.113.77", false), "S3CRET-pw")
            File(dir, "plan").writeText(plan.planText())
            File(dir, "secrets").writeText(plan.secretsText())
            val stubs = """
                plan() { sed -n "s/^${'$'}1=//p" "${'$'}RUN_DIR/plan" | head -n 1; }
                getent() { echo "root:x:0:0:root:/root:/bin/bash"; }
                swg_python() { :; }; swg_fetch() { :; }; run_safe_point() { :; }; run_beat_start() { :; }; run_beat_stop() { :; }
                run_phase() { RUN_STEP=${'$'}1; }
                run_result() { echo "RESULT ${'$'}1 [${'$'}2]"; exit 0; }
                run_cmd() { "${'$'}@"; }
                swg_door() { :; }
                docker() { echo "DOCKER ${'$'}* PW=${'$'}{PANEL_PASSWORD-unset}"; }
                mkdir -p "${'$'}RUN_DIR/bin"; PATH=${'$'}RUN_DIR/bin:${'$'}PATH
                cat >"${'$'}RUN_DIR/bin/bash" <<'EOF'
                #!/bin/sh
                echo "ARGS ${'$'}*"; env | grep -E '^(HOME|ROLE|PANEL_DOMAIN|PORT|TLS_MODE|BASIC_USER|BASIC_PASS|HOST_NODE_NAME|SWG_ON_CONFLICT|SWG_OTHER_PANEL|SWG_RESULT_FILE|SWG_REF)=' | sort
                    [ -n "${'$'}NO_VERDICT" ] || echo '{"v": 1, "ok": true}' >"${'$'}SWG_RESULT_FILE"; exit 0
                EOF
                chmod +x "${'$'}RUN_DIR/bin/bash"
            """.trimIndent() + "\n"
            val (_, out) = sh(dir, stream() + fn("swg_home") + stubs + fn("action_swg_install") + "HOME=/nonexistent action_swg_install\n")
            assertTrue("RESULT ok []" in out, out)
            // a 0 with no verdict is an installer that stopped before installing (swgPanel's lib/common.sh; the review's ES6)
            val (_, none) = sh(dir, stream() + fn("swg_home") + stubs + fn("action_swg_install") + "export NO_VERDICT=1; action_swg_install\n")
            assertTrue("RESULT failed-not-rolled-back [swgPanel's installer ended with no verdict (status 0)]" in none, none)
            val log = File(dir, "log").readText()
            assertTrue("CSQTT_OUT|ARGS ${dir.path}/bootstrap.sh bare-metal master -on-conflict abort" in log, log)
            for (kv in listOf("HOME=/root", "ROLE=master", "PANEL_DOMAIN=203.0.113.77", "PORT=8443", "TLS_MODE=selfsigned", "BASIC_USER=admin482",
                "HOST_NODE_NAME=testovyy", "SWG_ON_CONFLICT=abort", "SWG_OTHER_PANEL=abort", "SWG_REF=main",
                "SWG_RESULT_FILE=${dir.path}/swg-result.json")) assertTrue("CSQTT_OUT|$kv\n" in log, kv + "\n" + log)
            // the password reached the installer's environment (redacted in the log) and no command line
            assertTrue("CSQTT_OUT|BASIC_PASS=***\n" in log, log)
            assertFalse("S3CRET" in log, log)
            assertFalse(log.lines().any { it.startsWith("CSQTT_STEP|") && "PASS" in it }, log)
            // a Docker master: the panel is made once more with the password out of compose's environment, so the container
            // keeps the .env's placeholder and not the password (the review's ES1)
            val docker = SwgInstall.masterPlan(SwgMaster("203.0.113.77", 8443, false, "admin482", "testovyy", "203.0.113.77", true), "S3CRET-pw")
            File(dir, "plan").writeText(docker.planText())
            val (_, d) = sh(dir, stream() + fn("swg_home") + stubs + fn("action_swg_install") +
                "SWG_DOCKER_DIR=${dir.path}; action_swg_install\n")
            assertTrue("RESULT ok []" in d, d)
            assertTrue("DOCKER compose --profile master up -d swg-panel PW=unset" in d, d)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun thePanelsDoorIsReadPastTheCommentsSwgPanelsEnvCarries() {
        val dir = kotlin.io.path.createTempDirectory("swg-door").toFile()
        try {
            val block = script.substringAfter("\nSWG_RAW=").substringBefore("\n# journal <instance id>").let { "SWG_RAW=$it" }
                .replace("/etc/swg-panel/install.conf", "${dir.path}/install.conf").replace("/opt/swg-panel-docker", "${dir.path}/docker")
            File(dir, "docker").mkdirs()
            // a Docker panel: no install.conf, its .env as install-docker.sh writes it
            File(dir, "docker/.env").writeText("PANEL_LOCAL_PORT=8089   # dedicated STABLE plain-HTTP loopback port\n")
            assertEquals("8089", sh(dir, block + "swg_door\n").second.trim())
            // a bare master's install.conf; none of either: no door
            File(dir, "install.conf").writeText("LOCAL_PORT=\"8088\"\n")
            assertEquals("8088", sh(dir, block + "swg_door\n").second.trim())
            File(dir, "install.conf").delete(); File(dir, "docker/.env").delete()
            assertEquals("", sh(dir, block + "swg_door\n").second.trim())
        } finally {
            dir.deleteRecursively()
        }
    }

    /** `ufw status` as ufw 0.36.2 prints it: who may come in, not that a rule is there (item 45). */
    @Test
    fun ufwIsOpenOnlyToEverybody() {
        val dir = kotlin.io.path.createTempDirectory("ufw").toFile()
        val check = script.lineSequence().single { it.startsWith("host_ufw_open()") } + "\nufw() { cat \"${'$'}RUN_DIR/open\"; }\nhost_ufw_open 41222/tcp && echo open || echo closed\n"
        fun said(rule: String): String {
            File(dir, "open").writeText("Status: active\n\nTo                         Action      From\n--                         ------      ----\n$rule\n\n")
            return sh(dir, check).second.trim()
        }
        try {
            assertEquals("open", said("41222/tcp                  ALLOW       Anywhere"))
            assertEquals("open", said("41222/tcp                  ALLOW       Anywhere                   # sqc-0a1b2c"))
            for (rule in listOf(
                "41222/tcp                  ALLOW       198.51.100.7", "41222/tcp (v6)             ALLOW       Anywhere (v6)",
                "41222/tcp                  DENY        Anywhere", "141222/tcp                 ALLOW       Anywhere", "41222/tcp on eth0          ALLOW       Anywhere",
            )) assertEquals(rule, "closed", said(rule))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun aPortIsOpenedOnlyWhereClosedAndClosedOnlyWhereTheAppOpenedIt() {
        val dir = kotlin.io.path.createTempDirectory("swg-fw").toFile()
        try {
            val block = script.substringAfter("\nSWG_RAW=").substringBefore("\n# journal <instance id>").let { "SWG_RAW=$it" }
                .replace("/var/lib/sanityprotocol", dir.path)
            val ufw = script.lineSequence().single { it.startsWith("host_ufw_open()") } + "\n" + """
                host_fw_mode() { echo ufw; }
                ufw() { echo "ufw ${'$'}*" >>"${'$'}RUN_DIR/calls"; [ "${'$'}1" = status ] && cat "${'$'}RUN_DIR/open" 2>/dev/null; return 0; }
            """.trimIndent() + "\n"
            // closed: opened and recorded
            var (_, out) = sh(dir, block + ufw + "cmd_fw_open csqtt0 56002\n")
            assertTrue("CSQTT_SWG|fw|ufw" in out, out)
            assertEquals("csqtt0 56002 ufw -\n", File(dir, "swg-ports").readText())
            assertTrue("ufw allow 56002/udp comment csqtt-app csqtt0" in File(dir, "calls").readText())
            // already open (someone else's rule): left, not recorded, so never closed by us
            File(dir, "open").writeText("56004/udp                  ALLOW       Anywhere\n")
            File(dir, "calls").delete()
            sh(dir, block + ufw + "cmd_fw_open csqtt2 56004\n")
            assertFalse("allow" in File(dir, "calls").readText())
            assertEquals("csqtt0 56002 ufw -\n", File(dir, "swg-ports").readText())
            // a rule for one address opens nothing to the phones (item 45): ours goes beside it, and is the one closed again
            File(dir, "open").writeText("56006/udp                  ALLOW       198.51.100.7\n56006/udp (v6)             ALLOW       Anywhere (v6)\n")
            sh(dir, block + ufw + "cmd_fw_open csqtt3 56006\n")
            assertTrue("ufw allow 56006/udp comment csqtt-app csqtt3" in File(dir, "calls").readText())
            sh(dir, block + ufw + "cmd_fw_close csqtt3\n")
            assertEquals("csqtt0 56002 ufw -\n", File(dir, "swg-ports").readText())
            // a server gone: its port closed and forgotten; another's stays
            File(dir, "swg-ports").appendText("csqtt5 56010 ufw -\n")
            sh(dir, block + ufw + "cmd_fw_close csqtt0 'bad name'\n")
            assertTrue("ufw delete allow 56002/udp" in File(dir, "calls").readText())
            assertEquals("csqtt5 56010 ufw -\n", File(dir, "swg-ports").readText())
            // everything (an uninstall): the record goes too
            sh(dir, block + ufw + "swg_ports_close ''\n")
            assertFalse(File(dir, "swg-ports").exists())
            // an iptables box: nothing of ours would outlive a reboot there — said, not done
            out = sh(dir, block + "host_fw_mode() { echo iptables; }\ncmd_fw_open csqtt0 56002\n").second
            assertTrue("CSQTT_SWG|fw|manual" in out, out)
            // a bad name or port is refused before anything
            out = sh(dir, block + ufw + "cmd_fw_open 'a;b' 56002\n").second
            assertTrue("CSQTT_SWG|error|bad server or port" in out, out)
        } finally {
            dir.deleteRecursively()
        }
    }
}

// kotlin.test's order (the condition first) over JUnit's
private fun assertTrue(condition: Boolean, message: String = "") = org.junit.Assert.assertTrue(message, condition)
private fun assertFalse(condition: Boolean, message: String = "") = org.junit.Assert.assertFalse(message, condition)

// SPDX-FileCopyrightText: 2026 SanityProtocol
// SPDX-License-Identifier: PolyForm-Noncommercial-1.0.0
package com.csqtt.deploy.run

import com.csqtt.deploy.inspect.Classifier
import com.csqtt.deploy.inspect.Finding
import com.csqtt.deploy.inspect.Inventory
import com.csqtt.deploy.inspect.Level
import com.csqtt.deploy.inspect.Preflight
import com.csqtt.deploy.inspect.PreflightRules
import com.csqtt.deploy.plan.Proposal
import com.csqtt.deploy.plan.Proposer
import com.csqtt.deploy.plan.Version
import com.csqtt.deploy.wire.LineCodec
import com.csqtt.deploy.wire.Report
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.concurrent.TimeUnit

/**
 * The one-line install (bootstrap.sh, csqtt 2.6.1 item 9) makes the app's decisions in shell: here each is held to the engine's
 * own, on the deploy zoo's real reports and on boxes made for one question each.
 */
class OneLinerTest {
    private val script = File(checkNotNull(System.getProperty("csqtt.bootstrap"))).readText().substringBeforeLast("main \"\$@\"")

    private val fixtures = checkNotNull(File(checkNotNull(Classifier::class.java.getResource("fixtures")).toURI())
        .listFiles { f -> f.name.endsWith(".report") }).associate { it.name.removeSuffix(".report") to it.readText() }

    /** bootstrap.sh's functions, then [body], [input] on stdin. */
    private fun bash(body: String, input: String = ""): List<String> {
        val dir = Files.createTempDirectory("oneliner").toFile()
        try {
            val file = File(dir, "s.sh").apply { writeText(script + body) }
            val stdin = File(dir, "in").apply { writeText(input) }
            val proc = ProcessBuilder("bash", file.path).redirectErrorStream(true).redirectInput(stdin).start()
            val out = proc.inputStream.bufferedReader().readText()
            assertTrue(proc.waitFor(60, TimeUnit.SECONDS))
            return out.lines().filter { it.isNotEmpty() }
        } finally {
            dir.deleteRecursively()
        }
    }

    private fun judge(report: String, udp: String = "", web: String = "", seed: Int = 7) = bash("judge $seed '$udp' '$web'\n", report)

    /** A box: a real report with [add]ed lines and its [checks] replaced. */
    private fun box(vararg add: String, from: String = "debian-12-genericcloud-amd64", checks: Map<String, String> = emptyMap()): String {
        val lines = fixtures.getValue(from).lines().filter { it.isNotEmpty() && !it.startsWith("CSQTT_END|") }
            .map { line -> checks.entries.firstOrNull { line.startsWith("CSQTT_PRE|${it.key}|") }?.let { "CSQTT_PRE|${it.key}|${it.value}" } ?: line } + add
        return lines.joinToString("\n") + "\nCSQTT_END|${lines.size}\n"
    }

    /** The shell refuses what the engine refuses, and its new server is one the engine finds nothing wrong with. */
    private fun agrees(name: String, report: String, seed: Int = 7) {
        val lines = (LineCodec.parse(report) as Report.Complete).lines
        val said = judge(report, seed = seed)
        val stops = said.filter { it.startsWith("stop|") }.map { it.split('|')[1] }.toSet()
        val own = setOf("NO_SLOT", "NO_SUBNET")
        val expected = PreflightRules.stops(PreflightRules.verdicts(Preflight.from(lines), System.currentTimeMillis() / 1000)).map { it.finding.name }.toSet()
        assertEquals(name, expected, stops - own)
        val inv = Inventory.from(lines)
        val classification = Classifier.classify(inv)
        val engine = runCatching { Proposer.propose(classification, inv) }
        assertEquals("$name: $said", engine.isSuccess, stops.none { it in own })
        if (engine.isFailure) return
        val v = said.filter { '=' in it && '|' !in it }.associate { it.substringBefore('=') to it.substringAfter('=') }
        val mine = Proposal("0a1b2c", v.getValue("iface"), v.getValue("subnet"), v.getValue("udp").toInt(), v.getValue("web").toInt(), v.getValue("slot").toInt())
        assertEquals("$name: $said", emptyList<Any>(), Proposer.problems(mine, classification, inv))
        val app = engine.getOrThrow()
        assertEquals(name, Triple(app.iface, app.subnet, app.slot), Triple(mine.iface, mine.subnet, mine.slot))
        assertTrue(name, mine.udpPort in Proposer.PORT_LO..Proposer.PORT_HI && mine.webPort in Proposer.PORT_LO..Proposer.PORT_HI)
    }

    @Test
    fun everyRealBoxIsJudgedAsTheAppJudgesIt() {
        assertTrue(fixtures.size > 30)
        for ((name, report) in fixtures) agrees(name, report)
    }

    @Test
    fun eachRefusalIsTheApps() {
        val cases = listOf(
            "priv" to "uid=1000", "os" to "id=|version=|like=|name=", "os" to "id=debian|version=10|like=|name=Debian 10",
            "os" to "id=debian|version=|like=|name=sid", "os" to "id=ubuntu|version=18.04|like=debian|name=Ubuntu 18.04",
            "os" to "id=ubuntu|version=20.04|like=debian|name=Ubuntu 20.04", "os" to "id=centos|version=7|like=rhel|name=CentOS 7",
            "os" to "id=rocky|version=8.10|like=rhel centos fedora|name=Rocky", "os" to "id=fedora|version=39|like=|name=Fedora 39",
            "os" to "id=alpine|version=3.21.0|like=|name=Alpine", "os" to "id=archarm|version=|like=arch|name=Arch Linux ARM",
            "os" to "id=raspbian|version=12|like=debian|name=Raspbian 12",
            "init" to "systemd=0|version=|pid1=init|systemd_run=0", "init" to "systemd=1|version=219|pid1=systemd|systemd_run=0",
            "declarative" to "kind=nixos|etc_ro=0", "declarative" to "kind=|etc_ro=1", "arch" to "machine=mips", "virt" to "virt=wsl|wsl=1|container=",
            "tun" to "dev=0|probe=failed|error=no|module=absent", "tun" to "dev=1|probe=failed|error=no|module=absent",
            "tun" to "dev=1|probe=unsupported|error=|module=absent", "nat" to "probe=failed|error=x|iptables=1", "nat" to "probe=busy|error=x|iptables=1",
            "forwarding" to "ipv4=0|writable=0", "forwarding" to "ipv4=0|writable=1", "ipv4" to "dev=|via=|src=|addrs=",
            "ipv4" to "dev=br-wan|via=203.0.113.1|src=203.0.113.20|addrs=",
            "firewall" to "firewalld=inactive|ufw=absent|backend=nft|docker_forward=0|nft_drop=inet filter,|mixed=0|nftables_service=",
            "firewall" to "firewalld=active|ufw=absent|backend=nft|docker_forward=0|nft_drop=|mixed=1|nftables_service=",
            "disk" to "root_kb=1|varlib_kb=20000000|opt_kb=100000|docker_kb=", "disk" to "root_kb=1|varlib_kb=299999|opt_kb=|docker_kb=",
            "disk" to "root_kb=1|varlib_kb=300000|opt_kb=300000|docker_kb=", "rundir" to "noexec=/opt,",
        )
        for ((check, facts) in cases) agrees("$check $facts", box(checks = mapOf(check to facts)))
        // and every refusal the engine has is among them, with words of its own in the script
        val seen = cases.flatMap { (check, facts) -> judge(box(checks = mapOf(check to facts))).filter { it.startsWith("stop|") }.map { it.split('|')[1] } }.toSet()
        val all = Finding.entries.filter { it.level == Level.FAIL }.map { it.name }.toSet()
        assertEquals(all, seen)
        for (name in all + "NO_SLOT" + "NO_SUBNET") assertTrue(name, bash("why $name x\n").single() != "$name x")
    }

    @Test
    fun aNewServerStaysClearOfWhatIsHere() {
        fun route(dst: String, table: String = "main") = "CSQTT_INV|route|dst=$dst|dev=eth1|table=$table"
        fun kept(slot: Int, port: Int = 41000 + slot) = "CSQTT_INV|store|dir=/var/lib/sanityprotocol/csqtt/00000$slot|files=csqtt.db,manifest.json,unit.saved|lock=none|" +
            "schema=|env_keys=|public_ip=|domain=|kept_flags=--listen 0.0.0.0:$port --web-port ${port + 100} --config-dir /var/lib/sanityprotocol/csqtt/00000$slot " +
            "--instance sqc-00000$slot --iface sqc${slot - 2} --tun-addr 10.77.${slot - 2}.1/24 --instance-slot $slot|kept_release=2.6.0-01234567"
        agrees("two kept", box(kept(2), kept(3)))
        agrees("no slot left", box(*(2..7).map { kept(it) }.toTypedArray()))
        agrees("10.77 covered", box(route("10.77.0.0/16")))
        agrees("10/8 covered", box(route("10.0.0.0/8")))
        agrees("10/8 covered elsewhere", box(route("10.0.0.0/8", "100"), route("172.16.0.0/12", "100")))
        agrees("all covered by broad routes", box(route("10.0.0.0/8"), route("172.16.0.0/12"), route("192.168.0.0/16")))
        agrees("half the internet each", box(route("0.0.0.0/1"), route("128.0.0.0/1")))
        agrees("nothing free", box(route("10.0.0.0/8", "9"), route("172.16.0.0/12", "9"), route("192.168.0.0/16", "9")))
        agrees("addresses inside", box(route("10.0.0.0/8"), "CSQTT_INV|addr|dev=eth1|cidr=10.77.0.5/23", route("10.77.2.7")))
        // (the ports are drawn: on a box with one in ten free, a draw that did not look would soon take a busy one. Not fewer: the
        // app's own proposal gives up after 10 000 draws)
        val busy = box(*(40_000..59_999).filter { it % 10 != 0 }.map { "CSQTT_INV|listen|proto=udp|addr=0.0.0.0|port=$it|comm=x|pid=1" }.toTypedArray())
        for (seed in 1..5) agrees("few ports, seed $seed", busy, seed)
        // the ports of servers of old are taken when typed and never drawn (card p3-backup): here only they and two more are free
        val old = box(*(40_000..59_999).filter { it !in Proposer.FAMILY_PORTS && it != 45_001 && it != 45_003 }
            .map { "CSQTT_INV|listen|proto=udp|addr=0.0.0.0|port=$it|comm=x|pid=1" }.toTypedArray())
        for (seed in 1..5) {
            val drawn = judge(old, seed = seed).filter { it.startsWith("udp=") || it.startsWith("web=") }.map { it.substringAfter('=').toInt() }
            assertEquals("seed $seed", setOf(45_001, 45_003), drawn.toSet())
        }
    }

    @Test
    fun aPortAskedForIsHeldToTheAppsRules() {
        val here = box("CSQTT_INV|listen|proto=tcp|addr=0.0.0.0|port=8443|comm=nginx|pid=1")
        val inv = Inventory.from((LineCodec.parse(here) as Report.Complete).lines)
        val c = Classifier.classify(inv)
        val fresh = Proposer.propose(c, inv)
        for (port in listOf(1023, 1024, 8443, 8444, 42821, 42899, 42900, 46000, 46001, 46002, 46003, 46004, 46100, 46101, 46102, 51820, 56000, 56009, 56010, 65535, 65536)) {
            val ok = Proposer.problems(fresh.copy(udpPort = port), c, inv).isEmpty()
            assertEquals("$port", ok, judge(here, udp = "$port").none { it.startsWith("bad|") })
            val web = Proposer.problems(fresh.copy(webPort = port), c, inv).isEmpty()
            assertEquals("the panel's $port", web, judge(here, web = "$port").none { it.startsWith("bad|") })
        }
        assertTrue("udp=12345" in judge(here, udp = "12345", web = "12346") && "web=12346" in judge(here, udp = "12345", web = "12346"))
        assertEquals(listOf("bad|12345"), judge(here, udp = "12345", web = "12345").filter { it.startsWith("bad|") })
        assertEquals(listOf("bad|44x"), judge(here, udp = "44x").filter { it.startsWith("bad|") })
    }

    @Test
    fun anOlderBuildIsToldAsTheAppTellsIt() {
        val versions = listOf("2.5.3", "2.6.0", "2.6.1", "2.6.1-2", "2.6.10", "2.10.0", "3.0.0")
        val pairs = versions.flatMap { a -> versions.map { b -> a to b } }
        val said = bash(pairs.joinToString("") { (a, b) -> "if older $a $b; then echo yes; else echo no; fi\n" })
        assertEquals(pairs.map { (a, b) -> if (checkNotNull(Version.parse(a)) < checkNotNull(Version.parse(b))) "yes" else "no" }, said)
    }

    /** A box with these servers of ours, and runs that only say what they were asked; then [command], [typed] on stdin. */
    private fun commanded(servers: String, command: String, typed: String, more: String = "") = bash("""
        STATE=${'$'}(mktemp -d) RUNS=${'$'}STATE/runs ROOT=${'$'}STATE/opt T=${'$'}STATE/t; mkdir -p ${'$'}T/up; trap 'rm -rf "${'$'}STATE"' EXIT
        ours() { printf '%s\n' $servers; }
        run_plan() { KIND=ok; echo "run: ${'$'}(tr '\n' ' ' <"${'$'}T/up/plan")"; }
        inspect() { : >"${'$'}T/judged"; echo 'CSQTT_PRE|docker|bin=/usr/bin/docker|flavour=docker|rootless=0' >"${'$'}T/report"; }; fetch_core() { CORE_SHA=0; }; older() { return 1; }; access() { echo "access ${'$'}1"; }
        $more
        $command
        """.trimIndent() + "\n", typed)

    private fun List<String>.runs() = filter { "run: " in it }.map { it.substringAfter("run: ").trim() }

    @Test
    fun nothingIsRemovedWithoutTheWord() {
        val one = "'0a1b2c server 2.6.0'"
        for (no in listOf("\n", "", "нет\n", "y\n", "д\n")) assertEquals(no, emptyList<String>(), commanded(one, "cmd_uninstall", no).runs())
        for (yes in listOf("удалить\n", "yes\n")) assertEquals(listOf("action=remove id=0a1b2c purge=1"), commanded(one, "cmd_uninstall", yes).runs())
        assertEquals(listOf("action=remove id=0a1b2c purge=1"), commanded(one, "cmd_uninstall", "", "YES=1").runs())
        // of several, the one picked; none without a pick, and -y does not choose
        val two = "$one '0a1b2d kept 2.6.0'"
        assertEquals(listOf("action=remove id=0a1b2d purge=1"), commanded(two, "cmd_uninstall", "2\nудалить\n").runs())
        for (no in listOf("\nудалить\n", "3\nудалить\n", "2\n\n")) assertEquals(no, emptyList<String>(), commanded(two, "cmd_uninstall", no).runs())
        assertEquals(emptyList<String>(), commanded(two, "cmd_uninstall", "", "YES=1").runs())
    }

    @Test
    fun aDockerServerIsRemovedOnlyWhileDockerAnswers() {
        val here = "mkdir ${'$'}STATE/0a1b2c; : >${'$'}STATE/0a1b2c/docker; docker()"
        assertEquals(emptyList<String>(), commanded("'0a1b2c docker 2.6.0'", "cmd_uninstall", "удалить\n", "$here { return 1; }").runs())
        assertEquals(1, commanded("'0a1b2c docker 2.6.0'", "cmd_uninstall", "удалить\n", "$here { return 0; }").runs().size)
    }

    @Test
    fun aMoveCutOffIsTheAppsToFinish() {
        fun kind(plan: String) = bash("""
            STATE=${'$'}(mktemp -d) RUNS=${'$'}STATE/runs; mkdir -p ${'$'}STATE/0a1b2c ${'$'}RUNS/1-a; trap 'rm -rf "${'$'}STATE"' EXIT
            echo '{"run":"1-a"}' >${'$'}STATE/0a1b2c/manifest.json; : >${'$'}RUNS/1-a/log; printf '$plan' >${'$'}RUNS/1-a/plan
            ours
            """.trimIndent() + "\n").single().split(' ')[1]
        assertEquals("move", kind("action=create\\nmove_role=standard\\n"))
        assertEquals("cut", kind("action=create\\nmove_role=\\n"))
        assertEquals("cut", kind("action=create\\n"))
        for (command in listOf("cmd_install", "cmd_uninstall")) {
            val said = commanded("'0a1b2c move 2.6.0'", command, "удалить\n")
            assertEquals(command, emptyList<String>(), said.runs())
            assertTrue("$said", said.any { "«Продолжить»" in it })
        }
    }

    @Test
    fun aStopStopsEveryUpdateAfterIt() {
        val two = "'0a1b2c server 2.6.0' '0a1b2d server 2.6.0'"
        assertEquals(2, commanded(two, "cmd_update", "y\n", "VERSION=2.6.1").runs().size)
        val stopped = "VERSION=2.6.1; run_plan() { KIND=failed-cleaned CAUSE=cancelled; echo 'run: x'; }"
        assertEquals(1, commanded(two, "cmd_update", "y\n", stopped).runs().size)
    }

    @Test
    fun aServerInDockerIsUpdatedInDockerAndMovedOut() {
        val both = "'0a1b2c server 2.6.1' '0a1b2d docker 2.6.0'"
        val updated = commanded(both, "cmd_update", "y\n", "VERSION=2.6.1; systemctl() { return 0; }").runs().single()
        assertTrue(updated, "id=0a1b2d " in updated && "mode=docker rootfs_sha256=" in updated && "expect_unit" !in updated)
        // moved: the one there is, or the one picked; asked once, and never on another build
        assertTrue(commanded("'0a1b2c server 2.6.1'", "cmd_convert", "\n", "VERSION=2.6.1").runs().single().let { "action=convert id=0a1b2c" in it && "mode=docker" in it })
        assertEquals(emptyList<String>(), commanded("'0a1b2c server 2.6.1'", "cmd_convert", "n\n", "VERSION=2.6.1").runs())
        // Docker is off: said before the question
        fun docker(active: Int, enabled: Int) = commanded("'0a1b2c server 2.6.1'", "cmd_convert", "n\n",
            "VERSION=2.6.1; systemctl() { case \$1 in is-active) return $active ;; *) return $enabled ;; esac; }").filter { it.startsWith("Docker ") }
        assertEquals(listOf("Docker сейчас выключен: он будет запущен и станет включаться при загрузке VPS."), docker(3, 1))
        assertEquals(listOf("Docker станет включаться при загрузке VPS."), docker(0, 1))
        assertEquals(emptyList<String>(), docker(0, 0))
        assertTrue(commanded("'0a1b2c server 2.6.1' '0a1b2d docker 2.6.1'", "cmd_convert", "2\ny\n", "VERSION=2.6.1").runs().single().endsWith("mode=systemd"))
        assertEquals(emptyList<String>(), commanded("'0a1b2c server 2.6.0'", "cmd_convert", "y\n", "VERSION=2.6.1").runs())
        assertEquals(emptyList<String>(), commanded("'0a1b2c kept 2.6.1'", "cmd_convert", "y\n", "VERSION=2.6.1").runs())
    }

    @Test
    fun aCertificateIsPutOnlyWhenTheServerTakesItAndTheOwnerSaysYes() {
        fun said(answer: String, typed: String, more: String) = commanded("'0a1b2c server 2.6.1'", "cmd_cert", typed, """
            VERSION=2.6.1; mkdir -p ${'$'}ROOT/0a1b2c/current ${'$'}STATE/0a1b2c; printf '#!/bin/sh\necho "$answer"\n' >${'$'}ROOT/0a1b2c/current/csqtt-server; chmod +x ${'$'}ROOT/0a1b2c/current/csqtt-server
            engine() { echo 'CSQTT_RB|panel_host|203.0.113.5'; }; $more
            """.trimIndent())
        val two = "CERT=/etc/f.pem KEY=/etc/k.pem"
        val good = "CSQTT_CERT|good|14.03.2027||vpn.example.com"
        val put = said(good, "y\n", "$two ADDRESS=vpn.example.com")
        assertEquals("action=cert id=0a1b2c cert_from=/etc/f.pem cert_key=/etc/k.pem panel_host=vpn.example.com", put.runs().single())
        assertTrue("$put", put.any { "Подписки со старым адресом" in it } && put.any { "до 14.03.2027" in it })
        assertTrue(said(good, "y\n", two).let { it.runs().single().endsWith("panel_host=203.0.113.5") && it.none { line -> "старым адресом" in line } })
        assertEquals(emptyList<String>(), said(good, "n\n", two).runs())
        // refused: nothing runs, and the address to add is named
        val refused = said("CSQTT_CERT|refused|host|Сертификат выдан на vpn.example.com, а панель открывается по 203.0.113.5", "y\n", two)
        assertEquals(emptyList<String>(), refused.runs())
        assertTrue("$refused", "Добавьте к команде: --address vpn.example.com" in refused)
        assertEquals(emptyList<String>(), said("", "y\n", two).runs())
        assertEquals(emptyList<String>(), said(good, "y\n", "CERT=/etc/f.pem").runs())
        // stopped, where there is something to stop
        assertEquals(emptyList<String>(), said(good, "y\n", "OFF=1").runs())
        assertEquals("action=cert id=0a1b2c cert_from= cert_key= panel_host=", said(good, "y\n", "OFF=1; : >${'$'}STATE/0a1b2c/cert_from").runs().single())
        // looked at: nothing runs
        val seen = said(good, "", "printf '/etc/f.pem\n/etc/k.pem\n' >${'$'}STATE/0a1b2c/cert_from; printf 'Ключ не от этого сертификата' >${'$'}STATE/0a1b2c/cert_why")
        assertTrue("$seen", seen.runs().isEmpty() && seen.any { "/etc/f.pem" in it } && "  действует до 14.03.2027" in seen && "  новый не принят: Ключ не от этого сертификата" in seen)
    }

    @Test
    fun dockerIsRefusedWhereTheAppRefusesIt() {
        for (facts in listOf("bin=", "bin=/usr/bin/docker|flavour=docker|rootless=0", "bin=/usr/bin/docker|flavour=docker|rootless=1",
            "bin=/snap/bin/docker|flavour=snap|rootless=0", "bin=/usr/bin/docker|flavour=podman|rootless=0")) {
            val report = box(checks = mapOf("docker" to facts))
            val app = DockerMode.refusal(Preflight.from((LineCodec.parse(report) as Report.Complete).lines))
            assertEquals(facts, app == null, bash("docker_why\n", report).isEmpty())
        }
    }

    @Test
    fun thePlansAreTheApps() {
        val core = Core(byteArrayOf(1, 2, 3), "2.6.1")
        val p = Proposal("0a1b2c", "sqc1", "10.77.4.0/24", 41234, 41235, 3)
        val create = CreateRun.plan(p, "203.0.113.5", core, Credentials.generate())
        assertEquals(create.planText().trim().lines(), bash("plan_create 0a1b2c sqc1 10.77.4.0/24 41234 41235 3 2.6.1 ${core.sha256} 203.0.113.5\n"))
        assertEquals(create.secrets.keys.toList(), Regex("printf 'main_password=.*'").find(script)!!.value.removePrefix("printf '").split("\\n").filter { '=' in it }.map { it.substringBefore('=') })

        val inv = Inventory.from((LineCodec.parse(fixtures.getValue("ours-byhand-noble")) as Report.Complete).lines)
        val ours = Classifier.classify(inv).installations.first { it.units.isNotEmpty() && UpdateRun.idOf(it) != null }
        val id = UpdateRun.idOf(ours)
        val update = UpdateRun.plan(ours, inv, core)
        assertEquals(update.planText().trim().lines(), bash("plan_update $id 2.6.1 ${core.sha256} ${update.values["expect_sha"]}\n"))
        val files = CertFiles("/etc/a b/fullchain.pem", "/etc/a b/privkey.pem")
        assertEquals(OwnCert.plan("0a1b2c", files, "vpn.example.com").planText().trim().lines(), bash("plan_cert 0a1b2c '${files.chain}' '${files.key}' vpn.example.com\n"))
        assertEquals(OwnCert.plan("0a1b2c", null, "").planText().trim().lines(), bash("plan_cert 0a1b2c '' '' ''\n"))
        assertEquals(Maintenance.remove(ours, purge = true).planText().trim().lines(), bash("plan_remove $id\n"))
        val pin = checkNotNull(Rootfs.pin("amd64"))
        val image = "VERSION=2.6.1 BASE=${'$'}URL/download/v2.6.1 ARCH=amd64 FS_SHA=${pin.sha256}\n"
        val into = UpdateRun.convert(ours, inv, RootfsChoice(pin, DockerMode.Source.Fetch(Rootfs.url("2.6.1", pin))))
        assertEquals(into.planText().trim().lines(), bash(image + "plan_convert $id server ${into.values["expect_sha"]}\n"))
        val out = UpdateRun.convert(ours, inv, null).planText().trim().lines().filterNot { it.startsWith("expect_unit=") }
        assertEquals(out, bash("plan_convert $id docker ${into.values["expect_sha"]}\n"))
    }
}

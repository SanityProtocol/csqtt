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
        // (the ports are drawn: many draws on a box whose range is mostly taken)
        val busy = box(*(40_000..59_990).map { "CSQTT_INV|listen|proto=udp|addr=0.0.0.0|port=$it|comm=x|pid=1" }.toTypedArray())
        for (seed in 1..5) agrees("few ports, seed $seed", busy, seed)
    }

    @Test
    fun aPortAskedForIsHeldToTheAppsRules() {
        val here = box("CSQTT_INV|listen|proto=tcp|addr=0.0.0.0|port=8443|comm=nginx|pid=1")
        val inv = Inventory.from((LineCodec.parse(here) as Report.Complete).lines)
        val c = Classifier.classify(inv)
        val fresh = Proposer.propose(c, inv)
        for (port in listOf(1023, 1024, 8443, 8444, 42821, 42899, 42900, 46000, 46001, 46003, 46100, 46101, 51820, 56000, 56009, 56010, 65535, 65536)) {
            val ok = Proposer.problems(fresh.copy(udpPort = port), c, inv).isEmpty()
            assertEquals("$port", ok, judge(here, udp = "$port").none { it.startsWith("bad|") })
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
        assertEquals(Maintenance.remove(ours, purge = true).planText().trim().lines(), bash("plan_remove $id\n"))
    }
}

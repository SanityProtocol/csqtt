// SPDX-FileCopyrightText: 2026 SanityProtocol
// SPDX-License-Identifier: PolyForm-Noncommercial-1.0.0
package com.csqtt.deploy.run

import com.csqtt.deploy.bundle.Bundle
import com.csqtt.deploy.plan.Proposal
import org.bouncycastle.asn1.x500.X500Name
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File
import java.math.BigInteger
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.util.Date
import java.util.concurrent.TimeUnit
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import kotlin.concurrent.thread

/**
 * «Адрес подключения» and «Адрес панели» (CSQTT-APP-CREATE-NEW-PLAN §1.3; card p3-engine-addresses): what a typed address is
 * held to, what the box says of a domain, the two addresses through the plan, the read-back and the check from outside, and
 * the certificate's kind by the panel's address.
 */
class AddressesTest {
    private val runSh: String by lazy { Bundle.bytes("run.sh").toString(Charsets.UTF_8) }

    private fun body(f: String) = runSh.substringAfter("\n$f() {").substringBefore("\n}\n")

    /** A function of run.sh run by sh on its own, [stubs] before the box's commands on PATH; what it printed. */
    private fun sh(script: String, stubs: Map<String, String> = emptyMap(), path: String = "/usr/bin:/bin"): String {
        val dir = kotlin.io.path.createTempDirectory("csqtt-addr").toFile()
        try {
            val bin = File(dir, "bin").apply { mkdirs() }
            for ((name, text) in stubs) File(bin, name).apply { writeText("#!/bin/sh\n$text\n"); setExecutable(true) }
            val file = File(dir, "s.sh").apply { writeText(script) }
            val proc = ProcessBuilder("sh", file.path).redirectErrorStream(true).apply { environment()["PATH"] = "${bin.path}:$path" }.start()
            assertTrue(proc.waitFor(30, TimeUnit.SECONDS))
            return proc.inputStream.bufferedReader().readText()
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun anAddressIsAnIpv4AddressOrADomainAndNothingElse() {
        for (ok in listOf("203.0.113.7", "0.0.0.0", "vpn.example.net", "a.b", "xn--80ak6aa92e.com", "VPN.Example.NET", "1a.example"))
            assertNull(ok, Addresses.problem(ok))
        for (bad in listOf("", " ", "203.0.113", "203.0.113.700", "1.2.3.4.5", "localhost", "vpn_1.example.net", "-a.example.net",
            "a-.example.net", "a..b", ".example.net", "example.net.", "2001:db8::1", "vpn.example.net:443", "https://vpn.example.net",
            "vpn example.net", "a.123", "домен.рф", "a".repeat(64) + ".net"))
            assertEquals(bad, "адрес IPv4 или домен, например vpn.example.net", Addresses.problem(bad))
        assertTrue(Addresses.isIpv4("203.0.113.7") && !Addresses.isName("203.0.113.7"))
        assertTrue(Addresses.isName("vpn.example.net") && !Addresses.isIpv4("vpn.example.net"))
    }

    private val facts = Addresses.parse("""
        CSQTT_BOX|getent=1|addrs=203.0.113.7,10.0.0.5,2001:db8::7
        CSQTT_NAME|name=here.example.net|addrs=203.0.113.7
        CSQTT_NAME|name=Both.example.net|addrs=203.0.113.7,2001:db8::7
        CSQTT_NAME|name=away.example.net|addrs=198.51.100.9
        CSQTT_NAME|name=two.example.net|addrs=203.0.113.7,198.51.100.9
        CSQTT_NAME|name=six.example.net|addrs=203.0.113.7,2001:db8::99
        CSQTT_NAME|name=only6.example.net|addrs=2001:db8::7
        CSQTT_NAME|name=nat.example.net|addrs=192.0.2.44
        CSQTT_NAME|name=none.example.net|addrs=
        CSQTT_NAME|name=self.example.net|addrs=127.0.1.1
        CSQTT_NAME|name=selfaway.example.net|addrs=127.0.1.1,198.51.100.9
        CSQTT_END|11
    """.trimIndent() + "\n")

    @Test
    fun thePanelsDomainMustLeadToThisBoxByEveryAddressItHas() {
        fun panel(name: String, here: Set<String> = emptySet()) = Addresses.panelProblem(name, facts, here)
        assertNull(panel("here.example.net"))
        // (names are compared as DNS does: the case typed does not matter)
        assertNull(panel("both.example.net"))
        assertNull(panel("HERE.example.NET"))
        assertEquals("Домен ведёт на другой адрес (198.51.100.9)", panel("away.example.net"))
        // one address of two leads elsewhere: Let's Encrypt may come to that one
        assertEquals("Домен ведёт на другой адрес (198.51.100.9)", panel("two.example.net"))
        assertEquals("У домена есть адрес IPv6, который ведёт не сюда", panel("six.example.net"))
        assertEquals("У домена нет адреса IPv4: панель отвечает только по IPv4", panel("only6.example.net"))
        assertEquals("Домен не найден", panel("none.example.net"))
        assertEquals("Домен не найден", panel("never.asked.example.net"))
        // behind NAT the box does not hold its public address: the one the engine found leads here, and so does the host
        // the engine signed in to, whatever the box's resolver says of it
        assertEquals("Домен ведёт на другой адрес (192.0.2.44)", panel("nat.example.net"))
        assertNull(panel("nat.example.net", setOf("192.0.2.44")))
        assertNull(panel("away.example.net", setOf("203.0.113.7", "Away.Example.net")))
        // an address typed as numbers is not asked about
        assertNull(panel("198.51.100.9"))
        // the box's own hosts file naming itself (Debian and Ubuntu: `127.0.1.1 <its name>`) says nothing of where the name
        // leads from outside: not checked, never «другой адрес (127.0.1.1)» (the review's F3); a real address beside it is
        assertNull(panel("self.example.net"))
        assertEquals("Домен ведёт на другой адрес (198.51.100.9)", panel("selfaway.example.net"))
    }

    @Test
    fun whatLeadsToABoxBehindNatIsWhatTheEngineCameThrough() {
        // the review's F4, the verify's N1 and N2: behind NAT the box holds no public address, and signed in to by a name
        // the engine's own address is that name. What leads here is then the address the SSH session reached and every
        // address the engine's resolver gives for the sign-in name — made in one place, for deploy-cli and the app alike
        fun panel(here: Set<String>) = Addresses.panelProblem("nat.example.net", facts, here)
        val v4 = InetAddress.getByName("192.0.2.44")
        val v6 = InetAddress.getByName("2001:db8::5")
        val unknown: (String) -> Array<InetAddress> = { throw java.net.UnknownHostException(it) }
        // the session went over IPv4: its address is the public one the panel's domain names
        assertEquals(setOf("ssh.example.net", "192.0.2.44"), Addresses.leadsHere("ssh.example.net", "ssh.example.net", "192.0.2.44", unknown))
        assertNull(panel(Addresses.leadsHere("ssh.example.net", "ssh.example.net", "192.0.2.44", unknown)))
        // the session went over IPv6 (a phone on an IPv6 network): the sign-in name's IPv4 address still leads here
        val over6 = Addresses.leadsHere("ssh.example.net", "ssh.example.net", v6.hostAddress) { arrayOf(v6, v4) }
        assertTrue(over6.toString(), "192.0.2.44" in over6)
        assertNull(panel(over6))
        // with neither, nothing says the public address is the box's: refused, as a name that leads elsewhere is
        assertEquals("Домен ведёт на другой адрес (192.0.2.44)", panel(Addresses.leadsHere("ssh.example.net", "ssh.example.net", null, unknown)))
        assertEquals("Домен ведёт на другой адрес (192.0.2.44)", panel(Addresses.leadsHere("ssh.example.net", "ssh.example.net", v6.hostAddress) { arrayOf(v6) }))
        // signed in to by an address: nothing is looked up, and that address leads here
        assertEquals(setOf("192.0.2.44"), Addresses.leadsHere("192.0.2.44", "192.0.2.44", "192.0.2.44") { throw AssertionError("looked $it up") })
        // an IPv6 address is one address however it is written (the JVM's long form, getent's short one)
        assertNull(Addresses.panelProblem("six.example.net", facts, setOf("2001:db8:0:0:0:0:0:99")))
        assertEquals("У домена есть адрес IPv6, который ведёт не сюда", Addresses.panelProblem("six.example.net", facts, setOf("2001:db8:0:0:0:0:0:98")))
    }

    @Test
    fun theConnectionsDomainMustOnlyResolve() {
        // a forwarder in front of the server is a fair thing to type: where the name leads is not asked
        assertNull(Addresses.connectionProblem("away.example.net", facts))
        assertNull(Addresses.connectionProblem("only6.example.net", facts))
        assertNull(Addresses.connectionProblem("198.51.100.9", facts))
        assertEquals("Домен не найден", Addresses.connectionProblem("none.example.net", facts))
        assertEquals("Домен не найден", Addresses.connectionProblem("never.asked.example.net", facts))
        assertNull(Addresses.connectionProblem("self.example.net", facts))
    }

    @Test
    fun aBoxThatCouldNotBeAskedSaysNothingOfAName() {
        // no getent there, or an answer cut off: nothing is known, so nothing is refused; the caller sees it was not checked
        for (text in listOf("CSQTT_BOX|getent=0|addrs=203.0.113.7\nCSQTT_NAME|name=vpn.example.net|addrs=\nCSQTT_END|2\n",
            "CSQTT_BOX|getent=1|addrs=203.0.113.7\nCSQTT_NAME|name=vpn.example.net|addrs=\n", "")) {
            val unknown = Addresses.parse(text)
            assertFalse(text, unknown.checked)
            assertNull(Addresses.panelProblem("vpn.example.net", unknown, emptySet()))
            assertNull(Addresses.connectionProblem("vpn.example.net", unknown))
        }
        // nothing to ask: no call is made, and that is a check
        val none = Addresses.lookup({ _, _, _ -> fail("asked the box about no name"); throw IllegalStateException() }, listOf("203.0.113.7", "203.0.113.7"))
        assertTrue(none.checked && none.names.isEmpty())
    }

    @Test
    fun theBoxSaysWhatEachNameResolvesToAndItsOwnAddresses() {
        // run.sh's `names` verb in sh, the box's commands stubbed: getent's three lines per address become one address each,
        // both families; a word that is no name is never handed to getent
        val asked = kotlin.io.path.createTempFile("csqtt-asked").toFile()
        try {
            val stubs = mapOf(
                // (as ip does: one family alone when asked for one — the box's addresses of both are wanted)
                "ip" to "case \" $* \" in *' -4 '*) ;; *) six=1 ;; esac; echo '2: eth0    inet 203.0.113.7/24 brd 203.0.113.255 scope global eth0'; " +
                    "[ -z \"${'$'}six\" ] || echo '2: eth0    inet6 2001:db8::7/64 scope global'",
                "getent" to """
                    echo "$*" >>${asked.path}
                    case "$2" in
                    vpn.example.net) printf '%s\n' '203.0.113.7 STREAM vpn.example.net' '203.0.113.7 DGRAM' '203.0.113.7 RAW' '2001:db8::7 STREAM' '2001:db8::7 DGRAM' '2001:db8::7 RAW' ;;
                    *) exit 2 ;;
                    esac""".trimIndent(),
                "timeout" to "shift; exec \"$@\"",
            )
            val script = Bundle.bytes("lib/marker.sh").toString(Charsets.UTF_8) + "\ncmd_names() {" + body("cmd_names") + "\n}\n" +
                "cmd_names vpn.example.net none.example.net 'bad;name' -x ''\n"
            val out = sh(script, stubs)
            assertEquals("CSQTT_BOX|getent=1|addrs=203.0.113.7,2001:db8::7\nCSQTT_NAME|name=vpn.example.net|addrs=203.0.113.7,2001:db8::7\n" +
                "CSQTT_NAME|name=none.example.net|addrs=\nCSQTT_END|3\n", out)
            assertEquals(listOf("ahosts vpn.example.net", "ahosts none.example.net"), asked.readLines())
            val parsed = Addresses.parse(out)
            assertTrue(parsed.checked)
            assertEquals(setOf("203.0.113.7", "2001:db8::7"), parsed.own)
            assertNull(Addresses.panelProblem("vpn.example.net", parsed, emptySet()))
            assertEquals("Домен не найден", Addresses.panelProblem("none.example.net", parsed, emptySet()))
            // a box without getent says so, and without `timeout` the lookup still runs
            val bare = sh(script.replace("command -v getent", "command -v getent-absent"), stubs)
            assertTrue(bare, bare.startsWith("CSQTT_BOX|getent=0|"))
            assertFalse(Addresses.parse(bare).checked)
            val untimed = sh(script.replace("command -v timeout", "command -v timeout-absent"), stubs - "timeout")
            assertTrue(untimed, "CSQTT_NAME|name=vpn.example.net|addrs=203.0.113.7,2001:db8::7\n" in untimed)
        } finally {
            asked.delete()
        }
        // the verb is reached as the login user's `sh -s names <name>…`, every name a word of its own
        assertTrue(runSh.contains("\nnames) shift; cmd_names \"\$@\" ;;\n"))
        var sent: List<String> = emptyList()
        Addresses.lookup({ command, stdin, _ ->
            sent = command.words
            assertTrue(String(checkNotNull(stdin)).contains("cmd_names() {"))
            com.csqtt.deploy.ssh.ExecResult("CSQTT_BOX|getent=1|addrs=\nCSQTT_END|1\n".toByteArray(), "", 0)
        }, listOf("vpn.example.net", "203.0.113.7", "VPN.example.net", "fwd.example.net"))
        // (a name once, however it was typed; an address is not asked about)
        assertEquals(listOf("/bin/sh", "-s", "names", "vpn.example.net", "fwd.example.net"), sent)
    }

    private val proposal = Proposal("0a1b2c", "sqc0", "10.77.0.0/24", 41_234, 52_345, 2)
    private val core = Core(ByteArray(1), "2.6.0")

    private fun values(plan: String) = plan.lines().filter { '=' in it }.associate { it.substringBefore('=') to it.substringAfter('=') }

    @Test
    fun thePlanCarriesTheTwoAddressesAndAResumeKeepsThem() {
        // left as they are, both are the server's own: nothing differs from a create that had no such fields
        val plain = values(CreateRun.plan(proposal, "203.0.113.7", core, Credentials.generate()).planText())
        assertEquals("203.0.113.7" to "203.0.113.7", plain["public_ip"] to plain["panel_host"])
        val text = CreateRun.plan(proposal, "fwd.example.net", core, Credentials.generate(), panelHost = "panel.example.net").planText()
        assertEquals("fwd.example.net" to "panel.example.net", values(text)["public_ip"] to values(text)["panel_host"])
        // «Продолжить» runs the kept plan's own addresses, not the server's again
        assertEquals("fwd.example.net" to "panel.example.net", CreateRun.addressesOfKeptPlan(text))
        assertEquals("203.0.113.7" to "203.0.113.7", CreateRun.addressesOfKeptPlan("action=create\npublic_ip=203.0.113.7\n"))
        // they land in the env file systemd and Docker read: nothing but an address's characters reaches the plan
        for (bad in listOf("a b.example.net", "a\"b.example.net", "a\$(id).example.net", "a\\b.example.net", "a#b.example.net")) {
            for (plan in listOf({ CreateRun.plan(proposal, bad, core, Credentials.generate()) },
                { CreateRun.plan(proposal, "203.0.113.7", core, Credentials.generate(), panelHost = bad) })) {
                try {
                    plan()
                    fail("the plan took «$bad»")
                } catch (_: IllegalArgumentException) {
                }
            }
        }
        // and run.sh holds its plan to the same before it makes anything, then keeps the panel's in the instance's env
        val create = body("action_create")
        val guard = create.indexOf("case \"\$(plan public_ip)\$(plan panel_host)\$(plan own_ip)\" in *[!A-Za-z0-9.:_-]*) run_result failed-cleaned")
        assertTrue(guard in 0 until create.indexOf("run_phase stage 10"))
        assertEquals(2, Regex("printf 'CSQTT_PANEL_HOST=%s\\\\n' \"\\$\\(plan panel_host\\)\"").findAll(create).count())
        val guardLine = create.substring(guard).lineSequence().first()
        for ((addresses, refused) in listOf("203.0.113.7 panel.example.net" to false, "2001:db8::1 203.0.113.7" to false, " " to false,
            "a\$(id).example.net 203.0.113.7" to true, "203.0.113.7 a/b" to true, "203.0.113.7 'a b'" to true, "a.example.net a.example.net 203.0.113.7" to false, "a.example.net a.example.net 'a;b'" to true)) {
            val out = sh("plan() { case \$1 in public_ip) printf '%s' \"\$A\" ;; panel_host) printf '%s' \"\$B\" ;; own_ip) printf '%s' \"\$C\" ;; esac; }\n" +
                "run_result() { echo \"refused: \$2\"; exit 0; }\nset -- $addresses\nA=\${1:-} B=\${2:-} C=\${3:-}\n$guardLine\necho taken\n")
            assertEquals(addresses, if (refused) "refused: the plan's address is no address\n" else "taken\n", out)
        }
    }

    @Test
    fun aMoveGivesTheNewInstanceItsPanelAddress() {
        // (the stock install's own connection address stays where its env has one: MoveTest; the panel's is new with ours)
        val kept = "action=create\nid=0a1b2c\nmove_role=main\npublic_ip=203.0.113.7\npanel_host=panel.example.net\n"
        val again = checkNotNull(MoveRun.resumePlan(values(kept), "20261124084322-26af", core, Credentials.generate())).planText()
        assertEquals("panel.example.net", values(again)["panel_host"])
    }

    private fun readBack(vararg more: String): String {
        val lines = listOf("CSQTT_RB|public_ip|fwd.example.net", "CSQTT_RB|udp_port|41234", "CSQTT_RB|web_port|52345", "CSQTT_RB|web_bind|",
            "CSQTT_RB|web_user|admin", "CSQTT_RB|web_pass|w", "CSQTT_RB|secret_path|s3cr3t", "CSQTT_RB|main_password|m") + more
        return lines.joinToString("\n") + "\nCSQTT_END|${lines.size}\n"
    }

    @Test
    fun theReadBackReturnsThePanelsHostBesideTheConnections() {
        val c = ReadBack.parse(readBack("CSQTT_RB|panel_host|panel.example.net"), "vps.example")
        assertEquals("fwd.example.net" to "panel.example.net", c.host to c.panelHost)
        assertEquals("https://panel.example.net:52345/s3cr3t/", c.panelUrl)
        // an instance made before it kept one (or a stock install moved before): the panel is opened where clients dial
        for (old in listOf(readBack(), readBack("CSQTT_RB|panel_host|"))) {
            val before = ReadBack.parse(old, "vps.example")
            assertEquals("fwd.example.net", before.panelHost)
            assertEquals("https://fwd.example.net:52345/s3cr3t/", before.panelUrl)
        }
        // and with no address on the box at all, both are the host the engine signed in to
        val bare = ReadBack.parse(readBack().replace("public_ip|fwd.example.net", "public_ip|"), "vps.example")
        assertEquals("vps.example" to "vps.example", bare.host to bare.panelHost)
        // run.sh reads it from the env its create wrote it to, as it reads the connection's
        assertTrue(body("cmd_readback").contains("csqtt_emit RB panel_host \"\$(rb_env CSQTT_PANEL_HOST)\""))
    }

    private fun connection(host: String, udp: Int, panelHost: String, web: Int, bind: String? = null) =
        Connection(host, udp, web, bind, "m", "admin", "w", "s3cr3t", null, panelHost = panelHost)

    @Test
    fun theCheckFromOutsideGoesToEachAddressAndNamesTheOneThatIsSilent() {
        // the server's UDP port answers on 127.0.0.1 alone, its panel on 127.0.0.2 alone: the check passes only when each is
        // asked at its own address
        val keys = KeyPairGenerator.getInstance("EC").apply { initialize(256) }.generateKeyPair()
        val name = X500Name("CN=csqtt")
        val now = System.currentTimeMillis()
        val cert = JcaX509CertificateConverter().getCertificate(
            JcaX509v3CertificateBuilder(name, BigInteger.ONE, Date(now - 3_600_000), Date(now + 86_400_000), name, keys.public)
                .build(JcaContentSignerBuilder("SHA256withECDSA").build(keys.private)))
        val password = "zoo".toCharArray()
        val store = KeyStore.getInstance("PKCS12").apply { load(null, null); setKeyEntry("panel", keys.private, password, arrayOf(cert)) }
        val context = SSLContext.getInstance("TLS").apply {
            init(KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply { init(store, password) }.keyManagers, null, null)
        }
        DatagramSocket(0, InetAddress.getByName("127.0.0.1")).use { udp ->
            context.serverSocketFactory.createServerSocket(0, 4, InetAddress.getByName("127.0.0.2")).use { panel ->
                thread(isDaemon = true) {
                    val buffer = ByteArray(2_048)
                    while (true) {
                        val packet = DatagramPacket(buffer, buffer.size)
                        try { udp.receive(packet) } catch (_: Exception) { return@thread }
                        val answer = ByteArray(40).also { it[0] = 22; it[1] = 0xfe.toByte(); it[2] = 0xfd.toByte(); it[13] = 2 }
                        udp.send(DatagramPacket(answer, answer.size, packet.socketAddress))
                    }
                }
                thread(isDaemon = true) {
                    while (true) {
                        try {
                            panel.accept().use { socket ->
                                socket.getInputStream().bufferedReader().readLine()
                                socket.getOutputStream().write("HTTP/1.1 200 OK\r\nContent-Length: 0\r\n\r\n".toByteArray())
                            }
                        } catch (_: javax.net.ssl.SSLException) {
                        } catch (_: Exception) {
                            return@thread
                        }
                    }
                }
                val apart = connection("127.0.0.1", udp.localPort, "127.0.0.2", panel.localPort)
                val ok = Outside.check(apart)
                assertEquals(OutsideCheck(true, PanelAnswer.Status(200)), ok)
                assertNull(ok.cause(apart))
                // each asked at the other's address finds nothing, and the cause names the address that was tried
                val swapped = connection("127.0.0.2", udp.localPort, "127.0.0.1", panel.localPort)
                val silent = Outside.check(swapped)
                assertFalse(silent.udp)
                assertTrue(silent.panel is PanelAnswer.NoAnswer)
                // both silent: both named, for the owner opens what the words name (item 45)
                assertEquals("127.0.0.2, UDP ${udp.localPort} и панель (127.0.0.1, TCP ${panel.localPort}) не отвечают снаружи: откройте оба порта в файрволе хостера",
                    silent.cause(swapped))
                assertEquals("127.0.0.2, UDP ${udp.localPort} не отвечает снаружи: откройте порт в файрволе хостера",
                    silent.copy(panel = PanelAnswer.Status(200)).cause(swapped))
                assertEquals("127.0.0.2, UDP ${udp.localPort} не отвечает снаружи: откройте порт в файрволе хостера", silent.copy(panel = null).cause(swapped))
                assertEquals("панель (127.0.0.1, TCP ${panel.localPort}) не отвечает снаружи: откройте порт в файрволе хостера",
                    silent.copy(udp = true).cause(swapped))
                assertEquals("панель (127.0.0.1, TCP ${panel.localPort}) не отвечает снаружи: ответ не HTTP",
                    OutsideCheck(true, PanelAnswer.NoAnswer("ответ не HTTP", connected = true)).cause(swapped))
                // a panel behind the user's own proxy is not asked at all, whatever its address
                assertEquals(OutsideCheck(true, null), Outside.check(connection("127.0.0.1", udp.localPort, "127.0.0.1", panel.localPort, "127.0.0.1")))
            }
        }
    }

    @Test
    fun aNameIsTriedAtItsIpv4Address() {
        // the server and its panel listen on IPv4; a phone on an IPv6 network gets a name's IPv6 address first
        val v6 = InetAddress.getByName("2001:db8::7")
        val v4 = InetAddress.getByName("203.0.113.7")
        assertEquals(v4, Outside.addressOf("vpn.example.net") { arrayOf(v6, v4) })
        assertEquals(v4, Outside.addressOf("vpn.example.net") { arrayOf(v4, v6) })
        // a name with no IPv4 address at all is tried where it leads
        assertEquals(v6, Outside.addressOf("vpn.example.net") { arrayOf(v6) })
        // a name that does not resolve is silence and no answer, never a crash of the check
        assertFalse(Outside.udp("no-such-host.invalid", 41_234, tries = 1, waitMs = 100))
        assertTrue(Outside.panel("no-such-host.invalid", 52_345, "/", null, 1_000) is PanelAnswer.NoAnswer)
    }

    @Test
    fun aNameThatDoesNotResolveFromHereIsSaidAsThatNotAsAClosedPort() {
        // the review's F6: the box resolved the name (its own hosts file, a record not yet through), the phone does not
        val known = InetAddress.getByName("127.0.0.1")
        fun resolver(gone: String): (String) -> Array<InetAddress> = { host -> if (host == gone) throw java.net.UnknownHostException(host) else arrayOf(known) }
        // (ports nothing listens on: an answer comes at once, and were an unresolved name asked there, the cause would be the port's)
        val udpPort = DatagramSocket(0, known).use { it.localPort }
        val tcpPort = java.net.ServerSocket(0).use { it.localPort }
        val c = connection("fwd.example.net", udpPort, "panel.example.net", tcpPort)
        val noConnection = Outside.check(c, resolver("fwd.example.net"))
        assertEquals("fwd.example.net", noConnection.unresolved)
        assertFalse(noConnection.ok || noConnection.udp)
        assertEquals("Домен fwd.example.net не найден", noConnection.cause(c))
        val noPanel = Outside.check(c, resolver("panel.example.net"))
        assertEquals("panel.example.net", noPanel.unresolved)
        assertTrue(noPanel.panel is PanelAnswer.NoAnswer)
        assertEquals("Домен panel.example.net не найден", noPanel.cause(c))
        // both resolve: the ports are asked, and a silent one is the port's cause, named with its address
        val silent = Outside.check(c, resolver("neither"))
        assertNull(silent.unresolved)
        assertEquals("fwd.example.net, UDP $udpPort и панель (panel.example.net, TCP $tcpPort) не отвечают снаружи: откройте оба порта в файрволе хостера", silent.cause(c))
        // a panel behind the user's own proxy is not asked about, so its name is not either
        val local = connection("fwd.example.net", udpPort, "panel.example.net", tcpPort, "127.0.0.1")
        assertNull(Outside.check(local, resolver("panel.example.net")).unresolved)
    }

    @Test
    fun theCertificateRunAsksCertbotForThePanelsAddress() {
        // run.sh's action_le run in sh up to its certbot call, the box's commands stubbed (python3 makes a venv whose
        // certbot records what it is asked), with and without a wheelhouse named: the first form of this card asked for the
        // wheelhouse's host, and no test that reads the run's text could see it (the zoo's cell-le did)
        fun asked(panelHost: String, pip: String = "", acme: String = ""): String {
            val dir = kotlin.io.path.createTempDirectory("csqtt-le-run").toFile()
            try {
                val state = File(dir, "state").apply { mkdirs() }
                File(state, "env").writeText("CSQTT_WEB_USER=admin\n")
                File(state, "docker").writeText("ExecStart=/opt/sanityprotocol/csqtt-server --web-port 52345\n")
                File(dir, "plan").writeText("action=le\nid=0a1b2c\npanel_host=$panelHost\nacme_url=$acme\nacme_ca=\npip_find_links=$pip\n")
                val record = File(dir, "certbot.args")
                val certbot = "#!/bin/sh\ncase \"\$*\" in *--help*) echo '--ip-address' ;; *certonly*) echo \"\$*\" >${record.path}; exit 1 ;; esac\n"
                val stubs = mapOf(
                    "python3" to "case \"\$1 \$2\" in '-m venv') mkdir -p \"\$3/bin\"; printf '%s' \"\$CERTBOT\" >\"\$3/bin/certbot\"; printf '#!/bin/sh\\nexit 0\\n' >\"\$3/bin/pip\"; chmod 755 \"\$3/bin/certbot\" \"\$3/bin/pip\" ;; esac; exit 0",
                    "ss" to "exit 0", "systemctl" to "echo inactive", "ufw" to "exit 1", "iptables" to "exit 1", "timeout" to "shift; exec \"\$@\"",
                    "logger" to "exit 0", "unshare" to "exit 1", "openssl" to "exit 1",
                )
                val script = Bundle.bytes("lib/marker.sh").toString(Charsets.UTF_8) + """
                    RUN_DIR=${dir.path} LE_DIR=${dir.path}/le LE_VENV=${dir.path}/venv LE_HOOK=${dir.path}/venv/le-hook.sh LE_CERTBOT=${LeRun.CERTBOT}
                    export CERTBOT='$certbot' LE_DIR LE_VENV LE_HOST_INI=${dir.path}/no-cli.ini SQC_DIR=${dir.path}/sqc
                    plan() { sed -n "s/^${'$'}1=//p" "${'$'}RUN_DIR/plan" | head -n 1; }
                    run_phase() { :; }
                    run_cmd() { "${'$'}@"; }
                    run_result() { echo "result ${'$'}1: ${'$'}2"; exit 0; }
                    inst_paths() { in_state=${state.path} in_unit=sanity-csqtt-${'$'}1.service; }
                """.trimIndent() + "\n" +
                    // (the hook's text is a here-document with functions of its own in it: taken whole, to its EOF)
                    runSh.substring(runSh.indexOf("\nle_hook_text() {"), runSh.indexOf("\nEOF\n}\n", runSh.indexOf("\nle_hook_text() {")) + "\nEOF\n}\n".length) +
                    listOf("le_venv", "le_keep", "le_kind", "le_signal", "action_le").joinToString("") { "$it() {" + body(it) + "\n}\n" } + "action_le\n"
                val out = sh(script, stubs)
                return (if (record.isFile) record.readText().trim() else "") + " | " + out.trim().lines().last()
            } finally {
                dir.deleteRecursively()
            }
        }
        val name = asked("Panel.Example.NET")
        assertTrue(name, " certonly --standalone " in name && " -d panel.example.net --cert-name dns-panel.example.net --keep-until-expiring" in name)
        assertFalse(name, "--ip-address" in name || "--preferred-profile" in name)
        val ip = asked("203.0.113.7")
        assertTrue(ip, " --preferred-profile shortlived --ip-address 203.0.113.7 --cert-name ip-203-0-113-7 --keep-until-expiring" in ip)
        assertFalse(ip, " -d " in ip)
        // a wheelhouse named (the zoo's; never the app's plan): the address asked for is still the panel's
        val zoo = asked("192.168.77.69", pip = "http://192.168.77.68:8069/wheels/", acme = "https://192.168.77.68:14069/dir")
        assertTrue(zoo, " --ip-address 192.168.77.69 --cert-name ip-192-168-77-69 --keep-until-expiring --server https://192.168.77.68:14069/dir" in zoo)
        val zooName = asked("panel.zoo.test", pip = "http://192.168.77.68:8069/wheels/", acme = "https://192.168.77.68:14069/dir")
        assertTrue(zooName, " -d panel.zoo.test --cert-name dns-panel.zoo.test " in zooName)
        // (the stub certbot gives none: the run ends ok with the panel on its own certificate, the cause said)
        assertTrue(name, name.endsWith("| result ok: the panel keeps its own certificate: Let's Encrypt gave none:"))
        // nothing certbot is asked for where there is nothing to certify: a private address with no directory named, an IPv6
        // literal, a one-label name
        for ((host, why) in listOf("192.168.77.69" to "192.168.77.69 is no public address (Let's Encrypt certifies public ones)",
            "2001:db8::1" to "no public IPv4 address or domain name to certify", "localhost" to "no public IPv4 address or domain name to certify")) {
            assertEquals(host, " | result ok: the panel keeps its own certificate: $why", asked(host))
        }
    }

    @Test
    fun aLineageNoInstanceFollowsGoesWithItsLastInstance() {
        // the review's F5: a name beside an address on one box is a normal case now; a removed instance's lineage must not
        // be renewed for nobody (and fail at every run once the name has moved away)
        val dir = kotlin.io.path.createTempDirectory("csqtt-le-drop").toFile()
        try {
            fun lineage(name: String) = listOf("live/$name", "archive/$name").forEach { File(dir, "le/$it").mkdirs() }.also {
                File(dir, "le/renewal").mkdirs(); File(dir, "le/renewal/$name.conf").writeText("x\n")
            }
            fun instance(id: String, name: String) = File(dir, "sqc/$id").apply { mkdirs(); File(this, "le").writeText("$name\n") }
            lineage("dns-panel.example.net"); lineage("ip-203-0-113-7")
            val byName = instance("aaaaaa", "dns-panel.example.net")
            val byIp = instance("bbbbbb", "ip-203-0-113-7")
            val alsoByIp = instance("cccccc", "ip-203-0-113-7")
            fun drop(state: File) = sh("LE_DIR=${dir.path}/le LE_VENV=${dir.path}/venv LE_HOOK=${dir.path}/venv/le-hook.sh\nle_drop() {" +
                body("le_drop").replace("/var/lib/sanityprotocol/csqtt/*/le", "${dir.path}/sqc/*/le") + "\n}\nle_drop ${state.path}\necho dropped\n",
                mapOf("systemctl" to "echo systemctl \"\$@\""))
            fun there(name: String) = File(dir, "le/live/$name").exists() || File(dir, "le/archive/$name").exists() || File(dir, "le/renewal/$name.conf").exists()
            // the name's only instance goes: its lineage with it, the address's untouched, and the timer is not asked about
            assertEquals("dropped\n", drop(byName))
            assertFalse(File(byName, "le").exists() || there("dns-panel.example.net"))
            assertTrue(there("ip-203-0-113-7"))
            // one of two on the address goes: the other still follows the lineage
            assertEquals("dropped\n", drop(byIp))
            assertTrue(there("ip-203-0-113-7") && File(alsoByIp, "le").exists())
            // the last one: everything of ours goes, the timer's units among it (their removal ends in a daemon-reload)
            val last = drop(alsoByIp)
            assertTrue(last, "systemctl daemon-reload" in last && last.endsWith("dropped\n"))
            assertFalse(File(dir, "le").exists())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun theCertificateIsForThePanelsAddressAnIpOrAName() {
        val v = values(LeRun.plan("0a1b2c", "panel.example.net").planText())
        assertEquals(listOf("le", "0a1b2c", "panel.example.net", null), listOf(v["action"], v["id"], v["panel_host"], v["public_ip"]))
        // run.sh's own rule for what it certifies as what, run in sh: the engine's Addresses.isName and isIpv4, lowercase
        val kinds = "le_kind() {" + body("le_kind") + "\n}\nfor h in \"\$@\"; do printf '%s=%s\\n' \"\$h\" \"\$(le_kind \"\$h\")\"; done\n"
        val asked = listOf("203.0.113.7", "panel.example.net", "a.b", "1a.example", "xn--80ak6aa92e.com", "localhost", "a.123", "1-2.3",
            "1.2.3", "1.2.3.4.5", "1234", "0.0.0.0",
            "a..b", ".a.b", "a.b.", "-a.b", "a-.b", "a.-b", "a.b-", "2001:db8::1", "a_b.example.net", "a b.example.net", "PANEL.example.net")
        val got = sh("set -- ${asked.joinToString(" ") { "'$it'" }} ''\n$kinds").trim().lines().associate { it.substringBefore('=') to it.substringAfter('=') }
        for (host in asked) {
            val want = when {
                host != host.lowercase() -> ""  // (the run lowercases the plan's address before it asks)
                Addresses.isIpv4(host) -> "ip"
                Addresses.isName(host) -> "dns"
                else -> ""
            }
            assertEquals(host, want, got[host])
        }
        assertEquals("", got[""])
        val le = body("action_le")
        // the plan's panel address, lowercased; never the connection's
        assertTrue(le, "le_panel=\$(plan panel_host | tr '[:upper:]' '[:lower:]')" in le)
        assertFalse(le, "public_ip" in le)
        // it is this run's own variable from its first line to its last: nothing the run calls on the way (le_venv has a
        // wheelhouse host of its own) may set it — the zoo's cell-le found certbot asked for the wheelhouse's address
        assertEquals(1, Regex("(^|[^a-z_])le_panel=").findAll(runSh).count())
        // an address: the short-lived profile and its own renewal margin; a name: `-d`, the default profile (90 days), the
        // lineage dns-<name>, certbot's own margin
        assertTrue(le, "le_name=dns-\$le_panel\n\t\tset -- -d \"\$le_panel\"" in le)
        assertTrue(le, "le_name=ip-\$(printf '%s' \"\$le_panel\" | tr . -)\n\t\tset -- --preferred-profile shortlived --ip-address \"\$le_panel\"" in le)
        assertTrue(le, "\"\$@\" --cert-name \"\$le_name\" --keep-until-expiring" in le)
        assertTrue(le, "[ \$le_as = dns ] || grep -q '^renew_before_expiry'" in le)
        // a private address is refused for an address alone: a name's address is DNS's to say
        assertTrue(le, "\tdns/*) ;;\n\tip/10.* | ip/127.*" in le)
        // where none is got, the server's own fallback certificate names a domain as a DNS name, an address as an IP
        val keep = body("le_keep")
        // (its only name, and its subject: card p3-panel-no-fingerprint; LeTest runs it)
        assertTrue(keep, "dns) lk_cn=\$le_panel lk_san=\"subjectAltName=DNS:\$le_panel\" ;;" in keep &&
            "ip) lk_cn=\$le_panel lk_san=\"subjectAltName=IP:\$le_panel\" ;;" in keep)
    }

    @Test
    fun theCertificatesWillNamesTheAddressAndHowItIsRenewed() {
        fun will(host: String) = LeRun.will(com.csqtt.deploy.inspect.Preflight.from((com.csqtt.deploy.wire.LineCodec.parse(
            "CSQTT_PRE|le|python=3.12|venv=1|certbot=${LeRun.CERTBOT}|timer=|lineages=\nCSQTT_PRE|port80|holder=|ss=1\nCSQTT_END|2\n")
            as com.csqtt.deploy.wire.Report.Complete).lines), host)
        assertEquals(listOf("Получит сертификат Let's Encrypt на panel.example.net: на время проверки откроет TCP 80",
            "Таймер sanity-csqtt-le.timer будет продлевать его заранее; сервер подхватит новый без перезапуска"), will("panel.example.net"))
        assertEquals(listOf("Получит сертификат Let's Encrypt на 203.0.113.7 (короткоживущий, около 6 дней): на время проверки откроет TCP 80",
            "Таймер sanity-csqtt-le.timer будет продлевать его дважды в день; сервер подхватит новый без перезапуска"), will("203.0.113.7"))
    }
}

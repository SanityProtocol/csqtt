package com.csqtt.client

import com.csqtt.deploy.bundle.Bundle
import com.csqtt.deploy.inspect.InstallState
import com.csqtt.deploy.inspect.Installation
import com.csqtt.deploy.plan.Action
import com.csqtt.deploy.plan.Proposal
import com.csqtt.deploy.plan.Proposer
import com.csqtt.deploy.run.Core
import com.csqtt.deploy.run.CreateRun
import com.csqtt.deploy.run.Credentials
import com.csqtt.deploy.run.PanelAnswer
import com.csqtt.deploy.run.RunInfo
import com.csqtt.deploy.run.RunPlan
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * «Сервер»'s runs, the pure part (P3 B4b-1): the run a request becomes on a box as it is now — deploy-cli's own drive
 * path, with its refusals —, the words of a run's card and result, what is kept of a run beside the engine's state,
 * the questions before a run, and when the attention notification stands.
 */
class DeployRunsTest {
    private val host = "203.0.113.5"
    private val core = Core(ByteArray(16) { it.toByte() }, "2.6.0")
    private val cores: (String) -> Core? = { arch -> core.takeIf { arch == "amd64" } }
    private val credentials = { Credentials("MainPass16chars00", "admin", "WebPass20characters0", "abcdef123456") }

    private fun plan(request: RunRequest, box: ServerBox, cut: CutRun? = null) = DeployPlans.of(request, box, host, cores, cut, credentials)

    private fun refused(request: RunRequest, box: ServerBox, cut: CutRun? = null): String = try {
        plan(request, box, cut)
        throw AssertionError("a plan was made")
    } catch (refusal: PlanRefused) {
        refusal.reason
    }

    private val oursOld = Reports.box(Reports.report(more = Reports.ours("0a1b2c", 1, version = "2.5.9")))
    private val oursNow = Reports.box(Reports.report(more = Reports.ours("0a1b2c", 1)))
    private val ours = "sanity-csqtt-0a1b2c.service"
    private val stock = Reports.box(Reports.fixture("v253main-systemd-noble"))
    private val stockName get() = stock.entries.single().installation.name

    @Test
    fun `a create is the engine's own - the proposal the list showed, the server's address for both, a certificate after it`() {
        val box = Reports.box(Reports.report())
        val draft = box.draft!!
        val planned = plan(RunRequest(Work.Create), box)
        val run = planned.plan!!
        assertEquals("create", run.action)
        assertEquals(draft.id to "${draft.udpPort}", run.values["id"] to run.values["udp"])
        val own = CreateRun.publicAddress(box.preflight, host)
        assertEquals(own to own, run.values["public_ip"] to run.values["panel_host"])
        assertEquals("the passwords go apart from the plan, which is readable", "MainPass16chars00", run.secrets["main_password"])
        assertFalse(run.values.values.any { "MainPass" in it || "WebPass" in it })
        assertEquals(listOf<Any?>(draft.id, true, true, draft.instance, "2.6.0"), listOf(planned.readBack, planned.certificate, planned.fresh, planned.name, planned.version))
    }

    private fun refusedFields(request: RunRequest, box: ServerBox, names: (List<String>) -> com.csqtt.deploy.run.NameFacts = { error("no name is asked: $it") },
        reachedAt: String? = null): Map<String, String> = try {
        DeployPlans.of(request, box, host, cores, null, credentials, names, reachedAt)
        throw AssertionError("a plan was made")
    } catch (refusal: FieldsRefused) {
        refusal.fields
    }

    private fun facts(vararg names: Pair<String, List<String>>, own: Set<String> = setOf("10.0.2.15")) =
        com.csqtt.deploy.run.NameFacts(checked = true, own = own, names = names.toMap())

    /** The noble box with Docker running, and — [reach] — github.com reached from it. */
    private fun dockerBox(reach: Boolean) = Reports.box(
        Reports.report(more = if (reach) listOf("CSQTT_PRE|reach|host=github.com|dns=1|https=ok") else emptyList()) { line ->
            if (line.startsWith("CSQTT_PRE|docker|")) "CSQTT_PRE|docker|bin=/usr/bin/docker|version=27.3.1|flavour=docker-ce|enabled=enabled|active=active|rootless=0" else line
        },
    )

    @Test
    fun `a create runs the form as sent - its ports, interface, subnet, two typed addresses, Docker, the panel for a proxy, no certificate`() {
        val box = Reports.box(Reports.report())
        val draft = box.draft!!
        val spec = CreateSpec(42001, 42002, "sqc7", "10.77.9.0/24", connect = "198.51.100.7", panel = "vpn.example.net")
        val asked = ArrayList<List<String>>()
        val planned = DeployPlans.of(RunRequest(Work.Create, create = spec), box, host, cores, null, credentials,
            names = { asked += it; facts("vpn.example.net" to listOf("203.0.113.5")) })
        val run = planned.plan!!.values
        assertEquals(listOf("42001", "42002", "sqc7", "10.77.9.0/24", "198.51.100.7", "vpn.example.net", draft.id, ""),
            listOf(run["udp"], run["web"], run["iface"], run["subnet"], run["public_ip"], run["panel_host"], run["id"], run["web_bind"]))
        assertEquals("a name alone is asked on the box, once; a typed address is not", listOf(listOf("vpn.example.net")), asked)
        assertTrue(planned.certificate)
        // the form's passwords are the run's secrets
        assertEquals("MainPass16chars00", planned.plan!!.secrets["main_password"])

        val local = DeployPlans.of(RunRequest(Work.Create, create = CreateSpec.of(draft).copy(localPanel = true)), box, host, cores, null, credentials)
        assertEquals("127.0.0.1", local.plan!!.values["web_bind"])
        assertFalse("a panel only a proxy reaches gets no certificate", local.certificate)
        assertFalse(DeployPlans.of(RunRequest(Work.Create, create = CreateSpec.of(draft).copy(le = false)), box, host, cores, null, credentials).certificate)

        // Docker: the box has Docker and reaches the release: the image is fetched there
        val docker = dockerBox(reach = true)
        val inDocker = DeployPlans.of(RunRequest(Work.Create, create = CreateSpec.of(docker.draft!!).copy(docker = true)), docker, host, cores, null, credentials)
        assertEquals("docker", inDocker.plan!!.values["mode"])
        assertTrue(inDocker.plan!!.values["rootfs_url"]!!.startsWith("https://github.com/"))
        assertEquals(listOf("github.com"), DeployPlans.reach(RunRequest(Work.Create, create = CreateSpec.of(draft).copy(docker = true))))
        assertTrue(DeployPlans.reach(RunRequest(Work.Create, create = CreateSpec.of(draft))).isEmpty())
    }

    @Test
    fun `what the form holds is refused field by field, in the engine's words - nothing is run`() {
        val box = Reports.box(Reports.report(more = Reports.ours("0a1b2c", 1)))
        val draft = box.draft!!
        // a port a server of ours holds, an interface name the family's helpers own, a subnet that is no network's
        val held = refusedFields(RunRequest(Work.Create, create = CreateSpec.of(draft).copy(udpPort = 41111, iface = "csqtt5", subnet = "10.77.9.1/24")), box)
        assertEquals(mapOf("udpPort" to "занят", "iface" to "имя занято программами csqtt и MRTT", "subnet" to "адрес сети: 10.77.9.0/24"), held)
        // an address of the wrong shape: refused on the phone's rule, asked about nowhere
        assertEquals(mapOf("connect" to "адрес IPv4 или домен, например vpn.example.net"),
            refusedFields(RunRequest(Work.Create, create = CreateSpec.of(draft).copy(connect = "vpn example")), box))
        // the box's answer of a typed name (card 4a's rules): the connection's must resolve, the panel's lead here
        assertEquals(mapOf("connect" to "Домен не найден", "panel" to "Домен ведёт на другой адрес (198.51.100.9)"),
            refusedFields(RunRequest(Work.Create, create = CreateSpec.of(draft).copy(connect = "gone.example.net", panel = "vpn.example.net")), box,
                names = { facts("gone.example.net" to emptyList(), "vpn.example.net" to listOf("198.51.100.9")) }))
        // the address the session reached is here: behind NAT the box holds no public address of its own
        val nat = DeployPlans.of(RunRequest(Work.Create, create = CreateSpec.of(draft).copy(panel = "vpn.example.net")), box, host, cores, null, credentials,
            names = { facts("vpn.example.net" to listOf("198.51.100.9")) }, reachedAt = "198.51.100.9")
        assertEquals("vpn.example.net", nat.plan!!.values["panel_host"])
        // Docker: absent on the box, or the release not reached from it — said at the switch
        assertEquals(mapOf("docker" to "Docker не установлен"), refusedFields(RunRequest(Work.Create, create = CreateSpec.of(draft).copy(docker = true)), box))
        val far = dockerBox(reach = false)
        refusedFields(RunRequest(Work.Create, create = CreateSpec.of(far.draft!!).copy(docker = true)), far).getValue("docker").let {
            assertTrue(it, it.startsWith("образ сервера собрать не из чего") && it.contains("github.com"))
        }
        // the release asked for its own file (card p3-alone-stays): none there — refused before anything ran, said at the switch
        val image = DeployPlans.image("x86_64") { "2.6.0" }!!
        fun asked(https: String) = Reports.box(
            Reports.report(more = listOf("CSQTT_PRE|reach|host=github.com|url=$image|dns=1|https=$https")) { line ->
                if (line.startsWith("CSQTT_PRE|docker|")) "CSQTT_PRE|docker|bin=/usr/bin/docker|version=27.3.1|flavour=docker-ce|enabled=enabled|active=active|rootless=0" else line
            },
        )
        val missing = asked("missing")
        assertEquals(mapOf("docker" to "образа сервера 2.6.0 нет на github.com"),
            refusedFields(RunRequest(Work.Create, create = CreateSpec.of(missing.draft!!).copy(docker = true)), missing))
        val there = asked("ok")
        assertEquals(image, DeployPlans.of(RunRequest(Work.Create, create = CreateSpec.of(there.draft!!).copy(docker = true)), there, host, cores, null, credentials)
            .plan!!.values["rootfs_url"])
        // a box with no getent says nothing of a name: nothing is refused, and the result says it was not checked (F4)
        val blind = DeployPlans.of(RunRequest(Work.Create, create = CreateSpec.of(draft).copy(panel = "vpn.example.net")), box, host, cores, null, credentials,
            names = { com.csqtt.deploy.run.NameFacts(checked = false, own = emptySet(), names = emptyMap()) })
        assertEquals("vpn.example.net", blind.plan!!.values["panel_host"])
        assertEquals(listOf("Домен vpn.example.net не проверен: на сервере нет getent"), blind.notes)
        // one name typed for both addresses is said once (the verify's N2)
        val both = DeployPlans.of(RunRequest(Work.Create, create = CreateSpec.of(draft).copy(connect = "VPN.example.net", panel = "vpn.example.net")), box, host,
            cores, null, credentials, names = { com.csqtt.deploy.run.NameFacts(checked = false, own = emptySet(), names = emptyMap()) })
        assertEquals(listOf("Домен VPN.example.net не проверен: на сервере нет getent"), both.notes)
        // the run's own line, where no form waits: each field named
        val line = FieldsRefused(mapOf("panel" to "Домен не найден", "udpPort" to "занят")).reason
        assertEquals("Адрес панели: Домен не найден; Порт (UDP): занят", line)
    }

    @Test
    fun `a create from a copy carries it sealed, and is refused once the app has forgotten it - never an empty server`() {
        val box = Reports.box(Reports.report())
        val spec = CreateSpec.of(box.draft!!).copy(backup = true)
        val request = RunRequest(Work.Create, create = spec)
        assertEquals("Файл копии не сохранился: выберите его ещё раз", refused(request, box))
        val run = DeployPlans.of(request, box, host, cores, null, credentials, copy = { "everybody".toByteArray() }).plan!!
        assertEquals("1", run.values["backup"])
        assertFalse("everybody" in String(run.backup!!))
        assertTrue(run.secrets.getValue("backup_key").length == 64)
        // «Продолжить» asks the box for the copy it holds, with nothing sent again
        val cut = CutRun(RunInfo("20261224-1", active = false, result = "", action = "create"),
            "action=create\n" + run.values.entries.joinToString("\n") { (key, value) -> "$key=$value" })
        val again = plan(RunRequest(Work.Resume, resumeOf = "20261224-1"), box, cut).plan!!
        assertEquals(listOf("1", "1", null, null), listOf(again.values["resume"], again.values["backup"], again.backup, again.secrets["backup_key"]))
        // the form's note of it survives with the run
        val record = RunRecord(request, "sqc-abc123", 5, runId = "r1")
        assertEquals(spec, RunRecord.decode(record.encode())!!.request.create)
        // «Будет»: what its server let in, the new one lets in too
        val copy = { lockOff: Boolean, wrapOn: Boolean -> ServerCopy(ByteArray(0), 5, 1, 0, 0, "", 0, 0, true, lockOff, wrapOn) }
        assertEquals(ProtectionLines.create, ProtectionLines.from(copy(false, false)))
        assertEquals(emptyList<String>(), ProtectionLines.from(copy(true, true)))
        assertEquals("Из копии вернутся: 1 клиент и настройки сервера.", copy(true, true).will)
    }

    @Test
    fun `a copy's port is refused only where something holds it, and the form says what does`() {
        val box = Reports.box(Reports.report())
        // a port below 1024 and one of swgPanel's own pools: people's links name them, and nothing here has them
        val spec = CreateSpec.of(box.draft!!).copy(udpPort = 56000, webPort = 443, backup = true)
        val run = DeployPlans.of(RunRequest(Work.Create, create = spec), box, host, cores, null, credentials, copy = { ByteArray(1) }).plan!!
        assertEquals(listOf("56000", "443", host), listOf("udp", "web", "own_ip").map { run.values[it] })
        // clients dial a domain: the server's own address goes beside it, and again with «Продолжить»
        val named = DeployPlans.of(RunRequest(Work.Create, create = spec.copy(connect = "vpn.example.net")), box, host, cores, null, credentials,
            names = { com.csqtt.deploy.run.NameFacts(checked = false, own = emptySet(), names = emptyMap()) }, copy = { ByteArray(1) }).plan!!
        val cut = CutRun(RunInfo("20261224-1", active = false, result = "", action = "create"),
            "action=create\n" + named.values.entries.joinToString("\n") { (key, value) -> "$key=$value" })
        for (it in listOf(named, plan(RunRequest(Work.Resume, resumeOf = "20261224-1"), box, cut).plan!!)) {
            assertEquals("vpn.example.net" to host, it.values["public_ip"] to it.values["own_ip"])
        }
        val fields = runCatching { DeployPlans.of(RunRequest(Work.Create, create = spec.copy(backup = false)), box, host, cores, null, credentials) }
        assertEquals(mapOf("udpPort" to "занят", "webPort" to "1024–65535"), (fields.exceptionOrNull() as FieldsRefused).fields)

        val taken = Reports.box(Reports.report(more = Reports.ours("0a1b2c", 1)))
        val server = taken.classification.installations.single { it.claims.udpPort != null }
        assertEquals(server, Proposer.portHolder(server.claims.udpPort!!, taken.classification))
        assertNull(Proposer.portHolder(22, taken.classification))
        val words = { holder: Installation? -> CreateTexts.copyPortBusy(46000, web = false, holder) }
        assertEquals("Порт 46000 занят другой программой. Освободите его или выберите другой: тогда клиентам понадобятся новые ссылки.", words(null))
        assertTrue(words(server).startsWith("Порт 46000 у сервера, который уже есть на этом VPS. Если копия его, восстановите её в его веб-панели."))
        assertTrue("«Удалить остатки»" in words(server.copy(state = InstallState.LEFTOVER)))
    }

    @Test
    fun `a create's form is kept with the run, and nothing secret is in it`() {
        val spec = CreateSpec(42001, 42002, "sqc7", "10.77.9.0/24", connect = null, panel = "vpn.example.net", docker = true, localPanel = false, le = false)
        val record = RunRecord(RunRequest(Work.Create, create = spec), "sqc-abc123", 5, runId = "r1")
        assertEquals(record, RunRecord.decode(record.encode()))
        assertEquals(spec, RunRecord.decode(record.encode())!!.request.create)
        val files = com.csqtt.deploy.run.CertFiles("/etc/ssl/full.pem", "/etc/ssl/key.pem")
        for (request in listOf(RunRequest(Work.Create, create = spec.copy(files = files)), RunRequest(Work.Certificate, "x", cert = CertSpec(files, "vpn.example.net")),
            RunRequest(Work.Certificate, "x", cert = CertSpec(null)))) {
            assertEquals(request, RunRecord.decode(RunRecord(request, "sqc-abc123", 5).encode())!!.request)
            assertFalse("/etc/ssl" in request.toString())
        }
        assertFalse("own files: no Let's Encrypt run", spec.copy(le = true, files = files).certificate)
        assertNull("a run of anything else keeps no form", RunRecord.decode(RunRecord(RunRequest(Work.Update, "x"), "x", 5).encode())!!.request.create)
    }

    @Test
    fun `a create is refused before anything is sent - a stop, a port taken since the check, no core for the box`() {
        assertTrue(refused(RunRequest(Work.Create), Reports.box(Reports.debian10())).contains("не поддерживается"))
        // the list showed a proposal on a port that a server holds by now: held to the box as it is, never run blind
        val taken = Reports.report(more = Reports.ours("0a1b2c", 1))
        val stale = ServerBox.from(taken, Reports.CARRIED, Reports.NOW, Proposal("aaaaaa", "sqc5", "10.77.5.0/24", 41111, 41300, 3))!!
        val reason = refused(RunRequest(Work.Create), stale)
        assertTrue(reason, reason.startsWith("Сервер изменился с последней проверки: порт UDP"))
        // a build that carries no core for the box (a bench build carries none at all)
        val none = try {
            DeployPlans.of(RunRequest(Work.Create), Reports.box(Reports.report()), host, { null })
            ""
        } catch (refusal: PlanRefused) {
            refusal.reason
        }
        assertEquals("В этой сборке приложения нет сервера для архитектуры x86_64", none)
    }

    @Test
    fun `each offer of an instance of ours becomes its own run, and says what follows it`() {
        val update = plan(RunRequest(Work.Update, ours), oursOld)
        assertEquals(listOf<Any?>("update", "0a1b2c", ours), update.plan!!.let { listOf(it.action, it.values["id"], it.values["expect_unit"]) })
        assertEquals(listOf<Any?>("0a1b2c", false, true), listOf(update.readBack, update.certificate, update.fresh))

        val connect = plan(RunRequest(Work.Connect, ours), oursNow)
        assertNull("«Подключиться» runs nothing on the server", connect.plan)
        assertEquals("0a1b2c" to false, connect.readBack to connect.fresh)

        val restart = plan(RunRequest(Work.Restart, ours), oursNow)
        assertEquals("restart" to "0a1b2c", restart.plan!!.action to restart.readBack)
        assertFalse(restart.fresh || restart.certificate)

        val remove = plan(RunRequest(Work.Remove, ours), oursNow)
        assertEquals(listOf<Any?>("remove", "0", null), remove.plan!!.let { listOf(it.action, it.values["purge"], remove.readBack) })
        assertEquals("1", plan(RunRequest(Work.RemoveWithStore, ours), oursNow).plan!!.values["purge"])
    }

    @Test
    fun `an offer the box no longer makes is refused, and so is an installation that is gone`() {
        // the list offered «Обновить»; the server was updated from another phone meanwhile
        val reason = refused(RunRequest(Work.Update, ours), oursNow)
        assertTrue(reason, reason.contains("для $ours это действие больше не предлагается"))
        assertTrue(refused(RunRequest(Work.Restart, "sanity-csqtt-ffffff.service"), oursNow).contains("на нём больше нет"))
    }

    /**
     * Card p3-server-panel-fixes (the operator, 2026-12-13: «Upon update in "what will change" — mention both in orange»;
     * 2026-12-15: no product named): an update says first, in orange, each protection the server it replaces did not keep —
     * by the binary's panel or a store this card's server opened — and a run that puts no build says none.
     */
    @Test
    fun `an update says first the protections it turns on that the old server did not keep`() {
        fun warn(box: ServerBox, action: Action = Action.UPDATE): List<String> =
            Confirmations.of(box, InstanceViews.of(box, 3, host, emptyList()).single(), action, 0, host)!!.warn
        fun old(exe: String = "", schema: String = "table:client_groups") = Reports.box(Reports.report(more = Reports.ours("0a1b2c", 1, version = "2.5.9")
            .map { line -> if (line.startsWith("CSQTT_INV|exe|")) line + exe else line.replace("schema=table:client_groups", "schema=$schema") }))
        val both = listOf(ProtectionLines.LOCK_ON, ProtectionLines.WRAP_OFF)
        assertEquals(both, warn(old()))
        assertEquals("a stock 2.5.3 moved into our layout", both, warn(stock))
        assertEquals("card 6's lock is kept as its owner left it", listOf(ProtectionLines.WRAP_OFF), warn(old("|lock=1|dtls=0")))
        assertEquals(emptyList<String>(), warn(old("|lock=1|dtls=1")))
        assertEquals("a store this card's server opened keeps both", emptyList<String>(), warn(old(schema = "table:client_groups,wrap_at")))
        assertEquals(emptyList<String>(), warn(oursNow, Action.RESTART))
        // and every line is said without naming a product
        for (line in both + ProtectionLines.create) assertFalse(line, listOf("iPhone", "csq-socks", "MRTT", "Rawline").any { it in line })
    }

    @Test
    fun `a stock server's update is its move into our layout, as the instance the question named`() {
        val view = InstanceViews.of(stock, 3, host, emptyList()).single()
        val asked = Confirmations.of(stock, view, Action.UPDATE, seed = 77, vpsHost = host)!!
        val planned = plan(asked.request, stock)
        val run = planned.plan!!
        assertEquals("create", run.action)
        assertEquals("main", run.values["move_role"])
        // the draw rides in the request: the question's «переедет … как sqc-<id>» is the instance the run makes
        assertTrue(asked.will.first(), asked.will.first().contains("как sqc-${run.values["id"]}"))
        assertEquals(listOf<Any?>(run.values["id"], true, true), listOf(planned.readBack, planned.certificate, planned.fresh))
        assertEquals("2.5.3 → 2.6.0", asked.subtitle)
        // its removal is the engine's own listing, typed
        val removal = plan(RunRequest(Work.Remove, stockName), stock)
        assertEquals("remove-foreign" to "0", removal.plan!!.let { it.action to it.values["purge"] })
    }

    @Test
    fun `a box problem's repair and a cut-off create's continuation are runs too`() {
        val broken = Reports.box(Reports.fixture("v253main-systemd-noble+B14"))
        val code = broken.issues.first { it.repairable }.code
        assertEquals("repair-box", plan(RunRequest(Work.FixBox, code), broken).plan!!.action)
        assertNotNull(Confirmations.fix(broken, code))
        assertTrue(refused(RunRequest(Work.FixBox, code), Reports.box(Reports.report())).contains("этой проблемы на нём больше нет"))

        val box = Reports.box(Reports.report())
        val kept = "action=create\nid=abc123\niface=sqc0\nsubnet=10.77.0.0/24\nudp=41000\nweb=41002\nslot=2\nweb_bind=\npublic_ip=vpn.example.net\npanel_host=panel.example.net\n"
        val cut = CutRun(RunInfo("20261202190000-0a0a", active = false, result = "", action = "create"), kept)
        val resumed = plan(RunRequest(Work.Resume, resumeOf = "20261202190000-0a0a"), box, cut).plan!!
        assertEquals(listOf("1", "20261202190000-0a0a", "abc123"), listOf(resumed.values["resume"], resumed.values["resume_of"], resumed.values["id"]))
        // what the user had typed for the two addresses is the cut run's own, never the server's again
        assertEquals("vpn.example.net" to "panel.example.net", resumed.values["public_ip"] to resumed.values["panel_host"])
        assertTrue(plan(RunRequest(Work.Resume, resumeOf = "20261202190000-0a0a"), box, cut).certificate)
        // a create whose form switched the certificate off continues without one (the review's F8)
        val noLe = RunRequest(Work.Resume, resumeOf = "20261202190000-0a0a", create = CreateSpec.of(box.draft!!).copy(le = false))
        assertFalse(plan(noLe, box, cut).certificate)
        // a run that ended, or is live, is not continued
        val ended = CutRun(RunInfo("20261202190000-0a0a", active = false, result = "ok", action = "create"), kept)
        assertTrue(refused(RunRequest(Work.Resume, resumeOf = "20261202190000-0a0a"), box, ended).contains("прерванной установки на нём больше нет"))
    }

    @Test
    fun `the inspection before a run that may fetch Docker's root filesystem checks the release's reach`() {
        assertEquals(listOf("github.com"), DeployPlans.reach(Work.Update))
        assertEquals(listOf("github.com"), DeployPlans.reach(Work.Restore))
        assertTrue(DeployPlans.reach(Work.Restart).isEmpty() && DeployPlans.reach(Work.Create).isEmpty())
        // the file itself where the box's architecture is known (card p3-alone-stays)
        val image = "https://github.com/SanityProtocol/csqtt/releases/download/v2.6.0/csqtt-rootfs-amd64.tar.gz"
        assertEquals(image, DeployPlans.image("x86_64") { arch -> "2.6.0".takeIf { arch == "amd64" } })
        assertNull(DeployPlans.image("riscv64") { "2.6.0" })
        assertNull("no core for it: no file to ask for", DeployPlans.image("x86_64") { null })
        assertEquals(listOf(image), DeployPlans.reach(Work.Update) { image })
        assertEquals(listOf(image), DeployPlans.reach(RunRequest(Work.Create, create = CreateSpec(1, 2, "sqc0", "10.77.0.0/24", docker = true))) { image })
        // a run that fetches nothing does not look for the file (the core is not read for it)
        val never: () -> String? = { throw AssertionError("asked") }
        assertTrue(DeployPlans.reach(RunRequest(Work.Create, create = CreateSpec(1, 2, "sqc0", "10.77.0.0/24")), never).isEmpty())
        assertTrue(DeployPlans.reach(Work.Restart, never).isEmpty())
    }

    @Test
    fun `a run that installs a core asks for its file on the release, and the box fetches it only where that file was reached`() {
        // 2.6.1 item 13: after the image (whose answer decides a Docker run), a create's too, Docker or not
        val image = "https://github.com/SanityProtocol/csqtt/releases/download/v2.6.0/csqtt-rootfs-amd64.tar.gz"
        val coreUrl = "https://github.com/SanityProtocol/csqtt/releases/download/v2.6.0/csqtt-linux-amd64"
        assertEquals(coreUrl, DeployPlans.coreFile("x86_64", "2.6.0"))
        assertNull(DeployPlans.coreFile("riscv64", "2.6.0"))
        val core: () -> String? = { coreUrl }
        for (work in listOf(Work.Create, Work.Update, Work.UpdateFrom21, Work.Repair, Work.Restore, Work.Resume)) assertEquals(listOf(coreUrl), DeployPlans.coreReach(work, core))
        assertTrue(DeployPlans.coreReach(Work.Create) { null }.isEmpty())
        for (work in listOf(Work.Restart, Work.Remove, Work.FixBox, Work.SwgInstall, Work.Connect)) {
            assertTrue("no core, no file", DeployPlans.coreReach(work) { throw AssertionError("asked") }.isEmpty())
        }
        // the box reached the file: fetched there; any other answer (a release not out: 404; a filtered host; not asked) → uploaded
        val plan = RunPlan("update", mapOf("id" to "0a1b2c"), core = ByteArray(8))
        fun box(https: String?) = Reports.box(Reports.report(more = listOfNotNull(https?.let { "CSQTT_PRE|reach|host=github.com|url=$coreUrl|dns=1|https=$it" })))
        assertEquals(coreUrl, DeployPlans.fetching(plan, box("ok")).coreUrl)
        for (https in listOf("missing", "failed", "skipped", null)) assertNull(https, DeployPlans.fetching(plan, box(https)).coreUrl)
        // a run with no core fetches nothing
        assertNull(DeployPlans.fetching(RunPlan("restart", mapOf("id" to "0a1b2c")), box("ok")).coreUrl)
    }

    @Test
    fun `every phase run_sh names has its words`() {
        val script = String(Bundle.bytes("run.sh"))
        val names = Regex("""run_phase (?:"([^"$]+)"|([a-z]+)) """).findAll(script).map { it.groupValues[1].ifEmpty { it.groupValues[2] } }.toSet()
        assertTrue("the script's phases are read: $names", names.containsAll(setOf("recheck", "stage", "switch", "verify", "roll back", "done")))
        for (name in names - "done") {
            assertTrue("«$name» is shown by its own name: it has no words", RunTexts.phase(name) != name)
        }
        assertNull("«done» is no step", RunTexts.phase("done"))
        assertEquals("Сертификат: получение", RunTexts.phase("issue", certificate = true))
        assertEquals("Сертификат: проверка плана на сервере", RunTexts.phase("recheck", certificate = true))
        assertEquals("a phase a later bundle adds is shown as it is named", "defrost", RunTexts.phase("defrost"))
    }

    @Test
    fun `a run's card moves step by step, keeps its last lines, and cannot be cancelled inside the switch`() {
        var view = RunProgress(RunRequest(Work.Create), "sqc-abc123", 0).step(RunTexts.SIGN_IN).step("Переключение", "x")
        assertEquals(listOf(RowState.Done, RowState.Active), view.steps.map { it.state })
        view = view.end(RowState.Failed, "причина")
        assertEquals(RunStep("Переключение", RowState.Failed, "причина"), view.steps.last())
        repeat(RunTexts.LOG_LINES + 50) { view = view.line("line $it") }
        assertEquals(RunTexts.LOG_LINES to "line ${RunTexts.LOG_LINES + 49}", view.log.size to view.log.last())
        assertTrue(view.cancellable)
        assertFalse(view.copy(phase = "switch").cancellable)
        assertFalse(view.copy(cancelling = true).cancellable)
        assertFalse("nothing to stop once the server's work is over", view.copy(over = true).cancellable)
    }

    @Test
    fun `a result says what happened by its kind, and what the server is left as`() {
        val request = RunRequest(Work.Create)
        fun end(kind: String, step: String = "", cause: String = "") = RunEnd(request, "sqc-abc123", kind, step, cause, version = "2.6.0")
        assertEquals("Установлено: CSQTT 2.6.0", RunTexts.title(end("ok")))
        assertEquals("Не удалось: шаг «Проверка службы»", RunTexts.title(end("failed-rolled-back", "verify")))
        assertEquals("Сервер возвращён к прежней сборке, его база не тронута.", RunTexts.left(end("failed-rolled-back", "verify")))
        assertEquals("Сервер возвращён к прежней сборке, его база не тронута.", RunTexts.left(end("failed-rolled-back", "verify").copy(action = "update")))
        // run.sh's `create` rolls back only a move cut off before (mv_settle): the stock install is back, ours kept as a store
        assertEquals(
            "Прежняя установка CSQTT возвращена такой, какой была до переноса; база нового сервера сохранена.",
            RunTexts.left(end("failed-rolled-back", "recover", "the move cut off before does not serve: sqc-abc123 is not active").copy(action = "create")),
        )
        assertEquals("Отменено", RunTexts.title(end("failed-cleaned", "stage", "cancelled")))
        assertEquals("Сервер остался таким, каким был до начала.", RunTexts.left(end("failed-cleaned", "stage", "cancelled")))
        assertEquals("Не начато" to "На сервере ничего не изменено.", RunTexts.title(end(RunEnd.NOT_STARTED)) to RunTexts.left(end(RunEnd.NOT_STARTED)))
        assertEquals("Установка прервана", RunTexts.title(end(RunEnd.INTERRUPTED)))
        assertTrue(RunTexts.left(end(RunEnd.INTERRUPTED).copy(resumable = true))!!.contains("«Продолжить»"))
        assertFalse(RunTexts.left(end(RunEnd.INTERRUPTED))!!.contains("«Продолжить»"))
        assertEquals("Связь с сервером потеряна", RunTexts.title(end(RunEnd.LOST)))
        assertNull(RunTexts.left(end("ok")))
        // «Подключиться»'s result is the profile itself
        val connected = RunEnd(RunRequest(Work.Connect, "x"), "x", "ok", profile = 4, profileName = "Хельсинки", profileMade = true)
        assertEquals("Профиль «Хельсинки» создан", RunTexts.title(connected))
        assertNull(RunTexts.profile(connected))
        assertEquals("Профиль «Хельсинки» обновлён с сервера", RunTexts.profile(end("ok").copy(profileName = "Хельсинки")))
        assertEquals("2 мин 10 с" to "45 с", RunTexts.took(130_000) to RunTexts.took(45_900))
        val report = RunTexts.report(
            end("failed-cleaned", "stage", "the uploaded core is damaged").copy(runId = "20261202-0a0a", steps = listOf(RunStep("Загрузка сервера на VPS", RowState.Failed)), log = listOf("stage: sha256sum")),
            "Хельсинки", "2.6.0",
        )
        for (part in listOf("CSQTT 2.6.0 · Установка sqc-abc123 · Хельсинки", "failed-cleaned · шаг stage · 20261202-0a0a", "the uploaded core is damaged", "✗ Загрузка сервера на VPS", "stage: sha256sum")) {
            assertTrue("$part in:\n$report", part in report)
        }
    }

    @Test
    fun `a cut-off or lost run's note is sentences - a cause with no final period does not run into the next`() {
        val lost = RunEnd(RunRequest(Work.Restart, "sqc-abc123"), "sqc-abc123", RunEnd.LOST, step = "switch", cause = "Внутренняя ошибка приложения — подробности в «Логах»")
        assertEquals(
            "Шаг «Переключение». Внутренняя ошибка приложения — подробности в «Логах». " + RunTexts.left(lost),
            RunTexts.sentences(listOf("Шаг «Переключение».", RunTexts.shownCause(lost), RunTexts.left(lost))),
        )
        // a sentence that ends as one is left as it is; nothing, blank or null, is said as nothing
        assertEquals("Соединение оборвалось. Проверьте снова. Готово! Так ли? Ждём…", RunTexts.sentences(listOf(null, "Соединение оборвалось. Проверьте снова.", "", " Готово! ", "Так ли?", "Ждём…")))
        assertEquals("", RunTexts.sentences(listOf(null, " ")))
    }

    @Test
    fun `what is kept of a run reads back as it was written, and nothing is read from a damaged file`() {
        val request = RunRequest(Work.Remove, "sanity-csqtt-0a1b2c.service", seed = -42, profile = 6, dropProfiles = listOf(6, 9))
        val end = RunEnd(
            request, "sanity-csqtt-0a1b2c.service", "ok", tookMs = 61_000, profile = 6, profileName = "Хельсинки", outside = OutsideNote("UDP 41111 не отвечает"),
            notes = listOf("Профиль «Хельсинки» удалён из приложения"), instance = "0a1b2c", version = "2.6.0", runId = "20261202-0a0a",
            steps = listOf(RunStep("Удаление", RowState.Done), RunStep("Список установок", RowState.Failed, "нет связи")), log = listOf("a|b", "строка \"два\""), resumable = true,
            detail = "AUTH: sign in as root: denied", action = "remove",
        )
        val record = RunRecord(request, end.name, 1_795_501_700_000, "20261202-0a0a", RunRecord.CERTIFICATE, "0a1b2c", certificate = true, fresh = true,
            version = "2.6.0", action = "remove", end = end, report = "CSQTT_END|0\n", checkedAt = Reports.NOW, closed = true)
        assertEquals(record, RunRecord.decode(record.encode()))
        val panel = record.copy(end = end.copy(outside = OutsideNote("Не открылась только панель.", panel = true, hint = "Откройте порт.")))
        assertEquals(panel, RunRecord.decode(panel.encode()))
        // a new swgPanel: nobody asked a server, and a name that leads nowhere is no firewall's doing
        assertEquals(OutsideNote("С этого телефона не открылась панель (203.0.113.7, TCP 443).", panel = true, hint = "Откройте этот порт в файрволе хостера."),
            OutsideNote.swgPanel("203.0.113.7", 443, PanelAnswer.NoAnswer("соединение отклонено")))
        assertEquals(OutsideNote("Домен panel.example.net не найден.", panel = true), OutsideNote.swgPanel("panel.example.net", 443, PanelAnswer.NoAnswer("домен не найден", noName = true)))
        // an end 2.6.1 stored has the note's words alone, and is said as it was
        val before = org.json.JSONObject(panel.encode()).apply { getJSONObject("end").apply { put("outside", "панель не отвечает снаружи"); remove("outside_panel"); remove("outside_hint") } }.toString()
        assertEquals("Снаружи не отвечает" to OutsideNote("панель не отвечает снаружи"), RunRecord.decode(before)!!.end!!.outside!!.let { it.title to it })
        // an end an older build stored: no detail, no action
        val older = org.json.JSONObject(record.encode()).apply { getJSONObject("end").apply { remove("detail"); remove("action") } }.toString()
        assertEquals("" to "", RunRecord.decode(older)!!.end!!.let { it.detail to it.action })
        // a run under way: no end yet, no profile named, a reachable server has no outside cause
        val live = RunRecord(RunRequest(Work.Create), "sqc-abc123", 5, runId = "r1")
        assertEquals(live, RunRecord.decode(live.encode()))
        assertNull(RunRecord.decode(live.encode()).let { it!!.request.profile })
        assertNull(RunRecord.decode("{\"request\": 3"))
        assertNull(RunRecord.decode(""))
    }

    @Test
    fun `the question before a run says what will change in the engine's words, a removal what goes and what stays`() {
        // «Создать новый» is a form (B4b-2): its «Будет» from the proposal as the form holds it, in the engine's words
        val clean = Reports.box(Reports.report())
        val draft = clean.draft!!
        val spec = CreateSpec.of(draft)
        assertEquals(
            "Новый сервер sqc-${draft.id}: подключение $host, UDP ${draft.udpPort}; панель https://$host:${draft.webPort}. Профиль «Хельсинки» создастся после установки.",
            CreateSummary.will(spec, draft.id, host, host, "Хельсинки"),
        )
        assertTrue(CreateSummary.will(spec.copy(localPanel = true), draft.id, host, host, "").endsWith("панель слушает 127.0.0.1:${draft.webPort} — откройте её через свой прокси."))
        assertEquals(listOf("Других серверов CSQTT на этом VPS нет."), CreateSummary.unchanged(clean))
        assertEquals(listOf("$ours — без изменений"), CreateSummary.unchanged(oursNow))
        val changes = CreateSummary.changes(clean, spec, host)
        // the core first: the box fetches it, else it goes from here (2.6.1 item 13)
        assertEquals(listOf("Сервер скачает ядро CSQTT 2.6.0 с github.com, а если не сможет — оно уйдёт на сервер отсюда") +
            CreateRun.hostChanges(clean.preflight, draft) + com.csqtt.deploy.run.LeRun.will(clean.preflight, host), changes)
        // a panel only the user's own proxy reaches: no certificate's lines, no panel port in the firewall
        val local = CreateSummary.changes(clean, spec.copy(localPanel = true), host)
        assertFalse(local.any { "Let's Encrypt" in it || "TCP ${draft.webPort}" in it })
        assertFalse(CreateSummary.changes(clean, spec.copy(le = false), host).any { "Let's Encrypt" in it })

        val profile = ServerProfile(6, "Хельсинки", host, 41111, 3)
        val view = InstanceViews.of(oursNow, 3, host, listOf(profile)).single()
        val remove = Confirmations.of(oursNow, view, Action.REMOVE, 0, host)!!
        assertEquals("Удалить CSQTT 2.6.0?" to null, remove.title to remove.subtitle)
        assertEquals("Сервер на $host остановится, все подключённые отключатся.", remove.lead)
        assertEquals("nothing stays unasked", emptyList<Any>(), remove.facts)
        assertNull("the base stays: nothing to type", remove.phrase)
        assertEquals(listOf(profile), remove.profiles)
        assertEquals("the read-back, were there one, goes to the profile on that server", 6, remove.request.profile)

        // the same window's «Базу клиентов»: another run, one word to type
        val purge = remove.withBase!!
        assertEquals(Work.Remove to Work.RemoveWithStore, remove.request.work to purge.request.work)
        assertEquals("Удалить CSQTT 2.6.0?" to "УДАЛИТЬ", purge.title to purge.phrase)
        assertNull(purge.withBase)
        // what changes nothing asks nothing; nor is there a question for what the installation is not offered
        assertNull(Confirmations.of(oursNow, view, Action.UPDATE, 0, host))
        val restart = Confirmations.of(oursNow, view, Action.RESTART, 0, host)!!
        assertEquals("Перезапустить $ours" to false, restart.title to restart.danger)
        // P3 B4b-2: every question names the profiles on that installation, so «Приостановить туннель» is offered over
        // them, and off until the user turns it on; «Исправить» names none
        for (asked in listOf(remove, purge, restart)) {
            assertEquals(listOf(profile), asked.onServer)
            assertEquals(listOf(6) to false, asked.request.tunnelProfiles to asked.request.pauseTunnel)
        }
        assertEquals(emptyList<Int>(), RunRequest(Work.Create).tunnelProfiles)
    }

    @Test
    fun `a server moves into Docker with its image named, and the question says what it costs`() {
        val docker = "CSQTT_PRE|docker|bin=/usr/bin/docker|version=27.3.1|flavour=docker-ce|enabled=enabled|active=active|rootless=0"
        val box = Reports.box(Reports.report(more = Reports.ours("0a1b2c", 1) + "CSQTT_PRE|reach|host=github.com|dns=1|https=ok") { if (it.startsWith("CSQTT_PRE|docker|")) docker else it })
        val asked = Confirmations.of(box, InstanceViews.of(box, 3, host, emptyList()).single(), Action.INTO_DOCKER, 0, host)!!
        assertEquals("Перенести в Docker: $ours" to "Перенести в Docker", asked.title to asked.button)
        for (said in listOf("ссылки", "прервутся", "Соберёт образ", "скачает файловую систему образа")) assertTrue(said, asked.will.any { said in it })
        val planned = plan(asked.request, box)
        assertEquals("convert" to "docker", planned.plan!!.action to planned.plan!!.values["mode"])
        assertFalse(planned.fresh || planned.certificate)
        // a box with no Docker is not offered it
        assertNull(Confirmations.of(oursNow, InstanceViews.of(oursNow, 3, host, emptyList()).single(), Action.INTO_DOCKER, 0, host))
    }

    @Test
    fun `the removal of a server the app did not make, or of one whose manifest was lost, says what stays open`() {
        // P3 plan §0 item 26b D4: its ports opened in firewalld's shared zone or by ufw rules under another comment stay open
        // (vkcard's «sqc-vkcard (…)» rules); the engine's line reaches the question (the card's verify 3, X1)
        val open = true to "Порты, открытые для него в общей зоне firewalld, правилами ufw с другим комментарием или правилами iptables и nftables, добавленными вручную, останутся открытыми"
        val baseStays = true to "База клиентов останется на сервере"
        fun facts(box: ServerBox, action: Action) = Confirmations.of(box, InstanceViews.of(box, 3, host, emptyList()).single(), action, 0, host)!!.facts
        // each whole list: the engine's line once (the card's verify 4, Y1)
        val tidied = Reports.box(Reports.report(more = Reports.ours("vkcard", 1)))
        assertEquals(listOf(open), facts(tidied, Action.REMOVE))
        assertEquals(listOf(open), facts(tidied, Action.REMOVE_WITH_STORE))
        // a hand-made server's kept store («Удалить остатки»)
        val kept = Reports.box(Reports.report(more = listOf("CSQTT_INV|store|dir=/var/lib/sanityprotocol/csqtt/vkcard|files=csqtt.db,env,unit.saved,manifest.json|" +
            "lock=none|schema=table:client_groups|env_keys=CSQTT_WEB_PASS|public_ip=|domain=|kept_flags=--listen 0.0.0.0:41111 --web-port 41222 " +
            "--config-dir /var/lib/sanityprotocol/csqtt/vkcard --instance sqc-vkcard --iface sqc1 --instance-slot 1|kept_release=2.6.0-0a1b2c3d")))
        assertEquals(listOf(open), facts(kept, Action.REMOVE_LEFTOVERS))
        // one the app made: said only while its manifest is lost
        val whole = Reports.box(Reports.report(more = Reports.ours("0a1b2c", 1)))
        assertEquals(emptyList<Any>(), facts(whole, Action.REMOVE))
        assertEquals(emptyList<Any>(), facts(whole, Action.REMOVE_WITH_STORE))
        val lost = Reports.box(Reports.report(more = Reports.ours("0a1b2c", 1).map { it.replace("manifest.json", "env") }))
        assertEquals(listOf(baseStays, open), facts(lost, Action.REMOVE))
    }

    @Test
    fun `the removal of an install that was cut off does not say that all of it goes, where its base stays unless asked`() {
        fun asked(box: ServerBox, action: Action) = Confirmations.of(box, InstanceViews.of(box, 3, host, emptyList()).single(), action, 0, host)!!
        val cut = asked(Reports.box(Reports.fixture("v253main-systemd-noble+B2")), Action.REMOVE)
        assertEquals("Сервер на $host удалится.", cut.lead)
        assertEquals("the box for its base, which goes only ticked", Work.RemoveWithStore, cut.withBase?.request?.work)
        // what is left of a server goes whole, and says so; its clients' base with it is typed, files without one are not
        fun left(files: String) = asked(Reports.box(Reports.report(more = listOf("CSQTT_INV|store|dir=/var/lib/sanityprotocol/csqtt/0a1b2c|files=$files|" +
            "lock=none|schema=|env_keys=CSQTT_WEB_PASS|public_ip=|domain="))), Action.REMOVE_LEFTOVERS)
        assertEquals("Всё, что осталось от сервера на $host, удалится." to "УДАЛИТЬ", left("csqtt.db,env,manifest.json").let { it.lead to it.phrase })
        assertEquals("Всё, что осталось от сервера на $host, удалится." to null, left("env,manifest.json").let { it.lead to it.phrase })
    }

    @Test
    fun `a VPS the engine will put no new server on says why, where «Создать новый» would stand`() {
        // six servers of ours: the slots 2–7 are all taken
        val full = Reports.box(Reports.report(more = (2..7).flatMap { Reports.ours("0a1b2${it}", it) }))
        assertFalse(full.canCreate)
        full.noDraft!!.let { assertTrue(it, it.contains("наших экземпляров")) }
        assertNull("no form where no new server can be put", full.draft)
        assertTrue(refused(RunRequest(Work.Create), full).contains("наших экземпляров"))
        assertNull("a box that takes one names no reason", Reports.box(Reports.report()).noDraft)
    }

    @Test
    fun `a VPS whose 10_77 a wide route covers still takes a new server and a move, on another subnet`() {
        // 2.6.1 item 11 (a client's VPS): both were refused, «Создать новый» gone from the list
        val wide = listOf("CSQTT_INV|route|dst=10.0.0.0/8|dev=eth1|table=main")
        val box = Reports.box(Reports.report("v253main-systemd-noble", more = wide))
        assertTrue(box.canCreate)
        assertEquals("172.16.77.0/24", plan(RunRequest(Work.Create), box).plan!!.values["subnet"])
        val move = RunRequest(Work.Update, box.entries.single().installation.name, seed = 7L)
        assertEquals("172.16.77.0/24", plan(move, box).plan!!.values["subnet"])
        // the form's own subnet inside that route is refused by the route's name, under its field
        val typed = RunRequest(Work.Create, create = CreateSpec.of(box.draft!!).copy(subnet = "10.77.0.0/24"))
        assertEquals(mapOf("subnet" to "пересекается с 10.0.0.0/8 (eth1)"), refusedFields(typed, box))
    }

    @Test
    fun `the attention notification stands for the questions of a VPS whose list is not on the screen`() {
        val list = Question(DeployOwner.questionId(3), QuestionPlace.Server, "Проверка «Хельсинки» готова")
        val result = Question(DeployOwner.questionId(5), QuestionPlace.Server, "Установлено: CSQTT 2.6.0")
        val other = Question("vk", QuestionPlace.Tunnel, "Капча")
        val all = listOf(list, other, result)
        assertEquals(listOf(list, result), attentionFor(all, onScreen = emptySet()))
        assertEquals("the list the user looks at needs no notification", listOf(result), attentionFor(all, onScreen = setOf(3)))
        assertEquals(listOf(list), attentionFor(all, onScreen = setOf(5)))
        assertTrue(attentionFor(listOf(other), emptySet()).isEmpty())
    }

    @Test
    fun `what is left of a server of ours goes with its base, and a cut-off create is held to the stops a create is`() {
        // red-green P4 and the review's F11
        val leftover = Reports.box(Reports.report(more = Reports.ours("0a1b2c", 1).filter { it.startsWith("CSQTT_INV|store|") }))
        val name = leftover.entries.single().installation.name
        assertEquals("remove" to "1", plan(RunRequest(Work.RemoveLeftovers, name), leftover).plan!!.let { it.action to it.values["purge"] })
        val kept = "action=create\nid=abc123\niface=sqc0\nsubnet=10.77.0.0/24\nudp=41000\nweb=41002\nslot=2\nweb_bind=\n"
        val cut = CutRun(RunInfo("r1", active = false, result = "", action = "create"), kept)
        assertTrue(refused(RunRequest(Work.Resume, resumeOf = "r1"), Reports.box(Reports.debian10()), cut).contains("не поддерживается"))
    }

    @Test
    fun `a run that takes Docker's root filesystem says what Docker mode changes, as deploy-cli does`() {
        // the review's F8: «Обновить» of a 2.5.3 stock install in Docker moves it into our Docker mode
        val docker = Reports.box(Reports.fixture("v253main-docker-noble"))
        val view = InstanceViews.of(docker, 3, host, emptyList()).single()
        val asked = Confirmations.of(docker, view, Action.UPDATE, seed = 5, vpsHost = host)!!
        assertTrue(asked.will.toString(), asked.will.any { it.startsWith("Соберёт образ sanity-csqtt") })
        // and a server of ours outside Docker says none of it
        val plain = InstanceViews.of(oursOld, 3, host, emptyList()).single()
        assertFalse(Confirmations.of(oursOld, plain, Action.UPDATE, 0, host)!!.will.any { "Docker" in it || "образ" in it })
        // the runs that put a core on the box say where it comes from (2.6.1 item 13); a restart puts none
        assertEquals("Сервер скачает ядро CSQTT 2.6.0 с github.com, а если не сможет — оно уйдёт на сервер отсюда",
            Confirmations.of(oursOld, plain, Action.UPDATE, 0, host)!!.will.last())
        assertTrue(Confirmations.of(oursOld, plain, Action.RESTART, 0, host)!!.will.none { "ядро" in it })
    }

    @Test
    fun `a cut-off move is continued on a box a create is refused on - as deploy-cli's move resume`() {
        // the verify's N1: a 2.5.3 stock install on Debian 10 is moved («Обновить» is held to the core run's stops alone)
        val debian10 = Reports.box(Reports.report(base = "v253main-systemd-noble") { line ->
            if (line.startsWith("CSQTT_PRE|os|")) "CSQTT_PRE|os|id=debian|version=10|like=|name=Debian GNU/Linux 10 (buster)|kernel=4.19.0" else line
        })
        assertTrue(debian10.stops.isNotEmpty() && debian10.coreStops.isEmpty())
        val view = InstanceViews.of(debian10, 3, host, emptyList()).single()
        val move = plan(Confirmations.of(debian10, view, Action.UPDATE, seed = 77, vpsHost = host)!!.request, debian10).plan!!
        val kept = "action=create\n" + move.values.entries.joinToString("") { "${it.key}=${it.value}\n" }
        val cut = CutRun(RunInfo("r1", active = false, result = "", action = "create"), kept)
        val resumed = plan(RunRequest(Work.Resume, resumeOf = "r1"), debian10, cut).plan!!
        assertEquals("1" to "main", resumed.values["resume"] to resumed.values["move_role"])
    }

    @Test
    fun `an update of ours in Docker says only what it does - its image built again, never the host's changes`() {
        // the verify's N2
        val id = "0a1b2c"
        val report = Reports.report(more = listOf(
            "CSQTT_INV|ctr|id=c0ffee|name=sanity-csqtt-$id|image=sanity-csqtt:2.5.9-0123abcd|state=running|pid=4242|restarts=0|exit=0|" +
                "policy=unless-stopped|net=host|labels=net.sanityprotocol.csqtt.instance=sanity-csqtt-$id|flags=--listen 0.0.0.0:41234 --web-port 41236 " +
                "--config-dir /var/lib/sanityprotocol/csqtt/$id --instance sqc-$id --iface sqc0 --instance-slot 2 --host-tuning off|" +
                "mounts=/var/lib/sanityprotocol/csqtt/$id:/var/lib/sanityprotocol/csqtt/$id|runtime=docker",
            "CSQTT_INV|store|dir=/var/lib/sanityprotocol/csqtt/$id|files=csqtt.db,env,manifest.json,docker|lock=held|schema=table:client_groups|" +
                "env_keys=CSQTT_WEB_PASS|public_ip=|domain=",
            "CSQTT_PRE|reach|host=github.com|dns=1|https=ok",
        )) { line ->
            if (line.startsWith("CSQTT_PRE|docker|")) "CSQTT_PRE|docker|bin=/usr/bin/docker|version=29.1.3|flavour=docker|enabled=disabled|active=inactive|rootless=0" else line
        }
        val box = Reports.box(report)
        val view = InstanceViews.of(box, 3, host, emptyList()).single()
        val will = Confirmations.of(box, view, Action.UPDATE, 0, host)!!.will
        assertTrue(will.toString(), will.any { it.startsWith("Соберёт образ sanity-csqtt") })
        assertTrue(will.toString(), will.any { it.startsWith("Сервер скачает файловую систему образа") })
        assertTrue(will.toString(), will.none { "Запустит Docker" in it || "Включит запуск Docker" in it || "Закрепит в /etc/sysctl.d" in it })
    }

    // ── §0 item 26: «Сервер» made plain ──────────────────────────────────────────────────────────────────────────

    /**
     * Change 2 (the operator, 2026-12-09: «display it for 5 seconds or so, and then hide»): what ends well is said once
     * and goes; what has something to read stands — the note the user must read, a server that does not answer from
     * outside, a list that could not be read again — and so does every end that did not go well.
     */
    @Test
    fun `a good end is said once, unless it has something to read`() {
        val ok = RunEnd(RunRequest(Work.Update, ours), ours, "ok")
        assertTrue(ok.saidOnce(heed = false, listed = true))
        assertTrue("the user's own «Отменить»", ok.copy(kind = "failed-cleaned", cause = "cancelled").saidOnce(heed = false, listed = true))
        assertFalse("a note to read («Сертификат … не запрошен»)", ok.saidOnce(heed = true, listed = true))
        assertFalse("«Снаружи не отвечает»", ok.copy(outside = OutsideNote("UDP 41111 не отвечает снаружи")).saidOnce(heed = false, listed = true))
        assertFalse("no list read again", ok.saidOnce(heed = false, listed = false))
        for (kind in listOf("failed-rolled-back", "failed-cleaned", "failed-not-rolled-back", RunEnd.NOT_STARTED, RunEnd.INTERRUPTED, RunEnd.LOST)) {
            assertFalse(kind, ok.copy(kind = kind, cause = "x").saidOnce(heed = false, listed = true))
        }
    }

    /**
     * Change 3: what waits is said where the user is called to it as what went wrong, then the VPS and the step — never
     * the work and its unit («Чтение настроек sanity-csqtt-….service»), which read as work still going on.
     */
    @Test
    fun `a result that waits names what went wrong, the VPS and the step`() {
        val update = RunEnd(RunRequest(Work.Update, ours), ours, "failed-rolled-back", step = "packages", cause = "apt: another process holds the dpkg lock")
        assertEquals("Не удалось обновить сервер" to "Albania · шаг «Установка пакетов»", RunTexts.question(update, "Albania"))
        assertEquals(Tone.Danger, RunTexts.questionTone(update))
        assertEquals("a failure before its first phase is at the start", "Albania · шаг «Запуск на сервере»", RunTexts.question(update.copy(step = ""), "Albania").second)
        val refused = RunEnd(RunRequest(Work.Connect, ours), ours, RunEnd.NOT_STARTED, cause = "SSH: пароль не подошёл")
        assertEquals("Не удалось прочитать настройки сервера" to "Albania", RunTexts.question(refused, "Albania"))
        val cut = RunEnd(RunRequest(Work.Create), "sqc-abc123", RunEnd.INTERRUPTED, step = "stage")
        assertEquals("Установка прервана" to "Albania · шаг «Загрузка сервера на VPS»", RunTexts.question(cut, "Albania"))
        assertEquals(Tone.Warn, RunTexts.questionTone(cut))
        assertEquals("Связь с сервером потеряна" to "Albania", RunTexts.question(RunEnd(RunRequest(Work.Restart, ours), ours, RunEnd.LOST), "Albania"))
        val outside = RunEnd(RunRequest(Work.Restart, ours), ours, "ok", outside = OutsideNote("UDP 41111 не отвечает снаружи"))
        assertEquals("Перезапущен" to "Albania · снаружи не отвечает", RunTexts.question(outside, "Albania"))
        assertEquals(Tone.Warn, RunTexts.questionTone(outside))
        assertEquals("Albania · панель не открылась", RunTexts.question(outside.copy(outside = OutsideNote("x", panel = true)), "Albania").second)
        for ((title, text) in listOf(update, refused, cut, outside).map { RunTexts.question(it, "Albania") }) {
            assertFalse(text, "$title $text".contains("Чтение настроек") || "$title $text".contains(".service"))
        }
    }

    @Test
    fun `a good end is said in a few words, the background notice with the profile to connect`() {
        val made = RunEnd(RunRequest(Work.Create), "sqc-abc123", "ok", tookMs = 72_000, profile = 7, profileName = "Albania 2", profileMade = true, version = "2.6.0")
        assertEquals("сервер установлен", RunTexts.brief(made))
        assertEquals("Профиль «Albania 2» готов: откройте, чтобы подключиться", RunTexts.newsLine(made))
        val update = RunEnd(RunRequest(Work.Update, ours), ours, "ok", tookMs = 72_000, profile = 6, profileName = "Albania", version = "2.6.0")
        assertEquals("сервер обновлён", RunTexts.brief(update))
        assertEquals("CSQTT 2.6.0 · 1 мин 12 с", RunTexts.newsLine(update))
        assertEquals("профиль «Albania» создан", RunTexts.brief(made.copy(request = RunRequest(Work.Connect, ours), profileName = "Albania")))
        assertEquals("отменено, сервер не изменён", RunTexts.brief(update.copy(kind = "failed-cleaned", cause = "cancelled")))
        // said where the user is: on the VPS's own list, a line; elsewhere in the app, its message; in the background, a notice
        assertEquals(ServerNews.Where.Line, ServerNews.where(3, onScreen = setOf(3), inFront = true))
        assertEquals("one of several on the screen", ServerNews.Where.Line, ServerNews.where(3, onScreen = setOf(3, 5), inFront = true))
        assertEquals(ServerNews.Where.Message, ServerNews.where(3, onScreen = setOf(5), inFront = true))
        assertEquals(ServerNews.Where.Message, ServerNews.where(3, onScreen = emptySet(), inFront = true))
        assertEquals(ServerNews.Where.Notice, ServerNews.where(3, onScreen = emptySet(), inFront = false))
    }

    /**
     * Change 1 (the canvas, F-ServerConnecting): a read-back drawn in its server's card — the settings, the profile, and for
     * a run that connects the VPN, waiting while the read-back goes on, at work once asked, done once the tunnel is on.
     */
    @Test
    fun `a read-back in its card says the settings, the profile and the VPN`() {
        assertEquals(
            listOf("Читаем настройки с сервера" to RowState.Active, "Профиль на телефоне" to RowState.Pending, "Включаем VPN" to RowState.Pending),
            RunTexts.connectRows(null, connects = true).map { it.title to it.state },
        )
        val made = RecordWritten(7, "Albania", made = true)
        assertEquals(
            listOf("Читаем настройки с сервера" to RowState.Done, "Профиль «Albania» создан" to RowState.Done, "Включаем VPN" to RowState.Active),
            RunTexts.connectRows(made, connects = true, vpn = RowState.Active).map { it.title to it.state },
        )
        // «Обновить с сервера» reads and writes, and starts nothing
        assertEquals(
            listOf("Читаем настройки с сервера", "Профиль «Albania» обновлён"),
            RunTexts.connectRows(made.copy(made = false), connects = false).map { it.title },
        )
        // the background notice's title is the result itself (the canvas, F-Notifications)
        val created = RunEnd(RunRequest(Work.Create), "sqc-abc123", "ok", profileName = "Сервер 2", profileMade = true)
        // the VPS is the header's (card p3-notices-look): named once, not in the title
        assertEquals("Сервер установлен", RunTexts.newsTitle(created))
        assertEquals("Профиль «Albania» создан", RunTexts.newsTitle(created.copy(request = RunRequest(Work.Connect, ours), profileName = "Albania")))
    }

    /** Change 3 and Q5: what waits on «Сервер», «!» with it; the seen mark is kept with the result. */
    @Test
    fun `what waits is a result that did not go well, a changed key and a list no action was chosen from`() {
        val box = oursNow
        assertTrue(VpsState.Ended(RunEnd(RunRequest(Work.Update, ours), ours, "failed-cleaned", cause = "x"), box, 5).waits)
        assertTrue(VpsState.KeyChanged(host, 22, "a", "b").waits)
        assertTrue(VpsState.Checked(box, 5).waits)
        assertFalse("a list whose result was put away, or a good end's", VpsState.Checked(box, 5, asked = false).waits)
        for (state in listOf(VpsState.Unchecked, VpsState.KeyRefused, VpsState.Running(RunProgress(RunRequest(Work.Update, ours), ours, 0)))) {
            assertFalse(state.toString(), state.waits)
        }
        val seen = RunRecord(RunRequest(Work.Update, ours), ours, 5, runId = "r1", seen = true)
        assertEquals(seen, RunRecord.decode(seen.encode()))
        assertFalse("a record kept before the mark reads as not seen", RunRecord.decode(org.json.JSONObject(seen.encode()).apply { remove("seen") }.toString())!!.seen)
    }
}

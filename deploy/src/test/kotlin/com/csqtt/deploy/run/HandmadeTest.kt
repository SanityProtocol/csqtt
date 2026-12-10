// SPDX-FileCopyrightText: 2026 SanityProtocol
// SPDX-License-Identifier: PolyForm-Noncommercial-1.0.0
package com.csqtt.deploy.run

import com.csqtt.deploy.bundle.Bundle
import com.csqtt.deploy.inspect.Classifier
import com.csqtt.deploy.inspect.InstanceId
import com.csqtt.deploy.inspect.Installation
import com.csqtt.deploy.inspect.Inventory
import com.csqtt.deploy.plan.Action
import com.csqtt.deploy.plan.Manager
import com.csqtt.deploy.plan.Proposer
import com.csqtt.deploy.plan.Version
import com.csqtt.deploy.wire.LineCodec
import com.csqtt.deploy.wire.Report
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.concurrent.TimeUnit

/**
 * A CSQTT server the app did not create, put in its folders by hand (P3 plan §0 item 26b; the operator, 2026-12-10: «Tidy it in
 * place», «Say why, offer nothing risky»): one id rule for the engine and the script, the id an installation is named by, the
 * list's notes, and «Починить» bringing it into the app's form.
 */
class HandmadeTest {
    private val script = Bundle.bytes("run.sh").toString(Charsets.UTF_8)

    private companion object {
        const val NOTE = "Сервер в папках приложения, с которым оно не работает: его имя или папки не такие, как у серверов приложения"
    }

    private fun function(name: String): String {
        val at = script.indexOf("\n$name() {") + 1
        return script.substring(at, script.indexOf("\n}\n", at) + 3)
    }

    private fun sh(body: String): List<String> {
        val f = Files.createTempFile("handmade", ".sh").toFile()
        try {
            f.writeText(body)
            val proc = ProcessBuilder("sh", f.path).redirectErrorStream(true).start()
            assertTrue(proc.waitFor(30, TimeUnit.SECONDS))
            return proc.inputStream.bufferedReader().readText().lines().filter { it.isNotEmpty() }
        } finally {
            f.delete()
        }
    }

    private fun inventory(vararg lines: String): Inventory =
        Inventory.from((LineCodec.parse(lines.joinToString("\n") + "\nCSQTT_END|${lines.size}\n") as Report.Complete).lines)

    private fun unit(name: String, id: String = name, flags: String = "--config-dir /var/lib/sanityprotocol/csqtt/$id --instance sqc-$id") =
        "CSQTT_INV|unit|id=sanity-csqtt-$name.service|load=loaded|active=active|sub=running|result=success|status=0|restarts=0|pid=0|" +
            "file_state=enabled|fragment=/etc/systemd/system/sanity-csqtt-$name.service|exec=/opt/sanityprotocol/csqtt/$id/current/csqtt-server|" +
            "exec_ok=1|flags=--listen 0.0.0.0:41234 --web-port 41236 $flags --iface sqc1 --instance-slot 3|pre=|pre_status=|env="

    private fun store(id: String, files: String = "csqtt.db,env") =
        "CSQTT_INV|store|dir=/var/lib/sanityprotocol/csqtt/$id|files=$files|lock=none|schema=table:client_groups|env_keys=CSQTT_WEB_PASS|public_ip=|domain="

    private fun container(id: String) =
        "CSQTT_INV|ctr|id=c0ffee|name=sanity-csqtt-$id|image=sanity-csqtt:2.6.0-0123abcd|state=running|pid=4242|restarts=0|exit=0|" +
            "policy=unless-stopped|net=host|labels=|flags=--listen 0.0.0.0:41234 --web-port 41236 --config-dir /var/lib/sanityprotocol/csqtt/$id " +
            "--instance sqc-$id --iface sqc0 --instance-slot 2|mounts=/var/lib/sanityprotocol/csqtt/$id:/var/lib/sanityprotocol/csqtt/$id|runtime=docker"

    private fun exe(id: String, sha: String, label: String = "v2.6.0", startup: String = "2.6.0") =
        "CSQTT_INV|exe|sha=$sha|path=/opt/sanityprotocol/csqtt/$id/current/csqtt-server|size=1|label=$label|caption=1|startup=$startup|swg=1|mrtt=0"

    private fun one(inv: Inventory): Installation = Classifier.classify(inv).installations.single()

    @Test
    fun theEngineAndTheScriptShareOneIdRule() {
        val good = listOf("vkcard", "840cf0", "a-1", "0", "a", "abcdefghijk", "x-csqtt-y", "sqc", "lea", "deploy")
        val bad = listOf("Vk", "x_y", "xcsqtt", "csqtt", "a-sqc-b", "sqc-a", "le", "deploy-1", "deploy-", "abcdefghijkl", "-a", "", "a.b", "a/b",
            "a b", "ünï")
        for (id in good) assertTrue(id, InstanceId.valid(id))
        for (id in bad) assertFalse(id, InstanceId.valid(id))
        // run.sh's inst_id_ok, given the same samples (the rule exists twice: the engine plans what the script must accept)
        val samples = good + bad
        val said = sh(function("inst_id_ok") + samples.joinToString("") { "if inst_id_ok '$it'; then echo 'ok|$it'; else echo 'no|$it'; fi\n" })
        assertEquals(samples.map { (if (InstanceId.valid(it)) "ok|" else "no|") + it }, said)
        // every run that takes an existing instance checks it so; a create still makes 6 hex alone
        for (f in listOf("action_update", "inst_paths", "cmd_journal", "cmd_readback")) assertTrue(f, "inst_id_ok \"\$" in function(f))
        assertTrue("[0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f])" in function("action_create"))
        // the tags are the whole id upper-cased, as the server's own (rust-server swgpanel.rs): SQC-VKCARD_, never SQC-vkCArD_
        for (f in listOf("inst_sweep", "inst_open_sh")) {
            assertTrue(f, "tr 'a-z' 'A-Z'" in function(f))
            val tag = sh(function(f).lines()[1].trim().replace("\"\$1\"", "vkcard") + "\necho \"\$is_tag\$io_tag\"\n")
            assertEquals(f, listOf(if (f == "inst_sweep") "SQC-VKCARD_" else "SQC-VKCARD_OPEN"), tag)
        }
    }

    @Test
    fun anInstallationIsNamedByItsUnitAContainerOfTheAppsOrAKeptStore() {
        // a unit: its name, hex or not
        assertEquals("vkcard", InstanceId.of(one(inventory(unit("vkcard"), store("vkcard")))))
        assertEquals("840cf0", UpdateRun.idOf(one(inventory(unit("840cf0"), store("840cf0")))))
        assertEquals("vkcard", Maintenance.idOf(one(inventory(unit("vkcard"), store("vkcard")))))
        // a name no run takes: none, and the list says so with nothing offered (D2)
        for (name in listOf("vk_card", "Vkcard", "xcsqtt", "a-sqc-b", "abcdefghijkl")) {
            val inv = inventory(unit(name))
            val install = one(inv)
            assertNull(name, InstanceId.of(install))
            assertNull(name, UpdateRun.idOf(install))
            assertTrue(name, runCatching { Maintenance.idOf(install) }.exceptionOrNull() is IllegalArgumentException)
            val entry = Manager.entries(Classifier.classify(inv), Version(2, 6, 0), inv).single()
            assertEquals(name, emptyList<Action>(), entry.offers.map { it.action })
            assertEquals(NOTE, entry.note)
        }
        // names that disagree — its binary, its store or its name not its own folders' — are none either, said alike
        for ((why, line) in listOf(
            "its store elsewhere" to unit("vkcard", flags = "--config-dir /srv/vkcard --instance sqc-vkcard"),
            "another name" to unit("vkcard", flags = "--config-dir /var/lib/sanityprotocol/csqtt/vkcard --instance sqc-other"),
            "no name" to unit("vkcard", flags = "--config-dir /var/lib/sanityprotocol/csqtt/vkcard"),
            "a binary elsewhere" to unit("vkcard").replace("exec=/opt/sanityprotocol/csqtt/vkcard/current/csqtt-server", "exec=/usr/local/bin/csqtt-server"),
        )) {
            val inv = inventory(line, store("vkcard"))
            val c = Classifier.classify(inv)
            for (install in c.installations) assertNull(why, InstanceId.of(install, c.installations))
            for (entry in Manager.entries(c, Version(2, 6, 0), inv)) {
                assertEquals(why, emptyList<Action>(), entry.offers.map { it.action })
                assertEquals(why, NOTE, entry.note)
            }
        }
        // a container: only with the app's own docker file in its store; one someone ran by hand is never taken over
        assertEquals("vkcard", UpdateRun.idOf(one(inventory(container("vkcard"), store("vkcard", "csqtt.db,env,docker")))))
        val handRun = one(inventory(container("vkcard"), store("vkcard")))
        assertNull(InstanceId.of(handRun))
        assertNull(UpdateRun.idOf(handRun))
        // a store dir: only when nothing runs it, a kept store; never the root of a running unit of another name
        val kept = one(inventory(store("vkcard", "csqtt.db,env,unit.saved")))
        assertEquals("vkcard", Maintenance.idOf(kept))
        assertNull("a kept store is no update's", UpdateRun.idOf(kept))
        val under = one(inventory(unit("vk_card", "vkcard"), store("vkcard")))
        assertEquals("/var/lib/sanityprotocol/csqtt/vkcard", under.stores.single().dir)
        assertNull(InstanceId.of(under))
        val running = one(inventory(store("vkcard"), "CSQTT_INV|proc|pid=41|exe=/opt/sanityprotocol/csqtt/vkcard/current/csqtt-server|" +
            "deleted=0|comm=csqtt-server|unit=|ctr=|tun=sqc1|sha=ab|flags=--config-dir /var/lib/sanityprotocol/csqtt/vkcard|up=93"))
        assertTrue(running.procs.isNotEmpty())
        assertNull(InstanceId.of(running))
        // the app's own names beside its instances are no instance
        assertNull(InstanceId.of(one(inventory(store("le")))))
    }

    @Test
    fun aServerPutInTheAppsFoldersByHandIsOfferedToBeTidiedInPlace() {
        val sha = "5a".repeat(32)
        val inv = inventory(unit("vkcard"), store("vkcard"), exe("vkcard", sha))
        val c = Classifier.classify(inv)
        val entry = Manager.entries(c, Version(2, 6, 0), inv).single()
        assertEquals(listOf(Action.REBUILD_MANIFEST, Action.REMOVE), entry.offers.map { it.action })
        assertEquals("Сервер создан не этим приложением: «Починить» приведёт его к виду приложения", entry.note)
        // an instance the app made keeps today's note
        val hex = inventory(unit("840cf0"), store("840cf0"), exe("840cf0", sha))
        assertEquals("Манифест экземпляра потерян: «Починить» соберёт его заново",
            Manager.entries(Classifier.classify(hex), Version(2, 6, 0), hex).single().note)
        // its «Будет» says what changes and that the server is not restarted; the removal says what stays open (D4)
        val will = Proposer.offerPlan(entry, entry.offers.first(), c, inv, Version(2, 6, 0)).will
        assertTrue(will.joinToString(), will.any { it.startsWith("Если сервер ставили не через приложение: папка current станет выпуском приложения") &&
            it.endsWith("сервер не перезапускается") })
        val opened = "Порты, открытые для него в общей зоне firewalld или правилами ufw с другим комментарием, "
        assertEquals(opened + "при удалении останутся открытыми", will.last())
        assertEquals(opened + "останутся открытыми", Proposer.offerPlan(entry, entry.offers.last(), c, inv, Version(2, 6, 0)).will.last())
        // the run: by the id, the release named for the build the check hashed, that binary re-checked first (D3)
        val plan = Maintenance.rebuildManifest(entry.installation, inv).planText()
        for (line in listOf("action=rebuild-manifest", "id=vkcard", "release=2.6.0-5a5a5a5a",
            "expect_bin=/opt/sanityprotocol/csqtt/vkcard/current/csqtt-server", "expect_sha=$sha")) assertTrue(line, "\n$line\n" in "\n$plan")
        assertEquals(setOf("id", "release"), Regex("\\$\\(plan ([a-z_]+)\\)").findAll(function("action_rebuild_manifest")).map { it.groupValues[1] }.toSet())
        // a build whose version the check could not tell, or a binary it did not hash: no release, and the run refuses to name one
        val unknown = inventory(unit("vkcard"), store("vkcard"), exe("vkcard", sha, label = "", startup = ""))
        assertFalse("release=" in Maintenance.rebuildManifest(one(unknown), unknown).planText())
        val unhashed = inventory(unit("vkcard"), store("vkcard"))
        Maintenance.rebuildManifest(one(unhashed), unhashed).planText().let { assertFalse(it, "release=" in it || "expect_sha=" in it) }
    }

    @Test
    fun theReleaseIsNamedForTheBinaryOnDiskNotABuildRunningSinceBefore() {
        // the card's review F5: a build swapped into current with no restart since — the release holds the disk's build, and a
        // removal records its version (M-150)
        val disk = "5a".repeat(32)
        val running = "6b".repeat(32)
        val inv = inventory(unit("vkcard"), store("vkcard"), exe("vkcard", disk),
            "CSQTT_INV|bin|path=/opt/sanityprotocol/csqtt/vkcard/current/csqtt-server|sha=$disk",
            "CSQTT_INV|exe|sha=$running|path=/opt/sanityprotocol/csqtt/vkcard/current/csqtt-server (deleted)|size=1|label=v2.6.1|caption=1|" +
                "startup=2.6.1|swg=1|mrtt=0",
            "CSQTT_INV|proc|pid=41|exe=/opt/sanityprotocol/csqtt/vkcard/current/csqtt-server|deleted=1|comm=csqtt-server|" +
                "unit=sanity-csqtt-vkcard.service|ctr=|tun=sqc1|sha=$running|flags=--config-dir /var/lib/sanityprotocol/csqtt/vkcard|up=93")
        val install = one(inv)
        assertEquals("2.6.1", install.build?.version)
        val plan = Maintenance.rebuildManifest(install, inv).planText()
        assertTrue(plan, "\nrelease=2.6.0-5a5a5a5a\n" in "\n$plan" && "\nexpect_sha=$disk\n" in "\n$plan")
    }

    @Test
    fun aKeptStoreWhoseRootAServerOfAnotherNameRunsFromIsOfferedNothing() {
        // the card's review F7: a unit of another name started from /opt/sanityprotocol/csqtt/vkcard, its store elsewhere — the
        // store dir of the same id is no leftover to remove (its removal would take that server's root)
        val inv = inventory(store("vkcard"), "CSQTT_INV|unit|id=vk-test.service|load=loaded|active=active|sub=running|result=success|" +
            "status=0|restarts=0|pid=0|file_state=enabled|fragment=/etc/systemd/system/vk-test.service|" +
            "exec=/opt/sanityprotocol/csqtt/vkcard/current/csqtt-server|exec_ok=1|flags=--listen 0.0.0.0:41234 --config-dir /srv/vkcard|pre=|pre_status=|env=")
        val c = Classifier.classify(inv)
        val kept = c.installations.single { it.units.isEmpty() }
        assertEquals("vkcard", InstanceId.of(kept))
        assertNull(InstanceId.of(kept, c.installations))
        for (entry in Manager.entries(c, Version(2, 6, 0), inv)) {
            assertEquals(entry.installation.name, emptyList<Action>(), entry.offers.map { it.action })
            assertEquals(entry.installation.name, NOTE, entry.note)
        }
    }

    @Test
    fun aRealBoxWithServersMadeOverByHandIsOfferedTheTidyNamedForItsBuild() {
        // the zoo's handmade group (cell-repair.sh, 2026-12-10 17:36 UTC): two instances of ours made over by hand as alb-onyx's
        // vkcard is (plant-handmade.sh), inspected; vkmis's unit names another --config-dir (its run refuses: the zoo's hm-mismatch)
        val lines = checkNotNull(Classifier::class.java.getResource("fixtures/ours-byhand-noble.report")).readText()
        val inv = Inventory.from((LineCodec.parse(lines) as Report.Complete).lines)
        val c = Classifier.classify(inv)
        val entries = Manager.entries(c, Version(2, 6, 0), inv)
        val vkcardEntry = entries.single { it.installation.name == "sanity-csqtt-vkcard.service" }
        assertEquals(listOf(Action.REBUILD_MANIFEST, Action.REMOVE), vkcardEntry.offers.map { it.action })
        assertEquals("Сервер создан не этим приложением: «Починить» приведёт его к виду приложения", vkcardEntry.note)
        // vkmis: its unit, and the store its id names that the check makes a leftover of its own, are offered nothing — the
        // leftover's removal by the id would have stopped the server running from /srv/vkmis
        val vkmis = entries.filter { e -> e.installation.name == "sanity-csqtt-vkmis.service" || e.installation.stores.any { it.dir.endsWith("/vkmis") } }
        assertEquals(vkmis.map { it.installation.name }.toString(), 2, vkmis.size)
        for (entry in vkmis) {
            assertEquals(entry.installation.name, emptyList<Action>(), entry.offers.map { it.action })
            assertEquals(entry.installation.name, NOTE, entry.note)
        }
        val vkcard = c.installations.single { it.name == "sanity-csqtt-vkcard.service" }
        val plan = Maintenance.rebuildManifest(vkcard, inv).planText()
        assertTrue(plan, "\nrelease=2.6.0-94e92f77\n" in "\n$plan" && "\nexpect_sha=94e92f77" in "\n$plan")
    }

    /** The rebuild's run on a box laid out under [root] (its paths moved there), with [plan]'s values: its lines. */
    private fun rebuild(root: File, release: String, extra: String = ""): List<String> {
        val body = (function("action_rebuild_manifest") + function("rbm_undo") + function("mf_write"))
            .replace("/etc/systemd/system/", "${root.path}/etc/")
        return sh("""
            RUN_ID=r1
            inst_paths() { in_root=${root.path}/opt/${'$'}1 in_state=${root.path}/var/${'$'}1 in_unit=sanity-csqtt-${'$'}1.service; }
            plan() { case ${'$'}1 in id) echo vkcard ;; release) echo '$release' ;; esac; }
            run_phase() { :; }
            run_result() { echo "RESULT|${'$'}1|${'$'}2|${'$'}3"; exit 0; }
            systemctl() { echo "systemctl ${'$'}*"; }
            inst_found_host() { echo "ufw rule=41234/udp"; }
        """.trimIndent() + "\n" + body + extra + "\naction_rebuild_manifest\n")
    }

    private fun handmade(): File {
        val root = Files.createTempDirectory("handmade").toFile()
        File(root, "opt/vkcard/current").mkdirs()
        File(root, "opt/vkcard/current/csqtt-server").writeText("bin")
        File(root, "opt/vkcard/current/csqtt-server.prev-0a1b2c3d").writeText("old")
        File(root, "var/vkcard").mkdirs()
        File(root, "etc").mkdirs()
        File(root, "etc/sanity-csqtt-vkcard.service").writeText(
            "[Unit]\nDescription=vkcard\n\n[Service]\nEnvironmentFile=${root.path}/var/vkcard/env\n" +
                "ExecStart=${root.path}/opt/vkcard/current/csqtt-server --listen 0.0.0.0:41234 --web-port 41236 --config-dir ${root.path}/var/vkcard " +
                "--instance sqc-vkcard --iface sqc1 --tun-addr 10.78.0.1/24\nRestart=always\n\n[Install]\nWantedBy=multi-user.target\n")
        return root
    }

    @Test
    fun repairBringsAHandmadeServerIntoTheAppsFormInPlaceAndPutsItBackOnAFailure() {
        val root = handmade()
        try {
            val unit = File(root, "etc/sanity-csqtt-vkcard.service")
            val before = unit.readText()
            // a unit not in the form the later runs read its flags in, or with names that disagree: refused, nothing changed
            val form = "RESULT|failed-cleaned|the unit of sqc-vkcard does not start it as the app's do: "
            val names = "RESULT|failed-cleaned|the unit of sqc-vkcard does not run it from its own folders: "
            for ((text, said) in listOf(
                before.replace(" --tun-addr", " \\\n  --tun-addr") to form + "its ExecStart= goes on over more lines",
                before.replace("ExecStart=", "ExecStart=-") to form + "its ExecStart= has a prefix",
                before.replace("--iface sqc1", "--iface \"sqc1\"") to form + "its ExecStart= quotes",
                before.replace("--tun-addr 10.78", "--tun-addr=10.78") to form + "its ExecStart= has a --flag=value",
                before.replace(" --listen 0.0.0.0:41234", "") to form + "its ExecStart= names no --listen",
                before.replace(" --web-port 41236", "") to form + "its ExecStart= names no --web-port",
                before.replace(" --iface sqc1", "") to form + "its ExecStart= names no --iface",
                before.replace("--iface sqc1", "--iface sqc1 --web-pass x") to form + "its ExecStart= sets the panel's login",
                before.replace("--config-dir ${root.path}/var/vkcard", "--config-dir /srv/vkcard") to names + "its --config-dir is not ${root.path}/var/vkcard",
                before.replace("sqc-vkcard", "sqc-vkcard2") to names + "its --instance is not sqc-vkcard",
                before.replace("ExecStart=${root.path}/opt/vkcard/current/", "ExecStart=/usr/local/bin/") to
                    names + "its binary is not ${root.path}/opt/vkcard/current/csqtt-server",
            )) {
                unit.writeText(text)
                assertEquals(said + "|check again", rebuild(root, "2.6.0-5a5a5a5a").last())
                assertEquals(text, unit.readText())
                assertFalse(Files.isSymbolicLink(File(root, "opt/vkcard/current").toPath()))
            }
            unit.writeText(before)
            // a binary in current that is a link: refused (a relative one out of current would dangle in the release)
            val bin = File(root, "opt/vkcard/current/csqtt-server")
            bin.delete()
            Files.createSymbolicLink(bin.toPath(), File("csqtt-server.prev-0a1b2c3d").toPath())
            assertEquals(form + "its binary in current is a link|check again", rebuild(root, "2.6.0-5a5a5a5a").last())
            assertTrue(Files.isSymbolicLink(bin.toPath()) && !Files.isSymbolicLink(File(root, "opt/vkcard/current").toPath()))
            bin.delete()
            bin.writeText("bin")
            val joined = unit.readText()
            // a release the check could not name: refused, nothing changed
            assertEquals("RESULT|failed-cleaned|the build of sqc-vkcard is not known|check again", rebuild(root, "").last())
            assertEquals("RESULT|failed-cleaned|the build of sqc-vkcard is not known|check again", rebuild(root, "../x").last())
            assertTrue(File(root, "opt/vkcard/current").let { it.isDirectory && !Files.isSymbolicLink(it.toPath()) })
            // the manifest cannot be written: the unit and current put back as they were
            val failed = rebuild(root, "2.6.0-5a5a5a5a", "mf_write() { return 1; }")
            assertEquals("RESULT|failed-cleaned|cannot write ${root.path}/var/vkcard/manifest.json|check the box's disk", failed.last())
            assertEquals(joined, unit.readText())
            assertTrue(File(root, "opt/vkcard/current/csqtt-server.prev-0a1b2c3d").exists())
            assertFalse(Files.isSymbolicLink(File(root, "opt/vkcard/current").toPath()))
            assertFalse(File(root, "opt/vkcard/releases").exists())
            assertFalse(File(root, "var/vkcard/unit.rebuild").exists())
            // tidied: current the release (its other files in it, never nested in a release folder already there), the update line
            // after ExecStart, no restart
            File(root, "opt/vkcard/releases/2.6.0-5a5a5a5a").mkdirs()
            val ok = rebuild(root, "2.6.0-5a5a5a5a")
            assertEquals("RESULT|ok||the manifest of sqc-vkcard is rebuilt: ufw x1; its folder current is the release 2.6.0-5a5a5a5a; " +
                "its unit has the update line", ok.last())
            assertEquals(listOf("systemctl daemon-reload"), ok.filter { it.startsWith("systemctl") })
            val current = File(root, "opt/vkcard/current").toPath()
            assertTrue(Files.isSymbolicLink(current))
            assertEquals("${root.path}/opt/vkcard/releases/2.6.0-5a5a5a5a", Files.readSymbolicLink(current).toString())
            assertEquals("old", File(root, "opt/vkcard/releases/2.6.0-5a5a5a5a/csqtt-server.prev-0a1b2c3d").readText())
            assertEquals("bin", File(root, "opt/vkcard/releases/2.6.0-5a5a5a5a/csqtt-server").readText())
            val line = "ExecStartPost=-/bin/sh -c '[ -e /run/sanity-csqtt-vkcard.updating ] || exec rm -f ${root.path}/var/vkcard/update.pending'"
            assertEquals(joined.replace("--tun-addr 10.78.0.1/24\n", "--tun-addr 10.78.0.1/24\n$line\n"), unit.readText())
            val manifest = File(root, "var/vkcard/manifest.json").readText()
            assertTrue(manifest, "\"id\":\"vkcard\"" in manifest && "{\"kind\":\"dir\",\"path\":\"${root.path}/opt/vkcard\"}" in manifest &&
                "{\"kind\":\"ufw\",\"rule\":\"41234/udp\"}" in manifest)
            // an app-made instance, or one tidied already: only the manifest
            File(root, "var/vkcard/manifest.json").delete()
            assertEquals("RESULT|ok||the manifest of sqc-vkcard is rebuilt: ufw x1", rebuild(root, "").last())
            // a box that went down between the move and the link: the link alone
            File(root, "var/vkcard/manifest.json").delete()
            Files.delete(current)
            assertEquals("RESULT|ok||the manifest of sqc-vkcard is rebuilt: ufw x1; its folder current is the release 2.6.0-5a5a5a5a",
                rebuild(root, "2.6.0-5a5a5a5a").last())
            assertTrue(Files.isSymbolicLink(current))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun theReadBackTakesTheServersOwnPanelLoginAndSaysAPanelWithNoPasswordOfItsOwn() {
        val text = listOf("public_ip|203.0.113.7", "udp_port|41234", "web_port|41236", "web_bind|", "web_user|", "web_pass|WebPass",
            "secret_path|s", "main_password|MainPass").joinToString("") { "CSQTT_RB|$it\n" } + "CSQTT_END|8\n"
        assertEquals("admin", ReadBack.parse(text, "h").webUser)
        assertEquals("panel", ReadBack.parse(text.replace("web_user|\n", "web_user|panel\n"), "h").webUser)
        // CSQTT_WEB_PASS unset: the server makes a new panel password at every start, which no read-back knows (D4); the app
        // says it by this reason (RunCauses.readBack)
        try {
            ReadBack.parse(text.replace("web_pass|WebPass\n", "web_pass|\n"), "h")
            fail("parsed")
        } catch (e: ReadBackFailed) {
            assertEquals("the read-back has no web_pass", e.reason)
        }
    }
}

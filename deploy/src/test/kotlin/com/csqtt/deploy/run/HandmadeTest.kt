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
        const val NOTE = "Сервер в папках приложения, приложение с ним не работает: он сделан не так, как делает приложение, или его папками пользуется другой сервер"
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
        // «Починить» alone until it is tidied (the fix redesign R2): its removal would keep flags a restore reads in that form
        val entry = Manager.entries(c, Version(2, 6, 0), inv).single()
        assertEquals(listOf(Action.REBUILD_MANIFEST), entry.offers.map { it.action })
        assertEquals("Сервер создан не этим приложением: «Починить» приведёт его к виду приложения", entry.note)
        // an instance the app made keeps today's note and its removal
        val hex = inventory(unit("840cf0"), store("840cf0"), exe("840cf0", sha))
        val hexEntry = Manager.entries(Classifier.classify(hex), Version(2, 6, 0), hex).single()
        assertEquals(listOf(Action.REBUILD_MANIFEST, Action.REMOVE), hexEntry.offers.map { it.action })
        assertEquals("Манифест экземпляра потерян: «Починить» соберёт его заново", hexEntry.note)
        // its «Будет» says what changes and that the server is not restarted; the removal says what stays open (D4)
        val will = Proposer.offerPlan(entry, entry.offers.first(), c, inv, Version(2, 6, 0)).will
        assertEquals(will.joinToString(), 2, will.size)
        assertEquals("sanity-csqtt-vkcard.service: папка current станет выпуском приложения (её файлы останутся в нём), в службу " +
            "добавится строка обновления, манифест будет записан по тому, что есть на сервере; сервер не перезапускается, клиенты не затрагиваются",
            will.first())
        // one the app made: its manifest rebuilt, and the same steps said as a condition (the card's verify 2, W5)
        val hexWill = Proposer.offerPlan(hexEntry, hexEntry.offers.first(), Classifier.classify(hex), hex, Version(2, 6, 0)).will
        assertTrue(hexWill.joinToString(), hexWill[0].endsWith(": его манифест будет собран заново по тому, что есть на сервере; сервер и клиенты не затрагиваются") &&
            hexWill[1].startsWith("Если сервер ставили не через приложение: папка current станет выпуском приложения"))
        val opened = "Порты, открытые для него в общей зоне firewalld, правилами ufw с другим комментарием или правилами iptables и nftables, добавленными вручную, "
        assertEquals(opened + "при удалении останутся открытыми", will.last())
        assertEquals(opened + "останутся открытыми",
            Proposer.offerPlan(hexEntry, hexEntry.offers.last(), Classifier.classify(hex), hex, Version(2, 6, 0)).will.last())
        // once tidied (its manifest written) it has every action, and its removal still says what stays open (the review's R6)
        val tidied = inventory(unit("vkcard"), store("vkcard", "csqtt.db,env,manifest.json"), exe("vkcard", sha))
        val tidiedEntry = Manager.entries(Classifier.classify(tidied), Version(2, 6, 0), tidied).single()
        assertTrue(tidiedEntry.offers.map { it.action }.toString(), Action.REMOVE in tidiedEntry.offers.map { it.action })
        for (action in listOf(Action.REMOVE, Action.REMOVE_WITH_STORE)) {
            assertEquals(action.name, opened + "останутся открытыми", Proposer.offerPlan(tidiedEntry, tidiedEntry.offers.first { it.action == action },
                Classifier.classify(tidied), tidied, Version(2, 6, 0)).will.last())
        }
        // (one the app made says it for «Удалить» only while its manifest is lost, as before the card)
        val hexWhole = inventory(unit("840cf0"), store("840cf0", "csqtt.db,env,manifest.json"), exe("840cf0", sha))
        val hexWholeEntry = Manager.entries(Classifier.classify(hexWhole), Version(2, 6, 0), hexWhole).single()
        assertEquals(listOf("sanity-csqtt-840cf0.service будет удалён вместе с клиентами и настройками"), Proposer.offerPlan(hexWholeEntry,
            hexWholeEntry.offers.first { it.action == Action.REMOVE_WITH_STORE }, Classifier.classify(hexWhole), hexWhole, Version(2, 6, 0)).will)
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
        assertEquals(listOf(Action.REBUILD_MANIFEST), vkcardEntry.offers.map { it.action })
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
    private fun rebuild(root: File, release: String, extra: String = "", id: String = "vkcard"): List<String> {
        val body = (flags + "\n" + mainKey + "\n" + function("inst_store_read") + function("inst_env_main_out") + function("inst_form_why") +
            function("action_rebuild_manifest") + function("rbm_undo") + function("mf_write"))
            .replace("/etc/systemd/system", "${root.path}/etc").replace("/run/systemd/system", "${root.path}/run")
        return sh("""
            RUN_ID=r1
            inst_paths() { in_root=${root.path}/opt/${'$'}1 in_state=${root.path}/var/${'$'}1 in_unit=sanity-csqtt-${'$'}1.service; }
            plan() { case ${'$'}1 in id) echo $id ;; release) echo '$release' ;; esac; }
            run_phase() { :; }
            run_result() { echo "RESULT|${'$'}1|${'$'}2|${'$'}3"; exit 0; }
            systemctl() { if [ "${'$'}1 ${'$'}2" = "show -p" ]; then cat ${root.path}/dropins 2>/dev/null; else echo "systemctl ${'$'}*"; fi; }
            inst_found_host() { echo "ufw rule=41234/udp"; }
        """.trimIndent() + "\n" + body + extra + "\naction_rebuild_manifest\n")
    }

    private val flags = script.lines().single { it.startsWith("INST_FLAGS=") }

    private val mainKey = script.lines().single { it.startsWith("INST_MAIN_KEY=") }

    /** A server binary whose `--read-store` of a COPY of [state]'s store prints [line], as rust-server's does; anything else fails. */
    private fun reader(bin: File, state: File, line: String) {
        bin.writeText("#!/bin/sh\n[ \"\$1\" = --read-store ] && [ \"\$2\" != '${state.path}' ] && [ -f \"\$2/csqtt.db\" ] || exit 1\n" +
            "printf '%s\\n' '$line'\n")
        bin.setExecutable(true)
    }

    private fun handmade(): File {
        val root = Files.createTempDirectory("handmade").toFile()
        File(root, "opt/vkcard/current").mkdirs()
        File(root, "opt/vkcard/current/csqtt-server").writeText("bin")
        File(root, "opt/vkcard/current/csqtt-server.prev-0a1b2c3d").writeText("old")
        File(root, "var/vkcard").mkdirs()
        File(root, "var/vkcard/env").writeText("CSQTT_WEB_PASS=x\n")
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
            // a unit in any other form than the app's own (the fix redesign R1: the allowed form): refused with the first thing
            // that differs, nothing changed
            val form = "RESULT|failed-cleaned|the unit of sqc-vkcard does not start it as the app's do: "
            val state = "${root.path}/var/vkcard"
            for ((text, why) in listOf(
                before.replace(" --tun-addr", " \\\n  --tun-addr") to "its ExecStart= has \\, which the app's units do not carry",
                before.replace("ExecStart=", "ExecStart=-") to "its binary is not ${root.path}/opt/vkcard/current/csqtt-server",
                before.replace("ExecStart=${root.path}/opt/vkcard/current/", "ExecStart=/usr/local/bin/") to
                    "its binary is not ${root.path}/opt/vkcard/current/csqtt-server",
                before.replace("--iface sqc1", "--iface \"sqc1\"") to "its ExecStart= gives --iface no plain value",
                before.replace("--tun-addr 10.78", "--tun-addr=10.78") to "its ExecStart= writes --tun-addr=… where the app's write it and its value apart",
                before.replace("--listen 0.0.0.0", "--listen  0.0.0.0") to "its ExecStart= is not one space between its words",
                before.replace("--web-port 41236", "--web-port\t41236") to "its ExecStart= is not one space between its words",
                before.replace("--web-port 41236", "--web-port \${CSQTT_WEB_PORT}") to "its ExecStart= gives --web-port no plain value",
                before.replace("--iface sqc1", "--iface sqc1 --iface sqc2") to "its ExecStart= gives --iface twice",
                before.replace("--iface sqc1", "--iface sqc1 --password=Secret1") to "its ExecStart= writes --password=… where the app's write it and its value apart",
                before.replace(" --listen 0.0.0.0:41234", "") to "its ExecStart= names no --listen",
                before.replace(" --web-port 41236", "") to "its ExecStart= names no --web-port",
                before.replace(" --iface sqc1", "") to "its ExecStart= names no --iface",
                before.replace("--iface sqc1", "--iface sqc1 --web-pass x") to "its ExecStart= has --web-pass, which the app's units do not carry",
                before.replace("--iface sqc1", "--iface sqc1 --web-secret-path s") to "its ExecStart= has --web-secret-path, which the app's units do not carry",
                before.replace("--iface sqc1", "--iface sqc1 --public-ip 203.0.113.5") to "its ExecStart= has --public-ip, which the app's units do not carry",
                before.replace("--config-dir $state", "--config-dir /srv/vkcard") to "its --config-dir is not $state",
                before.replace("sqc-vkcard", "sqc-vkcard2") to "its --instance is not sqc-vkcard",
                before.replace("ExecStart=", "ExecStart=\nExecStart=") to "its unit has not one ExecStart= line",
                before.replace("EnvironmentFile=$state/env", "EnvironmentFile=/etc/vkcard.env") to "its EnvironmentFile= is not the app's, EnvironmentFile=$state/env",
                before.replace("EnvironmentFile=$state/env", "EnvironmentFile=$state/env\n EnvironmentFile=/etc/vkcard.env") to
                    "its EnvironmentFile= is not the app's, EnvironmentFile=$state/env",
                before.replace("EnvironmentFile=$state/env", "EnvironmentFile=$state/env\nEnvironment=CSQTT_WEB_PASS=x") to "its unit sets Environment=",
                before.replace("EnvironmentFile=$state/env", "EnvironmentFile=$state/env\n  Environment = CSQTT_WEB_SECRET_PATH=x") to "its unit sets Environment=",
            )) {
                unit.writeText(text)
                assertEquals(form + why + "|check again", rebuild(root, "2.6.0-5a5a5a5a").last())
                assertEquals(text, unit.readText())
                assertFalse(Files.isSymbolicLink(File(root, "opt/vkcard/current").toPath()))
            }
            unit.writeText(before)
            // its settings changed by systemd beside the unit file (systemd's own list, but the one every service takes)
            val ubuntu = "/usr/lib/systemd/system/service.d/10-timeout-abort.conf"
            for (dropIn in listOf("/etc/systemd/system/sanity-csqtt-vkcard.service.d/override.conf",
                "/run/systemd/system/sanity-csqtt-.service.d/x.conf", "/usr/lib/systemd/system/sanity-csqtt-vkcard.service.d/y.conf")) {
                File(root, "dropins").writeText("$ubuntu $dropIn\n")
                assertEquals(form + "systemd changes its unit through $dropIn|check again", rebuild(root, "2.6.0-5a5a5a5a").last())
            }
            File(root, "dropins").writeText("$ubuntu\n")
            // its env's lines for what the runs read, in any form but the app's plain `KEY=value` once, or the file gone
            val env = File(root, "var/vkcard/env")
            for (bad in listOf("CSQTT_WEB_SECRET_PATH='s3'\n", "CSQTT_WEB_SECRET_PATH=s3\nCSQTT_WEB_SECRET_PATH=s4\n",
                "CSQTT_WEB_SECRET_PATH=s3 \n", "CSQTT_WEB_SECRET_PATH=s3\r\n", "  CSQTT_WEB_SECRET_PATH=s3\n", "CSQTT_WEB_SECRET_PATH = s3\n",
                "CSQTT_WEB_SECRET_PATH=s\\3\n")) {
                env.writeText("CSQTT_WEB_PASS=x\nCSQTT_MAIN_PASSWORD='any \"form\"'\n$bad")
                assertEquals(bad, form + "its env sets CSQTT_WEB_SECRET_PATH in a form the app's env never has|check again",
                    rebuild(root, "2.6.0-5a5a5a5a").last())
            }
            // each of the five keys the runs read, held alike (the card's verify 2, W6)
            for (key in listOf("CSQTT_WEB_USER", "CSQTT_WEB_PASS", "CSQTT_WEB_SECRET_PATH", "CSQTT_PUBLIC_IP", "CSQTT_PANEL_HOST")) {
                env.writeText("CSQTT_MAIN_PASSWORD=m\n$key='v'\n")
                assertEquals(key, form + "its env sets $key in a form the app's env never has|check again", rebuild(root, "2.6.0-5a5a5a5a").last())
            }
            env.delete()
            assertEquals(form + "it has no $state/env|check again", rebuild(root, "2.6.0-5a5a5a5a").last())
            env.writeText("CSQTT_WEB_PASS=x\nCSQTT_WEB_SECRET_PATH=s3\n")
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
    fun anInstanceTheAppMadeIsNotJudgedByTheFormItsManifestIsWrittenAsBefore() {
        // the whole-card review R4: an admin's drop-in or Environment= line on an app-made unit refused its «Починить», which
        // before the card wrote the manifest alone; an id of 6 hex runs its unit as the app wrote it
        val root = Files.createTempDirectory("appmade").toFile()
        try {
            File(root, "opt/0a1b2c/releases/2.6.0-5a5a5a5a").mkdirs()
            File(root, "opt/0a1b2c/releases/2.6.0-5a5a5a5a/csqtt-server").writeText("bin")
            Files.createSymbolicLink(File(root, "opt/0a1b2c/current").toPath(), File(root, "opt/0a1b2c/releases/2.6.0-5a5a5a5a").toPath())
            File(root, "var/0a1b2c").mkdirs()
            File(root, "etc").mkdirs()
            val unit = File(root, "etc/sanity-csqtt-0a1b2c.service")
            val text = "[Service]\nEnvironmentFile=${root.path}/var/0a1b2c/env\nEnvironment=RUST_LOG=info\n" +
                "ExecStart=${root.path}/opt/0a1b2c/current/csqtt-server --listen 0.0.0.0:41234 --web-port 41236 " +
                "--config-dir ${root.path}/var/0a1b2c --instance sqc-0a1b2c --iface sqc0\n" +
                "ExecStartPost=-/bin/sh -c '[ -e /run/sanity-csqtt-0a1b2c.updating ] || exec rm -f ${root.path}/var/0a1b2c/update.pending'\n"
            unit.writeText(text)
            File(root, "dropins").writeText("/etc/systemd/system/sanity-csqtt-0a1b2c.service.d/nice.conf\n")
            assertEquals("RESULT|ok||the manifest of sqc-0a1b2c is rebuilt: ufw x1", rebuild(root, "", id = "0a1b2c").last())
            assertEquals(text, unit.readText())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun everyUnitTheAppWritesIsInTheAllowedFormAndItsFlagsAreCreates() {
        // R1's flag set is the one action_create writes (a flag added there and not here would refuse the app's own instances)
        val create = function("action_create").lines().filter { "cr_flags=" in it }
        val written = create.flatMap { line -> Regex("--[a-z-]+").findAll(line).map { it.value }.toList() }.toSet()
        assertEquals(flags.substringAfter("'").substringBefore("'").split(' ').toSet(), written)
        // and every unit inst_unit_text writes — a create's, with iptables openings, a move's condition, a panel on 127.0.0.1 —
        // passes
        val root = Files.createTempDirectory("appunit").toFile()
        try {
            File(root, "opt/0a1b2c/current").mkdirs()
            File(root, "opt/0a1b2c/current/csqtt-server").writeText("bin")
            File(root, "var/0a1b2c").mkdirs()
            File(root, "var/0a1b2c/env").writeText("CSQTT_WEB_PASS=x\n")
            File(root, "etc").mkdirs()
            val st = "${root.path}/var/0a1b2c"
            val base = "--listen 0.0.0.0:41234 --web-port 41236 --config-dir $st --instance sqc-0a1b2c --iface sqc0 --tun-addr 10.77.0.1/24 --instance-slot 2"
            for ((flagsOf, extra) in listOf(
                base to listOf("", ""),
                "$base --web-bind 127.0.0.1" to listOf("ExecStartPre=-/bin/sh $st/open.sh add\nExecStopPost=-/bin/sh $st/open.sh del", "ConditionPathExists=$st/moved"),
            )) {
                val form = function("inst_form_why").replace("/etc/systemd/system", "${root.path}/etc").replace("/run/systemd/system", "${root.path}/run")
                val out = sh(function("inst_unit_text") + flags + "\n" + form +
                    "in_root=${root.path}/opt/0a1b2c in_state=$st in_unit=sanity-csqtt-0a1b2c.service\n" +
                    "inst_unit_text 0a1b2c \"\$in_root\" \"\$in_state\" '$flagsOf' \"\$(printf '${extra[0]}')\" '${extra[1]}' > ${root.path}/etc/sanity-csqtt-0a1b2c.service\n" +
                    "echo \"why=\$(inst_form_why 0a1b2c)\"\n")
                assertEquals(flagsOf, listOf("why="), out)
            }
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

    /**
     * A server sets an env's CSQTT_MAIN_PASSWORD over its store at every start (rust-server main.rs), so a main password changed
     * in its panel came back at the next start (card p3-server-envpass): every line systemd reads as that key leaves the env,
     * its other lines and its mode as they were, when the store — read from a copy, as the read-back reads it — keeps one.
     */
    @Test
    fun aServersEnvLosesItsMainPasswordOnlyWhenItsStoreKeepsOne() {
        val root = Files.createTempDirectory("envpass").toFile()
        try {
            val state = File(root, "state").apply { mkdirs() }
            File(state, "csqtt.db").writeText("db")
            val env = File(state, "env")
            val bin = File(root, "csqtt-server")
            fun out(): List<String> = sh(mainKey + "\n" + function("inst_store_read") + function("inst_env_main_out") +
                "inst_env_main_out '${state.path}' '${bin.path}'\n")
            val others = "CSQTT_WEB_PASS=x\nCSQTT_MAIN_PASSWORDS=y\n# CSQTT_MAIN_PASSWORD=z\nCSQTT_WEB_SECRET_PATH=s\n"
            reader(bin, state, "CSQTT_RB|main_password|StorePass16")
            for (line in listOf("CSQTT_MAIN_PASSWORD=EnvPass\n", "CSQTT_MAIN_PASSWORD='any \"form\"'\n", "  CSQTT_MAIN_PASSWORD = p\n",
                "\tCSQTT_MAIN_PASSWORD=t\n", "export CSQTT_MAIN_PASSWORD=e\n", "CSQTT_MAIN_PASSWORD=\n")) {
                env.writeText(others.replace("CSQTT_WEB_SECRET_PATH", line + "CSQTT_WEB_SECRET_PATH") + line)
                Files.setPosixFilePermissions(env.toPath(), java.nio.file.attribute.PosixFilePermissions.fromString("rw-------"))
                assertEquals(line, listOf("out"), out())
                assertEquals(line, others, env.readText())
                assertEquals(line, "rw-------", java.nio.file.attribute.PosixFilePermissions.toString(Files.getPosixFilePermissions(env.toPath())))
                assertFalse(File(state, "env.new").exists())
            }
            // no main password in the store, or a store the binary cannot read (an older one): the env as it was
            val kept = "CSQTT_MAIN_PASSWORD=EnvPass\n$others"
            for (store in listOf("CSQTT_RB|main_password|", "CSQTT_RB|vk_calls|own")) {
                reader(bin, state, store)
                env.writeText(kept)
                assertEquals(store, emptyList<String>(), out())
                assertEquals(store, kept, env.readText())
            }
            bin.writeText("#!/bin/sh\nexit 1\n")
            env.writeText(kept)
            assertEquals(emptyList<String>(), out())
            assertEquals(kept, env.readText())
            // an env with no such line: the store not even read
            bin.writeText("#!/bin/sh\ntouch '${root.path}/read'\necho 'CSQTT_RB|main_password|x'\n")
            env.writeText(others)
            assertEquals(emptyList<String>(), out())
            assertEquals(others, env.readText())
            assertFalse(File(root, "read").exists())
        } finally {
            root.deleteRecursively()
        }
    }

    /** «Починить» of a server made by hand takes the main password out of its env too, and says so; the server not restarted. */
    @Test
    fun theTidyTakesTheMainPasswordOutOfTheEnvItsStoreKeepingIt() {
        val root = handmade()
        try {
            val state = File(root, "var/vkcard")
            File(state, "csqtt.db").writeText("db")
            val env = File(state, "env")
            env.writeText("CSQTT_WEB_PASS=x\nCSQTT_MAIN_PASSWORD=EnvPass16chars00\n")
            reader(File(root, "opt/vkcard/current/csqtt-server"), state, "CSQTT_RB|main_password|EnvPass16chars00")
            val ok = rebuild(root, "2.6.0-5a5a5a5a")
            assertEquals("RESULT|ok||the manifest of sqc-vkcard is rebuilt: ufw x1; its folder current is the release 2.6.0-5a5a5a5a; " +
                "its unit has the update line; its env no longer sets the main password, which its store keeps", ok.last())
            assertEquals(listOf("systemctl daemon-reload"), ok.filter { it.startsWith("systemctl") })
            assertEquals("CSQTT_WEB_PASS=x\n", env.readText())
            // a binary that cannot read the store: the line stays, and the result says nothing of it
            File(state, "manifest.json").delete()
            env.writeText("CSQTT_WEB_PASS=x\nCSQTT_MAIN_PASSWORD=EnvPass16chars00\n")
            File(root, "opt/vkcard/current/csqtt-server").writeText("#!/bin/sh\nexit 1\n")
            assertEquals("RESULT|ok||the manifest of sqc-vkcard is rebuilt: ufw x1", rebuild(root, "").last())
            assertEquals("CSQTT_WEB_PASS=x\nCSQTT_MAIN_PASSWORD=EnvPass16chars00\n", env.readText())
        } finally {
            root.deleteRecursively()
        }
    }

    /**
     * Every other run that starts a server — update, restore, restart (and «Запустить», which is restart) — takes the main password
     * out right after its switch begins: past the point a cancel is refused, so a cancelled run changes nothing, and before the
     * start that would read the env.
     */
    @Test
    fun everyRunThatStartsAServerTakesTheMainPasswordOutAtItsSwitchBeforeTheStart() {
        // each with the binary it has: update and restore the app's own core they carry, which reads every store; restart (and
        // «Запустить») and the tidy the server's own, which an older build cannot read with — what «Будет» says follows this
        // (Proposer, the review's F1; the verify's V1: a restart that read with a core it never carries kept every line)
        val core = "\"\$RUN_DIR/core\""
        val own = "\"\$in_root/current/csqtt-server\""
        fun call(state: String, binary: String) = Regex(""": >"\${'$'}RUN_DIR/switching"\n(\s*#[^\n]*\n)*\s*""" +
            Regex.escape("inst_env_main_out \"\$$state\" $binary >/dev/null\n"))
        for ((f, n, at) in listOf(Triple("action_update", 1, call("up_state", core)), Triple("action_restore", 1, call("in_state", core)),
            Triple("action_restart", 2, call("in_state", own)))) {
            val body = function(f)
            assertEquals(f, n, at.findAll(body).count())
            assertEquals(f, n, Regex("inst_env_main_out ").findAll(body).count())
        }
        assertEquals(1, Regex(Regex.escape("inst_env_main_out \"\$in_state\" $own)")).findAll(function("action_rebuild_manifest")).count())
        // the read-back reads the store through the same reader
        assertTrue("rb_store=\$(inst_store_read \"\$rb_state\" \"\$rb_bin\")" in function("cmd_readback"))
    }

    /** What «Будет» says of the main password: where a run of ours takes it out of the env, and the env has one (P3 card p3-server-envpass). */
    @Test
    fun thePlanSaysTheMainPasswordLeavesTheEnvWhereARunTakesItOut() {
        val sha = "0a1b2c3d" + "0".repeat(56)
        val withKey = store("vkcard", "csqtt.db,env,manifest.json").replace("env_keys=CSQTT_WEB_PASS", "env_keys=CSQTT_MAIN_PASSWORD,CSQTT_WEB_PASS")
        val starts = setOf(Action.REBUILD_MANIFEST, Action.UPDATE, Action.REPAIR, Action.RESTART, Action.START, Action.RESTORE)
        // an older build than the app's cannot read its store (--read-store came with 2.6.0): its own tidy, restart and start keep
        // the line, so only the runs that read with the app's own core say it (the card's review F1)
        val carriedCore = setOf(Action.UPDATE, Action.REPAIR, Action.RESTORE)
        // the app's own build may be a later one than the server's
        for (carried in listOf(Version(2, 6, 0), Version(2, 6, 1))) for ((inv, said) in listOf(inventory(unit("vkcard"), withKey, exe("vkcard", sha)) to starts,
            inventory(unit("vkcard"), store("vkcard", "csqtt.db,env,manifest.json"), exe("vkcard", sha)) to emptySet(),
            inventory(unit("vkcard"), withKey, exe("vkcard", sha, label = "v2.5.3", startup = "2.5.3")) to carriedCore)) {
            val c = Classifier.classify(inv)
            val entry = Manager.entries(c, carried, inv).single()
            assertEquals(inv.toString(), if (said == carriedCore) "2.5.3" else "2.6.0", entry.installation.build?.version)
            for (action in Action.entries) {
                val will = Proposer.offerPlan(entry, com.csqtt.deploy.plan.Offer(action), c, inv, carried).will
                assertEquals("$carried $action ${said.size}", action in said, Proposer.ENV_PASSWORD in will)
                if (action in said) assertEquals(action.name, Proposer.ENV_PASSWORD, will.last())
            }
        }
    }

    /**
     * An update reads the release `current` names as its target is spelled (P3 card p3-server-envpass): a link made by hand that
     * is relative, or names the same release another way, read as another build ran «Починить» as an update, whose failure or
     * cancel then removed the release the server runs from.
     */
    @Test
    fun anUpdateReadsTheReleaseCurrentNamesAsItsTargetIsSpelled() {
        val root = Files.createTempDirectory("current").toFile()
        try {
            val r = File(root, "opt/x")
            val a = "${r.path}/releases/2.6.0-aaaaaaaa"
            val b = "${r.path}/releases/2.6.0-bbbbbbbb"
            File(a).mkdirs(); File(b).mkdirs()
            fun read(link: String?, target: String): List<String> {
                val current = File(r, "current").toPath()
                Files.deleteIfExists(current)
                if (link != null) Files.createSymbolicLink(current, java.nio.file.Paths.get(link)) else File(r, "current").mkdirs()
                return sh("up_root='${r.path}' up_target='$target'\n" + function("up_current") + "up_current\n").also {
                    if (link == null) File(r, "current").delete()
                }
            }
            for (link in listOf("releases/2.6.0-aaaaaaaa", "./releases/2.6.0-aaaaaaaa", "../x/releases/2.6.0-aaaaaaaa", a, "${r.path}/./releases/2.6.0-aaaaaaaa")) {
                assertEquals(link, listOf(a), read(link, a))
            }
            // another release: named as it is, a relative link from current's folder
            assertEquals(listOf(b), read("releases/2.6.0-bbbbbbbb", a))
            assertEquals(listOf(b), read(b, a))
            // a target not made yet (a real update), and a current that is no link: as before
            assertEquals(listOf(a), read("releases/2.6.0-aaaaaaaa", "${r.path}/releases/2.6.1-cccccccc"))
            assertEquals(emptyList<String>(), read(null, a))
            assertTrue("up_old=\$(up_current) up_new=\$up_target" in function("action_update"))
        } finally {
            root.deleteRecursively()
        }
    }
}

// SPDX-FileCopyrightText: 2026 SanityProtocol
// SPDX-License-Identifier: PolyForm-Noncommercial-1.0.0
package com.csqtt.deploy.run

import com.csqtt.deploy.bundle.Bundle
import com.csqtt.deploy.inspect.Classifier
import com.csqtt.deploy.inspect.Inventory
import com.csqtt.deploy.inspect.ServerTitle
import com.csqtt.deploy.plan.Proposal
import com.csqtt.deploy.plan.Proposer
import com.csqtt.deploy.wire.LineCodec
import com.csqtt.deploy.wire.Report
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.concurrent.TimeUnit

/** The name a server's owner gives it (card p3-server-title): whatever is typed, it is kept whole and nothing of it runs. */
class ServerTitleTest {
    private val runSh = Bundle.bytes("run.sh").toString(Charsets.UTF_8)
    private val hostile = listOf("Дом", "\"Дом\" $(touch pwned) 'a", "`touch pwned`; rm -rf /", "-rf", "a|b=c%0A&d", "\\n \\", "🏠 Дача", "$" + "{HOME}", "#x", "*")

    private fun function(name: String): String {
        val at = runSh.indexOf("\n$name() {") + 1
        check(at > 0) { name }
        val line = runSh.substring(at, runSh.indexOf('\n', at) + 1)
        return if (line.trimEnd().endsWith("}")) line else runSh.substring(at, runSh.indexOf("\n}\n", at) + 3)
    }

    /** [body] under sh in [dir], the servers' state dirs being there; [args] its own. */
    private fun sh(dir: File, body: String, vararg args: String): String {
        val script = File(dir, "t.sh")
        script.writeText(Bundle.bytes("lib/marker.sh").toString(Charsets.UTF_8) + "\n" + body.replace("/var/lib/sanityprotocol/csqtt", "$dir/state"))
        val proc = ProcessBuilder("sh", script.path, *args).directory(dir).redirectErrorStream(true).also { it.environment()["LC_ALL"] = "C" }.start()
        val out = proc.inputStream.bufferedReader().readText()
        assertTrue(proc.waitFor(30, TimeUnit.SECONDS))
        return out
    }

    private fun inDir(test: (File) -> Unit) {
        val dir = kotlin.io.path.createTempDirectory("title").toFile()
        try {
            test(dir)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun aNameIsOneVisibleLineOfFortyCharacters() {
        for (name in hostile) assertEquals(name, ServerTitle.clean(name))
        assertEquals("Дом у моря", ServerTitle.clean("  Дом\n\tу \u0000 моря\u2028 "))
        assertEquals("a".repeat(40), ServerTitle.clean("a".repeat(200)))
        // characters, not halves of them: an emoji at the cut is whole or not there, and no joiner is left hanging
        assertEquals("🏠".repeat(40), ServerTitle.clean("🏠".repeat(41)))
        assertEquals("a".repeat(38) + "👩", ServerTitle.clean("a".repeat(38) + "👩\u200D👧"))
        // nothing that turns the text round it, or that nobody sees
        assertEquals("Дом", ServerTitle.clean("\u202EДом\u2066\uFEFF\u200B\uD800"))
        for (none in listOf("", "   ", "\n", "\u200D", "\u00A0 \u202E")) assertEquals("", ServerTitle.clean(none))
        // while it is typed a space stays: the next word follows it
        assertEquals("Дом ", ServerTitle.typed("Дом "))
        assertEquals(40, ServerTitle.typed("я".repeat(200)).length)
    }

    @Test
    fun itIsKeptInLettersNoShellMindsAndReadBackWhole() {
        for (name in hostile + "🏠".repeat(40)) {
            val kept = ServerTitle.encode(name)
            assertTrue(kept, kept.isNotEmpty() && kept.length <= 400 && kept.all { it in 'A'..'Z' || it in 'a'..'z' || it in '0'..'9' || it == '-' || it == '_' })
            assertEquals(name, ServerTitle.decode(kept))
        }
        assertEquals("", ServerTitle.encode(" "))
        // a file somebody else wrote: no name, or a name held to the same rules
        for (odd in listOf("", "Дом", "a b", "_w", "$(id)")) assertEquals(odd, "", ServerTitle.decode(odd))
        assertEquals("a b", ServerTitle.decode(java.util.Base64.getUrlEncoder().withoutPadding().encodeToString("a\nb".toByteArray())))
    }

    private val proposal = Proposal("0a1b2c", "sqc0", "10.77.0.0/24", 41_234, 52_345, 2)

    @Test
    fun aCreatesPlanCarriesItAndItsContinuationKeepsIt() {
        fun plan(title: String) = CreateRun.plan(proposal, "203.0.113.7", Core(ByteArray(1), "2.6.1"), Credentials.generate(), title = title).planText()
        // none: the plan is the one a create without the field had
        assertFalse(plan("").lines().any { it.startsWith("title") })
        assertEquals("", CreateRun.titleOfKeptPlan(plan(" ")))
        for (name in hostile) {
            val text = plan(name)
            assertEquals(1, text.lines().count { it.startsWith("title=") })
            assertEquals(plan("").lines().size + 1, text.lines().size)
            assertEquals(name, CreateRun.titleOfKeptPlan(text))
        }
        // run.sh refuses another alphabet before it makes anything, and writes it once the instance's dir is there
        val create = runSh.substringAfter("\naction_create() {").substringBefore("\n}\n")
        val state = "\"$" + "cr_state\""
        val at = listOf("title_ok \"$(plan title)\" || run_result failed-cleaned", "run_phase stage 10", "mkdir -m 700 $state", "title_put $state \"$(plan title)\"")
            .map { create.indexOf(it).also { found -> assertTrue(it, found >= 0) } }
        assertEquals(at.sorted(), at)
    }

    @Test
    fun theServerIsRenamedByOneFileAndNothingOfTheNameRuns() = inDir { dir ->
        val body = listOf("inst_id_ok", "title_ok", "title_put", "cmd_title").joinToString("") { function(it) } + "cmd_title \"$1\" \"$2\"\n"
        val state = File(dir, "state/0a1b2c").apply { mkdirs() }
        val file = File(state, "title")
        for (name in hostile) {
            assertEquals("CSQTT_TITLE|ok\nCSQTT_END|1\n", sh(dir, body, "0a1b2c", ServerTitle.encode(name)))
            assertEquals(name, ServerTitle.decode(file.readText().trimEnd('\n')))
        }
        assertEquals("CSQTT_TITLE|ok\nCSQTT_END|1\n", sh(dir, body, "0a1b2c", "-"))
        assertFalse(file.exists())
        file.writeText("RA\n")
        // no such server, an id that is a path, a name that was not encoded, one too long: said, and nothing written
        for ((id, name) in listOf("ffffff" to "RA", "../0a1b2c" to "RA", "0a1b2c" to "$(touch pwned)", "0a1b2c" to "Дом", "0a1b2c" to "a".repeat(401), "0a1b2c" to "a\nb")) {
            assertTrue("$id $name", sh(dir, body, id, name).startsWith("CSQTT_TITLE|error|"))
        }
        assertEquals("RA\n", file.readText())
        assertEquals(listOf("title"), state.list()!!.toList())
        assertEquals(listOf("state", "t.sh"), dir.list()!!.sorted())
        assertTrue(runSh.contains("\ntitle) cmd_title "))
    }

    @Test
    fun theAppSendsItEncodedAndSaysARefusal() {
        var sent: List<String> = emptyList()
        var said = "CSQTT_TITLE|ok\nCSQTT_END|1\n"
        val root = com.csqtt.deploy.ssh.RootRunner({ command, _, _ ->
            sent = command.words
            com.csqtt.deploy.ssh.ExecResult(said.toByteArray(), "", 0)
        }, com.csqtt.deploy.ssh.Privilege.Root)
        Maintenance.rename(root, "0a1b2c", "\"Дом\" $(id)")
        assertEquals(listOf("title", "0a1b2c", ServerTitle.encode("\"Дом\" $(id)")), sent.takeLast(3))
        Maintenance.rename(root, "0a1b2c", "")
        assertEquals("-", sent.last())
        for (answer in listOf("CSQTT_TITLE|error|sqc-0a1b2c is not installed\nCSQTT_END|1\n", "", "CSQTT_TITLE|ok\n")) {
            said = answer
            assertTrue(answer, runCatching { Maintenance.rename(root, "0a1b2c", "x") }.exceptionOrNull() is RenameRefused)
        }
    }

    private val dir = "/var/lib/sanityprotocol/csqtt/0a1b2c"
    private fun report(title: String) = listOf(
        "CSQTT_INV|unit|id=sanity-csqtt-0a1b2c.service|load=loaded|active=active|sub=running|result=success|status=0|restarts=0|pid=0|file_state=enabled|" +
            "fragment=/etc/systemd/system/sanity-csqtt-0a1b2c.service|exec=/opt/sanityprotocol/csqtt/0a1b2c/current/csqtt-server|exec_ok=1|" +
            "flags=--listen 0.0.0.0:41234 --config-dir $dir --instance sqc-0a1b2c|pre=|pre_status=|env=",
        "CSQTT_INV|store|dir=$dir|files=csqtt.db,env,manifest.json|lock=held|schema=table:client_groups|env_keys=|public_ip=|domain=" + title,
        "CSQTT_INV|store|dir=/etc/csqtt|files=csqtt.db|lock=none|schema=table:client_groups|env_keys=|public_ip=|domain=|title=RA",
    ).let { it.joinToString("\n") + "\nCSQTT_END|" + it.size + "\n" }

    private fun read(text: String) = Classifier.classify(Inventory.from((LineCodec.parse(text) as Report.Complete).lines))

    @Test
    fun theReportGivesItToAServerOfOursAlone() {
        val ours = read(report("")).installations.single { it.name == "sanity-csqtt-0a1b2c.service" }
        assertEquals(listOf("", ours.name, ours.name), listOf(ours.title, ours.label, ours.listed))
        for (name in hostile) {
            val now = ServerTitle.inReport(report(""), "0a1b2c", name)
            assertEquals(report("|title=" + ServerTitle.encode(name)), now)
            // a second rename takes the first one's place
            assertEquals(now, ServerTitle.inReport(ServerTitle.inReport(now, "0a1b2c", "x"), "0a1b2c", name))
            val installs = read(now).installations
            val named = installs.single { it.name == ours.name }
            assertEquals(listOf(name, "«$name»", "«$name» (" + ours.name + ")"), listOf(named.title, named.label, named.listed))
            // a stock store with such a file is none of ours
            assertEquals("", installs.single { it !== named }.title)
        }
        assertEquals(report("|title="), ServerTitle.inReport(report("|title=RA"), "0a1b2c", ""))
        assertEquals(report(""), ServerTitle.inReport(report(""), "ffffff", "Дом"))
        val untouched = Proposer.createPlan(proposal, read(report("|title=" + ServerTitle.encode("Дом")))).unchanged
        assertTrue("$untouched", "«Дом» (sanity-csqtt-0a1b2c.service) — без изменений" in untouched)
    }

    @Test
    fun theInspectionAndTheReadBackTakeItsLettersAndNoMore() = inDir { dir ->
        val inspect = Bundle.bytes("inspect.sh").toString(Charsets.UTF_8)
        val at = inspect.indexOf("\t\tis_title=''\n")
        assertTrue(at > 0)
        val lines = inspect.substring(at, inspect.indexOf("esac\n", at) + 5)
        val state = File(dir, "state/0a1b2c").apply { mkdirs() }
        fun title() = sh(dir, "is_d=/var/lib/sanityprotocol/csqtt/0a1b2c\n$lines\nprintf '%s' \"$" + "is_title\"\n")
        assertEquals("", title())
        for ((kept, seen) in listOf("0JTQvtC8\n" to "0JTQvtC8", "$(touch pwned)|x\nsecond\n" to "touchpwnedx", "" to "", "a".repeat(5000) to "a".repeat(400))) {
            File(state, "title").writeText(kept)
            assertEquals(seen, title())
        }
        assertFalse(File(dir, "pwned").exists())
        assertTrue(runSh.substringAfter("\ncmd_readback() {").substringBefore("\n}\n").contains("csqtt_emit RB title \"$(head -n 1 \"$" + "rb_state/title\""))
    }
}

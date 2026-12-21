// SPDX-FileCopyrightText: 2026 SanityProtocol
// SPDX-License-Identifier: PolyForm-Noncommercial-1.0.0
package com.csqtt.deploy.run

import com.csqtt.deploy.inspect.Classifier
import com.csqtt.deploy.inspect.Inventory
import com.csqtt.deploy.inspect.Owner
import com.csqtt.deploy.plan.Proposal
import com.csqtt.deploy.ssh.ExecResult
import com.csqtt.deploy.ssh.Privilege
import com.csqtt.deploy.ssh.Remote
import com.csqtt.deploy.ssh.RemoteCommand
import com.csqtt.deploy.ssh.RootRunner
import com.csqtt.deploy.wire.LineCodec
import com.csqtt.deploy.wire.Report
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File
import java.time.Instant
import kotlin.random.Random

class RunnerTest {
    private class Box(val answer: (List<String>, ByteArray?) -> ExecResult) : Remote {
        val calls = mutableListOf<List<String>>()
        override fun exec(command: RemoteCommand, stdin: ByteArray?, deadlineMs: Long): ExecResult {
            calls += command.words
            return answer(command.words, stdin)
        }
    }

    private fun ok(text: String) = ExecResult(text.toByteArray(), "", 0)
    private val runner = Runner(Box { _, _ -> ok("") }, RootRunner(Box { _, _ -> ok("") }, Privilege.Root))

    @Test
    fun aTailTakesCompleteLinesOnlyAndSkipsNoise() {
        val out = "hello from .bashrc\nCSQTT_TAIL|active|999\nCSQTT_PHASE|recheck\nCSQTT_PCT|2\nCSQTT_BEAT|apt: unattended-upgr (812)\nCSQTT_PH"
        val tail = runner.parseTail(out.toByteArray(), 100)
        assertEquals(listOf(RunEvent.Phase("recheck"), RunEvent.Percent(2), RunEvent.Beat("apt: unattended-upgr (812)")), tail.events)
        // the half-written line is the next tail's: the offset stops before it
        assertEquals(100L + "CSQTT_PHASE|recheck\nCSQTT_PCT|2\nCSQTT_BEAT|apt: unattended-upgr (812)\n".length, tail.nextOffset)
        assertTrue(tail.active)
        assertEquals("missing", runner.parseTail("no run here\n".toByteArray(), 0).state)
    }

    @Test
    fun aRunIsFollowedToItsResultOrFoundInterrupted() {
        val log = "CSQTT_RUN|r1|selftest\nCSQTT_PHASE|stage\nCSQTT_PCT|10\nCSQTT_RESULT|failed-cleaned|recheck|port 41000 is now held by nginx|check again\nCSQTT_END|4\n"
        // the log arrives in two reads, the unit still active for the first
        var reads = 0
        val box = Box { words, _ ->
            val offset = words.last().toInt()
            reads++
            val have = if (reads == 1) log.substring(0, 40) else log
            ok("CSQTT_TAIL|${if (reads == 1) "active" else "ended"}|${have.length}\n" + have.substring(minOf(offset, have.length)))
        }
        val events = mutableListOf<RunEvent>()
        val result = Runner(box, RootRunner(box, Privilege.Root)).attach("r1", pollMs = 1) { e, _ -> events += e }
        assertEquals(Attached.Done(RunResult("failed-cleaned", "recheck", "port 41000 is now held by nginx", "check again")), result)
        assertEquals(listOf(RunEvent.Phase("stage"), RunEvent.Percent(10)), events.take(2))
        // a log that ends with no result: interrupted (a reboot, a kill)
        val cut = Box { _, _ -> ok("CSQTT_TAIL|ended|30\nCSQTT_RUN|r2|selftest\nCSQTT_PHASE|step 1\n") }
        assertEquals(Attached.Interrupted, Runner(cut, RootRunner(cut, Privilege.Root)).attach("r2", pollMs = 1))
        // no run.sh or no log on the box: a run that never started there, never one to «Продолжить» (B7b review F1)
        for (answer in listOf("", "sh: 0: cannot open /var/lib/sanityprotocol/csqtt-deploy/r3/run.sh\n", "CSQTT_TAIL|missing|0\n")) {
            val none = Box { _, _ -> ok(answer) }
            assertEquals(Attached.NotFound, Runner(none, RootRunner(none, Privilege.Root)).attach("r3", pollMs = 1))
        }
    }

    @Test
    fun anotherLoginsRunIsReadThroughRoot() {
        // the login's tail cannot read a log another login owns: the runner asks through root, and follows it there
        val asLogin = mutableListOf<List<String>>()
        val asRoot = mutableListOf<List<String>>()
        val log = "CSQTT_RUN|r9|selftest\nCSQTT_RESULT|ok|done||\nCSQTT_END|2\n"
        val login = Box { words, _ -> asLogin += words; ok("CSQTT_TAIL|unreadable|0\n") }
        val root = Box { words, _ -> asRoot += words; ok("CSQTT_TAIL|ended|${log.length}\n" + log.substring(words.last().toInt())) }
        val runner = Runner(login, RootRunner(root, Privilege.Root))
        assertEquals(Attached.Done(RunResult("ok", "done", "", "")), runner.attach("r9", pollMs = 1))
        assertEquals(1, asLogin.size)
        assertTrue(asRoot.isNotEmpty())
    }

    @Test
    fun aCancelSaysWhatItDid() {
        for ((answer, outcome) in listOf(
            "CSQTT_CANCEL|requested|r1\nCSQTT_END|1\n" to CancelOutcome.Requested,
            "CSQTT_CANCEL|ended|r1\nCSQTT_END|1\n" to CancelOutcome.Ended,
            "CSQTT_CANCEL|missing|r1\nCSQTT_END|1\n" to CancelOutcome.NotFound,
            "sh: 0: cannot open run.sh\n" to CancelOutcome.NotFound,
            "CSQTT_CANCEL|refused|the switch has begun\nCSQTT_END|1\n" to CancelOutcome.Refused("the switch has begun"),
        )) {
            val box = Box { _, _ -> ok(answer) }
            assertEquals(answer, outcome, Runner(box, RootRunner(box, Privilege.Root)).cancel("r1"))
        }
    }

    @Test
    fun theCoordinatorSavesChangesOnly() {
        var saves = 0
        val store = object : StateStore {
            override fun load(): DeployState? = null
            override fun save(state: DeployState?) {
                saves++
            }
        }
        val coordinator = Coordinator(store)
        repeat(3) { coordinator.move(DeployState.Running("r1", "stage", 10)) }
        coordinator.move(DeployState.Running("r1", "stage", 20))
        assertEquals(2, saves)
    }

    @Test
    fun aSecondRunIsRefusedAndNamesTheFirst() {
        val box = Box { words, stdin ->
            when {
                words.take(3) == listOf("env", "LC_ALL=C", "df") -> ok("")
                words.firstOrNull() == "mktemp" -> ok("/tmp/tmp.Up1\n")
                words.firstOrNull() == "dd" -> ok("")
                words.firstOrNull() == "sha256sum" -> ok("") // checked below by the Uploads tests; here any sum is refused
                else -> ok("CSQTT_START|busy|20261124070000-abcd\nCSQTT_END|1\n")
            }
        }
        // Uploads refuses a wrong sum: give the right one by answering with the sha of what dd received
        var written = ByteArray(0)
        val honest = Box { words, stdin ->
            when {
                words.take(3) == listOf("env", "LC_ALL=C", "df") -> ok("")
                words.firstOrNull() == "mktemp" -> ok("/tmp/tmp.Up1\n")
                words.firstOrNull() == "dd" -> { written = stdin ?: ByteArray(0); ok("") }
                words.firstOrNull() == "sha256sum" -> ok(java.security.MessageDigest.getInstance("SHA-256").digest(written)
                    .joinToString("") { "%02x".format(it) } + "  x\n")
                else -> box.answer(words, stdin)
            }
        }
        val outcome = Runner(honest, RootRunner(honest, Privilege.Root)).start("20261124071500-0001", RunPlan("selftest", mapOf("steps" to "2"), mapOf("web_pass" to "s")))
        assertEquals(StartOutcome.Busy("20261124070000-abcd"), outcome)
        // the private upload directory goes whatever the outcome
        assertTrue(honest.calls.any { it == listOf("rm", "-rf", "/tmp/tmp.Up1") })
    }

    /** A box for a start (2.6.1 item 13): what dd wrote by path, sha256sum honest, the box's fetch answered by [fetch]. */
    private class StartBox(val fetch: (List<String>) -> ExecResult, val dirName: String = "/tmp/tmp.Up1") : Remote {
        val calls = mutableListOf<List<String>>()
        val written = HashMap<String, ByteArray>()
        var dead = false

        override fun exec(command: RemoteCommand, stdin: ByteArray?, deadlineMs: Long): ExecResult {
            val words = command.words
            calls += words
            if (dead) throw com.csqtt.deploy.ssh.SshError(com.csqtt.deploy.ssh.SshFailure.CLOSED, "the link dropped")
            fun ok(text: String) = ExecResult(text.toByteArray(), "", 0)
            return when {
                words.take(3) == listOf("env", "LC_ALL=C", "df") -> ok("")
                words.firstOrNull() == "mktemp" -> ok("$dirName\n")
                words.firstOrNull() == "dd" -> {
                    val path = words[1].removePrefix("of=")
                    // the link drops in the middle of the core
                    if (path.endsWith("/core") && dropCore) { dead = true; throw com.csqtt.deploy.ssh.SshError(com.csqtt.deploy.ssh.SshFailure.CLOSED, "the link stopped carrying data for 30 s") }
                    written[path] = stdin ?: ByteArray(0); ok("")
                }
                words.firstOrNull() == "sha256sum" -> ok(sha256Hex(written[words[1]] ?: ByteArray(0)) + "  ${words[1]}\n")
                words.take(2) == listOf("/bin/sh", "-s") -> fetch(words)
                words.firstOrNull() == "rm" -> ok("")
                else -> ok("CSQTT_START|started|${words[3]}\nCSQTT_END|1\n")
            }
        }

        var dropCore = false
    }

    @Test
    fun theBoxFetchesTheCoreFirstAndTheClientUploadsItWhenThatFails() {
        val core = ByteArray(5_000) { (it * 3).toByte() }
        val url = CoreRelease.url("2.6.1", "amd64")
        assertEquals("https://github.com/SanityProtocol/csqtt/releases/download/v2.6.1/csqtt-linux-amd64", url)
        val plan = RunPlan("update", mapOf("id" to "0a1b2c"), core = core).fetchingCore(url)
        // the box has it: no byte of the core goes from here, and the plan file never names the URL
        val fetched = StartBox({ ExecResult(ByteArray(0), "", 0) })
        val ways = mutableListOf<CoreWay>()
        assertEquals(StartOutcome.Started("r1"), Runner(fetched, RootRunner(fetched, Privilege.Root)).start("r1", plan, StartWatch { ways += it }))
        assertEquals(listOf("/bin/sh", "-s", url, "/tmp/tmp.Up1/core", sha256Hex(core)), fetched.calls.single { it.take(2) == listOf("/bin/sh", "-s") })
        assertTrue(fetched.calls.none { it == listOf("dd", "of=/tmp/tmp.Up1/core", "bs=65536") })
        assertEquals(listOf<CoreWay>(CoreWay.Fetched(url)), ways)
        assertTrue("github" !in String(fetched.written.getValue("/tmp/tmp.Up1/plan")))
        // the box could not (a filtered GitHub, a release not out yet): the client's own bytes, in the same start
        val failed = StartBox({ ExecResult(ByteArray(0), "curl: (28) Connection timed out after 15001 milliseconds\n", 28) })
        ways.clear()
        assertEquals(StartOutcome.Started("r2"), Runner(failed, RootRunner(failed, Privilege.Root)).start("r2", plan, StartWatch { ways += it }))
        assertArrayEquals(core, failed.written.getValue("/tmp/tmp.Up1/core"))
        assertEquals(listOf<CoreWay>(CoreWay.Uploaded("curl: (28) Connection timed out after 15001 milliseconds")), ways)
        // no URL (deploy-cli, a box that did not reach it): uploaded, no fetch tried
        val plain = StartBox({ fail("fetched").let { ExecResult(ByteArray(0), "", 0) } })
        ways.clear()
        Runner(plain, RootRunner(plain, Privilege.Root)).start("r3", RunPlan("update", core = core), StartWatch { ways += it })
        assertEquals(listOf<CoreWay>(CoreWay.Uploaded(null)), ways)
        assertArrayEquals(core, plain.written.getValue("/tmp/tmp.Up1/core"))
    }

    @Test
    fun aTryCutOffWithItsLinkLeavesItsDirectoryToTheNextTry() {
        val core = ByteArray(5_000) { it.toByte() }
        val plan = RunPlan("update", mapOf("id" to "0a1b2c"), core = core)
        val watch = StartWatch()
        val first = StartBox({ ExecResult(ByteArray(0), "", 0) }, "/tmp/tmp.Old1").apply { dropCore = true }
        try {
            Runner(first, RootRunner(first, Privilege.Root)).start("r1", plan, watch)
            fail("started")
        } catch (error: com.csqtt.deploy.ssh.SshError) {
            assertEquals(com.csqtt.deploy.ssh.SshFailure.CLOSED, error.kind)
        }
        // its removal met the dead link: the directory, with its partial core, is the next try's to remove
        assertEquals(setOf("/tmp/tmp.Old1"), watch.left)
        // or, where no try follows, the app's over the session that found no run (the review's F2); one that cannot be removed stays listed
        val dead = StartBox({ ExecResult(ByteArray(0), "", 0) }).apply { this.dead = true }
        Runner(dead, RootRunner(dead, Privilege.Root)).clean(watch)
        assertEquals(setOf("/tmp/tmp.Old1"), watch.left)
        val second = StartBox({ ExecResult(ByteArray(0), "", 0) }, "/tmp/tmp.New2")
        assertEquals(StartOutcome.Started("r1"), Runner(second, RootRunner(second, Privilege.Root)).start("r1", plan, watch))
        assertEquals(listOf("rm", "-rf", "/tmp/tmp.Old1"), second.calls.first())
        assertTrue(second.calls.contains(listOf("rm", "-rf", "/tmp/tmp.New2")))
        assertTrue(watch.left.isEmpty())
    }

    @Test
    fun runIdsSortByTheirTime() {
        val a = Runner.newRunId(Random(1), Instant.parse("2026-11-24T07:00:00Z"))
        val b = Runner.newRunId(Random(2), Instant.parse("2026-11-24T07:00:01Z"))
        assertTrue(a < b)
        assertTrue(Regex("^[0-9]{14}-[0-9a-f]{4}$").matches(a))
    }

    @Test
    fun everyPersistedStateComesBackAndNoOtherIsKept() {
        val dir = kotlin.io.path.createTempDirectory("csqtt-state").toFile()
        try {
            val store = FileStateStore(File(dir, "vps.state"))
            val states = listOf(
                DeployState.HostKeyChanged("SHA256:old", "SHA256:new"),
                DeployState.Choosing("CSQTT_PRE|os|id=debian|name=a|b%\nCSQTT_END|1\n",
                    Proposal("1a2b3c", "sqc0", "10.77.0.0/24", 41234, 52345, 2, "127.0.0.1"), checkedAt = 1_795_501_695),
                DeployState.Running("20261124071500-0001", "step 1", 40, "apt: unattended-upgr (812)"),
                DeployState.Finished(RunResult("ok-unreachable-from-outside", "verify", "UDP 41234 closed outside", "open it in the hoster's panel")),
                DeployState.Interrupted("20261124071500-0001"),
            )
            for (state in states) {
                val coordinator = Coordinator(store)
                coordinator.move(state)
                assertEquals(state, Coordinator(store).state)
            }
            Coordinator(store).move(DeployState.Inspecting)
            assertEquals(DeployState.Idle, Coordinator(store).state)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun aRestoredChoiceIsClassifiedAgainFromItsReport() {
        val report = checkNotNull(Classifier::class.java.getResource("fixtures/v253main-systemd-noble.report")).readText()
        val restored = StateCodec.decode(StateCodec.encode(DeployState.Choosing(report, null))) as DeployState.Choosing
        val inventory = Inventory.from((LineCodec.parse(restored.report) as Report.Complete).lines)
        assertEquals(Owner.APP_STANDARD, Classifier.classify(inventory).installations.single().owner)
    }

    @Test
    fun aChoiceKeptBeforeItsTimeWasRecordedReadsAsNoTime() {
        val kept = "state=choosing\nreport=${LineCodec.escape("CSQTT_END|0\n")}\n"
        assertEquals(DeployState.Choosing("CSQTT_END|0\n", null, checkedAt = 0), StateCodec.decode(kept))
        val timed = StateCodec.decode(StateCodec.encode(DeployState.Choosing("CSQTT_END|0\n", null, checkedAt = 1_795_501_695)))
        assertEquals(1_795_501_695, (timed as DeployState.Choosing).checkedAt)
    }

    /** The app's P3 plan §0 item 26, Q5: a list the user has seen stays seen in the next process; one kept before that reads as not seen. */
    @Test
    fun aSeenChoiceStaysSeenAndAnOlderOneReadsAsNotSeen() {
        val seen = DeployState.Choosing("CSQTT_END|0\n", null, checkedAt = 1_795_501_695, seen = true)
        assertEquals(seen, StateCodec.decode(StateCodec.encode(seen)))
        val unseen = seen.copy(seen = false)
        assertEquals(unseen, StateCodec.decode(StateCodec.encode(unseen)))
        assertEquals("nothing is written for a list not seen", false, StateCodec.encode(unseen).contains("seen="))
        val older = "state=choosing\nreport=${LineCodec.escape("CSQTT_END|0\n")}\nchecked_at=5\n"
        assertEquals(false, (StateCodec.decode(older) as DeployState.Choosing).seen)
    }

    @Test
    fun aSeenHostKeyQuestionStaysSeenAndAnOlderOneReadsAsNotSeen() {
        val seen = DeployState.HostKeyChanged("SHA256:old", "SHA256:new", seen = true)
        assertEquals(seen, StateCodec.decode(StateCodec.encode(seen)))
        val unseen = seen.copy(seen = false)
        assertEquals(unseen, StateCodec.decode(StateCodec.encode(unseen)))
        assertEquals("nothing is written for a question not seen", false, StateCodec.encode(unseen).contains("seen="))
        assertEquals(false, (StateCodec.decode("state=host-key-changed\npinned=SHA256:old\npresented=SHA256:new\n") as DeployState.HostKeyChanged).seen)
    }
}

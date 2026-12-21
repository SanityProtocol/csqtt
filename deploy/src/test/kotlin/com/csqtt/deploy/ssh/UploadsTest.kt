// SPDX-FileCopyrightText: 2026 SanityProtocol
// SPDX-License-Identifier: PolyForm-Noncommercial-1.0.0
package com.csqtt.deploy.ssh

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File
import java.security.MessageDigest

/** 2.6.1 item 13: the upload's room, read where it goes, and the box's own fetch of a file. */
class UploadsTest {
    private class Box(val answer: (List<String>, ByteArray?) -> ExecResult) : Remote {
        val calls = mutableListOf<List<String>>()
        override fun exec(command: RemoteCommand, stdin: ByteArray?, deadlineMs: Long): ExecResult {
            calls += command.words
            return answer(command.words, stdin)
        }
    }

    private fun ok(out: String = "") = ExecResult(out.toByteArray(), "", 0)
    private fun sha(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
    private fun df(tmpKb: Long, varKb: Long) = ok("motd noise\nFilesystem 1024-blocks Used Available Capacity Mounted on\n" +
        "tmpfs 4096000 1 $tmpKb 1% /tmp\n/dev/vda1 20000000 1 $varKb 1% /\n")

    private fun boxWith(df: ExecResult) = Box { words, _ ->
        when {
            words.take(3) == listOf("env", "LC_ALL=C", "df") -> df
            words.firstOrNull() == "mktemp" -> ok(if ("/tmp" in words) "/tmp/tmp.T1\n" else "/var/tmp/tmp.V1\n")
            else -> ok()
        }
    }

    @Test
    fun neitherTmpWithRoomForTheBytesIsSaidBeforeAnyByteGoes() {
        // the client's 17 MB core, a 12 MB /tmp and a 9 MB /var/tmp: it would have crossed the link to fail at its end
        val box = boxWith(df(12 * 1024, 9 * 1024))
        try {
            Uploads.privateDir(box, 17_177_352)
            fail("a directory was made")
        } catch (error: SshError) {
            assertEquals(SshFailure.OTHER, error.kind)
            assertEquals("no room for the upload: /tmp has 12 MB free, /var/tmp 9 MB, 17 MB needed", error.detail)
        }
        assertFalse(box.calls.any { it.firstOrNull() == "mktemp" })
        // a df that cannot be read says nothing: tried as before
        assertEquals("/tmp/tmp.T1", Uploads.privateDir(boxWith(ok("")), 17_177_352))
    }

    @Test
    fun theUploadGoesWhereTheRoomIs() {
        // /tmp short of twice over: /var/tmp first only when it has more (it used to be taken unread)
        assertEquals("/tmp/tmp.T1", Uploads.privateDir(boxWith(df(20 * 1024, 18 * 1024)), 17_177_352))
        assertEquals("/var/tmp/tmp.V1", Uploads.privateDir(boxWith(df(20 * 1024, 900 * 1024)), 17_177_352))
        // /tmp with room keeps its place
        assertEquals("/tmp/tmp.T1", Uploads.privateDir(boxWith(df(900 * 1024, 900_000 * 1024)), 17_177_352))
    }

    /** Runs each command here, as the box would: the fetch's own script on this machine's sh and curl. */
    private val here = Remote { command, stdin, _ ->
        val process = ProcessBuilder(command.words).start()
        process.outputStream.use { out -> stdin?.let { out.write(it) } }
        val out = process.inputStream.readBytes()
        val err = String(process.errorStream.readBytes())
        ExecResult(out, err, process.waitFor())
    }

    @Test
    fun theBoxFetchesTheFileItselfAndKeepsItOnlyWhenItsSumIsTheOneSent() {
        val dir = kotlin.io.path.createTempDirectory("csqtt-fetch").toFile()
        try {
            val release = File(dir, "csqtt-linux-amd64").apply { writeBytes(ByteArray(300_000) { (it * 7).toByte() }) }
            val url = "file://${release.path}"
            val core = File(dir, "core")
            assertNull(Uploads.fetchFile(here, core.path, url, sha(release.readBytes())))
            assertArrayEquals(release.readBytes(), core.readBytes())
            assertFalse(File(dir, "core.part").exists())
            // other bytes than the client's (a test build of the same version): refused, nothing at the path
            core.delete()
            val why = Uploads.fetchFile(here, core.path, url, "0".repeat(64))
            assertTrue(why, why!!.startsWith("the file fetched has sha256 ${sha(release.readBytes())}, not 000"))
            assertFalse(core.exists())
            // no such file on the release: the fetch's own words
            val missing = Uploads.fetchFile(here, core.path, "file://${dir.path}/none", sha(release.readBytes()))
            assertTrue(missing, missing!!.isNotEmpty())
            assertFalse(core.exists())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun aFetchPastItsBoundIsAFailureToUploadAfterAndTheLinksOwnErrorsAreThrown() {
        val sum = "a".repeat(64)
        val words = mutableListOf<List<String>>()
        val slow = Remote { command, stdin, _ ->
            words += command.words
            assertTrue(String(stdin!!).contains("curl -fsSL"))
            throw SshError(SshFailure.TIMEOUT, "\"/bin/sh -s …\" did not finish in 240 s")
        }
        assertEquals("\"/bin/sh -s …\" did not finish in 240 s", Uploads.fetchFile(slow, "/tmp/tmp.T1/core", "https://github.com/x", sum))
        assertEquals(listOf("/bin/sh", "-s", "https://github.com/x", "/tmp/tmp.T1/core", sum), words.single())
        val dropped = Remote { _, _, _ -> throw SshError(SshFailure.CLOSED, "the link stopped carrying data for 30 s") }
        try {
            Uploads.fetchFile(dropped, "/tmp/tmp.T1/core", "https://github.com/x", sum)
            fail("a dropped link read as a failed fetch")
        } catch (error: SshError) {
            assertEquals(SshFailure.CLOSED, error.kind)
        }
        // curl's own last word, past the motd
        val refused = Remote { _, _, _ -> ExecResult(ByteArray(0), "curl: (22) The requested URL returned error: 404\n", 22) }
        assertEquals("curl: (22) The requested URL returned error: 404", Uploads.fetchFile(refused, "/tmp/tmp.T1/core", "https://github.com/x", sum))
    }

    @Test
    fun aDirectoryThatCouldNotBeRemovedSaysSo() {
        assertTrue(Uploads.removeDir(boxWith(ok()), "/tmp/tmp.T1"))
        assertFalse(Uploads.removeDir(Remote { _, _, _ -> throw SshError(SshFailure.CLOSED, "gone") }, "/tmp/tmp.T1"))
        assertFalse("never a path of another's", Uploads.removeDir(boxWith(ok()), "/var/lib/x"))
    }
}

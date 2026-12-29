// SPDX-FileCopyrightText: 2026 SanityProtocol
// SPDX-License-Identifier: PolyForm-Noncommercial-1.0.0
package com.csqtt.deploy.run

import com.csqtt.deploy.bundle.Bundle
import com.csqtt.deploy.plan.Proposal
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.concurrent.TimeUnit

/** «Сертификат панели» from the owner's own files (csqtt 2.6.1 item 39): the plans, what comes back, and the script the timer runs. */
class OwnCertTest {
    private val runSh: String by lazy { Bundle.bytes("run.sh").toString(Charsets.UTF_8) }
    private val files = CertFiles("/etc/letsencrypt/live/vpn.example.com/fullchain.pem", "/etc/letsencrypt/live/vpn.example.com/privkey.pem")

    @Test
    fun aCreateCarriesTheFilesAndItsContinuationKeepsThem() {
        val core = Core(byteArrayOf(1), "2.6.1")
        val p = Proposal("0a1b2c", "sqc1", "10.77.4.0/24", 41234, 41235, 3)
        val plan = CreateRun.plan(p, "203.0.113.5", core, Credentials.generate(), panelHost = "vpn.example.com", certFiles = files)
        assertEquals(files, CreateRun.certFilesOfKeptPlan(plan.planText()))
        val none = CreateRun.plan(p, "203.0.113.5", core, Credentials.generate())
        assertFalse("cert_from" in none.values || "cert_key" in none.values)
        assertNull(CreateRun.certFilesOfKeptPlan(none.planText()))
    }

    @Test
    fun whatTheServerSaysComesBackByItsField() {
        assertEquals(CertAnswer("host", "Сертификат выдан на vpn.example.com, а панель открывается по 203.0.113.5"),
            OwnCert.refusal("own certificate, host: Сертификат выдан на vpn.example.com, а панель открывается по 203.0.113.5"))
        assertNull(OwnCert.refusal("own certificate: В файле нет промежуточного сертификата: укажите fullchain.pem"))
        assertNull(OwnCert.refusal("cannot make /opt/x"))
        for (bad in listOf("", "fullchain.pem", "~/fullchain.pem", "/etc/a\nb")) assertNotNull(bad, OwnCert.problem(bad))
        assertNull(OwnCert.problem("/etc/ключи и сертификаты/a|b%.pem"))
        assertFalse("example" in files.toString())
    }

    @Test
    fun theReadBackCarriesTheChoiceAndWhyTheNewestWasNotTaken() {
        val must = listOf("CSQTT_RB|udp_port|46000", "CSQTT_RB|web_port|46002", "CSQTT_RB|main_password|m", "CSQTT_RB|web_pass|p")
        fun read(vararg more: String) = (must + more).let { ReadBack.parse(it.joinToString("\n") + "\nCSQTT_END|${it.size}\n", "203.0.113.7") }
        assertNull(read("CSQTT_RB|cert_from|", "CSQTT_RB|cert_key|", "CSQTT_RB|cert_why|").certFiles)
        val c = read("CSQTT_RB|cert_from|${files.chain}", "CSQTT_RB|cert_key|${files.key}", "CSQTT_RB|cert_why|Ключ не от этого сертификата",
            "CSQTT_RB|cert_names|vpn.example.com", "CSQTT_RB|cert_until|14.03.2027", "CSQTT_RB|cert_over|")
        assertEquals(files, c.certFiles)
        assertEquals(listOf("vpn.example.com", "14.03.2027", "", "Ключ не от этого сертификата"), listOf(c.certNames, c.certUntil, c.certOver, c.certWhy))
    }

    /** The timer's script in sh, its commands stubbed: what it called, in `calls`. */
    private fun pass(dir: File, said: String, dockerRuns: Boolean = true): List<String> {
        val start = runSh.indexOf("cert_script_text() {")
        val script = File(dir, "opt/panel-cert.sh").apply {
            parentFile.mkdirs()
            writeText(runSh.substring(runSh.indexOf("cat <<'EOF'\n", start) + "cat <<'EOF'\n".length, runSh.indexOf("\nEOF\n", start) + 1))
        }
        val calls = File(dir, "calls").apply { writeText("") }
        val bin = File(dir, "bin").apply { mkdirs() }
        fun stub(at: File, text: String) = at.run { parentFile.mkdirs(); writeText("#!/bin/sh\n$text\n"); setExecutable(true) }
        stub(File(bin, "systemctl"), "case \"$*\" in *is-active*) exit ${if (dockerRuns) 0 else 3} ;; *MainPID*) echo 0 ;; *) echo systemctl \"$@\" >>${calls.path} ;; esac")
        stub(File(bin, "docker"), "echo docker \"$@\" >>${calls.path}")
        stub(File(bin, "logger"), "echo logger \"$@\" >>${calls.path}")
        for (d in File(dir, "sqc").listFiles().orEmpty()) stub(File(dir, "root/${d.name}/current/csqtt-server"), "echo take ${d.name} >>${calls.path}; echo '$said'")
        val proc = ProcessBuilder("sh", script.path).redirectErrorStream(true).apply {
            environment()["PATH"] = "${bin.path}:/usr/bin:/bin"
            environment()["SQC_DIR"] = File(dir, "sqc").path
            environment()["SQC_ROOT"] = File(dir, "root").path
            environment()["CERT_UNIT"] = File(dir, "unit").path
        }.start()
        assertTrue(proc.waitFor(30, TimeUnit.SECONDS))
        assertEquals("", proc.inputStream.bufferedReader().readText())
        return calls.readText().trim().lines().filter { it.isNotEmpty() }
    }

    @Test
    fun thePassAsksEveryLiveServerWithFilesAndSignalsOnlyOneThatTookAPair() {
        val dir = kotlin.io.path.createTempDirectory("csqtt-own-cert").toFile()
        try {
            fun server(id: String, vararg names: String) = File(dir, "sqc/$id").apply { mkdirs(); for (n in names) File(this, n).writeText("x\n") }
            server("aaaaaa", "cert_from", "docker", "le")
            server("bbbbbb", "docker", "le")
            server("cccccc", "cert_from", "unit.saved")
            for (unit in listOf("unit.timer", "unit.service")) File(dir, unit).writeText("x\n")
            assertEquals(listOf("take aaaaaa", "docker kill -s USR1 sanity-csqtt-aaaaaa"), pass(dir, "CSQTT_CERT|taken"))
            // the owner's files are the one writer there; another server's Let's Encrypt lineage is its own
            assertFalse(File(dir, "sqc/aaaaaa/le").exists())
            assertTrue(File(dir, "sqc/bbbbbb/le").exists())
            for (said in listOf("CSQTT_CERT|same", "CSQTT_CERT|refused|key|Ключ не от этого сертификата", "")) assertEquals(listOf("take aaaaaa"), pass(dir, said))
            // a stopped Docker is not started for it
            assertEquals(listOf("take aaaaaa"), pass(dir, "CSQTT_CERT|taken", dockerRuns = false))
            assertTrue(File(dir, "opt/panel-cert.sh").exists() && File(dir, "unit.timer").exists())
            // the last such server gone, or kept without running: nothing of it stays
            File(dir, "sqc/aaaaaa/cert_from").delete()
            assertEquals(listOf("systemctl disable --now sanity-panel-cert.timer", "systemctl daemon-reload"), pass(dir, "CSQTT_CERT|taken"))
            assertFalse(File(dir, "opt").exists() || File(dir, "unit.timer").exists() || File(dir, "unit.service").exists())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun noUnitOfItIsReadAsAServer() {
        // (every sanity-csqtt-*.service is one to the scripts and to the apps already out)
        assertTrue("CERT_UNIT=/etc/systemd/system/sanity-panel-cert\n" in runSh)
    }
}

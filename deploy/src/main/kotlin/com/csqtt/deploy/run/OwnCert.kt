// SPDX-FileCopyrightText: 2026 SanityProtocol
// SPDX-License-Identifier: PolyForm-Noncommercial-1.0.0
package com.csqtt.deploy.run

import com.csqtt.deploy.bundle.Bundle
import com.csqtt.deploy.ssh.RootRunner
import com.csqtt.deploy.wire.LineCodec
import com.csqtt.deploy.wire.Report
import java.util.Base64

/** The two files on the server its owner's program keeps: the full chain and its key. Their paths go into no log and no report. */
data class CertFiles(val chain: String, val key: String) {
    override fun toString() = "CertFiles"
}

/** What the server says of a pair of files: the field a refusal stands under ([CHAIN], [KEY], [HOST]) and why, or neither. */
data class CertAnswer(val field: String? = null, val why: String = "") {
    companion object {
        const val CHAIN = "cert"
        const val KEY = "key"
        const val HOST = "host"
    }
}

/**
 * «Сертификат панели» (csqtt 2.6.1 item 39): the panel of a server of ours opens with the certificate its owner's own program
 * keeps in two files on the same box. run.sh checks the pair, copies it, and a timer there takes every renewal.
 */
object OwnCert {
    /** What a good end with a word for the owner begins with; the word follows. */
    const val NOTE = "own certificate: "

    /** A refusal's cause: the field and the words. */
    private val CAUSE = Regex("own certificate, (cert|key|host): (.*)")

    /** The run that puts [files] in place for a panel opened at [panelHost]; null [files]: the server's own certificate again. */
    fun plan(id: String, files: CertFiles?, panelHost: String): RunPlan = RunPlan("cert", linkedMapOf(
        "id" to id, "cert_from" to files?.chain.orEmpty(), "cert_key" to files?.key.orEmpty(), "panel_host" to if (files == null) "" else panelHost,
    ))

    /** A path as the server takes one: whole, one line. Null: it stands. */
    fun problem(path: String): String? = "Укажите полный путь, от /".takeUnless { path.startsWith("/") && path.none(Char::isISOControl) }

    /** Whether the panel of server [id] could use [files] at [panelHost]; nothing is written there. */
    fun check(root: RootRunner, id: String, files: CertFiles, panelHost: String): CertAnswer {
        fun word(path: String) = Base64.getEncoder().encodeToString(path.toByteArray())
        val said = root.runScript(Bundle.bytes("lib/marker.sh") + Bundle.bytes("run.sh"), listOf("cert-check", id, word(files.chain), word(files.key), panelHost), 60_000)
        val line = (LineCodec.parse(said.stdoutText) as? Report.Complete)?.lines?.singleOrNull { it.kind == "CERT" }
        return when (line?.fields?.firstOrNull()) {
            "good" -> CertAnswer()
            "refused" -> CertAnswer(line.fields.getOrNull(1), line.fields.getOrNull(2).orEmpty())
            else -> throw CertCheckFailed(line?.fields?.getOrNull(1) ?: "run.sh cert-check gave no report (exit ${said.exitStatus})")
        }
    }

    /** The refusal a run ended with ([cause]), by its field; null for any other cause. */
    fun refusal(cause: String): CertAnswer? = CAUSE.matchEntire(cause)?.destructured?.let { (field, why) -> CertAnswer(field, why) }
}

class CertCheckFailed(val reason: String) : Exception(reason)

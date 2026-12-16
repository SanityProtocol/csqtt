// SPDX-FileCopyrightText: 2026 SanityProtocol
// SPDX-License-Identifier: PolyForm-Noncommercial-1.0.0
package com.csqtt.deploy.inspect

import com.csqtt.deploy.wire.LineCodec
import com.csqtt.deploy.wire.Report
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Card p3-phone-2 (D11; the operator, 2026-12-15 point 6): a panel that listens on its server alone (`--web-bind 127.0.0.1`,
 * «Панель только для своего прокси») is read from the inspection's flags — a unit's or a container's, as every claim is.
 */
class PanelBindTest {
    private fun installs(fixture: String = "ours-byhand-noble", edit: (String) -> String): Map<String, Installation> {
        val text = checkNotNull(javaClass.getResource("fixtures/$fixture.report")).readText().let(edit)
        val report = LineCodec.parse(text) as Report.Complete
        return Classifier.classify(Inventory.from(report.lines)).installations.associateBy { it.name }
    }

    @Test
    fun aPanelOnTheServerAloneIsSaidSoAndOneOnEveryAddressIsNot() {
        val plain = installs { it }
        assertNull(plain.getValue("sanity-csqtt-vkcard.service").claims.webBind)
        assertFalse(plain.getValue("sanity-csqtt-vkcard.service").claims.panelLocal)
        val local = installs { it.replace("--web-port 49433", "--web-port 49433 --web-bind 127.0.0.1") }
        assertEquals("127.0.0.1", local.getValue("sanity-csqtt-vkcard.service").claims.webBind)
        assertTrue(local.getValue("sanity-csqtt-vkcard.service").claims.panelLocal)
        assertFalse("the other server keeps its own", local.getValue("sanity-csqtt-vkmis.service").claims.panelLocal)
        // every address named outright is no local panel
        val all = installs { it.replace("--web-port 49433", "--web-port 49433 --web-bind 0.0.0.0") }
        assertFalse(all.getValue("sanity-csqtt-vkcard.service").claims.panelLocal)
    }

    /** A Docker install: running, its process's flags are read; stopped (no process), the container's own (the verify's V4). */
    @Test
    fun aContainersPanelIsReadFromItsProcessOrItsOwnFlags() {
        fun docker(edit: (String) -> String) = installs("v253main-docker-noble", edit).values.single { it.containers.isNotEmpty() }
        val bind = { text: String -> text.replace("--web-port 46002", "--web-port 46002 --web-bind 127.0.0.1") }
        assertFalse(docker { it }.claims.panelLocal)
        assertTrue(docker(bind).claims.panelLocal)
        // stopped: no process line, the bind only in the container's own flags
        val stopped = { text: String ->
            // the report's last line counts the marker lines before it: counted again without the process
            val lines = text.lines().filter { it.startsWith("CSQTT_") && !it.startsWith("CSQTT_INV|proc|") && !it.startsWith("CSQTT_END|") }
            (lines + "CSQTT_END|${lines.size}").joinToString("\n")
        }
        val local = docker { text -> stopped(text).lines().joinToString("\n") { if (it.startsWith("CSQTT_INV|ctr|")) bind(it) else it } }
        assertTrue(local.procs.isEmpty())
        assertEquals("127.0.0.1", local.claims.webBind)
        assertTrue(local.claims.panelLocal)
        assertFalse(docker(stopped).claims.panelLocal)
    }
}

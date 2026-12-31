// SPDX-FileCopyrightText: 2026 SanityProtocol
// SPDX-License-Identifier: PolyForm-Noncommercial-1.0.0
package com.csqtt.deploy.inspect

import java.util.Base64

/**
 * The name its owner gives a server (card p3-server-title): any language, emoji, quotes. It lives in the file `title` of the
 * instance's state dir, which every run but a removal with the base leaves in place, as base64url of its UTF-8: what was typed
 * never reaches a shell, a plan or a report as it is, so nothing in it can be run or break a line. run.sh (title_ok) and
 * inspect.sh hold it to that alphabet; whoever reads it back cleans it again, for root or another phone may have written it.
 */
object ServerTitle {
    /** Characters (code points), as a link's title and a node's name. */
    const val MAX = 40
    private const val STATE = "/var/lib/sanityprotocol/csqtt/"
    private const val JOINER = 0x200D
    private val HARD_SPACE = Char(0xA0)

    /** Marks that turn the text round them (a deletion's question must read as it is) and marks nobody sees. */
    private val DROPPED = (0x202A..0x202E).toSet() + (0x2066..0x2069) + setOf(0x061C, 0x200B, 0x200E, 0x200F, 0x2060, 0xFEFF)

    /** What a field takes while it is typed: one line, nothing invisible, [MAX] characters; its spaces are the typist's still. */
    fun typed(text: String): String {
        val out = StringBuilder()
        var count = 0
        for (code in text.codePoints().toArray()) {
            if (count == MAX) break
            val type = Character.getType(code)
            if (code in DROPPED || type == Character.SURROGATE.toInt()) continue
            val breaks = type == Character.CONTROL.toInt() || type == Character.LINE_SEPARATOR.toInt() || type == Character.PARAGRAPH_SEPARATOR.toInt()
            out.appendCodePoint(if (breaks) ' '.code else code)
            count++
        }
        return out.toString()
    }

    /** The name as it is kept and shown: [typed], its spaces single and none at the ends; "" where nothing would be seen. */
    fun clean(text: String): String {
        val one = typed(text.trim()).split(' ', HARD_SPACE).filter { it.isNotEmpty() }.joinToString(" ").trimEnd { it.code == JOINER }.trim()
        val seen = one.codePoints().toArray().any { !Character.isSpaceChar(it) && Character.getType(it) != Character.FORMAT.toInt() }
        return if (seen) one else ""
    }

    fun encode(title: String): String = Base64.getUrlEncoder().withoutPadding().encodeToString(clean(title).toByteArray())

    /** "" for none, and for what is no name: another alphabet, bytes that are no UTF-8. */
    fun decode(kept: String): String = runCatching {
        clean(Charsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(Base64.getUrlDecoder().decode(kept))).toString())
    }.getOrDefault("")

    /** [report] (inspect.sh's lines) as the box would give it now that instance [id] is called [title]: no other fact is touched. */
    fun inReport(report: String, id: String, title: String): String = report.split('\n').joinToString("\n") { line ->
        if (!line.startsWith("CSQTT_INV|store|dir=$STATE$id|")) line
        else line.split('|').filterNot { it.startsWith("title=") }.joinToString("|") + "|title=" + encode(title)
    }
}

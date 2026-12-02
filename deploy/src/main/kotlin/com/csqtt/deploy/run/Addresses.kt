// SPDX-FileCopyrightText: 2026 SanityProtocol
// SPDX-License-Identifier: PolyForm-Noncommercial-1.0.0
//
// «Адрес подключения» and «Адрес панели» of «Создать новый» (CSQTT-APP-CREATE-NEW-PLAN §1.3): what a typed address is held
// to, and what the box itself says of a domain before the install. The connection's address may lead anywhere (a forwarder
// in front of the server is a fair thing to type): only its shape is checked, and that a name resolves. The panel's must lead
// to this box: Let's Encrypt comes to it. What matters after that is the check from outside (Outside), through the addresses
// as typed.
package com.csqtt.deploy.run

import com.csqtt.deploy.bundle.Bundle
import com.csqtt.deploy.ssh.Remote
import com.csqtt.deploy.ssh.RemoteCommand
import com.csqtt.deploy.wire.LineCodec
import com.csqtt.deploy.wire.Report
import java.net.InetAddress
import java.net.UnknownHostException

/**
 * What the box says of names (run.sh `names`, as the login user; nothing changes there): each name's addresses as the box's
 * resolver gives them, and the box's own global addresses. [checked] is false when the box could not be asked (no getent, a
 * broken answer): nothing is known then, and nothing is said of a name.
 */
class NameFacts(val checked: Boolean, val own: Set<String>, val names: Map<String, List<String>>)

object Addresses {
    private val LABEL = Regex("^[A-Za-z0-9]([A-Za-z0-9-]{0,61}[A-Za-z0-9])?$")

    /** What a plan's address line may hold (run.sh's create holds its plan to the same): it lands in the server's env file. */
    internal fun plain(address: String): Boolean = address.all { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it in ".:_-" }

    fun isIpv4(text: String): Boolean = text.split('.').let { parts ->
        parts.size == 4 && parts.all { p -> p.length in 1..3 && p.all { it in '0'..'9' } && p.toInt() <= 255 }
    }

    /** A domain name: two labels or more, the last one no number (so 1.2.3 and 203.0.113.700 are neither a name nor an address). */
    fun isName(text: String): Boolean = text.length <= 253 && text.split('.').let { labels ->
        labels.size >= 2 && labels.all { LABEL.matches(it) } && labels.last().any { it.isLetter() }
    }

    /** A typed address that cannot stand, in the words the form shows at its field; null when it can. */
    fun problem(address: String): String? =
        if (isIpv4(address) || isName(address)) null else "адрес IPv4 или домен, например vpn.example.net"

    /** The names among [addresses] asked on the box in one call. */
    fun lookup(remote: Remote, addresses: List<String>): NameFacts {
        val names = addresses.filter { isName(it) }.distinctBy { it.lowercase() }
        if (names.isEmpty()) return NameFacts(checked = true, own = emptySet(), names = emptyMap())
        val script = Bundle.bytes("lib/marker.sh") + Bundle.bytes("run.sh")
        val result = remote.exec(RemoteCommand.of("/bin/sh", "-s", "names", *names.toTypedArray()), script, 60_000)
        return parse(result.stdoutText)
    }

    internal fun parse(text: String): NameFacts {
        val report = LineCodec.parse(text) as? Report.Complete ?: return NameFacts(false, emptySet(), emptyMap())
        fun facts(fields: List<String>) = fields.associate { it.substringBefore('=') to it.substringAfter('=', "") }
        fun list(value: String?) = value.orEmpty().split(',').filter { it.isNotEmpty() }
        val box = report.lines.firstOrNull { it.kind == "BOX" }?.let { facts(it.fields) }
        return NameFacts(
            checked = box?.get("getent") == "1",
            own = list(box?.get("addrs")).toSet(),
            names = report.lines.filter { it.kind == "NAME" }.map { facts(it.fields) }
                .associate { it["name"].orEmpty().lowercase() to list(it["addrs"]) },
        )
    }

    /**
     * What the box's resolver says a name leads to, or null when it says nothing of use: a loopback answer is the box's own
     * hosts file naming itself (Debian and Ubuntu put `127.0.1.1 <its own name>` there), no fact about where the name
     * leads from outside, so a name with nothing but such answers is not checked (the review's F3).
     */
    private fun leadsTo(address: String, facts: NameFacts): List<String>? {
        val found = facts.names[address.lowercase()].orEmpty()
        val real = found.filterNot { it.startsWith("127.") || it == "::1" }
        return if (found.isNotEmpty() && real.isEmpty()) null else real
    }

    /** «Адрес подключения»: a name must resolve; where it leads is the user's own business. */
    fun connectionProblem(address: String, facts: NameFacts): String? {
        if (!isName(address) || !facts.checked) return null
        return if (leadsTo(address, facts)?.isEmpty() == true) "Домен не найден" else null
    }

    /**
     * What is known to lead to the box from where the engine is, for [panelProblem]'s `here`: the public address the engine
     * found ([CreateRun.publicAddress]), the host it signed in to with every address the engine's own resolver gives for it,
     * and the address its SSH session reached (SshSession.reachedAt). Behind NAT the box holds no public address itself,
     * and signed in to by a name the engine has no other (the review's F4); a session that went over IPv6 reached an
     * address that says nothing of the box's IPv4 one, which the name's other addresses do (the verify's N2). One function,
     * so that deploy-cli and the app make the set the same way (N1).
     */
    fun leadsHere(own: String, sshHost: String, reachedAt: String?, all: (String) -> Array<InetAddress> = InetAddress::getAllByName): Set<String> {
        val resolved = if (!isName(sshHost)) emptyList() else try {
            all(sshHost).mapNotNull { it.hostAddress }
        } catch (_: UnknownHostException) {
            emptyList()
        }
        return (listOfNotNull(own, sshHost, reachedAt) + resolved).filter { it.isNotEmpty() }.toSet()
    }

    /** An IPv6 address in one spelling (the JVM writes 2001:db8:0:0:0:0:0:5 where getent and ip write 2001:db8::5). */
    private fun spelled(address: String): String =
        if (':' !in address) address else runCatching { InetAddress.getByName(address.substringBefore('%')).hostAddress }.getOrNull() ?: address

    /**
     * «Адрес панели»: a name must lead to this box, by every address it has. [here]: what is known to lead to the box
     * beside its own addresses ([NameFacts.own]), as [leadsHere] makes it (a name among them leads here by itself: the
     * engine came through it). An address typed as numbers is not asked about: the box cannot tell whether a public
     * address in front of it is its own.
     */
    fun panelProblem(address: String, facts: NameFacts, here: Set<String>): String? {
        if (!isName(address) || !facts.checked || here.any { it.equals(address, ignoreCase = true) }) return null
        val found = leadsTo(address, facts)?.map { spelled(it) } ?: return null
        if (found.isEmpty()) return "Домен не найден"
        val ours = (facts.own + here).map { spelled(it) }.toSet()
        val (v6, v4) = found.partition { ':' in it }
        v4.firstOrNull { it !in ours }?.let { return "Домен ведёт на другой адрес ($it)" }
        if (v6.any { it !in ours }) return "У домена есть адрес IPv6, который ведёт не сюда"
        // (the server and its panel listen on IPv4: `--listen 0.0.0.0`, `--web-bind` 0.0.0.0 unless the user's own)
        return if (v4.isEmpty()) "У домена нет адреса IPv4: панель отвечает только по IPv4" else null
    }
}

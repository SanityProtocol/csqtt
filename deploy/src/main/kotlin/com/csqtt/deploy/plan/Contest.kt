// SPDX-FileCopyrightText: 2026 SanityProtocol
// SPDX-License-Identifier: PolyForm-Noncommercial-1.0.0
package com.csqtt.deploy.plan

import com.csqtt.deploy.inspect.Classification
import com.csqtt.deploy.inspect.InstallState
import com.csqtt.deploy.inspect.Installation
import com.csqtt.deploy.inspect.InstanceId
import com.csqtt.deploy.inspect.Owner
import com.csqtt.deploy.run.ForeignRemoval

/**
 * Servers that would work on one port (card p3-move-twice): a stock server installed again over a base that was moved, then
 * moved again. Each start of one takes the port from the other, so one of them works and the rest are set aside: switched off
 * and stopped, nothing of them deleted (run.sh's aside_take), and any of them comes back by the same choice made the other way.
 * By what they claim, not by what listens now: the one that cannot start is between two restarts most of the time.
 * swg-panel's servers are its own to start and stop: never in it.
 */
object Contest {
    /**
     * A server the runs can switch off and on: ours by its id, or a stock install under its own names (one under another name,
     * somebody's own, run.sh refuses); installed, whatever it does now. Not one a move that was cut off holds back:
     * «Продолжить» settles that.
     */
    private fun switchable(install: Installation, c: Classification): Boolean {
        if (install.units.isEmpty() && install.containers.isEmpty() || install.units.any { it.moving }) return false
        if (install.owner == Owner.OURS) return InstanceId.of(install, c.installations) != null
        val role = ForeignRemoval.roleOf(install) ?: return false
        return install.units.all { it.id in role.units } && install.containers.all { it.name == role.container }
    }

    /**
     * It runs, tries to, or will with the next start of the box. Docker starts a container somebody stopped by hand only under
     * `always`.
     */
    private fun starts(install: Installation): Boolean = install.state == InstallState.RUNNING || install.state == InstallState.CRASH_LOOPING ||
        install.units.any { it.fileState == "enabled" } || install.containers.any { it.policy == "always" }

    private fun onOnePort(a: Installation, b: Installation): Boolean =
        (a.claims.udpPort != null && a.claims.udpPort == b.claims.udpPort) || (a.claims.webPort != null && a.claims.webPort == b.claims.webPort)

    /** The servers that must not start while [install] works. Empty for one the runs cannot start. */
    fun rivals(install: Installation, c: Classification): List<Installation> {
        val kept = install.owner == Owner.OURS && install.state == InstallState.LEFTOVER && InstanceId.of(install, c.installations) != null
        if (!kept && !switchable(install, c)) return emptyList()
        return c.installations.filter { it !== install && switchable(it, c) && starts(it) && onOnePort(install, it) }
    }

    /** The groups on the box that take a port from each other now, or will with its next start. */
    fun groups(c: Classification): List<List<Installation>> {
        val groups = mutableListOf<List<Installation>>()
        for (install in c.installations.filter { starts(it) }) {
            val with = rivals(install, c).ifEmpty { continue } + install
            val joined = groups.filter { group -> group.any { it in with } }
            groups.removeAll(joined)
            groups += c.installations.filter { it in with || joined.any { group -> it in group } }
        }
        return groups
    }

    /** What a run that starts [install] sets aside, for its plan: ids of ours, a stock install's own names. */
    fun keys(install: Installation, c: Classification): Map<String, String> {
        val rivals = rivals(install, c).ifEmpty { return emptyMap() }
        val stock = rivals.mapNotNull { ForeignRemoval.roleOf(it) }
        return linkedMapOf(
            "aside" to rivals.filter { it.owner == Owner.OURS }.mapNotNull { InstanceId.of(it, c.installations) }.joinToString(","),
            // (its certificate's timer too: a renewal restarts the server; never its Docker helper, whose stop would stop Docker)
            "aside_units" to stock.flatMap { role -> role.units.filter { it == role.units.first() || it.endsWith(".timer") } }.joinToString(","),
            "aside_containers" to rivals.filter { it.owner != Owner.OURS }.flatMap { it.containers }.map { it.name }.joinToString(","),
        ).filterValues { it.isNotEmpty() }
    }

    /** The same in words, before the run is confirmed. */
    fun will(install: Installation, c: Classification): List<String> = rivals(install, c).map { rival ->
        "Остановится ${rival.listed}" + (rival.clients?.let { " (клиентов: $it)" } ?: "") +
            ": он на том же порту. Его клиенты останутся сохранены, выбор можно будет поменять"
    }
}

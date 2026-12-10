// SPDX-FileCopyrightText: 2026 SanityProtocol
// SPDX-License-Identifier: PolyForm-Noncommercial-1.0.0
package com.csqtt.deploy.inspect

/**
 * An instance's id (P3 plan §0 item 26b, D1): what follows `sanity-csqtt-` in its unit's or its container's name, or a kept
 * store dir's last part. The server takes `--instance sqc-<id>` of up to 15 of a-z, 0-9 and '-' whose rule tags hold no stock
 * one, so an id is 1–11 of them, starting with a letter or a digit and not ending in `csqtt`; it never holds `sqc-` (a removal
 * sweeps every rule whose line CONTAINS `SQC-<ID>_`: removing `ab` would take the rules of `sqc-ab`), and it is none of the
 * app's own names beside its instances (`le`, `deploy-*`). 6 hex is a case of it: a create still makes 6 hex. run.sh's
 * `inst_id_ok` is the same rule — the engine plans what the script must accept — and HandmadeTest feeds both the same samples.
 */
object InstanceId {
    private const val PREFIX = "sanity-csqtt-"
    private const val ROOT = "/opt/sanityprotocol/csqtt/"
    private const val STATE = "/var/lib/sanityprotocol/csqtt/"
    private val SHAPE = Regex("^[a-z0-9][a-z0-9-]{0,10}$")

    fun valid(id: String): Boolean = SHAPE.matches(id) && !id.endsWith("csqtt") && "sqc-" !in id && id != "le" && !id.startsWith("deploy-")

    /** The id [name] carries in the app's namespace, `sanity-csqtt-<id>` then [suffix]; null when it carries none. */
    private fun named(name: String, suffix: String): String? =
        if (name.startsWith(PREFIX) && name.endsWith(suffix)) name.substring(PREFIX.length, name.length - suffix.length).takeIf(::valid) else null

    /** [flags] run the server of [id] on its own store under its own name, as every run of the app relies on. */
    private fun agree(flags: ServerFlags, id: String): Boolean = flags.configDir == "$STATE$id" && flags["--instance"] == "sqc-$id"

    /**
     * The id the runs name [install] by (D2), or null — a server in the app's folders the app does not work with, which the list
     * says and offers nothing for (the operator, 2026-12-10: «Say why, offer nothing risky»). Its unit's, when the unit runs the
     * binary of its own folder on its own store under its own name (names that disagree: the runs would act on folders that
     * are not its own — the zoo's handmade group); its container's alike, and only with the app's own `docker` file in its
     * store (a container someone ran by hand has another image and mounts: the app's Docker runs cannot take it over, and a
     * removal would take its roots from under it); a store dir's only when nothing runs it — no unit, container or process —
     * a kept store, never the root a unit of another name runs from ([of] with the box: nor one a unit of its id runs from
     * elsewhere).
     */
    fun of(install: Installation): String? {
        for (unit in install.units) {
            val id = named(unit.id, ".service") ?: continue
            return id.takeIf { unit.exec == "$ROOT$id/current/csqtt-server" && agree(unit.flags, id) }
        }
        for (ctr in install.containers) {
            val id = named(ctr.name, "") ?: continue
            return id.takeIf { agree(ctr.flags, id) && install.stores.any { it.dir == "$STATE$id" && "docker" in it.files } }
        }
        if (install.units.isNotEmpty() || install.containers.isNotEmpty() || install.procs.isNotEmpty()) return null
        return install.stores.firstNotNullOfOrNull { store -> store.dir.removePrefix(STATE).takeIf { store.dir.startsWith(STATE) && valid(it) } }
    }

    /**
     * [of] among the installations of its [box]: a kept store's id only when nothing on the box is named for it or runs from its
     * root — a unit whose --config-dir names another dir is an installation of its own (the zoo's handmade group, vkmis), and
     * so is a server of another name started from the id's folder (the card's review F7); a removal of the store by its id
     * would take that server down.
     */
    fun of(install: Installation, box: List<Installation>): String? = of(install)?.takeIf { id ->
        val root = "$ROOT$id/"
        install.units.isNotEmpty() || install.containers.isNotEmpty() || box.none { other ->
            other.units.any { it.id == "$PREFIX$id.service" || it.exec.startsWith(root) } || other.procs.any { it.exe.startsWith(root) } ||
                other.containers.any { c -> c.name == "$PREFIX$id" || c.mounts.any { (host, _) -> "$host/".startsWith(root) } }
        }
    }

    /** An id the app makes (the Proposer's, 6 hex): any other is a server put in the app's folders by hand. */
    fun ownShape(id: String): Boolean = id.length == 6 && id.all { it in '0'..'9' || it in 'a'..'f' }
}

// SPDX-FileCopyrightText: 2026 SanityProtocol
// SPDX-License-Identifier: PolyForm-Noncommercial-1.0.0
//
// swgPanel on a VPS, as the app sees it (card p3-create-swg; CREATE-NEW-PLAN §3.1): inspect.sh's `swg` check joined with the
// node's csqtt servers the inventory carries. Beside the classification, not in it: a node is a panel's member that HOLDS
// servers, never a server itself, and its servers stay the classifier's installations (a swg-owned one, which Manager gives
// no action). Nothing here asks the panel: the app reads its name for the node from the panel's app API, when it has access.
package com.csqtt.deploy.inspect

/** The parts of swgPanel on the box. */
data class SwgHost(
    /** The panel: bare-metal or Docker; null when none is on the box. */
    val panel: Method?,
    /** systemd's word for a bare one (active, failed…), Docker's for a container (running, exited…); `unknown` with Docker stopped. */
    val panelState: String,
    val node: Method?,
    val nodeState: String,
    /** swgPanel's release, the panel's or else the node's (1.8.12); "" when unread. */
    val version: String,
    /** The panel's address as its installer keeps it (a domain or an IP), its port and its subpath: «Открыть панель». */
    val domain: String,
    val port: Int?,
    val base: String,
    /** The panel a node syncs to (a master's own: its local door, http://127.0.0.1:…). */
    val nodePanelUrl: String,
    /** The node's key for the panel's app API (`GET nodes?key=`), made on the box; "" with no node or no token. */
    val nodeKey: String,
    /** /var/lib/swg-recovery: a conversion between bare-metal and Docker cut off; no install may meet it. */
    val recovery: Boolean,
    /** The node's csqtt servers, as the box runs or keeps them. */
    val servers: List<SwgServer>,
    /** The UDP ports the app opened for csqtt servers on this node. */
    val openedPorts: List<SwgPort>,
    /**
     * No panel here, but the login a removal kept, by the method that kept it: that method's installer keeps it when given no
     * password (KEEP_AUTH); the other method's never sees it.
     */
    val kept: Set<Method> = emptySet(),
    /** acme.sh is on the box (a master's Let's Encrypt brings it; swgPanel's uninstaller leaves it). */
    val acme: Boolean = false,
) {
    enum class Method { BARE, DOCKER }

    /** master = the panel with its own node, host = a panel alone, node = a node of a panel elsewhere. */
    enum class Role { MASTER, HOST, NODE }

    val role: Role? get() = when {
        panel != null && node != null -> Role.MASTER
        panel != null -> Role.HOST
        node != null -> Role.NODE
        else -> null
    }

    val method: Method? get() = panel ?: node

    /** Every part swgPanel has here runs. */
    val running: Boolean get() = (panel == null || panelState in RUNNING) && (node == null || nodeState in RUNNING)

    /** The panel's pages, from what its installer keeps: https://<domain>[:<port>]<base>/; null with no panel or no address. */
    val pagesUrl: String? get() {
        if (panel == null || domain.isEmpty()) return null
        val host = if (':' in domain && !domain.startsWith('[')) "[$domain]" else domain
        val at = port?.takeIf { it != 443 }?.let { ":$it" }.orEmpty()
        return "https://$host$at${base.trimEnd('/')}/"
    }

    /**
     * A port the app opened for a server the box neither runs nor keeps: a CANDIDATE only. The node may not have made a new
     * server yet (the review's R1), so a check closes one only when the panel says the node has no such server (Q3).
     */
    val stalePorts: List<SwgPort> get() = openedPorts.filter { p -> servers.none { it.iface == p.iface } }

    companion object {
        private val RUNNING = setOf("active", "running")
        private const val BARE_STORE = "/opt/swg-csqtt/"
        private val DOCKER_STORES = listOf("/opt/swg-panel-docker/data/node/csqtt/", "/var/lib/swg-noded/csqtt/")

        /** null when the box has no part of swgPanel and the app opened no port on it. */
        fun from(pre: Preflight, inv: Inventory): SwgHost? {
            val f = pre.facts("swg")
            fun method(v: String) = when (v) { "bare" -> Method.BARE; "docker" -> Method.DOCKER; else -> null }
            val host = SwgHost(
                panel = method(f["panel"]), panelState = f["panel_state"], node = method(f["node"]), nodeState = f["node_state"],
                version = f["version"].trim(), domain = f["domain"].trim(), port = f["port"].toIntOrNull()?.takeIf { it in 1..65_535 },
                base = f["base"].trim(), nodePanelUrl = f["panel_url"].trim(),
                nodeKey = f["node_key"].takeIf { it.length == 64 && it.all { c -> c in '0'..'9' || c in 'a'..'f' } }.orEmpty(),
                recovery = f["recovery"] == "1", servers = servers(inv), openedPorts = inv.swgPorts,
                kept = f["kept"].split('+').mapNotNull(::method).toSet(),
                acme = f["acme"] == "1",
            )
            return host.takeIf { it.role != null || it.recovery || it.kept.isNotEmpty() || it.openedPorts.isNotEmpty() }
        }

        /**
         * The node's csqtt servers, one per interface: bare-metal units `swg-csqtt-<iface>` (the port from the running process:
         * the unit's own line keeps `--listen ${SWG_LISTEN}` unexpanded, the review's EK6); a Docker node's csqtt processes in
         * its container (the classifier folds them into one installation, its first's claims: ManagerTest's N5), each by its
         * own `--iface` — the container's other TUN holders are its WireGuard and MASQUE exits (the review's EK1); and the
         * stores a stopped one keeps.
         */
        internal fun servers(inv: Inventory): List<SwgServer> {
            val found = linkedMapOf<String, SwgServer>()
            inv.units.filter { it.id.startsWith("swg-csqtt-") && it.id.endsWith(".service") }.forEach { u ->
                val iface = u.id.removePrefix("swg-csqtt-").removeSuffix(".service")
                val proc = inv.procs.firstOrNull { it.unit == u.id }
                found[iface] = SwgServer(iface, proc?.flags?.udpPort ?: u.flags.udpPort, u.active == "active", proc?.pid ?: u.mainPid?.takeIf { it > 0 })
            }
            val node = inv.containers.filter { it.name == "swg-node" }
            inv.procs.filter { p -> p.container.isNotEmpty() && node.any { it.id.startsWith(p.container) } }.forEach { p ->
                val iface = p.flags["--iface"] ?: return@forEach
                found[iface] = SwgServer(iface, p.flags.udpPort, true, p.pid)
            }
            inv.stores.forEach { s ->
                val iface = (listOf(BARE_STORE) + DOCKER_STORES).firstNotNullOfOrNull { root ->
                    s.dir.takeIf { it.startsWith(root) }?.removePrefix(root)?.substringBefore('/')
                } ?: return@forEach
                if (iface.isNotEmpty() && !iface.startsWith('.') && iface !in found) found[iface] = SwgServer(iface, null, false)
            }
            return found.values.toList()
        }
    }
}

/** A csqtt server of a swgPanel node: its interface, its UDP port where the box shows it, whether it runs, and its process ([pid]: another one after a restart). */
data class SwgServer(val iface: String, val port: Int?, val running: Boolean, val pid: Int? = null)

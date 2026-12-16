// SPDX-FileCopyrightText: 2026 SanityProtocol
// SPDX-License-Identifier: PolyForm-Noncommercial-1.0.0
//
// swgPanel installed by the app (card p3-create-swg; CREATE-NEW-PLAN §1.5, §3.2, §3.3): a master (the panel and its own node)
// or a node of a panel elsewhere, bare-metal or Docker, through swgPanel's own bootstrap.sh (run.sh swg-install), and removed
// through its own uninstaller (swg-uninstall). Here: the plans, a master's proposal, and what stops an install before it runs.
package com.csqtt.deploy.run

import com.csqtt.deploy.bundle.Bundle
import com.csqtt.deploy.inspect.Inventory
import com.csqtt.deploy.inspect.Preflight
import com.csqtt.deploy.inspect.PreflightRules
import com.csqtt.deploy.inspect.SwgHost
import com.csqtt.deploy.ssh.RootRunner
import com.csqtt.deploy.wire.LineCodec
import com.csqtt.deploy.wire.Report
import java.security.SecureRandom
import java.util.Base64

/** A master's inputs (no password: it travels as the plan's secret). */
data class SwgMaster(val address: String, val port: Int, val letsEncrypt: Boolean, val user: String, val nodeName: String,
    val endpoint: String, val docker: Boolean) {
    /** swgPanel's certificate word: Let's Encrypt by name for a domain, by IP for a public address; else its own. */
    val tls: String get() = when {
        !letsEncrypt -> "selfsigned"
        address.any { it.isLetter() } -> "letsencrypt"
        PreflightRules.isPrivate(address) -> "selfsigned"
        else -> "letsencrypt-ip"
    }
}

/** A node's inputs: its panel (the URL nodes dial, the app API's `panel.url`), how the node trusts it, its channel. */
data class SwgNode(val panelUrl: String, val nodeName: String, val endpoint: String, val docker: Boolean, val ref: String,
    /**
     * The sha256 of the panel's certificate when the app trusts it by a pin (the code's `k`); "" for a CA's; null when the app
     * does not know it (a panel it reaches through its own box): the node's installer trusts it as by hand (a CA's, or the
     * self-signed one it meets first).
     */
    val pin: String? = "")

/** What stops an install before it runs, each with its detail (the app words them). */
enum class SwgStop { OS, ARCH, DECLARATIVE, NO_SYSTEMD, SWG_PRESENT, RECOVERY, UNREACHABLE, DOCKER_FLAVOUR }

object SwgInstall {
    /** The release channel: swgPanel's releases carry no tags (a node joins at its panel's channel). */
    const val MAIN = "main"

    /**
     * A master's user over a login a removal kept: the installers then read the kept login's own user, as by hand (and
     * rewrite a bare `admin` they are given with no kept login, which is why the form refuses it typed).
     */
    const val KEPT_USER = "admin"

    /** The hosts an install fetches from: its bootstrap (raw) and the repository it clones. */
    val REACH = listOf("raw.githubusercontent.com", "github.com")

    /** [REACH], and for Docker the registry its images come from (the review's EK13). */
    fun reach(docker: Boolean): List<String> = if (docker) REACH + "ghcr.io" else REACH

    private val SAFE_PASS = ('a'..'z') + ('A'..'Z') + ('0'..'9') - setOf('l', 'I', 'O', '0', '1')

    fun masterPlan(m: SwgMaster, password: String, again: Boolean = false): RunPlan = RunPlan("swg-install", linkedMapOf(
        "role" to "master", "method" to method(m.docker), "ref" to MAIN, "domain" to m.address, "port" to m.port.toString(),
        "tls" to m.tls, "user" to m.user, "node_name" to m.nodeName, "endpoint" to m.endpoint,
        // run_recheck's: the panel's port, free when the run starts — but a retry's own half-installed panel may hold it
        // (the verify's V-ek-1)
        "ports" to if (again) "" else m.port.toString(),
    ), mapOf("pass" to password))

    fun nodePlan(n: SwgNode, token: String): RunPlan = RunPlan("swg-install", linkedMapOf(
        "role" to "node", "method" to method(n.docker), "ref" to n.ref.ifEmpty { MAIN }, "panel_url" to n.panelUrl,
        "node_name" to n.nodeName, "endpoint" to n.endpoint,
        // a pinned panel: no CA check, this certificate only; a CA's: verified (the installers' own pair of settings)
        "verify" to when { n.pin == null -> ""; n.pin.isEmpty() -> "yes"; else -> "no" }, "fp" to n.pin.orEmpty(),
    ), mapOf("token" to token))

    /** swgPanel's uninstaller over every swg component; [keepData] keeps the panel's users, peers and nodes for a later install. */
    fun uninstallPlan(keepData: Boolean): RunPlan =
        RunPlan("swg-uninstall", linkedMapOf("ref" to MAIN, "keep_data" to if (keepData) "1" else "0"))

    private fun method(docker: Boolean) = if (docker) "docker" else "bare"

    /**
     * A master's proposal (§3.3): the address the app reached the box by, the panel's port (443, else 8443, else the first free
     * above: a busy port gives "installed, not running"), Let's Encrypt when TCP 80 is free, `admin` and three digits (the
     * installer rewrites a bare `admin` anyway), the node's name from the VPS's, and the address its clients dial.
     */
    fun proposeMaster(pre: Preflight, inv: Inventory, sshHost: String, vpsName: String, docker: Boolean = false,
        random: java.util.Random = SecureRandom()): SwgMaster {
        // run_recheck refuses a port any socket holds, UDP too (a WireGuard on 443: the review's EK7); 8444 and 8445 are
        // swgPanel's own subscription and console ports (EK8)
        val busy = inv.listens.mapNotNull { it.port }.toSet()
        val port = (listOf(443, 8443) + (8446..8499)).first { it !in busy }
        return SwgMaster(address = sshHost, port = port, letsEncrypt = pre.facts("port80")["holder"].isEmpty(),
            user = "admin" + (100 + random.nextInt(900)), nodeName = nodeName(vpsName, sshHost),
            endpoint = CreateRun.publicAddress(pre, sshHost), docker = docker)
    }

    /** A new password for a master's panel: three groups of four, none of the letters read alike (it is typed in a browser). */
    fun password(random: java.util.Random = SecureRandom()): String =
        (1..3).joinToString("-") { String(CharArray(4) { SAFE_PASS[random.nextInt(SAFE_PASS.size)] }) }

    /**
     * A node's name the installers take (`v_name`: ASCII letters, digits, `-`, `_`; 40 at most — the panel takes any script,
     * the installers do not, and name the node after the box's hostname otherwise: the review's EK5): Russian transliterated.
     */
    fun nodeName(vpsName: String, fallback: String = "node"): String {
        fun clean(s: String) = s.trim().lowercase().map { TRANSLIT[it] ?: if (it.isWhitespace()) "_" else it.toString() }.joinToString("")
            .filter { it in 'a'..'z' || it in '0'..'9' || it == '-' || it == '_' }
            .take(40).takeIf { n -> n.any { it.isLetterOrDigit() } }.orEmpty()
        // (a VPS named by its address keeps the address's shape: 157-228-66-67, never 1572286667 — the verify's EK12)
        return clean(vpsName.replace('.', '-')).ifEmpty { clean(fallback.replace('.', '-')) }.ifEmpty { "node" }
    }

    /** A name the installers take as it is. */
    fun nodeNameOk(name: String): Boolean = name.length in 1..40 && name.all { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it == '-' || it == '_' }

    private val TRANSLIT: Map<Char, String> = ("а a б b в v г g д d е e ё e ж zh з z и i й y к k л l м m н n о o п p р r с s т t у u " +
        "ф f х kh ц ts ч ch ш sh щ shch ъ - ы y ь - э e ю yu я ya").split(' ').chunked(2).associate { (c, l) -> c[0] to l.replace("-", "") }

    /**
     * What stops an install here (§1.5 «Checked before anything runs»): a system swgPanel is not tested on (Debian 11+, Ubuntu
     * 20.04+, amd64 or arm64; swgPanel itself checks none of it), a declarative or systemd-less box, any part of swgPanel
     * already here (an install is offered only on a box with none — but [again], «Повторить» of the app's own install that did
     * not finish, goes over what it left: the installers finish what they began, the review's EK3), a conversion left cut off,
     * GitHub out of reach, and, for Docker, its registry and a flavour its compose does not run.
     */
    fun stops(pre: Preflight, host: SwgHost?, docker: Boolean, again: Boolean = false): List<Pair<SwgStop, String>> {
        val out = mutableListOf<Pair<SwgStop, String>>()
        val os = pre.facts("os")
        val v = os["version"].split('.').map { it.toIntOrNull() ?: 0 }
        val major = v.getOrElse(0) { 0 }
        val okOs = when (os["id"]) {
            "debian" -> os["version"].isNotEmpty() && major >= 11
            "ubuntu" -> major > 20 || (major == 20 && v.getOrElse(1) { 0 } >= 4)
            else -> false
        }
        if (!okOs) out += SwgStop.OS to os["name"].ifEmpty { "${os["id"]} ${os["version"]}".trim() }
        pre.facts("arch")["machine"].let { if (it != "x86_64" && it != "aarch64") out += SwgStop.ARCH to it }
        pre.facts("declarative").let { if (it["kind"].isNotEmpty() || it["etc_ro"] == "1") out += SwgStop.DECLARATIVE to it["kind"] }
        if (pre.facts("init")["systemd"] != "1") out += SwgStop.NO_SYSTEMD to pre.facts("init")["pid1"]
        if (!again) host?.role?.let { out += SwgStop.SWG_PRESENT to it.name.lowercase() }
        if (host?.recovery == true) out += SwgStop.RECOVERY to "/var/lib/swg-recovery"
        val hosts = reach(docker)
        pre.reach.filter { it["host"] in hosts && (it["dns"] == "0" || it["https"] == "failed") }.forEach { out += SwgStop.UNREACHABLE to it["host"] }
        if (docker) pre.facts("docker").let {
            if (it["flavour"] == "snap" || it["flavour"] == "podman" || it["rootless"] == "1") {
                out += SwgStop.DOCKER_FLAVOUR to if (it["rootless"] == "1") "rootless" else it["flavour"]
            }
        }
        return out
    }
}

/** What a panel's app API answered through the box (run.sh swg-api): its HTTP status and body; or why no call was made. */
sealed interface SwgRelayed {
    data class Answer(val status: Int, val body: String) : SwgRelayed
    data class Failed(val reason: String) : SwgRelayed
}

/** The quick verbs of run.sh for swgPanel on the box, as root: no run, no log. */
object SwgBox {
    private fun script(pre: String = ""): ByteArray = Bundle.bytes("lib/marker.sh") + pre.toByteArray() + Bundle.bytes("run.sh")

    private fun lines(text: String): List<List<String>>? =
        (LineCodec.parse(text) as? Report.Complete)?.lines?.filter { it.kind == "SWG" }?.map { it.fields }

    /** A one-time code from the panel on this box (its own swg-app-code), or the reason there is none. */
    fun code(root: RootRunner): Result<String> {
        val out = root.runScript(script(), listOf("swg-code"), 60_000)
        val l = lines(out.stdoutText) ?: return Result.failure(IllegalStateException("swg-code gave no report (exit ${out.exitStatus})"))
        l.firstOrNull { it.firstOrNull() == "code" }?.getOrNull(1)?.takeIf { it.startsWith("swga1_") }?.let { return Result.success(it) }
        return Result.failure(IllegalStateException(l.firstOrNull { it.firstOrNull() == "error" }?.getOrNull(1) ?: "no code"))
    }

    /** One app-API call at the local door of the panel on this box; the token and the body travel in the script's text. */
    fun api(root: RootRunner, token: String, method: String, path: String, body: String = ""): SwgRelayed {
        require(method == "GET" || method == "POST") { method }
        require('\n' !in token && '\n' !in path) { "one line each" }
        val input = Base64.getEncoder().encodeToString("$token\n$method\n$path\n$body".toByteArray(Charsets.UTF_8))
        val out = root.runScript(script("SWG_API_IN=$input\n"), listOf("swg-api"), 60_000)
        val l = lines(out.stdoutText) ?: return SwgRelayed.Failed("the relay gave no report (exit ${out.exitStatus})")
        l.firstOrNull { it.firstOrNull() == "error" }?.let { return SwgRelayed.Failed(it.getOrElse(1) { "" }) }
        val status = l.firstOrNull { it.firstOrNull() == "http" }?.getOrNull(1)?.toIntOrNull() ?: return SwgRelayed.Failed("no status")
        val text = l.firstOrNull { it.firstOrNull() == "body" }?.getOrNull(1).orEmpty()
        return SwgRelayed.Answer(status, runCatching { String(Base64.getDecoder().decode(text), Charsets.UTF_8) }.getOrDefault(""))
    }

    /** Opens a server's UDP port where the box's firewall would drop it: `ufw`, `firewalld`, `none`, or `manual` (iptables). */
    fun fwOpen(root: RootRunner, iface: String, port: Int): Result<String> = fw(root, listOf("fw-open", iface, port.toString()))

    /** Closes the ports the app opened for these servers (the check found them gone from the node). */
    fun fwClose(root: RootRunner, ifaces: List<String>): Result<String> = fw(root, listOf("fw-close") + ifaces)

    private fun fw(root: RootRunner, args: List<String>): Result<String> {
        val out = root.runScript(script(), args, 60_000)
        val l = lines(out.stdoutText) ?: return Result.failure(IllegalStateException("${args[0]} gave no report (exit ${out.exitStatus})"))
        l.firstOrNull { it.firstOrNull() == "error" }?.let { return Result.failure(IllegalStateException(it.getOrElse(1) { "" })) }
        return Result.success(l.firstOrNull { it.firstOrNull() == "fw" }?.getOrNull(1).orEmpty())
    }
}

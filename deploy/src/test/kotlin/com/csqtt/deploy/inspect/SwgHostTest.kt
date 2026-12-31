// SPDX-FileCopyrightText: 2026 SanityProtocol
// SPDX-License-Identifier: PolyForm-Noncommercial-1.0.0
package com.csqtt.deploy.inspect

import com.csqtt.deploy.bundle.Bundle
import com.csqtt.deploy.wire.LineCodec
import com.csqtt.deploy.wire.Report
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** swgPanel on a box (card p3-create-swg; CREATE-NEW-PLAN §3.1): inspect.sh's `swg` check, and the host view made of it. */
class SwgHostTest {
    private fun report(vararg lines: String): List<com.csqtt.deploy.wire.Line> {
        val text = lines.joinToString("") { "CSQTT_$it\n" } + "CSQTT_END|${lines.size}\n"
        return (LineCodec.parse(text) as Report.Complete).lines
    }

    private fun host(vararg lines: String): SwgHost? = report(*lines).let { SwgHost.from(Preflight.from(it), Inventory.from(it)) }

    private fun swg(panel: String = "", pstate: String = "", node: String = "", nstate: String = "", domain: String = "", port: String = "",
        base: String = "", url: String = "", key: String = "", rec: String = "0", kept: String = "", acme: String = "0") =
        "PRE|swg|panel=$panel|panel_state=$pstate|node=$node|node_state=$nstate|version=1.8.12|domain=$domain|port=$port|base=$base|" +
            "panel_url=$url|node_key=$key|recovery=$rec|kept=$kept|acme=$acme"

    private val key = "a".repeat(64)

    @Test
    fun theRoleIsWhichPartsAreHere() {
        val master = host(swg("bare", "active", "bare", "active", "203.0.113.77", "443", url = "http://127.0.0.1:8088", key = key))!!
        assertEquals(SwgHost.Role.MASTER, master.role)
        assertEquals(SwgHost.Method.BARE, master.method)
        assertTrue(master.running)
        assertEquals("https://203.0.113.77/", master.pagesUrl)
        assertEquals(key, master.nodeKey)
        val panelOnly = host(swg("docker", "running", domain = "panel.example.net", port = "8443", base = "/swg"))!!
        assertEquals(SwgHost.Role.HOST, panelOnly.role)
        assertEquals("https://panel.example.net:8443/swg/", panelOnly.pagesUrl)
        val node = host(swg(node = "docker", nstate = "exited", url = "https://panel.example.net", key = key))!!
        assertEquals(SwgHost.Role.NODE to SwgHost.Method.DOCKER, node.role to node.method)
        assertFalse(node.running)
        assertNull(node.pagesUrl)
        // nothing of swg, nothing opened: no host at all; a conversion cut off still counts
        assertNull(host(swg()))
        assertEquals(true, host(swg(rec = "1"))?.recovery)
        // a key that is not a sha256 is no key
        assertEquals("", host(swg(node = "bare", key = "zz"))!!.nodeKey)
        // a removal that kept the panel's login: no swgPanel here, but a later install keeps that login (the review's R7)
        val kept = host(swg(kept = "docker"))!!
        assertNull(kept.role)
        assertEquals(setOf(SwgHost.Method.DOCKER), kept.kept)
        assertEquals(setOf(SwgHost.Method.BARE, SwgHost.Method.DOCKER), host(swg(kept = "bare+docker"))!!.kept)
        assertTrue(host(swg("bare", "active", "bare", "active", acme = "1"))!!.acme)
        assertFalse(master.acme || master.kept.isNotEmpty())
    }

    @Test
    fun aNodesServersComeFromItsUnitsItsContainerAndItsStores() {
        val bare = host(swg("bare", "active", "bare", "active"),
            "INV|unit|id=swg-csqtt-csqtt0.service|load=loaded|active=active|sub=running|result=success|status=0|restarts=0|pid=9|" +
                "file_state=enabled|fragment=/etc/systemd/system/swg-csqtt-csqtt0.service|exec=/opt/swg-csqtt/csqtt0/csqtt|exec_ok=1|" +
                // systemd keeps the unit's line as written; the running process has it expanded (the review's EK6)
                "flags=--listen \${SWG_LISTEN} --config-dir /opt/swg-csqtt/csqtt0 --iface csqtt0|pre=|pre_status=|env=",
            "INV|proc|pid=9|exe=/opt/swg-csqtt/csqtt0/csqtt|deleted=0|comm=csqtt|unit=swg-csqtt-csqtt0.service|ctr=|tun=csqtt0|sha=|" +
                "flags=--listen 0.0.0.0:56002 --config-dir /opt/swg-csqtt/csqtt0 --iface csqtt0",
            "INV|store|dir=/opt/swg-csqtt/csqtt0|files=csqtt.db|lock=held|schema=|env_keys=|public_ip=|domain=",
            // a server stopped in the panel keeps its store; the shared binaries' directory is no server
            "INV|store|dir=/opt/swg-csqtt/csqtt4|files=csqtt.db|lock=none|schema=|env_keys=|public_ip=|domain=",
            "INV|store|dir=/opt/swg-csqtt/.bin|files=csqtt.db|lock=none|schema=|env_keys=|public_ip=|domain=")!!
        assertEquals(listOf(SwgServer("csqtt0", 56002, true, 9), SwgServer("csqtt4", null, false)), bare.servers)
        // a Docker node: the classifier folds its servers into one installation; here each csqtt process is one, by its own
        // --iface (swg-noded's _csqtt_argv); the container's AmneziaWG (amneziawg-go awg0) holds a TUN and is none (EK1)
        val docker = host(swg(node = "docker", nstate = "running"),
            "INV|ctr|id=0123456789ab|name=swg-node|image=swg-node:1.8|state=running|pid=80|restarts=0|exit=0|policy=always|net=host|labels=|flags=|mounts=|runtime=docker",
            "INV|proc|pid=81|exe=/usr/local/bin/csqtt-swg|deleted=0|comm=csqtt-swg|unit=|ctr=0123456789ab|tun=csqtt3|sha=|flags=--listen 0.0.0.0:56012 --desired /a --iface csqtt3",
            "INV|proc|pid=82|exe=/usr/local/bin/csqtt-swg|deleted=0|comm=csqtt-swg|unit=|ctr=0123456789ab|tun=csqtt1|sha=|flags=--listen 0.0.0.0:46000 --desired /b --iface csqtt1",
            "INV|proc|pid=83|exe=/usr/local/bin/amneziawg-go|deleted=0|comm=amneziawg-go|unit=|ctr=0123456789ab|tun=awg0|sha=|flags=",
            "INV|store|dir=/opt/swg-panel-docker/data/node/csqtt/csqtt3|files=csqtt.db|lock=held|schema=|env_keys=|public_ip=|domain=")!!
        assertEquals(listOf(SwgServer("csqtt3", 56012, true, 81), SwgServer("csqtt1", 46000, true, 82)), docker.servers)
    }

    @Test
    fun aPortTheAppOpenedForAServerTheNodeNoLongerHasIsStale() {
        val h = host(swg("bare", "active", "bare", "active"),
            "INV|unit|id=swg-csqtt-csqtt0.service|load=loaded|active=active|sub=running|result=success|status=0|restarts=0|pid=9|" +
                "file_state=enabled|fragment=x|exec=x|exec_ok=1|flags=--listen 0.0.0.0:56002|pre=|pre_status=|env=",
            "INV|swgport|iface=csqtt0|port=56002|fw=ufw",
            "INV|swgport|iface=csqtt2|port=56004|fw=firewalld")!!
        assertEquals(listOf(SwgPort("csqtt2", 56004, "firewalld")), h.stalePorts)
        // swgPanel removed by hand, a port of ours left: the host is still seen, so the check can close it
        assertEquals(listOf("csqtt9"), host(swg(), "INV|swgport|iface=csqtt9|port=56009|fw=ufw")!!.stalePorts.map { it.iface })
    }

    // ---- inspect.sh's pre_swg, run in a fake root -------------------------------------------------------------------------

    private fun sha(s: String) = MessageDigest.getInstance("SHA-256").digest(s.toByteArray()).joinToString("") { "%02x".format(it) }

    private fun runPreSwg(root: File): String {
        val inspect = Bundle.bytes("inspect.sh").toString(Charsets.UTF_8)
        var body = "swg_conf() {" + inspect.substringAfter("\nswg_conf() {").substringBefore("\npre_priv\n")
        for (p in listOf("/etc/swg-panel", "/etc/swg-agent", "/opt/swg-panel-docker", "/etc/systemd/system", "/opt/swg-panel/",
            "/opt/swg-noded/", "/var/lib/swg-recovery", "/var/lib/sanityprotocol", "/root/.acme.sh")) body = body.replace(p, root.path + p)
        val sh = File(root, "t.sh")
        sh.writeText(Bundle.bytes("lib/marker.sh").toString(Charsets.UTF_8) +
            "have() { command -v \"\$1\" >/dev/null 2>&1; }\nreadf() { [ -r \"\$1\" ] && head -n 1 \"\$1\" 2>/dev/null || true; }\n" +
            "tmo() { \"\$@\"; }\ndocker_live() { return 1; }\nsystemctl() { echo active; }\n" + body + "\npre_swg\ninv_swgports\ncsqtt_end\n")
        val proc = ProcessBuilder("sh", sh.path).redirectErrorStream(true).start()
        assertTrue(proc.waitFor(30, TimeUnit.SECONDS))
        return proc.inputStream.bufferedReader().readText()
    }

    private fun facts(out: String): Facts =
        Preflight.from((LineCodec.parse(out) as Report.Complete).lines).facts("swg")

    @Test
    fun theBoxSaysWhatRunsAndNeverItsTokens() {
        val root = kotlin.io.path.createTempDirectory("swg-root").toFile()
        try {
            fun put(path: String, text: String) = File(root, path).apply { parentFile.mkdirs(); writeText(text) }
            put("etc/swg-panel/install.conf", "ROLE_SEL=master\nPANEL_DOMAIN=\"203.0.113.77\"\nPORT=443\nLOCAL_PORT=8088\nPANEL_BASE=\nCF_TOKEN=cf-secret-1\n")
            put("etc/systemd/system/swg-panel-server.service", "[Unit]\n")
            put("etc/systemd/system/swg-noded.service", "[Unit]\n")
            put("etc/swg-agent/config.json", "{\"panel\": {\"url\": \"http://127.0.0.1:8088\", \"token\": \"tok-abc\", \"verify\": false}}\n")
            put("opt/swg-panel/VERSION", "1.8.12\n")
            put("var/lib/sanityprotocol/swg-ports", "csqtt0 56002 ufw -\n")
            val out = runPreSwg(root)
            val f = facts(out)
            assertEquals("bare" to "bare", f["panel"] to f["node"])
            assertEquals("active", f["panel_state"])
            assertEquals(Triple("203.0.113.77", "443", "1.8.12"), Triple(f["domain"], f["port"], f["version"]))
            assertEquals("http://127.0.0.1:8088", f["panel_url"])
            // the panel's own formula (swg-panel-server `_app_node_key`), over the token's sha256 made on the box
            assertEquals(sha("swg-app-node\u0000" + sha("tok-abc")), f["node_key"])
            assertTrue("CSQTT_INV|swgport|iface=csqtt0|port=56002|fw=ufw" in out, out)
            // never the token, its own sha256 (the node's signing key) or the Cloudflare token beside the address
            for (secret in listOf("tok-abc", sha("tok-abc"), "cf-secret-1")) assertFalse(secret in out, out)
            assertEquals("" to "0", f["kept"] to f["acme"])
            // removed with «Оставить данные панели»: the units go, install.conf and the login stay — no swgPanel, a kept
            // login (the review's ES4); acme.sh, which the uninstaller leaves, is said
            File(root, "etc/systemd/system").deleteRecursively()
            put("etc/swg-panel/auth", "admin373:pbkdf2_sha256\$x\n")
            put("root/.acme.sh/acme.sh", "#!/bin/sh\n")
            val kept = facts(runPreSwg(root))
            assertEquals("" to "", kept["panel"] to kept["node"])
            assertEquals("bare" to "1", kept["kept"] to kept["acme"])
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun aDockerNodeIsReadFromWhatItLearnedAndAPanelAloneHasNoNode() {
        val root = kotlin.io.path.createTempDirectory("swg-root").toFile()
        try {
            fun put(path: String, text: String) = File(root, path).apply { parentFile.mkdirs(); writeText(text) }
            put("opt/swg-panel-docker/.env", "NODE_TOKEN=tok-env\nPANEL_URL=https://panel.example.net\nTLS_VERIFY=yes\n")
            put("opt/swg-panel-docker/docker-compose.yml", "services: {}\n")
            // what the node learned overrides its .env (bootstrap.sh _salv_learned)
            put("opt/swg-panel-docker/data/node/panel-token", "tok-learned\n")
            var f = facts(runPreSwg(root))
            assertEquals("" to "docker", f["panel"] to f["node"])
            assertEquals("unknown", f["node_state"])
            assertEquals("https://panel.example.net", f["panel_url"])
            assertEquals(sha("swg-app-node\u0000" + sha("tok-learned")), f["node_key"])
            // a panel-only deployment: the placeholder token is no node
            File(root, "opt/swg-panel-docker/data").deleteRecursively()
            // install-docker.sh writes its .env lines with a comment after the value
            put("opt/swg-panel-docker/.env", "PANEL_PASSWORD=x\nPANEL_DOMAIN=panel.example.net   # the panel's address\nPANEL_PORT=8443   # host-published\nNODE_TOKEN=set-in-nodes-screen\n")
            // convert.sh's marker is a file (the review's ES7)
            put("var/lib/swg-recovery", "STEP=convert\n")
            f = facts(runPreSwg(root))
            assertEquals("docker" to "", f["panel"] to f["node"])
            assertEquals("panel.example.net" to "8443", f["domain"] to f["port"])
            assertEquals("" to "1", f["node_key"] to f["recovery"])
            // a node-only deployment with Docker stopped: its .env's placeholder password is no panel (the review's ES8)
            put("opt/swg-panel-docker/.env", "PANEL_PASSWORD=unused-on-node-only\nNODE_TOKEN=tok-env\nPANEL_URL=https://panel.example.net\n")
            f = facts(runPreSwg(root))
            assertEquals("" to "docker", f["panel"] to f["node"])
            // removed with «Оставить данные панели»: the compose file goes, the data and the login stay — no swgPanel, a login
            // Docker's installer keeps (V-es-1: no compose file is a kept deployment, never one to read as installed; V-es-2)
            File(root, "opt/swg-panel-docker/docker-compose.yml").delete()
            put("opt/swg-panel-docker/data/etc/auth", "admin373:pbkdf2_sha256\$x\n")
            f = facts(runPreSwg(root))
            assertEquals(Triple("", "", "docker"), Triple(f["panel"], f["node"], f["kept"]))
        } finally {
            root.deleteRecursively()
        }
    }
}

// kotlin.test's order (the condition first) over JUnit's
private fun assertTrue(condition: Boolean, message: String = "") = org.junit.Assert.assertTrue(message, condition)
private fun assertFalse(condition: Boolean, message: String = "") = org.junit.Assert.assertFalse(message, condition)

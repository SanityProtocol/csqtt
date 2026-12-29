package com.csqtt.client

import com.csqtt.deploy.inspect.ServerTitle
import com.csqtt.deploy.inspect.SwgHost
import com.csqtt.deploy.inspect.SwgServer
import com.csqtt.deploy.run.SwgRelayed
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.security.MessageDigest
import java.security.cert.X509Certificate
import java.util.Base64
import javax.net.ssl.HostnameVerifier
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.HttpsURLConnection.getDefaultHostnameVerifier
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager

/**
 * swgPanel's app API, as the phone uses it (card p3-create-swg; CREATE-NEW-PLAN §2, the panel's API.md «The CSQTT app's
 * API»): the panels the app has access to ([SwgPanel]), how one is reached ([SwgWay]: its local door through a VPS the
 * app is root on, else HTTPS from the phone), the calls and their answers ([SwgApi]), a panel's one-time code
 * ([SwgCode]), and what a device answer becomes on the phone ([SwgDevice]: a csqtt:// link, the importer's own).
 */

/**
 * A panel the app has access to: [id] is `vps:<index>` for one on a VPS the app is root on (reached through it: no address
 * or trust kept, the inspection reads its address) or its address for one elsewhere, with [pin] the sha256 of its
 * certificate ("" = a CA's). [token]: the app's own (`swgat_…`), never in a backup.
 */
internal data class SwgPanel(val id: String, val token: String, val vps: Int? = null, val url: String = "", val pin: String = "") {
    companion object {
        /** [url]: the URL its nodes dial (its answers' `panel.url`): how a node of it on another VPS is matched to it. */
        fun onVps(vps: Int, token: String, url: String = "") = SwgPanel("vps:$vps", token, vps = vps, url = url.trimEnd('/'))
        fun remote(url: String, pin: String, token: String) = SwgPanel(url.trimEnd('/'), token, url = url.trimEnd('/'), pin = pin)
    }
}

internal object SwgPanels {
    fun encode(panels: List<SwgPanel>): String = JSONArray(panels.map { p ->
        JSONObject().put("id", p.id).put("token", p.token).put("url", p.url).put("pin", p.pin).apply { p.vps?.let { put("vps", it) } }
    }).toString()

    fun decode(text: String?): List<SwgPanel> = runCatching {
        val a = JSONArray(text ?: return emptyList())
        (0 until a.length()).mapNotNull { i ->
            val o = a.optJSONObject(i) ?: return@mapNotNull null
            SwgPanel(o.optString("id"), o.optString("token"), if (o.has("vps")) o.optInt("vps") else null, o.optString("url"), o.optString("pin"))
                .takeIf { it.id.isNotEmpty() && it.token.isNotEmpty() }
        }
    }.getOrDefault(emptyList())

    /**
     * This app install's id for the panels (`install` of `pair`: one record per phone), made from the tunnel's device key —
     * made once, never exported, in no backup — so nothing new is stored and no panel ever sees the key itself.
     */
    fun installId(deviceKey: String): String = sha256Hex("swg-app-install\u0000$deviceKey".toByteArray()).take(32)

    /** The phone's name as a panel lists it: «Приложение добавлено: Pixel 8». */
    fun label(maker: String = android.os.Build.MANUFACTURER.orEmpty(), model: String = android.os.Build.MODEL.orEmpty()): String =
        (if (model.startsWith(maker, ignoreCase = true)) model else "$maker $model").trim().take(60).ifBlank { "CSQTT" }
}

/** The server a profile was made from: its panel (`vps:<i>` or the address), its node, its interface. */
internal data class SwgRef(val panel: String, val node: String, val iface: String) {
    fun encode(): String = listOf(panel, node, iface).joinToString("|")

    companion object {
        fun parse(text: String): SwgRef? = text.split('|').takeIf { it.size == 3 && it.all(String::isNotEmpty) }?.let { SwgRef(it[0], it[1], it[2]) }
    }
}

/** How a panel is reached: through VPS [vps] (its door, root's relay), or HTTPS to [url] trusting a CA, else exactly [pin]. */
internal sealed interface SwgWay {
    data class OnBox(val vps: Int, val relay: (token: String, method: String, path: String, body: String) -> SwgRelayed) : SwgWay
    data class Https(val url: String, val pin: String) : SwgWay
}

/** A panel's answer: its data, a refusal by code, a panel too old for the app, no answer, or a certificate that changed. */
internal sealed interface SwgAnswer {
    /** [byPin]: the phone let the panel in by its pinned leaf, no CA vouching for it (HTTPS only). */
    data class Ok(val version: String, val url: String, val data: JSONObject, val byPin: Boolean = false) : SwgAnswer
    data class Refused(val status: Int, val code: String, val error: String, val field: String = "", val why: String = "",
        val synced: Boolean = false) : SwgAnswer
    /** 401 or 404 with no `panel` in it: a panel before 1.8.12 (API.md), or not a panel at all. */
    data object TooOld : SwgAnswer
    /** [unsent]: the panel was not reached at all, so it took nothing; else a call may have landed and its answer been lost. */
    data class Unreachable(val reason: String, val unsent: Boolean = false) : SwgAnswer
    data object CertificateChanged : SwgAnswer
}

internal object SwgApi {
    private const val TIMEOUT_MS = 20_000

    fun call(way: SwgWay, token: String, method: String, path: String, body: JSONObject? = null): SwgAnswer {
        val text = body?.toString().orEmpty()
        val (status, answer) = when (way) {
            is SwgWay.OnBox -> when (val r = way.relay(token, method, path, text)) {
                is SwgRelayed.Answer -> r.status to r.body
                is SwgRelayed.Failed -> return SwgAnswer.Unreachable(r.reason)
            }
            is SwgWay.Https -> when (val r = https(way, token, method, path, text)) {
                is Raw.Got -> return read(r.status, r.text).let { if (it is SwgAnswer.Ok) it.copy(byPin = r.byPin) else it }
                is Raw.Failed -> return r.answer
            }
        }
        return read(status, answer)
    }

    /** The answer by the API's shape (API.md): `{ok, panel, data}`, or a refusal `{ok: false, panel, code, field?, error}`. */
    internal fun read(status: Int, text: String): SwgAnswer {
        val json = runCatching { JSONObject(text) }.getOrNull()
        val panel = json?.optJSONObject("panel")
        if (panel == null) {
            return if (status == 401 || status == 404) SwgAnswer.TooOld
            else SwgAnswer.Refused(status, json?.optString("code").orEmpty().ifEmpty { "http_$status" }, json?.optString("error").orEmpty())
        }
        if (status == 200 && json.optBoolean("ok")) {
            return SwgAnswer.Ok(panel.optString("version"), panel.optString("url"), json.optJSONObject("data") ?: JSONObject())
        }
        return SwgAnswer.Refused(status, json.optString("code"), json.optString("error"), json.optString("field"), json.optString("why"),
            json.optBoolean("synced"))
    }

    private sealed interface Raw {
        data class Got(val status: Int, val text: String, val byPin: Boolean = false) : Raw
        data class Failed(val answer: SwgAnswer) : Raw
    }

    /** One call from the phone: TLS by a CA first, else exactly the pinned leaf (no first-use trust: the code carries `k`). */
    private fun https(way: SwgWay.Https, token: String, method: String, path: String, body: String): Raw {
        val url = runCatching { URL(way.url.trimEnd('/') + "/api/app/v1/" + path) }.getOrElse { return Raw.Failed(SwgAnswer.Unreachable("bad panel address")) }
        if (url.protocol != "https") return Raw.Failed(SwgAnswer.Unreachable("the panel is not on HTTPS"))
        val trust = PinTrust(way.pin)
        var c: HttpURLConnection? = null
        return try {
            c = TunnelDial.connect(url, TunnelDial.PANEL, refused = { trust.refused }) {
                (this as HttpsURLConnection).sslSocketFactory = SSLContext.getInstance("TLS").apply { init(null, arrayOf(trust), null) }.socketFactory
                hostnameVerifier = HostnameVerifier { host, session -> trust.byPin || getDefaultHostnameVerifier().verify(host, session) }
                connectTimeout = TIMEOUT_MS
                readTimeout = TIMEOUT_MS
                instanceFollowRedirects = false
                useCaches = false
                requestMethod = method
                setRequestProperty("User-Agent", "csqtt-app")
                if (token.isNotEmpty()) setRequestProperty("Authorization", "Bearer $token")
                if (method == "POST") {
                    doOutput = true
                    setRequestProperty("Content-Type", "application/json")
                }
            }
            if (method == "POST") c.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            val code = c.responseCode
            val stream = if (code in 200..299) c.inputStream else c.errorStream
            Raw.Got(code, stream?.bufferedReader()?.use { it.readText() }.orEmpty(), trust.byPin)
        } catch (e: Exception) {
            Raw.Failed(if (trust.refused) SwgAnswer.CertificateChanged else SwgAnswer.Unreachable(e.message ?: e.javaClass.simpleName, unsent = c == null))
        } finally {
            runCatching { c?.disconnect() }
        }
    }

    /** The system's CAs, else the leaf whose sha256 is [pin]; [byPin] says which one let it in, [refused] that neither did. */
    private class PinTrust(private val pin: String) : X509TrustManager {
        private val system = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply { init(null as java.security.KeyStore?) }
            .trustManagers.filterIsInstance<X509TrustManager>().first()
        @Volatile var byPin = false
        @Volatile var refused = false

        override fun checkServerTrusted(chain: Array<out X509Certificate>, authType: String) {
            // (one check for each way tried: what an earlier one found is not this one's)
            byPin = false
            try {
                system.checkServerTrusted(chain, authType)
            } catch (e: Exception) {
                val leaf = chain.firstOrNull()
                if (pin.isNotEmpty() && leaf != null && sha256Hex(leaf.encoded).equals(pin, ignoreCase = true)) {
                    byPin = true
                    return
                }
                refused = true
                throw e
            }
        }

        override fun checkClientTrusted(chain: Array<out X509Certificate>, authType: String) = throw UnsupportedOperationException()
        override fun getAcceptedIssuers(): Array<X509Certificate> = system.acceptedIssuers
    }

    // ---- the calls (API.md's table) ---------------------------------------------------------------------------------------

    fun pair(way: SwgWay, code: String, install: String, label: String): SwgAnswer =
        call(way, "", "POST", "pair", JSONObject().put("code", code).put("install", install).put("label", label))

    fun nodeByKey(way: SwgWay, token: String, key: String): SwgAnswer = call(way, token, "GET", "nodes?key=$key")

    fun node(way: SwgWay, token: String, id: String): SwgAnswer = call(way, token, "GET", "nodes/${seg(id)}")

    fun addNode(way: SwgWay, token: String, name: String, vps: String, endpoint: String): SwgAnswer =
        call(way, token, "POST", "nodes", JSONObject().put("name", name).put("vps", vps).put("endpoint_host", endpoint))

    fun deleteNode(way: SwgWay, token: String, id: String): SwgAnswer = call(way, token, "POST", "nodes/${seg(id)}/delete", JSONObject())

    fun defaults(way: SwgWay, token: String, node: String): SwgAnswer = call(way, token, "GET", "nodes/${seg(node)}/csqtt/defaults")

    /** [title]: the server's name; sent where there is one, as a panel before 1.8.14 knows none. */
    fun createServer(way: SwgWay, token: String, node: String, iface: String, host: String, port: Int, subnet: String, title: String = ""): SwgAnswer =
        call(way, token, "POST", "nodes/${seg(node)}/csqtt",
            JSONObject().put("iface", iface).put("host", host).put("port", port).put("subnet", subnet).apply { if (title.isNotEmpty()) put("title", title) })

    /** swgPanel 1.8.14 (card p3-server-title): the server called [title] ("" for none), never restarted; the answer has it as it was kept. */
    fun renameServer(way: SwgWay, token: String, node: String, iface: String, title: String): SwgAnswer =
        call(way, token, "POST", "nodes/${seg(node)}/csqtt/${seg(iface)}/title", JSONObject().put("title", title))

    fun device(way: SwgWay, token: String, node: String, iface: String, label: String, hashes: List<String>): SwgAnswer =
        call(way, token, "POST", "nodes/${seg(node)}/csqtt/${seg(iface)}/device",
            JSONObject().put("label", label).put("hashes", JSONArray(hashes.take(6))))

    /** swgPanel 1.8.14 (card p3-swg-actions): any csqtt server of the node; the answer's `online` false = at the node's next sync. */
    fun restartServer(way: SwgWay, token: String, node: String, iface: String): SwgAnswer =
        call(way, token, "POST", "nodes/${seg(node)}/csqtt/${seg(iface)}/restart", JSONObject())

    /** The server and the devices that are on no other; the same delete again answers `not_found`. */
    fun deleteServer(way: SwgWay, token: String, node: String, iface: String): SwgAnswer =
        call(way, token, "POST", "nodes/${seg(node)}/csqtt/${seg(iface)}/delete", JSONObject())

    /** Card 2 `calls` (swgPanel 1.8.13): the server's own VK or Dion sign-in, relayed and kept nowhere; `needs_26` before 2.6. */
    fun account(way: SwgWay, token: String, node: String, iface: String, kind: String, cookies: String = "", vkToken: String = "",
        remove: Boolean = false): SwgAnswer {
        val body = JSONObject().put("kind", kind)
        when {
            remove -> body.put("remove", true)
            cookies.isNotBlank() -> body.put("cookies", cookies)
            else -> body.put("token", vkToken)
        }
        return call(way, token, "POST", "nodes/${seg(node)}/csqtt/${seg(iface)}/account", body)
    }

    internal fun seg(s: String): String = URLEncoder.encode(s, "UTF-8").replace("+", "%20")
}

/** A node as the panel answers it (`GET nodes/…`). */
internal data class SwgNodeView(val id: String, val name: String, val kind: String, val online: Boolean, val synced: Boolean,
    val endpointHost: String, val failoverOf: String, val lines: List<String>, val why: String, val servers: List<SwgServerView>) {
    companion object {
        fun of(d: JSONObject) = SwgNodeView(
            d.optString("id"), d.optString("name"), d.optString("kind"), d.optBoolean("online"), d.optBoolean("synced"),
            d.optString("endpoint_host"), d.optString("failover_of"),
            d.optJSONObject("csqtt")?.optJSONArray("lines")?.let { a -> (0 until a.length()).map { a.optString(it) } }.orEmpty(),
            d.optJSONObject("csqtt")?.optString("why").orEmpty(),
            d.optJSONArray("servers")?.let { a -> (0 until a.length()).mapNotNull { a.optJSONObject(it)?.let(SwgServerView::of) } }.orEmpty(),
        )
    }
}

/**
 * One csqtt server of a node: `state` stopped, failed (with [reason]), running or starting. [devices]: how many devices lose
 * it when it is deleted; null from a panel before 1.8.14, which has neither a restart nor a delete for the app. [title]: its
 * name, "" for none; null from a panel that keeps no names.
 */
internal data class SwgServerView(val iface: String, val port: Int, val line: String, val build: String, val state: String, val reason: String,
    val devices: Int? = null, val title: String? = null) {
    companion object {
        fun of(o: JSONObject) = SwgServerView(o.optString("iface"), o.optInt("port"), o.optString("line"), o.optString("build"),
            o.optString("state"), o.optString("reason"), if (o.has("devices")) o.optInt("devices") else null,
            if (!o.has("title")) null else if (o.isNull("title")) "" else ServerTitle.clean(o.optString("title")))
    }
}

/** `GET …/csqtt/defaults`: what the panel's own create sheet proposes, already what the create accepts. */
internal data class SwgDefaults(val iface: String, val host: String, val port: Int, val subnet: String, val line: String, val build: String) {
    companion object {
        fun of(d: JSONObject) = SwgDefaults(d.optString("iface"), d.optString("host"), d.optInt("port"), d.optString("subnet"),
            d.optString("line"), d.optString("build"))
    }
}

/**
 * This phone's device on a server (`POST …/device`): what its csqtt:// link carries — and so its profile is written as an
 * imported link is (one mapping): host, port, password, the VK hashes and, from a 2.6 server on a 1.8.13 panel, the calls,
 * VK Teams and Dion links and the provider (card 2 `calls`; an older panel sends none, and the link has none).
 */
internal data class SwgDevice(val host: String, val port: Int, val password: String, val hashes: List<String>, val teams: List<String>,
    val dion: List<String>, val calls: String, val prov: String, val disabled: Boolean) {
    fun link(name: String): String {
        fun q(v: String) = URLEncoder.encode(v, "UTF-8").replace("+", "%20")
        val parts = mutableListOf("v=2", "host=${q(host)}", "peer=$port", "password=${q(password)}")
        if (hashes.isNotEmpty()) parts += "hashes=" + hashes.take(6).joinToString("+") { q(it) }
        if (teams.isNotEmpty()) parts += "teams=" + teams.joinToString("+") { q(it) }
        if (dion.isNotEmpty()) parts += "dion=" + dion.joinToString("+") { q(it) }
        if (calls == "hashes" || calls == "server") parts += "calls=$calls"
        if (prov == "dion") parts += "prov=dion"
        if (name.isNotBlank()) parts += "name=${q(name)}"
        return "csqtt://connect?" + parts.joinToString("&")
    }

    companion object {
        private fun list(o: JSONObject, key: String) = o.optJSONArray(key)?.let { a -> (0 until a.length()).map { a.optString(it) }.filter(String::isNotBlank) }.orEmpty()

        fun of(d: JSONObject) = SwgDevice(d.optString("host"), d.optInt("port"), d.optString("password"), list(d, "hashes"),
            list(d, "teams"), list(d, "dion"), d.optString("calls"), d.optString("prov"), d.optBoolean("disabled"))
    }
}

/** A panel's one-time code (`swga1_` + base64url of `{u, k, t}`): [url] and [pin] empty in one printed on the panel's own box. */
internal data class SwgCode(val text: String, val url: String, val pin: String) {
    companion object {
        const val PREFIX = "swga1_"

        /** The code in [raw] (a scan, a paste: the first `swga1_…` word), or null when it holds none that reads. */
        fun read(raw: String): SwgCode? {
            val text = Regex("swga1_[A-Za-z0-9_=-]+").find(raw.trim())?.value ?: return null
            val json = runCatching { JSONObject(String(Base64.getUrlDecoder().decode(text.removePrefix(PREFIX).trimEnd('=')), Charsets.UTF_8)) }
                .getOrNull() ?: return null
            if (json.optString("t").isEmpty()) return null
            val pin = json.optString("k").lowercase().takeIf { it.length == 64 && it.all { c -> c in '0'..'9' || c in 'a'..'f' } }.orEmpty()
            return SwgCode(text, json.optString("u").trim().trimEnd('/'), pin)
        }
    }
}

/**
 * A swgPanel server's row on «Сервер» as a standalone card (card p3-swg-connect; the operator 2026-12-16, «A: like a
 * standalone card»): the phone's profiles for it — those the app wrote for this VPS's server [iface] (`VPS_REF` +
 * `SWG_REF`; one node a box), by slot — and its [ConnectSlot] by the same rules as a standalone card's.
 */
internal object SwgRows {
    fun profiles(vps: Int, iface: String, profiles: List<ServerProfile>, refs: Map<Int, SwgRef>): List<ServerProfile> =
        profiles.filter { it.vps == vps && refs[it.index]?.iface == iface }.sortedBy { it.index }

    /** The profile whose port is not the one the box shows for the server (the panel moved it); never for a port unshown. */
    fun stale(mine: List<ServerProfile>, port: Int?): ServerProfile? = mine.firstOrNull { port != null && it.port != port }

    /** [runsOn]: the profile the tunnel is on, null while it is off. */
    fun slot(mine: List<ServerProfile>, port: Int?, runsOn: Int?): ConnectSlot = when {
        stale(mine, port) != null -> ConnectSlot.Refresh
        runsOn != null && mine.any { it.index == runsOn } -> ConnectSlot.On
        mine.isEmpty() -> ConnectSlot.ReadAndConnect
        else -> ConnectSlot.Connect
    }

    /**
     * What a row can do through its panel (card p3-swg-actions), by the node as the panel lists it ([node]; null: not read).
     * [leaving]: the panel has no such server and the box's list still does — deleted, and not checked since.
     */
    data class Acts(val restart: Boolean = false, val remove: Boolean = false, val leaving: Boolean = false, val rename: Boolean = false)

    fun acts(node: SwgNodeView?, server: SwgServer): Acts {
        // (a failover node is the panel's own copy: nothing of it is changed from here)
        if (node == null || node.failoverOf.isNotEmpty()) return Acts()
        val listed = node.servers.firstOrNull { it.iface == server.iface } ?: return Acts(leaving = true)
        val can = listed.devices != null
        return Acts(restart = can && server.running && listed.state != "stopped", remove = can, rename = listed.title != null)
    }

    /** What the panel calls the node's server [iface]; "" for none, and where the panel was not read or keeps no names. */
    fun title(node: SwgNodeView?, iface: String): String = node?.servers?.firstOrNull { it.iface == iface }?.title.orEmpty()

    /** Where «В панели» leads: the server's own page once its node is known, else the panel's main page; null with no address. */
    fun page(host: SwgHost, node: SwgNodeView?, iface: String): String? {
        val url = host.pagesUrl ?: host.nodePanelUrl.takeIf { it.startsWith("https://") } ?: return null
        return if (node == null) url else url.trimEnd('/') + "/#/node/${SwgApi.seg(node.id)}/${SwgApi.seg(iface)}"
    }

    /** The row's line: the standalone card's words for the phone's profiles; a moved port's, as a standalone card says it. */
    fun note(mine: List<ServerProfile>, port: Int?): String? = stale(mine, port)?.let {
        "На сервере UDP $port, в профиле «${it.name}» — ${it.port}. «Обновить с сервера» прочитает данные из панели"
    } ?: InstanceViews.phoneProfiles(mine, connectable = true)
}

private fun sha256Hex(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

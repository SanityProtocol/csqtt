package com.csqtt.client

import org.json.JSONObject

object TunnelEventParser {
    private const val PREFIX = CsqttConstants.General.CSQTT_EVENT_PREFIX
    const val CALL_NOT_FOUND_CODE = 951
    const val MIN_SERVER_WORKERS = 3
    /** The events that carry what the server's owner set: a broken one of them is told from none ([Event.Unread]). */
    private val SERVER_WORDS = setOf("ROUTING", "HASHES", "NOTICES")

    sealed class Event {
        data class Started(val message: String = "") : Event()
        data class Stopped(val message: String = "") : Event()
        data class Process(val pid: Int) : Event()
        data class Ready(val worker: Int, val message: String = "") : Event()
        /** The stream of worker ≤ 1 ended; [Ready] again when it is back. */
        data class Down(val worker: Int) : Event()
        data class ActiveZero(val message: String = "") : Event()
        data class CallUnavailable(val hash: String, val code: Int) : Event()
        data object NetworkSuspect : Event()
        data class Config(val config: String) : Event()
        data class Stats(
            val active: Int,
            val bytesUp: Long,
            val bytesDown: Long,
            /** P3 §1.9: the phone slept and nothing has wanted the tunnel since (an older core never says so). */
            val dormant: Boolean = false,
            /**
             * Card p3-dynamic-streams: under «Динамически», whether the run holds its top (something loads) or its quiet
             * 3; null for a fixed count and from a core that predates it.
             */
            val busy: Boolean? = null,
            /**
             * Card p3-dynamic-old-server-line: the streams a «Динамически» run holds for good because its server is
             * older than 2.6.0 (it then says no [busy]); null otherwise, and from a core that predates it.
             */
            val held: Int? = null,
            /**
             * Card p3-server-gone: the run waits for its server — no stream hears it, VK's side works, or it said it stops —
             * its streams on their allocations, one trying now and then. A stream count of zero is then no fault to repair.
             */
            val waiting: Boolean = false,
        ) : Event()

        data class Error(
            val code: String,
            val message: String,
            val fatal: Boolean
        ) : Event()

        data class CaptchaRequest(
            val mode: String,
            val redirectUri: String,
            val sessionToken: String
        ) : Event()

        data class CaptchaDone(
            val success: Boolean,
            val error: String?
        ) : Event()

        data class Progress(val kind: String) : Event()
        data class Dtls(val worker: Int, val message: String = "") : Event()
        /** D2: what the run found of its server's binding (core `ServerBinding`): [BindState]. */
        data class Bind(val state: String) : Event()
        data class Routing(val routing: String) : Event()
        /** S8: the owner's hashes the server sent, already checked (ReceivedHashes). */
        /** [prov]: the server's «Провайдер» the push names (card p3-dion). */
        /** [set]: the client settings the owner fixed (card p3-controls-app), with no links too; null — a server that sends none. */
        /** [noDns]: whether the owner closed the way through DNS (card p3-dns-word); null — a server that says nothing of it. */
        data class Hashes(
            val hashes: List<String>,
            val prov: String = com.csqtt.client.Provider.VK,
            val set: ClientSet? = null,
            val noDns: Boolean? = null,
        ) : Event()
        /** S9 (card p3-b8-notices): the server's whole set of messages for the run's password, its JSON as sent. */
        data class Notices(val json: String) : Event()
        /**
         * Card p3-core-words: words of the server came and could not be handed on — [kind] the event they stand for (ROUTING,
         * HASHES, NOTICES, TURN_LOGINS), [why] `long`, `broken` or `lost`. Not the silence of a server that has nothing to say.
         */
        data class Unread(val kind: String, val why: String) : Event()
        /** «С сервера»: TURN logins the server gave the run ([json], the server's own), [groups] of them; for the cache. */
        data class ServerLogins(val json: String, val groups: Int) : Event() {
            override fun toString(): String = "ServerLogins(groups=$groups)"
        }
        data class Workers(val workers: Int) : Event()
        /**
         * `VK_IDENTITY` (card p3-teams-guests): the identity the run is on — `guest` or `account`; [reason]: why an «Авто»
         * run moved to the account (`closed`, `no_answer`), "" otherwise.
         */
        data class Identity(val identity: String, val reason: String) : Event()
        /** Card p3-ssh-via-vpn: what became of the connection [id] the app asked the core for. */
        data class Dial(val id: Long, val answer: Dialled) : Event()
        /** Card p3-dion: the run went on with the reserve [provider] (`vk` | `dion`) — the main one refused, [reason] its words. */
        data class Provider(val provider: String, val reason: String) : Event()
        data object TunLost : Event()

        /** «Только прокси»: the port listens, or [error] says why it does not; [client]: another app logged in, the first of the run. */
        data class Proxy(val error: String? = null, val client: Boolean = false) : Event()
    }

    fun parse(line: String): Event? {
        if (!line.startsWith(PREFIX)) return null
        val withoutPrefix = line.substring(PREFIX.length)
        val typeEnd = withoutPrefix.indexOf('|')
        if (typeEnd == -1) return null

        val type = withoutPrefix.substring(0, typeEnd)
        val payload = try {
            JSONObject(withoutPrefix.substring(typeEnd + 1))
        } catch (_: Exception) {
            return if (type in SERVER_WORDS) Event.Unread(type, "broken") else null
        }

        return when (type) {
            "STARTED" -> Event.Started(payload.optString("message", ""))
            "STOPPED" -> Event.Stopped(payload.optString("message", ""))
            "PROCESS" -> payload.optInt("pid", 0)
                .takeIf { it > 0 }
                ?.let { Event.Process(it) }
            "READY" -> Event.Ready(
                worker = payload.optInt("worker", 0).coerceIn(0, CsqttConstants.Tunnel.MAX_WORKERS),
                message = payload.optString("message", ""),
            )
            "DOWN" -> Event.Down(payload.optInt("worker", 0).coerceIn(0, CsqttConstants.Tunnel.MAX_WORKERS))
            "DTLS" -> Event.Dtls(
                worker = payload.optInt("worker", 0).coerceIn(0, CsqttConstants.Tunnel.MAX_WORKERS),
                message = payload.optString("message", ""),
            )
            "BIND" -> payload.optString("state", "").takeIf { it in BindState.ALL }?.let { Event.Bind(it) }
            "ACTIVE_ZERO" -> Event.ActiveZero(payload.optString("message", ""))
            "CALL_UNAVAILABLE" -> {
                val hash = payload.optString("hash", "").trim()
                if (hash.isBlank()) null else Event.CallUnavailable(
                    hash = hash,
                    code = payload.optInt("code", CALL_NOT_FOUND_CODE).coerceAtLeast(0),
                )
            }
            "NETWORK_SUSPECT" -> Event.NetworkSuspect
            "CONFIG" -> Event.Config(payload.optString("config", ""))
            "ROUTING" -> Event.Routing(payload.optString("routing", ""))
            "HASHES" -> payload.optString("hashes", "").let { json ->
                val set = ClientSet.ofHashes(json)
                val hashes = ReceivedHashes.parse(json)
                val noDns = runCatching { JSONObject(json).opt("no_dns") as? Boolean }.getOrNull()
                if (hashes == null && set == null) null else Event.Hashes(hashes.orEmpty(), ReceivedHashes.provOf(json), set, noDns)
            }
            "UNREAD" -> Event.Unread(payload.optString("kind", ""), payload.optString("why", ""))
            "NOTICES" -> payload.optString("notices", "").takeIf { it.isNotEmpty() }?.let { Event.Notices(it) }
            "TURN_LOGINS" -> serverLoginsOf(payload)?.let { json ->
                val groups = runCatching { JSONObject(json).optJSONArray("groups")?.length() ?: 0 }.getOrDefault(-1)
                if (groups <= 0) null else Event.ServerLogins(json, groups)
            }
            "TUN_LOST" -> Event.TunLost
            "PROXY" -> when {
                payload.has("error") -> Event.Proxy(payload.optString("error"))
                payload.has("listening") -> Event.Proxy()
                payload.optBoolean("client") -> Event.Proxy(client = true)
                else -> null
            }
            "DIAL" -> {
                val port = payload.optInt("port", 0)
                val ip = payload.optString("ip", "")
                Event.Dial(
                    payload.optLong("id", 0L),
                    if (port in 1..65535 && ip.isNotEmpty()) Dialled.Open(ip, port) else Dialled.Failed(payload.optString("error", "")),
                )
            }
            "PROVIDER" -> payload.optString("provider", "")
                .takeIf { it == "vk" || it == "dion" }
                ?.let { Event.Provider(it, payload.optString("reason", "")) }
            "VK_IDENTITY" -> payload.optString("identity", "")
                .takeIf { it == "guest" || it == "account" }
                ?.let { Event.Identity(it, payload.optString("reason", "")) }
            "WORKERS" -> payload.optInt("workers", -1)
                .takeIf { it == 0 || it in MIN_SERVER_WORKERS..CsqttConstants.Tunnel.MAX_WORKERS }
                ?.let { Event.Workers(it) }
            "STATS" -> Event.Stats(
                active = payload.optInt("active", 0).coerceAtLeast(0),
                bytesUp = payload.optLong("bytes_up", 0L).coerceAtLeast(0L),
                bytesDown = payload.optLong("bytes_down", 0L).coerceAtLeast(0L),
                dormant = payload.optBoolean("dormant", false),
                busy = if (payload.has("busy")) payload.optBoolean("busy", false) else null,
                held = payload.optInt("held", 0).takeIf { it > 0 },
                waiting = payload.optBoolean("waiting", false),
            )
            "ERROR" -> Event.Error(
                code = payload.optString("code", ""),
                message = payload.optString("message", ""),
                fatal = payload.optBoolean("fatal", false)
            )
            "CAPTCHA_REQUEST" -> Event.CaptchaRequest(
                mode = payload.optString("mode", "auto"),
                redirectUri = payload.optString("redirect_uri", ""),
                sessionToken = payload.optString("session_token", "")
            )
            "CAPTCHA_DONE" -> Event.CaptchaDone(
                success = payload.optBoolean("success", false),
                error = payload.optString("error", "").takeIf { it.isNotBlank() }
            )
            "PROGRESS" -> {
                val kind = payload.strictString("kind") ?: return null
                if (kind != "credentials") return null
                Event.Progress(kind)
            }
            else -> null
        }
    }

    /** The server's logins of a TURN_LOGINS event: gzip + base64 (`logins_gz`, the core since the review's F15), or plain. */
    private fun serverLoginsOf(payload: JSONObject): String? {
        payload.optString("logins").takeIf { it.isNotBlank() }?.let { return it }
        val packed = payload.optString("logins_gz").takeIf { it.isNotBlank() } ?: return null
        return runCatching {
            val bytes = java.util.Base64.getDecoder().decode(packed)
            java.util.zip.GZIPInputStream(bytes.inputStream()).use { it.readBytes().toString(Charsets.UTF_8) }
        }.getOrNull()
    }

    private fun JSONObject.strictString(key: String): String? {
        if (!has(key) || isNull(key)) return null
        return get(key) as? String
    }

}

/**
 * D2 (card p3-dtls-password-binding): the core's three words of `BIND`. [BOUND]: the server answered with keys bound to the
 * password (kept: BoundServers); [UNBOUND]: an old server, the run's sessions go unbound; [REFUSED]: a server that bound
 * before did not answer bound — the session fails, the password is not sent unbound.
 */
internal object BindState {
    const val BOUND = "bound"
    const val UNBOUND = "unbound"
    const val REFUSED = "refused"
    val ALL = setOf(BOUND, UNBOUND, REFUSED)
}

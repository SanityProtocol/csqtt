package com.csqtt.client

import com.csqtt.client.ui.legacy.utils.normalizeCsqttPower
import com.csqtt.client.ui.legacy.utils.parseCsqttLink
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.nio.charset.Charset
import java.util.Locale

internal data class SubscriptionNode(
    /** The node's `csqtt://` link as the server served it: stored as is, never rebuilt (M-72, M-170). */
    val link: String,
    val name: String,
    val host: String,
    val port: Int,
    val password: String,
    val power: Int?,
    val hashes: List<String>,
    val subUuid: String?,
)

internal data class SubscriptionPreview(
    val title: String,
    val nodes: List<SubscriptionNode>,
    val skipped: Int,
    val isSingle: Boolean,
)

internal sealed interface SubscriptionFetchResult {
    /** [cert]: the leaf a marked subscription's own server was trusted with on this fetch, to be recorded (M-171). */
    data class Success(val preview: SubscriptionPreview, val cert: SubscriptionCertRecord? = null) : SubscriptionFetchResult
    /** [refused]: the leaf the pin rule turned away, when that is why the fetch failed: the user may trust it (P3 B2). */
    data class Failure(val message: String, val refused: SubscriptionCertRecord? = null) : SubscriptionFetchResult
}

internal data class SubscriptionProfileWrite(
    val profile: Int,
    val link: String,
    val power: Int?,
    val nodeName: String,
    val title: String,
    val url: String,
    val subUuid: String?,
)

internal data class SubscriptionImportSummary(
    val imported: Int,
    val updated: Int,
    val skipped: Int,
    val firstProfile: Int?,
    /** M-70: nodes left out because all 32 profiles are taken, or because another profile already uses the address. */
    val noFreeProfile: Int = 0,
    val endpointElsewhere: Int = 0,
) {
    val total: Int get() = imported + updated

    fun message(): String {
        val parts = mutableListOf<String>()
        if (imported > 0) parts += "добавлено: $imported"
        if (updated > 0) parts += "обновлено: $updated"
        if (skipped > 0) {
            val why = listOfNotNull(
                "нет свободного профиля: $noFreeProfile".takeIf { noFreeProfile > 0 },
                "адрес уже в другом профиле: $endpointElsewhere".takeIf { endpointElsewhere > 0 },
            )
            parts += "пропущено: $skipped" + if (why.isEmpty()) "" else " (${why.joinToString("; ")})"
        }
        return if (parts.isEmpty()) "Подписка не изменилась" else "Подписка — ${parts.joinToString(", ")}"
    }
}

/** The URL a subscription is fetched from: always HTTPS, at the same host and port as an `http://` one (M-171). */
internal fun subscriptionTransportUrl(url: String): String =
    if (url.startsWith("http://", ignoreCase = true)) "https://" + url.substring(7) else url

/**
 * The address a subscription's link is fetched at: host (in lower case), port, path and query of its HTTPS form. Two
 * links with one address are one subscription whatever their spelling — `http://` for `https://` (both are fetched over
 * HTTPS), a host in other letter case. Null for a link that has no host.
 */
internal fun subscriptionAddress(url: String): String? = runCatching {
    val uri = URI(subscriptionTransportUrl(url.trim()))
    val host = uri.host?.lowercase(Locale.ROOT)?.takeIf { it.isNotEmpty() } ?: return null
    val port = if (uri.port == -1) 443 else uri.port
    "$host:$port${uri.rawPath.orEmpty()}${uri.rawQuery?.let { "?$it" }.orEmpty()}"
}.getOrNull()

/** How a marked subscription's server showed a leaf certificate. */
internal enum class CertKind(val stored: String) {
    /** The platform refused its chain (a self-signed panel, a lapsed certificate). */
    SELF("self"),

    /** The platform accepted its chain and its name. */
    CA("ca"),

    /** The platform accepted its chain, but it names another host than the subscription URL's (review F4). */
    CA_OTHER("ca_other");

    companion object {
        fun fromStored(value: String?): CertKind = entries.firstOrNull { it.stored == value } ?: SELF
    }
}

/**
 * A leaf certificate as a marked subscription records it: SHA-256 (hex), notAfter (epoch ms), how it was shown, and the
 * names it certifies (DNS and IP alternative names, else its CN; never localhost or a loopback address).
 */
internal data class SubscriptionCertRecord(
    val sha256: String,
    val notAfterMs: Long,
    val kind: CertKind = CertKind.SELF,
    val names: Set<String> = emptySet(),
)

/**
 * How a marked subscription's server is trusted (M-171; reviews F2–F4 and V1, the operator's decisions of 2026-11-20).
 * A certificate the platform accepts, name included, is always used. Otherwise, against [record], the leaf last trusted:
 * - nothing recorded yet: trust on first use;
 * - a CA chain for another name: never after a fully verified record; else only if it shares a name with the recorded
 *   leaf — a renewal keeps the panel's IP or the owner's domain, and nobody else can get a CA certificate for those, while
 *   any CA will sign an attacker's own domain;
 * - a chain the platform refuses: never after any CA record (a lapse of Let's Encrypt pauses the refresh, said in the log);
 *   after a self-signed record, only that leaf, or any once it has expired (the panels the app deploys replace a
 *   self-signed certificate only then). A recorded leaf without a known expiry never expires.
 */
internal fun certAccepts(record: SubscriptionCertRecord?, candidate: SubscriptionCertRecord, nowMs: Long): Boolean = when {
    candidate.kind == CertKind.CA -> true
    record == null -> true
    candidate.kind == CertKind.CA_OTHER -> record.kind != CertKind.CA && record.names.intersect(candidate.names).isNotEmpty()
    record.kind != CertKind.SELF -> false
    else -> record.sha256.equals(candidate.sha256, ignoreCase = true) ||
        (record.notAfterMs > 0L && record.notAfterMs < nowMs)
}

/**
 * How a subscription's own server is trusted (M-171). [pinned]: the user marked it (V2's «Скачивать по HTTP», or an
 * `http://` URL they typed) — a certificate the platform refuses is judged by [certAccepts] against [record], the leaf it
 * was last trusted with. Otherwise the platform's full checks only.
 */
internal data class SubscriptionTrust(val pinned: Boolean = false, val record: SubscriptionCertRecord? = null)

private val LOOPBACK_NAMES = setOf("localhost", "127.0.0.1", "::1", "0:0:0:0:0:0:0:1")

/** The names a certificate vouches for: its DNS and IP alternative names, else its CN; loopback names left out. */
internal fun certNames(leaf: java.security.cert.X509Certificate): Set<String> {
    val alternative = runCatching { leaf.subjectAlternativeNames }.getOrNull().orEmpty()
        .filter { (it.getOrNull(0) as? Int) in setOf(2, 7) }
        .mapNotNull { (it.getOrNull(1) as? String)?.trim()?.lowercase(Locale.ROOT) }
    val names = alternative.ifEmpty {
        Regex("(?:^|,)\\s*CN=([^,]+)").find(leaf.subjectX500Principal.name)?.groupValues?.get(1)?.trim()
            ?.lowercase(Locale.ROOT)?.let(::listOf).orEmpty()
    }
    return names.filter { it.isNotEmpty() && it !in LOOPBACK_NAMES }.toSet()
}

internal fun certRecordOf(leaf: java.security.cert.X509Certificate, kind: CertKind): SubscriptionCertRecord =
    SubscriptionCertRecord(
        sha256 = java.security.MessageDigest.getInstance("SHA-256").digest(leaf.encoded).joinToString("") { "%02x".format(it) },
        notAfterMs = leaf.notAfter.time,
        kind = kind,
        names = certNames(leaf),
    )

/**
 * One fetch's trust for a marked subscription's own host and port; any other host gets the platform's checks. A certificate
 * the platform accepts, name included, is used as for any server and becomes the recorded leaf. One it refuses — a
 * self-signed panel, or a CA certificate for another name than the URL's — must pass [certAccepts]; then the record, not
 * the URL's name, vouches for the server.
 */
internal class SubscriptionCertPin(
    private val host: String,
    private val port: Int,
    private val record: SubscriptionCertRecord?,
    private val nowMs: Long = System.currentTimeMillis(),
    private val platform: javax.net.ssl.X509TrustManager = platformTrustManager(),
) {
    /** The leaf this fetch trusted on the subscription's own server, to be recorded. */
    @Volatile
    var observed: SubscriptionCertRecord? = null
        private set

    /** The last handshake went by the pin, so the pin, not a CA, vouches for the name. */
    @Volatile
    var byPin: Boolean = false
        private set

    /** The leaf the pin rule refused: the fetch failed because the certificate changed. */
    @Volatile
    var refused: SubscriptionCertRecord? = null
        private set

    val refusedByPin: Boolean get() = refused != null

    private fun pinOrRefuse(leaf: java.security.cert.X509Certificate, kind: CertKind): Boolean {
        val candidate = certRecordOf(leaf, kind)
        if (!certAccepts(record, candidate, nowMs)) {
            refused = candidate
            return false
        }
        byPin = true
        observed = candidate
        return true
    }

    private val manager = object : javax.net.ssl.X509TrustManager {
        override fun checkClientTrusted(chain: Array<java.security.cert.X509Certificate>?, authType: String?) {
            throw java.security.cert.CertificateException("client certificates are not used")
        }

        override fun checkServerTrusted(chain: Array<java.security.cert.X509Certificate>?, authType: String?) {
            val leaf = chain?.firstOrNull() ?: throw java.security.cert.CertificateException("no server certificate")
            byPin = false
            if (runCatching { platform.checkServerTrusted(chain, authType) }.isSuccess) {
                // recorded once the fetch succeeds, i.e. once its name passed too (a mismatch goes to the pin rule)
                observed = certRecordOf(leaf, CertKind.CA)
                return
            }
            if (!pinOrRefuse(leaf, CertKind.SELF)) throw java.security.cert.CertificateException(MISMATCH)
        }

        override fun getAcceptedIssuers(): Array<java.security.cert.X509Certificate> = platform.acceptedIssuers
    }

    /**
     * The platform's name check; a CA certificate for another name falls to the pin rule (review F4). Android calls it for
     * every connection, the JVM only after its own name check failed.
     */
    val hostnameVerifier = javax.net.ssl.HostnameVerifier { name, session ->
        byPin || javax.net.ssl.HttpsURLConnection.getDefaultHostnameVerifier().verify(name, session) ||
            runCatching { session.peerCertificates.first() as java.security.cert.X509Certificate }
                .getOrNull()?.let { pinOrRefuse(it, CertKind.CA_OTHER) } == true
    }

    val socketFactory: javax.net.ssl.SSLSocketFactory by lazy {
        javax.net.ssl.SSLContext.getInstance("TLS").apply {
            init(null, arrayOf<javax.net.ssl.TrustManager>(manager), java.security.SecureRandom())
        }.socketFactory
    }

    fun covers(url: URL): Boolean =
        url.host.equals(host, ignoreCase = true) && (if (url.port == -1) url.defaultPort else url.port) == port

    companion object {
        const val MISMATCH = "subscription certificate pin mismatch"

        private fun platformTrustManager(): javax.net.ssl.X509TrustManager =
            javax.net.ssl.TrustManagerFactory.getInstance(javax.net.ssl.TrustManagerFactory.getDefaultAlgorithm())
                .apply { init(null as java.security.KeyStore?) }
                .trustManagers.filterIsInstance<javax.net.ssl.X509TrustManager>().first()

        fun forUrl(url: String, trust: SubscriptionTrust): SubscriptionCertPin? {
            if (!trust.pinned) return null
            val parsed = runCatching { URL(url) }.getOrNull() ?: return null
            val port = if (parsed.port == -1) parsed.defaultPort else parsed.port
            return SubscriptionCertPin(parsed.host, port, trust.record?.takeIf { it.sha256.isNotBlank() })
        }
    }
}

internal fun normalizeSubscriptionUrl(raw: String, allowHttp: Boolean = false): String {
    val trimmed = raw.trim()
    if (trimmed.isEmpty()) return ""
    // the URL is the subscription's key, so a stored one is kept as it is; the fetch itself is always HTTPS
    return if (trimmed.startsWith("http://", ignoreCase = true) ||
        trimmed.startsWith("https://", ignoreCase = true)
    ) {
        trimmed
    } else {
        if (allowHttp) "http://$trimmed" else "https://$trimmed"
    }
}

/**
 * Fetches and parses CSQTT subscriptions the same way focsq does:
 * JSON group/single responses first, HTML page fallback, decrypted csqtt:// links.
 */
internal object SubscriptionImporter {
    private const val MAX_BODY_BYTES = 2 * 1024 * 1024
    private const val TIMEOUT_MS = 10_000
    private const val MAX_REDIRECTS = 5

    private sealed interface BodyResult {
        data class Body(val text: String) : BodyResult
        /** [tls]: the TLS handshake failed (an `http://`-only server, or a certificate). */
        data class Failed(val message: String, val tls: Boolean = false) : BodyResult
    }

    private const val HTTP_ONLY_MESSAGE =
        "Подписка только по HTTP не поддерживается: она передаёт пароль подключения открытым текстом. Нужен HTTPS"
    internal const val PIN_MISMATCH_MESSAGE =
        "Сертификат сервера подписки изменился: обновление отклонено"

    private sealed interface ParseResult {
        data class Success(val preview: SubscriptionPreview) : ParseResult
        data class Rejected(val message: String) : ParseResult
        data class Invalid(val message: String) : ParseResult
    }

    suspend fun fetch(
        rawUrl: String,
        trust: SubscriptionTrust = SubscriptionTrust(),
    ): SubscriptionFetchResult = withContext(Dispatchers.IO) {
        val url = normalizeSubscriptionUrl(rawUrl, trust.pinned)
        if (url.isEmpty()) return@withContext SubscriptionFetchResult.Failure("Укажите ссылку подписки")
        val transport = subscriptionTransportUrl(url)
        val uri = runCatching { URI(transport) }.getOrNull()
        if (uri?.host.isNullOrBlank()) {
            return@withContext SubscriptionFetchResult.Failure("Некорректная ссылка подписки")
        }
        if (!isAllowedScheme(transport)) {
            return@withContext SubscriptionFetchResult.Failure("Поддерживаются только HTTPS-ссылки")
        }
        val pin = SubscriptionCertPin.forUrl(transport, trust)
        val plainHttpUrl = url.startsWith("http://", ignoreCase = true)

        var lastError = "Не удалось загрузить подписку"
        var rejectedError: String? = null
        val silent = HashSet<String>()
        for (candidate in candidateUrls(uri)) {
            when (val body = fetchBody(candidate, pin, silent)) {
                is BodyResult.Failed -> lastError = if (body.tls && plainHttpUrl) HTTP_ONLY_MESSAGE else body.message
                is BodyResult.Body -> when (val parsed = parseBody(body.text)) {
                    is ParseResult.Success ->
                        return@withContext SubscriptionFetchResult.Success(parsed.preview, pin?.observed)
                    is ParseResult.Rejected -> rejectedError = parsed.message
                    is ParseResult.Invalid -> lastError = parsed.message
                }
            }
        }
        val message = rejectedError ?: lastError
        SubscriptionFetchResult.Failure(message, pin?.refused.takeIf { message == PIN_MISMATCH_MESSAGE })
    }

    suspend fun importNodes(
        store: SettingsStore,
        rawUrl: String,
        preview: SubscriptionPreview,
        allowHttp: Boolean = false,
    ): SubscriptionImportSummary {
        val url = normalizeSubscriptionUrl(rawUrl)
        if (url.isEmpty() || preview.nodes.isEmpty()) {
            return SubscriptionImportSummary(0, 0, preview.skipped, null)
        }

        val occupancy = store.occupiedProfiles.first()
        val subscriptions = store.profileSubscriptions.first()
        val snapshots = mutableMapOf<Int, ProfileConnectionSnapshot>()
        for (slot in CsqttConstants.Profiles.MIN_INDEX..CsqttConstants.Profiles.MAX_INDEX) {
            if (slot in occupancy) {
                snapshots[slot] = store.readProfileConnectionSettings(slot)
            }
        }

        val existingForUrl = subscriptions
            .filterValues { it.url == url }
            .keys
            .sorted()
        val byUuid = mutableMapOf<String, Int>()
        for ((slot, info) in subscriptions) {
            if (info.subUuid.isNotEmpty()) byUuid[info.subUuid] = slot
        }
        val byEndpoint = mutableMapOf<String, Int>()
        for (slot in existingForUrl) {
            snapshots[slot]?.endpointKey()?.let { byEndpoint.putIfAbsent(it, slot) }
        }
        val globalEndpoints = mutableMapOf<String, Int>()
        for ((slot, snapshot) in snapshots) {
            snapshot.endpointKey()?.let { globalEndpoints.putIfAbsent(it, slot) }
        }

        val freeSlots = freeNodeSlots(occupancy).toMutableList()
        val usedSlots = mutableSetOf<Int>()
        val seenEndpoints = mutableSetOf<String>()
        val writes = mutableListOf<SubscriptionProfileWrite>()
        var imported = 0
        var updated = 0
        var skipped = preview.skipped
        var noFreeProfile = 0
        var endpointElsewhere = 0

        for (node in preview.nodes) {
            val endpoint = endpointKey(node.host, node.port)
            if (endpoint == null || !seenEndpoints.add(endpoint)) {
                skipped++
                continue
            }

            val uuid = node.subUuid.orEmpty()
            val matched = (if (uuid.isNotEmpty()) byUuid[uuid] else null)
                ?: byEndpoint[endpoint]
                ?: if (preview.isSingle) existingForUrl.firstOrNull { it !in usedSlots } else null

            if (matched != null) {
                if (matched in usedSlots) {
                    skipped++
                    continue
                }
                usedSlots += matched
                writes += node.toWrite(matched, url, preview.title)
                updated++
                if (uuid.isNotEmpty()) byUuid[uuid] = matched
                byEndpoint[endpoint] = matched
                globalEndpoints[endpoint] = matched
                continue
            }

            // Address already belongs to another profile (or another node of this
            // subscription) — do not duplicate it in a limited set of slots.
            if (globalEndpoints.containsKey(endpoint)) {
                skipped++
                endpointElsewhere++
                continue
            }

            val slot = freeSlots.firstOrNull { it !in usedSlots }
            if (slot == null) {
                skipped++
                noFreeProfile++
                continue
            }
            usedSlots += slot
            writes += node.toWrite(slot, url, preview.title)
            imported++
            if (uuid.isNotEmpty()) byUuid[uuid] = slot
            byEndpoint[endpoint] = slot
            globalEndpoints[endpoint] = slot
        }

        // the node the tunnel is on, rewritten by its subscription: no change of the user's, and no bar for it — the
        // run's record follows what this write changes, and nothing the user had changed before it
        val runRead: suspend (Int) -> RunRead = { profile -> SettingsStore(store.appContext, ProfileScope.Fixed(profile)).runRead() }
        val runBefore = TunnelManager.beforeSubscriptionWrite(writes.map { it.profile }, runRead)
        store.applySubscriptionImport(writes)
        TunnelManager.subscriptionWrote(runBefore, runRead)
        store.recordSubscriptionImport(
            url = url,
            title = preview.title,
            allowHttp = allowHttp,
        )
        return SubscriptionImportSummary(
            imported = imported,
            updated = updated,
            skipped = skipped,
            firstProfile = writes.firstOrNull()?.profile,
            noFreeProfile = noFreeProfile,
            endpointElsewhere = endpointElsewhere,
        )
    }

    private fun SubscriptionNode.toWrite(
        profile: Int,
        url: String,
        title: String,
    ): SubscriptionProfileWrite = SubscriptionProfileWrite(
        profile = profile,
        link = link,
        power = power,
        nodeName = name,
        title = title,
        url = url,
        subUuid = subUuid,
    )

    internal fun ProfileConnectionSnapshot.endpointKey(): String? {
        // a link-mode profile connects to its link's server (a subscription node is one now, M-170)
        if (csqttLinkMode) return parseCsqttLink(csqttLink)?.let { endpointKey(it.host, it.port) }
        val raw = peer.trim()
        if (raw.isEmpty()) return null
        if (raw.startsWith('[')) {
            val close = raw.indexOf(']')
            if (close <= 1) return null
            val host = raw.substring(1, close)
            val rest = raw.substring(close + 1)
            val port = if (rest.startsWith(':')) rest.substring(1).toIntOrNull() else null
            return endpointKey(host, port ?: serverPeerPort)
        }
        val hostPort = Regex("^(.*):(\\d{1,5})$").matchEntire(raw)
        return if (hostPort != null) {
            endpointKey(hostPort.groupValues[1], hostPort.groupValues[2].toIntOrNull() ?: serverPeerPort)
        } else {
            endpointKey(raw, serverPeerPort)
        }
    }

    private fun endpointKey(host: String, port: Int): String? {
        val normalized = host
            .trim()
            .removePrefix("[")
            .removeSuffix("]")
            .trimEnd('.')
            .lowercase(Locale.ROOT)
        if (normalized.isEmpty() || port !in 1..65535) return null
        return "$normalized|$port"
    }

    private fun candidateUrls(uri: URI): List<String> {
        val path = uri.path.orEmpty()
        val candidates = LinkedHashSet<String>()

        fun withPath(newPath: String): String? = runCatching {
            URI(uri.scheme, uri.userInfo, uri.host, uri.port, newPath, uri.query, uri.fragment).toString()
        }.getOrNull()

        when {
            path.endsWith("/sub") -> {
                withPath(path.dropLast(4) + "/json")?.let(candidates::add)
                withPath(path.dropLast(4) + "/sub.json")?.let(candidates::add)
                candidates += uri.toString()
            }
            path.endsWith("/json") || path.endsWith(".json") -> candidates += uri.toString()
            else -> {
                withPath("$path/json")?.let(candidates::add)
                withPath("$path/sub.json")?.let(candidates::add)
                withPath("$path/sub")?.let(candidates::add)
                withPath("$path.json")?.let(candidates::add)
                candidates += uri.toString()
            }
        }
        return candidates.toList()
    }

    private fun fetchBody(
        rawUrl: String,
        pin: SubscriptionCertPin?,
        silent: MutableSet<String>,
        redirectsLeft: Int = MAX_REDIRECTS,
    ): BodyResult {
        val connection = runCatching {
            val target = URL(rawUrl)
            TunnelDial.open(target, TunnelDial.SUBSCRIPTION, silent).apply {
                connectTimeout = TIMEOUT_MS
                readTimeout = TIMEOUT_MS
                instanceFollowRedirects = false
                setRequestProperty("User-Agent", "csqtt-client")
                setRequestProperty("Accept", "application/json, text/html;q=0.9, */*;q=0.8")
                // the subscription's own server, marked by the user: a self-signed certificate is held to its pin, and
                // then the pin vouches for the name too (no CA did); every other host is checked by the platform alone
                if (pin != null && this is javax.net.ssl.HttpsURLConnection && pin.covers(target)) {
                    sslSocketFactory = pin.socketFactory
                    hostnameVerifier = pin.hostnameVerifier
                }
            }
        }.getOrElse {
            return BodyResult.Failed("Ошибка сети: ${it.message ?: "нет соединения"}")
        }

        return try {
            val code = connection.responseCode
            if (code in 300..399) {
                val location = connection.getHeaderField("Location")
                connection.disconnect()
                if (location.isNullOrBlank()) {
                    BodyResult.Failed("Сервер вернул $code")
                } else if (redirectsLeft <= 0) {
                    BodyResult.Failed("Слишком много перенаправлений")
                } else {
                    val next = runCatching { URL(URL(rawUrl), location).toString() }.getOrNull()
                    if (next == null) {
                        BodyResult.Failed("Некорректное перенаправление")
                    } else if (!isAllowedScheme(next)) {
                        BodyResult.Failed("Поддерживаются только HTTPS-ссылки")
                    } else {
                        fetchBody(next, pin, silent, redirectsLeft - 1)
                    }
                }
            } else if (code !in 200..299) {
                BodyResult.Failed("Сервер вернул $code")
            } else {
                val length = connection.contentLengthLong
                if (length > MAX_BODY_BYTES) {
                    BodyResult.Failed("Ответ подписки слишком большой")
                } else {
                    val bytes = connection.inputStream.use(::readLimited)
                    if (bytes.isEmpty()) {
                        BodyResult.Failed("Пустой ответ подписки")
                    } else {
                        BodyResult.Body(String(bytes, charsetOf(connection)))
                    }
                }
            }
        } catch (e: java.io.IOException) {
            when {
                // refused by the pin rule, in the handshake or at the name check (an IOException on the JVM, an
                // SSLPeerUnverifiedException on Android)
                pin?.refusedByPin == true -> BodyResult.Failed(PIN_MISMATCH_MESSAGE)
                e is javax.net.ssl.SSLException ->
                    BodyResult.Failed("Ошибка TLS: ${e.message ?: "сертификат не принят"}", tls = true)
                else -> BodyResult.Failed("Ошибка сети: ${e.message ?: "нет соединения"}")
            }
        } catch (e: Exception) {
            BodyResult.Failed("Ошибка сети: ${e.message ?: "нет соединения"}")
        } finally {
            connection.disconnect()
        }
    }

    private fun isAllowedScheme(url: String): Boolean =
        runCatching { URI(url).scheme }.getOrNull()?.lowercase(Locale.ROOT) == "https"

    private fun charsetOf(connection: HttpURLConnection): Charset {
        val name = connection.contentType
            ?.split(';')
            ?.map { it.trim() }
            ?.firstOrNull { it.startsWith("charset=", ignoreCase = true) }
            ?.substringAfter('=')
            ?.trim('"', ' ')
            ?: return Charsets.UTF_8
        return runCatching { Charset.forName(name) }.getOrDefault(Charsets.UTF_8)
    }

    private fun readLimited(stream: InputStream): ByteArray {
        val output = ByteArrayOutputStream()
        val buffer = ByteArray(8 * 1024)
        while (true) {
            val read = stream.read(buffer)
            if (read < 0) break
            if (output.size() + read > MAX_BODY_BYTES) {
                throw IllegalStateException("Ответ подписки слишком большой")
            }
            output.write(buffer, 0, read)
        }
        return output.toByteArray()
    }

    private fun parseBody(text: String): ParseResult {
        val trimmed = text.trim()
        if (trimmed.startsWith("[")) {
            val array = runCatching { JSONArray(trimmed) }.getOrNull()
            if (array != null) return parseNodeArray(array, "Подписка")
        }
        val json = runCatching { JSONObject(trimmed) }.getOrNull()
        return if (json != null) parseJson(json) else parseHtml(text)
    }

    private fun parseJson(json: JSONObject): ParseResult {
        if (!json.optBoolean("ok", false)) {
            val error = json.optString("error").trim().ifBlank { "Сервер отклонил подписку" }
            return ParseResult.Rejected(error)
        }
        val group = json.optJSONObject("group")
        val title = group?.optString("name")?.trim()?.ifBlank { "Подписка" } ?: "Подписка"
        val items = group?.optJSONArray("items")
            ?: group?.optJSONArray("clients")
            ?: json.optJSONArray("clients")
            ?: json.optJSONArray("items")
        if (items != null) return parseNodeArray(items, title)
        if (group != null) return ParseResult.Invalid("В подписке нет подключений")
        return parseSingle(json)
    }

    private fun parseNodeArray(items: JSONArray, title: String): ParseResult {
        val nodes = mutableListOf<SubscriptionNode>()
        var skipped = 0
        for (index in 0 until items.length()) {
            val item = items.optJSONObject(index)
            val node = item?.let { nodeFrom(it, "Подключение ${index + 1}") }
            if (node == null) {
                skipped++
            } else {
                nodes += node
            }
        }
        if (nodes.isEmpty()) {
            return ParseResult.Invalid(
                if (skipped > 0) "Не удалось расшифровать подключения подписки" else "В подписке нет подключений",
            )
        }
        return ParseResult.Success(SubscriptionPreview(title, nodes, skipped, isSingle = false))
    }

    private fun parseSingle(json: JSONObject): ParseResult {
        val title = json.optString("name").trim().ifBlank { "Подписка" }
        val rawLink = json.optString("link").trim()
        if (rawLink.isEmpty()) return ParseResult.Invalid("В подписке нет ссылки")
        val node = nodeFrom(json, title) ?: return ParseResult.Invalid("Не удалось расшифровать конфигурацию")
        return ParseResult.Success(SubscriptionPreview(title, listOf(node), 0, isSingle = true))
    }

    private fun nodeFrom(obj: JSONObject, fallbackName: String): SubscriptionNode? {
        val rawLink = obj.optString("link").trim()
        if (rawLink.isEmpty()) return null
        val parsed = parseCsqttLink(rawLink) ?: return null
        if (parsed.password.isBlank()) return null
        return SubscriptionNode(
            link = rawLink,
            name = obj.optString("name").trim().ifBlank { fallbackName },
            host = parsed.host,
            port = parsed.port,
            password = parsed.password,
            power = readPower(obj) ?: parsed.power,
            hashes = parsed.hashes,
            subUuid = obj.optString("sub_uuid").trim().ifEmpty { null },
        )
    }

    private fun readPower(obj: JSONObject): Int? {
        val raw = obj.opt("power") ?: obj.opt("workers")
        val value = when (raw) {
            is Number -> raw.toInt()
            is String -> raw.trim().toIntOrNull()
            else -> null
        }
        return normalizeCsqttPower(value)
    }

    private val titlePattern = Regex("<title[^>]*>(.*?)</title>", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
    private val headingPattern = Regex("<h[12][^>]*>(.*?)</h[12]>", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
    private val tagPattern = Regex("<[^>]+>")
    private val linkPattern = Regex("""csqtt://[^\s"'<>]+""", RegexOption.IGNORE_CASE)

    private fun parseHtml(html: String): ParseResult {
        val rawLinks = linkPattern.findAll(html).map { it.value }.distinct().toList()
        if (rawLinks.isEmpty()) return ParseResult.Invalid("В ответе нет ссылки csqtt://")
        val title = (titlePattern.find(html) ?: headingPattern.find(html))
            ?.groupValues
            ?.get(1)
            ?.replace(tagPattern, "")
            ?.trim()
            ?.ifBlank { "Подписка" }
            ?: "Подписка"
        val nodes = mutableListOf<SubscriptionNode>()
        var skipped = 0
        for (rawLink in rawLinks) {
            val parsed = parseCsqttLink(rawLink)
            if (parsed == null || parsed.password.isBlank()) {
                skipped++
                continue
            }
            nodes += SubscriptionNode(
                link = rawLink,
                name = title,
                host = parsed.host,
                port = parsed.port,
                password = parsed.password,
                power = parsed.power,
                hashes = parsed.hashes,
                subUuid = null,
            )
        }
        if (nodes.isEmpty()) return ParseResult.Invalid("Не удалось расшифровать конфигурацию")
        return ParseResult.Success(
            SubscriptionPreview(
                title = title,
                nodes = nodes,
                skipped = skipped,
                isSingle = nodes.size == 1,
            ),
        )
    }
}

/**
 * The slots a subscription's new node may take, lowest first: every slot no profile uses — the connection's too, when
 * it holds nothing. That is how a subscription becomes the connection on a new install, whose connection is the empty
 * first slot: its first node takes it, and the C connects it with nothing picked by hand, as a link and «Вручную» fill
 * the empty open profile. (Card p3-list-notes left the connection's slot out for one commit and broke exactly that:
 * the check's K1.)
 */
internal fun freeNodeSlots(occupied: Set<Int>): List<Int> =
    (CsqttConstants.Profiles.MIN_INDEX..CsqttConstants.Profiles.MAX_INDEX).filter { it !in occupied }

package com.csqtt.client

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.scan
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.lang.ref.WeakReference
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

import androidx.compose.runtime.Immutable

/**
 * The core's lines of the VK account that «Логи» take, by how each begins (`rust-client/vk_account.rs`, card
 * p3-vk-account-entry): its token called stale and a fresh one asked of the app, the fresh one taken, and VK's rate
 * limit holding the account. A core line no branch of the reader takes is not shown — the review's F1 of
 * p3-captcha-more: CoreLogLinesTest reads them in the core.
 */
internal const val CORE_TOKEN_STALE = "[VK] Токен устарел"
/** «Динамически»'s grow and shrink as the core prints them after «[ПОТОКИ]» (stream_demand.rs; CoreLogLinesTest). */
internal const val CORE_STREAM_LOAD = "Идёт загрузка"
internal const val CORE_STREAM_IDLE = "Простой"
internal const val CORE_TOKEN_FRESH = "[VK] Свежий токен получен"
internal const val CORE_RATE_LIMIT = "[VK] Лимит запросов VK"

@Immutable
enum class LogLevel {
    OK,
    DBG,
    NET,
    PING,
    TURN,
    LOG,
    ERR,
}

private val LOG_STICKERS = Regex("[\\p{So}\\p{Sk}\\uFE0F\\u200D]")
private val EMPTY_LOG_TAG = Regex("\\[\\s*]")
private val LOG_SPACES = Regex("[^\\S\r\n]+")
private val LOG_TIMESTAMP_PREFIX = Regex("^\\d{4}/\\d{2}/\\d{2}\\s\\d{2}:\\d{2}:\\d{2}(\\.\\d+)?\\s")
// the core's captcha lines carry their details in brackets; the log keeps the step
private val CAPTCHA_DETAILS = Regex("\\s*\\([^)]+\\)\\s*")
// «ChannelBind активен: канал 0x4001»: the number differs for every worker
private val TURN_CHANNEL_NUMBER = Regex(":?\\s*канал 0x[0-9A-Fa-f]+", RegexOption.IGNORE_CASE)

/** One set of owner hashes with its patterns: compiled once per set, not for every line (M-88). */
private class OwnerHashMask(val hashes: List<String>, val patterns: List<Regex>)

@Volatile
private var ownerHashMask: OwnerHashMask? = null

/**
 * A participant's log never shows the server owner's VK hashes, not even the prefix displayVkHash or the client prints:
 * every piece of one (its first 8 characters and on, with a trailing … or ...) becomes «с сервера».
 */
internal fun maskOwnerHashes(text: String, ownerHashes: List<String>): String {
    if (ownerHashes.isEmpty()) return text
    val mask = ownerHashMask?.takeIf { it.hashes === ownerHashes || it.hashes == ownerHashes }
        ?: OwnerHashMask(
            ownerHashes,
            // a VK Teams link is masked by its code (card p3-teams-links): its first 8 characters are `https://`, which
            // would take every web address of the log with it
            // and a Dion room by its slug (card p3-dion)
            ownerHashes.mapNotNull { CallLinks.dionSlug(it) ?: (CallLinks.teamsCode(it) ?: it.trim()).takeIf { value -> value.length >= 16 } }.map { hash ->
                Regex(Regex.escape(hash.take(8)) + "[A-Za-z0-9_-]*(?:…|\\.\\.\\.)?")
            },
        ).also { ownerHashMask = it }
    return mask.patterns.fold(text) { out, pattern -> out.replace(pattern, "с сервера") }
}

internal fun displayVkHash(hash: String): String = hash.trim().let { value ->
    if (value.length <= 10) value else value.take(10) + "…"
}

/**
 * «Логи»'s line of a dead VK Teams link (card p3-teams-links; the canvas, teams-links/logs): a server's link by its place
 * in the server's set («с сервера 2»), never its code; one's own by its code's first characters; with what the run does —
 * the next link, when one is left.
 */
internal fun teamsDeadLine(link: String, ownerSet: List<String>, code: Int, reason: String, nextWorks: Boolean): String {
    val place = ownerSet.filter(CallLinks::isTeams).indexOfFirst { CallLinks.teamsCode(it) == CallLinks.teamsCode(link) }
    val name = if (place >= 0) "с сервера ${place + 1}" else displayVkHash(CallLinks.teamsCode(link) ?: link)
    return "[VK] Ссылка VK Teams «$name» не работает · ошибка $code — $reason" + if (nextWorks) " · берём следующую ✓" else ""
}

/**
 * «Логи»'s line of a run that went on with the reserve provider (card p3-dion; D35, `variants/dion/out/logs.png`): which one
 * and why the main gave nothing, in the main's words.
 */
internal fun providerLine(event: TunnelEventParser.Event.Provider): String {
    val (name, main) = if (event.provider == Provider.DION) "Dion" to "VK" else "VK" to "Dion"
    val why = event.reason.trim().takeIf { it.isNotEmpty() }?.let { " ($it)" }.orEmpty()
    return "[${if (event.provider == Provider.DION) "DION" else "VK"}] Провайдер: $name — $main не пустил$why"
}

/**
 * «Логи»'s line of a dead Dion room (card p3-dion; the operator's D35, `variants/dion/out/logs.png`): a server's room by its
 * place in the server's set («с сервера 1»), never its slug; one's own by its slug's first characters.
 */
internal fun dionDeadLine(link: String, ownerSet: List<String>, code: Int): String {
    val place = ownerSet.filter(CallLinks::isDion).indexOfFirst { CallLinks.dionSlug(it) == CallLinks.dionSlug(link) }
    val name = if (place >= 0) "с сервера ${place + 1}" else displayVkHash(CallLinks.dionSlug(link) ?: link)
    val why = if (code == 404) "404 — комнаты нет" else "ошибка $code"
    return "[DION] Комната Dion «$name» не работает · $why"
}

/** «Логи»'s key of the core's line on its run's server — call packets ([ЗВОНОК]) or ICE checks ([ICE]) — or null. */
internal fun serverWordKey(lineTrim: String): String? = when {
    lineTrim.startsWith("[ICE]") -> "server_ice"
    lineTrim.startsWith("[ЗВОНОК]") -> "server_call"
    else -> null
}

/**
 * «Логи»'s key of the core's two lines on «С сервера» through the network's DNS (card p3-dns-question; dns_ask.rs): that it is
 * asked ([LogFilter]'s heartbeat, «Подробные» alone), and that the server's answer came that way; null for any other line.
 */
internal fun serverDnsKey(lineTrim: String): String? = when {
    lineTrim.startsWith("[С СЕРВЕРА] Прямого ответа нет") -> "server_dns_ask"
    lineTrim.startsWith("[С СЕРВЕРА] Ответ сервера пришёл через DNS") -> "server_dns"
    else -> null
}

/** How the core's two lines on packets its downlink queue let go begin (item 24 of 2.6.1; dispatcher.rs, eviction_line). */
internal const val CORE_DOWNLINK_BURST = "[ПРИЁМ] Данные пришли быстрее"
internal const val CORE_DOWNLINK_COUNT = "[ПРИЁМ] Вытеснено пакетов из очереди"

/**
 * «Логи»'s key of the core's line on a downlink burst the phone did not take at once — said once a run, no fault — or of
 * the count of such packets ([LogFilter]'s heartbeat, «Подробные» alone); null for any other line.
 */
internal fun downlinkRecordKey(lineTrim: String): String? = when {
    lineTrim.startsWith(CORE_DOWNLINK_BURST) -> "downlink_burst"
    lineTrim.startsWith(CORE_DOWNLINK_COUNT) -> "downlink_evicted"
    else -> null
}

/**
 * Card p3-server-gone (plan §2.6): «Логи»'s record of the core's line on the run's wait for its server — its key and whether
 * it is a fault — or null: the wait's start (a roll call or a start nothing answered: a fault; the server's own notice: none),
 * its end, a roll call that heard neither the server nor VK, and one that found the streams' connections dead while a new one
 * passes (card p3-silent-path). The core's lines on its tries and roll calls are not
 * recorded; a failed try's DTLS line is, as any stream's (review B's F5; [HandshakeRetries]).
 */
internal fun serverWaitRecord(lineTrim: String): Pair<String, Boolean>? = when {
    !lineTrim.startsWith("[СЕРВЕР] ") -> null
    // a stop the server announced (the user's own «Перезапустить», an update) is no fault (review B's F3)
    lineTrim.startsWith("[СЕРВЕР] Сервер сообщил об остановке") -> "server_wait" to false
    lineTrim.endsWith("— ожидание сервера") -> "server_wait" to true
    lineTrim.startsWith("[СЕРВЕР] Сервер снова отвечает") -> "server_back" to false
    lineTrim.startsWith("[СЕРВЕР] Не отвечают ни сервер, ни VK") -> "server_no_answer" to false
    lineTrim.startsWith("[СЕРВЕР] Прежние подключения к VK молчат") -> "server_dead_way" to false
    // card p3-silent-start: a start nobody answered took another call, and the relay the server answered through
    lineTrim.startsWith("[СЕРВЕР] Сервер не отвечает через этот звонок") -> "server_other_call" to false
    lineTrim.startsWith("[СЕРВЕР] Сервер ответил (") -> "server_answered" to false
    else -> null
}

/** Card p3-core-words: «Логи»'s record of words of the server that came and could not be read. */
internal fun unreadLine(event: TunnelEventParser.Event.Unread): String = when (event.kind) {
    "ROUTING" -> "[СЕРВЕР] Правила маршрутизации от сервера не прочитаны: действуют прежние"
    "HASHES" -> "[СЕРВЕР] Настройки от сервера не прочитаны: действуют прежние"
    "NOTICES" -> "[СЕРВЕР] Сообщения сервера не прочитаны"
    else -> "[СЕРВЕР] Логины от сервера не прочитаны"
} + " (${event.why})"

/** A DNS pair by its provider's name ([DnsProviders], the one table); any other pair is the user's own. */
internal fun dnsProfileName(dns: String): String = DnsProviders.of(dns)?.name ?: "Пользовательский DNS"

/**
 * The core's mark on a refusal («FATAL_AUTH: …», a worker's «AUTH_RETRY: …» copy of it): the core, this app's reading of its
 * lines and csq-socks go by it, and no screen shows it (the operator, 2026-12-25).
 */
private val CORE_MARK = Regex("\\b(?:FATAL_[A-Z_]+|(?:AUTH|PROTOCOL)_RETRY):\\s*")

internal fun withoutCoreMarks(text: String): String = text.replace(CORE_MARK, "")

/** Every record of «Логи» and every cause of a stop passes here before it is kept: without stickers and the core's marks. */
internal fun withoutLogStickers(message: String): String = withoutCoreMarks(message)
    .replace(LOG_STICKERS) { symbol ->
        symbol.value.takeIf { it == "✓" || it == "✗" }.orEmpty()
    }
    .replace(EMPTY_LOG_TAG, "")
    .replace(LOG_SPACES, " ")
    .trim()

/**
 * The core's start command without its routing flags. It carries no secret: the hashes and the password travel in
 * [coreSecretEnv], since a command line is readable by any process that may list processes (M-172).
 */
internal fun coreBaseCommand(
    binaryPath: String,
    params: TunnelParams,
    totalWorkers: Int,
    effectiveAuthMode: String,
    /** «Раздать VPN» (card p3-share-helper): the core waits for a shared network on this socket. */
    shareSocket: String? = null,
): List<String> = buildList {
    addAll(
        listOf(
            binaryPath,
            "-peer", params.peer,
            // the count as it is held, a half group too (P3 B3): without the flag the core rounds it down to tens
            "-n", totalWorkers.toString(), "-exact-workers",
        )
    )
    // «Динамически» (card p3-dynamic-streams): the count above is the run's top; the core holds 3 while the phone is quiet
    if (coreDynamic(params)) add("-dynamic-workers")
    addAll(
        listOf(
            "-listen", "${CsqttConstants.Network.LOCAL_LISTEN_HOST}:${params.port}",
        )
    )
    if (params.proxy == null) addAll(listOf("-tun-uds", "csqtt_tun_uds")) else add("-proxy")
    // guests are handed to the VPN interface, which a proxy has none of
    shareSocket?.takeIf { params.proxy == null }?.let { addAll(listOf("-share-uds", it)) }
    add("-vk-hash-mode")
    add(params.vkHashMode)
    if (params.fingerprint.isNotEmpty()) {
        add("-fingerprint")
        add(params.fingerprint)
    }
    if (params.clientIds.isNotEmpty()) {
        add("-client-ids")
        add(params.clientIds)
    }
    add("-obfs")
    add(params.obfsMode)
    add("-turn-transport")
    add(params.turnTransport)
    addAll(params.dpiSplit.arguments(params.turnTransport))
    add("-srtp-mode")
    add(params.srtpMode)
    if (params.serverBinds) add("-require-bind")
    // card p3-from-server-start: «Свой звонок» only because «С сервера» got no logins — the server's push is kept for the next start
    if (params.serverFallback) add("-keep-server-logins")
    if (params.customTurnIps.isNotBlank()) {
        add("-custom-turn-ips")
        add(params.customTurnIps)
    }
    add("-vk-auth-mode")
    add(effectiveAuthMode)
    // card p3-teams-guests: who enters, the guest or the account (the core refuses a value it does not know)
    add("-vk-identity")
    add(VkIdentity.of(params.vkIdentity).stored)
    // card p3-dion: «По ссылкам»'s main call provider; the other is the reserve (the core reads it under «По ссылкам», and
    // card p3-dion-account under «Свой звонок» with the phone's own room)
    if ((effectiveAuthMode == CsqttConstants.VkAuth.MODE_ACCOUNT || coreOwnRoom(params)) && params.provider == Provider.DION) {
        add("-provider")
        add(Provider.DION)
    }
    if (effectiveAuthMode == CsqttConstants.VkAuth.MODE_ACCOUNT) {
        add("-streams-per-hash")
        // a Teams run's account, if VK refuses the guest, takes 3 a VK link (D23: «Динамически»'s, as a new profile's)
        add(PerHashStreams.perLink(corePerLink(params)).toString())
    }
    if (params.generationId > 0) {
        add("-gen")
        add(params.generationId.toString())
    }
    if (params.sessionSalt.isNotEmpty()) {
        add("-salt")
        add(params.sessionSalt)
    }
    add("-captcha-mode")
    add(params.captchaMode)
}

/**
 * The hashes a run's core is given: one reading for its environment and for the count of its streams. Card
 * p3-teams-links: VK Teams links beside the VK hashes, at most six of each kind — the core's caps (CallLinks.capped).
 */
internal fun coreHashes(params: TunnelParams): List<String> = params.vkHashes
    .split(Regex("[,\\s\\n]+"))
    .map { it.trim() }
    .filter { it.isNotEmpty() }
    .let(CallLinks::capped)

/**
 * «По ссылкам» run that starts as a guest (card p3-teams-links, §13 C3; card p3-dion): the core was given a Teams link and an
 * identity that tries the guest, or a Dion room as its main path ([VkAccess.teamsRun], the review's F2). Its count is
 * «Потоки», the own call's (D23), not «Потоки на ссылку».
 */
internal fun coreTeamsRun(params: TunnelParams): Boolean =
    coreAuthMode(params) == CsqttConstants.VkAuth.MODE_ACCOUNT &&
        VkAccess.Hashes.teamsRun(VkIdentity.of(params.vkIdentity), Held.of(coreHashes(params), params.provider))

/**
 * The core starts this run with no token (card p3-dion, the verify's V1): a guest uses none, «Авто» asks its first one when
 * it moves to the account, and so does a «По ссылкам» run with a Dion room under any «Авторизация» — the core's own rule
 * (rust-client `deferred_first_token`). Any other run that enters as the account needs its token at the start.
 */
internal fun coreStartsWithoutToken(params: TunnelParams): Boolean {
    val linksWay = params.vkHashMode != CsqttConstants.VkAutoHash.MODE_AUTO_JS && params.vkHashMode != CsqttConstants.VkAutoHash.MODE_SERVER &&
        coreAuthMode(params) == CsqttConstants.VkAuth.MODE_ACCOUNT
    return VkIdentity.of(params.vkIdentity) != VkIdentity.Account || (linksWay && coreHashes(params).any(CallLinks::isDion)) ||
        coreOwnRoom(params)
}

/**
 * «Свой звонок» on the phone's own Dion room (card p3-dion-account, plan CALL-PROVIDERS §20.5): the run's links env holds
 * the room the account made — the core's `own_room` (rust-client main.rs `own_room_of`: never under «Без входа»).
 */
internal fun coreOwnRoom(params: TunnelParams): Boolean =
    params.vkHashMode == CsqttConstants.VkAutoHash.MODE_AUTO_JS && VkIdentity.of(params.vkIdentity) != VkIdentity.Guest &&
        coreHashes(params).any(CallLinks::isDion)

/** What a run's VK account path ending means for its provider (card p3-dion, the review's F4): [dionAfterVk]. */
internal enum class DionAfterVk {
    /** A VK-first run that holds a Dion room: restart with Dion first (plan §17.3 K5). */
    Move,

    /** Dion first, so VK was the reserve of a Dion that refused: both give nothing. */
    Both,

    /** No room: VK's own stop. */
    None,
}

/**
 * Card p3-dion-account (the review's F4; plan §20.7): an own call with VK as the main and the phone's room as its reserve,
 * whose VK guests were refused in the middle of the run with no account to go on with (the core's fatal guest-closed
 * word): it moves to Dion as K5 moves it after a refused account. No answer never moves it (rule 2).
 */
internal fun ownCallMovesToDion(params: TunnelParams?, code: String): Boolean =
    params != null && code == RunKeeps.GUEST_CLOSED_EVENT && coreOwnRoom(params) && dionAfterVk(params) == DionAfterVk.Move

internal fun dionAfterVk(params: TunnelParams): DionAfterVk = when {
    // card p3-dion-account (§20.5 K5): an own call that holds the phone's room moves as a «По ссылкам» run does
    coreOwnRoom(params) -> if (params.provider == Provider.DION) DionAfterVk.Both else DionAfterVk.Move
    coreAuthMode(params) != CsqttConstants.VkAuth.MODE_ACCOUNT || coreHashes(params).none(CallLinks::isDion) -> DionAfterVk.None
    params.provider == Provider.DION -> DionAfterVk.Both
    else -> DionAfterVk.Move
}

/**
 * Card p3-dion: the run's core is on Dion now — it started there (rule 2: [Held.dionMain]) and said no switch, or it
 * started on VK and moved to Dion (a `PROVIDER` event, [switched]).
 */
internal fun coreOnDion(params: TunnelParams, switched: Boolean): Boolean {
    val started = (coreAuthMode(params) == CsqttConstants.VkAuth.MODE_ACCOUNT &&
        Held.of(coreHashes(params), params.provider).dionMain(VkIdentity.of(params.vkIdentity))) ||
        // card p3-dion-account: an own call on the phone's room starts on Dion where the app made Dion the main
        (coreOwnRoom(params) && params.provider == Provider.DION)
    return started != switched
}

/**
 * Card p3-ping-light (PL-9): the run gets its access from Dion — «С сервера» by the server's logins' kind, every other way as
 * the core decides it ([coreOnDion]).
 */
internal fun runStartsOnDion(params: TunnelParams, switched: Boolean): Boolean =
    if (params.vkHashMode == CsqttConstants.VkAutoHash.MODE_SERVER) loginsOnDion(params.serverLogins) else coreOnDion(params, switched)

/**
 * A start of a profile on the way [access] gets its access from Dion, by what the profile holds — [runStartsOnDion]'s answer
 * before the run has its parameters (csqtt 2.6.1 item 16: until then a Dion profile's start said «Получение доступа VK…»).
 * [held]: what the start would hold; [serverOnDion]: the logins the phone keeps of its server are Dion's ([loginsOnDion]), for
 * «С сервера». [SettingsStore.startsOnDion] reads both.
 */
internal fun profileStartsOnDion(access: VkAccess, identity: VkIdentity, held: Held, serverOnDion: Boolean): Boolean = when (access) {
    VkAccess.Server -> serverOnDion
    else -> held.dionMain(identity)
}

/**
 * The server's logins (shared/turn_logins.rs `Logins`) are Dion's: the first group's first login says `k: "d"`. None, or
 * unreadable: not Dion — VK is the server's own calls' default.
 */
internal fun loginsOnDion(json: String): Boolean = runCatching {
    org.json.JSONObject(json).optJSONArray("groups")?.optJSONArray(0)?.optJSONObject(0)?.optString("k") == LOGIN_KIND_DION
}.getOrDefault(false)

/** shared/turn_logins.rs `KIND_DION`. */
private const val LOGIN_KIND_DION = "d"

/** A «По ссылкам» run that enters as the account: the core counts its streams per VK link, every other way's in all. */
internal fun coreByLinks(params: TunnelParams): Boolean = coreAuthMode(params) == CsqttConstants.VkAuth.MODE_ACCOUNT && !coreTeamsRun(params)

private fun vkLinks(params: TunnelParams): Int = coreHashes(params).count(CallLinks::isVk).coerceAtLeast(1)

/** The streams a VK link gets when the account joins it, 0 — «Динамически»: the owner's total over the links, or the user's own count. */
internal fun corePerLink(params: TunnelParams): Int = when {
    params.ownerStreams != null -> OwnerStreams.perLink(params.ownerStreams, vkLinks(params))
    coreTeamsRun(params) -> CsqttConstants.Tunnel.STREAMS_PER_HASH_DYNAMIC_TOP
    else -> params.streamsPerHash
}

/**
 * The links the core is given: [coreHashes], less the VK links past the owner's total (card p3-controls-app) — each link
 * takes one stream at the least, so five links would run more than an owner's three.
 */
internal fun runLinks(params: TunnelParams): List<String> {
    val all = coreHashes(params)
    val total = params.ownerStreams?.takeIf { coreAuthMode(params) == CsqttConstants.VkAuth.MODE_ACCOUNT } ?: return all
    val vk = all.filter(CallLinks::isVk)
    val left = vk.drop(OwnerStreams.links(total, vk.size)).toSet()
    return all.filterNot { it in left }
}

/**
 * The streams a run's core is asked for (`-n`): what its command line carries and what «Логи» say the run started with.
 * «По хешам» by account: «Потоки на хеш» on every hash the core takes (it makes the total itself, rust-client run_streams).
 */
internal fun coreStreams(params: TunnelParams, hashes: List<String> = runLinks(params)): Int {
    val owner = params.ownerStreams?.takeUnless(WorkerCountPolicy::dynamic)
    return when {
        // exactly the owner's: the tens are the user's slider's (rust-client `run_streams` takes any count of 3–100)
        owner != null -> if (coreByLinks(params)) OwnerStreams.onLinks(owner, vkLinks(params)) else OwnerStreams.capped(owner, WorkerCountPolicy.maximum(true))
        coreByLinks(params) -> PerHashStreams.perLink(corePerLink(params)) * hashes.size.coerceIn(1, CsqttConstants.Tunnel.CORE_VK_HASHES)
        // review F8: a subscription node's power below the top is its top
        coreDynamic(params) -> minOf(params.dynamicTop, CsqttConstants.Tunnel.DYNAMIC_TOP)
        else -> WorkerCountPolicy.normalizeForHashValues(
            params.workersPerHash,
            hashes,
            params.allowHashRedistribution || params.vkHashMode == CsqttConstants.VkAutoHash.MODE_AUTO_JS ||
                params.vkHashMode == CsqttConstants.VkAutoHash.MODE_SERVER,
        )
    }
}

/**
 * Whether the run's core is started «Динамически» (card p3-dynamic-streams): the slider of its way holds 0 — «Потоки на
 * ссылку» under «По ссылкам», «Потоки» under every other way.
 */
internal fun coreDynamic(params: TunnelParams): Boolean =
    if (params.ownerStreams != null) {
        params.ownerStreams == CsqttConstants.Tunnel.DYNAMIC_STREAMS
    } else if (coreByLinks(params)) {
        params.streamsPerHash == PerHashStreams.DYNAMIC
    } else {
        WorkerCountPolicy.dynamic(params.workersPerHash)
    }

/**
 * A run's parameters once the core said it is on the account (`VK_IDENTITY account`): what its restarts start with. A
 * «По ссылкам» run that started as a guest in VK Teams links keeps its start's shape (card p3-teams-links, the review's
 * F2): the account joins the VK links, 3 a link («Динамически» if «Потоки» was, D23), never «Потоки на ссылку» — the core
 * is given the VK links alone from here.
 */
internal fun onTheAccount(params: TunnelParams): TunnelParams = if (coreTeamsRun(params)) {
    params.copy(
        vkIdentity = VkIdentity.Account.stored,
        vkHashes = coreHashes(params).filterNot(CallLinks::isTeams).joinToString(","),
        streamsPerHash = if (WorkerCountPolicy.dynamic(params.workersPerHash)) PerHashStreams.DYNAMIC else CsqttConstants.Tunnel.STREAMS_PER_HASH_DYNAMIC_TOP,
    )
} else {
    params.copy(vkIdentity = VkIdentity.Account.stored)
}

/** The core's secrets, for its environment (the core reads CSQTT_PASSWORD, CSQTT_VK_HASHES and, B6, CSQTT_DEVICE_KEY). */
internal fun coreSecretEnv(password: String, hashes: List<String>, deviceKey: String = "", proxyPassword: String = ""): Map<String, String> = buildMap {
    if (password.isNotEmpty()) put("CSQTT_PASSWORD", password)
    if (hashes.isNotEmpty()) put(CsqttConstants.Tunnel.VK_HASHES_ENV, hashes.joinToString(","))
    if (deviceKey.isNotEmpty()) put(CsqttConstants.Tunnel.DEVICE_KEY_ENV, deviceKey)
    if (proxyPassword.isNotEmpty()) put(CsqttConstants.Tunnel.PROXY_PASSWORD_ENV, proxyPassword)
}

/**
 * The phone's languages for the core (CSQTT_LOCALES, card p3-request-shape-like-web): its requests to VK name them in
 * Accept-Language as the phone's Chrome does. [languageTags] is `LocaleList.getDefault().toLanguageTags()`.
 */
internal fun coreLocaleEnv(languageTags: String): Map<String, String> =
    if (languageTags.isBlank()) emptyMap() else mapOf(CsqttConstants.Tunnel.LOCALES_ENV to languageTags)

object TunnelManager {
    // the server owner's VK hashes of the participant link in use, masked in every log line (resolveConnectionSource)
    @Volatile
    internal var ownerHashes: List<String> = emptyList()

    /**
     * The server's set of the run as its links sheet shows it (what it last sent, else the link's): what «Логи» number by.
     * A push in the middle of the run replaces it, as it replaces the stored set (the verify's V3).
     */
    @Volatile
    internal var ownerSet: List<String> = emptyList()

    // S8: the profile this run started from (resolveConnectionSource); hashes the server sends are stored for it
    @Volatile
    internal var sourceProfile: Int = -1

    // ... and the link it started with, null for an owner profile: only a link run takes the server's set (review F2, F3)
    @Volatile
    internal var sourceLink: String? = null

    /** The run's own profile, link and owner hashes (resolveConnectionSource writes them for the profile it resolves). */
    internal data class RunIdentity(val profile: Int, val link: String?, val ownerHashes: List<String>, val ownerSet: List<String> = emptyList())

    internal fun runIdentity(): RunIdentity = RunIdentity(sourceProfile, sourceLink, ownerHashes, ownerSet)

    /**
     * The profile a pick is switching the run to, until switchProfile applies it or the run ends (verify N1): picks and
     * the add toast compare against where the run is going, not the old profile it still runs on meanwhile.
     */
    @Volatile
    internal var switchTarget: Int? = null

    internal fun runTargetProfile(): Int = switchTarget ?: sourceProfile

    /** The profiles' names, as the service reads them (never at a post): the notices' header names the run's connection. */
    @Volatile
    internal var profileNames: Map<Int, String> = emptyMap()

    /** The run's connection by name, for a notice's header («CSQTT · Albania X»); null while the names are not read yet. */
    internal fun runName(): String? = profileNames[runTargetProfile()]?.takeIf { it.isNotBlank() }

    internal fun applyRunIdentity(identity: RunIdentity) {
        sourceProfile = identity.profile
        sourceLink = identity.link
        ownerHashes = identity.ownerHashes
        ownerSet = identity.ownerSet
    }

    val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile
    var activeScope: CoroutineScope = scope

    @Volatile
    private var process: Process? = null
    @Volatile
    private var processGeneration = 0L
    @Volatile
    private var processIdentity: ProcessIdentity? = null
    @Volatile
    private var nativeProcessPid: Int? = null
    /** The core's process while one runs: «Монитор ресурсов» reads its CPU time and memory (P3 B6b-1). */
    internal val corePid: Int? get() = nativeProcessPid
    @Volatile
    private var readerJob: Job? = null
    @Volatile
    private var restartJob: Job? = null
    @Volatile
    private var workerRecoveryJob: Job? = null
    private val transportRestartPending = AtomicBoolean(false)
    private val callRecoveryPending = AtomicBoolean(false)
    private val workerRecoveryPolicy = WorkerRecoveryPolicy()
    @Volatile
    private var crashRestartStreak = 0
    private const val STARTUP_DIAGNOSTIC_MS = 30_000L
    private const val CRASH_RESTART_STABLE_MS = 30_000L
    private const val CRASH_RESTART_MAX_DELAY_MS = 60_000L
    // a core that says its VK account is refused and is still alive this long after — a refusal mid-run — is ended with
    // STOP, and its exit decides (holdAccountRefusal)
    private const val ACCOUNT_REFUSAL_EXIT_MS = 3_000L
    // the core's line asking for a fresh VK token (rust-client vk_account.rs TOKEN_NEEDED_LINE)
    private const val VK_TOKEN_NEEDED = "VK_TOKEN_NEEDED"
    private const val VPN_START_RETRY_MS = 10_000L
    private const val TUN_LOSS_REBUILD_WINDOW_MS = 60_000L
    // a stream is ready but GETCONF got no answer for this long: the server hangs (M-2, amurcanov #42)
    private const val SERVER_SILENT_MS = 20_000L

    private val startStopMutex = kotlinx.coroutines.sync.Mutex()
    private val lifecycleState = TunnelLifecycleState()
    private val lifecycleCommand = AtomicLong()

    /** What the core said of its VK account: VK's answer as the app reads it, and the core's own sentence, for the log. */
    private class AccountRefused(val refusal: VkRefusal, val word: String)

    private data class ProcessIdentity(
        val process: Process,
        val generation: Long,
        val ticket: TunnelLifecycleTicket,
        val shutdownGraceMs: Long,
        val startupProgress: TunnelStartupProgress = TunnelStartupProgress(),
    ) {
        val inputLock = Any()
        val readyWorkers = mutableSetOf<Int>()

        /** Moves each time the stream of worker ≤ 1 comes up or ends: the wait of [onFirstStreamUp] is of one life of it. */
        val firstStreamLife = AtomicLong()
        val dtlsWorkers = mutableSetOf<Int>()
        val handshakeRetries = HandshakeRetries()
        // the hashes of this process reported dead (CALL_UNAVAILABLE), in every mode (B5h1 review F1)
        val unavailableHashes = mutableSetOf<String>()
        // card p3-dion: the run went on with the reserve provider (a PROVIDER event): a later PROVIDERS_REFUSED is both refusing
        @Volatile
        var providerSwitched = false
        // card p3-dion (the review's F4; plan §17.3 K5): VK's account path ended — every VK link dead, or VK refused the
        // account — in a run that holds a Dion room: the exit restarts it with Dion first, once
        @Volatile
        var toDion = false
        // set synchronously, before any stop is launched: the reader's exit then never restarts this process (M-47)
        val fatal = FirstFatal()
        // either way of «Звонки VK»: the core could not go on with the run's own VK account — what VK said of it, and the
        // core's own sentence for the log. Not a fatal cause yet: the exit decides whether the run goes on with the
        // account stored by now (RunKeeps.onFatal, RunKeeps.atExit)
        @Volatile
        var accountRefused: AccountRefused? = null
        // «С сервера» got no logins (D6): held until the core has exited, where RunKeeps.serverCallsExit decides
        @Volatile
        var serverCalls: CoreFatal.ServerCalls? = null
        // card p3-small-262: the network let this start into no calls: the exit waits and starts again
        @Volatile
        var callsWait: CallsWait? = null
        @Volatile
        var silenceArmed = false
    }

    @Volatile
    private var wrapAuthTimeoutCount = 0
    private var lastVpnStartAttemptMs = 0L
    @Volatile
    private var lastTunLossMs = 0L
    @Volatile
    var processStartedAtMs = 0L
    @Volatile
    private var currentParams: TunnelParams? = null
        set(value) {
            field = value
            publishTaken()
            publishStartOnDion()
        }

    /**
     * The running process moved to the other provider (its `PROVIDER`): false again with each new run and each new process,
     * which start from the parameters — a restart after a move to Dion has it in them (`provider`, `providerMoved`).
     */
    @Volatile
    private var startSwitched = false

    private fun publishStartOnDion() {
        startOnDion.value = currentParams?.let { runStartsOnDion(it, startSwitched) }
    }

    // Card p3-apply-bar: what the run's start read of its profile (RunRead), beside the parameters made from it. Set
    // where a run's parameters are first set (a start, a switch), kept by every restart the run makes itself, moved by
    // a subscription's refresh of the run's node, gone with the run
    @Volatile
    private var currentRead: RunRead? = null
    private val takenState = MutableStateFlow<RunTaken?>(null)

    /**
     * The run and what it took, for the screens that say what waits for a reconnect; null with no run, and for a run
     * whose start gave no record. Published with every change of the run's parameters: its account moves with them.
     */
    internal val taken: StateFlow<RunTaken?> = takenState

    private fun publishTaken() {
        val params = currentParams
        val read = currentRead
        takenState.value = if (params != null && read != null) RunTaken.of(read, params) else null
    }

    /** «Переподключить» was tapped and the run has not yet started again on what the store holds (reconnectRun). */
    internal val reconnecting = MutableStateFlow(false)

    /** The run is one of «Только прокси» (card p3-proxy-run): the phone's VPN is another app's. */
    internal val proxyRun: Boolean get() = currentParams?.proxy != null

    /** The run's front end for the screens, set with the run ([installRun]); null with no run. */
    internal val front = MutableStateFlow<RunFront?>(null)

    @Volatile
    private var proxyStored = false

    /** What the screens, the tile and the widget show as «Прокси»: the run's own mode, with no run the stored switch. */
    internal val proxyShown = MutableStateFlow(false)

    private fun publishFront() {
        proxyShown.value = front.value?.let { it.proxy != null } ?: proxyStored
    }

    internal val proxyNews = MutableStateFlow<ProxyNews?>(null)

    /** Another app logged in to the port in this run: «Ждёт другое приложение» is over. */
    internal val proxyClient = MutableStateFlow(false)

    /** A VPN run is being replaced by one of «Только прокси»: the other app may take the VPN before the core is replaced. */
    @Volatile
    private var proxyNext = false

    /** What a switch under way read of the mode, until its run is installed or the switch is given up. */
    internal fun switchesTo(proxy: ProxyAccess?) {
        proxyNext = proxy != null
    }

    /** What TunVpnService says is about a run that is over: another app has the VPN, or is about to. */
    private val interfaceIsGone: Boolean get() = proxyRun || proxyNext

    /**
     * A run's record and parameters take the place of whatever was there — a start, a switch — or go with the run
     * (nulls). A reconnect that was asked for has its run by then, or has none to wait for: the bar's waiting ends
     * with the same step, so no screen is told «nothing waits» of the new record a moment before «not reconnecting».
     */
    private fun installRun(read: RunRead?, params: TunnelParams?) {
        currentRead = read
        clearCallsWait()
        startSwitched = false
        currentParams = params
        front.value = params?.let { RunFront(it.proxy) }
        proxyClient.value = false
        publishFront()
        proxyNext = false
        reconnecting.value = false
        serverFallbackOn.value = params?.serverFallback == true
        if (params?.serverFallback != true) serverFallbackCode.value = ""
    }

    /**
     * For the instrumented tests: a run as the manager would hold it, with no core behind it — what its start read and
     * the parameters made from it; nulls for no run. The same step a start, a switch and a stop make ([installRun]):
     * the screens read nothing else of a run's settings.
     */
    @androidx.annotation.VisibleForTesting
    internal fun fakeRun(read: RunRead?, params: TunnelParams?) = installRun(read, params)
    @Volatile
    private var strongAppContext: Context? = null
    @Volatile
    private var lastContext: WeakReference<Context>? = null
    private fun activeContext(): Context? = strongAppContext ?: lastContext?.get()
    @Volatile
    private var activeSettingsStore: SettingsStore? = null
    @Volatile
    private var currentCaptchaSolveMethod = "auto" 
    @Volatile
    private var lastAppliedDns: String? = null

    val running = MutableStateFlow(false)
    val starting = MutableStateFlow(false)

    /**
     * D6 (card p3-vk-server-calls): the run is «Свой звонок» because «С сервера» got no logins — «Туннель» says so under
     * «Звонки VK» («Сейчас: свой звонок — сервер недоступен из этой сети») while it lasts.
     */
    val serverFallbackOn = MutableStateFlow(false)

    /** Why the run went «Свой звонок» (the core's word: ServerCallsWord), so its line says the reason (the review's F16). */
    val serverFallbackCode = MutableStateFlow("")
    val stopping = MutableStateFlow(false)
    val config = MutableStateFlow<String?>(null)
    val activeWorkers = MutableStateFlow(0)
    /**
     * The run is on and paused: the one paused flag every reader keeps to (picks, imports, refreshes, the run's record),
     * whatever the pause is for — the Wi-Fi, or a server's work ([pausedForWork], P3 B4b-2).
     */
    val autoPausedForWifi = MutableStateFlow(false)

    /**
     * P3 B4b-2: the server work a run of «Сервер» asks the tunnel to pause for («Приостановить туннель», TunnelHold.App);
     * null while none asks. The service pauses on it, and clears it at a stop, at «Возобновить» and at a new start.
     */
    internal val workPause = MutableStateFlow<WorkPause?>(null)

    /** The work the tunnel IS paused for, published with the pause; null for a pause of the Wi-Fi's, or none. */
    internal val pausedForWork = MutableStateFlow<WorkPause?>(null)
    /** B5f2: what the service decided about the Wi-Fi the phone is on (F6); null while no run is on. */
    internal val wifiStatus = MutableStateFlow<WifiStatus?>(null)
    val vpnReady = MutableStateFlow(false)
    val serverRoutingActive = MutableStateFlow(false)
    val activeServerRoutingRule = MutableStateFlow<ServerRoutingRule?>(null)
    val serverAssignedWorkers = MutableStateFlow<Int?>(null)
    val lastTunnelDiagnostic = MutableStateFlow("")
    // the uptime is computed where it is shown, while it is shown: no ticker runs with the screen off (M-48)
    val uptime = MutableStateFlow(UptimeMark())

    private val pausedForNoNetwork = NetworkPauseGate()

    // the inputs of the connection state (M-43) that the flows above do not carry
    private val tunconfThisProcess = MutableStateFlow(false)
    private val everConnected = MutableStateFlow(false)
    private val networkPaused = MutableStateFlow(false)
    /** The service waits for a network VK answers on, before the process starts. */
    internal val awaitingNetwork = MutableStateFlow(false)

    /** «Только прокси»: why a run waits although the phone has a network (OTHER_VPN, BLOCKED; [ProxyWait]); null otherwise. */
    internal val waitsFor = MutableStateFlow<PhysicalNetworkPauseReason?>(null)

    /** [waitsFor] as every surface says it: null while the phone has no network at all, where «Ожидание сети» is the truth. */
    internal val waitSaid = MutableStateFlow<PhysicalNetworkPauseReason?>(null)
    private val serverSilent = MutableStateFlow(false)
    /**
     * Card p3-server-gone: the core waits for its server (STATS `waiting`): «Ожидание сервера», and a stream count of zero
     * is no fault — the core brings its streams back itself, with no new VK logins, so the app restarts nothing.
     */
    private val serverWaiting = MutableStateFlow(false)

    /**
     * Card p3-small-262: the network lets the run into no calls, and the run tries again by itself. From the first such exit
     * to the first login, through the tries; gone with the run, and with an exit for another reason.
     */
    private val callsWait = MutableStateFlow<CallsWait?>(null)

    /** The tries since the wait or the network began ([CallsWait.pauseMs]). */
    @Volatile
    private var callsTries = 0

    private fun clearCallsWait() {
        callsWait.value = null
        callsTries = 0
    }

    /** «Свой звонок» that «С сервера» went on with has had a login: what stops the run later is not the server's doing. */
    @Volatile
    private var fallbackWorked = false

    /** A login came: the wait is over, and the time shown is the connection's from here. */
    private fun onLoginCame(identity: ProcessIdentity) {
        if (!isCurrent(identity)) return
        fallbackWorked = true
        if (callsWait.value == null) return
        clearCallsWait()
        startUptimeTimer()
        serverFallbackOn.value = currentParams?.serverFallback == true
    }

    /** [anew]: the network or the account is another one, so the pauses begin anew. The next try comes now, if none runs. */
    private fun hurryCallsWait(anew: Boolean) {
        if (callsWait.value == null) return
        if (anew) callsTries = 0
        if (!pausedForNoNetwork.isPaused()) restartNowIfWaiting()
    }

    /** A network came or went while another stays: the service's word. */
    internal fun onNetworksMoved() = hurryCallsWait(anew = true)

    /** The phone has a VK account selected now: a run that waits for a sign-in goes on with it. */
    internal fun onVkAccountSelected() {
        if (callsWait.value?.way == CallsWait.Way.SignIn) hurryCallsWait(anew = true)
    }

    /** For the instrumented tests: a run that waits, with no core behind it; null ends it. */
    @androidx.annotation.VisibleForTesting
    internal fun fakeCallsWait(wait: CallsWait?) {
        callsWait.value = wait
        running.value = wait != null
    }
    /** P3 §1.9: what the core's STATS say of its rest; [dormant] is the part of it the connection state reads. */
    private val rest = TunnelRest()
    private val dormant = MutableStateFlow(false)
    private val runFatal = AtomicReference(FirstFatal())
    val failure = MutableStateFlow<String?>(null)
    /** The run's traffic from STATS (M-89); null before the first reading. */
    val traffic = MutableStateFlow<TrafficSnapshot?>(null)
    private val trafficTracker = TrafficTracker()
    /** The workers the running process was started with (`-n`), 0 without a run (L-27). */
    val targetWorkers = MutableStateFlow(0)
    /**
     * Card p3-dynamic-streams: under «Динамически», whether the run holds its top (something loads) or its quiet 3, from
     * the core's STATS; null for a fixed count, and without a run.
     */
    val dynamicBusy = MutableStateFlow<Boolean?>(null)
    /**
     * Card p3-dynamic-old-server-line: the streams a «Динамически» run holds for good, its server being older than 2.6.0
     * (the core's STATS `held`); null otherwise and without a run.
     */
    val dynamicHeld = MutableStateFlow<Int?>(null)
    /**
     * P3 §1.3a: how far the running process's start is, for the line under «Подключение…»; null without a process. It
     * follows that process's [TunnelStartupProgress], which only moves forward.
     */
    internal val startProgress = MutableStateFlow<TunnelStartupStage?>(null)
    /**
     * Card p3-ping-light (PL-9, the operator 2026-12-15): the run's access is Dion's, so the line under «Подключение…» names
     * Dion. Set from the run's parameters ([runStartsOnDion]) as they are set, at each new process, and at the core's move
     * to the other provider (`PROVIDER`). Null while no run has its parameters — a start still being prepared too: the
     * profile says it then ([profileStartsOnDion]).
     */
    internal val startOnDion = MutableStateFlow<Boolean?>(null)
    /** This process sent its TUNCONF: of a start, only the VPN interface is left. */
    internal val tunconfHere: StateFlow<Boolean> = tunconfThisProcess
    /** P3 §1.9: at rest, where a stream count is no news. */
    internal val atRest: StateFlow<Boolean> = dormant
    /**
     * Streams that said they are ready since the core's last report (P3 §1.3a). Only what Home shows reads it: the
     * connection state and the rest keep to the core's own count ([activeWorkers]).
     */
    private val readyAhead = MutableStateFlow(0)
    private val vpnIntentGate = VpnIntentGate()

    val connectionState: StateFlow<ConnectionState> = combine(
        listOf<kotlinx.coroutines.flow.Flow<Any?>>(
            running, starting, stopping, autoPausedForWifi, networkPaused, awaitingNetwork,
            ManlCaptchaWebViewManager.needed, tunconfThisProcess, vpnReady, activeWorkers, everConnected, serverSilent,
            failure, dormant, pausedForWork, serverWaiting, callsWait,
        ),
    ) { values: Array<Any?> ->
        deriveConnectionState(
            ConnectionInputs(
                running = values[0] as Boolean,
                starting = values[1] as Boolean,
                stopping = values[2] as Boolean,
                pausedOnWifi = values[3] as Boolean,
                waitingForNetwork = values[4] as Boolean || values[5] as Boolean,
                captchaNeeded = values[6] as Boolean,
                tunconf = values[7] as Boolean,
                vpnReady = values[8] as Boolean,
                activeWorkers = values[9] as Int,
                everConnected = values[10] as Boolean,
                serverSilent = values[11] as Boolean,
                failure = values[12] as String?,
                dormant = values[13] as Boolean,
                pausedForWork = values[14] != null,
                waitingForServer = values[15] as Boolean,
                waitingForCalls = values[16] as CallsWait?,
            ),
        )
    }.stateIn(scope, SharingStarted.Eagerly, ConnectionState.Idle)

    /**
     * The count Home counts the streams against (StreamsLine.running): the run's own or the server's limit, and under
     * «Динамически» the quiet 3 or the most streams up since the loading began (card p3-dynamic-streams).
     */
    internal val runningWorkers: StateFlow<Int> = combine(
        targetWorkers, serverAssignedWorkers,
        // review F6: `busy` from this scan alone, and the peak of the core's own count — the streams ready since its last
        // report count in what Home shows ([shownWorkers]), never in what it counts against, so no half update latches
        combine(dynamicBusy, activeWorkers) { busy, active -> busy to active }
            .scan(null as Boolean? to 0) { (previousBusy, peak), (busy, up) ->
                busy to StreamsLine.peak(peak, previousBusy, busy, up)
            },
    ) { target, limit, (busy, peak) -> StreamsLine.running(target, limit, busy, peak) }
        .stateIn(scope, SharingStarted.Eagerly, 0)

    /**
     * The stream count as Home says it (P3 §1.3a): the core's last report and the streams ready since, so a stream is
     * counted when it says it is ready and not at the next report, up to half a second later.
     */
    internal val shownWorkers: StateFlow<Int> = combine(
        activeWorkers, readyAhead, runningWorkers,
    ) { active, ahead, running ->
        streamsShown(active, ahead, running)
    }.stateIn(scope, SharingStarted.Eagerly, 0)

    /**
     * When every stream the core runs was last up (elapsedRealtime), null while one is missing: Home says the count for
     * two seconds more, and a screen made again inside them says it for the rest of them.
     */
    internal val streamsFullSince: StateFlow<Long?> = combine(
        shownWorkers, runningWorkers,
    ) { shown, running ->
        shown to running
    }.scan(null as Long?) { previous, (shown, running) ->
        // no clock with nothing running: a unit test has none, and its error would fall on whichever test comes next
        if (running <= 0) null else StreamsLine.fullSince(previous, shown, running, SystemClock.elapsedRealtime())
    }.stateIn(scope, SharingStarted.Eagerly, null)

    /** The state as of now, for a tap's decision: the flow above follows its inputs a moment later. */
    fun currentConnectionState(): ConnectionState = deriveConnectionState(
        ConnectionInputs(
            running = running.value,
            starting = starting.value,
            stopping = stopping.value,
            pausedOnWifi = autoPausedForWifi.value,
            pausedForWork = pausedForWork.value != null,
            waitingForNetwork = networkPaused.value || awaitingNetwork.value,
            captchaNeeded = ManlCaptchaWebViewManager.needed.value,
            tunconf = tunconfThisProcess.value,
            vpnReady = vpnReady.value,
            activeWorkers = activeWorkers.value,
            everConnected = everConnected.value,
            serverSilent = serverSilent.value,
            failure = failure.value,
            dormant = dormant.value,
            waitingForServer = serverWaiting.value,
            waitingForCalls = callsWait.value,
        ),
    )

    /**
     * The service accepted a START (or restores one): the last run's failure is no longer the state, whatever ends this
     * attempt (review F3).
     */
    internal fun beginStartRequest(context: Context) {
        // B5g: the log keeps the last connection; this one starts under its own heading, before its VK calls are made
        LogBook.app.beginConnection()
        // card p3-battery-locks: its first lines go into the tail. A run restored behind a dark screen writes the tail
        // at no other moment (no stop, no error line, the screen never on): ended there, it left no record of its own,
        // and the next start could not say its end under them
        LogTail.requestSave(LogTail.STOP_SETTLE_MS)
        runFatal.set(FirstFatal())
        failure.value = null
        // a new run needs no captcha yet: a need left by the last one ends here (review H1)
        ManlCaptchaWebViewManager.cancelCaptcha()
        starting.value = true
        // B5h1: the last stop's cause and its notification belong to the run that ended
        val appContext = context.applicationContext
        StopNotice.cancel(appContext)
        scope.launch(stopCauseWriter) { runCatching { SettingsStore(appContext).clearLastStopCause() } }
    }

    // B5h1: the stop cause's clear and its save, in the order they were asked for (a start refused at once records its
    // cause right after the start cleared the last one)
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private val stopCauseWriter = Dispatchers.IO.limitedParallelism(1)

    /**
     * A stop that a VK account ends (StopCause.accountResolves: a start refused for no account, or none selected, or VK
     * refusing the run's account) is over: the phone has a selected account now, not marked refused — or, for the two that
     * ask to choose one, it holds none at all any more, and «Главная»'s standing «Войдите в VK» says the rest. The stop,
     * its stored cause and its notification go, as the next start would clear them — in both layouts of «Главная», after
     * a process death too. CsqttApplication calls it; the store is read afresh here. Any other stop stays until the next start.
     */
    internal fun endStopAnAccountResolves(context: Context) {
        val cause = failure.value ?: return
        if (!StopCause.accountResolves(cause) || running.value || starting.value) return
        val appContext = context.applicationContext
        scope.launch {
            // read afresh: a refusal unselects its account in the store BEFORE it records its stop, and a collector of the
            // store may not have heard of that yet — the account the stop is for never ends it
            val store = SettingsStore(appContext)
            val selected = runCatching { store.vkSelectedAccount.first() }.getOrDefault("")
            val accounts = runCatching { store.vkAccounts.first() }.getOrNull() ?: return@launch
            val ends = if (accounts.isEmpty()) {
                !StopCause.signInHelps(cause)
            } else {
                selected.isNotBlank() && accounts.none { it.key == selected && it.refusedAt > 0L }
            }
            if (!ends || failure.value != cause || running.value || starting.value) return@launch
            runFatal.set(FirstFatal())
            failure.value = null
            StopNotice.cancel(appContext)
            launch(stopCauseWriter) { runCatching { store.clearLastStopCause() } }
        }
    }

    /**
     * «Включить «Авто»» of a «Без входа» stop (card p3-teams-guests, D15, D16): the stop is answered — its cause, stored
     * cause and notification go, as after a sign-in that resolves «Войдите в VK». Only that stop, and only while nothing runs.
     */
    internal fun endGuestStop(context: Context) {
        val cause = failure.value ?: return
        if (!(StopCause.toAutoHelps(cause) || StopCause.toOwnCallHelps(cause) || StopCause.toServerHelps(cause) || StopCause.toVkHelps(cause)) ||
            running.value || starting.value
        ) return
        val appContext = context.applicationContext
        runFatal.set(FirstFatal())
        failure.value = null
        StopNotice.cancel(appContext)
        scope.launch(stopCauseWriter) { runCatching { SettingsStore(appContext).clearLastStopCause() } }
    }

    /** B5h1: at the app's start, the cause an earlier process stored, unless a run began meanwhile (StopCause.restored). */
    internal fun restoreStoppedCause(stored: String?) {
        StopCause.restored(stored, running.value, starting.value, failure.value)?.let { failure.value = it }
    }

    /** The process is gone: its last speed is not the tunnel's (review F4); the totals stay. */
    private fun clearTrafficSpeed() {
        traffic.value = traffic.value?.copy(downBytesPerSecond = 0L, upBytesPerSecond = 0L, hasSpeed = false)
    }

    // a routing reload asked while no process runs (a crash restart's backoff): the next process rebuilds the TUN
    private val vpnRebuildPending = AtomicBoolean(false)

    private fun syncNetworkPaused() {
        networkPaused.value = pausedForNoNetwork.isPaused()
    }

    private fun markConnectedIfReady() {
        if (running.value && tunconfThisProcess.value && vpnReady.value && activeWorkers.value > 0) {
            everConnected.value = true
            // a process that has kept the run up for a while is healthy, however it ends later (B5e4 review F2); one
            // that dies within that time still counts, so a crash right after connecting keeps its backoff (verify)
            val start = processStartedAtMs
            if (start > 0L && SystemClock.elapsedRealtime() - start >= CRASH_RESTART_STABLE_MS) crashRestartStreak = 0
            // a captcha need with no ask live is over once the run works (B5h2)
            ManlCaptchaWebViewManager.onRunProgress()
        }
    }

    /**
     * The first fatal cause of the run is the one shown (M-47); a later one only goes to the log. B5h1: it is kept until
     * the next start, across process death too, and announced by its own notification while the app is not in front.
     */
    internal fun recordRunFailure(cause: String, context: Context? = activeContext(), silent: Boolean = false) {
        val fatal = runFatal.get()
        if (!fatal.record(StopCause.masked(cause, ownerHashes))) return
        val recorded = fatal.cause ?: return
        failure.value = recorded
        val appContext = context?.applicationContext ?: return
        val profile = sourceProfile
        scope.launch(stopCauseWriter) { runCatching { SettingsStore(appContext).saveLastStopCause(recorded, profile) } }
        if (StopCause.announces(MainActivity.isForeground)) StopNotice.post(appContext, recorded, silent, runName())
    }

    val cooldownActive = MutableStateFlow(false)
    private var cooldownJob: Job? = null

    private fun startUptimeTimer() {
        processStartedAtMs = SystemClock.elapsedRealtime()
        uptime.value = UptimeMark(startedAtMs = processStartedAtMs)
    }

    private fun stopUptimeTimer() {
        val start = processStartedAtMs
        if (start > 0L) {
            uptime.value = UptimeMark(frozenSeconds = (SystemClock.elapsedRealtime() - start) / 1000L)
            processStartedAtMs = 0L
        } else if (uptime.value.frozenSeconds == null) {
            uptime.value = UptimeMark()
        }
    }

    fun getCurrentParams(): TunnelParams? = currentParams

    /**
     * B5h1 review F1: whether the run still has a hash no CALL_UNAVAILABLE named. A recovery whose token VK refused can
     * mint no new call, so it stops the run only once none is left; until then the live calls carry it.
     */
    internal fun runHasLiveHashes(): Boolean {
        val identity = processIdentity ?: return false
        val hashes = currentParams?.vkHashes?.split(Regex("[,\\s\\n]+"))?.map(String::trim)?.filter(String::isNotEmpty)
            ?: return false
        val dead = synchronized(identity.unavailableHashes) { identity.unavailableHashes.toSet() }
        return hashes.any { it !in dead }
    }

    private fun processIdOf(activeProcess: Process): Int? {
        return runCatching {
            val field = activeProcess.javaClass.getDeclaredField("pid")
            field.isAccessible = true
            field.getInt(activeProcess).takeIf { it > 0 }
        }.getOrNull() ?: Regex("pid=(\\d+)")
            .find(activeProcess.toString())
            ?.groupValues
            ?.getOrNull(1)
            ?.toIntOrNull()
            ?.takeIf { it > 0 }
    }

    init {
        scope.launch {
            running.collect { started ->
                if (started) starting.value = false
            }
        }
    }

    fun restartForNetworkSwap(context: Context) {
        requestTransportRestart(
            context.applicationContext,
            "network_swap",
            "[OK] Сеть доступна · переподключение",
        )
    }

    fun restartAfterVkRecovery(context: Context) {
        // card p3-server-gone (review B's F1): a core that began to wait for its server while VK was probed restarts nothing
        // card p3-small-262: nor beside a wait that starts the core again itself
        if (!running.value || activeWorkers.value != 0 || serverWaiting.value || callsWait.value != null) return
        requestTransportRestart(
            context.applicationContext,
            "workers_zero_vk_ready",
            "[NET] Потоки: 0 · обновление TURN",
        )
    }

    fun onPhysicalNetworkAvailable(context: Context) {
        if (!running.value) return
        if (pausedForNoNetwork.resume()) {
            syncNetworkPaused()
            val identity = processIdentity
            if (identity == null) {
                restartNowIfWaiting()
            } else {
                activeScope.launch {
                    writeProcessCommand(identity, "RESUME", "network_resume_command_error")
                }
            }
        }
        onNetworksMoved()
    }

    /** P3 §1.9: the core's process is gone, or a new one starts: nothing of it is at rest. */
    private fun endRest() {
        rest.reset()
        dormant.value = false
        // card p3-server-gone (review B's F7): the wait was that process's; a new one says its own
        serverWaiting.value = false
    }

    /** Card p3-rtcp-idle-like-call (A1): the screen as the service's receiver last reported it, for each core. */
    private val screenWord = ScreenWord()

    /**
     * The service's screen receiver: on (P3 §1.9: WAKE — the core makes the streams its relay dropped in the phone's sleep
     * again now, before the user's first tap needs them; and its streams' call-like rest traffic goes) or off (DIM: that
     * rest traffic stops, so nothing of the tunnel's keeps a dark phone awake).
     */
    internal fun screen(on: Boolean) {
        screenWord.reported = on
        if (on && CallsWait.screenHurries(callsTries)) hurryCallsWait(anew = false)
        val identity = processIdentity ?: return
        activeScope.launch { tellScreen(identity) }
    }

    /** The screen's last word, read under the core's input lock: of two writes crossing, the last says the latest. */
    private fun tellScreen(identity: ProcessIdentity) {
        synchronized(identity.inputLock) {
            val command = screenWord.command() ?: return
            writeProcessCommand(identity, command, "screen_command_error")
        }
    }

    /** B5f2: a restart that what it waits for can hurry: one scheduled while offline, or a [callsWait]'s next try. */
    private class WaitingRestart(val job: Job, val context: Context, val params: TunnelParams, val epoch: Long)

    @Volatile
    @SuppressLint("StaticFieldLeak") // the application context only
    private var waitingRestart: WaitingRestart? = null

    /**
     * B5f2 (B5e4's backlog): an exit while offline waits the longest delay, so a network that comes back sooner starts the
     * restart now — if that restart is still the one pending and no process runs.
     */
    private fun restartNowIfWaiting() {
        activeScope.launch {
            startStopMutex.withLock {
                val pending = waitingRestart ?: return@withLock
                waitingRestart = null
                if (restartJob !== pending.job || !pending.job.isActive || process != null) return@withLock
                scheduleRestartLocked(pending.context, pending.params, pending.epoch, 0L)
            }
        }
    }

    /** «Только прокси»: the port listens, as the interface is up in the VPN mode. */
    private fun onProxyListening() {
        vpnReady.value = true
        markConnectedIfReady()
        lastTunnelDiagnostic.value = ""
        activeScope.launch { activeSettingsStore?.clearTunnelDiagnostic() }
    }

    fun onVpnInterfaceReady(dns: String? = null, builtRule: ServerRoutingRule? = activeServerRoutingRule.value) {
        if (interfaceIsGone) return
        vpnReady.value = true
        markConnectedIfReady()
        lastTunnelDiagnostic.value = ""
        activeScope.launch { activeSettingsStore?.clearTunnelDiagnostic() }
        if (!dns.isNullOrBlank() && dns != lastAppliedDns) {
            lastAppliedDns = dns
            updateLog(
                key = "vpn_dns_active_${dnsProfileName(dns)}",
                message = "[SERVER] DNS применён: ${dnsProfileName(dns)} ✓",
                priority = 32,
                level = LogLevel.OK,
            )
        }
        if (activeServerRoutingRule.value == null) {
            activeContext()?.let { ctx -> activeScope.launch { logEffectiveLocalRouting(SettingsStore(ctx, ProfileScope.Run)) } }
        }
        rebuildIfRuleMoved(builtRule)
    }

    fun onRoutingUpdated(builtRule: ServerRoutingRule? = activeServerRoutingRule.value) {
        if (interfaceIsGone) return
        vpnReady.value = true
        lastTunnelDiagnostic.value = ""
        activeScope.launch { activeSettingsStore?.clearTunnelDiagnostic() }
        updateLog(
            key = "vpn_routing_updated",
            message = "[СЕТЬ] Маршрутизация приложений обновлена ✓",
            priority = 25,
            level = LogLevel.NET,
        )
        rebuildIfRuleMoved(builtRule)
    }

    /**
     * M-58: `startVpn` reads the server rule when it runs, so a ROUTING event that lands between a rebuild and vpnReady
     * left the VPN on the rule it read. On every ready the rule the interface was built with is compared with the active
     * one; a difference rebuilds once (the rebuild reads the active rule, so it settles).
     */
    private fun rebuildIfRuleMoved(builtRule: ServerRoutingRule?) {
        if (!vpnInputsDiffer(builtRule, activeServerRoutingRule.value)) return
        updateLog("vpn_rule_moved", "[СЕТЬ] Правило маршрутизации сменилось во время сборки VPN — пересборка", 25, level = LogLevel.NET)
        reloadVpn()
    }

    fun onVpnInterfaceStopped() {
        // the proxy may listen already when the interface before it says that it closed
        if (proxyRun) return
        vpnReady.value = false
    }

    private fun recordTunnelDiagnostic(code: String, message: String) {
        // B5g: it can carry an exception's or the core's text, and it is kept: masked as a stop's cause is
        val masked = StopCause.masked(message, ownerHashes)
        val diagnostic = "$code: ${masked.trim()}".take(480)
        lastTunnelDiagnostic.value = diagnostic
        val context = activeContext() ?: return
        scope.launch {
            val store = activeSettingsStore ?: SettingsStore(context, ProfileScope.Run).also {
                activeSettingsStore = it
            }
            store.saveTunnelDiagnostic(code, masked)
        }
    }

    internal fun onVpnRecoverableFailure(message: String, kind: VpnFailureKind) {
        if (interfaceIsGone) return
        if (!VpnRecoveryPolicy.keepsTunnelRequested(kind)) {
            onVpnTerminalFailure(message, kind)
            return
        }
        vpnReady.value = false
        val diagnostic = VpnRecoveryPolicy.message(kind, message)
        recordTunnelDiagnostic(kind.code, diagnostic)
        updateLog("${kind.code}_recover", "[VPN] $diagnostic · восстановление", 98, true)
        val context = activeContext() ?: return
        if (!running.value || !lifecycleState.isDesiredRunning()) return
        requestTransportRestart(
            context.applicationContext,
            kind.code,
            "[VPN] Восстановление интерфейса и транспорта",
        )
    }

    internal fun onVpnTerminalFailure(
        message: String,
        kind: VpnFailureKind = VpnFailureKind.TunEstablishFailed,
    ) {
        if (interfaceIsGone) return
        vpnReady.value = false
        val diagnostic = VpnRecoveryPolicy.message(kind, message)
        recordTunnelDiagnostic(kind.code, diagnostic)
        updateLog("${kind.code}_terminal", "✗ VPN TUN: $diagnostic", 99, true)
        // B5h1: a revoke is another VPN app or the user in Android's settings, not a fault to read about
        // review F3: the user may have done it (Android's VPN panel, another VPN app), so its notice makes no sound
        val revoked = kind == VpnFailureKind.PermissionRevoked
        recordRunFailure(if (revoked) StopCause.VPN_REVOKED else "VPN: $diagnostic", silent = revoked)
        scope.launch {
            startStopMutex.withLock {
                stopLocked(processIdentity)
            }
        }
    }

    internal fun suspendForNoNetwork(reason: PhysicalNetworkPauseReason) {
        if (!running.value || !pausedForNoNetwork.pause()) return
        syncNetworkPaused()
        val message = when (reason) {
            PhysicalNetworkPauseReason.AIRPLANE_MODE -> "[NET] Режим полёта · ожидание"
            PhysicalNetworkPauseReason.OFFLINE -> "[NET] Сеть отключена · ожидание"
            // said when the wait for it began (TunnelService.holdForOtherVpn)
            PhysicalNetworkPauseReason.OTHER_VPN, PhysicalNetworkPauseReason.BLOCKED -> null
        }
        message?.let { updateLog("network_pause", it, 2, false, LogLevel.NET) }
        val identity = processIdentity ?: return
        activeScope.launch {
            if (pausedForNoNetwork.isPaused()) {
                writeProcessCommand(identity, "PAUSE", "network_pause_command_error")
            }
        }
    }

    fun clearUnreadErrors() {
        LogBook.app.markErrorsRead()
    }

    private fun handleTunnelEvent(
        event: TunnelEventParser.Event,
        identity: ProcessIdentity,
    ): Boolean {
        if (!isCurrent(identity)) return true
        when (event) {
            is TunnelEventParser.Event.Process -> {
                nativeProcessPid = event.pid
            }
            is TunnelEventParser.Event.Stats -> {
                // B5g: a record when the count moves, not every STATS (every 500 ms while bytes move); the traffic
                // itself is on «Подключение» and in the notification
                if (activeWorkers.value != event.active) {
                    val totalMB = (event.bytesUp + event.bytesDown) / (1024.0 * 1024.0)
                    val msg = "Активных: ${event.active} · трафик %.2f МБ".format(totalMB)
                    updateProcessLog(identity, "stats", "[СЕТЬ] $msg", 25, false, LogLevel.NET)
                }
                // §1.9: wanted again with no stream left (the relay dropped them in the phone's sleep). The core makes
                // them again now; if it cannot, the recovery a zero count starts takes over, as when the count fell
                val wokeEmpty = rest.onStats(activeWorkers.value, event.active, event.dormant)
                // the demand first: the line counts the new count against the state it came in
                dynamicBusy.value = event.busy
                dynamicHeld.value = event.held
                serverWaiting.value = event.waiting
                activeWorkers.value = event.active
                readyAhead.value = 0
                dormant.value = rest.connected
                if (wokeEmpty) scheduleWorkerZeroRecovery(identity, afterWake = true)
                if (workerRecoveryPolicy.observe(event.active)) {
                    workerRecoveryJob?.cancel()
                    workerRecoveryJob = null
                }
                if (event.active > 0) {
                    wrapAuthTimeoutCount = 0
                    val currentConfig = config.value
                    if (!vpnReady.value && currentConfig != null && currentConfig.startsWith("TUNCONF:") &&
                        SystemClock.elapsedRealtime() - lastVpnStartAttemptMs >= VPN_START_RETRY_MS
                    ) {
                        ensureVpnStarted(currentConfig, identity, reason = "stats_no_vpn")
                    }
                }
                markConnectedIfReady()
                traffic.value = trafficTracker.onStats(
                    identity.generation,
                    event.bytesUp,
                    event.bytesDown,
                    SystemClock.elapsedRealtime(),
                )
            }
            is TunnelEventParser.Event.ActiveZero -> {
                if (activeWorkers.value != 0) updateProcessLog(identity, "stats", "[СЕТЬ] Активных: 0", 25, false, LogLevel.NET)
                activeWorkers.value = 0
                readyAhead.value = 0
                // a tunnel at rest has lost its streams to the phone's sleep, not to a fault: nothing is restarted (§1.9)
                if (rest.recovers) scheduleWorkerZeroRecovery(identity)
            }
            is TunnelEventParser.Event.CallUnavailable -> handleUnavailableVkCall(event, identity)
            is TunnelEventParser.Event.NetworkSuspect -> verifyVkReachability(identity)
            is TunnelEventParser.Event.Ready -> {
                identity.startupProgress.streamReady()
                if (isCurrent(identity)) {
                    startProgress.value = identity.startupProgress.stage()
                    if (event.worker != 0) readyAhead.update { it + 1 }
                }
                armServerSilence(identity)
                if (event.worker <= 1) onFirstStreamUp(identity, identity.firstStreamLife)
                if (event.worker == 0 || identity.readyWorkers.add(event.worker)) {
                    updateProcessLog(identity, "ready", "[ВОРКЕР] Поток готов ✓", 20, false, LogLevel.OK)
                }
            }
            is TunnelEventParser.Event.Down -> if (event.worker <= 1) identity.firstStreamLife.incrementAndGet()
            is TunnelEventParser.Event.Dtls -> {
                if (isCurrent(identity)) {
                    for (record in identity.handshakeRetries.records(event.worker, event.message.trim())) {
                        updateProcessLog(identity, record.key, record.message, 30, record.isError, record.level)
                    }
                }
            }
            is TunnelEventParser.Event.Config -> {
                val configStr = event.config.trim()
                if (configStr.isNotEmpty()) {
                    config.value = configStr
                    if (configStr.startsWith("TUNCONF:")) {
                        tunconfThisProcess.value = true
                        serverSilent.value = false
                        markConnectedIfReady()
                    }
                    activeScope.launch(Dispatchers.Main) {
                        if (!isCurrent(identity)) return@launch
                        if (configStr.startsWith("TUNCONF:")) {
                            ensureVpnStarted(configStr, identity, reason = "tunconf")
                        } else {
                            updateProcessLog(identity, "vpn_config_err", "Получен неизвестный формат конфига", 99, true)
                        }
                    }
                }
            }
            is TunnelEventParser.Event.Bind -> {
                val params = currentParams
                when (event.state) {
                    BindState.BOUND -> {
                        // kept for this server and password, and for the run's own restarts (a network swap, a crash)
                        if (params != null && !params.serverBinds) {
                            currentParams = params.copy(serverBinds = true)
                            activeContext()?.let { ctx ->
                                activeScope.launch {
                                    runCatching { SettingsStore(ctx).saveServerBinds(params.peer, params.connectionPassword) }
                                }
                            }
                        }
                        updateProcessLog(identity, "bind", "[DTLS] Ключи привязаны к паролю подключения ✓", 30, false, LogLevel.OK)
                    }
                    BindState.UNBOUND -> updateProcessLog(
                        identity, "bind", "[DTLS] Старый сервер: ключи не привязаны к паролю подключения", 30, false, LogLevel.NET,
                    )
                    else -> updateProcessLog(
                        identity, "bind",
                        // a server is silent to a password it does not hold: the likeliest cause first (the review's F1)
                        "[DTLS] Сервер не ответил на пароль подключения, хотя раньше отвечал. Чаще всего пароль удалён " +
                            "или истёк на сервере; если сервер вернули на старую версию — импортируйте ссылку заново; " +
                            "иначе возможен перехват.",
                        30, true, LogLevel.ERR,
                    )
                }
            }
            is TunnelEventParser.Event.ServerLogins -> {
                // «С сервера» (D5b): kept for the next start of this server and password; never in «Логи»
                val params = currentParams
                if (params != null && keepsServerLogins(params)) {
                    // the run's own restarts (a network swap, a crash restart) start from these, not from the ones the
                    // run started with (the review's F1): a swap onto a whitelist network then needs nothing but VK's relays
                    currentParams = params.copy(serverLogins = event.json)
                    activeContext()?.let { ctx ->
                        activeScope.launch {
                            runCatching { SettingsStore(ctx).saveServerLogins(params.peer, params.connectionPassword, event.json) }
                        }
                    }
                    updateProcessLog(identity, "server_logins", "[OK] Логины с сервера получены · групп ${event.groups}", 40, false, LogLevel.OK)
                }
            }
            is TunnelEventParser.Event.Hashes -> {
                val link = sourceLink
                setSaid = Said(identity, identity.firstStreamLife.get())
                noteClientSet(event.set)
                noteDnsWord(event.noDns)
                // an owner's run gets its own hashes back (the main password's set): neither masked nor stored (review F3)
                if (link != null && event.hashes.isNotEmpty()) {
                    // masked in every later line, like the link's; stored for the next connect, a recovery restart included
                    ownerHashes = (ownerHashes + event.hashes).distinct()
                    // the push is the server's whole current set (card p3-teams-links, A2): «Логи» number by it from here
                    ownerSet = event.hashes
                    val profile = sourceProfile
                    activeContext()?.let { ctx ->
                        activeScope.launch {
                            if (SettingsStore(ctx).saveReceivedHashes(profile, event.hashes, link, event.prov)) {
                                updateProcessLog(
                                    identity,
                                    "server_hashes",
                                    ownerHashesLine(event.hashes.size, currentParams),
                                    40,
                                    false,
                                    LogLevel.OK,
                                )
                            }
                        }
                    }
                }
            }
            is TunnelEventParser.Event.Notices -> {
                // S9 (card p3-b8-notices): the server's whole set for the run's profile replaces what it held; what is new
                // to the phone is told by a notification while the app is not in front («Главная» shows it otherwise)
                val profile = sourceProfile
                val set = NoticeStore.parseSet(event.json, System.currentTimeMillis())
                if (profile >= 0 && set != null) {
                    activeContext()?.let { ctx ->
                        activeScope.launch {
                            val store = SettingsStore(ctx)
                            val fresh = runCatching { store.saveServerNotices(profile, set, System.currentTimeMillis()) }.getOrDefault(emptyList())
                            if (fresh.isNotEmpty()) {
                                updateProcessLog(identity, "server_notices", "[OK] Сообщения сервера: новых ${fresh.size}", 40, false, LogLevel.OK)
                                if (!MainActivity.isForeground) {
                                    val newest = store.serverMessages.first().firstOrNull { shown -> fresh.any { NoticeStore.sameMessage(it, shown.message) } }
                                    if (newest != null) ServerMessageNotice.post(ctx, newest)
                                }
                            }
                        }
                    }
                }
            }
            is TunnelEventParser.Event.Unread -> {
                updateProcessLog(identity, "server_unread_${event.kind}", unreadLine(event), 40, true)
                val life = identity.firstStreamLife.get()
                when (event.kind) {
                    "ROUTING" -> onRoutingUnread(identity, life)
                    // the settings held stay: the wait of the first stream takes them back from a silent server only
                    "HASHES" -> setSaid = Said(identity, life)
                }
            }
            is TunnelEventParser.Event.Routing -> {
                val routingJsonStr = event.routing.trim()
                if (routingJsonStr.isNotEmpty()) {
                    val life = identity.firstStreamLife.get()
                    activeScope.launch(Dispatchers.Main) {
                        if (!isCurrent(identity)) return@launch
                        val rule = parseServerRoutingRuleJson(routingJsonStr)
                        if (rule == null) {
                            handleCriticalError("Сервер передал некорректное правило маршрутизации", identity)
                            return@launch
                        }
                        val (clientIp, dns) = tunconfAddresses()
                        onRoutingPush(identity, life, routingJsonStr, rule, clientIp, dns)
                    }
                }
            }
            is TunnelEventParser.Event.Workers -> {
                handleServerAssignedWorkers(event.workers, identity)
            }
            is TunnelEventParser.Event.Identity -> noteVkIdentity(event, identity)
            is TunnelEventParser.Event.Dial -> TunnelDial.answered(event)
            is TunnelEventParser.Event.Proxy -> currentParams?.proxy?.takeIf { isCurrent(identity) }?.let { proxy ->
                when {
                    event.client -> {
                        proxyClient.value = true
                        if (proxyNews.value?.access == proxy) proxyNews.value = null
                    }
                    event.error == null -> onProxyListening()
                    else -> handleCriticalError(StopCause.proxyPort(event.error, proxy.port), identity)
                }
            }
            is TunnelEventParser.Event.Provider -> {
                identity.providerSwitched = true
                if (processIdentity === identity) {
                    startSwitched = true
                    publishStartOnDion()
                }
                updateProcessLog(identity, "provider_${event.provider}", providerLine(event), 30, false, LogLevel.LOG)
            }
            is TunnelEventParser.Event.Error -> {
                val params = currentParams
                // card p3-dion-account (the review's F4): VK closed its guests in the middle of an own call that holds the
                // phone's room as the reserve, with no VK account to go on with — the run moves to Dion (K5), no stop
                if (event.fatal && ownCallMovesToDion(params, event.code)) {
                    moveToDion(identity, "[VK] VK закрыл вход гостям — переподключение через Dion")
                    return true
                }
                val fatal = if (event.fatal) {
                    // card p3-teams-links (the review's F1): whether the run has a VK link its account could join
                    val accountLinks = params == null || coreAuthMode(params) != CsqttConstants.VkAuth.MODE_ACCOUNT ||
                        coreHashes(params).any(CallLinks::isVk)
                    RunKeeps.onFatal(
                        event.code, event.message, VkIdentity.of(params?.vkIdentity), accountLinks,
                        identity.providerSwitched || params?.providerMoved == true,
                        params?.beforeFallback?.takeUnless { fallbackWorked },
                    )
                } else {
                    null
                }
                when (fatal) {
                    is CoreFatal.Hold -> holdAccountRefusal(fatal.refusal, event.message, identity)
                    is CoreFatal.ServerCalls -> holdServerCalls(fatal, identity)
                    is CoreFatal.Wait -> {
                        identity.callsWait = fatal.wait
                        endHeldCore(identity)
                    }
                    is CoreFatal.Stop -> {
                        fatal.said?.let { updateProcessLog(identity, "event_error_${event.code}", it, 99, true) }
                        handleCriticalError(fatal.cause, identity)
                    }
                    // «Авто»'s restart onto the account (card p3-teams-links) is a switch line, not an error (the review's F6)
                    null -> updateProcessLog(identity, "event_error_${event.code}", event.message, 99, event.code != RunKeeps.TEAMS_RESTART_EVENT)
                }
            }
            is TunnelEventParser.Event.CaptchaRequest -> {
                activeScope.launch {
                    if (isCurrent(identity)) {
                        handleCaptchaSolve(event.mode, event.redirectUri, event.sessionToken, identity)
                    }
                }
            }
            is TunnelEventParser.Event.Progress -> {
                if (event.kind == "credentials") {
                    onLoginCame(identity)
                    identity.startupProgress.credentialReceived()
                    if (isCurrent(identity)) startProgress.value = identity.startupProgress.stage()
                    // VK gave credentials: a captcha need with no ask live is over (B5h2)
                    ManlCaptchaWebViewManager.onRunProgress()
                }
            }
            is TunnelEventParser.Event.TunLost -> {
                if (isCurrent(identity)) {
                    val now = SystemClock.elapsedRealtime()
                    val escalate = now - lastTunLossMs < TUN_LOSS_REBUILD_WINDOW_MS
                    lastTunLossMs = now
                    updateProcessLog(
                        identity,
                        if (escalate) "tun_lost_rebuild" else "tun_lost_reuse",
                        if (escalate) {
                            "[TUN] Запрос переподключения FD (пересборка интерфейса)"
                        } else {
                            "[TUN] Повторная выдача действующего TUN FD без пересборки"
                        },
                        20,
                        false,
                        LogLevel.OK,
                    )
                    config.value?.let { conf ->
                        ensureVpnStarted(
                            conf,
                            identity,
                            forceRebuild = escalate,
                            reason = if (escalate) "tun_lost_rebuild" else "tun_lost_reuse",
                        )
                    }
                }
            }
            else -> return false
        }
        return true
    }

    private fun handleServerAssignedWorkers(assignedWorkers: Int, identity: ProcessIdentity) {
        if (!isCurrent(identity)) return
        serverAssignedWorkers.value = if (assignedWorkers in TunnelEventParser.MIN_SERVER_WORKERS..CsqttConstants.Tunnel.MAX_WORKERS) assignedWorkers else null
    }

    private fun verifyVkReachability(identity: ProcessIdentity) {
        if (!isCurrent(identity) || !running.value) return
        val context = activeContext() ?: return
        runCatching {
            context.applicationContext.startService(
                Intent(context.applicationContext, TunnelService::class.java).apply {
                    action = CsqttConstants.General.ACTION_VERIFY_VK_REACHABILITY
                },
            )
        }
    }

    private fun recoverUnavailableVkCall(hash: String) {
        if (!running.value || !callRecoveryPending.compareAndSet(false, true)) return
        val context = activeContext() ?: run {
            callRecoveryPending.set(false)
            return
        }
        runCatching {
            context.applicationContext.startService(
                Intent(context.applicationContext, TunnelService::class.java).apply {
                    action = CsqttConstants.General.ACTION_RECOVER_VK_CALL
                    putExtra(CsqttConstants.General.EXTRA_UNAVAILABLE_VK_HASH, hash)
                },
            )
        }.onFailure {
            callRecoveryPending.set(false)
        }
    }

    private fun handleUnavailableVkCall(
        event: TunnelEventParser.Event.CallUnavailable,
        identity: ProcessIdentity,
    ) {
        val params = currentParams ?: return
        val displayHash = displayVkHash(event.hash)
        val reason = if (event.code == TunnelEventParser.CALL_NOT_FOUND_CODE) "звонок не найден" else "код ${event.code}"
        if (shouldReplaceUnavailableVkHash(params.vkHashMode)) {
            synchronized(identity.unavailableHashes) { identity.unavailableHashes.add(event.hash) }
            // card p3-dion-account (§20.4, P2): the phone's own room — never named (it lets anyone make guests on the
            // account); made again once a run, then VK alone
            if (CallLinks.isDion(event.hash)) {
                updateLog(
                    key = "dion_own_room_dead",
                    message = if (params.roomRemade) {
                        "[DION] Своя комната Dion снова не работает · ${event.code} — дальше через VK"
                    } else {
                        "[DION] Своя комната Dion не работает · ${event.code} — создаём новую"
                    },
                    priority = 36,
                    level = LogLevel.OK,
                )
                recoverUnavailableVkCall(event.hash)
                return
            }
            updateLog(
                key = "vk_hash_auto_replace_$displayHash",
                message = "[VK] Ссылка \"$displayHash\" устарела · ошибка ${event.code} — $reason · создаём новую ✓",
                priority = 36,
                level = LogLevel.OK,
            )
            recoverUnavailableVkCall(event.hash)
            return
        }

        val isNewUnavailableHash = synchronized(identity.unavailableHashes) {
            identity.unavailableHashes.add(event.hash)
        }
        if (!isNewUnavailableHash) return
        // card p3-teams-links: a VK Teams link of the run is dead — the core joins the next itself, and when none works it
        // stops the run with its own word (VK_TEAMS_LINKS_DEAD): no count of the app's here
        // card p3-dion: a Dion room of the run is gone — the core takes the next room, else the reserve, else its stop
        if (CallLinks.isDion(event.hash)) {
            updateProcessLog(
                identity = identity,
                key = "dion_room_dead_${event.hash.takeLast(12)}",
                message = dionDeadLine(event.hash, ownerSet, event.code),
                priority = 36,
                level = LogLevel.OK,
            )
            return
        }
        if (CallLinks.isTeams(event.hash)) {
            // the core says a link as it spells it (`link_of(code)`): compared by code (the review's F8)
            val dead = synchronized(identity.unavailableHashes) { identity.unavailableHashes.mapNotNull(CallLinks::teamsCode).toSet() }
            val nextWorks = coreHashes(params).any { CallLinks.teamsCode(it)?.let { code -> code !in dead } == true }
            updateProcessLog(
                identity = identity,
                key = "vk_teams_dead_${event.hash.takeLast(12)}",
                message = teamsDeadLine(event.hash, ownerSet, event.code, reason, nextWorks),
                priority = 36,
                level = LogLevel.OK,
            )
            return
        }
        updateProcessLog(
            identity = identity,
            key = "vk_hash_manual_invalid_$displayHash",
            message = "[VK] Ссылка \"$displayHash\" устарела · ошибка ${event.code} — $reason · инвалидируем и используем рабочие ссылки ✓",
            priority = 36,
            level = LogLevel.OK,
        )
        activeScope.launch {
            // the VK links of the run: its VK Teams links end it by the core's word, not by this count (card p3-teams-links)
            val remaining = params.vkHashes
                .split(Regex("[,\\s\\n]+"))
                .map(String::trim)
                .filter(String::isNotEmpty)
                .filter(CallLinks::isVk)
                .distinct()
                .count { hash ->
                    synchronized(identity.unavailableHashes) {
                        hash !in identity.unavailableHashes
                    }
                }
            if (remaining == 0 && isCurrent(identity)) {
                when (dionAfterVk(params)) {
                    // card p3-dion (the review's F4): VK's account path has nothing left — the run goes on with Dion's room
                    DionAfterVk.Move -> moveToDion(identity, "[VK] Все ссылки VK не работают — переподключение через Dion")
                    // VK was the reserve of a Dion that refused: both give nothing
                    DionAfterVk.Both -> {
                        recordRunFailure(StopCause.PROVIDERS_BOTH)
                        stop()
                    }
                    DionAfterVk.None -> {
                        recordRunFailure(StopCause.ALL_HASHES_DEAD)
                        stop()
                    }
                }
            }
        }
    }

    internal fun completeVkCallRecovery() {
        callRecoveryPending.set(false)
    }

    private fun ensureVpnStarted(
        configStr: String,
        identity: ProcessIdentity,
        forceRebuild: Boolean = false,
        reason: String = "ensure",
    ) {
        ensureVpnStartedMeasured(configStr, identity, forceRebuild, reason)
    }

    private fun ensureVpnStartedMeasured(
        configStr: String,
        identity: ProcessIdentity,
        forceRebuild: Boolean,
        reason: String,
    ) {
        if (!configStr.startsWith("TUNCONF:")) return
        val parts = configStr.removePrefix("TUNCONF:").split(":", limit = 5)
        val clientIp = parts.getOrNull(0)?.trim()?.takeIf { it.isNotEmpty() } ?: return
        val dns = parts.getOrNull(1)?.trim()?.takeIf { it.isNotEmpty() } ?: return

        val b64Routing = parts.getOrNull(4)?.trim()?.takeIf { it.isNotEmpty() && !it.startsWith("pad=") && !it.startsWith("workers=") }
        var newServerRule: ServerRoutingRule? = null
        var routingJson: String? = null
        if (b64Routing != null) {
            val routingJsonStr = try {
                val decoded = android.util.Base64.decode(b64Routing, android.util.Base64.DEFAULT)
                if (decoded.size >= 2 && decoded[0] == 0x1f.toByte() && decoded[1] == 0x8b.toByte()) {
                    java.util.zip.GZIPInputStream(decoded.inputStream()).bufferedReader(Charsets.UTF_8).use { it.readText() }
                } else {
                    String(decoded, Charsets.UTF_8)
                }
            } catch (_: Exception) {
                null
            }
            newServerRule = routingJsonStr?.let(::parseServerRoutingRuleJson)
            if (newServerRule == null) {
                handleCriticalError("Сервер передал некорректное правило маршрутизации", identity)
                return
            }
            routingJson = routingJsonStr
        }
        // every new core process sends TUNCONF: a network swap, crash or VK-recovery restart starts the core with the
        // routing of the tunnel's start, so what is in force now is sent again (review B1, M-57). The rule itself comes
        // in a ROUTING message of its own (rust-server protocol.rs: worker ≤ 1, after the GETCONF answer); a line that
        // carries one is an older server's
        onConnectLine(identity, identity.firstStreamLife.get(), routingJson, newServerRule, clientIp, dns)

        activeContext()?.let { ctx ->
            lastVpnStartAttemptMs = SystemClock.elapsedRealtime()
            val vpnIntent = Intent(ctx, TunVpnService::class.java).apply {
                action = "START"
                stampVpnIntent(this, identity.generation)
                putExtra("client_ip", clientIp)
                putExtra("dns", dns)
                putExtra("force_rebuild", forceRebuild || vpnRebuildPending.getAndSet(false))
                putExtra("reason", reason)
            }
            try {
                startTunVpnService(ctx, vpnIntent)
            } catch (e: Exception) {
                updateProcessLog(identity, "vpn_start_error", "Ошибка запуска VPN: ${e.readableMessage()}", 99, true)
            }
        }
    }

    private fun startTunVpnService(context: Context, intent: Intent) = ProxyMode.open(
        currentParams?.proxy,
        proxyNext,
        configured = tunconfThisProcess.value,
        tellCore = { tellProxy(context, it, intent.getStringExtra("client_ip").orEmpty(), intent.getStringExtra("dns").orEmpty()) },
        startVpn = { context.startService(intent) },
    )

    /** One line at a time, each made of the store as it is then: the last one sent is the newest. */
    private val proxyLines = Mutex()

    private fun tellProxy(context: Context, proxy: ProxyAccess, clientIp: String, dns: String) {
        val identity = processIdentity ?: return
        activeScope.launch {
            proxyLines.withLock {
                val settings = SettingsStore(context, ProfileScope.Run).vpnSettings.first()
                val resolvers = ProxyMode.resolvers(clientIp, dns, activeServerRoutingRule.value, settings)
                writeProcessCommand(identity, ProxyMode.command(proxy.port, resolvers), "proxy_command_error")
            }
        }
    }

    /** «Только прокси» begins: the phone's VPN is left to the other app, and with it «Раздать VPN», which hands guests to ours. */
    private fun leaveVpn(context: Context) {
        vpnReady.value = false
        ShareManager.off()
        if (TunVpnService.instance != null) stopVpnInterface(context, processIdentity?.generation)
    }

    private fun stopVpnInterface(context: Context, generation: Long?) {
        val stopIntent = Intent(context, TunVpnService::class.java).apply {
            action = "STOP"
            stampVpnIntent(this, generation ?: -1L)
        }
        try { context.startService(stopIntent) } catch (_: Exception) {}
    }

    private const val EXTRA_VPN_GENERATION = "vpn_generation"
    private const val EXTRA_VPN_SEQUENCE = "vpn_sequence"

    /** (process generation, sequence) for TunVpnService: see [VpnIntentGate]. */
    private fun stampVpnIntent(intent: Intent, generation: Long) {
        intent.putExtra(EXTRA_VPN_GENERATION, generation)
        intent.putExtra(EXTRA_VPN_SEQUENCE, vpnIntentGate.stamp())
    }

    /** Whether TunVpnService applies [intent]: Android's own (no stamp) always, ours only while still current. */
    internal fun acceptsVpnIntent(intent: Intent): Boolean {
        if (!intent.hasExtra(EXTRA_VPN_SEQUENCE)) return true
        return vpnIntentGate.accept(
            isStop = intent.action == "STOP",
            generation = intent.getLongExtra(EXTRA_VPN_GENERATION, -1L),
            sequence = intent.getLongExtra(EXTRA_VPN_SEQUENCE, 0L),
            currentGeneration = processIdentity?.generation,
            runWanted = lifecycleState.isDesiredRunning(),
        )
    }

    /** A stream is ready; with no TUNCONF [SERVER_SILENT_MS] later, the server took the session and hangs (M-2). */
    private fun armServerSilence(identity: ProcessIdentity) {
        if (identity.silenceArmed) return
        identity.silenceArmed = true
        activeScope.launch {
            delay(SERVER_SILENT_MS)
            if (isCurrent(identity) && !tunconfThisProcess.value) {
                serverSilent.value = true
                updateProcessLog(
                    identity,
                    "server_silent",
                    "[СЕРВЕР] Поток готов, но сервер не отвечает на запрос конфигурации",
                    98,
                    true,
                )
            }
        }
    }

    private fun scheduleWorkerZeroRecovery(identity: ProcessIdentity, afterWake: Boolean = false) {
        // card p3-server-gone: a core that waits for its server brings its streams back itself
        if (serverWaiting.value) return
        // the run's own count: what was asked for, or the server's limit below it; under «Динамически» what the run holds
        // now — the quiet 3, or the most streams up in this loading (card p3-dynamic-streams, review F4)
        val dynamic = dynamicBusy.value != null
        val runs = if (dynamic) runningWorkers.value else minOf(targetWorkers.value, serverAssignedWorkers.value ?: Int.MAX_VALUE)
        val target = workerRecoveryPolicy.armAtZero(runs, atMostRuns = dynamic) ?: return
        if (workerRecoveryJob?.isActive == true) return
        workerRecoveryJob = activeScope.launch {
            try {
                delay(WorkerRecoveryPolicy.confirmationMs(afterWake))
                // card p3-server-gone: the core's ACTIVE_ZERO comes as the last session ends, up to a STATS before the one
                // that says the core waits for its server — read here, when the wait is over
                if (!isCurrent(identity) || !running.value || !rest.recovers || serverWaiting.value) return@launch
                val holds = if (dynamicBusy.value != null) runningWorkers.value else target
                if (!workerRecoveryPolicy.shouldRecover(activeWorkers.value, target, holds)) return@launch
                val context = activeContext() ?: return@launch
                requestTransportRestart(
                    context.applicationContext,
                    "workers_zero_refresh",
                    "[NET] Потоки: 0 · обновление TURN",
                )
            } finally {
                if (workerRecoveryJob === coroutineContext[Job]) {
                    workerRecoveryJob = null
                }
            }
        }
    }

    private fun requestTransportRestart(
        context: Context,
        logKey: String,
        message: String,
    ) {
        if (logKey == "workers_zero_refresh") {
            runCatching {
                context.startService(
                    Intent(context, TunnelService::class.java).apply {
                        action = CsqttConstants.General.ACTION_RESTART_WHEN_VK_REACHABLE
                    },
                )
            }.onFailure {
                updateLog(
                    "vk_recovery_service_error",
                    "Не удалось запустить проверку VK: ${it.readableMessage()}",
                    99,
                    true,
                )
            }
            return
        }
        if (!transportRestartPending.compareAndSet(false, true)) return
        val command = lifecycleCommand.incrementAndGet()
        val appContext = context.applicationContext
        activeScope.launch {
            try {
                val params = currentParams ?: return@launch
                if (!running.value) return@launch
                val newParams = runCatching { params.withNewSession(appContext) }
                    .getOrElse {
                        if (logKey == "network_swap") {
                            pausedForNoNetwork.restore()
                            syncNetworkPaused()
                        }
                        if (it is kotlin.coroutines.cancellation.CancellationException) throw it
                        updateLog(
                            "${logKey}_epoch_error",
                            "Ошибка обновления эпохи: ${it.readableMessage()}",
                            99,
                            true,
                        )
                        return@launch
                    }
                startStopMutex.withLock {
                    if (
                        lifecycleCommand.get() != command ||
                        !running.value ||
                        currentParams != params
                    ) {
                        return@withLock
                    }
                    val epoch = lifecycleState.requestRestart() ?: return@withLock
                    restartJob?.cancel()
                    restartJob = null
                    vpnReady.value = false
                    updateLog(logKey, message, 2, false)
                    terminateProcessLocked(processIdentity)
                    currentParams = newParams
                    startProcessLocked(appContext, newParams, epoch)
                }
            } finally {
                transportRestartPending.set(false)
            }
        }
    }

    private fun resetWorkerRecoveryState() {
        workerRecoveryJob?.cancel()
        workerRecoveryJob = null
        workerRecoveryPolicy.reset()
    }

    private var observersInitialized = false

    fun initObservers(context: Context) {
        if (observersInitialized) return
        observersInitialized = true
        val appContext = context.applicationContext
        observersContext = appContext
        // P3 B1: the profile a run works on is the one last connected («по последнему подключению»). Written once for a
        // run on a profile, not at every reconnect or restart of the core: a tunnel on a poor network must not write the
        // store each time
        scope.launch {
            var written = -1
            connectionState.collect { state ->
                val profile = sourceProfile
                if (!state.powerIsOn) {
                    written = -1
                } else if (state is ConnectionState.Connected && profile >= 0 && profile != written) {
                    written = profile
                    runCatching { SettingsStore(appContext).markProfileConnected(profile, System.currentTimeMillis()) }
                }
            }
        }
        // B5b: the run profile's «Правила сервера | Свои правила», whoever writes it — the tab, an import, a copy, «Вернуть»,
        // a restore — reaches the run here alone; with no run it is only noted, for the next connect line
        scope.launch {
            SettingsStore(appContext, ProfileScope.Run).routingOwn.collect { own -> withContext(Dispatchers.Main) { chooseOwnRules(own) } }
        }
        scope.launch {
            SettingsStore(appContext, ProfileScope.Run).forcedAdditions.collect { added -> withContext(Dispatchers.Main) { useForcedAdditions(added) } }
        }
        scope.launch {
            SettingsStore(appContext).proxyMode.collect { on ->
                proxyStored = on
                publishFront()
            }
        }
        scope.launch {
            combine(connectionState, proxyShown, waitSaid) { state, proxy, reason -> Triple(state.label, proxy, ProxyWait.of(state, reason)) }.distinctUntilChanged().collect {
                try {
                    VpnWidgetProvider.updateAllWidgets(appContext)
                    android.service.quicksettings.TileService.requestListeningState(
                        appContext,
                        android.content.ComponentName(appContext, QuickToggleTileService::class.java)
                    )
                } catch (e: Exception) {
                }
            }
        }
    }

    private val deploySessionCounter = AtomicLong()
    private val deployLineCounter = AtomicLong()
    @Volatile
    private var deploySessionId = 0L

    fun beginDeployLog(message: String) {
        LogBook.app.beginDeploy()
        deploySessionId = deploySessionCounter.incrementAndGet()
        deployLineCounter.set(0L)
        addDeployInfoLog(message)
    }

    fun addDeployInfoLog(message: String) = addDeployLog(message, LogLevel.LOG)

    fun addDeploySuccessLog(message: String) {
        addDeployLog(message, LogLevel.OK)
    }

    fun addDeployWarningLog(message: String) {
        addDeployLog("Предупреждение: $message", LogLevel.LOG)
    }

    fun addDeployErrorLog(message: String) {
        addDeployLog(message, LogLevel.ERR)
    }

    private fun addDeployLog(message: String, level: LogLevel) {
        val clean = message.trim().take(500)
        if (clean.isEmpty()) return
        if (deploySessionId == 0L) {
            deploySessionId = deploySessionCounter.incrementAndGet()
            deployLineCounter.set(0L)
        }
        val sequence = deployLineCounter.incrementAndGet().toString().padStart(5, '0')
        updateLog(
            key = "deploy_${deploySessionId}_$sequence",
            message = "[ДЕПЛОЙ] $clean",
            priority = 7,
            isError = level == LogLevel.ERR,
            level = level,
        )
    }

    internal fun updateLog(
        key: String,
        message: String,
        priority: Int,
        isError: Boolean = false,
        level: LogLevel? = null,
    ) {
        updateLogForProcess(null, key, message, priority, isError, level)
    }

    private fun updateProcessLog(
        identity: ProcessIdentity,
        key: String,
        message: String,
        priority: Int,
        isError: Boolean = false,
        level: LogLevel? = null,
    ) {
        updateLogForProcess(identity, key, message, priority, isError, level)
    }

    private fun updateLogForProcess(
        identity: ProcessIdentity?,
        key: String,
        message: String,
        priority: Int,
        isError: Boolean,
        level: LogLevel?,
    ) {
        // M-88: a line of a process that is no longer the run's is dropped, as before
        if (identity != null && !isCurrent(identity)) return
        val cleanMessage = LogRedaction.redact(maskOwnerHashes(withoutLogStickers(message), ownerHashes))
        LogBook.app.append(key, cleanMessage, priority, isError, level)
        // B5g: an error is kept across a kill of the process too, at most once a minute
        if (isError) LogTail.errorRecorded()
    }

    private fun isCurrent(identity: ProcessIdentity): Boolean =
        processIdentity === identity &&
            process === identity.process &&
            processGeneration == identity.generation &&
            lifecycleState.accepts(identity.ticket)

    /** [read]: what this start read of its profile, for a new run; a restart of the same run ([isSwitching]) keeps its own. */
    internal fun start(context: Context, params: TunnelParams, isSwitching: Boolean = false, read: RunRead? = null) {
        val command = lifecycleCommand.incrementAndGet()
        leaveWifiAutoPause()
        stopping.value = false
        
        if (!isSwitching) {
            pausedForNoNetwork.reset()
            syncNetworkPaused()
        }
        
        activeScope.launch {
            startStopMutex.withLock {
                if (lifecycleCommand.get() != command) return@withLock
                if (!isSwitching && lifecycleState.isDesiredRunning()) {
                    starting.value = false
                    return@withLock
                }
                val appContext = context.applicationContext
                val epoch = if (isSwitching) {
                    lifecycleState.requestRestart() ?: return@withLock
                } else {
                    // B5g: the log is not cleared at a start; beginStartRequest opened this connection's heading
                    if (!running.value) activeWorkers.value = 0
                    config.value = null
                    wrapAuthTimeoutCount = 0
                    crashRestartStreak = 0
                    processStartedAtMs = 0L
                    installRun(read, params)
                    logRunStart(params)
                    strongAppContext = appContext.applicationContext
                    lastContext = WeakReference(appContext)
                    activeSettingsStore = SettingsStore(appContext, ProfileScope.Run)
                    lastTunnelDiagnostic.value = ""
                    activeScope.launch { activeSettingsStore?.clearTunnelDiagnostic() }
                    currentCaptchaSolveMethod = params.captchaSolveMethod
                    runFatal.set(FirstFatal())
                    failure.value = null
                    everConnected.value = false
                    trafficTracker.reset()
                    traffic.value = null
                    lifecycleState.requestStart()
                }
                restartJob?.cancel()
                restartJob = null
                if (isSwitching) terminateProcessLocked(processIdentity)
                if (isSwitching) currentParams = params
                loadDeviceKey(appContext)
                startProcessLocked(appContext, params, epoch)
            }
        }
    }

    /**
     * The operator (2026-11-21): a run moved onto another profile in place, the VPN staying up while the core is
     * replaced. Unlike a recovery's restart (the same run on new hashes) it is a new connection: the old run's captcha is
     * cancelled, its core ends the VK calls it made itself («Свой звонок»), [identity] becomes the run's only once its process
     * starts, and every per-server state starts fresh, so the old server's address, DNS and rule are never replayed into
     * the new one (profile-switch review F4, F5, F7, H2). Decided under the lock: with no run desired any more it is a
     * plain start (review H1).
     */
    internal fun switchProfile(context: Context, params: TunnelParams, identity: RunIdentity, read: RunRead? = null) {
        val command = lifecycleCommand.incrementAndGet()
        leaveWifiAutoPause()
        stopping.value = false
        activeScope.launch {
            startStopMutex.withLock {
                if (lifecycleCommand.get() != command) {
                    // a newer command took this switch's place (the run's own restart, a stop, another switch): the
                    // reconnect that asked for it is not made by it, and the bar does not wait for it
                    reconnecting.value = false
                    proxyNext = false
                    return@withLock
                }
                val appContext = context.applicationContext
                val replacing = lifecycleState.isDesiredRunning()
                ManlCaptchaWebViewManager.cancelCaptcha()
                CaptchaWebViewManager.onTunnelStop()
                CaptchaWebViewManager.onTunnelStart(appContext)
                restartJob?.cancel()
                restartJob = null
                if (replacing) terminateProcessLocked(processIdentity, finishVkCalls = true)
                applyRunIdentity(identity)
                // a newer pick made during this switch keeps its own target (switch verify 2)
                if (switchTarget == identity.profile) switchTarget = null
                config.value = null
                wrapAuthTimeoutCount = 0
                crashRestartStreak = 0
                processStartedAtMs = 0L
                // the new connection's record takes the old one's place with its parameters: until here the screens
                // compared the store with what the old run took
                installRun(read, params)
                logRunStart(params)
                strongAppContext = appContext
                lastContext = WeakReference(appContext)
                activeSettingsStore = SettingsStore(appContext, ProfileScope.Run)
                lastTunnelDiagnostic.value = ""
                currentCaptchaSolveMethod = params.captchaSolveMethod
                runFatal.set(FirstFatal())
                failure.value = null
                everConnected.value = false
                tunconfThisProcess.value = false
                serverSilent.value = false
                serverWaiting.value = false
                targetWorkers.value = 0
                dynamicBusy.value = null
                dynamicHeld.value = null
                startProgress.value = null
                serverRoutingActive.value = false
                activeServerRoutingRule.value = null
                resetServerRule()
                serverAssignedWorkers.value = null
                lastAppliedDns = null
                vpnRebuildPending.set(false)
                trafficTracker.reset()
                traffic.value = null
                val epoch = if (replacing) lifecycleState.requestRestart() ?: return@withLock else lifecycleState.requestStart()
                loadDeviceKey(appContext)
                startProcessLocked(appContext, params, epoch)
                // `running` does not change on a switch, so nothing else ends the `starting` its restore began
                starting.value = false
            }
        }
    }

    private fun failStartLocked(key: String, message: String) {
        updateLog(key, message, 99, true)
        recordRunFailure(message.removePrefix("Ошибка: "))
        lifecycleState.requestStop()
        stopUptimeTimer()
        running.value = false
        stopping.value = false
        starting.value = false
        activeWorkers.value = 0
        // no run is left whose mode the screens would show; the service's own end comes up to a minute later
        front.value = null
        publishFront()
    }

    // B6: this install's device key, read once a process at its first start (a key that cannot be read leaves the core
    // without one, as an old app: the server's one legacy slot for the password)
    @Volatile
    private var deviceKey: String = ""

    private suspend fun loadDeviceKey(context: Context) {
        if (deviceKey.isEmpty()) deviceKey = runCatching { SettingsStore(context).deviceKey() }.getOrDefault("")
        if (vkDeviceId.isEmpty()) vkDeviceId = runCatching { SettingsStore(context).vkDeviceId() }.getOrDefault("")
    }

    // the install's VK device id (SettingsStore.vkDeviceId): every VK session of the core is opened on it, read with the
    // B6 key (a store that cannot be read leaves the core a random id for the run)
    @Volatile
    private var vkDeviceId: String = ""

    private fun startProcessLocked(context: Context, params: TunnelParams, epoch: Long) {
        if (!lifecycleState.canStart(epoch)) {
            starting.value = false
            return
        }
        val existingProcess = process
        if (existingProcess != null) {
            if (existingProcess.isAlive) {
                terminateExactProcess(existingProcess, 1_000L, false)
            }
            process = null
            processIdentity = null
            nativeProcessPid = null
        }
        if (params.proxy != null) {
            leaveVpn(context)
            if (params.proxy.password.isEmpty()) {
                failStartLocked("proxy_password_error", "Ошибка: ${StopCause.PROXY_PASSWORD}")
                return
            }
        }
        val hashList = runLinks(params)

        val jsHashMode = params.vkHashMode == CsqttConstants.VkAutoHash.MODE_AUTO_JS
        // «С сервера»: no hashes and no account — the server's logins, kept or asked for by the core
        val serverRun = params.vkHashMode == CsqttConstants.VkAutoHash.MODE_SERVER
        val effectiveAuthMode = coreAuthMode(params)
        if (hashList.isEmpty() && !jsHashMode && !serverRun) {
            failStartLocked("hash_error", "Ошибка: ссылка на звонок не указана")
            return
        }
        // the account's token, and the install's device id, go to the core in the bootstrap (card p3-vk-account-entry);
        // a guest run's has no token, and «Авто»'s none yet: its first is asked when the run moves to the account
        val accountRun = coreAccountRun(params)
        if (accountRun && params.vkAccessToken.isBlank() && !coreStartsWithoutToken(params)) {
            failStartLocked("vk_token_error", "Ошибка: нет аккаунта VK")
            return
        }

        val binaryPath = context.applicationInfo.nativeLibraryDir + "/${CsqttConstants.Tunnel.BINARY_NAME}"
        if (!File(binaryPath).exists()) {
            failStartLocked("binary_error", "Ошибка: Бинарный файл не найден")
            return
        }

        val totalWorkers = coreStreams(params, hashList)
        val cmd = coreBaseCommand(
            binaryPath, params, totalWorkers, effectiveAuthMode, ShareLink.SOCKET.takeIf { ShareManager.supported },
        ).toMutableList()
        // card p3-dns-question: whom the core asks when the server does not answer directly
        if (serverRun) NetworkDns.now(context)?.let { cmd.addAll(listOf("-network-dns", it)) }
        val isDomainRoutingActive = params.domainRoutingEnabled || params.templateDomains || params.directDomains.isNotBlank()
        if (isDomainRoutingActive) {
            cmd.add("--domain-routing")
            if (params.domainIsWhitelist) {
                cmd.add("--domain-whitelist")
            }
            // «Список RU доменов» is the flag alone: the core holds the list itself (the root domains.txt, built in). Its
            // domains are not handed over as a file of the user's own any more — that copy in the app's files was never
            // brought up to date after an update, and its 504 entries counted against the user's own 1024 (B5a)
            if (params.templateDomains && !params.domainIsWhitelist) cmd.add("--template-domains")
            if (params.directDomains.isNotBlank()) {
                val userFile = java.io.File(context.filesDir, "user.txt")
                runCatching {
                    val content = params.directDomains.split(',').filter { it.isNotBlank() }.joinToString("\n")
                    userFile.writeText(content)
                }
                if (userFile.exists() && userFile.length() > 0L) {
                    cmd.add("--domains-file")
                    cmd.add(userFile.absolutePath)
                }
            }
        }
        if (params.ipRoutingEnabled || params.directIps.isNotBlank()) {
            cmd.add("--ip-routing")
            if (params.ipIsWhitelist) {
                cmd.add("--ip-whitelist")
            }
            if (params.directIps.isNotBlank()) {
                cmd.add("--direct-ips")
                cmd.add(params.directIps)
            }
        }

        val pb = ProcessBuilder(cmd)
        pb.directory(context.filesDir)
        pb.redirectErrorStream(true)
        pb.environment()["LD_LIBRARY_PATH"] = context.applicationInfo.nativeLibraryDir
        pb.environment()[CsqttConstants.Tunnel.PROCESS_ENV_EVENTS] = "1"
        pb.environment()[CsqttConstants.Tunnel.PROCESS_ENV_OWNER_CONTROLS] = "1"
        pb.environment()["RAYON_NUM_THREADS"] = "2"
        pb.environment().putAll(coreSecretEnv(params.connectionPassword, hashList, deviceKey, params.proxy?.password.orEmpty()))
        pb.environment().putAll(coreLocaleEnv(android.os.LocaleList.getDefault().toLanguageTags()))

        val ticket = lifecycleState.reserveProcess(epoch, process == null)
        if (ticket == null) {
            starting.value = false
            return
        }
        val startedProcess = try {
            pb.start()
        } catch (e: Exception) {
            lifecycleState.releaseReservation(ticket)
            failStartLocked("critical_start_error", "Критическая ошибка запуска: ${e.readableMessage()}")
            return
        }
        if (accountRun) {
            try {
                startedProcess.outputStream.write(
                    (accountBootstrapLine(params.vkAccessToken, vkDeviceId) + "\n").toByteArray(Charsets.UTF_8),
                )
                startedProcess.outputStream.flush()
            } catch (e: Exception) {
                startedProcess.destroy()
                lifecycleState.releaseReservation(ticket)
                failStartLocked(
                    "vk_js_bootstrap_error",
                    "Ошибка передачи данных аккаунта VK: ${e.readableMessage()}",
                )
                return
            }
        }
        if (serverRun) {
            try {
                startedProcess.outputStream.write((serverLoginsBootstrapLine(params.serverLogins) + "\n").toByteArray(Charsets.UTF_8))
                startedProcess.outputStream.flush()
            } catch (e: Exception) {
                startedProcess.destroy()
                lifecycleState.releaseReservation(ticket)
                failStartLocked("server_logins_bootstrap_error", "Ошибка передачи логинов с сервера: ${e.readableMessage()}")
                return
            }
        }
        processGeneration = if (processGeneration == Long.MAX_VALUE) 1L else processGeneration + 1L
        val identity = ProcessIdentity(
            startedProcess,
            processGeneration,
            ticket,
            3_500L,
        )
        process = startedProcess
        tunconfThisProcess.value = false
        serverSilent.value = false
        serverWaiting.value = false
        endRest()
        targetWorkers.value = totalWorkers
        callRecoveryPending.set(false)
        nativeProcessPid = processIdOf(startedProcess)
        processIdentity = identity
        startProgress.value = identity.startupProgress.stage()
        startSwitched = false
        publishStartOnDion()
        running.value = true
        // a try of the wait goes on with the wait's time
        if (callsWait.value == null || processStartedAtMs == 0L) startUptimeTimer()
        wrapAuthTimeoutCount = 0
        activeWorkers.value = 0
        readyAhead.value = 0
        // what the core before said of its streams is not this one's (the review's F3): until its first STATS
        dynamicBusy.value = null
        dynamicHeld.value = null
        resetWorkerRecoveryState()
        startLogReader(identity)
        scheduleStartupDiagnostic(identity)
        if (waitsFor.value != null) {
            activeScope.launch {
                ProxyMode.startPaused(waits = { waitsFor.value != null }, gate = pausedForNoNetwork) { command ->
                    syncNetworkPaused()
                    writeProcessCommand(identity, command, "network_pause_command_error")
                }
            }
        }
        // A1: a core starts with its rest traffic off; one started while the receiver said «on» is told so at once
        if (screenWord.atStart() != null) activeScope.launch { tellScreen(identity) }
        // «Раздать VPN»: the shared network goes over before the VPN's own, or the answers to its guests would reach the
        // phone's kernel, which resets their connections
        val shared = if (params.proxy == null) ShareManager.coreStarted() else null
        config.value
            ?.trim()
            ?.takeIf { it.startsWith("TUNCONF:") }
            ?.let { retainedConfig ->
                activeScope.launch {
                    delay(250L)
                    shared?.let { kotlinx.coroutines.withTimeoutOrNull(1_000L) { it.join() } }
                    if (isCurrent(identity)) ensureVpnStarted(retainedConfig, identity, reason = "startup")
                }
            }
    }

    private fun scheduleStartupDiagnostic(identity: ProcessIdentity) {
        activeScope.launch {
            delay(STARTUP_DIAGNOSTIC_MS)
            if (!isCurrent(identity) || activeWorkers.value > 0) return@launch
            // paused because the other app's VPN is in the way: neither VK nor the server is the reason
            if (waitsFor.value != null) return@launch
            // the card says what it waits for
            if (callsWait.value != null) return@launch
            when (identity.startupProgress.stage()) {
                TunnelStartupStage.WAITING_FOR_CREDENTIALS -> updateProcessLog(
                    identity,
                    "startup_waiting_credentials",
                    "[ДИАГНОСТИКА] Rust-клиент запущен, но VK не выдал TURN-креды: проверьте сеть, токен и капчу",
                    98,
                    true,
                )
                TunnelStartupStage.WAITING_FOR_TURN_OR_PEER -> updateProcessLog(
                    identity,
                    "startup_waiting_turn",
                    "[ДИАГНОСТИКА] TURN-креды получены, но ни один allocation/handshake с сервером не завершился",
                    98,
                    true,
                )
                TunnelStartupStage.READY -> Unit
            }
        }
    }

    private fun startLogReader(identity: ProcessIdentity) {
        val targetProcess = identity.process
        readerJob = activeScope.launch {
            val reader = targetProcess.inputStream.bufferedReader()
            var lastDiagnostic: String? = null

            try {
                reader.forEachLine { line ->
                    if (!isCurrent(identity)) return@forEachLine

                    val stripped =
                        if (line.length > 19 && line[0].isDigit() && line[4] == '/') {
                            line.replace(LOG_TIMESTAMP_PREFIX, "")
                        } else {
                            line
                        }
                    var lineTrim = stripped.trim()
                    val eventPrefix = CsqttConstants.General.CSQTT_EVENT_PREFIX
                    val eventIdx = lineTrim.indexOf(eventPrefix)
                    if (eventIdx >= 0) {
                        val eventPart = lineTrim.substring(eventIdx)
                        lineTrim = lineTrim.substring(0, eventIdx).trim()
                        val event = TunnelEventParser.parse(eventPart)
                        if (event != null) {
                            handleTunnelEvent(event, identity)
                        }
                        if (lineTrim.isEmpty()) {
                            return@forEachLine
                        }
                    } else {
                        val event = TunnelEventParser.parse(lineTrim)
                        if (event != null && handleTunnelEvent(event, identity)) {
                            return@forEachLine
                        }
                    }

                    // P3 §1.9: the core's record of the phone's sleeps and of what each cost the relay path, kept as it
                    // is said: the night's reading. Never a diagnostic of a fault, whatever it quotes
                    if (lineTrim.startsWith("[СОН]")) {
                        updateProcessLog(identity, "sleep", lineTrim, 26, false, LogLevel.NET)
                        return@forEachLine
                    }

                    // the run's server, in the core's words: whether it takes call packets (card p3-rtcp-idle-like-call) and
                    // ICE checks (card p3-ice-in-channel) — said once a run, again when the server is updated or rolled back
                    val serverWord = serverWordKey(lineTrim)
                    if (serverWord != null) {
                        updateProcessLog(identity, serverWord, lineTrim, 27, false, LogLevel.NET)
                        return@forEachLine
                    }

                    // card p3-dns-question: the first login asked for, and got, through the network's DNS
                    val serverDns = serverDnsKey(lineTrim)
                    if (serverDns != null) {
                        updateProcessLog(identity, serverDns, lineTrim, 27, false, LogLevel.NET)
                        return@forEachLine
                    }

                    // item 24 of 2.6.1: a download burst the phone did not take at once — never a fault
                    val downlink = downlinkRecordKey(lineTrim)
                    if (downlink != null) {
                        updateProcessLog(identity, downlink, lineTrim, 27, false, LogLevel.NET)
                        return@forEachLine
                    }

                    // card p3-server-gone: the run's wait for its server, in the core's words (plan §2.6)
                    val serverWait = serverWaitRecord(lineTrim)
                    if (serverWait != null) {
                        val (key, fault) = serverWait
                        updateProcessLog(identity, key, lineTrim, 28, fault, if (fault) LogLevel.ERR else LogLevel.NET)
                        return@forEachLine
                    }

                    val isCritical = lineTrim.startsWith("CAPTCHA_SOLVE|") ||
                        lineTrim.contains("FATAL_") ||
                        lineTrim.contains("[ФАТАЛ]", true) ||
                        lineTrim.contains("[PANIC]", true) ||
                        lineTrim.contains("AUTH_RETRY") ||
                        lineTrim.contains("WRAP_AUTH_TIMEOUT", true) ||
                        lineTrim.contains("[WRAP]") ||
                        lineTrim.startsWith("[ВОРКЕР") ||
                        lineTrim.startsWith("[КРЕД") ||
                        lineTrim.startsWith("[СЕТЬ]") ||
                        lineTrim.startsWith("[ПОТОКИ]") ||
                        lineTrim.startsWith("[VK JS]") ||
                        lineTrim.startsWith("[VK]") ||
                        lineTrim.contains("DENIED:", true) ||
                        lineTrim.contains("Ошибка", true) ||
                        lineTrim.contains("error", true) ||
                        lineTrim.contains("FAIL", true)

                    if ((lineTrim.contains("[КЛИЕНТ] Все воркеры завершены", true) || isCritical) &&
                        identity.fatal.cause == null
                    ) {
                        lastDiagnostic = lineTrim.take(240)
                    }

                    if (TunnelLogPolicy.isInternalRecovery(lineTrim) || identity.handshakeRetries.covers(lineTrim)) {
                        return@forEachLine
                    }

                    if (lineTrim.contains("WRAP_AUTH_TIMEOUT", true)) {
                        if (activeWorkers.value > 0) {
                            wrapAuthTimeoutCount = 0
                            updateProcessLog(
                                identity,
                                "wrap_timeout_recovered",
                                "[WRAP] Один поток не прошёл handshake, активных=${activeWorkers.value}; повторяем",
                                50,
                                true
                            )
                        } else {
                            wrapAuthTimeoutCount++
                            updateProcessLog(
                                identity,
                                "wrap_timeout_wait",
                                "[WRAP] Handshake не подтвердился, проверяем пароль/сеть ($wrapAuthTimeoutCount)",
                                50,
                                true
                            )
                        }
                        return@forEachLine
                    }

                    if (lineTrim.contains("FATAL_AUTH") || lineTrim.contains("AUTH_RETRY") || lineTrim.contains("FATAL_PROTOCOL")) {
                        handleCriticalError(StopCause.refused(lineTrim) ?: "Ошибка авторизации", identity)
                        return@forEachLine
                    }

                    if (lineTrim == VK_TOKEN_NEEDED) {
                        activeScope.launch { if (isCurrent(identity)) answerTokenNeeded(identity) }
                        return@forEachLine
                    }

                    if (lineTrim.startsWith("CAPTCHA_SOLVE|")) {
                        val payload = lineTrim.substringAfter("CAPTCHA_SOLVE|")
                        val parts = payload.split("|", limit = 3)
                        when (parts.size) {
                            3 -> {
                                val requestMode = parts[0]
                                val redirectUri = parts[1]
                                val sessionToken = parts[2]
                                activeScope.launch {
                                    if (isCurrent(identity)) {
                                        handleCaptchaSolve(requestMode, redirectUri, sessionToken, identity)
                                    }
                                }
                            }
                            2 -> {
                                val redirectUri = parts[0]
                                val sessionToken = parts[1]
                                activeScope.launch {
                                    if (isCurrent(identity)) {
                                        handleCaptchaSolve("selected", redirectUri, sessionToken, identity)
                                    }
                                }
                            }
                            else -> {
                                writeCaptchaResult("error:invalid CAPTCHA_SOLVE format", identity)
                            }
                        }
                        return@forEachLine
                    }

                    // card p3-small-262: the last lines of a try the network let into no calls — its one line is the wait's own
                    if (identity.callsWait != null) return@forEachLine

                    // ...nor is the same trouble a new error at each try after the first
                    val isError = callsWait.value == null && (lineTrim.contains("Ошибка", true) || lineTrim.contains("error", true) || lineTrim.contains("FAIL", true) || lineTrim.contains("timeout", true) || lineTrim.contains("refused", true) || lineTrim.contains("FATAL_", true))

                    when {
                        lineTrim.contains("[КАПЧА] AUTO:") -> {
                            var text = lineTrim.substringAfter("[КАПЧА] AUTO:").trim()
                            text = text.replace(CAPTCHA_DETAILS, " ").trim()

                            val isErr = text.contains("ошибка", true) ||
                                text.contains("timeout", true) ||
                                text.contains("не решил", true)
                            val stableKey = when {
                                text.contains("старт") -> "captcha_auto_1"
                                (text.contains("Go v2") || text.contains("Rust v2")) && text.contains("2 попыт") -> "captcha_auto_2"
                                text.contains("WBV Auto попытка") -> "captcha_auto_3"
                                text.contains("финальная") -> "captcha_auto_4"
                                text.contains("ручной WebView") -> "captcha_auto_5"
                                text.contains("решил") || text.contains("решила") -> "captcha_auto_done"
                                else -> "captcha_auto_${text.take(18).hashCode()}"
                            }
                            updateProcessLog(identity, stableKey, "[КАПЧА AUTO] $text", 60, isErr)
                        }

                        lineTrim.contains("[КАПЧА] RJS:") -> {
                            var text = lineTrim.substringAfter("[КАПЧА] RJS:").trim()
                            text = text.replace(CAPTCHA_DETAILS, " ").trim()

                            val stableKey = when {
                                text.contains("Загрузка") || text.contains("fetch") -> "captcha_rjs_1"
                                text.contains("PoW") -> "captcha_rjs_2"
                                text.contains("осматривает") || text.contains("человек") -> "captcha_rjs_3"
                                text.contains("captchaNotRobot") || text.contains("Отправка") -> "captcha_rjs_4"
                                text.contains("endSession") -> "captcha_rjs_5"
                                text.contains("решена") -> "captcha_rjs_6"
                                else -> "captcha_rjs_${text.take(15).hashCode()}"
                            }
                            updateProcessLog(identity, stableKey, "[КАПЧА RJS] $text", 60, false)
                        }

                        lineTrim.contains("[КАПЧА] WBV:") -> {
                            var text = lineTrim.substringAfter("[КАПЧА] WBV:").trim()
                            text = text.replace(CAPTCHA_DETAILS, " ").trim()

                            val isErr = text.contains("Ошибка")
                            val stableKey = when {
                                text.contains("Запрос") -> "captcha_wv_step_2"
                                text.contains("Токен") -> "captcha_wv_step_5"
                                isErr -> "captcha_wv_err"
                                else -> "captcha_wv_go_other"
                            }
                            updateProcessLog(identity, stableKey, "[КАПЧА WBV] $text", 60, isErr)
                        }

                        lineTrim.contains("Решаю VK Smart Captcha") ->
                            updateProcessLog(identity, "captcha_start", "[КАПЧА] Решение капчи...", 60, false)
                        lineTrim.contains("Smart Captcha решена") ->
                            updateProcessLog(identity, "captcha_done", "[КАПЧА] Капча решена ✓", 60, false)
                        lineTrim.contains("капча не решена") || lineTrim.contains("ошибка решения капчи") ->
                            updateProcessLog(identity, "captcha_failed", "[КАПЧА] Ошибка решения капчи", 99, true, LogLevel.ERR)
                        lineTrim == "[VK JS] Звонок создан" || lineTrim.contains("Звонок VK создан") || lineTrim.contains("Звонок создан") -> {
                            updateProcessLog(identity, "vk_js_call_progress", "[VK JS] Звонок VK создан ✓", 16, false, LogLevel.OK)
                        }
                        lineTrim.startsWith("[VK JS] Создатель вышел из звонков") ->
                            updateProcessLog(identity, "vk_js_creator_left", "[VK JS] Владелец вышел из звонка ✓", 19, false, LogLevel.OK)
                        lineTrim.startsWith("[VK JS] Звонки завершены") ->
                            updateProcessLog(identity, "vk_js_call_finished", "[VK JS] Звонок завершён ✓", 19, false, LogLevel.OK)
                        lineTrim.startsWith("[VK JS] Создатель удерживает звонок") ->
                            updateProcessLog(identity, "vk_js_creator_held", "[VK JS] Владелец удерживает звонок до отключения", 18, false, LogLevel.OK)

                        lineTrim.startsWith("[VK JS] Креды аккаунта") && lineTrim.contains("недоступны") -> {
                            updateProcessLog(identity, "vk_js_account_credentials_progress", "[VK JS] Креды аккаунта недоступны", 17, true, LogLevel.ERR)
                        }
                        lineTrim.startsWith("[VK JS] Креды аккаунта") -> {
                            updateProcessLog(identity, "vk_js_account_credentials_progress", "[VK JS] Креды аккаунта готовы ✓", 17, false, LogLevel.OK)
                        }
                        // the account's web token lives 15 minutes: the core asks for a fresh one, and says when it has it
                        lineTrim.startsWith(CORE_TOKEN_STALE) || lineTrim.startsWith(CORE_TOKEN_FRESH) -> {
                            updateProcessLog(identity, "vk_account_token", lineTrim, 17, false, LogLevel.LOG)
                        }
                        lineTrim.startsWith(CORE_RATE_LIMIT) -> {
                            updateProcessLog(identity, "vk_account_limit", lineTrim, 60, true, LogLevel.ERR)
                        }
                        lineTrim.contains("[WRAP]") -> {
                            updateProcessLog(identity, "wrap_status", "[WRAP] Ключ вычислен ✓", 10, false, LogLevel.OK)
                        }
                        lineTrim.startsWith("[ПОТОКИ]") -> {
                            val text = lineTrim.substringAfter("[ПОТОКИ]").trim()
                            val isRepair = text.contains("не пришёл", true) ||
                                text.contains("частично", true) ||
                                text.contains("Перезапуск", true)
                            val (stableKey, priority) = when {
                                text.startsWith("Отправлен ping", true) -> "stream_probe_ping" to 56
                                text.startsWith("ACK получен", true) || text.startsWith("Все активные", true) -> "stream_probe_ack" to 57
                                text.contains("ChannelBind", true) -> "stream_probe_rebind" to 58
                                text.contains("проверяю", true) -> "stream_probe_all" to 58
                                text.contains("Перезапуск", true) -> "stream_probe_restart" to 59
                                // «Динамически»'s grow and shrink (stream_demand.rs): said at every load and every quiet
                                // minute, «Логи»'s heartbeat (card p3-b6a-logs; the operator, 2026-12-11: «Hide under «Обычные»»)
                                text.startsWith(CORE_STREAM_LOAD) -> {
                                    identity.handshakeRetries.streamsWanted()
                                    "stream_load" to 59
                                }
                                text.startsWith(CORE_STREAM_IDLE) -> "stream_idle" to 59
                                else -> "stream_probe_${text.take(24).hashCode()}" to 59
                            }
                            updateProcessLog(identity, stableKey, "[ПОТОКИ] $text", priority, isRepair, if (isRepair) LogLevel.ERR else LogLevel.LOG)
                        }
                        lineTrim.contains("[TURN]") -> {
                            val text = lineTrim.substringAfter("[TURN]").trim()
                            if (text.contains("Используются TURN IP", true)) {
                                return@forEachLine
                            }
                            val turnError = TunnelLogPolicy.isTurnStreamFailure(lineTrim) || isError
                            val (stableKey, priority) = when {
                                turnError -> "turn_error_${text.hashCode()}" to 99
                                text.contains("CreatePermission", true) -> "turn_permission_status" to 52
                                text.contains("ChannelBind", true) || text.contains("Канал", true) -> "turn_channel_status" to 53
                                text.contains("готова к передаче", true) -> "turn_ready_status" to 54
                                text.contains("Refresh", true) -> "turn_refresh_status" to 55
                                else -> null to 0
                            }
                            if (stableKey != null) {
                                // B5g: every worker's channel says the same, so a round of them folds into one record
                                val shown = if (turnError) text else text.replace(TURN_CHANNEL_NUMBER, "")
                                updateProcessLog(identity, stableKey, "[TURN] $shown", priority, turnError, if (turnError) LogLevel.ERR else LogLevel.LOG)
                            }
                        }
                        lineTrim.contains("Рукопожатие...") ->
                            updateProcessLog(identity, "peer_handshake", "Рукопожатие...", 65, false)

                        isError -> {
                            val errorKey = when {
                                lineTrim.contains("lookup login.vk.ru", true) -> "err_vk_dns"
                                lineTrim.contains("connection refused") -> "err_conn_refused"
                                lineTrim.contains("timeout") -> "err_timeout"
                                lineTrim.contains("кредов") -> "err_creds"
                                lineTrim.contains("PEER") -> "err_peer"
                                else -> "general_error_" + lineTrim.take(15).hashCode()
                            }
                            val errorMessage = if (errorKey == "err_vk_dns") {
                                "[СЕТЬ] DNS до VK недоступен: login.vk.ru"
                            } else {
                                lineTrim
                            }
                            updateProcessLog(identity, errorKey, errorMessage, 99, true)
                        }
                    }
                }
            } catch (e: Exception) {
                if (
                    isCurrent(identity) &&
                    targetProcess.isAlive &&
                    !e.readableMessage().contains("read interrupted by close", ignoreCase = true)
                ) {
                    lastDiagnostic = e.readableMessage().take(240)
                }
            } finally {
                runCatching { reader.close() }
                startStopMutex.withLock {
                    if (processIdentity === identity && process === targetProcess) {
                        val lifecycleWantsRestart = lifecycleState.processEnded(identity.ticket)
                        process = null
                        processIdentity = null
                        nativeProcessPid = null
                        activeWorkers.value = 0
                        // the process is gone, and with it how far its start was and what it had ready
                        readyAhead.value = 0
                        startProgress.value = null
                        endRest()
                        clearTrafficSpeed()
                        resetWorkerRecoveryState()
                        if (readerJob === coroutineContext[Job]) readerJob = null
                        val initialExitCode = runCatching {
                            if (targetProcess.waitFor(250, java.util.concurrent.TimeUnit.MILLISECONDS)) {
                                targetProcess.exitValue()
                            } else {
                                null
                            }
                        }.getOrNull()
                        if (initialExitCode == null) {
                            terminateExactProcess(targetProcess, identity.shutdownGraceMs)
                        }
                        val exitCode = initialExitCode
                            ?: runCatching { targetProcess.exitValue() }.getOrNull()
                        // a fatal cause (a dead VK account, a wrong password) ends the run, whichever of this exit and
                        // handleCriticalError's stop takes the lock first (M-47)
                        val restartContext = activeContext()
                        // card p3-vk-run-account, both ways since p3-vk-account-entry: the core said it could not go on
                        // with the run's own VK account (holdAccountRefusal). With another account stored by now the run
                        // goes on with that one, as a restart of the same run; with none it stops with what VK said of the
                        // account (RunKeeps.atExit). The store is asked before the cause is read, so that
                        // the one reading below holds for every branch; a cause recorded meanwhile is the one that counts
                        val runParams = currentParams
                        // «С сервера» (D6): the core got no logins; with an account selected on the phone this run goes on
                        // as «Свой звонок», with none it stops and says what to do
                        val serverCalls = identity.serverCalls
                        if (serverCalls != null && runParams != null && lifecycleWantsRestart && identity.fatal.cause == null) {
                            val selected = storedRunAccount(restartContext)
                            val runIdentity = VkIdentity.of(runParams.vkIdentity)
                            when (val exit = RunKeeps.serverCallsExit(serverCalls, selected, runIdentity)) {
                                is ServerCallsExit.OwnCall -> {
                                    updateLog("server_fallback", exit.said, 99, callsWait.value == null)
                                    // «Свой звонок» under the connection's «Авторизация» (plan CALL-PROVIDERS §2.2.3):
                                    // the account's token only where it enters at once
                                    currentParams = serverFallbackParams(
                                        runParams, exit.account,
                                        if (runIdentity == VkIdentity.Account) storedAccountToken(restartContext, exit.account) else "",
                                    ).copy(
                                        beforeFallback = BeforeFallback(
                                            runParams, serverCalls.code == ServerCallsWord.UNREACHABLE, RunKeeps.serverStop(serverCalls),
                                        ),
                                    )
                                    fallbackWorked = false
                                    serverFallbackOn.value = true
                                    serverFallbackCode.value = serverCalls.code
                                }
                                is ServerCallsExit.Stop -> if (identity.fatal.record(exit.cause)) {
                                    recordRunFailure(exit.cause)
                                    updateLog("circuit_breaker", "[СТОП] ${exit.cause}", -1, true)
                                }
                            }
                        }
                        val held = identity.accountRefused
                        val storedAccount = if (held != null && runParams != null && lifecycleWantsRestart && identity.fatal.cause == null) {
                            storedRunAccount(restartContext)
                        } else {
                            ""
                        }
                        val accountExit = RunKeeps.atExit(
                            refused = held?.refusal, wanted = lifecycleWantsRestart, fatal = identity.fatal.cause != null,
                            runAccount = runParams?.vkAccount.orEmpty(), stored = storedAccount,
                        )
                        // the core's own word about the account, once, where this exit decides; and the account of a
                        // token VK calls dead is marked and unselected, as after the app's own calls (card
                        // p3-vk-phone-account)
                        if (held != null && accountExit !is AccountExit.None) updateLog("vk_account_refused", held.word, 99, true)
                        accountExit.dead?.let { refuseRunAccount(restartContext, it) }
                        // card p3-dion (the review's F4): VK refused the account of a VK run that holds a Dion room — the
                        // run goes on with Dion first, as after its VK links all died; the account stays marked as above
                        if (accountExit is AccountExit.Stop && runParams != null && dionAfterVk(runParams) == DionAfterVk.Move) {
                            identity.toDion = true
                            updateLog("provider_move_dion", "[VK] Аккаунт VK не пустили — переподключение через Dion", 99, true)
                        } else if (accountExit is AccountExit.Stop && identity.fatal.record(withoutLogStickers(accountExit.cause))) {
                            recordRunFailure(accountExit.cause)
                            updateLog("circuit_breaker", "[СТОП] ${accountExit.cause}", -1, true)
                        }
                        val fatalCause = identity.fatal.cause
                        val shouldRestart = shouldRestartProcess(lifecycleWantsRestart, identity.fatal)
                        if (fatalCause != null) lastDiagnostic = fatalCause
                        val uptimeMs = processStartedAtMs
                            .takeIf { it > 0 }
                            ?.let { SystemClock.elapsedRealtime() - it }
                            ?: Long.MAX_VALUE
                        // the account the run goes on with is the run's from here: every restart below starts from it
                        val nextAccount = (accountExit as? AccountExit.GoOn)?.account?.takeIf { fatalCause == null }
                        val dion = identity.toDion && runParams != null && fatalCause == null
                        val movedToDion = dion && nextAccount == null
                        // the account's token is asked again if VK's path is taken after Dion (a refused one is not reused);
                        // the restart knows VK already gave nothing (the verify's V4)
                        if (dion && runParams != null) {
                            currentParams = runParams.copy(provider = Provider.DION, vkAccessToken = "", providerMoved = true)
                        }
                        val goesOn = (nextAccount != null && runParams != null) || dion ||
                            (serverCalls != null && fatalCause == null && currentParams?.serverFallback == true)
                        // the next account's last token: a stale one the core renews through VK_TOKEN_NEEDED
                        if (nextAccount != null && runParams != null) {
                            currentParams = runParams.copy(vkAccount = nextAccount, vkAccessToken = storedAccountToken(restartContext, nextAccount))
                        }
                        // card p3-small-262: the wait goes on with this exit, or ends with one for another reason
                        val wait = identity.callsWait?.takeIf { lifecycleWantsRestart && fatalCause == null && !dion }
                        if (wait != null) {
                            callsWait.value = wait
                            currentParams = currentParams?.let(::backToServer)
                            serverFallbackOn.value = false
                        } else if (!goesOn || dion) {
                            clearCallsWait()
                        }
                        val restartParams = if (restartContext == null) {
                            null
                        } else {
                            try {
                                currentParams?.withNewSession(restartContext)
                            } catch (_: kotlin.coroutines.cancellation.CancellationException) {
                                null
                            } catch (e: Exception) {
                                updateLog(
                                    "restart_epoch_reserve_error",
                                    "Ошибка резервирования новой эпохи: ${e.readableMessage()}. Перезапуск с последней подтверждённой эпохой.",
                                    99,
                                    true,
                                )
                                currentParams
                            }
                        }
                        // B5e4: a core that exits before it is up, start after start (VK refusing an auto-JS account's
                        // calls, for one), ends the run with its last line instead of restarting forever; a restart
                        // reuses the run's calls (withNewSession keeps the hashes), so only the run's end ends them
                        val offline = pausedForNoNetwork.isPaused()
                        val plan = exitPlan(
                            wantsRestart = lifecycleWantsRestart,
                            // the cause the branches below read, before the suspending withNewSession (verify)
                            fatal = fatalCause != null,
                            canRestart = restartParams != null && restartContext != null,
                            uptimeMs = uptimeMs,
                            streak = crashRestartStreak,
                            offline = offline,
                            stableMs = CRASH_RESTART_STABLE_MS,
                            // nor does a try the network let into no calls
                            accountChange = goesOn || wait != null,
                        )
                        val nextStreak = plan.nextStreak
                        val crashLoop = plan.crashLoop
                        if (fatalCause != null && lifecycleWantsRestart) {
                            updateLog(
                                "process_exit",
                                "✗ Rust-клиент завершился (код ${exitCode ?: "?"}). Причина: $fatalCause",
                                99,
                                true,
                            )
                            stopLocked(identity)
                        } else if (crashLoop) {
                            crashRestartStreak = 0
                            running.value = false
                            starting.value = false
                            stopping.value = false
                            updateLog(
                                "process_exit",
                                "✗ Rust-клиент не запускается: $nextStreak перезапусков подряд, остановлено." +
                                    lastDiagnostic?.let { " Причина: $it" }.orEmpty(),
                                99,
                                true,
                            )
                            recordRunFailure(StopCause.crashLoop(lastDiagnostic, exitCode))
                        } else if (shouldRestart && restartParams != null && restartContext != null) {
                            currentParams = restartParams
                            val reason = lastDiagnostic?.let { " Причина: $it" }.orEmpty()
                            val waitMs = wait?.let { CallsWait.pauseMs(callsTries++) }
                            updateLog(
                                if (wait != null) "calls_wait" else "process_restart",
                                if (wait != null) {
                                    "${wait.whom.log} · снова через ${(waitMs ?: 0L) / 1_000L} с"
                                } else if (movedToDion) {
                                    "[DION] Переподключение через Dion"
                                } else if (goesOn) {
                                    RunKeeps.NEXT_LOG
                                } else {
                                    "✗ Rust-клиент завершился (код ${exitCode ?: "?"}). Перезапуск...$reason"
                                },
                                50,
                                wait == null,
                                LogLevel.NET.takeIf { wait != null },
                            )
                            crashRestartStreak = nextStreak
                            val backoffShift = crashRestartStreak.coerceIn(1, 6) - 1
                            // offline the exit does not count, and the restart waits the longest: no restart every
                            // few seconds through an outage (verify N2); back online, it comes within a minute
                            val restartDelayMs = when {
                                offline -> CRASH_RESTART_MAX_DELAY_MS
                                // the other account takes over at once: no early exit is backed off from here
                                goesOn -> 0L
                                waitMs != null -> waitMs
                                else -> (2_000L shl backoffShift).coerceAtMost(CRASH_RESTART_MAX_DELAY_MS)
                            }
                            scheduleRestartLocked(restartContext, restartParams, identity.ticket.epoch, restartDelayMs)
                            waitingRestart = restartJob?.takeIf { offline || wait != null }
                                ?.let { WaitingRestart(it, restartContext.applicationContext, restartParams, identity.ticket.epoch) }
                        } else if (!lifecycleState.isDesiredRunning()) {
                            running.value = false
                        } else {
                            running.value = false
                            starting.value = false
                            stopping.value = false
                            updateLog(
                                "process_exit",
                                "✗ Rust-клиент завершился без перезапуска (код ${exitCode ?: "?"})." +
                                    lastDiagnostic?.let { " Причина: $it" }.orEmpty(),
                                99,
                                true,
                            )
                            recordRunFailure(lastDiagnostic ?: "Rust-клиент завершился (код ${exitCode ?: "?"})")
                        }
                    }
                }
            }
        }
    }

    private fun scheduleRestartLocked(
        context: Context,
        params: TunnelParams,
        epoch: Long,
        delayMs: Long,
    ) {
        restartJob?.cancel()
        restartJob = activeScope.launch {
            delay(delayMs)
            startStopMutex.withLock {
                if (!lifecycleState.canStart(epoch) || process != null) return@withLock
                restartJob = null
                startProcessLocked(context, params, epoch)
            }
        }
    }

    private fun handleCriticalError(message: String, identity: ProcessIdentity) {
        // before anything is launched: the process may exit at once, and its reader must see the cause (M-47)
        if (identity.fatal.record(withoutLogStickers(message))) recordRunFailure(message)
        updateProcessLog(identity, "circuit_breaker", "[СТОП] $message", -1, true)
        activeScope.launch {
            startStopMutex.withLock {
                if (!isCurrent(identity)) return@withLock
                stopLocked(identity)
            }
        }
    }

    /**
     * Card p3-vk-run-account, both ways since p3-vk-account-entry: the core could not go on with the run's own VK account
     * ([refusal]), and its exit decides (RunKeeps.atExit): the account VK called dead is marked and unselected, and with
     * another account stored by now the run goes on with that one, with none it stops with what VK said. A core that
     * ends itself (the own call's start) is its exit's at once; one that says the word and goes on — every refusal of
     * «По хешам», which come at its joins, and a later set's of «Свой звонок» — is ended here, with STOP so that it
     * releases its relays, and its exit decides the same. (Stopping it as a fatal cause skipped atExit: no mark, no
     * other account — the review's F1.) [message]: the core's own sentence, for the log.
     */
    /**
     * «С сервера» got no logins (D6): the server could not be reached from this network, or it answered without them. The
     * word is held, the core ends, and its exit decides (RunKeeps.serverCallsExit): «Свой звонок» on the phone's selected
     * account for this run, the stored way untouched, or the stop that says what to do.
     */
    /**
     * Card p3-dion (the review's F4; plan §17.3 K5): the run's core is ended so that its exit restarts it with Dion first —
     * the core never switches providers live. [said] goes to «Логи».
     */
    private fun moveToDion(identity: ProcessIdentity, said: String) {
        if (identity.toDion) return
        identity.toDion = true
        updateProcessLog(identity, "provider_move_dion", said, 99, true)
        activeScope.launch {
            if (isCurrent(identity) && identity.process.isAlive) {
                withContext(Dispatchers.IO) { terminateExactProcess(identity.process, identity.shutdownGraceMs) }
            }
        }
    }

    private fun holdServerCalls(fatal: CoreFatal.ServerCalls, identity: ProcessIdentity) {
        identity.serverCalls = fatal
        endHeldCore(identity)
    }

    /** A core whose exit decides ends by itself; one that has not within the moment is ended. */
    private fun endHeldCore(identity: ProcessIdentity) {
        activeScope.launch {
            delay(ACCOUNT_REFUSAL_EXIT_MS)
            if (isCurrent(identity) && identity.process.isAlive) {
                withContext(Dispatchers.IO) { terminateExactProcess(identity.process, identity.shutdownGraceMs) }
            }
        }
    }

    /**
     * The core's `VK_IDENTITY` (card p3-teams-guests, D17): «Логи» says the identity the run is on — «Вход: гость», or
     * «Вход: аккаунт id N» and, when an «Авто» run moved to it, why — and the run's record names the account only from
     * then (the run view reads it, never guesses it). A run that moved stays on the account to its end: its own
     * restarts start as the account.
     */
    private fun noteVkIdentity(event: TunnelEventParser.Event.Identity, identity: ProcessIdentity) {
        onLoginCame(identity)
        val params = currentParams ?: return
        if (event.identity != "account") {
            updateProcessLog(identity, "vk_identity", vkIdentityLine(event, "", dion = coreOnDion(params, identity.providerSwitched)), 30, false, LogLevel.LOG)
            return
        }
        if (VkIdentity.of(params.vkIdentity) != VkIdentity.Account) currentParams = onTheAccount(params)
        val context = activeContext()
        activeScope.launch {
            val key = context?.let { ctx -> runCatching { SettingsStore(ctx).vkAccountIdOf(currentParams?.vkAccount.orEmpty()) }.getOrDefault("") }.orEmpty()
            val id = VkAccounts.userId(key)
            updateProcessLog(identity, "vk_identity", vkIdentityLine(event, id), 30, false, LogLevel.LOG)
        }
    }

    private fun holdAccountRefusal(refusal: VkRefusal, message: String, identity: ProcessIdentity) {
        identity.accountRefused = AccountRefused(refusal, message)
        endHeldCore(identity)
    }

    /**
     * The account the phone has selected by now, for the exit of a core whose account VK refused; none when it cannot
     * be read — also by an exit that is being cancelled, which finishes with what it has, as it does below for the new
     * session.
     */
    private suspend fun storedRunAccount(context: Context?): String {
        val store = activeSettingsStore ?: context?.let { SettingsStore(it, ProfileScope.Run) } ?: return ""
        return runCatching { store.vkSelectedAccount.first() }.getOrDefault("")
    }

    /** The last token the phone holds of the account [key] ("" when it cannot be read). */
    private suspend fun storedAccountToken(context: Context?, key: String): String {
        val store = activeSettingsStore ?: context?.let { SettingsStore(it, ProfileScope.Run) } ?: return ""
        return runCatching { store.vkAccountToken(key) }.getOrDefault("")
    }

    /**
     * The run's own account [key], which VK called unusable — it stays in the list of accounts, marked, and is no longer
     * the selected one if it still was (SettingsStore.refuseVkAccount). A store that cannot be written leaves it for the
     * next start to find.
     */
    private suspend fun refuseRunAccount(context: Context?, key: String) {
        val store = activeSettingsStore ?: context?.let { SettingsStore(it, ProfileScope.Run) } ?: return
        runCatching { store.refuseVkAccount(key) }
    }

    private suspend fun TunnelParams.withNewSession(context: Context): TunnelParams {
        val store = activeSettingsStore ?: SettingsStore(context, ProfileScope.Run).also {
            activeSettingsStore = it
        }
        val proposed = if (generationId == Long.MAX_VALUE) Long.MAX_VALUE else generationId + 1
        val nextGen = store.reserveConnectionGeneration(proposed = proposed)
        return copy(
            generationId = nextGen,
            sessionSalt = newTunnelSessionId(),
        )
    }

    private fun terminateProcessLocked(
        identity: ProcessIdentity?,
        finishVkCalls: Boolean = false,
    ) {
        val targetProcess = identity?.process ?: process
        if (targetProcess == null) {
            process = null
            processIdentity = null
            nativeProcessPid = null
            activeWorkers.value = 0
            endRest()
            return
        }
        val attached = (identity == null || processIdentity === identity) && process === targetProcess
        val logReader = if (attached || process === targetProcess) readerJob else null
        val pidToKill = nativeProcessPid ?: processIdOf(targetProcess)
        if (attached || process === targetProcess) {
            process = null
            processIdentity = null
            nativeProcessPid = null
            vpnReady.value = false
            stopUptimeTimer()
            resetWorkerRecoveryState()
        }
        identity?.let { lifecycleState.releaseReservation(it.ticket) }
        logReader?.cancel()
        if (readerJob === logReader) {
            readerJob = null
        }
        val graceMs = identity?.shutdownGraceMs ?: 3_500L
        clearTrafficSpeed()
        terminateExactProcess(targetProcess, graceMs, finishVkCalls)
        pidToKill?.let { pid ->
            if (pid > 0 && targetProcess.isAlive) {
                runCatching { android.os.Process.killProcess(pid) }
            }
        }
        activeWorkers.value = 0
        endRest()
    }

    private fun terminateExactProcess(
        targetProcess: Process,
        shutdownGraceMs: Long,
        finishVkCalls: Boolean = false,
    ) {
        val forceWindowMs = minOf(300L, shutdownGraceMs)
        val gracefulWindowMs = (shutdownGraceMs - forceWindowMs).coerceAtLeast(0L)
        try {
            val command = if (finishVkCalls) "FINISH_VK_CALLS\nSTOP\n" else "STOP\n"
            targetProcess.outputStream.write(command.toByteArray())
            targetProcess.outputStream.flush()
        } catch (_: Exception) {}
        try {
            targetProcess.waitFor(gracefulWindowMs, java.util.concurrent.TimeUnit.MILLISECONDS)
        } catch (_: Exception) {}
        if (targetProcess.isAlive) {
            try { targetProcess.destroy() } catch (_: Exception) {}
            try { targetProcess.waitFor(forceWindowMs, java.util.concurrent.TimeUnit.MILLISECONDS) } catch (_: Exception) {}
        }
        if (targetProcess.isAlive) {
            try { targetProcess.destroyForcibly() } catch (_: Exception) {}
            try { targetProcess.waitFor(200L, java.util.concurrent.TimeUnit.MILLISECONDS) } catch (_: Exception) {}
        }
        if (targetProcess.isAlive) {
            processIdOf(targetProcess)?.let { pid ->
                if (pid > 0) {
                    runCatching { android.os.Process.killProcess(pid) }
                }
            }
        }
    }

    fun stop(finishVkCalls: Boolean = false, notifyController: Boolean = true) {
        val command = lifecycleCommand.incrementAndGet()
        stopping.value = true
        scope.launch {
            startStopMutex.withLock {
                if (lifecycleCommand.get() != command) return@withLock
                stopLocked(processIdentity, finishVkCalls, notifyController = notifyController)
            }
        }
    }

    /** The run pauses: for [work] (P3 B4b-2), or with null for the Wi-Fi. The data plane goes down, the service stays. */
    internal suspend fun pauseTunnel(work: WorkPause?) {
        lifecycleCommand.incrementAndGet()
        startStopMutex.withLock {
            // the cause first: the state reads the pause as the work's from its first frame, never as the Wi-Fi's
            pausedForWork.value = work
            autoPausedForWifi.value = true
            // a pause that cancels a pending switch keeps the pick for the resume (verify N1)
            switchTarget?.let { target ->
                sourceProfile = target
                activeContext()?.let { ctx -> scope.launch { runCatching { SettingsStore(ctx).saveRunProfile(target) } } }
            }
            // B5f2 (B5e4's backlog B2): the pause ends the run's own VK call («Свой звонок»), as a stop does; the resume
            // makes a new one
            stopLocked(processIdentity, finishVkCalls = true, preserveWifiAutoPause = true)
            starting.value = false
            if (work == null) {
                updateLog("wifi_auto_pause", "Ожидание. Автопауза при Wi-Fi", 2, false, LogLevel.NET)
            } else {
                updateLog("work_pause", "[NET] Пауза: ${work.home.replaceFirstChar { it.lowercase() }} · туннель вернётся в конце работы", 2, false, LogLevel.NET)
            }
        }
    }

    /** The pause is over (a resume, a start, a stop): the flag first, then its cause, so no frame reads a Wi-Fi pause. */
    fun leaveWifiAutoPause() {
        autoPausedForWifi.value = false
        pausedForWork.value = null
    }

    private fun stopLocked(
        identity: ProcessIdentity?,
        finishVkCalls: Boolean = false,
        preserveWifiAutoPause: Boolean = false,
        notifyController: Boolean = true,
    ) {
        stopping.value = true
        serverFallbackOn.value = false
        serverFallbackCode.value = ""
        switchTarget = null
        lifecycleState.requestStop()
        if (!preserveWifiAutoPause) leaveWifiAutoPause()
        pausedForNoNetwork.reset()
        syncNetworkPaused()
        vpnReady.value = false
        tunconfThisProcess.value = false
        everConnected.value = false
        serverSilent.value = false
        serverWaiting.value = false
        targetWorkers.value = 0
        dynamicBusy.value = null
        dynamicHeld.value = null
        startProgress.value = null
        vpnRebuildPending.set(false)
        serverRoutingActive.value = false
        activeServerRoutingRule.value = null
        resetServerRule()
        serverAssignedWorkers.value = null
        restartJob?.cancel()
        restartJob = null
        transportRestartPending.set(false)
        activeContext()?.let { ctx ->
            dispatchTunnelStop(
                preserveWifiAutoPause = preserveWifiAutoPause,
                notifyController = notifyController,
                // a run of «Только прокси» has no interface, and none is started to be stopped
                stopVpn = { if (!proxyRun) stopVpnInterface(ctx, identity?.generation) },
                stopController = {
                    val stopIntent = Intent(ctx, TunnelService::class.java).apply { action = "STOP" }
                    try { ctx.startService(stopIntent) } catch (_: Exception) {}
                },
            )
        }
        terminateProcessLocked(identity, finishVkCalls)
        // a stop in a crash restart's backoff has no process to terminate: the uptime stops here too (review F1)
        stopUptimeTimer()
        running.value = false
        stopping.value = false
        activeWorkers.value = 0
        nativeProcessPid = null
        installRun(null, null)
        activeSettingsStore = null
        lastAppliedDns = null
        ManlCaptchaWebViewManager.cancelCaptcha()
        // B5g: a stop's lines are kept across the process's death once its own last ones are in
        LogTail.requestSave(LogTail.STOP_SETTLE_MS)
    }

    fun reloadVpn() {
        val configStr = config.value?.trim() ?: return
        if (running.value && configStr.startsWith("TUNCONF:")) {
            activeScope.launch(Dispatchers.Main) {
                val parts = configStr.removePrefix("TUNCONF:").split(":", limit = 3)
                val clientIp = parts.getOrNull(0)?.trim()?.takeIf { it.isNotEmpty() } ?: return@launch
                val dns = parts.getOrNull(1)?.trim()?.takeIf { it.isNotEmpty() } ?: return@launch
                val generation = processIdentity?.generation ?: run {
                    // no process (a crash restart's backoff): its TUNCONF start rebuilds the interface instead (review F2)
                    vpnRebuildPending.set(true)
                    return@launch
                }
                activeContext()?.let { ctx ->
                    val vpnIntent = Intent(ctx, TunVpnService::class.java).apply {
                        action = "RELOAD_ROUTING"
                        stampVpnIntent(this, generation)
                        putExtra("client_ip", clientIp)
                        putExtra("dns", dns)
                        putExtra("force_rebuild", true)
                        putExtra("is_routing_reload", true)
                        putExtra("reason", "reload_vpn")
                    }
                    try { startTunVpnService(ctx, vpnIntent) } catch (_: Exception) {}
                }
            }
        }
    }

    /** «Логи»: what this connection started with (runStartLine), once under its «Подключение #N». */
    private fun logRunStart(params: TunnelParams) {
        updateLog("run_start", runStartLine(params, coreStreams(params)), 30, level = LogLevel.LOG)
    }

    /**
     * A subscription's refresh is about to write [profiles]: the run's profile as the store holds it now ([read]), when
     * the tunnel is on one of them — what [subscriptionWrote] tells the refresh's own writes from; null otherwise.
     */
    internal suspend fun beforeSubscriptionWrite(profiles: Collection<Int>, read: suspend (profile: Int) -> RunRead): RunRead? {
        val profile = currentRead?.profile?.takeIf { it in profiles } ?: return null
        return read(profile)
    }

    /**
     * A subscription's refresh rewrote the run's profile ([before]: as stored before it, from [beforeSubscriptionWrite];
     * [read] reads it as stored now): the run's record follows what the refresh wrote — the link as served and the
     * streams the node's power allows are the subscription's doing, not a change the user made, and raise no bar
     * (RunRead.following).
     */
    internal suspend fun subscriptionWrote(before: RunRead?, read: suspend (profile: Int) -> RunRead) {
        before ?: return
        val stored = read(before.profile)
        // the run may have ended or moved while the store was read: only the record it was read for is moved
        currentRead?.takeIf { it.profile == before.profile }?.let {
            currentRead = it.following(before, stored)
            publishTaken()
        }
    }

    private suspend fun handleCaptchaSolve(
        requestMode: String,
        redirectUri: String,
        sessionToken: String,
        identity: ProcessIdentity,
    ) {
        if (!isCurrent(identity)) return
        val ctx = activeContext() ?: run {
            writeCaptchaResult("error:context is null", identity)
            return
        }
        val mode = requestMode.lowercase()

        try {
            val token = when (mode) {
                "auto" -> solveSingleAutoWebViewCaptcha(redirectUri, sessionToken, identity)
                "manual" -> {
                    updateProcessLog(identity, "captcha_wv_step_1", "[КАПЧА WBV] Создание ручного WebView...", 5, false)
                    ManlCaptchaWebViewManager.solveCaptchaAsync(ctx, redirectUri, sessionToken)
                }
                else -> {
                    if (currentCaptchaSolveMethod == "auto") {
                        solveAutoWebViewCaptcha(ctx, redirectUri, sessionToken, identity)
                    } else {
                        updateProcessLog(identity, "captcha_wv_step_1", "[КАПЧА WBV] Создание ручного WebView...", 5, false)
                        ManlCaptchaWebViewManager.solveCaptchaAsync(ctx, redirectUri, sessionToken)
                    }
                }
            }
            updateProcessLog(identity, "captcha_wv_step_4", "[КАПЧА WBV] Капча решена ✓", 5, false)
            writeCaptchaResult(token, identity)
        } catch (e: kotlinx.coroutines.TimeoutCancellationException) {
            updateProcessLog(identity, "captcha_wv_err", "[КАПЧА WBV] Таймаут WebView", 5, true)
            writeCaptchaResult("error:timeout", identity)
        } catch (e: kotlin.coroutines.cancellation.CancellationException) {
            updateProcessLog(identity, "captcha_wv_err", "[КАПЧА WBV] Отменено", 5, true)
            writeCaptchaResult("error:cancelled", identity)
        } catch (e: IllegalStateException) {
            val errorMsg = e.message ?: "WV state error"
            updateProcessLog(identity, "captcha_wv_err", "[КАПЧА WBV] $errorMsg", 5, true)
            writeCaptchaResult("error:$errorMsg", identity)
        } catch (e: Exception) {
            val errorMsg = e.message ?: "${e::class.simpleName}"
            if (errorMsg != "tunnel stopped") {
                updateProcessLog(identity, "captcha_wv_err", "[КАПЧА WBV] Ошибка — $errorMsg", 5, true)
            }
            writeCaptchaResult("error:$errorMsg", identity)
        }

        updateProcessLog(identity, "captcha_wv_step_6", "[КАПЧА WBV] Запрос капчи завершён", 5, false)
    }

    private suspend fun solveSingleAutoWebViewCaptcha(
        redirectUri: String,
        sessionToken: String,
        identity: ProcessIdentity,
    ): String {
        updateProcessLog(identity, "captcha_wv_step_1", "[КАПЧА WBV] Авто WebView попытка 10с...", 5, false)
        return CaptchaWebViewManager.solveCaptchaAsync(redirectUri, sessionToken) { step ->
            updateProcessLog(identity, "captcha_wv_auto_step", "[КАПЧА WBV] $step", 5, false)
        }
    }

    private suspend fun solveAutoWebViewCaptcha(
        ctx: Context,
        redirectUri: String,
        sessionToken: String,
        identity: ProcessIdentity,
    ): String {
        for (attempt in 1..2) {
            updateProcessLog(identity, "captcha_wv_step_1", "[КАПЧА WBV] Авто WebView попытка $attempt/2...", 5, false)
            try {
                return CaptchaWebViewManager.solveCaptchaAsync(redirectUri, sessionToken) { step ->
                    updateProcessLog(identity, "captcha_wv_auto_step", "[КАПЧА WBV] $step", 5, false)
                }
            } catch (e: kotlinx.coroutines.TimeoutCancellationException) {
                updateProcessLog(identity, "captcha_wv_timeout_$attempt", "[КАПЧА WBV] Авто таймаут 10с ($attempt/2)", 5, attempt == 2)
                if (attempt == 2) {
                    updateProcessLog(identity, "captcha_wv_fallback", "[КАПЧА WBV] 2 таймаута авто, открыт ручной WebView", 5, false)
                    return ManlCaptchaWebViewManager.solveCaptchaAsync(ctx, redirectUri, sessionToken)
                }
            } catch (e: IllegalStateException) {
                if (e.message == CaptchaWebViewManager.ERROR_SLIDER_DETECTED) {
                    updateProcessLog(identity, "captcha_wv_fallback", "[КАПЧА WBV] Обнаружен слайдер, открыт ручной WebView", 5, false)
                    return ManlCaptchaWebViewManager.solveCaptchaAsync(ctx, redirectUri, sessionToken)
                }
                throw e
            }
        }
        return ManlCaptchaWebViewManager.solveCaptchaAsync(ctx, redirectUri, sessionToken)
    }

    /** D23: invalid entries are skipped and named in the log; null only for a rule broken as a whole (the tunnel stops). */
    fun parseServerRoutingRuleJson(routingJsonStr: String): ServerRoutingRule? {
        val parsed = parseServerRoutingRuleChecked(routingJsonStr) ?: return null
        if (parsed.skipped.isNotEmpty()) {
            updateLog(
                "server_rule_skipped",
                "[СЕРВЕР] В правиле маршрутизации пропущены некорректные записи: ${describeSkippedEntries(parsed.skipped)}",
                95,
                isError = true,
            )
        }
        return parsed.rule
    }

    /**
     * Setting the server rule with its push, and a local push's last check with its write, hold this lock: a local push
     * read before a server rule arrived can then never land after it (B5d1 verify; callers run on several threads).
     */
    private val routingPushLock = Any()

    /** The app's context, from [initObservers]: a store write that is no run's own does not wait for a run's context. */
    @Volatile
    private var observersContext: Context? = null

    /** B5b: the rule this run's server sent (null: none, or no run), and the run profile's choice; both under [routingPushLock]. */
    private var sentRule: ServerRoutingRule? = null
    private var ownChosen = false

    /** What the user added to a forced rule on the run's profile, from the one observer of it; under [routingPushLock]. */
    private var forcedAdditions = ForcedAdditions.NONE

    /**
     * Where a word of the server came last: core process [process], life [life] of its stream of worker ≤ 1 — the count of
     * [ProcessIdentity.firstStreamLife], which moves at each start and each end, so a word ahead of its life's own start is one less.
     */
    private data class Said(val process: Any, val life: Long)

    /** Whether it came in the life that began as [mine]. */
    private fun Said?.within(process: Any, mine: Long) = this != null && this.process === process && life >= mine - 1

    /** Card p3-controls-app: where the server last said its client settings, none fixed included ([noteClientSet]). */
    @Volatile
    private var setSaid: Said? = null

    /** B5b: the core process whose rule is awaited or came, and where a rule last came; under [routingPushLock]. */
    private var routingProcess: Any? = null
    private var ruleSaid: Said? = null

    /**
     * How long after a core process's stream of worker ≤ 1 is up ([onFirstStreamUp]) a server that sent no rule is taken to
     * have none (the max review's F1): the server sends its rule to that stream only, and says nothing when it has none. A rule that comes later still applies, and brings the profile's choice back.
     */
    @Volatile
    internal var ruleWaitMs = 30_000L

    /** The stored rule's writes, one at a time in the order they were asked (DataStore takes them in that order). */
    private val ruleWrites = Dispatchers.IO.limitedParallelism(1)

    /** A start, a switch onto another profile, a stop: no rule of this run's server is known. */
    internal fun resetServerRule() = synchronized(routingPushLock) {
        sentRule = null
        routingProcess = null
        ruleSaid = null
    }

    /**
     * B5b: a connect line of core process [process]. Its first tells the new core what is in force — the rule kept from
     * the process before it (a network swap, a crash restart) or the own rules; the server's comes, or is taken for none, by
     * [onFirstStreamUp]. A later line of the same process — the panel's DNS or group edited, a
     * lost interface, a retry — changes nothing of the rule. A line carrying a rule ([json], an older server's) is its push.
     */
    private fun onConnectLine(process: Any, life: Long, json: String?, rule: ServerRoutingRule?, clientIp: String, dns: String) {
        if (json != null && rule != null) {
            onRoutingPush(process, life, json, rule, clientIp, dns)
            return
        }
        val first = synchronized(routingPushLock) { (routingProcess !== process).also { routingProcess = process } }
        if (!first) return
        settleServerRule(newProcess = true, clientIp, dns)
    }

    /**
     * The stream of worker ≤ 1 of core process [process] is up: the server says its rule and its client settings to that
     * stream alone, so [ruleWaitMs] counts from here — nothing said by then: it has none (or is an older one). Counted from
     * the first connect line, a forced rule and the owner's settings went whenever that stream was slower than the others.
     * [life] moved meanwhile: the stream ended, and the word may have been lost with it; the wait begins anew when it is back.
     * Each life is asked for itself ([Said.within]): the server says its rule at each, so one that says none any more has
     * taken it away, and the user's own routing is back without a reconnect. Words lost on the way are no silence: the core
     * says so within the wait ([onRoutingUnread], card p3-core-words).
     */
    private fun onFirstStreamUp(process: Any, life: AtomicLong) {
        val mine = life.incrementAndGet()
        activeScope.launch {
            delay(ruleWaitMs)
            fun current() = synchronized(routingPushLock) { routingProcess === process && life.get() == mine }
            if (!current()) return@launch
            val (clientIp, dns) = tunconfAddresses()
            noteServerRule(null, null, newProcess = false, clientIp, dns) { current() && !ruleSaid.within(process, mine) }
            if (!setSaid.within(process, mine)) noteClientSet(null)
        }
    }

    /**
     * B5b: the rule core process [process] passed on from its server. The first of a process it has not had a connect line
     * of yet (the core does not order the two) also tells the new core.
     */
    private fun onRoutingPush(process: Any, life: Long, json: String, rule: ServerRoutingRule, clientIp: String, dns: String) {
        val first = synchronized(routingPushLock) {
            (routingProcess !== process).also { routingProcess = process; ruleSaid = Said(process, life) }
        }
        noteServerRule(json, rule, newProcess = first, clientIp, dns)
    }

    /**
     * Card p3-core-words: the server of core process [process] has a rule and it could not be read — so the silence of
     * [onFirstStreamUp] lifts nothing: the rule held stays in force, and a run that has none yet takes the one the profile
     * stored from the server's last word. The server's own, once it is read, replaces it.
     */
    private fun onRoutingUnread(process: Any, life: Long) {
        val (first, held) = synchronized(routingPushLock) {
            val first = routingProcess !== process
            routingProcess = process
            ruleSaid = Said(process, life)
            first to (sentRule != null)
        }
        val (clientIp, dns) = tunconfAddresses()
        if (first) settleServerRule(newProcess = true, clientIp, dns)
        val profile = sourceProfile
        val ctx = observersContext ?: activeContext()
        if (held || profile < 0 || ctx == null) return
        activeScope.launch {
            val stored = runCatching { SettingsStore(ctx, ProfileScope.Fixed(profile)).routesView.first().serverRule }.getOrNull() ?: return@launch
            val taken = synchronized(routingPushLock) {
                (routingProcess === process && sourceProfile == profile && sentRule == null).also { if (it) sentRule = stored }
            }
            if (taken) settleServerRule(newProcess = false, clientIp, dns)
        }
    }

    /** A connect line and a push of a stand-in core process, as the parser hands them on (device tests: no core runs). */
    internal fun connectLineForTest(process: Any, json: String?, rule: ServerRoutingRule?) = onConnectLine(process, 0L, json, rule, "", "")
    internal fun firstStreamForTest(process: Any, life: AtomicLong) = onFirstStreamUp(process, life)
    internal fun routingUnreadForTest(process: Any, life: Long = 0L) = onRoutingUnread(process, life)
    internal fun routingPushForTest(process: Any, json: String, rule: ServerRoutingRule, life: Long = 0L) =
        onRoutingPush(process, life, json, rule, "", "")

    /**
     * B5b (P3 plan §0 item 21): a rule the server sent — [rule], as [json] came — or none ([json] null: none came in
     * [ruleWaitMs] after a process's first stream was up). It is the run's, stored on the run's profile for the screens
     * (never read back by a run), and put in force unless the profile has «Свои правила»: then it is kept, not applied.
     * [newProcess]: the first a new core process hears of routing — it is told whatever is in force. [still]: whether it holds,
     * asked under the lock a rule that comes at the same moment takes.
     */
    private fun noteServerRule(
        json: String?,
        rule: ServerRoutingRule?,
        newProcess: Boolean,
        clientIp: String,
        dns: String,
        still: () -> Boolean = { true },
    ) {
        // the profile the arrival belongs to, not the one a later write would look up
        val profile = sourceProfile
        synchronized(routingPushLock) {
            if (!still()) return
            sentRule = rule
            if (profile >= 0) (observersContext ?: activeContext())?.let { ctx ->
                scope.launch(ruleWrites) { runCatching { SettingsStore(ctx, ProfileScope.Fixed(profile)).saveServerRoutingRule(json) } }
            }
        }
        settleServerRule(newProcess, clientIp, dns)
    }

    /**
     * Card p3-controls-app: the client settings the run's server says its owner fixed — [set]; null: it says none. Kept on the
     * run's profile for the next connection. The write is the server's, no change of the user's: the run's record follows it,
     * so it raises no «Переподключить» ([RunRead.following]).
     */
    private fun noteClientSet(set: ClientSet?) {
        val profile = sourceProfile
        val link = sourceLink
        val ctx = observersContext ?: activeContext()
        if (profile < 0 || ctx == null) return
        scope.launch(ruleWrites) {
            runCatching {
                val store = SettingsStore(ctx, ProfileScope.Fixed(profile))
                val before = beforeSubscriptionWrite(listOf(profile)) { store.runRead() }
                store.saveClientSet(set, link)
                subscriptionWrote(before) { store.runRead() }
            }
        }
    }

    /** The owner's word on the way through DNS (card p3-dns-word), for the next «С сервера» of the run's server and password, whichever way this run is on. */
    private fun noteDnsWord(closed: Boolean?) {
        val params = currentParams
        if (closed == null || params == null) return
        // as fresh logins do: the run's own restarts start from these
        if (params.vkHashMode == CsqttConstants.VkAutoHash.MODE_SERVER) {
            currentParams = params.copy(serverLogins = ServerLoginsCache.withWord(params.serverLogins, closed))
        }
        activeContext()?.let { ctx ->
            activeScope.launch {
                runCatching { SettingsStore(ctx).saveServerDnsWord(params.peer, params.connectionPassword, closed) }
            }
        }
    }

    /** The user's additions to a forced rule on the run's profile, from the one observer of them ([initObservers]). */
    internal fun useForcedAdditions(added: ForcedAdditions) {
        synchronized(routingPushLock) {
            if (forcedAdditions == added) return
            forcedAdditions = added
        }
        if (!running.value) return
        val (clientIp, dns) = tunconfAddresses()
        settleServerRule(newProcess = false, clientIp, dns)
    }

    /** B5b: «Правила сервера | Свои правила» of the run's profile, from the one observer of it ([initObservers]). */
    internal fun chooseOwnRules(own: Boolean) {
        synchronized(routingPushLock) {
            if (ownChosen == own) return
            ownChosen = own
        }
        if (!running.value) return
        val (clientIp, dns) = tunconfAddresses()
        settleServerRule(newProcess = false, clientIp, dns)
    }

    /** The client address and the DNS of the connect line in force (empty when there is none). */
    private fun tunconfAddresses(): Pair<String, String> {
        val parts = config.value?.takeIf { it.startsWith("TUNCONF:") }?.substring("TUNCONF:".length)?.split(":")
        return parts?.getOrNull(0)?.trim().orEmpty() to parts?.getOrNull(1)?.trim().orEmpty()
    }

    /**
     * What is in force ([ruleInForce]: the server's rule unless «Свои правила» is chosen, a forced one always) — computed here, under the lock, from both
     * inputs, so a push and a choice that race end on the last of each. A connect line ([newProcess]) is a new core
     * process, which starts with the start's routing: it is always told — the server's line, or the own rules when no rule
     * is in force; otherwise an unchanged rule does nothing. Then, as before: the M-55 line, and the VPN made again when
     * its inputs differ.
     */
    private fun settleServerRule(newProcess: Boolean, clientIp: String, dns: String) {
        val previousRule: ServerRoutingRule?
        val newServerRule: ServerRoutingRule?
        synchronized(routingPushLock) {
            previousRule = activeServerRoutingRule.value
            newServerRule = ruleInForce(sentRule, ownChosen, forcedAdditions)
            if (newServerRule == previousRule && !newProcess) return
            activeServerRoutingRule.value = newServerRule
            serverRoutingActive.value = (newServerRule != null)
            if (newServerRule != null) pushDomainRouting(newServerRule.toUpdate())
        }
        if (newServerRule == null && previousRule == null) {
            activeContext()?.let(::pushLocalRouting)
            return
        }

        activeContext()?.let { ctx ->
            if (newServerRule != null) {
                logEffectiveServerRouting(newServerRule)
                // the VPN's excludeRoutes come from ips/ipIsWhite too: a change there alone (App routing from the panel)
                // left stale routes until a reconnect
                if (vpnReady.value && vpnInputsDiffer(previousRule, newServerRule)) {
                    requestRoutingReload(ctx, clientIp, dns, "routing_changed")
                }
            } else if (previousRule != null) {
                activeScope.launch {
                    val store = SettingsStore(ctx, ProfileScope.Run)
                    // a rule that arrived again meanwhile has pushed and rebuilt for itself
                    if (!pushLocalUnlessServerRule(store.routingSnapshot.first().toUpdate())) return@launch
                    logEffectiveLocalRouting(store)
                    if (vpnReady.value) requestRoutingReload(ctx, clientIp, dns, "routing_cleared")
                }
            }
        }
    }

    private fun requestRoutingReload(ctx: Context, clientIp: String, dns: String, reason: String) {
        val reloadIntent = Intent(ctx, TunVpnService::class.java).apply {
            action = "RELOAD_ROUTING"
            stampVpnIntent(this, processIdentity?.generation ?: -1L)
            putExtra("client_ip", clientIp)
            putExtra("dns", dns)
            putExtra("reason", reason)
        }
        startTunVpnService(ctx, reloadIntent)
    }

    /** The whole domain and IP config to the core: the core replaces its config with each line (M-57). */
    internal fun pushDomainRouting(update: DomainRoutingUpdate) {
        val identity = processIdentity ?: return
        writeProcessCommand(identity, update.toCommand(), "domain_routing_err")
    }

    /** The local rules, read at once, to the core (no-op while a server rule is in force). */
    fun pushLocalRouting(ctx: Context) {
        if (serverRoutingActive.value) return
        activeScope.launch {
            val store = SettingsStore(ctx, ProfileScope.Run)
            if (pushLocalUnlessServerRule(store.routingSnapshot.first().toUpdate())) logEffectiveLocalRouting(store)
        }
    }

    /** The local rules to the core unless a server rule is in force by now; true if they were sent. */
    private fun pushLocalUnlessServerRule(update: DomainRoutingUpdate): Boolean = synchronized(routingPushLock) {
        if (serverRoutingActive.value) return false
        pushDomainRouting(update)
        true
    }

    /** M-55: one line naming the rule in force; the key keeps one entry, replaced on each change. */
    private fun logEffectiveServerRouting(rule: ServerRoutingRule) {
        updateLog(
            "routing_effective",
            describeEffectiveRouting(
                source = "сервер",
                appsWhite = rule.isWhite,
                apps = rule.packages.size,
                domainsWhite = rule.domainsIsWhite,
                domains = rule.domains.size,
                template = rule.templateDomains,
                ipsWhite = rule.ipIsWhite,
                ips = rule.ips.size,
            ),
            26,
            level = LogLevel.NET,
        )
    }

    private suspend fun logEffectiveLocalRouting(store: SettingsStore) {
        val routing = store.routingSnapshot.first()
        // «Все с VPN» (M-59) reads as a blacklist with nothing in it: «приложения — все с VPN» (review F3)
        val allApps = store.appRoutingAll.first()
        val appsWhite = !allApps && store.isWhitelist.first()
        val apps = if (allApps) 0 else (if (appsWhite) store.whitelistApps.first() else store.excludedApps.first())
            .split(",").count { it.isNotBlank() && it !in VpnPlan.DIRECT_PACKAGES }
        fun count(list: String) = list.split(",").count { it.isNotBlank() }
        updateLog(
            "routing_effective",
            describeEffectiveRouting(
                source = "свои",
                appsWhite = appsWhite,
                apps = apps,
                domainsWhite = routing.domainIsWhitelist,
                domains = count(routing.activeDomains),
                template = routing.useTemplate,
                ipsWhite = routing.ipIsWhitelist,
                ips = count(routing.activeIps),
            ),
            26,
            level = LogLevel.NET,
        )
    }

    /**
     * The core's `VK_TOKEN_NEEDED` (plan VK-ACCOUNT-ENTRY §2.1): VK called its token stale. A web token minted now from the
     * run's account's cookies goes back on stdin (`VK_TOKEN:` + base64 of `{"token": …}`); a pasted token has nothing
     * fresher, and an account whose web session ended (marked refused) none: an empty answer, and the core says the
     * account is refused. A mint that got no answer sends nothing: the core takes its 20 s as a failure that may pass.
     */
    private suspend fun answerTokenNeeded(identity: ProcessIdentity) {
        val params = currentParams ?: return
        val context = activeContext() ?: return
        val store = activeSettingsStore ?: SettingsStore(context, ProfileScope.Run)
        val first = params.vkAccessToken.isBlank()
        val answer = tokenNeededAnswer(store, params.vkAccount, first) { reason ->
            updateProcessLog(identity, "vk_token_refresh", "[VK] Свежий токен не получен: $reason", 60, true)
        } ?: return
        // the run's own from here: its restarts start on the account with it (a stale one is renewed as always)
        if (first && answer.token.isNotBlank()) currentParams = currentParams?.copy(vkAccessToken = answer.token, vkAccount = answer.key)
        writeProcessCommand(identity, answer.line, "vk_token_write_err")
    }

    private fun writeCaptchaResult(result: String, identity: ProcessIdentity) {
        writeProcessCommand(identity, "CAPTCHA_RESULT|$result", "captcha_write_err")
    }

    /** Card p3-ssh-via-vpn: [command] to the core of a connected VPN (at rest too); false when none is connected. */
    internal fun askConnected(command: String): Boolean {
        val identity = processIdentity ?: return false
        return currentConnectionState() is ConnectionState.Connected && writeProcessCommand(identity, command, "dial_command_error")
    }

    private fun writeProcessCommand(
        identity: ProcessIdentity,
        command: String,
        errorKey: String,
    ): Boolean {
        if (!isCurrent(identity) || !identity.process.isAlive) return false
        return try {
            synchronized(identity.inputLock) {
                identity.process.outputStream.write("$command\n".toByteArray(Charsets.UTF_8))
                identity.process.outputStream.flush()
            }
            true
        } catch (e: Exception) {
            updateProcessLog(identity, errorKey, "Ошибка записи в Rust: ${e.message}", 200, true)
            false
        }
    }

    /** «Очистить» on «Логи». */
    fun clearLogs() {
        LogBook.app.clear()
        if (!running.value) {
            activeWorkers.value = 0
        }
    }

    fun startCooldown(millis: Long) {
        cooldownJob?.cancel()
        cooldownActive.value = true
        cooldownJob = scope.launch(Dispatchers.Main) {
            delay(millis)
            cooldownActive.value = false
        }
    }

    private fun Throwable.readableMessage(): String {
        val text = message ?: localizedMessage
        return if (text.isNullOrBlank()) this::class.java.simpleName else "${this::class.java.simpleName}: $text"
    }
}

data class TunnelParams(
    val peer: String,
    val vkHashes: String,
    val secondaryVkHash: String = "",
    val workersPerHash: Int,
    val port: Int,
    val sni: String = "",
    val connectionPassword: String = "",
    val protocol: String = "udp",
    val vkAuthMode: String = "vkcalls",
    val captchaMode: String = "auto",
    val captchaSolveMethod: String = "auto",
    val fingerprint: String = CsqttConstants.Tunnel.DEFAULT_FINGERPRINT,
    val clientIds: String = CsqttConstants.Tunnel.DEFAULT_CLIENT_IDS,
    val obfsMode: String = CsqttConstants.Tunnel.DEFAULT_OBFS_MODE,
    val turnTransport: String = CsqttConstants.Tunnel.DEFAULT_TURN_TRANSPORT,
    val dpiSplit: DpiSplitMode = DpiSplitMode.OFF,
    val srtpMode: String = CsqttConstants.SrtpMode.DEFAULT,
    val generationId: Long = 0,
    val sessionSalt: String = "",
    val allowHashRedistribution: Boolean = false,
    val vkHashMode: String = CsqttConstants.VkAutoHash.MODE_MANUAL,
    // The VK token this run's core starts with (card p3-vk-account-entry: both ways run on the phone's account): a web
    // token minted at the start, or a pasted one. The core asks for a fresher one when VK calls it stale (VK_TOKEN_NEEDED)
    val vkAccessToken: String = "",
    // The run's VK account: its key in the phone's list, what a fresh token is minted for and what RunKeeps names (a web
    // token lives 15 minutes and names no account for long). Under «Авто» the selected one's key, its token asked only
    // when the run moves to it (card p3-teams-guests)
    val vkAccount: String = "",
    // «Авторизация» the core is started with (`-vk-identity`, card p3-teams-guests): VkIdentity's stored value; a run
    // that moved from the guest to the account goes on as `account` (its restarts too: the switch is the run's)
    val vkIdentity: String = VkIdentity.Account.stored,
    // «Провайдер» (`-provider`, card p3-dion): the main call provider of «По ссылкам»; the other is the reserve
    val provider: String = Provider.VK,
    /** Card p3-dion (the verify's V4): the app moved this run to Dion after VK's account path gave nothing (K5). */
    val providerMoved: Boolean = false,
    /** Card p3-dion-account (§20.4): the run's own Dion room died once and was made again — a second death runs VK alone. */
    val roomRemade: Boolean = false,
    // «Потоки на хеш» of «По хешам»: the core opens this many streams on every hash it is given
    val streamsPerHash: Int = CsqttConstants.Tunnel.STREAMS_PER_HASH_DEFAULT,
    // the owner's «Потоки» in place of both counts (card p3-controls-app): the run's total, 0 — «Динамически»; null — the user's
    val ownerStreams: Int? = null,
    // «Динамически»'s top (card p3-dynamic-streams, review F8): 20, or the profile's subscription power below it
    val dynamicTop: Int = CsqttConstants.Tunnel.DYNAMIC_TOP,
    val customTurnIps: String = "",
    val domainRoutingEnabled: Boolean = false,
    val domainIsWhitelist: Boolean = false,
    val templateDomains: Boolean = false,
    val directDomains: String = "",
    val ipRoutingEnabled: Boolean = false,
    val ipIsWhitelist: Boolean = false,
    val directIps: String = "",
    // «С сервера» (card p3-vk-server-calls): the TURN logins the phone kept of this server (its JSON; "" for none), the
    // core's bootstrap; it asks the server's tunnel port itself when they do not cover the run
    val serverLogins: String = "",
    // D6: this run is «Свой звонок» on the phone's account because «С сервера» got no logins (the server unreachable from
    // this network, or it answered without them); the stored way stays «С сервера»
    val serverFallback: Boolean = false,
    // card p3-small-262: what that run was as «С сервера», and why the server gave it nothing
    val beforeFallback: BeforeFallback? = null,
    // D2 (card p3-dtls-password-binding): this server and password had a session with keys bound to the password before
    // (BoundServers): the core never sends the password under a handshake's own keys (`-require-bind`)
    val serverBinds: Boolean = false,
    // «Только прокси» (card p3-proxy-run): the core opens this port in place of the VPN interface; null — the VPN mode
    val proxy: ProxyAccess? = null,
)

/**
 * Card p3-rtcp-idle-like-call (A1): what the service's screen receiver reported last; `null` while it reported nothing —
 * not registered, or no service — and then the core hears nothing and its rest traffic stays off, the side that never
 * keeps a phone awake.
 */
internal class ScreenWord {
    @Volatile
    var reported: Boolean? = null

    /** The command the screen's last word is for the core. */
    fun command(): String? = reported?.let { on -> if (on) "WAKE" else "DIM" }

    /** For a core just started (its rest traffic off): only an «on» is news to it. */
    fun atStart(): String? = if (reported == true) "WAKE" else null
}

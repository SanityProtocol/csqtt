package com.csqtt.client

import kotlinx.coroutines.flow.first

/**
 * What a profile's run starts with, as the store holds it — the restore's reading (a resume, the system's restart, a
 * switch), moved here so that card B9's ping of a profile reads it the same way. [Ready]: the run's parameters. [Refused]:
 * the start's own words — the line «Логи» get ([log]) and the stop's cause ([cause]).
 */
internal sealed interface StoredRun {
    data class Ready(val params: TunnelParams) : StoredRun

    data class Refused(val log: String, val cause: String) : StoredRun
}

/**
 * [store]'s profile as a run of it would start ([source] and [read] read of it, [generation] and [salt] the run's). The
 * account's token is minted here, as a start mints it ([resolveFor]); nothing else is written.
 */
internal suspend fun storedRunParams(
    store: SettingsStore,
    source: ConnectionSource,
    read: RunRead,
    generation: Long,
    salt: String,
): StoredRun {
    val settings = read.settings
    // «Звонки VK», as a START reads it: the way the profile holds
    val access = VkAccess.of(read.hashMode, sanitizeVkAuthMode(settings.vkAuthMode))
    // card p3-teams-links, p3-dion: what the links the restore carries hold, with the run's «Провайдер»
    val held = Held.of(source.hashes, settings.provider)
    val workersPerHash = WorkerCountPolicy.normalize(
        settings.workersPerHash,
        maximum = WorkerCountPolicy.maximum(access != VkAccess.Hashes || access.teamsRun(read.identity, held)),
    )
    // who enters is the connection's «Авторизация» (card p3-teams-guests), as a START reads it
    val identity = read.identity
    // card p3-dion-account (§20.6 P2): as a START, the phone's room where its Dion is in an own call
    val own = if (access == VkAccess.Around) ownStart(store, settings.provider, identity) else null
    val guestCannotJoin = access.guestCannotJoin(identity, held)
    val resolution = if (guestCannotJoin) {
        AccountResolution.Failed(null, StopCause.GUEST_NO_LINKS)
    } else {
        resolveFor(store, access, identity, source.hashes, own?.held ?: held)
    }
    val restored = resolution as? AccountResolution.Ok
    val routing = store.routingSnapshot.first()   // M-57: one read, the same rule as every push

    val params = TunnelParams(
        peer = source.peer,
        vkHashes = own?.room ?: restored?.hashes.orEmpty(),
        secondaryVkHash = settings.secondaryVkHash,
        workersPerHash = workersPerHash,
        dynamicTop = store.dynamicTopOf(read.profile),
        port = 0,
        sni = settings.sni,
        connectionPassword = source.password,
        obfsMode = settings.obfsMode,
        turnTransport = settings.turnTransport,
        dpiSplit = settings.dpiSplit,
        srtpMode = sanitizeSrtpMode(settings.srtpMode),
        customTurnIps = settings.customTurnIps,
        vkAuthMode = access.authMode,
        captchaMode = sanitizeCaptchaMode(settings.captchaMode),
        captchaSolveMethod = settings.captchaSolveMethod,
        fingerprint = settings.fingerprint,
        clientIds = settings.clientIds,
        generationId = generation,
        sessionSalt = salt,
        allowHashRedistribution = access != VkAccess.Hashes,
        vkHashMode = access.hashMode,
        vkAccessToken = restored?.token.orEmpty(),
        vkAccount = restored?.key.orEmpty(),
        vkIdentity = access.coreIdentity(identity, held),
        provider = own?.providers?.main ?: settings.provider,
        streamsPerHash = settings.streamsPerHash,
        ownerStreams = settings.ownerStreams,
        serverLogins = if (access == VkAccess.Server) store.serverLogins(source.peer, source.password) else "",
        serverBinds = store.serverBinds(source.peer, source.password),
        domainRoutingEnabled = routing.hasDomainRules,
        domainIsWhitelist = routing.domainIsWhitelist,
        templateDomains = routing.useTemplate,
        directDomains = routing.activeDomains,
        ipRoutingEnabled = routing.hasIpRules,
        ipIsWhitelist = routing.ipIsWhitelist,
        directIps = routing.activeIps,
        proxy = read.proxy,
    )
    if (
        params.peer.isNotEmpty() && restored != null &&
        (
            params.vkHashes.isNotEmpty() ||
                params.vkHashMode == CsqttConstants.VkAutoHash.MODE_AUTO_JS ||
                params.vkHashMode == CsqttConstants.VkAutoHash.MODE_SERVER
        )
    ) {
        return StoredRun.Ready(params)
    }
    return when {
        guestCannotJoin -> StoredRun.Refused("[СТОП] ${StopCause.GUEST_NO_LINKS}", StopCause.GUEST_NO_LINKS)
        resolution is AccountResolution.Failed -> StoredRun.Refused(
            resolution.refusal?.logLine ?: "[ERR] Звонки: аккаунт VK не ответил${resolution.reason?.let { " · $it" }.orEmpty()}",
            StopCause.vkCallsNotCreated(resolution.refusal),
        )
        else -> StoredRun.Refused("[ПОДКЛЮЧЕНИЕ] В ссылке и настройках нет действующих ссылок VK.", StopCause.NO_HASHES)
    }
}

/**
 * What a run of [access] under [identity] takes of the phone's VK account ([VkAccess.accountNeed], the one rule): a
 * fresh token where it is required; for «Авто»'s reserve the selected account's key alone — its first token is asked
 * when the run moves to it (`VK_TOKEN_NEEDED`), none is sent at the start; nothing for a guest or «С сервера».
 */
internal suspend fun resolveFor(store: SettingsStore, access: VkAccess, identity: VkIdentity, hashes: String, held: Held): AccountResolution {
    // card p3-teams-links: «По ссылкам» gives the core the links its «Авторизация» uses — the guest's VK Teams links,
    // the account's VK hashes, both under «Авто» (CallLinks.forIdentity) — whatever the account's part
    val links = if (access == VkAccess.Hashes) CallLinks.forIdentity(CallLinks.split(hashes), identity).joinToString(",") else ""
    return when (access.accountNeed(identity, held)) {
        // card p3-dion: with a Dion room the start mints nothing — the core asks the first token when it takes VK's
        // account path, and a refusal moves the run to Dion instead of stopping it (the review's F4)
        // card p3-dion-account: nor under «Свой звонок» with the phone's Dion in the run (VkAccess.needsAccount)
        AccountNeed.Required -> if (access.needsAccount(identity, held)) {
            resolveAccount(store, access, if (access == VkAccess.Hashes) links else hashes)
        } else {
            AccountResolution.Ok(links, store.vkSelectedAccount.first(), "")
        }
        AccountNeed.Reserve -> AccountResolution.Ok(links, store.vkSelectedAccount.first(), "")
        AccountNeed.None -> AccountResolution.Ok(links, "", "")
    }
}

/** «Свой звонок»'s start (card p3-dion-account): its providers, the phone's room ("" for none) and what it holds. */
internal class OwnStart(val providers: OwnProviders, val room: String, val held: Held)

/**
 * «Свой звонок»'s providers for a start (card p3-dion-account, plan CALL-PROVIDERS §20.4, §20.6 P1 P2): [ownCall] over
 * the profile's «Провайдер», its «Авторизация» and the phone's two accounts; with Dion in the run (the main or the
 * reserve) the selected account's room — kept, or made now within 15 s. A room that cannot be made leaves VK alone,
 * «Логи» says so; nothing stops. A START's, a restore's and card B9's ping of a profile.
 */
internal suspend fun ownStart(store: SettingsStore, provider: String, identity: VkIdentity): OwnStart {
    val vkSelected = store.vkAccessToken.first().isNotBlank()
    var providers = ownCall(provider, identity, vkSelected, store.dionUsableNow())
    var room = ""
    if (providers.dion) {
        room = DionSession.roomForStart(store.dionKeep())
        if (room.isEmpty()) {
            TunnelManager.updateLog("dion_no_room", "[DION] Комнату Dion не создать — звонок через VK", 30, false)
            providers = ownCall(provider, identity, vkSelected, dionUsable = false)
        }
    }
    return OwnStart(providers, room, providers.held(vkSelected, identity))
}

/**
 * The account a run of [access] enters its calls with: the phone's selected one — a fresh web token minted from its
 * cookies, or its pasted token (SettingsStore.freshVkToken), or with no answer to the mint the last token it holds
 * ([AccountResolution.of]) — and for «По хешам» the [hashes] as they are. With none selected, or one whose web session
 * ended, the start says which (VkRefusal) and VK is not asked for calls.
 */
private suspend fun resolveAccount(store: SettingsStore, access: VkAccess, hashes: String): AccountResolution {
    val key = store.vkSelectedAccount.first()
    val fresh = store.freshVkToken(key)
    val held = if (fresh is SettingsStore.FreshToken.Unavailable) store.vkAccountToken(key) else ""
    return AccountResolution.of(access, hashes, key, fresh, held)
}


internal fun sanitizeCaptchaMode(mode: String?): String {
    return when (mode?.lowercase()) {
        "auto" -> "auto"
        "rjs" -> "rjs"
        "wv" -> "wv"
        else -> "auto"
    }
}

internal fun sanitizeVkAuthMode(mode: String?): String {
    return when (mode?.lowercase()) {
        CsqttConstants.VkAuth.MODE_AUTO_JS -> CsqttConstants.VkAuth.MODE_AUTO_JS
        CsqttConstants.VkAuth.MODE_SERVER -> CsqttConstants.VkAuth.MODE_SERVER
        else -> CsqttConstants.VkAuth.MODE_ACCOUNT
    }
}

internal fun sanitizeSrtpMode(mode: String?): String {
    return when (mode?.lowercase()) {
        CsqttConstants.SrtpMode.WRAP -> CsqttConstants.SrtpMode.WRAP
        else -> CsqttConstants.SrtpMode.DTLS
    }
}


/** The answer to a core's `VK_TOKEN_NEEDED`: the account's [key], its [token] ("" says the account is refused) and the [line] for stdin. */
internal class TokenAnswer(val key: String, val token: String) {
    val line: String
        get() = "VK_TOKEN:" + base64(org.json.JSONObject().put("token", token).toString())
}

/**
 * What a core's `VK_TOKEN_NEEDED` gets (plan VK-ACCOUNT-ENTRY §2.1), for a run and for card B9's ping of a profile alike:
 * a web token minted now for [account]; a pasted token has nothing fresher, and an account whose web session ended none
 * (""). [first]: the run started with no token — «Авто» (card p3-teams-guests) moving to the account, a run holding a Dion
 * room — and asks for its first one: the account the phone has selected now, and a pasted token is the account's own.
 * Null: nothing is sent — a mint with no answer and no token held ([unavailable] hears why); the core asks again.
 */
internal suspend fun tokenNeededAnswer(
    store: SettingsStore,
    account: String,
    first: Boolean,
    unavailable: (String) -> Unit,
): TokenAnswer? {
    // none selected answers "" and the run ends with the guest path's reason
    val key = if (first) runCatching { store.vkSelectedAccount.first() }.getOrDefault(account) else account
    val token = when (val fresh = runCatching { store.freshVkToken(key) }.getOrNull()) {
        is SettingsStore.FreshToken.Minted -> fresh.token
        is SettingsStore.FreshToken.Held -> if (first) fresh.token else ""
        is SettingsStore.FreshToken.Refused -> ""
        is SettingsStore.FreshToken.Unavailable -> {
            unavailable(fresh.reason)
            // a first token the mint could not get: the last the phone holds, else nothing — the core asks again
            val held = if (first && key.isNotBlank()) runCatching { store.vkAccountToken(key) }.getOrDefault("") else ""
            if (held.isBlank()) return null
            held
        }
        null -> return null
    }
    return TokenAnswer(key, token)
}

/**
 * The run enters VK as the phone's account, or may (card p3-vk-account-entry): its core reads the account's token and the
 * install's device id first on stdin ([accountBootstrapLine]) — a guest run's with no token, and «Авто»'s none yet: its
 * first is asked when the run moves to the account. «С сервера» never: its core reads the server's logins instead.
 */
internal fun coreAccountRun(params: TunnelParams): Boolean =
    params.vkHashMode != CsqttConstants.VkAutoHash.MODE_SERVER &&
        (params.vkHashMode == CsqttConstants.VkAutoHash.MODE_AUTO_JS || coreAuthMode(params) == CsqttConstants.VkAuth.MODE_ACCOUNT)

internal fun accountBootstrapLine(token: String, deviceId: String): String =
    "VK_JS_BOOTSTRAP:" + base64(org.json.JSONObject().put("token", token).put("device_id", deviceId).toString())

/** «С сервера»: the logins the phone kept (none: an empty value), the core's first stdin line as the account's bootstrap is. */
internal fun serverLoginsBootstrapLine(logins: String): String =
    "TURN_LOGINS_BOOTSTRAP:" + logins.takeIf { it.isNotBlank() }?.let(::base64).orEmpty()

/**
 * «С сервера» whose core got no logins (D6), going on as «Свой звонок» on [account] ([RunKeeps.serverCallsExit]): what the
 * run restarts with — and card B9's ping of the profile. [token]: the account's where it enters at once, else "".
 */
internal fun serverFallbackParams(params: TunnelParams, account: String, token: String): TunnelParams = params.copy(
    vkHashMode = CsqttConstants.VkAutoHash.MODE_AUTO_JS,
    vkAuthMode = CsqttConstants.VkAuth.MODE_AUTO_JS,
    vkHashes = "",
    vkAccount = account,
    vkAccessToken = token,
    serverFallback = true,
)

/**
 * Whether the server's logins this run's core says (`TURN_LOGINS`) are kept for the next start: «С сервера»'s, and those of a
 * «С сервера» run that goes on as «Свой звонок» (card p3-from-server-start) — it reaches the server through VK's relay, so
 * the next start is «С сервера» again. Never a run of a user who chose «Свой звонок»: its core announces nothing.
 */
internal fun keepsServerLogins(params: TunnelParams): Boolean =
    params.vkHashMode == CsqttConstants.VkAutoHash.MODE_SERVER || params.serverFallback

/** Base64 of [text]'s UTF-8, on one line: what the core's stdin lines carry (android.util.Base64's NO_WRAP is the same). */
private fun base64(text: String): String = java.util.Base64.getEncoder().encodeToString(text.toByteArray(Charsets.UTF_8))

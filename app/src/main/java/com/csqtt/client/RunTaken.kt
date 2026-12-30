package com.csqtt.client

import android.content.Intent

/*
 * Card p3-apply-bar (the operator, 2026-11-28: «Bar with «Переподключить»», then «That bar - for every change that
 * require a reconnect»). A run takes its settings when it starts and keeps them: the core's command line is made once,
 * and the restarts the run makes itself start from the same values (RunKeeps). So a setting changed while the tunnel
 * is on is for the next connection — and a control that changes and shows nothing is read as applied. For the screens
 * to say so at the moment of the change, whichever screen made it, a run keeps what its start read of the user's
 * stored values (RunRead), and what is stored now is compared with it (RunPending).
 *
 * What the app or the server writes into a running profile is no change of the user's and never counts: the hashes the
 * server sends and what a hash check found are not compared at all; a token VK refused is told from a picked one
 * (RunPending.of); a subscription's refresh of the node the tunnel is on moves the record with it (RunRead.following).
 */

/** A profile's connection as its user set it, before anything is resolved from it. */
internal data class SourceRead(
    val linkMode: Boolean = false,
    /** The own server: its address and port as the two fields hold them, and its connection password. */
    val address: String = "",
    val port: Int = 0,
    val password: String = "",
    /** A participant's profile: the link, which holds the server and the password. */
    val link: String = "",
    /** The profile's own hashes, each once, in the order they are kept. */
    val ownHashes: List<String> = emptyList(),
    /** The owner's hashes the participant took out. */
    val removedOwner: Set<String> = emptySet(),
    /**
     * Card p3-teams-links, p3-dion: what the profile holds for a run (the server's set as last sent, less what was taken
     * out, and its own; its «Провайдер») — what «Авторизация»'s rules read ([VkAccess.coreIdentity]). Read with the rest;
     * never a change of its own (no [RunKey] compares it: a server's push is not the user's change).
     */
    val held: Held = Held(),
)

/**
 * What a start read of its profile: the user's own values, as stored. One reading fills it at a start
 * (SettingsStore.runRead) and the same reading, made now, is what it is compared with — so the two sides are told
 * apart by a change of the store alone, never by how each was read.
 */
internal data class RunRead(
    val profile: Int,
    val source: SourceRead,
    val settings: TunnelStartSettings,
    /** The hash mode as stored: with the settings' creds mode, the profile's way of «Звонки VK» ([access]). */
    val hashMode: String,
    /** The TURN subnet picked and how many of its addresses, for the row that says them; [settings] holds the addresses. */
    val turnSubnet: String = "",
    val turnLimit: String = "",
    /** «Только прокси», the phone's own (card p3-proxy-run); null: the VPN mode. */
    val proxy: ProxyAccess? = null,
) {
    /** «Звонки» as stored: the way the two mode keys are. */
    val access: VkAccess get() = VkAccess.of(hashMode, settings.vkAuthMode)

    /** «Авторизация» as stored (card p3-teams-guests). */
    val identity: VkIdentity get() = VkIdentity.of(settings.vkIdentity)

    /**
     * The record after a subscription's refresh rewrote the node the tunnel is on ([before], [now]: the profile as the
     * store held it before the refresh and holds it after). What the refresh wrote is the subscription's doing, not a
     * change the user made, so the record takes it: the connection — the link as served, and for a slot of an older
     * build made a link's, all of it — the streams the node's power allows, and the way to VK its server names, which a
     * profile the user did not pick one for follows (D10, card p3-teams-guests; the review's N3); a refresh writes
     * nothing else a run keeps (SettingsStore.writeSubscriptionNode). Value by value, and only where nothing of the user's waited: one
     * the user had changed (stored before the refresh, and not what the run took) still waits after it, whatever the
     * refresh made of it.
     */
    fun following(before: RunRead, now: RunRead): RunRead {
        fun <T> moved(mine: T, was: T, becomes: T): T = if (mine == was) becomes else mine
        val a = source
        val b = before.source
        val c = now.source
        return copy(
            source = a.copy(
                linkMode = moved(a.linkMode, b.linkMode, c.linkMode),
                address = moved(a.address, b.address, c.address),
                port = moved(a.port, b.port, c.port),
                password = moved(a.password, b.password, c.password),
                link = moved(a.link, b.link, c.link),
                ownHashes = moved(a.ownHashes, b.ownHashes, c.ownHashes),
                removedOwner = moved(a.removedOwner, b.removedOwner, c.removedOwner),
            ),
            settings = settings.copy(
                workersPerHash = moved(settings.workersPerHash, before.settings.workersPerHash, now.settings.workersPerHash),
                vkAuthMode = moved(settings.vkAuthMode, before.settings.vkAuthMode, now.settings.vkAuthMode),
                // card p3-controls-app: the server's provider, by a push or a subscription's refresh, and the owner's fixing of it
                provider = moved(settings.provider, before.settings.provider, now.settings.provider),
            ),
            hashMode = moved(hashMode, before.hashMode, now.hashMode),
        )
    }
}

/** A run and what it took: [read] of its profile, and of its parameters what a comparison and a screen need. */
internal data class RunTaken(
    val read: RunRead,
    /** The way to VK the run is on: the profile's as its start read it. */
    val access: VkAccess,
    /** The key of the VK account the run is on NOW, "" for none: RunKeeps moves it when VK refuses one. */
    val account: String,
    /** The owner's «Потоки» as this run's control counts them — on a link or in all ([OwnerStreams]); null — the user's. */
    val ownerStreams: Int? = null,
) {
    companion object {
        fun of(read: RunRead, params: TunnelParams): RunTaken = RunTaken(
            read = read,
            access = VkAccess.of(params.vkHashMode, coreAuthMode(params)),
            // the account only while the run enters as it: a guest run of «Авто» holds the selected key for its reserve,
            // and names it once the core says it moved (VK_IDENTITY, card p3-teams-guests)
            account = params.vkAccount.takeIf { VkIdentity.of(params.vkIdentity) == VkIdentity.Account }.orEmpty(),
            ownerStreams = params.ownerStreams?.let { total ->
                when {
                    coreByLinks(params) -> corePerLink(params)
                    WorkerCountPolicy.dynamic(total) -> total
                    else -> coreStreams(params)
                }
            },
        )
    }
}

/** What of a run's settings can wait for a reconnect: one for each control that says «Сейчас: …», and the rest. */
internal enum class RunKey {
    ADDRESS, PORT, PASSWORD, LINK, OWN_HASHES, OWNER_HASHES, ACCESS, IDENTITY, ACCOUNT,
    /** «Провайдер» of «По ссылкам» (card p3-dion): the core takes it at its start. */
    PROVIDER,
    CAPTCHA_MODE, CAPTCHA_SOLVE, SRTP, TRANSPORT, DPI, STREAMS, FINGERPRINT, TURN,
    /** «Только прокси» turned, or its port or password another. */
    PROXY,
    /** A value the core takes that no control sets (a config import can): the bar alone. */
    OTHER,
}

internal object RunPending {
    /**
     * What is stored [now] for the run's profile that the run did not take: each is for the next connection. Compared
     * as stored, value by value. Not compared, on purpose: the second hash, the SNI and the protocol (a start carries
     * them and nothing reads them); the hashes the server sent and what a check found of a hash (the app's and the
     * server's own writes).
     *
     * The VK account ([nowAccount]: the key of the phone's selected one now) waits only when another one is selected: a
     * blank one is none selected — VK refused the one that was — and the same one is what the run already has, also
     * after it moved to it by itself (RunKeeps). Both ways run on the phone's account (card p3-vk-account-entry).
     */
    fun of(taken: RunTaken, now: RunRead, nowAccount: String): Set<RunKey> {
        val was = taken.read
        val keys = mutableSetOf<RunKey>()
        fun differs(key: RunKey, differs: Boolean) {
            if (differs) keys += key
        }
        val a = was.source
        val b = now.source
        if (a.linkMode != b.linkMode) {
            // the profile became the other kind (a config import): the connection as a whole is another
            keys += if (b.linkMode) RunKey.LINK else RunKey.ADDRESS
        } else if (b.linkMode) {
            differs(RunKey.LINK, a.link != b.link)
            differs(RunKey.OWNER_HASHES, a.removedOwner != b.removedOwner)
        } else {
            differs(RunKey.ADDRESS, a.address != b.address)
            differs(RunKey.PORT, a.port != b.port)
            differs(RunKey.PASSWORD, a.password != b.password)
        }
        differs(RunKey.OWN_HASHES, a.ownHashes != b.ownHashes)
        // «Звонки VK»: one field, so one thing that waits — the way, whichever of its two keys moved
        differs(RunKey.ACCESS, was.access != now.access)
        // «Авторизация» (card p3-teams-guests): what the core is started with of it — «По ссылкам» enters as the account
        // under «Авто» and «Аккаунт VK» alike, so that change waits for nothing (the review's N7); a change to a pair that
        // cannot start («По ссылкам» + «Без входа», T6) waits, the next start being refused (the verify's V1)
        differs(
            RunKey.IDENTITY,
            was.identity != now.identity && (
                now.access.guestCannotJoin(now.identity, b.held) ||
                    was.access.coreIdentity(was.identity, a.held) != now.access.coreIdentity(now.identity, b.held)
                ),
        )

        val s = was.settings
        val t = now.settings
        // «Провайдер» (card p3-dion): read by a «По ссылкам» run alone, so only there a change waits
        differs(RunKey.PROVIDER, now.access == VkAccess.Hashes && s.provider != t.provider)
        differs(RunKey.CAPTCHA_MODE, s.captchaMode != t.captchaMode)
        differs(RunKey.CAPTCHA_SOLVE, s.captchaSolveMethod != t.captchaSolveMethod)
        differs(RunKey.SRTP, s.srtpMode != t.srtpMode)
        differs(RunKey.TRANSPORT, s.turnTransport != t.turnTransport)
        differs(RunKey.DPI, dpiInUse(s.turnTransport, s.dpiSplit) != dpiInUse(t.turnTransport, t.dpiSplit))
        // the slider of the way the run took: «Потоки на хеш» in «По хешам», the total in «Свой звонок» — and in a «По ссылкам»
        // run as a guest in VK Teams links (card p3-teams-links, D23; the review's F3)
        differs(
            RunKey.STREAMS,
            if (was.access == VkAccess.Hashes && !was.access.teamsRun(was.identity, a.held)) {
                s.streamsPerHash != t.streamsPerHash
            } else {
                s.workersPerHash != t.workersPerHash
            },
        )
        differs(RunKey.FINGERPRINT, s.fingerprint != t.fingerprint)
        differs(RunKey.TURN, s.customTurnIps != t.customTurnIps)
        differs(RunKey.OTHER, s.obfsMode != t.obfsMode || s.clientIds != t.clientIds)

        differs(RunKey.PROXY, was.proxy != now.proxy)

        // the phone's account waits only when the run entered as it (its record names it — RunTaken.of, VK_IDENTITY): a
        // run of «С сервера», a guest's and «Авто»'s before it moved never take the selected account, so no selection is a
        // change for them (the operator's report, 2026-12-08: a «С сервера» run's bar that never went)
        differs(RunKey.ACCOUNT, taken.account.isNotBlank() && nowAccount.isNotBlank() && nowAccount != taken.account)
        return keys
    }

    /** The DPI level a transport runs with: the split is TCP's, so over UDP whatever is stored is off. */
    fun dpiInUse(transport: String, dpi: DpiSplitMode): DpiSplitMode = if (DpiSplitMode.isAvailable(transport)) dpi else DpiSplitMode.OFF
}

/** The creds mode the core is started in: «Свой звонок» needs its own hash mode, without it the calls are the plain ones. */
internal fun coreAuthMode(params: TunnelParams): String {
    val jsHashMode = params.vkHashMode == CsqttConstants.VkAutoHash.MODE_AUTO_JS
    val jsAuthMode = params.vkAuthMode == CsqttConstants.VkAuth.MODE_AUTO_JS
    return if (jsAuthMode && !jsHashMode) CsqttConstants.VkAuth.MODE_CALLS else params.vkAuthMode
}

/**
 * «Логи», under each «Подключение #N»: what the connection started with — the transport, the DPI level with TCP, the
 * [streams] the core is asked for, SRTP and the way to VK, as «Звонки VK» names it. The log of a phone could not say which transport a
 * connection ran on (the operator's second log, 2026-11-28).
 */
internal fun runStartLine(params: TunnelParams, streams: Int): String {
    val tcp = DpiSplitMode.isAvailable(params.turnTransport)
    val parts = mutableListOf(if (tcp) "TCP" else "UDP")
    if (tcp) {
        parts += "обход DPI: " + when (params.dpiSplit) {
            DpiSplitMode.OFF -> "выкл"
            DpiSplitMode.LIGHT -> "лёгкая"
            DpiSplitMode.MEDIUM -> "средняя"
            DpiSplitMode.HEAVY -> "тяжёлая"
        }
    }
    parts += if (coreDynamic(params)) "потоки: динамически, до $streams" else "потоки: $streams"
    parts += "SRTP: " + if (params.srtpMode == CsqttConstants.SrtpMode.WRAP) "WRAP-SRTP" else "DTLS-SRTP"
    val access = VkAccess.of(params.vkHashMode, coreAuthMode(params))
    parts += "звонки: " + accessLogName(access)
    // card p3-dion (D35): «По ссылкам»'s provider, and its reserve when the run holds the reserve's links — said where Dion
    // is in it (main or reserve); a VK-only run's line stays as it was
    val held = Held.of(coreHashes(params), params.provider)
    val identity = VkIdentity.of(params.vkIdentity)
    if (access == VkAccess.Hashes) {
        // the main the core starts on (rule 2: Dion first with a room, or a room and nothing of VK's), its reserve where held
        val dion = held.dionMain(identity)
        val reserve = if (dion) held.vkHas(identity) else held.dion
        if (dion || reserve) parts += "провайдер: " + (if (dion) "Dion" else "VK") + if (reserve) ", запасной " + (if (dion) "VK" else "Dion") else ""
    } else if (coreOwnRoom(params)) {
        // card p3-dion-account (§20.6 P5): an own call with the phone's room — the main the app chose, the other its reserve
        // (VK under «Свой аккаунт» only with the phone's VK account)
        val dion = params.provider == Provider.DION
        val reserve = !dion || identity != VkIdentity.Account || params.vkAccount.isNotEmpty()
        parts += "провайдер: " + (if (dion) "Dion" else "VK") + if (reserve) ", запасной " + (if (dion) "VK" else "Dion") else ""
    }
    // card p3-teams-guests (D17): the «Авторизация» the run starts with; which identity it is on, the core says. A run with
    // nothing but Dion's rooms is a guest whatever is stored (card p3-dion, D4; the review's F9)
    if (access != VkAccess.Server) {
        parts += "авторизация: " + if (access == VkAccess.Hashes && held.dionOnly) "только гостем" else identityLogName(identity)
    }
    return "[ЗАПУСК] " + parts.joinToString(" · ")
}

private fun accessLogName(access: VkAccess): String = when (access) {
    VkAccess.Around -> "свой звонок"
    VkAccess.Hashes -> "по ссылкам"
    VkAccess.Server -> "с сервера"
}

private fun identityLogName(identity: VkIdentity): String = when (identity) {
    VkIdentity.Auto -> "авто"
    VkIdentity.Guest -> "без входа"
    VkIdentity.Account -> "свой аккаунт"
}

/**
 * «Логи» from the core's `VK_IDENTITY` (card p3-teams-guests; the operator, 2026-12-08, D17): «Вход: гость», or
 * «Вход: аккаунт id N» ([accountId]: the run's account's VK id, "" when the list does not say it), with why an «Авто» run
 * moved — never a token.
 */
internal fun vkIdentityLine(event: TunnelEventParser.Event.Identity, accountId: String, dion: Boolean = false): String {
    // card p3-dion (D35, logs.png; the review's F9): a guest of Dion's room is said as Dion's
    if (event.identity != "account") return if (dion) "[DION] Вход: гость Dion" else "[VK] Вход: гость"
    val why = when (event.reason) {
        "closed" -> " — VK не пустил гостя"
        "no_answer" -> " — из этой сети нет входа гостем"
        else -> ""
    }
    return "[VK] Вход: аккаунт" + accountId.takeIf { it.isNotBlank() }?.let { " id $it" }.orEmpty() + why
}

/**
 * «Логи», when the server of a link's run sends its hashes ([count] of them): they are stored for the next connection —
 * and a run of «Свой звонок» says that its way does not use them, as the card does (the review's F5 of p3-vk-access).
 */
internal fun ownerHashesLine(count: Int, run: TunnelParams?): String {
    val access = run?.let { VkAccess.of(it.vkHashMode, coreAuthMode(it)) }
    val what = when (access) {
        VkAccess.Around -> "свой звонок их не использует"
        // card p3-vk-server-calls: the server's logins, no hashes
        VkAccess.Server -> "«С сервера» их не использует"
        else -> "применятся при следующем подключении"
    }
    return "[СЕРВЕР] Новые ссылки на звонки с сервера: $count — $what"
}

/** The part of a start's record its intent carries beside the settings ([putTunnelSettings]) and the run's profile. */
private const val EXTRA_READ = "run_read"
private const val EXTRA_HASH_MODE = "run_hash_mode"
private const val EXTRA_LINK_MODE = "run_link_mode"
private const val EXTRA_ADDRESS = "run_address"
private const val EXTRA_PORT = "run_port"
private const val EXTRA_PASSWORD = "run_password"
private const val EXTRA_LINK = "run_link"
private const val EXTRA_OWN_HASHES = "run_own_hashes"
private const val EXTRA_REMOVED = "run_removed_hashes"
private const val EXTRA_TEAMS_HELD = "run_teams_held"
private const val EXTRA_VK_HELD = "run_vk_held"
private const val EXTRA_DION_HELD = "run_dion_held"
private const val EXTRA_DION_FIRST = "run_dion_first"
private const val EXTRA_TURN_SUBNET = "run_turn_subnet"
private const val EXTRA_TURN_LIMIT = "run_turn_limit"
private const val EXTRA_PROXY_PORT = "run_proxy_port"
private const val EXTRA_PROXY_PASSWORD = "run_proxy_password"

/** A START carries what it read: the service starts with these values and keeps them as the run's record. */
internal fun Intent.putRunRead(read: RunRead): Intent = apply {
    putTunnelSettings(read.settings)
    putExtra(CsqttConstants.General.EXTRA_RUN_PROFILE, read.profile)
    putExtra(EXTRA_READ, true)
    putExtra(EXTRA_HASH_MODE, read.hashMode)
    putExtra(EXTRA_LINK_MODE, read.source.linkMode)
    putExtra(EXTRA_ADDRESS, read.source.address)
    putExtra(EXTRA_PORT, read.source.port)
    putExtra(EXTRA_PASSWORD, read.source.password)
    putExtra(EXTRA_LINK, read.source.link)
    putExtra(EXTRA_OWN_HASHES, ArrayList(read.source.ownHashes))
    putExtra(EXTRA_REMOVED, ArrayList(read.source.removedOwner))
    putExtra(EXTRA_TEAMS_HELD, read.source.held.teams)
    putExtra(EXTRA_VK_HELD, read.source.held.vk)
    putExtra(EXTRA_DION_HELD, read.source.held.dion)
    putExtra(EXTRA_DION_FIRST, read.source.held.dionFirst)
    putExtra(EXTRA_TURN_SUBNET, read.turnSubnet)
    putExtra(EXTRA_TURN_LIMIT, read.turnLimit)
    read.proxy?.let {
        putExtra(EXTRA_PROXY_PORT, it.port)
        putExtra(EXTRA_PROXY_PASSWORD, it.password)
    }
}

/** The record a START carries; null for a START that carries none (one built by another build of the app). */
internal fun Intent.runRead(): RunRead? {
    if (!getBooleanExtra(EXTRA_READ, false)) return null
    return RunRead(
        profile = getIntExtra(CsqttConstants.General.EXTRA_RUN_PROFILE, -1),
        source = SourceRead(
            linkMode = getBooleanExtra(EXTRA_LINK_MODE, false),
            address = getStringExtra(EXTRA_ADDRESS).orEmpty(),
            port = getIntExtra(EXTRA_PORT, 0),
            password = getStringExtra(EXTRA_PASSWORD).orEmpty(),
            link = getStringExtra(EXTRA_LINK).orEmpty(),
            ownHashes = getStringArrayListExtra(EXTRA_OWN_HASHES).orEmpty(),
            removedOwner = getStringArrayListExtra(EXTRA_REMOVED).orEmpty().toSet(),
            held = Held(
                teams = getBooleanExtra(EXTRA_TEAMS_HELD, false),
                vk = getBooleanExtra(EXTRA_VK_HELD, true),
                dion = getBooleanExtra(EXTRA_DION_HELD, false),
                dionFirst = getBooleanExtra(EXTRA_DION_FIRST, false),
            ),
        ),
        settings = tunnelSettings(),
        hashMode = getStringExtra(EXTRA_HASH_MODE) ?: CsqttConstants.VkAutoHash.MODE_MANUAL,
        turnSubnet = getStringExtra(EXTRA_TURN_SUBNET).orEmpty(),
        turnLimit = getStringExtra(EXTRA_TURN_LIMIT).orEmpty(),
        proxy = getStringExtra(EXTRA_PROXY_PASSWORD)?.let { ProxyAccess(getIntExtra(EXTRA_PROXY_PORT, ProxyMode.PORT), it) },
    )
}

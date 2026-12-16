package com.csqtt.client

/**
 * «Звонки» (card p3-vk-account-entry; the operator, 2026-12-03; renamed from «Звонки VK» by card p3-teams-guests, D8): the
 * ways a profile enters VK's calls, in the one order its list and its «?» name them — «Свой звонок» first, the default.
 * Who enters is the connection's «Авторизация» ([VkIdentity]): a VK Teams guest, the phone's VK account, or the guest first
 * ([accountNeed]). The store and the core hold two keys — where the calls come from ([hashMode]) and how a stream enters
 * one ([authMode]) — and a way is a pair of them. «Капча» is no way: how a captcha is solved is a setting of
 * «Дополнительно», for both.
 */
internal enum class VkAccess(val hashMode: String, val authMode: String) {
    /** «Свой звонок»: the account makes one call as VK's site does and enters it itself. */
    Around(CsqttConstants.VkAutoHash.MODE_AUTO_JS, CsqttConstants.VkAuth.MODE_AUTO_JS),

    /**
     * «По ссылкам» (was «По хешам», D8): the account joins the server's calls — every link a start uses, «Потоки на
     * ссылку» streams on each. A VK Teams guest cannot join a VK call (M-T4), so these links are the account's.
     */
    Hashes(CsqttConstants.VkAutoHash.MODE_MANUAL, CsqttConstants.VkAuth.MODE_ACCOUNT),

    /**
     * «С сервера» (card p3-vk-server-calls; plan VK-ACCOUNT-ENTRY §4c): the server hands out TURN logins made under its
     * own VK account — no account on the phone, no risk question, no hashes.
     */
    Server(CsqttConstants.VkAutoHash.MODE_SERVER, CsqttConstants.VkAuth.MODE_SERVER);

    /**
     * The one rule of whether a run of this way under [identity] needs the phone's VK account (plan CALL-PROVIDERS §4.4,
     * Round 9): every screen and the start read it here, none derives it again.
     * - «Свой звонок»: «Аккаунт VK» needs it; «Авто» keeps it as the reserve, used only when VK does not let the guest
     *   in; «Без входа» never uses it.
     * - «По ссылкам» (card p3-teams-links, plan §13 A4): a guest joins the VK Teams links, the account the VK hashes.
     *   «Авто» with Teams links keeps the account as the reserve; with none it goes straight to it (Round 8); «Без входа»
     *   needs none, and with no Teams link cannot run ([guestCannotJoin]). Card p3-dion (the review's F3, F4): with no VK
     *   link beside a Dion room the account is never used; with Dion first it is VK's reserve path; with VK first it keeps
     *   its role — but a run with a room never needs it to START ([needsAccount]): Dion carries it when VK cannot.
     * - «С сервера»: the server enters; «Авторизация» rules only the run's fallback when the server gives nothing.
     */
    fun accountNeed(identity: VkIdentity, held: Held): AccountNeed = when (this) {
        Around -> when (identity) {
            // card p3-dion-account (§20.6 P1): with the phone's Dion as the main, VK's account is its reserve
            VkIdentity.Account -> if (held.dionMain(identity)) AccountNeed.Reserve else AccountNeed.Required
            VkIdentity.Auto -> AccountNeed.Reserve
            VkIdentity.Guest -> AccountNeed.None
        }
        Hashes -> when {
            identity == VkIdentity.Guest -> AccountNeed.None
            // card p3-dion: a room and no VK link — the account has nothing to join (the review's F3); Dion first — the
            // account is VK's reserve path, asked when taken
            held.dion && !held.vk -> AccountNeed.None
            held.dionMain(identity) -> AccountNeed.Reserve
            // with Teams links only the account has nothing to join: the core runs as «Без входа» (the review's F1; the
            // verify's V1 — «Туннель» offers no reserve it would never use)
            identity == VkIdentity.Auto -> if (!held.teams) AccountNeed.Required else if (held.vk) AccountNeed.Reserve else AccountNeed.None
            else -> AccountNeed.Required
        }
        Server -> AccountNeed.None
    }

    /** [accountNeed] of a run that holds no Dion room: its VK Teams links ([teamsHeld]) and its VK links ([vkHeld]). */
    fun accountNeed(identity: VkIdentity, teamsHeld: Boolean, vkHeld: Boolean = true): AccountNeed =
        accountNeed(identity, Held(teams = teamsHeld, vk = vkHeld))

    /**
     * Whether a run needs the account before it starts: a token minted at the start, «Войдите в VK» where there is none.
     * Card p3-dion (the review's F3, F4): never with a Dion room — the core asks the token when it takes VK's account path,
     * and goes on with Dion when there is none or VK refuses it; nor, card p3-dion-account (§20.6 P2), under «Свой звонок»
     * with the phone's Dion in the run.
     */
    fun needsAccount(identity: VkIdentity, held: Held): Boolean =
        accountNeed(identity, held) == AccountNeed.Required && !held.dion

    fun needsAccount(identity: VkIdentity, teamsHeld: Boolean): Boolean = needsAccount(identity, Held(teams = teamsHeld))

    /**
     * «По ссылкам» + «Без входа» with no VK Teams link and no Dion room: a guest cannot join a VK call (M-T4, `1114`), so the
     * start stops before it begins with T6b's note (D14, card p3-teams-links).
     */
    fun guestCannotJoin(identity: VkIdentity, held: Held): Boolean =
        this == Hashes && identity == VkIdentity.Guest && !held.teams && !held.dion

    fun guestCannotJoin(identity: VkIdentity, teamsHeld: Boolean): Boolean = guestCannotJoin(identity, Held(teams = teamsHeld))

    /**
     * The core's `-vk-identity` for a run of this way: «По ссылкам» with no VK Teams link joins as the account whatever
     * «Авто» says (Round 8); with Teams links — or a Dion room, whose run defers the account's first token (card p3-dion)
     * — the core is told the user's choice (§13 C2).
     */
    fun coreIdentity(identity: VkIdentity, held: Held): String =
        if (this == Hashes && !held.teams && !held.dion) VkIdentity.Account.stored else identity.stored

    fun coreIdentity(identity: VkIdentity, teamsHeld: Boolean): String = coreIdentity(identity, Held(teams = teamsHeld))

    /**
     * A run of this way under [identity] starts as a guest (§13 C3): «Потоки» is its count, not «Потоки на ссылку». A VK
     * Teams guest under VK, or Dion's guest where Dion is the run's main path (card p3-dion, the review's F2: a room held
     * as VK's reserve leaves the account's run its «Потоки на ссылку»).
     */
    fun teamsRun(identity: VkIdentity, held: Held): Boolean =
        this == Hashes && (held.dionMain(identity) || (held.teams && identity != VkIdentity.Account))

    fun teamsRun(identity: VkIdentity, teamsHeld: Boolean): Boolean = teamsRun(identity, Held(teams = teamsHeld))

    /** A link's or a server's `calls` that names this way: none for «Свой звонок». */
    val calls: String get() = when (this) {
        Around -> ""
        Hashes -> CALLS_HASHES
        Server -> CALLS_SERVER
    }

    companion object {
        /**
         * The way two stored keys are: the creds `auto_js` are «Свой звонок», whatever the hash mode; every other pair —
         * one with no keys, and those of the ways that are gone — is «По хешам». No store step rewrites a stored pair (the
         * operator, 2026-12-03: no migration of any kind), and a start reads its profile through this, so what a screen
         * shows of any pair is what runs. A profile is made with its way WRITTEN ([ofCalls]), never read from its absence.
         */
        fun of(hashMode: String?, authMode: String?): VkAccess = when {
            authMode == CsqttConstants.VkAuth.MODE_AUTO_JS -> Around
            authMode == CsqttConstants.VkAuth.MODE_SERVER || hashMode == CsqttConstants.VkAutoHash.MODE_SERVER -> Server
            else -> Hashes
        }

        /**
         * The way a link's, a subscription node's or a server read-back's `calls` names (plan VK-ACCOUNT-ENTRY §4a.4):
         * `hashes` for «По ссылкам», `server` for «С сервера»; none, or one this app does not know, for «Свой звонок», the
         * default. Every later link and refresh rewrites the server's way, which a profile follows until the user picks
         * one (D10, SettingsStore.writeServerWay).
         */
        fun ofCalls(calls: String?): VkAccess = when (calls) {
            CALLS_HASHES -> Hashes
            CALLS_SERVER -> Server
            else -> Around
        }

        /** A link's or a server's `calls` for «По хешам»; «Свой звонок» writes none. */
        const val CALLS_HASHES = "hashes"

        /** A link's or a server's `calls` for «С сервера». */
        const val CALLS_SERVER = "server"
    }
}

/**
 * «Провайдер» (card p3-dion, plan CALL-PROVIDERS §17.4, the operator's D33–D37): whose relays a «По ссылкам» run uses
 * first — VK or Dion; the other is the reserve, taken when the main refuses and the profile holds its links. Stored as two
 * keys a profile (SettingsStore: the server's, the user's pick), the link's `prov` (none: VK).
 */
internal object Provider {
    const val VK = "vk"
    const val DION = "dion"

    /** A stored or a link's value: `dion`, anything else VK. */
    fun of(value: String?): String = if (value == DION) DION else VK
}

/**
 * What a «По ссылкам» profile holds for a run (card p3-dion, the review's F2 F3 F10) — the one input of [VkAccess]'s rules:
 * VK Teams links (a guest's), VK call links (the account's), Dion rooms (Dion's guest's), and whether Dion is the main
 * provider ([Provider]). A rule that is given two Booleans reads a run with no room.
 */
internal data class Held(val teams: Boolean = false, val vk: Boolean = true, val dion: Boolean = false, val dionFirst: Boolean = false) {
    /** VK has something for [identity]: a guest's VK Teams link, or the account's VK link — the core's `vk_links`. */
    fun vkHas(identity: VkIdentity): Boolean = (identity != VkIdentity.Account && teams) || (identity != VkIdentity.Guest && vk)

    /** A VK link of these can carry the call now: a Teams link's guest, or a VK link with the phone's account signed in ([vkSelected]). */
    fun vkServes(identity: VkIdentity, vkSelected: Boolean): Boolean =
        (identity != VkIdentity.Account && teams) || (identity != VkIdentity.Guest && vk && vkSelected)

    /** The run starts on Dion: Dion first with a room, or a room and nothing of VK's for [identity] (rule 2, the core's). */
    fun dionMain(identity: VkIdentity): Boolean = dion && (dionFirst || !vkHas(identity))

    /** No VK link of any kind: Dion's guest is the one way in, whatever «Авторизация» says («Только гостем», D4). */
    val dionOnly: Boolean get() = dion && !teams && !vk

    companion object {
        /** What [links] (a run's list, both kinds) hold, with [provider] the main. */
        fun of(links: List<String>, provider: String): Held = Held(
            teams = links.any(CallLinks::isTeams),
            vk = links.any(CallLinks::isVk),
            dion = links.any(CallLinks::isDion),
            dionFirst = provider == Provider.DION,
        )

        fun of(links: String, provider: String): Held = of(CallLinks.split(links), provider)
    }
}

/**
 * «Свой звонок»'s providers (card p3-dion-account, plan CALL-PROVIDERS §20.2, §20.6 P1) — the one rule every reader of an
 * own call takes them from: the start, «Туннель», the run, «Логи», the stops. VK can make an own call always — a VK Teams
 * guest — but «Свой аккаунт» needs the phone's VK account ([vkSelected]); Dion only with the phone's Dion account (a room,
 * or a sign-in to make one: [dionUsable]) and never under «Без входа» (a guest cannot create, M-T6). The picked [provider]
 * is the main when it can; one that cannot is skipped and the other runs alone, no switch said; the other is the reserve
 * when it can.
 */
internal data class OwnProviders(val main: String, val reserve: String?) {
    /** Dion is in the run: the start needs the account's room. */
    val dion: Boolean get() = main == Provider.DION || reserve == Provider.DION

    /** What the profile holds for VkAccess's rules under «Свой звонок». */
    fun held(vkSelected: Boolean, identity: VkIdentity): Held =
        Held(vk = identity != VkIdentity.Account || vkSelected, dion = dion, dionFirst = main == Provider.DION)
}

internal fun ownCall(provider: String, identity: VkIdentity, vkSelected: Boolean, dionUsable: Boolean): OwnProviders {
    val vk = identity != VkIdentity.Account || vkSelected
    val dion = dionUsable && identity != VkIdentity.Guest
    return when {
        Provider.of(provider) == Provider.DION && dion -> OwnProviders(Provider.DION, Provider.VK.takeIf { vk })
        vk || !dion -> OwnProviders(Provider.VK, Provider.DION.takeIf { dion })
        else -> OwnProviders(Provider.DION, null)
    }
}

/**
 * «Провайдер»'s line for a choice [main] under «Свой звонок» (card p3-dion-account, D48): the provider named after
 * «Запасной:», and whether it is a warning (orange). The pick serving the call: its reserve, grey (none: no line). The pick
 * that cannot while the other can (Dion with no usable Dion account or under «Без входа»; VK under «Свой аккаунт» with no
 * VK account): the one that serves it, orange. Neither can: no line — the start says «Войдите в VK» (the review's F10).
 * The server's choice under «Как на сервере» is never drawn orange (D18, §22 Round 7; the review's F3): its caller says so.
 */
internal data class OwnLine(val reserve: String?, val warn: Boolean)

internal fun ownProviderLine(main: String, identity: VkIdentity, vkSelected: Boolean, dionUsable: Boolean): OwnLine {
    val own = ownCall(main, identity, vkSelected, dionUsable)
    val runs = if (own.main == Provider.DION) dionUsable && identity != VkIdentity.Guest else identity != VkIdentity.Account || vkSelected
    return when {
        !runs -> OwnLine(null, warn = false)
        own.main != Provider.of(main) -> OwnLine(own.main, warn = true)
        else -> OwnLine(own.reserve, warn = false)
    }
}

/**
 * The choices of «Провайдер»'s list drawn orange under «Свой звонок» (D48): the user's own picks that cannot serve the call
 * ([ownProviderLine]) — never «Как на сервере» (null): the server's choice colours no phone (D18; the review's F3).
 */
internal fun ownWarnChoices(identity: VkIdentity, vkSelected: Boolean, dionUsable: Boolean): Set<String?> =
    listOf(Provider.VK, Provider.DION).filter { ownProviderLine(it, identity, vkSelected, dionUsable).warn }.toSet()

/**
 * «По ссылкам»'s choices of «Провайдер» drawn orange (card p3-phone-2, D2; the operator, 2026-12-16 Q1 «A»): D48's rule for
 * the links — the user's own pick the links cannot serve while the other provider can. VK with only Dion rooms; Dion with no
 * room and a VK link that can carry the call now ([Held.vkServes]: a VK link with no account signed in cannot — the start
 * says «Войдите в VK», and no orange promises VK). Never «Как на сервере» (D18).
 */
internal fun linksWarnChoices(identity: VkIdentity, held: Held, vkSelected: Boolean): Set<String?> = setOfNotNull(
    Provider.VK.takeIf { held.dionOnly },
    Provider.DION.takeIf { !held.dion && held.vkServes(identity, vkSelected) },
)

/**
 * The one line under «Звонки», «Провайдер» and «Авторизация» (card p3-phone-2, D1–D3; the operator, 2026-12-15 points 2(1)–
 * 2(3), 2026-12-16 «Shorter»): why a pick does not serve, or who enters Dion — one at most, in this order. [warn]: orange.
 */
internal enum class CallsNote(val warn: Boolean) {
    /** «Свой звонок», Dion picked, «Без входа»: a guest makes no Dion room — the call goes VK. */
    DionNoGuest(true),

    /** «Свой звонок», Dion picked, no Dion sign-in the call can use: the call goes VK. */
    DionNotSignedIn(true),

    /** «Свой звонок», VK picked, «Свой аккаунт», no VK account, Dion signed in: the call goes Dion. */
    VkNotSignedIn(true),

    /** «Свой звонок» on Dion: the phone's account makes the room, the phone joins it as a guest (D-M1). */
    DionGuest(false),

    /** «Свой звонок» on a profile that holds call links: they are not used. */
    LinksUnused(false),

    /** «По ссылкам» with Dion rooms alone: Dion's guest, whatever is picked. */
    LinksDionOnly(false),

    /** «По ссылкам», Dion picked, no room, a VK link the run can use: the call goes VK. */
    LinksNoDion(true),
}

/**
 * [CallsNote] for a profile: [access] its way, [provider] the «Провайдер» a run takes and [picked] whether the user chose it
 * (orange only then, D18), [identity] its «Авторизация», [vkSelected] / [dionUsable] the phone's accounts ([ownCall]),
 * [held] what a «По ссылкам» run holds, [holdsLinks] whether the profile holds call links at all. «С сервера»: none.
 */
internal fun callsNote(
    access: VkAccess,
    provider: String,
    picked: Boolean,
    identity: VkIdentity,
    vkSelected: Boolean,
    dionUsable: Boolean,
    held: Held,
    holdsLinks: Boolean,
): CallsNote? = when (access) {
    VkAccess.Around -> {
        val main = Provider.of(provider)
        when {
            picked && ownProviderLine(main, identity, vkSelected, dionUsable).warn -> when {
                main == Provider.VK -> CallsNote.VkNotSignedIn
                identity == VkIdentity.Guest -> CallsNote.DionNoGuest
                else -> CallsNote.DionNotSignedIn
            }
            ownCall(main, identity, vkSelected, dionUsable).main == Provider.DION -> CallsNote.DionGuest
            holdsLinks -> CallsNote.LinksUnused
            else -> null
        }
    }
    VkAccess.Hashes -> when {
        held.dionOnly -> CallsNote.LinksDionOnly
        picked && Provider.DION in linksWarnChoices(identity, held, vkSelected) && Provider.of(provider) == Provider.DION -> CallsNote.LinksNoDion
        else -> null
    }
    VkAccess.Server -> null
}

/** Whose account a «Туннель» row names (card p3-dion-account, plan CALL-PROVIDERS §20.13 O5, D47). */
internal enum class Whose { Phone, Server, None }

/** The two account rows of «Туннель»: VK's and Dion's. */
internal data class AccountRows(val vk: Whose, val dion: Whose)

/**
 * D47: a row names the account that does its provider's part of the run — «Свой звонок» the phone's two; «С сервера» the
 * server's two; «По ссылкам» VK the phone's (it joins the VK links), Dion the server's (its account makes the room the phone
 * joins as a guest). Where a row would be the server's and the profile has no server of its own (a link's), there is none.
 * [dionShown]: «Свой звонок»'s Dion row stands only where Dion can serve the run (§20.6 P3). Every list shows everything.
 */
internal fun accountRows(access: VkAccess, ownServer: Boolean, dionShown: Boolean): AccountRows {
    val server = if (ownServer) Whose.Server else Whose.None
    return when (access) {
        VkAccess.Around -> AccountRows(Whose.Phone, if (dionShown) Whose.Phone else Whose.None)
        VkAccess.Hashes -> AccountRows(Whose.Phone, server)
        VkAccess.Server -> AccountRows(server, server)
    }
}

/**
 * Whether «С сервера» can be chosen for a profile (D8) — the one rule «Туннель»'s list and «Главная»'s provider stops read
 * (card p3-dion, the operator's D42): a profile on it already (so it can be left and taken back); a link that says
 * `calls=server`; an own server whose panel last said it hands out calls ([ownServerOffers]). A server that gives its links
 * a Dion room is on «По ссылкам» and refuses «С сервера»'s logins, so its links never offer it.
 */
internal fun serverCallsOffered(access: VkAccess, linkMode: Boolean, linkCalls: String?, ownServerOffers: Boolean): Boolean = when {
    access == VkAccess.Server -> true
    linkMode -> linkCalls == VkAccess.CALLS_SERVER
    else -> ownServerOffers
}

/**
 * D10: the way a profile's server names ([way]; «Свой звонок» for one that named none) and whether the user [picked]
 * another — the «Звонки» list's «Как на сервере» (D18).
 */
internal data class ServerWay(val way: VkAccess, val picked: Boolean)

/** What a way under an «Авторизация» does with the phone's VK account ([VkAccess.accountNeed]). */
internal enum class AccountNeed {
    /** It never uses one. */
    None,

    /** «Авто» of «Свой звонок»: a guest first; the account only when VK does not let the guest in — asked then. */
    Reserve,

    /** It enters as the account: a start without one stops with «Войдите в VK». */
    Required,
}

/**
 * «Авторизация» of a connection (card p3-teams-guests; the operator, 2026-12-08, D4–D6, D9): who enters VK's calls —
 * the user's alone, never in a link, «Авто» by default. In the one order its list and its «?» name them, the order «Авто»
 * tries them. [stored] is what the store holds and the core is started with (`-vk-identity`).
 */
internal enum class VkIdentity(val stored: String) {
    /** The guest first; the selected VK account when VK does not let the guest in or does not answer. */
    Auto("auto"),

    /** «Без входа»: a VK Teams guest only, never an account. */
    Guest("guest"),

    /** «Аккаунт VK»: the selected account at once, never a guest. */
    Account("account");

    companion object {
        /** The identity a stored value is; none, or one this app does not know, is «Авто», the default. */
        fun of(stored: String?): VkIdentity = entries.firstOrNull { it.stored == stored } ?: Auto
    }
}

/** A dead call is made again only in «Свой звонок»: its own call. In «По ссылкам» the dead link is the server's, taken out. */
internal fun shouldReplaceUnavailableVkHash(hashMode: String): Boolean =
    hashMode == CsqttConstants.VkAutoHash.MODE_AUTO_JS

/**
 * «Капча» of «Дополнительно» (card p3-captcha-more; the operator, 2026-12-01: «the capcha goes into "dopolnitelno" and
 * will have 3 options: auto, rjs and wbv»): how a captcha VK asks a stream for is solved, in the one order its list and
 * its «?» name the choices. [mode] is what the store holds and the core is started with (`-captcha-mode`).
 */
internal enum class CaptchaChoice(val mode: String) {
    /** The app tries by itself, several ways in turn, and shows the captcha to the user only when none worked. */
    Auto("auto"),

    /** The core's own solver, with no browser; one more try in the hidden WebView. */
    Rjs("rjs"),

    /** The WebView: hidden, or shown to the user — its «Путь обхода». */
    Wbv("wv");

    companion object {
        /** The choice a stored [mode] is; one that names none runs as «Авто» (TunnelService, the core), and is that. */
        fun of(mode: String?): CaptchaChoice = entries.firstOrNull { it.mode == mode } ?: Auto
    }
}

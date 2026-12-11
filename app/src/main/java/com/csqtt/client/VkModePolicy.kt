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
     * - «По ссылкам» (card p3-teams-links, plan §13 A4): a guest joins the VK Teams links ([teamsHeld]: the profile holds
     *   one), the account the VK hashes. «Авто» with Teams links keeps the account as the reserve; with none it goes
     *   straight to it (Round 8); «Без входа» needs none, and with no Teams link cannot run ([guestCannotJoin]).
     * - «С сервера»: the server enters; «Авторизация» rules only the run's fallback when the server gives nothing.
     */
    fun accountNeed(identity: VkIdentity, teamsHeld: Boolean, vkHeld: Boolean = true): AccountNeed = when (this) {
        Around -> when (identity) {
            VkIdentity.Account -> AccountNeed.Required
            VkIdentity.Auto -> AccountNeed.Reserve
            VkIdentity.Guest -> AccountNeed.None
        }
        Hashes -> when (identity) {
            VkIdentity.Guest -> AccountNeed.None
            // with Teams links only the account has nothing to join: the core runs as «Без входа» (the review's F1; the
            // verify's V1 — «Туннель» offers no reserve it would never use)
            VkIdentity.Auto -> if (!teamsHeld) AccountNeed.Required else if (vkHeld) AccountNeed.Reserve else AccountNeed.None
            VkIdentity.Account -> AccountNeed.Required
        }
        Server -> AccountNeed.None
    }

    /** Whether a run needs the account before it starts: a token minted at the start, «Войдите в VK» where there is none. */
    fun needsAccount(identity: VkIdentity, teamsHeld: Boolean): Boolean = accountNeed(identity, teamsHeld) == AccountNeed.Required

    /**
     * «По ссылкам» + «Без входа» with no VK Teams link: a guest cannot join a VK call (M-T4, `1114`), so the start stops
     * before it begins with T6b's note (D14, card p3-teams-links).
     */
    fun guestCannotJoin(identity: VkIdentity, teamsHeld: Boolean): Boolean = this == Hashes && identity == VkIdentity.Guest && !teamsHeld

    /**
     * The core's `-vk-identity` for a run of this way: «По ссылкам» with no VK Teams link joins as the account whatever
     * «Авто» says (Round 8); with Teams links the core is told the user's choice and joins them as a guest (§13 C2).
     */
    fun coreIdentity(identity: VkIdentity, teamsHeld: Boolean): String =
        if (this == Hashes && !teamsHeld) VkIdentity.Account.stored else identity.stored

    /** A run of this way under [identity] joins VK Teams links as a guest first (§13 C3): «Потоки» is its count, not «Потоки на ссылку». */
    fun teamsRun(identity: VkIdentity, teamsHeld: Boolean): Boolean =
        this == Hashes && teamsHeld && identity != VkIdentity.Account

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

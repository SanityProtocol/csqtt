package com.csqtt.client

/**
 * «Звонки VK» (card p3-vk-account-entry; the operator, 2026-12-03): the two ways a profile enters VK's calls, in the one
 * order its list and its «?» name them — «Свой звонок» first, the default. VK closed guest entry on 2026-12-02, so both
 * need the phone's VK account; «Через API» is gone. The store and the core hold two keys — where the calls come from
 * ([hashMode]) and how a stream enters one ([authMode]) — and a way is a pair of them. «Капча» is no way: how a captcha
 * is solved is a setting of «Дополнительно», for both.
 */
internal enum class VkAccess(val hashMode: String, val authMode: String) {
    /** «Свой звонок»: the account makes one call as VK's site does and enters it itself. */
    Around(CsqttConstants.VkAutoHash.MODE_AUTO_JS, CsqttConstants.VkAuth.MODE_AUTO_JS),

    /** «По хешам»: the account joins the server's calls — every hash a start uses, «Потоки на хеш» streams on each. */
    Hashes(CsqttConstants.VkAutoHash.MODE_MANUAL, CsqttConstants.VkAuth.MODE_ACCOUNT),

    /**
     * «С сервера» (card p3-vk-server-calls; plan VK-ACCOUNT-ENTRY §4c): the server hands out TURN logins made under its
     * own VK account — no account on the phone, no risk question, no hashes.
     */
    Server(CsqttConstants.VkAutoHash.MODE_SERVER, CsqttConstants.VkAuth.MODE_SERVER);

    /** Whether a run of this way enters VK's calls as the phone's own account: «Свой звонок» and «По хешам». */
    val needsAccount: Boolean get() = this != Server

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
         * The way a profile MADE from a link — a paste, a scan, an opened link, a subscription's node — or from a server's
         * read-back takes: the link's `calls` (plan VK-ACCOUNT-ENTRY §4a.4), `hashes` for «По хешам»; none, or one this app
         * does not know, for «Свой звонок», the default. A later link on that profile, and every refresh, keep the stored way.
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

/** A dead call is made again only in «Свой звонок»: its own call. In «По хешам» the dead hash is the server's, taken out. */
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

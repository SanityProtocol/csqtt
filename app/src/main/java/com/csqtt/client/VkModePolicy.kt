package com.csqtt.client

/**
 * «Доступ к VK» (card p3-vk-access; the operator, 2026-11-29: «One field»; card p3-captcha-more, 2026-12-01: «we will
 * have 3 options - hashes, via api and bypass api»): the three ways a profile gets into VK's calls, in the one order
 * its list and its «?» name them. The store and the core still hold two keys — where the calls come from ([hashMode])
 * and how a stream enters one ([authMode]) — and a way is a pair of them: nothing else is chosen, stored by a screen,
 * or run. «Капча» is no way: how a captcha is solved is a setting of «Дополнительно», for all three.
 */
internal enum class VkAccess(val hashMode: String, val authMode: String) {
    /** The hashes — a link's owner's set with the participant's own, or an own server's — entered as a guest. */
    Hashes(CsqttConstants.VkAutoHash.MODE_MANUAL, CsqttConstants.VkAuth.MODE_CALLS),

    /** The account makes the calls through VK's API (`calls.start`); the streams enter them as guests. */
    Api(CsqttConstants.VkAutoHash.MODE_AUTO_API, CsqttConstants.VkAuth.MODE_CALLS),

    /** The account makes one call as VK's site does and enters it itself. */
    Around(CsqttConstants.VkAutoHash.MODE_AUTO_JS, CsqttConstants.VkAuth.MODE_AUTO_JS);

    /** A VK account makes the calls: the hashes — a link's owner's too — are not used. */
    val account: Boolean get() = this == Api || this == Around

    companion object {
        /**
         * The way two stored keys are. The creds `auto_js` are «В обход API», whatever the hash mode: the app always
         * started them with their own hash mode. Else an account's hash mode — `auto_api`, the old «auto», and
         * `auto_js` under other creds — is «Через API»: an account's calls entered with a captcha are gone, and the
         * hash mode of «Авто ВК» that the old «Режим кредов» left under «Капча» ran the account's call with a guest's
         * entry, which is the API's way, not the account's own sessions (the operator, 2026-12-01: «Через API»). Else
         * «По хешам» — also for the creds `legacy` of the way «Капча» that is gone (the operator, 2026-12-01: «Да,
         * становятся «По хешам»»): its streams entered the same hashes, by the oldest path at once. A start reads its
         * profile through this, so what a screen shows of any pair is what runs.
         */
        fun of(hashMode: String?, authMode: String?): VkAccess = when {
            authMode == CsqttConstants.VkAuth.MODE_AUTO_JS -> Around
            hashMode == CsqttConstants.VkAutoHash.MODE_AUTO_API || hashMode == "auto" ||
                hashMode == CsqttConstants.VkAutoHash.MODE_AUTO_JS -> Api
            else -> Hashes
        }

        /**
         * The way a run takes of a profile that holds [stored]. An old link's own token, while it is in force
         * ([tokenFromLink]: the server has sent no hashes yet), makes the calls through the API whatever is stored — the
         * token is the owner's, and it is not for «В обход API» to sign in with (the operator, 2026-12-01). Derived
         * here and never stored: once the server's hashes replace the token, the profile runs what it holds.
         */
        fun ofRun(stored: VkAccess, tokenFromLink: Boolean): VkAccess = if (tokenFromLink) Api else stored

        /**
         * What the store's step 12 makes of a profile's two keys. A link with an owner's set or an owner's token
         * ([ownerLink]) ran its hashes whatever hash mode it held — one it could not see — so it keeps what it ran,
         * «По хешам» (the operator, 2026-12-01: «Как работает сейчас»). Every other profile is the way its keys are
         * ([of]).
         */
        fun settled(hashMode: String?, authMode: String?, ownerLink: Boolean): VkAccess =
            if (ownerLink) Hashes else of(hashMode, authMode)
    }
}

internal fun shouldReplaceUnavailableVkHash(hashMode: String): Boolean =
    hashMode != CsqttConstants.VkAutoHash.MODE_MANUAL

/**
 * «В обход API» is asked about before it is taken — once for the app, the first time it is picked (the operator,
 * 2026-11-29: «Keep it once»; 2026-12-01: once for the app, [acknowledged] being the app's one key). A way that is
 * already the profile's is not picked.
 */
internal fun shouldAskBeforeAround(current: VkAccess, requested: VkAccess, acknowledged: Boolean): Boolean =
    !acknowledged && requested == VkAccess.Around && current != VkAccess.Around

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

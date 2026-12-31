package com.csqtt.client

object CsqttConstants {
    object General {
        const val APP_NAME = "CSQTT"
        const val PACKAGE_VK = "com.vkontakte.android"
        const val PACKAGE_VK_CALLS = "com.vk.calls"
        const val CSQTT_EVENT_PREFIX = "__CSQTT_EVENT__|"
        const val ACTION_RESTART_WHEN_VK_REACHABLE = "com.csqtt.client.RESTART_WHEN_VK_REACHABLE"
        const val ACTION_VERIFY_VK_REACHABILITY = "com.csqtt.client.VERIFY_VK_REACHABILITY"
        const val ACTION_RECOVER_VK_CALL = "com.csqtt.client.RECOVER_VK_CALL"
        // a profile picked while the tunnel is on: the run reconnects onto it (the operator, 2026-11-21)
        const val ACTION_SWITCH_PROFILE = "com.csqtt.client.SWITCH_PROFILE"
        // the profile a START was built for: the run's own from then on (run_profile)
        const val EXTRA_RUN_PROFILE = "run_profile"
        const val EXTRA_UNAVAILABLE_VK_HASH = "unavailable_vk_hash"
    }

    object Profiles {
        const val MIN_INDEX = 0
        const val MAX_INDEX = 31
    }

    object Network {
        const val LOCAL_LISTEN_HOST = "127.0.0.1"
        const val DEFAULT_LOCAL_PORT = 0
        const val DEFAULT_SERVER_PEER_PORT = 46000
        const val DEFAULT_SSH_PORT = 22
        const val DEFAULT_SERVER_WEB_PORT = 46002
    }

    object Tunnel {
        const val BINARY_NAME = "libclient.so"
        const val PROCESS_ENV_EVENTS = "CSQTT_EVENTS"
        /** The run keeps to what the server's owner fixed (card p3-controls-app): the core then says `o1`. */
        const val PROCESS_ENV_OWNER_CONTROLS = "CSQTT_OWNER_CONTROLS"
        // the VK hashes reach the core in its environment, never in argv (M-172)
        const val VK_HASHES_ENV = "CSQTT_VK_HASHES"
        // B6: this install's device key, the same way (the core sends an id derived from it, never the key)
        const val DEVICE_KEY_ENV = "CSQTT_DEVICE_KEY"
        const val PROXY_PASSWORD_ENV = "CSQTT_PROXY_PASSWORD"
        // the phone's languages, most preferred first: the core's Accept-Language to VK (card p3-request-shape-like-web)
        const val LOCALES_ENV = "CSQTT_LOCALES"

        // «Отпечаток»: the browser the core's HTTPS to VK looks like. Chrome by default, the phone's most common browser
        // (card p3-https-hello-like-chrome, with the core's Chrome-like hello); Safari is not offered, a phone with it
        // would claim to be an iPhone. A stored value not in the list reads as the default.
        const val DEFAULT_FINGERPRINT = "chrome"
        val FINGERPRINTS = listOf("chrome", "firefox", "edge", "opera")
        fun fingerprintOf(stored: String?): String = stored?.takeIf { it in FINGERPRINTS } ?: DEFAULT_FINGERPRINT
        const val DEFAULT_CLIENT_IDS = "8202606,6287487"
        const val DEFAULT_OBFS_MODE = "unified"
        const val DEFAULT_TURN_TRANSPORT = "udp"
        const val TURN_TRANSPORT_TCP_TLS = "tcp_tls"

        const val WORKERS_PER_GROUP = 10
        const val GROUPS_PER_VK_HASH = 1
        const val MAX_VK_HASHES = 7
        // what the core takes of the hashes it is handed (rust-client MAX_VK_HASHES): what a screen says of the
        // hashes in use goes by this. The app's own 7 above is upstream's, and its seventh is never used (backlog)
        const val CORE_VK_HASHES = 6
        // the most «Свой звонок» runs (as V2 had it): its one call is held by the account
        const val AUTO_VK_MAX_WORKERS = 70
        // «Динамически» (card p3-dynamic-streams; the operator, 2026-12-10): stored as 0 in a slider's own key —
        // «Потоки» and «Потоки на ссылку» alike. The core is then started with its top and `-dynamic-workers`: 3 streams
        // while the phone is quiet, the top while something loads
        const val DYNAMIC_STREAMS = 0
        // what «Динамически» grows to on «Потоки»: 20, the count a new profile held before it (40 gains nothing, the
        // measure's §5); on «Потоки на ссылку» it is [STREAMS_PER_HASH_DYNAMIC_TOP] a link
        const val DYNAMIC_TOP = 20
        // what a quiet run holds (the core's stream_demand.rs QUIET_WORKERS), as the screens say it
        const val DYNAMIC_QUIET = 3
        // a new profile's streams: «Динамически», first and the default (the operator, 2026-12-10). Until then 20 (from
        // 2026-11-27; 10 before P3 B3): the store's step 17 moves a profile that held 20 here, and an absent count, which
        // read as 20, reads as this
        const val DEFAULT_WORKERS = DYNAMIC_STREAMS
        // the new profile's count from 2026-11-27 until «Динамически»: a profile holding it moves to «Динамически» (step 17)
        const val WORKERS_BEFORE_DYNAMIC = 20
        const val WORKERS_BEFORE_DEFAULT_20 = 10
        const val MAX_WORKERS = 100
        // «Потоки на хеш» of «По хешам» (plan VK-ACCOUNT-ENTRY §3.6): 1–10 on each hash, 3 for a new profile (the most
        // hashes the core takes, 6, × 3 = 18, about «Свой звонок»'s 20); above 5 the line turns orange and warns (M13: after a
        // network switch the account's dropped allocations hold that call's 10 for up to 10 minutes)
        // a new profile's «Потоки на ссылку»: «Динамически» (card p3-dynamic-streams). A profile's absent count read as 3
        // before it: step 17 writes that 3 into every profile in use that held none, so only new profiles start here
        const val STREAMS_PER_HASH_DEFAULT = DYNAMIC_STREAMS
        const val STREAMS_PER_HASH_BEFORE_DYNAMIC = 3
        // what «Динамически» on «Потоки на ссылку» grows to on each link: the count a new profile held before it
        const val STREAMS_PER_HASH_DYNAMIC_TOP = 3
        const val STREAMS_PER_HASH_MAX = 10
        const val STREAMS_PER_HASH_SAFE = 5
    }

    object VkAuth {
        const val MODE_CALLS = "vkcalls"
        const val MODE_CAPTCHA = "legacy"
        const val MODE_AUTO_JS = "auto_js"
        /** «По хешам» since VK closed guest entry (card p3-vk-account-entry): the phone's account joins the server's calls. */
        const val MODE_ACCOUNT = "account"
        /** «С сервера» (card p3-vk-server-calls): the server's TURN logins, no VK account on the phone. */
        const val MODE_SERVER = "server"
    }

    object SrtpMode {
        const val WRAP = "wrap-srtp"
        const val DTLS = "dtls-srtp"
        /** «Авто», gone (D10, card p3-dtls-password-binding; the operator, 2026-12-05): a profile that stored it reads DTLS. */
        const val AUTO = "auto"
        const val DEFAULT = DTLS
    }

    object Timeouts {
        const val CAPTCHA_AUTO_TIMEOUT_MS = 10_000L
        const val CAPTCHA_MANUAL_TIMEOUT_MS = 60_000L
        const val CAPTCHA_WV_CREATE_TIMEOUT_MS = 3_000L

        const val WATCHDOG_INTERVAL_MS = 5_000L
        const val LOG_READER_RESET_INTERVAL_MS = 60_000L

        const val VPN_PERMISSION_COOLDOWN_MS = 300L

        const val UPDATE_RATE_LIMIT_COOLDOWN_MS = 30L * 60L * 1000L
    }

    object Thresholds {
        const val FLOOD_CONTROL_THRESHOLD = 5
        const val IP_MISMATCH_THRESHOLD = 5
        const val CONNECTION_REFUSED_THRESHOLD = 400
        const val HASH_ERROR_THRESHOLD = 10
    }

    object Update {
        const val DEFAULT_CHECK_INTERVAL_HOURS = 1   // the operator, 2026-11-19: hourly
        const val CHECK_NEVER = -1

        const val GITHUB_RELEASES_URL =
            "https://api.github.com/repos/SanityProtocol/csqtt/releases?per_page=30"
        // The update channel is our own releases (SanityProtocol/csqtt): the only APKs with this app ID and our key.
        // The automatic check runs every DEFAULT_CHECK_INTERVAL_HOURS, counted from the last check (updateCheckDelayMs),
        // so a UI rebuilt on every return to the foreground does not check each time.
        val CHECK_DISABLED = false   // not const: the check's code stays reachable (its null checks smart-cast)
    }

    object Notifications {
        const val TUNNEL_CHANNEL_ID = "csqtt_tunnel_v4"
        const val TUNNEL_NOTIFICATION_ID = 1

        const val VPN_CHANNEL_ID = "csqtt_vpn_v1"

        const val CAPTCHA_CHANNEL_ID = "captcha_channel"
        const val CAPTCHA_NOTIFICATION_ID = 9001

        // B5h1: a stop the user did not ask for, announced while the app is not in front
        const val STOP_CHANNEL_ID = "csqtt_stops_v1"
        const val STOP_NOTIFICATION_ID = 2

        // B5h2: a background operation the user relies on that failed (a subscription refresh, the D6 hand-over)
        const val BACKGROUND_CHANNEL_ID = "csqtt_background_v1"
        const val SUBSCRIPTION_NOTIFICATION_ID = 3
        const val HANDOVER_NOTIFICATION_ID = 4
        const val UPDATED_NOTIFICATION_ID = 11   // 10 and 15 are SharePairing's

        // B5f2: «Запомнить «<сеть>»?», quietly, while the app is not in front
        const val WIFI_CHANNEL_ID = "csqtt_wifi_networks_v1"
        const val WIFI_OFFER_NOTIFICATION_ID = 5

        // S9 (card p3-b8-notices): a message of a profile's server, while the app is not in front (6–8 are «Сервер»'s)
        const val MESSAGES_CHANNEL_ID = "csqtt_server_messages_v1"
        const val MESSAGES_NOTIFICATION_ID = 9
    }

    object Widget {
        const val ACTION_TOGGLE = "com.csqtt.client.ACTION_WIDGET_TOGGLE"
    }

    object Captcha {
        const val ERROR_SLIDER_DETECTED = "slider_detected"
        val AUTO_VIEWPORT_WIDTHS = intArrayOf(356, 358, 360, 362, 364, 366, 368)
        val AUTO_VIEWPORT_HEIGHTS = intArrayOf(376, 378, 380, 382, 384, 386, 388)
    }

    object SecureStore {
        const val KEY_ALIAS = "csqtt.settings.secrets"
        const val ANDROID_KEYSTORE = "AndroidKeyStore"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val GCM_TAG_BITS = 128
        const val VERSION_PREFIX = "v1:"
    }

    object VkAutoHash {
        const val MODE_MANUAL = "manual"
        /** The hash mode of «Через API», gone with card p3-vk-account-entry: a value the store's old steps still spell. */
        const val MODE_AUTO_API = "auto_api"
        const val MODE_AUTO_JS = "auto_js"
        /** «С сервера» (card p3-vk-server-calls): no calls of the phone's own; the server hands out TURN logins. */
        const val MODE_SERVER = "server"
        const val MAX_OAUTH_HOPS = 15

        const val VK_APP_ID = 7793118
        const val VK_OAUTH_SCOPE = 1073737727
        const val VK_OAUTH_REDIRECT_URI = "https://oauth.vk.ru/blank.html"
        const val VK_OAUTH_AUTH_URL =
            "https://oauth.vk.ru/authorize" +
                "?client_id=7793118" +
                "&scope=1073737727" +
                "&redirect_uri=https%3A%2F%2Foauth.vk.ru%2Fblank.html" +
                "&display=page" +
                "&response_type=token" +
                "&revoke=1" +
                "&v=5.199"
        const val VK_LOGIN_URL = "https://m.vk.ru/login"
        const val API_METHOD_BASE_URL = "https://api.vk.ru/method/"
        const val API_VERSION = "5.199"

        const val AUTH_TIMEOUT_MS = 300_000L
        const val AUTH_MONITOR_INTERVAL_MS = 200L
        const val AUTH_SILENT_RETRY_DELAY_MS = 1_500L
        // a main-frame error fails the login only if no other page took over within this time (L-59)
        const val AUTH_ERROR_GRACE_MS = 3_000L

        const val AUTO_CALL_SMALL_DELAY_MS = 380L
        const val AUTO_CALL_LARGE_DELAY_MS = 380L
        const val AUTO_CALL_MAX_ATTEMPTS = 3
        const val FINISH_CALL_STEP_MS = 150L
        const val FINISH_CALLS_TIMEOUT_MS = 8_000L
    }

    object Vpn {
        const val DEFAULT_MTU = 1500
        // P1 Bt part 2: the core sends an inner packet of up to 1280 bytes whole and splits a longer one in two
        const val MTU_NO_SPLIT = 1280
        // a custom MTU, the operator 2026-11-22: anything IPv4 allows up to the server's TUN (below 1228 QUIC cannot run)
        const val MIN_MTU = 576
        const val MAX_MTU = 1500
        const val EMPTY_WHITELIST_MESSAGE = "В режиме БС выберите хотя бы одно приложение"
    }

    object Theme {
        const val MODE_SYSTEM = "system"
        const val MODE_DARK = "dark"
        const val MODE_LIGHT = "light"
        const val PALETTE_INDIGO = "indigo"
        const val PALETTE_ESPRESSO = "espresso"
        const val PALETTE_FOREST = "forest"
    }

    object Links {
        const val ISSUES = "https://github.com/SanityProtocol/csqtt/issues"
        const val DEVELOPER_PROFILE = "https://github.com/amurcanov"
        const val REPOSITORY = "https://github.com/SanityProtocol/csqtt"
        /** A new issue, for «Сообщить об ошибке» (P3 B6b-1). */
        const val NEW_ISSUE = "https://github.com/SanityProtocol/csqtt/issues/new"
        /** This build's makers, beside amurcanov's profile in «О приложении». */
        const val SANITY_PROFILE = "https://github.com/SanityProtocol"
        /** Our channel (the operator, 2026-11-26): amurcanov's is not linked from this build. */
        const val TELEGRAM = "https://t.me/swgPanel"
        const val TELEGRAM_HANDLE = "t.me/swgPanel"
    }
}

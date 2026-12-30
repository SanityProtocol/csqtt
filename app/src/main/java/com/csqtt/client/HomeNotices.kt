package com.csqtt.client

import android.content.Context
import android.content.Intent

/**
 * What Home tells or asks beside the state itself (APP-PLAN §4.2 rule 9, P3-PLAN §1.3a). One list for both layouts: each
 * draws every kind in its own way, and neither can leave one out, as each handles the kinds by an exhaustive `when`.
 */
internal sealed interface HomeNotice {
    /** Notifications are off: the status and the captcha prompt cannot show (L-29). */
    data object NotificationsOff : HomeNotice

    /**
     * The run ended by itself, with its [cause]. [vkSignIn]: a new sign-in to VK is the way out. [appSettings]: the phone
     * ended it, and its reasons are on the app's page of Android's settings. [vkChoose]: VK refused the selected
     * account, and another is picked in «Аккаунты VK» (card p3-vk-phone-account) — [refused] is that account as the
     * list holds it, with when; null when the list no longer has it marked, or an account has been selected since.
     */
    data class Stopped(
        val cause: String,
        val vkSignIn: Boolean,
        val appSettings: Boolean,
        val vkChoose: Boolean = false,
        val refused: VkAccounts.Entry? = null,
        /** The server refused the connection password: what the app can do about it (P3 B4b-2), null for nothing. */
        val fix: PasswordFix? = null,
        /** A «Без входа» run the guest path could not carry (D15, D16): «Включить «Авто»». */
        val toAuto: Boolean = false,
        /** Card p3-teams-links (D24): no VK Teams link works — «Ссылки на звонки» beside «Включить «Авто»», no «Логи». */
        val links: Boolean = false,
        /** Card p3-teams-links (D27): «Авто» with no VK link for the account — «Включить «Свой звонок»». */
        val toOwnCall: Boolean = false,
        /** Card p3-dion (D34, D42): a provider stop whose server hands out calls — «Включить «С сервера»». */
        val toServer: Boolean = false,
        /** Card p3-dion (D35): Dion's stops — «Выбрать VK». */
        val toVk: Boolean = false,
        /** Card p3-dion-account: the stopped run was «Свой звонок» — its provider stops speak of the own call. */
        val own: Boolean = false,
        /** «Только прокси»: its port did not open — «Взять порт N»; [portTaken]: another app holds the old one. */
        val takePort: Int? = null,
        val portTaken: Boolean = false,
        /** «Только прокси»: the phone lost the password — «Создать пароль». */
        val newPassword: Boolean = false,
    ) : HomeNotice

    /** «Только прокси» waits for a network of its own: csqtt goes through the other VPN, or Android blocks it ([blocked]). */
    data class ProxyWaits(val blocked: Boolean) : HomeNotice

    /** VK asks for a check before the run can go on. */
    data object Captcha : HomeNotice

    /** The Wi-Fi the run is paused on, by its name. */
    data class PausedOn(val network: String) : HomeNotice

    /** P3 B4b-2: the server's work the run is paused for («Работа на сервере «Хельсинки»»). */
    data class PausedFor(val work: WorkPause) : HomeNotice

    /** A list rule on a Wi-Fi whose name Android does not give: the pause cannot act. */
    data object WifiNameUnknown : HomeNotice

    /** A network the lists do not know yet: remember it? */
    data class WifiOffer(val network: String) : HomeNotice

    /** A profile that waits for its csqtt:// link (D28): nothing to connect to yet. */
    data object NeedLink : HomeNotice

    /**
     * The phone holds no VK account: no way of «Звонки VK» enters VK's calls without one — said before a tap, as a missing
     * link is (card p3-vk-account-entry; the operator, 2026-12-03: «Why don't we also show that it needs a vk login»;
     * «Войдите в VK»). A tap on the C opens the sign-in.
     */
    data object NeedAccount : HomeNotice

    /** Both at once — the first run: one card, two steps (the operator, 2026-12-03: «Б - one card»). */
    data object NeedLinkAndAccount : HomeNotice

    /**
     * The last outcome of a background operation the user relies on (B5h2): [bad] failed, [warn] skipped something.
     * [certOf]: the subscription (its URL) whose refresh was turned away because its server's certificate changed —
     * the notice is then the way to the question about it (P3 B2).
     */
    data class Outcome(val text: String, val bad: Boolean, val warn: Boolean, val certOf: String? = null) : HomeNotice

    /**
     * A question of «Сервер» that waits for its answer (K0; P3 B4a): a checked VPS's choice, a changed host key. It
     * stands here from the check's end until an action is chosen, the VPS is deleted or a new check takes its place
     * (the operator, 2026-12-01). [vps]: the VPS record it is about.
     */
    data class ServerQuestion(val title: String, val text: String, val action: String, val vps: Int?, val tone: Tone? = null) : HomeNotice

    /**
     * S9 (card p3-b8-notices; F-HomeMessage): the newest message of a profile's server that is not read yet — it stands
     * until «Прочитано», the next unread one after it; «Все сообщения» opens the list.
     */
    data class ServerMessage(val message: ProfileMessage) : HomeNotice
}

internal fun homeNotices(
    state: ConnectionState,
    notificationsEnabled: Boolean,
    wifi: WifiStatus?,
    /** The open profile takes a csqtt:// link and has none that reads. */
    linkMissing: Boolean,
    subscription: SubscriptionMeta?,
    /** The phone's VK accounts: the one the stop was for is named under it, as the list holds it. */
    accounts: List<VkAccounts.Entry> = emptyList(),
    /**
     * The phone has a selected VK account. A refusal leaves none selected; once one is selected again — another, or
     * the refused one, whose mark the pick clears — the stop's account is no longer what to act on, and no account is
     * named (the review's F5 of p3-vk-phone-account).
     */
    accountSelected: Boolean = false,
    /**
     * The key of the account a refusal last unselected (SettingsStore.vkAccountRefused): the one a stop for a refused
     * account was for. Only that account is named, and only while the list still holds it marked — deleted since, no
     * account is named, never another one that VK had refused earlier (the verify's N1 of p3-vk-phone-account).
     */
    refusedKey: String = "",
    /** The questions that wait for an answer (Questions.pending): those of «Сервер» are told here. */
    questions: List<Question> = emptyList(),
    /** The server work the run is paused for (TunnelManager.pausedForWork). */
    pausedFor: WorkPause? = null,
    /** What can be done about a refused password, for the profile the run was on (SettingsStore.passwordFix). */
    passwordFix: PasswordFix? = null,
    /** The phone holds no VK account at all; null while the list is not read yet — nothing is said of what is missing then. */
    noAccount: Boolean? = false,
    /**
     * Card p3-dion (the review's F6): the profile holds a VK link its «Авторизация» can use ([Held.vkHas]) — only then does
     * «Выбрать VK» on a Dion stop lead anywhere.
     */
    vkHas: Boolean = true,
    /** Card p3-dion (D42): the connection's server hands out calls ([serverCallsOffered]) — only then «Включить «С сервера»». */
    serverOffers: Boolean = false,
    /** Card p3-dion-account: the connection is on «Свой звонок» — a provider stop never offers the way it is on. */
    ownCall: Boolean = false,
    /** S9: the newest unread message of any profile's server, if one is. */
    message: ProfileMessage? = null,
    /** «Только прокси» is the mode a tap would start or the run is in: its stops offer their way out only then. */
    proxy: Boolean = false,
    proxyWaits: PhysicalNetworkPauseReason? = null,
): List<HomeNotice> = buildList {
    if (!notificationsEnabled) add(HomeNotice.NotificationsOff)
    for (question in questions) {
        if (question.place == QuestionPlace.Server) {
            add(HomeNotice.ServerQuestion(question.title, question.text, question.action, DeployOwner.vpsOf(question), question.tone))
        }
    }
    if (state is ConnectionState.Failed) {
        add(
            HomeNotice.Stopped(
                cause = state.reason,
                vkSignIn = StopCause.signInHelps(state.reason),
                appSettings = state.reason == StopCause.SYSTEM_KILLED || state.reason == StopCause.STOPPED_OUTSIDE,
                vkChoose = StopCause.accountChoiceHelps(state.reason),
                refused = accounts.firstOrNull { it.key == refusedKey && it.refusedAt > 0L }
                    .takeIf { state.reason == StopCause.VK_ACCOUNT_REFUSED && !accountSelected },
                fix = passwordFix.takeIf { state.reason == StopCause.PASSWORD_REFUSED },
                toAuto = StopCause.toAutoHelps(state.reason),
                links = StopCause.linksHelp(state.reason),
                // card p3-dion (D42): a provider stop offers «Выбрать VK» where the profile has VK to go to, else «С сервера»
                // where the server hands out calls, else «Свой звонок»
                toOwnCall = StopCause.toOwnCallHelps(state.reason) ||
                    (StopCause.providerStop(state.reason) && !(StopCause.toVkHelps(state.reason) && vkHas) && !serverOffers && !ownCall),
                toServer = StopCause.providerStop(state.reason) && !(StopCause.toVkHelps(state.reason) && vkHas) && serverOffers,
                toVk = StopCause.toVkHelps(state.reason) && vkHas,
                own = ownCall && StopCause.providerStop(state.reason),
                takePort = StopCause.proxyPortOf(state.reason)?.takeIf { proxy }?.let(ProxyMode::nextPort),
                portTaken = proxy && StopCause.proxyPortOf(state.reason)?.let { state.reason == StopCause.proxyPort("port_busy", it) } == true,
                newPassword = proxy && state.reason == StopCause.PROXY_PASSWORD,
            ),
        )
    }
    if (state is ConnectionState.WaitingForNetwork && proxy && proxyWaits != null) {
        add(HomeNotice.ProxyWaits(blocked = proxyWaits == PhysicalNetworkPauseReason.BLOCKED))
    }
    if (state is ConnectionState.PausedForWork && pausedFor != null) add(HomeNotice.PausedFor(pausedFor))
    if (state is ConnectionState.CaptchaNeeded) add(HomeNotice.Captcha)
    if (wifi != null) {
        if (state is ConnectionState.PausedOnWifi) wifi.name?.let { add(HomeNotice.PausedOn(it)) }
        if (wifi.nameUnknown && state.powerIsOn) add(HomeNotice.WifiNameUnknown)
        wifi.offer?.let { add(HomeNotice.WifiOffer(it)) }
    }
    // only while nothing runs: a run on another profile is not this profile's missing link, nor its missing account. A
    // start refused for no account (the tile, the widget) says it in its own card, which this one would only repeat
    if (noAccount != null && !state.powerIsOn && state !is ConnectionState.Stopping) {
        val accountNeeded = noAccount && !(state is ConnectionState.Failed && StopCause.signInHelps(state.reason))
        when {
            linkMissing && accountNeeded -> add(HomeNotice.NeedLinkAndAccount)
            linkMissing -> add(HomeNotice.NeedLink)
            accountNeeded -> add(HomeNotice.NeedAccount)
        }
    }
    subscription?.let { meta ->
        subscriptionNoticeLine(meta)?.let {
            add(HomeNotice.Outcome(it, bad = meta.lastError.isNotEmpty(), warn = meta.lastError.isEmpty(), certOf = meta.url.takeIf { meta.refused != null }))
        }
    }
    message?.let { add(HomeNotice.ServerMessage(it)) }
}

/**
 * What «Главная» offers when the server refused the connection password (P3 B4b-2; the canvas, F-HomeOneRefused,
 * F-HomeOneRefusedNoSsh): an own server's profile that links a VPS record reads its connection back from there
 * ([FromServer]: «Обновить с сервера»); one the app has no SSH access to is mended by hand or by adding its VPS
 * ([NoSsh]). A link's or a subscription's server is its owner's: nothing is offered (SettingsStore.passwordFix) — but a
 * profile the app wrote from a swgPanel server's device is read again from that panel ([FromServer.swgIface], card
 * p3-swg-refresh; the operator 2026-12-16, «Before 2.6.0»).
 */
internal sealed interface PasswordFix {
    /** [swgIface]: the swgPanel server whose device the profile is ("" for a standalone server's read-back). */
    data class FromServer(val vps: Int, val profile: Int, val swgIface: String = "") : PasswordFix
    data object NoSsh : PasswordFix
}

/** How a start reaches the service; an instrumented test puts a recorder here (there is no tunnel to start). */
@Volatile
internal var startSend: (Context, Intent) -> Unit = { context, intent -> context.startForegroundService(intent) }

/**
 * How Home's stop and «Возобновить» reach the service ([action]: STOP, or TunnelService.ACTION_RESUME, sent only to a
 * service that runs); an instrumented test puts a recorder here.
 */
@Volatile
internal var commandSend: (Context, String) -> Unit = { context, action ->
    if (action == TunnelService.ACTION_RESUME) TunnelService.poke(context, action)
    else context.startService(Intent(context, TunnelService::class.java).apply { this.action = action })
}

/** A tap's start and stop of the tunnel service (Home's C); what refused a start goes to the log. */
internal object TunnelStart {
    enum class Result { Started, NothingToStart, Refused }

    suspend fun start(context: Context, store: SettingsStore): Result {
        val intent = buildTunnelStartIntent(context, store, System.currentTimeMillis() / 1000L, newTunnelSessionId())
            ?: return Result.NothingToStart
        return runCatching { startSend(context, intent) }.fold(
            onSuccess = { Result.Started },
            onFailure = { error ->
                TunnelManager.updateLog(
                    "foreground_request_error",
                    "Android заблокировал запуск VPN: ${error.message ?: error.javaClass.simpleName}",
                    99,
                    true,
                )
                Result.Refused
            },
        )
    }

    fun stop(context: Context) {
        commandSend(context, "STOP")
    }

    /** «Возобновить» of a pause (P3 B4b-2): the running service ends it, whatever it was for. */
    fun resume(context: Context) {
        commandSend(context, TunnelService.ACTION_RESUME)
    }

    fun logBlocked(blocker: ConnectionStartBlocker) {
        TunnelManager.updateLog(
            "connection_configuration_${blocker.name}",
            "[ПОДКЛЮЧЕНИЕ] Запуск не начат: ${blocker.message}",
            99,
            true,
        )
    }

    /** A pick onto a profile a start would refuse was not made, and the tunnel kept (pickUnlessItEndsTheTunnel). */
    fun logPickBlocked(blocker: ConnectionStartBlocker) {
        TunnelManager.updateLog(
            "pick_configuration_${blocker.name}",
            "[ПОДКЛЮЧЕНИЕ] Профиль не выбран: ${blocker.message}",
            99,
            true,
        )
    }

    /** «Переподключить» was refused for what the run's profile holds: «Логи» say why, as they do of a start. */
    fun logReconnectBlocked(blocker: ConnectionStartBlocker) {
        TunnelManager.updateLog(
            "reconnect_configuration_${blocker.name}",
            "[ПОДКЛЮЧЕНИЕ] Переподключение не начато: ${blocker.message}",
            99,
            true,
        )
    }
}

/** The line under a stop of «Только прокси»: what its button does. Null for any other stop. Both layouts read it. */
internal fun proxyStopText(notice: HomeNotice.Stopped): Int? = when {
    notice.newPassword -> R.string.proxy_stop_password_text
    notice.takePort == null -> null
    notice.portTaken -> R.string.proxy_stop_taken_text
    else -> R.string.proxy_stop_closed_text
}

/**
 * The line under a provider stop's cause (card p3-dion, D34, D35, D42): what helps, said for the button it has — «Выбрать
 * VK», «Включить «С сервера»» or «Включить «Свой звонок»». Null for any other stop. Both layouts read it.
 */
internal fun providerStopText(notice: HomeNotice.Stopped): Int? {
    val vk = notice.toVk
    val server = notice.toServer
    // card p3-dion-account (home.png): «Свой звонок»'s own words — the room is the phone's, no link is the server's
    if (notice.own) {
        return when (notice.cause) {
            StopCause.PROVIDERS_BOTH -> if (server) R.string.home_own_providers_both_text_server else R.string.home_own_providers_both_text
            StopCause.DION_UNREACHABLE -> when {
                vk -> R.string.home_dion_unreachable_text
                server -> R.string.home_own_dion_unreachable_text_server
                else -> R.string.home_own_dion_unreachable_text
            }
            StopCause.DION_ROOMS_DEAD, StopCause.DION_CLOSED -> when {
                vk -> R.string.home_own_dion_room_text
                server -> R.string.home_own_dion_room_text_server
                else -> R.string.home_own_dion_room_text_none
            }
            else -> null
        }
    }
    return when (notice.cause) {
        StopCause.PROVIDERS_BOTH -> if (server) R.string.home_providers_both_text else R.string.home_providers_both_text_own
        StopCause.DION_UNREACHABLE -> when {
            vk -> R.string.home_dion_unreachable_text
            server -> R.string.home_dion_unreachable_text_server
            else -> R.string.home_dion_unreachable_text_own
        }
        StopCause.DION_ROOMS_DEAD -> when {
            vk -> R.string.home_dion_rooms_text
            server -> R.string.home_dion_rooms_text_server
            else -> R.string.home_dion_rooms_text_own
        }
        StopCause.DION_CLOSED -> when {
            vk -> R.string.home_dion_closed_text
            server -> R.string.home_dion_closed_text_server
            else -> R.string.home_dion_closed_text_own
        }
        else -> null
    }
}

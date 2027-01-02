package com.csqtt.client

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import com.csqtt.client.ui.design.Tone
import androidx.core.content.ContextCompat

/**
 * B5h1 (APP-PLAN §4.2 rule 10): the cause of every stop the user did not ask for — shown under «Отключено», kept until the
 * next start (also across process death), and announced by a notification of its own while the app is not in front.
 * Short: a notification line says what happened and what to do.
 */
internal object StopCause {
    const val VK_CALLS_NOT_CREATED = "Не удалось создать звонки VK"
    /** The phone holds no VK account: both ways need one (card p3-vk-account-entry; the canvas's no-account card). */
    const val VK_SIGN_IN = "Войдите в VK"
    /** VK called the selected account's token dead, or its page deleted or blocked (VkRefusal.TokenDead, Blocked): it stays on the phone, marked, and none is selected. */
    const val VK_ACCOUNT_REFUSED = "VK не принял аккаунт: выберите другой аккаунт VK"
    /** The phone holds VK accounts and none is selected (VkRefusal.NotSelected): VK was not asked. */
    const val VK_CHOOSE_ACCOUNT = "Выберите аккаунт VK"
    /** VK's answer 17 of the account a call was asked with (VkRefusal.ConfirmNeeded): the account stays selected, its owner acts. */
    const val VK_CONFIRM_ACCOUNT = "VK требует подтвердить аккаунт: откройте VK и подтвердите вход"
    const val ALL_HASHES_DEAD = "Все ссылки VK недействительны: добавьте новые"
    const val NO_HASHES_LEFT = "Не осталось рабочих ссылок VK"
    const val NO_CONNECTION_SOURCE = "Нет адреса сервера или ссылки: откройте «Туннель»"
    const val PASSWORD_UNREADABLE = "Пароль подключения не читается: введите его заново"
    /** «По ссылкам» with no link a start can use (the operator, 2026-12-03: the text says what to do; D8: «ссылки»). */
    const val NO_HASHES = "Нет ссылок VK: добавьте свои или выберите «Свой звонок»"

    /**
     * «По ссылкам» + «Без входа» with no VK Teams link (D14 — T6b, card p3-teams-links): a VK Teams guest cannot join a VK
     * call (M-T4): stopped before the start, with what to do — the links sheet takes VK Teams links too.
     */
    const val GUEST_NO_LINKS = "Нет ссылок VK Teams и комнат Dion — добавьте свою, выберите «Авто» или «Свой звонок»."

    /**
     * Card p3-teams-links (D24): no VK Teams link of the run can be joined any more — the core's `VK_TEAMS_LINKS_DEAD`.
     * «Главная» offers «Ссылки на звонки» and «Включить «Авто»»: the account brings the server's new links with it.
     */
    const val TEAMS_LINKS_DEAD = "Ссылки VK Teams не работают"

    /** «Без входа» (D15): VK refused the guest — VK Teams lets no guest in. «Главная» offers «Включить «Авто»». */
    const val GUEST_CLOSED = "VK закрыл вход гостям"

    /**
     * Card p3-teams-links (the review's F1, D27): «По ссылкам» under «Авто» whose guest got nothing — VK closed guests, or
     * every Teams link died — while the connection holds no VK link the account could join.
     * «Главная» offers «Ссылки на звонки» and «Включить «Свой звонок»»; which of the two it was, «Логи» say.
     */
    const val NO_VK_LINKS = "Нет ссылок VK для аккаунта"

    /**
     * Card p3-dion (D34): «По ссылкам» where both providers refused — the main one, then the reserve. «Главная» offers
     * «Включить «С сервера»»: the server hands its own logins out, and a server that gives none sends the run to its own call.
     */
    const val PROVIDERS_BOTH = "VK и Dion не пускают"

    /** Card p3-dion (D35): no room of the run works and no VK link to go on with: «Выбрать VK» while the server replaces it. */
    const val DION_ROOMS_DEAD = "Комната Dion не работает"

    /** Card p3-dion: Dion let no guest in and the run had no VK link to go on with: «Выбрать VK». */
    const val DION_CLOSED = "Dion не пустил гостя"

    /** The causes «Главная» answers with «Включить «С сервера»» (D34) — where the server hands out calls (D42). */
    fun toServerHelps(cause: String): Boolean = cause == PROVIDERS_BOTH

    /** «По ссылкам»'s provider stops (card p3-dion): both refused, and Dion's two. */
    fun providerStop(cause: String): Boolean = toServerHelps(cause) || toVkHelps(cause)

    /** The causes «Главная» answers with «Выбрать VK» (D35). */
    fun toVkHelps(cause: String): Boolean = cause == DION_ROOMS_DEAD || cause == DION_CLOSED

    /** The causes «Главная» answers with «Включить «Авто»» (D15, D24). */
    fun toAutoHelps(cause: String): Boolean = cause == GUEST_CLOSED || cause == TEAMS_LINKS_DEAD

    /** The cause «Главная» answers with «Включить «Свой звонок»» (D27). */
    fun toOwnCallHelps(cause: String): Boolean = cause == NO_VK_LINKS

    /** The causes «Главная» also answers with «Ссылки на звонки» (D24, D27): a link of one's own helps too. */
    fun linksHelp(cause: String): Boolean = cause == TEAMS_LINKS_DEAD || cause == NO_VK_LINKS

    /** The links sheet's tab a [linksHelp] stop opens (card p3-phone-2, D6): VK for no VK link, VK Teams for dead Teams links. */
    fun linksKind(cause: String): LinkKind = if (cause == NO_VK_LINKS) LinkKind.Vk else LinkKind.Teams
    const val FOREGROUND_REFUSED = "Android не дал запустить туннель в фоне"
    const val VPN_REVOKED = "VPN отключён Android или другим приложением: включите снова"

    /** Card p3-proxy-run: the core could not open the proxy's port ([error]: its own word). */
    fun proxyPort(error: String, port: Int): String =
        if (error == "port_busy") "Порт $port занят другим приложением" else "Порт $port не открылся"

    /** Card p3-proxy-run: this phone can no longer read the proxy's password, and without one the port is not opened. */
    const val PROXY_PASSWORD = "Пароль прокси не читается"

    private val proxyPortCause = Regex("Порт (\\d+) (занят другим приложением|не открылся)")

    /** The port a [proxyPort] stop was about, null for any other stop. */
    fun proxyPortOf(cause: String): Int? = proxyPortCause.matchEntire(cause)?.groupValues?.get(1)?.toIntOrNull()

    /** B6: the server refused this phone: the password's other devices fill its limit, none silent long enough to give way. */
    const val DEVICE_LIMIT = "Достигнут лимит устройств для этого пароля. Отключите VPN на другом устройстве, подождите " +
        "несколько минут, если оно уже выключено, или попросите владельца поднять лимит"

    /**
     * B6: [coreLine] as the device limit's cause when it is the core's refusal for it («FATAL_AUTH: достигнут лимит
     * устройств для этого пароля», its fatal event, or a worker's AUTH_RETRY copy of it in the log); null for any other.
     */
    fun deviceLimit(coreLine: String): String? = DEVICE_LIMIT.takeIf { coreLine.contains("лимит устройств") }

    /**
     * Card p3-controls-app: the key is bound to devices and has no place for this one, or the owner unbound this one less than
     * ten minutes ago — the server says the same word for both, and the owner can help with both (the operator, 2026-12-23).
     */
    const val DEVICE_BOUND = "Для этого устройства нет места на ключе: обратитесь к владельцу сервера"

    fun deviceBound(coreLine: String): String? = DEVICE_BOUND.takeIf { coreLine.contains("нет места для этого устройства") }

    /**
     * P3 B4b-2: the server answered and refused the connection password (the core's «FATAL_AUTH: неверный пароль
     * подключения», or a worker's AUTH_RETRY copy of it) — the one refusal «Обновить с сервера» answers on «Главная» (the
     * canvas, F-HomeOneRefused). An expired or deactivated password, or the device limit, is another's to change.
     */
    const val PASSWORD_REFUSED = "Сервер отклонил пароль подключения"

    fun passwordRefused(coreLine: String): String? = PASSWORD_REFUSED.takeIf { coreLine.contains("неверный пароль") }

    /** Card p3-last-fixes (the operator, 2026-12-25): the owner switched this key off. */
    const val KEY_DISABLED = "Ваш ключ деактивирован"

    /** Card p3-last-fixes: the key's days are over. */
    const val KEY_EXPIRED = "Срок действия вашего ключа истёк"

    const val PROTOCOL_DIFFERS = "Клиент и сервер используют разные версии протокола; выполните деплой из этой версии приложения"

    /**
     * The server's refusal in the app's words: [coreLine] is the core's own — its fatal event, a worker's line, or a cause an
     * earlier version stored — and carries the core's mark («FATAL_AUTH: …»), which no screen shows. Null for any other line.
     */
    fun refused(coreLine: String): String? =
        deviceLimit(coreLine) ?: deviceBound(coreLine) ?: passwordRefused(coreLine) ?: when {
            coreLine.contains("аккаунт деактивирован") -> KEY_DISABLED
            coreLine.contains("срок действия пароля истёк") -> KEY_EXPIRED
            coreLine.contains("разные версии протокола") -> PROTOCOL_DIFFERS
            else -> null
        }

    fun startError(message: String?): String = "Ошибка запуска: ${message?.trim()?.takeIf { it.isNotEmpty() } ?: "неизвестная"}"

    /**
     * H5 (B5h2): a cause can carry the core's own line or an exception's message, and it is stored and announced, so it
     * is masked as a log line is: secrets, links, call links and the server owner's hashes.
     */
    fun masked(cause: String, ownerHashes: List<String>): String =
        LogRedaction.redact(maskOwnerHashes(withoutLogStickers(cause), ownerHashes))

    /**
     * B5f (rule 10): Android ended the run and never restarted it — a phone maker's battery cleaner, as a rule. The cause
     * and no advice (P3 §1.9: the app asks for no battery exemption); the screen puts «Настройки приложения» under it.
     */
    const val SYSTEM_KILLED = "Туннель остановлен системой"
    /** B5f: the phone restarted with the tunnel on; only «Подключаться после перезагрузки» brings it back ([AfterRestart]). */
    const val REBOOTED = "Телефон перезагрузился: туннель выключен"
    /** B5f (review F1): installing an update stops the app, and Android restarts none of its services. */
    const val UPDATED = "CSQTT обновился: туннель выключен"
    /**
     * B5f (review F2, verify N2): a force-stop — Android's «Остановить», a swipe from the recent apps, or a phone maker's
     * battery cleaner, which Android records the same way — so the way to the app's settings stays under it, for the
     * case it was not the user.
     */
    const val STOPPED_OUTSIDE = "Туннель остановлен вне приложения"

    /**
     * B5f: the cause of a run that ended with no stop, decided a few seconds after the app's screen starts — long enough
     * for a sticky restart Android has pending to show as a start. [wasRunning]: the run's own flag (set at its start,
     * cleared by every stop); [savedBoot] and [bootNow]: the phone's boot count then and now; [savedUpdate] and
     * [updateNow]: the app's install time then and now (none saved: an earlier build set the flag, so an update came);
     * [userStopped]: Android says the user stopped the app, after that run began; [stopIsSure]: and it does not say so of an update
     * too (it does before Android 14). Null when there is nothing to say: no run was cut, a run or a
     * start is on, or a cause is already shown.
     */
    fun systemStop(
        wasRunning: Boolean,
        savedBoot: Int?,
        bootNow: Int?,
        savedUpdate: Long?,
        updateNow: Long?,
        userStopped: Boolean,
        runOn: Boolean,
        failure: String?,
        stopIsSure: Boolean = false,
    ): String? {
        val updated = savedUpdate == null || (updateNow != null && savedUpdate != updateNow)
        return when {
            !wasRunning || runOn || failure != null -> null
            // before the restart: a run the user had ended in Android's own list does not come back with it (item 48's review)
            userStopped && (stopIsSure || !updated) -> STOPPED_OUTSIDE
            // before the update: a run the restart had ended comes back by its switch alone, whatever was installed since
            savedBoot != null && bootNow != null && savedBoot != bootNow -> REBOOTED
            updated -> UPDATED
            else -> SYSTEM_KILLED
        }
    }

    /** B5e4: VK refused new calls for a reason other than the token, through every retry of the backoff. */
    fun vkRefusesCalls(reason: String?): String =
        "VK не создаёт звонки" + reason?.trim()?.takeIf { it.isNotEmpty() }?.let { ": $it" }.orEmpty()

    /** B5e4: the core exits before it is up, start after start; its last line says why, when it said anything. */
    fun crashLoop(lastLine: String?, exitCode: Int?): String =
        lastLine?.trim()?.takeIf { it.isNotEmpty() } ?: "Клиент не запускается (код ${exitCode ?: "?"})"

    /**
     * VK calls could not be entered. [refusal]: what VK said of the account — or that the phone holds none, or none is
     * selected — null when it said nothing of it (a failure that may pass). A refused account names what to do.
     */
    fun vkCallsNotCreated(refusal: VkRefusal?): String = refusal?.cause ?: VK_CALLS_NOT_CREATED

    /**
     * «С сервера» (D6): no logins kept, the server unreachable from this network, no VK account on the phone to go on
     * with «Свой звонок».
     */
    const val SERVER_UNREACHABLE =
        "Сервер недоступен из этой сети: звонки VK не получить. Подключитесь к другой сети или войдите в VK."

    /** «С сервера»: the server answered without logins, for its own reason ([said], the core's words), and what helps. */
    fun serverRefused(said: String): String =
        "${said.trim().trimEnd('.').ifEmpty { "Сервер не дал звонки VK" }}. Войдите в VK или попросите владельца сервера."

    /** Home's «Войти в VK» under a stop: for the cause a sign-in is the way out of — the phone holds no VK account. */
    fun signInHelps(cause: String): Boolean =
        cause == VK_SIGN_IN || cause == SERVER_UNREACHABLE || cause.endsWith("Войдите в VK или попросите владельца сервера.")

    /**
     * Home's «Выбрать аккаунт» under a stop: VK refused the selected account, or none is selected, and «Аккаунты VK»
     * is where one is picked.
     */
    fun accountChoiceHelps(cause: String): Boolean = cause == VK_ACCOUNT_REFUSED || cause == VK_CHOOSE_ACCOUNT

    /**
     * A stop that a VK account ends: the start was refused for no account, or none selected, or VK refused the run's
     * account — once the phone has one selected (and not marked refused), nothing is left to act on; and the two that ask
     * to choose one end as well when no account is left at all, «Главная»'s standing «Войдите в VK» saying the rest
     * (TunnelManager.endStopAnAccountResolves; the operator, 2026-12-03: «I logged in, it said "Аккаунт подключён", but I
     * still see the login to vk message», and of the refused account's card «End the stop»).
     */
    fun accountResolves(cause: String): Boolean = signInHelps(cause) || cause == VK_CHOOSE_ACCOUNT || cause == VK_ACCOUNT_REFUSED

    /** A notification of its own only while the app is not in front; in front, «Подключение» shows the cause. */
    fun announces(appInFront: Boolean): Boolean = !appInFront

    /**
     * At the app's start, a cause an earlier process stored is shown only while no run is on or starting and none is
     * held: a system restart's restore that began meanwhile is the state, not the old stop. One stored before 2.6.1 can be
     * the core's own line, mark and all: it is said in the app's words.
     */
    fun restored(stored: String?, running: Boolean, starting: Boolean, current: String?): String? =
        stored?.trim()?.takeIf { it.isNotEmpty() && !running && !starting && current == null }
            ?.let { refused(it) ?: withoutCoreMarks(it) }
}

/** What a fatal word of the core comes to ([RunKeeps.onFatal]). */
internal sealed class CoreFatal {
    /** VK refused the run's own account: held until the core has exited, where [RunKeeps.atExit] decides. */
    data class Hold(val refusal: VkRefusal) : CoreFatal()

    /**
     * «С сервера» got no logins ([code]: ServerCallsWord; [message]: the core's words): held until the core has exited,
     * where [RunKeeps.serverCallsExit] decides (D6).
     */
    data class ServerCalls(val code: String, val message: String) : CoreFatal()

    /** The network let the start into no calls ([CallsWait]): no stop — the exit starts the core again after a pause. */
    data class Wait(val wait: CallsWait) : CoreFatal()

    /** The run ends with [cause]. [said]: the core's own word, for the log, when the cause is another sentence. */
    data class Stop(val cause: String, val said: String? = null) : CoreFatal()
}

/**
 * What the exit of a core that said «the account is refused» comes to ([RunKeeps.atExit]). [dead]: the key of the
 * account marked in the list and unselected — the run's own, when VK called it dead ([VkRefusal.dead]); null when VK
 * said no such thing.
 */
internal sealed class AccountExit {
    abstract val dead: String?

    /** The word was not said, or it is not this exit's to decide: the run is no longer wanted, or another cause ended it. */
    data object None : AccountExit() {
        override val dead: String? = null
    }

    /** Another account is selected: the run goes on, on [account]. */
    data class GoOn(val account: String, override val dead: String?) : AccountExit()

    /** No other account is selected: the run stops with [cause] — what VK said of the account and what to do. */
    data class Stop(val cause: String, override val dead: String?) : AccountExit()
}

/**
 * Card p3-vk-run-account (the operator, 2026-11-28): a run keeps what it started with — its VK account among it. Nothing
 * on «Туннель» is held while the tunnel runs, and what is changed there says «при следующем подключении». The run's
 * account is its KEY in the phone's list (TunnelParams.vkAccount; card p3-vk-account-entry): a web token lives 15
 * minutes and is minted again, so a token names no account for long. VK refusing the run's own account, the run goes on
 * with the account the phone has selected by then, when that is another — one the user picked, pasted or signed in to
 * under the tunnel ([next]), at the exit of the core that said so ([atExit]). The app picks no account by itself (card
 * p3-vk-phone-account; the operator, 2026-12-01: «Остановиться и сказать»): VK refusing the selected one, none is
 * selected after it, and the run stops and says so.
 */
internal object RunKeeps {
    /** The log's line where a run goes on with the stored account ([next]), in either auto mode. */
    const val NEXT_LOG = "[VK] Аккаунт туннеля отклонён VK · продолжаем с выбранным аккаунтом"

    /**
     * VK refused the run's own account ([refused]) and [stored] is the one the phone has selected by now. The operator:
     * the run goes on with the selected one. Null when there is none to go on with — none selected (the refused one
     * was, and VK called it dead), or the same account — which then ends the run.
     */
    fun next(refused: String, stored: String): String? = stored.takeIf { it.isNotBlank() && it != refused }

    /**
     * A fatal word of the core, by its event's [code] and [message]. VK refusing the account the core enters its calls
     * with ([VkRefusal.ofEvent]; both ways run on the phone's account since VK closed guest entry): the word is held until
     * the core has exited, where [atExit] decides between another account and the stop. Any other fatal word ends the
     * run with what the core said.
     */
    fun onFatal(
        code: String,
        message: String,
        identity: VkIdentity = VkIdentity.Account,
        accountLinks: Boolean = true,
        providerSwitched: Boolean = false,
        fallback: BeforeFallback? = null,
    ): CoreFatal {
        // card p3-dion (§17.5): both providers refused (a PROVIDER switch came first), else Dion's own reason. After a switch
        // the reserve's own stop — no answer from it either — is both giving nothing (the review's F5, F6)
        when (code) {
            PROVIDERS_REFUSED_EVENT -> return CoreFatal.Stop(
                when {
                    providerSwitched -> StopCause.PROVIDERS_BOTH
                    message == "rooms" -> StopCause.DION_ROOMS_DEAD
                    else -> StopCause.DION_CLOSED
                },
            )
            DION_UNREACHABLE_EVENT, GUEST_CLOSED_EVENT, GUEST_UNREACHABLE_EVENT, TEAMS_LINKS_DEAD_EVENT ->
                if (providerSwitched) return CoreFatal.Stop(StopCause.PROVIDERS_BOTH)
        }
        // card p3-small-262: no answer is the network's, and a network changes: the run waits and tries again
        if (code == GUEST_UNREACHABLE_EVENT || code == DION_UNREACHABLE_EVENT) {
            val dion = code == DION_UNREACHABLE_EVENT
            return CoreFatal.Wait(
                CallsWait(
                    if (fallback?.away == true) CallsWait.Whom.Server else if (dion) CallsWait.Whom.Dion else CallsWait.Whom.Vk,
                    when {
                        dion -> CallsWait.Way.ToVk
                        identity != VkIdentity.Auto -> CallsWait.Way.ToAuto
                        accountLinks -> CallsWait.Way.SignIn
                        else -> CallsWait.Way.None
                    },
                ),
            )
        }
        val refusal = VkRefusal.ofEvent(code)
        val guest = when (code) {
            GUEST_CLOSED_EVENT -> StopCause.GUEST_CLOSED
            else -> null
        }
        val guestPath = guest != null || code == TEAMS_LINKS_DEAD_EVENT
        return when {
            // card p3-teams-links (the review's F1, D27): «Авто» whose guest got nothing, with no VK link for the account —
            // the sign-in and «Включить «Авто»» would not help; what did happen is the core's own line in «Логи»
            guestPath && identity == VkIdentity.Auto && !accountLinks -> CoreFatal.Stop(StopCause.NO_VK_LINKS, said = "[VK] $message")
            // D24: no VK Teams link of a «Без входа» run works; under «Авто» with VK links it means the phone gave no account
            code == TEAMS_LINKS_DEAD_EVENT && identity == VkIdentity.Auto ->
                CoreFatal.Stop(StopCause.VK_SIGN_IN, said = "[VK] $message · аккаунта VK на телефоне нет")
            code == TEAMS_LINKS_DEAD_EVENT -> CoreFatal.Stop(StopCause.TEAMS_LINKS_DEAD)
            // card p3-small-262: «С сервера» that went on as «Свой звонок» — the server gave nothing first, and that is the cause
            guest != null && identity == VkIdentity.Auto && fallback != null ->
                CoreFatal.Stop(fallback.stop, said = "[VK] $guest · аккаунта VK на телефоне нет")
            // the guest path could not go on (card p3-teams-guests): «Без входа» stops with it (D15); «Авто» says it
            // only when the phone gave no account to go on with — what helps then is a sign-in (the core's words in «Логи»)
            guest != null && identity == VkIdentity.Auto -> CoreFatal.Stop(StopCause.VK_SIGN_IN, said = "[VK] $guest · аккаунта VK на телефоне нет")
            guest != null -> CoreFatal.Stop(guest)
            ServerCallsWord.fallsBack(code) -> CoreFatal.ServerCalls(code, message)
            // the server's own refusals in the app's words: the event is the run's first cause, before any line of the log
            // (the review's F1 of p3-b4b2-pause: «Обновить с сервера» keys on PASSWORD_REFUSED)
            refusal == null -> CoreFatal.Stop(StopCause.refused(message) ?: message)
            else -> CoreFatal.Hold(refusal)
        }
    }

    /**
     * The exit of a core. [refused]: what it said of its account, null when it said nothing. [wanted]: the run is
     * still wanted; [fatal]: another cause has ended it meanwhile — the first cause is the one that counts. With the
     * word said and the exit its to decide: the run goes on with [stored] when that is another account than
     * [runAccount], and stops with what VK said when it is not. After a go-on the stored account is the run's own, so
     * the same exit a second time stops the run: there is no loop in it.
     */
    fun atExit(refused: VkRefusal?, wanted: Boolean, fatal: Boolean, runAccount: String, stored: String): AccountExit {
        if (refused == null || !wanted || fatal) return AccountExit.None
        // the run's own token, and only a dead one: the account the run goes on with is never the one marked
        val dead = runAccount.takeIf { refused.dead }
        return next(runAccount, stored)?.let { AccountExit.GoOn(it, dead) }
            ?: AccountExit.Stop(StopCause.vkCallsNotCreated(refused), dead)
    }

    /**
     * Whether a deletion of a VK account waits for the tunnel to stop. While a tunnel is on or being started, on
     * whichever profile: the accounts are the phone's, a deletion takes one from every profile, and the run would go
     * on using an account the phone no longer has. Not while it stops ([stopping]): the run is ending, and it ends
     * its calls with the token it holds. And while one is paused on its Wi-Fi ([paused]), whatever else is so: it
     * comes back by itself, and would then stop for the account it no longer finds (the operator, 2026-11-28: «Make
     * it wait») — also in the seconds in which the pause itself stops the tunnel, which read as [stopping] too.
     */
    fun deletionWaits(running: Boolean, starting: Boolean, paused: Boolean, stopping: Boolean): Boolean =
        paused || ((running || starting) && !stopping)

    /** The core's fatal events of the guest path (`vk_guest.rs`). */
    const val GUEST_CLOSED_EVENT = "VK_GUEST_CLOSED"
    const val GUEST_UNREACHABLE_EVENT = "VK_GUEST_UNREACHABLE"

    /** «По ссылкам» as a guest (card p3-teams-links, `vk_guest.rs`): no VK Teams link of the run can be joined. */
    const val TEAMS_LINKS_DEAD_EVENT = "VK_TEAMS_LINKS_DEAD"

    /** «По ссылкам» on two providers (card p3-dion, `vk_guest.rs`): the reserve refused too, or the only one. */
    const val PROVIDERS_REFUSED_EVENT = "PROVIDERS_REFUSED"

    /** Dion first, its API not answering from this network (card p3-dion). */
    const val DION_UNREACHABLE_EVENT = "DION_UNREACHABLE"

    /** «По ссылкам» under «Авто» (card p3-teams-links): the run ends so its restart moves to the account — not fatal. */
    const val TEAMS_RESTART_EVENT = "VK_TEAMS_RESTART"

    /**
     * «Логи» when a run of «С сервера» goes on as «Свой звонок» (D6; card p3-teams-guests, plan CALL-PROVIDERS §2.2.3:
     * under the connection's «Авторизация»): the server out of reach, or its own refusal.
     */
    const val SERVER_FALLBACK_LOG = "[VK] Звонки с сервера не получить из этой сети · этот запуск идёт «Свой звонок»"
    const val SERVER_REFUSED_FALLBACK_LOG = "[VK] Сервер не дал звонки VK · этот запуск идёт «Свой звонок»"

    /**
     * The exit of a core that got no logins from the server (D6): with an account selected on the phone ([selected]),
     * this run goes on as «Свой звонок» on it — the user accepted that account's risk at its sign-in; with none it stops,
     * saying what to do: another network, or a sign-in to VK. The server answering with its own reason says that reason.
     */
    fun serverCallsExit(word: CoreFatal.ServerCalls, selected: String, identity: VkIdentity = VkIdentity.Account): ServerCallsExit {
        val said = if (word.code == ServerCallsWord.UNREACHABLE) SERVER_FALLBACK_LOG else SERVER_REFUSED_FALLBACK_LOG
        return when {
            // the plan's §2.2.3 (card p3-teams-guests): «Свой звонок» under the connection's «Авторизация» — a guest
            // needs no account, «Авто» takes the selected one as its reserve (none: the guest alone)
            identity == VkIdentity.Guest -> ServerCallsExit.OwnCall("", said)
            identity == VkIdentity.Auto -> ServerCallsExit.OwnCall(selected, said)
            selected.isNotBlank() -> ServerCallsExit.OwnCall(selected, said)
            else -> ServerCallsExit.Stop(serverStop(word))
        }
    }

    /** What a run stops with when the server gave no logins and nothing else is left to enter with. */
    fun serverStop(word: CoreFatal.ServerCalls): String =
        if (word.code == ServerCallsWord.UNREACHABLE) StopCause.SERVER_UNREACHABLE else StopCause.serverRefused(word.message)
}

/** What the exit of a core «С сервера» gave no logins comes to ([RunKeeps.serverCallsExit]). */
internal sealed class ServerCallsExit {
    data class OwnCall(val account: String, val said: String) : ServerCallsExit()
    data class Stop(val cause: String) : ServerCallsExit()
}

/** B5e4: this many exits in a row before the process was up end the run instead of restarting forever (~4 min). */
internal const val CRASH_LOOP_STOP_STREAK = 8

/** The count of exits in a row that came before the process was up ([stableMs]): a stable one starts it again. */
internal fun nextCrashStreak(uptimeMs: Long, streak: Int, stableMs: Long): Int = if (uptimeMs >= stableMs) 0 else streak + 1

/** B5e4: what the exit handler does: the next streak, a crash loop's stop, a restart, and whether the run's calls end. */
internal data class ExitPlan(val nextStreak: Int, val crashLoop: Boolean, val restarts: Boolean, val endCalls: Boolean)

/**
 * [wantsRestart]: the run is still wanted; [fatal]: a fatal cause ended it; [canRestart]: there are params and a context to
 * restart with; [offline]: paused for no network — an exit then says nothing about the core, so it does not count
 * (review F4); [accountChange]: the core ended because VK refused its account and the run goes on with another
 * (RunKeeps.next) — nor does that one. A restart keeps the run's calls (it reuses their hashes); only the run's end
 * ends them.
 */
internal fun exitPlan(
    wantsRestart: Boolean,
    fatal: Boolean,
    canRestart: Boolean,
    uptimeMs: Long,
    streak: Int,
    offline: Boolean,
    stableMs: Long,
    accountChange: Boolean = false,
): ExitPlan {
    val shouldRestart = wantsRestart && !fatal
    val nextStreak = if (offline || accountChange) streak else nextCrashStreak(uptimeMs, streak, stableMs)
    val crashLoop = shouldRestart && nextStreak >= CRASH_LOOP_STOP_STREAK
    val restarts = shouldRestart && !crashLoop && canRestart
    return ExitPlan(nextStreak, crashLoop, restarts, endCalls = wantsRestart && !restarts)
}

/** The stop's own notification: «CSQTT отключён» and the cause; a tap opens the app, the next start withdraws it. */
internal object StopNotice {
    private const val CHANNEL_ID = CsqttConstants.Notifications.STOP_CHANNEL_ID
    private const val NOTIFICATION_ID = CsqttConstants.Notifications.STOP_NOTIFICATION_ID

    /** [silent]: no sound, for a stop the user may have made themselves (a VPN revoke, review F3). [connection]: the header's name. */
    fun post(context: Context, cause: String, silent: Boolean = false, connection: String? = null) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            return
        }
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, context.getString(R.string.channel_stops), NotificationManager.IMPORTANCE_DEFAULT).apply {
                description = "Туннель остановился сам: причина и что сделать"
            },
        )
        val open = PendingIntent.getActivity(
            context,
            4,
            Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_c)
            // stopped by itself: red (P3 B6b-3, F-Notifications' legend)
            .setColor(toneColor(context, Tone.Failed))
            // card p3-notices-look: «CSQTT · <connection>» on top, the state in bold, the cause under it
            .noticeShape(context, "CSQTT отключён", cause, connection)
            .setContentIntent(open)
            .setAutoCancel(true)
            .setSilent(silent)
            .setCategory(NotificationCompat.CATEGORY_ERROR)
            .build()
        runCatching { manager.notify(NOTIFICATION_ID, notification) }
    }

    fun cancel(context: Context) {
        runCatching { context.getSystemService(NotificationManager::class.java)?.cancel(NOTIFICATION_ID) }
    }
}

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
import androidx.core.content.ContextCompat

/**
 * B5h1 (APP-PLAN §4.2 rule 10): the cause of every stop the user did not ask for — shown under «Отключено», kept until the
 * next start (also across process death), and announced by a notification of its own while the app is not in front.
 * Short: a notification line says what happened and what to do.
 */
internal object StopCause {
    const val VK_CALLS_NOT_CREATED = "Не удалось создать звонки VK"
    const val VK_SIGN_IN_AGAIN = "Войдите в VK заново"
    /** VK called the selected account's token dead, or its page deleted or blocked (VkRefusal.TokenDead, Blocked): it stays on the phone, marked, and none is selected. */
    const val VK_ACCOUNT_REFUSED = "VK не принял аккаунт: выберите другой аккаунт VK"
    /** The phone holds VK accounts and none is selected (VkRefusal.NotSelected): VK was not asked. */
    const val VK_CHOOSE_ACCOUNT = "Выберите аккаунт VK"
    /** VK's answer 17 of the account a call was asked with (VkRefusal.ConfirmNeeded): the account stays selected, its owner acts. */
    const val VK_CONFIRM_ACCOUNT = "VK требует подтвердить аккаунт: откройте VK и подтвердите вход"
    const val LINK_TOKEN_EXPIRED = "Ссылка устарела: попросите у владельца новую"
    const val ALL_HASHES_DEAD = "Все VK-хеши недействительны: добавьте новые"
    const val NO_HASHES_LEFT = "Не осталось рабочих VK-хешей"
    const val NO_CONNECTION_SOURCE = "Нет адреса сервера или ссылки: откройте «Туннель»"
    const val PASSWORD_UNREADABLE = "Пароль подключения не читается: введите его заново"
    const val NO_HASHES_OR_TOKEN = "Нет VK-хешей и VK-токена"
    const val FOREGROUND_REFUSED = "Android не дал запустить туннель в фоне"
    const val VPN_REVOKED = "VPN отключён Android или другим приложением: включите снова"
    /** B6: the server refused this phone: the password's other devices fill its limit, none silent long enough to give way. */
    const val DEVICE_LIMIT = "Достигнут лимит устройств для этого пароля. Отключите VPN на другом устройстве, подождите " +
        "несколько минут, если оно уже выключено, или попросите владельца поднять лимит"

    /**
     * B6: [coreLine] as the device limit's cause when it is the core's refusal for it («FATAL_AUTH: достигнут лимит
     * устройств для этого пароля», its fatal event, or a worker's AUTH_RETRY copy of it in the log); null for any other.
     */
    fun deviceLimit(coreLine: String): String? = DEVICE_LIMIT.takeIf { coreLine.contains("лимит устройств") }

    /**
     * P3 B4b-2: the server answered and refused the connection password (the core's «FATAL_AUTH: неверный пароль
     * подключения», or a worker's AUTH_RETRY copy of it) — the one refusal «Обновить с сервера» answers on «Главная» (the
     * canvas, F-HomeOneRefused). An expired or deactivated password, or the device limit, is another's to change.
     */
    const val PASSWORD_REFUSED = "Сервер отклонил пароль подключения"

    fun passwordRefused(coreLine: String): String? = PASSWORD_REFUSED.takeIf { coreLine.contains("неверный пароль") }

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
    /** B5f: the phone restarted with the tunnel on; nothing brings it back by itself. */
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
     * [userStopped]: Android says the user stopped the app. Null when there is nothing to say: no run was cut, a run or a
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
    ): String? = when {
        !wasRunning || runOn || failure != null -> null
        savedUpdate == null || (updateNow != null && savedUpdate != updateNow) -> UPDATED
        savedBoot != null && bootNow != null && savedBoot != bootNow -> REBOOTED
        userStopped -> STOPPED_OUTSIDE
        else -> SYSTEM_KILLED
    }

    /** B5e4: VK refused new calls for a reason other than the token, through every retry of the backoff. */
    fun vkRefusesCalls(reason: String?): String =
        "VK не создаёт звонки" + reason?.trim()?.takeIf { it.isNotEmpty() }?.let { ": $it" }.orEmpty()

    /** B5e4: the core exits before it is up, start after start; its last line says why, when it said anything. */
    fun crashLoop(lastLine: String?, exitCode: Int?): String =
        lastLine?.trim()?.takeIf { it.isNotEmpty() } ?: "Клиент не запускается (код ${exitCode ?: "?"})"

    /**
     * VK calls could not be made. [refusal]: what VK said of the account, null when it said nothing of it (a failure
     * that may pass). A refused account names what to do; a link's token is its owner's to renew, whatever VK said.
     */
    fun vkCallsNotCreated(refusal: VkRefusal?, tokenFromLink: Boolean): String = when {
        refusal == null -> VK_CALLS_NOT_CREATED
        tokenFromLink -> LINK_TOKEN_EXPIRED
        else -> refusal.cause
    }

    /** Home's «Войти в VK» under a stop: for the cause a sign-in is the way out of — the phone holds no VK account. */
    fun signInHelps(cause: String): Boolean = cause == VK_SIGN_IN_AGAIN

    /**
     * Home's «Выбрать аккаунт» under a stop: VK refused the selected account, or none is selected, and «Аккаунты VK»
     * is where one is picked.
     */
    fun accountChoiceHelps(cause: String): Boolean = cause == VK_ACCOUNT_REFUSED || cause == VK_CHOOSE_ACCOUNT

    /** A notification of its own only while the app is not in front; in front, «Подключение» shows the cause. */
    fun announces(appInFront: Boolean): Boolean = !appInFront

    /**
     * At the app's start, a cause an earlier process stored is shown only while no run is on or starting and none is
     * held: a system restart's restore that began meanwhile is the state, not the old stop.
     */
    fun restored(stored: String?, running: Boolean, starting: Boolean, current: String?): String? =
        stored?.trim()?.takeIf { it.isNotEmpty() && !running && !starting && current == null }
}

/** B5h1 (B3): what a VK-call recovery does once it asked for hashes. */
internal sealed class RecoveryOutcome {
    /** New hashes: the core restarts on them. */
    data object Restart : RecoveryOutcome()

    /** Nothing new now (a transient VK or network failure): the run goes on, the next dead call tries again. */
    data object KeepRunning : RecoveryOutcome()

    /** Retrying cannot help: the run stops with this cause. */
    data class Stop(val cause: String) : RecoveryOutcome()
}

/**
 * [hashes] are the recovery's new hashes, null when none could be got. An account VK refused ([refusal]: a dead token,
 * one to confirm, a blocked page) mints no call however often it is asked, so once every hash of the run is dead
 * ([runHasLiveHashes] false) it stops the run at once with what to do, instead of leaving the core on a dead call;
 * while some still live, they carry it (review F1). An empty set stops it too (an «В обход API» run needs none).
 * The recovery runs only while the run's own profile is the active one (it resolves the active profile).
 */
internal fun recoveryOutcome(
    hashes: String?,
    autoJs: Boolean,
    refusal: VkRefusal?,
    tokenFromLink: Boolean,
    runHasLiveHashes: Boolean,
): RecoveryOutcome = when {
    hashes == null -> if (refusal != null && !runHasLiveHashes) {
        RecoveryOutcome.Stop(StopCause.vkCallsNotCreated(refusal, tokenFromLink))
    } else {
        RecoveryOutcome.KeepRunning
    }
    hashes.isBlank() && !autoJs -> RecoveryOutcome.Stop(StopCause.NO_HASHES_LEFT)
    else -> RecoveryOutcome.Restart
}

/**
 * An owner's pool that is empty after its fill: what the run is told of its account. What VK [said] of the one asked;
 * with none to ask ([account] blank) that none is selected, since a sign-in or a pick is the way to one; null for a
 * failure that may pass, which the run asks again.
 */
internal fun emptyPoolRefusal(said: VkRefusal?, account: String): VkRefusal? = said ?: VkRefusal.NoAccount.takeIf { account.isBlank() }

/**
 * What a call recovery works from ([RunKeeps.recoveryBasis]): [source] is where the run goes on and with which
 * password, [hashMode] and [workers] what it runs as, [account] the token its calls are made with (null: the phone's
 * selected one), [forceApi] whether «Через API» is told to the resolver instead of read from the profile once more.
 * [own]: all of it is the run's own, and the run never leaves its identity.
 */
internal data class RecoveryBasis(
    val own: Boolean,
    val source: ConnectionSource,
    val hashMode: String,
    val workers: Int,
    val account: String?,
    val forceApi: Boolean,
)

/** What the run's profile holds at a recovery: read only for a run on a link's token, which follows its link. */
internal class ProfileReading(val source: ConnectionSource?, val hashMode: String, val workers: Int)

/** What a fatal word of the core comes to ([RunKeeps.onFatal]). */
internal sealed class CoreFatal {
    /** VK refused the run's own account: held until the core has exited, where [RunKeeps.atExit] decides. */
    data class Hold(val refusal: VkRefusal) : CoreFatal()

    /** The run ends with [cause]. [said]: the core's own word, for the log, when the cause is another sentence. */
    data class Stop(val cause: String, val said: String? = null) : CoreFatal()
}

/**
 * What the exit of a core that said «the account is refused» comes to ([RunKeeps.atExit]). [dead]: the token whose
 * account is marked in the list and unselected, as after the app's own calls — the run's own, when VK called it dead
 * ([VkRefusal.dead]); null when VK said no such thing.
 */
internal sealed class AccountExit {
    abstract val dead: String?

    /** The word was not said, or it is not this exit's to decide: the run is no longer wanted, or another cause ended it. */
    data object None : AccountExit() {
        override val dead: String? = null
    }

    /** Another account is selected: the run goes on, on [account]. */
    data class GoOn(val account: String, override val dead: String?) : AccountExit()

    /** No other account is selected: the run stops with [cause] — what VK said of the account and what to do, as «Через API» says it. */
    data class Stop(val cause: String, override val dead: String?) : AccountExit()
}

/** What a «Через API» recovery made ([RunKeeps.mint]), and the [account] that is the run's from here: none when VK called the last one tried dead. */
internal class Minted<T>(val made: T, val account: String)

/**
 * Card p3-vk-run-account (the operator, 2026-11-28): a run keeps what it started with. Nothing on «Туннель» is held
 * while the tunnel runs, and what is changed there says «при следующем подключении»: so a call recovery, which makes
 * the run's VK calls again in the middle of a run, takes the VK account, the hash mode, the address, the password and
 * the stream count from the run and not from its profile. The owner's pool of calls, and the panel it is handed to,
 * are still read where they are kept. A run on a link's own token is the exception it always was: its recovery reads
 * the link and the stored mode. VK refusing the run's own account, the run goes on with the account the phone has
 * selected by then, when that is another — one the user picked, pasted or signed in to under the tunnel ([next]): in
 * «Через API» within the recovery ([mint]), in «В обход API» at the exit of the core that said so ([atExit]). The app
 * picks no account by itself (card p3-vk-phone-account; the operator, 2026-12-01: «Остановиться и сказать»): VK
 * refusing the selected one, none is selected after it, and the run stops and says so.
 */
internal object RunKeeps {
    /** The log's line where a run goes on with the stored account ([next]), in either auto mode. */
    const val NEXT_LOG = "[VK] Аккаунт туннеля отклонён VK · продолжаем с выбранным аккаунтом"

    /**
     * What a recovery of [run] works from. A run that did not start on a link's token: its own address, password,
     * hash mode, stream count and account — with no account of its own (a pool that served without one) the phone's
     * selected one; [profile] is not read. A run on a link's token: what [profile] holds, as before the card — null
     * when the profile resolves to nothing, and the recovery gives up.
     */
    fun recoveryBasis(run: TunnelParams, profile: ProfileReading?): RecoveryBasis? {
        if (!run.vkTokenFromLink) {
            return RecoveryBasis(
                own = true,
                source = ConnectionSource(
                    peer = run.peer, password = run.connectionPassword, hashes = "",
                    vkAccessToken = "", tokenFromLink = false,
                ),
                hashMode = run.vkHashMode,
                workers = run.workersPerHash,
                account = run.vkAccessToken.takeIf { it.isNotBlank() },
                forceApi = true,
            )
        }
        val source = profile?.source ?: return null
        return RecoveryBasis(
            own = false,
            source = source,
            hashMode = profile.hashMode,
            workers = profile.workers,
            account = source.vkAccessToken.takeIf { source.tokenFromLink },
            forceApi = source.tokenFromLink,
        )
    }

    /**
     * VK refused the run's own account ([refused]) and [stored] is the one the phone has selected by now. The operator:
     * the run goes on with the selected one. Null when there is none to go on with — none selected (the refused one
     * was, and VK called it dead), or the same account — which then ends the run.
     */
    fun next(refused: String, stored: String): String? = stored.takeIf { it.isNotBlank() && it != refused }

    /**
     * The calls of a «Через API» recovery. [make] makes them with [first]; when VK refuses that account ([refusal]:
     * what it said of it, null when it said nothing) and it is the run's own ([own]: not a link's token, and not the
     * stored account of a start), once more with the account the phone has selected by then — [stored] is asked only
     * after the refusal: a dead token's account is no longer the selected one by then, an account VK asks to confirm
     * still is, and [next] takes no account twice. The second time [make] is given what the first left,
     * to go on from it.
     *
     * The run's account from here is the one the last attempt was made with — none only when VK called that token dead.
     * An account that is kept stays the run's: the run and its profile go on naming the same one, and nothing waits
     * for a reconnect that the user did not change (RunPending.of; the review of card p3-vk-refusal-codes, F1).
     */
    suspend fun <T> mint(
        first: String,
        own: Boolean,
        refusal: (T) -> VkRefusal?,
        stored: suspend () -> String,
        make: suspend (account: String, left: T?) -> T,
    ): Minted<T> {
        val made = make(first, null)
        val said = refusal(made)
        val other = if (own && said != null) next(first, stored()) else null
        if (other == null) return Minted(made, first.takeUnless { said?.dead == true }.orEmpty())
        val again = make(other, made)
        return Minted(again, other.takeUnless { refusal(again)?.dead == true }.orEmpty())
    }

    /**
     * «В обход API»: a fatal word of the core, by its event's [code] and [message]. VK refusing the account the core makes
     * its calls with ([VkRefusal.ofEvent]; only a run in that mode makes them): on the user's own account the word is
     * held until the core has exited, where [atExit] decides between another account and the stop; a link's token
     * ([tokenFromLink]) has no other account and is its owner's to renew. Any other fatal word ends the run with what
     * the core said.
     */
    fun onFatal(code: String, message: String, hashMode: String?, tokenFromLink: Boolean): CoreFatal {
        val refusal = VkRefusal.ofEvent(code).takeIf { hashMode == CsqttConstants.VkAutoHash.MODE_AUTO_JS }
        return when {
            // the server's own refusals in the app's words: the event is the run's first cause, before any line of the log
            // (the review's F1 of p3-b4b2-pause: «Обновить с сервера» keys on PASSWORD_REFUSED)
            refusal == null -> CoreFatal.Stop(StopCause.deviceLimit(message) ?: StopCause.passwordRefused(message) ?: message)
            tokenFromLink -> CoreFatal.Stop(StopCause.vkCallsNotCreated(refusal, tokenFromLink = true), said = message)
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
            ?: AccountExit.Stop(StopCause.vkCallsNotCreated(refused, tokenFromLink = false), dead)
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
}

/**
 * B5e4: a «В обход API» run whose calls are all dead while VK refuses new ones (flood control, for one) — the core reports a
 * dead call once per process, so the recovery retries on this backoff and then stops the run with VK's answer.
 */
internal object RefusalBackoff {
    private val DELAYS_MS = longArrayOf(30_000L, 60_000L, 120_000L, 240_000L, 480_000L)

    /** The wait before retry [retry] (from 0), or null once the retries are spent and the run stops. */
    fun delayFor(retry: Int): Long? = DELAYS_MS.getOrNull(retry)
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

/** B5e4: what a recovery that got no new calls does next. */
internal sealed class RefusalStep {
    /** The run goes on: it has live calls, or the recovery restarts or stops it anyway. */
    data object None : RefusalStep()
    data class Retry(val delayMs: Long) : RefusalStep()
    data object Stop : RefusalStep()
}

internal fun refusalStep(keepRunning: Boolean, runHasLiveHashes: Boolean, retry: Int): RefusalStep = when {
    !keepRunning || runHasLiveHashes -> RefusalStep.None
    else -> RefusalBackoff.delayFor(retry)?.let { RefusalStep.Retry(it) } ?: RefusalStep.Stop
}

/** The stop's own notification: «CSQTT отключён» and the cause; a tap opens the app, the next start withdraws it. */
internal object StopNotice {
    private const val CHANNEL_ID = CsqttConstants.Notifications.STOP_CHANNEL_ID
    private const val NOTIFICATION_ID = CsqttConstants.Notifications.STOP_NOTIFICATION_ID

    /** [silent]: no sound, for a stop the user may have made themselves (a VPN revoke, review F3). */
    fun post(context: Context, cause: String, silent: Boolean = false) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            return
        }
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "CSQTT: отключения", NotificationManager.IMPORTANCE_DEFAULT).apply {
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
            .setContentTitle("CSQTT отключён")
            .setContentText(cause)
            .setStyle(NotificationCompat.BigTextStyle().bigText(cause))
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

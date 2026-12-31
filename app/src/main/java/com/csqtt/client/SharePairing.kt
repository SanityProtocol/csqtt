package com.csqtt.client

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.RemoteInput
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.database.ContentObserver
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.widget.RemoteViews
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.csqtt.client.ui.design.Tone
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

/** What the pairing of «Раздать VPN» waits for. */
internal enum class PairingState {
    Idle,
    /** The phone's window with the six digits is not open yet. */
    Looking,
    /** It is: the notification takes the digits. */
    Asking,
    /** The digits were not the window's; it stays open with the same ones. */
    WrongCode,
    /** The digits are being checked: the window must stay in front. */
    Working,
    /** The phone has all it needs: the helper is being started. */
    Starting,
    /** The helper runs. */
    Ready,
    /** It did not start; csqtt's screen says why. */
    Failed,
}

/**
 * How the window's six digits get into the notification: typed, or tapped one by one where the phone's notifications take no
 * text. Such a phone sends «Ввести код» with no text at all, on some with one style of its notifications and not the other.
 */
internal data class CodeEntry(val buttons: Boolean = false, val digits: String = "") {
    val full get() = digits.length == LENGTH

    fun tapped(key: Int) = when {
        key == DELETE -> copy(digits = digits.dropLast(1))
        full || key !in 0..9 -> this
        else -> copy(digits = digits + key)
    }

    /** The digits were checked, or are those of a window that is gone. */
    fun emptied() = copy(digits = "")

    /** The phone's window is at [port] now and was at [last]: another one has other digits. */
    fun at(port: Int, last: Int?) = if (port == last) this else emptied()

    /** A button was tapped: what is in the places now, and the code to check with the sixth digit. Null: it does not count. */
    fun tap(key: Int, state: PairingState, busy: Boolean): Pair<CodeEntry, String?>? {
        if (busy || state != PairingState.Asking && state != PairingState.WrongCode) return null
        val next = tapped(key)
        return if (next.full) next.emptied() to next.digits else next to null
    }

    companion object {
        const val LENGTH = 6
        const val DELETE = 10

        /** What was typed; null: the phone gave no text to type. */
        fun typed(text: CharSequence?): String? = text?.filter(Char::isDigit)?.toString()
    }
}

/**
 * What the set-up of «Раздать VPN» still waits for while the phone's settings are in front. A phone that keeps its pairing
 * needs its debugging on and no code; csqtt goes on the moment it is. Else the phone shows its six digits in a window of its
 * settings and closes it when the user leaves, so the digits go into a notification (card p3-share-helper; [CodeEntry]). A
 * foreground service for as long as that takes: csqtt is behind the settings then, where Android may stop it from looking
 * for the window's port. Started from the set-up alone.
 */
class SharePairing : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var looking: Job? = null
    private var working: Job? = null
    private var buttonsAt = 0L
    private var night = 0
    private var port: Int? = null
    private var entry = CodeEntry()

    /** The phone was paired before and has not said otherwise. */
    private var paired = false

    /** «Отладка по Wi-Fi» goes on while the phone's settings are in front: the notification says what comes next. */
    private var wireless = false

    /** Where the phone does not say so itself: the port it was last seen on with. It takes another each time it comes on. */
    private var lastPort: Int? = null
    private val switched = object : ContentObserver(Handler(Looper.getMainLooper())) {
        override fun onChange(selfChange: Boolean) {
            // where the phone does not say, its port does
            if (ShareManager.wireless() != Told.Unknown) wirelessIs(wirelessOn())
        }
    }

    private fun wirelessOn() = ShareManager.wireless() == Told.On

    private fun announced(port: Int) {
        if (port == lastPort) return
        lastPort = port
        // that it went off in between nobody said
        wireless = false
        wirelessIs(true)
    }

    private fun wirelessIs(on: Boolean) {
        if (on == wireless) return
        wireless = on
        if (current.value != PairingState.Looking) return
        if (on && paired) startHelper() else show(PairingState.Looking)
    }

    override fun onCreate() {
        super.onCreate()
        night = resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK
        wireless = wirelessOn()
        lastPort = ShareManager.debuggingPort
        contentResolver.registerContentObserver(Settings.Global.getUriFor(ShareManager.WIRELESS), false, switched)
    }

    override fun onBind(intent: Intent?): IBinder? = null

    /** The card's own colour, from Android 16 on, is fixed as it is shown; its texts follow the phone's light or dark. */
    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        val now = newConfig.uiMode and Configuration.UI_MODE_NIGHT_MASK
        if (now == night) return
        night = now
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.BAKLAVA && onButtons(current.value)) show(current.value)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // the service is up already: posted once for a tap, as Android drops what comes too fast
        if (intent?.action == ACTION_KEY && looking != null) {
            tapped(intent.getIntExtra(KEY, -1))
            return START_NOT_STICKY
        }
        if (intent?.hasExtra(PAIRED) == true) paired = intent.getBooleanExtra(PAIRED, false)
        val shown = runCatching {
            ServiceCompat.startForeground(
                this, NOTIFICATION_ID, notification(current.value),
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE else 0,
            )
        }.isSuccess
        if (!shown || !ShareManager.supported) {
            stopSelf()
            return START_NOT_STICKY
        }
        if (looking == null) {
            show(PairingState.Looking)
            looking = scope.launch {
                launch {
                    delay(LASTS_MS)
                    stopSelf()
                }
                launch { ShareManager.watchDebugging(::announced) }
                ShareAdb.ports(applicationContext, ShareAdb.PAIRING).collect {
                    val before = entry
                    entry = entry.at(it, port)
                    val begun = entry != before
                    port = it
                    if (current.value == PairingState.Looking && !paired) show(PairingState.Asking) else if (begun) showDigits()
                }
            }
        }
        if (intent?.action == ACTION_CODE) {
            val typed = CodeEntry.typed(RemoteInput.getResultsFromIntent(intent)?.getCharSequence(CODE))
            if (typed != null) typed(typed) else byButtons()
        }
        return START_NOT_STICKY
    }

    /** The phone gave no text: buttons take the digits from now on. */
    private fun byButtons() {
        if (working?.isActive == true) return
        if (!entry.buttons) ShareManager.codeByButtons()
        entry = CodeEntry(buttons = true)
        show(if (port == null) PairingState.Looking else PairingState.Asking)
    }

    private fun tapped(key: Int) {
        val (next, code) = entry.tap(key, current.value, busy = working?.isActive == true) ?: return
        entry = next
        if (code != null) typed(code) else showDigits()
    }

    private fun typed(code: String) {
        val window = port
        if (working?.isActive == true) return
        if (window == null) return show(PairingState.Looking)
        if (code.length != CodeEntry.LENGTH) return show(PairingState.WrongCode)
        show(PairingState.Working)
        working = scope.launch {
            when (ShareManager.pair(window, code).result) {
                AdbAnswer.Result.Done -> {
                    paired = true
                    startHelper()
                }
                AdbAnswer.Result.WrongCode -> show(PairingState.WrongCode)
                // the window is closed: the next one has a port and digits of its own
                else -> {
                    port = null
                    show(PairingState.Looking)
                }
            }
        }
    }

    /** [again]: a port that comes during the start may start it once more. */
    private fun startHelper(again: Boolean = true) {
        show(PairingState.Starting)
        val before = lastPort
        working = scope.launch {
            when (ShareManager.wakeHelper()) {
                null -> {
                    // what an earlier check met is over
                    ShareManager.forgetTrial()
                    end(PairingState.Ready)
                }
                // the phone has forgotten csqtt: its window may be open already
                ShareEnd.NotSetUp -> {
                    paired = false
                    show(if (port == null) PairingState.Looking else PairingState.Asking)
                }
                // a network new to the phone: Android puts the debugging back off while it asks about it
                ShareEnd.NeedsDebugging -> {
                    show(PairingState.Looking)
                    if (wirelessOn()) startHelper()
                }
                // its port, once announced, starts it again; it may have come during this start
                ShareEnd.DebuggingUnseen -> if (again && lastPort != before) startHelper(again = false) else {
                    wireless = false
                    show(PairingState.Looking)
                }
                else -> end(PairingState.Failed)
            }
        }
    }

    /** The notification stays after the service, until it is tapped or csqtt is in front. */
    private fun end(state: PairingState) {
        show(state)
        ServiceCompat.stopForeground(this, if (MainActivity.isForeground) ServiceCompat.STOP_FOREGROUND_REMOVE else ServiceCompat.STOP_FOREGROUND_DETACH)
        stopSelf()
    }

    private fun show(state: PairingState) {
        current.value = state
        buttonsAt = System.currentTimeMillis()
        getSystemService(NotificationManager::class.java)?.notify(NOTIFICATION_ID, notification(state))
        if (onButtons(state)) showDigits() else if (entry.buttons) hideDigits(this)
    }

    private fun onButtons(state: PairingState) = entry.buttons && (state == PairingState.Asking || state == PairingState.WrongCode)

    /**
     * The tapped digits, in a notification of their own under the one with the buttons (the operator, 2026-12-31). Android gives
     * a notification that is shown anew new buttons, and a finger that is on an old one then is lost: so the buttons stay.
     */
    private fun showDigits() {
        val places = RemoteViews(packageName, R.layout.notice_code)
        PLACES.forEachIndexed { at, place ->
            val digit = entry.digits.getOrNull(at)
            places.setTextViewText(place, digit?.toString().orEmpty())
            places.setInt(place, "setBackgroundResource", if (digit == null) R.drawable.bg_code_place else R.drawable.bg_code_place_full)
        }
        val shown = NotificationCompat.Builder(this, ShareNews.codeChannel(this))
            .setSmallIcon(R.drawable.ic_stat_c)
            .setColor(toneColor(this, Tone.NeedsYou))
            .setContentTitle("Код")
            .setStyle(NotificationCompat.DecoratedCustomViewStyle())
            .setCustomContentView(places)
            // right under the buttons, which Android opens only as the first; a digit more does not move it
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setWhen(buttonsAt - 1)
            .setShowWhen(false)
            .setGroup("digits")
            .setSilent(true)
            .setOnlyAlertOnce(true)
            .setLocalOnly(true)
            // csqtt may be ended before it takes it away
            .setTimeoutAfter(LASTS_MS)
            .build()
        getSystemService(NotificationManager::class.java)?.notify(DIGITS_ID, shown)
    }

    private fun notification(state: PairingState): Notification {
        val buttons = onButtons(state)
        val (title, line) = when (state) {
            PairingState.Idle, PairingState.Looking -> when {
                paired && wireless -> "Отладка по Wi-Fi не отвечает" to "Выключите её и включите снова, код не нужен."
                paired -> "Включите отладку по Wi-Fi" to "Код не нужен, дальше CSQTT всё сделает сам."
                wireless -> (if (ShareManager.forgot) "Телефон забыл CSQTT, нужен код" else "Остался последний шаг") to
                    "Нажмите «Отладка по Wi-Fi», затем «Подключить устройство с помощью кода подключения»."
                else -> "Включите отладку по Wi-Fi" to "Потом CSQTT подскажет последний шаг."
            }
            PairingState.Asking -> (if (buttons) "Введите код кнопками" else "Введите код из этого окна") to "Шесть цифр, не закрывая окно"
            PairingState.WrongCode -> "Код не подошёл" to "Введите шесть цифр из окна ещё раз"
            PairingState.Working, PairingState.Starting -> "Подключаемся…" to ""
            PairingState.Ready -> "Готово" to "Нажмите, чтобы вернуться в CSQTT"
            PairingState.Failed -> "Не получилось" to "Нажмите, чтобы вернуться в CSQTT"
        }
        val builder = NotificationCompat.Builder(this, ShareNews.channel(this))
            .setSmallIcon(R.drawable.ic_stat_c)
            .setColor(toneColor(this, if (state == PairingState.Ready) Tone.Done else Tone.NeedsYou))
            .noticeShape(this, title, line, null)
            // it comes up over the settings when there is something to do next, and not before
            .setOnlyAlertOnce(state !in setOf(PairingState.Asking, PairingState.Looking, PairingState.Ready, PairingState.Failed))
            .setAutoCancel(true)
            .setSilent((state == PairingState.Idle || state == PairingState.Looking) && !wireless)
            .setLocalOnly(true)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
        // none while the window is open: leaving the settings would close it, and its digits with it
        when (state) {
            PairingState.Looking -> opens(this, debuggingSettings().addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            PairingState.Starting, PairingState.Ready, PairingState.Failed -> opensSetup(this)
            PairingState.Idle, PairingState.Asking, PairingState.WrongCode, PairingState.Working -> null
        }?.let(builder::setContentIntent)
        if (buttons) {
            builder.setCustomBigContentView(keys(title)).setGroup("buttons").setPriority(NotificationCompat.PRIORITY_MAX).setWhen(buttonsAt)
            // two of an app go into one closed group there, but one of its own colour stays out; this is the colour they have anyway
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.BAKLAVA) builder.setColor(ContextCompat.getColor(this, R.color.code_card)).setColorized(true)
        } else if (state == PairingState.Asking || state == PairingState.WrongCode) {
            // the typed digits are written into the intent: it cannot be immutable, and it names this service alone
            val reply = PendingIntent.getForegroundService(
                this, 0, Intent(this, SharePairing::class.java).setAction(ACTION_CODE),
                PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
            builder.addAction(
                NotificationCompat.Action.Builder(0, "Ввести код", reply)
                    .addRemoteInput(androidx.core.app.RemoteInput.Builder(CODE).setLabel("Шесть цифр").build())
                    .build(),
            )
        }
        return builder.build()
    }

    private fun keys(title: String) = RemoteViews(packageName, R.layout.notice_keys).apply {
        setTextViewText(R.id.keys_title, title)
        KEYS.forEachIndexed { key, view ->
            setOnClickPendingIntent(view, PendingIntent.getService(
                this@SharePairing, key, Intent(this@SharePairing, SharePairing::class.java).setAction(ACTION_KEY).putExtra(KEY, key),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            ))
        }
    }

    override fun onDestroy() {
        contentResolver.unregisterContentObserver(switched)
        scope.cancel()
        hideDigits(this)
        current.value = PairingState.Idle
        super.onDestroy()
    }

    companion object {
        private const val NOTIFICATION_ID = 10
        private const val DIGITS_ID = 15
        private const val ACTION_CODE = "com.csqtt.client.SHARE_CODE"
        private const val CODE = "code"
        private const val ACTION_KEY = "com.csqtt.client.SHARE_KEY"
        private const val KEY = "key"
        private const val PAIRED = "paired"
        private const val PAGE_KEY = ":settings:fragment_args_key"
        private const val LASTS_MS = 10 * 60_000L

        private val PLACES = intArrayOf(R.id.place_1, R.id.place_2, R.id.place_3, R.id.place_4, R.id.place_5, R.id.place_6)
        /** By digit; the last one deletes ([CodeEntry.DELETE]). */
        private val KEYS = intArrayOf(
            R.id.key_0, R.id.key_1, R.id.key_2, R.id.key_3, R.id.key_4, R.id.key_5, R.id.key_6, R.id.key_7, R.id.key_8, R.id.key_9, R.id.key_delete,
        )

        private val current = MutableStateFlow(PairingState.Idle)
        internal val state: StateFlow<PairingState> = current

        /** The developer options, at their «Отладка по Wi-Fi» where the phone's settings know the hint. */
        internal fun debuggingSettings(): Intent = Bundle().apply { putString(PAGE_KEY, "toggle_adb_wireless") }.let { hint ->
            // some phones' settings read the hint from the intent, some from the page's own arguments
            Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS).putExtras(hint).putExtra(":settings:show_fragment_args", hint)
        }

        private fun opens(context: Context, intent: Intent) =
            PendingIntent.getActivity(context, 0, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)

        /** The action is its own: Android tells such intents apart by it and not by what they carry, and the VPN's opens csqtt too. */
        internal fun opensSetup(context: Context): PendingIntent = opens(
            context,
            Intent(context, MainActivity::class.java).setAction(MainActivity.EXTRA_SHARE_SETUP)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP).putExtra(MainActivity.EXTRA_SHARE_SETUP, true),
        )

        /** From a screen in front. [paired]: the phone keeps its pairing, as far as csqtt knows. */
        internal fun begin(context: Context, paired: Boolean) =
            ContextCompat.startForegroundService(context, Intent(context, SharePairing::class.java).putExtra(PAIRED, paired))

        /** csqtt is in front: what the notification said is seen there. One that still waits for something stays. */
        internal fun seen(context: Context) {
            if (current.value != PairingState.Idle) return
            context.getSystemService(NotificationManager::class.java)?.cancel(NOTIFICATION_ID)
            hideDigits(context)
        }

        private fun hideDigits(context: Context) {
            context.getSystemService(NotificationManager::class.java)?.cancel(DIGITS_ID)
        }

        internal fun end(context: Context) {
            context.stopService(Intent(context, SharePairing::class.java))
        }
    }
}

package com.csqtt.client

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.RemoteInput
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.database.ContentObserver
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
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
 * What the set-up of «Раздать VPN» still waits for while the phone's settings are in front. A phone that keeps its pairing
 * needs its debugging on and no code; csqtt goes on the moment it is. Else the phone shows its six digits in a window of its
 * settings and closes it when the user leaves, so the digits are typed into a notification (card p3-share-helper). A
 * foreground service for as long as that takes: csqtt is behind the settings then, where Android may stop it from looking
 * for the window's port. Started from the set-up alone.
 */
class SharePairing : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var looking: Job? = null
    private var working: Job? = null
    private var port: Int? = null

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
        wireless = wirelessOn()
        lastPort = ShareManager.debuggingPort
        contentResolver.registerContentObserver(Settings.Global.getUriFor(ShareManager.WIRELESS), false, switched)
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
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
                    port = it
                    if (current.value == PairingState.Looking && !paired) show(PairingState.Asking)
                }
            }
        }
        if (intent?.action == ACTION_CODE) {
            val typed = RemoteInput.getResultsFromIntent(intent)?.getCharSequence(CODE)?.filter(Char::isDigit)?.toString().orEmpty()
            typed(typed)
        }
        return START_NOT_STICKY
    }

    private fun typed(code: String) {
        val window = port
        if (working?.isActive == true) return
        if (window == null) return show(PairingState.Looking)
        if (code.length != CODE_LENGTH) return show(PairingState.WrongCode)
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
        getSystemService(NotificationManager::class.java)?.notify(NOTIFICATION_ID, notification(state))
    }

    private fun notification(state: PairingState): Notification {
        val (title, line) = when (state) {
            PairingState.Idle, PairingState.Looking -> when {
                paired && wireless -> "Отладка по Wi-Fi не отвечает" to "Выключите её и включите снова, код не нужен."
                paired -> "Включите отладку по Wi-Fi" to "Код не нужен, дальше CSQTT всё сделает сам."
                wireless -> (if (ShareManager.forgot) "Телефон забыл CSQTT, нужен код" else "Остался последний шаг") to
                    "Нажмите «Отладка по Wi-Fi», затем «Подключить устройство с помощью кода подключения»."
                else -> "Включите отладку по Wi-Fi" to "Потом CSQTT подскажет последний шаг."
            }
            PairingState.Asking -> "Введите код из этого окна" to "Шесть цифр, не закрывая окно"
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
        if (state == PairingState.Asking || state == PairingState.WrongCode) {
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

    override fun onDestroy() {
        contentResolver.unregisterContentObserver(switched)
        scope.cancel()
        current.value = PairingState.Idle
        super.onDestroy()
    }

    companion object {
        private const val NOTIFICATION_ID = 10
        private const val ACTION_CODE = "com.csqtt.client.SHARE_CODE"
        private const val CODE = "code"
        private const val CODE_LENGTH = 6
        private const val PAIRED = "paired"
        private const val PAGE_KEY = ":settings:fragment_args_key"
        private const val LASTS_MS = 10 * 60_000L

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
            if (current.value == PairingState.Idle) context.getSystemService(NotificationManager::class.java)?.cancel(NOTIFICATION_ID)
        }

        internal fun end(context: Context) {
            context.stopService(Intent(context, SharePairing::class.java))
        }
    }
}

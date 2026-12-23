package com.csqtt.client

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.core.app.NotificationCompat
import com.csqtt.client.ui.design.Tone
import com.csqtt.client.ui.design.russianPlural
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.transformLatest

/**
 * What a sharing's changes say to the user (card p3-share-screens): kept here until the app is in front to say it once, and a
 * hotspot left on is a notification as well while it is not.
 */
internal object ShareNews {
    const val CHANNEL_ID = "csqtt_share_v1"
    private const val NOTICE_ID = 13
    private const val OUTSIDE_LASTS_MS = 1_000L

    private val teller = ShareTeller()
    private val waiting = MutableStateFlow<ShareWord?>(null)
    val word: StateFlow<ShareWord?> = waiting

    /** Sharing was asked for away from the icon: «Главная» begins it as the icon's tap does, with the VPN's own questions. */
    val ask = MutableStateFlow(false)

    /** Said of the hotspot that is on now. */
    @Volatile
    var outsideSaid = false

    /** Android's word of a hotspot that goes off comes a moment after the sharing's end. */
    @OptIn(ExperimentalCoroutinesApi::class)
    val outside: Flow<Boolean> by lazy {
        ShareManager.outside.transformLatest {
            if (it) delay(OUTSIDE_LASTS_MS) else outsideSaid = false
            emit(it)
        }
    }

    fun changed(context: Context, state: ShareState, trial: Boolean) {
        val word = teller.next(state, trial)
        if (word != null || state !is ShareState.On) waiting.value = word
        if (state is ShareState.Lost && !MainActivity.isForeground) runCatching { post(context, state) } else cancel(context)
    }

    /** True for the one who says it. */
    fun take(context: Context, word: ShareWord): Boolean {
        if (!waiting.compareAndSet(word, null)) return false
        cancel(context)
        return true
    }

    fun channel(context: Context): String {
        context.getSystemService(NotificationManager::class.java)?.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, context.getString(R.string.channel_share), NotificationManager.IMPORTANCE_HIGH).apply { setShowBadge(false) },
        )
        return CHANNEL_ID
    }

    private fun post(context: Context, state: ShareState.Lost) {
        val open = PendingIntent.getActivity(
            context, 0, Intent(context, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val notice = NotificationCompat.Builder(context, channel(context))
            .setSmallIcon(R.drawable.ic_stat_c)
            .setColor(toneColor(context, Tone.NeedsYou))
            .noticeShape(
                context,
                context.getString(if (state.past) R.string.share_outside else R.string.share_left_title),
                context.getString(if (state.past) R.string.share_notice_past else R.string.share_notice_left),
                null,
            )
            .setContentIntent(open)
            .setLocalOnly(true)
            .apply {
                if (state.past) addAction(
                    0, context.getString(R.string.share_open_setting),
                    PendingIntent.getActivity(
                        context, 1, SharePages.hotspot(context), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
                    ),
                )
            }
            .build()
        context.getSystemService(NotificationManager::class.java)?.notify(NOTICE_ID, notice)
    }

    private fun cancel(context: Context) {
        context.getSystemService(NotificationManager::class.java)?.cancel(NOTICE_ID)
    }

    /** «раздача: 2 устройства» of the tunnel's notification; null: nothing is shared. */
    fun line(context: Context): String? = (ShareManager.state.value as? ShareState.On)?.let {
        if (it.devices == 0) context.getString(R.string.share_notice_on) else russianPlural(context, R.plurals.share_notice_devices, it.devices)
    }
}

/** The pages of the phone's settings the user is led to. Each has a fallback: makers move and close them. */
internal object SharePages {
    fun about(context: Context) = open(context, Intent(Settings.ACTION_DEVICE_INFO_SETTINGS), Intent(Settings.ACTION_SETTINGS))
    fun debugging(context: Context) = open(context, SharePairing.debuggingSettings(), Intent(Settings.ACTION_SETTINGS))
    fun wifi(context: Context) = open(context, Intent(Settings.ACTION_WIFI_SETTINGS), Intent(Settings.ACTION_SETTINGS))
    fun openHotspot(context: Context) = open(context, hotspot(context), Intent(Settings.ACTION_WIRELESS_SETTINGS), Intent(Settings.ACTION_SETTINGS))
    fun appDetails(context: Context) =
        open(context, Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${context.packageName}")))
    fun notifications(context: Context) =
        open(context, Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName))

    /** «Отладка по Wi-Fi» itself, by its quick settings tile's way there; a phone that keeps it closed opens the list with its line. */
    fun wireless(context: Context) = open(
        context,
        Intent("android.service.quicksettings.action.QS_TILE_PREFERENCES").setPackage(SETTINGS).putExtra(
            Intent.EXTRA_COMPONENT_NAME, ComponentName(SETTINGS, "com.android.settings.development.qstile.DevelopmentTiles\$WirelessDebugging"),
        ),
        SharePairing.debuggingSettings(), Intent(Settings.ACTION_SETTINGS),
    )

    fun hotspot(context: Context): Intent {
        val page = Intent().setClassName(SETTINGS, "com.android.settings.TetherSettings")
        val there = context.packageManager.resolveActivity(page, 0)?.activityInfo?.exported == true
        return (if (there) page else Intent(Settings.ACTION_WIRELESS_SETTINGS)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }

    private fun open(context: Context, vararg ways: Intent) {
        ways.any { runCatching { context.startActivity(it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }.isSuccess }
    }

    private const val SETTINGS = "com.android.settings"
}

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
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.transformLatest

/**
 * What a sharing's changes say to the user (card p3-share-screens): kept here until the app is in front to say it once, and a
 * hotspot left on is a notification as well while it is not.
 */
internal object ShareNews {
    const val CHANNEL_ID = "csqtt_share_v1"
    private const val CODE_CHANNEL_ID = "csqtt_share_code_v1"
    private const val NOTICE_ID = 13
    private const val PAST_ID = 14
    private const val CABLE_ID = 16
    private const val PAST_LASTS_MS = 3_000L
    private const val OUTSIDE_LASTS_MS = 1_000L

    private val teller = ShareTeller()
    private val waiting = MutableStateFlow<ShareWord?>(null)
    val word: StateFlow<ShareWord?> = waiting

    /** Sharing was asked for away from the icon: «Главная» begins it as the icon's tap does, with the VPN's own questions. */
    val ask = MutableStateFlow(false)

    /** Said of the hotspot that is on now. */
    @Volatile
    var outsideSaid = false

    /** The notification of it was shown, or csqtt was in front and said it there. */
    @Volatile
    private var pastSaid = false

    /** Said of the computer that is at the cable now, in this run of the VPN. */
    @Volatile
    var cableSaid = false

    @Volatile
    private var cableNoticed = false

    fun cableGone() {
        cableSaid = false
        cableNoticed = false
    }

    /** In front alone: hours later it is no news. */
    fun cableTaken() {
        if (MainActivity.isForeground) waiting.value = ShareWord.CableTaken
    }

    /** It has the phone's internet or ours again. */
    fun cableBack(context: Context) {
        waiting.compareAndSet(ShareWord.CableLost, null)
        cancel(context, CABLE_ID)
    }

    fun cableLost(context: Context) {
        waiting.value = ShareWord.CableLost
        if (!MainActivity.isForeground) runCatching { post(context, CABLE_ID, R.string.share_cable_lost, R.string.share_cable_lost_text) }
    }

    fun hotspotGone() {
        outsideSaid = false
        pastSaid = false
    }

    /** A hotspot that goes past the VPN is said while csqtt is not in front too, once for each; what is said goes as it is over. */
    suspend fun watch(context: Context, past: Flow<Boolean>) = watch(context, past, PAST_ID, over = {}) {
        if (!pastSaid) {
            pastSaid = true
            val text = if (ShareManager.helpsAgain()) R.string.share_strayed_text else R.string.share_notice_past
            if (!MainActivity.isForeground) runCatching { post(context, PAST_ID, R.string.share_outside, text) }
        }
    }

    /** The same of a computer at the cable. */
    suspend fun watchCable(context: Context, past: Flow<Boolean>) = watch(context, past, CABLE_ID, over = { cableNoticed = false }) {
        if (!cableNoticed) {
            cableNoticed = true
            if (!MainActivity.isForeground) runCatching { post(context, CABLE_ID, R.string.share_cable_past, cableText()) }
        }
    }

    suspend fun cableText() = when {
        ShareManager.helpsAgain() -> R.string.share_cable_again
        ShareManager.helpsSoon() -> R.string.share_cable_again_soon
        else -> R.string.share_cable_off
    }

    /** While the phone changes its network it goes nowhere for a moment: that is no end of it. */
    @OptIn(ExperimentalCoroutinesApi::class)
    private suspend fun watch(context: Context, past: Flow<Boolean>, id: Int, over: () -> Unit, say: suspend () -> Unit) {
        past.transformLatest {
            delay(PAST_LASTS_MS)
            emit(it)
        }.collect {
            if (it) return@collect say()
            over()
            cancel(context, id)
        }
    }

    /** Android's word of a hotspot that goes off comes a moment after the sharing's end. */
    @OptIn(ExperimentalCoroutinesApi::class)
    val outside: Flow<Boolean> by lazy {
        ShareManager.outside.transformLatest {
            if (it) delay(OUTSIDE_LASTS_MS) else outsideSaid = false
            emit(it)
        }
    }

    /** As [outside], of the computer at the cable; it ends at once as the cable is no longer shared ([cableWordAfter]). */
    @OptIn(ExperimentalCoroutinesApi::class)
    val cable: Flow<Boolean> by lazy {
        combine(ShareManager.cablePast, ShareManager.cableLook, ::Pair).transformLatest { (past, look) ->
            delay(cableWordAfter(past, look))
            emit(past)
        }.distinctUntilChanged()
    }

    fun changed(context: Context, state: ShareState, trial: Boolean) {
        val word = teller.next(state, trial)
        if (word != null || state !is ShareState.On) waiting.value = word
        when {
            MainActivity.isForeground -> cancel(context)
            state is ShareState.Lost -> runCatching { post(context, NOTICE_ID, R.string.share_outside, R.string.share_notice_past) }
            (state as? ShareState.Off)?.left == true -> runCatching { post(context, NOTICE_ID, R.string.share_left_title, R.string.share_left_text) }
            else -> cancel(context)
        }
    }

    /** True for the one who says it. */
    fun take(context: Context, word: ShareWord): Boolean {
        if (!waiting.compareAndSet(word, null)) return false
        cancel(context, if (word == ShareWord.CableLost) CABLE_ID else NOTICE_ID)
        return true
    }

    fun channel(context: Context): String {
        context.getSystemService(NotificationManager::class.java)?.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, context.getString(R.string.channel_share), NotificationManager.IMPORTANCE_HIGH).apply { setShowBadge(false) },
        )
        return CHANNEL_ID
    }

    /**
     * For the digits of the pairing's code, a change with every tap. Up to the first Android 15 a notification that has changed stands above
     * all others for 10 seconds if its channel has a sound: the digits would come above their buttons, and close them.
     */
    fun codeChannel(context: Context): String {
        context.getSystemService(NotificationManager::class.java)?.createNotificationChannel(
            NotificationChannel(CODE_CHANNEL_ID, context.getString(R.string.channel_share_code), NotificationManager.IMPORTANCE_HIGH).apply {
                setShowBadge(false)
                setSound(null, null)
            },
        )
        return CODE_CHANNEL_ID
    }

    private fun post(context: Context, id: Int, title: Int, text: Int) {
        val open = PendingIntent.getActivity(
            context, 0, Intent(context, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val notice = NotificationCompat.Builder(context, channel(context))
            .setSmallIcon(R.drawable.ic_stat_c)
            .setColor(toneColor(context, Tone.NeedsYou))
            .noticeShape(context, context.getString(title), context.getString(text), null)
            .setContentIntent(open)
            .setLocalOnly(true)
            .addAction(
                0, context.getString(R.string.share_open_setting),
                PendingIntent.getActivity(
                    context, 1, SharePages.hotspot(context), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
                ),
            )
            .build()
        context.getSystemService(NotificationManager::class.java)?.notify(id, notice)
    }

    private fun cancel(context: Context, id: Int = NOTICE_ID) {
        context.getSystemService(NotificationManager::class.java)?.cancel(id)
    }

    /** «раздача: 2 устройства» of the tunnel's notification; null: nothing is shared. */
    fun line(context: Context): String? = (ShareManager.state.value as? ShareState.On)?.let {
        // null: not counted
        if (it.devices == null || it.devices == 0) context.getString(R.string.share_notice_on)
        else russianPlural(context, R.plurals.share_notice_devices, it.devices)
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

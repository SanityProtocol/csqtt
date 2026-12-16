package com.csqtt.client

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import com.csqtt.client.ui.design.Tone
import androidx.core.content.ContextCompat
import kotlinx.coroutines.launch

/**
 * «Новая сеть Wi-Fi: «…»» under «Спрашивать» while the app is not in front (B5f2's notice; P3 B6a-2's two answers and a
 * swipe for «Не сейчас») — quiet,
 * once per network a run meets, private on the lock screen. The card on «Главная» asks the same while the app is in front.
 */
internal object WifiOfferNotice {
    private const val CHANNEL_ID = CsqttConstants.Notifications.WIFI_CHANNEL_ID
    private const val NOTIFICATION_ID = CsqttConstants.Notifications.WIFI_OFFER_NOTIFICATION_ID
    const val ACTION_PAUSE = "com.csqtt.client.WIFI_PAUSE"
    const val ACTION_NO_PAUSE = "com.csqtt.client.WIFI_NO_PAUSE"
    const val ACTION_DISMISS = "com.csqtt.client.WIFI_DISMISS"
    /** B5f2's «Запомнить» of a notice posted before the update (the review's F9): it only takes the notice away. */
    const val ACTION_REMEMBER_OLD = "com.csqtt.client.WIFI_REMEMBER"
    const val EXTRA_NAME = "wifi_name"
    private const val TITLE = "Новая сеть Wi-Fi"

    fun post(context: Context, name: String): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            return false
        }
        val manager = context.getSystemService(NotificationManager::class.java) ?: return false
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, context.getString(R.string.channel_wifi), NotificationManager.IMPORTANCE_LOW).apply {
                description = "Вопрос о новой сети Wi-Fi для автопаузы"
                setShowBadge(false)
            },
        )
        // the offer is replaced, never stacked: an earlier one's network is behind the phone by now
        fun action(action: String, requestCode: Int) = PendingIntent.getBroadcast(
            context,
            requestCode,
            Intent(context, WifiOfferReceiver::class.java).setAction(action)
                .putExtra(EXTRA_NAME, name),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val open = PendingIntent.getActivity(
            context,
            7,
            Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val dismiss = action(ACTION_DISMISS, 9)
        // the lock screen shows that there is a question, never the network's name (F6)
        val public = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_c)
            .setColor(toneColor(context, Tone.NeedsYou))
            .noticeShape(context, TITLE, WifiCopy.OFFER_NOTICE, null)
            .build()
        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_c)
            // a question: orange (P3 B6b-3)
            .setColor(toneColor(context, Tone.NeedsYou))
            // card p3-notices-look: «CSQTT» alone on top — a question about the network, not the connection
            .noticeShape(context, WifiCopy.offer(name), WifiCopy.OFFER_NOTICE, null)
            .setContentIntent(open)
            .setDeleteIntent(dismiss)
            // the board's two (F-Notifications): a swipe is «Не сейчас»
            .addAction(0, WifiCopy.ANSWER_PAUSE, action(ACTION_PAUSE, 8))
            .addAction(0, WifiCopy.ANSWER_NO_PAUSE, action(ACTION_NO_PAUSE, 10))
            .setAutoCancel(true)
            .setSilent(true)
            .setOnlyAlertOnce(true)
            .setLocalOnly(true)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setPublicVersion(public)
            .build()
        return runCatching { manager.notify(NOTIFICATION_ID, notification) }.isSuccess
    }

    fun cancel(context: Context) {
        runCatching { context.getSystemService(NotificationManager::class.java)?.cancel(NOTIFICATION_ID) }
    }
}

/**
 * The notice's answers. Not exported. «Пауза здесь» / «Без паузы» are taken while the switch is on (the user's word about
 * that network, [SettingsStore.answerWifi]); a swipe is «Не сейчас» and marks the network by its name — only while the
 * question still names it, so a late swipe of an older notice marks no newer network.
 */
class WifiOfferReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action
        if (action == WifiOfferNotice.ACTION_REMEMBER_OLD) {
            WifiOfferNotice.cancel(context.applicationContext)
            return
        }
        if (action != WifiOfferNotice.ACTION_PAUSE && action != WifiOfferNotice.ACTION_NO_PAUSE && action != WifiOfferNotice.ACTION_DISMISS) return
        val name = normalizeWifiSsid(intent.getStringExtra(WifiOfferNotice.EXTRA_NAME)) ?: return
        val app = context.applicationContext
        val pending = goAsync()
        TunnelManager.scope.launch {
            try {
                answerWifiOffer(app, name, action)
                // a late action of an earlier offer leaves a newer offer's notice alone
                val offer = TunnelManager.wifiStatus.value?.offer
                if (offer == null || offer == name) WifiOfferNotice.cancel(app)
            } finally {
                pending.finish()
            }
        }
    }
}

/** An answer to «Новая сеть Wi-Fi «[name]»» — the notice's, or «Главная»'s card's ([action]: a WifiOfferNotice action). */
internal suspend fun answerWifiOffer(context: Context, name: String, action: String) {
    when (action) {
        WifiOfferNotice.ACTION_PAUSE -> SettingsStore(context).answerWifiNetwork(name, pause = true)
        WifiOfferNotice.ACTION_NO_PAUSE -> SettingsStore(context).answerWifiNetwork(name, pause = false)
        else -> if (TunnelManager.wifiStatus.value?.offer == name) TunnelService.declineWifiOffer(name)
    }
}

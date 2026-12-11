package com.csqtt.client

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.widget.RemoteViews

class VpnWidgetProvider : AppWidgetProvider() {

    companion object {
        fun updateAllWidgets(context: Context) {
            runCatching {
                val appWidgetManager = AppWidgetManager.getInstance(context)
                val thisWidget = ComponentName(context, VpnWidgetProvider::class.java)
                val appWidgetIds = appWidgetManager.getAppWidgetIds(thisWidget)
                if (appWidgetIds.isNotEmpty()) {
                    val intent = Intent(context, VpnWidgetProvider::class.java).apply {
                        action = AppWidgetManager.ACTION_APPWIDGET_UPDATE
                        putExtra(AppWidgetManager.EXTRA_APPWIDGET_IDS, appWidgetIds)
                    }
                    context.sendBroadcast(intent)
                }
            }
        }
    }

    override fun onUpdate(context: Context, appWidgetManager: AppWidgetManager, appWidgetIds: IntArray) {
        val state = TunnelManager.connectionState.value
        for (appWidgetId in appWidgetIds) {
            updateWidgetState(context, appWidgetManager, appWidgetId, state)
        }
    }

    private fun updateWidgetState(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetId: Int,
        state: ConnectionState,
    ) {
        appWidgetManager.updateAppWidget(appWidgetId, widgetViews(context, appWidgetId, state))
    }
}

/** The widget [appWidgetId] for [state]; a device test applies it for every state (RemoteViews fail only when applied). */
internal fun widgetViews(context: Context, appWidgetId: Int, state: ConnectionState): RemoteViews {
    val views = RemoteViews(context.packageName, R.layout.vpn_widget)

    // F-TileWidget (P3 B6b-3): the C in its state's tone, the state's word, the button's word — all of the state's word
    // alone, which is what redraws the widget (TunnelManager)
    val look = widgetLook(state)
    views.setInt(R.id.widget_roundel, "setColorFilter", toneColor(context, look.tone))
    views.setInt(R.id.widget_c, "setColorFilter", toneInk(context, look.tone))
    views.setTextViewText(R.id.widget_status, look.word)
    views.setTextViewText(R.id.widget_toggle_btn, look.button)
    views.setInt(
        R.id.widget_toggle_btn, "setBackgroundResource",
        if (look.primary) R.drawable.bg_widget_button_primary else R.drawable.bg_widget_button_outline,
    )
    views.setTextColor(
        R.id.widget_toggle_btn,
        context.getColor(if (look.primary) R.color.widget_on_accent else R.color.widget_text),
    )

    val openIntent = Intent(context, MainActivity::class.java).apply {
        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }
    val openPendingIntent = PendingIntent.getActivity(
        context,
        appWidgetId,
        openIntent,
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
    )
    views.setOnClickPendingIntent(R.id.widget_container, openPendingIntent)

    // «Нужна капча» (B5h2): the button opens the captcha itself — a receiver's PendingIntent.send() is a background
    // activity start that Android 14+ blocks (review F3); the widget is redrawn at every label change
    val togglePendingIntent = if (state is ConnectionState.CaptchaNeeded) {
        PendingIntent.getActivity(
            context,
            appWidgetId + 2000,
            ManlCaptchaWebViewManager.promptIntent(context),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
    } else {
        PendingIntent.getBroadcast(
            context,
            appWidgetId + 1000,
            Intent(context, VpnWidgetToggleReceiver::class.java).apply { action = VpnWidgetToggleReceiver.ACTION },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
    }
    views.setOnClickPendingIntent(R.id.widget_toggle_btn, togglePendingIntent)
    return views
}

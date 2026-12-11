package com.csqtt.client

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.widget.RemoteViews
import com.csqtt.client.ui.design.Tone
import android.view.View
import android.os.Bundle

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

    /** Resized: the row or its compact form, by the width it has now (the review's F2). */
    override fun onAppWidgetOptionsChanged(context: Context, appWidgetManager: AppWidgetManager, appWidgetId: Int, newOptions: Bundle) {
        updateWidgetState(context, appWidgetManager, appWidgetId, TunnelManager.connectionState.value)
    }

    private fun updateWidgetState(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetId: Int,
        state: ConnectionState,
    ) {
        val widthDp = runCatching { appWidgetManager.getAppWidgetOptions(appWidgetId).getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH) }
            .getOrDefault(0)
        appWidgetManager.updateAppWidget(appWidgetId, widgetViews(context, appWidgetId, state, widthDp))
    }
}

/**
 * The width from which the widget's whole row fits: the C, «CSQTT» over the state's word, and its longest button
 * («Возобновить»), with its paddings (the review's F2: measured off the render, ~266 dp); narrower, the compact form.
 */
internal const val WIDGET_FULL_FROM_DP = 270

/** The C's drawable for a tone: its ground and ink are resources, so the launcher draws them in the mode it is in (F1). */
internal fun widgetRoundel(tone: Tone): Int = when (tone) {
    Tone.Working, Tone.Done -> R.drawable.widget_roundel_working
    Tone.NeedsYou -> R.drawable.widget_roundel_needs_you
    Tone.Off, Tone.Failed -> R.drawable.widget_roundel_off
}

/**
 * The widget [appWidgetId] for [state] at [widthDp] (0: not known, the whole row); a device test applies it for every state
 * (RemoteViews fail only when applied). F-TileWidget (P3 B6b-3): the C in its state's tone, the state's word, the button's
 * word — all of the state's word alone, which is what redraws the widget (TunnelManager); every colour a resource.
 */
internal fun widgetViews(context: Context, appWidgetId: Int, state: ConnectionState, widthDp: Int = 0): RemoteViews {
    val full = widthDp == 0 || widthDp >= WIDGET_FULL_FROM_DP
    val views = RemoteViews(context.packageName, if (full) R.layout.vpn_widget else R.layout.vpn_widget_compact)
    val look = widgetLook(state)
    views.setImageViewResource(R.id.widget_roundel, widgetRoundel(look.tone))
    views.setTextViewText(R.id.widget_status, look.word)
    if (full) {
        val shown = if (look.primary) R.id.widget_toggle_primary else R.id.widget_toggle_outline
        val hidden = if (look.primary) R.id.widget_toggle_outline else R.id.widget_toggle_primary
        views.setViewVisibility(shown, View.VISIBLE)
        views.setViewVisibility(hidden, View.GONE)
        views.setTextViewText(shown, look.button)
    } else {
        // the C is the button: TalkBack says what a tap does
        views.setContentDescription(R.id.widget_roundel, look.button)
    }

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
    if (full) {
        views.setOnClickPendingIntent(R.id.widget_toggle_primary, togglePendingIntent)
        views.setOnClickPendingIntent(R.id.widget_toggle_outline, togglePendingIntent)
    } else {
        views.setOnClickPendingIntent(R.id.widget_roundel, togglePendingIntent)
    }
    return views
}

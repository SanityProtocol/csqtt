package com.csqtt.client

import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.TextView
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The home-screen widget (P3 B6b-3, F-TileWidget) for every connection state: its RemoteViews apply — a layout or a call
 * RemoteViews refuses fails only there, on the launcher — and say the state's word and the button's.
 */
@RunWith(AndroidJUnit4::class)
class WidgetViewsTest {
    @Test
    fun theWidgetAppliesAndSaysEachState() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val states = listOf(
            ConnectionState.Idle, ConnectionState.Preparing, ConnectionState.Connected(20), ConnectionState.Reconnecting,
            ConnectionState.WaitingForNetwork, ConnectionState.PausedOnWifi, ConnectionState.PausedForWork, ConnectionState.Stopping,
            ConnectionState.CaptchaNeeded, ConnectionState.ServerNotResponding, ConnectionState.Failed("x"),
        )
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            for (state in states) {
                val parent = FrameLayout(context)
                val view: View = widgetViews(context, 1, state).apply(context, parent)
                parent.addView(view, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
                val look = widgetLook(state)
                assertEquals("$state", look.word, view.findViewById<TextView>(R.id.widget_status).text.toString())
                assertEquals("$state", look.button, view.findViewById<TextView>(R.id.widget_toggle_btn).text.toString())
            }
        }
    }
}

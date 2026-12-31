package com.csqtt.client

import android.content.res.Configuration
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.TextView
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The home-screen widget (P3 B6b-3, F-TileWidget) for every connection state, at its whole row and its compact form: its
 * RemoteViews apply — a layout or a call RemoteViews refuses fails only there, on the launcher —, say the state's word and
 * the button's, and take every colour from resources, so a launcher redrawing the kept views in the other mode draws them
 * in it (the review's F1).
 */
@RunWith(AndroidJUnit4::class)
class WidgetViewsTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val states = listOf(
        ConnectionState.Idle, ConnectionState.Preparing, ConnectionState.Connected(20), ConnectionState.Reconnecting,
        ConnectionState.WaitingForNetwork, ConnectionState.PausedOnWifi, ConnectionState.PausedForWork, ConnectionState.Stopping,
        ConnectionState.CaptchaNeeded, ConnectionState.ServerNotResponding, ConnectionState.Failed("x"),
    )

    private fun applied(ctx: android.content.Context, state: ConnectionState, widthDp: Int): View {
        val parent = FrameLayout(ctx)
        return widgetViews(context, 1, state, widthDp).apply(ctx, parent).also {
            parent.addView(it, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
    }

    @Test
    fun theWidgetAppliesAndSaysEachStateAtEitherWidth() {
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            for (state in states) {
                val look = widgetLook(state)
                val full = applied(context, state, 300)
                assertEquals("$state", look.word, full.findViewById<TextView>(R.id.widget_status).text.toString())
                val shown = full.findViewById<TextView>(if (look.primary) R.id.widget_toggle_primary else R.id.widget_toggle_outline)
                val hidden = full.findViewById<TextView>(if (look.primary) R.id.widget_toggle_outline else R.id.widget_toggle_primary)
                assertEquals("$state", View.VISIBLE, shown.visibility)
                assertEquals("$state", View.GONE, hidden.visibility)
                assertEquals("$state", look.button, shown.text.toString())
                // narrower than the row: the C is the button, the word beside it
                val compact = applied(context, state, 150)
                assertEquals("$state", look.word, compact.findViewById<TextView>(R.id.widget_status).text.toString())
                assertTrue("$state", compact.findViewById<ImageView>(R.id.widget_roundel).contentDescription.toString().endsWith(look.button))
                assertNotNull(compact.findViewById<ImageView>(R.id.widget_roundel).drawable)
            }
            // at its narrowest the compact form breaks only between words: each word fits the room at the size it is given
            val density = context.resources.displayMetrics.density
            for (state in states) for (width in listOf(110, 130)) {
                val word = applied(context, state, width).findViewById<TextView>(R.id.widget_status)
                // too long for the smallest size here: the C alone, its word for TalkBack
                if (word.visibility == View.GONE) continue
                val room = (width - 50) * density
                for (part in word.text.toString().split(' ')) {
                    assertTrue("$state at $width dp: «$part» ${word.paint.measureText(part)} > $room", word.paint.measureText(part) <= room + 1f)
                }
            }
        }
    }

    /** A proxy run that waits for the other VPN: its short word whole on the narrowest row, at the usual and a large font. */
    @Test
    fun theWaitForAnotherVpnFitsTheRow() {
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            for (scale in listOf(1.0f, 1.3f)) {
                val ctx = context.createConfigurationContext(Configuration(context.resources.configuration).apply { fontScale = scale })
                val width = widgetFullFromDp(scale)
                for (wait in ProxyWait.entries) {
                    val row = widgetViews(ctx, 1, ConnectionState.WaitingForNetwork, width, proxy = true, wait = wait).apply(ctx, FrameLayout(ctx))
                    val px = (width * ctx.resources.displayMetrics.density).toInt()
                    row.measure(View.MeasureSpec.makeMeasureSpec(px, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED))
                    row.layout(0, 0, row.measuredWidth, row.measuredHeight)
                    val word = row.findViewById<TextView>(R.id.widget_status)
                    assertEquals(wait.short, word.text.toString())
                    assertEquals("$wait at $scale is cut", 0, word.layout.getEllipsisCount(0))
                }
            }
        }
    }

    @Test
    fun theColoursFollowTheLaunchersMode() {
        val night = context.createConfigurationContext(Configuration(context.resources.configuration).apply {
            uiMode = (uiMode and Configuration.UI_MODE_NIGHT_MASK.inv()) or Configuration.UI_MODE_NIGHT_YES
        })
        val day = context.createConfigurationContext(Configuration(context.resources.configuration).apply {
            uiMode = (uiMode and Configuration.UI_MODE_NIGHT_MASK.inv()) or Configuration.UI_MODE_NIGHT_NO
        })
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            for ((ctx, text) in listOf(night to night.getColor(R.color.widget_text), day to day.getColor(R.color.widget_text))) {
                val view = applied(ctx, ConnectionState.Connected(20), 300)
                assertEquals("the outline button's word in the launcher's mode", text, view.findViewById<TextView>(R.id.widget_toggle_outline).currentTextColor)
                assertEquals(text, view.findViewById<TextView>(R.id.widget_title).currentTextColor)
            }
        }
    }
}

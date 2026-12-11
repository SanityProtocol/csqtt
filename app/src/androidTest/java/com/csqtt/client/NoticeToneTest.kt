package com.csqtt.client

import android.app.NotificationManager
import androidx.compose.ui.graphics.toArgb
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.csqtt.client.ui.design.DarkPalette
import com.csqtt.client.ui.design.LightPalette
import com.csqtt.client.ui.design.Tone
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Every notice carries its state's colour (P3 B6b-3, F-Notifications' legend; the review's F7): a stop and a subscription's
 * failure red, the Wi-Fi question orange, the tunnel's notice its state's — in the palette of the shade's light or dark.
 */
@RunWith(AndroidJUnit4::class)
class NoticeToneTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val manager get() = context.getSystemService(NotificationManager::class.java)

    @After
    fun clear() {
        manager.cancel(CsqttConstants.Notifications.STOP_NOTIFICATION_ID)
        manager.cancel("b6b3-test", CsqttConstants.Notifications.SUBSCRIPTION_NOTIFICATION_ID)
        manager.cancel(CsqttConstants.Notifications.WIFI_OFFER_NOTIFICATION_ID)
    }

    private fun posted(id: Int, tag: String? = null): Int {
        var color = 0
        val deadline = System.currentTimeMillis() + 5_000
        while (System.currentTimeMillis() < deadline) {
            manager.activeNotifications.firstOrNull { it.id == id && it.tag == tag }?.let { color = it.notification.color }
            if (color != 0) return color
            Thread.sleep(100)
        }
        return color
    }

    @Test
    fun eachNoticeIsInItsTone() {
        val failed = toneColor(context, Tone.Failed)
        val needsYou = toneColor(context, Tone.NeedsYou)
        assertTrue(failed in listOf(LightPalette.danger.toArgb(), DarkPalette.danger.toArgb()))
        StopNotice.post(context, "Войдите в VK заново")
        assertEquals("a stop: red", failed, posted(CsqttConstants.Notifications.STOP_NOTIFICATION_ID))
        BackgroundNotice.post(context, CsqttConstants.Notifications.SUBSCRIPTION_NOTIFICATION_ID, "Подписка «Тест» не обновилась", "x", "b6b3-test")
        assertEquals("a failure in the background: red", failed, posted(CsqttConstants.Notifications.SUBSCRIPTION_NOTIFICATION_ID, "b6b3-test"))
        WifiOfferNotice.post(context, "b6b3-test-net")
        assertEquals("a question: orange", needsYou, posted(CsqttConstants.Notifications.WIFI_OFFER_NOTIFICATION_ID))
        // the tunnel's notice by its state's disc, one mapping with Home's C
        assertEquals(toneColor(context, Tone.Working), tunnelNotification(context, tunnelNoticeFor(ConnectionState.Connecting, "", 0, 20)).color)
        assertEquals(needsYou, tunnelNotification(context, tunnelNoticeFor(ConnectionState.CaptchaNeeded, "", 0, 20)).color)
    }
}

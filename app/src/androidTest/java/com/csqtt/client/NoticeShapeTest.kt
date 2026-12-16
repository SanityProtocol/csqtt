package com.csqtt.client

import android.app.Notification
import android.app.NotificationManager
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.TextView
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.After
import org.junit.Before
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith

/**
 * One shape for every notice (card p3-notices-look; the operator, 2026-12-13): the connection, a VPS or a subscription in
 * the header's sub text, the state in bold and its line under it in our own body — two rows closed, the same two whole
 * opened — and a Wi-Fi pause that names its network keeps a lock-screen copy without it.
 */
@RunWith(AndroidJUnit4::class)
class NoticeShapeTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val manager get() = context.getSystemService(NotificationManager::class.java)

    @Before
    @After
    fun clear() {
        manager.cancel(CsqttConstants.Notifications.STOP_NOTIFICATION_ID)
        manager.cancel("shape-test", CsqttConstants.Notifications.SUBSCRIPTION_NOTIFICATION_ID)
        manager.cancel(CsqttConstants.Notifications.WIFI_OFFER_NOTIFICATION_ID)
    }

    /** The texts of a custom body as the shade inflates it, in order. */
    @Suppress("DEPRECATION")
    private fun body(views: android.widget.RemoteViews?): List<String> {
        assertNotNull("a body of our own", views)
        val root = FrameLayout(context)
        val view = views!!.apply(context, root)
        val out = ArrayList<String>()
        fun walk(v: View) {
            if (v is TextView && v.visibility == View.VISIBLE) out += v.text.toString()
            if (v is ViewGroup) for (i in 0 until v.childCount) walk(v.getChildAt(i))
        }
        walk(view)
        return out
    }

    @Suppress("DEPRECATION")
    private fun shapeOf(n: Notification, header: String?, title: String, line: String) {
        // the system's header over our body on every Android (the review's N2): without the decorated template Android 8–11
        // would draw our rows alone
        assertEquals(Notification.DecoratedCustomViewStyle::class.java.name, n.extras.getString(Notification.EXTRA_TEMPLATE))
        assertEquals("the closed body is the two-row one", R.layout.notice_small, n.contentView.layoutId)
        assertEquals("the opened body is the whole one", R.layout.notice_big, n.bigContentView.layoutId)
        assertEquals(header, n.extras.getCharSequence(Notification.EXTRA_SUB_TEXT)?.toString())
        assertEquals(title, n.extras.getCharSequence(Notification.EXTRA_TITLE)?.toString())
        val rows = listOf(title) + listOfNotNull(line.ifEmpty { null })
        assertEquals("closed: the state and its line", rows, body(n.contentView))
        assertEquals("opened: the same, whole", rows, body(n.bigContentView))
    }

    /** The notice of [id] once it carries [title]: the post is queued, an older one of the id may stand a moment (N3). */
    private fun posted(id: Int, tag: String? = null, title: String): Notification {
        val deadline = System.currentTimeMillis() + 5_000
        while (System.currentTimeMillis() < deadline) {
            manager.activeNotifications.firstOrNull {
                it.id == id && it.tag == tag && it.notification.extras.getCharSequence(Notification.EXTRA_TITLE)?.toString() == title
            }?.let { return it.notification }
            Thread.sleep(100)
        }
        throw AssertionError("not posted: $id")
    }

    @Test
    fun theTunnelsNoticeNamesItsConnectionOnTop() {
        val connected = tunnelNotification(context, tunnelNoticeFor(ConnectionState.Connected(20), "↓ 1 МБ/с", 20, 20), "Albania X", 1_000L)
        shapeOf(connected, "Albania X", "Подключено · потоки 20 / 20", "↓ 1 МБ/с")
        assertEquals(Notification.VISIBILITY_PUBLIC, connected.visibility)
        assertNull(connected.publicVersion)
        // a transition with no line: one row, and no name for a run whose profile names are not read yet
        shapeOf(tunnelNotification(context, tunnelNoticeFor(ConnectionState.Preparing, "", 0, 20)), null, "Подключение…", "")
    }

    @Test
    fun aWifiPauseNamesItsNetworkAndTheLockScreensCopyDoesNot() {
        val named = tunnelNotification(context, tunnelNoticeFor(ConnectionState.PausedOnWifi, "", 0, 20, wifi = "home wifi"), "Albania X")
        shapeOf(named, "Albania X", "Пауза Wi-Fi · home wifi", WIFI_PAUSE_LINE)
        assertEquals(Notification.VISIBILITY_PRIVATE, named.visibility)
        val public = named.publicVersion
        assertNotNull(public)
        shapeOf(public!!, "Albania X", "Пауза Wi-Fi", WIFI_PAUSE_LINE)
        // no network known: the notice names none and is public as before
        val bare = tunnelNotification(context, tunnelNoticeFor(ConnectionState.PausedOnWifi, "", 0, 20), "Albania X")
        assertEquals(Notification.VISIBILITY_PUBLIC, bare.visibility)
        shapeOf(bare, "Albania X", "Пауза Wi-Fi", WIFI_PAUSE_LINE)
    }

    @Test
    fun theOtherNoticesTakeTheSameShape() {
        StopNotice.post(context, "Сервер не отвечает", connection = "Albania X")
        shapeOf(posted(CsqttConstants.Notifications.STOP_NOTIFICATION_ID, title = "CSQTT отключён"), "Albania X", "CSQTT отключён", "Сервер не отвечает")
        BackgroundNotice.post(context, CsqttConstants.Notifications.SUBSCRIPTION_NOTIFICATION_ID, "Подписка не обновилась", "x", "shape-test", header = "Мой VPN")
        shapeOf(posted(CsqttConstants.Notifications.SUBSCRIPTION_NOTIFICATION_ID, "shape-test", "Подписка не обновилась"), "Мой VPN", "Подписка не обновилась", "x")
        // a question about the network: «CSQTT» alone on top; the lock screen's copy names no network
        WifiOfferNotice.post(context, "home wifi")
        val offer = posted(CsqttConstants.Notifications.WIFI_OFFER_NOTIFICATION_ID, title = WifiCopy.offer("home wifi"))
        shapeOf(offer, null, WifiCopy.offer("home wifi"), WifiCopy.OFFER_NOTICE)
        shapeOf(offer.publicVersion!!, null, "Новая сеть Wi-Fi", WifiCopy.OFFER_NOTICE)
    }
}

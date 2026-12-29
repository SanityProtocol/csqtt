package com.csqtt.client

import com.csqtt.client.ui.tunnel.PanelReadings
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Item 43: each opening of an accounts list asks the server's panel, and an old answer never covers a newer word. */
class PanelReadingsTest {
    private val readings = PanelReadings()
    private val shown = mutableListOf<String>()

    @Test
    fun anAnswerFromBeforeANewerOneIsDropped() = runBlocking {
        val slow = CompletableDeferred<String>()
        val first = launch { readings.read(1, { slow.await() }) { shown += it } }
        yield()
        readings.read(1, { "newer" }) { shown += it }
        assertTrue("the first one is still asked", readings.asking(1))
        slow.complete("older")
        first.join()
        assertEquals(listOf("newer"), shown)
        assertFalse(readings.asking(1))
    }

    @Test
    fun anAnswerAskedBeforeOrDuringAnActIsDroppedOnceItIsDone() = runBlocking {
        val before = CompletableDeferred<String>()
        val during = CompletableDeferred<String>()
        val a = launch { readings.read(1, { before.await() }) { shown += it } }
        yield()
        var b: kotlinx.coroutines.Job? = null
        readings.act(1) {
            b = launch { readings.read(1, { during.await() }) { shown += it } }
            yield()
            shown += "given"
        }
        before.complete("none")
        during.complete("none too")
        a.join()
        b!!.join()
        assertEquals(listOf("given"), shown)
        readings.read(1, { "after" }) { shown += it }
        assertEquals(listOf("given", "after"), shown)
    }

    /** A profile's place goes to a new server once its old one is deleted, or its server is made anew (item 43's review). */
    @Test
    fun anotherServerOnTheProfileTakesNothingAskedOfTheOldOne() = runBlocking {
        val panel = ServerPanel(1, "vpn.example.net", 46002, "p", "w")
        assertFalse("the first one seen", readings.another(1, panel))
        assertFalse("the same one", readings.another(1, panel.copy()))
        val old = CompletableDeferred<String>()
        val first = launch { readings.read(1, { old.await() }) { shown += it } }
        yield()
        assertFalse("another profile's", readings.another(2, panel.copy(profile = 2)))
        assertTrue("made anew for its owner's proxy alone", readings.another(1, panel.copy(localOnly = true)))
        old.complete("the old server's")
        first.join()
        assertEquals(emptyList<String>(), shown)
        readings.read(1, { "the new one's" }) { shown += it }
        assertEquals(listOf("the new one's"), shown)
        assertTrue("a server on swgPanel in its place", readings.another(1, SwgRef("panel", "node", "awg0")))
    }

    /** A panel open only on its server is not dialled, by either way: its words stand at once (item 43). */
    @Test
    fun aPanelOpenOnlyOnItsServerIsNotAsked() {
        val dialler = TunnelDial.dialler
        var dialled = 0
        TunnelDial.dialler = { _, _ -> dialled++; Dialled.NoVpn }
        try {
            fun panel(local: Boolean) = ServerPanel(1, "127.0.0.1", 1, "p", "w", localOnly = local)
            assertEquals(ServerVkAccount.Outcome.Failed("no way", local = true), ServerVkAccount.status(panel(local = true), null).outcome)
            assertEquals(ServerDionAccount.Outcome.Failed("no way", local = true), ServerDionAccount.status(panel(local = true), null).outcome)
            assertEquals(0, dialled)
            assertTrue(ServerVkAccount.status(panel(local = false), null).outcome is ServerVkAccount.Outcome.Failed)
            assertEquals(1, dialled)
        } finally {
            TunnelDial.dialler = dialler
        }
    }

    @Test
    fun aListClosedWhileThePanelIsAskedLeavesNothingAsking() = runBlocking {
        val reading = launch { readings.read(1, { CompletableDeferred<String>().await() }) { shown += it } }
        yield()
        assertTrue(readings.asking(1))
        assertFalse("another server's", readings.asking(2))
        reading.cancel()
        reading.join()
        assertFalse(readings.asking(1))
        assertEquals(emptyList<String>(), shown)
    }

    @Test
    fun aFailuresReasonNamesNoAddress() {
        val address = "203.0.113.7"
        val reasons = mapOf(
            java.net.SocketTimeoutException("failed to connect to /$address (port 46002)") to "нет ответа за отведённое время",
            java.net.ConnectException("Failed to connect to /$address:46002") to "соединиться не удалось",
            java.net.UnknownHostException("Unable to resolve host \"$address\"") to "имя сервера не найдено",
            javax.net.ssl.SSLHandshakeException("connection closed") to "соединение оборвалось",
            java.net.SocketException("Connection reset") to "соединение оборвалось",
            java.io.IOException("unexpected end of stream on https://$address:46002/...") to "соединение оборвалось",
            javax.net.ssl.SSLHandshakeException("Handshake failed") to "ошибка TLS",
            java.io.IOException("odd $address") to "IOException",
        )
        for ((failure, reason) in reasons) assertEquals(reason, ServerVkAccount.failureReason(failure))
    }
}

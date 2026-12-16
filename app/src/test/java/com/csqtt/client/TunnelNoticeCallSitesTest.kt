package com.csqtt.client

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * The tunnel notice a transition posts is titled by the state it enters (P3 B6b-3; the design's Round 2, the review's F3
 * and F7): the service posts right after it changes the run's inputs, before the combined flow has moved, so a notice is
 * built from `TunnelManager.currentConnectionState()` (derived at once) or an explicit state — never from the flow's
 * value, which would title a start «Отключено». The call sites are read from the source, as StringsInResourcesTest reads.
 */
class TunnelNoticeCallSitesTest {
    private val source: String = listOf(File("app/src/main/java/com/csqtt/client/TunnelService.kt"), File("src/main/java/com/csqtt/client/TunnelService.kt"))
        .first(File::isFile).readText()

    @Test
    fun `a notice is built from the state derived at once or one named, never the flow's`() {
        assertTrue(
            "the builder's default is the derived state",
            source.contains("private fun createNotification(line: String = \"\", state: ConnectionState = TunnelManager.currentConnectionState()): Notification"),
        )
        val built = Regex("""createNotification\(([^()]*(?:\([^()]*\))?[^()]*)\)""").findAll(source).map { it.groupValues[1] }.toList()
        assertTrue("found ${built.size}", built.size >= 5)
        for (args in built) {
            assertTrue("a notice from the flow's value: createNotification($args)", !args.contains("connectionState.value"))
        }
        // the status loop alone builds from the flow, whose state it is reporting
        assertEquals(1, Regex("""noticeParts\(statusText\(state\), state\)""").findAll(source).count())
        assertTrue(source.contains("val state = TunnelManager.connectionState.value\n        val parts = noticeParts(statusText(state), state)"))
    }

    @Test
    fun `a pause's end says the start it begins`() {
        assertTrue(
            source.contains("updateNotification(createNotification(state = ConnectionState.Preparing))\n        if (!restoreTunnel()) stopTunnel()"),
        )
    }
}

package com.csqtt.client

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NotificationThrottleTest {
    @Test
    fun screenOffPostsNothing() {
        val throttle = NotificationThrottle(5_000)
        assertFalse(throttle.shouldPost("Подключено", "a", 0, screenOn = false))
        assertFalse(throttle.shouldPost("Переподключение…", "b", 10_000, screenOn = false))
    }

    @Test
    fun textChangesAreAtLeastFiveSecondsApart() {
        val throttle = NotificationThrottle(5_000)
        assertTrue(throttle.shouldPost("S", "a", 0, screenOn = true))
        assertFalse(throttle.shouldPost("S", "b", 2_000, screenOn = true))
        assertFalse(throttle.shouldPost("S", "b", 4_999, screenOn = true))
        assertTrue(throttle.shouldPost("S", "b", 5_000, screenOn = true))
    }

    @Test
    fun anUnchangedTextIsNotPostedWhileShown() {
        val throttle = NotificationThrottle(5_000)
        assertTrue(throttle.shouldPost("S", "a", 0, screenOn = true))
        assertFalse(throttle.shouldPost("S", "a", 60_000, screenOn = true) { true })
        // swiped away or replaced: posted again
        assertTrue(throttle.shouldPost("S", "a", 60_000, screenOn = true) { false })
    }

    @Test
    fun aStateChangeIsPostedAtOnce() {
        val throttle = NotificationThrottle(5_000)
        assertTrue(throttle.shouldPost("Подключено", "a", 0, screenOn = true))
        assertTrue(throttle.shouldPost("Переподключение…", "a", 100, screenOn = true))
    }

    /** The sharing's button goes at its tap (card p3-share-small); the number of its devices waits as the figures do. */
    @Test
    fun aSharingThatBeginsOrEndsIsPostedAtOnce() {
        val throttle = NotificationThrottle(5_000)
        val state = ConnectionState.Connected(3)
        fun posts(share: String?, nowMs: Long): Boolean {
            val parts = NoticeParts(tunnelNoticeFor(state, "", 3, 3), "Хельсинки", null, share)
            return throttle.shouldPost(parts.atOnce(state), parts.said, nowMs, screenOn = true)
        }
        assertTrue(posts(null, 0))
        assertTrue(posts("раздача: 1 устройство", 100))
        assertFalse(posts("раздача: 2 устройства", 200))
        assertTrue(posts(null, 300))
        assertFalse(posts(null, 400))
    }

    @Test
    fun invalidateLetsTheNextPostThrough() {
        val throttle = NotificationThrottle(5_000)
        assertTrue(throttle.shouldPost("S", "a", 0, screenOn = true))
        throttle.invalidate()
        assertTrue(throttle.shouldPost("S", "a", 1, screenOn = true))
    }
}

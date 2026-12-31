// SPDX-FileCopyrightText: 2026 SanityProtocol
// SPDX-License-Identifier: PolyForm-Noncommercial-1.0.0
package com.csqtt.deploy.ssh

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 2.6.1 item 13: a slow link that still carries an upload is no lost link, a dead one still is (the zoo guest, 2026-12-21:
 * at ~70 KB/s every try of the 17 MB core was cut after ~35 s by three unanswered pings).
 */
class KeepAliveTest {
    private val s = 1_000_000_000L
    private val now = 10_000 * s

    @Test
    fun threeUnansweredPingsLoseTheLinkUnlessTheServerTookPartOfAnUploadMeanwhile() {
        // no upload on this session: sshj's own rule, three pings unanswered
        assertFalse(linkLost(2, 3, 10, 0, now))
        assertTrue(linkLost(3, 3, 10, 0, now))
        // the server granted more window 5 s ago: the pings wait behind the upload's data, the link is alive
        assertFalse(linkLost(3, 3, 10, now - 5 * s, now))
        assertFalse(linkLost(9, 3, 10, now - 29 * s, now))
        // nothing taken for longer than three intervals: lost, as before
        assertTrue(linkLost(3, 3, 10, now - 31 * s, now))
        // answered pings never lose it
        assertFalse(linkLost(0, 3, 10, now - 600 * s, now))
    }
}

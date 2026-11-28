package com.csqtt.client

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class VkModePolicyTest {
    @Test
    fun autoVkHashSelectsAutoVkWorkMode() {
        assertEquals(
            CsqttConstants.VkAuth.MODE_AUTO_JS,
            vkAuthModeForHashMode(
                CsqttConstants.VkAutoHash.MODE_AUTO_JS,
                CsqttConstants.VkAuth.MODE_CALLS,
            ),
        )
    }

    @Test
    fun autoVkWorkModeSelectsAutoVkHashes() {
        assertEquals(
            CsqttConstants.VkAutoHash.MODE_AUTO_JS,
            vkHashModeForAuthMode(
                CsqttConstants.VkAuth.MODE_AUTO_JS,
                CsqttConstants.VkAutoHash.MODE_AUTO_API,
                hasVkToken = true,
            ),
        )
    }

    @Test
    fun autoApiHashLeavesAutoVkWorkMode() {
        assertEquals(
            CsqttConstants.VkAuth.MODE_CALLS,
            vkAuthModeForHashMode(
                CsqttConstants.VkAutoHash.MODE_AUTO_API,
                CsqttConstants.VkAuth.MODE_AUTO_JS,
            ),
        )
    }

    @Test
    fun autoWorkModeMovesAutoVkHashesToAvailableNonVkMode() {
        assertEquals(
            CsqttConstants.VkAutoHash.MODE_AUTO_API,
            vkHashModeForAuthMode(
                CsqttConstants.VkAuth.MODE_CALLS,
                CsqttConstants.VkAutoHash.MODE_AUTO_JS,
                hasVkToken = true,
            ),
        )
        assertEquals(
            CsqttConstants.VkAutoHash.MODE_MANUAL,
            vkHashModeForAuthMode(
                CsqttConstants.VkAuth.MODE_CALLS,
                CsqttConstants.VkAutoHash.MODE_AUTO_JS,
                hasVkToken = false,
            ),
        )
    }

    @Test
    fun manualHashLeavesAutoVkWorkMode() {
        assertEquals(
            CsqttConstants.VkAuth.MODE_CALLS,
            vkAuthModeForHashMode(
                CsqttConstants.VkAutoHash.MODE_MANUAL,
                CsqttConstants.VkAuth.MODE_AUTO_JS,
            ),
        )
    }

    @Test
    fun unavailableManualHashStaysInCurrentProcessWhileAutoHashIsReplaced() {
        assertEquals(
            false,
            shouldReplaceUnavailableVkHash(CsqttConstants.VkAutoHash.MODE_MANUAL),
        )
        assertEquals(
            true,
            shouldReplaceUnavailableVkHash(CsqttConstants.VkAutoHash.MODE_AUTO_API),
        )
        assertEquals(
            true,
            shouldReplaceUnavailableVkHash(CsqttConstants.VkAutoHash.MODE_AUTO_JS),
        )
    }

    /** A link on «Авто ВК» whose owner's server sent its hashes, and an old link with its owner's token on «Ручной». */
    private fun correction(
        linkMode: Boolean = true,
        runKnown: Boolean = true,
        runsHere: Boolean = false,
        ownerHashes: Boolean = false,
        linkToken: Boolean = false,
        authMode: String = CsqttConstants.VkAuth.MODE_CALLS,
        hashMode: String = CsqttConstants.VkAutoHash.MODE_AUTO_API,
    ) = linkModeCorrection(linkMode, runKnown, runsHere, ownerHashes, linkToken, authMode, hashMode)

    @Test
    fun aLinksPinnedModesAreStoredAsTheyAreInForce() {
        assertEquals(
            LinkModeCorrection.AuthCalls,
            correction(ownerHashes = true, authMode = CsqttConstants.VkAuth.MODE_AUTO_JS),
        )
        assertEquals(
            LinkModeCorrection.HashAutoApi,
            correction(linkToken = true, hashMode = CsqttConstants.VkAutoHash.MODE_MANUAL),
        )
        // both at once: the creds mode first, the hash mode at the effect's next run
        assertEquals(
            LinkModeCorrection.AuthCalls,
            correction(
                ownerHashes = true, linkToken = true,
                authMode = CsqttConstants.VkAuth.MODE_AUTO_JS, hashMode = CsqttConstants.VkAutoHash.MODE_MANUAL,
            ),
        )
    }

    @Test
    fun nothingIsCorrectedBeforeTheRunWasReadOrUnderATunnelOnTheProfile() {
        for (ownerHashes in listOf(true, false)) {
            val authMode = if (ownerHashes) CsqttConstants.VkAuth.MODE_AUTO_JS else CsqttConstants.VkAuth.MODE_CALLS
            val hashMode = if (ownerHashes) CsqttConstants.VkAutoHash.MODE_AUTO_API else CsqttConstants.VkAutoHash.MODE_MANUAL
            fun of(runKnown: Boolean, runsHere: Boolean) = correction(
                runKnown = runKnown, runsHere = runsHere, ownerHashes = ownerHashes, linkToken = !ownerHashes,
                authMode = authMode, hashMode = hashMode,
            )
            // «not read yet» is not «no run»: the screen was made again with the tunnel on, and nothing is written
            assertNull(of(runKnown = false, runsHere = false))
            assertNull(of(runKnown = true, runsHere = true))
            assertNull(of(runKnown = false, runsHere = true))
            assertNotNull(of(runKnown = true, runsHere = false))
        }
    }

    @Test
    fun nothingIsCorrectedThatALinkDoesNotPin() {
        // a profile of the user's own server, whatever it holds
        assertNull(
            correction(
                linkMode = false, ownerHashes = true, linkToken = true,
                authMode = CsqttConstants.VkAuth.MODE_AUTO_JS, hashMode = CsqttConstants.VkAutoHash.MODE_MANUAL,
            ),
        )
        // a link with neither hashes nor a token pins nothing
        assertNull(correction(authMode = CsqttConstants.VkAuth.MODE_AUTO_JS, hashMode = CsqttConstants.VkAutoHash.MODE_MANUAL))
        // the modes the link runs with are stored already
        assertNull(correction(ownerHashes = true, authMode = CsqttConstants.VkAuth.MODE_CALLS))
        assertNull(correction(ownerHashes = true, authMode = CsqttConstants.VkAuth.MODE_CAPTCHA))
        assertNull(correction(linkToken = true, hashMode = CsqttConstants.VkAutoHash.MODE_AUTO_API))
        assertNull(correction(linkToken = true, hashMode = CsqttConstants.VkAutoHash.MODE_AUTO_JS))
        // hashes pin the creds mode only, a token the hash mode only
        assertNull(correction(ownerHashes = true, hashMode = CsqttConstants.VkAutoHash.MODE_MANUAL))
        assertNull(correction(linkToken = true, authMode = CsqttConstants.VkAuth.MODE_AUTO_JS))
    }

    @Test
    fun autoVkWarningAppearsOnlyWhenEnteringTheModeWithoutAcknowledgement() {
        assertEquals(
            true,
            shouldConfirmAutoJsMode(
                currentMode = CsqttConstants.VkAuth.MODE_CALLS,
                requestedMode = CsqttConstants.VkAuth.MODE_AUTO_JS,
                warningAcknowledged = false,
            ),
        )
        assertEquals(
            false,
            shouldConfirmAutoJsMode(
                currentMode = CsqttConstants.VkAuth.MODE_AUTO_JS,
                requestedMode = CsqttConstants.VkAuth.MODE_AUTO_JS,
                warningAcknowledged = false,
            ),
        )
        assertEquals(
            false,
            shouldConfirmAutoJsMode(
                currentMode = CsqttConstants.VkAuth.MODE_CALLS,
                requestedMode = CsqttConstants.VkAuth.MODE_AUTO_JS,
                warningAcknowledged = true,
            ),
        )
    }
}

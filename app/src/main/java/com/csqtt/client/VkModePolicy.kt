package com.csqtt.client

internal data class VkModeSelection(
    val authMode: String,
    val hashMode: String,
)

internal fun normalizeVkModeSelection(
    requestedAuthMode: String?,
    requestedHashMode: String?,
    hasVkToken: Boolean,
): VkModeSelection {
    val authMode = when (requestedAuthMode) {
        CsqttConstants.VkAuth.MODE_CAPTCHA -> CsqttConstants.VkAuth.MODE_CAPTCHA
        CsqttConstants.VkAuth.MODE_AUTO_JS -> CsqttConstants.VkAuth.MODE_AUTO_JS
        else -> CsqttConstants.VkAuth.MODE_CALLS
    }
    val hashMode = when (requestedHashMode) {
        "auto", CsqttConstants.VkAutoHash.MODE_AUTO_API -> CsqttConstants.VkAutoHash.MODE_AUTO_API
        CsqttConstants.VkAutoHash.MODE_AUTO_JS -> CsqttConstants.VkAutoHash.MODE_AUTO_JS
        else -> CsqttConstants.VkAutoHash.MODE_MANUAL
    }
    return when {
        authMode == CsqttConstants.VkAuth.MODE_AUTO_JS ||
            hashMode == CsqttConstants.VkAutoHash.MODE_AUTO_JS ->
            VkModeSelection(
                authMode = CsqttConstants.VkAuth.MODE_AUTO_JS,
                hashMode = CsqttConstants.VkAutoHash.MODE_AUTO_JS,
            )
        else -> VkModeSelection(authMode = authMode, hashMode = hashMode)
    }
}

internal fun vkHashModeForAuthMode(
    requestedAuthMode: String,
    currentHashMode: String?,
    hasVkToken: Boolean,
): String = when (requestedAuthMode) {
    CsqttConstants.VkAuth.MODE_AUTO_JS -> CsqttConstants.VkAutoHash.MODE_AUTO_JS
    CsqttConstants.VkAuth.MODE_CALLS -> if (currentHashMode == CsqttConstants.VkAutoHash.MODE_AUTO_JS) {
        if (hasVkToken) CsqttConstants.VkAutoHash.MODE_AUTO_API else CsqttConstants.VkAutoHash.MODE_MANUAL
    } else {
        normalizeVkModeSelection(requestedAuthMode, currentHashMode, hasVkToken).hashMode
    }
    else -> normalizeVkModeSelection(requestedAuthMode, currentHashMode, hasVkToken).hashMode
}

internal fun vkAuthModeForHashMode(requestedHashMode: String, currentAuthMode: String?): String =
    when (requestedHashMode) {
        CsqttConstants.VkAutoHash.MODE_AUTO_JS -> CsqttConstants.VkAuth.MODE_AUTO_JS
        CsqttConstants.VkAutoHash.MODE_AUTO_API -> CsqttConstants.VkAuth.MODE_CALLS
        else -> if (currentAuthMode == CsqttConstants.VkAuth.MODE_AUTO_JS) {
            CsqttConstants.VkAuth.MODE_CALLS
        } else {
            normalizeVkModeSelection(currentAuthMode, requestedHashMode, false).authMode
        }
    }

internal fun shouldReplaceUnavailableVkHash(hashMode: String): Boolean =
    hashMode != CsqttConstants.VkAutoHash.MODE_MANUAL

/** What «Туннель» stores for a link whose stored modes the link cannot run with ([linkModeCorrection]). */
internal enum class LinkModeCorrection {
    /** The link's hashes rule «Авто ВК» out: the creds mode is stored as «Авто». */
    AuthCalls,

    /** The link's own token rules the manual hashes out: the hash mode is stored as «Авто API». */
    HashAutoApi,
}

/**
 * The modes a participant's link pins are stored as they are in force, so that a run reads what the screen shows:
 * which of the two «Туннель» writes now, null for neither. Not while the tunnel is on for the profile ([runsHere]): a
 * correction written under a running tunnel reads as a change of the user's that waits for a reconnect (card
 * p3-apply-bar). And not before the run was read once ([runKnown]): for the first moments of a screen «no run» and «not
 * read yet» are the same null, and the correction was then written under a running tunnel all the same. Nothing is
 * lost by waiting: a run takes the modes in force from the link, whatever is stored.
 */
internal fun linkModeCorrection(
    linkMode: Boolean,
    runKnown: Boolean,
    runsHere: Boolean,
    ownerHashes: Boolean,
    linkToken: Boolean,
    authMode: String,
    hashMode: String,
): LinkModeCorrection? = when {
    !linkMode || !runKnown || runsHere -> null
    ownerHashes && authMode == CsqttConstants.VkAuth.MODE_AUTO_JS -> LinkModeCorrection.AuthCalls
    linkToken && hashMode == CsqttConstants.VkAutoHash.MODE_MANUAL -> LinkModeCorrection.HashAutoApi
    else -> null
}

internal fun shouldConfirmAutoJsMode(
    currentMode: String,
    requestedMode: String,
    warningAcknowledged: Boolean,
): Boolean =
    !warningAcknowledged &&
        currentMode != CsqttConstants.VkAuth.MODE_AUTO_JS &&
        requestedMode == CsqttConstants.VkAuth.MODE_AUTO_JS

package com.csqtt.client

import com.csqtt.client.ui.legacy.utils.parseCsqttLink
import com.csqtt.client.ui.legacy.utils.peerAddress
import kotlinx.coroutines.flow.first

data class ConnectionSource(
    val peer: String,
    val password: String,
    val hashes: String,
    val hashesFromLink: Boolean,
    val vkAccessToken: String,
    val tokenFromLink: Boolean,
)

/**
 * S8: the owner's hashes the server sent for this password (`{"version":1,"hashes":[…]}`), checked like a link's: 1 to
 * 16 distinct entries of 16–128 characters with no whitespace or separator. Null for anything else, so an empty or
 * broken set never replaces a working one.
 */
internal object ReceivedHashes {
    fun parse(json: String): List<String>? = runCatching {
        val root = org.json.JSONObject(json)
        if (root.optInt("version", 0) != 1) return null
        val array = root.getJSONArray("hashes")
        val hashes = (0 until array.length()).map { array.getString(it).trim() }
        hashes.takeIf { list ->
            list.size in 1..16 && list.distinct().size == list.size &&
                list.all { h -> h.length in 16..128 && h.none { it.isWhitespace() || it == ',' || it == '+' } }
        }
    }.getOrNull()

    /** The owner's set a participant connects with — and the screen shows (review F4): what the server last sent, else the link's own. */
    fun ownerSet(linkHashes: List<String>, received: List<String>): List<String> = received.ifEmpty { linkHashes }
}

/** A participant's hashes: the owner's from the link minus the ones taken out, then the participant's own. */
internal fun participantHashes(linkHashes: List<String>, removed: Set<String>, ownHashes: String): String =
    (linkHashes.filterNot { it in removed } + ownHashes.split(Regex("[,\\s\\n]+")))
        .map(String::trim).filter(String::isNotEmpty).distinct().joinToString(",")

/**
 * The VK calls a profile connects through, as a start and a switch read them ([resolveConnectionSource], then the
 * service's choice of how the calls are made) — the one reading (card p3-list-pick; the operator, 2026-11-29: «Count
 * hashes as the switch does»). The check before a start, a reconnect and a pick ([startBlocker]) and the marks of
 * «Туннель»'s form ask [ready] of it, so a profile the check passes is one the switch connects, and one it refuses has
 * its mark. Before, the check counted the link's own hashes where the switch counts the set the server sent, a link's
 * token whatever the server had sent since, and a stored account beside a link's hashes, which the switch never uses.
 */
internal class SourceCalls(
    /** The hashes the run is given: the owner's in use and the profile's own ([hashesAStartUses]); none with [tokenFromLink]. */
    val hashes: List<String>,
    /** A link's profile has an owner's set — the server's, else the link's: its list is used as it is, with every owner hash taken out too. */
    val hashesFromLink: Boolean,
    /** An old link's own token makes the calls: only until the server has sent hashes, which replace it. */
    val tokenFromLink: Boolean,
) {
    /**
     * Whether a run has calls to connect with, or the account that makes them. A link's token makes them; a link's set
     * is used as it stands, and nothing else is — not a stored account, whatever the modes say; else an auto mode
     * ([autoMode]: «Авто ВК» as the creds mode, or a hash mode that is not manual) needs the stored account
     * ([storedToken]), and the manual one a hash.
     */
    fun ready(autoMode: Boolean, storedToken: Boolean): Boolean = when {
        tokenFromLink -> true
        hashesFromLink -> hashes.isNotEmpty()
        autoMode -> storedToken
        else -> hashes.isNotEmpty()
    }

    companion object {
        /** A link's profile: the link's hashes and whether it has a token, what the server sent, what was taken out, the profile's own. */
        fun ofLink(
            linkHashes: List<String>,
            linkToken: Boolean,
            received: List<String>,
            removed: Set<String>,
            own: String,
            results: Map<String, VkHashValidationStatus>,
        ): SourceCalls {
            val ownerSet = ReceivedHashes.ownerSet(linkHashes, received)
            // hashes the server sent replace an old link's token too (S1: no link carries the owner's token any more)
            val tokenFromLink = linkToken && received.isEmpty()
            return SourceCalls(
                hashes = if (tokenFromLink) emptyList() else hashesAStartUses(participantHashes(ownerSet, removed, own).split(","), results),
                // a link with hashes hides the hash mode, so the participant's list (the owner's kept + their own) is
                // used as is — even with every owner hash taken out — never through a stored hash mode they cannot see
                hashesFromLink = ownerSet.isNotEmpty(),
                tokenFromLink = tokenFromLink,
            )
        }

        /** The user's own server: its own hashes. */
        fun ofOwn(own: String, results: Map<String, VkHashValidationStatus>): SourceCalls =
            SourceCalls(hashesAStartUses(own.split(Regex("[,\\s\\n]+")), results), hashesFromLink = false, tokenFromLink = false)
    }
}

suspend fun resolveConnectionSource(store: SettingsStore): ConnectionSource? {
    val invalidHashes = VkHashValidationCodec.decode(store.vkHashCheckResults.first())

    // S8: hashes the server sends during this run belong to the profile it started from, whatever is active by then
    TunnelManager.sourceProfile = store.selectedProfileIndex.first()
    TunnelManager.sourceLink = null
    if (store.csqttLinkMode.first()) {
        val rawLink = store.csqttLink.first()
        val link = parseCsqttLink(rawLink) ?: return null
        TunnelManager.sourceLink = rawLink
        val received = store.receivedHashes.first()
        TunnelManager.ownerHashes = (link.hashes + received).distinct()
        val calls = SourceCalls.ofLink(
            link.hashes, link.vkAccessToken.isNotEmpty(), received, store.linkHashesRemoved.first(), store.vkHashes.first(), invalidHashes,
        )
        return ConnectionSource(
            peer = link.peerAddress(),
            password = link.password,
            hashes = calls.hashes.joinToString(","),
            hashesFromLink = calls.hashesFromLink,
            vkAccessToken = if (calls.tokenFromLink) link.vkAccessToken else "",
            tokenFromLink = calls.tokenFromLink,
        )
    }

    TunnelManager.ownerHashes = emptyList()
    val basePeer = store.peer.first()
    val passwordState = store.connectionPasswordState.first()
    val password = passwordState.value
    if (basePeer.isBlank()) return null
    val serverPeerPort = store.serverPeerPort.first().takeIf { it in 1..65535 }
        ?: CsqttConstants.Network.DEFAULT_SERVER_PEER_PORT
    val peer = if (basePeer.contains(':')) basePeer else "$basePeer:$serverPeerPort"
    return ConnectionSource(
        peer = peer,
        password = password,
        hashes = SourceCalls.ofOwn(store.vkHashes.first(), invalidHashes).hashes.joinToString(","),
        hashesFromLink = false,
        vkAccessToken = "",
        tokenFromLink = false,
    )
}

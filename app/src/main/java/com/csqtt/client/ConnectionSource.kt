package com.csqtt.client

import com.csqtt.client.ui.legacy.utils.parseCsqttLink
import com.csqtt.client.ui.legacy.utils.peerAddress
import kotlinx.coroutines.flow.first

data class ConnectionSource(
    val peer: String,
    val password: String,
    val hashes: String,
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
 * its mark. The ways of «Доступ к VK» are read here too (card p3-vk-access): nothing else counts calls.
 */
internal class SourceCalls(
    /** The hashes a run by hashes is given: the owner's in use and the profile's own ([hashesAStartUses]); none with [tokenFromLink]. */
    val hashes: List<String>,
    /** An old link's own token makes the calls: only until the server has sent hashes, which replace it. */
    val tokenFromLink: Boolean,
    /**
     * The user's own server has a pool of calls that still holds some (SettingsStore.poolPanelOf and vkPoolOf, which a
     * run asks too): «Через API» connects through it with no account — the pool is kept, and only a new call needs
     * one (the operator, 2026-12-01: «Pool counts»). As stored: a call VK has ended since is known only to a run.
     */
    val pool: Boolean = false,
) {
    /**
     * Whether a run has calls to connect with, or the account that makes them. A link's token makes them, whatever the
     * profile holds ([VkAccess.ofRun]); else an account's way ([stored]) needs the stored account ([storedToken]) —
     * «Через API» of an own server can do with its pool — and a way by hashes needs a hash: a link's owner's set with
     * the participant's own, as the list stands, or an own server's.
     */
    fun ready(stored: VkAccess, storedToken: Boolean): Boolean = when {
        tokenFromLink -> true
        stored.account -> storedToken || (pool && stored == VkAccess.Api)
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
                tokenFromLink = tokenFromLink,
            )
        }

        /** The user's own server: its own hashes, and whether its pool holds calls ([pool]; the hashes do not depend on it). */
        fun ofOwn(own: String, results: Map<String, VkHashValidationStatus>, pool: Boolean = false): SourceCalls =
            SourceCalls(hashesAStartUses(own.split(Regex("[,\\s\\n]+")), results), tokenFromLink = false, pool = pool)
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
        vkAccessToken = "",
        tokenFromLink = false,
    )
}

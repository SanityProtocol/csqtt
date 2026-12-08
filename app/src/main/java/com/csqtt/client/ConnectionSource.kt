package com.csqtt.client

import com.csqtt.client.ui.legacy.utils.parseCsqttLink
import com.csqtt.client.ui.legacy.utils.peerAddress
import kotlinx.coroutines.flow.first

data class ConnectionSource(
    val peer: String,
    val password: String,
    val hashes: String,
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
 * The VK calls a profile connects through, as a start and a switch read them ([resolveConnectionSource]) — the one
 * reading (card p3-list-pick; the operator, 2026-11-29: «Count hashes as the switch does»). The check before a start, a
 * reconnect and a pick ([startBlocker]) and the marks of «Туннель»'s form ask [ready] of it, so a profile the check
 * passes is one the switch connects, and one it refuses has its mark. The ways of «Звонки VK» are read here too.
 */
internal class SourceCalls(
    /** The hashes a run by hashes is given: the owner's in use and the profile's own ([hashesAStartUses]). */
    val hashes: List<String>,
) {
    /**
     * Whether a run can enter VK's calls (card p3-vk-account-entry): both ways need the phone's VK account
     * ([storedToken]) — VK lets no guest in since 2026-12-02 — and «По хешам» a hash a start uses: a link's owner's set
     * with the participant's own, as the list stands, or an own server's. «Свой звонок» needs no hash (§4a.4).
     */
    fun ready(stored: VkAccess, storedToken: Boolean, identity: VkIdentity = VkIdentity.Account): Boolean = when {
        // card p3-teams-guests: a way the «Авторизация» lets run without the account needs none; «По ссылкам» as a guest
        // cannot run at all (its own note says so)
        stored.guestCannotJoin(identity) -> false
        stored == VkAccess.Server -> true
        stored.needsAccount(identity) && !storedToken -> false
        else -> stored != VkAccess.Hashes || hashes.isNotEmpty()
    }

    companion object {
        /** A link's profile: the link's hashes, what the server sent, what was taken out, the profile's own. */
        fun ofLink(
            linkHashes: List<String>,
            received: List<String>,
            removed: Set<String>,
            own: String,
            results: Map<String, VkHashValidationStatus>,
        ): SourceCalls {
            val ownerSet = ReceivedHashes.ownerSet(linkHashes, received)
            return SourceCalls(hashesAStartUses(participantHashes(ownerSet, removed, own).split(","), results))
        }

        /** The user's own server: its own hashes. */
        fun ofOwn(own: String, results: Map<String, VkHashValidationStatus>): SourceCalls =
            SourceCalls(hashesAStartUses(own.split(Regex("[,\\s\\n]+")), results))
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
        val calls = SourceCalls.ofLink(link.hashes, received, store.linkHashesRemoved.first(), store.vkHashes.first(), invalidHashes)
        return ConnectionSource(
            peer = link.peerAddress(),
            password = link.password,
            hashes = calls.hashes.joinToString(","),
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
    )
}

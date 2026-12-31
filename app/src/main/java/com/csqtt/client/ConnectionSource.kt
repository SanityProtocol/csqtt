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
 *
 * Card p3-teams-links: the server's VK Teams links come in a field of their own, `teams` (never among the hashes, which an
 * app before the card takes for VK hashes). The push is the server's whole set of both kinds: it is kept as one list —
 * the hashes, then the Teams links ([CallLinks.isTeams], at most six) — and a push whose `hashes` is empty is taken when
 * `teams` holds one (an app before the card ignores it). Card p3-dion: the Dion room likewise, from `dion`, after them.
 */
internal object ReceivedHashes {
    fun parse(json: String): List<String>? = runCatching {
        val root = org.json.JSONObject(json)
        if (root.optInt("version", 0) != 1) return null
        val array = root.getJSONArray("hashes")
        val hashes = (0 until array.length()).map { array.getString(it).trim() }
        val teamsArray = root.optJSONArray("teams")
        val teams = (0 until (teamsArray?.length() ?: 0)).map { teamsArray!!.getString(it).trim() }
            .filter(CallLinks::isTeams).distinct().take(CallLinks.PER_KIND)
        // card p3-dion: the server's Dion room in a field of its own, read as `teams` is
        val dionArray = root.optJSONArray("dion")
        val dion = (0 until (dionArray?.length() ?: 0)).map { dionArray!!.getString(it).trim() }
            .filter(CallLinks::isDion).distinct().take(CallLinks.PER_KIND)
        val hashesValid = hashes.distinct().size == hashes.size && hashes.size <= 16 &&
            hashes.all { h -> h.length in 16..128 && h.none { it.isWhitespace() || it == ',' || it == '+' } }
        (hashes + teams + dion).takeIf { hashesValid && it.isNotEmpty() }
    }.getOrNull()

    /**
     * Card p3-dion (the review's F15): the server's «Провайдер» in a push — `dion`, or VK where it says none (a server
     * before the card has no Dion to name).
     */
    fun provOf(json: String): String = Provider.of(runCatching { org.json.JSONObject(json).optString("prov") }.getOrNull())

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
    /** The hashes a run by hashes is given: the owner's in use and the profile's own ([hashesAStartUses]), both kinds. */
    val hashes: List<String>,
) {
    /** The profile holds a VK Teams link a guest can join (card p3-teams-links). */
    val teamsHeld: Boolean get() = hashes.any(CallLinks::isTeams)

    /** The profile holds a Dion room (card p3-dion): «Провайдер» names Dion's reserve under it, and the run takes it. */
    val dionHeld: Boolean get() = hashes.any(CallLinks::isDion)

    /**
     * What the profile holds for a run with [provider] the main ([Held]): what the way's rules read ([VkAccess]). Under
     * «Свой звонок» (card p3-dion-account) the phone's own accounts: its VK account selected ([vkSelected]) and its Dion
     * account usable ([dionUsable]) — [ownCall]'s reading; the links are «По ссылкам»'s.
     */
    fun held(
        provider: String,
        access: VkAccess = VkAccess.Hashes,
        identity: VkIdentity = VkIdentity.Auto,
        vkSelected: Boolean = true,
        dionUsable: Boolean = false,
    ): Held = if (access == VkAccess.Around) {
        ownCall(provider, identity, vkSelected, dionUsable).held(vkSelected, identity)
    } else {
        Held.of(hashes, provider)
    }

    /**
     * Whether a run can enter VK's calls (card p3-vk-account-entry): both ways need the phone's VK account
     * ([storedToken]) — VK lets no guest in since 2026-12-02 — and «По хешам» a hash a start uses: a link's owner's set
     * with the participant's own, as the list stands, or an own server's. «Свой звонок» needs no hash (§4a.4).
     */
    fun ready(
        stored: VkAccess,
        storedToken: Boolean,
        identity: VkIdentity = VkIdentity.Account,
        provider: String = Provider.VK,
        dionUsable: Boolean = false,
    ): Boolean = when {
        // card p3-teams-guests: a way the «Авторизация» lets run without the account needs none; «По ссылкам» as a guest
        // with no VK Teams link cannot run (its own note says so)
        stored.guestCannotJoin(identity, held(provider)) -> false
        stored == VkAccess.Server -> true
        stored.needsAccount(identity, held(provider, stored, identity, storedToken, dionUsable)) && !storedToken -> false
        // card p3-teams-links: the links this «Авторизация» uses — «Аккаунт VK» with Teams links only has none
        else -> stored != VkAccess.Hashes || CallLinks.forIdentity(hashes, identity).isNotEmpty()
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

/**
 * Card p3-teams-links, p3-dion: what the selected profile holds for a run ([Held]) — the reading [SourceCalls] makes for a
 * start (the server's set as last sent, less what was taken out, and the profile's own), with its «Провайдер».
 */
internal suspend fun SettingsStore.held(): Held {
    val own = vkHashes.first()
    val calls = if (!csqttLinkMode.first()) {
        SourceCalls.ofOwn(own, emptyMap())
    } else {
        SourceCalls.ofLink(parseCsqttLink(csqttLink.first())?.serverSet.orEmpty(), receivedHashes.first(), linkHashesRemoved.first(), own, emptyMap())
    }
    return calls.held(provider.first(), vkAccess.first(), vkIdentity.first(), vkAccessToken.first().isNotBlank(), dionUsableNow())
}

/**
 * csqtt 2.6.1 item 16: whether a start of the selected profile made now gets its access from Dion ([profileStartsOnDion]), by
 * what that start reads: «По ссылкам» the links it would carry ([readConnectionSource]: a link a check found dead is left
 * out), «Свой звонок» the phone's accounts ([held]), «С сервера» the server's logins the phone keeps.
 */
internal suspend fun SettingsStore.startsOnDion(): Boolean {
    val access = vkAccess.first()
    val source = if (access == VkAccess.Around) null else readConnectionSource(this).source
    return profileStartsOnDion(
        access,
        vkIdentity.first(),
        held = if (access == VkAccess.Hashes) Held.of(source?.hashes.orEmpty(), provider.first()) else held(),
        serverOnDion = access == VkAccess.Server && source != null && loginsOnDion(serverLogins(source.peer, source.password)),
    )
}

/** The phone's selected Dion account can serve an own call now (card p3-dion-account): a room, or a sign-in to make one. */
internal suspend fun SettingsStore.dionUsableNow(): Boolean = dionUsable.first()

/**
 * The connection a start of [store]'s profile makes ([source]: null when it has none), and what that start leaves for its
 * run (S8): the profile the server's hashes belong to, the link it came from, the server's set (null: kept as it was).
 * Read without writing anything — card B9's ping of a profile reads it so; [resolveConnectionSource] is a start's.
 */
internal class SourceReading(
    val profile: Int,
    val link: String?,
    val owner: Pair<List<String>, List<String>>?,
    val source: ConnectionSource?,
)

internal suspend fun readConnectionSource(store: SettingsStore): SourceReading {
    val invalidHashes = VkHashValidationCodec.decode(store.vkHashCheckResults.first())
    val profile = store.selectedProfileIndex.first()
    if (store.csqttLinkMode.first()) {
        val rawLink = store.csqttLink.first()
        val link = parseCsqttLink(rawLink) ?: return SourceReading(profile, null, null, null)
        val received = store.receivedHashes.first()
        // card p3-teams-links: the link's VK Teams links are the server's set too, after its hashes
        val linkSet = link.serverSet
        val owner = (linkSet + received).distinct() to ReceivedHashes.ownerSet(linkSet, received)
        val calls = SourceCalls.ofLink(linkSet, received, store.linkHashesRemoved.first(), store.vkHashes.first(), invalidHashes)
        return SourceReading(
            profile, rawLink, owner,
            ConnectionSource(
                peer = link.peerAddress(),
                password = link.password,
                hashes = calls.hashes.joinToString(","),
            ),
        )
    }

    val none = emptyList<String>() to emptyList<String>()
    val basePeer = store.peer.first()
    val passwordState = store.connectionPasswordState.first()
    val password = passwordState.value
    if (basePeer.isBlank()) return SourceReading(profile, null, none, null)
    val serverPeerPort = store.serverPeerPort.first().takeIf { it in 1..65535 }
        ?: CsqttConstants.Network.DEFAULT_SERVER_PEER_PORT
    val peer = if (basePeer.contains(':')) basePeer else "$basePeer:$serverPeerPort"
    return SourceReading(
        profile, null, none,
        ConnectionSource(
            peer = peer,
            password = password,
            hashes = SourceCalls.ofOwn(store.vkHashes.first(), invalidHashes).hashes.joinToString(","),
        ),
    )
}

suspend fun resolveConnectionSource(store: SettingsStore): ConnectionSource? {
    val reading = readConnectionSource(store)
    // S8: hashes the server sends during this run belong to the profile it started from, whatever is active by then
    TunnelManager.sourceProfile = reading.profile
    TunnelManager.sourceLink = reading.link
    reading.owner?.let { (hashes, set) ->
        TunnelManager.ownerHashes = hashes
        TunnelManager.ownerSet = set
    }
    return reading.source
}

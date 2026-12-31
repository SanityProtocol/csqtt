package com.csqtt.client

import android.content.Context
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map

/**
 * What the run uses of the settings a screen shows, to be said beside a choice it has not taken («Сейчас: TCP»).
 * Nothing here is a secret: a password, a link and a token are compared, never shown.
 */
internal data class RunUses(
    /** The run is a link's: it has no address or port of its own to say, and an own server's run has no link. */
    val linkMode: Boolean,
    val address: String,
    val port: Int,
    /** The way to VK the run is on («Звонки»). */
    val access: VkAccess,
    /** «Авторизация» the run started with (card p3-teams-guests). */
    val identity: VkIdentity = VkIdentity.Auto,
    val captchaMode: String,
    val captchaSolve: String,
    val srtp: String,
    val transport: String,
    /** The DPI level the run splits with: off over UDP, whatever the profile held. */
    val dpi: DpiSplitMode,
    val streams: Int,
    val fingerprint: String,
    val turnSubnet: String,
    val turnLimit: String,
    /**
     * The run has a VK account, and its key in the phone's list of accounts: a VK user id, or the list's own key of a
     * token pasted with no id (VkAccounts.userId tells them apart); "" when the list does not hold it.
     */
    val hasAccount: Boolean,
    val accountId: String,
) {
    companion object {
        fun of(taken: RunTaken, accountId: String): RunUses {
            val read = taken.read
            val settings = read.settings
            return RunUses(
                linkMode = read.source.linkMode,
                address = read.source.address,
                port = read.source.port,
                access = taken.access,
                identity = read.identity,
                captchaMode = settings.captchaMode,
                captchaSolve = settings.captchaSolveMethod,
                srtp = settings.srtpMode,
                transport = settings.turnTransport,
                dpi = RunPending.dpiInUse(settings.turnTransport, settings.dpiSplit),
                // a «По ссылкам» run as a guest in VK Teams links counts «Потоки» (D23)
                streams = taken.ownerStreams ?: if (taken.access == VkAccess.Hashes && !taken.access.teamsRun(read.identity, read.source.held)) {
                    settings.streamsPerHash
                } else {
                    settings.workersPerHash
                },
                fingerprint = settings.fingerprint,
                turnSubnet = read.turnSubnet,
                turnLimit = read.turnLimit,
                hasAccount = taken.account.isNotBlank(),
                accountId = accountId,
            )
        }
    }
}

/**
 * The run as the screens see it (card p3-apply-bar): the profile it is on, what of its settings waits for a reconnect
 * ([keys]) and what it uses of them ([uses]). One state for the bar over the tabs, for «Сейчас: …» under a changed
 * control and for whatever asks «is the tunnel on for this profile» — read from the manager's published run, so it
 * follows the run's profile whenever that changes, not only when the tunnel turns on or starts.
 */
internal data class RunView(
    val profile: Int,
    val keys: Set<RunKey>,
    val uses: RunUses,
    /** The run is on: not stopping, not paused on Wi-Fi (its resume reads the store by itself). */
    val on: Boolean,
    /** «Переподключить» was tapped; the next connection has not taken over yet. */
    val reconnecting: Boolean,
) {
    /** The bar is up: something waits for a reconnect that can be offered. */
    val offered: Boolean get() = on && keys.isNotEmpty()

    /** [key] waits for a reconnect on [profile]'s screen. */
    fun waits(profile: Int, key: RunKey): Boolean = profile == this.profile && key in keys
}

/**
 * The run as the screens are to see it, now and after every change of the run or of its profile's store; null with no
 * run. Whether a reconnect is under way is told with the comparison it belongs to: when the next connection takes
 * over, the screens go from «Переподключение…» with the old record's changes straight to the new record's comparison —
 * never through the old changes shown as an offer again.
 */
@OptIn(ExperimentalCoroutinesApi::class)
internal fun runViewFlow(context: Context): Flow<RunView?> {
    val app = context.applicationContext
    class Side(val taken: RunTaken, val keys: Set<RunKey>, val accountId: String, val reconnecting: Boolean)
    val stored = combine(TunnelManager.taken, TunnelManager.reconnecting) { taken, reconnecting -> taken to reconnecting }
        .flatMapLatest { (taken, reconnecting) ->
            if (taken == null) {
                flowOf(null)
            } else {
                val store = SettingsStore(app, ProfileScope.Fixed(taken.read.profile))
                store.runReadNow().map { (now, account) ->
                    val keys = RunPending.of(taken, now, account)
                    // the account's id is looked up only where a screen will say it
                    Side(taken, keys, if (RunKey.ACCOUNT in keys) store.vkAccountIdOf(taken.account) else "", reconnecting)
                }
            }
        }
    val runOn = combine(
        TunnelManager.running, TunnelManager.starting, TunnelManager.stopping, TunnelManager.autoPausedForWifi,
    ) { running, starting, stopping, paused -> ProfileSwitch.runIsOn(running, starting, stopping, paused) }
    return combine(stored, runOn) { side, on ->
        side?.let { RunView(it.taken.read.profile, it.keys, RunUses.of(it.taken, it.accountId), on, it.reconnecting) }
    }.distinctUntilChanged()
}

/** What a tap on «Переподключить» came to. */
internal sealed class ReconnectTap {
    /** The run reconnects with what its profile holds. */
    data object Reconnecting : ReconnectTap()

    /** The profile's settings would refuse a start: the tunnel is left as it is, and [profile]'s form says what is missing. */
    data class Blocked(val profile: Int, val blocker: ConnectionStartBlocker) : ReconnectTap()

    /** No run to reconnect any more. */
    data object Nothing : ReconnectTap()
}

/**
 * «Переподключить» (the operator, 2026-11-28: «Keep the tunnel, show what is missing»): the tap first asks what a start
 * asks of the profile's settings. With a start that would be refused the running tunnel is not touched — a reconnect
 * onto settings that cannot start ends with the tunnel off. The profile asked about is the one the reconnect goes
 * onto: the run's own, or — with a pick of another profile still under way ([target]) — that one, as [reconnectRun]
 * keeps it. [blocker] reads that profile; [reconnect] is [reconnectRun].
 */
internal suspend fun reconnectTap(
    taken: RunTaken?,
    target: Int?,
    blocker: suspend (profile: Int) -> ConnectionStartBlocker?,
    reconnect: () -> Boolean,
): ReconnectTap {
    taken ?: return ReconnectTap.Nothing
    val profile = target ?: taken.read.profile
    val refused = blocker(profile)
    if (refused != null) return ReconnectTap.Blocked(profile, refused)
    return if (reconnect()) ReconnectTap.Reconnecting else ReconnectTap.Nothing
}

/**
 * What a start checks of a profile's settings, as stored: Home's tap and «Переподключить» ask the same question
 * ([startBlocker]).
 */
internal data class StartCheck(
    val linkMode: Boolean,
    val link: String,
    val peer: String,
    val manualPorts: Boolean,
    val peerPort: Int,
    val password: String,
    val passwordReadable: Boolean,
    val ownHashes: String,
    val hashChecks: String,
    /** «Звонки VK» as stored. */
    val access: VkAccess,
    /** The phone has a selected VK account (card p3-vk-account-entry). */
    val tokenPresent: Boolean,
    val removedOwner: Set<String>,
    /** The owner's hashes the server sent for a link's profile (S8): once there, they are the set a run counts. */
    val received: List<String>,
    /** «Авторизация» as stored (card p3-teams-guests): whether the way needs the account at all. */
    val identity: VkIdentity = VkIdentity.Account,
    /** «Провайдер» as stored (card p3-dion): with a Dion room the run starts without the account ([Held]). */
    val provider: String = Provider.VK,
    /** Card p3-dion-account: the phone's selected Dion account can serve «Свой звонок» (a room, or a sign-in to make one). */
    val dionUsable: Boolean = false,
)

/** Why a start of a profile that holds [check] would be refused; null when it would not. */
internal fun startBlocker(check: StartCheck): ConnectionStartBlocker? {
    val link = com.csqtt.client.ui.legacy.utils.parseCsqttLink(check.link)
    val results = VkHashValidationCodec.decode(check.hashChecks)
    // the calls as the switch and a start read them: one reading for the check and for them (SourceCalls)
    val calls = if (check.linkMode) {
        SourceCalls.ofLink(link?.serverSet.orEmpty(), check.received, check.removedOwner, check.ownHashes, results)
    } else {
        SourceCalls.ofOwn(check.ownHashes, results)
    }
    val peer = check.peer.trim()
    fun policy(hashesReady: Boolean) = ConnectionStartPolicy.blocker(
        linkMode = check.linkMode,
        linkValid = link != null,
        peerValid = peer.isNotBlank() && !peer.contains(":") && !peerIsLocal(peer),
        peerPortValid = !check.manualPorts || check.peerPort in 1..65535,
        connectionPasswordSet = check.password.isNotBlank(),
        connectionPasswordReadable = check.passwordReadable,
        hashesReady = hashesReady,
    )
    // where to connect comes first — the link, the server, its port — in every way; then the VK account, which VK lets
    // alone into its calls (plan VK-ACCOUNT-ENTRY §3.4); then the hashes. A first run's tap goes to the link, and the
    // account's sign-in comes next (the operator, 2026-12-03: one card «Чтобы подключиться»; the review of 4b72f5a, F1)
    policy(hashesReady = true)?.let { return it }
    // «С сервера» (card p3-vk-server-calls): the server's logins — no VK account on the phone and no hashes
    if (check.access == VkAccess.Server) return null
    // card p3-teams-guests: «По ссылкам» as a guest never starts (T6); the account only where the way and its
    // «Авторизация» need it (VkAccess.needsAccount) — a guest, and «Авто»'s reserve, start with none
    val held = calls.held(check.provider, check.access, check.identity, check.tokenPresent, check.dionUsable)
    if (check.access.guestCannotJoin(check.identity, held)) return ConnectionStartBlocker.GuestLinks
    if (check.access.needsAccount(check.identity, held) && !check.tokenPresent) return ConnectionStartBlocker.Account
    return policy(calls.ready(check.access, storedToken = true, identity = check.identity, provider = check.provider, dionUsable = check.dionUsable))
}

/** [startBlocker] of the store's profile, read now. */
internal suspend fun SettingsStore.startBlocker(): ConnectionStartBlocker? {
    val password = connectionPasswordState.first()
    return startBlocker(
        StartCheck(
            linkMode = csqttLinkMode.first(),
            link = csqttLink.first(),
            peer = peer.first(),
            manualPorts = manualPortsEnabled.first(),
            peerPort = serverPeerPort.first(),
            password = password.value,
            passwordReadable = password.state != StoredSecretState.Unreadable,
            ownHashes = vkHashes.first(),
            hashChecks = vkHashCheckResults.first(),
            access = vkAccess.first(),
            tokenPresent = vkAccessToken.first().isNotBlank(),
            removedOwner = linkHashesRemoved.first(),
            received = receivedHashes.first(),
            identity = vkIdentity.first(),
            provider = provider.first(),
            dionUsable = dionUsableNow(),
        ),
    )
}

package com.csqtt.client

import android.content.Context
import android.content.Intent
import android.net.VpnService
import android.widget.Toast
import com.csqtt.client.ui.shell.Tab
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.mapLatest
import kotlinx.coroutines.launch

internal object QuickTunnelAction {
    const val START = "START"
    const val STOP = "STOP"
}

/**
 * The START intent, built from one read of the store: Home, the tile and the widget start with the same values, and a
 * tap that comes before a screen's collected values arrive does not start with their defaults (B4c backlog B2). The
 * store is the CONNECTION's (card p3-list-notes; the operator, 2026-11-29): a start connects the profile chosen on
 * «Главная», whichever one the screens show.
 */
internal suspend fun buildTunnelStartIntent(
    context: Context,
    store: SettingsStore = connectionStore(context),
    generationId: Long = 0L,
    sessionSalt: String = "",
): Intent? {
    val source = resolveConnectionSource(store) ?: return null
    // what the start takes of the profile is what the run keeps of it (RunRead): one reading for both
    val read = store.runRead()
    return Intent(context, TunnelService::class.java).apply {
        action = QuickTunnelAction.START
        putExtra("peer", source.peer)
        putExtra("vk_hashes", source.hashes)
        putExtra("connection_password", source.password)
        putRunRead(read)
        putExtra("port", 0)
        if (generationId > 0L) putExtra("generation_id", generationId)
        if (sessionSalt.isNotEmpty()) putExtra("session_salt", sessionSalt)
    }
}

/** A store that reads the connection — the profile a start connects ([ProfileScope.Connection]). */
internal fun connectionStore(context: Context): SettingsStore = SettingsStore(context.applicationContext, ProfileScope.Connection)

/**
 * The connection's way to VK, the phone's VK account and list of accounts, the hashes its server sent and whether its pool holds calls, as last read in this process: «Главная» is made
 * again at every return to its tab, and what a start needs of these it has in its first frame — the hint under the time with it (the review's
 * F6). The screens' own caches of them were the open profile's, which need not be the connection. Followed from the
 * first «Главная» on; a store built for the connection follows it through every pick.
 */
internal object ConnectionStartCache {
    @Volatile var access: VkAccess? = null
        private set

    @Volatile var token: String? = null
        private set

    @Volatile var received: List<String>? = null
        private set

    /** The phone's VK accounts: what «Главная» names under a stop for a refused one (the review's F6 of p3-vk-phone-account). */
    @Volatile var accounts: List<VkAccounts.Entry>? = null
        private set

    /** The key of the account a refusal last unselected: the one such a stop names (SettingsStore.vkAccountRefused). */
    @Volatile var refused: String? = null
        private set
    private val followed = java.util.concurrent.atomic.AtomicBoolean(false)

    fun follow(context: Context) {
        if (!followed.compareAndSet(false, true)) return
        val store = connectionStore(context)
        TunnelManager.scope.launch { store.vkAccess.collect { access = it } }
        TunnelManager.scope.launch { store.vkAccessToken.collect { token = it } }
        TunnelManager.scope.launch { store.receivedHashes.collect { received = it } }
        TunnelManager.scope.launch { store.vkAccounts.collect { accounts = it } }
        TunnelManager.scope.launch { store.vkAccountRefused.collect { refused = it } }
    }
}

/** The connection settings a start carries, read from the store in one place. */
internal data class TunnelStartSettings(
    val secondaryVkHash: String,
    val workersPerHash: Int,
    /** «Потоки на хеш» of «По хешам» (plan VK-ACCOUNT-ENTRY §3.6). */
    val streamsPerHash: Int = CsqttConstants.Tunnel.STREAMS_PER_HASH_DEFAULT,
    /** The owner's «Потоки» in place of both (card p3-controls-app): a total, 0 — «Динамически»; null — the user's. */
    val ownerStreams: Int? = null,
    val sni: String,
    val protocol: String,
    val vkAuthMode: String,
    /** «Авторизация» of the connection (card p3-teams-guests): VkIdentity's stored value. */
    val vkIdentity: String = VkIdentity.Auto.stored,
    /** «Провайдер» of the connection (card p3-dion, D37): the user's pick, else the server's — `vk` or `dion`. */
    val provider: String = Provider.VK,
    val captchaMode: String,
    val captchaSolveMethod: String,
    val fingerprint: String,
    val clientIds: String,
    val obfsMode: String,
    val turnTransport: String,
    val dpiSplit: DpiSplitMode,
    val srtpMode: String,
    val customTurnIps: String,
)

internal suspend fun SettingsStore.tunnelStartSettings(): TunnelStartSettings = TunnelStartSettings(
    secondaryVkHash = secondaryVkHash.first(),
    workersPerHash = workersPerHash.first(),
    streamsPerHash = streamsPerHash.first(),
    ownerStreams = ownerStreams.first(),
    sni = sni.first(),
    protocol = protocol.first(),
    vkAuthMode = vkAuthMode.first(),
    vkIdentity = vkIdentity.first().stored,
    provider = provider.first(),
    captchaMode = captchaMode.first(),
    captchaSolveMethod = captchaSolveMethod.first(),
    fingerprint = selectedFingerprint.first(),
    clientIds = activeClientIds.first(),
    obfsMode = obfsMode.first(),
    turnTransport = turnTransport.first(),
    dpiSplit = dpiSplit.first(),
    srtpMode = srtpMode.first(),
    customTurnIps = customTurnIps.first(),
)

/**
 * A profile as a start reads it (RunRead): its connection as the user set it, the settings, the hash mode. The same
 * reading is made by a START, by a restore, and — made now — by the screens that say what waits for a reconnect.
 */
internal suspend fun SettingsStore.runRead(): RunRead = RunRead(
    profile = selectedProfileIndex.first(),
    source = SourceRead(
        linkMode = csqttLinkMode.first(),
        address = peer.first(),
        port = serverPeerPort.first(),
        password = connectionPassword.first(),
        link = csqttLink.first(),
        ownHashes = vkHashes.first().split(Regex("[,\\s\\n]+")).map(String::trim).filter(String::isNotEmpty).distinct(),
        removedOwner = linkHashesRemoved.first(),
        held = held(),
    ),
    settings = tunnelStartSettings(),
    hashMode = vkHashMode.first(),
    turnSubnet = selectedTurnSubnet.first(),
    turnLimit = turnSubnetIpLimit.first(),
    proxy = proxyAccess(),
)

/** Card p3-teams-links, p3-dion: [held] of the selected profile, now and after every write of the store («Главная»'s reading). */
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
internal fun SettingsStore.heldNow(): Flow<Held> = writes.conflate().mapLatest { held() }.distinctUntilChanged()

/** csqtt 2.6.1 item 16: [startsOnDion] of the selected profile, now and after every write of the store. */
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
internal fun SettingsStore.startsOnDionNow(): Flow<Boolean> = writes.conflate().mapLatest { startsOnDion() }.distinctUntilChanged()

/** The profile's reading and its VK account, now and after every write of the store: what a run's record is compared with. */
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
internal fun SettingsStore.runReadNow(): Flow<Pair<RunRead, String>> =
    writes.conflate().mapLatest { runRead() to vkSelectedAccount.first() }.distinctUntilChanged()

internal fun Intent.putTunnelSettings(settings: TunnelStartSettings): Intent = apply {
    putExtra("secondary_vk_hash", settings.secondaryVkHash)
    putExtra("workers_per_hash", settings.workersPerHash)
    putExtra("streams_per_hash", settings.streamsPerHash)
    settings.ownerStreams?.let { putExtra("owner_streams", it) }
    putExtra("sni", settings.sni)
    putExtra("protocol", settings.protocol)
    putExtra("vk_auth_mode", settings.vkAuthMode)
    putExtra("vk_identity", settings.vkIdentity)
    putExtra("provider", settings.provider)
    putExtra("captcha_mode", settings.captchaMode)
    putExtra("captcha_solve_method", settings.captchaSolveMethod)
    putExtra("fingerprint", settings.fingerprint)
    putExtra("client_ids", settings.clientIds)
    putExtra("obfs_mode", settings.obfsMode)
    putExtra("turn_transport", settings.turnTransport)
    putExtra(DpiSplitMode.EXTRA, settings.dpiSplit.storedValue)
    putExtra("srtp_mode", settings.srtpMode)
    putExtra("custom_turn_ips", settings.customTurnIps)
}

/** The settings a START carries, as [putTunnelSettings] put them; the store's own defaults for one that carries none. */
internal fun Intent.tunnelSettings(): TunnelStartSettings = TunnelStartSettings(
    secondaryVkHash = getStringExtra("secondary_vk_hash").orEmpty(),
    workersPerHash = getIntExtra("workers_per_hash", CsqttConstants.Tunnel.DEFAULT_WORKERS),
    streamsPerHash = getIntExtra("streams_per_hash", CsqttConstants.Tunnel.STREAMS_PER_HASH_DEFAULT),
    ownerStreams = if (hasExtra("owner_streams")) getIntExtra("owner_streams", 0) else null,
    sni = getStringExtra("sni").orEmpty(),
    protocol = getStringExtra("protocol") ?: "udp",
    vkAuthMode = getStringExtra("vk_auth_mode") ?: CsqttConstants.VkAuth.MODE_ACCOUNT,
    vkIdentity = VkIdentity.of(getStringExtra("vk_identity")).stored,
    provider = Provider.of(getStringExtra("provider")),
    captchaMode = getStringExtra("captcha_mode") ?: "auto",
    captchaSolveMethod = getStringExtra("captcha_solve_method") ?: "auto",
    fingerprint = getStringExtra("fingerprint") ?: CsqttConstants.Tunnel.DEFAULT_FINGERPRINT,
    clientIds = getStringExtra("client_ids") ?: CsqttConstants.Tunnel.DEFAULT_CLIENT_IDS,
    obfsMode = getStringExtra("obfs_mode") ?: CsqttConstants.Tunnel.DEFAULT_OBFS_MODE,
    turnTransport = getStringExtra("turn_transport") ?: CsqttConstants.Tunnel.DEFAULT_TURN_TRANSPORT,
    dpiSplit = DpiSplitMode.fromStored(getStringExtra(DpiSplitMode.EXTRA)),
    srtpMode = getStringExtra("srtp_mode") ?: CsqttConstants.SrtpMode.DEFAULT,
    customTurnIps = getStringExtra("custom_turn_ips").orEmpty(),
)

/** What a tap on the tile or the widget does (M-44). */
internal enum class QuickTap { IGNORE, STOP, OPEN_CAPTCHA, RESUME, START }

/**
 * B5h2 (B5): «Нужна капча» opens the captcha instead of stopping; the app and the notification still stop. A pause, the
 * Wi-Fi's or a server's work, is resumed, as Home's C does (P3 B6b-3; the operator, 2026-12-11, Q1: «A»): «Отключить» is
 * in the notification beside «Возобновить».
 */
internal fun quickTapFor(state: ConnectionState, stopping: Boolean): QuickTap = when {
    state is ConnectionState.Stopping || stopping -> QuickTap.IGNORE
    state is ConnectionState.CaptchaNeeded -> QuickTap.OPEN_CAPTCHA
    state.paused -> QuickTap.RESUME
    state.powerIsOn -> QuickTap.STOP
    else -> QuickTap.START
}

/**
 * [open] starts an activity the way its caller may: the tile collapses the shade, the widget sends a PendingIntent. [said]
 * hears the way the tap goes, in the log's words, before it is taken (card p3-samsung-tile: the tile's own lines in «Логи»).
 */
internal suspend fun toggleTunnelFromQuickAction(context: Context, said: (String) -> Unit = {}, open: (Intent) -> Unit) {
    when (quickTapFor(TunnelManager.currentConnectionState(), TunnelManager.stopping.value)) {
        QuickTap.IGNORE -> {
            said("пропущено, идёт остановка")
            return
        }
        QuickTap.OPEN_CAPTCHA -> {
            said("открыта капча")
            open(ManlCaptchaWebViewManager.promptIntent(context))
            return
        }
        QuickTap.STOP -> {
            said("отключение")
            context.startService(Intent(context, TunnelService::class.java).apply { action = QuickTunnelAction.STOP })
            return
        }
        QuickTap.RESUME -> {
            said("возобновление")
            TunnelStart.resume(context)
            return
        }
        QuickTap.START -> Unit
    }
    val openMain = Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    ShareManager.vpnMayBeAsked()
    if (ProxyMode.vpnQuestion(connectionStore(context).proxyMode.first()) { VpnService.prepare(context) } != null) {
        said("нет разрешения на VPN — открыто приложение")
        context.showRaisedToast("Откройте CSQTT и выдайте VPN-разрешение", Toast.LENGTH_LONG)
        open(openMain)
        return
    }
    val startIntent = buildTunnelStartIntent(context)
    if (startIntent == null) {
        said("подключение не заполнено — открыт «Туннель»")
        context.showRaisedToast("Заполните настройки подключения в CSQTT", Toast.LENGTH_LONG)
        // the settings it lacks are «Туннель»'s (F-TileWidget)
        open(Intent(openMain).putExtra(MainActivity.EXTRA_TAB, Tab.Tunnel.name))
        return
    }
    said("подключение")
    context.startForegroundService(startIntent)
}

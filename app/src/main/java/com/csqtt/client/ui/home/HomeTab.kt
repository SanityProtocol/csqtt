package com.csqtt.client.ui.home

import com.csqtt.client.ProxyMode
import com.csqtt.client.ProxyNote
import com.csqtt.client.ui.settings.copyProxy
import com.csqtt.client.ui.shell.STOP_WAIT_MS
import kotlinx.coroutines.withTimeoutOrNull
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.annotation.VisibleForTesting
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import com.csqtt.client.LinkKind
import com.csqtt.client.heldNow
import com.csqtt.client.serverCallsOffered
import com.csqtt.client.Held
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.node.Ref
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.core.app.NotificationManagerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import com.csqtt.client.ConnectionStartBlocker
import com.csqtt.client.ConnectionStartCache
import com.csqtt.client.Provider
import com.csqtt.client.VkAccess
import com.csqtt.client.VkIdentity
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import com.csqtt.client.VkAccounts
import com.csqtt.client.VkRefusal
import com.csqtt.client.ConnectionState
import com.csqtt.client.reconnectRun
import com.csqtt.client.ConnectionVisuals
import com.csqtt.client.CsqttConstants
import com.csqtt.client.DeployOwner
import com.csqtt.client.PasswordFix
import com.csqtt.client.ProfileMessage
import com.csqtt.client.ServerMessageNotice
import com.csqtt.client.RunRequest
import com.csqtt.client.StopCause
import com.csqtt.client.Work
import com.csqtt.client.ui.server.showForm
import com.csqtt.client.ui.server.startRun
import com.csqtt.client.HomeLayout
import com.csqtt.client.HomeNotice
import com.csqtt.client.ManlCaptchaWebViewManager
import com.csqtt.client.R
import com.csqtt.client.StartCheck
import com.csqtt.client.StartStage
import com.csqtt.client.StoredSecretState
import com.csqtt.client.Tap
import com.csqtt.client.TunnelAuthSnapshot
import com.csqtt.client.connectionStore
import com.csqtt.client.ShareManager
import com.csqtt.client.TunnelManager
import com.csqtt.client.WifiOfferNotice
import com.csqtt.client.answerWifiOffer
import com.csqtt.client.TunnelStart
import com.csqtt.client.connectionVisuals
import com.csqtt.client.homeNotices
import com.csqtt.client.startsOnDionNow
import com.csqtt.client.startBlocker
import com.csqtt.client.startStage
import com.csqtt.client.ui.components.IconBtn
import com.csqtt.client.ui.design.Icons
import com.csqtt.client.ui.legacy.utils.parseCsqttLink
import com.csqtt.client.ui.share.HomeShareIcon
import com.csqtt.client.ui.shell.LocalNav
import com.csqtt.client.ui.server.openServerQuestion
import com.csqtt.client.ui.shell.LocalOwners
import com.csqtt.client.ui.shell.LocalStore
import com.csqtt.client.ui.shell.LocalVpnStart
import com.csqtt.client.ui.shell.Routes
import com.csqtt.client.ui.shell.Tab
import com.csqtt.client.ui.tunnel.openVkSignIn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** Set by HomeLayoutSurvivesTest only: told the layout of every composition of Home, the first one included. */
@VisibleForTesting
internal var homeLayoutProbe: ((HomeLayout) -> Unit)? = null

/** What Home's two layouts are given: the same state, the same notices and the same actions (P3-PLAN §1.3a). */
internal class HomeView(
    val state: ConnectionState,
    val visuals: ConnectionVisuals,
    val stage: StartStage?,
    val notices: List<HomeNotice>,
    val actions: HomeActions,
    /**
     * Home shows a change as motion (HomeMotion); false, it is drawn at once. True once Home was drawn from what the
     * store holds — its first frames are drawn from values not read yet, no hint and no cards, and what those turn into
     * is no event, so nothing glides in each time Home is opened (the review's F4) — and never on a phone that is low on
     * memory ([HomeMotion.wanted]).
     */
    val moves: Boolean,
    /** The store has said whether a tap connects ([HomeStart.loaded]): before that nothing is said of it. */
    val loaded: Boolean,
    /** Card p3-share-screens: room is kept for the icon of «Раздать VPN»; [shareIcon] once it is known to be offered. */
    val shareRoom: Boolean = false,
    val shareIcon: (@Composable (Modifier) -> Unit)? = null,
    /** «Только прокси»: the run's mode, or with no run the one a tap starts ([TunnelManager.proxyShown]). */
    val proxy: Boolean = false,
    val proxyNote: ProxyNote? = null,
)

/** Whether «Раздать VPN» is offered, as «Главная» last read it: its room is not kept and given back each time the tab opens. */
private var lastShareOffered: Boolean? = null

internal class HomeActions(
    val tap: () -> Unit,
    val openCaptcha: () -> Unit,
    val openLogs: () -> Unit,
    val openTunnel: () -> Unit,
    val addProfile: () -> Unit,
    val reviewCertificate: (String) -> Unit,
    val vkSignIn: () -> Unit,
    /** «Токен»: the token's sheet, a token pasted in place of a sign-in. */
    val vkToken: () -> Unit,
    val vkChoose: () -> Unit,
    val appSettings: () -> Unit,
    val notificationSettings: () -> Unit,
    /** «Новая сеть Wi-Fi «…»»'s answer: «Пауза здесь» (true), «Без паузы» (false), «Не сейчас» (null). */
    val wifiAnswer: (String, Boolean?) -> Unit,
    /** «Сервер», on the VPS a question is about. */
    val openServer: (Int?) -> Unit,
    /** «Отключить VPN» of a paused tunnel (P3 B4b-2): the C itself resumes it. */
    val stop: () -> Unit = {},
    /** «Обновить с сервера» after the server refused the password: the profile's connection read back (P3 B4b-2). */
    val refreshFromServer: (PasswordFix.FromServer) -> Unit = {},
    /** «Добавить VPS», for an own server the app has no SSH access to. */
    val addVps: () -> Unit = {},
    /** «Включить «Авто»» of a «Без входа» stop (D15, D16): the connection's «Авторизация» becomes «Авто». */
    val toAuto: () -> Unit = {},
    /**
     * «Ссылки на звонки» of the «no VK Teams link works» stop (D24) and of the «no VK link for the account» one (D27): the
     * connection's links sheet, on the tab of the kind the stop asks for (card p3-phone-2, D6).
     */
    val openLinks: (LinkKind) -> Unit = {},
    /** «Включить «Свой звонок»» of the «no VK link for the account» stop (D27): the connection's «Звонки» becomes «Свой звонок». */
    val toOwnCall: () -> Unit = {},
    /** Card p3-dion (D34, D35): «Включить «С сервера»», «Выбрать VK». */
    val toServer: () -> Unit = {},
    val toVk: () -> Unit = {},
    /** S9: «Все сообщения» — the list of the servers' messages. */
    val openMessages: () -> Unit = {},
    /** S9: «Прочитано» — the message leaves «Главная»; the next unread one takes its place. */
    val readMessage: (ProfileMessage) -> Unit = {},
    /** «Только прокси»: its guide; «Скопировать всё»; «Взять порт N» and «Создать пароль», which store and start. */
    val proxyGuide: () -> Unit = {},
    val copyProxy: () -> Unit = {},
    val takePort: (Int) -> Unit = {},
    val newProxyPassword: () -> Unit = {},
)

/**
 * «Главная»: the connection, in the layout the user chose. Everything the two layouts show comes from here, so they
 * differ in how they draw and in nothing else.
 */
@Composable
internal fun HomeTab(
    auth: TunnelAuthSnapshot,
    layout: HomeLayout,
    onInvalidConfiguration: () -> Unit,
) {
    val store = LocalStore.current
    val nav = LocalNav.current
    val context = LocalContext.current
    val state by TunnelManager.connectionState.collectAsStateWithLifecycle()
    val cooldown = rememberWaitAfterStop(state)
    val progress by TunnelManager.startProgress.collectAsStateWithLifecycle()
    val tunconf by TunnelManager.tunconfHere.collectAsStateWithLifecycle()
    val onDion by TunnelManager.startOnDion.collectAsStateWithLifecycle()
    val wifi by TunnelManager.wifiStatus.collectAsStateWithLifecycle()
    // what «Главная» says of a profile is said of the connection (card p3-list-notes): its subscription's last refresh,
    // its server's hand-over — whichever profile «Туннель» is showing
    val connection = remember(context) { connectionStore(context) }
    val subscription by connection.subscriptionNotice.collectAsStateWithLifecycle(initialValue = null)
    val start = rememberHomeStart(auth, onInvalidConfiguration)
    // from what this process last read of them (rememberHomeStart follows the cache): «Главная» is made again at every
    // return to its tab, and a stop's card names its account in its first frame (the review's F6)
    // null until the list is read: «Войдите в VK» before a tap is said only of a list known to be empty
    val accountsRead = remember(connection) { connection.vkAccounts.map<List<VkAccounts.Entry>, List<VkAccounts.Entry>?> { it } }
    val vkAccountsKnown by accountsRead.collectAsStateWithLifecycle(initialValue = ConnectionStartCache.accounts)
    val vkAccounts = vkAccountsKnown.orEmpty()
    // «С сервера» needs no account on the phone (the operator, 2026-12-03: «If it's in "from server" mode - we don't
    // need it»): nothing is said of a missing one for the connection on that way
    val connectionAccess by connection.vkAccess.collectAsStateWithLifecycle(initialValue = null)
    // card p3-teams-guests: whether the connection needs the account is its way AND its «Авторизация» (accountNeed)
    val connectionIdentity by connection.vkIdentity.collectAsStateWithLifecycle(initialValue = null)
    // card p3-teams-links, p3-dion: «По ссылкам» with VK Teams links keeps the account as «Авто»'s reserve; with a Dion room
    // the run starts without it
    val connectionHeld by remember(connection) { connection.heldNow() }.collectAsStateWithLifecycle(initialValue = Held())
    // card p3-dion (D42): whether the connection's server hands out calls — «Туннель»'s own rule (serverCallsOffered)
    val connectionLinkMode by connection.csqttLinkMode.collectAsStateWithLifecycle(initialValue = false)
    val connectionLink by connection.csqttLink.collectAsStateWithLifecycle(initialValue = "")
    val connectionLinkCalls = remember(connectionLink) { com.csqtt.client.ui.legacy.utils.parseCsqttLink(connectionLink)?.calls }
    val connectionProfile by connection.selectedProfileIndex.collectAsStateWithLifecycle(initialValue = -1)
    // csqtt 2.6.1 item 16: the provider a start of the connection opens with; read only while no run says its own
    val startsOnDion by remember(connection, onDion == null) { if (onDion == null) connection.startsOnDionNow() else emptyFlow() }
        .collectAsStateWithLifecycle(initialValue = false)
    val vkRefused by connection.vkAccountRefused.collectAsStateWithLifecycle(initialValue = ConnectionStartCache.refused.orEmpty())
    val notifications = rememberNotificationsEnabled()
    val owners = LocalOwners.current
    val questions by owners.questions.pending.collectAsStateWithLifecycle()
    val pausedFor by TunnelManager.pausedForWork.collectAsStateWithLifecycle()
    // S9: the servers' messages; the newest unread one stands on «Главная»
    val serverMessages by store.serverMessages.collectAsStateWithLifecycle(initialValue = emptyList())
    // the server refused the password: what can be done about it, for the profile the run was on (P3 B4b-2)
    val refused = (state as? ConnectionState.Failed)?.reason == StopCause.PASSWORD_REFUSED
    val fix by produceState<PasswordFix?>(null, refused, state) {
        value = if (refused) runCatching { connection.passwordFix(TunnelManager.runTargetProfile().takeIf { it >= 0 }) }.getOrNull() else null
    }
    SideEffect { homeLayoutProbe?.invoke(layout) }
    // true from the frame after the one that was drawn from the stored values
    var settled by remember { mutableStateOf(false) }
    if (start.loaded && !settled) SideEffect { settled = true }
    val motion = remember(context) { HomeMotion.wanted(context) }
    val shareOffered by store.shareEnabled.collectAsStateWithLifecycle(initialValue = lastShareOffered)
    SideEffect { lastShareOffered = shareOffered }

    val proxy by TunnelManager.proxyShown.collectAsStateWithLifecycle()
    val front by TunnelManager.front.collectAsStateWithLifecycle()
    val proxyClient by TunnelManager.proxyClient.collectAsStateWithLifecycle()
    val proxyNews by TunnelManager.proxyNews.collectAsStateWithLifecycle()
    val proxyWaits by TunnelManager.waitSaid.collectAsStateWithLifecycle()
    fun changeProxyAndStart(port: Int?) {
        TunnelManager.scope.launch(Dispatchers.Main) {
            ProxyMode.change(store, port)
            // a start is refused during the short wait after a stop
            withTimeoutOrNull(STOP_WAIT_MS) { TunnelManager.cooldownActive.first { !it } } ?: return@launch
            if (!TunnelManager.currentConnectionState().powerIsOn) start.tap()
        }
    }

    val view = HomeView(
        state = state,
        visuals = connectionVisuals(state, cooldown, configurationValid = start.blocker == null),
        // the run says its provider once it has its parameters; until then the connection's profile does, so a start's first
        // line is already right (csqtt 2.6.1 item 16)
        stage = startStage(state, progress, tunconf, onDion ?: startsOnDion),
        notices = homeNotices(
            state, notifications, wifi, start.linkMissing, subscription, vkAccounts, start.accountSelected, vkRefused, questions,
            pausedFor, fix,
            // nothing is said before the way is read (the review's F28), nor of an account the way and its «Авторизация»
            // do not need (a guest, «Авто»'s reserve, «С сервера»: VkAccess.accountNeed)
            noAccount = run {
                val access = connectionAccess
                val identity = connectionIdentity
                when {
                    access == null || identity == null -> null
                    !access.needsAccount(identity, connectionHeld) -> false
                    else -> vkAccountsKnown?.isEmpty()
                }
            },
            vkHas = connectionHeld.vkHas(connectionIdentity ?: VkIdentity.Auto),
            ownCall = connectionAccess == VkAccess.Around,
            message = serverMessages.firstOrNull { !it.message.read },
            serverOffers = serverCallsOffered(
                connectionAccess ?: VkAccess.Around, connectionLinkMode,
                connectionLinkCalls,
                com.csqtt.client.ui.tunnel.ServerAccounts.states[connectionProfile]?.status?.offersServerCalls == true,
            ),
            proxy = proxy,
            proxyWaits = proxyWaits,
        ),
        actions = HomeActions(
            tap = start.tap,
            openServer = { vps -> openServerQuestion(owners.deploy, nav, vps) },
            openCaptcha = { openCaptcha(context) },
            openLogs = { nav.select(Tab.Logs) },
            // the card that offers it speaks of the connection («Нужна ссылка…»): «Туннель» shows that profile, whichever
            // one was being looked at there (the review's F9) — the store is told before the tab is shown
            openTunnel = {
                TunnelManager.scope.launch(Dispatchers.Main) {
                    store.showConnection()
                    nav.select(Tab.Tunnel)
                }
            },
            addProfile = { nav.open(Routes.addProfile()) },
            reviewCertificate = { url -> nav.open(Routes.subCert(url)) },
            vkSignIn = { openVkSignIn(nav, auth.profile) },
            openLinks = { kind ->
                TunnelManager.scope.launch(Dispatchers.Main) {
                    store.showConnection()
                    nav.open(Routes.hashes(auth.profile, kind))
                }
            },
            toOwnCall = {
                TunnelManager.scope.launch(Dispatchers.Main) {
                    connection.saveVkAccess(VkAccess.Around)
                    TunnelManager.endGuestStop(context)
                    // «Свой звонок» under «Авто» enters as a guest, else with the account: with none on the phone, the sign-in
                    if (vkAccounts.isEmpty() && connection.vkIdentity.first() != VkIdentity.Guest) openVkSignIn(nav, auth.profile)
                }
            },
            toServer = {
                TunnelManager.scope.launch(Dispatchers.Main) {
                    connection.saveVkAccess(VkAccess.Server)
                    TunnelManager.endGuestStop(context)
                }
            },
            toVk = {
                TunnelManager.scope.launch(Dispatchers.Main) {
                    connection.saveProvider(Provider.VK)
                    // of a run that waits (card p3-small-262) the run takes it at once; of a stop, the next start
                    if (state is ConnectionState.WaitingForCalls) reconnectRun(context) else TunnelManager.endGuestStop(context)
                }
            },
            toAuto = {
                TunnelManager.scope.launch(Dispatchers.Main) {
                    connection.saveVkIdentity(VkIdentity.Auto)
                    if (state is ConnectionState.WaitingForCalls) reconnectRun(context) else TunnelManager.endGuestStop(context)
                    // «Авто» goes on with the account when VK refuses the guest: with none on the phone, the sign-in
                    if (vkAccounts.isEmpty()) openVkSignIn(nav, auth.profile)
                }
            },
            vkToken = { nav.open(Routes.vkToken(auth.profile)) },
            vkChoose = { nav.open(Routes.vkAccounts(auth.profile)) },
            appSettings = {
                runCatching {
                    context.startActivity(
                        Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${context.packageName}")),
                    )
                }
            },
            notificationSettings = {
                runCatching {
                    context.startActivity(
                        Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                            .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                    )
                }
            },
            // on the app's scope: the answer is stored even if the screen goes meanwhile (§4.2 rule 8)
            wifiAnswer = { name, pause ->
                val action = when (pause) {
                    true -> WifiOfferNotice.ACTION_PAUSE
                    false -> WifiOfferNotice.ACTION_NO_PAUSE
                    null -> WifiOfferNotice.ACTION_DISMISS
                }
                TunnelManager.scope.launch { answerWifiOffer(context.applicationContext, name, action) }
            },
            stop = { TunnelStart.stop(context) },
            // the run on «Сервер», on that VPS; read back, the VPN starts again — the app in front, the tunnel left as it
            // was meanwhile (§0 item 26, Q6: «Reconnect too»)
            refreshFromServer = { fix ->
                // a swgPanel server's profile: this phone's device asked of its panel again, the profile rewritten, the VPN
                // started at its end — the server row's own «Подключиться» (card p3-swg-refresh)
                // (through startRun, which names the VPS another run goes on: the review's F1)
                val request = if (fix.swgIface.isNotEmpty()) RunRequest(Work.SwgConnect, fix.swgIface) else RunRequest(Work.Connect, profile = fix.profile)
                startRun(context, owners, fix.vps, request, connects = true)
                openServerQuestion(owners.deploy, nav, fix.vps)
            },
            addVps = {
                owners.deploy.showForm(DeployOwner.NEW_VPS)
                nav.select(Tab.Server)
            },
            openMessages = { nav.open(Routes.messages()) },
            // on the app's scope: the mark is stored even if the screen goes the same moment
            readMessage = { shown ->
                TunnelManager.scope.launch {
                    store.markServerMessagesRead(shown.message)
                    ServerMessageNotice.cancel(context.applicationContext)
                }
            },
            proxyGuide = { nav.open(Routes.proxyGuide()) },
            copyProxy = { copyProxy(context.applicationContext, store, owners.messages) },
            takePort = { port -> changeProxyAndStart(port) },
            newProxyPassword = { changeProxyAndStart(null) },
        ),
        moves = settled && motion,
        loaded = start.loaded,
        // a run of «Только прокси» has no VPN to share; a VPN run keeps its icon until the reconnect ends its sharing
        shareRoom = ShareManager.supported && shareOffered != false && !proxy,
        shareIcon = if (ShareManager.supported && shareOffered == true && !proxy) { modifier -> HomeShareIcon(start, modifier) } else null,
        proxy = proxy,
        proxyNote = ProxyMode.note(state, front, proxyClient, proxyNews),
    )
    when (layout) {
        HomeLayout.One -> HomeOne(view)
        HomeLayout.List -> HomeList(view)
    }
}

private fun openCaptcha(context: Context) {
    runCatching { context.startActivity(ManlCaptchaWebViewManager.promptIntent(context)) }
}

/** How long a run that was seen to end counts as waiting when no wait is seen to follow it ([rememberWaitAfterStop]). */
private const val WAIT_BRIDGE_MS = 150L

/**
 * The short wait after a stop, as Home shows it ([TunnelManager.cooldownActive], which the shell starts from an effect).
 * That effect runs a frame after the run was seen to end, and the frame between read «Отключено», with its own disc and
 * hint, between two «Остановка…»: a flicker on every disconnect. A run seen to end counts as waiting from that very
 * frame, until the wait is seen or [WAIT_BRIDGE_MS] have passed — a run that ends with no wait after it (given up before
 * its process started) reads «Остановка…» that much longer.
 */
@Composable
private fun rememberWaitAfterStop(state: ConnectionState): Boolean {
    val waiting by TunnelManager.cooldownActive.collectAsStateWithLifecycle()
    // plain holders, not states: they are read and written in this one composition, which a change of [state] or of
    // [waiting] brings about anyway
    val before = remember { Ref<ConnectionState>() }
    val bridge = remember { booleanArrayOf(false) }
    var bridgeOver by remember { mutableIntStateOf(0) }
    val was = before.value
    before.value = state
    val idle = state is ConnectionState.Idle
    if (idle && was != null && (was.powerIsOn || was is ConnectionState.Stopping) && !was.paused) bridge[0] = true
    if (waiting || !idle) bridge[0] = false
    val bridging = bridge[0]
    LaunchedEffect(bridging) {
        if (bridging) {
            delay(WAIT_BRIDGE_MS)
            bridge[0] = false
            bridgeOver++
        }
    }
    // read, so that the bridge ends by a composition of its own when nothing else changes
    bridgeOver
    return waiting || bridging
}

/** Notifications off: the status and the captcha prompt cannot show (L-29). Asked again on each return to the screen. */
@Composable
private fun rememberNotificationsEnabled(): Boolean {
    val context = LocalContext.current
    // asked for the first frame too: started as «on», the card of a user who has them off came in on every opening
    var enabled by remember { mutableStateOf(NotificationManagerCompat.from(context).areNotificationsEnabled()) }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            enabled = NotificationManagerCompat.from(context).areNotificationsEnabled()
        }
    }
    return enabled
}

/**
 * The header's switch between Home's two layouts, on «Главная» only, before the gear: its icon shows the layout a tap
 * gives (the operator, 2026-11-26).
 */
@Composable
internal fun HomeLayoutSwitch(layout: HomeLayout) {
    val store = LocalStore.current
    IconBtn(
        icon = if (layout == HomeLayout.One) Icons.viewList else Icons.viewOne,
        description = stringResource(if (layout == HomeLayout.One) R.string.home_layout_to_list else R.string.home_layout_to_one),
        // on the app's scope: the choice is stored even if the screen goes the same moment
        onClick = { TunnelManager.scope.launch { store.saveHomeLayout(layout.other) } },
    )
}

/**
 * What a tap on the C needs, and what Home says of it: whether the profile can start ([blocker] null), and whether what
 * it lacks is its link ([linkMissing]; a start names the link first — then the VK account, then the hashes, RunView.startBlocker).
 */
internal class HomeStart(
    val blocker: ConnectionStartBlocker?,
    val linkMissing: Boolean,
    /** The profile's settings were read from the store: [blocker] speaks of them, not of values not given yet. */
    val loaded: Boolean,
    val tap: () -> Unit,
    /** The phone has a selected VK account, as last read. */
    val accountSelected: Boolean,
)

/**
 * The C's tap: stop, the captcha, or a start — the profile's settings checked, then the app's one start (the shell's,
 * [LocalVpnStart]: Android's notifications and VPN questions asked, then the service started; §0 item 26).
 */
@Composable
private fun rememberHomeStart(auth: TunnelAuthSnapshot, onInvalidConfiguration: () -> Unit): HomeStart {
    val context = LocalContext.current.applicationContext
    // the connection's own store (card p3-list-notes): what a tap starts, and what Home says of it, is the profile
    // chosen here — «Туннель» may be showing another one
    val store = remember(context) { connectionStore(context) }
    val messages = LocalOwners.current.messages
    val scope = rememberCoroutineScope()
    val nav = LocalNav.current
    val invalid by rememberUpdatedState(onInvalidConfiguration)

    // null until the store has emitted: a tap before that starts nothing (§4.2 rule 3)
    val storedPeer by store.peer.collectAsStateWithLifecycle(initialValue = null)
    val vkHashes by store.vkHashes.collectAsStateWithLifecycle(initialValue = "")
    val checkResults by store.vkHashCheckResults.collectAsStateWithLifecycle(initialValue = "{}")
    val manualPorts by store.manualPortsEnabled.collectAsStateWithLifecycle(initialValue = false)
    val peerPort by store.serverPeerPort.collectAsStateWithLifecycle(initialValue = CsqttConstants.Network.DEFAULT_SERVER_PEER_PORT)
    // from the connection's own cache, never the screens': that one is the open profile's, which need not be the
    // connection. Null until this process has read them once
    remember(context) { ConnectionStartCache.follow(context) }
    val access by store.vkAccess.collectAsStateWithLifecycle(initialValue = ConnectionStartCache.access)
    // card p3-teams-guests: whether the start needs the account is the way AND its «Авторизация»
    val identity by store.vkIdentity.collectAsStateWithLifecycle(initialValue = VkIdentity.Auto)
    val vkToken by store.vkAccessToken.collectAsStateWithLifecycle(initialValue = ConnectionStartCache.token)
    val linkHashesRemoved by store.linkHashesRemoved.collectAsStateWithLifecycle(initialValue = emptySet())
    // the set the server sent is the one a link's run counts (SourceCalls): read with the two above
    val received by store.receivedHashes.collectAsStateWithLifecycle(initialValue = ConnectionStartCache.received)
    // card p3-dion-account: «Свой звонок» with the phone's Dion in the run starts without the VK account
    val provider by store.provider.collectAsStateWithLifecycle(initialValue = Provider.VK)
    val dionUsable by store.dionUsable.collectAsStateWithLifecycle(initialValue = false)

    val link = remember(auth.csqttLink) { parseCsqttLink(auth.csqttLink) }
    val hashSettingsLoaded = access != null && vkToken != null && received != null
    // What a start checks of the profile's settings: one function, which «Переподключить» asks too (startBlocker). Until
    // the hash settings are read the hashes are not ready
    val blocker = remember(
        auth.csqttLinkMode, auth.csqttLink, auth.connectionPassword, auth.connectionPasswordState, storedPeer, manualPorts,
        peerPort, vkHashes, checkResults, access, vkToken, linkHashesRemoved, received, identity, provider, dionUsable,
    ) {
        val way = access
        if (!hashSettingsLoaded || way == null) {
            ConnectionStartBlocker.Hashes
        } else {
            startBlocker(
                StartCheck(
                    linkMode = auth.csqttLinkMode,
                    link = auth.csqttLink,
                    peer = storedPeer.orEmpty(),
                    manualPorts = manualPorts,
                    peerPort = peerPort,
                    password = auth.connectionPassword,
                    passwordReadable = auth.connectionPasswordState != StoredSecretState.Unreadable,
                    ownHashes = vkHashes,
                    hashChecks = checkResults,
                    access = way,
                    tokenPresent = vkToken?.isNotBlank() == true,
                    removedOwner = linkHashesRemoved,
                    received = received.orEmpty(),
                    identity = identity,
                    provider = provider,
                    dionUsable = dionUsable,
                ),
            )
        }
    }
    val loaded = storedPeer != null && hashSettingsLoaded && auth.isLoaded

    val passwordReset = stringResource(R.string.home_password_reset)
    // P3 §1.9: the one runtime permission is asked by Android itself at a connect, right before the VPN consent, with
    // no dialog of ours before it — in the shell, the app's one start (§0 item 26: a server card starts there too)
    val vpn = LocalVpnStart.current

    val tap: () -> Unit = tap@{
        val state = TunnelManager.currentConnectionState()
        if (TunnelManager.stopping.value) return@tap
        when (connectionVisuals(state, TunnelManager.cooldownActive.value, configurationValid = blocker == null).tap) {
            Tap.Nothing -> Unit
            Tap.Captcha -> openCaptcha(context)
            Tap.Resume -> TunnelStart.resume(context)
            Tap.Stop -> {
                vpn.forget()
                TunnelStart.stop(context)
            }
            Tap.Start -> {
                if (!loaded) return@tap
                if (blocker != null) {
                    TunnelStart.logBlocked(blocker)
                    if (blocker == ConnectionStartBlocker.Account) {
                        // VK lets only a signed-in account into its calls: the start is not sent. With no account on the
                        // phone the tap opens the sign-in — «Главная» already says why (the operator, 2026-12-03: «Open the
                        // sign-in»); with accounts and none selected the cause card says to choose one (plan §3.4)
                        scope.launch {
                            when (val refusal = store.noAccountRefusal()) {
                                VkRefusal.NoAccount -> openVkSignIn(nav, auth.profile)
                                else -> TunnelManager.recordRunFailure(refusal.cause, context)
                            }
                        }
                    } else if (blocker == ConnectionStartBlocker.StoredSecret) {
                        scope.launch {
                            if (store.resetUnreadableConnectionPassword()) messages.show(passwordReset)
                            invalid()
                        }
                    } else {
                        invalid()
                    }
                    return@tap
                }
                vpn.start()
            }
        }
    }
    return HomeStart(
        blocker, linkMissing = auth.isLoaded && auth.csqttLinkMode && link == null, loaded = loaded, tap = tap,
        accountSelected = vkToken?.isNotBlank() == true,
    )
}

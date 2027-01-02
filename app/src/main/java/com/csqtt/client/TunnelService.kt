package com.csqtt.client

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.wifi.WifiInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import androidx.annotation.RequiresApi
import androidx.core.app.NotificationCompat
import com.csqtt.client.ui.design.Tone
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.net.HttpURLConnection
import java.net.URL

private const val TUNNEL_NOTIFICATION_CHANNEL_ID = CsqttConstants.Notifications.TUNNEL_CHANNEL_ID
private const val TUNNEL_NOTIFICATION_ID = CsqttConstants.Notifications.TUNNEL_NOTIFICATION_ID
private const val NOTIFICATION_MIN_REBUILD_INTERVAL_MS = 5_000L
private const val NETWORK_SWAP_SETTLE_MS = 4_000L
private const val NETWORK_LOSS_GRACE_MS = 2_000L
private const val OWN_NETWORK_SETTLES_MS = 500L
// Network callbacks drive the Wi-Fi auto-pause; this poll is only a safety net. The pause now lasts as long as the
// phone stays on Wi-Fi (hours), so a 1 s poll woke the app every second for all of it.
private const val AUTO_PAUSE_WIFI_RECONCILE_MS = 15_000L
private const val AWAIT_NETWORK_SHOWN_AFTER_MS = 5_000L
private const val AWAIT_NETWORK_RESCAN_MS = 15_000L
// M-74: the tunnel service refreshes due subscriptions at most this often while connected
private const val SUBSCRIPTION_CHECK_WHILE_CONNECTED_MS = 60 * 60_000L
private const val VK_PROBE_CONNECT_TIMEOUT_MS = 3_000
private const val VK_PROBE_READ_TIMEOUT_MS = 3_000
private val VK_PROBE_URLS = listOf(
    "https://login.vk.ru/",
    "https://api.vk.com/",
    "https://vk.ru/",
)

/**
 * The VK account a run enters its calls with (card p3-vk-account-entry): the phone's selected one, a fresh token of it
 * (SettingsStore.freshVkToken), and the hashes «По хешам» joins — none for «Свой звонок», whose core makes its own call.
 */
internal sealed class AccountResolution {
    data class Ok(val hashes: String, val key: String, val token: String) : AccountResolution() {
        override fun toString(): String = "Ok(key=$key)"
    }

    /** [refusal]: what VK said of the account, or that the phone holds none; null for a failure that may pass ([reason]). */
    data class Failed(val refusal: VkRefusal?, val reason: String? = null) : AccountResolution()

    companion object {
        /**
         * The account a start of [access] goes with, from what the store answered of the selected account [key] ([fresh]).
         * A mint that got no answer — no network yet, VK out of reach for a moment — is no reason not to start: the run
         * goes with the last token the phone holds of the account ([held]), and the core renews it through
         * `VK_TOKEN_NEEDED` once VK answers (the way the run's restore and recovery start on the token they hold). Only
         * with no token at all is it a failure that may pass.
         */
        fun of(access: VkAccess, hashes: String, key: String, fresh: SettingsStore.FreshToken, held: String): AccountResolution {
            val calls = if (access == VkAccess.Around) "" else hashes
            return when (fresh) {
                is SettingsStore.FreshToken.Minted -> Ok(calls, key, fresh.token)
                is SettingsStore.FreshToken.Held -> Ok(calls, key, fresh.token)
                is SettingsStore.FreshToken.Refused -> Failed(fresh.refusal)
                is SettingsStore.FreshToken.Unavailable -> if (held.isNotBlank()) Ok(calls, key, held) else Failed(null, fresh.reason)
            }
        }
    }
}

class TunnelService : Service() {
    private val serviceJob = SupervisorJob()
    private val serviceScope = CoroutineScope(serviceJob + Dispatchers.Default)

    // P3 §1.9: the CPU and the Wi-Fi radio are held only while that buys something (TunnelLockPolicy)
    private val locks by lazy { TunnelLocks(this) }
    private val lockPolicy = TunnelLockPolicy()
    private var lockWatchJob: Job? = null
    private var screenReceiver: BroadcastReceiver? = null
    @Volatile
    private var screenOn = true
    private var updateJob: Job? = null
    private var startJob: Job? = null
    // bumped on Main by a start, a restore (a switch and a resume included), a stop and a deploy; read by background work
    @Volatile
    private var startGeneration = 0L
    // the tunnel status notification: built and posted only while the screen is on, ≥ 5 s apart (M-48)
    private val notificationThrottle = NotificationThrottle(NOTIFICATION_MIN_REBUILD_INTERVAL_MS)
    @Volatile
    private var isStopping = false
    @Volatile
    private var resourcesReleased = false
    private var foregroundStarted = false
    private lateinit var connectivityManager: ConnectivityManager
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    private var airplaneModeReceiver: BroadcastReceiver? = null
    private var networkSwapJob: Job? = null
    private var networkLossJob: Job? = null
    private val physicalNetworks = PhysicalNetworkTracker<Network>()
    // «Только прокси»: this app's own way out, followed while such a run is wanted (under ownNetworkLock)
    private val ownNetworkLock = Any()
    private var ownNetworkCallback: ConnectivityManager.NetworkCallback? = null
    private val physicalCandidates = mutableSetOf<Network>()
    private val vkProbeJobs = mutableMapOf<Network, Job>()
    private val vkProbeVoices = mutableMapOf<Network, VkProbeVoice>()
    private val vkProbeLock = Any()
    private var vkRecoveryJob: Job? = null
    private var autoPauseSettingsJob: Job? = null
    private var autoPauseWifiWatchJob: Job? = null
    private var domainRoutingSettingsJob: Job? = null
    private val autoPauseMutex = Mutex()
    private val wifiNetworkLock = Any()
    private val physicalWifiNetworks = mutableSetOf<Network>()
    // B5f2: the last readable name of each Wi-Fi network, held only while a list rule is on (under wifiNetworkLock)
    private val wifiNames = WifiNameCache<Network>()
    // the physical callback carries location info (API 31+) only while a list rule is on (F3)
    private val networkCallbackLock = Any()
    private var networkCallbackFlagged = false
    @Volatile
    private var wifiRules = WifiRules()
    // the service has the location type, or needs none (API 26–28) (F4)
    @Volatile
    private var locationTypeActive = false
    // the network the «Запомнить» notice asks about, and every network this run offered (under autoPauseMutex)
    private var postedOffer: String? = null
    private val offeredNames = mutableSetOf<String>()
    @Volatile
    private var autoPauseOnWifiEnabled = false
    @Volatile
    private var autoPauseRequested = false
    /** The run is paused — for the Wi-Fi, or for a server's work (P3 B4b-2): the service's one paused flag. */
    @Volatile
    private var autoPausedForWifi = false

    /**
     * The Wi-Fi network the pause is on, as the pause's own check read it (card p3-notices-look, the review's F1): the
     * notice's «Пауза Wi-Fi · <сеть>». Never the published status, which a check publishes after its decision; null where
     * no list rule makes the app read names.
     */
    @Volatile
    private var pausedOnWifi: String? = null
    // P3 B4b-2: the Wi-Fi networks «Возобновить» was tapped on: no Wi-Fi pause there until the phone leaves them (under
    // wifiNetworkLock); the next visit to the network pauses again
    private val wifiResumedOn = mutableSetOf<Network>()
    // P3 B6a-2: the networks «Не сейчас» was answered for, by name: not asked about again until the phone leaves them
    // (under wifiNetworkLock, kept by declinesKept); nothing stored (§1.7)
    private val wifiDeclinedNames = mutableSetOf<String>()
    // «имя сети неизвестно» said only once it lasts (under autoPauseMutex, from publishWifiStatus)
    private val nameUnknown = NameUnknownSettle()

    override fun onCreate() {
        super.onCreate()
        instance = this
        TunnelManager.activeScope = serviceScope
        createNotificationChannel()
        // the profiles' names, for the notice's header (F-Notifications' «Хельсинки»): read here, never at a post
        serviceScope.launch { SettingsStore(applicationContext).profileList.collect { list -> TunnelManager.profileNames = list.toMap() } }
        // «Остановить раздачу» goes at its tap and comes with the sharing; the status loop would say it some seconds later.
        // On Main, where that loop posts too: the last post is the newest
        serviceScope.launch(Dispatchers.Main) {
            ShareManager.state.map { it is ShareState.On }.distinctUntilChanged().drop(1).collect { postTunnelStatus() }
        }

        connectivityManager = getSystemService(ConnectivityManager::class.java)
        registerAirplaneModeReceiver()
        registerPhysicalNetworkCallback()
        observeAutoPauseOnWifi()
        observeDomainRoutingSettings()
        watchLocks()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent == null) {
            // the system's restart is a new run: a server's work it was paused for is not its own (P3 B4b-2)
            TunnelManager.workPause.value = null
            return if (restoreTunnel()) START_STICKY else START_NOT_STICKY
        }

        when (intent.action) {
            "START" -> {
                if (isStopping) return START_NOT_STICKY
                isStopping = false
                resourcesReleased = false
                startJob?.cancel()
                val requestGeneration = ++startGeneration
                autoPauseRequested = true
                // a start never begins paused for a server's work: only a run's switch over a tunnel that runs asks that
                TunnelManager.workPause.value = null
                TunnelManager.beginStartRequest(applicationContext)
                val notification = createNotification()
                if (!tryStartPersistentForeground(notification, "запуск VPN")) {
                    TunnelManager.starting.value = false
                    TunnelManager.recordRunFailure(StopCause.FOREGROUND_REFUSED, applicationContext)
                    stopSelf()
                    return START_NOT_STICKY
                }

                val intentGenId = intent.getLongExtra("generation_id", 0L)
                val intentSalt = intent.getStringExtra("session_salt") ?: ""

                startJob = serviceScope.launch {
                    try {
                        // the run's own profile from now on (the run reads its own profile, the operator 2026-11-21):
                        // the one the START was built for; editing another profile never reaches the run
                        intent.getIntExtra(CsqttConstants.General.EXTRA_RUN_PROFILE, -1).takeIf { it >= 0 }
                            ?.let { SettingsStore(applicationContext).saveRunProfile(it) }
                        val store = SettingsStore(applicationContext, ProfileScope.Run)
                        // the run is wanted from now on, however long it waits for a network: a kill and the system's
                        // restart (restoreTunnel) bring it back; every way a start ends saves false (stopTunnel)
                        store.saveTunnelWasRunning(true)
                        applyWifiRules(store.wifiRules.first())
                        if (reconcileWifiAutoPause()) {
                            TunnelManager.starting.value = false
                            return@launch
                        }
                        if (!isCurrentStart(requestGeneration)) return@launch
                        val genId = store.reserveConnectionGeneration(intentGenId)
                        val salt = if (intentSalt.isNotBlank() && genId == intentGenId) {
                            intentSalt
                        } else {
                            newTunnelSessionId()
                        }

                        // card p3-apply-bar: what this start read of its profile, as its intent carries it — the run
                        // keeps it beside its parameters, and the screens compare the store with it (RunRead). An
                        // intent with none is read here, from the same store
                        val read = intent.runRead() ?: store.runRead()
                        followOwnNetwork(read.proxy != null)
                        val requestedWorkers = intent.getIntExtra("workers_per_hash", CsqttConstants.Tunnel.DEFAULT_WORKERS)
                        val requestedVkAuthMode = sanitizeVkAuthMode(intent.getStringExtra("vk_auth_mode"))
                        val intentHashes = intent.getStringExtra("vk_hashes") ?: ""
                        // «Звонки VK»: the way the profile holds, read once with the rest. The run's two modes are that
                        // way's pair; nothing is corrected in the store
                        val access = VkAccess.of(read.hashMode, requestedVkAuthMode)
                        // card p3-teams-links, p3-dion: what the links the start carries hold, with the run's «Провайдер»
                        val held = Held.of(intentHashes, read.settings.provider)
                        val workersPerHash = WorkerCountPolicy.normalize(
                            requestedWorkers,
                            maximum = WorkerCountPolicy.maximum(access != VkAccess.Hashes || access.teamsRun(read.identity, held)),
                        )
                        awaitVkNetwork()
                        if (!isCurrentStart(requestGeneration)) return@launch
                        // who enters is the connection's «Авторизация» (card p3-teams-guests): the account's fresh token
                        // now where the way needs it, the selected account's key alone for «Авто»'s reserve, nothing for a
                        // guest or «С сервера»; and by links the list — a link's owner's set with the participant's own,
                        // or an own server's — as it is
                        val identity = read.identity
                        if (access.guestCannotJoin(identity, held)) {
                            TunnelManager.starting.value = false
                            TunnelManager.updateLog("vk_guest_links", "[СТОП] ${StopCause.GUEST_NO_LINKS}", 99, true)
                            if (isCurrentStart(requestGeneration)) TunnelManager.recordRunFailure(StopCause.GUEST_NO_LINKS, applicationContext)
                            launch(Dispatchers.Main) { if (isCurrentStart(requestGeneration)) stopTunnel(finishVkCalls = true) }
                            return@launch
                        }
                        // card p3-dion-account (§20.6 P2): «Свой звонок» with the phone's Dion in the run brings its room
                        val own = if (access == VkAccess.Around) ownStart(store, read.settings.provider, identity) else null
                        val resolution = resolveFor(store, access, identity, intentHashes, own?.held ?: held)
                        if (resolution is AccountResolution.Failed) {
                            TunnelManager.starting.value = false
                            TunnelManager.updateLog(
                                "vk_auto_calls_error",
                                resolution.refusal?.logLine
                                    ?: "[ERR] Звонки: аккаунт VK не ответил${resolution.reason?.let { " · $it" }.orEmpty()}",
                                99,
                                true,
                            )
                            if (isCurrentStart(requestGeneration)) {
                                TunnelManager.recordRunFailure(StopCause.vkCallsNotCreated(resolution.refusal), applicationContext)
                            }
                            launch(Dispatchers.Main) { if (isCurrentStart(requestGeneration)) stopTunnel(finishVkCalls = true) }
                            return@launch
                        }
                        val account = resolution as AccountResolution.Ok

                        val routing = store.routingSnapshot.first()   // M-57: one read, the same rule as every push

                        val params = TunnelParams(
                            peer = intent.getStringExtra("peer") ?: "",
                            // an own call is given the phone's room alone, never a profile's links (a server's room among
                            // them would read as the phone's own)
                            vkHashes = own?.room ?: account.hashes,
                            secondaryVkHash = intent.getStringExtra("secondary_vk_hash") ?: "",
                            workersPerHash = workersPerHash,
                            dynamicTop = store.dynamicTopOf(read.profile),
                            port = intent.getIntExtra("port", 0),
                            sni = intent.getStringExtra("sni") ?: "",
                            connectionPassword = intent.getStringExtra("connection_password") ?: "",
                            protocol = intent.getStringExtra("protocol") ?: "udp",
                            vkAuthMode = access.authMode,
                            captchaMode = sanitizeCaptchaMode(intent.getStringExtra("captcha_mode")),
                            captchaSolveMethod = intent.getStringExtra("captcha_solve_method") ?: "auto",
                            fingerprint = intent.getStringExtra("fingerprint") ?: CsqttConstants.Tunnel.DEFAULT_FINGERPRINT,
                            clientIds = intent.getStringExtra("client_ids") ?: CsqttConstants.Tunnel.DEFAULT_CLIENT_IDS,
                            obfsMode = intent.getStringExtra("obfs_mode")
                                ?.takeIf { it == "unified" }
                                ?: CsqttConstants.Tunnel.DEFAULT_OBFS_MODE,
                            turnTransport = intent.getStringExtra("turn_transport")
                                ?.takeIf { it == CsqttConstants.Tunnel.TURN_TRANSPORT_TCP_TLS }
                                ?: CsqttConstants.Tunnel.DEFAULT_TURN_TRANSPORT,
                            dpiSplit = DpiSplitMode.fromStored(intent.getStringExtra(DpiSplitMode.EXTRA)),
                            srtpMode = sanitizeSrtpMode(intent.getStringExtra("srtp_mode")),
                            customTurnIps = intent.getStringExtra("custom_turn_ips") ?: "",
                            generationId = genId,
                            sessionSalt = salt,
                            allowHashRedistribution = access != VkAccess.Hashes,
                            vkHashMode = access.hashMode,
                            vkAccessToken = account.token,
                            vkAccount = account.key,
                            vkIdentity = access.coreIdentity(identity, held),
                            provider = own?.providers?.main ?: read.settings.provider,
                            streamsPerHash = read.settings.streamsPerHash,
                            ownerStreams = read.settings.ownerStreams,
                            serverLogins = if (access == VkAccess.Server) {
                                store.serverLogins(
                                    intent.getStringExtra("peer") ?: "", intent.getStringExtra("connection_password") ?: "",
                                )
                            } else {
                                ""
                            },
                            serverBinds = store.serverBinds(
                                intent.getStringExtra("peer") ?: "", intent.getStringExtra("connection_password") ?: "",
                            ),
                            domainRoutingEnabled = routing.hasDomainRules,
                            domainIsWhitelist = routing.domainIsWhitelist,
                            templateDomains = routing.useTemplate,
                            directDomains = routing.activeDomains,
                            ipRoutingEnabled = routing.hasIpRules,
                            ipIsWhitelist = routing.ipIsWhitelist,
                            directIps = routing.activeIps,
                            proxy = read.proxy,
                        )
                        val taken = read
                        launch(Dispatchers.Main) {
                            if (isCurrentStart(requestGeneration)) startTunnel(params, read = taken)
                        }
                        keepDionAlive(store)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Log.e("TunnelService", "Unable to prepare tunnel start", e)
                        TunnelManager.updateLog(
                            "service_start_error",
                            "Ошибка подготовки VPN-сервиса: ${e.message ?: e.javaClass.simpleName}",
                            99,
                            true,
                        )
                        TunnelManager.starting.value = false
                        if (isCurrentStart(requestGeneration)) {
                            TunnelManager.recordRunFailure(StopCause.startError(e.message ?: e.javaClass.simpleName), applicationContext)
                        }
                        launch(Dispatchers.Main) { if (isCurrentStart(requestGeneration)) stopTunnel(finishVkCalls = true) }
                    }
                }
            }
            "STOP", "DISCONNECT" -> {
                stopTunnel(finishVkCalls = true)
            }
            // «Подключаться после перезагрузки», and every update of the app: the run it ended, as the system's own restart brings one back
            ACTION_AFTER_RESTART -> {
                // the user's own tap came first
                if (foregroundStarted) return START_STICKY
                TunnelManager.workPause.value = null
                val restored = restoreTunnel()
                if (restored) TunnelManager.updateLog("after_restart", "[NET] ${intent.getStringExtra(EXTRA_AFTER) ?: AfterRestart.PHONE} · подключаемся снова", 2, false, LogLevel.NET)
                return if (restored) START_STICKY else START_NOT_STICKY
            }
            CsqttConstants.General.ACTION_RESTART_WHEN_VK_REACHABLE -> verifyVkAndRestart()
            CsqttConstants.General.ACTION_VERIFY_VK_REACHABILITY -> verifyVkAndSuspend()
            CsqttConstants.General.ACTION_SWITCH_PROFILE -> switchProfile()
            CsqttConstants.General.ACTION_RECOVER_VK_CALL -> {
                recoverUnavailableVkCall(
                    intent.getStringExtra(CsqttConstants.General.EXTRA_UNAVAILABLE_VK_HASH).orEmpty(),
                )
            }
            "RESTORE_NOTIFICATION" -> {
                if (foregroundStarted && !isStopping) {
                    notificationThrottle.invalidate()
                    postTunnelStatus()
                }
            }
            ACTION_SHARE_OFF -> {
                ShareManager.off()
                if (!foregroundStarted) stopSelf(startId)
                return if (foregroundStarted) START_STICKY else START_NOT_STICKY
            }
            ACTION_WIFI_IN_FRONT -> {
                // a poke that outlived its run created this instance: nothing to do here
                if (!foregroundStarted || isStopping) {
                    if (!foregroundStarted) stopSelf(startId)
                    return START_NOT_STICKY
                }
                refreshWifiInFront()
            }
            // P3 B4b-2: what a run of «Сервер» asks (TunnelManager.workPause) changed — the pause follows it
            ACTION_PAUSE_CHANGED, ACTION_RESUME -> {
                if (!foregroundStarted || isStopping) {
                    if (!foregroundStarted) stopSelf(startId)
                    return START_NOT_STICKY
                }
                if (intent.action == ACTION_RESUME) resumeHere()
                requestWifiAutoPauseReconciliation()
            }
        }
        return START_STICKY
    }

    /**
     * «Возобновить» (the C of «Главная», the notification; the operator, 2026-12-03): a server's work no longer holds the
     * tunnel (its run's switch goes off), and a Wi-Fi pause lets the tunnel run on this network until the phone leaves it.
     */
    private fun resumeHere() {
        TunnelManager.workPause.value = null
        // only where the Wi-Fi holds the pause: a network the rule does not pause on is not marked for later
        if (!autoPausedForWifi || !shouldPauseOnWifi()) return
        val active = activeWifiNetwork()
        synchronized(wifiNetworkLock) {
            wifiResumedOn += physicalWifiNetworks
            active?.let { wifiResumedOn += it }
        }
        TunnelManager.updateLog("pause_resumed", "[NET] Пауза снята: «Возобновить»", 2, false, LogLevel.NET)
    }

    /** The default network, when it is a Wi-Fi of the phone's own (not the VPN): the one a pause is on. */
    private fun activeWifiNetwork(): Network? {
        val active = runCatching { connectivityManager.activeNetwork }.getOrNull() ?: return null
        val capabilities = runCatching { connectivityManager.getNetworkCapabilities(active) }.getOrNull() ?: return null
        return active.takeIf { hasPhysicalWifiCapability(capabilities) }
    }

    /**
     * «Возобновить» was tapped on the Wi-Fi the phone is on, and the phone has not left it since. A network is left once
     * neither the callback reports it nor Android gives it as the default: Android can give a Wi-Fi as the default a
     * moment after the callback lost it, and the mark forgotten at the loss alone paused the tunnel in that moment (the
     * review's F2 of p3-b4b2-pause). The next visit — another network — pauses again.
     */
    private fun resumedHere(): Boolean {
        val active = activeWifiNetwork()
        return synchronized(wifiNetworkLock) {
            wifiResumedOn.retainAll(marksKept(wifiResumedOn, physicalWifiNetworks, active))
            wifiResumedOn.isNotEmpty()
        }
    }

    /** «Не сейчас» of «Новая сеть Wi-Fi «[name]»» (P3 B6a-2): that network is not asked about until the phone leaves it. */
    private fun declineHere(name: String) {
        synchronized(wifiNetworkLock) { wifiDeclinedNames += name }
    }

    /** «Не сейчас» was answered for [name], and the phone has not left it since ([declinesKept]). */
    private fun declinedHere(onWifi: Boolean, name: String?): Boolean = synchronized(wifiNetworkLock) {
        wifiDeclinedNames.retainAll(declinesKept(wifiDeclinedNames, onWifi, name))
        name != null && name in wifiDeclinedNames
    }

    /**
     * The operator (2026-11-21): a profile picked while the tunnel is on — the run reconnects onto it, resolved from the
     * store as a restore is, the VPN staying up (a switching start). A stopping run ends; a Wi-Fi-paused one resumes from
     * the active profile anyway. The old run's per-connect VK calls end with it.
     */
    private fun switchProfile() {
        // a stop already under way keeps its cause (review H5)
        val ending = isStopping || autoPausedForWifi || TunnelManager.stopping.value
        if (ending || (!TunnelManager.running.value && !TunnelManager.starting.value)) {
            // a «Переподключить» that reached a run on its way out is not made: the bar does not wait for it
            TunnelManager.reconnecting.value = false
            return
        }
        // B5g: nothing is cleared; restoreTunnel opens the new connection's heading before its calls are logged
        if (!restoreTunnel(switching = true)) stopTunnel()
    }

    /** [switching]: a profile switch of a run that is on, not the system's restart or a Wi-Fi resume. */
    private fun restoreTunnel(switching: Boolean = false): Boolean {
        if (isStopping || !serviceJob.isActive) return false
        startJob?.cancel()
        val requestGeneration = ++startGeneration
        isStopping = false
        resourcesReleased = false
        TunnelManager.beginStartRequest(applicationContext)
        val notification = createNotification(
            if (switching) ProfileSwitch.notice(TunnelManager.switchTarget, TunnelManager.sourceProfile) else "Восстановление соединения…",
        )
        if (!tryStartPersistentForeground(notification, "восстановление VPN")) {
            TunnelManager.starting.value = false
            TunnelManager.recordRunFailure(StopCause.FOREGROUND_REFUSED, applicationContext)
            stopSelf()
            return false
        }

        val appContext = applicationContext
        startJob = serviceScope.launch {
            try {
                // a resume and the system's restart come back on the run's own profile (run_profile); a switch resolves
                // its pick, fixed (an add while it runs does not change it, run-profile review P1)
                val store = SettingsStore(appContext, ProfileSwitch.restoreScope(switching, TunnelManager.switchTarget))

                val wasRunning = store.tunnelWasRunning.first()
                if (!wasRunning) {
                    Log.d("TunnelService", "restoreTunnel: tunnelWasRunning=false, автостарт отменён — чужой VPN не нужно убивать")
                    launch(Dispatchers.Main) { stopTunnel() }
                    return@launch
                }
                // as a START saves it: from now on the run is this boot's, so a restart of the phone is answered once
                // (AfterRestart), however long the run waits for a network
                if (!switching) store.saveTunnelWasRunning(true)
                autoPauseRequested = true
                applyWifiRules(store.wifiRules.first())
                if (reconcileWifiAutoPause()) return@launch

                // a switch resolves the picked profile while the old run still runs: the old run keeps its identity until
                // the core switches (profile-switch review H2)
                val runIdentity = TunnelManager.runIdentity()
                val source = resolveConnectionSource(store)
                val pickedIdentity = TunnelManager.runIdentity()
                if (switching) TunnelManager.applyRunIdentity(runIdentity)
                if (source == null) {
                    TunnelManager.updateLog(
                        "connection_source_error",
                        "[ПОДКЛЮЧЕНИЕ] Не удалось разобрать сохранённую ссылку или найти адрес сервера. Откройте настройки подключения.",
                        99,
                        true,
                    )
                    if (isCurrentStart(requestGeneration)) {
                        TunnelManager.recordRunFailure(StopCause.NO_CONNECTION_SOURCE, applicationContext)
                    }
                    launch(Dispatchers.Main) {
                        if (isCurrentStart(requestGeneration)) stopTunnel(finishVkCalls = true)
                    }
                    return@launch
                }
                // the profile a resume or the system's restart resolved is the run's from now on, also when none was
                // saved (an app update while connected, the run's profile deleted while paused: run-profile verify N1)
                if (!switching) store.saveRunProfile(store.selectedProfileIndex.first())
                if (
                    !store.csqttLinkMode.first() &&
                    store.connectionPasswordState.first().state == StoredSecretState.Unreadable
                ) {
                    TunnelManager.updateLog(
                        "connection_secret_unreadable",
                        "[ПОДКЛЮЧЕНИЕ] Не удалось прочитать сохранённый пароль подключения. Откройте настройки и введите его заново.",
                        99,
                        true,
                    )
                    if (isCurrentStart(requestGeneration)) {
                        TunnelManager.recordRunFailure(StopCause.PASSWORD_UNREADABLE, applicationContext)
                    }
                    launch(Dispatchers.Main) {
                        if (isCurrentStart(requestGeneration)) stopTunnel(finishVkCalls = true)
                    }
                    return@launch
                }
                val genId = store.reserveConnectionGeneration()
                val salt = newTunnelSessionId()
                // card p3-apply-bar: the profile is read once, here, as a START's is read at its tap (RunRead): what
                // the run takes of it and what it keeps as its record are the same reading. The settings were read
                // one by one after the wait for a network, and the hash mode a second time there
                val read = store.runRead()
                if (switching) TunnelManager.switchesTo(read.proxy)
                followOwnNetwork(read.proxy != null)
                awaitVkNetwork()
                if (!isCurrentStart(requestGeneration)) return@launch
                when (val run = storedRunParams(store, source, read, genId, salt)) {
                    is StoredRun.Ready -> {
                        launch(Dispatchers.Main) {
                            if (isCurrentStart(requestGeneration)) startTunnel(run.params, if (switching) pickedIdentity else null, read)
                        }
                        keepDionAlive(store)
                    }
                    is StoredRun.Refused -> {
                        TunnelManager.updateLog("connection_credentials_error", run.log, 99, true)
                        if (isCurrentStart(requestGeneration)) TunnelManager.recordRunFailure(run.cause, applicationContext)
                        launch(Dispatchers.Main) {
                            if (isCurrentStart(requestGeneration)) stopTunnel(finishVkCalls = true)
                        }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e("TunnelService", "Unable to restore tunnel", e)
                TunnelManager.updateLog(
                    "service_restore_error",
                    "Ошибка восстановления VPN: ${e.message ?: e.javaClass.simpleName}",
                    99,
                    true,
                )
                if (isCurrentStart(requestGeneration)) {
                    TunnelManager.recordRunFailure(StopCause.startError(e.message ?: e.javaClass.simpleName), applicationContext)
                }
                launch(Dispatchers.Main) {
                    if (isCurrentStart(requestGeneration)) stopTunnel(finishVkCalls = true)
                }
            }
        }
        return true
    }

    /**
     * The keep-alive (card p3-dion-account, §20.3 A4 b): at every tunnel start, once the run is on its way and never before
     * it, the selected Dion account's sign-in with under 7 days left is renewed — so one kept only as VK's reserve does not
     * lapse unseen.
     */
    private fun keepDionAlive(store: SettingsStore) {
        serviceScope.launch { runCatching { DionSession.keepAlive(store.dionKeep()) } }
    }

    /**
     * A dead call of «Свой звонок» (shouldReplaceUnavailableVkHash): the run's own call ended, and the core is started
     * again on the run's own parameters — its account and the token it holds (a stale one the core renews through
     * VK_TOKEN_NEEDED) — and makes a new call (card p3-vk-run-account: a recovery changes nothing else of the run). In «По
     * хешам» a dead hash is taken out by TunnelManager and nothing is made. The «Через API» recovery, which made calls
     * through VK's own API, went with that way (plan VK-ACCOUNT-ENTRY §3.5: its 9005 loop ends here).
     */
    private fun recoverUnavailableVkCall(hash: String) {
        if (hash.isBlank()) {
            TunnelManager.completeVkCallRecovery()
            return
        }
        serviceScope.launch {
            var restartScheduled = false
            // the run this recovery serves: a start, a restore (a switch, a resume), a stop bump the generation on Main; a
            // restart of the same run does not (profile-switch review F1, F2, F6). Every act below is checked against it.
            val generation = startGeneration
            try {
                val previous = TunnelManager.getCurrentParams() ?: return@launch
                // a switch under way replaces this run (switch verify 2)
                if (TunnelManager.switchTarget != null) return@launch
                if (!shouldReplaceUnavailableVkHash(previous.vkHashMode)) return@launch
                val store = SettingsStore(applicationContext, ProfileScope.Run)
                val nextGeneration = store.reserveConnectionGeneration(
                    proposed = if (previous.generationId == Long.MAX_VALUE) Long.MAX_VALUE else previous.generationId + 1,
                )
                val restart = ownCallRestart(previous, hash, recoveredRoom(store, previous, hash))
                    .copy(generationId = nextGeneration, sessionSalt = newTunnelSessionId())
                // VK alone under «Свой аккаунт» enters with its token at once (the review's F2): a run that started on the
                // room held none — the core deferred it — so it is minted now, as a start mints it
                val next = if (restartNeedsToken(restart)) restart.copy(vkAccessToken = runToken(store, restart.vkAccount)) else restart
                launch(Dispatchers.Main) {
                    if (startGeneration != generation) return@launch
                    TunnelManager.start(applicationContext, next, isSwitching = true)
                }
                restartScheduled = true
            } finally {
                // a recovery whose run was replaced leaves the new run's own recovery flag alone (review H7)
                if (!restartScheduled && startGeneration == generation) TunnelManager.completeVkCallRecovery()
            }
        }
    }

    /**
     * The links an own call's recovery starts on (card p3-dion-account, §20.4): a dead VK call keeps the run's own room (the
     * core makes the new call); the run's own room dead is made again — once a run, within 30 s — and with none the
     * restart carries no room: VK alone, «Логи» says why. A run with no room carries none, as before.
     */
    private suspend fun recoveredRoom(store: SettingsStore, previous: TunnelParams, hash: String): String = when {
        !coreOwnRoom(previous) -> ""
        !CallLinks.isDion(hash) -> previous.vkHashes
        // a second death in the run: no third room, and the dead one leaves its account (the review's F6)
        previous.roomRemade -> "".also { DionSession.roomDied(store.dionKeep(), hash) }
        else -> DionSession.remake(store.dionKeep(), hash).also { room ->
            if (room.isEmpty()) TunnelManager.updateLog("dion_no_room", "[DION] Новую комнату Dion не создать — дальше через VK", 36, false)
        }
    }

    /** The run's VK account [key]'s token for a restart: a fresh web token, or the pasted one, or the last it holds; "" for none. */
    private suspend fun runToken(store: SettingsStore, key: String): String = when (val fresh = store.freshVkToken(key)) {
        is SettingsStore.FreshToken.Minted -> fresh.token
        is SettingsStore.FreshToken.Held -> fresh.token
        is SettingsStore.FreshToken.Unavailable -> store.vkAccountToken(key)
        is SettingsStore.FreshToken.Refused -> ""
    }

    private fun tryStartPersistentForeground(notification: Notification, operation: String): Boolean {
        return try {
            startPersistentForeground(notification)
            true
        } catch (e: Exception) {
            Log.e("TunnelService", "Foreground service rejected during $operation", e)
            TunnelManager.updateLog(
                "foreground_start_error",
                "Android заблокировал foreground-сервис ($operation): ${e.message ?: e.javaClass.simpleName}",
                99,
                true,
            )
            false
        }
    }

    private fun isCurrentStart(generation: Long): Boolean =
        generation == startGeneration && !isStopping && serviceJob.isActive

    /**
     * [switchTo]: a profile switch of a run that is on — the core is replaced in place and takes this identity. [read]:
     * what the start read of its profile, the run's record from here (RunRead).
     */
    private fun startTunnel(params: TunnelParams, switchTo: TunnelManager.RunIdentity? = null, read: RunRead? = null) {
        if (isStopping || !serviceJob.isActive) return
        autoPauseRequested = true
        if (pauseWanted()) {
            serviceScope.launch { reconcileWifiAutoPause() }
            return
        }
        updateNotification("")
        reconcileLocks()

        CaptchaWebViewManager.onTunnelStart(applicationContext)

        serviceScope.launch {
            runCatching { SettingsStore(applicationContext).saveTunnelWasRunning(true) }
        }

        if (switchTo != null) {
            serviceScope.launch { runCatching { SettingsStore(applicationContext).saveRunProfile(switchTo.profile) } }
            TunnelManager.switchProfile(this, params, switchTo, read)
        } else {
            TunnelManager.start(this, params, read = read)
        }
        if (!physicalNetworks.hasUsableNetwork()) {
            TunnelManager.suspendForNoNetwork(noNetworkReason())
        }
        startStatsUpdater()
    }

    private fun noNetworkReason(airplaneModeOn: Boolean = isAirplaneModeOn()): PhysicalNetworkPauseReason =
        physicalNetworks.held ?: physicalNetworkPauseReason(airplaneModeOn)

    /**
     * «Только прокси» (card p3-proxy-run): while csqtt's own traffic goes through another app's VPN, or Android lets it into no
     * network, the run waits as it waits for a network and goes on by itself. [on] false: a VPN run, or none; nothing is held.
     */
    private fun followOwnNetwork(on: Boolean) {
        synchronized(ownNetworkLock) {
            if (!on || !serviceJob.isActive) {
                ownNetworkCallback?.let { runCatching { connectivityManager.unregisterNetworkCallback(it) } }
                ownNetworkCallback = null
                holdForOtherVpn(null)
                return
            }
            if (ownNetworkCallback != null) return
            val own = OwnNetwork()
            // the first answer now, before the start looks for a network: the callback's comes a moment later
            own.sees(vpn = goesThroughVpn())
            val callback = if (Build.VERSION.SDK_INT >= 29) ownNetworkCallback(own) else vpnCallback(own)
            ownNetworkCallback = callback
            holdForOtherVpn(own.waitsFor)
            runCatching {
                if (Build.VERSION.SDK_INT >= 29) {
                    connectivityManager.registerDefaultNetworkCallback(callback)
                } else {
                    val vpns = NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_VPN)
                        .removeCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN).build()
                    connectivityManager.registerNetworkCallback(vpns, callback)
                }
            }.onFailure { Log.w("TunnelService", "Unable to follow the app's own network", it) }
        }
    }

    private fun ownNetworkCallback(own: OwnNetwork) = object : ConnectivityManager.NetworkCallback() {
        override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) =
            ownNetworkSays(this, own) { own.sees(vpn = isVpn(capabilities)) }
        override fun onBlockedStatusChanged(network: Network, blocked: Boolean) = ownNetworkSays(this, own) { own.blocks(blocked) }
        override fun onLost(network: Network) = ownNetworkSays(this, own) { own.lost() }
    }

    /**
     * Android 8 and 9, which do not say that a network is blocked: whether Android 8's default callback follows this app's
     * network or the system's could not be found out, so it is not asked. Each VPN that comes or goes is a reason to ask which
     * network this app is on, once Android has settled it.
     */
    private fun vpnCallback(own: OwnNetwork) = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) = look()
        override fun onLost(network: Network) = look()

        private fun look() {
            val callback = this
            serviceScope.launch {
                delay(OWN_NETWORK_SETTLES_MS)
                ownNetworkSays(callback, own) { own.sees(vpn = goesThroughVpn()) }
            }
        }
    }

    /** A callback that is followed no more says nothing. */
    private fun ownNetworkSays(callback: ConnectivityManager.NetworkCallback, own: OwnNetwork, what: () -> Unit) =
        synchronized(ownNetworkLock) {
            if (ownNetworkCallback === callback) {
                what()
                holdForOtherVpn(own.waitsFor)
            }
        }

    private fun goesThroughVpn(): Boolean =
        runCatching { connectivityManager.getNetworkCapabilities(connectivityManager.activeNetwork) }.getOrNull()?.let(::isVpn) ?: false

    private fun isVpn(capabilities: NetworkCapabilities): Boolean = !capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)

    private fun holdForOtherVpn(reason: PhysicalNetworkPauseReason?) {
        if (physicalNetworks.held == reason) return
        reason?.said?.let { TunnelManager.updateLog("own_network", "[СЕТЬ] $it", 2, false, LogLevel.NET) }
        TunnelManager.waitsFor.value = reason
        val transition = physicalNetworks.hold(reason)
        // a run that ends is not told that its network is back
        if (!isStopping) onNetworksChanged(transition)
        sayWait()
    }

    /** What is said of the wait follows two things that change on their own: its reason, and whether the phone has any network. */
    private fun sayWait() {
        val changed = synchronized(vkProbeLock) {
            val now = TunnelManager.waitsFor.value.takeIf { physicalCandidates.isNotEmpty() }
            (now != TunnelManager.waitSaid.value).also { TunnelManager.waitSaid.value = now }
        }
        // the state's word may be the same as before, and the notice says the reason
        if (changed && !isStopping && foregroundStarted && TunnelManager.proxyShown.value) updateNotification("")
    }

    /** [flagged]: B5f2 (F3) — a list rule is on, so the callback carries the network's name (location info, API 31+). */
    private fun registerPhysicalNetworkCallback(flagged: Boolean = false) {
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                networkLossJob?.cancel()
                networkLossJob = null
                requestWifiAutoPauseReconciliation()
                rememberPhysicalCandidate(network)
                if (autoPausedForWifi) return
                startVkNetworkProbe(network)
            }

            override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) {
                updatePhysicalWifiNetwork(network, capabilities)
                requestWifiAutoPauseReconciliation()
                if (hasPhysicalInternetCapability(capabilities)) {
                    rememberPhysicalCandidate(network)
                    if (autoPausedForWifi) return
                    startVkNetworkProbe(network)
                } else {
                    forgetPhysicalNetwork(network)
                }
            }

            override fun onLost(network: Network) {
                forgetPhysicalWifiNetwork(network)
                requestWifiAutoPauseReconciliation()
                forgetPhysicalNetwork(network)
            }
        }
        val registered = if (flagged && Build.VERSION.SDK_INT >= 31) locationFlagged(callback) else callback
        // the new one first, then the old one goes: a network event in between reaches both, and each handler is idempotent
        synchronized(networkCallbackLock) {
            // a rules change racing onDestroy, which cancels the job before it unregisters, registers nothing
            if (!serviceJob.isActive) return
            val previous = networkCallback
            runCatching {
                connectivityManager.registerNetworkCallback(
                    NetworkRequest.Builder()
                        .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                        .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                        .build(),
                    registered,
                )
            }.onSuccess {
                networkCallback = registered
                networkCallbackFlagged = flagged
                previous?.let { runCatching { connectivityManager.unregisterNetworkCallback(it) } }
            }.onFailure {
                Log.w("TunnelService", "Unable to register physical network callback", it)
            }
        }
    }

    @RequiresApi(31)
    private fun locationFlagged(plain: ConnectivityManager.NetworkCallback) =
        object : ConnectivityManager.NetworkCallback(ConnectivityManager.NetworkCallback.FLAG_INCLUDE_LOCATION_INFO) {
            override fun onAvailable(network: Network) = plain.onAvailable(network)
            override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) =
                plain.onCapabilitiesChanged(network, capabilities)
            override fun onLost(network: Network) = plain.onLost(network)
        }

    private fun rememberPhysicalCandidate(network: Network) {
        synchronized(vkProbeLock) {
            physicalCandidates.add(network)
        }
        sayWait()
    }

    private fun isPhysicalCandidate(network: Network): Boolean = synchronized(vkProbeLock) {
        network in physicalCandidates
    }

    private fun startVkNetworkProbe(network: Network) {
        if (autoPausedForWifi) return
        if (physicalNetworks.isUsable(network)) return
        synchronized(vkProbeLock) {
            if (network !in physicalCandidates || vkProbeJobs[network]?.isActive == true) return
            val job = serviceScope.launch(Dispatchers.IO, start = CoroutineStart.LAZY) {
                var failures = 0
                try {
                    while (isActive && !physicalNetworks.isUsable(network)) {
                        // a network the system no longer has, made a candidate again after it was lost: its probe
                        // ends here and takes the candidate with it, where it ran for as long as the service lived
                        if (networkGone(network)) {
                            forgetPhysicalNetwork(network)
                            return@launch
                        }
                        val triedAt = SystemClock.elapsedRealtime()
                        var reason: String? = null
                        if (probeVkThrough(network) { reason = it.javaClass.simpleName }) {
                            if (!isActive || !isPhysicalCandidate(network)) return@launch
                            updatePhysicalNetwork(network, true)
                            return@launch
                        }
                        failures++
                        // a try that outlived what it was for — the network gone, or answering to another check of
                        // it, the run stopping — has nothing to say
                        // while the run is held (another app's VPN) it is not VK that does not answer, and why it waits is said
                        if (isActive && !isStopping && physicalNetworks.held == null && isPhysicalCandidate(network) && !physicalNetworks.isUsable(network)) {
                            vkProbeVoice(network)
                                .failed(triedAt, SystemClock.elapsedRealtime(), vkProbeNetwork(network), reason)
                                ?.let(::logVkProbe)
                        }
                        delay(vkProbeRetryDelayMs(failures))
                    }
                } finally {
                    synchronized(vkProbeLock) {
                        if (vkProbeJobs[network] === coroutineContext[Job]) {
                            vkProbeJobs.remove(network)
                        }
                    }
                }
            }
            vkProbeJobs[network] = job
            job.start()
        }
    }

    private fun vkProbeNetwork(network: Network): String {
        val capabilities = runCatching { connectivityManager.getNetworkCapabilities(network) }.getOrNull()
        return vkProbeNetworkName(
            wifi = capabilities?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true,
            cellular = capabilities?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) == true,
        )
    }

    private fun logVkProbe(line: String) = TunnelManager.updateLog("vk_probe", line, 2, false, LogLevel.NET)

    /**
     * Whether the system no longer has [network]: its onLost has come, or is on its way. Asked outside the network
     * callbacks only (inside one the answer may be stale). Such a network is never made a candidate again: its
     * callbacks are over, so nothing would take it out a second time.
     */
    private fun networkGone(network: Network): Boolean =
        runCatching { connectivityManager.getNetworkCapabilities(network) == null }.getOrDefault(false)

    private fun vkProbeVoice(network: Network): VkProbeVoice = synchronized(vkProbeLock) { vkProbeVoices.getOrPut(network, ::VkProbeVoice) }

    private fun forgetPhysicalNetwork(network: Network) {
        synchronized(vkProbeLock) {
            physicalCandidates.remove(network)
            vkProbeJobs.remove(network)?.cancel()
            vkProbeVoices.remove(network)
        }
        sayWait()
        updatePhysicalNetwork(network, false)
    }

    private fun probeVkThrough(network: Network, failed: (Exception) -> Unit = {}): Boolean = VK_PROBE_URLS.any { address ->
        val url = URL(address)
        probeVkRequest(failed) { network.openConnection(url) as HttpURLConnection }
            ?: probeVkUnboundFallback(network, url, failed)
    }

    private fun probeVkUnboundFallback(network: Network, url: URL, failed: (Exception) -> Unit): Boolean {
        val active = runCatching { connectivityManager.activeNetwork }.getOrNull()
        if (active != null && active != network) return false
        return probeVkRequest(failed) { url.openConnection() as HttpURLConnection } ?: false
    }

    /** [failed] is told what a request ended on: the probe's line names it, so a log tells a timeout from a refused socket. */
    private fun probeVkRequest(failed: (Exception) -> Unit, open: () -> HttpURLConnection): Boolean? {
        val connection = runCatching(open).getOrNull() ?: return null
        return try {
            connection.instanceFollowRedirects = false
            connection.connectTimeout = VK_PROBE_CONNECT_TIMEOUT_MS
            connection.readTimeout = VK_PROBE_READ_TIMEOUT_MS
            connection.useCaches = false
            connection.requestMethod = "GET"
            connection.setRequestProperty("Connection", "close")
            connection.setRequestProperty("Range", "bytes=0-0")
            connection.setRequestProperty("Accept-Encoding", "identity")
            connection.setRequestProperty("User-Agent", "Mozilla/5.0")
            isVkProbeHttpResponse(connection.responseCode)
        } catch (e: Exception) {
            failed(e)
            null
        } finally {
            connection.disconnect()
        }
    }

    /**
     * A wanted run waits for a network VK answers on as long as it takes, as a running tunnel does when its network goes
     * (suspendForNoNetwork): «Ожидание сети», ended only by a stop, a Wi-Fi pause or a deploy, which cancel the
     * start job. There was a 60 s limit here: after it 2.5.3 left the service in the foreground saying «Запуск...», and
     * ending the run instead dropped the user's intent on a Wi-Fi auto-pause resume in a lift or the metro.
     * The wait follows the network callbacks; the networks are also looked at again every 15 s the phone is awake, for
     * one that comes back without a callback (data back on the same mobile network). Nothing is held awake for the wait
     * (P3 §1.9): with the screen off and no network there is nothing to do until the phone wakes.
     */
    private suspend fun awaitVkNetwork() {
        if (physicalNetworks.hasUsableNetwork()) return
        kickPhysicalCandidateProbes()
        try {
            coroutineScope {
                val waiting = launch {
                    // the first VK probe of a network that is there takes a moment: say «Нет сети» only after it
                    delay(AWAIT_NETWORK_SHOWN_AFTER_MS)
                    TunnelManager.awaitingNetwork.value = true
                    if (physicalNetworks.held == null) {
                        TunnelManager.updateLog(
                            "vk_network_wait",
                            "[СЕТЬ] Нет сети, через которую доступен VK · ожидание",
                            2,
                            false,
                            LogLevel.NET,
                        )
                    }
                    withContext(Dispatchers.Main) { if (!isStopping) updateNotification(createNotification(state = ConnectionState.WaitingForNetwork)) }
                    while (isActive) {
                        delay(AWAIT_NETWORK_RESCAN_MS)
                        // the networks looked at again in case a callback was missed
                        kickPhysicalCandidateProbes()
                    }
                }
                physicalNetworks.usable.first { it }
                waiting.cancel()
            }
        } finally {
            // after the scope has joined the waiting child: nothing sets the flag again after this
            TunnelManager.awaitingNetwork.value = false
        }
    }

    private fun kickPhysicalCandidateProbes() {
        currentPhysicalCandidates().forEach { network ->
            rememberPhysicalCandidate(network)
            startVkNetworkProbe(network)
        }
    }

    private fun currentPhysicalCandidates(): List<Network> {
        val candidates = synchronized(vkProbeLock) { physicalCandidates.toList() }
        if (candidates.isNotEmpty()) return candidates
        val active = runCatching { connectivityManager.activeNetwork }.getOrNull() ?: return emptyList()
        val usable = runCatching {
            connectivityManager.getNetworkCapabilities(active)
                ?.let(::hasPhysicalInternetCapability) == true
        }.getOrDefault(false)
        return if (usable) listOf(active) else emptyList()
    }

    private fun verifyVkAndRestart() {
        if (vkRecoveryJob?.isActive == true) return
        vkRecoveryJob = serviceScope.launch(Dispatchers.IO) {
            try {
                if (!TunnelManager.running.value || TunnelManager.activeWorkers.value != 0) {
                    return@launch
                }
                // the networks are listed before they are probed, and a probe takes its timeouts: one that was lost
                // meanwhile is neither the network that answered — the next one is asked — nor one to go on probing
                val candidates = currentPhysicalCandidates()
                val ready = candidates.firstOrNull { probeVkThrough(it) && !networkGone(it) }
                if (ready != null) {
                    rememberPhysicalCandidate(ready)
                    updatePhysicalNetwork(ready, true)
                    if (TunnelManager.activeWorkers.value == 0) {
                        TunnelManager.restartAfterVkRecovery(applicationContext)
                    }
                    return@launch
                }
                candidates.filterNot(::networkGone).forEach { network ->
                    rememberPhysicalCandidate(network)
                    startVkNetworkProbe(network)
                }
            }
            finally {
                if (vkRecoveryJob === coroutineContext[Job]) vkRecoveryJob = null
            }
        }
    }

    private fun verifyVkAndSuspend() {
        if (vkRecoveryJob?.isActive == true) return
        vkRecoveryJob = serviceScope.launch(Dispatchers.IO) {
            try {
                // as in verifyVkAndRestart: a network lost while it was probed is not one any more
                val candidates = currentPhysicalCandidates()
                val ready = candidates.firstOrNull { probeVkThrough(it) && !networkGone(it) }
                if (ready != null) {
                    rememberPhysicalCandidate(ready)
                    updatePhysicalNetwork(ready, true)
                    return@launch
                }
                candidates.filterNot(::networkGone).forEach { network ->
                    rememberPhysicalCandidate(network)
                    startVkNetworkProbe(network)
                }
            } finally {
                if (vkRecoveryJob === coroutineContext[Job]) vkRecoveryJob = null
            }
        }
    }

    private fun updatePhysicalNetwork(network: Network, usable: Boolean) {
        // VK answers through it — to its probe, or to another check of the network: said where its silence was said
        if (usable) synchronized(vkProbeLock) { vkProbeVoices[network] }?.answered(vkProbeNetwork(network))?.let(::logVkProbe)
        onNetworksChanged(physicalNetworks.update(network, usable))
    }

    private fun onNetworksChanged(transition: PhysicalNetworkTransition) {
        if (autoPausedForWifi) return
        when (transition) {
            PhysicalNetworkTransition.AVAILABLE -> {
                networkLossJob?.cancel()
                networkLossJob = null
                TunnelManager.onPhysicalNetworkAvailable(applicationContext)
            }
            PhysicalNetworkTransition.UNAVAILABLE -> {
                networkSwapJob?.cancel()
                schedulePhysicalNetworkLossCheck()
            }
            PhysicalNetworkTransition.CHANGED -> TunnelManager.onNetworksMoved()
            PhysicalNetworkTransition.NONE -> Unit
        }
    }

    private fun schedulePhysicalNetworkLossCheck() {
        if (networkLossJob?.isActive == true) return
        networkLossJob = serviceScope.launch {
            delay(NETWORK_LOSS_GRACE_MS)
            if (physicalNetworks.hasUsableNetwork() || autoPausedForWifi) return@launch

            currentPhysicalCandidates().forEach { network ->
                rememberPhysicalCandidate(network)
                startVkNetworkProbe(network)
            }
            if (!physicalNetworks.hasUsableNetwork()) {
                TunnelManager.suspendForNoNetwork(noNetworkReason())
            }
        }.also { job ->
            job.invokeOnCompletion {
                if (networkLossJob === job) networkLossJob = null
            }
        }
    }

    private fun registerAirplaneModeReceiver() {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (intent.action != Intent.ACTION_AIRPLANE_MODE_CHANGED) return
                if (isAirplaneModeOn() && !physicalNetworks.hasUsableNetwork()) {
                    TunnelManager.suspendForNoNetwork(noNetworkReason(airplaneModeOn = true))
                }
            }
        }
        val registered = runCatching {
            ContextCompat.registerReceiver(
                this,
                receiver,
                IntentFilter(Intent.ACTION_AIRPLANE_MODE_CHANGED),
                ContextCompat.RECEIVER_EXPORTED,
            )
        }.isSuccess
        if (registered) airplaneModeReceiver = receiver
    }

    private fun hasPhysicalInternetCapability(capabilities: NetworkCapabilities): Boolean =
        isEligiblePhysicalNetwork(
            hasInternet = capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET),
            notVpn = capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN),
            wifi = capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI),
            cellular = capabilities.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR),
        )

    private fun isAirplaneModeOn(): Boolean =
        runCatching {
            Settings.Global.getInt(contentResolver, Settings.Global.AIRPLANE_MODE_ON, 0) != 0
        }.getOrDefault(false)

    private fun stopTunnel(finishVkCalls: Boolean = false) {
        startJob?.cancel()
        startJob = null
        startGeneration++
        if (isStopping) return
        isStopping = true
        followOwnNetwork(false)
        TunnelManager.stopping.value = true
        stopWifiAutoPauseWatch()
        autoPauseRequested = false
        TunnelManager.starting.value = false
        updateJob?.cancel()
        serviceScope.launch {
            // An in-flight pause can be suspended in DataStore/manager cleanup.
            // Finish manual shutdown after it; the final persisted intent is off.
            autoPauseMutex.withLock {
                autoPausedForWifi = false
                TunnelManager.leaveWifiAutoPause()
                // P3 B4b-2: a stop ends a server's pause too (its run's switch goes off), and every «Возобновить»
                TunnelManager.workPause.value = null
                synchronized(wifiNetworkLock) {
                    wifiResumedOn.clear()
                    wifiDeclinedNames.clear()
                }
                // B5f2: no run, nothing decided about the Wi-Fi, nothing offered
                TunnelManager.wifiStatus.value = null
                syncOfferNotice(null)
                runCatching {
                    val store = SettingsStore(applicationContext)
                    store.saveTunnelWasRunning(false)
                    store.clearRunProfile()
                }
                releaseTunnelResources(finishVkCalls)
                stopForeground(STOP_FOREGROUND_REMOVE)
                foregroundStarted = false
                stopSelf()
            }
        }
    }

    private fun releaseTunnelResources(finishVkCalls: Boolean = false) {
        if (resourcesReleased) return
        resourcesReleased = true
        stopWifiAutoPauseWatch()
        CaptchaWebViewManager.onTunnelStop()
        TunnelManager.stop(finishVkCalls, notifyController = false)
        locks.release()
    }

    private fun observeAutoPauseOnWifi() {
        autoPauseSettingsJob?.cancel()
        autoPauseSettingsJob = serviceScope.launch {
            SettingsStore(applicationContext).wifiRules.collect { rules ->
                applyWifiRules(rules)
                reconcileWifiAutoPause()
            }
        }
    }

    /**
     * B5f2: the switch, the rule and the networks. Names are read only in a list rule: «В любой» and off drop them and the
     * callback's location info (F2, F3); the location type goes once nothing needs it, and comes with a start, the user's
     * own change of the rule in the app, or the app's poke — never from a re-check (F4).
     */
    private fun applyWifiRules(rules: WifiRules) {
        val namesBefore = wifiRules.needsNames
        wifiRules = rules
        autoPauseOnWifiEnabled = rules.enabled
        if (!rules.needsNames) synchronized(wifiNetworkLock) { wifiNames.clear() }
        val flagged = synchronized(networkCallbackLock) { networkCallbackFlagged }
        if (Build.VERSION.SDK_INT >= 31 && rules.needsNames != flagged) registerPhysicalNetworkCallback(rules.needsNames)
        // review F1: the phone may sit on its Wi-Fi already, and no callback brings the name before that network's next
        // change (API 26–30) or the flagged callback's first delivery (31+): it is read once now
        if (rules.needsNames && currentWifiName() == null) seedWifiName()
        // review F2: a list rule that comes on while the app is in front takes the type now; the type is dropped once
        // nothing needs it
        when (
            foregroundTypeChange(
                typeActive = locationTypeActive,
                typeWanted = wantLocationType(),
                listRuleCameOn = rules.needsNames && !namesBefore,
                appInFront = MainActivity.isForeground,
            )
        ) {
            TypeChange.DROP -> serviceScope.launch(Dispatchers.Main) { reissueForeground() }
            // through the app's own start, as the poke: Android 11 lets a service started in the background use location
            // only after a start from the visible app, a second startForeground alone is not enough (review N1)
            TypeChange.TAKE -> runCatching {
                startService(Intent(this, TunnelService::class.java).setAction(ACTION_WIFI_IN_FRONT))
            }
            TypeChange.NONE -> Unit
        }
    }

    /** The name of the Wi-Fi the phone is on, from Android's Wi-Fi service, for the one Wi-Fi network (a list rule only). */
    private fun seedWifiName() {
        // asked only for a Wi-Fi network whose name is not known: off Wi-Fi nothing is read, nor a location access noted
        // (review N3)
        val network = synchronized(wifiNetworkLock) {
            physicalWifiNetworks.singleOrNull()?.takeIf { !wifiNames.known(it) }
        } ?: return
        val name = connectedWifiName(applicationContext) ?: return
        synchronized(wifiNetworkLock) { if (network in physicalWifiNetworks) wifiNames.seen(network, name) }
    }

    // the permission is checked only in a list rule: «В любой» pays nothing for it
    private fun wantLocationType(): Boolean = wifiRules.needsNames && wantsLocationType(wifiRules, hasFineLocation(this))

    /** F4: a start with the types the rule wants now (the location type added or dropped), keeping its notification. */
    private fun reissueForeground() {
        // Android 8 and 9 have no types (nor a while-in-use rule): nothing to change
        if (Build.VERSION.SDK_INT < 29 || !foregroundStarted || isStopping || !autoPauseRequested) return
        // decided here, on Main with every foreground start: a start meanwhile may have done it already
        if (locationTypeActive == wantLocationType()) return
        val notification = if (autoPausedForWifi) pausedNotification() else statusNotification()
        runCatching { startPersistentForeground(notification) }
            .onFailure { Log.w("TunnelService", "Unable to change the foreground types", it) }
    }

    /**
     * B5f2: the app started this service from the front while a run uses a list rule (MainActivity.onResume, or location
     * turned on while it is in front). That start makes a service started in the background (the tile, the widget, a sticky
     * restart) eligible for location; Android 14+ refused it the type then, so it is taken now, once per poke. Android
     * gives the network's name now (after a grant, with location turned on).
     */
    private fun refreshWifiInFront() {
        if (isStopping || !autoPauseRequested || !wifiRules.needsNames) return
        reissueForeground()
        serviceScope.launch {
            seedWifiName()
            reconcileWifiAutoPause()
        }
    }

    /**
     * M-57: the one pusher of local rules while the tunnel runs — any change to the active profile's domain or IP rules
     * (an edit, an import, a profile switch) sends the whole config, so a whitelist stays a whitelist and the IP rules
     * survive a domain edit. A server rule in force wins (pushLocalRouting is a no-op then).
     */
    private fun observeDomainRoutingSettings() {
        domainRoutingSettingsJob?.cancel()
        domainRoutingSettingsJob = serviceScope.launch {
            SettingsStore(applicationContext, ProfileScope.Run).routingSnapshot.drop(1).collect {
                if (TunnelManager.running.value && !TunnelManager.stopping.value) TunnelManager.pushLocalRouting(applicationContext)
            }
        }
    }

    private fun requestWifiAutoPauseReconciliation() {
        serviceScope.launch {
            reconcileWifiAutoPause()
        }
    }

    private suspend fun reconcileWifiAutoPause(): Boolean = runWifiAutoPauseTransition(serviceScope) {
        autoPauseMutex.withLock {
            if (isStopping) return@withLock autoPausedForWifi
            val onWifi = wifiConnectedForAutoPause()
            val name = if (onWifi && wifiRules.needsNames) currentWifiName() else null
            val decision = wifiDecision(wifiRules, onWifi, name)
            // B5f2: the rule's decision — any Wi-Fi in «В любой»; a list rule by the network's check, and never on a
            // network whose name Android does not give (M-54) — unless «Возобновить» was tapped on this network (B4b-2).
            // P3 B4b-2: a server's work holds the pause too, so neither cause's end resumes what the other still holds
            val wifi = wifiPauseAction(wifiRules, onWifi, name, desiredRunning = true, paused = false, sharing = ShareManager.holdsVpn) ==
                WifiAutoPauseAction.PAUSE && !resumedHere()
            val work = TunnelManager.workPause.value
            when (pauseAction(wifi, work != null, desiredRunning = autoPauseRequested, paused = autoPausedForWifi)) {
                WifiAutoPauseAction.PAUSE -> {
                    pausedOnWifi = name
                    enterWifiAutoPause()
                }
                // on Main, beside a stop: the restore it starts must not undo a stop made meanwhile (B5f1's backlog B2)
                WifiAutoPauseAction.RESUME -> withContext(Dispatchers.Main) { resumeFromWifiAutoPause() }
                // paused, and paused still: for what may have changed (the work ended, the Wi-Fi holds; or the other way)
                // a name read later, or another listed network: the notice names the one the phone is on
                WifiAutoPauseAction.NONE -> if (autoPausedForWifi) {
                    val (named, renamed) = pausedNetworkAfter(pausedOnWifi, name)
                    pausedOnWifi = named
                    if (!showPauseCause(work) && renamed) updateNotification(pausedNotification())
                }
            }
            publishWifiStatus(decision, onWifi, name)
            autoPausedForWifi
        }
    }

    /** B5f2 (F6): what the rule decided, for the screens and the notification; the offer's notice follows it. */
    private fun publishWifiStatus(decision: WifiDecision, onWifi: Boolean, name: String?) {
        if (!autoPauseRequested || isStopping) {
            nameUnknown.update(unknown = false, nowMs = 0L)
            TunnelManager.wifiStatus.value = null
            syncOfferNotice(null)
            return
        }
        // still on a Wi-Fi while Android prefers mobile data for a moment: the decline stands (the verify's V2)
        val offer = wifiOffer(wifiRules, onWifi, name, declinedHere(onWifi || hasPhysicalWifiNetwork(), name))
        // «имя сети неизвестно» only once it lasts, on a Wi-Fi the callback reports (the operator's reports on 2.6.0)
        val (lasting, askAgain) = nameUnknown.update(
            unknown = decision == WifiDecision.NAME_UNKNOWN && hasPhysicalWifiNetwork(),
            nowMs = SystemClock.elapsedRealtime(),
        )
        if (askAgain) {
            serviceScope.launch {
                delay(NameUnknownSettle.SETTLE_MS)
                reconcileWifiAutoPause()
            }
        }
        TunnelManager.wifiStatus.value = wifiStatusOf(wifiRules, decision, name, offer, lasting)
        syncOfferNotice(offer)
    }

    /**
     * «Новая сеть Wi-Fi: «<сеть>»» as a quiet notice (P3 B6a-2): posted while the app is not in front, once per network a
     * run meets; it stays until the question ends (answered here or on «Главная», declined, or the network left), so the app
     * opened on another tab does not lose it (review). Under autoPauseMutex.
     */
    private fun syncOfferNotice(offer: String?) {
        if (postedOffer != null && offer != postedOffer) {
            WifiOfferNotice.cancel(applicationContext)
            postedOffer = null
        }
        if (offer == null || postedOffer != null || MainActivity.isForeground || !offeredNames.add(offer)) return
        if (WifiOfferNotice.post(applicationContext, offer)) postedOffer = offer
    }

    /** B5f2: the rule says pause here, and «Возобновить» was not tapped on this network (P3 B4b-2). */
    private fun shouldPauseOnWifi(): Boolean {
        val onWifi = wifiConnectedForAutoPause()
        val name = if (onWifi && wifiRules.needsNames) currentWifiName() else null
        return wifiPauseAction(wifiRules, onWifi, name, desiredRunning = true, paused = false, sharing = ShareManager.holdsVpn) ==
            WifiAutoPauseAction.PAUSE && !resumedHere()
    }

    /** A pause is wanted now: the Wi-Fi's ([shouldPauseOnWifi]), or a server's work (P3 B4b-2) — startTunnel's and enterWifiAutoPause's guard. */
    private fun pauseWanted(): Boolean = TunnelManager.workPause.value != null || shouldPauseOnWifi()

    /**
     * The pause stays, and says what it is for now: a server's [work], or with null the Wi-Fi. Under autoPauseMutex.
     * Whether the notice was posted again.
     */
    private fun showPauseCause(work: WorkPause?): Boolean {
        if (TunnelManager.pausedForWork.value == work) return false
        TunnelManager.pausedForWork.value = work
        updateNotification(pausedNotification())
        return true
    }

    private fun currentWifiName(): String? = synchronized(wifiNetworkLock) { wifiNames.current(physicalWifiNetworks) }

    private suspend fun enterWifiAutoPause() {
        if (!autoPauseRequested || !pauseWanted()) return
        // what the pause is for: a server's work where one asks, else the Wi-Fi
        val work = TunnelManager.workPause.value
        autoPausedForWifi = true
        updateJob?.cancel()
        updateJob = null
        networkSwapJob?.cancel()
        networkSwapJob = null
        vkRecoveryJob?.cancel()
        vkRecoveryJob = null
        startJob?.cancel()
        startJob = null
        startGeneration++
        synchronized(vkProbeLock) {
            vkProbeJobs.values.forEach(Job::cancel)
            vkProbeJobs.clear()
        }
        CaptchaWebViewManager.onTunnelStop()
        val completed = completeWifiAutoPause(
            isRequested = { autoPauseRequested && !isStopping },
            saveRunningIntent = { SettingsStore(applicationContext).saveTunnelWasRunning(true) },
            pauseDataPlane = { TunnelManager.pauseTunnel(work) },
        )
        if (!completed) return
        reconcileLocks()
        updateNotification(pausedNotification())
        startWifiAutoPauseWatch()
    }

    private fun resumeFromWifiAutoPause() {
        if (!autoPausedForWifi || !autoPauseRequested || isStopping) return
        autoPausedForWifi = false
        stopWifiAutoPauseWatch()
        TunnelManager.leaveWifiAutoPause()
        TunnelManager.updateLog(
            "wifi_auto_resume",
            "[NET] Пауза завершена · восстановление подключения",
            2,
            false,
            LogLevel.NET,
        )
        // the pause's stop left the run off and the restore has not begun it again: say the start it begins, never the
        // «Отключено» the inputs read at this moment (the review's F3 of B6b-3)
        updateNotification(createNotification(state = ConnectionState.Preparing))
        if (!restoreTunnel()) stopTunnel()
    }

    private fun startWifiAutoPauseWatch() {
        if (autoPauseWifiWatchJob?.isActive == true) return
        val job = serviceScope.launch(start = CoroutineStart.LAZY) {
            try {
                while (autoPausedForWifi && autoPauseRequested && isActive) {
                    delay(AUTO_PAUSE_WIFI_RECONCILE_MS)
                    reconcileWifiAutoPause()
                }
            } finally {
                if (autoPauseWifiWatchJob === coroutineContext[Job]) {
                    autoPauseWifiWatchJob = null
                }
            }
        }
        autoPauseWifiWatchJob = job
        job.start()
    }

    private fun stopWifiAutoPauseWatch() {
        autoPauseWifiWatchJob?.cancel()
        autoPauseWifiWatchJob = null
    }

    private fun updatePhysicalWifiNetwork(network: Network, capabilities: NetworkCapabilities) {
        val physicalWifi = hasPhysicalWifiCapability(capabilities)
        // B5f2: in a list rule the network's name; the last readable one stays, so a redacted update never flaps it
        val name = if (physicalWifi && wifiRules.needsNames) readableWifiName(network, capabilities) else null
        synchronized(wifiNetworkLock) {
            if (physicalWifi) {
                physicalWifiNetworks.add(network)
                wifiNames.seen(network, name)
            } else {
                physicalWifiNetworks.remove(network)
                wifiNames.lost(network)
            }
        }
    }

    /**
     * API 31+: the callback's WifiInfo (location info only while a list rule is on). API 26–30 carry none there: Android's
     * Wi-Fi service, asked only while the network's name is unknown and precise location is granted.
     */
    private fun readableWifiName(network: Network, capabilities: NetworkCapabilities): String? {
        if (Build.VERSION.SDK_INT >= 31) return normalizeWifiSsid((capabilities.transportInfo as? WifiInfo)?.ssid)
        if (synchronized(wifiNetworkLock) { wifiNames.known(network) }) return null
        return connectedWifiName(applicationContext)
    }

    private fun forgetPhysicalWifiNetwork(network: Network) {
        synchronized(wifiNetworkLock) {
            physicalWifiNetworks.remove(network)
            wifiNames.lost(network)
        }
    }

    private fun wifiConnectedForAutoPause(): Boolean {
        return effectiveWifiAutoPauseConnection(
            callbackWifiConnected = hasPhysicalWifiNetwork(),
            defaultPhysicalWifiConnected = defaultPhysicalWifiNetwork(),
        )
    }

    private fun defaultPhysicalWifiNetwork(): Boolean? {
        // During a handover/closing TUN, Android can briefly have no default.
        // That is unknown, not proof that a still-present Wi-Fi disappeared.
        val active = runCatching { connectivityManager.activeNetwork }.getOrNull() ?: return null
        val capabilities = runCatching { connectivityManager.getNetworkCapabilities(active) }.getOrNull()
            ?: return null
        if (capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) return null
        return hasPhysicalWifiCapability(capabilities)
    }

    private fun hasPhysicalWifiNetwork(): Boolean {
        synchronized(wifiNetworkLock) {
            return physicalWifiNetworks.isNotEmpty()
        }
    }

    private fun hasPhysicalWifiCapability(capabilities: NetworkCapabilities): Boolean =
        capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
            capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN) &&
            capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)

    /**
     * P3 §1.9: the locks follow what the tunnel is doing. Asked on every change of the connection state and of a deploy,
     * on the screen going on or off, and every 2 s the tunnel loop runs (a repair's time limit).
     * M-50: the lock operations are serialized (the Wi-Fi pause and the stop run off Main), and a stopping service
     * holds nothing, so a late call after the stop's release cannot leave a lock held.
     */
    @Synchronized
    private fun reconcileLocks() {
        if (isStopping) {
            locks.release()
            return
        }
        val state = TunnelManager.currentConnectionState()
        val deploying = (application as CsqttApplication).owners.deploy.busy.value
        val heldBefore = locks.holdsCpu
        locks.hold(
            lockPolicy.decide(
                nowMs = SystemClock.elapsedRealtime(),
                run = !autoPausedForWifi && (TunnelManager.running.value || TunnelManager.starting.value),
                screenOn = screenOn,
                work = state.isWork,
                deploying = deploying,
            ),
        )
        // the night's record: when the phone was kept awake for the tunnel behind a dark screen, and what for
        val held = locks.holdsCpu
        if (held != heldBefore && TunnelManager.running.value && !screenOn) {
            TunnelManager.updateLog("sleep_lock", sleepLockLine(held, deploying), 26, false, LogLevel.NET)
        }
    }

    /** P3 §1.9: the state and a deploy move the locks at once; the screen wakes the core's streams too. */
    private fun watchLocks() {
        screenOn = screenInteractive()
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                screenOn = intent.action == Intent.ACTION_SCREEN_ON
                // on: streams the relay dropped in the phone's sleep are made again now, before the user's first tap, and
                // the call-like rest traffic goes; off: it stops (card p3-rtcp-idle-like-call)
                TunnelManager.screen(screenOn)
                reconcileLocks()
            }
        }
        runCatching {
            ContextCompat.registerReceiver(
                this,
                receiver,
                IntentFilter(Intent.ACTION_SCREEN_ON).apply { addAction(Intent.ACTION_SCREEN_OFF) },
                ContextCompat.RECEIVER_NOT_EXPORTED,
            )
        }.onSuccess {
            screenReceiver = receiver
            // the receiver is in: the screen as it is now is its first word (a receiver that failed says nothing, and
            // the core's rest traffic stays off)
            TunnelManager.screen(screenOn)
        }
        lockWatchJob = serviceScope.launch {
            combine(TunnelManager.connectionState, (application as CsqttApplication).owners.deploy.busy) { _, _ -> }.collect { reconcileLocks() }
        }
    }

    private fun startStatsUpdater() {
        updateJob?.cancel()
        updateJob = serviceScope.launch(Dispatchers.Main) {
            var wasEverUp = TunnelManager.running.value || TunnelManager.processStartedAtMs > 0L
            val startedAt = SystemClock.elapsedRealtime()
            var subscriptionsCheckedAt = startedAt
            delay(1000)
            while (isActive) {
                val running = TunnelManager.running.value
                // M-74: subscriptions refresh while connected too, at most hourly, on this existing tick (no new wake-up)
                if (running && SystemClock.elapsedRealtime() - subscriptionsCheckedAt >= SUBSCRIPTION_CHECK_WHILE_CONNECTED_MS) {
                    subscriptionsCheckedAt = SystemClock.elapsedRealtime()
                    serviceScope.launch {
                        runCatching { SubscriptionSync.refreshDue(SettingsStore(applicationContext), whileConnected = true) }
                    }
                }
                wasEverUp = wasEverUp || running || TunnelManager.processStartedAtMs > 0L
                reconcileLocks()
                if (
                    TunnelServicePolicy.shouldStop(
                        wasEverRunning = wasEverUp,
                        running = running,
                        elapsedMs = SystemClock.elapsedRealtime() - startedAt,
                        pausedForWifi = autoPausedForWifi,
                    )
                ) {
                    stopTunnel()
                    break
                }
                // The notification is built and posted only with the screen on: redrawing it with the screen off costs
                // a post every few seconds for nothing. The next tick after the screen comes on brings it up to date.
                postTunnelStatus()
                delay(2000)
            }
        }
    }

    /** The status notification from the connection state and STATS (M-43, M-89), throttled (M-48). */
    private fun postTunnelStatus() {
        // with the screen off nothing is built at all (review F5)
        if (!foregroundStarted || isStopping || !screenInteractive()) return
        // a pause has its own notice, with «Возобновить» (a restore of the notification while paused comes here)
        if (autoPausedForWifi) {
            updateNotification(pausedNotification())
            return
        }
        val state = TunnelManager.connectionState.value
        val parts = noticeParts(statusText(state), state)
        // the state's word and the sharing's button go out at once; the counts and the figures wait for the 5 s spacing; the notice is built
        // only when posted (M-48; the review's F4), its every word and the run's start in the comparison
        if (!notificationThrottle.shouldPost(
                state = parts.atOnce(state),
                text = parts.said,
                nowMs = SystemClock.elapsedRealtime(),
                screenOn = true,
                visible = ::isNotificationVisible,
            )
        ) {
            return
        }
        getSystemService(NotificationManager::class.java).notify(TUNNEL_NOTIFICATION_ID, parts.build(this))
    }

    /** The traffic; in a list rule on a Wi-Fi whose name Android does not give, why the pause does not act (B5f2, M-54). */
    private fun statusText(state: ConnectionState): String = when {
        state.powerIsOn && TunnelManager.wifiStatus.value?.nameUnknown == true -> WifiCopy.NAME_UNKNOWN
        showsTraffic(state) -> formatTraffic(TunnelManager.traffic.value)
        else -> ""
    }

    private fun statusNotification(): Notification {
        val state = TunnelManager.connectionState.value
        return createNotification(statusText(state), state)
    }

    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            TUNNEL_NOTIFICATION_CHANNEL_ID,
            getString(R.string.channel_tunnel),
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "Уведомление о работе туннеля"
            setShowBadge(false)

            lockscreenVisibility = Notification.VISIBILITY_PUBLIC
            setSound(null, null)
            enableVibration(false)
        }
        getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
    }

    /** A pause's notice (P3 B4b-2): the Wi-Fi's or a server's work, with «Возобновить» beside «Отключить». */
    private fun pausedNotification(): Notification =
        createNotification(state = if (TunnelManager.pausedForWork.value == null) ConnectionState.PausedOnWifi else ConnectionState.PausedForWork)

    /**
     * The tunnel's notice for [state] — by default the state as of now, derived at once from the run's inputs: a
     * transition posts right after it changes them, before the combined flow has moved (the plan's review, Round 2) —
     * with [line] under its word where the state has no line of its own (P3 B6b-3, F-Notifications).
     */
    private fun createNotification(line: String = "", state: ConnectionState = TunnelManager.currentConnectionState()): Notification =
        noticeParts(line, state).build(this)

    private fun noticeParts(line: String, state: ConnectionState): NoticeParts {
        val work = TunnelManager.pausedForWork.value
        val uptime = TunnelManager.uptime.value
        return NoticeParts(
            tunnelNoticeFor(
                state, line, TunnelManager.shownWorkers.value, TunnelManager.runningWorkers.value,
                work?.let { WorkPause.NOTICE_TITLE to it.notice },
                // the network the pause is on, read where a list rule decides: under «В любой» the app reads none
                wifi = pausedOnWifi,
                proxy = TunnelManager.proxyShown.value,
                waits = TunnelManager.waitSaid.value,
            ),
            profileName = TunnelManager.runName(),
            // the run's time, ticked by the system itself (no repost), while the connection carries traffic
            startedAtMs = uptime.startedAtMs.takeIf { it > 0 && showsTraffic(state) },
            share = ShareNews.line(this),
        )
    }

    /** [forRun]: a deploy's foreground never takes the location type (review F3). */
    private fun startPersistentForeground(notification: Notification, forRun: Boolean = true) {
        notification.flags = notification.flags or Notification.FLAG_ONGOING_EVENT or Notification.FLAG_NO_CLEAR or Notification.FLAG_FOREGROUND_SERVICE
        // B5f2 (F4): the location type only while a list rule wants it; Android 14+ refuses it to a start in the background,
        // and the app's poke takes it later (refreshWifiInFront)
        locationTypeActive = if (Build.VERSION.SDK_INT >= 29) {
            val withLocation = forRun && wantLocationType() && runCatching {
                startForeground(TUNNEL_NOTIFICATION_ID, notification, foregroundTypes(Build.VERSION.SDK_INT, wantLocation = true) ?: 0)
            }.isSuccess
            if (!withLocation) {
                startForeground(TUNNEL_NOTIFICATION_ID, notification, foregroundTypes(Build.VERSION.SDK_INT, wantLocation = false) ?: 0)
            }
            withLocation
        } else {
            startForeground(TUNNEL_NOTIFICATION_ID, notification)
            false
        }
        foregroundStarted = true
    }

    /** A one-off notice at a transition (start, pause, deploy); the status posts that follow are not held back by it. */
    private fun updateNotification(line: String) = updateNotification(createNotification(line))

    private fun updateNotification(notification: Notification) {
        notificationThrottle.invalidate()
        if (foregroundStarted) {
            getSystemService(NotificationManager::class.java).notify(TUNNEL_NOTIFICATION_ID, notification)
        } else {
            startPersistentForeground(notification)
        }
    }

    private fun screenInteractive(): Boolean =
        runCatching { (getSystemService(POWER_SERVICE) as PowerManager).isInteractive }.getOrDefault(true)

    private fun isNotificationVisible(): Boolean {
        return runCatching {
            getSystemService(NotificationManager::class.java)
                .activeNotifications
                .any { it.id == TUNNEL_NOTIFICATION_ID }
        }.getOrDefault(false)
    }

    override fun onDestroy() {
        isStopping = true
        startJob?.cancel()
        startJob = null
        startGeneration++
        autoPauseSettingsJob?.cancel()
        autoPauseSettingsJob = null
        domainRoutingSettingsJob?.cancel()
        domainRoutingSettingsJob = null
        lockWatchJob?.cancel()
        lockWatchJob = null
        screenReceiver?.let { receiver ->
            runCatching { unregisterReceiver(receiver) }
            // no receiver hears the screen any more: a core still running is told «off», the side that keeps no phone
            // awake (card p3-rtcp-idle-like-call)
            TunnelManager.screen(false)
        }
        screenReceiver = null
        stopWifiAutoPauseWatch()
        // P3 B4b-2: what a run asked of this run ends with it (a kill reaches only here)
        TunnelManager.workPause.value = null
        updateJob?.cancel()
        networkSwapJob?.cancel()
        networkSwapJob = null
        networkLossJob?.cancel()
        networkLossJob = null
        vkRecoveryJob?.cancel()
        vkRecoveryJob = null
        synchronized(vkProbeLock) {
            vkProbeJobs.values.forEach(Job::cancel)
            vkProbeJobs.clear()
            vkProbeVoices.clear()
            physicalCandidates.clear()
        }
        releaseTunnelResources(finishVkCalls = true)
        if (foregroundStarted) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            foregroundStarted = false
        }
        serviceJob.cancel()
        synchronized(networkCallbackLock) {
            networkCallback?.let { callback ->
                runCatching { connectivityManager.unregisterNetworkCallback(callback) }
            }
            networkCallback = null
        }
        followOwnNetwork(false)
        if (instance === this) instance = null
        // B5f2: the run's Wi-Fi decision and offer end with it (stopTunnel clears them too; a kill reaches only here)
        TunnelManager.wifiStatus.value = null
        if (postedOffer != null) WifiOfferNotice.cancel(applicationContext)
        airplaneModeReceiver?.let { receiver ->
            runCatching { unregisterReceiver(receiver) }
        }
        airplaneModeReceiver = null
        physicalNetworks.clear()
        synchronized(wifiNetworkLock) {
            physicalWifiNetworks.clear()
            wifiNames.clear()
            wifiResumedOn.clear()
            wifiDeclinedNames.clear()
        }
        TunnelManager.activeScope = TunnelManager.scope
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        private const val ACTION_WIFI_IN_FRONT = "com.csqtt.client.WIFI_IN_FRONT"

        /** P3 B4b-2: what a run of «Сервер» asks of the pause (TunnelManager.workPause) changed. */
        internal const val ACTION_PAUSE_CHANGED = "com.csqtt.client.PAUSE_CHANGED"

        /** «Возобновить» of a pause: the C of «Главная», the notification's button. */
        internal const val ACTION_RESUME = "com.csqtt.client.RESUME"

        /** The phone restarted with the tunnel on ([AfterRestart]). */
        internal const val ACTION_AFTER_RESTART = "com.csqtt.client.AFTER_RESTART"
        /** What ended the run ([AfterRestart.connect]). */
        internal const val EXTRA_AFTER = "after"

        /** «Остановить раздачу» of the notification (card p3-share-screens). */
        internal const val ACTION_SHARE_OFF = "com.csqtt.client.SHARE_OFF"

        /** Tells the running service to look at its pause again; with no service nothing is sent — none is started for it. */
        internal fun poke(context: Context, action: String) {
            if (instance == null) return
            runCatching { context.startService(Intent(context, TunnelService::class.java).setAction(action)) }
        }

        @Volatile
        private var instance: TunnelService? = null

        /**
         * «Не сейчас» of «Новая сеть Wi-Fi: «[name]»» (P3 B6a-2), on «Главная» or in its notice: the running service marks that
         * network by its name and looks at the Wi-Fi again, which ends the question; with no run there is no question.
         */
        internal fun declineWifiOffer(name: String) {
            val service = instance ?: return
            service.declineHere(name)
            service.requestWifiAutoPauseReconciliation()
        }

        /**
         * B5f2: MainActivity is in front while a run uses a list rule. The app starts the service itself: only a start from
         * the app in front makes a service started in the background (the tile, the widget, a sticky restart) eligible for
         * location, and the service then re-reads the network's name (refreshWifiInFront). «В любой» and no run: nothing.
         */
        internal fun onAppInFront(context: Context) {
            if (instance == null || TunnelManager.wifiStatus.value?.namesNeeded != true) return
            runCatching { context.startService(Intent(context, TunnelService::class.java).setAction(ACTION_WIFI_IN_FRONT)) }
        }
    }
}

/**
 * The tunnel's one notification (TunnelService's), built out of the service so a test reads what it carries: [notice]'s
 * words, its tone's colour (P3 B6b-3; the pause's since §0 item 25), «Решить капчу» while a captcha waits, «Возобновить»
 * before «Отключить» while paused (the operator, 2026-12-03). [profileName], the board's «Хельсинки», is the header's sub text;
 * [startedAtWallMs], when given, is the run's start the system's chronometer counts from.
 */
internal fun tunnelNotification(
    context: Context,
    notice: TunnelNotice,
    profileName: String? = null,
    startedAtWallMs: Long? = null,
    /** «раздача: 2 устройства», with «Остановить раздачу»; null: nothing is shared. */
    share: String? = null,
): Notification {
    val openIntent = PendingIntent.getActivity(
        context, 0,
        Intent(context, MainActivity::class.java),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
    )

    val stopIntent = PendingIntent.getService(
        context, 1,
        Intent(context, TunnelService::class.java).apply { action = "STOP" },
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
    )

    val restoreIntent = PendingIntent.getService(
        context, 3,
        Intent(context, TunnelService::class.java).apply { action = "RESTORE_NOTIFICATION" },
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
    )

    // the connection's name in the header (card p3-notices-look: «CSQTT · Albania X · 05:25»), the state in bold under it,
    // its line a step smaller (noticeShape); B6b-3 kept the header clear because the template put a sub text in the title's
    // row of a closed notice and cut the title — our own body has no such row
    return NotificationCompat.Builder(context, TUNNEL_NOTIFICATION_CHANNEL_ID)
        .noticeShape(context, notice.title, notice.text, listOfNotNull(profileName?.takeIf { it.isNotBlank() }, share).joinToString(" · "))
        .setSmallIcon(R.drawable.ic_stat_c)
        .setColor(toneColor(context, notice.tone, notice.proxy))
        .setOngoing(true)
        .setLocalOnly(true)
        .setContentIntent(openIntent)
        .apply {
            // «Нужна капча» (B5h2): the captcha screen, which follows the ask the core is waiting on
            if (notice.captcha) {
                val solve = PendingIntent.getActivity(
                    context, 5, ManlCaptchaWebViewManager.promptIntent(context),
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
                )
                addAction(0, "Решить капчу", solve)
            }
            if (notice.paused) {
                val resume = PendingIntent.getService(
                    context, 6, Intent(context, TunnelService::class.java).setAction(TunnelService.ACTION_RESUME),
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
                )
                addAction(0, "Возобновить", resume)
            }
            notice.guide?.let { word ->
                val guide = PendingIntent.getActivity(
                    context, 8,
                    Intent(context, MainActivity::class.java).setAction(MainActivity.EXTRA_PROXY_GUIDE)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP).putExtra(MainActivity.EXTRA_PROXY_GUIDE, true),
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
                )
                addAction(0, word, guide)
            }
            if (startedAtWallMs != null) setWhen(startedAtWallMs).setShowWhen(true).setUsesChronometer(true)
            else setWhen(0L).setShowWhen(false).setUsesChronometer(false)
        }
        .addAction(R.drawable.ic_stop, "Отключить", stopIntent)
        .apply {
            if (share != null) addAction(
                0, context.getString(R.string.share_stop),
                PendingIntent.getService(
                    context, 7, Intent(context, TunnelService::class.java).setAction(TunnelService.ACTION_SHARE_OFF),
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
                ),
            )
        }
        .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
        .apply {
            // a title that names the Wi-Fi network: a lock screen that hides sensitive content shows the one without it
            val public = notice.publicTitle
            if (public == null) setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            else setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
                .setPublicVersion(tunnelNotification(context, notice.copy(title = public, publicTitle = null), profileName, startedAtWallMs, share))
        }
        .setCategory(NotificationCompat.CATEGORY_SERVICE)
        .setOnlyAlertOnce(true)
        .setSilent(true)
        .setPriority(NotificationCompat.PRIORITY_LOW)
        .setDeleteIntent(restoreIntent)
        .build()
        .also {
            it.flags = it.flags or Notification.FLAG_ONGOING_EVENT or Notification.FLAG_NO_CLEAR or Notification.FLAG_FOREGROUND_SERVICE
        }
}

/**
 * The pause's colour (§0 item 25): «Главная»'s own `warn` — the paused C and «Пауза» — of the palette the shade is drawn
 * in, the system's light or dark (an app set to dark over a light system still has a light shade).
 */
internal fun pauseColor(context: Context): Int = toneColor(context, Tone.NeedsYou)

/** What the tunnel's notice is made of; [said] is what tells two of them apart, [build] makes it (only when posted). */
internal data class NoticeParts(val notice: TunnelNotice, val profileName: String?, val startedAtMs: Long?, val share: String? = null) {
    val said: String get() = listOf(notice.title, notice.text, profileName.orEmpty(), startedAtMs?.toString().orEmpty(), share.orEmpty()).joinToString("\n")

    /** What of it waits for no spacing: the word of [state], and whether there is a sharing to stop. */
    fun atOnce(state: ConnectionState): String = "${state.label} ${share != null}"

    fun build(context: Context): Notification = tunnelNotification(
        context, notice, profileName,
        startedAtMs?.let { System.currentTimeMillis() - (SystemClock.elapsedRealtime() - it) },
        share,
    )
}

/**
 * An own call's restart after [hash] died (card p3-dion-account, plan CALL-PROVIDERS §20.4): a dead VK call keeps the run's
 * own room (the core makes the new call); the run's own room dead goes on on [room], the room made again — marked, so a
 * second death runs VK alone — or with none on VK alone. A run with no room carries none, as before the card.
 */
internal fun ownCallRestart(previous: TunnelParams, hash: String, room: String): TunnelParams {
    if (!coreOwnRoom(previous)) return previous.copy(vkHashes = "")
    if (!CallLinks.isDion(hash)) return previous
    val next = previous.copy(vkHashes = room)
    return if (coreOwnRoom(next)) next.copy(roomRemade = true) else next.copy(provider = Provider.VK)
}

/** A restart that enters as the account at once and holds no token (the review's F2): its token is minted for it. */
internal fun restartNeedsToken(restart: TunnelParams): Boolean = !coreStartsWithoutToken(restart) && restart.vkAccessToken.isBlank()

package com.csqtt.client

import android.Manifest
import android.annotation.SuppressLint
import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume

/** What the set-up still needs, in the order the user is led through it. */
internal enum class ShareStep { DeveloperOptions, LocalNetwork, Pairing }

/**
 * «Раздать VPN» on this phone (plan CSQTT-VPN-SHARING §9, card p3-share-helper): the helper, the network the hotspot goes
 * out through and the core's end of it, under the rules of [ShareEngine]. One state and a few commands for the screens.
 * Below Android 13 nothing of it runs. Whether sharing is on is not stored: it never comes back by itself.
 */
internal object ShareManager {
    val supported = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val helper = MutableStateFlow<HelperLink?>(null)
    private val network = MutableStateFlow<Network?>(null)
    private val hotspotOn = MutableStateFlow<Boolean?>(null)
    private val resolvers = MutableStateFlow<List<String>>(emptyList())
    private val starts = Mutex()

    @Volatile
    private var link: ShareLink? = null

    @Volatile
    private var pairedAt = Long.MIN_VALUE

    private val mutableTrial = MutableStateFlow<ShareTrial?>(null)
    private lateinit var app: Context
    private val store by lazy { SettingsStore(app) }
    private val engine by lazy { ShareEngine(Phone()) }

    val state: StateFlow<ShareState> get() = engine.state

    /** The set-up's check: null until one is asked for. */
    val trial: StateFlow<ShareTrial?> = mutableTrial

    /** A hotspot is on that csqtt did not start: its guests go past the VPN. */
    val outside: Flow<Boolean> by lazy { combine(hotspotOn, engine.state) { on, state -> on == true && state is ShareState.Off }.distinctUntilChanged() }

    /** Sharing is asked for: the Wi-Fi pause does not act meanwhile. */
    val holdsVpn: Boolean get() = supported && ::app.isInitialized && engine.isWanted

    // ---- the commands ----

    fun on() = engine.on()
    fun off() = engine.off()

    /** The set-up's last step: the network, the hotspot, its way out, and off again. Needs no VPN. */
    fun tryPhone() {
        val before = mutableTrial.value
        mutableTrial.value = ShareTrial()
        if (!engine.trial()) mutableTrial.value = before
    }

    /** The set-up begins anew: what an earlier check said is no answer to it. */
    fun forgetTrial() = mutableTrial.update { if (it?.over == true) null else it }

    /** What the set-up's screen looks at. */
    suspend fun facts() = ShareFacts(
        developer = global(Settings.Global.DEVELOPMENT_SETTINGS_ENABLED),
        wifi = onWifi(),
        wireless = global(WIRELESS) || helper.value?.alive?.value == true,
        paired = store.shareKey() != null,
        notifications = NotificationManagerCompat.from(app).areNotificationsEnabled(),
        nearby = nearbyGranted(),
    )

    /** USB debugging was switched on for the helper and is still on. */
    val usbDebugging: Boolean get() = global(Settings.Global.ADB_ENABLED)

    private fun nearbyGranted() = Build.VERSION.SDK_INT < LOCAL_NETWORK_SDK || granted(LOCAL_NETWORK)

    private fun global(name: String) = Settings.Global.getInt(app.contentResolver, name, 0) == 1

    @Suppress("DEPRECATION")
    @SuppressLint("MissingPermission")
    private fun onWifi(): Boolean {
        val connectivity = app.getSystemService(ConnectivityManager::class.java) ?: return false
        return connectivity.allNetworks.any { connectivity.getNetworkCapabilities(it)?.let { caps ->
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) && !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
        } == true }
    }

    /** What of the set-up is missing; null: all done, as far as the phone tells. */
    suspend fun missing(): ShareStep? = when {
        !global(Settings.Global.DEVELOPMENT_SETTINGS_ENABLED) -> ShareStep.DeveloperOptions
        !nearbyGranted() -> ShareStep.LocalNetwork
        store.shareKey() == null -> ShareStep.Pairing
        else -> null
    }

    /**
     * The feature's switch, on until the user turns it off: nothing here touches the phone before their first tap. Off ends
     * a sharing, gives back what the helper changed and ends the helper.
     */
    suspend fun enable(enabled: Boolean) {
        store.saveShareEnabled(enabled)
        ShareBoot.enable(app, enabled && store.shareKey() != null)
        if (enabled) return
        SharePairing.end(app)
        engine.off()
        engine.state.first { it is ShareState.Off || it is ShareState.Lost }
        // a start on its way ends first; a helper that comes later is sent away as it arrives
        starts.withLock { helper.value?.forget() }
    }

    /** The six digits for the window at [port]; the key a done pairing brings is kept, encrypted. */
    suspend fun pair(port: Int, code: String): AdbAnswer {
        val answer = ShareAdb.run(app, ShareAdb.pairJob(port, code))
        if (answer.result != AdbAnswer.Result.Done) return answer
        val key = answer.key ?: return AdbAnswer(AdbAnswer.Result.Failed, why = "нет ключа")
        store.saveShareKey(key)
        ShareBoot.enable(app, store.shareEnabled.first())
        pairedAt = SystemClock.elapsedRealtime()
        return AdbAnswer(AdbAnswer.Result.Done)
    }

    /** The helper lives, or is started; else what stands in the way. */
    suspend fun wakeHelper(): ShareEnd? = starts.withLock {
        when {
            !store.shareEnabled.first() -> ShareEnd.NotSetUp
            helper.value?.alive?.value == true -> null
            else -> startShareHelper(Start())
        }
    }

    /** After a restart of the phone ([ShareBoot]). */
    suspend fun wakeAfterBoot() {
        wakeHelper()?.let { notWoken(it.log) }
    }

    /** Written down at once: Android ends a process that has nothing else to do. */
    fun notWoken(why: String) {
        say("boot", "После перезапуска телефона помощник не запущен: $why")
        LogTail.requestSave()
    }

    // ---- the process, the helper, the tunnel ----

    /** Once a process, from [CsqttApplication]. */
    fun begin(context: Context) {
        if (!supported) return
        app = context.applicationContext
        scope.launch { engine.run() }
        // the Wi-Fi pause is looked at again as sharing begins and ends
        scope.launch {
            var held = false
            engine.wanted.collect { wanted ->
                if (wanted != held && (TunnelManager.running.value || TunnelManager.autoPausedForWifi.value)) {
                    TunnelService.poke(app, TunnelService.ACTION_PAUSE_CHANGED)
                }
                held = wanted
            }
        }
        scope.launch {
            // the hotspot's state is of use only where the helper once was: a phone never set up listens to nothing
            store.shareKeyKept.first { it }
            // Android keeps the last of these for a csqtt that starts later, unlike the hotspot's own on and off. Only the
            // system may send it, and does so from a process a closed receiver does not hear
            ContextCompat.registerReceiver(app, object : BroadcastReceiver() {
                override fun onReceive(context: Context, intent: Intent) {
                    val on = wifiIsShared(intent.getStringArrayListExtra("tetherArray").orEmpty())
                    hotspotOn.value = on
                    // here and not where it is shown: the screen may be away as it goes
                    if (!on) ShareNews.outsideSaid = false
                }
            }, IntentFilter("android.net.conn.TETHER_STATE_CHANGED"), ContextCompat.RECEIVER_EXPORTED)
        }
    }

    /** From [ShareProvider], on the helper's word; perhaps before [begin]. */
    fun helperArrived(context: Context, ipc: IShareHelper) {
        if (!::app.isInitialized) app = context.applicationContext
        scope.launch(Dispatchers.IO) { runCatching { take(ipc) } }
    }

    private suspend fun take(ipc: IShareHelper) {
        if (!store.shareEnabled.first()) return ipc.forget()
        // one from before an update of csqtt starts one from the new APK, and is kept only if none comes
        if (ipc.version() != BuildConfig.VERSION_CODE && runCatching { ipc.succeed() }.isSuccess) {
            val next = withTimeoutOrNull(ARRIVAL_MS) { helper.first { it?.alive?.value == true } }
            if (next != null) {
                runCatching { ipc.quit() }
                return
            }
            // switched off while it was waited for
            if (!store.shareEnabled.first()) return ipc.forget()
        }
        val old = helper.value?.takeIf { it.alive.value }
        if (old != null && engine.state.value !is ShareState.Off) {
            ipc.quit()
            return
        }
        val taken = HelperLink(ipc)
        taken.attach()
        helper.value = taken
        old?.quit()
    }

    /** The core is started: the shared network goes to it before the VPN's own; null when nothing is shared. */
    fun coreStarted(): Job? = link?.let { link -> scope.launch { link.give(resolvers.value, RESTART_MS) } }

    /** The resolvers the tunnel uses now: the guests' names go to them. */
    fun resolvers(list: List<String>) {
        if (!supported || resolvers.value == list) return
        resolvers.value = list
        coreStarted()
    }

    /** Of the interfaces the phone shares its internet on, one is a Wi-Fi hotspot's: their names differ by phone, a cable's and Bluetooth's do not. */
    internal fun wifiIsShared(interfaces: List<String>): Boolean =
        interfaces.any { name -> OTHER_SHARES.none { name.startsWith(it) } }

    private fun granted(permission: String) = ContextCompat.checkSelfPermission(app, permission) == PackageManager.PERMISSION_GRANTED

    private fun say(key: String, text: String, error: Boolean = false) =
        TunnelManager.updateLog("share_$key", "[РАЗДАЧА] $text", 40, error, if (error) LogLevel.ERR else LogLevel.NET)

    private class HelperLink(private val ipc: IShareHelper) : IShareEvents.Stub(), ShareHands {
        override val alive = MutableStateFlow(true)
        override val hotspot = MutableStateFlow(HotspotView())
        private val answers = Channel<Int>(Channel.CONFLATED)

        fun attach() {
            ipc.asBinder().linkToDeath({
                alive.value = false
                helper.compareAndSet(this, null)
            }, 0)
            ipc.attach(this)
        }

        override fun hotspot(on: Boolean, devices: Int, way: Network?) {
            hotspot.value = HotspotView(
                on, devices,
                when (way) {
                    null -> ShareWay.None
                    network.value -> ShareWay.Ours
                    else -> ShareWay.Other
                },
            )
        }

        override fun started(code: Int) {
            answers.trySend(code)
        }

        private suspend fun <T> ask(call: (IShareHelper) -> T): T? = withContext(Dispatchers.IO) { runCatching { call(ipc) }.getOrNull() }

        override suspend fun start(band24: Boolean): Int {
            answers.tryReceive()
            ask { it.start(band24) } ?: return -1
            val code = withTimeoutOrNull(START_MS) { answers.receive() } ?: -1
            if (code != 0) say("refused", "Телефон не включил точку доступа${if (band24) " на 2,4 ГГц" else ""} (код $code)")
            return code
        }

        override suspend fun stop() { ask { it.stop() } }
        override suspend fun idle(): Boolean? = when (ask { it.accessPoint() }) {
            AP_DISABLED, AP_FAILED -> true
            // changing, on, or the helper is gone and its hotspot may be coming on
            AP_DISABLING, AP_ENABLING, AP_ENABLED, null -> false
            else -> null
        }
        override suspend fun name(): Pair<String, String>? = ask { it.name() }?.let { it[0] to it[1] }
        suspend fun share() = ask { it.share(CsqttConstants.Vpn.MTU_NO_SPLIT) }
        suspend fun unshare() { ask { it.unshare() } }
        suspend fun settle(): Int? = ask { it.settle() }
        suspend fun wirelessOff() { ask { it.wirelessOff() } }
        suspend fun forget() { ask { it.forget() } }
        suspend fun quit() { ask { it.quit() } }
    }

    // ---- the phone, as the rules see it ----

    private class Phone : ShareWorld {
        private val connectivity = app.getSystemService(ConnectivityManager::class.java)
        private var asked: ConnectivityManager.NetworkCallback? = null

        override val vpn = combine(TunnelManager.running, TunnelManager.stopping, TunnelManager.autoPausedForWifi) { running, stopping, paused ->
            running && !stopping && !paused
        }.stateIn(scope, SharingStarted.Eagerly, false)
        override val helper: StateFlow<ShareHands?> get() = ShareManager.helper
        override val network = ShareManager.network.map { it != null }.stateIn(scope, SharingStarted.Eagerly, false)
        override val hotspotOn: StateFlow<Boolean?> get() = ShareManager.hotspotOn
        override val stopWhenIdle: Flow<Boolean> get() = store.shareStopWhenIdle

        override suspend fun bringHelper(): ShareEnd? = wakeHelper()

        /**
         * csqtt asks for the network itself, beside the helper: Android takes one nobody asks for down, and a helper that
         * died would take the network from under its guests while the hotspot stays on ([ShareHelper], share).
         */
        @SuppressLint("WrongConstant", "MissingPermission")
        override suspend fun openNetwork(): Boolean {
            val hands = ShareManager.helper.value ?: return false
            val request = NetworkRequest.Builder().clearCapabilities()
                .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_RESTRICTED)
                .addTransportType(TRANSPORT_TEST)
                .build()
            val callback = object : ConnectivityManager.NetworkCallback() {
                override fun onLinkPropertiesChanged(network: Network, properties: LinkProperties) {
                    if (properties.linkAddresses.any { it.address.hostAddress == ShareHelper.ADDRESS }) ShareManager.network.value = network
                }

                override fun onLost(network: Network) {
                    ShareManager.network.compareAndSet(network, null)
                }
            }
            if (runCatching { connectivity.requestNetwork(request, callback) }.isFailure) return false
            asked = callback
            link = ShareLink(hands.share() ?: return false)
            return withTimeoutOrNull(NETWORK_MS) { network.first { it } } != null
        }

        override suspend fun giveCore(): Boolean = link?.give(resolvers.value, CORE_MS) == true

        override suspend fun closeNetwork() {
            val callback = asked ?: return
            asked = null
            ShareManager.helper.value?.unshare()
            runCatching { connectivity.unregisterNetworkCallback(callback) }
            link?.close()
            link = null
            ShareManager.network.value = null
        }

        override suspend fun keepMayBeOn(may: Boolean) {
            // a full disk: the sharing goes on without the mark
            runCatching { store.saveShareHotspotOn(may) }
        }

        override suspend fun leftOn(): Boolean {
            if (!store.shareHotspotOn()) return false
            // a helper that outlived csqtt is switching it off
            withTimeoutOrNull(LEFT_MS) { hotspotOn.first { it == false } }
            if (hotspotOn.value == true) return true
            keepMayBeOn(false)
            return false
        }

        /**
         * An alarm, as a coroutine's delay stands still while the phone sleeps. Exact where the user has let csqtt work past
         * battery saving; else Android may give it later, by three quarters of [ms].
         */
        @SuppressLint("ScheduleExactAlarm", "NewApi")
        override suspend fun sleepThrough(ms: Long) = suspendCancellableCoroutine { waiting ->
            val alarms = app.getSystemService(AlarmManager::class.java)
            val wake = PendingIntent.getBroadcast(
                app, 0, Intent(ACTION_IDLE).setPackage(app.packageName), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
            val receiver = object : BroadcastReceiver() {
                override fun onReceive(context: Context, intent: Intent) {
                    // the phone stays awake for what follows: the hotspot's end takes a few seconds
                    app.getSystemService(PowerManager::class.java)?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "csqtt:share")?.acquire(AWAKE_MS)
                    runCatching { app.unregisterReceiver(this) }
                    if (waiting.isActive) waiting.resume(Unit)
                }
            }
            ContextCompat.registerReceiver(app, receiver, IntentFilter(ACTION_IDLE), ContextCompat.RECEIVER_NOT_EXPORTED)
            val at = SystemClock.elapsedRealtime() + ms
            if (alarms.canScheduleExactAlarms()) alarms.setExactAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, at, wake)
            else alarms.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, at, wake)
            waiting.invokeOnCancellation {
                alarms.cancel(wake)
                runCatching { app.unregisterReceiver(receiver) }
            }
        }

        private var sharedSince = false

        override fun changed(state: ShareState) {
            val trying = mutableTrial.value?.over == false
            when (state) {
                is ShareState.On -> if (!sharedSince) say("on", "Точка доступа раздаёт VPN")
                ShareState.ByHand -> say("by_hand", "Телефон не даёт включить точку доступа: её включает пользователь")
                is ShareState.Lost -> say(
                    "lost",
                    if (state.past) "Точка доступа осталась включённой без CSQTT: подключённые к ней выходят мимо VPN, выключите её в настройках телефона"
                    else "Точка доступа могла остаться включённой, а выключить её CSQTT не может: выключите её в настройках телефона" + state.lacks?.let { ". Раздать снова не вышло: ${it.log}" }.orEmpty(),
                    error = true,
                )
                is ShareState.Off -> if (trying) {
                    say("trial", "Проба: ${Build.MANUFACTURER} ${Build.MODEL}, Android ${Build.VERSION.RELEASE} — ${state.why?.log ?: "прервана"}", state.why != ShareEnd.Worked)
                } else {
                    say("off", "Раздача ${if (sharedSince) "остановлена" else "не началась"}: ${state.why?.log ?: "выключена пользователем"}")
                }
                ShareState.Starting, ShareState.Stopping -> Unit
            }
            if (state is ShareState.On) sharedSince = true else if (state is ShareState.Off) sharedSince = false
            if (trying && state is ShareState.Off) mutableTrial.value = ShareTrial(over = true, end = state.why)
            if (trying && state is ShareState.Lost) mutableTrial.value = ShareTrial(over = true, end = state.lacks ?: ShareEnd.StillOn)
            ShareNews.changed(app, state, trying)
        }
    }

    private class Start : ShareStartWorld {
        override suspend fun key(): String? = store.shareKey()
        override suspend fun dropKey() {
            store.saveShareKey(null)
            ShareBoot.enable(app, false)
        }
        override fun justPaired(): Boolean = pairedAt != Long.MIN_VALUE && SystemClock.elapsedRealtime() - pairedAt < JUST_PAIRED_MS

        override fun onWifi() = ShareManager.onWifi()

        private var switchedOn = false

        override fun wirelessOn() {
            if (!granted(Manifest.permission.WRITE_SECURE_SETTINGS) || global(WIRELESS)) return
            if (runCatching { Settings.Global.putInt(app.contentResolver, WIRELESS, 1) }.getOrDefault(false)) switchedOn = true
        }

        override fun wirelessBack() {
            if (switchedOn && helper.value?.alive?.value != true) runCatching { Settings.Global.putInt(app.contentResolver, WIRELESS, 0) }
        }

        override suspend fun connectPort(): Int? = withTimeoutOrNull(PORT_MS) { ShareAdb.ports(app, ShareAdb.CONNECT).firstOrNull() }

        override suspend fun start(port: Int, key: String): AdbAnswer =
            ShareAdb.run(app, ShareAdb.startJob(port, key, app.applicationInfo.sourceDir)).also {
                if (it.result == AdbAnswer.Result.Failed) say("start", "Помощник не запустился: ${it.why.orEmpty()}", error = true)
            }

        override suspend fun arrived(): Boolean = withTimeoutOrNull(ARRIVAL_MS) { helper.first { it?.alive?.value == true } } != null

        override suspend fun settled(): Boolean {
            val hands = helper.value ?: return false
            // no answer: it most likely died on it, and Android's word of that is a moment behind
            val done = hands.settle() ?: return withTimeoutOrNull(SETTLE_MS) { hands.alive.first { !it } } == null
            if (done and ShareHelper.SETTLED_USB_JUST_NOW != 0 && withTimeoutOrNull(SETTLE_MS) { hands.alive.first { !it } } != null) return false
            if (done and ShareHelper.SETTLED_USB != 0) hands.wirelessOff()
            return hands.alive.value
        }

        override suspend fun pause(ms: Long) = delay(ms)
    }

    private const val TRANSPORT_TEST = 7
    const val WIRELESS = "adb_wifi_enabled"
    private const val AP_DISABLING = 10
    private const val AP_DISABLED = 11
    private const val AP_ENABLING = 12
    private const val AP_ENABLED = 13
    private const val AP_FAILED = 14
    private const val LOCAL_NETWORK_SDK = 37
    const val LOCAL_NETWORK = "android.permission.ACCESS_LOCAL_NETWORK"
    private const val ACTION_IDLE = "com.csqtt.client.SHARE_IDLE"
    private val OTHER_SHARES = listOf("usb", "rndis", "ncm", "bt-pan", "eth")
    private const val START_MS = 25_000L
    private const val NETWORK_MS = 10_000L
    private const val CORE_MS = 15_000L
    private const val RESTART_MS = 5_000L
    private const val PORT_MS = 10_000L
    private const val ARRIVAL_MS = 20_000L
    private const val SETTLE_MS = 5_000L
    private const val AWAKE_MS = 30_000L
    private const val LEFT_MS = 5_000L
    private const val JUST_PAIRED_MS = 15_000L
}

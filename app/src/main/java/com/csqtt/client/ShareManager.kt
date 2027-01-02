package com.csqtt.client

import android.Manifest
import android.annotation.SuppressLint
import android.app.AlarmManager
import android.app.AppOpsManager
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
import android.os.BatteryManager
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.PowerManager
import android.os.Process
import android.os.SystemClock
import android.provider.Settings
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.lang.reflect.Proxy
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicBoolean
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
    /** Does the work: csqtt's own child ([ShareHelper]), or [lender] on a phone that lends no rights. */
    private val helper = MutableStateFlow<HelperLink?>(null)

    /** The process of the phone's debugging. A cable's change ends it; the rights it lent csqtt stay until csqtt's process ends. */
    private val lender = MutableStateFlow<HelperLink?>(null)

    @Volatile
    private var lent = false

    /**
     * The rights are being lent. Until the debugging has a right to a VPN Android refuses csqtt its own, and on some phones only csqtt's
     * child can give it that one: a VPN that starts waits for the end of this ([vpnMayBeAsked]).
     */
    private val borrowing = MutableStateFlow(false)
    private val ownStarts = Mutex()
    private val network = MutableStateFlow<Network?>(null)
    private val hotspotOn = MutableStateFlow<Boolean?>(null)

    /** The phone's networks with internet, VPNs and ours aside. */
    private val phoneNetworks = MutableStateFlow(emptySet<Network>())

    /** See [ShareWorld.others]. */
    private val others = MutableStateFlow(false)

    /** See [ShareWorld.cable]. */
    private val cable = MutableStateFlow<String?>(null)

    /** Android tells csqtt the way out ([listen]). */
    private val hears = MutableStateFlow(false)

    /** The network a hotspot goes out through, by Android's word to any app ([listen]). */
    private val upstream = MutableStateFlow<Network?>(null)
    private val way = combine(upstream, network, ::wayOf).stateIn(scope, SharingStarted.Eagerly, ShareWay.None)
    private val resolvers = MutableStateFlow<List<String>>(emptyList())
    private val starts = Mutex()

    /** Helpers that have handed themselves over and are not taken yet. */
    private val arriving = MutableStateFlow(0)

    /** A helper from before an update of csqtt was asked for its successor: once a process, as an update ends the process. */
    private val renewed = AtomicBoolean()

    @Volatile
    private var link: ShareLink? = null

    @Volatile
    private var pairedAt = Long.MIN_VALUE

    /** The phone has forgotten the pairing, since this process began; the set-up says why the code is asked for again. */
    @Volatile
    var forgot = false
        private set

    /**
     * The Wi-Fi where csqtt last switched the debugging on and the phone asked nothing. It can ask once more at another
     * access point of the same network, which csqtt does not see.
     */
    @Volatile
    private var unasked: Network? = null

    /** The last start nobody asked for. */
    @Volatile
    private var startedByItself = Long.MIN_VALUE

    private val mutableTrial = MutableStateFlow<ShareTrial?>(null)
    private lateinit var app: Context
    private val store by lazy { SettingsStore(app) }
    private val phone by lazy { Phone() }
    private val engine by lazy { ShareEngine(phone) }
    private val never = MutableStateFlow<ShareState>(ShareState.Off())

    /**
     * Below Android 13 always off, as nothing here builds the engine there: [begin] gives it no phone, while the VPN's own
     * notification asks for the state on every one.
     */
    val state: StateFlow<ShareState> get() = if (supported) engine.state else never

    /** The set-up's check: null until one is asked for. */
    val trial: StateFlow<ShareTrial?> = mutableTrial

    /** A hotspot is on that is not in our network: its guests go past the VPN. */
    val outside: Flow<Boolean> by lazy {
        combine(hotspotOn, state, network, way, TunnelManager.proxyShown) { on, state, ours, way, proxy ->
            on == true && state is ShareState.Off && (ours == null || way == ShareWay.Other) && !proxy
        }.distinctUntilChanged()
    }

    /** Said away from csqtt too ([ShareNews.watch]): while the VPN is off a hotspot is the user's own business. */
    private val past: Flow<Boolean> by lazy {
        combine(
            combine(hotspotOn, network, way, hears) { on, ours, way, hears -> on == true && (way == ShareWay.Other || ours == null && !hears) },
            state, phone.vpn, store.shareEnabled, store.shareKeyKept, ::goesPast,
        ).distinctUntilChanged()
    }

    /** The computer at the cable, for the sheet's row. */
    val cableLook: Flow<CableLook> by lazy {
        if (!supported) flowOf(CableLook.Off)
        else combine(
            combine(cable, network, hears) { cable, ours, hears -> Triple(cable != null, ours != null, hears) },
            // a hotspot that is on beside it, past the VPN too, leaves no way to take it in
            way, combine(phone.vpn, TunnelManager.vpnReady, ::Pair), engine.cableStuck.combine(hotspotOn) { stuck, on -> stuck || on == true },
        ) { (cable, stands, hears), way, (vpn, ready), stuck -> cableLook(cable, stands, way, vpn, ready, stuck, hears) }.distinctUntilChanged()
    }

    /** It goes past the VPN and csqtt cannot help it; a hotspot that does so beside it is told of instead. */
    val cablePast: Flow<Boolean> by lazy {
        if (!supported) flowOf(false)
        else combine(combine(cableLook, hotspotOn) { look, on -> look == CableLook.Past && on != true }, state, phone.vpn, store.shareEnabled, store.shareKeyKept, ::goesPast)
            .distinctUntilChanged()
    }

    /** By the phone's own word, before the engine counts it: it goes on again by itself as its name or password is saved. */
    val hotspotIsOff: Flow<Boolean> by lazy { if (supported) hotspotOn.map { it == false }.distinctUntilChanged() else flowOf(false) }

    /** What a start needs is there: the phone is in a Wi-Fi network, or the helper lives. */
    val canStart: Flow<Boolean> by lazy {
        if (!supported) flowOf(false)
        else combine(helper, phoneNetworks) { hands, _ -> hands?.alive?.value == true || onWifi() }.distinctUntilChanged()
    }

    /** The phone's «USB-модем», by the helper. False: the user has to switch it on. */
    suspend fun cableOn(): Boolean {
        if (!supported) return false
        // Android says yes to a phone with no computer at it too
        if (!wired()) return false
        // null: the phone may end the helper at the switch, and its answer with it. What counts is that the cable is shared
        if (helper.value?.takeIf { it.alive.value }?.let { it.cableOn() != false } != true) return false
        return withTimeoutOrNull(CABLE_ON_MS) { cable.first { it != null } } != null
    }

    private fun wired() = app.registerReceiver(null, IntentFilter(USB_STATE))?.getBooleanExtra("connected", false) != false

    internal fun goesPast(outOfOurs: Boolean, state: ShareState, vpn: Boolean, enabled: Boolean, paired: Boolean) =
        outOfOurs && vpn && enabled && paired && (state is ShareState.Off || state is ShareState.ByHand && state.strayed)

    /** Switched off and on again the hotspot would be shared. */
    suspend fun helpsAgain(): Boolean = supported && (helper.value?.alive?.value == true || network.value != null && phone.isTaken())

    /** There is no helper (after an update), and one comes by itself some seconds after what the phone shares was switched off. */
    suspend fun helpsSoon(): Boolean = supported && mayStart(idle = true, sameWifi = wifi()?.let { isKnown(it) } == true)

    /** Devices stand behind the phone, by any of its ways to share: they would reach the debugging's port. */
    private val guests = combine(hotspotOn, others) { on, others -> on == true || others }

    /** Nobody shares or is about to. */
    private val idle by lazy {
        combine(guests, engine.state, engine.wanted) { guests, state, wanted -> !guests && !wanted && (state as? ShareState.Off)?.left == false }
    }

    /** «Только прокси» has no VPN to share, and where a phone does not say the way out no hotspot by hand can be told to be shared. */
    internal fun offers(enabled: Boolean, proxy: Boolean, hears: Boolean) = enabled && !proxy && hears

    /** A run that is on, is coming or waits in a Wi-Fi network: a hotspot switched on by hand is to find the way ready. */
    internal fun asksForWay(running: Boolean, starting: Boolean, stopping: Boolean, paused: Boolean, offered: Boolean) =
        offered && (paused || (running || starting) && !stopping)

    private fun wayOf(way: Network?, ours: Network?): ShareWay = when (way) {
        null -> ShareWay.None
        ours -> ShareWay.Ours
        else -> ShareWay.Other
    }

    /** Sharing is asked for: the Wi-Fi pause does not act meanwhile. */
    val holdsVpn: Boolean get() = supported && ::app.isInitialized && engine.isWanted

    // ---- the commands ----

    fun on() { if (supported) engine.on() }
    fun off() { if (supported) engine.off() }

    /** The set-up's last step: the network, the hotspot, its way out, and off again. Needs no VPN. */
    fun tryPhone() {
        if (!supported) return
        val before = mutableTrial.value
        mutableTrial.value = ShareTrial()
        if (!engine.trial()) mutableTrial.value = before
    }

    /** The set-up begins anew: what an earlier check said is no answer to it. */
    fun forgetTrial() = mutableTrial.update { if (it?.over == true) null else it }

    /** What the set-up's screen looks at. */
    suspend fun facts() = if (!supported) ShareFacts(developer = Told.Off, wifi = false, wireless = Told.Off, paired = false, notifications = false, nearby = false) else ShareFacts(
        developer = developer(),
        wifi = onWifi(),
        wireless = if (helper.value?.alive?.value == true) Told.On else wireless(),
        paired = store.shareKey() != null,
        notifications = NotificationManagerCompat.from(app).areNotificationsEnabled(),
        nearby = nearbyGranted(),
        forgot = forgot,
        itself = granted(Manifest.permission.WRITE_SECURE_SETTINGS),
        keeps = keepsRight(Build.MANUFACTURER.orEmpty()),
    )

    /** USB debugging was switched on for the helper: whether it is still on. */
    val usbDebugging: Told get() = if (!supported) Told.Off else told(Settings.Global.ADB_ENABLED).let { if (it == Told.Unknown && adbIsOn()) Told.On else it }

    /** Android tells every app what its USB port does, with a cable and without one, and the debugging is named there while it is on. */
    private fun adbIsOn() = runCatching { app.registerReceiver(null, IntentFilter("android.hardware.usb.action.USB_STATE")) }.getOrNull()?.getBooleanExtra("adb", false) == true

    /** Where the phone does not say: the helper runs by its debugging, and any debugging by the developer options. */
    private fun developer(): Told = told(Settings.Global.DEVELOPMENT_SETTINGS_ENABLED)
        .let { if (it == Told.Unknown && (helper.value?.alive?.value == true || usbDebugging == Told.On)) Told.On else it }

    /** Wireless debugging: the port it announced ([watchDebugging]) tells what the phone does not. */
    fun wireless(): Told = if (!supported) Told.Off else told(WIRELESS).let { if (it == Told.Unknown && debuggingPort?.let(ShareAdb::taken) == true) Told.On else it }

    /** The port the phone's debugging was last found at, by [watchDebugging] or a start. */
    @Volatile
    var debuggingPort: Int? = null
        private set

    /** For as long as it is called, where the phone does not say whether Wireless debugging is on: [on], with each port it announces. */
    suspend fun watchDebugging(on: (Int) -> Unit = {}) {
        if (!supported || told(false, Build.VERSION.SDK_INT) != Told.Unknown) return
        ShareAdb.ports(app, ShareAdb.CONNECT).collect {
            debuggingPort = it
            on(it)
        }
    }

    private fun nearbyGranted() = nearbyGranted(app)

    /** The devices of the local network may be looked at: from Android 17 on by the user's word. */
    fun nearbyGranted(context: Context) = Build.VERSION.SDK_INT < LOCAL_NETWORK_SDK ||
        ContextCompat.checkSelfPermission(context, LOCAL_NETWORK) == PackageManager.PERMISSION_GRANTED

    private fun told(setting: String): Told = told(Settings.Global.getInt(app.contentResolver, setting, 0) == 1, Build.VERSION.SDK_INT)

    /**
     * The Wi-Fi network the phone has joined. Android 16 lists the phone's own hotspot too, as a Wi-Fi network not meant for
     * internet: it refuses debugging there, and a helper asked for over it would only cost the user half a minute. A joined
     * network whose internet does not work counts.
     */
    @Suppress("DEPRECATION")
    @SuppressLint("MissingPermission")
    private fun wifi(): Network? {
        val connectivity = app.getSystemService(ConnectivityManager::class.java) ?: return null
        return connectivity.allNetworks.firstOrNull { connectivity.getNetworkCapabilities(it)?.let { caps ->
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) && !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) &&
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        } == true }
    }

    private fun onWifi(): Boolean = wifi() != null

    /** What of the set-up is missing; null: all done, as far as the phone tells. */
    suspend fun missing(): ShareStep? = when {
        !supported || developer() == Told.Off -> ShareStep.DeveloperOptions
        !nearbyGranted() -> ShareStep.LocalNetwork
        store.shareKey() == null -> ShareStep.Pairing
        else -> null
    }

    /**
     * The feature's switch, on until the user turns it off: nothing here touches the phone before their first tap. Off ends
     * a sharing, gives back what the helper changed and ends the helper.
     */
    suspend fun enable(enabled: Boolean) {
        if (!supported) return
        store.saveShareEnabled(enabled)
        ShareBoot.enable(app, enabled && store.shareKey() != null)
        if (enabled) return
        SharePairing.end(app)
        engine.off()
        engine.state.first { it is ShareState.Off || it is ShareState.Lost }
        // a computer in our network is given the phone's own internet first, which takes the helper's hand
        if (cable.value != null && way.value == ShareWay.Ours) withTimeoutOrNull(CABLE_ON_MS) { combine(network, cable) { ours, cable -> ours == null && cable != null }.first { it } }
        // a start on its way ends first; a helper that comes later is sent away as it arrives
        starts.withLock {
            giveBack()
            lender.value?.forget()
        }
    }

    /** What was lent, and csqtt's child, which is nothing without it: what it set by the loan it puts back first. */
    private suspend fun giveBack() {
        lent = false
        helper.value?.takeIf { it.own }?.forget()
        ShareLoan.giveBack()
    }

    /**
     * The user took csqtt's right to a VPN back in the phone's settings. While the loan lasts Android would not ask for it again: it goes
     * too, and is asked for anew once csqtt is allowed a VPN ([borrowWithVpn]).
     */
    // named for csqtt's package, Android would tell of every right of csqtt's and of this one of everybody: [lend] sets the debugging's own
    private fun watchVpnRight() = app.getSystemService(AppOpsManager::class.java)?.startWatchingMode("android:activate_vpn", null) { _, whose ->
        if (whose == app.packageName) scope.launch {
            starts.withLock {
                if (!lent) return@withLock
                giveBack()
                helper.first { it?.own != true }
                helper.compareAndSet(null, lender.value?.takeIf { it.alive.value })
            }
        }
    }

    /** The six digits for the window at [port]; the key a done pairing brings is kept, encrypted. */
    suspend fun pair(port: Int, code: String): AdbAnswer {
        if (!supported) return AdbAnswer(AdbAnswer.Result.Failed, why = "Android ниже 13")
        val answer = ShareAdb.run(app, ShareAdb.pairJob(port, code))
        when (answer.result) {
            AdbAnswer.Result.Done -> say("pair", "Код принят")
            AdbAnswer.Result.WrongCode -> say("pair", "Код не подошёл")
            else -> say("pair", "Окно с кодом не ответило (${answer.result.word})")
        }
        if (answer.result != AdbAnswer.Result.Done) return answer
        val key = answer.key ?: return AdbAnswer(AdbAnswer.Result.Failed, why = "нет ключа")
        store.saveShareKey(key)
        ShareBoot.enable(app, store.shareEnabled.first())
        pairedAt = SystemClock.elapsedRealtime()
        forgot = false
        return AdbAnswer(AdbAnswer.Result.Done)
    }

    /** The helper lives, or is started; else what stands in the way. [attended]: somebody asked for it and is there. */
    suspend fun wakeHelper(attended: Boolean = true): ShareEnd? {
        if (!supported || !store.shareEnabled.first()) return ShareEnd.NotSetUp
        // another start may be under way, of who watches over csqtt's death: a tap does not wait for it
        if (attended && helper.value?.alive?.value == true) return null
        return starts.withLock { bringOne(attended) }
    }

    private suspend fun bringOne(attended: Boolean): ShareEnd? = when {
        !store.shareEnabled.first() -> ShareEnd.NotSetUp
        helper.value?.alive?.value == true -> if (attended || lender.value != null) null else bring(Start(attended)).takeIf { lender.value == null }
        store.shareKey() != null && comesBack() -> null
        lent && startOwn() -> null
        lender.value?.takeIf { it.alive.value }?.also { helper.compareAndSet(null, it) } != null -> null
        // its own child may be there where the debugging's process was ended by what it set up
        else -> bring(Start(attended)).takeIf { helper.value?.alive?.value != true }.also { if (it == ShareEnd.NeedsWifi) sayNoHelper() }
    }

    private suspend fun bring(start: Start): ShareEnd? {
        // the network it was asked about: the phone may have left it by the end
        val mark = wifi()?.let(::markOf)
        val end = coroutineScope {
            val guard = if (start.attended) null else launch { guests.collect { if (it) start.wirelessBack() } }
            startShareHelper(start).also { guard?.cancel() }
        }
        if (mark == null) return end
        if (!start.attended && start.asked) store.forgetShareWifi(mark) else if (end == null) store.keepShareWifi(mark)
        return end
    }

    /** The helper was started in it before. */
    private suspend fun isKnown(wifi: Network) = markOf(wifi)?.let { store.isShareWifi(it) } == true

    private fun markOf(wifi: Network) = runCatching { app.getSystemService(ConnectivityManager::class.java)?.getLinkProperties(wifi)?.let(::wifiMark) }.getOrNull()

    /** A helper that was there may be gone for a reason only the phone knows: what tells them apart. */
    private fun sayNoHelper() {
        val installed = runCatching { app.packageManager.getPackageInfo(app.packageName, 0) }.getOrNull()
        say(
            "none",
            "Помощника нет, без Wi-Fi новый не запустить. CSQTT работает ${sinceStart() / 1000} с" +
                installed?.takeIf { it.lastUpdateTime != it.firstInstallTime }
                    ?.let { ", обновлён ${(System.currentTimeMillis() - it.lastUpdateTime) / 60_000} мин назад" }.orEmpty() +
                ", телефон включён ${SystemClock.elapsedRealtime() / 60_000} мин, отладка по USB " +
                usbDebugging.word,
        )
    }

    private fun sinceStart() = SystemClock.elapsedRealtime() - Process.getStartElapsedRealtime()

    /**
     * A helper outlives csqtt and an update of it, and hands itself over as csqtt starts, a moment after a quick tap asked for
     * it: it is waited for, as away from any Wi-Fi no other can be started.
     */
    private suspend fun comesBack(): Boolean =
        waitForHelper(HAND_OVER_MS - sinceStart(), arriving, helper) && helper.value?.alive?.value == true

    /** [young]: how long yet a helper may hand itself over. True: one was taken. */
    internal suspend fun waitForHelper(young: Long, arriving: Flow<Int>, helper: Flow<Any?>): Boolean {
        val coming = combine(arriving, helper) { coming, here -> coming > 0 || here != null }
        if (coming.first() || withTimeoutOrNull(young) { coming.first { it } } != null) {
            // one from before an update starts its successor first
            withTimeoutOrNull(TAKE_MS) { arriving.first { it == 0 } }
        }
        return helper.first() != null
    }

    /**
     * The phone ended the helper. Started again at once it is there when sharing is asked for, away from any Wi-Fi too; but
     * never where Android would come up with its question about the network, and ten minutes apart on a phone that ends each.
     */
    private fun helperGone(lived: Long) {
        if (helper.value?.own == true) return say("gone", "Телефон остановил помощника, раздача от него больше не зависит")
        // the start under way sees it itself
        if (starts.isLocked) return
        say(
            "gone",
            "Телефон остановил помощника, он работал ${lived / 60_000} мин: ${helperEnd().words()}" +
                if (engine.state.value is ShareState.On) ". Раздача идёт дальше, точку доступа теперь включают и выключают в настройках телефона" else "",
        )
        // the phone may end csqtt next, and this line is the only word of why
        LogTail.requestSave()
        scope.launch {
            delay(AGAIN_AFTER_MS)
            startByItself(sameWifi = unasked != null && unasked == wifi())
        }
    }

    private fun helperEnd(): HelperEnd {
        val battery = app.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        return HelperEnd(
            cable = (battery?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0) and BatteryManager.BATTERY_PLUGGED_WIRELESS.inv() != 0,
            usbDebugging = usbDebugging,
            developer = told(Settings.Global.DEVELOPMENT_SETTINGS_ENABLED),
            screen = app.getSystemService(PowerManager::class.java)?.isInteractive == true,
        )
    }

    /** True: a helper came, or it was too soon for one. */
    private suspend fun startByItself(sameWifi: Boolean): Boolean {
        val since = sinceByItself()
        if (!mayStart(idle.first(), sameWifi)) return since != null && since < AGAIN_EVERY_MS
        val before = startedByItself
        startedByItself = SystemClock.elapsedRealtime()
        val failed = wakeHelper(attended = false) ?: return true
        if (guests.first()) {
            // broken off by what the user switched on meanwhile: as if it had not been
            startedByItself = before
            return true
        }
        say("again", "Помощник сам не запустился: ${failed.log}")
        return false
    }

    private fun mayStart(idle: Boolean, sameWifi: Boolean) = startsAgain(
        idle = idle,
        granted = granted(Manifest.permission.WRITE_SECURE_SETTINGS),
        // «not known» is no «on» (the operator, 2026-12-31): the user may have switched it off, and the helper's start would switch it on again
        debugging = developer() == Told.On && usbDebugging == Told.On,
        sameWifi = sameWifi,
        since = sinceByItself(),
    )

    private fun sinceByItself() = if (startedByItself == Long.MIN_VALUE) null else SystemClock.elapsedRealtime() - startedByItself

    /** [since]: the last start nobody asked for; null: there was none. */
    internal fun startsAgain(idle: Boolean, granted: Boolean, debugging: Boolean, sameWifi: Boolean, since: Long?): Boolean =
        idle && granted && debugging && sameWifi && (since == null || since >= AGAIN_EVERY_MS)

    /** After a restart of the phone ([ShareBoot]). */
    suspend fun wakeAfterBoot() {
        if (!supported) return
        wakeHelper(attended = false)?.let { notWoken(it.log) }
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
        scope.launch { borrowWithVpn() }
        runCatching { watchVpnRight() }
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
                    val shared = intent.getStringArrayListExtra("tetherArray").orEmpty()
                    val on = wifiIsShared(shared)
                    hotspotOn.value = on
                    others.value = othersAreShared(shared)
                    val before = cable.value
                    cable.value = cableOf(shared)
                    if (cable.value == null) ShareNews.cableGone() else if (before == null) ShareNews.cableBack(app)
                    // here and not where it is shown: the screen may be away as it goes
                    if (!on) ShareNews.hotspotGone()
                }
            }, IntentFilter("android.net.conn.TETHER_STATE_CHANGED"), ContextCompat.RECEIVER_EXPORTED)
            runCatching { watchNetworks() }
            runCatching { listen() }.onFailure { say("deaf", "Телефон не говорит, куда ведёт точка доступа") }
            launch { ShareNews.watch(app, past) }
            launch { ShareNews.watchCable(app, cablePast) }
            // with the VPN's next start it is said anew
            launch { phone.vpn.collect { if (!it) ShareNews.cableGone() } }
            bringHelperBack(
                lacks = combine(phone.runAsked, idle, lender, phoneNetworks) { asked, idle, hands, _ -> if (asked && idle && hands == null) wifi() else null },
                waits = { maxOf(AGAIN_AFTER_MS, AGAIN_EVERY_MS - (sinceByItself() ?: AGAIN_EVERY_MS)) },
                known = ::isKnown,
                start = { startByItself(sameWifi = true) },
            )
        }
    }

    @SuppressLint("WrongConstant", "MissingPermission")
    private fun watchNetworks() {
        val request = NetworkRequest.Builder().addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET).build()
        app.getSystemService(ConnectivityManager::class.java).registerNetworkCallback(request, object : ConnectivityManager.NetworkCallback() {
            override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                // mobile data kept alive beside a Wi-Fi network counts: it takes over as that one goes
                if (!caps.hasTransport(TRANSPORT_TEST)) phoneNetworks.update { it + network }
            }

            override fun onLost(network: Network) = phoneNetworks.update { it - network }
        })
    }

    /**
     * Android tells any app that may look at the networks' state where a hotspot goes out (TetheringService asks for
     * ACCESS_NETWORK_STATE alone); the class is open to apps and only missing from the SDK's stubs.
     */
    private fun listen() {
        val type = Class.forName("android.net.TetheringManager\$TetheringEventCallback")
        val ear = Proxy.newProxyInstance(type.classLoader, arrayOf(type)) { self, method, args ->
            when (method.name) {
                "hashCode" -> System.identityHashCode(self)
                "equals" -> self === args?.firstOrNull()
                "toString" -> type.simpleName
                "onUpstreamChanged" -> {
                    upstream.value = args?.firstOrNull() as? Network
                    // said at once, of no hotspot too
                    hears.value = true
                    null
                }
                else -> null
            }
        }
        Class.forName("android.net.TetheringManager").getMethod("registerTetheringEventCallback", Executor::class.java, type)
            .invoke(app.getSystemService("tethering"), Executor { it.run() }, ear)
    }

    /** From [ShareProvider], on the helper's word; perhaps before [begin]. [own]: csqtt's child. */
    fun helperArrived(context: Context, ipc: IShareHelper, own: Boolean = false) {
        if (!supported) return
        if (!::app.isInitialized) app = context.applicationContext
        arriving.update { it + 1 }
        scope.launch(Dispatchers.IO) {
            runCatching { if (own) takeOwn(ipc) else take(ipc) }
            arriving.update { it - 1 }
        }
    }

    private suspend fun take(ipc: IShareHelper) {
        if (!store.shareEnabled.first()) return ipc.forget()
        // one from before an update of csqtt starts one from the new APK, and is kept only if none comes
        val old = runCatching { ipc.apk() }.getOrNull() != app.applicationInfo.sourceDir
        if (old && renewed.compareAndSet(false, true) && runCatching { ipc.succeed() }.isSuccess) {
            val next = withTimeoutOrNull(ARRIVAL_MS) { lender.first { it?.alive?.value == true } }
            if (next != null) {
                runCatching { ipc.quit() }
                return
            }
            // switched off while it was waited for
            if (!store.shareEnabled.first()) return ipc.forget()
        }
        val before = lender.value?.takeIf { it.alive.value }
        if (before != null && before === helper.value && engine.state.value !is ShareState.Off) {
            ipc.quit()
            return
        }
        val taken = HelperLink(ipc, own = false)
        taken.attach()
        lender.value = taken
        before?.quit()
        if (helper.value?.takeIf { it.own }?.alive?.value == true) return phone.held()
        // the engine makes the network anew for each helper: it is shown the one that stays
        val refusal = borrow(taken) ?: return
        say("lent", "Телефон не передал CSQTT управление раздачей: им занят помощник, и кабель её прерывает ($refusal)")
        if (taken.alive.value) helper.value = taken
    }

    /** Null: csqtt shares by itself from here on; else what stood in the way, in the phone's words. */
    private suspend fun borrow(from: HelperLink): String? {
        borrowing.value = true
        try {
            from.lend()?.let {
                // one that died with its answer may have lent them
                giveBack()
                return it
            }
            lent = true
            if (!startOwn()) {
                // it may be the right to a VPN that it did not get
                giveBack()
                return "own process did not start"
            }
        } finally {
            borrowing.value = false
        }
        say("lent", "Телефон передал CSQTT управление раздачей: кабель её больше не прерывает")
        return null
    }

    /** Before each question to Android whether csqtt may run a VPN: see [borrowing]. */
    suspend fun vpnMayBeAsked() {
        withTimeoutOrNull(ARRIVAL_MS) { borrowing.first { !it } }
    }

    /** Sharing may be set up before the user ever allowed csqtt a VPN, and nothing is lent until then: asked again with each run, while nobody is behind the phone. */
    private suspend fun borrowWithVpn() {
        phone.vpn.collect { on ->
            val from = lender.value?.takeIf { it.alive.value }
            if (on && from != null && helper.value === from && !others.value && hotspotOn.value != true && engine.state.value is ShareState.Off) borrow(from)
        }
    }

    private suspend fun takeOwn(ipc: IShareHelper) {
        if (!store.shareEnabled.first()) return ipc.quit()
        val taken = HelperLink(ipc, own = true)
        taken.attach()
        helper.value = taken
    }

    /** csqtt's child lives, or is started. False: it did not come, and the rights are as good as gone. */
    private suspend fun startOwn(): Boolean = ownStarts.withLock {
        fun lives() = helper.value?.takeIf { it.own }?.alive?.value == true
        if (lives()) return@withLock true
        val child = withContext(Dispatchers.IO) {
            val nothing = File("/dev/null")
            runCatching {
                ProcessBuilder("/system/bin/app_process", "/system/bin", "--nice-name=csqtt_hands", ShareHelper::class.java.name)
                    .redirectInput(nothing).redirectOutput(nothing).redirectError(nothing)
                    .apply { environment()["CLASSPATH"] = app.applicationInfo.sourceDir }
                    .start()
            }.getOrNull()
        }
        withTimeoutOrNull(ARRIVAL_MS) { while (!lives() && child?.isAlive == true) delay(LOOK_MS) }
        lives().also {
            lent = it
            if (!it) child?.destroy()
        }
    }

    /** csqtt's child ended by itself. One that did not live long is not followed by another: [lender] does the work, if it is there. */
    private fun ownGone(lived: Long) {
        say("own_gone", "Телефон остановил часть CSQTT, которая управляет раздачей, она работала ${lived / 60_000} мин")
        if (lived < OWN_LIVES_MS) lent = false
        scope.launch {
            delay(AGAIN_AFTER_MS)
            if (lent && startOwn()) return@launch
            val from = lender.value?.takeIf { it.alive.value } ?: return@launch
            // Android took the loan back: asked for once more
            if (lived >= OWN_LIVES_MS && borrow(from) == null) return@launch
            helper.compareAndSet(null, from)
        }
    }

    /** The core is started: the shared network goes to it before the VPN's own; null when nothing is shared. */
    fun coreStarted(): Job? = link?.takeIf { it.carried }?.let { link -> scope.launch { link.again(resolvers.value) } }

    /**
     * Android is leading who is in our network over to the phone's own internet. Its DNS for what the phone shares looks through all the
     * phone's interfaces meanwhile and dies of any that vanishes: the computer then has no internet, until «USB-модем» is switched off and on.
     */
    private val leads = MutableStateFlow(false)

    /**
     * The VPN's interface is about to close. A computer at the phone's cable is in our network: that one goes first, as Android
     * 13 looks for another way out while the VPN goes, and never again for a network of ours that goes later; and it has to be there ([leads]).
     */
    fun vpnEnds() {
        // a VPN that ends unasked: the network goes after it, and the main thread is not held up
        if (!supported || !others.value || hotspotOn.value == true || network.value == null && !leads.value || phone.vpn.value) return
        runBlocking { withTimeoutOrNull(OTHERS_LEAVE_MS) { combine(network, leads) { ours, leads -> ours == null && !leads }.first { it } } }
    }

    /** The resolvers the tunnel uses now: the guests' names go to them. */
    fun resolvers(list: List<String>) {
        if (!supported || resolvers.value == list) return
        resolvers.value = list
        coreStarted()
    }

    /** Of the interfaces the phone shares its internet on, one is a Wi-Fi hotspot's: their names differ by phone, a cable's and Bluetooth's do not. */
    internal fun wifiIsShared(interfaces: List<String>): Boolean = interfaces.any { !isOther(it) }
    internal fun othersAreShared(interfaces: List<String>): Boolean = interfaces.any(::isOther)
    internal fun cableOf(interfaces: List<String>): String? = interfaces.firstOrNull { name -> ShareHelper.CABLE_NAMES.any(name::startsWith) }
    private fun isOther(name: String) = OTHER_SHARES.any { name.startsWith(it) }

    private fun granted(permission: String) = ContextCompat.checkSelfPermission(app, permission) == PackageManager.PERMISSION_GRANTED

    internal fun codeByButtons() = say("buttons", "Телефон не дал ввести код текстом: в уведомлении кнопки с цифрами")

    private fun say(key: String, text: String, error: Boolean = false) =
        TunnelManager.updateLog("share_$key", "[РАЗДАЧА] $text", 40, error, if (error) LogLevel.ERR else LogLevel.NET)

    private class HelperLink(private val ipc: IShareHelper, val own: Boolean) : IShareEvents.Stub(), ShareHands {
        override val alive = MutableStateFlow(true)
        override val hotspot = MutableStateFlow(HotspotView())
        private val answers = Channel<Int>(Channel.CONFLATED)
        private val since = SystemClock.elapsedRealtime()

        /** csqtt's own word ends it. */
        @Volatile
        private var dismissed = false

        fun attach() {
            ipc.asBinder().linkToDeath({
                alive.value = false
                helper.compareAndSet(this, null)
                lender.compareAndSet(this, null)
                val lived = SystemClock.elapsedRealtime() - since
                if (!dismissed) if (own) ownGone(lived) else helperGone(lived)
            }, 0)
            ipc.attach(this)
        }

        override fun hotspot(on: Boolean, devices: Int, way: Network?) {
            hotspot.value = HotspotView(on, devices, wayOf(way, network.value))
        }

        override fun started(code: Int) {
            answers.trySend(code)
        }

        private suspend fun <T> ask(call: (IShareHelper) -> T): T? = withContext(Dispatchers.IO) { runCatching { call(ipc) }.getOrNull() }

        override suspend fun start(band24: Boolean): Int {
            answers.tryReceive()
            lender.value?.takeIf { it !== this }?.expect(band24)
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
        // later ones have no such call: [cableAgain] stands in for it
        override suspend fun cable(name: String, shared: Boolean): Boolean = Build.VERSION.SDK_INT <= Build.VERSION_CODES.VANILLA_ICE_CREAM && (ask { it.cable(name, shared) } == true).also {
            if (!it) say("cable_refused", "Телефон не дал ${if (shared) "вернуть" else "переключить"} компьютер по кабелю")
        }
        // the phone ends the debugging's own process as the cable's mode changes, in the middle of it
        override suspend fun cableAgain(): Boolean = own && ask { it.cableAgain() } == true
        suspend fun cableOn(): Boolean? = ask { it.cableOn() }
        suspend fun share() = ask { it.share(CsqttConstants.Vpn.MTU_NO_SPLIT) }
        suspend fun card() = ask { it.card() }
        suspend fun unshare() { ask { it.unshare() } }
        suspend fun hold(tun: ParcelFileDescriptor, name: String) { ask { it.hold(tun, name) } }
        private suspend fun expect(band24: Boolean) { ask { it.expect(band24) } }
        /** Null: lent. */
        suspend fun lend(): String? = withContext(Dispatchers.IO) { runCatching { ipc.lend() }.exceptionOrNull()?.let { it.message.orEmpty().lineSequence().first().take(200) } }
        suspend fun settle(): Int? = ask { it.settle() }
        suspend fun wirelessOff() { ask { it.wirelessOff() } }
        suspend fun forget() = dismiss { it.forget() }
        suspend fun quit() = dismiss { it.quit() }

        private suspend fun dismiss(call: (IShareHelper) -> Unit) {
            dismissed = true
            ask(call)
        }
    }

    // ---- the phone, as the rules see it ----

    private class Phone : ShareWorld {
        private val connectivity = app.getSystemService(ConnectivityManager::class.java)
        private var held: ConnectivityManager.NetworkCallback? = null
        /** Who made the network: another helper may have the work by the time it goes. */
        private var maker: HelperLink? = null
        /** See [IShareHelper.card]. */
        private var card: ParcelFileDescriptor? = null

        /** The network of before is on its way out, and its interfaces are still there. */
        private var leading: Job? = null

        // a run of «Только прокси» has no VPN to share
        override val vpn = combine(TunnelManager.running, TunnelManager.stopping, TunnelManager.autoPausedForWifi, TunnelManager.front) { running, stopping, paused, front ->
            running && !stopping && !paused && front?.proxy == null
        }.stateIn(scope, SharingStarted.Eagerly, false)
        override val runAsked = combine(
            TunnelManager.running, TunnelManager.starting, TunnelManager.stopping, TunnelManager.autoPausedForWifi,
            // from the start's first moment: nothing is made ready in a run of «Только прокси»
            combine(store.shareEnabled, TunnelManager.proxyShown, hears, ::offers),
            ::asksForWay,
        )
            .stateIn(scope, SharingStarted.Eagerly, false)
        override val helper: StateFlow<ShareHands?> get() = ShareManager.helper
        override val network = ShareManager.network.map { it != null }.stateIn(scope, SharingStarted.Eagerly, false)
        override val hotspotOn: StateFlow<Boolean?> get() = ShareManager.hotspotOn
        override val way: StateFlow<ShareWay> get() = ShareManager.way
        override val others: StateFlow<Boolean> get() = ShareManager.others
        override val cable: StateFlow<String?> get() = ShareManager.cable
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
            // Android 14 and 15 would share the empty card of before, and not the new one
            leading?.join()
            if (runCatching { connectivity.requestNetwork(request, callback) }.isFailure) return false
            held = callback
            maker = hands
            link = hands.share()?.let(::ShareLink)
            if (link == null || withTimeoutOrNull(NETWORK_MS) { network.first { it } } == null) return false
            card = hands.card()
            if (!isTaken()) say("card", "Телефон не подготовил раздачу: точка доступа может пойти мимо VPN")
            held()
            return true
        }

        /** The debugging's process is to hold what csqtt's child made: both others die with csqtt, and its guests are not to go past the VPN. */
        suspend fun held() {
            val watcher = lender.value?.takeIf { it !== maker } ?: return
            val name = ShareManager.network.value?.let { runCatching { connectivity.getLinkProperties(it) }.getOrNull() }?.interfaceName ?: return
            link?.let { watcher.hold(it.tun, name) }
        }

        /** Android 13 looks for the way out again by itself. */
        override fun isTaken(): Boolean = Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE || card != null || ShareManager.network.value == null

        override suspend fun giveCore(): Boolean = link?.give(resolvers.value) == true
        override suspend fun dropCore() { link?.letGo() }

        /** Whole, also where the start that makes it anew is ended by a tap. */
        override suspend fun closeNetwork() = withContext(NonCancellable) {
            val callback = held ?: return@withContext
            held = null
            val ours = ShareManager.network.value
            // and who is in it: of the last to leave Android says nothing while the empty card is there
            val used = ours != null && upstream.value == ours && (others.value || hotspotOn.value == true)
            leads.value = used
            setOfNotNull(maker, ShareManager.helper.value, lender.value).forEach { it.unshare() }
            maker = null
            runCatching { connectivity.unregisterNetworkCallback(callback) }
            val (tun, empty) = link to card
            link = null
            card = null
            // the core and a start of it are done with this network at once
            tun?.letGo()
            // with these go the interfaces: not while Android leads anybody away, and not together with the VPN's own, which goes
            // between ([vpnEnds]). Android says that it chose another way, and not that its DNS knows: a fixed while on top, twice
            leading = scope.launch {
                if (used) {
                    withTimeoutOrNull(OTHER_WAY_MS) { upstream.first { it == null || it != ours } }
                    delay(LEADS_AWAY_MS)
                    leads.value = false
                    delay(LEADS_AWAY_MS)
                }
                tun?.close()
                empty?.let { runCatching { it.close() } }
            }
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

        override fun cableTaken() {
            say("cable", "Компьютер по кабелю направлен в VPN")
            // the network is there from the run's start, and the VPN may be long in coming
            scope.launch { if (withTimeoutOrNull(CABLE_NEWS_MS) { TunnelManager.vpnReady.first { it } } != null && way.value == ShareWay.Ours) ShareNews.cableTaken() }
        }

        override fun cableLost() {
            // pulled out meanwhile: nobody is there
            if (!wired()) return
            say("cable", "Компьютер по кабелю остался без интернета: «USB-модем» нужно включить снова", error = true)
            ShareNews.cableLost(app)
        }

        private var sharedSince = false

        /** The hotspot stayed on past the last sharing's end. */
        private var left = false

        override fun changed(state: ShareState) {
            val trying = mutableTrial.value?.over == false
            when (state) {
                is ShareState.On -> if (!sharedSince) say("on", "Точка доступа раздаёт VPN")
                is ShareState.ByHand -> say(
                    "by_hand",
                    if (state.strayed) "Телефон повёл точку доступа мимо VPN: её нужно выключить и включить снова"
                    else if (state.alone) "Помощника нет: точку доступа включает пользователь" else "Телефон не даёт включить точку доступа: её включает пользователь",
                )
                is ShareState.Lost -> say(
                    "lost",
                    "Точка доступа осталась включённой без CSQTT: подключённые к ней выходят мимо VPN, выключите её в настройках телефона" +
                        state.lacks?.let { ". Раздать снова не вышло: ${it.log}" }.orEmpty(),
                    error = true,
                )
                is ShareState.Off -> if (state.left) {
                    say("off", "Раздача выключена, точка доступа ещё включена: её устройства без интернета" + state.why?.let { ". Причина: ${it.log}" }.orEmpty())
                } else if (left) {
                    say("off", "Точка доступа выключена")
                } else if (trying) {
                    say("trial", "Проба: ${Build.MANUFACTURER} ${Build.MODEL}, Android ${Build.VERSION.RELEASE} — ${state.why?.log ?: "прервана"}", state.why != ShareEnd.Worked)
                } else {
                    say("off", "Раздача ${if (sharedSince) "остановлена" else "не началась"}: ${state.why?.log ?: "выключена пользователем"}")
                }
                ShareState.Starting, ShareState.Stopping -> Unit
            }
            if (state is ShareState.On) sharedSince = true else if (state is ShareState.Off) sharedSince = false
            left = (state as? ShareState.Off)?.left == true
            if (trying && state is ShareState.Off) mutableTrial.value = ShareTrial(over = true, end = if (state.left) ShareEnd.StillOn else state.why)
            if (trying && state is ShareState.Lost) mutableTrial.value = ShareTrial(over = true, end = state.lacks ?: ShareEnd.StillOn)
            // the set-up opens on it and does not try the same again at once: Android would ask the same question twice
            val lacks = if (trying) null else (state as? ShareState.Off)?.why ?: (state as? ShareState.Lost)?.lacks
            if (lacks in DEBUGGING_ENDS || lacks == ShareEnd.NotSetUp) mutableTrial.value = ShareTrial(over = true, end = lacks)
            ShareNews.changed(app, state, trying)
        }
    }

    private class Start(override val attended: Boolean) : ShareStartWorld {
        override suspend fun key(): String? = store.shareKey()
        override suspend fun dropKey() {
            forgot = true
            say("forgot", "Телефон забыл CSQTT: код нужен ещё раз")
            store.saveShareKey(null)
            ShareBoot.enable(app, false)
        }
        override fun justPaired(): Boolean = pairedAt != Long.MIN_VALUE && SystemClock.elapsedRealtime() - pairedAt < JUST_PAIRED_MS

        override fun onWifi() = ShareManager.onWifi()

        @Volatile
        private var switchedOn = false

        /** Android came up with its question. */
        var asked = false
            private set

        override fun debugging() = told(WIRELESS)

        /** In a Wi-Fi network new to it the phone puts the switch back, asks the user, and switches it on at their «yes». */
        override suspend fun wirelessOn() {
            if (!granted(Manifest.permission.WRITE_SECURE_SETTINGS) || debugging() == Told.On) return
            if (!attended && guests.first()) return
            val own = switchOn({ wireless() == Told.On }) {
                runCatching { Settings.Global.putInt(app.contentResolver, WIRELESS, 1) }.getOrDefault(false)
            } ?: return
            switchedOn = switchedOn || own
            unasked = null
            // the phone's question cannot be told from the switch there: [connectPort] waits for the port
            if (debugging() == Told.Unknown) return
            if (!becomes(false, PUT_BACK_MS)) {
                unasked = wifi()
                return
            }
            // the phone left the Wi-Fi, and that is what switched it off
            if (!onWifi()) return
            asked = true
            say("asks", "Телефон спрашивает, разрешить ли отладку в этой сети Wi-Fi")
            becomes(true, ANSWER_MS)
        }

        private suspend fun becomes(on: Boolean, within: Long) = withTimeoutOrNull(within) { while ((debugging() == Told.On) != on) delay(LOOK_MS) } != null

        override fun wirelessBack() {
            if (!switchedOn || lender.value?.alive?.value == true) return
            runCatching { Settings.Global.putInt(app.contentResolver, WIRELESS, 0) }
            // another app may take its port
            debuggingPort = null
        }

        override suspend fun connectPort(): Int? {
            // a hotspot that came on while the phone asked its question
            if (!attended && guests.first()) return null
            val hidden = debugging() == Told.Unknown
            if (!hidden && !becomes(true, SWITCH_MS)) return null
            val seen = ShareAdb.Seen()
            val port = if (hidden && switchedOn) ShareAdb.connectPort(app, seen, ANSWER_MS + ShareAdb.PORT_MS) else ShareAdb.connectPort(app, seen)
            // one announced that does not answer is no sign any more: the set-up would try it again and again
            debuggingPort = port
            // no port after csqtt's own switch: the phone may be asking about this network, and is not to ask again by itself
            if (hidden && switchedOn && port == null && onWifi()) asked = true
            if (port == null) say("port", "Порт отладки не найден: $seen" + if (hidden) ", включена ли отладка по Wi-Fi, не видно" else "")
            else if (seen.unannounced.get()) say("port", "Телефон не объявил порт отладки, CSQTT нашёл его сам")
            return port
        }

        override suspend fun start(port: Int, key: String): AdbAnswer =
            ShareAdb.run(app, ShareAdb.startJob(port, key, app.applicationInfo.sourceDir)).also {
                if (it.result == AdbAnswer.Result.Failed) say("start", "Помощник не запустился: ${it.why.orEmpty()}", error = true)
            }

        override suspend fun arrived(): Boolean = withTimeoutOrNull(ARRIVAL_MS) { lender.first { it?.alive?.value == true } } != null

        override suspend fun settled(): Boolean {
            val hands = lender.value ?: return false
            // no answer: it most likely died on it, and Android's word of that is a moment behind
            val done = hands.settle() ?: return withTimeoutOrNull(SETTLE_MS) { hands.alive.first { !it } } == null
            if (done and ShareHelper.SETTLED_USB_JUST_NOW != 0 && withTimeoutOrNull(SETTLE_MS) { hands.alive.first { !it } } != null) return false
            // off on a phone that keeps csqtt from switching it on as well (the operator, 2026-12-24): the next start asks the user for it
            val off = done and ShareHelper.SETTLED_USB != 0
            if (off) {
                hands.wirelessOff()
                debuggingPort = null
            }
            say("helper", "Помощник запущен, отладка по Wi-Fi " + when {
                off -> "больше не нужна и выключена"
                else -> "остаётся включённой"
            } + if (done and ShareHelper.SETTLED_GRANTED == 0) "; включать её сам телефон CSQTT не разрешил" else "")
            // whoever does the work is there by now, or comes
            withTimeoutOrNull(ARRIVAL_MS) { helper.first { it?.alive?.value == true } }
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
    /** The last one: Android's own virtual machine, its Linux terminal. */
    private val OTHER_SHARES = listOf("usb", "rndis", "ncm", "bt-pan", "eth", "avf_tap")
    private const val START_MS = 25_000L
    private const val CABLE_ON_MS = 5_000L
    private const val CABLE_NEWS_MS = 60_000L
    private const val USB_STATE = "android.hardware.usb.action.USB_STATE"
    private const val NETWORK_MS = 10_000L
    private const val OTHER_WAY_MS = 5_000L
    private const val LEADS_AWAY_MS = 700L
    private const val LOOK_MS = 100L
    private const val PUT_BACK_MS = 1_000L
    private const val ANSWER_MS = 30_000L
    private const val SWITCH_MS = 2_000L
    private const val AGAIN_AFTER_MS = 3_000L
    private const val AGAIN_EVERY_MS = 10 * 60_000L
    private const val OWN_LIVES_MS = 60_000L
    private const val HAND_OVER_MS = 8_000L
    private const val ARRIVAL_MS = 20_000L
    private const val TAKE_MS = 25_000L
    private const val SETTLE_MS = 5_000L
    private const val AWAKE_MS = 30_000L
    private const val LEFT_MS = 5_000L
    private const val OTHERS_LEAVE_MS = 2_500L
    private const val JUST_PAIRED_MS = 15_000L
}

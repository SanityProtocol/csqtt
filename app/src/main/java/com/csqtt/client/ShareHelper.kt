package com.csqtt.client

import android.annotation.SuppressLint
import android.content.AttributionSource
import android.content.ComponentName
import android.content.Context
import android.content.ContextWrapper
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkRequest
import android.net.NetworkSpecifier
import android.net.wifi.SoftApConfiguration
import android.os.Binder
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Parcel
import android.os.ParcelFileDescriptor
import android.os.Process
import android.util.Log
import android.util.SparseIntArray
import java.lang.reflect.InvocationHandler
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import java.net.InetAddress
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.function.Supplier

/**
 * «Раздать VPN» (plan CSQTT-VPN-SHARING §9, card p3-share-helper): the process with the debugging shell's rights, started
 * from our APK by the core's `-adb` job. It does what an app may not — a network of our own for the hotspot to go out
 * through, the hotspot's start and stop — on csqtt's word ([IShareHelper]), and decides one thing alone: csqtt died, so
 * the hotspot goes off. The class' name is a constant in the core and kept in proguard-rules.pro.
 *
 * The calls hidden from apps are reached by reflection; a process of the shell's is not held to the hidden-API list.
 * None of the app's own state exists here: no Application, no store, no log but logcat's.
 *
 * The same runs once more as csqtt's own child, of csqtt's uid, by the rights the shell's process lends it
 * ([IShareHelper.lend]). The phone ends whatever its debugging started as the mode of a cable changes, and that child lives on: where
 * the loan is given it does the work, and the shell's process only watches over csqtt's death.
 */
object ShareHelper {
    const val ADDRESS = "192.0.2.1"
    private val RESOLVERS = listOf("192.0.2.2", "192.0.2.3")

    const val SETTLED_GRANTED = 1
    const val SETTLED_USB = 2
    /** USB debugging was off and is on now: a Samsung starts its debugging over, which takes this process with it. */
    const val SETTLED_USB_JUST_NOW = 4

    private const val TAG = "csqtt_share"

    @JvmStatic
    fun main(args: Array<String>) {
        try {
            val own = Process.myUid() != Process.SHELL_UID
            // the debugging of some phones is root's
            check(!own || Process.isApplicationUid(Process.myUid())) { "uid ${Process.myUid()}" }
            @Suppress("DEPRECATION")
            Looper.prepareMainLooper()
            val system = systemContext()
            if (own) check(isLent(system)) { "not lent" }
            Helper(system, own).begin()
            Looper.loop()
        } catch (error: Throwable) {
            Log.e(TAG, "start", cause(error))
        }
        Runtime.getRuntime().halt(1)
    }

    /** Android takes the loan back with no word of it where csqtt's screen stood still for seconds. */
    private fun isLent(system: Context) = LOAN.all { system.checkPermission(it, Process.myPid(), Process.myUid()) == PackageManager.PERMISSION_GRANTED }

    private fun systemContext(): Context {
        val type = Class.forName("android.app.ActivityThread")
        val thread = type.getMethod("systemMain").invoke(null)
        return type.getMethod("getSystemContext").invoke(thread) as Context
    }

    private fun cause(error: Throwable): Throwable =
        if (error is InvocationTargetException) error.targetException ?: error else error

    /** A method by its name and parameters, public or not. */
    private fun Any.hidden(name: String, vararg types: Class<*>): Method = runCatching { javaClass.getMethod(name, *types) }
        .getOrElse { javaClass.getDeclaredMethod(name, *types) }.apply { isAccessible = true }

    /** [own]: csqtt's child; else the debugging's process. */
    private class Helper(private val system: Context, private val own: Boolean) : IShareHelper.Stub() {
        /** Android checks that the package a caller names is its own. */
        private val shell = object : ContextWrapper(system) {
            override fun getPackageName() = if (own) BuildConfig.APPLICATION_ID else SHELL_PACKAGE
            override fun getOpPackageName() = packageName
            override fun getApplicationContext(): Context = this
        }
        private val main = Handler(Looper.getMainLooper())
        private val hands = Executors.newSingleThreadExecutor()
        private val tests: Any = system.getSystemService("test_network")
        private val tethering: Any = tetheringManager()
        private val wifi: Any = system.getSystemService("wifi").also { service ->
            Class.forName("android.net.wifi.WifiManager").getDeclaredField("mContext").apply { isAccessible = true }.set(service, shell)
        }
        private val connectivity = (system.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager).also { service ->
            ConnectivityManager::class.java.getDeclaredField("mContext").apply { isAccessible = true }.set(service, shell)
        }
        private val direct = Executor { it.run() }

        // everything below under this object's lock
        private var app: IShareEvents? = null
        private var shared: Shared? = null
        /** csqtt died while it was shared: the network goes with the hotspot's «off», whether or not csqtt is back by then. */
        private var orphaned = false
        private var on = false
        /** A start was sent and no «off» since: the hotspot may come on yet. */
        private var sent = false
        private var devices = 0
        /** What is shared by a cable, as Android's types of it; a phone may have two: the older form and the newer. */
        private var cables = emptySet<Int>()
        private var way: Network? = null
        /** What is shared goes out through our network, whichever helper made it. */
        private var ours = false
        /** csqtt's own word switches the hotspot off: the sharing is over. */
        private var stopped = false
        /** To end once the hotspot is off. */
        private var leaving = false
        /** The hotspot's settings before we set 2.4 GHz. */
        private var bandBefore: SoftApConfiguration? = null

        fun begin() {
            val callback = Class.forName("android.net.TetheringManager\$TetheringEventCallback")
            tethering.hidden("registerTetheringEventCallback", Executor::class.java, callback).invoke(tethering, direct, listener(callback, ::tetheringEvent))
            // csqtt's child ends with it
            if (!own) watchApp()
            hands.execute { handOver() }
        }

        private fun service(name: String): IBinder =
            Class.forName("android.os.ServiceManager").getMethod("getService", String::class.java).invoke(null, name) as IBinder

        private fun tetheringManager(): Any {
            val service = service("tethering")
            return Class.forName("android.net.TetheringManager").getDeclaredConstructor(Context::class.java, Supplier::class.java)
                .apply { isAccessible = true }.newInstance(shell, Supplier { service })
        }

        private fun listener(type: Class<*>, event: (String, List<Any?>) -> Unit): Any =
            Proxy.newProxyInstance(type.classLoader, arrayOf(type), InvocationHandler { self, method, args ->
                when (method.name) {
                    "hashCode" -> System.identityHashCode(self)
                    "equals" -> self === args?.firstOrNull()
                    "toString" -> type.simpleName
                    else -> {
                        event(method.name, args?.toList().orEmpty())
                        null
                    }
                }
            })

        private fun type(item: Any?): Int? = item?.let {
            runCatching {
                val name = if (item.javaClass.simpleName == "TetheredClient") "getTetheringType" else "getType"
                item.hidden(name).invoke(item) as Int
            }.getOrDefault(TETHERING_WIFI)
        }

        private fun isWifi(item: Any?): Boolean = type(item) == TETHERING_WIFI

        private fun tetheringEvent(name: String, args: List<Any?>) {
            val value = args.firstOrNull()
            synchronized(this) {
                val was = on
                when (name) {
                    "onTetheredInterfacesChanged" -> {
                        on = (value as? Collection<*>).orEmpty().any(::isWifi)
                        cables = (value as? Collection<*>).orEmpty().mapNotNull(::type).filterTo(mutableSetOf()) { it in CABLES }
                        if (orphaned && !was && !on && !sent) orphanOver()
                    }
                    "onClientsChanged" -> devices = (value as? Collection<*>).orEmpty().count(::isWifi)
                    "onUpstreamChanged" -> {
                        way = value as? Network
                        @SuppressLint("WrongConstant")
                        ours = way?.let { runCatching { connectivity.getNetworkCapabilities(it) }.getOrNull()?.hasTransport(TRANSPORT_TEST) } == true
                    }
                    else -> return
                }
                if (was && !on) wentOff()
                // a start csqtt sent and did not live to see
                if (!was && on && orphaned) attempt("hotspot off") { tetheringOff() }
                tell { it.hotspot(on, devices, way) }
            }
        }

        private fun wentOff() {
            devices = 0
            sent = false
            // the phone's settings switch it off and on again as they save its name: it needs our band until the sharing ends
            if (shared == null || orphaned || stopped) bandBack()
            stopped = false
            if (orphaned) {
                cablesOff()
                orphanOver()
            } else if (app == null) {
                // the preference is the phone's one: while csqtt lives its word alone changes it
                if (shared == null && !serves()) attempt("preference off") { prefer(false) }
            // csqtt's child puts it back
            } else if (shared?.made == false) bandBefore = null
        }

        /** A computer at the cable is in our network. */
        private fun serves() = ours && cables.isNotEmpty()

        /** csqtt died: nobody is left to carry such a computer, and past the VPN it must not go in silence. */
        private fun cablesOff() {
            if (serves()) cables.forEach { type -> attempt("cable off") { tetheringOff(type) } }
        }

        /** csqtt died: once nobody is left in the network, it goes. */
        private fun orphanOver() {
            if (on || serves()) return
            release()
            attempt("preference off") { prefer(false) }
            if (leaving) Runtime.getRuntime().halt(0)
        }

        private fun bandBack() {
            // the bands alone, and only while they are as we set them: what the user saved meanwhile stands
            bandBefore?.let { before ->
                attempt("band back") {
                    val now = softAp()
                    if (isBand24(now)) {
                        save(changed(now) { it.hidden("setChannels", SparseIntArray::class.java).invoke(it, bands(before)) })
                    }
                }
            }
            bandBefore = null
        }

        private fun tell(event: (IShareEvents) -> Unit) {
            app?.let { runCatching { event(it) } }
        }

        private inline fun attempt(what: String, action: () -> Unit): Boolean = try {
            action()
            true
        } catch (error: Throwable) {
            Log.w(TAG, what, cause(error))
            false
        }

        /** csqtt's own uid alone, and an error in a form that crosses to it. */
        private inline fun <T> asked(what: String, action: () -> T): T {
            if (Binder.getCallingUid() != appUid()) throw SecurityException("csqtt only")
            val caller = clearCallingIdentity()
            // nothing works without the rights, and csqtt is to see that: another takes over
            if (own && !isLent(system)) Runtime.getRuntime().halt(1)
            try {
                return action()
            } catch (error: Throwable) {
                val real = cause(error)
                Log.w(TAG, what, real)
                throw IllegalStateException("$what: $real")
            } finally {
                restoreCallingIdentity(caller)
            }
        }

        private fun appUid(): Int = uid(BuildConfig.APPLICATION_ID)

        private fun uid(name: String): Int = runCatching { system.packageManager.getPackageUid(name, 0) }.getOrDefault(-1)

        // ---- csqtt: found, lost, found again ----

        /** Hands this process to csqtt, through a provider only the system and the shell may call ([ShareProvider]). */
        private fun handOver() {
            if (synchronized(this) { app != null }) return
            for (attempt in 1..HAND_OVERS) {
                if (attempt("hand-over") { callProvider() }) return
                Thread.sleep(1_000L * attempt)
            }
        }

        private fun activities(): Any = Class.forName("android.app.ActivityManager").getMethod("getService").invoke(null)!!

        private fun callProvider() {
            val activities = activities()
            val authority = BuildConfig.APPLICATION_ID + ShareProvider.AUTHORITY_SUFFIX
            val token = Binder()
            val holder = activities.hidden("getContentProviderExternal", String::class.java, Int::class.java, IBinder::class.java, String::class.java)
                .invoke(activities, authority, 0, token, TAG) ?: error("no provider")
            try {
                val provider = holder.javaClass.getField("provider").get(holder) ?: error("no provider")
                val source = AttributionSource.Builder(Process.myUid()).setPackageName(shell.packageName).build()
                provider.hidden("call", AttributionSource::class.java, String::class.java, String::class.java, String::class.java, Bundle::class.java)
                    .invoke(provider, source, authority, ShareProvider.METHOD, null, Bundle().apply { putBinder(ShareProvider.HELPER, this@Helper) })
            } finally {
                attempt("provider released") {
                    activities.hidden("removeContentProviderExternalAsUser", String::class.java, IBinder::class.java, Int::class.java)
                        .invoke(activities, authority, token, 0)
                }
            }
        }

        /** Android says when csqtt's uid becomes active: a csqtt that came back is handed this process again. */
        private fun watchApp() {
            val stub = Class.forName("android.app.IUidObserver\$Stub")
            val active = stub.getDeclaredField("TRANSACTION_onUidActive").apply { isAccessible = true }.getInt(null)
            val ear = object : Binder() {
                override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
                    if (code != active) return super.onTransact(code, data, reply, flags)
                    data.enforceInterface("android.app.IUidObserver")
                    if (data.readInt() == appUid()) hands.execute { handOver() }
                    return true
                }
            }
            val observer = stub.getMethod("asInterface", IBinder::class.java).invoke(null, ear)
            val activities = activities()
            activities.hidden("registerUidObserver", Class.forName("android.app.IUidObserver"), Int::class.java, Int::class.java, String::class.java)
                .invoke(activities, observer, UID_OBSERVER_ACTIVE, -1, shell.packageName)
        }

        private fun appDied(died: IShareEvents) {
            synchronized(this) {
                if (app !== died) return
                app = null
                // the network stands until the hotspot is off, with nobody reading it: no guest goes past the VPN meanwhile
                orphaned = shared != null
                // where another helper made the network it is gone with csqtt: one that is on in it goes off too
                if (sent || on && (orphaned || ours)) attempt("hotspot off") { tetheringOff() }
                // else after the hotspot: a phone may end this process at the cable's switch
                if (!orphaned) cablesOff()
                // a hotspot that never came on says no «off»
                main.postDelayed({ synchronized(this) { if (orphaned && !on) wentOff() } }, if (sent) 15_000L else 0L)
                // csqtt's child has no rights left, and no use but to hold the network from under those still in it
                if (own) {
                    leaving = true
                    if (!orphaned) Runtime.getRuntime().halt(0)
                }
            }
            if (own) return
            // csqtt removed from the phone: nothing is left to serve
            main.postDelayed({
                if (appUid() < 0) {
                    takeBack()
                    Runtime.getRuntime().halt(0)
                }
            }, 60_000L)
        }

        // ---- the calls ----

        override fun apk(): String = asked("apk") { System.getenv("CLASSPATH").orEmpty() }

        override fun attach(events: IShareEvents) = asked("attach") {
            synchronized(this) {
                app = events
                try {
                    events.asBinder().linkToDeath({ appDied(events) }, 0)
                } catch (_: android.os.RemoteException) {
                    main.post { appDied(events) }
                }
                tell { it.hotspot(on, devices, way) }
            }
        }

        /**
         * The shared network, held from all sides: csqtt and its helpers each keep its descriptor and a request for it, and
         * its lifetime is a binder of the system's own, which does not die. So whichever of them dies, the guests stay in
         * the network until the hotspot is off; when all are gone, so is the network.
         */
        private inner class Shared(val tun: ParcelFileDescriptor) : ConnectivityManager.NetworkCallback() {
            /** Android told by this process to make it: it is there, or comes. */
            @Volatile
            var made = false
            private val network = ArrayBlockingQueue<Network>(1)
            var card: ParcelFileDescriptor? = null

            override fun onAvailable(network: Network) { this.network.offer(network) }

            /**
             * Android names the network some milliseconds after it was made, and only by its name is it taken down: one let go sooner
             * stood on by csqtt's own request, and the next was waited for in vain.
             */
            fun end() {
                card?.let { card ->
                    // the newer form goes with its card; its type may stand for another's by now, as Android's Linux terminal
                    if (CARD == TETHERING_ETHERNET) attempt("card off") { tetheringOff(CARD) }
                    attempt("card") { card.close() }
                }
                val named = if (made) network.poll(NAMED_MS, TimeUnit.MILLISECONDS) else null
                named?.let { attempt("teardown") { tests.hidden("teardownTestNetwork", Network::class.java).invoke(tests, it) } }
                attempt("request") { connectivity.unregisterNetworkCallback(this) }
                attempt("descriptor") { tun.close() }
            }
        }

        private fun release() {
            shared?.end()
            shared = null
            orphaned = false
        }

        private fun ask(name: String, callback: ConnectivityManager.NetworkCallback) {
            val specifier = Class.forName("android.net.TestNetworkSpecifier").getDeclaredConstructor(String::class.java)
                .apply { isAccessible = true }.newInstance(name) as NetworkSpecifier
            @SuppressLint("WrongConstant")
            val request = NetworkRequest.Builder().clearCapabilities().addTransportType(TRANSPORT_TEST).setNetworkSpecifier(specifier).build()
            connectivity.requestNetwork(request, callback)
        }

        override fun share(mtu: Int): ParcelFileDescriptor = asked("share") {
            synchronized(this) {
                release()
                val addressType = Class.forName("android.net.LinkAddress")
                val address = addressType.getDeclaredConstructor(String::class.java).apply { isAccessible = true }.newInstance("$ADDRESS/32")
                val made = createTun(addressType, address)
                val tun = made.hidden("getFileDescriptor").invoke(made) as ParcelFileDescriptor
                val next = Shared(tun)
                try {
                    val name = made.hidden("getInterfaceName").invoke(made) as String
                    val properties = LinkProperties().apply {
                        interfaceName = name
                        setDnsServers(RESOLVERS.map(InetAddress::getByName))
                        this.mtu = mtu
                    }
                    properties.hidden("setLinkAddresses", Collection::class.java).invoke(properties, listOf(address))
                    // before the network: one nobody asks for is taken down after 5 s
                    ask(name, next)
                    next.made = true
                    tests.hidden("setupTestNetwork", LinkProperties::class.java, Boolean::class.java, IBinder::class.java)
                        .invoke(tests, properties, false, service("activity"))
                    prefer(true)
                    shared = next
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) attempt("card on") { next.card = makeCard() }
                    tun.dup()
                } catch (error: Throwable) {
                    next.end()
                    shared = null
                    throw error
                }
            }
        }

        override fun hold(network: ParcelFileDescriptor, name: String) = asked("hold") {
            synchronized(this) {
                release()
                val next = Shared(network)
                try {
                    ask(name, next)
                    shared = next
                } catch (error: Throwable) {
                    next.end()
                    throw error
                }
            }
        }

        override fun expect(band24: Boolean) = asked("expect") {
            synchronized(this) {
                sent = true
                bandBefore = if (band24) softAp().takeUnless { isBand24(it) } else null
            }
        }

        /**
         * An empty network card, «shared» with nobody but the phone itself. Android looks for the way out of a hotspot or a computer as the
         * first of them comes, and since 14 does not look again: it then knows of no network yet, is told of them one by one in an order
         * of chance, and a guest goes past the VPN wherever the phone's own comes before ours. With this one there it is awake and knows
         * them all, and takes ours. Nobody sends anything into it.
         */
        private fun makeCard(): ParcelFileDescriptor? {
            if (CARD == TETHERING_ETHERNET) {
                val ethernet = system.getSystemService("ethernet") ?: return null
                // Android shares the card that was there first: the user's own adapter is not for taking, with a network or without
                if ((ethernet.hidden("getInterfaceList").invoke(ethernet) as List<*>).any { !"$it".startsWith("testtap") }) return null
                ethernet.hidden("setIncludeTestInterfaces", Boolean::class.java).invoke(ethernet, true)
            }
            val made = tests.hidden("createTapInterface").invoke(tests)!!
            val card = made.hidden("getFileDescriptor").invoke(made) as ParcelFileDescriptor
            try {
                val answer = ArrayBlockingQueue<Int>(1)
                startTethering(CARD, made.hidden("getInterfaceName").invoke(made) as String) { answer.offer(it) }
                val code = answer.poll(CARD_MS, TimeUnit.MILLISECONDS)
                check(code == 0) { "refused: $code" }
            } catch (error: Throwable) {
                card.close()
                throw error
            }
            return card
        }

        override fun card(): ParcelFileDescriptor? = asked("card") { synchronized(this) { shared?.card?.dup() } }

        /** `createTunInterface` takes a collection on some versions and an array on others. */
        private fun createTun(addressType: Class<*>, address: Any): Any {
            val ways = tests.javaClass.methods.filter { it.name == "createTunInterface" && it.parameterTypes.size == 1 }
            ways.firstOrNull { it.parameterTypes[0] == Collection::class.java }?.let { return it.invoke(tests, listOf(address))!! }
            val array = java.lang.reflect.Array.newInstance(addressType, 1).also { java.lang.reflect.Array.set(it, 0, address) }
            return ways.first { it.parameterTypes[0].isArray }.apply { isAccessible = true }.invoke(tests, array)!!
        }

        override fun unshare() = asked("unshare") {
            synchronized(this) {
                sent = false
                // csqtt's child puts back what it changed
                if (shared?.made == false) bandBefore = null else bandBack()
                release()
                attempt("preference off") { prefer(false) }
                Unit
            }
        }

        private fun prefer(testNetworks: Boolean) {
            tethering.hidden("setPreferTestNetworks", Boolean::class.java).invoke(tethering, testNetworks)
        }

        override fun start(band24: Boolean) = asked("start") {
            synchronized(this) {
                sent = true
                stopped = false
            }
            val called = attempt("hotspot on") {
                if (band24) synchronized(this) {
                    val now = softAp()
                    if (save(changed(now) { it.hidden("setBand", Int::class.java).invoke(it, BAND_2GHZ) }) && bandBefore == null) bandBefore = now
                }
                startTethering(TETHERING_WIFI) { code -> synchronized(this) { tell { it.started(code) } } }
            }
            if (!called) synchronized(this) { tell { it.started(-1) } }
        }

        override fun stop() = asked("stop") {
            synchronized(this) {
                stopped = true
                // the user switched it off before csqtt: no «off» comes any more
                if (!on && !sent) bandBack()
            }
            tetheringOff()
        }

        override fun accessPoint(): Int = asked("access point") { runCatching { wifi.hidden("getWifiApState").invoke(wifi) as Int }.getOrDefault(-1) }

        private fun tetheringOff(type: Int = TETHERING_WIFI) {
            tethering.hidden("stopTethering", Int::class.java).invoke(tethering, type)
        }

        override fun cable(name: String, shared: Boolean): Boolean = asked("cable") {
            CABLE_NAMES.any(name::startsWith) &&
                tethering.hidden(if (shared) "tether" else "untether", String::class.java).invoke(tethering, name) == 0
        }

        override fun cableOn(): Boolean = asked("cable on") {
            val answer = ArrayBlockingQueue<Boolean>(1)
            startTethering(TETHERING_USB) { answer.offer(it == 0) }
            answer.poll(CABLE_ON_S, TimeUnit.SECONDS) == true
        }

        override fun cableAgain(): Boolean = asked("cable again") {
            val types = synchronized(this) { cables }
            if (!own || types.isEmpty()) return@asked false
            val answer = ArrayBlockingQueue<Boolean>(1)
            tetheringOff(types.first())
            // from here on the computer has no internet, whatever the phone says
            attempt("cable on again") {
                startTethering(types.first()) { answer.offer(it == 0) }
                answer.poll(CABLE_ON_S, TimeUnit.SECONDS)
            }
            true
        }

        /** [card]: the interface to share, and with the phone alone. [answer]: 0, or Android's TETHER_ERROR code. */
        private fun startTethering(type: Int, card: String? = null, answer: (Int) -> Unit) {
            val builder = Class.forName("android.net.TetheringManager\$TetheringRequest\$Builder").getConstructor(Int::class.java).newInstance(type)
            builder.hidden("setShouldShowEntitlementUi", Boolean::class.java).invoke(builder, false)
            if (card != null && type == TETHERING_VIRTUAL) builder.hidden("setInterfaceName", String::class.java).invoke(builder, card)
            val request = builder.hidden("build").invoke(builder)!!
            // the builder takes this for some types alone
            if (card != null) request.hidden("getParcel").invoke(request)!!.let { it.javaClass.getField("connectivityScope").setInt(it, SCOPE_LOCAL) }
            val callback = Class.forName("android.net.TetheringManager\$StartTetheringCallback")
            val told = listener(callback) { name, args ->
                when (name) {
                    "onTetheringStarted" -> answer(0)
                    "onTetheringFailed" -> answer((args.firstOrNull() as? Int) ?: -1)
                }
            }
            tethering.hidden("startTethering", request.javaClass, Executor::class.java, callback).invoke(tethering, request, direct, told)
        }

        private fun softAp(): SoftApConfiguration = wifi.hidden("getSoftApConfiguration").invoke(wifi) as SoftApConfiguration

        private fun save(config: SoftApConfiguration): Boolean =
            wifi.hidden("setSoftApConfiguration", SoftApConfiguration::class.java).invoke(wifi, config) == true

        /** Each band with its channel, 0 where Android picks it. */
        private fun bands(config: SoftApConfiguration): SparseIntArray = config.hidden("getChannels").invoke(config) as SparseIntArray

        private fun isBand24(config: SoftApConfiguration) = bands(config).let { it.size() == 1 && it.keyAt(0) == BAND_2GHZ }

        private fun changed(config: SoftApConfiguration, change: (Any) -> Unit): SoftApConfiguration {
            val type = Class.forName("android.net.wifi.SoftApConfiguration\$Builder")
            val builder = type.getConstructor(SoftApConfiguration::class.java).newInstance(config)
            change(builder)
            return builder.hidden("build").invoke(builder) as SoftApConfiguration
        }

        override fun name(): Array<String>? = asked("name") {
            @Suppress("DEPRECATION")
            softAp().let { config -> config.ssid?.let { arrayOf(it, config.passphrase.orEmpty()) } }
        }

        override fun lend(install: Boolean): Int = asked("lend") {
            // while the loan lasts Android asks the debugging's own user about csqtt's VPN too, which may have none: no VPN would start.
            // By uid, or the phone's list of VPN apps shows «Shell». Never before the user allowed csqtt itself a VPN.
            if (!mayVpn(BuildConfig.APPLICATION_ID)) return@asked LENT_NOT
            run("appops", "set", "--uid", SHELL_PACKAGE, VPN_RIGHT, "allow")
            if (!mayVpn(SHELL_PACKAGE)) return@asked LENT_NOT
            if (uid(LOAN_PACKAGE) < 0 && !(install && installLoan())) return@asked LENT_REFUSED
            val activities = activities()
            val loan = ComponentName(LOAN_PACKAGE, ShareLoan::class.java.name)
            // Android asks for a connection of the debugging's own; nobody ever uses it
            val connection = Class.forName("android.app.UiAutomationConnection").getConstructor().newInstance()
            val started = activities.javaClass.methods.first { it.name == "startInstrumentation" }
                .invoke(activities, loan, null, INSTRUMENT_NO_RESTART, Bundle(), null, connection, 0, null)
            if (started != true) return@asked LENT_NOT
            activities.hidden("startDelegateShellPermissionIdentity", Int::class.java, Array<String>::class.java).invoke(activities, appUid(), LOAN)
            LENT
        }

        /** The package the loan goes by: no code, no icon, no rights. */
        private fun installLoan(): Boolean {
            val apk = ShareHelper::class.java.classLoader?.getResourceAsStream("assets/$LOAN_PACKAGE.apk")?.use { it.readBytes() } ?: return false
            return attempt("loan's package") { run("pm", "install", "--user", "0", "-S", apk.size.toString(), input = apk) } && uid(LOAN_PACKAGE) >= 0
        }

        private fun mayVpn(name: String) = run("appops", "get", name, VPN_RIGHT).contains("$VPN_RIGHT: allow")

        // ---- the phone's debugging ----

        override fun settle(): Int = asked("settle") {
            attempt("grant") { run("pm", "grant", "--user", "0", BuildConfig.APPLICATION_ID, android.Manifest.permission.WRITE_SECURE_SETTINGS) }
            attempt("expiry off") { run("settings", "put", "global", EXPIRY, "0") }
            val wasOn = usbDebugging()
            if (!wasOn) attempt("usb debugging") { run("settings", "put", "global", USB_DEBUGGING, "1") }
            val granted = system.packageManager.checkPermission(android.Manifest.permission.WRITE_SECURE_SETTINGS, BuildConfig.APPLICATION_ID) ==
                android.content.pm.PackageManager.PERMISSION_GRANTED
            (if (granted) SETTLED_GRANTED else 0) or
                (if (usbDebugging()) SETTLED_USB else 0) or (if (wasOn) 0 else SETTLED_USB_JUST_NOW)
        }

        private fun usbDebugging(): Boolean = runCatching { run("settings", "get", "global", USB_DEBUGGING) }.getOrNull() == "1"

        override fun wirelessOff() = asked("wireless off") {
            if (usbDebugging()) run("settings", "put", "global", WIRELESS_DEBUGGING, "0")
            Unit
        }

        override fun forget() = asked("forget") {
            takeBack()
            end()
        }

        /** What [settle] and [lend] changed on the phone; the loan itself is over by then. */
        private fun takeBack() {
            if (uid(LOAN_PACKAGE) >= 0) attempt("loan's package") { run("pm", "uninstall", "--user", "0", LOAN_PACKAGE) }
            attempt("vpn right back") { run("appops", "set", "--uid", SHELL_PACKAGE, VPN_RIGHT, "default") }
            attempt("expiry back") { run("settings", "delete", "global", EXPIRY) }
        }

        /** One of the fixed commands above, its output. */
        private fun run(vararg command: String, input: ByteArray = byteArrayOf()): String {
            val process = ProcessBuilder(*command).redirectErrorStream(true).start()
            // a phone that asks the user about an installation is not waited for
            val late = Runnable { process.destroy() }.also { main.postDelayed(it, COMMAND_MS) }
            try {
                process.outputStream.use { it.write(input) }
                val text = process.inputStream.bufferedReader().readText().trim()
                check(process.waitFor() == 0) { "${command.joinToString(" ")}: $text" }
                return text
            } finally {
                main.removeCallbacks(late)
            }
        }

        override fun succeed() = asked("succeed") {
            val apk = system.packageManager.getApplicationInfo(BuildConfig.APPLICATION_ID, 0).sourceDir
            val nothing = java.io.File("/dev/null")
            ProcessBuilder("/system/bin/setsid", "/system/bin/app_process", "/system/bin", "--nice-name=csqtt_share", ShareHelper::class.java.name)
                .redirectInput(nothing).redirectOutput(nothing).redirectError(nothing)
                .apply { environment()["CLASSPATH"] = apk }
                .start()
            Unit
        }

        override fun quit() = asked("quit") { end() }

        private fun end() {
            // the preference is one for the whole phone: another helper may have set it, and a hotspot that is on needs it
            synchronized(this) {
                // csqtt died while it shared and is back with a newer helper, the hotspot's «off» still on its way: without this
                // process its guests would go past the VPN
                leaving = orphaned && (on || serves())
                if (leaving) return
                if (shared?.made == true && !on && !serves()) attempt("preference off") { prefer(false) }
            }
            // after this call's answer is on its way
            main.postDelayed({ Runtime.getRuntime().halt(0) }, 200L)
        }
    }

    /** [IShareHelper.lend]: done; not now; or the phone has not installed the package it goes by. */
    const val LENT = 0
    const val LENT_NOT = 1
    const val LENT_REFUSED = 2

    /** What csqtt's child works by: its own network, the preference for it, the hotspot and «USB-модем», and csqtt's provider. */
    private val LOAN = arrayOf(
        "android.permission.MANAGE_TEST_NETWORKS", "android.permission.CONNECTIVITY_USE_RESTRICTED_NETWORKS", "android.permission.NETWORK_SETTINGS",
        "android.permission.TETHER_PRIVILEGED", "android.permission.ACCESS_CONTENT_PROVIDERS_EXTERNALLY",
    )
    private const val LOAN_PACKAGE = BuildConfig.APPLICATION_ID + ".loan"
    private const val INSTRUMENT_NO_RESTART = 1 shl 3
    /** Less than a start waits for its helper: a phone that looks at the installation longer finishes it, and the next run finds it there. */
    private const val COMMAND_MS = 15_000L
    private const val TETHERING_WIFI = 0
    private const val TETHERING_USB = 1
    /** USB in the older form and in the newer, NCM. */
    private val CABLES = setOf(TETHERING_USB, 4)
    /** An interface a cable is shared on. */
    val CABLE_NAMES = listOf("usb", "rndis", "ncm")
    private const val TETHERING_ETHERNET = 5
    private const val TETHERING_VIRTUAL = 7
    /** How Android shares a card that is there in name alone: as a virtual machine's, where its tethering, updated apart from Android itself, knows how. */
    private val CARD by lazy {
        val builder = Class.forName("android.net.TetheringManager\$TetheringRequest\$Builder")
        if (builder.methods.any { it.name == "setInterfaceName" }) TETHERING_VIRTUAL else TETHERING_ETHERNET
    }
    private const val SCOPE_LOCAL = 2
    private const val CABLE_ON_S = 10L
    private const val NAMED_MS = 1_000L
    private const val CARD_MS = 2_000L
    private const val TRANSPORT_TEST = 7
    private const val BAND_2GHZ = 1
    private const val UID_OBSERVER_ACTIVE = 1 shl 3
    private const val HAND_OVERS = 5
    private const val USB_DEBUGGING = "adb_enabled"
    private const val WIRELESS_DEBUGGING = "adb_wifi_enabled"
    private const val EXPIRY = "adb_allowed_connection_time"
    private const val SHELL_PACKAGE = "com.android.shell"
    private const val VPN_RIGHT = "ACTIVATE_VPN"
}

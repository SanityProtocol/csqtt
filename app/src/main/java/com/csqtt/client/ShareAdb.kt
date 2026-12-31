package com.csqtt.client

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.io.DataInputStream
import java.io.File
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.resume

/*
 * «Раздать VPN»: the phone's own Wireless debugging, from the app's side (card p3-share-helper). The protocol is the
 * core's (rust-client adb.rs, one job a process); here are the two ports, which Android announces on the local network and
 * makes anew each time, and what a job's answer means for the helper's start.
 */

/** A job's answer. [key]: a pairing's, never to be logged; [why]: the core's words for a failure that has no name. */
internal class AdbAnswer(val result: Result, val key: String? = null, val why: String? = null) {
    enum class Result(val word: String) {
        Done("done"),
        WrongCode("wrong_code"),
        Closed("closed"),
        NotPaired("not_paired"),
        Refused("refused"),
        WrongPort("wrong_port"),
        NoAnswer("no_answer"),
        Failed("failed"),
    }

    companion object {
        private val prefix = CsqttConstants.General.CSQTT_EVENT_PREFIX + "ADB|"

        /** The answer in one line of the core's output; null: another line. */
        fun of(line: String): AdbAnswer? {
            if (!line.startsWith(prefix)) return null
            return runCatching {
                val json = JSONObject(line.removePrefix(prefix))
                val result = Result.entries.firstOrNull { it.word == json.getString("result") } ?: Result.Failed
                AdbAnswer(result, json.optString("key").takeIf(String::isNotEmpty), json.optString("why").takeIf(String::isNotEmpty))
            }.getOrNull()
        }
    }
}

internal object ShareAdb {
    const val PAIRING = "_adb-tls-pairing._tcp"
    const val CONNECT = "_adb-tls-connect._tcp"

    fun pairJob(port: Int, code: String): JSONObject =
        JSONObject().put("job", "pair").put("address", "127.0.0.1:$port").put("code", code)

    fun startJob(port: Int, key: String, apk: String): JSONObject =
        JSONObject().put("job", "start").put("address", "127.0.0.1:$port").put("key", key).put("apk", apk)

    /** The core's `-adb` one-shot: the job goes in on stdin, never in an argument. A process with no answer failed. */
    suspend fun run(context: Context, job: JSONObject): AdbAnswer = withContext(Dispatchers.IO) {
        val native = context.applicationInfo.nativeLibraryDir
        val process = runCatching {
            ProcessBuilder(File(native, CsqttConstants.Tunnel.BINARY_NAME).absolutePath, "-adb")
                .directory(context.filesDir)
                .redirectErrorStream(true)
                .apply {
                    environment()["LD_LIBRARY_PATH"] = native
                    environment()[CsqttConstants.Tunnel.PROCESS_ENV_EVENTS] = "1"
                }
                .start()
        }.getOrElse { return@withContext AdbAnswer(AdbAnswer.Result.Failed, why = it.message ?: it.javaClass.simpleName) }
        val watchdog = launch {
            try {
                delay(JOB_MS)
            } finally {
                process.destroyForcibly()
            }
        }
        try {
            runCatching { process.outputStream.use { it.write("ADB_JOB:$job\n".toByteArray(Charsets.UTF_8)) } }
            val answer = runCatching {
                process.inputStream.bufferedReader(Charsets.UTF_8).useLines { lines -> lines.firstNotNullOfOrNull(AdbAnswer::of) }
            }.getOrNull()
            runCatching { process.waitFor(1, TimeUnit.SECONDS) }
            answer ?: AdbAnswer(AdbAnswer.Result.Failed, why = "нет ответа ядра")
        } finally {
            watchdog.cancel()
        }
    }

    /** What a search for the debugging's port saw, for «Логи». */
    class Seen {
        /** Announced by this phone, and by another one of the network. */
        val ours = AtomicInteger()
        val foreign = AtomicInteger()
        /** Taken by somebody on this phone: the most in one look at its ports. */
        val taken = AtomicInteger()
        /** The port came of such a look and not of an announcement. */
        val unannounced = AtomicBoolean()

        override fun toString() = "объявлений этого телефона ${ours.get()}, чужих ${foreign.get()}, занятых портов ${taken.get()}"
    }

    /**
     * The port this phone's debugging takes csqtt at; null: none in time. It is announced once, as the debugging is
     * switched on, and Android 13 drops what is announced 10 s after the last search by anyone: found no more, though it is
     * open. A debugging started over, as USB debugging's switch does on a Samsung, may not be announced anew either. So after
     * [QUIET_MS] the phone's own ports are looked at as well. Either way a port is one that answers as it does.
     */
    suspend fun connectPort(context: Context, seen: Seen, within: Long = PORT_MS): Int? = debuggingPort(ports(context, CONNECT, seen), seen, within = within)

    internal suspend fun debuggingPort(
        announced: Flow<Int>, seen: Seen, among: IntRange = OWN_PORTS, within: Long = PORT_MS, isTaken: (Int) -> Boolean = ::taken,
    ): Int? = withTimeoutOrNull(within) {
        channelFlow {
            fun ask(port: Int, announced: Boolean) = launch(Dispatchers.IO) {
                if (!greets(port)) return@launch
                if (!announced) seen.unannounced.set(true)
                send(port)
            }
            launch { announced.collect { ask(it, announced = true) } }
            launch(Dispatchers.IO) {
                while (true) {
                    delay(QUIET_MS)
                    val count = AtomicInteger()
                    // one by one it takes a Galaxy S20 8 s on the cores it gives an app behind another: too long for [PORT_MS]
                    coroutineScope {
                        repeat(LOOKERS) { first ->
                            launch {
                                for (port in among.first + first..among.last step LOOKERS) {
                                    ensureActive()
                                    if (!isTaken(port)) continue
                                    seen.taken.accumulateAndGet(count.incrementAndGet()) { most, now -> maxOf(most, now) }
                                    ask(port, announced = false)
                                }
                            }
                        }
                    }
                }
            }
        }.firstOrNull()
    }

    /** The debugging's port asks for TLS on the protocol's first message; whoever else listens here does not. */
    private fun greets(port: Int): Boolean = runCatching {
        Socket().use {
            it.connect(InetSocketAddress(HERE, port), GREET_MS)
            it.soTimeout = GREET_MS
            it.getOutputStream().write(GREETING)
            DataInputStream(it.getInputStream()).readInt() == STLS
        }
    }.getOrDefault(false)

    /** CNXN, the version, the largest message, the data's length and sum, the command's complement; the data. */
    private val GREETING: ByteArray = "host::".toByteArray().let { data ->
        ByteBuffer.allocate(24 + data.size + 1).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(CNXN).putInt(0x01000001).putInt(1 shl 20).putInt(data.size + 1).putInt(data.sumOf { it.toInt() }).putInt(CNXN.inv())
            .put(data).array()
    }

    /**
     * The ports this phone's debugging announces as [type], each as it is found; ends where Android does not let the app
     * look. Another phone on the same network announces its own: only this one's addresses count, and a port something
     * listens on (Android goes on announcing an old one for a while).
     */
    fun ports(context: Context, type: String, seen: Seen = Seen()): Flow<Int> = callbackFlow {
        // without the permission Android 17 does not refuse: it comes up with a window of its own to pick a device in
        val nsd = context.getSystemService(NsdManager::class.java)?.takeIf { ShareManager.nearbyGranted(context) }
        val found = Channel<NsdServiceInfo>(Channel.UNLIMITED)
        val listener = object : NsdManager.DiscoveryListener {
            override fun onServiceFound(info: NsdServiceInfo) { found.trySend(info) }
            override fun onServiceLost(info: NsdServiceInfo) {}
            override fun onDiscoveryStarted(type: String) {}
            override fun onDiscoveryStopped(type: String) {}
            override fun onStartDiscoveryFailed(type: String, error: Int) { close() }
            override fun onStopDiscoveryFailed(type: String, error: Int) {}
        }
        if (nsd == null || runCatching { nsd.discoverServices(type, NsdManager.PROTOCOL_DNS_SD, listener) }.isFailure) {
            close()
        } else {
            launch(Dispatchers.IO) {
                for (info in found) {
                    val resolved = resolve(nsd, info) ?: continue
                    @Suppress("DEPRECATION")
                    val host = resolved.host ?: continue
                    if (!isOurs(host)) seen.foreign.incrementAndGet()
                    else {
                        seen.ours.incrementAndGet()
                        if (taken(resolved.port)) send(resolved.port)
                    }
                }
            }
        }
        awaitClose { runCatching { nsd?.stopServiceDiscovery(listener) } }
    }

    /** Android resolves one service at a time on some versions: a busy one is asked again. */
    private suspend fun resolve(nsd: NsdManager, info: NsdServiceInfo): NsdServiceInfo? {
        repeat(10) {
            val (resolved, error) = suspendCancellableCoroutine<Pair<NsdServiceInfo?, Int>> { waiting ->
                val listener = object : NsdManager.ResolveListener {
                    override fun onServiceResolved(info: NsdServiceInfo) { if (waiting.isActive) waiting.resume(info to 0) }
                    override fun onResolveFailed(info: NsdServiceInfo, error: Int) { if (waiting.isActive) waiting.resume(null to error) }
                }
                @Suppress("DEPRECATION")
                runCatching { nsd.resolveService(info, listener) }.onFailure { if (waiting.isActive) waiting.resume(null to -1) }
            }
            if (resolved != null || error != NsdManager.FAILURE_ALREADY_ACTIVE) return resolved
            delay(200)
        }
        return null
    }

    private fun isOurs(host: InetAddress): Boolean = runCatching {
        NetworkInterface.getNetworkInterfaces().asSequence().any { card -> card.inetAddresses.asSequence().any { it == host } }
    }.getOrDefault(false)

    /** A port that cannot be taken is taken: no connection is made to a pairing window, which counts them. */
    internal fun taken(port: Int): Boolean = runCatching { Socket().use { it.bind(InetSocketAddress(HERE, port)) } }.isFailure

    private val HERE = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))
    private const val CNXN = 0x4e584e43
    /** «STLS», as it is read off the wire. */
    private const val STLS = 0x53544c53

    /** The debugging takes any free port, and the system gives those from 32768 on. */
    private val OWN_PORTS = 30_000..65_535

    // the core gives a job 15 s, and as long again for the job to be handed over
    private const val JOB_MS = 25_000L
    const val PORT_MS = 10_000L
    private const val QUIET_MS = 2_000L
    private const val LOOKERS = 4
    private const val GREET_MS = 1_000
}

/** Switches debugging on; true: it was off before, so csqtt switches it off again. Asked first: up to Android 16 the switch is the answer. */
internal inline fun switchOn(isOn: () -> Boolean, write: () -> Boolean): Boolean? {
    val was = isOn()
    return if (write()) !was else null
}

/** What the helper's start needs of the phone; the tests put a fake here. */
internal interface ShareStartWorld {
    /** The pairing's key; null: never paired. */
    suspend fun key(): String?
    suspend fun dropKey()
    /** Somebody is there: to answer the phone, and to type a code. */
    val attended: Boolean
    /** The pairing was made a moment ago: the phone may not have written it down yet. */
    fun justPaired(): Boolean
    fun onWifi(): Boolean
    /** Whether Wireless debugging is on, by the phone's own word. */
    fun debugging(): Told
    /** Switches Wireless debugging on, where csqtt was given the right to, and waits for what the user answers Android; otherwise nothing. */
    suspend fun wirelessOn()
    /** No helper came of it: off again, if [wirelessOn] switched it on. */
    fun wirelessBack()
    /** The port the debugging takes csqtt at; null: none, or it is off. */
    suspend fun connectPort(): Int?
    suspend fun start(port: Int, key: String): AdbAnswer
    /** The helper started just now handed itself over. */
    suspend fun arrived(): Boolean
    /** The helper sets the phone's debugging up; false: that took its life, as USB debugging's switch does on a Samsung. */
    suspend fun settled(): Boolean
    suspend fun pause(ms: Long)
}

/** The helper's start: null when it lives, else what stands in the way. */
internal suspend fun startShareHelper(world: ShareStartWorld): ShareEnd? {
    var stays = false
    try {
        // where the phone forgot csqtt the debugging is needed for the code, which is asked for next
        return tryShareHelper(world).also { stays = it == null || it == ShareEnd.NotSetUp && world.attended }
    } finally {
        if (!stays) world.wirelessBack()
    }
}

private suspend fun tryShareHelper(world: ShareStartWorld): ShareEnd? {
    val key = world.key() ?: return ShareEnd.NotSetUp
    var failure = ShareEnd.HelperFailed
    repeat(START_TRIES) {
        // before each try: it may be lost meanwhile, and the debugging is not switched on over mobile data
        if (!world.onWifi()) return ShareEnd.NeedsWifi
        world.wirelessOn()
        val port = world.connectPort() ?: return when {
            !world.onWifi() -> ShareEnd.NeedsWifi
            else -> when (world.debugging()) {
                Told.Off -> ShareEnd.NeedsDebugging
                Told.Unknown -> ShareEnd.DebuggingUnseen
                Told.On -> ShareEnd.NoPort
            }
        }
        when (world.start(port, key).result) {
            AdbAnswer.Result.Done -> {
                if (!world.arrived()) return ShareEnd.HelperFailed
                if (world.settled()) return null
            }
            AdbAnswer.Result.NotPaired -> if (world.justPaired()) world.pause(2_000L) else {
                // the phone forgot csqtt: the pairing is made again
                world.dropKey()
                return ShareEnd.NotSetUp
            }
            AdbAnswer.Result.Failed -> return ShareEnd.HelperFailed
            // the debugging is starting again (another port), or makes its own key after a reboot
            else -> {
                failure = ShareEnd.NoAnswer
                world.pause(1_000L)
            }
        }
    }
    return failure
}

private const val START_TRIES = 4

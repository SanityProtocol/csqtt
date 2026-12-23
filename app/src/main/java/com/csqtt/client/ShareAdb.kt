package com.csqtt.client

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.util.concurrent.TimeUnit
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

    /**
     * The ports this phone's debugging announces as [type], each as it is found; ends where Android does not let the app
     * look. Another phone on the same network announces its own: only this one's addresses count, and a port something
     * listens on (Android goes on announcing an old one for a while).
     */
    fun ports(context: Context, type: String): Flow<Int> = callbackFlow {
        val nsd = context.getSystemService(NsdManager::class.java)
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
                    if (isOurs(host) && listens(resolved.port)) send(resolved.port)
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
    private fun listens(port: Int): Boolean = runCatching {
        ServerSocket().use {
            it.reuseAddress = false
            it.bind(InetSocketAddress("127.0.0.1", port))
        }
    }.isFailure

    // the core gives a job 15 s, and as long again for the job to be handed over
    private const val JOB_MS = 25_000L
}

/** What the helper's start needs of the phone; the tests put a fake here. */
internal interface ShareStartWorld {
    /** The pairing's key; null: never paired. */
    suspend fun key(): String?
    suspend fun dropKey()
    /** The pairing was made a moment ago: the phone may not have written it down yet. */
    fun justPaired(): Boolean
    fun onWifi(): Boolean
    /** Switches Wireless debugging on, where csqtt was given the right to; otherwise nothing. */
    fun wirelessOn()
    /** No helper came of it: off again, if [wirelessOn] switched it on. */
    fun wirelessBack()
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
    var lives = false
    try {
        return tryShareHelper(world).also { lives = it == null }
    } finally {
        if (!lives) world.wirelessBack()
    }
}

private suspend fun tryShareHelper(world: ShareStartWorld): ShareEnd? {
    val key = world.key() ?: return ShareEnd.NotSetUp
    if (!world.onWifi()) return ShareEnd.NeedsWifi
    var failure = ShareEnd.HelperFailed
    repeat(START_TRIES) {
        world.wirelessOn()
        val port = world.connectPort() ?: return if (world.onWifi()) ShareEnd.NeedsDebugging else ShareEnd.NeedsWifi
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
                failure = ShareEnd.NeedsDebugging
                world.pause(1_000L)
            }
        }
    }
    return failure
}

private const val START_TRIES = 4

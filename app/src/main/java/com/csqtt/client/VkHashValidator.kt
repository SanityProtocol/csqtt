package com.csqtt.client

import android.content.Context
import android.util.Base64
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.util.concurrent.TimeUnit

enum class VkHashValidationStatus(val wireValue: String) {
    Valid("valid"),
    Invalid("invalid");

    companion object {
        fun fromWire(value: String): VkHashValidationStatus? = entries.firstOrNull {
            it.wireValue == value
        }
    }
}

object VkHashValidationCodec {
    fun decode(value: String): Map<String, VkHashValidationStatus> = runCatching {
        val json = JSONObject(value)
        buildMap {
            val keys = json.keys()
            while (keys.hasNext()) {
                val hash = keys.next()
                VkHashValidationStatus.fromWire(json.optString(hash))?.let { put(hash, it) }
            }
        }
    }.getOrDefault(emptyMap())

    fun encode(results: Map<String, VkHashValidationStatus>): String {
        val json = JSONObject()
        results.toSortedMap().forEach { (hash, status) -> json.put(hash, status.wireValue) }
        return json.toString()
    }

    fun pending(
        hashes: List<String>,
        results: Map<String, VkHashValidationStatus>,
    ): List<String> = hashes
        .filter { it.length >= 16 }
        .distinct()
        .filterNot(results::containsKey)

    fun active(
        hashes: List<String>,
        results: Map<String, VkHashValidationStatus>,
    ): List<String> = hashes
        .map(String::trim)
        .filter { it.length >= 16 }
        .distinct()
        .filter { results[it] != VkHashValidationStatus.Invalid }

    fun invalidate(
        results: Map<String, VkHashValidationStatus>,
        previousHash: String,
    ): Map<String, VkHashValidationStatus> = results - previousHash
}

object VkHashValidator {
    private const val OUTPUT_PREFIX = "HASH_CHECK:"

    suspend fun check(
        context: Context,
        hashes: List<String>,
        fingerprint: String,
        clientIds: String,
    ): Map<String, VkHashValidationStatus> = withContext(Dispatchers.IO) {
        if (hashes.isEmpty()) return@withContext emptyMap()
        val binary = File(
            context.applicationInfo.nativeLibraryDir,
            CsqttConstants.Tunnel.BINARY_NAME,
        )
        if (!binary.isFile) return@withContext emptyMap()
        // the check reads each link with a VK account (plan VK-ACCOUNT-ENTRY §3.8): VK lets no guest ask of a call any
        // more — the one the tunnel is connected on while it is on, else the phone's selected one ([hashCheckAccount]).
        // A mint with no answer asks with the last token held, as a start does; with no account there is nothing to ask
        // with, and every hash stays unchecked
        val store = SettingsStore(context)
        val connected = TunnelManager.getCurrentParams()?.vkAccount
            ?.takeIf { TunnelManager.running.value || TunnelManager.starting.value || TunnelManager.reconnecting.value }
        val key = runCatching {
            hashCheckAccount(connected, store.vkAccounts.first().map { it.key }, store.vkSelectedAccount.first())
        }.getOrNull() ?: return@withContext emptyMap()
        val token = when (val fresh = runCatching { store.freshVkToken(key) }.getOrNull()) {
            is SettingsStore.FreshToken.Minted -> fresh.token
            is SettingsStore.FreshToken.Held -> fresh.token
            is SettingsStore.FreshToken.Unavailable -> store.vkAccountToken(key).ifBlank { return@withContext emptyMap() }
            else -> return@withContext emptyMap()
        }
        val deviceKey = runCatching { store.deviceKey() }.getOrDefault("")
        val bootstrap = JSONObject().put("token", token).put("device_id", runCatching { store.vkDeviceId() }.getOrDefault("")).toString()
        val command = buildCommand(binary.absolutePath, fingerprint, clientIds)
        val process = runCatching {
            ProcessBuilder(command)
                .directory(context.filesDir)
                .redirectErrorStream(true)
                .apply {
                    environment()["LD_LIBRARY_PATH"] = context.applicationInfo.nativeLibraryDir
                    // the install key too, so the check names the install's browser version, as its runs do
                    environment().putAll(coreSecretEnv("", hashes, deviceKey))
                    environment().putAll(coreLocaleEnv(android.os.LocaleList.getDefault().toLanguageTags()))
                }
                .start()
        }.getOrNull() ?: return@withContext emptyMap()
        runCatching {
            process.outputStream.use {
                it.write("VK_JS_BOOTSTRAP:${Base64.encodeToString(bootstrap.toByteArray(Charsets.UTF_8), Base64.NO_WRAP)}\n".toByteArray(Charsets.UTF_8))
            }
        }
        val completed = runCatching { process.waitFor(75, TimeUnit.SECONDS) }.getOrDefault(false)
        if (!completed) {
            process.destroyForcibly()
            runCatching { process.waitFor(2, TimeUnit.SECONDS) }
            return@withContext emptyMap()
        }
        val requested = hashes.toSet()
        runCatching {
            process.inputStream.bufferedReader(Charsets.UTF_8).useLines { lines ->
                lines.mapNotNull(::parseOutputLine)
                    .filter { it.first in requested }
                    .toMap()
            }
        }.getOrDefault(emptyMap())
    }

    internal fun buildCommand(
        binary: String,
        fingerprint: String,
        clientIds: String,
    ): List<String> = buildList {
        add(binary)
        add("--validate-vk-hashes")
        add("--fingerprint")
        add(fingerprint)
        add("--client-ids")
        add(clientIds)
    }

    internal fun parseOutputLine(line: String): Pair<String, VkHashValidationStatus>? {
        if (!line.startsWith(OUTPUT_PREFIX)) return null
        return runCatching {
            val json = JSONObject(line.removePrefix(OUTPUT_PREFIX))
            val hash = json.getString("hash")
            val status = VkHashValidationStatus.fromWire(json.getString("status")) ?: return null
            hash to status
        }.getOrNull()
    }
}

/**
 * B5h2 (U2, APP-PLAN §4.2 rule 8): the VK hash check runs above the screens. Its results are merged into the stored
 * results of the profile it began on, so closing the dialog, a tab switch or a recreate lose nothing. A process death
 * mid-check loses that check; what was stored before stays.
 */
/**
 * The VK account the hash check asks with (the operator, 2026-12-03: «Since vk closed anonymous call access, hash health
 * check must use the vk account user is currently connected to»): the running tunnel's own ([connected], its key) while
 * the phone still holds it — the selected one may be another, picked for the next connection — else the phone's
 * [selected] account.
 */
internal fun hashCheckAccount(connected: String?, onPhone: Collection<String>, selected: String): String =
    connected?.takeIf { it.isNotBlank() && it in onPhone } ?: selected

internal object VkHashCheck {
    sealed interface State {
        data object Idle : State
        data class Running(val profile: Int) : State
        /** [unchecked]: of the [hashes] checked, those the checker could not reach, left without a status. */
        data class Done(val profile: Int, val hashes: List<String>, val unchecked: Int) : State
    }

    private val mutableState = MutableStateFlow<State>(State.Idle)
    val state: StateFlow<State> = mutableState
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** The check itself; a test puts a fake here. */
    internal var validator: suspend (Context, List<String>, String, String) -> Map<String, VkHashValidationStatus> =
        { context, hashes, fingerprint, clientIds -> VkHashValidator.check(context, hashes, fingerprint, clientIds) }

    /**
     * Checks [hashes] for [profile]; false while a check runs. [enteredAgain] are those of them typed in again since
     * the last check spoke of them: what it said goes before this one asks, so each ends with what this check says of
     * it, or — where the check cannot reach it — unchecked, and not as the old check found it.
     */
    fun start(
        context: Context,
        profile: Int,
        hashes: List<String>,
        fingerprint: String,
        clientIds: String,
        enteredAgain: Set<String> = emptySet(),
    ): Boolean {
        if (profile < 0 || hashes.isEmpty()) return false
        val app = context.applicationContext
        synchronized(this) {
            if (mutableState.value is State.Running) return false
            mutableState.value = State.Running(profile)
        }
        scope.launch {
            val store = SettingsStore(app, ProfileScope.Fixed(profile))
            runCatching { store.forgetVkHashCheckResults(enteredAgain) }
            val checked = runCatching { validator(app, hashes, fingerprint, clientIds) }.getOrDefault(emptyMap())
            runCatching { store.mergeVkHashCheckResults(checked) }
            mutableState.value = State.Done(profile, hashes, hashes.size - checked.size)
        }
        return true
    }
}

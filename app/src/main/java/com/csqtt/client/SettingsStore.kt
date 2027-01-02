package com.csqtt.client

import android.content.Context
import android.content.pm.PackageManager
import androidx.datastore.core.DataMigration
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import androidx.datastore.preferences.preferencesDataStoreFile
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.UUID
import org.json.JSONObject
import com.csqtt.client.ProfileKeyGroup.CONNECTION
import com.csqtt.client.ProfileKeyGroup.VPS
import com.csqtt.client.ui.legacy.utils.isValidTunnelPassword
import com.csqtt.client.ui.legacy.utils.parseCsqttLink
import com.csqtt.client.ui.legacy.utils.peerAddress

private fun <T> Flow<T>.onIo(): Flow<T> = flowOn(Dispatchers.IO)

/** What a per-profile key belongs to: the connection, or the VPS the deploy screen manages (M-40; B5b2 splits them). */
internal enum class ProfileKeyGroup { CONNECTION, VPS }

/** How a key's value is stored: a backup (M-42) restores a value only when its type is the declared one. */
internal enum class StoredKind { STRING, INT, BOOLEAN, LONG }

internal class PerProfileKey(val make: (String) -> Preferences.Key<*>, val group: ProfileKeyGroup, val kind: StoredKind)

/**
 * Stores [value] encrypted under [encryptedKey] and drops the legacy plain copy. An unchanged value writes nothing: a fresh
 * ciphertext would rewrite the store and wake every collector, the tunnel service's too (M-37).
 */
internal fun MutablePreferences.putSecretValue(
    encryptedKey: Preferences.Key<String>,
    legacyKey: Preferences.Key<String>,
    value: String,
    encrypt: (String) -> String,
    decrypt: (String?) -> String?,
) {
    if (value.isBlank()) {
        remove(encryptedKey)
        remove(legacyKey)
        return
    }
    val stored = this[encryptedKey]
    if (stored == null || runCatching { decrypt(stored) }.getOrNull() != value) {
        this[encryptedKey] = encrypt(value)
    }
    remove(legacyKey)
}

/**
 * The server panel of an owner's profile, and that profile (the store's step 15): «Панель управления» opens it. The pool
 * of calls this app once handed to it went with «Через API» (card p3-vk-account-entry, plan VK-ACCOUNT-ENTRY §3.7): a
 * server's hashes are its owner's to set in its own panel.
 */
internal data class ServerPanel(
    val profile: Int,
    val host: String,
    val webPort: Int,
    val secretPath: String,
    val webPassword: String,
    /** It listens on its server's 127.0.0.1 alone, by the last read-back or check (item 43): only the owner's own proxy leads to it. */
    val localOnly: Boolean = false,
) {
    /** The panel's own page, as a browser opens it. */
    val url: String
        get() = "https://${if (':' in host && !host.startsWith("[")) "[$host]" else host}:$webPort/$secretPath/"

    override fun toString(): String = "ServerPanel(profile=$profile, host=$host, webPort=$webPort)"
}

/** A VPS record as «Сервер» lists it (P3 B4a): where the phone signs in by SSH and as whom — never a secret. */
internal data class VpsEntry(
    val index: Int,
    /** Its own label («Название»); blank: it is called by its address (the operator, 2026-12-01). */
    val name: String,
    val host: String,
    val sshPort: Int,
    val login: String,
    val byKey: Boolean,
    /** The profiles that link it. */
    val profiles: List<Int>,
    /** «Вход без пароля» is on: the record signs in with the app's own key (P3 B4b-2). */
    val appKey: Boolean = false,
) {
    val title: String get() = name.ifBlank { host }
}

/**
 * A VPS record's sign-in, secrets and all: what a check signs in with and what «Доступ по SSH» opens with. With a key,
 * [password] is sudo's; without one it is the one password of the login, SSH's and sudo's alike (as 2.5.3 used it).
 */
internal data class VpsAccess(
    val name: String = "",
    val host: String = "",
    val sshPort: String = CsqttConstants.Network.DEFAULT_SSH_PORT.toString(),
    val login: String = "",
    val password: String = "",
    val byKey: Boolean = false,
    val privateKey: String = "",
    val keyPassphrase: String = "",
    val certificate: String = "",
    /** «Вход без пароля» (P3 B4b-2): the public half of the app's own key when [privateKey] is that key; "" when it is not. */
    val appKeyPub: String = "",
    /** A key made for «Вход без пароля» and saved before it was installed (P2 B2), not used yet: what a second try takes. */
    val pendingKey: String = "",
    val pendingPub: String = "",
) {
    override fun toString(): String = "VpsAccess(host=$host, sshPort=$sshPort, login=$login, byKey=$byKey, appKey=${appKeyPub.isNotEmpty()})"
}

/**
 * The profiles that link a VPS record, as «Удалить VPS из приложения» finds them (deleteVpsKeysAndProfiles): all of
 * them stay unless «Удалить и профили» takes them.
 */
internal data class VpsDeletePreview(
    /** Connect as before without the record. */
    val keep: List<Int>,
    /**
     * Dial nothing themselves (2.5.3's deploy-only slot): each stays as the holder of its server's panel sign-in and
     * pool, which are the profile's since the store's step 15.
     */
    val shadows: List<Int>,
)

/**
 * A server's connection as it was read back from its box (D2, M-148): what a profile is written from. [host] is what
 * clients dial, [panelHost] where the panel is opened; [certSha256] the leaf the panel shows (null: not read).
 */
internal class ServerRecord(
    val host: String,
    val udpPort: Int,
    val webPort: Int,
    val panelHost: String,
    val mainPassword: String,
    val webLogin: String,
    val webPassword: String,
    val secretPath: String,
    val certSha256: String?,
    /** The server's «Звонки VK» from its read-back: `hashes`, `own`, or null when the server is older than the setting. */
    val vkCalls: String? = null,
    /** The server's main call provider from its read-back (card p3-dion): `dion`, `vk`, or null for an older server. */
    val prov: String? = null,
    /** The run writes the server's way into a profile it did not make («Создать новый», «Восстановить»). */
    val takesWay: Boolean = false,
    /** The name its owner gave the server; "" for none: a profile made for it is called by the VPS then. */
    val title: String = "",
    /** The panel listens on 127.0.0.1 alone ([ServerPanel.localOnly]). */
    val panelLocal: Boolean = false,
) {
    override fun toString(): String = "ServerRecord($host, UDP $udpPort, panel $webPort)"
}

/** What a read-back wrote: the profile, the name it is shown by, and whether it was added for this server. */
internal data class RecordWritten(val profile: Int, val name: String, val made: Boolean)
/** The panel of a profile's server as the profile holds it, for «Подробнее»: its address, sign-in and password. */
internal data class PanelAccess(val url: String, val login: String, val password: String) {
    /**
     * The panel's address on its server itself (card p3-phone-2, D11): [url]'s port and path at 127.0.0.1 — where a panel
     * behind the user's own proxy listens, and what an SSH tunnel to it opens.
     */
    fun localUrl(): String = runCatching { java.net.URI(url) }.getOrNull()?.takeIf { it.port > 0 }
        ?.let { "https://127.0.0.1:${it.port}${it.rawPath.orEmpty()}" } ?: url

    override fun toString(): String = "PanelAccess(url=…)"
}

/**
 * The open profile as the shell reads it, in one read of the store. [addedAt] and [inUse] say which profile holds the
 * slot: when it was added (0 for one from before that was kept, or one typed into an empty slot) and whether the slot
 * holds anything. [epoch] is the store's (see PROFILE_EPOCH), read with them: the form's saved state is keyed on the
 * slot and it, and what is kept for the profile across an epoch is told by the three together ([RefusedProfile]).
 */
internal data class TunnelAuthSnapshot(
    val profile: Int = -1,
    val connectionPassword: String = "",
    val connectionPasswordState: StoredSecretState = StoredSecretState.Missing,
    val csqttLink: String = "",
    val csqttLinkMode: Boolean = false,
    val addedAt: Long = 0L,
    val inUse: Boolean = false,
    val epoch: Int = 0,
) {
    val isLoaded: Boolean
        get() = profile >= 0
}

/** Snapshot of the connection settings of a concrete profile slot (not necessarily active). */
internal data class ProfileConnectionSnapshot(
    val peer: String = "",
    val serverPeerPort: Int = CsqttConstants.Network.DEFAULT_SERVER_PEER_PORT,
    val connectionPassword: String = "",
    val connectionPasswordState: StoredSecretState = StoredSecretState.Missing,
    val workersPerHash: Int = CsqttConstants.Tunnel.DEFAULT_WORKERS,
    val csqttLink: String = "",
    val csqttLinkMode: Boolean = false,
    val subscriptionUrl: String = "",
    val subscriptionTitle: String = "",
    val subscriptionPower: Int = 0,
)

internal data class ProfileSubscriptionInfo(
    val url: String,
    val title: String,
    val subUuid: String,
    val nodeName: String,
    val powerLimit: Int,
)

internal data class SubscriptionMeta(
    val url: String = "",
    val title: String = "",
    val autoUpdateMinutes: Int = 0,
    val lastUpdatedAt: Long = 0L,
    val lastAttemptAt: Long = 0L,
    /**
     * V2's «Скачивать по HTTP»: the user accepted this subscription's server certificate unchecked. It now means the
     * server is trusted by its pinned certificate (M-171), never over plain HTTP.
     */
    val allowHttp: Boolean = false,
    /**
     * The last leaf certificate a marked subscription's server was trusted with (SHA-256 hex, and its notAfter in ms):
     * a certificate the platform refuses is accepted only if it is this one or this one has expired (M-171).
     */
    val certSha256: String = "",
    val certNotAfter: Long = 0L,
    /** How that leaf was shown ([CertKind.stored]) and the names it certifies, comma-joined (review V1). */
    val certKind: String = "",
    val certNames: String = "",
    /** B5h2 (U3): the last refresh's failure, masked; "" after a success. Its time is [lastAttemptAt]. */
    val lastError: String = "",
    /** B5h2 (U3): what the last successful refresh skipped, and why, masked; "" when nothing was. */
    val lastSkipped: String = "",
    /**
     * P3 B2: the leaf the last refresh turned away because it is not the trusted one ("" when it failed for another
     * reason, or worked). «Доверять новому» makes it the trusted one.
     */
    val refusedSha256: String = "",
    val refusedNotAfter: Long = 0L,
    val refusedKind: String = "",
    val refusedNames: String = "",
) {
    /** The leaf [certSha256] names, as the pin rule reads it; null when none is recorded. */
    val trusted: SubscriptionCertRecord? get() = certRecord(certSha256, certNotAfter, certKind, certNames)

    val refused: SubscriptionCertRecord? get() = certRecord(refusedSha256, refusedNotAfter, refusedKind, refusedNames)

    private fun certRecord(sha256: String, notAfter: Long, kind: String, names: String): SubscriptionCertRecord? =
        sha256.takeIf { it.isNotBlank() }?.let {
            SubscriptionCertRecord(it, notAfter, CertKind.fromStored(kind), names.split(',').map(String::trim).filter(String::isNotEmpty).toSet())
        }

    fun needsUpdate(now: Long): Boolean {
        if (autoUpdateMinutes <= 0 || url.isBlank()) return false
        val last = maxOf(lastUpdatedAt, lastAttemptAt)
        return last == 0L || now - last >= autoUpdateMinutes * 60_000L
    }
}

internal fun defaultProfileName(index: Int): String = "Профиль ${index + 1}"

private fun decodeSubscriptionMeta(raw: String?): Map<String, SubscriptionMeta> {
    if (raw.isNullOrBlank()) return emptyMap()
    val json = runCatching { JSONObject(raw) }.getOrNull() ?: return emptyMap()
    val result = linkedMapOf<String, SubscriptionMeta>()
    val keys = json.keys()
    while (keys.hasNext()) {
        val key = keys.next()
        val entry = json.optJSONObject(key) ?: continue
        val url = entry.optString("url").trim().ifEmpty { key.trim() }
        if (url.isEmpty()) continue
        result[url] = SubscriptionMeta(
            url = url,
            title = entry.optString("title").trim(),
            autoUpdateMinutes = entry.optInt("autoUpdateMinutes", 0).coerceAtLeast(0),
            lastUpdatedAt = entry.optLong("lastUpdatedAt", 0L).coerceAtLeast(0L),
            lastAttemptAt = entry.optLong("lastAttemptAt", 0L).coerceAtLeast(0L),
            allowHttp = entry.optBoolean("allowHttp", false),
            certSha256 = entry.optString("certSha256").trim(),
            certNotAfter = entry.optLong("certNotAfter", 0L).coerceAtLeast(0L),
            certKind = entry.optString("certKind").trim(),
            certNames = entry.optString("certNames").trim(),
            lastError = entry.optString("lastError").trim(),
            lastSkipped = entry.optString("lastSkipped").trim(),
            refusedSha256 = entry.optString("refusedSha256").trim(),
            refusedNotAfter = entry.optLong("refusedNotAfter", 0L).coerceAtLeast(0L),
            refusedKind = entry.optString("refusedKind").trim(),
            refusedNames = entry.optString("refusedNames").trim(),
        )
    }
    return result
}

private fun encodeSubscriptionMeta(meta: Map<String, SubscriptionMeta>): String {
    val json = JSONObject()
    for ((key, value) in meta) {
        if (key.isBlank()) continue
        json.put(
            key,
            JSONObject().apply {
                put("url", value.url)
                put("title", value.title)
                put("autoUpdateMinutes", value.autoUpdateMinutes)
                put("lastUpdatedAt", value.lastUpdatedAt)
                put("lastAttemptAt", value.lastAttemptAt)
                put("allowHttp", value.allowHttp)
                if (value.certSha256.isNotBlank()) {
                    put("certSha256", value.certSha256)
                    put("certNotAfter", value.certNotAfter)
                    put("certKind", value.certKind)
                    put("certNames", value.certNames)
                }
                if (value.lastError.isNotEmpty()) put("lastError", value.lastError)
                if (value.lastSkipped.isNotEmpty()) put("lastSkipped", value.lastSkipped)
                if (value.refusedSha256.isNotBlank()) {
                    put("refusedSha256", value.refusedSha256)
                    put("refusedNotAfter", value.refusedNotAfter)
                    put("refusedKind", value.refusedKind)
                    put("refusedNames", value.refusedNames)
                }
            },
        )
    }
    return json.toString()
}

/**
 * Which profile a store's per-profile reads and writes use (the run reads its own profile, the operator 2026-11-21):
 * [Active], the profile open in the screens; [Connection], the profile a start connects — the one «Главная» shows as
 * chosen, which only a pick changes (card p3-list-notes; the operator, 2026-11-29: looking at a profile never chooses
 * it); [Run], the profile the tunnel runs on (run_profile, else the connection) — for the run-time code, so editing
 * another profile never touches the live run; [Fixed], one profile (a switch's target).
 */
internal sealed interface ProfileScope {
    data object Active : ProfileScope
    data object Connection : ProfileScope
    data object Run : ProfileScope
    data class Fixed(val profile: Int) : ProfileScope
}

/**
 * What a deletion changed in the store, for «Вернуть» (card p3-list-notes): every key it touched, as it stood [before]
 * and as the deletion left it ([after]; null: no value). In memory only, while its message stands.
 */
internal class Removed(
    internal val before: Map<Preferences.Key<*>, Any?>,
    internal val after: Map<Preferences.Key<*>, Any?>,
    /** The connection before the deletion, when the deletion took it; null when it left the connection alone. */
    internal val connection: Int? = null,
) {
    companion object {
        val NOTHING = Removed(emptyMap(), emptyMap())
    }
}

class SettingsStore internal constructor(context: Context, private val scope: ProfileScope) {
    constructor(context: Context) : this(context, ProfileScope.Active)

    internal val appContext: Context = context.applicationContext
    companion object {
        // Every per-profile key, declared once with its type and its group (M-37, M-40). It is filled by the
        // profileString/Int/Boolean/Long calls below, so it stays first in the companion.
        private val perProfileKeys = linkedMapOf<String, PerProfileKey>()

        private fun <T> perProfile(
            key: Preferences.Key<T>,
            make: (String) -> Preferences.Key<T>,
            group: ProfileKeyGroup,
            kind: StoredKind,
        ): Preferences.Key<T> {
            check(perProfileKeys.put(key.name, PerProfileKey(make, group, kind)) == null) { "per-profile key ${key.name} twice" }
            return key
        }
        private fun profileString(name: String, group: ProfileKeyGroup = CONNECTION) =
            perProfile(stringPreferencesKey(name), ::stringPreferencesKey, group, StoredKind.STRING)
        private fun profileInt(name: String, group: ProfileKeyGroup = CONNECTION) =
            perProfile(intPreferencesKey(name), ::intPreferencesKey, group, StoredKind.INT)
        private fun profileBoolean(name: String, group: ProfileKeyGroup = CONNECTION) =
            perProfile(booleanPreferencesKey(name), ::booleanPreferencesKey, group, StoredKind.BOOLEAN)
        private fun profileLong(name: String, group: ProfileKeyGroup = CONNECTION) =
            perProfile(longPreferencesKey(name), ::longPreferencesKey, group, StoredKind.LONG)

        private val Context.dataStore by preferencesDataStore(
            "settings",
            produceMigrations = { context ->
                finishInterruptedSave(context.preferencesDataStoreFile("settings"))   // before the store's first read
                listOf(StoreMigrations(RuDomains.of(context).toSet()))
            },
        )
        private val ACTIVE_PROFILE = intPreferencesKey("active_profile")
        // The connection (card p3-list-notes): the profile a start connects and «Главная» shows as chosen. Written by a
        // pick alone; a look at another profile — on «Туннель», by «Открыть в «Туннеле»», by «Вручную» — writes
        // active_profile and leaves this one. Absent (a store from before the two were kept apart): the open profile
        private val CONNECTION_PROFILE = intPreferencesKey("connection_profile")
        private val SHOW_SYSTEM_APPS = booleanPreferencesKey("show_system_apps")
        private val CSQTT_LINK = profileString("csqtt_link")
        private val CSQTT_LINK_MODE = profileBoolean("csqtt_link_mode")
        // the owner's link hashes a participant took out of the connection (per profile, comma-separated)
        private val LINK_HASHES_REMOVED = profileString("link_hashes_removed")
        // S8: the owner's hashes the server last sent for a link profile; they replace the link's at the next connect
        private val RECEIVED_HASHES = profileString("received_hashes")
        // when the server last sent this profile its set (wall clock, ms): the line under the owner's hashes says it
        private val RECEIVED_HASHES_AT = profileLong("received_hashes_at")
        // S9 (card p3-b8-notices): the messages the profile's server last sent, as NoticeStore keeps them (a JSON list)
        private val SERVER_NOTICES = profileString("server_notices")
        private val SUBSCRIPTION_URL = profileString("subscription_url")
        private val SUBSCRIPTION_TITLE = profileString("subscription_title")
        private val SUBSCRIPTION_UUID = profileString("subscription_uuid")
        private val SUBSCRIPTION_NODE = profileString("subscription_node")
        private val SUBSCRIPTION_POWER = profileInt("subscription_power")
        private val SUBSCRIPTION_META = stringPreferencesKey("subscription_meta_v1")

        private val PEER = profileString("peer")
        private val VK_HASHES = profileString("vk_hashes")
        private val SECONDARY_VK_HASH = profileString("secondary_vk_hash")
        private val WORKERS_PER_HASH = profileInt("workers_per_hash")
        // «Потоки на хеш» of «По хешам» (plan VK-ACCOUNT-ENTRY §3.6), 1–10; the stored total above stays «Свой звонок»'s
        private val STREAMS_PER_HASH = profileInt("streams_per_hash")
        private val PROTOCOL = profileString("protocol")
        private val LISTEN_PORT = profileInt("listen_port")
        private val MANUAL_PORTS_ENABLED = profileBoolean("manual_ports_enabled", VPS)
        private val SERVER_PEER_PORT = profileInt("server_peer_port")
        // the web port of the installation the profile connects to (its panel); the deploy form's draft is DEPLOY_WEB_PORT
        private val SERVER_WEB_PORT = profileInt("server_web_port")
        // the index of the profile's VPS record (B5b2): the VPS keys with that suffix; absent when it has none
        private val VPS_REF = profileInt("vps_ref")
        // set by «Добавить профиль», so a profile with no address or link yet stays listed and is never reused as free
        private val PROFILE_ADDED = profileBoolean("profile_added")
        // P3 B1: a profile kept at the top of the lists; one left out of them; when it last carried a working tunnel and
        // when its slot was first filled, which two of the lists' orders go by
        private val PROFILE_PINNED = profileBoolean("profile_pinned")
        private val PROFILE_HIDDEN = profileBoolean("profile_hidden")
        private val PROFILE_LAST_CONNECTED = profileLong("profile_last_connected")
        private val PROFILE_ADDED_AT = profileLong("profile_added_at")
        // P3 B1: Home's layout (absent: one connection), the lists' order, and the user's own order (profile indices)
        private val HOME_LAYOUT = stringPreferencesKey("home_layout")
        private val PROFILE_SORT = stringPreferencesKey("profile_sort")
        private val PROFILE_ORDER = stringPreferencesKey("profile_order")
        // changes whenever a slot's profile is replaced (delete, add, restore): screens key their saved form state on it,
        // so a form edited for the old profile is never stored into the new one
        private val PROFILE_EPOCH = intPreferencesKey("profile_records_epoch")
        private val SNI = profileString("sni")
        private val NO_DNS = profileBoolean("no_dns")
        private val CUSTOM_TURN_IPS = profileString("custom_turn_ips")
        private val SELECTED_TURN_SUBNET = profileString("selected_turn_subnet")
        private val TURN_SUBNET_IP_LIMIT = profileString("turn_subnet_ip_limit")

        private val PROFILE_NAME = profileString("profile_name")
        // P3 B2: the name the user gave in «Переименовать», shown instead of the one the profile came with; «Вернуть
        // исходное имя» removes it. A subscription's refresh writes PROFILE_NAME and never this, so a rename outlives it
        private val PROFILE_NAME_OVERRIDE = profileString("profile_name_override")

        private val DEPLOY_IP = profileString("deploy_ip", VPS)
        private val DEPLOY_SERVER_NAME = profileString("deploy_server_name", VPS)
        private val DEPLOY_PROFILE_NAMES_CLEANED = booleanPreferencesKey("deploy_profile_names_cleaned_v2")
        private val DEFAULT_ROLE_DECIDED = booleanPreferencesKey("default_role_decided")
        // M-75's role (B5e1, written by store step 4); step 5 removes it
        private val UI_OWNER_MODE = booleanPreferencesKey("ui_owner_mode")
        // The phone's VK accounts, each token encrypted (VkAccounts; M-79), and the one of them every connection uses:
        // its key in that list (card p3-vk-phone-account). Device credentials and this phone's choice, never in a backup
        private val VK_ACCOUNTS = stringPreferencesKey("vk_accounts_v1")
        private val VK_ACCOUNT_SELECTED = stringPreferencesKey("vk_account_selected")
        private val VK_ACCOUNT_REFUSED = stringPreferencesKey("vk_account_refused")
        // The phone's Dion accounts (card p3-dion-account, plan CALL-PROVIDERS §20.13 O1; DionAccounts), each session's two
        // tokens encrypted, and the one selected — every connection's own call on Dion. Never in a backup
        private val DION_ACCOUNTS = stringPreferencesKey("dion_accounts_v1")
        private val DION_ACCOUNT_SELECTED = stringPreferencesKey("dion_account_selected")
        // «С сервера» (card p3-vk-server-calls, D5b): the TURN logins a server last gave this phone, each set encrypted, by
        // the server and its password (ServerLoginsCache) — never a profile's index, which a deleted profile leaves to the
        // next; temporary relay credentials of the server's own account, never in a backup
        private val SERVER_LOGINS = stringPreferencesKey("server_logins_v1")
        // D2 (card p3-dtls-password-binding): the servers and passwords a session had keys bound to the password from
        // (BoundServers) — this phone's own reading of its servers, never in a backup
        private val BOUND_SERVERS = stringPreferencesKey("bound_servers_v1")
        // «Аккаунт VK сервера» (card p3-vk-server-calls, Q26): the VK user id each own server's panel last said its account
        // is, by profile — what the phone's sign-in and paste are checked against (OneAccountOnePlace); this phone's reading
        private val SERVER_VK_IDS = stringPreferencesKey("server_vk_ids_v1")
        // the install's id every VK calls session is opened on (plan VK-ACCOUNT-ENTRY §3.3): one random UUID, made once,
        // never ANDROID_ID; M8 showed two phones on one id do not disturb each other, so it goes wherever the store goes
        private val VK_DEVICE_ID = stringPreferencesKey("vk_device_id")
        private val DEPLOY_LOGIN = profileString("deploy_login", VPS)
        private val DEPLOY_PASSWORD = profileString("deploy_password", VPS)
        private val DEPLOY_PASSWORD_ENCRYPTED = profileString("deploy_password_encrypted", VPS)
        private val DEPLOY_SSH_PORT = profileString("deploy_ssh_port", VPS)
        private val SSH_KEYS_MODE = profileBoolean("ssh_keys_mode", VPS)
        private val DOCKER_INSTALL = profileBoolean("docker_install", VPS)
        private val DEPLOY_SECRET_PATH_ENABLED = profileBoolean("deploy_secret_path_enabled", VPS)
        private val DEPLOY_SECRET_PATH_UUID = profileString("deploy_secret_path_uuid", VPS)
        private val DEPLOY_SERVER_CONFIGURED = profileBoolean("deploy_server_configured", VPS)
        private val DEPLOY_LAST_INSPECTION_AT = profileLong("deploy_last_inspection_at", VPS)
        private val DEPLOY_LAST_INSPECTION_OK = profileBoolean("deploy_last_inspection_ok", VPS)
        private val DEPLOY_LAST_INSPECTION_ARCH = profileString("deploy_last_inspection_arch", VPS)
        private val DEPLOY_LAST_INSPECTION_SERVICE = profileString("deploy_last_inspection_service", VPS)
        private val DEPLOY_LAST_INSPECTION_VERSION = profileString("deploy_last_inspection_version", VPS)
        private val DEPLOY_LAST_INSPECTION_MESSAGE = profileString("deploy_last_inspection_message", VPS)
        private val DEPLOY_LAST_INSPECTION_PANEL = profileBoolean("deploy_last_inspection_panel", VPS)
        private val SSH_PRIVATE_KEY = profileString("ssh_private_key", VPS)
        private val SSH_PRIVATE_KEY_ENCRYPTED = profileString("ssh_private_key_encrypted", VPS)
        private val SSH_KEY_PASSPHRASE = profileString("ssh_key_passphrase", VPS)
        private val SSH_KEY_PASSPHRASE_ENCRYPTED = profileString("ssh_key_passphrase_encrypted", VPS)
        private val SSH_CERTIFICATE = profileString("ssh_certificate", VPS)
        private val SSH_CERTIFICATE_ENCRYPTED = profileString("ssh_certificate_encrypted", VPS)
        // «Вход без пароля» (P3 B4b-2): the public half of the app's own key, while the record's SSH key is that one; and
        // a key made and SAVED before it is installed (P2 B2: a crash between the two leaves no line nobody can remove)
        private val SSH_APP_KEY_PUB = profileString("ssh_app_key_pub", VPS)
        private val SSH_APP_KEY_PENDING = profileString("ssh_app_key_pending", VPS)
        private val SSH_APP_KEY_PENDING_ENCRYPTED = profileString("ssh_app_key_pending_encrypted", VPS)
        private val SSH_APP_KEY_PENDING_PUB = profileString("ssh_app_key_pending_pub", VPS)
        // swgPanel's master installed by this app (card p3-create-swg; CREATE-NEW-PLAN §1.5): its panel's login and password,
        // which the panel keeps only as a hash — kept here so a killed app never loses them; PENDING while the install runs,
        // moved on its `ok`, dropped on any other end. A backup with the servers' secrets carries them like the SSH password
        private val SWG_LOGIN = profileString("deploy_swg_login", VPS)
        private val SWG_PASSWORD = profileString("deploy_swg_password", VPS)
        private val SWG_PASSWORD_ENCRYPTED = profileString("deploy_swg_password_encrypted", VPS)
        private val SWG_PENDING_LOGIN = profileString("deploy_swg_pending_login", VPS)
        private val SWG_PENDING_PASSWORD = profileString("deploy_swg_pending_password", VPS)
        private val SWG_PENDING_PASSWORD_ENCRYPTED = profileString("deploy_swg_pending_password_encrypted", VPS)
        // the swgPanel server a profile was made from: `<panel>|<node id>|<iface>` (SwgRef), beside its vps_ref
        private val SWG_REF = profileString("swg_ref")
        // the swgPanels this app has access to (SwgPanels): each one's address or VPS, its trust and its token, the whole
        // list encrypted — one key, never in a backup (a restored phone pairs again: CREATE-NEW-PLAN §4)
        private val SWG_PANELS = stringPreferencesKey("swg_panels_v1")
        private val EXCLUDED_APPS = profileString("excluded_apps")
        private val WHITELIST_APPS = profileString("whitelist_apps")


        private val CONNECTION_PASSWORD = profileString("connection_password")
        private val CONNECTION_PASSWORD_ENCRYPTED = profileString("connection_password_encrypted")
        private val CONNECTION_PASSWORD_LOCAL = profileString("connection_password_local")
        private val DEPLOY_MAIN_PASSWORD = profileString("deploy_main_password", VPS)
        private val DEPLOY_MAIN_PASSWORD_ENCRYPTED = profileString("deploy_main_password_encrypted", VPS)
        private val DEPLOY_WEB_LOGIN = profileString("deploy_web_login", VPS)
        private val DEPLOY_WEB_PASSWORD = profileString("deploy_web_password", VPS)
        private val DEPLOY_WEB_PASSWORD_ENCRYPTED = profileString("deploy_web_password_encrypted", VPS)
        // the deploy form's ports with «Ручные порты» on: a draft until a deploy succeeds and writes the profile's ports
        private val DEPLOY_PEER_PORT = profileInt("deploy_peer_port", VPS)
        private val DEPLOY_WEB_PORT = profileInt("deploy_web_port", VPS)
        // D6 (a1): the VK call hashes this app minted for the server, live ones only, comma-separated (B5e3b)
        private val DEPLOY_VK_POOL = profileString("deploy_vk_pool", VPS)
        // the pool as the server's panel last accepted it, and the panel's leaf certificate it was trusted with (JSON)
        private val DEPLOY_VK_POOL_SENT = profileString("deploy_vk_pool_sent", VPS)
        private val DEPLOY_PANEL_CERT = profileString("deploy_panel_cert", VPS)
        // B5h2: the last hand-over's result (HandOverResult JSON), shown on «Подключение»
        private val DEPLOY_VK_POOL_HANDOVER = profileString("deploy_vk_pool_handover", VPS)

        // The server's own data, on the profile that connects to that server (card p3-server-data, the store's step
        // 15): its panel's address, sign-in and secret path, the certificate the panel was trusted with, the server's
        // main password, and the owner's pool of calls with what the panel last took of it and how that went. Until
        // step 15 they were the VPS record's — the DEPLOY_ keys of the same names above, which stay declared for the
        // step and for a backup written before it — so a VPS forgotten took its server's pool and sign-in with it,
        // and two servers on one VPS would have shared one panel sign-in. A VPS record is how the phone signs in to
        // a box by SSH, and the form's drafts
        private val SERVER_PANEL_HOST = profileString("server_panel_host")
        private val SERVER_PANEL_LOCAL = profileBoolean("server_panel_local")
        private val SERVER_MAIN_PASSWORD = profileString("server_main_password")
        private val SERVER_MAIN_PASSWORD_ENCRYPTED = profileString("server_main_password_encrypted")
        private val SERVER_WEB_LOGIN = profileString("server_web_login")
        private val SERVER_WEB_PASSWORD = profileString("server_web_password")
        private val SERVER_WEB_PASSWORD_ENCRYPTED = profileString("server_web_password_encrypted")
        private val SERVER_SECRET_PATH_ENABLED = profileBoolean("server_secret_path_enabled")
        private val SERVER_SECRET_PATH_UUID = profileString("server_secret_path_uuid")
        private val SERVER_PANEL_CERT = profileString("server_panel_cert")


        private val VK_AUTH_MODE = profileString("vk_auth_mode")
        private val OBFS_MODE = profileString("obfs_mode")
        private val TURN_TRANSPORT = profileString("turn_transport")
        private val DPI_SPLIT = profileString("dpi_split")
        // P1 Bt part 2: the VPN interface's MTU (VpnMtu); absent = the default, so a later default reaches old profiles
        private val VPN_MTU = profileInt("vpn_mtu")
        private val SRTP_MODE = profileString("srtp_mode")
        private val CAPTCHA_MODE = profileString("captcha_mode")
        private val CAPTCHA_SOLVE_METHOD = profileString("captcha_solve_method")
        private val CAPTCHA_WBV_SOLVE_METHOD = profileString("captcha_wbv_solve_method")

        private val VK_HASH_MODE = profileString("vk_hash_mode")
        // card p3-teams-guests: «Авторизация» of the connection (VkIdentity; absent = «Авто»), the user's alone (D9)
        private val VK_IDENTITY = profileString("vk_identity")
        // D10: the way the SERVER names (`calls`: "" «Свой звонок», hashes, server) — rewritten by every link,
        // subscription refresh and read-back — and whether the user picked one; the two mode keys hold the way that
        // runs: the user's pick, else the server's (writeServerWay, saveVkAccess, followServerWay)
        private val VK_CALLS_SERVER = profileString("vk_calls_server")
        private val VK_CALLS_PICKED = profileBoolean("vk_calls_picked")
        // card p3-dion: «Провайдер» as the SERVER names it (`prov`: "vk" or "dion") — rewritten by every link, subscription
        // refresh and read-back — and the user's pick (absent until the user picks; «Как на сервере» removes it). The run
        // takes the pick, else the server's (D10's pair, two plain keys: nothing older to keep in step)
        private val PROV_SERVER = profileString("prov_server")
        private val PROV_USER = profileString("prov_user")

        private val IS_WHITELIST = profileBoolean("is_whitelist")
        private val SPLIT_TUNNEL_WHITELIST_MIGRATED = booleanPreferencesKey("split_tunnel_whitelist_migrated")
        private val AUTO_JS_RISK_ACKNOWLEDGED = booleanPreferencesKey("auto_js_risk_acknowledged")
        private val AUTO_PAUSE_ON_WIFI = booleanPreferencesKey("auto_pause_on_wifi")
        /** «Подключаться после перезагрузки» (item 48). */
        private val CONNECT_AFTER_RESTART = booleanPreferencesKey("connect_after_restart")
        // card p3-proxy-run, «Только прокси»: the phone's mode, its port and its password (encrypted, never exported)
        private val PROXY_MODE = booleanPreferencesKey("proxy_mode")
        private val PROXY_PORT = intPreferencesKey("proxy_port")
        private val PROXY_PASSWORD = stringPreferencesKey("proxy_password")
        // card p3-share-helper, «Раздать VPN»: whether it is offered, whether it ends with nobody connected (both on until
        // the user says otherwise), and the key this phone's Wireless debugging knows csqtt by — encrypted, never exported
        private val SHARE_ENABLED = booleanPreferencesKey("share_enabled")
        private val SHARE_STOP_WHEN_IDLE = booleanPreferencesKey("share_stop_when_idle")
        private val SHARE_KEY = stringPreferencesKey("share_key")
        /** The hotspot's name and password as the user typed them, on a phone that does not give them. */
        private val SHARE_NET = stringPreferencesKey("share_net")
        private val SHARE_LOAN_REFUSED = booleanPreferencesKey("share_loan_refused")
        private val SHARE_WIFIS = stringSetPreferencesKey("share_wifis")

        /** «Скрыть» on «Сервер»: what is left of removed servers and not shown, as «VPS's slot|installation's name». */
        private val HIDDEN_LEFTOVERS = stringSetPreferencesKey("server_hidden_leftovers")
        private val ALL_SERVERS = booleanPreferencesKey("server_all")
        // the phone's boot count while a hotspot csqtt started may be on; absent: none is
        private val SHARE_HOTSPOT_BOOT = intPreferencesKey("share_hotspot_boot")
        // P3 B6a-2 (§1.7): where the auto-pause acts — two lists and what any other network gets
        private val WIFI_PAUSE = stringPreferencesKey("wifi_pause_ssids")
        private val WIFI_NO_PAUSE = stringPreferencesKey("wifi_no_pause_ssids")
        private val WIFI_UNKNOWN = stringPreferencesKey("wifi_unknown")
        // B5f2's (#19's keys, «Не сейчас» added): read once more by store step 18, which takes them out
        private val WIFI_RULE_18 = stringPreferencesKey("wifi_network_list_mode")
        private val WIFI_CHECKED_18 = stringPreferencesKey("wifi_network_list_ssids")
        private val WIFI_SAVED_18 = stringPreferencesKey("wifi_saved_ssids")
        private val WIFI_DISMISSED_18 = stringPreferencesKey("wifi_dismissed_ssids")
        private val DOMAIN_ROUTING_ENABLED = profileBoolean("domain_routing_enabled")
        private val DOMAIN_IS_WHITELIST = profileBoolean("domain_is_whitelist")
        // «Список RU доменов» (P3 plan §0 item 21): ON when absent (store step 16); the core reads the file, the flag is all
        // the profile holds. «RU-зоны» (`exclude_ru_zones_enabled`) is gone, and step 16 took its key out
        private val TEMPLATE_DOMAINS_ENABLED = profileBoolean("template_domains_enabled")
        private val DIRECT_DOMAINS = profileString("direct_domains")
        private val DIRECT_DOMAINS_BLACK = profileString("direct_domains_black")
        private val DIRECT_DOMAINS_WHITE = profileString("direct_domains_white")

        private val IP_ROUTING_ENABLED = profileBoolean("ip_routing_enabled")
        private val IP_IS_WHITELIST = profileBoolean("ip_is_whitelist")
        private val DIRECT_IPS_BLACK = profileString("direct_ips_black")
        private val DIRECT_IPS_WHITE = profileString("direct_ips_white")
        // B5d2: «Все с VPN» (M-59), LAN bypass (M-64) and the device's DNS (M-67), set on «Маршруты» (B5a). LAN bypass is ON
        // when absent (the operator, 2026-11-29: «On by default»): a stored value, a backup's too, stays
        private val APP_ROUTING_ALL = profileBoolean("app_routing_all")
        private val LAN_BYPASS = profileBoolean("lan_bypass")
        private val DNS_OVERRIDE = profileString("dns_override")
        // B5b (P3 plan §0 item 21): the rule this profile's server last sent, the JSON as it came — written by a run on
        // the profile, removed when a connect brings none within its wait (the server says nothing then); the screens'
        // copy, never read by a run — and the choice,
        // «Свои правила» (true) or «Правила сервера» (absent: what was in force before the choice existed)
        private val SERVER_ROUTING_RULE = profileString("server_routing_rule")
        private val ROUTING_OWN = profileBoolean("routing_own")

        // card p3-controls-app: the settings the server's owner fixed, as the server last sent them (ClientSet), the ones a
        // pick of the failure screen stands over, and what the user added to a forced rule (ForcedAdditions)
        private val CLIENT_SET = profileString("client_set")
        private val CLIENT_SET_LEFT = profileString("client_set_left")
        private const val FIXED_CALLS = "calls"
        private const val FIXED_PROV = "prov"
        private val FORCED_ADDITIONS = profileString("forced_additions")

        private val THEME_MODE = stringPreferencesKey("theme_mode")
        private val IS_DYNAMIC_COLOR = booleanPreferencesKey("is_dynamic_color")
        private val THEME_PALETTE = stringPreferencesKey("theme_palette")

        private val SELECTED_FINGERPRINT = profileString("selected_fingerprint")
        private val ACTIVE_CLIENT_IDS = profileString("active_client_ids")

        private val UPDATE_LAST_CHECK_AT = longPreferencesKey("update_last_check_at")
        private val UPDATE_LATEST_VERSION = stringPreferencesKey("update_latest_version")
        private val UPDATE_LAST_ERROR = stringPreferencesKey("update_last_error")
        private val UPDATE_CHECK_INTERVAL_HOURS = intPreferencesKey("update_check_interval_hours")
        private val UPDATE_POSTPONE_UNTIL = longPreferencesKey("update_postpone_until")
        private val UPDATE_POSTPONE_VERSION = stringPreferencesKey("update_postpone_version")
        // the release offered and not yet answered (P3 B6b-2: the dialog outlives a process death), AppReleaseInfo's JSON
        private val UPDATE_OFFER = stringPreferencesKey("update_offer")

        private val CLIENT_ID_CHECK_RESULTS = stringPreferencesKey("client_id_check_results")
        private val VK_HASH_CHECK_RESULTS = profileString("vk_hash_check_results")
        private val CONNECTION_GENERATION = longPreferencesKey("connection_generation")
        private val TUNNEL_LAST_DIAGNOSTIC = stringPreferencesKey("tunnel_last_diagnostic")
        private val TUNNEL_LAST_DIAGNOSTIC_AT = longPreferencesKey("tunnel_last_diagnostic_at")
        private val TUNNEL_WAS_RUNNING = booleanPreferencesKey("tunnel_was_running")
        // B5f: the phone's boot count and the app's install time when the flag was set, so a reboot and an update are
        // told from a kill
        private val TUNNEL_WAS_RUNNING_BOOT = intPreferencesKey("tunnel_was_running_boot")
        private val TUNNEL_WAS_RUNNING_UPDATE = longPreferencesKey("tunnel_was_running_update")
        /** The clock as the flag was set: Android's record of a stop is this run's only if it is later (item 48). */
        private val TUNNEL_WAS_RUNNING_AT = longPreferencesKey("tunnel_was_running_at")
        // B5h1: the cause of the last stop the user did not ask for, until the next start (this device's state)
        private val LAST_STOP_CAUSE = stringPreferencesKey("last_stop_cause")
        // the profile that stop was of, for the row it opens there alone (card p3-controls-app)
        private val LAST_STOP_PROFILE = intPreferencesKey("last_stop_profile")
        // the profile the tunnel runs on, from its start (or the switch onto it) to its stop (this device's state)
        private val RUN_PROFILE = intPreferencesKey("run_profile")
        // B6: this install's key, from which the core derives its device id for each password (made once, kept for the
        // install's life). Never exported and in no backup: a copy restored on another phone would take this one's slot
        private val DEVICE_KEY = stringPreferencesKey("device_key")
        private val DEVICE_KEY_FORMAT = Regex("[0-9a-f]{32}")

        /** B6: the stored device key, or a new one stored in its place when there is none (or not a key). */
        internal fun installDeviceKey(prefs: MutablePreferences, fresh: () -> String = { newTunnelSessionId() }): String =
            prefs[DEVICE_KEY]?.takeIf { DEVICE_KEY_FORMAT.matches(it) } ?: fresh().also { prefs[DEVICE_KEY] = it }

        /** The profile [scope] reads and writes in [prefs] (a Run scope with no run is the connection). */
        internal fun selectedProfileOf(prefs: Preferences, scope: ProfileScope): Int = when (scope) {
            ProfileScope.Active -> prefs[ACTIVE_PROFILE] ?: 0
            ProfileScope.Connection -> connectionOf(prefs)
            ProfileScope.Run -> prefs[RUN_PROFILE] ?: connectionOf(prefs)
            is ProfileScope.Fixed -> scope.profile
        }

        /**
         * The connection: the profile a start connects — the stored one, else the open profile, as before the two were
         * kept apart. It is the connection whatever it holds: one that holds nothing (a new install's first profile, one
         * whose address was cleared) stays it, and stays listed, while another profile is looked at — a look never
         * chooses. Who sets it: a pick, and a deletion of the connection itself (connectionAfter); a restored backup
         * brings its own or none (StoreBackup removes the key first).
         */
        internal fun connectionOf(prefs: Preferences): Int =
            prefs[CONNECTION_PROFILE]?.takeIf { it in profileIndices } ?: prefs[ACTIVE_PROFILE] ?: CsqttConstants.Profiles.MIN_INDEX

        /**
         * A pick — on «Главная», in «Профили» opened from it, by «Сменить»: [profile] is the connection and the profile
         * the screens show. The connection is always on the main screen, so one that was off it comes onto it.
         */
        internal fun pickProfileKeys(prefs: MutablePreferences, profile: Int) {
            prefs[CONNECTION_PROFILE] = profile
            prefs[ACTIVE_PROFILE] = profile
            prefs.remove(getProfileKey(PROFILE_HIDDEN, profile))
        }

        /**
         * A look: the screens show [profile], the connection stays (the operator, 2026-11-29: «when changing connection
         * in tunnel - don't reconnect me», and the next start still connects the one chosen on «Главная»). The
         * connection is written down first where it was only implied by the open profile, or the look would move it. A
         * look puts nothing onto the main screen.
         */
        internal fun lookProfileKeys(prefs: MutablePreferences, profile: Int) {
            if (prefs[CONNECTION_PROFILE] == null) prefs[CONNECTION_PROFILE] = connectionOf(prefs)
            prefs[ACTIVE_PROFILE] = profile
        }

        /** The screens show the connection again: after a fresh start of the app, and where a refused start leads. */
        internal fun showConnectionKeys(prefs: MutablePreferences) {
            val connection = connectionOf(prefs)
            if ((prefs[ACTIVE_PROFILE] ?: CsqttConstants.Profiles.MIN_INDEX) != connection) prefs[ACTIVE_PROFILE] = connection
        }

        /**
         * Who the connection is once the profiles in [gone] are deleted, the connection among them (the operator,
         * 2026-11-29): the row that stood before it on the main screen, else the one after it; with no other row there,
         * the first profile of the lists; null when none is left. Read before anything is cleared.
         */
        internal fun connectionAfter(prefs: Preferences, gone: Set<Int>): Int? {
            val listed = ProfileOrder.listed(profileEntries(prefs), ProfileSort.fromStored(prefs[PROFILE_SORT]), ProfileOrder.decode(prefs[PROFILE_ORDER]))
            return ProfileOrder.heir(listed.filterNot { it.hidden }.map { it.index }, listed.filter { it.hidden }.map { it.index }, connectionOf(prefs), gone)
        }

        @Volatile
        internal var cachedObfsMode: String? = null

        @Volatile
        internal var cachedCsqttLinkMode: Boolean? = null

        // whether the user has a server, as last read in this process: a recreated screen starts from it, so its tab bar
        // does not change on the first frames (roles batch review F2)
        @Volatile
        internal var cachedHasServer: Boolean? = null
        @Volatile
        internal var cachedHomeLayout: HomeLayout? = null

        @Volatile
        internal var cachedCustomTurnIps: String? = null

        @Volatile
        internal var cachedExcludedApps: String? = null

        @Volatile
        internal var cachedWhitelistApps: String? = null

        @Volatile
        internal var cachedIsWhitelist: Boolean? = null

        @Volatile
        internal var cachedDomainRoutingEnabled: Boolean? = null

        @Volatile
        internal var cachedDomainIsWhitelist: Boolean? = null

        @Volatile
        internal var cachedTemplateDomainsEnabled: Boolean? = null

        @Volatile
        internal var cachedDirectDomains: String? = null

        @Volatile
        internal var cachedDirectDomainsBlack: String? = null

        @Volatile
        internal var cachedDirectDomainsWhite: String? = null

        @Volatile
        internal var cachedIpRoutingEnabled: Boolean? = null

        @Volatile
        internal var cachedIpIsWhitelist: Boolean? = null

        @Volatile
        internal var cachedDirectIpsBlack: String? = null

        @Volatile
        internal var cachedDirectIpsWhite: String? = null

        private val uiCacheStarted = java.util.concurrent.atomic.AtomicBoolean(false)

        private val STORE_SCHEMA_VERSION = intPreferencesKey("store_schema_version")
        internal const val STORE_SCHEMA = 18

        /** Runs before the process's first read or write of the store, so nothing sees half-migrated data. */
        private class StoreMigrations(private val ruList: Set<String>) : DataMigration<Preferences> {
            override suspend fun shouldMigrate(currentData: Preferences): Boolean =
                (currentData[STORE_SCHEMA_VERSION] ?: 0) < STORE_SCHEMA

            override suspend fun migrate(currentData: Preferences): Preferences =
                currentData.toMutablePreferences().also { migrateStore(it, ruList) }.toPreferences()

            override suspend fun cleanUp() = Unit
        }

        /** For the instrumented upgrade test, which opens a DataStore of its own on a 2.5.3 file. */
        internal fun storeMigrations(context: Context): DataMigration<Preferences> = StoreMigrations(RuDomains.of(context).toSet())

        /**
         * The numbered store steps (M-38's rules): each runs once, while the stored version is below it, and derives from
         * the data it finds. A fresh install runs every step on an empty store. [ruList]: the domains of «Список RU
         * доменов» ([RuDomains]), which step 16 takes back out of the profiles' own lists.
         */
        internal fun migrateStore(prefs: MutablePreferences, ruList: Set<String> = emptySet()) {
            val from = prefs[STORE_SCHEMA_VERSION] ?: 0
            if (from >= STORE_SCHEMA) return
            // a step that throws would fail every read of the store, so a value it cannot handle only skips that step
            fun step(action: () -> Unit) = runCatching(action)
            if (from < 1) {
                // 2.6.0. «Экстра потоки» has no choice to recover here (2.5.3 wrote false at every start); step 9 takes
                // the switch out and reads it once more, for the count it lifted
                prefs.remove(stringPreferencesKey("ui_design"))
                step { decideDefaultRole(prefs) }
                for (profile in CsqttConstants.Profiles.MIN_INDEX..CsqttConstants.Profiles.MAX_INDEX) {
                    step { normalizeVkModes(prefs, profile) }
                    step { dropLinkHashesFromOwn(prefs, profile) }
                    step {
                        // what the core ran: 18 ran as 10, fewer than ten as 5
                        val key = getProfileKey(WORKERS_PER_HASH, profile)
                        prefs[key]?.let { prefs[key] = WorkerCountPolicy.wholeGroups(it) }
                    }
                }
            }
            if (from < 2) {
                // 2.6.0, B5b2: each slot's deploy data becomes VPS record n, linked from profile n (a VPS-only slot too:
                // classic has no VPS list, and a record no profile links could not be reached)
                for (profile in CsqttConstants.Profiles.MIN_INDEX..CsqttConstants.Profiles.MAX_INDEX) {
                    step { if (vpsRecordExists(prefs, profile)) prefs[getProfileKey(VPS_REF, profile)] = profile }
                }
            }
            if (from < 3) {
                // 2.6.0, B5c1: a subscription slot is the owner's link, not an owner-mode slot holding the owner's hashes
                // as its own (M-170)
                for (profile in CsqttConstants.Profiles.MIN_INDEX..CsqttConstants.Profiles.MAX_INDEX) {
                    step { subscriptionSlotToLink(prefs, profile) }
                }
            }
            if (from < 5) {
                // 2.6.0. Steps 4 and 5 (B5e1, the roles batch) carried the role 2.5.3's switch showed, as `ui_owner_mode`
                // and then as «Показывать деплой». The tab bar now follows what the store holds (userHasServer, P3 B0), so
                // only the removals are left: the role, and the per-profile participant choice of «Логи» (D29: everyone)
                prefs.remove(UI_OWNER_MODE)
                for (profile in CsqttConstants.Profiles.MIN_INDEX..CsqttConstants.Profiles.MAX_INDEX) {
                    prefs.remove(booleanPreferencesKey(slotKeyName("participant_show_logs", profile)))
                }
            }
            if (from < 6) {
                // 2.6.0, B5g: the log is always recorded, so «Активное логирование» goes; «detailed_logs» was never read
                prefs.remove(booleanPreferencesKey("logging_enabled"))
                prefs.remove(booleanPreferencesKey("detailed_logs"))
            }
            if (from < 7) {
                // 2.6.0, P3 B0: «Показывать деплой» and «Показывать логи» go (K4: «Сервер» for anyone with a server; D29:
                // «Логи» for everyone); a store an earlier 2.6.0 build wrote them into loses them here
                prefs.remove(booleanPreferencesKey("show_deploy_tab"))
                prefs.remove(booleanPreferencesKey("show_logs_tab"))
            }
            if (from < 8) {
                // 2.6.0, P3 B0s (§1.9): the tunnel sleeps with the phone, with nothing to set and nothing to grant, so
                // «Экономия батареи», the battery exemption's prompt and the intro before it go, and their keys with them
                prefs.remove(stringPreferencesKey("battery_saver_mode"))
                prefs.remove(intPreferencesKey("battery_saver_percent"))
                prefs.remove(booleanPreferencesKey("battery_optimization_prompt_handled"))
                prefs.remove(booleanPreferencesKey("permission_intro_shown"))
            }
            if (from < 9) {
                // 2.6.0, P3 B3: a subscription kept under two spellings of its link is one (2.5.3's «Скачивать по HTTP»
                // kept a link as http:// beside its https:// record)
                step { mergeSubscriptionTwins(prefs) }
                // «Экстра потоки» goes, and with it the limit of 70 it lifted: the slider's zones say what a count is,
                // and nothing caps it. A new profile starts at 20 from now on, where it started at 10. A profile runs
                // what it ran ([countAsItRan]): the count it holds, 70 for a higher one the switch did not lift, and
                // 10 where it never held one. A backup and a settings file written before this step get the same on
                // their way in (StoreBackup.restore, importConfigJson)
                for (profile in CsqttConstants.Profiles.MIN_INDEX..CsqttConstants.Profiles.MAX_INDEX) {
                    val extra = booleanPreferencesKey(slotKeyName("extra_workers", profile))
                    step {
                        val count = getProfileKey(WORKERS_PER_HASH, profile)
                        val stored = prefs[count]
                        if (stored != null) {
                            prefs[count] = countAsItRan(stored, prefs[extra])
                        } else if (profileInUse(prefs, profile)) {
                            prefs[count] = CsqttConstants.Tunnel.WORKERS_BEFORE_DEFAULT_20
                        }
                    }
                    prefs.remove(extra)
                }
            }
            if (from < 10) {
                // 2.6.0, P3: the question before TCP is gone from the app (the operator, 2026-11-27: it made the
                // transport read as unstable), and with it the note that it was answered
                prefs.remove(booleanPreferencesKey("tcp_transport_risk_acknowledged"))
            }
            if (from < 11) {
                // 2.6.0, P3: «Принимать хеши с сервера» is no switch any more (the operator, 2026-11-29: «Always on, no
                // switch» — no reason for an «off» was ever written). A profile that had it off takes the server's
                // hashes from its next connection, as every other one does
                for (profile in CsqttConstants.Profiles.MIN_INDEX..CsqttConstants.Profiles.MAX_INDEX) {
                    prefs.remove(booleanPreferencesKey(slotKeyName("accept_server_hashes", profile)))
                }
            }
            if (from < 12) {
                // 2.6.0, P3: «Доступ к VK» is one field of four ways in place of «Режим хешей» and «Режим кредов»
                // (the operator, 2026-11-29). Every profile's two keys become the pair of one way, the one it ran
                // ([settleVkAccess]); a backup and a settings file written before this step get the same on their way in
                for (profile in CsqttConstants.Profiles.MIN_INDEX..CsqttConstants.Profiles.MAX_INDEX) {
                    step { settleVkAccess(prefs, profile, asItRan = true) }
                }
            }
            if (from < 13) {
                // 2.6.0, P3: ONE VK account for the whole phone (the operator, 2026-12-01: «vk profiles are per phone,
                // not per server or per connection»). Each profile kept a token of its own; the phone now has one
                // selected account, and the profiles' keys go ([vkAccountToPhone])
                step { vkAccountToPhone(prefs) }
                for (profile in CsqttConstants.Profiles.MIN_INDEX..CsqttConstants.Profiles.MAX_INDEX) {
                    PROFILE_VK_TOKEN_KEYS.forEach { prefs.remove(stringPreferencesKey(slotKeyName(it, profile))) }
                }
            }
            if (from < 14) {
                // 2.6.0, P3: «Капча» is no way of «Доступ к VK» any more (the operator, 2026-12-01: «we will have 3
                // options - hashes, via api and bypass api»). A profile on it is on «По хешам» from here («Да,
                // становятся «По хешам»»): its creds become that way's ([settleVkAccess]). How it solved a captcha —
                // its `captcha_mode`, `captcha_solve_method` and the WBV path — stays as it is: those are the row
                // «Капча» of «Дополнительно» now, for every way
                for (profile in CsqttConstants.Profiles.MIN_INDEX..CsqttConstants.Profiles.MAX_INDEX) {
                    step { settleVkAccess(prefs, profile, asItRan = false) }
                }
            }
            if (from < 15) {
                // 2.6.0, P3: a server's own data is the profile's that connects to it, not the VPS record's (the
                // operator, 2026-12-01, of «Удалить VPS из приложения»: the phone forgets how to sign in to the box
                // by SSH, and the profiles and their pool go on working) — [serverDataToProfiles]
                step { serverDataToProfiles(prefs) }
            }
            if (from < 16) {
                // 2.6.0, P3 B5a: «Маршруты» (plan §0 item 21). «RU-зоны» goes: a hidden option, written by no screen. «Список
                // RU доменов» is a flag the core acts on, ON when absent, and no longer copies its domains into the
                // profile's own list as classic's switch did: they are taken back out where it put them
                // ([ruListOutOfOwnDomains]). LAN bypass reads ON when absent: nothing to write, a stored value stays
                for (profile in CsqttConstants.Profiles.MIN_INDEX..CsqttConstants.Profiles.MAX_INDEX) {
                    prefs.remove(booleanPreferencesKey(slotKeyName("exclude_ru_zones_enabled", profile)))
                    step { ruListOutOfOwnDomains(prefs, profile, ruList) }
                }
            }
            if (from < 17) {
                // 2.6.0, P3 card p3-dynamic-streams: «Динамически» is first and the default (the operator, 2026-12-10:
                // «Profiles at 20 move»). A profile at 20 — held, or read as the default while it held none — moves to it;
                // any other count stays; «Потоки на ссылку» keeps what it ran ([streamsToDynamic])
                for (profile in CsqttConstants.Profiles.MIN_INDEX..CsqttConstants.Profiles.MAX_INDEX) {
                    step { streamsToDynamic(prefs, profile) }
                }
            }
            if (from < 18) {
                // 2.6.0, P3 B6a-2 (§1.7): Wi-Fi's three rules become two lists and what any other network gets, every
                // network decided as before ([wifiRulesToLists])
                step { wifiRulesToLists(prefs) }
            }
            prefs[STORE_SCHEMA_VERSION] = STORE_SCHEMA
        }

        /** The server's data as a VPS record held it until step 15, each key with the profile's key it became. */
        private val serverDataMoved: List<Pair<Preferences.Key<*>, Preferences.Key<*>>> by lazy {
            listOf(
                DEPLOY_MAIN_PASSWORD to SERVER_MAIN_PASSWORD, DEPLOY_MAIN_PASSWORD_ENCRYPTED to SERVER_MAIN_PASSWORD_ENCRYPTED,
                DEPLOY_WEB_LOGIN to SERVER_WEB_LOGIN, DEPLOY_WEB_PASSWORD to SERVER_WEB_PASSWORD,
                DEPLOY_WEB_PASSWORD_ENCRYPTED to SERVER_WEB_PASSWORD_ENCRYPTED,
                DEPLOY_SECRET_PATH_ENABLED to SERVER_SECRET_PATH_ENABLED, DEPLOY_SECRET_PATH_UUID to SERVER_SECRET_PATH_UUID,
                DEPLOY_PANEL_CERT to SERVER_PANEL_CERT,
            )
        }

        /**
         * Step 15: what each VPS record holds of its server goes to every profile that links the record — the values
         * as they are stored, a keystore ciphertext too (the key it was encrypted with is the phone's, not the
         * record's) — with the record's address as the profile's panel address, and leaves the record. Two profiles
         * of one record each get a copy, and from here each keeps its own (rare: 2.5.3 had one slot a server). A
         * record no profile links has no profile to hold its server's data: there it is dropped — the record's SSH
         * access stays. A backup written before the step gets the same on its way in (StoreBackup.restore).
         */
        @Suppress("UNCHECKED_CAST")
        internal fun serverDataToProfiles(prefs: MutablePreferences) {
            for (vps in profileIndices) {
                val holders = profileIndices.filter { linkedVps(prefs, it) == vps }
                val host = prefs[getProfileKey(DEPLOY_IP, vps)]
                for (profile in holders) if (!host.isNullOrBlank()) putPanelHost(prefs, profile, host)
                for ((was, now) in serverDataMoved) {
                    val key = getProfileKey(was as Preferences.Key<Any>, vps)
                    val value = prefs[key] ?: continue
                    for (profile in holders) prefs[getProfileKey(now as Preferences.Key<Any>, profile)] = value
                    prefs.remove(key)
                }
                // the pool of calls a record held went with «Через API» (card p3-vk-account-entry): it leaves the record
                for (gone in listOf(DEPLOY_VK_POOL, DEPLOY_VK_POOL_SENT, DEPLOY_VK_POOL_HANDOVER)) prefs.remove(getProfileKey(gone, vps))
            }
        }

        /**
         * Where [profile]'s server's panel answers: the address the app opens the panel at and hands the pool to. A
         * blank one is none. A read-back writes it ([recordFromReadBack]); a settings file's `deploy_ip` is the
         * VPS's address and the panel's at once, as the one field of the form that wrote such files was.
         */
        internal fun putPanelHost(prefs: MutablePreferences, profile: Int, host: String) {
            val key = getProfileKey(SERVER_PANEL_HOST, profile)
            if (host.isBlank()) prefs.remove(key) else prefs[key] = host.trim()
            prefs.remove(getProfileKey(SERVER_PANEL_LOCAL, profile))
        }

        /** A profile's own VK token as the store kept it until step 13: encrypted, from before encryption, and the id it named. */
        private val PROFILE_VK_TOKEN_KEYS = listOf("vk_access_token_encrypted", "vk_access_token", "vk_access_token_user_id")

        /**
         * Step 13, the selection: the phone's account is the one the connection's profile holds, else the one the list
         * took last ([VkAccounts.last]). Before that, every token a profile holds that the list does not — one pasted
         * with no id, or an account the list does not name — is put into the list, the connection's first: no account
         * a profile was using leaves the phone with the profile's keys. A profile's token under an id the list of a
         * 2.6.0 build names is that account: such a list took every sign-in, so its own token of it is the newer one,
         * and is the one kept. 2.5.3 kept no list, and each profile signed in by itself: two profiles on one account
         * hold two tokens, and which is the newer the step cannot know — so the second stays too, under a key of its
         * own (the review's F2: with only the first kept, a profile whose own token still worked could be left with
         * one that does not). Nothing is decrypted here (a step has no key): a token moves as it is stored, and one
         * with no id of its own is keyed by what is stored — so one token two profiles hold can be two rows.
         */
        internal fun vkAccountToPhone(prefs: MutablePreferences) {
            fun held(name: String, profile: Int) = prefs[stringPreferencesKey(slotKeyName(name, profile))]?.takeIf { it.isNotBlank() }
            val connection = connectionOf(prefs)
            var list = prefs[VK_ACCOUNTS].orEmpty()
            var selected: String? = null
            // what the step itself put under each key: an id it put from another profile is no newer sign-in
            val put = HashMap<String, String>()
            for (profile in listOf(connection) + (profileIndices - connection)) {
                val encrypted = held(PROFILE_VK_TOKEN_KEYS[0], profile)
                val plain = held(PROFILE_VK_TOKEN_KEYS[1], profile)
                val stored = encrypted ?: plain ?: continue
                var key = VkAccounts.userId(held(PROFILE_VK_TOKEN_KEYS[2], profile).orEmpty()).ifEmpty { VkAccounts.tokenKey(stored) }
                if (put[key]?.let { it != stored } == true) key = VkAccounts.tokenKey(stored)
                if (key !in VkAccounts.ids(list)) {
                    list = if (encrypted != null) VkAccounts.put(list, key, encrypted, 0L) else VkAccounts.putPlain(list, key, stored)
                    put[key] = stored
                }
                if (profile == connection) selected = key
            }
            if (list != prefs[VK_ACCOUNTS].orEmpty()) prefs[VK_ACCOUNTS] = list
            (selected ?: VkAccounts.last(list))?.let { prefs[VK_ACCOUNT_SELECTED] = it }
        }

        /**
         * «Капча» of «Дополнительно» as a run reads it: the mode, and the path its captcha takes — the app's own for
         * «Авто» and «RJS»; for «WBV» the one «Путь обхода» holds, which stays the profile's while «Капча» is on
         * another choice.
         */
        internal fun captchaChoiceKeys(prefs: MutablePreferences, profile: Int, choice: CaptchaChoice) {
            prefs[getProfileKey(CAPTCHA_MODE, profile)] = choice.mode
            val wbvManual = (prefs[getProfileKey(CAPTCHA_WBV_SOLVE_METHOD, profile)] ?: "auto") != "auto"
            prefs[getProfileKey(CAPTCHA_SOLVE_METHOD, profile)] = if (choice == CaptchaChoice.Wbv && wbvManual) "manual" else "auto"
        }

        /**
         * The store's steps 12 and 14, a backup and a settings file once settled a profile's two mode keys as the pair of
         * one of three ways. Card p3-vk-account-entry left two ways and no migration of any kind (the operator,
         * 2026-12-03): nothing is rewritten — every pair reads as the way [VkAccess.of] makes of it, the way it runs.
         */
        @Suppress("UNUSED_PARAMETER")
        internal fun settleVkAccess(prefs: MutablePreferences, profile: Int, asItRan: Boolean) = Unit

        /**
         * One subscription kept twice becomes one (P3 B3; the operator, 2026-11-27). Twins are the keys fetched at one
         * address ([subscriptionAddress]): the released 2.5.3 kept a link as `https://` and, added again with «Скачивать
         * по HTTP», as `http://`; builds before the address rule did the same for a link typed without its scheme or with
         * its host in other letter case. Each twin refreshed by itself and took the nodes from the other, and an unmarked
         * twin was a way around the marked one's certificate.
         *
         * The one that stays: a marked one ([SubscriptionMeta.allowHttp], or an `http://` key) before an unmarked one, so
         * the mark is never lost; then the one more profiles are on; then the one refreshed last. It keeps its key, its
         * name, its interval and its last outcome, and takes from the others what it lacks: a name, an interval, the
         * later times. One remembered certificate among them is kept. Of two different ones it is the twin's whose last
         * refresh is the OLDER: the newer one may have been taken by a first use with no question, so it is turned away
         * at the next refresh and the question about it is asked — nothing is decided for the user here. Every profile
         * of a dropped twin points to the one that stays, and nothing else of a profile changes. A store without twins
         * is left as it is. A profile may name a key that has no record yet (migrateSubscriptionMeta makes it later):
         * that key is a twin all the same.
         */
        internal fun mergeSubscriptionTwins(prefs: MutablePreferences) {
            val metas = decodeSubscriptionMeta(prefs[SUBSCRIPTION_META])
            val onProfiles = profileIndices.mapNotNull { profile ->
                prefs[getProfileKey(SUBSCRIPTION_URL, profile)]?.trim()?.takeIf { it.isNotEmpty() }?.let { profile to it }
            }
            val twins = (metas.keys + onProfiles.map { it.second }).distinct()
                .groupBy { subscriptionAddress(it) }
                .filter { (address, keys) -> address != null && keys.size > 1 }
            if (twins.isEmpty()) return
            val merged = LinkedHashMap(metas)
            for (keys in twins.values) {
                val records = keys.map { key -> metas[key] ?: SubscriptionMeta(url = key) }
                val stays = records.sortedWith(
                    compareByDescending<SubscriptionMeta> { it.allowHttp || it.url.startsWith("http://", ignoreCase = true) }
                        .thenByDescending { record -> onProfiles.count { it.second == record.url } }
                        .thenByDescending { it.lastUpdatedAt },
                ).first()
                val others = records.filter { it.url != stays.url }
                // the one that stays first, so that it is the one taken where the times cannot tell
                val withLeaf = (listOf(stays) + others).filter { it.certSha256.isNotBlank() }
                val leaf = withLeaf.minByOrNull { it.lastUpdatedAt }
                    ?.takeIf { withLeaf.distinctBy { record -> record.certSha256.lowercase() }.size > 1 }
                    ?: withLeaf.firstOrNull()
                var kept = stays.copy(
                    title = stays.title.ifBlank { others.firstOrNull { it.title.isNotBlank() }?.title.orEmpty() },
                    autoUpdateMinutes = stays.autoUpdateMinutes.takeIf { it > 0 }
                        ?: others.map { it.autoUpdateMinutes }.filter { it > 0 }.minOrNull() ?: 0,
                    lastUpdatedAt = records.maxOf { it.lastUpdatedAt },
                    lastAttemptAt = records.maxOf { it.lastAttemptAt },
                    certSha256 = leaf?.certSha256.orEmpty(), certNotAfter = leaf?.certNotAfter ?: 0L,
                    certKind = leaf?.certKind.orEmpty(), certNames = leaf?.certNames.orEmpty(),
                )
                // a certificate that is the trusted one is not also the one turned away
                if (kept.refusedSha256.isNotBlank() && kept.refusedSha256.equals(kept.certSha256, ignoreCase = true)) {
                    kept = kept.copy(refusedSha256 = "", refusedNotAfter = 0L, refusedKind = "", refusedNames = "")
                }
                others.forEach { merged.remove(it.url) }
                merged[stays.url] = kept
                for ((profile, key) in onProfiles) {
                    if (key != stays.url && key in keys) prefs[getProfileKey(SUBSCRIPTION_URL, profile)] = stays.url
                }
            }
            prefs[SUBSCRIPTION_META] = encodeSubscriptionMeta(merged)
        }

        /**
         * A fresh install's profile waits for a link: most people get a link or a QR code, not a server. Decided once, under
         * its own flag, by what is stored: an install that holds a connection, a link, a subscription, hashes, a deployed
         * server or a chosen mode keeps it (a 2.5.3 install has the flag, so its link modes stay as they are).
         */
        private fun decideDefaultRole(prefs: MutablePreferences) {
            if (prefs[DEFAULT_ROLE_DECIDED] == true) return
            prefs[DEFAULT_ROLE_DECIDED] = true
            val configured = (CsqttConstants.Profiles.MIN_INDEX..CsqttConstants.Profiles.MAX_INDEX).any { profile ->
                listOf(PEER, CSQTT_LINK, SUBSCRIPTION_URL, VK_HASHES, DEPLOY_IP, CONNECTION_PASSWORD,
                    CONNECTION_PASSWORD_ENCRYPTED, CONNECTION_PASSWORD_LOCAL)
                    .any { !prefs[getProfileKey(it, profile)].isNullOrBlank() } ||
                    prefs[getProfileKey(CSQTT_LINK_MODE, profile)] != null
            }
            if (!configured) {
                val profile = prefs[ACTIVE_PROFILE] ?: 0
                prefs[getProfileKey(CSQTT_LINK_MODE, profile)] = true
                // and it is made on «Свой звонок», the default (card p3-vk-account-entry): a profile is made with its way
                // WRITTEN — read from no keys it would be «По хешам», as a 2.5.3 profile is (the review of 4b72f5a, F1)
                writeWayKeys(prefs, profile, VkAccess.Around)
            }
        }

        /** A stored mode becomes the value its reader already maps it to («auto» was auto_api), so nothing behaves otherwise. */
        private fun normalizeVkModes(prefs: MutablePreferences, profile: Int) {
            val hashKey = getProfileKey(VK_HASH_MODE, profile)
            prefs[hashKey]?.let { mode ->
                prefs[hashKey] = when (mode) {
                    "auto", CsqttConstants.VkAutoHash.MODE_AUTO_API -> CsqttConstants.VkAutoHash.MODE_AUTO_API
                    CsqttConstants.VkAutoHash.MODE_AUTO_JS -> CsqttConstants.VkAutoHash.MODE_AUTO_JS
                    else -> CsqttConstants.VkAutoHash.MODE_MANUAL
                }
            }
            val authKey = getProfileKey(VK_AUTH_MODE, profile)
            prefs[authKey]?.let { mode ->
                prefs[authKey] = when (mode) {
                    CsqttConstants.VkAuth.MODE_CAPTCHA -> CsqttConstants.VkAuth.MODE_CAPTCHA
                    CsqttConstants.VkAuth.MODE_AUTO_JS -> CsqttConstants.VkAuth.MODE_AUTO_JS
                    CsqttConstants.VkAuth.MODE_ACCOUNT -> CsqttConstants.VkAuth.MODE_ACCOUNT
                    else -> CsqttConstants.VkAuth.MODE_CALLS
                }
            }
        }

        /**
         * A participant's own hashes never repeat the link's: those come from the link, minus the ones taken out, and a
         * copy in the own list kept a taken-out owner hash in use (older imports stored the owner's hashes as the
         * participant's own, plan §13.2 item 2).
         */
        private fun dropLinkHashesFromOwn(prefs: MutablePreferences, profile: Int) {
            if (prefs[getProfileKey(CSQTT_LINK_MODE, profile)] != true) return
            val linkHashes = parseCsqttLink(prefs[getProfileKey(CSQTT_LINK, profile)].orEmpty())?.serverSet.orEmpty()
            if (linkHashes.isEmpty()) return
            val key = getProfileKey(VK_HASHES, profile)
            val own = prefs[key]?.split(Regex("[,\\s\\n]+"))?.map(String::trim)?.filter(String::isNotEmpty) ?: return
            val kept = own.filterNot { it in linkHashes }
            if (kept.size == own.size) return
            if (kept.isEmpty()) prefs.remove(key) else prefs[key] = kept.joinToString(",")
        }

        private fun <T> getProfileKey(baseKey: Preferences.Key<T>, profile: Int): Preferences.Key<T> {
            if (profile == 0) return baseKey
            val newName = "${baseKey.name}_$profile"
            @Suppress("UNCHECKED_CAST")
            val make = perProfileKeys[baseKey.name]?.make as ((String) -> Preferences.Key<T>)?
            // a key not declared per profile is a mistake ProfileDeleteClearsAllKeysTest catches; the string key is 2.5.3's fallback
            @Suppress("UNCHECKED_CAST")
            return make?.invoke(newName) ?: stringPreferencesKey(newName) as Preferences.Key<T>
        }

        /** The per-profile key names and their groups, for the tests. */
        internal val perProfileKeyGroups: Map<String, ProfileKeyGroup>
            get() = perProfileKeys.mapValues { it.value.group }

        /** Every per-profile key, for the backup (M-42). */
        internal val perProfileDeclarations: Map<String, PerProfileKey> get() = perProfileKeys

        /** The app settings a full backup carries (M-42), by name and stored type. */
        internal val backupGlobalKeys: Map<String, StoredKind> by lazy {
            listOf(
                ACTIVE_PROFILE to StoredKind.INT, CONNECTION_PROFILE to StoredKind.INT, SHOW_SYSTEM_APPS to StoredKind.BOOLEAN,
                SUBSCRIPTION_META to StoredKind.STRING, AUTO_JS_RISK_ACKNOWLEDGED to StoredKind.BOOLEAN,
                VK_DEVICE_ID to StoredKind.STRING,
                AUTO_PAUSE_ON_WIFI to StoredKind.BOOLEAN, CONNECT_AFTER_RESTART to StoredKind.BOOLEAN, SHARE_STOP_WHEN_IDLE to StoredKind.BOOLEAN,
                THEME_MODE to StoredKind.STRING, IS_DYNAMIC_COLOR to StoredKind.BOOLEAN, THEME_PALETTE to StoredKind.STRING,
                UPDATE_CHECK_INTERVAL_HOURS to StoredKind.INT,
                HOME_LAYOUT to StoredKind.STRING, PROFILE_SORT to StoredKind.STRING, PROFILE_ORDER to StoredKind.STRING,
            ).associate { (key, kind) -> key.name to kind }
        }

        /** App state a backup leaves out: this device's flags, update and tunnel state, check results. */
        internal val notBackedUpGlobalKeys: Set<String> by lazy {
            listOf(
                STORE_SCHEMA_VERSION, DEPLOY_PROFILE_NAMES_CLEANED, DEFAULT_ROLE_DECIDED, SPLIT_TUNNEL_WHITELIST_MIGRATED,
                UPDATE_LAST_CHECK_AT, UPDATE_LATEST_VERSION, UPDATE_LAST_ERROR,
                UPDATE_POSTPONE_UNTIL, UPDATE_POSTPONE_VERSION, UPDATE_OFFER,
                CLIENT_ID_CHECK_RESULTS, CONNECTION_GENERATION, TUNNEL_LAST_DIAGNOSTIC, TUNNEL_LAST_DIAGNOSTIC_AT,
                TUNNEL_WAS_RUNNING, TUNNEL_WAS_RUNNING_BOOT, TUNNEL_WAS_RUNNING_UPDATE, TUNNEL_WAS_RUNNING_AT, PROFILE_EPOCH, VK_ACCOUNTS,
                VK_ACCOUNT_SELECTED, VK_ACCOUNT_REFUSED, DION_ACCOUNTS, DION_ACCOUNT_SELECTED, SERVER_LOGINS, SERVER_VK_IDS, BOUND_SERVERS,
                UI_OWNER_MODE, LAST_STOP_CAUSE, LAST_STOP_PROFILE, RUN_PROFILE, DEVICE_KEY, SWG_PANELS,
                // B5f2 (F7): the networks' names and what any other network gets stay on this phone; card B6a-3's file
                // carries them only when asked
                WIFI_PAUSE, WIFI_NO_PAUSE, WIFI_UNKNOWN,
                // this phone's: whether it can share, its own debugging's key, and a hotspot that may be on
                SHARE_ENABLED, SHARE_KEY, SHARE_NET, SHARE_WIFIS, SHARE_LOAN_REFUSED, SHARE_HOTSPOT_BOOT,
                // this phone's too: another app on it was set up with them
                PROXY_MODE, PROXY_PORT, PROXY_PASSWORD,
                // and how «Сервер» is looked at on it
                HIDDEN_LEFTOVERS, ALL_SERVERS,
            ).mapTo(HashSet()) { it.name }
        }

        /** «Только прокси» as stored, null when it is off. A password this phone cannot read is empty: such a run does not start. */
        internal fun readProxy(prefs: Preferences, decrypt: (String?) -> String?): ProxyAccess? =
            if (prefs[PROXY_MODE] != true) null else ProxyAccess(
                port = prefs[PROXY_PORT]?.takeIf { it in ProxyMode.PORTS } ?: ProxyMode.PORT,
                password = decrypt(prefs[PROXY_PASSWORD]).orEmpty(),
            )

        /** The switch. On makes the password where there is none to read, and keeps the one the other app was given. */
        internal fun writeProxyMode(prefs: MutablePreferences, on: Boolean, encrypt: (String) -> String, decrypt: (String?) -> String?) {
            prefs[PROXY_MODE] = on
            if (on && decrypt(prefs[PROXY_PASSWORD]).isNullOrEmpty()) renewProxyPassword(prefs, encrypt)
        }

        internal fun renewProxyPassword(prefs: MutablePreferences, encrypt: (String) -> String) {
            prefs[PROXY_PASSWORD] = encrypt(ProxyMode.newPassword())
        }

        /** The Wi-Fi rules as stored (P3 B6a-2). */
        internal fun readWifiRules(prefs: Preferences) = WifiRules(
            enabled = prefs[AUTO_PAUSE_ON_WIFI] ?: false,
            pause = decodeWifiSsids(prefs[WIFI_PAUSE]),
            noPause = decodeWifiSsids(prefs[WIFI_NO_PAUSE]),
            unknown = WifiUnknown.fromStored(prefs[WIFI_UNKNOWN]),
        )

        /**
         * [name] into «Пауза в этих сетях» ([pause]) or «Без паузы в этих сетях», and out of the other: the sheet's
         * «Добавить вручную» and its move, «Текущая сеть»'s two buttons. False for what is not a network's name.
         */
        internal fun putWifi(prefs: MutablePreferences, name: String, pause: Boolean): Boolean {
            val ssid = normalizeWifiSsid(name) ?: return false
            val current = readWifiRules(prefs)
            prefs[WIFI_PAUSE] = encodeWifiSsids(if (pause) current.pause + ssid else current.pause - ssid)
            prefs[WIFI_NO_PAUSE] = encodeWifiSsids(if (pause) current.noPause - ssid else current.noPause + ssid)
            return true
        }

        /**
         * The question's answer («Пауза здесь» / «Без паузы», on «Главная» or in its notice): taken while the switch is on,
         * whatever «Неизвестные сети» became meanwhile — it is the user's word about that network. False otherwise.
         */
        internal fun answerWifi(prefs: MutablePreferences, name: String, pause: Boolean): Boolean =
            (prefs[AUTO_PAUSE_ON_WIFI] ?: false) && putWifi(prefs, name, pause)

        /**
         * A file that turns the pause on (a backup, a settings file) brings no «Неизвестные сети» of its own: written by
         * an older build, its switch paused on every Wi-Fi, and read as a new install's «Спрашивать» it would pause on none
         * until precise location was granted (card p3-b6a-settings, the review's F1). So a switch on over no stored value
         * keeps «Пауза» — what it did where it was written; a value this phone holds stays. Only for a file written before
         * store step 18 ([fileSchema]): a later build's file is as blind to «Неизвестные сети» and was written where the
         * switch may have meant «Спрашивать» or «Без паузы» — turning those into «Пауза» paused on every Wi-Fi (the
         * verify's V1); such a file leaves the phone's value, and B6a-3's «Сети Wi-Fi» carries it when asked.
         */
        internal fun wifiSwitchFromFile(prefs: MutablePreferences, fileSchema: Int) {
            if (fileSchema < 18 && prefs[AUTO_PAUSE_ON_WIFI] == true && prefs[WIFI_UNKNOWN] == null) {
                prefs[WIFI_UNKNOWN] = WifiUnknown.Pause.stored
            }
        }

        /**
         * The Wi-Fi's networks and «Неизвестные сети» for a full copy that asks for them (P3 B6a-3, «Сети Wi-Fi»): the lists
         * as stored, an absent one left out, and «Неизвестные сети» as it reads — «Спрашивать» left at its default travels
         * as such, never as no value (card B6a-2's verify, its note for this card). The switch is a backed-up setting.
         */
        internal fun wifiForBackup(prefs: Preferences): JSONObject = JSONObject().apply {
            prefs[WIFI_PAUSE]?.let { put(WIFI_PAUSE.name, it) }
            prefs[WIFI_NO_PAUSE]?.let { put(WIFI_NO_PAUSE.name, it) }
            put(WIFI_UNKNOWN.name, readWifiRules(prefs).unknown.stored)
        }

        /** A file's Wi-Fi in place of this phone's ([wifiForBackup]'s three keys): what the file leaves out is left out. */
        internal fun wifiFromBackup(prefs: MutablePreferences, wifi: JSONObject) {
            for (key in listOf(WIFI_PAUSE, WIFI_NO_PAUSE, WIFI_UNKNOWN)) {
                prefs.remove(key)
                (wifi.opt(key.name) as? String)?.let { prefs[key] = it }
            }
            // names the phone could not have written (an edited file) are read as the store reads them, never kept as typed
            prefs[WIFI_PAUSE]?.let { prefs[WIFI_PAUSE] = encodeWifiSsids(decodeWifiSsids(it)) }
            prefs[WIFI_NO_PAUSE]?.let { prefs[WIFI_NO_PAUSE] = encodeWifiSsids(decodeWifiSsids(it)) }
        }

        /** 🗑 of a list's row: out of both; under «Спрашивать» it is asked about again at its next visit. */
        internal fun forgetWifi(prefs: MutablePreferences, name: String) {
            val ssid = normalizeWifiSsid(name) ?: return
            val current = readWifiRules(prefs)
            prefs[WIFI_PAUSE] = encodeWifiSsids(current.pause - ssid)
            prefs[WIFI_NO_PAUSE] = encodeWifiSsids(current.noPause - ssid)
        }

        /**
         * Store step 18: B5f2's rule and its networks as the two lists. «В любой» paused everywhere: «Пауза», its
         * checked networks in «пауза» (they paused anyway), its unchecked ones dropped (they decided nothing); «В
         * отмеченных»: «Без паузы», checked → «пауза», the rest it kept → «без паузы»; «Кроме отмеченных»: «Пауза»,
         * checked → «без паузы», the rest → «пауза». Every network is decided as before. «Не сейчас»'s list goes: the
         * question no longer remembers it. A store that never set the pause up — no rule, no network, the switch not
         * on — is left without a key: a first switch-on starts at «Спрашивать», as a new install's.
         */
        internal fun wifiRulesToLists(prefs: MutablePreferences) {
            val stored = prefs[WIFI_RULE_18]
            val checked = decodeWifiSsids(prefs[WIFI_CHECKED_18])
            val others = decodeWifiSsids(prefs[WIFI_SAVED_18]) - checked
            // set up: a rule or a network chosen, or the switch on; a switch stored off over nothing (2.5.3 stores hold
            // one) is no choice, and a first switch-on then starts at «Спрашивать» like a new install's
            val touched = stored != null || prefs[WIFI_CHECKED_18] != null || prefs[WIFI_SAVED_18] != null ||
                prefs[AUTO_PAUSE_ON_WIFI] == true
            if (touched) {
                val (unknown, pause, noPause) = when (stored) {
                    "blacklist" -> Triple(WifiUnknown.NoPause, checked, others)
                    "whitelist" -> Triple(WifiUnknown.Pause, others, checked)
                    else -> Triple(WifiUnknown.Pause, checked, emptySet())
                }
                prefs[WIFI_UNKNOWN] = unknown.stored
                if (pause.isNotEmpty()) prefs[WIFI_PAUSE] = encodeWifiSsids(pause)
                if (noPause.isNotEmpty()) prefs[WIFI_NO_PAUSE] = encodeWifiSsids(noPause)
            }
            prefs.remove(WIFI_RULE_18)
            prefs.remove(WIFI_CHECKED_18)
            prefs.remove(WIFI_SAVED_18)
            prefs.remove(WIFI_DISMISSED_18)
        }

        internal fun slotKeyName(name: String, index: Int): String = if (index == 0) name else "${name}_$index"

        /**
         * Store step 16's rule for «Список RU доменов», and its restore lines' (an older backup or settings file): on a
         * profile whose list is ON, classic's switch had copied the list's domains into the profile's own black list —
         * they come out, so «Свои домены» holds the user's own. A list that held none of them is left byte for byte.
         */
        internal fun ruListOutOfOwnDomains(prefs: MutablePreferences, profile: Int, ruList: Set<String>) {
            if (ruList.isEmpty() || prefs[getProfileKey(TEMPLATE_DOMAINS_ENABLED, profile)] != true) return
            val black = getProfileKey(DIRECT_DOMAINS_BLACK, profile)
            val stored = prefs[black] ?: prefs[getProfileKey(DIRECT_DOMAINS, profile)] ?: return
            val own = RoutingEntries.parseDomainsFromText(stored)
            val left = own.filterNot(ruList::contains)
            if (left.size == own.size) return
            prefs[black] = left.joinToString(",")
            prefs.remove(getProfileKey(DIRECT_DOMAINS, profile))
        }

        /**
         * Whether a settings file's «Исключения» hold [key] — a «Список RU доменов» or a LAN bypass, both ON when not held
         * (store step 16): a file written before that step ([older]) wrote `false` for one it did not hold, so its `false`
         * is not a value; the profile keeps what it has (the review's F3 of card p3-b5a-routes).
         */
        internal fun fileHolds(exc: org.json.JSONObject, key: String, older: Boolean): Boolean =
            exc.has(key) && !(older && exc.optBoolean(key, true) == false)

        /**
         * Whether a settings file's own black list holds «Список RU доменов»'s domains as classic's switch copied them: a
         * file written before store step 16 ([older]) whose switch was on (the verify's V1 of card p3-b5a-routes).
         */
        internal fun fileCopiedRuList(exc: org.json.JSONObject, older: Boolean): Boolean =
            older && exc.has("direct_domains_black") && exc.optBoolean("template_domains_enabled", false)

        /** Removes every key of [group] from [profile]'s slot: profile 0's are the base keys. */
        internal fun clearProfileKeys(prefs: MutablePreferences, profile: Int, group: ProfileKeyGroup) {
            for ((name, key) in perProfileKeys) {
                if (key.group == group) prefs.remove(key.make(slotKeyName(name, profile)))
            }
        }

        private val profileIndices = CsqttConstants.Profiles.MIN_INDEX..CsqttConstants.Profiles.MAX_INDEX

        // until the store's step 15 opening the deploy tab wrote the secret-path pair into the slot, so the pair alone
        // is not a VPS record (what step 2 goes by on a 2.5.3 store; since step 15 the pair is the profile's)
        private val vpsPresenceIgnored = setOf("deploy_secret_path_enabled", "deploy_secret_path_uuid")

        /**
         * B5b2: VPS record n is the VPS keys with suffix n, profile p the CONNECTION keys with suffix p and its `vps_ref`.
         * A record exists when it holds a value the user gave (a blank string is none).
         */
        internal fun vpsRecordExists(prefs: Preferences, index: Int): Boolean {
            val values = prefs.asMap()
            return perProfileKeys.any { (name, key) ->
                key.group == VPS && name !in vpsPresenceIgnored &&
                    when (val value = values[key.make(slotKeyName(name, index))]) {
                        null -> false
                        is String -> value.isNotBlank()
                        else -> true
                    }
            }
        }

        /** The VPS record [profile] links, or null. */
        internal fun linkedVps(prefs: Preferences, profile: Int): Int? =
            prefs[getProfileKey(VPS_REF, profile)]?.takeIf { it in profileIndices }

        /**
         * K4 (D20): the user has added a server: a VPS record with an address, what «Сервер» lists ([vpsEntries]). The
         * tab is in the bar for them; anyone else has four tabs (D28). A profile whose server's address was typed by hand
         * is no VPS record (csqtt 2.6.1 item 6; the operator, 2026-12-22): it put the tab in the bar over «Серверов пока нет».
         */
        internal fun userHasServer(prefs: Preferences): Boolean =
            profileIndices.any { index -> !prefs[getProfileKey(DEPLOY_IP, index)].isNullOrBlank() }

        /**
         * The VPS record a settings file's server goes to for [profile]: its own, or a free one (the profile's own
         * index when free), cleared and linked — and the profile, which is to hold a server now, is given a secret
         * path for its panel when it has none. Null only when all 32 are taken. (Classic's deploy form wrote through
         * here too, until its writers went with P3 B4b-1.)

         */
        internal fun vpsForWrite(prefs: MutablePreferences, profile: Int): Int? {
            linkedVps(prefs, profile)?.let { return it }
            val linked = profileIndices.mapNotNullTo(HashSet()) { linkedVps(prefs, it) }
            val index = (sequenceOf(profile) + profileIndices.asSequence())
                .firstOrNull { it !in linked && !vpsRecordExists(prefs, it) } ?: return null
            clearProfileKeys(prefs, index, VPS)
            val path = getProfileKey(SERVER_SECRET_PATH_UUID, profile)
            if (prefs[path].isNullOrBlank()) prefs[path] = UUID.randomUUID().toString()
            prefs[getProfileKey(VPS_REF, profile)] = index
            return index
        }

        /** A profile the user has: a peer, a link, a subscription, a VPS record or a name they gave it (M-39). */
        internal fun profileInUse(prefs: Preferences, profile: Int): Boolean =
            listOf(PEER, CSQTT_LINK, SUBSCRIPTION_URL, PROFILE_NAME, PROFILE_NAME_OVERRIDE)
                .any { !prefs[getProfileKey(it, profile)].isNullOrBlank() } ||
                linkedVps(prefs, profile) != null || prefs[getProfileKey(PROFILE_ADDED, profile)] == true

        /** [profile]'s check results without those of [hashes] (see forgetVkHashCheckResults); the others are kept. */
        internal fun forgetVkHashCheckResultsKeys(prefs: MutablePreferences, profile: Int, hashes: Set<String>) {
            val key = getProfileKey(VK_HASH_CHECK_RESULTS, profile)
            val results = VkHashValidationCodec.decode(prefs[key] ?: "{}")
            if (hashes.any(results::containsKey)) prefs[key] = VkHashValidationCodec.encode(results - hashes)
        }

        /** A slot's profile was replaced: saved form state of the old one must not reach it (see PROFILE_EPOCH). */
        internal fun bumpProfileEpoch(prefs: MutablePreferences) {
            prefs[PROFILE_EPOCH] = epochOf(prefs) + 1
        }

        internal fun epochOf(prefs: Preferences): Int = prefs[PROFILE_EPOCH] ?: 0

        private fun callLinks(prefs: Preferences, profile: Int): List<String> =
            prefs[getProfileKey(VK_HASHES, profile)].orEmpty().split(Regex("[,\\s]+")).filter(String::isNotEmpty)

        /**
         * A link made for [profile] under [epoch], after its own ones; false, and nothing written, when a profile was deleted
         * or added since: the slot may hold another connection by now, or none — and a write into an emptied one would refuse
         * its «Вернуть» (restoreRemovedKeys).
         */
        internal fun addCallLinkKeys(prefs: MutablePreferences, profile: Int, link: String, epoch: Int): Boolean {
            if (epochOf(prefs) != epoch) return false
            val held = callLinks(prefs, profile)
            if (link !in held) prefs[getProfileKey(VK_HASHES, profile)] = (held + link).joinToString(",")
            return true
        }

        /**
         * The sheet's [links] stored for [profile] — and, after them, a link stored since that the sheet never showed ([seen]:
         * those it did): one made while the sheet was not looking is not lost to a save of older fields. The same links of each
         * kind in the same order are left as they are stored ([LinkTabs.sameByKind]).
         */
        internal fun saveCallLinksKeys(prefs: MutablePreferences, profile: Int, links: List<String>, seen: Set<String>) {
            val held = callLinks(prefs, profile)
            val next = links + held.filter { it !in seen && it !in links }
            if (!LinkTabs.sameByKind(held, next)) prefs[getProfileKey(VK_HASHES, profile)] = next.joinToString(",")
        }

        /**
         * Deletes [profile]: every connection key, its VPS link with them; the VPS record stays (M-41). When it was the
         * connection, the row that stood before it on the main screen takes its place (connectionAfter; [gone] are the
         * profiles deleted with it, never chosen); with none left it stays on the emptied slot in the mode it had. When
         * it was the profile the screens show, they show the connection. The last profile of a subscription takes the
         * subscription's metadata with it, so an auto-update does not bring the node back.
         */
        internal fun deleteProfileKeys(prefs: MutablePreferences, profile: Int, gone: Set<Int> = setOf(profile)) {
            val linkMode = prefs[getProfileKey(CSQTT_LINK_MODE, profile)]
            val subscription = prefs[getProfileKey(SUBSCRIPTION_URL, profile)]?.trim().orEmpty()
            // read before anything is cleared: whether this is the connection, and who takes its place
            val wasConnection = connectionOf(prefs) == profile
            val heir = if (wasConnection) connectionAfter(prefs, gone + profile) else null
            val record = linkedVps(prefs, profile)
            clearProfileKeys(prefs, profile, CONNECTION)
            // the server account id this profile's panel last said (one account one place) goes with it (the review's F8)
            prefs[SERVER_VK_IDS]?.let { raw ->
                val root = runCatching { JSONObject(raw) }.getOrElse { JSONObject() }
                if (root.has(profile.toString())) {
                    root.remove(profile.toString())
                    prefs[SERVER_VK_IDS] = root.toString()
                }
            }
            // a record with no address is in no list of «Сервер» (an older build's half-filled form), so nothing could
            // ever delete the SSH password or key it holds: it goes with the last profile that linked it (B4a's F18)
            if (record != null && prefs[getProfileKey(DEPLOY_IP, record)].isNullOrBlank() && profileIndices.none { linkedVps(prefs, it) == record }) {
                clearProfileKeys(prefs, record, VPS)
            }
            bumpProfileEpoch(prefs)
            // a run whose profile is deleted (allowed while paused on Wi-Fi) follows the connection from now on
            if (prefs[RUN_PROFILE] == profile) prefs.remove(RUN_PROFILE)
            if (prefs[LAST_STOP_PROFILE] == profile) prefs.remove(LAST_STOP_PROFILE)
            // the user's own order forgets the slot: the next profile to take it is a new one, after those it names
            prefs[PROFILE_ORDER]?.let { stored ->
                val order = ProfileOrder.decode(stored)
                if (profile in order) prefs[PROFILE_ORDER] = ProfileOrder.encode(order - profile)
            }
            if (wasConnection) {
                // the row that stood before it on the main screen, else the one after it (connectionAfter); with no
                // profile left the emptied slot stays the connection, in the mode it had. The connection is always on the
                // main screen, so one that was off it comes onto it
                val next = heir ?: profile
                prefs[CONNECTION_PROFILE] = next
                prefs.remove(getProfileKey(PROFILE_HIDDEN, next))
                if (next == profile && linkMode != null) prefs[getProfileKey(CSQTT_LINK_MODE, profile)] = linkMode
            }
            // the profile the screens showed is gone: they show the connection
            if ((prefs[ACTIVE_PROFILE] ?: CsqttConstants.Profiles.MIN_INDEX) == profile) prefs[ACTIVE_PROFILE] = connectionOf(prefs)
            if (subscription.isNotEmpty() &&
                profileIndices.none { prefs[getProfileKey(SUBSCRIPTION_URL, it)]?.trim() == subscription }
            ) {
                val meta = decodeSubscriptionMeta(prefs[SUBSCRIPTION_META]).toMutableMap()
                if (meta.remove(subscription) != null) prefs[SUBSCRIPTION_META] = encodeSubscriptionMeta(meta)
            }
        }

        /** Deletes VPS record [index] and every link to it; the profiles keep their connection (M-41, M-104). */
        internal fun deleteVpsKeys(prefs: MutablePreferences, index: Int) {
            clearProfileKeys(prefs, index, VPS)
            // the slot is the next VPS's
            hideLeftovers(prefs, index, emptySet())
            for (profile in profileIndices) {
                if (linkedVps(prefs, profile) == index) prefs.remove(getProfileKey(VPS_REF, profile))
            }
        }

        /** The leftovers of VPS [index] that are hidden, by their names. */
        internal fun hiddenLeftovers(prefs: Preferences, index: Int): Set<String> =
            prefs[HIDDEN_LEFTOVERS].orEmpty().filter { it.startsWith("$index|") }.mapTo(HashSet()) { it.substringAfter('|') }

        internal fun hideLeftovers(prefs: MutablePreferences, index: Int, names: Set<String>) {
            val kept = prefs[HIDDEN_LEFTOVERS].orEmpty().filterNot { it.startsWith("$index|") } + names.map { "$index|$it" }
            if (kept.isEmpty()) prefs.remove(HIDDEN_LEFTOVERS) else prefs[HIDDEN_LEFTOVERS] = kept.toSet()
        }

        /** P3 B4a: the VPS records «Сервер» lists — those with an address to sign in to — in the order of their slots. */
        internal fun vpsEntries(prefs: Preferences): List<VpsEntry> = profileIndices.mapNotNull { index ->
            val host = prefs[getProfileKey(DEPLOY_IP, index)]?.trim().orEmpty()
            if (host.isEmpty()) return@mapNotNull null
            VpsEntry(
                index = index,
                name = prefs[getProfileKey(DEPLOY_SERVER_NAME, index)]?.trim().orEmpty(),
                host = host,
                sshPort = prefs[getProfileKey(DEPLOY_SSH_PORT, index)]?.trim()?.toIntOrNull() ?: CsqttConstants.Network.DEFAULT_SSH_PORT,
                login = prefs[getProfileKey(DEPLOY_LOGIN, index)]?.trim().orEmpty(),
                byKey = prefs[getProfileKey(SSH_KEYS_MODE, index)] == true,
                profiles = profileIndices.filter { linkedVps(prefs, it) == index },
                appKey = prefs[getProfileKey(SSH_KEYS_MODE, index)] == true && !prefs[getProfileKey(SSH_APP_KEY_PUB, index)].isNullOrBlank(),
            )
        }

        /**
         * The slot a new VPS record takes: one that holds no record and that no profile links. A record is nobody's
         * shadow any more — it takes no profile's index for itself and gives no profile a link («Добавить VPS» adds a
         * VPS, not a profile). Null when all 32 are taken.
         */
        internal fun freeVpsIndex(prefs: Preferences): Int? {
            val linked = profileIndices.mapNotNullTo(HashSet()) { linkedVps(prefs, it) }
            return profileIndices.firstOrNull { it !in linked && !vpsRecordExists(prefs, it) }
        }

        /** What deleting VPS record [index] does to the profiles that link it (see [deleteVpsKeysAndProfiles]). */
        internal fun vpsDeletePreview(prefs: Preferences, index: Int): VpsDeletePreview {
            val linked = profileIndices.filter { linkedVps(prefs, it) == index }
            val (keep, shadows) = linked.partition { profile ->
                listOf(PEER, CSQTT_LINK, SUBSCRIPTION_URL).any { !prefs[getProfileKey(it, profile)].isNullOrBlank() }
            }
            return VpsDeletePreview(keep, shadows)
        }

        /**
         * «Удалить VPS из приложения» (the operator, 2026-12-01): the phone forgets how it signs in to the VPS — record
         * [index] and every link to it — and nothing else. Every profile that linked it stays a profile, with its
         * server's data, which are its own (the store's step 15): each is given, as its own, the name it showed (a
         * name it had from the record would go with the record; and a slot that held nothing but the record — 2.5.3's
         * deploy-only slot — is a profile by that name from here on, so the panel's sign-in and pool it holds are
         * neither lost nor left in an empty slot for the next profile to take: card p3-server-data's carry).
         * [withProfiles] («Удалить и профили», for a server that is gone) takes the profiles too. Returns those deleted.
         */
        internal fun deleteVpsKeysAndProfiles(prefs: MutablePreferences, index: Int, withProfiles: Boolean): Set<Int> {
            val preview = vpsDeletePreview(prefs, index)
            val linked = preview.keep + preview.shadows
            val gone = if (withProfiles) linked.toSet() else emptySet()
            if (!withProfiles) {
                val recordName = prefs[getProfileKey(DEPLOY_SERVER_NAME, index)]?.trim().orEmpty()
                val address = prefs[getProfileKey(DEPLOY_IP, index)]?.trim().orEmpty()
                for (profile in linked) {
                    val name = getProfileKey(PROFILE_NAME, profile)
                    if (!prefs[name].isNullOrBlank()) continue
                    // a slot that dials nothing is called by its server from here on: the record's name, else its address
                    if (recordName.isNotEmpty()) prefs[name] = recordName
                    else if (profile in preview.shadows) prefs[name] = address.ifEmpty { storedProfileName(prefs, profile) }
                }
            }
            deleteVpsKeys(prefs, index)
            for (profile in gone) deleteProfileKeys(prefs, profile, gone)
            return gone
        }

        /**
         * A subscription node into its slot (M-170): the owner's link as served, in link mode, so its hashes stay the server's
         * («с сервера», masked, never the profile's own); a link's token is not read (card p3-vk-account-entry). A slot that held the
         * node in owner mode (2.5.3) loses the peer and password the link now carries; its stored hashes go only when the
         * link carries hashes (2.5.3's rule: a node without hashes left the participant's own hashes there).
         */
        internal fun writeSubscriptionNode(
            prefs: MutablePreferences,
            write: SubscriptionProfileWrite,
            now: Long = System.currentTimeMillis(),
        ) {
            val profile = write.profile
            if (write.link.isBlank()) return
            // a node that takes a free slot is added now; one refreshed in its slot keeps what it has, which for a node
            // from before the dates were kept is none
            val taken = !profileInUse(prefs, profile)
            val made = holdsNoConnection(prefs, profile)
            startCleanIfFree(prefs, profile)
            if (taken) stampAdded(prefs, profile, now)
            useParticipantLink(prefs, profile, write.link.trim())
            // the node's `calls` is the server's way: a profile made from it takes it, a refreshed one follows it unless the
            // user picked (D10)
            writeServerWay(prefs, profile, parseCsqttLink(write.link.trim())?.calls, made)
            writeServerProv(prefs, profile, parseCsqttLink(write.link.trim())?.prov)

            val power = write.power?.coerceIn(1, CsqttConstants.Tunnel.MAX_WORKERS)
            val storedWorkers = prefs[getProfileKey(WORKERS_PER_HASH, profile)]
            val targetWorkers = when {
                power == null -> storedWorkers ?: CsqttConstants.Tunnel.DEFAULT_WORKERS
                // a new node starts where every new profile does: «Динамически» (card p3-dynamic-streams), whose top the
                // server's power caps as a ceiling (a count below it would be min(power, the default)); above it is the
                // user's own choice on the slider
                storedWorkers == null -> power.coerceAtMost(CsqttConstants.Tunnel.DEFAULT_WORKERS)
                else -> storedWorkers.coerceAtMost(power)
            }
            prefs[getProfileKey(WORKERS_PER_HASH, profile)] = WorkerCountPolicy.normalize(
                targetWorkers,
                maximum = power ?: CsqttConstants.Tunnel.MAX_WORKERS,
            )

            val title = write.title.trim()
            val nodeName = write.nodeName.trim()
            val previousNode = prefs[getProfileKey(SUBSCRIPTION_NODE, profile)].orEmpty()
            val currentName = prefs[getProfileKey(PROFILE_NAME, profile)]
            val defaultName = defaultProfileName(profile)
            val renameAllowed = currentName.isNullOrBlank() ||
                currentName == defaultName ||
                currentName == previousNode
            if (renameAllowed) {
                if (nodeName.isEmpty() || nodeName == defaultName) {
                    prefs.remove(getProfileKey(PROFILE_NAME, profile))
                } else {
                    prefs[getProfileKey(PROFILE_NAME, profile)] = nodeName
                }
            }

            prefs[getProfileKey(SUBSCRIPTION_URL, profile)] = write.url.trim()
            if (title.isEmpty()) {
                prefs.remove(getProfileKey(SUBSCRIPTION_TITLE, profile))
            } else {
                prefs[getProfileKey(SUBSCRIPTION_TITLE, profile)] = title
            }
            if (write.subUuid.isNullOrBlank()) {
                prefs.remove(getProfileKey(SUBSCRIPTION_UUID, profile))
            } else {
                prefs[getProfileKey(SUBSCRIPTION_UUID, profile)] = write.subUuid
            }
            prefs[getProfileKey(SUBSCRIPTION_NODE, profile)] = nodeName
            if (power == null) {
                prefs.remove(getProfileKey(SUBSCRIPTION_POWER, profile))
            } else {
                prefs[getProfileKey(SUBSCRIPTION_POWER, profile)] = power
            }
        }

        /**
         * [profile] connects through the owner's [link]. Coming from owner mode, the slot's connection fields go (the link
         * carries peer, port and password), and its stored hashes follow 2.5.3's refresh rule (the operator, 2026-11-20):
         * a link with hashes means the stored ones were the node's, so they go (a hash the owner revoked meanwhile must not
         * survive as the participant's own); a link without hashes means they are the participant's own, so they stay.
         * The way to VK is not touched here: a profile MADE from a link takes the link's `calls` where it is made
         * ([writeWayKeys]; card p3-vk-account-entry — item 20's first-link rule went with «Через API»).
         */
        private fun useParticipantLink(prefs: MutablePreferences, profile: Int, link: String) {
            if (prefs[getProfileKey(CSQTT_LINK_MODE, profile)] != true) {
                listOf(
                    PEER, SERVER_PEER_PORT, CONNECTION_PASSWORD_LOCAL, CONNECTION_PASSWORD,
                    CONNECTION_PASSWORD_ENCRYPTED, LINK_HASHES_REMOVED,
                ).forEach { prefs.remove(getProfileKey(it, profile)) }
                if (parseCsqttLink(link)?.hashes.orEmpty().isNotEmpty()) prefs.remove(getProfileKey(VK_HASHES, profile))
            }
            writeLinkKeys(prefs, profile, link)
            prefs[getProfileKey(CSQTT_LINK_MODE, profile)] = true
        }

        /**
         * Store step 3 (M-170): a 2.5.3 subscription slot in owner mode becomes the participant link it came from. Built
         * from the stored fields, as no original link was kept; skipped while its password is not readable here (the
         * keystore is not), and then its next refresh converts it.
         */
        internal fun subscriptionSlotToLink(prefs: MutablePreferences, profile: Int) {
            val url = prefs[getProfileKey(SUBSCRIPTION_URL, profile)]?.trim()
            if (url.isNullOrEmpty()) return
            if (prefs[getProfileKey(CSQTT_LINK_MODE, profile)] == true) return
            // a subscription that refreshes is converted by its next refresh, from the link it serves, which tells the
            // owner's hashes from the participant's own; only the ones that never refresh are rebuilt here (review F1)
            if ((decodeSubscriptionMeta(prefs[SUBSCRIPTION_META])[url]?.autoUpdateMinutes ?: 0) > 0) return
            val peer = prefs[getProfileKey(PEER, profile)]?.trim().orEmpty()
            if (peer.isEmpty()) return
            val host = if (peer.startsWith("[")) peer.substringAfter('[').substringBefore(']') else peer
            if (host.isEmpty() || host.contains(':') && !peer.startsWith("[")) return
            val port = prefs[getProfileKey(SERVER_PEER_PORT, profile)] ?: CsqttConstants.Network.DEFAULT_SERVER_PEER_PORT
            val password = (prefs[getProfileKey(CONNECTION_PASSWORD_LOCAL, profile)]
                ?: prefs[getProfileKey(CONNECTION_PASSWORD, profile)])?.takeIf { it.isNotBlank() } ?: return
            val hashes = prefs[getProfileKey(VK_HASHES, profile)].orEmpty()
                .split(Regex("[,\\s]+")).map(String::trim).filter(String::isNotEmpty).distinct()
            val link = com.csqtt.client.ui.legacy.utils.formatCsqttLink(
                host = host,
                peer = port,
                password = password,
                hashes = hashes,
                power = prefs[getProfileKey(SUBSCRIPTION_POWER, profile)],
            )
            // a link the parser refuses (more than 6 hashes, a short one) would leave a profile that cannot connect
            parseCsqttLink(link) ?: return
            useParticipantLink(prefs, profile, link)
        }

        /**
         * A new profile written into a free slot starts clean: no VK keys or lists left by an older profile there (M-40).
         * The active slot's keys are the settings the user is looking at, so they stay.
         */
        internal fun startCleanIfFree(prefs: MutablePreferences, profile: Int) {
            if (!profileInUse(prefs, profile) && profile != (prefs[ACTIVE_PROFILE] ?: CsqttConstants.Profiles.MIN_INDEX)) {
                clearProfileKeys(prefs, profile, CONNECTION)
            }
        }

        /** The profiles that are nodes of the subscription [url]. */
        internal fun subscriptionSlots(prefs: Preferences, url: String): Set<Int> =
            profileIndices.filter { prefs[getProfileKey(SUBSCRIPTION_URL, it)].orEmpty() == url }.toSet()

        /**
         * «Удалить подписку»: every node of [url] and its metadata, in one write. The nodes are all gone for the
         * connection's heir (connectionAfter): a node that is deleted a moment later is never chosen.
         */
        internal fun clearSubscriptionKeys(prefs: MutablePreferences, url: String) {
            val slots = subscriptionSlots(prefs, url)
            for (slot in slots) deleteProfileKeys(prefs, slot, gone = slots)
            val key = url.trim()
            val meta = decodeSubscriptionMeta(prefs[SUBSCRIPTION_META]).toMutableMap()
            if (key.isNotEmpty() && meta.remove(key) != null) prefs[SUBSCRIPTION_META] = encodeSubscriptionMeta(meta)
        }

        /**
         * S8: [hashes] become [profile]'s received set when it is a link profile; a set equal to the link's own is
         * dropped (nothing to replace). True when the stored value changed.
         */
        internal fun receivedHashesKeys(
            prefs: MutablePreferences,
            profile: Int,
            hashes: List<String>,
            sourceLink: String,
            now: Long = System.currentTimeMillis(),
            /** Card p3-dion (the review's F15): the server's «Провайдер» the push names; null — a caller that read none. */
            prov: String? = null,
        ): Boolean {
            if (profile !in profileIndices || prefs[getProfileKey(CSQTT_LINK_MODE, profile)] != true) return false
            // only while the profile still holds the link the run started with (review F2): a new link takes no old set
            val stored = prefs[getProfileKey(CSQTT_LINK, profile)].orEmpty()
            if (stored != sourceLink) return false
            val link = parseCsqttLink(stored) ?: return false
            // the push is the server's word as of now, as a link's or a subscription's: the user's own pick still wins
            if (prov != null) writeServerProv(prefs, profile, prov)
            val key = getProfileKey(RECEIVED_HASHES, profile)
            val before = prefs[key]
            if (hashes.isEmpty() || hashes == link.serverSet) prefs.remove(key) else prefs[key] = hashes.joinToString(",")
            // the server's word on this link's hashes is as of now, also when it changes nothing. The same word again
            // within ten minutes is not written: every reconnect brings it, and a write wakes every reader of the store
            val stamp = getProfileKey(RECEIVED_HASHES_AT, profile)
            val changed = prefs[key] != before
            val stamped = prefs[stamp]
            if (hashes.isNotEmpty() && (changed || stamped == null || now - stamped >= RECEIVED_HASHES_STAMP_EVERY_MS)) prefs[stamp] = now
            return changed
        }

        /** «Потоки на хеш» of [profile]: 1–10, 3 until it is set. */
        internal fun streamsPerHashOf(prefs: Preferences, profile: Int): Int =
            PerHashStreams.held(prefs[getProfileKey(STREAMS_PER_HASH, profile)] ?: CsqttConstants.Tunnel.STREAMS_PER_HASH_DEFAULT)

        /** The phone's selected Dion account (card p3-dion-account): its key; null when none is, or the list no longer holds it. */
        internal fun selectedDionAccount(prefs: Preferences): String? =
            prefs[DION_ACCOUNT_SELECTED]?.takeIf { it in DionAccounts.ids(prefs[DION_ACCOUNTS].orEmpty()) }

        /** The phone's selected VK account: its key in the list; null when none is selected, or the list no longer holds it. */
        internal fun selectedVkAccount(prefs: Preferences): String? =
            prefs[VK_ACCOUNT_SELECTED]?.takeIf { it in VkAccounts.ids(prefs[VK_ACCOUNTS].orEmpty()) }

        /**
         * A sign-in's token, or one pasted by hand: its account is in the list from here, and is the phone's selected one
         * (card p3-vk-phone-account: «a sign-in or a pasted token adds the account and selects it»). Under [userId]
         * when it names one; else under the key the list already holds this [token] by, or a new one. A token is one
         * account: any other entry that holds it gives way. What VK said of the account before is no longer said — it
         * has a token again.
         */
        internal fun saveVkAccountKeys(
            prefs: MutablePreferences,
            token: String,
            userId: String,
            expiresAtMs: Long,
            encrypt: (String) -> String,
            decrypt: (String?) -> String?,
        ) {
            if (token.isBlank()) return
            val list = prefs[VK_ACCOUNTS].orEmpty()
            val holds = VkAccounts.holding(list, token, decrypt)
            val key = VkAccounts.userId(userId).ifEmpty { holds.firstOrNull() ?: VkAccounts.tokenKey(token) }
            prefs[VK_ACCOUNTS] = VkAccounts.put(VkAccounts.remove(list, holds), key, encrypt(token), expiresAtMs)
            prefs[VK_ACCOUNT_SELECTED] = key
        }

        /**
         * «Аккаунты VK»: the account [key] of the list becomes the phone's selected one — for every connection. False
         * when it is not in the list or its token cannot be read; nothing is written then. An account VK refused may be
         * chosen again, and is then no longer marked: the mark says what VK said of an account the user has not
         * chosen since.
         */
        internal fun selectVkAccountKeys(prefs: MutablePreferences, key: String, decrypt: (String?) -> String?): Boolean {
            val list = prefs[VK_ACCOUNTS].orEmpty()
            if (VkAccounts.token(list, key, decrypt).isBlank()) return false
            VkAccounts.chosen(list, key).let { if (it != list) prefs[VK_ACCOUNTS] = it }
            prefs[VK_ACCOUNT_SELECTED] = key
            return true
        }

        /**
         * «Удалить» in «Аккаунты VK» (card p3-vk-refusal-codes; the operator, 2026-11-28): the account leaves the phone,
         * so that «удалён с этого телефона» is so. An account is its key and its token: the entry [key] goes, with any
         * other entry that holds the same token. When the selected account went with them, none is selected: the app
         * picks no other by itself.
         */
        internal fun removeVkAccountKeys(prefs: MutablePreferences, key: String, decrypt: (String?) -> String?) {
            val list = prefs[VK_ACCOUNTS] ?: return
            val gone = VkAccounts.holding(list, VkAccounts.token(list, key, decrypt), decrypt) + key
            val kept = VkAccounts.remove(list, gone)
            if (kept != list) prefs[VK_ACCOUNTS] = kept
            if (prefs[VK_ACCOUNT_SELECTED] in gone) prefs.remove(VK_ACCOUNT_SELECTED)
        }

        /**
         * The way a profile MADE now takes (card p3-vk-account-entry; plan VK-ACCOUNT-ENTRY §3.1, §4a.4): written, never
         * read from the keys' absence — «Свой звонок» for «Вручную», a deploy's own profile on a server of the default,
         * a link or a node that names none; «По хешам» for a link, a node or a server that says `calls=hashes`.
         */
        internal fun writeWayKeys(prefs: MutablePreferences, profile: Int, access: VkAccess) {
            prefs[getProfileKey(VK_HASH_MODE, profile)] = access.hashMode
            prefs[getProfileKey(VK_AUTH_MODE, profile)] = access.authMode
        }

        /**
         * D10 (card p3-teams-guests; the operator, 2026-12-08: «the profile follows the server unless the user picked»):
         * the server's way [calls] for [profile], from a link, a subscription's node or a server's read-back — every one,
         * not only the first. The way that runs follows it while the user has not picked; a pick holds until «Как на
         * сервере» ([followServerWay]). A profile [made] from it now starts following. One made before this card and
         * never written by a server since holds what it stored as the user's when that is not the server's way: the
         * first server value cannot tell a pick from a link's start, and no store step rewrites a stored pair (the
         * operator, 2026-12-03).
         */
        internal fun writeServerWay(prefs: MutablePreferences, profile: Int, calls: String?, made: Boolean) {
            val server = VkAccess.ofCalls(calls)
            val serverKey = getProfileKey(VK_CALLS_SERVER, profile)
            val pickedKey = getProfileKey(VK_CALLS_PICKED, profile)
            val first = prefs[serverKey] == null
            prefs[serverKey] = server.calls
            if (made) {
                prefs.remove(pickedKey)
            } else if (prefs[pickedKey] == true) {
                return
            } else if (first && prefs[getProfileKey(VK_AUTH_MODE, profile)] != null &&
                VkAccess.of(prefs[getProfileKey(VK_HASH_MODE, profile)], prefs[getProfileKey(VK_AUTH_MODE, profile)]) != server
            ) {
                prefs[pickedKey] = true
                return
            }
            writeWayKeys(prefs, profile, server)
        }

        /** Card p3-dion: the provider [profile]'s server names ([Provider.of]: none is VK). */
        internal fun writeServerProv(prefs: MutablePreferences, profile: Int, prov: String?) {
            val key = getProfileKey(PROV_SERVER, profile)
            prefs[key] = Provider.of(prov)
        }

        /** Card p3-dion: the provider a run of [profile] takes — the user's pick, else the server's, else VK. */
        internal fun providerOf(prefs: Preferences, profile: Int): String =
            clientSetOf(prefs, profile).prov?.takeIf { FIXED_PROV !in leftOf(prefs, profile) }
                ?: Provider.of(prefs[getProfileKey(PROV_USER, profile)] ?: prefs[getProfileKey(PROV_SERVER, profile)])

        /** Card p3-dion: the server's provider of [profile] and whether the user picked one (the list's «Как на сервере»). */
        internal fun serverProvOf(prefs: Preferences, profile: Int): Pair<String, Boolean> =
            Provider.of(prefs[getProfileKey(PROV_SERVER, profile)]) to (prefs[getProfileKey(PROV_USER, profile)] != null)

        /** D10: the user picked [access] for [profile] — it holds through every refresh until «Как на сервере». */
        internal fun pickWayKeys(prefs: MutablePreferences, profile: Int, access: VkAccess) {
            writeWayKeys(prefs, profile, access)
            prefs[getProfileKey(VK_CALLS_PICKED, profile)] = true
            // a way the owner fixed is picked over by the failure screen, or where no run can start on it (wayCannotStart): the pick holds
            if (clientSetOf(prefs, profile).calls != null) leaveFixed(prefs, profile, FIXED_CALLS, left = true)
        }

        /** The client settings [profile]'s server's owner fixed (card p3-controls-app). */
        internal fun clientSetOf(prefs: Preferences, profile: Int): ClientSet = ClientSet.stored(prefs[getProfileKey(CLIENT_SET, profile)])

        /** The settings of [clientSetOf] the user left from the failure screen, whose buttons work under a lock too. */
        private fun leftOf(prefs: Preferences, profile: Int): Set<String> =
            prefs[getProfileKey(CLIENT_SET_LEFT, profile)].orEmpty().split(',').filter(String::isNotEmpty).toSet()

        private fun leaveFixed(prefs: MutablePreferences, profile: Int, name: String, left: Boolean) {
            val key = getProfileKey(CLIENT_SET_LEFT, profile)
            val now = leftOf(prefs, profile)
            val then = if (left) now + name else now - name
            if (then == now) return
            if (then.isEmpty()) prefs.remove(key) else prefs[key] = then.sorted().joinToString(",")
        }

        /** «Звонки» run the way the owner fixed whatever the user picked; the profile's own pair is not written by it. */
        private fun callsFixed(prefs: Preferences, profile: Int): Boolean =
            clientSetOf(prefs, profile).calls != null && FIXED_CALLS !in leftOf(prefs, profile)

        /** The way a run of [profile] takes: the server's where the owner fixed it, else the profile's own pair. */
        internal fun wayOf(prefs: Preferences, profile: Int): VkAccess =
            if (callsFixed(prefs, profile)) {
                VkAccess.ofCalls(clientSetOf(prefs, profile).calls)
            } else {
                VkAccess.of(prefs[getProfileKey(VK_HASH_MODE, profile)], prefs[getProfileKey(VK_AUTH_MODE, profile)])
            }

        /** What the screens lock of [profile], and which of it a pick of the failure screen stands over. */
        internal fun fixedOf(prefs: Preferences, profile: Int): FixedSettings {
            val left = leftOf(prefs, profile)
            return FixedSettings(
                set = clientSetOf(prefs, profile),
                callsLeft = FIXED_CALLS in left,
                provLeft = FIXED_PROV in left,
                stopped = prefs[LAST_STOP_CAUSE].takeIf { prefs[LAST_STOP_PROFILE] == profile },
            )
        }

        /** The last stop the user did not ask for, and whose it was; null [cause]: none any more. */
        internal fun noteStopKeys(prefs: MutablePreferences, cause: String?, profile: Int) {
            if (cause == null) prefs.remove(LAST_STOP_CAUSE) else prefs[LAST_STOP_CAUSE] = cause
            if (cause == null || profile < 0) prefs.remove(LAST_STOP_PROFILE) else prefs[LAST_STOP_PROFILE] = profile
        }

        /**
         * The set [profile]'s server sent now, null when it sends none (an older server): stored as it is, the user's own
         * values untouched. Another set than the one held ends the picks made over it.
         */
        internal fun noteClientSetKeys(prefs: MutablePreferences, profile: Int, set: ClientSet?) {
            if ((set ?: ClientSet.NONE) == clientSetOf(prefs, profile)) return
            prefs.remove(getProfileKey(CLIENT_SET_LEFT, profile))
            val key = getProfileKey(CLIENT_SET, profile)
            if (set == null || set.isEmpty) prefs.remove(key) else prefs[key] = set.toJson()
        }

        /** [profile] is another server's, or another key's, from here: what the first one's owner fixed and forced goes. */
        private fun dropOwnersKeys(prefs: MutablePreferences, profile: Int) {
            noteClientSetKeys(prefs, profile, null)
            val rule = getProfileKey(SERVER_ROUTING_RULE, profile)
            if (prefs[rule]?.let(::parseServerRoutingRule)?.forced == true) prefs.remove(rule)
        }

        /** D10, D18: «Как на сервере» — the pick goes, the profile runs the server's way («Свой звонок» if it named none). */
        internal fun followServerWayKeys(prefs: MutablePreferences, profile: Int) {
            prefs.remove(getProfileKey(VK_CALLS_PICKED, profile))
            writeWayKeys(prefs, profile, VkAccess.ofCalls(prefs[getProfileKey(VK_CALLS_SERVER, profile)]))
        }

        /** D10: the server's way of [profile] and whether the user picked another. */
        internal fun serverWayOf(prefs: Preferences, profile: Int): ServerWay =
            ServerWay(VkAccess.ofCalls(prefs[getProfileKey(VK_CALLS_SERVER, profile)]), prefs[getProfileKey(VK_CALLS_PICKED, profile)] == true)

        /** A profile that holds no connection yet: a link or a node written into it now makes it (its way from the link's `calls`). */
        internal fun holdsNoConnection(prefs: Preferences, profile: Int): Boolean =
            listOf(PEER, CSQTT_LINK, SUBSCRIPTION_URL).all { prefs[getProfileKey(it, profile)].isNullOrBlank() }

        /**
         * VK refused the account [key], or its web session ended (card p3-vk-account-entry: the account is named by its
         * key, a web token by none for long): it stays in the list, marked with the time ([atMs]), and when it was the
         * selected one, none is selected — the user picks another. Its key is kept (`vk_account_refused`), so that
         * «Главная» names that account under the stop and no other. The key marked, null when the list holds none such.
         */
        internal fun refuseVkAccountKeys(prefs: MutablePreferences, key: String, atMs: Long): String? {
            val list = prefs[VK_ACCOUNTS] ?: return null
            if (key !in VkAccounts.ids(list)) return null
            prefs[VK_ACCOUNTS] = VkAccounts.refused(list, listOf(key), atMs)
            if (prefs[VK_ACCOUNT_SELECTED] == key) {
                prefs[VK_ACCOUNT_REFUSED] = key
                prefs.remove(VK_ACCOUNT_SELECTED)
            }
            return key
        }

        private const val RECEIVED_HASHES_STAMP_EVERY_MS = 10 * 60_000L

        /** What a count of streams ran as until «Экстра потоки» was on (2.5.3 and the builds before P3 B3): step 9. */
        private const val LIMIT_WITHOUT_EXTRA = 70

        /**
         * A count of streams stored while «Экстра потоки» existed, as it ran. In whole tens, fewer than ten as five
         * ([WorkerCountPolicy.wholeGroups]): a settings file of 2.5.3 holds its default of 18, which ran as 10, and
         * taken as it is it would now run as 15. And with the switch off, or never touched ([extra] null), no more
         * than 70 — a subscription's node started at its power, which may be 100 — so 70 is what the profile holds
         * once nothing caps a count any more; with the switch on, up to the core's 100.
         */
        /**
         * The store's step 17 (card p3-dynamic-streams): a profile whose «Потоки» is 20 moves to «Динамически» (0); one
         * that holds no count read as 20 and reads as «Динамически» from now on with nothing written. «Потоки на ссылку»
         * is not moved (the question was about the 20): a profile on «По ссылкам», where it is in force, that holds none
         * ran 3, and is given that 3, as a count it holds none of now reads as «Динамически»; on another way it is in
         * force nowhere, and a later move to «По ссылкам» starts «Динамически», as a new profile does. A backup written
         * before the step gets the same on its way in (StoreBackup.restore); a settings file the move of its own 20 (an
         * export always names «Потоки на ссылку»).
         */
        internal fun streamsToDynamic(prefs: MutablePreferences, profile: Int) {
            val workers = getProfileKey(WORKERS_PER_HASH, profile)
            if (prefs[workers] == CsqttConstants.Tunnel.WORKERS_BEFORE_DYNAMIC) prefs[workers] = CsqttConstants.Tunnel.DYNAMIC_STREAMS
            val perHash = getProfileKey(STREAMS_PER_HASH, profile)
            // «По ссылкам» as the app reads the way (review F7): a 2.5.3 profile on `vkcalls`, or with no auth mode, is on
            // it too; an empty slot also reads as it, so only a profile in use
            val onLinks = VkAccess.of(prefs[getProfileKey(VK_HASH_MODE, profile)], prefs[getProfileKey(VK_AUTH_MODE, profile)]) ==
                VkAccess.Hashes
            if (prefs[perHash] == null && onLinks && profileInUse(prefs, profile)) {
                prefs[perHash] = CsqttConstants.Tunnel.STREAMS_PER_HASH_BEFORE_DYNAMIC
            }
        }

        internal fun countAsItRan(count: Int, extra: Boolean?): Int {
            val ran = WorkerCountPolicy.wholeGroups(count)
            return if (extra == true) ran else ran.coerceAtMost(LIMIT_WITHOUT_EXTRA)
        }

        /**
         * Whether a write of the «Туннель» form — the server's ([linkForm] false) or the link's, drawn for [profile]
         * under [epoch] — still has that profile to land in. It must be of the form's kind still: a link imported into
         * it since made it a link's profile. And it must be there: in use, or the open one that holds nothing yet, which
         * is the form's own only while no profile was deleted or added since ([epoch]) — the last profile's deletion
         * leaves its emptied slot open.
         */
        internal fun formWriteStands(prefs: Preferences, profile: Int, linkForm: Boolean, epoch: Int): Boolean {
            if ((prefs[getProfileKey(CSQTT_LINK_MODE, profile)] ?: false) != linkForm) return false
            val open = profile == (prefs[ACTIVE_PROFILE] ?: CsqttConstants.Profiles.MIN_INDEX)
            return profileInUse(prefs, profile) || (open && epochOf(prefs) == epoch)
        }

        /** [profile]'s connection password in the one place it is kept (M-99); a blank one removes it. */
        internal fun putConnectionPassword(prefs: MutablePreferences, profile: Int, password: String) {
            val local = getProfileKey(CONNECTION_PASSWORD_LOCAL, profile)
            if (password.isBlank()) prefs.remove(local) else prefs[local] = password
            prefs.remove(getProfileKey(CONNECTION_PASSWORD, profile))
            prefs.remove(getProfileKey(CONNECTION_PASSWORD_ENCRYPTED, profile))
        }

        private fun dropReceivedHashes(prefs: MutablePreferences, profile: Int) {
            prefs.remove(getProfileKey(RECEIVED_HASHES, profile))
            prefs.remove(getProfileKey(RECEIVED_HASHES_AT, profile))
        }

        /**
         * Every write of a profile's link: S8's hashes received for another link never outlive it (B5e3a review F1 and
         * verify V1 — the subscription refresh, the imports and the settings JSON all write through here).
         */
        internal fun writeLinkKeys(prefs: MutablePreferences, profile: Int, link: String) {
            val old = prefs[getProfileKey(CSQTT_LINK, profile)]
            if (old != link) dropReceivedHashes(prefs, profile)
            // S9: the messages are the server's and the password's: another server or key drops them (the new one's come
            // with its first connection); a link rewritten for its title, its calls or its provider keeps them, read marks
            // and all (B8's review, F5: a subscription refresh after such a change brought every read message back as new)
            if (old != null && linkServer(old) != linkServer(link)) {
                prefs.remove(getProfileKey(SERVER_NOTICES, profile))
                // card p3-controls-app: what another server's owner fixed is not this one's
                dropOwnersKeys(prefs, profile)
            }
            prefs[getProfileKey(CSQTT_LINK, profile)] = link
        }

        /** A link's server and password: where its messages come from. */
        private fun linkServer(link: String): Triple<String, Int, String>? =
            parseCsqttLink(link)?.let { Triple(it.host.lowercase(), it.port, it.password) }

        /**
         * The panel of [profile]'s server: an owner profile that holds its server's panel address, web password and
         * secret path, the fields «Панель управления» opens it with — its own (the store's step 15), so it has them with
         * or without a VPS record. Null for every other profile.
         */
        internal fun serverPanelOf(prefs: Preferences, profile: Int, webPassword: (Int) -> String): ServerPanel? {
            if (prefs[getProfileKey(CSQTT_LINK_MODE, profile)] == true) return null
            val host = prefs[getProfileKey(SERVER_PANEL_HOST, profile)].orEmpty().trim()
            val path = prefs[getProfileKey(SERVER_SECRET_PATH_UUID, profile)].orEmpty().trim().trim('/')
            if (host.isEmpty() || path.isEmpty()) return null
            val password = webPassword(profile).takeIf { it.isNotEmpty() } ?: return null
            val port = prefs[getProfileKey(SERVER_WEB_PORT, profile)] ?: CsqttConstants.Network.DEFAULT_SERVER_WEB_PORT
            return ServerPanel(profile, host, port, path, password, prefs[getProfileKey(SERVER_PANEL_LOCAL, profile)] == true)
        }

        internal fun decodeServerVkIds(raw: String?): Map<Int, String> = runCatching {
            val root = JSONObject(raw ?: return emptyMap())
            root.keys().asSequence().mapNotNull { name -> name.toIntOrNull()?.let { it to root.optString(name) } }
                .filter { it.second.isNotBlank() }.toMap()
        }.getOrDefault(emptyMap())

        internal fun encodePanelCert(cert: SubscriptionCertRecord): String = JSONObject()
            .put("sha256", cert.sha256).put("notAfter", cert.notAfterMs).put("kind", cert.kind.stored)
            .put("names", cert.names.joinToString(",")).toString()

        internal fun decodePanelCert(raw: String?): SubscriptionCertRecord? = runCatching {
            val json = JSONObject(raw ?: return null)
            SubscriptionCertRecord(
                sha256 = json.getString("sha256").takeIf { it.isNotBlank() } ?: return null,
                notAfterMs = json.optLong("notAfter", 0L),
                kind = CertKind.fromStored(json.optString("kind")),
                names = json.optString("names").split(",").filter(String::isNotBlank).toSet(),
            )
        }.getOrNull()

        /**
         * B5h2 (U3): the last refresh's outcome of [url]; a success clears the failure. [refused] is the certificate
         * the refresh turned away, when that is why it failed (P3 B2): kept for the question, gone with any other
         * outcome. True for a new failure.
         */
        internal fun writeSubscriptionOutcome(
            prefs: MutablePreferences,
            url: String,
            error: String,
            skipped: String,
            refused: SubscriptionCertRecord? = null,
        ): Boolean {
            val key = url.trim()
            if (key.isEmpty()) return false
            val meta = decodeSubscriptionMeta(prefs[SUBSCRIPTION_META]).toMutableMap()
            val current = meta[key] ?: SubscriptionMeta(url = key)
            meta[key] = current.copy(
                lastError = error.trim(), lastSkipped = skipped.trim(),
                refusedSha256 = refused?.sha256.orEmpty(), refusedNotAfter = refused?.notAfterMs ?: 0L,
                refusedKind = refused?.kind?.stored.orEmpty(), refusedNames = refused?.names.orEmpty().sorted().joinToString(","),
            )
            prefs[SUBSCRIPTION_META] = encodeSubscriptionMeta(meta)
            return error.isNotBlank() && failureKey(error) != failureKey(current.lastError)
        }

        internal fun subscriptionMetaOf(prefs: Preferences): Map<String, SubscriptionMeta> = decodeSubscriptionMeta(prefs[SUBSCRIPTION_META])

        /** The leaf [url]'s server was trusted with on a fetch: the one a later fetch is judged against (M-171). */
        internal fun writeSubscriptionCertificate(prefs: MutablePreferences, url: String, cert: SubscriptionCertRecord) {
            val key = url.trim()
            if (key.isEmpty() || cert.sha256.isBlank()) return
            val meta = decodeSubscriptionMeta(prefs[SUBSCRIPTION_META]).toMutableMap()
            val current = meta[key] ?: SubscriptionMeta(url = key)
            val next = current.copy(
                certSha256 = cert.sha256, certNotAfter = cert.notAfterMs,
                certKind = cert.kind.stored, certNames = cert.names.sorted().joinToString(","),
            )
            if (next != current || key !in meta) {
                meta[key] = next
                prefs[SUBSCRIPTION_META] = encodeSubscriptionMeta(meta)
            }
        }

        /**
         * «Доверять новому» (P3 B2): the certificate the last refresh of [url] turned away becomes the trusted one. Only
         * while it is still [sha256], the one the user was shown; false when it is not, and nothing is written.
         */
        internal fun trustRefusedCertificateKeys(prefs: MutablePreferences, url: String, sha256: String): Boolean {
            val key = url.trim()
            val meta = decodeSubscriptionMeta(prefs[SUBSCRIPTION_META]).toMutableMap()
            val current = meta[key] ?: return false
            if (current.refusedSha256.isBlank() || !current.refusedSha256.equals(sha256, ignoreCase = true)) return false
            meta[key] = current.copy(
                certSha256 = current.refusedSha256, certNotAfter = current.refusedNotAfter,
                certKind = current.refusedKind, certNames = current.refusedNames,
                refusedSha256 = "", refusedNotAfter = 0L, refusedKind = "", refusedNames = "",
            )
            prefs[SUBSCRIPTION_META] = encodeSubscriptionMeta(meta)
            return true
        }

        /**
         * B5h2 (U3): [profile]'s subscription, when its last refresh failed or skipped nodes; else a failure of another
         * subscription in use — the one its notice may have brought the user here for (review F3).
         */
        internal fun subscriptionNoticeOf(prefs: Preferences, profile: Int): SubscriptionMeta? {
            val all = decodeSubscriptionMeta(prefs[SUBSCRIPTION_META])
            val url = prefs[getProfileKey(SUBSCRIPTION_URL, profile)]?.trim().orEmpty()
            all[url]?.takeIf { it.lastError.isNotEmpty() || it.lastSkipped.isNotEmpty() }?.let { return it }
            val inUse = profileIndices.mapNotNullTo(HashSet()) { prefs[getProfileKey(SUBSCRIPTION_URL, it)]?.trim() }
            return all.values.firstOrNull { it.lastError.isNotEmpty() && it.url in inUse }
        }

        /**
         * M-70, I15: where a link to [linkEndpoint] could go, read in one pass. [runProfile] is the profile the tunnel is
         * on while it is on, else null. The profile "already on this server" is one that connects there by a link, the
         * open one before another: never a subscription's node (it is its subscription's, and a link written into it
         * would take it out of there), and never the user's own server (the link would make it a participant's profile:
         * its address, password and own hashes gone, and the owner's «Сервер» tab with them). The open profile takes
         * the link when it holds nothing — no address, link or subscription, and no server record waiting for its
         * install.
         */
        internal fun linkImportState(prefs: Preferences, linkEndpoint: String, runProfile: Int?, linkTitle: String? = null): LinkImportState {
            val open = prefs[ACTIVE_PROFILE] ?: CsqttConstants.Profiles.MIN_INDEX
            val same = (listOf(open) + profileIndices.filter { it != open && profileInUse(prefs, it) }).firstOrNull { profile ->
                prefs[getProfileKey(CSQTT_LINK_MODE, profile)] == true &&
                    prefs[getProfileKey(SUBSCRIPTION_URL, profile)].isNullOrBlank() &&
                    parseCsqttLink(prefs[getProfileKey(CSQTT_LINK, profile)].orEmpty())
                        ?.let { LinkImport.endpoint(it.host, it.port) } == linkEndpoint
            }
            val openIsEmpty = linkedVps(prefs, open) == null &&
                listOf(PEER, CSQTT_LINK, SUBSCRIPTION_URL).all { key -> prefs[getProfileKey(key, open)].isNullOrBlank() }
            val sameName = same?.let { profileDisplayName(prefs, it) }.orEmpty()
            return LinkImportState(
                same = same,
                sameName = sameName,
                emptyOpen = open.takeIf { openIsEmpty },
                freeProfile = profileIndices.any { it != open && !profileInUse(prefs, it) },
                runProfile = runProfile,
                runName = runProfile?.let { profileDisplayName(prefs, it) }.orEmpty(),
                // what «Обновить» will show: the title it writes, unless a rename stands over it or the name is that already
                sameTakes = same?.takeIf { prefs[getProfileKey(PROFILE_NAME_OVERRIDE, it)].isNullOrBlank() }
                    ?.let { linkTitleTaken(prefs, it, linkTitle) }?.takeIf { it != sameName },
            )
        }

        /**
         * Card p3-link-titles, the operator's Q1 «Б» (2026-12-15): the title an import that gives no name («Обновить», a
         * link typed into a profile's own field) writes into [profile] — [title], while the name the profile has without a
         * rename is still one its link gave it (that link's title, else its address) or «Профиль N»; null when it has
         * another, which stays, or the link has no title. A rename made in the app is never touched: it stands over this.
         */
        internal fun linkTitleTaken(prefs: Preferences, profile: Int, title: String?): String? {
            if (title == null) return null
            val previous = parseCsqttLink(prefs[getProfileKey(CSQTT_LINK, profile)].orEmpty())
            val shown = storedProfileName(prefs, profile)
            return title.takeIf { shown == defaultProfileName(profile) || shown == previous?.name || shown == previous?.host }
        }

        /**
         * M-70, I15: [link] into [target], a profile the user picked (the one already on this server, or the open one
         * while it holds nothing), or with null into a new one, which is never made the open one by itself. One store
         * path for the deep link, the QR scan and the clipboard: a former owner profile's own fields go, the link starts
         * with all its hashes in use, the profile leaves any subscription it came from (whose next refresh would
         * otherwise put its own node back), and one that was hidden is shown again. [name], when given, is the name the
         * profile takes; with none, the link's title is taken while the profile's name is still its old link's or «Профиль N»
         * ([linkTitleTaken], card p3-link-titles), else the name stays. The profile written, or null with none free.
         */
        internal fun importLinkKeys(
            prefs: MutablePreferences,
            link: String,
            target: Int?,
            name: String = "",
            now: Long = System.currentTimeMillis(),
        ): Int? {
            val open = prefs[ACTIVE_PROFILE] ?: CsqttConstants.Profiles.MIN_INDEX
            val profile = target ?: (addProfileKeys(prefs, linkMode = true, now) ?: return null).also { prefs[ACTIVE_PROFILE] = open }
            val given = name.trim()
            // read before the link is written over: whether the profile's name is still its old link's (card p3-link-titles)
            val taken = if (given.isEmpty()) linkTitleTaken(prefs, profile, parseCsqttLink(link)?.name) else null
            // the link's `calls` is the server's way: a profile MADE from it takes it, one it is written over follows it
            // unless the user picked (D10; was «keeps the stored way», plan VK-ACCOUNT-ENTRY §4a.4)
            val made = holdsNoConnection(prefs, profile)
            // a profile that held nothing until now is added now
            if (!profileInUse(prefs, profile)) stampAdded(prefs, profile, now)
            useParticipantLink(prefs, profile, link)
            // a link put in by hand is no swgPanel server's device any more: its tie to a server row goes, so «Обновить с
            // сервера» never writes the panel's device over the user's own link (the review's F2); saveSwgProfile ties it
            // again right after, for a device the panel gave
            prefs.remove(getProfileKey(SWG_REF, profile))
            writeServerWay(prefs, profile, parseCsqttLink(link)?.calls, made)
            writeServerProv(prefs, profile, parseCsqttLink(link)?.prov)
            prefs.remove(getProfileKey(LINK_HASHES_REMOVED, profile))
            dropReceivedHashes(prefs, profile)   // a new link brings its own set
            // D2: a link imported by hand asks its server for bound keys afresh — the way back after the server was
            // taken back to 2.5 (the operator, 2026-12-05)
            parseCsqttLink(link)?.let { parsed ->
                prefs[BOUND_SERVERS]?.let { prefs[BOUND_SERVERS] = BoundServers.without(it, parsed.peerAddress(), parsed.password) }
            }
            listOf(SUBSCRIPTION_URL, SUBSCRIPTION_TITLE, SUBSCRIPTION_UUID, SUBSCRIPTION_NODE).forEach {
                prefs.remove(getProfileKey(it, profile))
            }
            prefs.remove(getProfileKey(SUBSCRIPTION_POWER, profile))
            prefs.remove(getProfileKey(PROFILE_HIDDEN, profile))
            if (given.isNotEmpty() && given != defaultProfileName(profile)) prefs[getProfileKey(PROFILE_NAME, profile)] = given
            taken?.let { prefs[getProfileKey(PROFILE_NAME, profile)] = it }
            return profile
        }

        /**
         * «Добавить профиль»: the first free slot but the open one and the connection's, cleared, in [linkMode], and the
         * screens show it — a look, the connection stays (the operator, 2026-11-29: «Вручную» only shows the new
         * profile); null if none. A connection that holds nothing is still the connection and its row is listed: its
         * slot is not free for a new profile to turn up in (the review's F11).
         */
        internal fun addProfileKeys(prefs: MutablePreferences, linkMode: Boolean, now: Long = System.currentTimeMillis()): Int? {
            val active = prefs[ACTIVE_PROFILE] ?: CsqttConstants.Profiles.MIN_INDEX
            val connection = connectionOf(prefs)
            val free = profileIndices.firstOrNull { it != active && it != connection && !profileInUse(prefs, it) } ?: return null
            clearProfileKeys(prefs, free, CONNECTION)
            prefs[getProfileKey(CSQTT_LINK_MODE, free)] = linkMode
            // a new profile starts on «Свой звонок» (the operator, 2026-12-03): written, so the default is what it holds
            writeWayKeys(prefs, free, VkAccess.Around)
            prefs[getProfileKey(PROFILE_ADDED, free)] = true
            stampAdded(prefs, free, now)
            lookProfileKeys(prefs, free)
            bumpProfileEpoch(prefs)
            return free
        }

        /** A profile that holds nothing to connect with, and links no VPS record: an empty slot a server may take. */
        private fun holdsNothing(prefs: Preferences, profile: Int): Boolean = linkedVps(prefs, profile) == null &&
            listOf(PEER, CSQTT_LINK, SUBSCRIPTION_URL).all { prefs[getProfileKey(it, profile)].isNullOrBlank() }

        /** VPS [vps]'s own name, else its address. */
        private fun vpsNameOf(prefs: Preferences, vps: Int): String =
            prefs[getProfileKey(DEPLOY_SERVER_NAME, vps)]?.trim().orEmpty().ifEmpty { prefs[getProfileKey(DEPLOY_IP, vps)].orEmpty().trim() }

        /**
         * Which of a server's [profiles] go by a name the app gave them — the server's until now ([was]), VPS [vps]'s, its address,
         * each with a number or without, or «Профиль N» — and so follow its «Переименовать» (the operator, 2026-12-25: «unless you
         * named it»). Never one renamed in the app, a subscription's node, nor a participant's link, which has its own title.
         */
        internal fun titleFollowers(prefs: Preferences, vps: Int, profiles: List<Int>, was: String): List<Int> {
            val given = listOf(was, vpsNameOf(prefs, vps), prefs[getProfileKey(DEPLOY_IP, vps)].orEmpty().trim()).filter { it.isNotEmpty() }
            return profiles.filter { p ->
                val link = prefs[getProfileKey(CSQTT_LINK_MODE, p)] == true && !prefs[getProfileKey(CSQTT_LINK, p)].isNullOrBlank()
                val shown = storedProfileName(prefs, p)
                p in profileIndices && profileInUse(prefs, p) && prefs[getProfileKey(PROFILE_NAME_OVERRIDE, p)].isNullOrBlank() &&
                    prefs[getProfileKey(SUBSCRIPTION_URL, p)].isNullOrBlank() && (!link || prefs[getProfileKey(SWG_REF, p)] != null) &&
                    (shown == defaultProfileName(p) || given.any { shown == it || shown.startsWith("$it ") && (shown.drop(it.length + 1).toIntOrNull() ?: 0) > 1 })
            }
        }

        /** The profiles that follow ([titleFollowers]) called [title], or by the VPS where the server has no name any more. */
        internal fun followTitleKeys(prefs: MutablePreferences, vps: Int, profiles: List<Int>, was: String, title: String) {
            for (profile in titleFollowers(prefs, vps, profiles, was)) {
                prefs[getProfileKey(PROFILE_NAME, profile)] = freeProfileName(prefs, title.ifEmpty { vpsNameOf(prefs, vps) }, profile)
            }
        }

        /** [wanted], else «[wanted] 2», «[wanted] 3»…: the first no profile but [but] is shown by. */
        private fun freeProfileName(prefs: Preferences, wanted: String, but: Int): String {
            val taken = profileIndices.filter { it != but && profileInUse(prefs, it) }.mapTo(HashSet()) { profileDisplayName(prefs, it) }
            return generateSequence(1) { it + 1 }.map { if (it == 1) wanted else "$wanted $it" }.first { it !in taken }
        }

        /**
         * A profile is written only from what was read back from the server (D2, M-148; P3 B4b-1): its UDP port and
         * connection password, its panel's address, port, sign-in and path, the leaf its panel shows as the box itself
         * holds it — and its address, for a profile that dials none yet (one that dials an address keeps it, as it
         * did through every deploy of 2.5.3: the user may dial the box by a name of their own). [into] is the profile that is for that server (the one the list showed on it),
         * taken while it is still a profile of the user's own server; else a new profile is added, named by the server's own name or the VPS —
         * «Хельсинки», then «Хельсинки 2» — and never shown or connected by itself (I15), but for a connection that
         * holds nothing: a new install's first server is what «Главная» connects. The profile links record [vps].
         * [fresh]: the server was installed again, so what the profile recorded of its pool's hand-over starts over.
         * Null when the record is gone, or no slot is free.
         */
        internal fun recordFromReadBack(
            prefs: MutablePreferences,
            vps: Int,
            into: Int?,
            record: ServerRecord,
            fresh: Boolean,
            encrypt: (String) -> String,
            decrypt: (String?) -> String?,
            now: Long = System.currentTimeMillis(),
        ): RecordWritten? {
            if (prefs[getProfileKey(DEPLOY_IP, vps)].isNullOrBlank()) return null
            // a profile of the user's own server, or one that waits for a server: never one that holds a participant's
            // link, nor a subscription's node (I15: a server never takes those over)
            fun own(p: Int) = p in profileIndices && profileInUse(prefs, p) && prefs[getProfileKey(SUBSCRIPTION_URL, p)].isNullOrBlank() &&
                (prefs[getProfileKey(CSQTT_LINK_MODE, p)] != true || prefs[getProfileKey(CSQTT_LINK, p)].isNullOrBlank())
            // with none named, a profile that links this record and dials this server's port is that server's already
            // (one VPS, one UDP port: one server): a read-back written twice — a link lost between the write and the
            // result — adds no second profile
            // (the profile named, unless it was deleted meanwhile, or links another VPS by now: that one is not this server's)
            val kept = into?.takeIf { own(it) && (linkedVps(prefs, it) ?: vps) == vps } ?: profileIndices.firstOrNull { p ->
                own(p) && linkedVps(prefs, p) == vps && prefs[getProfileKey(CSQTT_LINK_MODE, p)] != true &&
                    !prefs[getProfileKey(PEER, p)].isNullOrBlank() && prefs[getProfileKey(SERVER_PEER_PORT, p)] == record.udpPort
            }
            val open = prefs[ACTIVE_PROFILE] ?: CsqttConstants.Profiles.MIN_INDEX
            val profile = kept ?: connectionOf(prefs).takeIf { holdsNothing(prefs, it) }
                ?: (addProfileKeys(prefs, linkMode = false, now) ?: return null).also { prefs[ACTIVE_PROFILE] = open }
            prefs[getProfileKey(CSQTT_LINK_MODE, profile)] = false
            if (kept == null) {
                stampAdded(prefs, profile, now)
                prefs[getProfileKey(PROFILE_ADDED, profile)] = true
                if (prefs[getProfileKey(PROFILE_NAME, profile)].isNullOrBlank() && prefs[getProfileKey(PROFILE_NAME_OVERRIDE, profile)].isNullOrBlank()) {
                    prefs[getProfileKey(PROFILE_NAME, profile)] = freeProfileName(prefs, record.title.ifEmpty { vpsNameOf(prefs, vps) }, profile)
                }
            }
            prefs[getProfileKey(VPS_REF, profile)] = vps
            // a server made now was given a name: the profile there was for it follows, unless the user named it
            if (kept != null && record.takesWay && record.title.isNotEmpty()) followTitleKeys(prefs, vps, listOf(profile), "", record.title)
            // «Звонки» of the server (plan VK-ACCOUNT-ENTRY §4a.5, D10): a profile made for it takes the server's way, and a
            // read-back that says it is followed unless the user picked; one older than the setting says none, «Свой звонок»
            if (kept == null || record.takesWay) {
                writeServerWay(prefs, profile, record.vkCalls, made = kept == null)
                writeServerProv(prefs, profile, record.prov)
            }
            // the address a profile dials is the user's once it has one (their own domain for the box, say): the server's
            // is taken by a profile that has none. Ports, passwords and the panel are the server's, always
            if (prefs[getProfileKey(PEER, profile)].isNullOrBlank()) prefs[getProfileKey(PEER, profile)] = record.host
            prefs[getProfileKey(SERVER_PEER_PORT, profile)] = record.udpPort
            prefs[getProfileKey(SERVER_WEB_PORT, profile)] = record.webPort
            // one rule for every writer (M-99): a password GETCONF cannot carry is never stored as the connection's
            if (isValidTunnelPassword(record.mainPassword)) putConnectionPassword(prefs, profile, record.mainPassword)
            fun secret(encrypted: Preferences.Key<String>, legacy: Preferences.Key<String>, value: String) =
                prefs.putSecretValue(getProfileKey(encrypted, profile), getProfileKey(legacy, profile), value, encrypt, decrypt)
            secret(SERVER_MAIN_PASSWORD_ENCRYPTED, SERVER_MAIN_PASSWORD, record.mainPassword)
            putPanelHost(prefs, profile, record.panelHost)
            if (record.panelLocal) prefs[getProfileKey(SERVER_PANEL_LOCAL, profile)] = true
            prefs[getProfileKey(SERVER_WEB_LOGIN, profile)] = record.webLogin
            secret(SERVER_WEB_PASSWORD_ENCRYPTED, SERVER_WEB_PASSWORD, record.webPassword)
            val path = record.secretPath.trim().trim('/')
            prefs[getProfileKey(SERVER_SECRET_PATH_ENABLED, profile)] = path.isNotEmpty()
            if (path.isEmpty()) prefs.remove(getProfileKey(SERVER_SECRET_PATH_UUID, profile)) else prefs[getProfileKey(SERVER_SECRET_PATH_UUID, profile)] = path
            // the leaf the box holds is the one the panel is trusted with: read over SSH, not taken on first use. One
            // the profile recorded already (with what a hand-over learned of it) stays as it is
            val leaf = getProfileKey(SERVER_PANEL_CERT, profile)
            val recorded = decodePanelCert(prefs[leaf])
            when {
                record.certSha256 == null -> if (fresh) prefs.remove(leaf)
                recorded?.sha256.equals(record.certSha256, ignoreCase = true) -> {}
                else -> prefs[leaf] = encodePanelCert(SubscriptionCertRecord(record.certSha256, notAfterMs = 0L))
            }
            return RecordWritten(profile, profileDisplayName(prefs, profile), made = kept == null)
        }
        /**
         * «Вручную» of «Добавить профиль»: a profile that waits for the user's own server, opened for editing — the open
         * one while it holds nothing yet, else a new one. Null when none is free.
         */
        internal fun manualProfileKeys(prefs: MutablePreferences): Int? {
            val open = prefs[ACTIVE_PROFILE] ?: CsqttConstants.Profiles.MIN_INDEX
            if (!profileModeSwitchable(prefs, open)) return addProfileKeys(prefs, linkMode = false)
            prefs[getProfileKey(CSQTT_LINK_MODE, open)] = false
            // «Вручную» makes the profile here: it takes the default way, as a new slot does
            if (holdsNoConnection(prefs, open)) writeWayKeys(prefs, open, VkAccess.Around)
            return open
        }

        /**
         * On the main screen or off it (the eye in «Профили», «Убрать с главной» on «Главная»). The connection is always
         * on it: false, and nothing is written.
         */
        internal fun setProfileHiddenKeys(prefs: MutablePreferences, profile: Int, hidden: Boolean): Boolean {
            if (hidden && profile == connectionOf(prefs)) return false
            val key = getProfileKey(PROFILE_HIDDEN, profile)
            if (hidden) prefs[key] = true else prefs.remove(key)
            return true
        }

        /** [profile]'s node name while it is a subscription's node, else null. */
        private fun nodeNameOf(prefs: Preferences, profile: Int): String? =
            prefs[getProfileKey(SUBSCRIPTION_NODE, profile)]?.trim()
                ?.takeIf { it.isNotEmpty() && !prefs[getProfileKey(SUBSCRIPTION_URL, profile)].isNullOrBlank() }

        /** The name [profile] came with, which «Вернуть исходное имя» gives back: its node's in a subscription, else its stored one. */
        internal fun profileOriginalName(prefs: Preferences, profile: Int): String =
            nodeNameOf(prefs, profile) ?: storedProfileName(prefs, profile)

        /** «Переименовать» (P3 B2): [name] is shown from now on; blank, or the name the profile came with, gives that one back. */
        internal fun renameProfileKeys(prefs: MutablePreferences, profile: Int, name: String) {
            val given = name.trim()
            if (given.isEmpty() || given == profileOriginalName(prefs, profile)) {
                revertProfileNameKeys(prefs, profile)
            } else {
                prefs[getProfileKey(PROFILE_NAME_OVERRIDE, profile)] = given
            }
        }

        /**
         * «Вернуть исходное имя»: the rename goes. A node renamed by 2.5.3, which kept the rename in the node's own name
         * key, takes its node's name there again, as its subscription's refresh would write it.
         */
        internal fun revertProfileNameKeys(prefs: MutablePreferences, profile: Int) {
            prefs.remove(getProfileKey(PROFILE_NAME_OVERRIDE, profile))
            val node = nodeNameOf(prefs, profile) ?: return
            if (node == defaultProfileName(profile)) {
                prefs.remove(getProfileKey(PROFILE_NAME, profile))
            } else {
                prefs[getProfileKey(PROFILE_NAME, profile)] = node
            }
        }

        /**
         * The roles batch: a profile's mode follows what it holds. While it holds nothing for its mode (no link in link
         * mode, no server address otherwise) and no subscription, its mode can still change; after that it is fixed.
         */
        internal fun profileModeSwitchable(prefs: Preferences, profile: Int): Boolean {
            val content = if (prefs[getProfileKey(CSQTT_LINK_MODE, profile)] == true) CSQTT_LINK else PEER
            return listOf(content, SUBSCRIPTION_URL).all { prefs[getProfileKey(it, profile)].isNullOrBlank() }
        }

        /** «Ввести сервер вручную» / «Подключиться по ссылке csqtt://»: an empty [profile] waits for the other kind. */
        internal fun switchEmptyProfileModeKeys(prefs: MutablePreferences, profile: Int, linkMode: Boolean): Boolean {
            val key = getProfileKey(CSQTT_LINK_MODE, profile)
            if ((prefs[key] == true) == linkMode || !profileModeSwitchable(prefs, profile)) return false
            prefs[key] = linkMode
            return true
        }

        /**
         * Classic's dropdown (M-97): the profiles in use, the open one and the connection, with their names. A profile
         * that is off the main screen is left out of it, as it always was (P3 B2); «Профили» lists it.
         */
        internal fun profileList(prefs: Preferences): List<Pair<Int, String>> {
            val active = prefs[ACTIVE_PROFILE] ?: CsqttConstants.Profiles.MIN_INDEX
            val connection = connectionOf(prefs)
            return profileIndices
                .filter { it == active || it == connection || (profileInUse(prefs, it) && prefs[getProfileKey(PROFILE_HIDDEN, it)] != true) }
                .map { it to profileDisplayName(prefs, it) }
        }

        /**
         * A row was moved (P3 B2): [order] is the user's own order from now on, and the lists follow it whatever order
         * they were in.
         */
        internal fun moveProfileKeys(prefs: MutablePreferences, order: List<Int>) {
            prefs[PROFILE_SORT] = ProfileSort.Custom.stored
            prefs[PROFILE_ORDER] = ProfileOrder.encode(order)
        }

        /**
         * A subscription's own eye (the operator, 2026-11-29): every node of [url] onto the main screen, or off it — but
         * for the connection, which is always on it.
         */
        internal fun setSubscriptionOnMainKeys(prefs: MutablePreferences, url: String, onMain: Boolean) {
            for (profile in profileIndices) {
                if (prefs[getProfileKey(SUBSCRIPTION_URL, profile)]?.trim() == url.trim()) setProfileHiddenKeys(prefs, profile, hidden = !onMain)
            }
        }

        internal fun routingSnapshotOf(prefs: Preferences, profile: Int) = RoutingSnapshot(
            domainIsWhitelist = prefs[getProfileKey(DOMAIN_IS_WHITELIST, profile)] ?: false,
            directDomainsBlack = prefs[getProfileKey(DIRECT_DOMAINS_BLACK, profile)]
                ?: prefs[getProfileKey(DIRECT_DOMAINS, profile)]
                ?: "",
            directDomainsWhite = prefs[getProfileKey(DIRECT_DOMAINS_WHITE, profile)] ?: "",
            templateDomainsEnabled = prefs[getProfileKey(TEMPLATE_DOMAINS_ENABLED, profile)] ?: true,
            ipIsWhitelist = prefs[getProfileKey(IP_IS_WHITELIST, profile)] ?: false,
            directIpsBlack = prefs[getProfileKey(DIRECT_IPS_BLACK, profile)] ?: "",
            directIpsWhite = prefs[getProfileKey(DIRECT_IPS_WHITE, profile)] ?: "",
        )

        /** «Маршруты» of [profile] in one read: its own rules (VK's apps never listed), its server's last rule, the choice. */
        internal fun routesViewOf(prefs: Preferences, profile: Int): RoutesView {
            fun apps(key: Preferences.Key<String>) = prefs[getProfileKey(key, profile)].orEmpty().split(',')
                .filter { it.isNotBlank() && it !in VpnPlan.DIRECT_PACKAGES }.toSet()
            return RoutesView(
                appsWhitelist = prefs[getProfileKey(IS_WHITELIST, profile)] ?: false,
                blackApps = apps(EXCLUDED_APPS),
                whiteApps = apps(WHITELIST_APPS),
                allApps = prefs[getProfileKey(APP_ROUTING_ALL, profile)] ?: false,
                routing = routingSnapshotOf(prefs, profile),
                lanBypass = lanBypassOf(prefs, profile),
                dnsOverride = dnsOverrideOf(prefs, profile),
                serverRule = storedServerRule(prefs, profile),
                own = prefs[getProfileKey(ROUTING_OWN, profile)] == true,
                added = forcedAdditionsOf(prefs, profile),
                fixed = clientSetOf(prefs, profile),
            )
        }

        /** «Локальная сеть напрямую» (M-64): ON when absent; the owner's where they fixed it. */
        internal fun lanBypassOf(prefs: Preferences, profile: Int): Boolean =
            clientSetOf(prefs, profile).lan ?: prefs[getProfileKey(LAN_BYPASS, profile)] ?: true

        /** «DNS»'s override (M-67 / D26); none where the owner fixed the server's DNS. */
        internal fun dnsOverrideOf(prefs: Preferences, profile: Int): String =
            if (clientSetOf(prefs, profile).dns) "" else prefs[getProfileKey(DNS_OVERRIDE, profile)].orEmpty()

        /** What the user added to the owner's forced rule on [profile]. */
        internal fun forcedAdditionsOf(prefs: Preferences, profile: Int): ForcedAdditions =
            ForcedAdditions.stored(prefs[getProfileKey(FORCED_ADDITIONS, profile)])

        /** B5b: the rule [profile]'s server last sent, as the parser reads it; none when absent or no longer read. */
        internal fun storedServerRule(prefs: Preferences, profile: Int): ServerRoutingRule? =
            prefs[getProfileKey(SERVER_ROUTING_RULE, profile)]?.let(::parseServerRoutingRule)

        /**
         * M-63's import in [prefs], on [profile]: every selected section of [plan]; with [base] (B5b: the server's rule the
         * tab showed) that rule written whole as the profile's own first, the plan over it, and «Свои правила» chosen.
         */
        internal fun applyRoutingImportKeys(prefs: MutablePreferences, profile: Int, plan: RoutingImportPlan, base: RuleSet?) {
            if (base != null) {
                writeRules(prefs, profile, base)
                prefs[getProfileKey(ROUTING_OWN, profile)] = true
            }
            plan.apps?.let { apps ->
                apps.black?.let { prefs[getProfileKey(EXCLUDED_APPS, profile)] = it.sorted().joinToString(",") }
                apps.white?.let { prefs[getProfileKey(WHITELIST_APPS, profile)] = it.sorted().joinToString(",") }
                apps.isWhitelist?.let { prefs[getProfileKey(IS_WHITELIST, profile)] = it }
                prefs[SPLIT_TUNNEL_WHITELIST_MIGRATED] = true
            }
            plan.domains?.let { domains ->
                domains.isWhitelist?.let { prefs[getProfileKey(DOMAIN_IS_WHITELIST, profile)] = it }
                domains.templateDomains?.let { prefs[getProfileKey(TEMPLATE_DOMAINS_ENABLED, profile)] = it }
                domains.black?.let { prefs[getProfileKey(DIRECT_DOMAINS_BLACK, profile)] = it.joinToString(",") }
                domains.white?.let { prefs[getProfileKey(DIRECT_DOMAINS_WHITE, profile)] = it.joinToString(",") }
            }
            plan.ips?.let { ips ->
                ips.isWhitelist?.let { prefs[getProfileKey(IP_IS_WHITELIST, profile)] = it }
                prefs[getProfileKey(IP_ROUTING_ENABLED, profile)] = true
                ips.black?.let { prefs[getProfileKey(DIRECT_IPS_BLACK, profile)] = it.joinToString(",") }
                ips.white?.let { prefs[getProfileKey(DIRECT_IPS_WHITE, profile)] = it.joinToString(",") }
            }
        }

        /** B5b: «Свои правила» ([own]) or «Правила сервера» — the key's absence — on [profile]; nothing else is written. */
        internal fun chooseRulesKeys(prefs: MutablePreferences, profile: Int, own: Boolean) {
            val key = getProfileKey(ROUTING_OWN, profile)
            if (own) prefs[key] = true else prefs.remove(key)
        }

        /** B5b: [json] — what the server sent — stored on [profile] when it differs; null removes it. */
        internal fun noteServerRuleKey(prefs: MutablePreferences, profile: Int, json: String?) {
            val key = getProfileKey(SERVER_ROUTING_RULE, profile)
            val forcedBefore = prefs[key]?.let(::parseServerRoutingRule)?.forced == true
            if (json == null) prefs.remove(key) else if (prefs[key] != json) prefs[key] = json
            // the first forced rule over «Свои правила»: the user's own list goes on beside the owner's (once, then it is theirs to edit)
            val added = getProfileKey(FORCED_ADDITIONS, profile)
            // under a rule forced already, own rules came by an import or a copy, which says that they wait
            if (json == null || forcedBefore || prefs[added] != null || prefs[getProfileKey(ROUTING_OWN, profile)] != true) return
            val rule = parseServerRoutingRule(json)?.takeIf { it.forced } ?: return
            prefs[added] = ForcedAdditions.startingFrom(routesViewOf(prefs, profile), rule).toJson()
        }

        /**
         * B5b «Скопировать правила» in [prefs]: [rules] in place of each target's own — apps, domains, IPs, «Все с VPN» and
         * «Список RU доменов»; not DNS, not LAN, not the stored rule — and «Свои правила» chosen there (else the copy would
         * not show where a server's rule is stored). A target that is no profile by now is passed over. What it changed
         * is kept for «Вернуть» ([restoreRemovedKeys]).
         */
        internal fun copyRulesKeys(prefs: MutablePreferences, rules: RuleSet, targets: Collection<Int>): CopyDone {
            val existing = profileEntries(prefs).mapTo(HashSet()) { it.index }
            val to = targets.filter { it in existing }.distinct()
            val removed = removing(prefs, emptySet()) { edit ->
                for (profile in to) {
                    writeRules(edit, profile, rules)
                    edit[getProfileKey(ROUTING_OWN, profile)] = true
                }
            }
            return CopyDone(removed, to.size, rules.overCap)
        }

        /** [rules] as [profile]'s own, whole (what a copy and an import over the server's rule write). */
        private fun writeRules(prefs: MutablePreferences, profile: Int, rules: RuleSet) {
            val r = rules.rules
            prefs[getProfileKey(APP_ROUTING_ALL, profile)] = rules.allApps
            prefs[getProfileKey(IS_WHITELIST, profile)] = r.appsWhitelist
            prefs[getProfileKey(EXCLUDED_APPS, profile)] = r.blackApps.sorted().joinToString(",")
            prefs[getProfileKey(WHITELIST_APPS, profile)] = r.whiteApps.sorted().joinToString(",")
            prefs[SPLIT_TUNNEL_WHITELIST_MIGRATED] = true
            prefs[getProfileKey(DOMAIN_IS_WHITELIST, profile)] = r.domainsWhitelist
            prefs[getProfileKey(TEMPLATE_DOMAINS_ENABLED, profile)] = r.templateDomains
            prefs[getProfileKey(DIRECT_DOMAINS_BLACK, profile)] = r.blackDomains
            prefs[getProfileKey(DIRECT_DOMAINS_WHITE, profile)] = r.whiteDomains
            prefs[getProfileKey(IP_IS_WHITELIST, profile)] = r.ipsWhitelist
            prefs[getProfileKey(IP_ROUTING_ENABLED, profile)] = true
            prefs[getProfileKey(DIRECT_IPS_BLACK, profile)] = r.blackIps
            prefs[getProfileKey(DIRECT_IPS_WHITE, profile)] = r.whiteIps
        }

        /**
         * Runs [change], a deletion, and returns what it changed: every key whose value differs after it, as it stood
         * before and as the deletion left it. For «Вернуть» (the operator, 2026-11-29): kept in memory while the message
         * stands, never stored. [slots] are the profiles the deletion empties: every key of theirs is kept as the
         * deletion left it, changed by it or not — so whatever is written into such a slot while the message stands is
         * seen by «Вернуть», also a writer that moves no epoch (a refresh's new node) and a key the deletion did not
         * touch (the mode an emptied last profile keeps; the review's F8).
         */
        internal fun removing(prefs: MutablePreferences, slots: Set<Int>, change: (MutablePreferences) -> Unit): Removed {
            val was = HashMap(prefs.asMap())
            // as the store reads it — the stored one, else the open profile, else the first — and not put together again
            // from keys that may both be absent (the check's N1: a store whose open profile was never changed)
            val connection = connectionOf(prefs)
            change(prefs)
            val now = prefs.asMap()
            val keys = (was.keys + now.keys).filter { was[it] != now[it] }
            val emptied = slots.flatMap { slot ->
                perProfileKeys.filter { it.value.group == CONNECTION }.map { (name, key) -> key.make(slotKeyName(name, slot)) }
            }
            return Removed(
                keys.associateWith { was[it] }, (keys + emptied).associateWith { now[it] },
                connection = connection.takeIf { CONNECTION_PROFILE in keys },
            )
        }

        /**
         * «Вернуть»: what a deletion [removed] is written back whole — the profile's every key, its place in the order,
         * its pin and its eye, the server record that went with it, the connection where it was the connection. Only
         * while everything the deletion changed, and everything in the slots it emptied, still stands as it left it: a
         * slot taken by another profile since, an order moved since, are not written over — false, and nothing is
         * written. The epoch is not put back: the profiles changed twice, and a form drawn in between is nobody's. A
         * run's own record is the run's to keep. What the screens show is no choice to protect (the review's F4): a look
         * at another profile since the deletion does not refuse the way back, and the screens go back to the profile
         * only where they still show what the deletion left them on.
         */
        internal fun restoreRemovedKeys(prefs: MutablePreferences, removed: Removed): Boolean {
            val now = prefs.asMap()
            if (removed.after.any { (key, value) -> key != ACTIVE_PROFILE && now[key] != value }) return false
            for ((key, value) in removed.before) {
                if (key == PROFILE_EPOCH || key == RUN_PROFILE) continue
                if (key == ACTIVE_PROFILE && now[key] != removed.after[key]) continue
                @Suppress("UNCHECKED_CAST")
                if (value == null) prefs.remove(key) else prefs[key as Preferences.Key<Any>] = value
            }
            // The connection the deletion took is the connection again, whatever the screens show now. In a store from
            // before the two were kept apart it was only implied by the open profile: taking the key away again, with
            // the screens left on a profile looked at since, would make that one the connection (the verify's N1) — so
            // there it is written down
            val connection = removed.connection
            if (connection != null && connectionOf(prefs) != connection) prefs[CONNECTION_PROFILE] = connection
            if (PROFILE_EPOCH in removed.before) bumpProfileEpoch(prefs)
            return true
        }

        /** P3 B1: Home's layout as stored; nothing stored is the default, one connection. */
        internal fun homeLayout(prefs: Preferences): HomeLayout = HomeLayout.fromStored(prefs[HOME_LAYOUT])

        internal fun setHomeLayout(prefs: MutablePreferences, layout: HomeLayout) {
            prefs[HOME_LAYOUT] = layout.stored
        }

        /** The settings export's part of Home (the older of the two backup formats; the full backup has the key itself). */
        internal fun exportHomeLayout(settings: JSONObject, prefs: Preferences) {
            settings.put("home_layout", homeLayout(prefs).stored)
        }

        internal fun importHomeLayout(settings: JSONObject, prefs: MutablePreferences) {
            if (settings.has("home_layout")) setHomeLayout(prefs, HomeLayout.fromStored(settings.optString("home_layout")))
        }

        /** P3 B1: the profiles as a list shows them: every slot in use, the open one and the connection; a hidden one marked. */
        internal fun profileEntries(prefs: Preferences): List<ProfileEntry> {
            val active = prefs[ACTIVE_PROFILE] ?: CsqttConstants.Profiles.MIN_INDEX
            val connection = connectionOf(prefs)
            return profileIndices.filter { it == active || it == connection || profileInUse(prefs, it) }.map { profile ->
                val subscription = prefs[getProfileKey(SUBSCRIPTION_URL, profile)]?.trim().orEmpty()
                ProfileEntry(
                    index = profile,
                    name = profileDisplayName(prefs, profile),
                    kind = when {
                        subscription.isNotEmpty() -> ProfileKind.Subscription
                        prefs[getProfileKey(CSQTT_LINK_MODE, profile)] == true -> ProfileKind.Link
                        else -> ProfileKind.OwnServer
                    },
                    peer = prefs[getProfileKey(PEER, profile)]?.trim().orEmpty(),
                    link = prefs[getProfileKey(CSQTT_LINK, profile)]?.trim().orEmpty(),
                    subscriptionTitle = prefs[getProfileKey(SUBSCRIPTION_TITLE, profile)]?.trim().orEmpty(),
                    subscriptionUrl = subscription,
                    originalName = profileOriginalName(prefs, profile),
                    port = prefs[getProfileKey(SERVER_PEER_PORT, profile)] ?: CsqttConstants.Network.DEFAULT_SERVER_PEER_PORT,
                    workers = clientSetOf(prefs, profile).streams
                        ?: WorkerCountPolicy.normalize(prefs[getProfileKey(WORKERS_PER_HASH, profile)] ?: CsqttConstants.Tunnel.DEFAULT_WORKERS),
                    pinned = prefs[getProfileKey(PROFILE_PINNED, profile)] == true,
                    hidden = prefs[getProfileKey(PROFILE_HIDDEN, profile)] == true,
                    lastConnectedAt = prefs[getProfileKey(PROFILE_LAST_CONNECTED, profile)] ?: 0L,
                    addedAt = prefs[getProfileKey(PROFILE_ADDED_AT, profile)] ?: 0L,
                )
            }
        }

        /**
         * P3 B1: the first time a slot is written as a profile is when that profile was added. A slot's keys are cleared
         * when its profile is deleted or replaced, so the next one to take the slot gets a date of its own.
         */
        internal fun stampAdded(prefs: MutablePreferences, profile: Int, now: Long) {
            val key = getProfileKey(PROFILE_ADDED_AT, profile)
            if (prefs[key] == null) prefs[key] = now
        }

        /** The name the user gave in «Переименовать» (P3 B2), else the one the profile has without it. */
        /** S9: where [profile]'s messages are kept. */
        internal fun serverNoticesKey(profile: Int) = getProfileKey(SERVER_NOTICES, profile)

        /** S9: the live messages of every profile, one entry a message (NoticeStore.listed), newest first. */
        internal fun profileMessages(prefs: Preferences, nowMs: Long): List<ProfileMessage> = NoticeStore.listed(
            (CsqttConstants.Profiles.MIN_INDEX..CsqttConstants.Profiles.MAX_INDEX).mapNotNull { profile ->
                val held = prefs[getProfileKey(SERVER_NOTICES, profile)] ?: return@mapNotNull null
                Triple(profile, profileDisplayName(prefs, profile), NoticeStore.decode(held))
            },
            nowMs,
        )

        internal fun profileDisplayName(prefs: Preferences, profile: Int): String =
            prefs[getProfileKey(PROFILE_NAME_OVERRIDE, profile)]?.takeIf { it.isNotBlank() } ?: storedProfileName(prefs, profile)

        /** The profile's stored name, else the linked server's (a deploy-only slot's name, #54), else «Профиль N». */
        private fun storedProfileName(prefs: Preferences, profile: Int): String =
            prefs[getProfileKey(PROFILE_NAME, profile)]?.takeIf { it.isNotBlank() }
                ?: linkedVps(prefs, profile)?.let { prefs[getProfileKey(DEPLOY_SERVER_NAME, it)] }?.takeIf { it.isNotBlank() }
                ?: defaultProfileName(profile)

    }

    private val dataStore = appContext.dataStore

    private fun selectedProfile(prefs: Preferences): Int = selectedProfileOf(prefs, scope)

    /** The profile this store reads and writes (see [ProfileScope]). */
    internal val selectedProfileIndex: Flow<Int> = dataStore.data.map { selectedProfile(it) }
    private val secureStore = SecureStringStore(appContext)

    val activeProfile: Flow<Int> = dataStore.data.map {
        (it[ACTIVE_PROFILE] ?: CsqttConstants.Profiles.MIN_INDEX).coerceIn(
            CsqttConstants.Profiles.MIN_INDEX,
            CsqttConstants.Profiles.MAX_INDEX,
        )
    }

    /** The connection (connectionOf): the profile a start connects, the row the lists show as chosen. */
    internal val connectionProfile: Flow<Int> = dataStore.data.map { connectionOf(it) }.distinctUntilChanged()
    val tunnelLastDiagnostic: Flow<String> = dataStore.data.map {
        it[TUNNEL_LAST_DIAGNOSTIC] ?: ""
    }
    /** B5h1: the cause of the last stop the user did not ask for, kept until the next start; "" when none. */
    val lastStopCause: Flow<String> = dataStore.data.map { it[LAST_STOP_CAUSE] ?: "" }
    val showSystemApps: Flow<Boolean> = dataStore.data.map { it[SHOW_SYSTEM_APPS] ?: false }
    val csqttLink: Flow<String> = dataStore.data.map { prefs ->
        val profile = selectedProfile(prefs)
        prefs[getProfileKey(CSQTT_LINK, profile)] ?: ""
    }
    val csqttLinkMode: Flow<Boolean> = dataStore.data.map { prefs ->
        val profile = selectedProfile(prefs)
        prefs[getProfileKey(CSQTT_LINK_MODE, profile)] ?: false
    }
    /**
     * The roles batch: the active profile's link mode while it is empty (the Туннель tab may offer the other mode), null
     * once it holds a link, a server or a subscription.
     */
    internal val emptyProfileMode: Flow<Boolean?> = dataStore.data.map { prefs ->
        val profile = selectedProfile(prefs)
        if (profileModeSwitchable(prefs, profile)) prefs[getProfileKey(CSQTT_LINK_MODE, profile)] == true else null
    }

    val peer: Flow<String> = dataStore.data.map { prefs ->
        val profile = selectedProfile(prefs)
        prefs[getProfileKey(PEER, profile)] ?: ""
    }
    val vkHashes: Flow<String> = dataStore.data.map { prefs ->
        val profile = selectedProfile(prefs)
        prefs[getProfileKey(VK_HASHES, profile)] ?: ""
    }
    val secondaryVkHash: Flow<String> = dataStore.data.map { prefs ->
        val profile = selectedProfile(prefs)
        prefs[getProfileKey(SECONDARY_VK_HASH, profile)] ?: ""
    }
    /**
     * The most workers the selected profile may use: what the core takes, in «Свой звонок» that way's own limit; a
     * subscription can lower it. «Экстра потоки», which lifted 70 to 100, is gone (P3 B3): what is recommended is a
     * count per hash, which the slider marks and warns of, and caps nothing.
     */
    private fun workersMaximum(prefs: Preferences): Int {
        val profile = selectedProfile(prefs)
        val maximum = WorkerCountPolicy.maximum(
            if (callsFixed(prefs, profile)) wayOf(prefs, profile) == VkAccess.Around
            else prefs[getProfileKey(VK_AUTH_MODE, profile)] == CsqttConstants.VkAuth.MODE_AUTO_JS,
        )
        return prefs[getProfileKey(SUBSCRIPTION_POWER, profile)]
            ?.takeIf { it in 10..100 }
            ?.coerceAtMost(maximum)
            ?: maximum
    }
    val workersMaximum: Flow<Int> = dataStore.data.map { prefs -> workersMaximum(prefs) }

    /** «Динамически»'s top for a run of [profile] (card p3-dynamic-streams, review F8): 20, or its subscription's power. */
    suspend fun dynamicTopOf(profile: Int): Int {
        if (profile !in CsqttConstants.Profiles.MIN_INDEX..CsqttConstants.Profiles.MAX_INDEX) return CsqttConstants.Tunnel.DYNAMIC_TOP
        return WorkerCountPolicy.dynamicTop(dataStore.data.first()[getProfileKey(SUBSCRIPTION_POWER, profile)])
    }
    val workersPerHash: Flow<Int> = dataStore.data.map { prefs ->
        val profile = selectedProfile(prefs)
        val current = prefs[getProfileKey(WORKERS_PER_HASH, profile)] ?: CsqttConstants.Tunnel.DEFAULT_WORKERS
        WorkerCountPolicy.normalize(current, maximum = workersMaximum(prefs))
    }
    val protocol: Flow<String> = dataStore.data.map { prefs ->
        val profile = selectedProfile(prefs)
        prefs[getProfileKey(PROTOCOL, profile)] ?: "udp"
    }
    val listenPort: Flow<Int> = dataStore.data.map { prefs ->
        val profile = selectedProfile(prefs)
        prefs[getProfileKey(LISTEN_PORT, profile)] ?: 0
    }
    /** The deploy form's «Ручные порты», on the active profile's VPS record. */
    val manualPortsEnabled: Flow<Boolean> = dataStore.data.map { prefs ->
        linkedVps(prefs, selectedProfile(prefs))?.let { prefs[getProfileKey(MANUAL_PORTS_ENABLED, it)] } ?: false
    }
    val serverPeerPort: Flow<Int> = dataStore.data.map { prefs ->
        val profile = selectedProfile(prefs)
        prefs[getProfileKey(SERVER_PEER_PORT, profile)] ?: CsqttConstants.Network.DEFAULT_SERVER_PEER_PORT
    }
    val sni: Flow<String> = dataStore.data.map { prefs ->
        val profile = selectedProfile(prefs)
        prefs[getProfileKey(SNI, profile)] ?: ""
    }

    internal val tunnelAuthSnapshot: Flow<TunnelAuthSnapshot> = dataStore.data.map { prefs ->
        val profile = selectedProfile(prefs)
        val connectionPassword = readConnectionPasswordState(prefs, profile)
        TunnelAuthSnapshot(
            profile = profile,
            connectionPassword = connectionPassword.value,
            connectionPasswordState = connectionPassword.state,
            csqttLink = prefs[getProfileKey(CSQTT_LINK, profile)] ?: "",
            csqttLinkMode = prefs[getProfileKey(CSQTT_LINK_MODE, profile)] ?: false,
            addedAt = prefs[getProfileKey(PROFILE_ADDED_AT, profile)] ?: 0L,
            inUse = profileInUse(prefs, profile),
            epoch = epochOf(prefs),
        )
    }.onIo()
    val excludedApps: Flow<String> = dataStore.data.map { prefs ->
        val profile = selectedProfile(prefs)
        prefs[getProfileKey(EXCLUDED_APPS, profile)] ?: ""
    }
    val whitelistApps: Flow<String> = dataStore.data.map { prefs ->
        val profile = selectedProfile(prefs)
        prefs[getProfileKey(WHITELIST_APPS, profile)] ?: ""
    }

    internal val connectionPasswordState: Flow<StoredSecret> = dataStore.data.map { prefs ->
        val profile = selectedProfile(prefs)
        readConnectionPasswordState(prefs, profile)
    }.onIo()
    val connectionPassword: Flow<String> = connectionPasswordState.map { it.value }

    /** The creds mode of the selected profile's way ([VkAccess.of]): `auto_js` for «Свой звонок», `account` for «По хешам». */
    val vkAuthMode: Flow<String> = dataStore.data.map { prefs ->
        val profile = selectedProfile(prefs)
        wayOf(prefs, profile).authMode
    }
    val obfsMode: Flow<String> = dataStore.data.map { prefs ->
        val profile = selectedProfile(prefs)
        val mode = prefs[getProfileKey(OBFS_MODE, profile)]
        if (mode == "unified") {
            mode
        } else {
            CsqttConstants.Tunnel.DEFAULT_OBFS_MODE
        }
    }

    val turnTransport: Flow<String> = dataStore.data.map { prefs ->
        val profile = selectedProfile(prefs)
        when (prefs[getProfileKey(TURN_TRANSPORT, profile)]) {
            CsqttConstants.Tunnel.TURN_TRANSPORT_TCP_TLS -> CsqttConstants.Tunnel.TURN_TRANSPORT_TCP_TLS
            else -> CsqttConstants.Tunnel.DEFAULT_TURN_TRANSPORT
        }
    }

    /** P1 Bt part 2: the active profile's VPN MTU, as the interface takes it. */
    val vpnMtu: Flow<Int> = dataStore.data.map { prefs ->
        VpnMtu.effective(prefs[getProfileKey(VPN_MTU, selectedProfile(prefs))])
    }

    /** Per profile; the core uses it only with the TCP transport. */
    val dpiSplit: Flow<DpiSplitMode> = dataStore.data.map { prefs ->
        val profile = selectedProfile(prefs)
        DpiSplitMode.fromStored(prefs[getProfileKey(DPI_SPLIT, profile)])
    }

    val srtpMode: Flow<String> = dataStore.data.map { prefs ->
        val profile = selectedProfile(prefs)
        when (prefs[getProfileKey(SRTP_MODE, profile)]) {
            CsqttConstants.SrtpMode.WRAP -> CsqttConstants.SrtpMode.WRAP
            CsqttConstants.SrtpMode.DTLS -> CsqttConstants.SrtpMode.DTLS
            else -> CsqttConstants.SrtpMode.DEFAULT
        }
    }

    val customTurnIps: Flow<String> = dataStore.data.map { prefs ->
        val profile = selectedProfile(prefs)
        val subnetId = prefs[getProfileKey(SELECTED_TURN_SUBNET, profile)] ?: ""
        if (subnetId.isNotBlank()) {
            val stored = prefs[getProfileKey(CUSTOM_TURN_IPS, profile)]
            if (!stored.isNullOrBlank()) {
                stored
            } else {
                TurnSubnetRegistry.getJoinedIpsForSubnet(subnetId)
            }
        } else {
            ""
        }
    }

    val selectedTurnSubnet: Flow<String> = dataStore.data.map { prefs ->
        val profile = selectedProfile(prefs)
        prefs[getProfileKey(SELECTED_TURN_SUBNET, profile)] ?: ""
    }

    val turnSubnetIpLimit: Flow<String> = dataStore.data.map { prefs ->
        val profile = selectedProfile(prefs)
        prefs[getProfileKey(TURN_SUBNET_IP_LIMIT, profile)] ?: "ALL"
    }

    val captchaMode: Flow<String> = dataStore.data.map { prefs ->
        val profile = selectedProfile(prefs)
        prefs[getProfileKey(CAPTCHA_MODE, profile)] ?: "auto"
    }
    val captchaSolveMethod: Flow<String> = dataStore.data.map { prefs ->
        val profile = selectedProfile(prefs)
        prefs[getProfileKey(CAPTCHA_SOLVE_METHOD, profile)] ?: "auto"
    }
    val captchaWbvSolveMethod: Flow<String> = dataStore.data.map { prefs ->
        val profile = selectedProfile(prefs)
        prefs[getProfileKey(CAPTCHA_WBV_SOLVE_METHOD, profile)] ?: "auto"
    }

    val vkHashMode: Flow<String> = dataStore.data.map { prefs ->
        val profile = selectedProfile(prefs)
        val mode = if (callsFixed(prefs, profile)) wayOf(prefs, profile).hashMode else prefs[getProfileKey(VK_HASH_MODE, profile)]
        when (mode) {
            CsqttConstants.VkAutoHash.MODE_AUTO_JS ->
                CsqttConstants.VkAutoHash.MODE_AUTO_JS
            else -> CsqttConstants.VkAutoHash.MODE_MANUAL
        }
    }

    /** «Звонки»: the way the selected profile's two keys are ([VkAccess.of]). */
    internal val vkAccess: Flow<VkAccess> = dataStore.data.map { prefs ->
        val profile = selectedProfile(prefs)
        wayOf(prefs, profile)
    }.distinctUntilChanged()

    /** The owner's «Потоки» for a run of the selected profile: a total within its subscription's power, 0 — «Динамически»; null — the user's. */
    internal val ownerStreams: Flow<Int?> = dataStore.data.map { prefs ->
        val profile = selectedProfile(prefs)
        clientSetOf(prefs, profile).streams?.let { total ->
            OwnerStreams.capped(total, prefs[getProfileKey(SUBSCRIPTION_POWER, profile)]?.takeIf { it in 10..100 } ?: CsqttConstants.Tunnel.MAX_WORKERS)
        }
    }.distinctUntilChanged()

    /** What of the selected profile's settings the owner fixed, for the screens ([fixedOf]). */
    internal val fixedSettings: Flow<FixedSettings> = dataStore.data.map { prefs -> fixedOf(prefs, selectedProfile(prefs)) }.distinctUntilChanged()

    /** The user's additions to the owner's forced rule of the selected profile. */
    internal val forcedAdditions: Flow<ForcedAdditions> = dataStore.data.map { prefs -> forcedAdditionsOf(prefs, selectedProfile(prefs)) }.distinctUntilChanged()

    internal suspend fun saveForcedAdditions(change: (ForcedAdditions) -> ForcedAdditions) {
        dataStore.edit { prefs ->
            val profile = selectedProfile(prefs)
            prefs[getProfileKey(FORCED_ADDITIONS, profile)] = change(forcedAdditionsOf(prefs, profile)).toJson()
        }
    }

    /**
     * [noteClientSetKeys] of a run's server on the selected profile, while the profile is still of that server: the run
     * started from [sourceLink], null — from an own server's fields.
     */
    internal suspend fun saveClientSet(set: ClientSet?, sourceLink: String?) {
        dataStore.edit { prefs ->
            val profile = selectedProfile(prefs)
            val link = prefs[getProfileKey(CSQTT_LINK, profile)].orEmpty().takeIf { prefs[getProfileKey(CSQTT_LINK_MODE, profile)] == true }
            if ((link == null) != (sourceLink == null)) return@edit
            if (link != null && sourceLink != null && linkServer(link) != linkServer(sourceLink)) return@edit
            noteClientSetKeys(prefs, profile, set)
        }
    }

    /** «Авторизация» of the selected profile; «Авто» when none is stored. */
    internal val vkIdentity: Flow<VkIdentity> = dataStore.data.map { prefs ->
        VkIdentity.of(prefs[getProfileKey(VK_IDENTITY, selectedProfile(prefs))])
    }.distinctUntilChanged()

    /** Card p3-dion: the provider a run of the selected profile takes ([providerOf]). */
    internal val provider: Flow<String> = dataStore.data.map { prefs -> providerOf(prefs, selectedProfile(prefs)) }.distinctUntilChanged()

    /** Card p3-dion: the selected profile's server's provider and whether the user picked one («Провайдер»'s «Как на сервере»). */
    internal val serverProv: Flow<Pair<String, Boolean>> = dataStore.data.map { prefs -> serverProvOf(prefs, selectedProfile(prefs)) }.distinctUntilChanged()

    /** D10: the way the selected profile's server names and whether the user picked another (the «Звонки» list's first item). */
    internal val serverWay: Flow<ServerWay> = dataStore.data.map { prefs -> serverWayOf(prefs, selectedProfile(prefs)) }.distinctUntilChanged()

    /**
     * The token of the phone's selected VK account, "" when none is selected: the one account every connection makes
     * its calls with (card p3-vk-phone-account), whichever profile this store reads.
     */
    val vkAccessToken: Flow<String> = dataStore.data.map { prefs ->
        selectedVkAccount(prefs)?.let { VkAccounts.token(prefs[VK_ACCOUNTS].orEmpty(), it, secureStore::decrypt) }.orEmpty()
    }.onIo()

    /** The selected account's VK user id; "" when none is selected, or for a token that names no account. */
    val vkAccessTokenUserId: Flow<String> = dataStore.data.map { prefs -> VkAccounts.userId(selectedVkAccount(prefs).orEmpty()) }

    /**
     * What a start with no selected account is told (VK is not asked): that the phone holds no account, so a sign-in
     * is the way to one — or that it holds some and none is selected, so the list is.
     */
    internal suspend fun noAccountRefusal(): VkRefusal =
        if (vkAccounts.first().isEmpty()) VkRefusal.NoAccount else VkRefusal.NotSelected

    /** The selected account's key in [vkAccounts]; "" when none is selected. */
    internal val vkSelectedAccount: Flow<String> = dataStore.data.map { prefs -> selectedVkAccount(prefs).orEmpty() }

    /** The key of the account a refusal of VK's last unselected ([refuseVkAccountKeys]), "" when none ever was: the one a stop for a refused account is for. */
    internal val vkAccountRefused: Flow<String> = dataStore.data.map { prefs -> prefs[VK_ACCOUNT_REFUSED].orEmpty() }.distinctUntilChanged()

    val isWhitelist: Flow<Boolean> = dataStore.data.map { prefs ->
        val profile = selectedProfile(prefs)
        prefs[getProfileKey(IS_WHITELIST, profile)] ?: false
    }

    val domainRoutingEnabled: Flow<Boolean> = dataStore.data.map { prefs ->
        val profile = selectedProfile(prefs)
        prefs[getProfileKey(DOMAIN_ROUTING_ENABLED, profile)] ?: false
    }

    /** «Список RU доменов»: ON when absent (step 16). */
    val templateDomainsEnabled: Flow<Boolean> = dataStore.data.map { prefs ->
        val profile = selectedProfile(prefs)
        prefs[getProfileKey(TEMPLATE_DOMAINS_ENABLED, profile)] ?: true
    }

    val domainIsWhitelist: Flow<Boolean> = dataStore.data.map { prefs ->
        val profile = selectedProfile(prefs)
        prefs[getProfileKey(DOMAIN_IS_WHITELIST, profile)] ?: false
    }

    val directDomains: Flow<String> = dataStore.data.map { prefs ->
        val profile = selectedProfile(prefs)
        prefs[getProfileKey(DIRECT_DOMAINS, profile)] ?: ""
    }

    val directDomainsBlack: Flow<String> = dataStore.data.map { prefs ->
        val profile = selectedProfile(prefs)
        prefs[getProfileKey(DIRECT_DOMAINS_BLACK, profile)]
            ?: prefs[getProfileKey(DIRECT_DOMAINS, profile)]
            ?: ""
    }

    val directDomainsWhite: Flow<String> = dataStore.data.map { prefs ->
        val profile = selectedProfile(prefs)
        prefs[getProfileKey(DIRECT_DOMAINS_WHITE, profile)] ?: ""
    }

    val ipRoutingEnabled: Flow<Boolean> = dataStore.data.map { prefs ->
        val profile = selectedProfile(prefs)
        prefs[getProfileKey(IP_ROUTING_ENABLED, profile)] ?: false
    }

    val ipIsWhitelist: Flow<Boolean> = dataStore.data.map { prefs ->
        val profile = selectedProfile(prefs)
        prefs[getProfileKey(IP_IS_WHITELIST, profile)] ?: false
    }

    val directIpsBlack: Flow<String> = dataStore.data.map { prefs ->
        val profile = selectedProfile(prefs)
        prefs[getProfileKey(DIRECT_IPS_BLACK, profile)] ?: ""
    }

    val directIpsWhite: Flow<String> = dataStore.data.map { prefs ->
        val profile = selectedProfile(prefs)
        prefs[getProfileKey(DIRECT_IPS_WHITE, profile)] ?: ""
    }

    /** What the active profile asks of the VPN interface (B5d2), in one read. */
    internal val vpnSettings: Flow<VpnSettings> = dataStore.data.map { prefs ->
        val profile = selectedProfile(prefs)
        fun apps(key: Preferences.Key<String>) = prefs[getProfileKey(key, profile)].orEmpty().split(',').filter(String::isNotBlank).toSet()
        val ipsWhite = prefs[getProfileKey(IP_IS_WHITELIST, profile)] ?: false
        VpnSettings(
            appsWhitelist = prefs[getProfileKey(IS_WHITELIST, profile)] ?: false,
            whitelistApps = apps(WHITELIST_APPS),
            excludedApps = apps(EXCLUDED_APPS),
            allApps = prefs[getProfileKey(APP_ROUTING_ALL, profile)] ?: false,
            lanBypass = lanBypassOf(prefs, profile),
            dnsOverride = dnsOverrideOf(prefs, profile),
            ipsWhitelist = ipsWhite,
            ips = prefs[getProfileKey(if (ipsWhite) DIRECT_IPS_WHITE else DIRECT_IPS_BLACK, profile)].orEmpty(),
            mtu = VpnMtu.effective(prefs[getProfileKey(VPN_MTU, profile)]),
        )
    }.distinctUntilChanged()

    /** «Локальная сеть напрямую» (M-64): ON when absent. */
    val lanBypass: Flow<Boolean> = dataStore.data.map { prefs -> lanBypassOf(prefs, selectedProfile(prefs)) }

    /** «DNS» (M-67 / D26): 1–2 IPv4 addresses in place of the server's; empty = «С сервера». */
    val dnsOverride: Flow<String> = dataStore.data.map { prefs -> dnsOverrideOf(prefs, selectedProfile(prefs)) }

    val appRoutingAll: Flow<Boolean> = dataStore.data.map { prefs ->
        prefs[getProfileKey(APP_ROUTING_ALL, selectedProfile(prefs))] ?: false
    }

    /** M-59: «Все с VPN» for the active profile; the black and white lists are left as they are. */
    suspend fun saveAppRoutingAll(enabled: Boolean) {
        dataStore.edit { prefs ->
            val profile = selectedProfile(prefs)
            prefs[getProfileKey(APP_ROUTING_ALL, profile)] = enabled
        }
    }

    /** «Маршруты»: everything the tab shows of the profile's rules — its own, its server's and the choice — in one read. */
    internal val routesView: Flow<RoutesView> = dataStore.data.map { prefs -> routesViewOf(prefs, selectedProfile(prefs)) }.distinctUntilChanged()

    /** B5b: what each profile uses now, for «Скопировать правила»'s rows. */
    internal val rulesUses: Flow<Map<Int, RulesUse>> = dataStore.data.map { prefs ->
        profileEntries(prefs).associate { it.index to routesViewOf(prefs, it.index).use }
    }.distinctUntilChanged()

    /** B5b: the choice of the profile this store reads — «Свои правила» (true) or «Правила сервера». */
    internal val routingOwn: Flow<Boolean> = dataStore.data.map { it[getProfileKey(ROUTING_OWN, selectedProfile(it))] == true }.distinctUntilChanged()

    /** B5b: «Свои правила» or «Правила сервера» on this profile; the server's is the key's absence, as before the choice. */
    internal suspend fun saveRoutingOwn(own: Boolean) {
        dataStore.edit { chooseRulesKeys(it, selectedProfile(it), own) }
    }

    /** B5b: the rule this profile's server sent, as it came; null — none came within a connect's wait — removes it. */
    internal suspend fun saveServerRoutingRule(json: String?) {
        dataStore.edit { noteServerRuleKey(it, selectedProfile(it), json) }
    }

    /**
     * B5b «Скопировать правила»: what [source] uses now — read in the same edit — in place of each target's own rules,
     * with «Свои правила» chosen there, kept for «Вернуть». Nothing is written when the source has nothing to give (its
     * server's rule went meanwhile).
     */
    internal suspend fun copyRules(source: RulesSource, targets: Collection<Int>): CopyDone {
        var done = CopyDone.NOTHING
        dataStore.edit { prefs ->
            val rules = when (source) {
                is RulesSource.Profile -> routesViewOf(prefs, source.profile).inForce
                is RulesSource.Server -> storedServerRule(prefs, source.profile)?.let(RuleSet::of)
            }
            if (rules != null) done = copyRulesKeys(prefs, rules, targets)
        }
        return done
    }

    /** M-57: the active profile's domain and IP rules in one read (the black domain list falls back to the legacy key). */
    internal val routingSnapshot: Flow<RoutingSnapshot> = dataStore.data.map { prefs ->
        val profile = selectedProfile(prefs)
        RoutingSnapshot(
            domainIsWhitelist = prefs[getProfileKey(DOMAIN_IS_WHITELIST, profile)] ?: false,
            directDomainsBlack = prefs[getProfileKey(DIRECT_DOMAINS_BLACK, profile)]
                ?: prefs[getProfileKey(DIRECT_DOMAINS, profile)]
                ?: "",
            directDomainsWhite = prefs[getProfileKey(DIRECT_DOMAINS_WHITE, profile)] ?: "",
            templateDomainsEnabled = prefs[getProfileKey(TEMPLATE_DOMAINS_ENABLED, profile)] ?: true,
            ipIsWhitelist = prefs[getProfileKey(IP_IS_WHITELIST, profile)] ?: false,
            directIpsBlack = prefs[getProfileKey(DIRECT_IPS_BLACK, profile)] ?: "",
            directIpsWhite = prefs[getProfileKey(DIRECT_IPS_WHITE, profile)] ?: "",
        )
    }.distinctUntilChanged()

    /** See PROFILE_EPOCH: each tab's saved form state is keyed on the profile and this. */
    val profileEpoch: Flow<Int> = dataStore.data.map { it[PROFILE_EPOCH] ?: 0 }

    /** Classic's «Профиль конфигурации»: the profiles in use and the active one, with their names (M-97). */
    internal val profileList: Flow<List<Pair<Int, String>>> = dataStore.data.map(::profileList)

    /** P3 B1: Home's layout; [cachedHomeLayout] is the last one read in this process. */
    internal val homeLayout: Flow<HomeLayout> = dataStore.data.map(::homeLayout)
        .distinctUntilChanged().onEach { cachedHomeLayout = it }

    internal suspend fun saveHomeLayout(layout: HomeLayout) {
        dataStore.edit { setHomeLayout(it, layout) }
    }

    /** P3 B1: the profiles as the lists show them, with how they are ordered and the user's own order. */
    internal val profileEntries: Flow<List<ProfileEntry>> = dataStore.data.map(::profileEntries).distinctUntilChanged()
    internal val profileSort: Flow<ProfileSort> = dataStore.data.map { ProfileSort.fromStored(it[PROFILE_SORT]) }.distinctUntilChanged()
    internal val profileOrder: Flow<List<Int>> = dataStore.data.map { ProfileOrder.decode(it[PROFILE_ORDER]) }.distinctUntilChanged()

    internal suspend fun saveProfileSort(sort: ProfileSort) {
        dataStore.edit { it[PROFILE_SORT] = sort.stored }
    }

    /** A row was moved (moveProfileKeys). */
    internal suspend fun saveProfileMove(order: List<Int>) {
        dataStore.edit { moveProfileKeys(it, order) }
    }

    /** A subscription's own eye (setSubscriptionOnMainKeys). */
    internal suspend fun setSubscriptionOnMain(url: String, onMain: Boolean) {
        dataStore.edit { setSubscriptionOnMainKeys(it, url, onMain) }
    }

    /** «Вернуть» after a deletion (restoreRemovedKeys); false when the store has moved on since and nothing was written. */
    internal suspend fun restoreRemoved(removed: Removed): Boolean {
        var done = false
        dataStore.edit { done = restoreRemovedKeys(it, removed) }
        return done
    }

    internal suspend fun setProfilePinned(profile: Int, pinned: Boolean) {
        dataStore.edit { prefs ->
            val key = getProfileKey(PROFILE_PINNED, profile)
            if (pinned) prefs[key] = true else prefs.remove(key)
        }
    }

    /** A run on [profile] works: «по последнему подключению» goes by it. Nothing is written for a slot no longer in use. */
    internal suspend fun markProfileConnected(profile: Int, now: Long) {
        dataStore.edit { prefs ->
            if (profile in profileIndices && profileInUse(prefs, profile)) prefs[getProfileKey(PROFILE_LAST_CONNECTED, profile)] = now
        }
    }

    /** Profiles the user has (a peer, link, subscription, VPS record or name): a new one never lands on them (M-39). */
    val occupiedProfiles: Flow<Set<Int>> = dataStore.data.map { prefs ->
        (CsqttConstants.Profiles.MIN_INDEX..CsqttConstants.Profiles.MAX_INDEX).filter { profileInUse(prefs, it) }.toSet()
    }

    /** Subscription metadata of every slot imported from a subscription. */
    internal val profileSubscriptions: Flow<Map<Int, ProfileSubscriptionInfo>> = dataStore.data.map { prefs ->
        (CsqttConstants.Profiles.MIN_INDEX..CsqttConstants.Profiles.MAX_INDEX).mapNotNull { p ->
            val url = prefs[getProfileKey(SUBSCRIPTION_URL, p)]?.trim().orEmpty()
            if (url.isEmpty()) return@mapNotNull null
            p to ProfileSubscriptionInfo(
                url = url,
                title = prefs[getProfileKey(SUBSCRIPTION_TITLE, p)]?.trim().orEmpty(),
                subUuid = prefs[getProfileKey(SUBSCRIPTION_UUID, p)].orEmpty(),
                nodeName = prefs[getProfileKey(SUBSCRIPTION_NODE, p)]?.trim().orEmpty(),
                powerLimit = prefs[getProfileKey(SUBSCRIPTION_POWER, p)] ?: 0,
            )
        }.toMap()
    }

    /** Subscription-level metadata keyed by subscription URL. */
    internal val subscriptionMeta: Flow<Map<String, SubscriptionMeta>> = dataStore.data.map { prefs ->
        decodeSubscriptionMeta(prefs[SUBSCRIPTION_META])
    }

    internal suspend fun renameProfile(profile: Int, name: String) {
        dataStore.edit { renameProfileKeys(it, profile, name) }
    }

    /** On the main screen or off it; false when [profile] is the connection, which is always on it. */
    internal suspend fun setProfileHidden(profile: Int, hidden: Boolean): Boolean {
        var done = false
        dataStore.edit { done = setProfileHiddenKeys(it, profile, hidden) }
        return done
    }

    internal suspend fun readProfileConnectionSettings(profile: Int): ProfileConnectionSnapshot =
        dataStore.data.map { prefs ->
            val secret = readConnectionPasswordState(prefs, profile)
            ProfileConnectionSnapshot(
                peer = prefs[getProfileKey(PEER, profile)] ?: "",
                serverPeerPort = prefs[getProfileKey(SERVER_PEER_PORT, profile)]
                    ?: CsqttConstants.Network.DEFAULT_SERVER_PEER_PORT,
                connectionPassword = secret.value,
                connectionPasswordState = secret.state,
                workersPerHash = WorkerCountPolicy.normalize(
                    prefs[getProfileKey(WORKERS_PER_HASH, profile)] ?: CsqttConstants.Tunnel.DEFAULT_WORKERS,
                ),
                csqttLink = prefs[getProfileKey(CSQTT_LINK, profile)] ?: "",
                csqttLinkMode = prefs[getProfileKey(CSQTT_LINK_MODE, profile)] ?: false,
                subscriptionUrl = prefs[getProfileKey(SUBSCRIPTION_URL, profile)] ?: "",
                subscriptionTitle = prefs[getProfileKey(SUBSCRIPTION_TITLE, profile)] ?: "",
                subscriptionPower = prefs[getProfileKey(SUBSCRIPTION_POWER, profile)] ?: 0,
            )
        }.first()

    suspend fun saveProfileConnectionSettings(
        profile: Int,
        peer: String,
        serverPeerPort: Int,
        connectionPassword: String,
        workersPerHash: Int,
    ) {
        dataStore.edit { prefs ->
            prefs[getProfileKey(PEER, profile)] = peer.trim()
            prefs[getProfileKey(SERVER_PEER_PORT, profile)] = serverPeerPort.coerceIn(1, 65535)
            prefs[getProfileKey(WORKERS_PER_HASH, profile)] =
                WorkerCountPolicy.normalize(workersPerHash)
            val localKey = getProfileKey(CONNECTION_PASSWORD_LOCAL, profile)
            val legacyKey = getProfileKey(CONNECTION_PASSWORD, profile)
            val encryptedKey = getProfileKey(CONNECTION_PASSWORD_ENCRYPTED, profile)
            if (connectionPassword.isBlank()) {
                prefs.remove(localKey)
            } else {
                prefs[localKey] = connectionPassword
            }
            prefs.remove(legacyKey)
            prefs.remove(encryptedKey)
        }
    }

    suspend fun saveProfileParticipantLink(profile: Int, link: String) {
        dataStore.edit { prefs ->
            writeLinkKeys(prefs, profile, link.trim())
        }
    }

    suspend fun saveProfileParticipantMode(profile: Int, enabled: Boolean) {
        dataStore.edit { prefs ->
            prefs[getProfileKey(CSQTT_LINK_MODE, profile)] = enabled
        }
    }

    suspend fun saveProfileWorkersPerHash(profile: Int, workersPerHash: Int) {
        dataStore.edit { prefs ->
            prefs[getProfileKey(WORKERS_PER_HASH, profile)] =
                WorkerCountPolicy.normalize(workersPerHash, maximum = CsqttConstants.Tunnel.MAX_WORKERS)
        }
    }

    /** Writes subscription nodes into profile slots as the owner's links (M-170); a node's power caps the worker count. */
    internal suspend fun applySubscriptionImport(writes: List<SubscriptionProfileWrite>) {
        if (writes.isEmpty()) return
        dataStore.edit { prefs -> writes.forEach { writeSubscriptionNode(prefs, it) } }
    }

    /** The first slot no profile uses (M-39). */
    internal suspend fun findFirstFreeProfile(): Int? = dataStore.data.map { prefs ->
        (CsqttConstants.Profiles.MIN_INDEX..CsqttConstants.Profiles.MAX_INDEX).firstOrNull { !profileInUse(prefs, it) }
    }.first()

    /**
     * Deletes a profile: every connection key (hashes, token, modes, routing and app lists, subscription, its VPS link),
     * making the slot free again; its VPS record stays (M-40, M-41).
     */
    suspend fun clearProfile(profile: Int) {
        dataStore.edit { prefs -> deleteProfileKeys(prefs, profile) }
    }

    /**
     * «Удалить профиль»: the profile alone. Its VPS record stays (M-41) — «Сервер» lists the records since P3 B4a, and
     * a record is deleted there.
     */
    internal suspend fun deleteProfile(profile: Int): Removed {
        var removed = Removed.NOTHING
        dataStore.edit { prefs -> removed = removing(prefs, setOf(profile)) { deleteProfileKeys(it, profile) } }
        return removed
    }

    /** P3 B4a: the VPS records, for «Сервер». */
    internal val vpsEntries: Flow<List<VpsEntry>> = dataStore.data.map(::vpsEntries).distinctUntilChanged()

    /** The VPS record the connection's profile links, or null: the one «Сервер» opens on. */
    internal val connectionVps: Flow<Int?> = dataStore.data.map { prefs -> linkedVps(prefs, connectionOf(prefs)) }.distinctUntilChanged()

    /** The profiles that dial a server of the user's own, for «Сервер»: which of them is on which server of a VPS. */
    internal val serverProfiles: Flow<List<ServerProfile>> = dataStore.data.map { prefs ->
        profileEntries(prefs).filter { it.kind == ProfileKind.OwnServer }
            .map {
                ServerProfile(
                    it.index, it.name, it.peer, it.port, linkedVps(prefs, it.index),
                    panelHost = prefs[getProfileKey(SERVER_PANEL_HOST, it.index)]?.trim().orEmpty(),
                    webPort = prefs[getProfileKey(SERVER_WEB_PORT, it.index)] ?: CsqttConstants.Network.DEFAULT_SERVER_WEB_PORT,
                )
            }
    }.distinctUntilChanged()

    /**
     * P3 B4b-2: what «Главная» offers when the server refused profile [profile]'s connection password (null: the
     * connection's — a cause restored after the process died names no run): «Обновить с сервера» from the VPS record it
     * links; for an own server's profile that links none, the way to its form and to «Добавить VPS»; a swgPanel server's
     * profile the same, through its panel (card p3-swg-refresh); nothing for any other link's profile or a subscription's
     * node, whose password is their owner's.
     */
    internal suspend fun passwordFix(profile: Int?): PasswordFix? = withContext(Dispatchers.IO) {
        val prefs = dataStore.data.first()
        val index = profile ?: connectionOf(prefs)
        val entry = profileEntries(prefs).firstOrNull { it.index == index } ?: return@withContext null
        // a swgPanel server's device, written as a link: its panel gives it again, through the VPS it is on (card
        // p3-swg-refresh: a device deleted or its password changed in the panel left no way out but deleting the profile)
        prefs[getProfileKey(SWG_REF, index)]?.let(SwgRef::parse)?.let { ref ->
            val vps = linkedVps(prefs, index)?.takeIf { vps -> vpsEntries(prefs).any { it.index == vps } }
            return@withContext if (vps != null) PasswordFix.FromServer(vps, index, ref.iface) else PasswordFix.NoSsh
        }
        if (entry.kind != ProfileKind.OwnServer) return@withContext null
        val vps = linkedVps(prefs, index)?.takeIf { vps -> vpsEntries(prefs).any { it.index == vps } }
        if (vps != null) PasswordFix.FromServer(vps, index) else PasswordFix.NoSsh
    }

    /** VPS record [index]'s sign-in with its secrets; null when there is no such record. */
    internal suspend fun vpsAccess(index: Int): VpsAccess? = withContext(Dispatchers.IO) {
        val prefs = dataStore.data.first()
        val entry = vpsEntries(prefs).firstOrNull { it.index == index } ?: return@withContext null
        VpsAccess(
            name = entry.name,
            host = entry.host,
            sshPort = prefs[getProfileKey(DEPLOY_SSH_PORT, index)]?.trim()?.ifEmpty { null } ?: CsqttConstants.Network.DEFAULT_SSH_PORT.toString(),
            login = entry.login,
            password = readSecret(prefs, DEPLOY_PASSWORD_ENCRYPTED, DEPLOY_PASSWORD, index),
            byKey = entry.byKey,
            privateKey = readSecret(prefs, SSH_PRIVATE_KEY_ENCRYPTED, SSH_PRIVATE_KEY, index),
            keyPassphrase = readSecret(prefs, SSH_KEY_PASSPHRASE_ENCRYPTED, SSH_KEY_PASSPHRASE, index),
            certificate = readSecret(prefs, SSH_CERTIFICATE_ENCRYPTED, SSH_CERTIFICATE, index),
            appKeyPub = prefs[getProfileKey(SSH_APP_KEY_PUB, index)]?.trim().orEmpty().takeIf { entry.byKey }.orEmpty(),
            pendingKey = readSecret(prefs, SSH_APP_KEY_PENDING_ENCRYPTED, SSH_APP_KEY_PENDING, index),
            pendingPub = prefs[getProfileKey(SSH_APP_KEY_PENDING_PUB, index)]?.trim().orEmpty(),
        )
    }

    /** The sign-in to the VPS [profile]'s server is on (item 45); null: no record of it, or one that lacks what it signs in with. */
    internal suspend fun panelVpsAccess(profile: Int): VpsAccess? {
        val vps = linkedVps(dataStore.data.first(), profile) ?: return null
        return vpsAccess(vps)?.takeIf { it.host.isNotBlank() && it.login.isNotBlank() && (if (it.byKey) it.privateKey else it.password).isNotEmpty() }
    }

    /**
     * «Проверить сервер» stores the form whole, in one write (never a field at a time): into record [index], or with
     * null into a new record (freeVpsIndex). Returns the record's index; null when a new one found no free slot.
     */
    internal suspend fun saveVpsAccess(index: Int?, access: VpsAccess): Int? {
        var saved: Int? = null
        dataStore.edit { prefs ->
            val vps = index ?: (freeVpsIndex(prefs) ?: return@edit).also { clearProfileKeys(prefs, it, VPS) }
            // the app's own key stays the app's while the form keeps it as the key it signs in with; another key, or a
            // password, and it is the user's sign-in from here (the line the app put on the server stays there)
            val kept = readSecret(prefs, SSH_PRIVATE_KEY_ENCRYPTED, SSH_PRIVATE_KEY, vps)
            if (!access.byKey || access.privateKey != kept) prefs.remove(getProfileKey(SSH_APP_KEY_PUB, vps))
            prefs[getProfileKey(DEPLOY_SERVER_NAME, vps)] = access.name.trim()
            prefs[getProfileKey(DEPLOY_IP, vps)] = access.host.trim()
            prefs[getProfileKey(DEPLOY_SSH_PORT, vps)] = access.sshPort.trim()
            prefs[getProfileKey(DEPLOY_LOGIN, vps)] = access.login.trim()
            prefs[getProfileKey(SSH_KEYS_MODE, vps)] = access.byKey
            prefs.putSecret(DEPLOY_PASSWORD_ENCRYPTED, DEPLOY_PASSWORD, access.password, vps)
            prefs.putSecret(SSH_PRIVATE_KEY_ENCRYPTED, SSH_PRIVATE_KEY, access.privateKey, vps)
            prefs.putSecret(SSH_KEY_PASSPHRASE_ENCRYPTED, SSH_KEY_PASSPHRASE, access.keyPassphrase, vps)
            prefs.putSecret(SSH_CERTIFICATE_ENCRYPTED, SSH_CERTIFICATE, access.certificate, vps)
            saved = vps
        }
        return saved
    }

    /**
     * «Вход без пароля», before anything goes to the server (P2 B2): the key made for VPS [vps] is kept first, so that a
     * process killed after the install leaves a line the app can still find and remove. False: there is no such record.
     */
    internal suspend fun saveLoginKeyPending(vps: Int, privateKey: String, publicBlob: String): Boolean {
        var saved = false
        dataStore.edit { prefs ->
            if (!vpsRecordExists(prefs, vps)) return@edit
            prefs.putSecret(SSH_APP_KEY_PENDING_ENCRYPTED, SSH_APP_KEY_PENDING, privateKey, vps)
            prefs[getProfileKey(SSH_APP_KEY_PENDING_PUB, vps)] = publicBlob
            saved = true
        }
        return saved
    }

    // ---- swgPanel (card p3-create-swg) --------------------------------------------------------------------------------

    /** The panels the app has access to; a list that cannot be read is none (its tokens are minted again). */
    internal suspend fun swgPanels(): List<SwgPanel> = withContext(Dispatchers.IO) {
        SwgPanels.decode(dataStore.data.first()[SWG_PANELS]?.let { secureStore.decrypt(it) })
    }

    /** [panel] kept (by its id: a VPS's, or an address), [drop] ids gone; written only from a verified answer (§4). */
    internal suspend fun saveSwgPanel(panel: SwgPanel?, drop: Set<String> = emptySet()) {
        dataStore.edit { prefs ->
            val now = SwgPanels.decode(prefs[SWG_PANELS]?.let { secureStore.decrypt(it) })
                .filter { it.id != panel?.id && it.id !in drop } + listOfNotNull(panel)
            if (now.isEmpty()) prefs.remove(SWG_PANELS) else prefs[SWG_PANELS] = secureStore.encrypt(SwgPanels.encode(now))
        }
    }

    /** The login and password of a master this app installed on VPS [vps]; ("", "") when none. [pending]: its install's. */
    internal suspend fun swgPanelLogin(vps: Int, pending: Boolean = false): Pair<String, String> {
        val prefs = dataStore.data.first()
        return if (pending) prefs[getProfileKey(SWG_PENDING_LOGIN, vps)].orEmpty() to
            readSecret(prefs, SWG_PENDING_PASSWORD_ENCRYPTED, SWG_PENDING_PASSWORD, vps)
        else prefs[getProfileKey(SWG_LOGIN, vps)].orEmpty() to readSecret(prefs, SWG_PASSWORD_ENCRYPTED, SWG_PASSWORD, vps)
    }

    /** A master's install about to start: its login and password kept first, so a death during the run loses neither. */
    internal suspend fun saveSwgPending(vps: Int, login: String, password: String): Boolean {
        var saved = false
        dataStore.edit { prefs ->
            if (!vpsRecordExists(prefs, vps)) return@edit
            prefs[getProfileKey(SWG_PENDING_LOGIN, vps)] = login
            prefs.putSecret(SWG_PENDING_PASSWORD_ENCRYPTED, SWG_PENDING_PASSWORD, password, vps)
            saved = true
        }
        return saved
    }

    /** The install's end: [ok] moves the pending login and password to the panel's; [ok] false drops them. */
    internal suspend fun settleSwgPending(vps: Int, ok: Boolean) {
        dataStore.edit { prefs ->
            if (!vpsRecordExists(prefs, vps)) return@edit
            val login = prefs[getProfileKey(SWG_PENDING_LOGIN, vps)].orEmpty()
            val password = readSecret(prefs, SWG_PENDING_PASSWORD_ENCRYPTED, SWG_PENDING_PASSWORD, vps)
            if (ok && login.isNotEmpty() && password.isNotEmpty()) {
                prefs[getProfileKey(SWG_LOGIN, vps)] = login
                prefs.putSecret(SWG_PASSWORD_ENCRYPTED, SWG_PASSWORD, password, vps)
            }
            prefs.remove(getProfileKey(SWG_PENDING_LOGIN, vps))
            prefs.putSecret(SWG_PENDING_PASSWORD_ENCRYPTED, SWG_PENDING_PASSWORD, "", vps)
        }
    }

    /** swgPanel removed from VPS [vps] by the app: the login and password it kept for it go. */
    internal suspend fun dropSwgLogin(vps: Int) {
        dataStore.edit { prefs ->
            if (!vpsRecordExists(prefs, vps)) return@edit
            prefs.remove(getProfileKey(SWG_LOGIN, vps))
            prefs.putSecret(SWG_PASSWORD_ENCRYPTED, SWG_PASSWORD, "", vps)
        }
    }

    /**
     * The profiles the app wrote for swgPanel servers, each with its ref (card p3-swg-connect): written as imported links,
     * they are no own server's profiles ([serverProfiles]); a server row on «Сервер» finds its own among them.
     */
    internal val swgServerProfiles: Flow<List<Pair<ServerProfile, SwgRef>>> = dataStore.data.map { prefs ->
        profileEntries(prefs).mapNotNull { e ->
            val ref = prefs[getProfileKey(SWG_REF, e.index)]?.let(SwgRef::parse) ?: return@mapNotNull null
            // a link keeps its server's address in the link itself, not in the profile's own address keys
            val link = parseCsqttLink(e.link)
            ServerProfile(e.index, e.name, link?.host ?: e.peer, link?.port ?: e.port, linkedVps(prefs, e.index)) to ref
        }
    }.distinctUntilChanged()

    /** The swgPanel server each profile was made from (SwgRef), by profile. */
    internal suspend fun swgRefs(): Map<Int, SwgRef> {
        val prefs = dataStore.data.first()
        return (CsqttConstants.Profiles.MIN_INDEX..CsqttConstants.Profiles.MAX_INDEX).mapNotNull { i ->
            prefs[getProfileKey(SWG_REF, i)]?.let(SwgRef::parse)?.let { i to it }
        }.toMap()
    }

    /**
     * A profile from a device a swgPanel gave this phone ([link], built from the panel's answer), into [target] (the profile
     * already made from that server, or a new one), tied to VPS [vps] and to [ref]. A new one is called [name]; [target] keeps
     * its own where the user gave it or [name] is empty. Null with no room.
     */
    internal suspend fun saveSwgProfile(link: String, target: Int?, name: String, vps: Int, ref: SwgRef): Pair<Int, String>? {
        var written: Pair<Int, String>? = null
        dataStore.edit { prefs ->
            // a new profile's name made free among the profiles, as a read-back's is: a second server of one VPS (the review's O19)
            val profile = importLinkKeys(prefs, link, target, if (target == null) freeProfileName(prefs, name, -1) else "") ?: return@edit
            prefs[getProfileKey(SWG_REF, profile)] = ref.encode()
            prefs[getProfileKey(VPS_REF, profile)] = vps
            // (by [name] too: the link it was just written from has it as its title, not yet made free among the profiles)
            if (target != null && name.isNotEmpty()) followTitleKeys(prefs, vps, listOf(profile), name, name)
            written = profile to profileDisplayName(prefs, profile)
        }
        return written
    }

    /**
     * The app's key is on the server and signs in (P3 B4b-2): VPS [vps] signs in with it from here. [dropPassword]: the
     * login is root, whose password the phone no longer keeps; a login that becomes root through sudo keeps its password,
     * which sudo asks for.
     */
    internal suspend fun useLoginKey(vps: Int, privateKey: String, publicBlob: String, dropPassword: Boolean) {
        dataStore.edit { prefs ->
            if (!vpsRecordExists(prefs, vps)) return@edit
            prefs[getProfileKey(SSH_KEYS_MODE, vps)] = true
            prefs.putSecret(SSH_PRIVATE_KEY_ENCRYPTED, SSH_PRIVATE_KEY, privateKey, vps)
            prefs.putSecret(SSH_KEY_PASSPHRASE_ENCRYPTED, SSH_KEY_PASSPHRASE, "", vps)
            prefs.putSecret(SSH_CERTIFICATE_ENCRYPTED, SSH_CERTIFICATE, "", vps)
            prefs[getProfileKey(SSH_APP_KEY_PUB, vps)] = publicBlob
            prefs.putSecret(SSH_APP_KEY_PENDING_ENCRYPTED, SSH_APP_KEY_PENDING, "", vps)
            prefs.remove(getProfileKey(SSH_APP_KEY_PENDING_PUB, vps))
            if (dropPassword) prefs.putSecret(DEPLOY_PASSWORD_ENCRYPTED, DEPLOY_PASSWORD, "", vps)
        }
    }

    /**
     * The app's key is off the server, or no longer the record's (P3 B4b-2): VPS [vps] signs in with [password] again, and
     * the app's key and a pending one are forgotten. [password] null: the record keeps whatever password it holds.
     */
    internal suspend fun dropLoginKey(vps: Int, password: String?) {
        dataStore.edit { prefs ->
            if (!vpsRecordExists(prefs, vps)) return@edit
            prefs[getProfileKey(SSH_KEYS_MODE, vps)] = false
            prefs.putSecret(SSH_PRIVATE_KEY_ENCRYPTED, SSH_PRIVATE_KEY, "", vps)
            prefs.remove(getProfileKey(SSH_APP_KEY_PUB, vps))
            prefs.putSecret(SSH_APP_KEY_PENDING_ENCRYPTED, SSH_APP_KEY_PENDING, "", vps)
            prefs.remove(getProfileKey(SSH_APP_KEY_PENDING_PUB, vps))
            if (password != null) prefs.putSecret(DEPLOY_PASSWORD_ENCRYPTED, DEPLOY_PASSWORD, password, vps)
        }
    }

    /** «Переименовать VPS»: its own label; blank, it is called by its address again. */
    internal suspend fun renameVps(index: Int, name: String) {
        dataStore.edit { prefs -> if (vpsRecordExists(prefs, index)) prefs[getProfileKey(DEPLOY_SERVER_NAME, index)] = name.trim() }
    }

    /** What deleting VPS record [index] does to the profiles that link it, with their names. */
    internal fun vpsDeletePreview(index: Int): Flow<Pair<VpsDeletePreview, Map<Int, String>>> = dataStore.data.map { prefs ->
        val preview = vpsDeletePreview(prefs, index)
        preview to (preview.keep + preview.shadows).associateWith { profileDisplayName(prefs, it) }
    }.distinctUntilChanged()

    /** «Сервер» shows «Все серверы», and not one VPS. */
    internal val allServers: Flow<Boolean> = dataStore.data.map { it[ALL_SERVERS] == true }.distinctUntilChanged()

    internal suspend fun saveAllServers(all: Boolean) {
        dataStore.edit { if (all) it[ALL_SERVERS] = true else it.remove(ALL_SERVERS) }
    }

    internal fun hiddenLeftovers(vps: Int): Flow<Set<String>> = dataStore.data.map { hiddenLeftovers(it, vps) }.distinctUntilChanged()

    /** Changes what is hidden on VPS [vps]: [change] is given what is hidden now. */
    internal suspend fun hideLeftovers(vps: Int, change: (Set<String>) -> Set<String>) {
        dataStore.edit { prefs ->
            val now = hiddenLeftovers(prefs, vps)
            val then = change(now)
            if (then != now) hideLeftovers(prefs, vps, then)
        }
    }

    /** «Удалить VPS из приложения» (deleteVpsKeysAndProfiles); what went comes back whole, for «Вернуть». */
    internal suspend fun deleteVps(index: Int, withProfiles: Boolean): Removed {
        var removed = Removed.NOTHING
        dataStore.edit { prefs ->
            val gone = if (withProfiles) vpsDeletePreview(prefs, index).let { (it.keep + it.shadows).toSet() } else emptySet()
            removed = removing(prefs, gone) { deleteVpsKeysAndProfiles(it, index, withProfiles) }
            // the access to a panel on this VPS goes with it: its slot is the next VPS's (the review's O16, the verify's V-owner-8)
            prefs[SWG_PANELS]?.let { kept ->
                val now = SwgPanels.decode(secureStore.decrypt(kept)).filter { it.vps != index }
                if (now.isEmpty()) prefs.remove(SWG_PANELS) else prefs[SWG_PANELS] = secureStore.encrypt(SwgPanels.encode(now))
            }
        }
        return removed
    }

    /**
     * The panel of [profile]'s server as the profile holds it; null for a profile that holds none (a link's, or one
     * whose server was never read back).
     */
    internal suspend fun panelAccess(profile: Int): PanelAccess? = withContext(Dispatchers.IO) {
        val prefs = dataStore.data.first()
        val panel = serverPanelOf(prefs, profile) { holder -> readSecret(prefs, SERVER_WEB_PASSWORD_ENCRYPTED, SERVER_WEB_PASSWORD, holder) }
            ?: return@withContext null
        PanelAccess(panel.url, prefs[getProfileKey(SERVER_WEB_LOGIN, profile)].orEmpty(), panel.webPassword)
    }

    /**
     * The name a new profile for a server of VPS [vps] is given ([recordFromReadBack]: the server's [title], else the VPS's own name, else its address,
     * made free among the profiles — «Хельсинки», «Хельсинки 2»): what «Создать новый»'s «Будет» names.
     */
    internal suspend fun newServerProfileName(vps: Int, title: String = ""): String = withContext(Dispatchers.IO) {
        val prefs = dataStore.data.first()
        val name = title.ifEmpty { vpsNameOf(prefs, vps) }
        if (name.isEmpty()) "" else freeProfileName(prefs, name, -1)
    }

    /** What the profiles that will follow a server's «Переименовать» are called now ([titleFollowers]). */
    internal suspend fun titleFollowerNames(vps: Int, profiles: List<Int>, was: String): List<String> = withContext(Dispatchers.IO) {
        val prefs = dataStore.data.first()
        titleFollowers(prefs, vps, profiles, was).map { profileDisplayName(prefs, it) }
    }

    internal suspend fun followTitle(vps: Int, profiles: List<Int>, was: String, title: String) {
        dataStore.edit { prefs -> followTitleKeys(prefs, vps, profiles, was, title) }
    }

    /** A server's connection read back from VPS [vps] into a profile ([recordFromReadBack]). */
    internal suspend fun saveReadBack(vps: Int, into: Int?, record: ServerRecord, fresh: Boolean): RecordWritten? {
        var written: RecordWritten? = null
        dataStore.edit { prefs -> written = recordFromReadBack(prefs, vps, into, record, fresh, secureStore::encrypt, secureStore::decrypt) }
        return written
    }

    /**
     * «Удалить и профили» at a server's removal: [profiles] go, but never one a tunnel runs on ([running]) — it is
     * left, and said. Returns the names of those deleted.
     */
    internal suspend fun deleteProfilesOfServer(profiles: List<Int>, running: Int?): List<String> {
        val names = ArrayList<String>()
        dataStore.edit { prefs ->
            val gone = profiles.filter { it != running && it in profileIndices && profileInUse(prefs, it) }.toSet()
            for (profile in gone) names += profileDisplayName(prefs, profile)
            for (profile in gone) deleteProfileKeys(prefs, profile, gone)
        }
        return names
    }
    /** «Вручную» of «Добавить профиль» (manualProfileKeys): the profile opened for editing; null when all 32 are in use. */
    internal suspend fun addManualProfile(): Int? {
        var added: Int? = null
        dataStore.edit { prefs -> added = manualProfileKeys(prefs) }
        return added
    }

    /** Wipes all profile slots associated with the given subscription URL; what went comes back, for «Вернуть». */
    internal suspend fun clearSubscription(url: String): Removed {
        if (url.isBlank()) return Removed.NOTHING
        var removed = Removed.NOTHING
        // in one edit: the connection's place, when it was one of these nodes, goes to a row that stays (connectionAfter)
        dataStore.edit { prefs ->
            removed = removing(prefs, subscriptionSlots(prefs, url)) { clearSubscriptionKeys(it, url) }
        }
        return removed
    }

    internal suspend fun recordSubscriptionImport(
        url: String,
        title: String,
        allowHttp: Boolean,
    ) {
        val key = url.trim()
        if (key.isEmpty()) return
        dataStore.edit { prefs ->
            val meta = decodeSubscriptionMeta(prefs[SUBSCRIPTION_META]).toMutableMap()
            val existing = meta[key]
            meta[key] = SubscriptionMeta(
                url = key,
                title = existing?.title?.takeIf { it.isNotBlank() } ?: title.trim(),
                autoUpdateMinutes = existing?.autoUpdateMinutes ?: 0,
                lastUpdatedAt = existing?.lastUpdatedAt ?: 0L,
                lastAttemptAt = existing?.lastAttemptAt ?: 0L,
                allowHttp = allowHttp || existing?.allowHttp == true,
                certSha256 = existing?.certSha256.orEmpty(),
                certNotAfter = existing?.certNotAfter ?: 0L,
                certKind = existing?.certKind.orEmpty(),
                certNames = existing?.certNames.orEmpty(),
            )
            prefs[SUBSCRIPTION_META] = encodeSubscriptionMeta(meta)
        }
    }

    /** The leaf a marked subscription's server was last trusted with, whichever way (M-171; review F2, F3). */
    internal suspend fun recordSubscriptionCertificate(url: String, cert: SubscriptionCertRecord) {
        if (cert.sha256.isBlank()) return
        dataStore.edit { writeSubscriptionCertificate(it, url, cert) }
    }

    internal suspend fun markSubscriptionAttempt(
        url: String,
        at: Long = System.currentTimeMillis(),
    ) {
        updateSubscriptionMeta(url) { meta ->
            meta.copy(lastAttemptAt = at)
        }
    }

    internal suspend fun markSubscriptionUpdated(
        url: String,
        title: String? = null,
        at: Long = System.currentTimeMillis(),
    ) {
        updateSubscriptionMeta(url) { meta ->
            val resolvedTitle = meta.title.takeIf { it.isNotBlank() }
                ?: title?.trim().orEmpty()
            meta.copy(
                title = resolvedTitle,
                lastUpdatedAt = at,
                lastAttemptAt = at,
            )
        }
    }

    internal suspend fun saveSubscriptionAutoUpdate(url: String, minutes: Int) {
        updateSubscriptionMeta(url) { meta ->
            meta.copy(autoUpdateMinutes = minutes.coerceAtLeast(0))
        }
    }

    internal suspend fun renameSubscription(url: String, oldTitle: String, newTitle: String) {
        val key = url.trim()
        val title = newTitle.trim()
        if (key.isEmpty()) return
        dataStore.edit { prefs ->
            val meta = decodeSubscriptionMeta(prefs[SUBSCRIPTION_META]).toMutableMap()
            val existing = meta[key] ?: SubscriptionMeta(url = key, title = oldTitle)
            meta[key] = existing.copy(url = key, title = title)
            prefs[SUBSCRIPTION_META] = encodeSubscriptionMeta(meta)

            for (profile in CsqttConstants.Profiles.MIN_INDEX..CsqttConstants.Profiles.MAX_INDEX) {
                if (prefs[getProfileKey(SUBSCRIPTION_URL, profile)].orEmpty() != key) continue
                if (title.isEmpty()) {
                    prefs.remove(getProfileKey(SUBSCRIPTION_TITLE, profile))
                } else {
                    prefs[getProfileKey(SUBSCRIPTION_TITLE, profile)] = title
                }
                val profileName = prefs[getProfileKey(PROFILE_NAME, profile)]
                if (profileName == oldTitle) {
                    if (title.isEmpty()) {
                        prefs.remove(getProfileKey(PROFILE_NAME, profile))
                    } else {
                        prefs[getProfileKey(PROFILE_NAME, profile)] = title
                    }
                }
            }
        }
    }

    internal suspend fun changeSubscriptionUrl(oldUrl: String, newUrl: String) {
        val from = oldUrl.trim()
        val to = newUrl.trim()
        if (from.isEmpty() || to.isEmpty() || from == to) return
        dataStore.edit { prefs ->
            val meta = decodeSubscriptionMeta(prefs[SUBSCRIPTION_META]).toMutableMap()
            val moved = meta.remove(from) ?: SubscriptionMeta(url = to)
            meta[to] = moved.copy(url = to)
            prefs[SUBSCRIPTION_META] = encodeSubscriptionMeta(meta)

            for (profile in CsqttConstants.Profiles.MIN_INDEX..CsqttConstants.Profiles.MAX_INDEX) {
                if (prefs[getProfileKey(SUBSCRIPTION_URL, profile)].orEmpty() == from) {
                    prefs[getProfileKey(SUBSCRIPTION_URL, profile)] = to
                }
            }
        }
    }

    internal suspend fun deleteSubscriptionMeta(url: String) {
        val key = url.trim()
        if (key.isEmpty()) return
        dataStore.edit { prefs ->
            val meta = decodeSubscriptionMeta(prefs[SUBSCRIPTION_META]).toMutableMap()
            if (meta.remove(key) != null) {
                prefs[SUBSCRIPTION_META] = encodeSubscriptionMeta(meta)
            }
        }
    }

    private suspend fun updateSubscriptionMeta(
        url: String,
        transform: (SubscriptionMeta) -> SubscriptionMeta,
    ) {
        val key = url.trim()
        if (key.isEmpty()) return
        dataStore.edit { prefs ->
            val meta = decodeSubscriptionMeta(prefs[SUBSCRIPTION_META]).toMutableMap()
            meta[key] = transform(meta[key] ?: SubscriptionMeta(url = key))
            prefs[SUBSCRIPTION_META] = encodeSubscriptionMeta(meta)
        }
    }

    val receivedHashes: Flow<List<String>> = dataStore.data.map { prefs ->
        prefs[getProfileKey(RECEIVED_HASHES, selectedProfile(prefs))].orEmpty().split(",").filter(String::isNotBlank)
    }

    /** B5h2 (U3): the last refresh's outcome of [url]; true for a new failure. */
    internal suspend fun trustRefusedCertificate(url: String, sha256: String): Boolean {
        var trusted = false
        dataStore.edit { trusted = trustRefusedCertificateKeys(it, url, sha256) }
        return trusted
    }

    internal suspend fun recordSubscriptionOutcome(
        url: String,
        error: String,
        skipped: String,
        refused: SubscriptionCertRecord? = null,
    ): Boolean {
        var newFailure = false
        dataStore.edit { prefs -> newFailure = writeSubscriptionOutcome(prefs, url, error, skipped, refused) }
        return newFailure
    }

    /** B5h2 (U3): the open profile's subscription, when its last refresh failed or skipped nodes. */
    internal val subscriptionNotice: Flow<SubscriptionMeta?> =
        dataStore.data.map { prefs -> subscriptionNoticeOf(prefs, selectedProfile(prefs)) }.distinctUntilChanged()

    /** When the server last sent the selected profile its hashes (wall clock, ms); 0 when it never did. */
    val receivedHashesAt: Flow<Long> = dataStore.data.map { prefs ->
        prefs[getProfileKey(RECEIVED_HASHES_AT, selectedProfile(prefs))] ?: 0L
    }

    /** The Dion accounts of this phone (card p3-dion-account, §20.13 O1), in the list's one order; their tokens stay encrypted. */
    internal val dionAccounts: Flow<List<DionAccounts.Entry>> =
        dataStore.data.map { prefs -> DionAccounts.entries(prefs[DION_ACCOUNTS].orEmpty()) }.distinctUntilChanged()

    /** The phone's selected Dion account: its key; "" when none is selected or the list no longer holds it. */
    internal val dionSelected: Flow<String> = dataStore.data.map { prefs -> selectedDionAccount(prefs).orEmpty() }.distinctUntilChanged()

    internal suspend fun dionSelectedAccount(): String? = selectedDionAccount(dataStore.data.first())

    internal suspend fun dionEntry(key: String): DionAccounts.Entry? =
        DionAccounts.entries(dataStore.data.first()[DION_ACCOUNTS].orEmpty()).firstOrNull { it.key == key }

    /**
     * The selected Dion account can serve «Свой звонок» ([DionAccounts.Entry.usable]): a room, or a sign-in to make one. A
     * sign-in that lapses with time is read at the next write (the start reads it again: [dionUsableNow]).
     */
    internal val dionUsable: Flow<Boolean> = dataStore.data.map { prefs ->
        val key = selectedDionAccount(prefs)
        key != null && DionAccounts.entries(prefs[DION_ACCOUNTS].orEmpty()).firstOrNull { it.key == key }?.usable(System.currentTimeMillis() / 1000) == true
    }.distinctUntilChanged()

    internal suspend fun dionTokens(key: String): DionTokens? = withContext(Dispatchers.IO) {
        val sealed = DionAccounts.sealed(dataStore.data.first()[DION_ACCOUNTS].orEmpty(), key) ?: return@withContext null
        val access = runCatching { secureStore.decrypt(sealed.access) }.getOrNull().orEmpty()
        val refresh = runCatching { secureStore.decrypt(sealed.refresh) }.getOrNull().orEmpty()
        if (access.isEmpty() || refresh.isEmpty()) null else DionTokens(access, refresh, sealed.refresh)
    }

    /** A sign-in (A1): the account [key] with its session, the phone's selected Dion account from now. */
    internal suspend fun saveDionAccount(key: String, access: String, refresh: String, refreshEnds: Long, email: String) {
        val a = secureStore.encrypt(access)
        val r = secureStore.encrypt(refresh)
        dataStore.edit { prefs ->
            prefs[DION_ACCOUNTS] = DionAccounts.put(prefs[DION_ACCOUNTS].orEmpty(), key, a, r, refreshEnds, email)
            prefs[DION_ACCOUNT_SELECTED] = key
        }
    }

    /** A refresh's rotated pair (A4), written only while [sealedRefresh] is still stored. False when it was not written. */
    internal suspend fun dionRotated(key: String, sealedRefresh: String, access: String, refresh: String, refreshEnds: Long): Boolean {
        val a = secureStore.encrypt(access)
        val r = secureStore.encrypt(refresh)
        var written = false
        dataStore.edit { prefs ->
            DionAccounts.rotated(prefs[DION_ACCOUNTS].orEmpty(), key, sealedRefresh, a, r, refreshEnds)?.let {
                prefs[DION_ACCOUNTS] = it
                written = true
            }
        }
        return written
    }

    /** Dion refused the session of [key]: its tokens go, its room stays (A2). */
    internal suspend fun dionStrike(key: String, sealedRefresh: String) {
        dataStore.edit { prefs -> settle(prefs, DionAccounts.struck(prefs[DION_ACCOUNTS].orEmpty(), key, sealedRefresh)) }
    }

    internal suspend fun dionRoomMade(key: String, slug: String) {
        dataStore.edit { prefs -> prefs[DION_ACCOUNTS] = DionAccounts.roomMade(prefs[DION_ACCOUNTS].orEmpty(), key, slug) }
    }

    /** The room [slug] died: struck from the account that held it, whose key is returned (null: none did). */
    internal suspend fun dionRoomGone(slug: String): String? {
        var key: String? = null
        dataStore.edit { prefs ->
            val list = prefs[DION_ACCOUNTS].orEmpty()
            key = DionAccounts.holding(list, slug)
            settle(prefs, DionAccounts.roomGone(list, slug))
        }
        return key
    }

    /** «Аккаунты Dion»: [key] becomes the selected one. False when the list does not hold it. */
    internal suspend fun selectDionAccount(key: String): Boolean {
        var done = false
        dataStore.edit { prefs ->
            if (key in DionAccounts.ids(prefs[DION_ACCOUNTS].orEmpty())) {
                prefs[DION_ACCOUNT_SELECTED] = key
                done = true
            }
        }
        return done
    }

    /** «Удалить» in «Аккаунты Dion» (O3): the entry goes; the selected one going leaves none selected. Its room stays on Dion. */
    internal suspend fun removeDionAccount(key: String) {
        dataStore.edit { prefs ->
            prefs[DION_ACCOUNTS] = DionAccounts.remove(prefs[DION_ACCOUNTS].orEmpty(), key)
            if (prefs[DION_ACCOUNT_SELECTED] == key) prefs.remove(DION_ACCOUNT_SELECTED)
        }
    }

    /** A device test's stash of the phone's Dion accounts as stored (sealed, never read), put back by [dionAccountsRestore]. */
    internal suspend fun dionAccountsStash(): Pair<String?, String?> {
        val prefs = dataStore.data.first()
        return prefs[DION_ACCOUNTS] to prefs[DION_ACCOUNT_SELECTED]
    }

    internal suspend fun dionAccountsRestore(stash: Pair<String?, String?>) {
        dataStore.edit { prefs ->
            stash.first?.let { prefs[DION_ACCOUNTS] = it } ?: prefs.remove(DION_ACCOUNTS)
            stash.second?.let { prefs[DION_ACCOUNT_SELECTED] = it } ?: prefs.remove(DION_ACCOUNT_SELECTED)
        }
    }

    /**
     * [list] written; an account it holds with neither a room nor a session is no longer selected (O3, VK's refused rule):
     * it stays in the list, red, for the user to sign in again or delete.
     */
    private fun settle(prefs: MutablePreferences, list: String) {
        prefs[DION_ACCOUNTS] = list
        val selected = prefs[DION_ACCOUNT_SELECTED] ?: return
        val entry = DionAccounts.entries(list).firstOrNull { it.key == selected }
        if (entry == null || !entry.usable(System.currentTimeMillis() / 1000)) prefs.remove(DION_ACCOUNT_SELECTED)
    }

    /** The VK accounts of this phone (M-79), in the list's one order, each with when VK refused it; their tokens stay encrypted in the store. */
    internal val vkAccounts: Flow<List<VkAccounts.Entry>> =
        dataStore.data.map { prefs -> VkAccounts.entries(prefs[VK_ACCOUNTS].orEmpty()) }.distinctUntilChanged()

    /**
     * The account [key] as [vkAccounts] holds it; "" when the list no longer does. For a screen that says which account a
     * running tunnel is on (card p3-apply-bar): the run names its account by key (card p3-vk-account-entry).
     */
    internal suspend fun vkAccountIdOf(key: String): String = withContext(Dispatchers.IO) {
        key.takeIf { it in VkAccounts.ids(dataStore.data.first()[VK_ACCOUNTS].orEmpty()) }.orEmpty()
    }

    /**
     * Every write of the store, whatever it wrote. For a reader that takes several values in one reading and takes
     * them again when the store changed (the run's record against what is stored now: runReadNow).
     */
    internal val writes: Flow<Unit> = dataStore.data.map { }

    /** The account [key] of the list becomes the phone's selected one ([selectVkAccountKeys]); false when it could not. */
    internal suspend fun selectVkAccount(key: String): Boolean {
        var selected = false
        dataStore.edit { prefs -> selected = selectVkAccountKeys(prefs, key, secureStore::decrypt) }
        return selected
    }

    /**
     * «Удалить» on an account of the list («Аккаунты VK»): it leaves the phone ([removeVkAccountKeys]). What went comes
     * back, for «Вернуть» — the selection with it, when it was the selected one.
     */
    internal suspend fun removeVkAccount(key: String): Removed {
        var removed = Removed.NOTHING
        dataStore.edit { prefs -> removed = removing(prefs, emptySet()) { removeVkAccountKeys(it, key, secureStore::decrypt) } }
        return removed
    }

    /**
     * A write of the «Туннель» form (P3 B3): one field's keys and no others. A field is stored when it is left, and it
     * is left too when its profile is deleted or becomes another kind under it — from «Профили» over the tab, with the
     * field still in focus — so its write can land after that. It is dropped then ([formWriteStands]): it would bring
     * the deleted profile back with one field in it, or put a server's address into a link's profile. [epoch] is the
     * one the form was drawn under (see PROFILE_EPOCH).
     */
    private suspend fun editForm(linkForm: Boolean, epoch: Int, write: MutablePreferences.(profile: Int) -> Unit) {
        dataStore.edit { prefs ->
            val profile = selectedProfile(prefs)
            if (formWriteStands(prefs, profile, linkForm, epoch)) prefs.write(profile)
        }
    }

    /** The form's address — and its port, when the two were typed as one («203.0.113.5:46000»). */
    suspend fun saveFormAddress(peer: String, port: Int?, epoch: Int) = editForm(linkForm = false, epoch) { profile ->
        if (this[getProfileKey(PEER, profile)] != peer || (port != null && port != (this[getProfileKey(SERVER_PEER_PORT, profile)] ?: CsqttConstants.Network.DEFAULT_SERVER_PEER_PORT))) dropOwnersKeys(this, profile)
        this[getProfileKey(PEER, profile)] = peer
        if (port != null && port in 1..65535) this[getProfileKey(SERVER_PEER_PORT, profile)] = port
    }

    suspend fun saveFormPort(port: Int, epoch: Int) = editForm(linkForm = false, epoch) { profile ->
        if (port !in 1..65535) return@editForm
        if (port != (this[getProfileKey(SERVER_PEER_PORT, profile)] ?: CsqttConstants.Network.DEFAULT_SERVER_PEER_PORT)) dropOwnersKeys(this, profile)
        this[getProfileKey(SERVER_PEER_PORT, profile)] = port
    }

    /** The form's password: one the server can take, or nothing is written (M-99); a field never erases a stored one. */
    suspend fun saveFormPassword(password: String, epoch: Int) = editForm(linkForm = false, epoch) { profile ->
        if (!isValidTunnelPassword(password)) return@editForm
        if (this[getProfileKey(CONNECTION_PASSWORD_LOCAL, profile)] != password) dropOwnersKeys(this, profile)
        putConnectionPassword(this, profile, password)
    }

    /**
     * The form's link, whole or emptied (M-72): through the one import path (M-70), so a new link starts with all its
     * hashes and leaves any subscription.
     */
    internal suspend fun saveFormLink(link: String, epoch: Int) = editForm(linkForm = true, epoch) { profile ->
        if (link.isEmpty()) writeLinkKeys(this, profile, "") else importLinkKeys(this, link, target = profile)
    }

    /**
     * S9 (card p3-b8-notices): the server's whole [set] for [profile] replaces what it held (NoticeStore.merge); the messages
     * new to the phone, for the notification. Expired ones leave the list here.
     */
    internal suspend fun saveServerNotices(profile: Int, set: List<ServerMessage>, nowMs: Long): List<ServerMessage> {
        var fresh = emptyList<ServerMessage>()
        dataStore.edit { prefs ->
            val key = getProfileKey(SERVER_NOTICES, profile)
            val held = NoticeStore.decode(prefs[key])
            val others = (CsqttConstants.Profiles.MIN_INDEX..CsqttConstants.Profiles.MAX_INDEX)
                .filter { it != profile }
                .flatMap { NoticeStore.decode(prefs[getProfileKey(SERVER_NOTICES, it)]) }
            val (merged, new) = NoticeStore.mergeAcross(held, set, others, nowMs)
            fresh = new
            // written only when it changed: a set that repeats what the profile holds wakes no reader of the store (F6)
            if (merged != held) {
                if (merged.isEmpty()) prefs.remove(key) else prefs[key] = NoticeStore.encode(merged)
            }
        }
        return fresh
    }

    /** S9: every profile's live messages, newest first (by when they came) — Home's card and icon, the list, the notification. */
    internal val serverMessages: Flow<List<ProfileMessage>> = dataStore.data.map { prefs -> profileMessages(prefs, System.currentTimeMillis()) }

    /** S9: [only] read (null: all of them), in every profile that holds it — Home's «Прочитано», the list opened. */
    internal suspend fun markServerMessagesRead(only: ServerMessage? = null) {
        dataStore.edit { prefs ->
            for (profile in CsqttConstants.Profiles.MIN_INDEX..CsqttConstants.Profiles.MAX_INDEX) {
                val key = getProfileKey(SERVER_NOTICES, profile)
                val held = NoticeStore.decode(prefs[key] ?: continue)
                val marked = NoticeStore.markRead(held, only)
                if (marked != held) prefs[key] = NoticeStore.encode(marked)
            }
        }
    }

    /** S8: true when [profile]'s stored set changed (written only for a link profile). */
    internal suspend fun saveReceivedHashes(profile: Int, hashes: List<String>, sourceLink: String, prov: String? = null): Boolean {
        var changed = false
        dataStore.edit { prefs -> changed = receivedHashesKeys(prefs, profile, hashes, sourceLink, prov = prov) }
        return changed
    }

    val linkHashesRemoved: Flow<Set<String>> = dataStore.data.map { prefs ->
        val profile = selectedProfile(prefs)
        (prefs[getProfileKey(LINK_HASHES_REMOVED, profile)] ?: "").split(",").filter(String::isNotBlank).toSet()
    }

    suspend fun saveLinkHashesRemoved(removed: Set<String>) {
        dataStore.edit { prefs ->
            val profile = selectedProfile(prefs)
            if (removed.isEmpty()) {
                prefs.remove(getProfileKey(LINK_HASHES_REMOVED, profile))
            } else {
                prefs[getProfileKey(LINK_HASHES_REMOVED, profile)] = removed.joinToString(",")
            }
        }
    }

    val autoJsRiskAcknowledged: Flow<Boolean> = dataStore.data.map { prefs ->
        prefs[AUTO_JS_RISK_ACKNOWLEDGED] ?: false
    }
    val autoPauseOnWifi: Flow<Boolean> = dataStore.data.map { prefs ->
        prefs[AUTO_PAUSE_ON_WIFI] ?: false
    }
    /** «Подключаться после перезагрузки» (item 48): off until the user turns it on. */
    val connectAfterRestart: Flow<Boolean> = dataStore.data.map { it[CONNECT_AFTER_RESTART] ?: false }.distinctUntilChanged()

    suspend fun saveConnectAfterRestart(on: Boolean) {
        dataStore.edit { it[CONNECT_AFTER_RESTART] = on }
    }

    /** «Только прокси» (card p3-proxy-run): off until the user turns it on. */
    val proxyMode: Flow<Boolean> = dataStore.data.map { it[PROXY_MODE] ?: false }.distinctUntilChanged()

    internal suspend fun proxyAccess(): ProxyAccess? = readProxy(dataStore.data.first(), secureStore::decrypt)

    /** [proxyAccess] as it changes, for «Настройки»; read again only when one of its three keys did. */
    internal val proxyNow: Flow<ProxyAccess?> = dataStore.data.distinctUntilChanged { was, now ->
        was[PROXY_MODE] == now[PROXY_MODE] && was[PROXY_PORT] == now[PROXY_PORT] && was[PROXY_PASSWORD] == now[PROXY_PASSWORD]
    }.map { readProxy(it, secureStore::decrypt) }

    internal suspend fun saveNewProxyPassword() {
        dataStore.edit { renewProxyPassword(it, secureStore::encrypt) }
    }

    internal suspend fun saveProxyMode(on: Boolean) {
        dataStore.edit { writeProxyMode(it, on, secureStore::encrypt, secureStore::decrypt) }
    }

    internal suspend fun saveProxyPort(port: Int) {
        dataStore.edit { it[PROXY_PORT] = port }
    }

    /** «Раздать VPN» (card p3-share-helper): offered, and ended after 5 minutes with nobody connected. */
    val shareEnabled: Flow<Boolean> = dataStore.data.map { it[SHARE_ENABLED] ?: true }.distinctUntilChanged()
    val shareStopWhenIdle: Flow<Boolean> = dataStore.data.map { it[SHARE_STOP_WHEN_IDLE] ?: true }.distinctUntilChanged()
    internal val shareKeyKept: Flow<Boolean> = dataStore.data.map { it[SHARE_KEY] != null }.distinctUntilChanged()

    suspend fun saveShareEnabled(enabled: Boolean) {
        dataStore.edit {
            it[SHARE_ENABLED] = enabled
            it.remove(SHARE_LOAN_REFUSED)
        }
    }

    /** The phone did not install the package the debugging's rights are lent by. Forgotten as «Раздать VPN» is switched off or on. */
    internal suspend fun shareLoanRefused(): Boolean = dataStore.data.first()[SHARE_LOAN_REFUSED] == true

    internal suspend fun refuseShareLoan() {
        dataStore.edit { it[SHARE_LOAN_REFUSED] = true }
    }

    suspend fun saveShareStopWhenIdle(stops: Boolean) {
        dataStore.edit { it[SHARE_STOP_WHEN_IDLE] = stops }
    }

    /** The pairing's key, or null: never paired, forgotten by the phone, or not readable any more. */
    internal suspend fun shareKey(): String? = secureStore.decrypt(dataStore.data.first()[SHARE_KEY])

    internal suspend fun saveShareKey(key: String?) {
        dataStore.edit { prefs ->
            if (key != null) prefs[SHARE_KEY] = secureStore.encrypt(key) else {
                prefs.remove(SHARE_KEY)
                prefs.remove(SHARE_WIFIS)
            }
        }
    }

    /** The Wi-Fi networks where the helper has been started ([wifiMark]). */
    internal suspend fun isShareWifi(mark: String): Boolean = mark in dataStore.data.first()[SHARE_WIFIS].orEmpty()

    internal suspend fun keepShareWifi(mark: String) {
        if (!isShareWifi(mark)) dataStore.edit { it[SHARE_WIFIS] = it[SHARE_WIFIS].orEmpty() + mark }
    }

    internal suspend fun forgetShareWifi(mark: String) {
        if (isShareWifi(mark)) dataStore.edit { it[SHARE_WIFIS] = it[SHARE_WIFIS].orEmpty() - mark }
    }

    /** Typed once for the QR code; encrypted, and in no copy of the settings. */
    internal val shareNet: Flow<TypedNet> = dataStore.data.map { it[SHARE_NET] }.distinctUntilChanged().map { kept ->
        TypedNet(secureStore.decrypt(kept)?.split('\n', limit = 2)?.takeIf { it.size == 2 }?.let { ShareNet(it[0], it[1]) })
    }

    internal suspend fun saveShareNet(net: ShareNet?) {
        dataStore.edit { prefs -> if (net == null) prefs.remove(SHARE_NET) else prefs[SHARE_NET] = secureStore.encrypt(net.name + "\n" + net.password) }
    }

    /** A hotspot csqtt started may be on; nothing after a restart of the phone, which ends every hotspot. */
    internal suspend fun shareHotspotOn(): Boolean = dataStore.data.first()[SHARE_HOTSPOT_BOOT]?.let { it == bootCount() } == true

    internal suspend fun saveShareHotspotOn(on: Boolean) {
        val boot = if (on) bootCount() else null
        dataStore.edit { prefs -> if (boot == null) prefs.remove(SHARE_HOTSPOT_BOOT) else prefs[SHARE_HOTSPOT_BOOT] = boot }
    }

    /** The switch, the two lists and what any other network gets (P3 B6a-2). */
    internal val wifiRules: Flow<WifiRules> = dataStore.data.map { readWifiRules(it) }.distinctUntilChanged()

    val themeMode: Flow<String> = dataStore.data.map { it[THEME_MODE] ?: "system" }
    val isDynamicColor: Flow<Boolean> = dataStore.data.map { it[IS_DYNAMIC_COLOR] ?: false }
    val themePalette: Flow<String> = dataStore.data.map { it[THEME_PALETTE] ?: "indigo" }

    val selectedFingerprint: Flow<String> = dataStore.data.map { prefs ->
        val profile = selectedProfile(prefs)
        CsqttConstants.Tunnel.fingerprintOf(prefs[getProfileKey(SELECTED_FINGERPRINT, profile)])
    }
    val activeClientIds: Flow<String> = dataStore.data.map { prefs ->
        val profile = selectedProfile(prefs)
        prefs[getProfileKey(ACTIVE_CLIENT_IDS, profile)] ?: CsqttConstants.Tunnel.DEFAULT_CLIENT_IDS
    }
    val clientIdCheckResults: Flow<String> = dataStore.data.map { prefs ->
        prefs[CLIENT_ID_CHECK_RESULTS] ?: "{}"
    }
    val vkHashCheckResults: Flow<String> = dataStore.data.map { prefs ->
        val profile = selectedProfile(prefs)
        prefs[getProfileKey(VK_HASH_CHECK_RESULTS, profile)] ?: "{}"
    }
    val connectionGeneration: Flow<Long> = dataStore.data.map { prefs ->
        prefs[CONNECTION_GENERATION] ?: 0L
    }

    val tunnelWasRunning: Flow<Boolean> = dataStore.data.map { it[TUNNEL_WAS_RUNNING] ?: false }
    val updateLastCheckAt: Flow<Long> = dataStore.data.map { it[UPDATE_LAST_CHECK_AT] ?: 0L }
    val updateLatestVersion: Flow<String> = dataStore.data.map { it[UPDATE_LATEST_VERSION] ?: "" }
    val updateLastError: Flow<String> = dataStore.data.map { it[UPDATE_LAST_ERROR] ?: "" }
    val updateCheckIntervalHours: Flow<Int> = dataStore.data.map {
        it[UPDATE_CHECK_INTERVAL_HOURS] ?: CsqttConstants.Update.DEFAULT_CHECK_INTERVAL_HOURS
    }
    val updatePostponeUntil: Flow<Long> = dataStore.data.map { it[UPDATE_POSTPONE_UNTIL] ?: 0L }
    val updatePostponeVersion: Flow<String> = dataStore.data.map { it[UPDATE_POSTPONE_VERSION] ?: "" }
    /** The offered release's JSON ([AppReleaseInfo.toJson]), empty when none waits for an answer. */
    val updateOffer: Flow<String> = dataStore.data.map { it[UPDATE_OFFER] ?: "" }

    // Last in the class, after every property: Kotlin assigns them top to bottom, and the collectors below start on
    // other threads at once. Above the flows they read, a collector could run before its flow was assigned and call
    // collect on null, which crashed the app at launch on slower phones (Redmi).
    /** K4: the user has a server (userHasServer), so «Сервер» is in the tab bar. */
    val hasServer: Flow<Boolean> = dataStore.data.map { prefs -> userHasServer(prefs) }.distinctUntilChanged()
        .onEach { cachedHasServer = it }

    /** «Потоки на хеш» of the selected profile (plan VK-ACCOUNT-ENTRY §3.6): 1–10, 3 until it is set. */
    val streamsPerHash: Flow<Int> = dataStore.data.map { prefs -> streamsPerHashOf(prefs, selectedProfile(prefs)) }

    init {
        // the cached values are the screens' (the active profile): only an Active store starts them
        if (scope == ProfileScope.Active && uiCacheStarted.compareAndSet(false, true)) {
            // the numbered steps ran already (StoreMigrations); these need the keystore or the package list
            CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
                migrateConnectionPasswordsToLocalStorage()
                migrateSecretsToKeystore()
                migrateLegacyWhitelistMode()
                migrateSubscriptionMeta()
                migrateDeployServerNames()
            }
            CoroutineScope(SupervisorJob() + Dispatchers.Default).launch {
                launch { obfsMode.collect { cachedObfsMode = it } }
                launch { csqttLinkMode.collect { cachedCsqttLinkMode = it } }
                launch { customTurnIps.collect { cachedCustomTurnIps = it } }
                launch { excludedApps.collect { cachedExcludedApps = it } }
                launch { whitelistApps.collect { cachedWhitelistApps = it } }
                launch { isWhitelist.collect { cachedIsWhitelist = it } }
                launch { domainRoutingEnabled.collect { cachedDomainRoutingEnabled = it } }
                launch { domainIsWhitelist.collect { cachedDomainIsWhitelist = it } }
                launch { templateDomainsEnabled.collect { cachedTemplateDomainsEnabled = it } }
                launch { directDomains.collect { cachedDirectDomains = it } }
                launch { directDomainsBlack.collect { cachedDirectDomainsBlack = it } }
                launch { directDomainsWhite.collect { cachedDirectDomainsWhite = it } }
                launch { ipRoutingEnabled.collect { cachedIpRoutingEnabled = it } }
                launch { ipIsWhitelist.collect { cachedIpIsWhitelist = it } }
                launch { directIpsBlack.collect { cachedDirectIpsBlack = it } }
                launch { directIpsWhite.collect { cachedDirectIpsWhite = it } }
            }
        }
    }

    suspend fun saveTunnelWasRunning(running: Boolean) {
        val boot = if (running) bootCount() else null
        val update = if (running) appUpdateTime() else null
        dataStore.edit { prefs ->
            prefs[TUNNEL_WAS_RUNNING] = running
            if (boot != null) prefs[TUNNEL_WAS_RUNNING_BOOT] = boot else prefs.remove(TUNNEL_WAS_RUNNING_BOOT)
            if (update != null) prefs[TUNNEL_WAS_RUNNING_UPDATE] = update else prefs.remove(TUNNEL_WAS_RUNNING_UPDATE)
            if (running) prefs[TUNNEL_WAS_RUNNING_AT] = System.currentTimeMillis() else prefs.remove(TUNNEL_WAS_RUNNING_AT)
        }
    }

    /** B5f: the run's flag, and the boot count, install time and clock it was set with (null: none recorded). */
    internal data class WasRunning(val running: Boolean, val boot: Int?, val update: Long?, val at: Long?)

    internal suspend fun tunnelWasRunningState(): WasRunning = dataStore.data.first().let {
        WasRunning(it[TUNNEL_WAS_RUNNING] ?: false, it[TUNNEL_WAS_RUNNING_BOOT], it[TUNNEL_WAS_RUNNING_UPDATE], it[TUNNEL_WAS_RUNNING_AT])
    }

    /** The app's install time (it changes with every update), or null. */
    @Suppress("DEPRECATION")
    internal fun appUpdateTime(): Long? = runCatching {
        appContext.packageManager.getPackageInfo(appContext.packageName, 0).lastUpdateTime
    }.getOrNull()

    /** The phone's boot count, or null where Android does not give it. */
    internal fun bootCount(): Int? = runCatching {
        android.provider.Settings.Global.getInt(appContext.contentResolver, android.provider.Settings.Global.BOOT_COUNT)
    }.getOrNull()

    suspend fun saveThemeMode(mode: String) {
        dataStore.edit { prefs ->
            prefs[THEME_MODE] = mode
        }
    }

    suspend fun saveDynamicColor(enabled: Boolean) {
        dataStore.edit { prefs ->
            prefs[IS_DYNAMIC_COLOR] = enabled
        }
    }

    suspend fun saveThemePalette(palette: String) {
        dataStore.edit { prefs ->
            prefs[THEME_PALETTE] = palette
        }
    }

    suspend fun saveFingerprint(fingerprint: String) {
        dataStore.edit { prefs ->
            val profile = selectedProfile(prefs)
            prefs[getProfileKey(SELECTED_FINGERPRINT, profile)] = fingerprint
        }
    }

    suspend fun saveActiveClientIds(clientIds: String) {
        dataStore.edit { prefs ->
            val profile = selectedProfile(prefs)
            prefs[getProfileKey(ACTIVE_CLIENT_IDS, profile)] = clientIds
        }
    }

    suspend fun saveClientIdCheckResults(resultsJson: String) {
        dataStore.edit { prefs ->
            prefs[CLIENT_ID_CHECK_RESULTS] = resultsJson
        }
    }

    /** B5h2 (U2): a finished check's results, merged into what this store's profile holds when it ends. */
    internal suspend fun mergeVkHashCheckResults(checked: Map<String, VkHashValidationStatus>) {
        if (checked.isEmpty()) return
        dataStore.edit { prefs ->
            val key = getProfileKey(VK_HASH_CHECK_RESULTS, selectedProfile(prefs))
            prefs[key] = VkHashValidationCodec.encode(VkHashValidationCodec.decode(prefs[key] ?: "{}") + checked)
        }
    }

    /**
     * «Хеши звонков VK»: the fields [hashes] stood in were edited, so what the last check said of them is forgotten —
     * a hash once found dead and entered again (its call was started again) is tried, not left out until a new check.
     */
    internal suspend fun forgetVkHashCheckResults(hashes: Set<String>) {
        if (hashes.isEmpty()) return
        dataStore.edit { prefs -> forgetVkHashCheckResultsKeys(prefs, selectedProfile(prefs), hashes) }
    }

    suspend fun invalidateVkHash(hash: String) {
        val normalized = hash.trim()
        if (normalized.isEmpty()) return
        dataStore.edit { prefs ->
            val profile = selectedProfile(prefs)
            val key = getProfileKey(VK_HASH_CHECK_RESULTS, profile)
            val results = VkHashValidationCodec.decode(prefs[key] ?: "{}") +
                (normalized to VkHashValidationStatus.Invalid)
            prefs[key] = VkHashValidationCodec.encode(results)
        }
    }

    /** B6: this install's device key for the core (CSQTT_DEVICE_KEY), made at its first use. */
    suspend fun deviceKey(): String {
        var key = ""
        dataStore.edit { prefs -> key = installDeviceKey(prefs) }
        return key
    }

    suspend fun reserveConnectionGeneration(
        proposed: Long = 0L,
        nowSeconds: Long = System.currentTimeMillis() / 1000L,
    ): Long {
        var reserved = 0L
        dataStore.edit { prefs ->
            reserved = reserveTunnelGenerationId(
                nowSeconds.coerceAtLeast(0L),
                proposed.coerceAtLeast(0L),
                prefs[CONNECTION_GENERATION] ?: 0L,
            )
            prefs[CONNECTION_GENERATION] = reserved
        }
        return reserved
    }

    suspend fun recordConnectionGeneration(generation: Long): Long {
        var persisted = 0L
        dataStore.edit { prefs ->
            persisted = maxOf(prefs[CONNECTION_GENERATION] ?: 0L, generation.coerceAtLeast(0L))
            prefs[CONNECTION_GENERATION] = persisted
        }
        return persisted
    }

    suspend fun saveTunnelDiagnostic(code: String, message: String) {
        val normalizedCode = code.trim().take(80)
        val normalizedMessage = message.trim().replace(Regex("\\s+"), " ").take(400)
        dataStore.edit { prefs ->
            prefs[TUNNEL_LAST_DIAGNOSTIC] = "$normalizedCode|$normalizedMessage"
            prefs[TUNNEL_LAST_DIAGNOSTIC_AT] = System.currentTimeMillis()
        }
    }

    suspend fun clearTunnelDiagnostic() {
        dataStore.edit { prefs ->
            prefs.remove(TUNNEL_LAST_DIAGNOSTIC)
            prefs.remove(TUNNEL_LAST_DIAGNOSTIC_AT)
        }
    }

    /** B5h1: [cause] stays until the next start, so «Подключение» shows it after process death too. */
    suspend fun saveLastStopCause(cause: String, profile: Int) {
        dataStore.edit { noteStopKeys(it, cause, profile) }
    }

    suspend fun clearLastStopCause() {
        dataStore.edit { noteStopKeys(it, null, -1) }
    }

    /** The run is on [profile] from now: a start, the switch onto it, a pick while paused on Wi-Fi. */
    internal suspend fun saveRunProfile(profile: Int) {
        dataStore.edit { it[RUN_PROFILE] = profile }
    }

    internal suspend fun clearRunProfile() {
        dataStore.edit { it.remove(RUN_PROFILE) }
    }

    suspend fun saveUpdateState(lastCheckAt: Long, latestVersion: String, error: String) {
        dataStore.edit { prefs ->
            prefs[UPDATE_LAST_CHECK_AT] = lastCheckAt
            prefs[UPDATE_LATEST_VERSION] = latestVersion
            prefs[UPDATE_LAST_ERROR] = error
        }
    }

    suspend fun saveUpdateCheckIntervalHours(hours: Int) {
        dataStore.edit { prefs ->
            prefs[UPDATE_CHECK_INTERVAL_HOURS] = hours
        }
    }

    suspend fun saveUpdateOffer(json: String) {
        dataStore.edit { prefs -> prefs[UPDATE_OFFER] = json }
    }

    /** «Позже»: the version waits [until], and the kept offer goes in the same write — a kill between them leaves neither alone. */
    suspend fun saveUpdatePostponeDroppingOffer(version: String, until: Long) {
        dataStore.edit { prefs ->
            prefs[UPDATE_POSTPONE_VERSION] = version
            prefs[UPDATE_POSTPONE_UNTIL] = until
            prefs.remove(UPDATE_OFFER)
        }
    }

    suspend fun dropUpdateOffer() {
        dataStore.edit { prefs -> prefs.remove(UPDATE_OFFER) }
    }

    /** A look (lookProfileKeys): the screens show [profile]; the connection stays. */
    suspend fun saveActiveProfile(profile: Int) {
        dataStore.edit { prefs ->
            lookProfileKeys(prefs, profile.coerceIn(CsqttConstants.Profiles.MIN_INDEX, CsqttConstants.Profiles.MAX_INDEX))
        }
    }

    /** A pick (pickProfileKeys): [profile] is the connection, and the screens show it. */
    internal suspend fun pickConnection(profile: Int) {
        dataStore.edit { prefs ->
            pickProfileKeys(prefs, profile.coerceIn(CsqttConstants.Profiles.MIN_INDEX, CsqttConstants.Profiles.MAX_INDEX))
        }
    }

    /** The screens show the connection again (showConnectionKeys). */
    internal suspend fun showConnection() {
        dataStore.edit { showConnectionKeys(it) }
    }

    suspend fun saveShowSystemApps(enabled: Boolean) {
        dataStore.edit { prefs ->
            prefs[SHOW_SYSTEM_APPS] = enabled
        }
    }

    suspend fun saveCsqttLinkMode(enabled: Boolean) {
        dataStore.edit { prefs ->
            val profile = selectedProfile(prefs)
            prefs[getProfileKey(CSQTT_LINK_MODE, profile)] = enabled
        }
    }

    suspend fun saveCsqttParticipantLink(link: String) {
        dataStore.edit { prefs -> importLinkKeys(prefs, link, target = selectedProfile(prefs)) }
    }

    internal suspend fun linkImportState(linkEndpoint: String, runProfile: Int?, linkTitle: String? = null): LinkImportState =
        linkImportState(dataStore.data.first(), linkEndpoint, runProfile, linkTitle)

    /** M-70 (importLinkKeys): the profile [link] was written to and its name, or null when no profile was free. */
    internal suspend fun importLink(link: String, target: Int?, name: String = ""): Pair<Int, String>? {
        var written: Pair<Int, String>? = null
        dataStore.edit { prefs ->
            importLinkKeys(prefs, link, target, name)?.let { written = it to profileDisplayName(prefs, it) }
        }
        return written
    }

    /**
     * The Туннель tab's text actions: the selected profile waits for a server ([linkMode] false) or a link, only while
     * it is still empty (checked in the same edit). False when nothing changed.
     */
    suspend fun switchEmptyProfileMode(linkMode: Boolean): Boolean {
        var switched = false
        dataStore.edit { prefs -> switched = switchEmptyProfileModeKeys(prefs, selectedProfile(prefs), linkMode) }
        return switched
    }

    suspend fun saveWorkersPerHash(workersPerHash: Int) {
        dataStore.edit { prefs ->
            val profile = selectedProfile(prefs)
            prefs[getProfileKey(WORKERS_PER_HASH, profile)] = WorkerCountPolicy.normalize(workersPerHash, maximum = CsqttConstants.Tunnel.MAX_WORKERS)
        }
    }

    suspend fun saveVkHashesOnly(vkHashes: String) {
        dataStore.edit { prefs ->
            val profile = selectedProfile(prefs)
            prefs[getProfileKey(VK_HASHES, profile)] = vkHashes
        }
    }

    /** Card p3-create-links: a link «Создать ссылку» made, into the connection it was asked for ([addCallLinkKeys]). */
    internal suspend fun addCallLink(link: String, epoch: Int): Boolean {
        var kept = false
        dataStore.edit { prefs -> kept = addCallLinkKeys(prefs, selectedProfile(prefs), link, epoch) }
        return kept
    }

    /** «Ссылки на звонки» saved: [saveCallLinksKeys]. */
    internal suspend fun saveCallLinks(links: List<String>, seen: Set<String>) {
        dataStore.edit { prefs -> saveCallLinksKeys(prefs, selectedProfile(prefs), links, seen) }
    }

    suspend fun saveExcludedApps(packages: String) {
        dataStore.edit { prefs ->
            val profile = selectedProfile(prefs)
            prefs[getProfileKey(EXCLUDED_APPS, profile)] = packages
            prefs[SPLIT_TUNNEL_WHITELIST_MIGRATED] = true
        }
    }

    suspend fun saveWhitelistApps(packages: String) {
        dataStore.edit { prefs ->
            val profile = selectedProfile(prefs)
            prefs[getProfileKey(WHITELIST_APPS, profile)] = packages
            prefs[SPLIT_TUNNEL_WHITELIST_MIGRATED] = true
        }
    }

    suspend fun saveAppRoutingLists(blacklist: String, whitelist: String, isWhitelist: Boolean? = null) {
        dataStore.edit { prefs ->
            val profile = selectedProfile(prefs)
            prefs[getProfileKey(EXCLUDED_APPS, profile)] = blacklist
            prefs[getProfileKey(WHITELIST_APPS, profile)] = whitelist
            if (isWhitelist != null) prefs[getProfileKey(IS_WHITELIST, profile)] = isWhitelist
            prefs[SPLIT_TUNNEL_WHITELIST_MIGRATED] = true
        }
    }

    /** «Приложения» of «Маршруты» (B5a): the mode, both lists and «Всё через туннель», in one write. */
    internal suspend fun saveAppRules(whitelist: Boolean, black: Set<String>, white: Set<String>, allApps: Boolean) {
        dataStore.edit { prefs ->
            val profile = selectedProfile(prefs)
            prefs[getProfileKey(EXCLUDED_APPS, profile)] = black.sorted().joinToString(",")
            prefs[getProfileKey(WHITELIST_APPS, profile)] = white.sorted().joinToString(",")
            prefs[getProfileKey(IS_WHITELIST, profile)] = whitelist
            prefs[getProfileKey(APP_ROUTING_ALL, profile)] = allApps
            prefs[SPLIT_TUNNEL_WHITELIST_MIGRATED] = true
        }
    }

    // [forProfile]: the profile named, whatever profile the screens show by now
    suspend fun saveConnectionPassword(password: String, forProfile: Int? = null) {
        // one rule for every field (M-99): a password GETCONF cannot carry is never stored
        if (password.isNotBlank() && !isValidTunnelPassword(password)) return
        dataStore.edit { prefs -> putConnectionPassword(prefs, forProfile ?: prefs[ACTIVE_PROFILE] ?: 0, password) }
    }

    suspend fun resetUnreadableConnectionPassword(): Boolean {
        var reset = false
        dataStore.edit { prefs ->
            val profile = selectedProfile(prefs)
            val localKey = getProfileKey(CONNECTION_PASSWORD_LOCAL, profile)
            val legacyKey = getProfileKey(CONNECTION_PASSWORD, profile)
            val encryptedKey = getProfileKey(CONNECTION_PASSWORD_ENCRYPTED, profile)
            if (
                shouldResetUnreadableTunnelPassword(
                    prefs[localKey],
                    prefs[legacyKey],
                    prefs[encryptedKey],
                    secureStore::decrypt,
                )
            ) {
                prefs.remove(localKey)
                prefs.remove(legacyKey)
                prefs.remove(encryptedKey)
                reset = true
            }
        }
        return reset
    }

    /**
     * «Звонки VK»: the one writer a screen has of a profile's two mode keys, always as the pair of one way. A
     * settings file, a backup, a profile's first link and the store's steps write them too, and settle them
     * ([settleVkAccess]).
     */
    internal suspend fun saveVkAccess(access: VkAccess) {
        dataStore.edit { prefs ->
            val profile = selectedProfile(prefs)
            pickWayKeys(prefs, profile, access)
        }
    }

    /** «Провайдер» (card p3-dion): the user picked [provider] for the selected profile — it holds until «Как на сервере». */
    internal suspend fun saveProvider(provider: String) {
        dataStore.edit { prefs ->
            val profile = selectedProfile(prefs)
            prefs[getProfileKey(PROV_USER, profile)] = Provider.of(provider)
            // under the owner's lock only the failure screen picks: it holds until the owner sends another (card p3-controls-app)
            if (clientSetOf(prefs, profile).prov != null) leaveFixed(prefs, profile, FIXED_PROV, left = true)
        }
    }

    /** «Как на сервере» of «Провайдер» (card p3-dion): the pick goes, the profile follows its server's provider again. */
    internal suspend fun followServerProvider() {
        dataStore.edit { prefs -> prefs.remove(getProfileKey(PROV_USER, selectedProfile(prefs))) }
    }

    /** «Как на сервере» (D10, D18): the user's pick goes, and the profile runs the server's way and follows it again. */
    internal suspend fun followServerWay() {
        dataStore.edit { prefs ->
            followServerWayKeys(prefs, selectedProfile(prefs))
        }
    }

    /** «Авторизация» of the selected profile (card p3-teams-guests). */
    internal suspend fun saveVkIdentity(identity: VkIdentity) {
        dataStore.edit { prefs -> prefs[getProfileKey(VK_IDENTITY, selectedProfile(prefs))] = identity.stored }
    }


    suspend fun saveObfsMode(mode: String) {
        dataStore.edit { prefs ->
            val profile = selectedProfile(prefs)
            prefs[getProfileKey(OBFS_MODE, profile)] = mode
        }
    }

    /** A value outside [VpnMtu.RANGE] is not stored. */
    suspend fun saveVpnMtu(mtu: Int) {
        if (mtu !in VpnMtu.RANGE) return
        dataStore.edit { prefs ->
            prefs[getProfileKey(VPN_MTU, selectedProfile(prefs))] = mtu
        }
    }

    suspend fun saveDpiSplit(mode: DpiSplitMode) {
        dataStore.edit { prefs ->
            val profile = selectedProfile(prefs)
            prefs[getProfileKey(DPI_SPLIT, profile)] = mode.storedValue
        }
    }

    suspend fun saveTurnTransport(transport: String) {
        dataStore.edit { prefs ->
            val profile = selectedProfile(prefs)
            prefs[getProfileKey(TURN_TRANSPORT, profile)] = when (transport) {
                CsqttConstants.Tunnel.TURN_TRANSPORT_TCP_TLS -> CsqttConstants.Tunnel.TURN_TRANSPORT_TCP_TLS
                else -> CsqttConstants.Tunnel.DEFAULT_TURN_TRANSPORT
            }
        }
    }

    suspend fun saveSrtpMode(mode: String) {
        dataStore.edit { prefs ->
            val profile = selectedProfile(prefs)
            prefs[getProfileKey(SRTP_MODE, profile)] = when (mode) {
                CsqttConstants.SrtpMode.WRAP -> CsqttConstants.SrtpMode.WRAP
                CsqttConstants.SrtpMode.DTLS -> CsqttConstants.SrtpMode.DTLS
                else -> CsqttConstants.SrtpMode.DEFAULT
            }
        }
    }

    suspend fun saveSelectedTurnSubnet(subnetId: String, ipLimit: String) {
        dataStore.edit { prefs ->
            val profile = selectedProfile(prefs)
            val allIps = if (subnetId.isNotBlank()) TurnSubnetRegistry.getIpsForSubnet(subnetId) else emptyList()
            val limitCount = ipLimit.toIntOrNull()
            val ips = if (allIps.isEmpty()) {
                ""
            } else if (limitCount != null && limitCount > 0) {
                allIps.take(limitCount).joinToString(",")
            } else {
                allIps.joinToString(",")
            }
            prefs[getProfileKey(SELECTED_TURN_SUBNET, profile)] = subnetId
            prefs[getProfileKey(CUSTOM_TURN_IPS, profile)] = ips
            prefs[getProfileKey(TURN_SUBNET_IP_LIMIT, profile)] = ipLimit
        }
    }

    suspend fun saveAutoJsRiskAcknowledged(acknowledged: Boolean) {
        dataStore.edit { prefs ->
            prefs[AUTO_JS_RISK_ACKNOWLEDGED] = acknowledged
        }
    }

    suspend fun saveAutoPauseOnWifi(enabled: Boolean) {
        dataStore.edit { prefs ->
            prefs[AUTO_PAUSE_ON_WIFI] = enabled
        }
    }

    /** For the device tests alone: «Неизвестные сети» as it was stored, null for none (an absent key reads «Спрашивать»). */
    @androidx.annotation.VisibleForTesting
    internal suspend fun wifiUnknownStored(): String? = dataStore.data.first()[WIFI_UNKNOWN]

    @androidx.annotation.VisibleForTesting
    internal suspend fun putWifiUnknownStored(stored: String?) {
        dataStore.edit { prefs -> if (stored == null) prefs.remove(WIFI_UNKNOWN) else prefs[WIFI_UNKNOWN] = stored }
    }

    internal suspend fun saveWifiUnknown(unknown: WifiUnknown) {
        dataStore.edit { prefs -> prefs[WIFI_UNKNOWN] = unknown.stored }
    }

    /** «Добавить вручную», a row's move, «Текущая сеть»: [name] into one list, out of the other. */
    internal suspend fun putWifiNetwork(name: String, pause: Boolean): Boolean {
        var put = false
        dataStore.edit { prefs -> put = putWifi(prefs, name, pause) }
        return put
    }

    /** The question's answer, taken while the switch is on ([answerWifi]). */
    internal suspend fun answerWifiNetwork(name: String, pause: Boolean): Boolean {
        var taken = false
        dataStore.edit { prefs -> taken = answerWifi(prefs, name, pause) }
        return taken
    }

    internal suspend fun forgetWifiNetwork(name: String) {
        dataStore.edit { prefs -> forgetWifi(prefs, name) }
    }

    /** «Капча» of «Дополнительно»: the choice, with the path a run takes with it ([captchaChoiceKeys]). */
    internal suspend fun saveCaptchaChoice(choice: CaptchaChoice) {
        dataStore.edit { prefs -> captchaChoiceKeys(prefs, selectedProfile(prefs), choice) }
    }

    /** «Путь обхода» of «WBV»: kept for «WBV» whatever «Капча» is on, and the run's own while it is on «WBV». */
    suspend fun saveWbvCaptchaSolveMethod(method: String) {
        dataStore.edit { prefs ->
            val profile = selectedProfile(prefs)
            prefs[getProfileKey(CAPTCHA_WBV_SOLVE_METHOD, profile)] = method
            if (prefs[getProfileKey(CAPTCHA_MODE, profile)] == "wv") {
                prefs[getProfileKey(CAPTCHA_SOLVE_METHOD, profile)] = method
            }
        }
    }

    /** A sign-in's token, or a pasted one: its account is the phone's selected one from here ([saveVkAccountKeys]); 0 = permanent. */
    suspend fun saveVkAccessToken(token: String, userId: String, expiresInSeconds: Long = 0L) {
        dataStore.edit { prefs ->
            val expiresAt = if (expiresInSeconds > 0) System.currentTimeMillis() + expiresInSeconds * 1000 else 0L
            saveVkAccountKeys(prefs, token, userId, expiresAt, secureStore::encrypt, secureStore::decrypt)
        }
    }

    /**
     * VK refused the account [key], or its web session ended: it stays on the phone, marked, and is no longer the
     * selected one ([refuseVkAccountKeys]). The key marked, null when the phone holds no such account.
     */
    internal suspend fun refuseVkAccount(key: String): String? {
        var marked: String? = null
        dataStore.edit { prefs -> marked = refuseVkAccountKeys(prefs, key, System.currentTimeMillis()) }
        return marked
    }

    /**
     * A sign-in (card p3-vk-account-entry, plan VK-ACCOUNT-ENTRY §3.2): the account's `login.vk.ru` [cookies] and the web
     * token minted with them at once ([minted], which proved them and named the account). Its account is in the list from
     * here, with its cookies, and is the phone's selected one, as a pasted token's is ([saveVkAccountKeys]). The key.
     */
    internal suspend fun saveVkCookieAccount(cookies: String, minted: VkWebToken.Mint.Minted): String {
        var key = ""
        dataStore.edit { prefs ->
            val list = prefs[VK_ACCOUNTS].orEmpty()
            val holds = VkAccounts.holding(list, minted.token, secureStore::decrypt)
            key = VkAccounts.userId(minted.userId).ifEmpty { holds.firstOrNull() ?: VkAccounts.tokenKey(minted.token) }
            val merged = VkWebToken.merge(cookies, minted.setCookies)
            prefs[VK_ACCOUNTS] = VkAccounts.put(
                VkAccounts.remove(list, holds), key, secureStore.encrypt(minted.token), minted.expiresAtMs, secureStore.encrypt(merged),
            )
            prefs[VK_ACCOUNT_SELECTED] = key
        }
        return key
    }

    /** What a start, and the core's `VK_TOKEN_NEEDED`, get of an account ([freshVkToken]). */
    internal sealed class FreshToken {
        /** A web token minted from the account's cookies now. */
        data class Minted(val token: String) : FreshToken() {
            override fun toString(): String = "Minted"
        }

        /** A pasted token: there is nothing fresher than it, used as it is. */
        data class Held(val token: String) : FreshToken() {
            override fun toString(): String = "Held"
        }

        /** No account to ask with ([VkRefusal.NoAccount], [VkRefusal.NotSelected]), or its web session ended (marked, [VkRefusal.TokenDead]). */
        data class Refused(val refusal: VkRefusal) : FreshToken()

        /** The mint got no answer that says anything of the session: a failure that may pass. */
        data class Unavailable(val reason: String) : FreshToken()
    }

    /**
     * A token of the account [key] (plan VK-ACCOUNT-ENTRY §2.1, §3.2): an account a sign-in made holds its cookies, and
     * a web token is minted from them (VkWebToken) — the rotated cookies merged into the stored ones inside one store
     * edit, so two mints at once (a run's and a check's) cannot lose each other's; a session VK says ended
     * (`unauthorized`) marks the account refused. A pasted token is the token itself.
     */
    internal suspend fun freshVkToken(key: String): FreshToken = withContext(Dispatchers.IO) {
        val list = dataStore.data.first()[VK_ACCOUNTS].orEmpty()
        if (key.isBlank() || key !in VkAccounts.ids(list)) return@withContext FreshToken.Refused(noAccountRefusal())
        val cookies = VkAccounts.cookies(list, key, secureStore::decrypt)
        if (cookies.isEmpty()) {
            val token = VkAccounts.token(list, key, secureStore::decrypt)
            return@withContext if (token.isBlank()) FreshToken.Refused(VkRefusal.TokenDead) else FreshToken.Held(token)
        }
        when (val mint = VkWebToken.mint(cookies)) {
            is VkWebToken.Mint.Minted -> {
                dataStore.edit { prefs ->
                    val now = prefs[VK_ACCOUNTS].orEmpty()
                    val stored = VkAccounts.cookies(now, key, secureStore::decrypt).ifEmpty { return@edit }
                    val merged = VkWebToken.merge(stored, mint.setCookies)
                    prefs[VK_ACCOUNTS] = VkAccounts.minted(now, key, secureStore.encrypt(mint.token), mint.expiresAtMs, secureStore.encrypt(merged))
                }
                FreshToken.Minted(mint.token)
            }
            is VkWebToken.Mint.Refused -> {
                refuseVkAccount(key)
                FreshToken.Refused(VkRefusal.TokenDead)
            }
            is VkWebToken.Mint.Failed -> FreshToken.Unavailable(mint.reason)
        }
    }

    /**
     * A token the account [key] plans a call with (card p3-vk-link): the Calls site's, minted from its cookies, whose rotated
     * ones are kept as [freshVkToken] keeps them; a pasted token is used as it is. The Calls site saying «not signed in» does
     * not mark the account: the ordinary mint is asked, and its answer decides. Null: the account is signed in, and the Calls
     * site gives it no token.
     */
    internal suspend fun callsVkToken(key: String): FreshToken? = withContext(Dispatchers.IO) {
        val cookies = VkAccounts.cookies(dataStore.data.first()[VK_ACCOUNTS].orEmpty(), key, secureStore::decrypt)
        if (cookies.isEmpty()) return@withContext freshVkToken(key)
        when (val mint = VkWebToken.mint(cookies, VkWebToken.App.Calls)) {
            is VkWebToken.Mint.Minted -> {
                dataStore.edit { prefs ->
                    val now = prefs[VK_ACCOUNTS].orEmpty()
                    val stored = VkAccounts.cookies(now, key, secureStore::decrypt).ifEmpty { return@edit }
                    prefs[VK_ACCOUNTS] = VkAccounts.rotated(now, key, secureStore.encrypt(VkWebToken.merge(stored, mint.setCookies)))
                }
                FreshToken.Minted(mint.token)
            }
            is VkWebToken.Mint.Refused -> freshVkToken(key).takeIf { it !is FreshToken.Minted }
            is VkWebToken.Mint.Failed -> FreshToken.Unavailable(mint.reason)
        }
    }

    /** «Аккаунт VK сервера»: [profile]'s panel and the certificate it is trusted with; null for a profile that holds none. */
    internal suspend fun serverPanelWithCert(profile: Int): Pair<ServerPanel, SubscriptionCertRecord?>? = withContext(Dispatchers.IO) {
        val prefs = dataStore.data.first()
        val panel = serverPanelOf(prefs, profile) { holder -> readSecret(prefs, SERVER_WEB_PASSWORD_ENCRYPTED, SERVER_WEB_PASSWORD, holder) }
            ?: return@withContext null
        panel to decodePanelCert(prefs[getProfileKey(SERVER_PANEL_CERT, profile)])
    }

    /** Whether each of these profiles' panels listens on its server's 127.0.0.1 alone, as a check of the server found it. */
    internal suspend fun savePanelsLocal(found: Map<Int, Boolean>) {
        dataStore.edit { prefs ->
            for ((profile, local) in found) {
                val key = getProfileKey(SERVER_PANEL_LOCAL, profile)
                if (local) prefs[key] = true else prefs.remove(key)
            }
        }
    }

    /** A leaf the panel of [profile] was first trusted with on use (B5c1): kept, unless one is recorded already. */
    internal suspend fun recordServerPanelCert(profile: Int, observed: SubscriptionCertRecord?) {
        if (observed == null) return
        dataStore.edit { prefs ->
            val leaf = getProfileKey(SERVER_PANEL_CERT, profile)
            if (decodePanelCert(prefs[leaf]) == null) prefs[leaf] = encodePanelCert(observed)
        }
    }

    /** The VK user id each own server's account last read as, by profile (OneAccountOnePlace). */
    internal suspend fun serverVkIds(): Map<Int, String> = decodeServerVkIds(dataStore.data.first()[SERVER_VK_IDS])

    /** [profile]'s server holds the account [userId] now ("": none). */
    internal suspend fun saveServerVkId(profile: Int, userId: String) {
        dataStore.edit { prefs ->
            val root = runCatching { JSONObject(prefs[SERVER_VK_IDS] ?: "{}") }.getOrElse { JSONObject() }
            if (userId.isBlank()) root.remove(profile.toString()) else root.put(profile.toString(), userId)
            prefs[SERVER_VK_IDS] = root.toString()
        }
    }

    /** What «Перенести» sends of the phone's account [key]: its cookies (a sign-in's), else its token; nulls when gone. */
    internal suspend fun phoneAccountForMove(key: String): Pair<String, String>? = withContext(Dispatchers.IO) {
        val list = dataStore.data.first()[VK_ACCOUNTS].orEmpty()
        val cookies = VkAccounts.cookies(list, key, secureStore::decrypt)
        val token = VkAccounts.token(list, key, secureStore::decrypt)
        if (cookies.isBlank() && token.isBlank()) null else cookies to token
    }

    /** «С сервера»: the logins [peer]'s server last gave a run of [password] (the server's JSON), "" for none kept. */
    internal suspend fun serverLogins(peer: String, password: String): String = withContext(Dispatchers.IO) {
        ServerLoginsCache.read(dataStore.data.first()[SERVER_LOGINS], peer, password, secureStore::decrypt)
    }

    /** «С сервера»: [json], logins the server gave a run of [password] on [peer], kept for the next start (D5b). */
    internal suspend fun saveServerLogins(peer: String, password: String, json: String) {
        dataStore.edit { prefs ->
            prefs[SERVER_LOGINS] = ServerLoginsCache.write(
                prefs[SERVER_LOGINS], peer, password, json, secureStore::encrypt, System.currentTimeMillis() / 1000,
            )
        }
    }

    /** Card p3-dns-word: what [peer]'s server said to a run of [password] of the way through DNS, kept for the next «С сервера». */
    internal suspend fun saveServerDnsWord(peer: String, password: String, closed: Boolean) {
        dataStore.edit { prefs ->
            ServerLoginsCache.told(
                prefs[SERVER_LOGINS], peer, password, closed, secureStore::encrypt, secureStore::decrypt, System.currentTimeMillis() / 1000,
            )?.let { prefs[SERVER_LOGINS] = it }
        }
    }

    /** D2: whether a session with [peer]'s server on [password] had keys bound to the password (BoundServers). */
    internal suspend fun serverBinds(peer: String, password: String): Boolean = withContext(Dispatchers.IO) {
        BoundServers.has(dataStore.data.first()[BOUND_SERVERS], peer, password)
    }

    /** D2: [peer]'s server answered [password]'s session with keys bound to it: no run sends that password unbound again. */
    internal suspend fun saveServerBinds(peer: String, password: String) {
        dataStore.edit { prefs -> prefs[BOUND_SERVERS] = BoundServers.with(prefs[BOUND_SERVERS], peer, password) }
    }

    /** The last token the phone holds of the account [key]: minted or pasted; "" when it is not there or cannot be read. */
    internal suspend fun vkAccountToken(key: String): String = withContext(Dispatchers.IO) {
        VkAccounts.token(dataStore.data.first()[VK_ACCOUNTS].orEmpty(), key, secureStore::decrypt)
    }

    /** The install's VK device id ([VK_DEVICE_ID]), made the first time it is asked. */
    internal suspend fun vkDeviceId(): String {
        dataStore.data.first()[VK_DEVICE_ID]?.takeIf { it.isNotBlank() }?.let { return it }
        var id = ""
        dataStore.edit { prefs ->
            id = prefs[VK_DEVICE_ID]?.takeIf { it.isNotBlank() } ?: UUID.randomUUID().toString().also { prefs[VK_DEVICE_ID] = it }
        }
        return id
    }

    suspend fun saveStreamsPerHash(streams: Int) {
        dataStore.edit { prefs ->
            prefs[getProfileKey(STREAMS_PER_HASH, selectedProfile(prefs))] = PerHashStreams.held(streams)
        }
    }

    suspend fun saveIsWhitelist(enabled: Boolean) {
        dataStore.edit { prefs ->
            val profile = selectedProfile(prefs)
            prefs[getProfileKey(IS_WHITELIST, profile)] = enabled
            prefs[SPLIT_TUNNEL_WHITELIST_MIGRATED] = true
        }
    }

    suspend fun saveExceptionsMode(packages: String, isWhitelist: Boolean) {
        dataStore.edit { prefs ->
            val profile = selectedProfile(prefs)
            if (isWhitelist) {
                prefs[getProfileKey(WHITELIST_APPS, profile)] = packages
            } else {
                prefs[getProfileKey(EXCLUDED_APPS, profile)] = packages
            }
            prefs[getProfileKey(IS_WHITELIST, profile)] = isWhitelist
            prefs[SPLIT_TUNNEL_WHITELIST_MIGRATED] = true
        }
    }

    suspend fun saveDomainRoutingEnabled(enabled: Boolean) {
        dataStore.edit { prefs ->
            val profile = selectedProfile(prefs)
            prefs[getProfileKey(DOMAIN_ROUTING_ENABLED, profile)] = enabled
        }
    }

    /** The domains dialog's save, in one write: the live push never sees the mode without its list (M-57). */
    suspend fun saveDomainRules(isWhitelist: Boolean, black: String, white: String) {
        dataStore.edit { prefs ->
            val profile = selectedProfile(prefs)
            prefs[getProfileKey(DOMAIN_IS_WHITELIST, profile)] = isWhitelist
            prefs[getProfileKey(DIRECT_DOMAINS_BLACK, profile)] = black
            prefs[getProfileKey(DIRECT_DOMAINS_WHITE, profile)] = white
        }
    }

    /** The IP dialog's save, in one write. */
    suspend fun saveIpRules(isWhitelist: Boolean, black: String, white: String) {
        dataStore.edit { prefs ->
            val profile = selectedProfile(prefs)
            prefs[getProfileKey(IP_IS_WHITELIST, profile)] = isWhitelist
            prefs[getProfileKey(IP_ROUTING_ENABLED, profile)] = true
            prefs[getProfileKey(DIRECT_IPS_BLACK, profile)] = black
            prefs[getProfileKey(DIRECT_IPS_WHITE, profile)] = white
        }
    }

    /**
     * M-63: a validated rules import, every selected section in one write. [base]: the server's rule the tab shows (B5b,
     * «Правила сервера»): written whole as the profile's own first, the import over it, and «Свои правила» chosen — else
     * the import would not show.
     */
    internal suspend fun applyRoutingImport(plan: RoutingImportPlan, base: RuleSet? = null) {
        dataStore.edit { applyRoutingImportKeys(it, selectedProfile(it), plan, base) }
    }

    suspend fun saveLanBypass(enabled: Boolean) {
        dataStore.edit { prefs -> prefs[getProfileKey(LAN_BYPASS, selectedProfile(prefs))] = enabled }
    }

    suspend fun saveDnsOverride(value: String) {
        dataStore.edit { prefs ->
            val key = getProfileKey(DNS_OVERRIDE, selectedProfile(prefs))
            if (value.isBlank()) prefs.remove(key) else prefs[key] = value
        }
    }

    suspend fun saveTemplateDomainsEnabled(enabled: Boolean) {
        dataStore.edit { prefs ->
            val profile = selectedProfile(prefs)
            prefs[getProfileKey(TEMPLATE_DOMAINS_ENABLED, profile)] = enabled
        }
    }

    suspend fun saveDomainIsWhitelist(isWhitelist: Boolean) {
        dataStore.edit { prefs ->
            val profile = selectedProfile(prefs)
            prefs[getProfileKey(DOMAIN_IS_WHITELIST, profile)] = isWhitelist
        }
    }

    suspend fun saveDirectDomains(domains: String) {
        dataStore.edit { prefs ->
            val profile = selectedProfile(prefs)
            prefs[getProfileKey(DIRECT_DOMAINS, profile)] = domains
            prefs[getProfileKey(DIRECT_DOMAINS_BLACK, profile)] = domains
        }
    }

    suspend fun saveDirectDomainsBlack(domains: String) {
        dataStore.edit { prefs ->
            val profile = selectedProfile(prefs)
            prefs[getProfileKey(DIRECT_DOMAINS_BLACK, profile)] = domains
            prefs[getProfileKey(DIRECT_DOMAINS, profile)] = domains
        }
    }

    suspend fun saveDirectDomainsWhite(domains: String) {
        dataStore.edit { prefs ->
            val profile = selectedProfile(prefs)
            prefs[getProfileKey(DIRECT_DOMAINS_WHITE, profile)] = domains
        }
    }

    suspend fun saveIpRoutingEnabled(enabled: Boolean) {
        dataStore.edit { prefs ->
            val profile = selectedProfile(prefs)
            prefs[getProfileKey(IP_ROUTING_ENABLED, profile)] = enabled
        }
    }

    suspend fun saveIpIsWhitelist(isWhitelist: Boolean) {
        dataStore.edit { prefs ->
            val profile = selectedProfile(prefs)
            prefs[getProfileKey(IP_IS_WHITELIST, profile)] = isWhitelist
        }
    }

    suspend fun saveDirectIpsBlack(ips: String) {
        dataStore.edit { prefs ->
            val profile = selectedProfile(prefs)
            prefs[getProfileKey(DIRECT_IPS_BLACK, profile)] = ips
        }
    }

    suspend fun saveDirectIpsWhite(ips: String) {
        dataStore.edit { prefs ->
            val profile = selectedProfile(prefs)
            prefs[getProfileKey(DIRECT_IPS_WHITE, profile)] = ips
        }
    }

    private suspend fun migrateSubscriptionMeta() {
        dataStore.edit { prefs ->
            val meta = decodeSubscriptionMeta(prefs[SUBSCRIPTION_META]).toMutableMap()
            var changed = false
            for (profile in CsqttConstants.Profiles.MIN_INDEX..CsqttConstants.Profiles.MAX_INDEX) {
                val url = prefs[getProfileKey(SUBSCRIPTION_URL, profile)]?.trim().orEmpty()
                if (url.isEmpty() || meta.containsKey(url)) continue
                meta[url] = SubscriptionMeta(
                    url = url,
                    title = prefs[getProfileKey(SUBSCRIPTION_TITLE, profile)]?.trim().orEmpty(),
                )
                changed = true
            }
            if (changed) {
                prefs[SUBSCRIPTION_META] = encodeSubscriptionMeta(meta)
            }
        }
    }

    /**
     * Server names used to be stored in the shared connection profile name, which made
     * deploy-only profiles show up as named owner profiles. Move that name to its own
     * deploy key and clear the connection profile name for server-only slots.
     */
    private suspend fun migrateDeployServerNames() {
        val current = dataStore.data.first()
        if (current[DEPLOY_PROFILE_NAMES_CLEANED] == true) return
        dataStore.edit { prefs ->
            for (profile in CsqttConstants.Profiles.MIN_INDEX..CsqttConstants.Profiles.MAX_INDEX) {
                val ip = prefs[getProfileKey(DEPLOY_IP, profile)]?.trim().orEmpty()
                if (ip.isEmpty()) continue
                val profileName = prefs[getProfileKey(PROFILE_NAME, profile)]?.trim().orEmpty()
                if (profileName.isNotEmpty() &&
                    prefs[getProfileKey(DEPLOY_SERVER_NAME, profile)].isNullOrBlank()
                ) {
                    prefs[getProfileKey(DEPLOY_SERVER_NAME, profile)] = profileName
                }
                val hasConnection = !prefs[getProfileKey(PEER, profile)].isNullOrBlank() ||
                    !prefs[getProfileKey(CSQTT_LINK, profile)].isNullOrBlank()
                if (!hasConnection) {
                    prefs.remove(getProfileKey(PROFILE_NAME, profile))
                }
            }
            prefs[DEPLOY_PROFILE_NAMES_CLEANED] = true
        }
    }

    private suspend fun migrateSecretsToKeystore() {
        dataStore.edit { prefs ->
            for (profile in CsqttConstants.Profiles.MIN_INDEX..CsqttConstants.Profiles.MAX_INDEX) {
                prefs.migrateSecret(getProfileKey(DEPLOY_PASSWORD_ENCRYPTED, profile), getProfileKey(DEPLOY_PASSWORD, profile))
                // the server's own two are the profile's since the store's step 15, which moved a plain one as it was
                prefs.migrateSecret(getProfileKey(SERVER_MAIN_PASSWORD_ENCRYPTED, profile), getProfileKey(SERVER_MAIN_PASSWORD, profile))
                prefs.migrateSecret(getProfileKey(SERVER_WEB_PASSWORD_ENCRYPTED, profile), getProfileKey(SERVER_WEB_PASSWORD, profile))
            }
        }
    }

    private suspend fun migrateConnectionPasswordsToLocalStorage() {
        dataStore.edit { prefs ->
            for (profile in CsqttConstants.Profiles.MIN_INDEX..CsqttConstants.Profiles.MAX_INDEX) {
                val localKey = getProfileKey(CONNECTION_PASSWORD_LOCAL, profile)
                val legacyKey = getProfileKey(CONNECTION_PASSWORD, profile)
                val encryptedKey = getProfileKey(CONNECTION_PASSWORD_ENCRYPTED, profile)
                val password = resolveTunnelPasswordStorage(
                    prefs[localKey],
                    prefs[legacyKey],
                    prefs[encryptedKey],
                    secureStore::decrypt,
                )
                if (password.state == StoredSecretState.Readable) {
                    if (password.value.isBlank()) {
                        prefs.remove(localKey)
                    } else {
                        prefs[localKey] = password.value
                    }
                    prefs.remove(legacyKey)
                    prefs.remove(encryptedKey)
                }
            }
        }
    }

    suspend fun migrateLegacyWhitelistMode() {
        val currentPrefs = dataStore.data.first()
        if (currentPrefs[SPLIT_TUNNEL_WHITELIST_MIGRATED] == true) return

        val hasLegacyWhitelist =
            (CsqttConstants.Profiles.MIN_INDEX..CsqttConstants.Profiles.MAX_INDEX).any { profile ->
            currentPrefs[getProfileKey(IS_WHITELIST, profile)] == true
        }
        val installedApps = if (hasLegacyWhitelist) installedSplitTunnelPackages() else emptySet()
        dataStore.edit { prefs ->
            if (prefs[SPLIT_TUNNEL_WHITELIST_MIGRATED] == true) return@edit

            for (profile in CsqttConstants.Profiles.MIN_INDEX..CsqttConstants.Profiles.MAX_INDEX) {
                val whitelistKey = getProfileKey(IS_WHITELIST, profile)
                val appsKey = getProfileKey(EXCLUDED_APPS, profile)
                val whitelistAppsKey = getProfileKey(WHITELIST_APPS, profile)
                if (prefs[whitelistAppsKey] == null && prefs[whitelistKey] == true) {
                    val existing = prefs[appsKey]
                    if (!existing.isNullOrEmpty()) {
                        prefs[whitelistAppsKey] = existing
                    }
                }
                if (prefs[whitelistKey] == true) {
                    val legacyExcluded = prefs[appsKey]
                        ?.split(",")
                        ?.filter { it.isNotEmpty() }
                        ?.toSet()
                        ?: emptySet()
                    prefs[appsKey] = (installedApps - legacyExcluded).sorted().joinToString(",")
                }
            }

            prefs[SPLIT_TUNNEL_WHITELIST_MIGRATED] = true
        }
    }

    private fun installedSplitTunnelPackages(): Set<String> {
        return runCatching {
            appContext.packageManager
                .getInstalledApplications(PackageManager.GET_META_DATA)
                .map { it.packageName }
                .filter {
                    it != appContext.packageName &&
                        !it.contains("vkontakte") &&
                        !it.contains("vk.calls")
                }
                .toSet()
        }.getOrDefault(emptySet())
    }

    private fun readSecret(
        prefs: Preferences,
        encryptedKey: Preferences.Key<String>,
        legacyKey: Preferences.Key<String>,
        profile: Int
    ): String = readSecretState(prefs, encryptedKey, legacyKey, profile).value

    private fun readSecretState(
        prefs: Preferences,
        encryptedKey: Preferences.Key<String>,
        legacyKey: Preferences.Key<String>,
        profile: Int
    ): StoredSecret {
        val profEncryptedKey = getProfileKey(encryptedKey, profile)
        val profLegacyKey = getProfileKey(legacyKey, profile)
        return resolveStoredSecret(
            prefs[profEncryptedKey],
            prefs[profLegacyKey],
            secureStore::decrypt,
        )
    }

    private fun readConnectionPasswordState(
        prefs: Preferences,
        profile: Int,
    ): StoredSecret = resolveTunnelPasswordStorage(
        prefs[getProfileKey(CONNECTION_PASSWORD_LOCAL, profile)],
        prefs[getProfileKey(CONNECTION_PASSWORD, profile)],
        prefs[getProfileKey(CONNECTION_PASSWORD_ENCRYPTED, profile)],
        secureStore::decrypt,
    )

    private fun MutablePreferences.putSecret(
        encryptedKey: Preferences.Key<String>,
        legacyKey: Preferences.Key<String>,
        value: String,
        profile: Int
    ) = putSecretValue(
        getProfileKey(encryptedKey, profile),
        getProfileKey(legacyKey, profile),
        value,
        secureStore::encrypt,
        secureStore::decrypt,
    )

    private fun MutablePreferences.migrateSecret(
        encryptedKey: Preferences.Key<String>,
        legacyKey: Preferences.Key<String>
    ) {
        val legacyValue = this[legacyKey]
        val encryptedValue = this[encryptedKey]
        if (!encryptedValue.isNullOrBlank()) {
            remove(legacyKey)
            return
        }
        if (!legacyValue.isNullOrBlank()) {
            runCatching {
                this[encryptedKey] = secureStore.encrypt(legacyValue)
                remove(legacyKey)
            }
        }
    }

    suspend fun exportConfigJson(
        includeTunnel: Boolean,
        includeDeploy: Boolean,
        includeExceptions: Boolean,
        includeSettings: Boolean
    ): String {
        val prefs = dataStore.data.first()
        // the ACTIVE profile's values (base keys are profile 0's), and secrets the way the store keeps them
        val p = prefs[ACTIVE_PROFILE] ?: 0
        // its VPS record's (B5b2); a profile without one exports the defaults, as an empty slot did
        val v = linkedVps(prefs, p) ?: -1
        val root = JSONObject()
        root.put("version", 1)
        root.put("exported_at", System.currentTimeMillis())
        // what the store's numbered steps had made of the values: an import gives an older file what it lacks
        root.put("store_schema", STORE_SCHEMA)

        if (includeTunnel) {
            val tunnel = JSONObject()
            tunnel.put("peer", prefs[getProfileKey(PEER, p)] ?: "")
            tunnel.put("listen_port", prefs[getProfileKey(LISTEN_PORT, p)] ?: CsqttConstants.Network.DEFAULT_LOCAL_PORT)
            tunnel.put("manual_ports_enabled", (if (v >= 0) prefs[getProfileKey(MANUAL_PORTS_ENABLED, v)] else null) ?: false)
            tunnel.put("server_peer_port", prefs[getProfileKey(SERVER_PEER_PORT, p)] ?: CsqttConstants.Network.DEFAULT_SERVER_PEER_PORT)
            tunnel.put("connection_password", readConnectionPasswordState(prefs, p).value)
            tunnel.put("obfs_mode", prefs[getProfileKey(OBFS_MODE, p)] ?: CsqttConstants.Tunnel.DEFAULT_OBFS_MODE)
            tunnel.put("turn_transport", prefs[getProfileKey(TURN_TRANSPORT, p)] ?: CsqttConstants.Tunnel.DEFAULT_TURN_TRANSPORT)
            tunnel.put("dpi_split", DpiSplitMode.fromStored(prefs[getProfileKey(DPI_SPLIT, p)]).storedValue)
            // a value the profile chose, or null: a default is the importing app's own (review F2)
            tunnel.put("vpn_mtu", prefs[getProfileKey(VPN_MTU, p)]?.takeIf { it in VpnMtu.RANGE } ?: JSONObject.NULL)
            tunnel.put("srtp_mode", prefs[getProfileKey(SRTP_MODE, p)] ?: CsqttConstants.SrtpMode.DEFAULT)
            tunnel.put("custom_turn_ips", prefs[getProfileKey(CUSTOM_TURN_IPS, p)] ?: "")
            tunnel.put("sni", prefs[getProfileKey(SNI, p)] ?: "")
            tunnel.put("no_dns", prefs[getProfileKey(NO_DNS, p)] ?: false)
            root.put("tunnel", tunnel)
        }

        if (includeDeploy) {
            val deploy = JSONObject()
            fun <T> record(key: Preferences.Key<T>): T? = if (v >= 0) prefs[getProfileKey(key, v)] else null
            deploy.put("deploy_ip", record(DEPLOY_IP) ?: "")
            deploy.put("deploy_login", record(DEPLOY_LOGIN) ?: "")
            deploy.put("deploy_ssh_port", record(DEPLOY_SSH_PORT) ?: "")
            deploy.put("server_web_port", prefs[getProfileKey(SERVER_WEB_PORT, p)] ?: CsqttConstants.Network.DEFAULT_SERVER_WEB_PORT)
            deploy.put("docker_install", record(DOCKER_INSTALL) ?: true)
            deploy.put("ssh_keys_mode", record(SSH_KEYS_MODE) ?: false)
            deploy.put("vk_hashes", prefs[getProfileKey(VK_HASHES, p)] ?: "")
            deploy.put("secondary_vk_hash", prefs[getProfileKey(SECONDARY_VK_HASH, p)] ?: "")
            deploy.put("vk_auth_mode", prefs[getProfileKey(VK_AUTH_MODE, p)] ?: CsqttConstants.VkAuth.MODE_CALLS)
            deploy.put("vk_hash_mode", prefs[getProfileKey(VK_HASH_MODE, p)] ?: CsqttConstants.VkAutoHash.MODE_MANUAL)
            // card p3-teams-guests: «Авторизация» and D10's pair of «Звонки» (the server's way, the user's pick)
            deploy.put("vk_identity", VkIdentity.of(prefs[getProfileKey(VK_IDENTITY, p)]).stored)
            prefs[getProfileKey(VK_CALLS_SERVER, p)]?.let { deploy.put("vk_calls_server", it) }
            deploy.put("vk_calls_picked", prefs[getProfileKey(VK_CALLS_PICKED, p)] == true)
            // card p3-dion: «Провайдер», the server's and the user's pick
            prefs[getProfileKey(PROV_SERVER, p)]?.let { deploy.put("prov_server", it) }
            prefs[getProfileKey(PROV_USER, p)]?.let { deploy.put("prov_user", it) }
            // the VK access token is a VK account credential: it stays on this device (an export goes to the clipboard
            // and Downloads). Exports before 2.5.2 carried it blank in practice; the import below leaves a stored one alone.
            deploy.put("workers_per_hash", prefs[getProfileKey(WORKERS_PER_HASH, p)] ?: CsqttConstants.Tunnel.DEFAULT_WORKERS)
            // «Потоки на хеш» of «По хешам» (card p3-vk-account-entry; the review's F5)
            deploy.put("streams_per_hash", prefs[getProfileKey(STREAMS_PER_HASH, p)] ?: CsqttConstants.Tunnel.STREAMS_PER_HASH_DEFAULT)
            deploy.put("csqtt_link", prefs[getProfileKey(CSQTT_LINK, p)] ?: "")
            deploy.put("csqtt_link_mode", prefs[getProfileKey(CSQTT_LINK_MODE, p)] ?: false)
            deploy.put("secret_path_enabled", prefs[getProfileKey(SERVER_SECRET_PATH_ENABLED, p)] ?: false)
            deploy.put("secret_path_uuid", prefs[getProfileKey(SERVER_SECRET_PATH_UUID, p)] ?: "")
            root.put("deploy", deploy)
        }

        if (includeExceptions) {
            val exc = JSONObject()
            exc.put("excluded_apps", prefs[getProfileKey(EXCLUDED_APPS, p)] ?: "")
            exc.put("whitelist_apps", prefs[getProfileKey(WHITELIST_APPS, p)] ?: "")
            exc.put("is_whitelist", prefs[getProfileKey(IS_WHITELIST, p)] ?: false)
            exc.put("domain_routing_enabled", prefs[getProfileKey(DOMAIN_ROUTING_ENABLED, p)] ?: false)
            exc.put("domain_is_whitelist", prefs[getProfileKey(DOMAIN_IS_WHITELIST, p)] ?: false)
            exc.put("template_domains_enabled", prefs[getProfileKey(TEMPLATE_DOMAINS_ENABLED, p)] ?: true)
            exc.put("direct_domains_black", prefs[getProfileKey(DIRECT_DOMAINS_BLACK, p)] ?: prefs[getProfileKey(DIRECT_DOMAINS, p)] ?: "")
            exc.put("direct_domains_white", prefs[getProfileKey(DIRECT_DOMAINS_WHITE, p)] ?: "")
            exc.put("ip_routing_enabled", prefs[getProfileKey(IP_ROUTING_ENABLED, p)] ?: false)
            exc.put("ip_is_whitelist", prefs[getProfileKey(IP_IS_WHITELIST, p)] ?: false)
            exc.put("direct_ips_black", prefs[getProfileKey(DIRECT_IPS_BLACK, p)] ?: "")
            exc.put("direct_ips_white", prefs[getProfileKey(DIRECT_IPS_WHITE, p)] ?: "")
            exc.put("app_routing_all", prefs[getProfileKey(APP_ROUTING_ALL, p)] ?: false)
            exc.put("lan_bypass", prefs[getProfileKey(LAN_BYPASS, p)] ?: true)
            exc.put("dns_override", prefs[getProfileKey(DNS_OVERRIDE, p)] ?: "")
            exc.put("routing_own", prefs[getProfileKey(ROUTING_OWN, p)] == true)
            root.put("exceptions", exc)
        }

        if (includeSettings) {
            val settings = JSONObject()
            settings.put("theme_mode", prefs[THEME_MODE] ?: "system")
            settings.put("is_dynamic_color", prefs[IS_DYNAMIC_COLOR] ?: false)
            settings.put("theme_palette", prefs[THEME_PALETTE] ?: "pure_black")
            settings.put("auto_pause_on_wifi", prefs[AUTO_PAUSE_ON_WIFI] ?: false)
            exportHomeLayout(settings, prefs)
            settings.put("selected_fingerprint", CsqttConstants.Tunnel.fingerprintOf(prefs[getProfileKey(SELECTED_FINGERPRINT, p)]))
            settings.put("selected_turn_subnet", prefs[getProfileKey(SELECTED_TURN_SUBNET, p)] ?: "")
            settings.put("turn_subnet_ip_limit", prefs[getProfileKey(TURN_SUBNET_IP_LIMIT, p)] ?: "ALL")
            root.put("settings", settings)
        }

        return root.toString(2)
    }

    /**
     * The full backup (M-42): every profile, VPS record and app setting; server secrets only by [serverSecrets], the Wi-Fi's
     * networks only by [wifi] (P3 B6a-3).
     */
    suspend fun exportBackupJson(serverSecrets: Boolean, wifi: Boolean = false): String =
        StoreBackup.encode(dataStore.data.first(), serverSecrets, secureStore::decrypt, System.currentTimeMillis(), wifi)

    /** Replaces every profile, VPS record and backed-up setting with the backup's; false if it is not a valid backup. */
    suspend fun restoreBackupJson(json: String): Boolean = runCatching {
        dataStore.edit { prefs -> StoreBackup.restore(prefs, json, secureStore::encrypt, secureStore::decrypt, RuDomains.of(appContext).toSet()) }
    }.isSuccess

    suspend fun importConfigJson(
        jsonString: String,
        includeTunnel: Boolean,
        includeDeploy: Boolean,
        includeExceptions: Boolean,
        includeSettings: Boolean
    ): Boolean {
        return runCatching {
            val root = JSONObject(jsonString)
            dataStore.edit { mutable ->
                // into the ACTIVE profile (base keys are profile 0's), secrets the way the store keeps them
                val p = mutable[ACTIVE_PROFILE] ?: 0
                // deploy values go to the profile's VPS record (B5b2): a file naming a server creates one, others need one
                val deployIp = root.optJSONObject("deploy")?.optString("deploy_ip").orEmpty()
                val v = if (includeDeploy && deployIp.isNotBlank()) vpsForWrite(mutable, p) else linkedVps(mutable, p)
                if (includeTunnel && root.has("tunnel")) {
                    val tunnel = root.getJSONObject("tunnel")
                    if (tunnel.has("peer")) mutable[getProfileKey(PEER, p)] = tunnel.getString("peer")
                    if (tunnel.has("listen_port")) mutable[getProfileKey(LISTEN_PORT, p)] = tunnel.getInt("listen_port")
                    if (tunnel.has("manual_ports_enabled") && v != null) {
                        mutable[getProfileKey(MANUAL_PORTS_ENABLED, v)] = tunnel.getBoolean("manual_ports_enabled")
                    }
                    if (tunnel.has("server_peer_port")) mutable[getProfileKey(SERVER_PEER_PORT, p)] = tunnel.getInt("server_peer_port")
                    // a blank password in an export is "none in that export" (older exports carried a stored one blank):
                    // it never wipes the password this profile has; nor does one that breaks the password rule
                    val pw = if (tunnel.has("connection_password")) tunnel.getString("connection_password") else ""
                    if (pw.isNotBlank() && isValidTunnelPassword(pw)) {
                        // as saveConnectionPassword stores it
                        mutable[getProfileKey(CONNECTION_PASSWORD_LOCAL, p)] = pw
                        mutable.remove(getProfileKey(CONNECTION_PASSWORD, p))
                        mutable.remove(getProfileKey(CONNECTION_PASSWORD_ENCRYPTED, p))
                    }
                    if (tunnel.has("obfs_mode")) mutable[getProfileKey(OBFS_MODE, p)] = tunnel.getString("obfs_mode")
                    if (tunnel.has("turn_transport")) mutable[getProfileKey(TURN_TRANSPORT, p)] = tunnel.getString("turn_transport")
                    if (tunnel.has("dpi_split")) {
                        mutable[getProfileKey(DPI_SPLIT, p)] = DpiSplitMode.fromStored(tunnel.optString("dpi_split")).storedValue
                    }
                    // null: the exported profile ran at the default; a file without the key (before 2.6.0) says nothing
                    if (tunnel.has("vpn_mtu")) {
                        if (tunnel.isNull("vpn_mtu")) {
                            mutable.remove(getProfileKey(VPN_MTU, p))
                        } else {
                            tunnel.optInt("vpn_mtu", -1).takeIf { it in VpnMtu.RANGE }?.let { mutable[getProfileKey(VPN_MTU, p)] = it }
                        }
                    }
                    if (tunnel.has("srtp_mode")) mutable[getProfileKey(SRTP_MODE, p)] = tunnel.getString("srtp_mode")
                    if (tunnel.has("custom_turn_ips")) mutable[getProfileKey(CUSTOM_TURN_IPS, p)] = tunnel.getString("custom_turn_ips")
                    if (tunnel.has("sni")) mutable[getProfileKey(SNI, p)] = tunnel.getString("sni")
                    if (tunnel.has("no_dns")) mutable[getProfileKey(NO_DNS, p)] = tunnel.getBoolean("no_dns")
                }
                if (includeDeploy && root.has("deploy")) {
                    val deploy = root.getJSONObject("deploy")
                    if (v != null) {
                        // the file's one address is the VPS's and the panel's (putPanelHost)
                        if (deploy.has("deploy_ip")) {
                            mutable[getProfileKey(DEPLOY_IP, v)] = deploy.getString("deploy_ip")
                            putPanelHost(mutable, p, deploy.getString("deploy_ip"))
                        }
                        if (deploy.has("deploy_login")) mutable[getProfileKey(DEPLOY_LOGIN, v)] = deploy.getString("deploy_login")
                        if (deploy.has("deploy_ssh_port")) mutable[getProfileKey(DEPLOY_SSH_PORT, v)] = deploy.getString("deploy_ssh_port")
                        if (deploy.has("docker_install")) mutable[getProfileKey(DOCKER_INSTALL, v)] = deploy.getBoolean("docker_install")
                        if (deploy.has("ssh_keys_mode")) mutable[getProfileKey(SSH_KEYS_MODE, v)] = deploy.getBoolean("ssh_keys_mode")
                        if (deploy.has("secret_path_enabled")) mutable[getProfileKey(SERVER_SECRET_PATH_ENABLED, p)] = deploy.getBoolean("secret_path_enabled")
                        if (deploy.has("secret_path_uuid")) mutable[getProfileKey(SERVER_SECRET_PATH_UUID, p)] = deploy.getString("secret_path_uuid")
                    }
                    if (deploy.has("server_web_port")) mutable[getProfileKey(SERVER_WEB_PORT, p)] = deploy.getInt("server_web_port")
                    if (deploy.has("vk_hashes")) mutable[getProfileKey(VK_HASHES, p)] = deploy.getString("vk_hashes")
                    if (deploy.has("secondary_vk_hash")) mutable[getProfileKey(SECONDARY_VK_HASH, p)] = deploy.getString("secondary_vk_hash")
                    if (deploy.has("vk_auth_mode")) mutable[getProfileKey(VK_AUTH_MODE, p)] = deploy.getString("vk_auth_mode")
                    if (deploy.has("vk_hash_mode")) mutable[getProfileKey(VK_HASH_MODE, p)] = deploy.getString("vk_hash_mode")
                    if (deploy.has("vk_identity")) mutable[getProfileKey(VK_IDENTITY, p)] = VkIdentity.of(deploy.getString("vk_identity")).stored
                    // a file from before the pair names no server's way: the profile is then as one from before this card
                    // (writeServerWay's first server value decides whether its way is the user's)
                    if (deploy.has("vk_calls_server")) {
                        mutable[getProfileKey(VK_CALLS_SERVER, p)] = VkAccess.ofCalls(deploy.getString("vk_calls_server")).calls
                    } else {
                        mutable.remove(getProfileKey(VK_CALLS_SERVER, p))
                    }
                    // card p3-dion: «Провайдер» as the file holds it; a file before the card names none
                    if (deploy.has("prov_server")) mutable[getProfileKey(PROV_SERVER, p)] = Provider.of(deploy.getString("prov_server")) else mutable.remove(getProfileKey(PROV_SERVER, p))
                    if (deploy.has("prov_user")) mutable[getProfileKey(PROV_USER, p)] = Provider.of(deploy.getString("prov_user")) else mutable.remove(getProfileKey(PROV_USER, p))
                    if (deploy.optBoolean("vk_calls_picked", false)) {
                        mutable[getProfileKey(VK_CALLS_PICKED, p)] = true
                    } else {
                        mutable.remove(getProfileKey(VK_CALLS_PICKED, p))
                    }
                    // blank (every export before 2.5.2) leaves the phone's account alone; exports no longer carry it.
                    // A file that names a token gives it as a paste does, checked as a paste is (the operator,
                    // 2026-12-01: «Проверять, как вставку»): its account is the phone's from here. A text that is no
                    // token, or a token that expires (D30), is passed over, and the rest of the file is taken
                    VkTokenParse.permanent(deploy.optString("vk_access_token"))?.let {
                        saveVkAccountKeys(mutable, it.token, it.userId, 0L, secureStore::encrypt, secureStore::decrypt)
                    }
                    if (deploy.has("workers_per_hash")) {
                        val count = deploy.getInt("workers_per_hash")
                        // a file written before «Экстра потоки» went names the switch: its count is what it ran as
                        val ran = if (deploy.has("extra_workers")) countAsItRan(count, deploy.optBoolean("extra_workers")) else WorkerCountPolicy.normalize(count)
                        // and one written before the store's step 17 its 20, which is «Динамически» now (streamsToDynamic);
                        // the file's own count only: a count the profile holds, the file naming none, is the user's
                        mutable[getProfileKey(WORKERS_PER_HASH, p)] =
                            if (root.optInt("store_schema", 0) < 17 && ran == CsqttConstants.Tunnel.WORKERS_BEFORE_DYNAMIC) {
                                CsqttConstants.Tunnel.DYNAMIC_STREAMS
                            } else {
                                ran
                            }
                    }
                    if (deploy.has("streams_per_hash")) {
                        mutable[getProfileKey(STREAMS_PER_HASH, p)] = PerHashStreams.held(deploy.getInt("streams_per_hash"))
                    }
                    if (deploy.has("csqtt_link")) writeLinkKeys(mutable, p, deploy.getString("csqtt_link"))
                    if (deploy.has("csqtt_link_mode")) mutable[getProfileKey(CSQTT_LINK_MODE, p)] = deploy.getBoolean("csqtt_link_mode")
                    // the two modes are one way of «Звонки VK»: a file written before the store's step 12 names
                    // them as such a store held them, and gets the step's rule
                    settleVkAccess(mutable, p, asItRan = root.optInt("store_schema", 0) < 12)

                }
                if (includeExceptions && root.has("exceptions")) {
                    val exc = root.getJSONObject("exceptions")
                    if (exc.has("excluded_apps")) mutable[getProfileKey(EXCLUDED_APPS, p)] = exc.getString("excluded_apps")
                    if (exc.has("whitelist_apps")) mutable[getProfileKey(WHITELIST_APPS, p)] = exc.getString("whitelist_apps")
                    if (exc.has("is_whitelist")) mutable[getProfileKey(IS_WHITELIST, p)] = exc.getBoolean("is_whitelist")
                    if (exc.has("domain_routing_enabled")) mutable[getProfileKey(DOMAIN_ROUTING_ENABLED, p)] = exc.getBoolean("domain_routing_enabled")
                    if (exc.has("domain_is_whitelist")) mutable[getProfileKey(DOMAIN_IS_WHITELIST, p)] = exc.getBoolean("domain_is_whitelist")
                    // a file written before the store's step 16 wrote `false` for a «Список RU доменов» and a LAN bypass it
                    // did not hold: such a `false` is not taken, and the profile keeps what it has — ON where it holds
                    // nothing, as the update reads it; a value the user set stays (the review's F3)
                    val older = root.optInt("store_schema", 0) < 16
                    fun held(key: String) = fileHolds(exc, key, older)
                    if (held("template_domains_enabled")) mutable[getProfileKey(TEMPLATE_DOMAINS_ENABLED, p)] = exc.getBoolean("template_domains_enabled")
                    if (exc.has("direct_domains_black")) mutable[getProfileKey(DIRECT_DOMAINS_BLACK, p)] = exc.getString("direct_domains_black")
                    if (exc.has("direct_domains_white")) mutable[getProfileKey(DIRECT_DOMAINS_WHITE, p)] = exc.getString("direct_domains_white")
                    if (exc.has("ip_routing_enabled")) mutable[getProfileKey(IP_ROUTING_ENABLED, p)] = exc.getBoolean("ip_routing_enabled")
                    if (exc.has("ip_is_whitelist")) mutable[getProfileKey(IP_IS_WHITELIST, p)] = exc.getBoolean("ip_is_whitelist")
                    if (exc.has("direct_ips_black")) mutable[getProfileKey(DIRECT_IPS_BLACK, p)] = exc.getString("direct_ips_black")
                    if (exc.has("direct_ips_white")) mutable[getProfileKey(DIRECT_IPS_WHITE, p)] = exc.getString("direct_ips_white")
                    if (exc.has("app_routing_all")) mutable[getProfileKey(APP_ROUTING_ALL, p)] = exc.getBoolean("app_routing_all")
                    if (held("lan_bypass")) mutable[getProfileKey(LAN_BYPASS, p)] = exc.getBoolean("lan_bypass")
                    if (exc.has("dns_override")) mutable[getProfileKey(DNS_OVERRIDE, p)] = exc.getString("dns_override")
                    // B5b: the choice goes with the rules; a file from before it holds none and leaves the profile's
                    if (exc.has("routing_own")) {
                        if (exc.getBoolean("routing_own")) mutable[getProfileKey(ROUTING_OWN, p)] = true else mutable.remove(getProfileKey(ROUTING_OWN, p))
                    }
                    // and its own black list as classic's switch left it: the list's domains out where THAT file's list was
                    // on — one that was off never copied them, and what it holds of them is the user's own (the verify's V1)
                    if (fileCopiedRuList(exc, older)) ruListOutOfOwnDomains(mutable, p, RuDomains.of(appContext).toSet())
                }
                if (includeSettings && root.has("settings")) {
                    val s = root.getJSONObject("settings")
                    if (s.has("theme_mode")) mutable[THEME_MODE] = s.getString("theme_mode")
                    if (s.has("is_dynamic_color")) mutable[IS_DYNAMIC_COLOR] = s.getBoolean("is_dynamic_color")
                    if (s.has("theme_palette")) mutable[THEME_PALETTE] = s.getString("theme_palette")
                    if (s.has("auto_pause_on_wifi")) {
                        mutable[AUTO_PAUSE_ON_WIFI] = s.getBoolean("auto_pause_on_wifi")
                        wifiSwitchFromFile(mutable, root.optInt("store_schema", 0))
                    }
                    importHomeLayout(s, mutable)
                    if (s.has("selected_fingerprint")) mutable[getProfileKey(SELECTED_FINGERPRINT, p)] = s.getString("selected_fingerprint")
                    if (s.has("selected_turn_subnet")) mutable[getProfileKey(SELECTED_TURN_SUBNET, p)] = s.getString("selected_turn_subnet")
                    if (s.has("turn_subnet_ip_limit")) mutable[getProfileKey(TURN_SUBNET_IP_LIMIT, p)] = s.getString("turn_subnet_ip_limit")
                }
            }
            true
        }.getOrDefault(false)
    }
}

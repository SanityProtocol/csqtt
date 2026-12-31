package com.csqtt.client

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.location.LocationManager
import android.net.wifi.WifiManager
import androidx.core.content.ContextCompat
import androidx.core.location.LocationManagerCompat

/**
 * Which Wi-Fi networks pause the tunnel (B5f2, M-52…M-54; P3 B6a-2, §1.7's two lists): «Автопауза при Wi-Fi» is the switch,
 * «Пауза в этих сетях» and «Без паузы в этих сетях» name networks, «Неизвестные сети» says what any other one gets. A name
 * needs precise location, and Android does not give it without: a name it does not give never pauses where the name would
 * decide (M-54), so a background start or location turned off leaves the VPN on, never off on a network the user excluded.
 */
internal enum class WifiUnknown(val stored: String) {
    /** A new network is asked about once — «Пауза здесь» / «Без паузы» / «Не сейчас» —, the VPN working until answered. */
    Ask("ask"),
    Pause("pause"),
    NoPause("no_pause");

    companion object {
        /** A store that holds none: «Спрашивать» (the operator, 2026-12-11, Q1). */
        fun fromStored(value: String?): WifiUnknown = entries.firstOrNull { it.stored == value } ?: Ask
    }
}

/** The rules as stored: a network is in one list at most (every writer moves it out of the other). */
internal data class WifiRules(
    val enabled: Boolean = false,
    val pause: Set<String> = emptySet(),
    val noPause: Set<String> = emptySet(),
    val unknown: WifiUnknown = WifiUnknown.Ask,
) {
    /**
     * Names are read, and location used, only where a name decides something: to ask, or to tell a listed network from the
     * rest. «Пауза» with nothing in «без паузы» pauses on any Wi-Fi without one — 2.5.3's and B5f2's «В любой» (F2).
     */
    val needsNames: Boolean
        get() = enabled && when (unknown) {
            WifiUnknown.Ask -> true
            WifiUnknown.Pause -> noPause.isNotEmpty()
            WifiUnknown.NoPause -> pause.isNotEmpty()
        }
}

internal enum class WifiDecision { NONE, PAUSE, STAY, NAME_UNKNOWN }

/** [name]: the network's name as Android gave it, null when it gave none (no location, a background start). */
internal fun wifiDecision(rules: WifiRules, onWifi: Boolean, name: String?): WifiDecision = when {
    !rules.enabled || !onWifi -> WifiDecision.NONE
    !rules.needsNames -> if (rules.unknown == WifiUnknown.Pause) WifiDecision.PAUSE else WifiDecision.STAY
    // M-54, F1: a name that would decide and is not given never pauses
    name == null -> WifiDecision.NAME_UNKNOWN
    name in rules.pause -> WifiDecision.PAUSE
    name in rules.noPause -> WifiDecision.STAY
    rules.unknown == WifiUnknown.Pause -> WifiDecision.PAUSE
    // «Без паузы», and «Спрашивать» until the network is answered
    else -> WifiDecision.STAY
}

/** M-51's action from the rule's decision: the service's reconcile and its guards decide through this one function. */
internal fun wifiPauseAction(
    rules: WifiRules, onWifi: Boolean, name: String?, desiredRunning: Boolean, paused: Boolean,
    /** «Раздать VPN» is on: its guests need the VPN on any Wi-Fi. */
    sharing: Boolean = false,
) =
    wifiAutoPauseAction(
        enabled = rules.enabled,
        wifiConnected = !sharing && wifiDecision(rules, onWifi, name) == WifiDecision.PAUSE,
        desiredRunning = desiredRunning,
        paused = paused,
    )

/**
 * The last readable name of each Wi-Fi network: a redacted update keeps it (a network's name never changes while it
 * lives), the network's loss drops it, «В любой» and off drop them all (F2). Not thread-safe: the service holds its lock.
 */
internal class WifiNameCache<N> {
    private val names = HashMap<N, String>()

    /** [name] null: Android redacted it this time — the name read before stays. */
    fun seen(network: N, name: String?) {
        if (name != null) names[network] = name
    }

    fun known(network: N): Boolean = network in names
    fun lost(network: N) { names.remove(network) }
    fun clear() = names.clear()

    /** The name of the Wi-Fi the phone is on: one network at a time in practice; a hand-over keeps the old name meanwhile. */
    fun current(wifiNetworks: Collection<N>): String? = wifiNetworks.firstNotNullOfOrNull { names[it] }
}

/**
 * The question «Новая сеть Wi-Fi «…»»: under «Спрашивать», on a Wi-Fi whose name is known and in neither list, unless
 * «Не сейчас» was answered on this visit ([declinedHere]: the service's mark, kept until the phone leaves the network).
 */
internal fun wifiOffer(rules: WifiRules, onWifi: Boolean, name: String?, declinedHere: Boolean = false): String? =
    name?.takeIf {
        rules.enabled && rules.unknown == WifiUnknown.Ask && onWifi && !declinedHere && it !in rules.pause && it !in rules.noPause
    }

/**
 * The names «Не сейчас» was answered for that still stand (card p3-b6a-settings, the review's F3): the one the phone is on,
 * while it is on it; none off Wi-Fi; all of them while Android gives no name (a moment of a hand-over, a redacted update)
 * — marked by name, so a newer network beside it is asked about.
 */
internal fun declinesKept(declined: Set<String>, onWifi: Boolean, name: String?): Set<String> = when {
    !onWifi -> emptySet()
    name == null -> declined
    else -> declined.filterTo(LinkedHashSet()) { it == name }
}

/** What the service decided, for the screens and its notification (F6); null while no run is on. */
internal data class WifiStatus(
    /** A name decides here ([WifiRules.needsNames]): the app in front reads it again (TunnelService.onAppInFront). */
    val namesNeeded: Boolean = false,
    /** The network the phone is on, where a name decides. */
    val name: String? = null,
    /** A name would decide on this Wi-Fi and Android does not give it: the rules cannot act. */
    val nameUnknown: Boolean = false,
    val offer: String? = null,
)

/**
 * What the service tells of the Wi-Fi (F6). [lasting]: the name has stayed unknown on a Wi-Fi the callback reports for
 * [NameUnknownSettle.SETTLE_MS] ([NameUnknownSettle]) — «имя сети неизвестно» is said of that alone.
 */
internal fun wifiStatusOf(rules: WifiRules, decision: WifiDecision, name: String?, offer: String?, lasting: Boolean) = WifiStatus(
    namesNeeded = rules.needsNames,
    name = name,
    nameUnknown = decision == WifiDecision.NAME_UNKNOWN && lasting,
    offer = offer,
)

/**
 * «Автопауза не действует: имя сети Wi-Fi неизвестно» is a lasting state — no precise location, a start in the background
 * (M-54) — never a moment (the operator's two reports on 2.6.0, 2026-12-03): a Wi-Fi joining is reported before Android
 * gives its name, and a Wi-Fi left can still be Android's default a moment after the callback lost it. The rule's decision
 * is the same at once (an unknown name never pauses); the line is said only once the name has stayed unknown, on a Wi-Fi
 * the callback reports, for [SETTLE_MS]. Not thread-safe: the service calls it under its pause lock.
 */
internal class NameUnknownSettle {
    private var since = 0L

    /**
     * The name is [unknown] now, at [nowMs]: first, whether the line is said; then whether the network is to be asked
     * again in [SETTLE_MS] — the first moment it is unknown, so the line comes even when nothing else changes.
     */
    fun update(unknown: Boolean, nowMs: Long): Pair<Boolean, Boolean> {
        if (!unknown) {
            since = 0L
            return false to false
        }
        if (since == 0L) {
            since = nowMs
            return false to true
        }
        return (nowMs - since >= SETTLE_MS) to false
    }

    companion object {
        const val SETTLE_MS = 4_000L
    }
}

internal object WifiCopy {
    const val NAME_UNKNOWN = "Автопауза не действует: имя сети Wi-Fi неизвестно"
    // the boards' words (F-HomeWifi, F-Notifications)
    fun offer(name: String) = "Новая сеть Wi-Fi: «$name»"
    const val OFFER_QUESTION = "Ставить туннель на паузу в этой сети? Ответ запомнится, больше не спросим."
    const val OFFER_NOTICE = "Ставить туннель на паузу в этой сети?"
    const val ANSWER_PAUSE = "Пауза здесь"
    const val ANSWER_NO_PAUSE = "Без паузы"
}

/** #19's sanitiser: Android's quotes off; its «<unknown ssid>», an empty name and anything multi-line refused. */
internal fun normalizeWifiSsid(raw: String?): String? {
    val value = raw?.trim().orEmpty()
    if (value.isEmpty() || value.any { it == '\n' || it == '\r' || it == '\u0000' }) return null
    if (value.equals("<unknown ssid>", ignoreCase = true)) return null
    val unquoted = if (value.length >= 2 && value.first() == '"' && value.last() == '"') {
        value.substring(1, value.length - 1)
    } else {
        value
    }
    return unquoted.trim().takeIf { it.isNotEmpty() }
}

internal fun decodeWifiSsids(raw: String?): Set<String> =
    raw.orEmpty().lineSequence().mapNotNull(::normalizeWifiSsid).toCollection(linkedSetOf())

internal fun encodeWifiSsids(names: Collection<String>): String =
    names.mapNotNull(::normalizeWifiSsid).distinct().sortedWith(String.CASE_INSENSITIVE_ORDER).joinToString("\n")

/**
 * F4: the service's foreground types at a start. API 34+: special use, with location while a list rule wants it; 29–33
 * an explicit type, since the two-argument call takes every type of the manifest (location included); 26–28: null, the
 * two-argument call (no types, nor a while-in-use rule).
 */
@SuppressLint("InlinedApi") // the constants are compile-time; each is used only on the API level that has it
internal fun foregroundTypes(sdk: Int, wantLocation: Boolean): Int? = when {
    sdk >= 34 -> ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE or
        (if (wantLocation) ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION else 0)
    sdk >= 29 -> if (wantLocation) ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION else 0
    else -> null
}

/** The location type is wanted only while a list rule is on and precise location is granted. */
internal fun wantsLocationType(rules: WifiRules, fineGranted: Boolean): Boolean = rules.needsNames && fineGranted

internal enum class TypeChange { NONE, DROP, TAKE }

/**
 * F4 at a change of the rules: the type is dropped once nothing needs it; it is taken when a list rule comes on while the
 * app is in front (the user's own change, or a start the app made before the rules were read: review F2), never from a
 * re-check in the background.
 */
internal fun foregroundTypeChange(typeActive: Boolean, typeWanted: Boolean, listRuleCameOn: Boolean, appInFront: Boolean) =
    when {
        typeActive && !typeWanted -> TypeChange.DROP
        listRuleCameOn && appInFront -> TypeChange.TAKE
        else -> TypeChange.NONE
    }

internal fun hasFineLocation(context: Context): Boolean =
    ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED

internal fun locationEnabled(context: Context): Boolean = runCatching {
    LocationManagerCompat.isLocationEnabled(context.getSystemService(LocationManager::class.java))
}.getOrDefault(false)

/** The name of the Wi-Fi the phone is on, from Android's Wi-Fi service: precise location granted and turned on. */
@Suppress("DEPRECATION")
internal fun connectedWifiName(context: Context): String? {
    if (!hasFineLocation(context)) return null
    return runCatching {
        normalizeWifiSsid(context.applicationContext.getSystemService(WifiManager::class.java)?.connectionInfo?.ssid)
    }.getOrNull()
}

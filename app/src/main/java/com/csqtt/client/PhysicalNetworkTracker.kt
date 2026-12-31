package com.csqtt.client

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

internal enum class PhysicalNetworkTransition {
    NONE,
    AVAILABLE,
    CHANGED,
    UNAVAILABLE,
}

internal enum class PhysicalNetworkPauseReason {
    AIRPLANE_MODE,
    OFFLINE,

    /** The proxy mode: csqtt's own traffic would go through another app's VPN. */
    OTHER_VPN,

    /** The proxy mode: Android lets csqtt into no network. */
    BLOCKED;

    /** What «Логи» say when the wait for it begins; the two others are said where they are seen. */
    val said: String?
        get() = when (this) {
            AIRPLANE_MODE, OFFLINE -> null
            OTHER_VPN -> "CSQTT идёт через другой VPN. Исключите CSQTT в его настройках"
            BLOCKED -> "Android не пускает CSQTT в сеть. Если в другом VPN включено «Блокировать соединения без VPN», выключите"
        }
}

internal fun physicalNetworkPauseReason(airplaneModeOn: Boolean): PhysicalNetworkPauseReason =
    if (airplaneModeOn) PhysicalNetworkPauseReason.AIRPLANE_MODE else PhysicalNetworkPauseReason.OFFLINE

internal fun isEligiblePhysicalNetwork(
    hasInternet: Boolean,
    notVpn: Boolean,
    wifi: Boolean,
    cellular: Boolean,
): Boolean = hasInternet && notVpn && (wifi || cellular)

internal class PhysicalNetworkTracker<T> {
    private val active = mutableSetOf<T>()
    private val usableState = MutableStateFlow(false)

    /** Why no network counts as usable now, whatever [active] holds; null in the VPN mode, always. */
    @get:Synchronized
    var held: PhysicalNetworkPauseReason? = null
        private set

    /** Whether a usable network exists, written under the same lock as the set: never a stale value last. */
    val usable: StateFlow<Boolean> get() = usableState

    @Synchronized
    fun update(network: T, usable: Boolean): PhysicalNetworkTransition {
        val wasAvailable = hasUsableNetwork()
        val changed = if (usable) active.add(network) else active.remove(network)
        return transition(wasAvailable, changed)
    }

    /** [reason]: the networks do not count until it is null again. */
    @Synchronized
    fun hold(reason: PhysicalNetworkPauseReason?): PhysicalNetworkTransition {
        val wasAvailable = hasUsableNetwork()
        held = reason
        return transition(wasAvailable, changed = false)
    }

    private fun transition(wasAvailable: Boolean, changed: Boolean): PhysicalNetworkTransition {
        val isAvailable = hasUsableNetwork()
        usableState.value = isAvailable
        return when {
            !wasAvailable && isAvailable -> PhysicalNetworkTransition.AVAILABLE
            wasAvailable && !isAvailable -> PhysicalNetworkTransition.UNAVAILABLE
            changed && wasAvailable && isAvailable -> PhysicalNetworkTransition.CHANGED
            else -> PhysicalNetworkTransition.NONE
        }
    }

    @Synchronized
    fun clear() {
        active.clear()
        held = null
        usableState.value = false
    }

    @Synchronized
    fun hasUsableNetwork(): Boolean = held == null && active.isNotEmpty()

    @Synchronized
    fun isUsable(network: T): Boolean = network in active

}

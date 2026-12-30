package com.csqtt.client

import java.security.SecureRandom

/**
 * «Только прокси» as a run takes it (card p3-proxy-run): in place of the phone's VPN interface the core opens a SOCKS5 port on
 * 127.0.0.1, and another app holds the phone's VPN. Null wherever a run or a store names it: the VPN mode. One for the phone,
 * not for a profile.
 */
data class ProxyAccess(val port: Int, val password: String) {
    /** Never the password: a record of a run may reach a log line. */
    override fun toString(): String = "ProxyAccess(port=$port)"
}

internal object ProxyMode {
    /** C-S-Q-T-T on a phone's keypad. */
    const val PORT = 27788
    val PORTS = 1024..65535
    private const val PASSWORD_LENGTH = 16
    private const val PASSWORD_LETTERS = "ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnpqrstuvwxyz23456789"

    fun newPassword(random: SecureRandom = SecureRandom()): String =
        String(CharArray(PASSWORD_LENGTH) { PASSWORD_LETTERS[random.nextInt(PASSWORD_LETTERS.length)] })

    /** The line sent where the VPN mode builds its interface: the first opens the port, a later one brings the DNS as it is then. */
    fun command(port: Int, resolvers: List<String>): String = "PROXY|$port|${resolvers.joinToString(",")}"

    /** Whom the core asks for names: as for «Раздать VPN»'s guests, only resolvers that are reached through the tunnel. */
    fun resolvers(clientIp: String, serverDns: String, serverRule: ServerRoutingRule?, settings: VpnSettings): List<String> =
        VpnPlan.guestResolvers(
            VpnPlan.of(sdk = 0, ownPackage = "", clientIp = clientIp, serverDns = serverDns, serverRule = serverRule, settings = settings, installed = { false }),
            serverDns,
        )

    /**
     * The one place where a run's front end is started, rebuilt or asked for again. [next]: a VPN run is on its way to the
     * proxy mode. Its interface may be gone to the other app already, and asking for it back would take that app's VPN.
     * [configured]: this core has its config; told with one kept from the core before, it would open its port with no address in the tunnel.
     */
    inline fun open(run: ProxyAccess?, next: Boolean, configured: Boolean, tellCore: (ProxyAccess) -> Unit, startVpn: () -> Unit) = when {
        run != null -> if (configured) tellCore(run) else Unit
        next -> Unit
        else -> startVpn()
    }

    /**
     * A core that starts while the run waits for [OwnNetwork]: it was not there when the wait began, and that network works, so it
     * would go to it. A wait that ends meanwhile may have ended before this pause was said: then the core goes on at once.
     */
    fun startPaused(waits: () -> Boolean, gate: NetworkPauseGate, tell: (String) -> Unit) {
        if (!waits()) return
        gate.pause()
        tell("PAUSE")
        if (waits()) return
        gate.resume()
        tell("RESUME")
    }

    /** Android's VPN question. [ask] takes the VPN from the app that holds it, so it is not called at all for a proxy. */
    inline fun <T> vpnQuestion(proxy: Boolean, ask: () -> T?): T? = if (proxy) null else ask()
}

/**
 * csqtt's own way to the internet, as Android gives it to this app: in the proxy mode another app's VPN there counts as no
 * network (the streams would go into themselves, or die with that VPN's last server), and so does a network Android blocks.
 */
internal class OwnNetwork {
    private var vpn = false
    private var blocked = false

    /** Why the run waits, null when it need not. */
    val waitsFor: PhysicalNetworkPauseReason?
        @Synchronized get() = when {
            vpn -> PhysicalNetworkPauseReason.OTHER_VPN
            blocked -> PhysicalNetworkPauseReason.BLOCKED
            else -> null
        }

    @Synchronized fun sees(vpn: Boolean) { this.vpn = vpn }

    @Synchronized fun blocks(blocked: Boolean) { this.blocked = blocked }

    @Synchronized fun lost() {
        vpn = false
        blocked = false
    }
}

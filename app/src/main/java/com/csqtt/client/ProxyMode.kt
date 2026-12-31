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

/**
 * What another app has to be told after a stop's button or «Новый пароль»: [access] is what the port opens with from then on. In
 * memory only; over once that app logs in with it.
 */
internal data class ProxyNews(val access: ProxyAccess, val port: Boolean)

/** The line under «Подключено» of a proxy run no other app has logged in to yet. */
internal sealed interface ProxyNote {
    data object Waits : ProxyNote
    data class NewPort(val port: Int) : ProxyNote
    data object NewPassword : ProxyNote
}

/**
 * What a run that stands behind another VPN asks for, in place of «Ожидание сети»: the phone has a network, only the other
 * app's settings keep csqtt out of it (the operator, 2026-12-30). [word]: the state's large line on «Главная» and the
 * notification's title; [short]: the same where one short line is all there is: the widget, the tile, a server's card.
 */
internal enum class ProxyWait(val word: String, val short: String, val text: String, val how: String) {
    OtherVpn(
        "Исключите CSQTT из другого VPN", "Исключите из VPN",
        "Сейчас CSQTT идёт через него и не может подключиться. Когда исключите, подключится сам.", "Как исключить",
    ),
    Blocked(
        "Выключите «Блокировать соединения без VPN»", "Настройте VPN",
        "Из-за этой настройки Android не пускает CSQTT в сеть. Когда выключите, подключится сам.", "Как настроить",
    );

    companion object {
        /** Null: [state] waits for nothing of the other app's. [reason]: [TunnelManager.waitSaid], set by a proxy run alone. */
        fun of(state: ConnectionState, reason: PhysicalNetworkPauseReason?): ProxyWait? = when {
            state !is ConnectionState.WaitingForNetwork -> null
            reason == PhysicalNetworkPauseReason.OTHER_VPN -> OtherVpn
            reason == PhysicalNetworkPauseReason.BLOCKED -> Blocked
            else -> null
        }
    }
}

/** The run that is on: its front end, [proxy] null for the phone's VPN. */
internal data class RunFront(val proxy: ProxyAccess?)

internal object ProxyMode {
    const val HOST = "127.0.0.1"
    const val LOGIN = "csqtt"

    /** All four in one line, as other apps take a SOCKS5 server from the clipboard. */
    fun line(access: ProxyAccess): String = "socks5://$LOGIN:${access.password}@$HOST:${access.port}"

    /** The port a stop offers in place of [port]. */
    fun nextPort(port: Int): Int = if (port in PORTS.first until PORTS.last) port + 1 else PORT

    fun note(state: ConnectionState, front: RunFront?, client: Boolean, news: ProxyNews?): ProxyNote? {
        val run = front?.proxy
        return when {
            run == null || client || state !is ConnectionState.Connected -> null
            news?.access != run -> ProxyNote.Waits
            news.port -> ProxyNote.NewPort(run.port)
            else -> ProxyNote.NewPassword
        }
    }

    /** Stores another [port], or with none a new password, and keeps what the other app has to be told. */
    suspend fun change(store: SettingsStore, port: Int? = null) {
        if (port != null) store.saveProxyPort(port) else store.saveNewProxyPassword()
        TunnelManager.proxyNews.value = store.proxyAccess()?.let { ProxyNews(it, port = port != null) }
    }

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

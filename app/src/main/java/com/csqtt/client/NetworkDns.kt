package com.csqtt.client

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import java.net.InetAddress

/**
 * «С сервера» on a network that lets nothing out to the server (card p3-dns-question): the core asks through the DNS of the
 * network under the VPN, and only Android knows its addresses.
 */
internal object NetworkDns {
    /** One network as Android shows it: the system's default one or not, the phone's own or a VPN, Wi-Fi or mobile, its DNS. */
    data class Seen(val default: Boolean, val own: Boolean, val wifi: Boolean, val dns: List<InetAddress>)

    /**
     * The DNS addresses the core is given, null when there are none: the system's own network's, or under a VPN those of the
     * network it most likely runs over — Wi-Fi before mobile, as Android chooses. An address that needs the name of its
     * interface beside it (fe80::) is left out: the core cannot use it.
     */
    fun of(networks: List<Seen>): String? = networks
        .filter { it.own && it.dns.isNotEmpty() }
        .sortedWith(compareByDescending(Seen::default).thenByDescending(Seen::wifi))
        .firstOrNull()
        ?.dns
        ?.filter { !it.isLinkLocalAddress && !it.isLoopbackAddress && !it.isAnyLocalAddress }
        ?.mapNotNull(InetAddress::getHostAddress)
        ?.takeIf { it.isNotEmpty() }
        ?.joinToString(",")

    fun now(context: Context): String? = runCatching {
        val manager = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val default = manager.activeNetwork
        @Suppress("DEPRECATION") // the one call that lists the networks at once, without waiting for a callback
        of(
            manager.allNetworks.mapNotNull { network ->
                val can = manager.getNetworkCapabilities(network) ?: return@mapNotNull null
                val wifi = can.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
                Seen(
                    default = network == default,
                    own = isEligiblePhysicalNetwork(
                        hasInternet = can.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET),
                        notVpn = can.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN),
                        wifi = wifi,
                        cellular = can.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR),
                    ),
                    wifi = wifi,
                    dns = manager.getLinkProperties(network)?.dnsServers.orEmpty(),
                )
            }
        )
    }.getOrNull()
}

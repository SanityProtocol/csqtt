package com.csqtt.client

import android.net.LinkProperties
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import java.net.Inet4Address
import java.security.MessageDigest

/**
 * A cable ends the helper, and on the road no other can be started: in a Wi-Fi network where one was started before csqtt starts
 * it again by itself, so that the next drive finds the way ready.
 *
 * [lacks]: the joined Wi-Fi while a helper is missing and one may be started; [waits]: how long that has to last. [start]: whether
 * one came. Where none did, it is tried again only as the phone joins a network anew; one that came and is gone, as the cable was
 * pulled out, is followed by another.
 */
internal suspend fun <N : Any> bringHelperBack(lacks: Flow<N?>, waits: () -> Long, known: suspend (N) -> Boolean, start: suspend () -> Boolean) {
    var tried: N? = null
    while (true) {
        val here = lacks.first { it != null && it != tried }
        if (withTimeoutOrNull(waits()) { lacks.first { it != here }; true } != null) continue
        tried = here.takeUnless { known(here!!) && start() }
    }
}

/**
 * What tells one Wi-Fi network from another where csqtt may not know its name: its router. Two networks may look the same: then
 * Android asks about the debugging in the other one, and csqtt starts nothing by itself there again.
 */
internal fun wifiMark(routers: List<String>, dhcp: String?, domains: String?): String? {
    if (routers.isEmpty()) return null
    val text = (routers.sorted() + dhcp.orEmpty() + domains.orEmpty()).joinToString("\n")
    return MessageDigest.getInstance("SHA-256").digest(text.toByteArray()).take(12).joinToString("") { "%02x".format(it) }
}

internal fun wifiMark(link: LinkProperties): String? = wifiMark(
    link.routes.filter { it.isDefaultRoute }.mapNotNull { (it.gateway as? Inet4Address)?.hostAddress },
    link.dhcpServerAddress?.hostAddress, link.domains,
)

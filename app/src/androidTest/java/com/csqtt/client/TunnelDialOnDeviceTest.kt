package com.csqtt.client

import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.net.InetAddress
import java.net.ServerSocket
import java.net.URL
import java.util.Collections
import kotlin.concurrent.thread

/**
 * Card p3-ssh-via-vpn: the phone's own HTTPS client on the core's one-connection port, which the JVM's client in
 * TunnelDialTest says nothing about: one CONNECT with the server's name, unresolved by the phone, TLS with that name right
 * after the 200, and no second connection when it fails.
 */
@RunWith(AndroidJUnit4::class)
class TunnelDialOnDeviceTest {
    private val dialler = TunnelDial.dialler

    @After
    fun back() {
        TunnelDial.dialler = dialler
        TunnelDial.forget()
    }

    @Test
    fun thePhonesHttpsClientTakesTheCoresPort() {
        val seen = Collections.synchronizedList(mutableListOf<String>())
        val door = ServerSocket(0, 5, InetAddress.getByName("127.0.0.1"))
        thread(isDaemon = true) {
            runCatching {
                while (true) door.accept().use { app ->
                    val input = app.getInputStream()
                    val head = StringBuilder()
                    while (!head.endsWith("\r\n\r\n")) head.append(input.read().toChar())
                    app.getOutputStream().write("HTTP/1.1 200 OK\r\n\r\n".toByteArray())
                    val hello = ByteArray(2048).let { it.copyOf(input.read(it)) }
                    val name = String(hello, Charsets.ISO_8859_1).contains("panel.fixture.invalid")
                    seen += head.lines().first() + " | " + (if (hello[0].toInt() == 0x16) "TLS" else "?") + (if (name) " with its name" else "")
                }
            }
        }
        TunnelDial.dialler = { _, _ -> Dialled.Open("203.0.113.7", door.localPort) }
        // (the direct try after it finds no such name)
        val failed = runCatching { TunnelDial.connect(URL("https://panel.fixture.invalid:8443/json"), TunnelDial.PANEL) { connectTimeout = 5_000; readTimeout = 5_000 } }
        assertTrue(failed.isFailure)
        door.close()
        assertEquals(listOf("CONNECT panel.fixture.invalid:8443 HTTP/1.1 | TLS with its name"), seen)
    }
}

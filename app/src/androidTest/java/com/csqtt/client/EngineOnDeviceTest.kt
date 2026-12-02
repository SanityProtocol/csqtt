package com.csqtt.client

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.csqtt.deploy.bundle.Bundle
import com.csqtt.deploy.ssh.HostKeyPins
import com.csqtt.deploy.ssh.LoginKey
import com.csqtt.deploy.ssh.SshAuth
import com.csqtt.deploy.ssh.SshError
import com.csqtt.deploy.ssh.SshFailure
import com.csqtt.deploy.ssh.SshSession
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith

/**
 * deploy v3's engine is pure JVM, and until P3 B4a only deploy-cli ran it. On a phone it needs things of the app's
 * build that no JVM test sees: the bundle's scripts packed into the APK as Java resources, a private key read by the
 * providers the phone has, and an SSH client that can be made at all and whose refusal comes back as the engine's own
 * kind. It does NOT hold EngineChecker's provider swap: on the bench's Android 16 it passes without it. The key
 * exchange and the sign-in need a server and are not covered here.
 */
@RunWith(AndroidJUnit4::class)
class EngineOnDeviceTest {
    private val noPins = object : HostKeyPins {
        override fun pinned(host: String, port: Int): String? = null
        override fun pin(host: String, port: Int, fingerprint: String) = Unit
    }

    @Test
    fun theBundleIsInTheApk() {
        for (name in Bundle.FILES) assertTrue(name, Bundle.bytes(name).isNotEmpty())
        assertTrue(String(Bundle.bytes("inspect.sh")).contains("CSQTT_"))
    }

    @Test
    fun anEd25519KeyIsReadAndAClientIsMade() {
        EngineChecker.fullBouncyCastle()
        val key = LoginKey.generate()
        assertNotNull(SshSession.loadKey(SshAuth.Key(key.privateKey)).public)
        // nothing listens there: the client is made, connects, and the refusal comes back as the engine's own kind
        val access = VpsAccess(host = "127.0.0.1", sshPort = "9", login = "root", byKey = true, privateKey = key.privateKey)
        try {
            EngineChecker.check(access, noPins, { _, _ -> }, { })
            fail("nothing listens on 127.0.0.1:9")
        } catch (error: SshError) {
            assertEquals(error.detail, SshFailure.REFUSED, error.kind)
        }
    }
}

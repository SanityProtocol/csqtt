package com.csqtt.client

import android.content.Context
import com.csqtt.deploy.ssh.HostKeyPins
import com.csqtt.deploy.ssh.HostKeys

/**
 * The SSH host keys trusted on first use, by host and port: the engine's pins (P3 B4a), kept where the 2.5 app kept
 * them and in its format (`host:port` → `SHA256:` + unpadded base64 of the key's blob), so the keys an earlier app
 * pinned carry over. The engine pins a first key and refuses another; only the user's «Доверять новому ключу» writes
 * the key that was shown over a pinned one (DeployOwner.trustKey). A VPS deleted from the app keeps its pin: a
 * reinstalled box at the same address then asks, which is right.
 */
internal class SshHostKeyStore(context: Context) : HostKeyPins {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    override fun pinned(host: String, port: Int): String? = prefs.getString(HostKeys.entry(host, port), null)

    override fun pin(host: String, port: Int, fingerprint: String) {
        prefs.edit().putString(HostKeys.entry(host, port), fingerprint).apply()
    }

    private companion object {
        const val PREFS_NAME = "ssh_known_hosts"
    }
}

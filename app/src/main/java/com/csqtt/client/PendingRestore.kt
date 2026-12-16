package com.csqtt.client

import android.content.Context
import androidx.annotation.VisibleForTesting
import java.util.UUID

/**
 * The full copy waiting for «Заменить» (P3 B6a-3, U4): the restore's question is a route of the shell that carries an id,
 * and the file is kept here, in the app's private storage, so the question is still there after a process death — never
 * in the saved state, since a file may hold the servers' passwords. Kept encrypted with this phone's key: the store keeps
 * those passwords encrypted, and a plain copy here would be the one on the phone. One file waits at a time (PendingLink's
 * way); a fresh start of the app drops it (MainActivity).
 */
internal object PendingRestore {
    private const val PREFS = "pending_restore"
    private const val ID = "id"
    private const val DATA = "data"

    @Volatile
    private var held: Pair<String, String>? = null

    /** Keeps [json] and gives the id its question is opened with. */
    fun put(context: Context, json: String): String {
        val id = UUID.randomUUID().toString()
        held = id to json
        prefs(context).edit().putString(ID, id).putString(DATA, SecureStringStore(context).encrypt(json)).apply()
        return id
    }

    /** The file [id] names, or null: answered, replaced by a newer one, never kept, or no longer readable. */
    fun get(context: Context, id: String): String? {
        held?.let { (heldId, json) -> return json.takeIf { heldId == id } }
        val stored = prefs(context)
        if (stored.getString(ID, null) != id) return null
        val json = SecureStringStore(context).decrypt(stored.getString(DATA, null)) ?: return null
        held = id to json
        return json
    }

    /** The question [id] is answered. A newer file that took its place stays. */
    fun clear(context: Context, id: String) {
        if (held?.first == id) held = null
        val stored = prefs(context)
        if (stored.getString(ID, null) == id) stored.edit().clear().apply()
    }

    /** No question stands (a fresh start of the app): whatever file was kept for one goes. */
    fun drop(context: Context) {
        held = null
        prefs(context).edit().clear().apply()
    }

    /** What a new process starts with: nothing in memory. For the test of the question outliving its process. */
    @VisibleForTesting
    fun forget() {
        held = null
    }

    private fun prefs(context: Context) = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
}

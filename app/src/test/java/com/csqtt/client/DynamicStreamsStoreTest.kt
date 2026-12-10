package com.csqtt.client

import androidx.datastore.preferences.core.intPreferencesKey
import com.csqtt.client.Store253Snapshots.load
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Card p3-dynamic-streams: a backup written before the store's step 17 gets the step on its way in — «Потоки» at 20
 * becomes «Динамически» (0), any other count stays — and one written after it keeps what it holds, 20 too.
 */
class DynamicStreamsStoreTest {
    private fun backup(schema: Int) = JSONObject()
        .put("format", StoreBackup.FORMAT).put("version", StoreBackup.VERSION).put("store_schema", schema)
        .put("profiles", JSONArray()
            .put(JSONObject().put("index", 0).put("peer", "203.0.113.1").put("workers_per_hash", 20))
            .put(JSONObject().put("index", 1).put("peer", "203.0.113.2").put("workers_per_hash", 30))
            .put(JSONObject().put("index", 2).put("peer", "203.0.113.3").put("vk_auth_mode", "account").put("vk_hash_mode", "manual")))
        .put("vps", JSONArray()).put("settings", JSONObject()).toString()

    private fun restored(schema: Int) = load("""{"strings": {}}""").also { StoreBackup.restore(it, backup(schema), { x -> x }, { x -> x }) }

    @Test
    fun `a backup from before step 17 moves 20 to «Динамически», and a later one keeps it`() {
        val old = restored(16)
        assertEquals(0, old[intPreferencesKey("workers_per_hash")])
        assertEquals(30, old[intPreferencesKey("workers_per_hash_1")])
        assertEquals("«По ссылкам» with no count held: the 3 it ran", 3, old[intPreferencesKey("streams_per_hash_2")])
        val now = restored(SettingsStore.STORE_SCHEMA)
        assertEquals("this build's own file keeps a count as it is held", 20, now[intPreferencesKey("workers_per_hash")])
        assertEquals(30, now[intPreferencesKey("workers_per_hash_1")])
        assertNull(now[intPreferencesKey("streams_per_hash_2")])
    }
}

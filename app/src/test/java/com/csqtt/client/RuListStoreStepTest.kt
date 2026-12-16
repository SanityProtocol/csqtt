package com.csqtt.client

import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import com.csqtt.client.Store253Snapshots.asMap
import com.csqtt.client.Store253Snapshots.load
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.File

/**
 * P3 B5a, store step 16 (plan §0 item 21): «Список RU доменов» is a flag, ON when not held, and its domains — which
 * classic's switch copied into the profile's own black list — come back out of it; «RU-зоны» goes. And the step's
 * restore lines: an older backup gets the same cleanup, an older settings file's `false` reads as not held.
 */
class RuListStoreStepTest {
    private val ru = setOf("yandex.ru", "vk.com", "sberbank.ru")
    private fun s(name: String) = stringPreferencesKey(name)
    private fun b(name: String) = booleanPreferencesKey(name)

    @Test
    fun `step 16 takes the list's domains out where the list is on and leaves every other list as it was`() {
        val prefs = load(
            """{"strings": {"peer": "203.0.113.1", "direct_domains_black": "mine.example,yandex.ru,vk.com,sberbank.ru",
                            "peer_2": "203.0.113.2", "direct_domains_black_2": "yandex.ru,own.example",
                            "peer_3": "203.0.113.3", "direct_domains_black_3": "a.example, b.example",
                            "peer_4": "203.0.113.4", "direct_domains_4": "yandex.ru,x.example",
                            "peer_5": "203.0.113.5"},
                "ints": {"store_schema_version": 15},
                "booleans": {"template_domains_enabled": true, "template_domains_enabled_2": false,
                             "template_domains_enabled_3": true, "template_domains_enabled_4": true,
                             "exclude_ru_zones_enabled_5": true, "exclude_ru_zones_enabled": false}}""",
        )
        val before = asMap(prefs)
        SettingsStore.migrateStore(prefs, ru)
        // the list on: its domains out, the user's own kept in their order
        assertEquals("mine.example", prefs[s("direct_domains_black")])
        // the list off: classic's switch had taken its domains out already — the list is the user's, byte for byte
        assertEquals("yandex.ru,own.example", prefs[s("direct_domains_black_2")])
        // nothing of the list in it: not even rewritten
        assertEquals("a.example, b.example", prefs[s("direct_domains_black_3")])
        // the legacy key a profile still held its list under: read, cleaned, kept under the key that is read now
        assertEquals("x.example", prefs[s("direct_domains_black_4")])
        assertNull(prefs[s("direct_domains_4")])
        // «RU-зоны» goes from every profile; LAN bypass and the list's flag are not written (absent reads ON)
        assertNull(prefs[b("exclude_ru_zones_enabled_5")])
        assertNull(prefs[b("exclude_ru_zones_enabled")])
        assertNull(prefs[b("lan_bypass")])
        assertEquals(before["template_domains_enabled_2"], prefs[b("template_domains_enabled_2")])
        assertTrue("step 16 is in the store's steps", SettingsStore.STORE_SCHEMA >= 16)
    }

    @Test
    fun `a fresh install and a store past the step are left as they are`() {
        val fresh = load("""{"strings": {}}""").also { SettingsStore.migrateStore(it, ru) }
        // the earlier steps settle profile 0's ways; this one writes nothing of the routes
        val routes = listOf("lan_bypass", "template_domains_enabled", "direct_domains_black", "exclude_ru_zones_enabled")
        assertEquals(emptyList<String>(), asMap(fresh).keys.filter { key -> routes.any(key::startsWith) })
        val later = load(
            """{"strings": {"direct_domains_black": "yandex.ru"}, "ints": {"store_schema_version": ${SettingsStore.STORE_SCHEMA}},
                "booleans": {"template_domains_enabled": true}}""",
        )
        val before = asMap(later)
        SettingsStore.migrateStore(later, ru)
        assertEquals(before, asMap(later))
    }

    private fun backup(schema: Int) = JSONObject()
        .put("format", StoreBackup.FORMAT).put("version", StoreBackup.VERSION).put("store_schema", schema)
        .put("profiles", JSONArray().put(
            JSONObject().put("index", 0).put("peer", "203.0.113.1").put("template_domains_enabled", true)
                .put("direct_domains_black", "mine.example,yandex.ru").put("exclude_ru_zones_enabled", true),
        ))
        .put("vps", JSONArray()).put("settings", JSONObject()).toString()

    @Test
    fun `a backup from before the step gets its rule and cannot turn the RU zones on`() {
        val old = load("""{"strings": {}}""").also { StoreBackup.restore(it, backup(15), { x -> x }, { x -> x }, ru) }
        assertEquals("mine.example", old[s("direct_domains_black")])
        assertNull("no screen shows «RU-зоны»: a file cannot turn them on", old[b("exclude_ru_zones_enabled")])
        assertEquals(true, old[b("template_domains_enabled")])
        // a file of this step holds the user's own list already
        val now = load("""{"strings": {}}""").also { StoreBackup.restore(it, backup(16), { x -> x }, { x -> x }, ru) }
        assertEquals("mine.example,yandex.ru", now[s("direct_domains_black")])
    }

    @Test
    fun `a settings file from before the step holds no false of the two, and a later one does`() {
        val old = JSONObject("""{"lan_bypass": false, "template_domains_enabled": false, "dns_override": ""}""")
        // the old export wrote false for what it did not hold: the profile keeps what it has (a user's own «off» too)
        assertEquals(false, SettingsStore.fileHolds(old, "lan_bypass", older = true))
        assertEquals(false, SettingsStore.fileHolds(old, "template_domains_enabled", older = true))
        // a true it held is taken; a file of this step's says what it means
        assertEquals(true, SettingsStore.fileHolds(JSONObject("""{"lan_bypass": true}"""), "lan_bypass", older = true))
        assertEquals(true, SettingsStore.fileHolds(old, "lan_bypass", older = false))
        // a 2.5.3 file without the key holds nothing either way
        assertEquals(false, SettingsStore.fileHolds(JSONObject("{}"), "lan_bypass", older = true))
    }

    @Test
    fun `an older settings file's own list is cleaned only where that file's switch had copied the list`() {
        // the verify's V1: a file whose switch was off never copied the list — what it holds of it is the user's own
        val off = JSONObject("""{"template_domains_enabled": false, "direct_domains_black": "vk.com,mine.example"}""")
        val on = JSONObject("""{"template_domains_enabled": true, "direct_domains_black": "vk.com,mine.example"}""")
        assertEquals(false, SettingsStore.fileCopiedRuList(off, older = true))
        assertEquals(true, SettingsStore.fileCopiedRuList(on, older = true))
        assertEquals(false, SettingsStore.fileCopiedRuList(on, older = false))
        assertEquals(false, SettingsStore.fileCopiedRuList(JSONObject("""{"direct_domains_black": "vk.com"}"""), older = true))
    }
}

/**
 * «Открыть на GitHub» opens the fork's root `domains.txt`, which the core embeds; the app reads its own copy. The page
 * shows the list the app has only while the two are one file, byte for byte (plan §0 item 21).
 */
class RuListFilesAreOneTest {
    @Test
    fun `the app's list is the root one, byte for byte`() {
        val app = File("src/main/assets/domains.txt")
        val root = File("../domains.txt")
        assertEquals("the test runs from the app module: ${app.absolutePath}", true, app.isFile && root.isFile)
        assertEquals(root.readBytes().toList(), app.readBytes().toList())
        // the screens count it as the core does (sni.rs TEMPLATE_DOMAINS_SET): each line that is not empty or a comment
        val text = app.readText()
        val lines = text.lines().map(String::trim).filter { it.isNotEmpty() && !it.startsWith("#") }.distinct()
        assertEquals(lines, RuDomains.entriesOf(text))
        // two of them are whole zones (.yandex, .psk), which a profile's own list cannot hold: classic's switch copied
        // the rest, and those are what store step 16 takes back out
        assertEquals(lines.filter { it.contains('.') }, RuDomains.copiedOf(text))
    }
}

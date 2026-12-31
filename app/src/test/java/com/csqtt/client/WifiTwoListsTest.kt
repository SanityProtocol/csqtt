package com.csqtt.client

import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.mutablePreferencesOf
import androidx.datastore.preferences.core.stringPreferencesKey
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Wi-Fi's two lists (P3 B6a-2, §1.7): «Пауза в этих сетях», «Без паузы в этих сетях» and «Неизвестные сети»; the question
 * under «Спрашивать»; its answers; store step 18 from B5f2's three rules, every network decided as before.
 */
class WifiTwoListsTest {
    private fun rules(unknown: WifiUnknown, pause: Set<String> = emptySet(), noPause: Set<String> = emptySet(), enabled: Boolean = true) =
        WifiRules(enabled, pause, noPause, unknown)

    @Test
    fun `a listed network goes by its list, any other by «Неизвестные сети»`() {
        for (unknown in WifiUnknown.entries) {
            val r = rules(unknown, pause = setOf("Дом"), noPause = setOf("Офис"))
            assertEquals(WifiDecision.PAUSE, wifiDecision(r, onWifi = true, name = "Дом"))
            assertEquals(WifiDecision.STAY, wifiDecision(r, onWifi = true, name = "Офис"))
            assertEquals(WifiDecision.NAME_UNKNOWN, wifiDecision(r, onWifi = true, name = null))
        }
        assertEquals(WifiDecision.PAUSE, wifiDecision(rules(WifiUnknown.Pause, noPause = setOf("Офис")), onWifi = true, name = "Кафе"))
        assertEquals(WifiDecision.STAY, wifiDecision(rules(WifiUnknown.NoPause, pause = setOf("Дом")), onWifi = true, name = "Кафе"))
        // «Спрашивать»: the VPN works until the network is answered
        assertEquals(WifiDecision.STAY, wifiDecision(rules(WifiUnknown.Ask), onWifi = true, name = "Кафе"))
    }

    @Test
    fun `a name is needed only where it decides — «Пауза» letting nothing through is «В любой», no location`() {
        assertFalse(rules(WifiUnknown.Pause).needsNames)
        assertFalse(rules(WifiUnknown.Pause, pause = setOf("Дом")).needsNames)
        assertEquals(WifiDecision.PAUSE, wifiDecision(rules(WifiUnknown.Pause, pause = setOf("Дом")), onWifi = true, name = null))
        assertTrue(rules(WifiUnknown.Pause, noPause = setOf("Офис")).needsNames)
        assertFalse(rules(WifiUnknown.NoPause, noPause = setOf("Офис")).needsNames)
        assertEquals(WifiDecision.STAY, wifiDecision(rules(WifiUnknown.NoPause), onWifi = true, name = null))
        assertTrue(rules(WifiUnknown.NoPause, pause = setOf("Дом")).needsNames)
        assertTrue(rules(WifiUnknown.Ask).needsNames)
        assertFalse(rules(WifiUnknown.Ask, enabled = false).needsNames)
    }

    @Test
    fun `off, or off Wi-Fi, decides nothing`() {
        for (unknown in WifiUnknown.entries) {
            assertEquals(WifiDecision.NONE, wifiDecision(rules(unknown, enabled = false), onWifi = true, name = "Дом"))
            assertEquals(WifiDecision.NONE, wifiDecision(rules(unknown, pause = setOf("Дом")), onWifi = false, name = "Дом"))
        }
    }

    @Test
    fun `the question is asked under «Спрашивать» alone, of a known network in neither list, unless declined on this visit`() {
        val ask = rules(WifiUnknown.Ask, pause = setOf("Дом"), noPause = setOf("Офис"))
        assertEquals("Кафе", wifiOffer(ask, onWifi = true, name = "Кафе"))
        assertNull(wifiOffer(ask, onWifi = true, name = "Кафе", declinedHere = true))
        assertNull(wifiOffer(ask, onWifi = true, name = "Дом"))
        assertNull(wifiOffer(ask, onWifi = true, name = "Офис"))
        assertNull(wifiOffer(ask, onWifi = true, name = null))
        assertNull(wifiOffer(ask, onWifi = false, name = "Кафе"))
        assertNull(wifiOffer(ask.copy(enabled = false), onWifi = true, name = "Кафе"))
        assertNull(wifiOffer(ask.copy(unknown = WifiUnknown.Pause), onWifi = true, name = "Кафе"))
        assertNull(wifiOffer(ask.copy(unknown = WifiUnknown.NoPause), onWifi = true, name = "Кафе"))
    }

    private fun store(enabled: Boolean? = true): MutablePreferences = mutablePreferencesOf().also { prefs ->
        enabled?.let { prefs[booleanPreferencesKey("auto_pause_on_wifi")] = it }
    }

    @Test
    fun `a network is in one list at most, an answer is taken while the switch is on, a delete takes it out of both`() {
        val prefs = store()
        assertTrue(SettingsStore.putWifi(prefs, "\"Офис\"", pause = true))
        assertEquals(setOf("Офис"), SettingsStore.readWifiRules(prefs).pause)
        assertTrue(SettingsStore.putWifi(prefs, "Офис", pause = false))
        SettingsStore.readWifiRules(prefs).let {
            assertEquals(emptySet<String>(), it.pause)
            assertEquals(setOf("Офис"), it.noPause)
        }
        // and back: «→ пауза» takes it out of «без паузы»
        assertTrue(SettingsStore.putWifi(prefs, "Офис", pause = true))
        SettingsStore.readWifiRules(prefs).let {
            assertEquals(setOf("Офис"), it.pause)
            assertEquals(emptySet<String>(), it.noPause)
        }
        assertTrue(SettingsStore.putWifi(prefs, "Офис", pause = false))
        assertFalse(SettingsStore.putWifi(prefs, "<unknown ssid>", pause = true))
        // an answer of a notice: the user's word about the network, whatever «Неизвестные сети» became meanwhile
        prefs[stringPreferencesKey("wifi_unknown")] = WifiUnknown.Pause.stored
        assertTrue(SettingsStore.answerWifi(prefs, "Кафе", pause = false))
        assertEquals(setOf("Офис", "Кафе"), SettingsStore.readWifiRules(prefs).noPause)
        // the switch turned off since: a late answer changes nothing
        val off = store(enabled = false)
        assertFalse(SettingsStore.answerWifi(off, "Кафе", pause = true))
        assertEquals(WifiRules(), SettingsStore.readWifiRules(off))
        SettingsStore.forgetWifi(prefs, "Кафе")
        assertEquals(setOf("Офис"), SettingsStore.readWifiRules(prefs).noPause)
    }

    @Test
    fun `the networks and «Неизвестные сети» are never in a backup, the switch is (F7)`() {
        val wifiKeys = setOf("wifi_pause_ssids", "wifi_no_pause_ssids", "wifi_unknown")
        assertEquals(wifiKeys, wifiKeys intersect SettingsStore.notBackedUpGlobalKeys)
        assertEquals(emptySet<String>(), wifiKeys intersect SettingsStore.backupGlobalKeys.keys)
        assertTrue("auto_pause_on_wifi" in SettingsStore.backupGlobalKeys.keys)
        assertTrue("connect_after_restart" in SettingsStore.backupGlobalKeys.keys)
        val old = setOf("wifi_network_list_mode", "wifi_network_list_ssids", "wifi_saved_ssids", "wifi_dismissed_ssids")
        assertEquals(emptySet<String>(), old intersect (SettingsStore.notBackedUpGlobalKeys + SettingsStore.backupGlobalKeys.keys))
    }

    /** B5f2's decision, as it was (WifiRules.kt before B6a-2): the oracle step 18 is held to. */
    private fun oldDecision(rule: String?, checked: Set<String>, enabled: Boolean, name: String?): Boolean = when {
        !enabled -> false
        rule != "blacklist" && rule != "whitelist" -> true
        name == null -> false
        else -> (name in checked) == (rule == "blacklist")
    }

    private fun oldStore(rule: String?, checked: Set<String>, saved: Set<String>, enabled: Boolean): MutablePreferences =
        store(enabled).also { prefs ->
            prefs[intPreferencesKey("store_schema_version")] = 17
            rule?.let { prefs[stringPreferencesKey("wifi_network_list_mode")] = it }
            if (checked.isNotEmpty()) prefs[stringPreferencesKey("wifi_network_list_ssids")] = encodeWifiSsids(checked)
            if (saved.isNotEmpty()) prefs[stringPreferencesKey("wifi_saved_ssids")] = encodeWifiSsids(saved)
            prefs[stringPreferencesKey("wifi_dismissed_ssids")] = "Кафе"
        }

    @Test
    fun `step 18 decides every known network as the rule did, and takes the old keys out`() {
        val grid = listOf(emptySet(), setOf("Дом"), setOf("Дом", "Офис"))
        for (rule in listOf(null, "all", "blacklist", "whitelist")) for (checked in grid) for (enabled in listOf(true, false)) {
            val saved = checked + "Дача"
            val prefs = oldStore(rule, checked, saved, enabled)
            SettingsStore.migrateStore(prefs)
            val now = SettingsStore.readWifiRules(prefs)
            for (name in listOf("Дом", "Офис", "Дача", "Чужая")) {
                assertEquals(
                    "$rule $checked $enabled $name",
                    oldDecision(rule, checked, enabled, name),
                    wifiDecision(now, onWifi = true, name = name) == WifiDecision.PAUSE,
                )
            }
            // a name Android does not give: no pause where one would decide; and where nothing tells networks apart now
            // («Кроме отмеченных» with none checked), every Wi-Fi pauses, as the rule said of any named one
            val unknownPauses = wifiDecision(now, onWifi = true, name = null) == WifiDecision.PAUSE
            val expected = enabled && (rule != "blacklist" && rule != "whitelist" || rule == "whitelist" && checked.isEmpty())
            assertEquals("$rule $checked $enabled: an unknown name", expected, unknownPauses)
            for (key in listOf("wifi_network_list_mode", "wifi_network_list_ssids", "wifi_saved_ssids", "wifi_dismissed_ssids")) {
                assertNull(key, prefs[stringPreferencesKey(key)])
            }
            assertEquals(18, prefs[intPreferencesKey("store_schema_version")])
        }
    }

    @Test
    fun `step 18 moves each rule's networks into the list that decides them the same`() {
        val only = oldStore("blacklist", setOf("Дом"), setOf("Дом", "Дача"), enabled = true).also(SettingsStore::migrateStore)
        assertEquals(rules(WifiUnknown.NoPause, pause = setOf("Дом"), noPause = setOf("Дача")), SettingsStore.readWifiRules(only))
        val except = oldStore("whitelist", setOf("Офис"), setOf("Офис", "Дача"), enabled = true).also(SettingsStore::migrateStore)
        assertEquals(rules(WifiUnknown.Pause, pause = setOf("Дача"), noPause = setOf("Офис")), SettingsStore.readWifiRules(except))
        // «В любой»: its checked networks pause as before, the ones it only kept decided nothing and go
        val any = oldStore("all", setOf("Дом"), setOf("Дом", "Дача"), enabled = true).also(SettingsStore::migrateStore)
        assertEquals(rules(WifiUnknown.Pause, pause = setOf("Дом")), SettingsStore.readWifiRules(any))
    }

    @Test
    fun `the sanitiser takes Android's quotes off and refuses what is not a name, and a list is stored sorted and clean`() {
        assertEquals("Дом", normalizeWifiSsid("\"Дом\""))
        assertEquals("Дом 5G", normalizeWifiSsid("  \"Дом 5G\"  "))
        // a name Android gives as hex (not UTF-8) is kept as it comes, so it matches itself next time
        assertEquals("d0b4d0bed0bc", normalizeWifiSsid("d0b4d0bed0bc"))
        for (junk in listOf("<unknown ssid>", "\"\"", "   ", null, "Дом\nОфис", "Дом\u0000")) assertNull(normalizeWifiSsid(junk))
        val stored = encodeWifiSsids(listOf("кафе", "\"Дом\"", "Дом", "<unknown ssid>", "Офис"))
        assertEquals("Дом\nкафе\nОфис", stored)
        assertEquals(setOf("Дом", "кафе", "Офис"), decodeWifiSsids(stored))
        assertEquals(emptySet<String>(), decodeWifiSsids(null))
        assertEquals(WifiUnknown.Ask, WifiUnknown.fromStored(null))
        assertEquals(WifiUnknown.Ask, WifiUnknown.fromStored("garbage"))
        assertEquals(WifiUnknown.NoPause, WifiUnknown.fromStored("no_pause"))
        // a name is matched as Android gives it: «дом» is another network than «Дом»
        assertEquals(WifiDecision.STAY, wifiDecision(rules(WifiUnknown.NoPause, pause = setOf("Дом")), onWifi = true, name = "дом"))
    }

    @Test
    fun `«Не сейчас» holds for its network while the phone is on it, by name — a newer network beside it is asked about`() {
        val declined = setOf("Кафе")
        assertEquals(setOf("Кафе"), declinesKept(declined, onWifi = true, name = "Кафе"))
        // a moment with no name (a hand-over, a redacted update) keeps it
        assertEquals(setOf("Кафе"), declinesKept(declined, onWifi = true, name = null))
        // another network: asked about, and «Кафе» is asked again at its next visit
        assertEquals(emptySet<String>(), declinesKept(declined, onWifi = true, name = "Офис"))
        assertEquals(emptySet<String>(), declinesKept(declined, onWifi = false, name = null))
        val ask = rules(WifiUnknown.Ask)
        assertEquals("Офис", wifiOffer(ask, onWifi = true, name = "Офис", declinedHere = "Офис" in declinesKept(declined, true, "Офис")))
    }

    @Test
    fun `a file from before step 18 that turns the pause on keeps «Пауза» where the phone holds no «Неизвестные сети»`() {
        val restored = store(enabled = true).also { SettingsStore.wifiSwitchFromFile(it, fileSchema = 17) }
        assertEquals(WifiUnknown.Pause, SettingsStore.readWifiRules(restored).unknown)
        val held = store(enabled = true).also { it[stringPreferencesKey("wifi_unknown")] = WifiUnknown.Ask.stored }
            .also { SettingsStore.wifiSwitchFromFile(it, fileSchema = 0) }
        assertEquals(WifiUnknown.Ask, SettingsStore.readWifiRules(held).unknown)
        val off = store(enabled = false).also { SettingsStore.wifiSwitchFromFile(it, fileSchema = 0) }
        assertNull(off[stringPreferencesKey("wifi_unknown")])
        // a full copy's way in: the switch is a backed-up setting, the phone's «Неизвестные сети» is not
        fun file(schema: Int?) = """{"format": "${StoreBackup.FORMAT}", "version": ${StoreBackup.VERSION}, "profiles": [], "vps": [],
            ${schema?.let { "\"store_schema\": $it," } ?: ""} "settings": {"auto_pause_on_wifi": true}}"""
        val old = mutablePreferencesOf().also { StoreBackup.restore(it, file(null), { v -> v }, { v -> v }) }
        assertEquals(WifiRules(enabled = true, unknown = WifiUnknown.Pause), SettingsStore.readWifiRules(old))
    }

    @Test
    fun `a file of this build leaves the phone's «Неизвестные сети» — «Спрашивать» and «Без паузы» never become «Пауза»`() {
        val file = """{"format": "${StoreBackup.FORMAT}", "version": ${StoreBackup.VERSION}, "store_schema": 18, "profiles": [],
            "vps": [], "settings": {"auto_pause_on_wifi": true}}"""
        // the same phone after a first switch-on: no key, «Спрашивать»; a new Wi-Fi is not paused on
        val same = mutablePreferencesOf().also { StoreBackup.restore(it, file, { v -> v }, { v -> v }) }
        assertNull(same[stringPreferencesKey("wifi_unknown")])
        assertEquals(WifiDecision.NAME_UNKNOWN, wifiDecision(SettingsStore.readWifiRules(same), onWifi = true, name = null))
        assertEquals(WifiDecision.STAY, wifiDecision(SettingsStore.readWifiRules(same), onWifi = true, name = "Кафе"))
        // a phone on «Без паузы» with «Дом» to pause: only «Дом» pauses after the restore
        val listed = store(enabled = false).also {
            it[stringPreferencesKey("wifi_unknown")] = WifiUnknown.NoPause.stored
            it[stringPreferencesKey("wifi_pause_ssids")] = "Дом"
        }.also { StoreBackup.restore(it, file, { v -> v }, { v -> v }) }
        SettingsStore.readWifiRules(listed).let {
            assertEquals(WifiUnknown.NoPause, it.unknown)
            assertEquals(WifiDecision.PAUSE, wifiDecision(it, onWifi = true, name = "Дом"))
            assertEquals(WifiDecision.STAY, wifiDecision(it, onWifi = true, name = "Кафе"))
        }
    }

    @Test
    fun `a store that never set the pause up starts at «Спрашивать», one with the switch on at «Пауза»`() {
        val fresh = mutablePreferencesOf().also(SettingsStore::migrateStore)
        assertEquals(WifiRules(), SettingsStore.readWifiRules(fresh))
        assertEquals(WifiUnknown.Ask, SettingsStore.readWifiRules(fresh).unknown)
        assertNull(fresh[stringPreferencesKey("wifi_unknown")])
        // 2.5.3 stores hold the switch off: no choice was made there
        val off = store(enabled = false).also { it[intPreferencesKey("store_schema_version")] = 17 }.also(SettingsStore::migrateStore)
        assertNull(off[stringPreferencesKey("wifi_unknown")])
        val on = store(enabled = true).also { it[intPreferencesKey("store_schema_version")] = 17 }.also(SettingsStore::migrateStore)
        assertEquals(WifiUnknown.Pause, SettingsStore.readWifiRules(on).unknown)
    }
}

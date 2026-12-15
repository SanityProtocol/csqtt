package com.csqtt.client

import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.mutablePreferencesOf
import com.csqtt.client.ui.legacy.utils.LINK_TITLE_MAX
import com.csqtt.client.ui.legacy.utils.cleanLinkTitle
import com.csqtt.client.ui.legacy.utils.encryptCsqttPayload
import com.csqtt.client.ui.legacy.utils.parseCsqttLink
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Card p3-link-titles (S11): a link's `name` is the connection's title, read by the panels' one clean-up; it names the
 * profile an import makes, and — the operator's Q1 «Б», 2026-12-15 — the profile «Обновить» writes while that profile's
 * name is still the one its old link gave it; a name the user typed or a rename is never touched.
 */
class LinkTitlesTest {
    private fun sealed(plain: String) = "csqtt://" + encryptCsqttPayload(plain)
    private fun link(host: String, title: String? = null) =
        "csqtt://connect?v=2&host=$host&peer=46000&password=pw" + (title?.let { "&name=$it" } ?: "")

    @Test fun `a link's title is read plain and sealed, escaped as csqttPanel writes it`() {
        // «Маша · Друзья» as rust-server's url_encode writes it: every byte outside A-Z a-z 0-9 - _ . ~ as %XX, a space %20
        val masha = "%D0%9C%D0%B0%D1%88%D0%B0%20%C2%B7%20%D0%94%D1%80%D1%83%D0%B7%D1%8C%D1%8F"
        assertEquals("Маша · Друзья", parseCsqttLink(link("203.0.113.7", masha))!!.name)
        assertEquals("Маша · Друзья", parseCsqttLink(sealed("connect?v=2&host=203.0.113.7&peer=46000&password=pw&calls=hashes&name=$masha"))!!.name)
        assertEquals("a + is a +, as in every other value", "a+b", parseCsqttLink(link("203.0.113.7", "a+b"))!!.name)
        assertNull(parseCsqttLink(link("203.0.113.7"))!!.name)
        assertNull(parseCsqttLink(link("203.0.113.7", ""))!!.name)
    }

    @Test fun `a title is read as any key, so a malformed escape or a second title refuses the link`() {
        assertNull("java.net.URI refuses a malformed escape in any key, as before the card", parseCsqttLink(link("203.0.113.7", "%zz")))
        assertNull(parseCsqttLink(link("203.0.113.7", "A") + "&name=B"))
        assertNull("a title of separators only is none", parseCsqttLink(link("203.0.113.7", "%20%C2%B7%20"))!!.name)
    }

    @Test fun `the clean-up is the panels' rule`() {
        assertEquals("Маша и Даша", cleanLinkTitle("  Маша\n\tи\r\nДаша  "))
        assertEquals("Маша", cleanLinkTitle("Ма\u0000ша\u007f"))
        assertEquals("Маша", cleanLinkTitle("— Маша | ,:"))
        assertEquals("Ноутбук · · 1.2.3.4", cleanLinkTitle("Ноутбук ·  · 1.2.3.4"))
        assertNull(cleanLinkTitle(" · "))
        assertEquals(LINK_TITLE_MAX, cleanLinkTitle("Ж".repeat(45))!!.length)
        assertEquals("40 characters, a pair never split", "😀".repeat(40), cleanLinkTitle("😀".repeat(41)))
        assertEquals("the cut ends on « ·», which comes off", "а".repeat(38), cleanLinkTitle("а".repeat(38) + " · хвост"))
        // a link sent longer than the cap is cut the same way
        assertEquals("Ж".repeat(40), parseCsqttLink(link("203.0.113.7", "%D0%96".repeat(45)))!!.name)
    }

    @Test fun `the import dialog starts with the link's title, else its address`() {
        assertEquals("Маша", LinkImport.startName(parseCsqttLink(link("203.0.113.7", "%D0%9C%D0%B0%D1%88%D0%B0"))!!))
        assertEquals("203.0.113.7", LinkImport.startName(parseCsqttLink(link("203.0.113.7"))!!))
    }

    private fun added(prefs: MutablePreferences, raw: String, name: String): Int =
        SettingsStore.importLinkKeys(prefs, raw, target = null, name = name)!!

    private fun updated(prefs: MutablePreferences, profile: Int, raw: String): String {
        assertEquals(profile, SettingsStore.importLinkKeys(prefs, raw, target = profile, name = ""))
        return SettingsStore.profileDisplayName(prefs, profile)
    }

    private fun takes(prefs: MutablePreferences, title: String?) =
        SettingsStore.linkImportState(prefs, "203.0.113.7:46000", runProfile = null, linkTitle = title).sameTakes

    @Test fun `«Обновить» gives the new title to a profile still named by its old link`() {
        val prefs = mutablePreferencesOf()
        // named by its address, as every import before the card
        val p = added(prefs, link("203.0.113.7"), "203.0.113.7")
        assertEquals("Маша", takes(prefs, "Маша"))
        assertEquals("Маша", updated(prefs, p, link("203.0.113.7", "%D0%9C%D0%B0%D1%88%D0%B0")))
        // named by its old link's title: the new one follows
        assertEquals("Даша", updated(prefs, p, link("203.0.113.7", "%D0%94%D0%B0%D1%88%D0%B0")))
        // a fresh link with the same title: the name does not change, and «Обновить» does not say it will
        assertNull(takes(prefs, "Даша"))
        assertEquals("Даша", updated(prefs, p, link("203.0.113.7", "%D0%94%D0%B0%D1%88%D0%B0")))
        // a link with no title leaves the name
        assertNull(takes(prefs, null))
        assertEquals("Даша", updated(prefs, p, link("203.0.113.7")))
    }

    @Test fun `a name the user typed, or a rename, is never written over`() {
        val prefs = mutablePreferencesOf()
        val typed = added(prefs, link("203.0.113.7"), "Дом")
        assertNull(takes(prefs, "Маша"))
        assertEquals("Дом", updated(prefs, typed, link("203.0.113.7", "%D0%9C%D0%B0%D1%88%D0%B0")))

        val other = mutablePreferencesOf()
        val renamed = added(other, link("203.0.113.7"), "203.0.113.7")
        SettingsStore.renameProfileKeys(other, renamed, "Мой сервер")
        assertNull("the rename stands over it: «название останется»", takes(other, "Маша"))
        assertEquals("Мой сервер", updated(other, renamed, link("203.0.113.7", "%D0%9C%D0%B0%D1%88%D0%B0")))
        // the name it came with is the link's now: «Вернуть исходное имя» gives the title
        assertEquals("Маша", SettingsStore.profileOriginalName(other, renamed))
    }

    @Test fun `a profile with no name of its own takes the title, a new one too when the field was emptied`() {
        val prefs = mutablePreferencesOf()
        val p = added(prefs, link("203.0.113.7"), "")
        assertEquals(SettingsStore.profileDisplayName(prefs, p), "Профиль ${p + 1}")
        assertEquals("Маша", updated(prefs, p, link("203.0.113.7", "%D0%9C%D0%B0%D1%88%D0%B0")))
        assertEquals("Даша", SettingsStore.profileDisplayName(prefs, added(prefs, link("198.51.100.9", "%D0%94%D0%B0%D1%88%D0%B0"), "")))
        assertEquals("Своё", SettingsStore.profileDisplayName(prefs, added(prefs, link("198.51.100.10", "%D0%94%D0%B0%D1%88%D0%B0"), "Своё")))
    }
}

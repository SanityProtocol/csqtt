package com.csqtt.client

import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.mutablePreferencesOf
import androidx.datastore.preferences.core.stringPreferencesKey
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** Card p3-create-links: «+» makes one link at a time, keeps it before it says so, and puts it into the field it was pressed in. */
class LinkMakerTest {
    private val link = "https://calls.myteam.mail.ru/join/42mQNvXk7pLr2Abc"
    private val other = "https://calls.myteam.mail.ru/join/77mQNvXk7pLr2Xyz"
    private val lines = mutableListOf<String>()

    @Before
    fun fakes() {
        LinkMaker.log = { line, _ -> lines += line }
        LinkMaker.forget()
    }

    @After
    fun real() {
        LinkMaker.forget()
        LinkMaker.log = { line, error -> TunnelManager.updateLog("link_made", line, 30, error) }
    }

    private suspend fun wait(done: (LinkMaker.State) -> Boolean) = withTimeout(5_000) { LinkMaker.state.first(done) }

    @Test
    fun `one link at a time, and it is stored before it is said to be made`() = runBlocking {
        val go = CompletableDeferred<Unit>()
        val kept = mutableListOf<String>()
        val made = suspend { go.await(); LinkMaker.Result.Link(link) }
        assertTrue(LinkMaker.begin(3, LinkKind.Teams, 1, made) { assertTrue(LinkMaker.state.value is LinkMaker.State.Making); kept.add(it) })
        assertEquals(LinkMaker.State.Making(3, LinkKind.Teams, 1), LinkMaker.state.value)
        assertFalse("another press waits", LinkMaker.begin(3, LinkKind.Dion, 0, made) { kept.add(it) })
        go.complete(Unit)
        assertEquals(LinkMaker.State.Made(3, LinkKind.Teams, 1, link), wait { it is LinkMaker.State.Made })
        assertEquals(listOf(link), kept)
        assertEquals(listOf("[VK TEAMS] Ссылка создана"), lines)
        assertFalse("the link is not in what a state prints", LinkMaker.state.value.toString().contains(link))
    }

    @Test
    fun `a link that is not made says why, keeps nothing, and the next press may start`() = runBlocking {
        val none = suspend { LinkMaker.Result.None(LinkMaker.Why.Wait, "лимит VK для гостей") }
        assertTrue(LinkMaker.begin(3, LinkKind.Teams, 2, none) { error("nothing to keep") })
        assertEquals(LinkMaker.State.Failed(3, LinkKind.Teams, 2, LinkMaker.Why.Wait), wait { it is LinkMaker.State.Failed })
        assertEquals(listOf("[VK TEAMS] Ссылка не создана: лимит VK для гостей"), lines)
        assertTrue(LinkMaker.begin(3, LinkKind.Teams, 2, { LinkMaker.Result.Link(link) }) { true })
        wait { it is LinkMaker.State.Made }
        Unit
    }

    @Test
    fun `a VK call has no way yet, and no profile is no place for a link`() {
        assertFalse(LinkMaker.begin(3, LinkKind.Vk, 0, { error("not asked") }) { true })
        assertFalse(LinkMaker.begin(-1, LinkKind.Teams, 0, { error("not asked") }) { true })
        assertTrue(lines.isEmpty())
    }

    private fun tabs(vararg teams: String) = LinkKind.entries.associateWith { if (it == LinkKind.Teams) teams.toMutableList() else mutableListOf("", "") }

    @Test
    fun `a link stored since goes into the field it was asked for in, else into the first empty one, and a cleared one stays cleared`() {
        val asked = LinkMaker.State.Made(3, LinkKind.Teams, 1, link)
        val open = tabs("", "", "")
        val seen = mutableListOf<String>()
        LinkMaker.take(listOf(link), seen, open, asked)
        assertEquals(listOf("", link, ""), open[LinkKind.Teams])
        // cleared by the user while the store still holds it: not put back
        open.getValue(LinkKind.Teams)[1] = ""
        LinkMaker.take(listOf(link), seen, open, asked)
        assertEquals(listOf("", "", ""), open[LinkKind.Teams])
        // the store may answer before the maker says «made»: the press is known by then
        val early = tabs("", "", "")
        LinkMaker.take(listOf(link), mutableListOf(), early, LinkMaker.State.Making(3, LinkKind.Teams, 2))
        assertEquals(listOf("", "", link), early[LinkKind.Teams])
        // typed into meanwhile, and nothing known of the press (the process was killed): the first empty one
        val typed = tabs("", other, "")
        LinkMaker.take(listOf(link), mutableListOf(), typed, LinkMaker.State.Making(3, LinkKind.Teams, 1))
        assertEquals(listOf(link, other, ""), typed[LinkKind.Teams])
        val full = tabs(other)
        LinkMaker.take(listOf(link), mutableListOf(), full, LinkMaker.State.Idle)
        assertEquals(listOf(other, link), full[LinkKind.Teams])
        // a link typed by hand and stored is only noted
        val own = tabs(link, "")
        val noted = mutableListOf<String>()
        LinkMaker.take(listOf(link), noted, own, LinkMaker.State.Idle)
        assertEquals(listOf(link, "") to listOf(link), own[LinkKind.Teams] to noted)
    }

    private val hashes = stringPreferencesKey("vk_hashes_3")

    @Test
    fun `a save of older fields keeps a link stored since, and takes out one the sheet showed`() {
        val prefs = mutablePreferencesOf(hashes to "$other,$link")
        SettingsStore.saveCallLinksKeys(prefs, 3, listOf(other), seen = setOf(other))
        assertEquals("$other,$link", prefs[hashes])
        SettingsStore.saveCallLinksKeys(prefs, 3, listOf(other), seen = setOf(other, link))
        assertEquals(other, prefs[hashes])
        SettingsStore.saveCallLinksKeys(prefs, 3, emptyList(), seen = setOf(other))
        assertEquals("", prefs[hashes])
        // the same links in another order of kinds are not written again
        val mixed = mutablePreferencesOf(hashes to "Vv2Ww3Xx4Yy5Zz6Aa7Bb8,$link")
        SettingsStore.saveCallLinksKeys(mixed, 3, listOf(link, "Vv2Ww3Xx4Yy5Zz6Aa7Bb8"), seen = emptySet())
        assertEquals("Vv2Ww3Xx4Yy5Zz6Aa7Bb8,$link", mixed[hashes])
    }

    @Test
    fun `a link made for a connection deleted meanwhile is not written, and its way back stays open`() {
        val prefs = mutablePreferencesOf(stringPreferencesKey("peer_3") to "192.0.2.3", intPreferencesKey("active_profile") to 3)
        val epoch = SettingsStore.epochOf(prefs)
        assertTrue(SettingsStore.addCallLinkKeys(prefs, 3, other, epoch))
        assertTrue("once", SettingsStore.addCallLinkKeys(prefs, 3, other, epoch))
        assertEquals(other, prefs[hashes])
        SettingsStore.deleteProfileKeys(prefs, 3)
        assertFalse("the last connection's emptied slot is no place for it", SettingsStore.addCallLinkKeys(prefs, 3, link, epoch))
        assertNull(prefs[hashes])
    }

    @Test
    fun `a link that could not be kept is said, not shown as made`() = runBlocking {
        assertTrue(LinkMaker.begin(3, LinkKind.Teams, 0, { LinkMaker.Result.Link(link) }) { false })
        assertEquals(LinkMaker.State.Failed(3, LinkKind.Teams, 0, LinkMaker.Why.Changed), wait { it is LinkMaker.State.Failed })
        assertFalse(lines.single().contains(link))
    }

    @Test
    fun `the core's one event is read, and any other line is not`() {
        assertEquals(LinkMaker.Result.Link(link), TeamsLinkCore.read("""__CSQTT_EVENT__|TEAMS_LINK|{"link":"$link"}"""))
        assertEquals(
            LinkMaker.Result.None(LinkMaker.Why.NoAnswer, "нет ответа (x)"),
            TeamsLinkCore.read("""__CSQTT_EVENT__|TEAMS_LINK|{"detail":"нет ответа (x)","why":"no_answer"}"""),
        )
        assertEquals(LinkMaker.Why.Wait, (TeamsLinkCore.read("""__CSQTT_EVENT__|TEAMS_LINK|{"why":"wait"}""") as LinkMaker.Result.None).why)
        // a link that is no VK Teams link is never taken for one
        assertEquals(LinkMaker.Why.Refused, (TeamsLinkCore.read("""__CSQTT_EVENT__|TEAMS_LINK|{"link":"https://example.com/x"}""") as LinkMaker.Result.None).why)
        assertNull(TeamsLinkCore.read("[VK TEAMS] Создатель гостевого звонка не вышел: ответа нет"))
        assertNull(TeamsLinkCore.read("__CSQTT_EVENT__|TEAMS_LINK|not json"))
    }
}

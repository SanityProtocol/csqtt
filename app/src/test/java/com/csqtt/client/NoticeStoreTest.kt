package com.csqtt.client

import androidx.datastore.preferences.core.mutablePreferencesOf
import java.time.LocalDateTime
import java.time.ZoneId
import java.util.TimeZone
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** S9 (card p3-b8-notices): what a profile keeps of its server's messages, and how it is told. */
class NoticeStoreTest {
    private val now = 1_765_800_000_000L

    private fun set(vararg notices: String) = """{"version":1,"notices":[${notices.joinToString(",")}]}"""
    private fun notice(id: String, rev: Long, text: String = "текст $id", left: Long = 3_600, created: Long = 1_765_790_000) =
        """{"id":"$id","rev":$rev,"text":${JSONObject.quote(text)},"created_at":$created,"expires_in":$left}"""

    @Test
    fun `a set is read as the server sent it, its expiry on the phone's clock`() {
        val read = NoticeStore.parseSet(set(notice("a", 2, "Работы\nв субботу", left = 600), notice("b", 1)), now)!!
        assertEquals(listOf("a", "b"), read.map { it.id })
        assertEquals(ServerMessage("a", 2, "Работы\nв субботу", 1_765_790_000, now + 600_000), read[0])
        // the empty set is a set: everything the profile held goes
        assertEquals(emptyList<ServerMessage>(), NoticeStore.parseSet(set(), now))
        // what does not read is no set; a message that does not read is left out, the rest kept
        assertNull(NoticeStore.parseSet("""{"version":2,"notices":[]}""", now))
        assertNull(NoticeStore.parseSet("not json", now))
        val odd = NoticeStore.parseSet(
            set(notice("", 1), notice("x".repeat(33), 1), notice("c", 0), notice("d", 1, "  "), notice("e", 1, left = 0), notice("f", 1), notice("f", 2)),
            now,
        )!!
        assertEquals(listOf("f"), odd.map { it.id })
        assertEquals(1L, odd[0].rev)
        // at most 20
        assertEquals(NoticeStore.MAX, NoticeStore.parseSet(set(*(0 until 25).map { notice("n$it", 1) }.toTypedArray()), now)!!.size)
    }

    @Test
    fun `the text is plain and at most 1000 characters`() {
        assertEquals("a\nb c", NoticeStore.clean("a\r\nb\u0007 c\u001b"))
        assertEquals("a tab is a control character too", "tabgone", NoticeStore.clean("tab\tgone"))
        val emoji = "😀".repeat(NoticeStore.TEXT_MAX + 5)
        val cut = NoticeStore.clean(emoji)
        assertEquals(NoticeStore.TEXT_MAX, cut.codePointCount(0, cut.length))
        assertTrue("never half a character", cut.endsWith("😀"))
    }

    @Test
    fun `a set replaces the profile's list, keeps what was read, and an edit is new again`() {
        val held = listOf(
            ServerMessage("a", 1, "старый", 100, now + 1_000, read = true),
            ServerMessage("b", 1, "прочитано", 100, now + 1_000, read = true),
            ServerMessage("gone", 1, "удалено на сервере", 100, now + 1_000),
        )
        val sent = listOf(
            ServerMessage("a", 2, "исправлено", 100, now + 9_000),
            ServerMessage("b", 1, "прочитано", 100, now + 9_000),
            ServerMessage("c", 1, "новое", 200, now + 9_000),
        )
        val merged = NoticeStore.merge(held, sent, now)
        assertEquals(listOf("a", "b", "c"), merged.map { it.id })
        // the edit (the operator, 2026-12-16: «A: New again»): unread, marked with when it came
        assertEquals(ServerMessage("a", 2, "исправлено", 100, now + 9_000, read = false, changedAt = now), merged[0])
        // the same (id, rev): still read, and its expiry as held — the server's moved by less than a minute
        assertEquals(ServerMessage("b", 1, "прочитано", 100, now + 1_000, read = true), merged[1])
        assertFalse(merged[2].read)
        // what a notification tells: the new and the edited, never the one held as it was
        assertEquals(listOf("a", "c"), NoticeStore.fresh(held, merged).map { it.id })
        // a second set with nothing changed tells nothing and keeps the edit's mark — and its expiry, when the server's seconds
        // left moved by less than a minute: such a set changes nothing to write (the review's F6)
        val again = NoticeStore.merge(merged, sent.map { it.copy(expiresAt = it.expiresAt + 900) }, now + 5)
        assertEquals(now, again[0].changedAt)
        assertEquals(merged, again)
        assertEquals(now + 9_000 + 120_000, NoticeStore.merge(merged, sent.map { it.copy(expiresAt = it.expiresAt + 120_000) }, now)[1].expiresAt)
        assertEquals(emptyList<ServerMessage>(), NoticeStore.fresh(merged, again))
        // kept and read back as written
        assertEquals(merged, NoticeStore.decode(NoticeStore.encode(merged)))
        assertEquals(emptyList<ServerMessage>(), NoticeStore.decode("broken"))
        // an expired one is not shown
        assertEquals(listOf("b"), NoticeStore.live(held, now + 999).filter { it.read && it.id == "b" }.map { it.id })
        assertTrue(NoticeStore.live(held, now + 1_000).isEmpty())
    }

    @Test
    fun `every profile's messages are listed newest first and go with its link, never into a backup`() {
        val prefs = mutablePreferencesOf()
        prefs[SettingsStore.serverNoticesKey(0)] = NoticeStore.encode(listOf(ServerMessage("old", 1, "x", 100, now + 60_000)))
        prefs[SettingsStore.serverNoticesKey(3)] = NoticeStore.encode(
            listOf(ServerMessage("new", 1, "y", 300, now + 60_000), ServerMessage("dead", 1, "z", 400, now - 1)),
        )
        val listed = SettingsStore.profileMessages(prefs, now)
        assertEquals(listOf(3 to "new", 0 to "old"), listed.map { it.profile to it.message.id })
        // a backup does not carry them: the next connection brings its server's set
        val backup = StoreBackup.encode(prefs, serverSecrets = false, decrypt = { it }, exportedAt = 1L)
        assertFalse(backup, backup.contains("server_notices"))
        // a link rewritten for its title or calls keeps them (the review's F5); another server or password drops them, as
        // the received hashes go
        val link = "csqtt://connect?v=2&host=msg.example.net&peer=46000&password=pw"
        SettingsStore.writeLinkKeys(prefs, 3, link)
        prefs[SettingsStore.serverNoticesKey(3)] = NoticeStore.encode(listOf(ServerMessage("new", 1, "y", 300, now + 60_000)))
        SettingsStore.writeLinkKeys(prefs, 3, "$link&name=%D0%9C%D0%B0%D1%88%D0%B0&calls=hashes")
        assertEquals(listOf(3 to "new", 0 to "old"), SettingsStore.profileMessages(prefs, now).map { it.profile to it.message.id })
        SettingsStore.writeLinkKeys(prefs, 3, link.replace("password=pw", "password=other"))
        assertEquals(listOf(0 to "old"), SettingsStore.profileMessages(prefs, now).map { it.profile to it.message.id })
    }

    @Test
    fun `one message on two profiles is one card, read once for both, told once`() {
        // swg-panel sends one message to every server a person's configs reach (Primary and Backup): two profiles hold it
        val message = ServerMessage("m1", 1, "Работы в субботу", 100, now + 60_000)
        val listed = NoticeStore.listed(
            listOf(
                Triple(2, "Хельсинки", listOf(message, ServerMessage("own", 1, "только здесь", 90, now + 60_000))),
                Triple(5, "Хельсинки-резерв", listOf(message.copy(read = true))),
            ),
            now,
        )
        assertEquals(listOf("m1" to "Хельсинки, Хельсинки-резерв", "own" to "Хельсинки"), listed.map { it.message.id to it.name })
        assertTrue("read through either profile is read", listed[0].message.read)
        // a server's own message of the same id but another text is another message (16 random hex ids never meet in
        // practice; the text keeps them apart if they did)
        assertEquals(2, NoticeStore.listed(listOf(Triple(1, "A", listOf(message)), Triple(2, "B", listOf(message.copy(text = "иное")))), now).size)
        // the second profile's set brings it read and tells nothing new; a message no profile held is new
        val other = NoticeStore.markRead(listOf(message), message)
        val (merged, fresh) = NoticeStore.mergeAcross(emptyList(), listOf(message, ServerMessage("m2", 1, "новое", 200, now + 60_000)), other, now)
        assertEquals(listOf(true, false), merged.map { it.read })
        assertEquals(listOf("m2"), fresh.map { it.id })
        // an edit that came through one server supersedes the older rev the other profile still holds (the review's F3)
        val edited = message.copy(rev = 2, text = "Работы в воскресенье", read = false, changedAt = now)
        val afterEdit = NoticeStore.listed(listOf(Triple(2, "Хельсинки", listOf(edited)), Triple(5, "Хельсинки-резерв", listOf(message.copy(read = true)))), now)
        assertEquals(listOf("Работы в воскресенье" to "Хельсинки, Хельсинки-резерв"), afterEdit.map { it.message.text to it.name })
        assertFalse("the edit is new", afterEdit[0].message.read)
        // the same id at the same rev with another text stays two (two servers' own ids meeting)
        assertEquals(2, NoticeStore.listed(listOf(Triple(1, "A", listOf(message)), Triple(2, "B", listOf(message.copy(text = "x")))), now).size)
        // the edit first reaching the phone through the profile that never held the message (Primary down): «изменено» too
        val (viaBackup, toldViaBackup) = NoticeStore.mergeAcross(emptyList(), listOf(edited.copy(changedAt = 0L)), listOf(message.copy(read = true)), now)
        assertEquals(now, viaBackup.single().changedAt)
        assertEquals(listOf("m1"), toldViaBackup.map { it.id })
        // a mark reaches every copy of that message and no other
        assertEquals(listOf(true, false), NoticeStore.markRead(listOf(message, message.copy(id = "x")), message).map { it.read })
        assertTrue(NoticeStore.markRead(listOf(message, message.copy(id = "x")), null).all { it.read })
    }

    /** [read] with the phone's time zone Berlin's: its clock goes forward on 29.03.2026 and back on 25.10.2026. */
    private fun inBerlin(read: (at: (String) -> Long) -> Unit) {
        val zone = TimeZone.getDefault()
        TimeZone.setDefault(TimeZone.getTimeZone("Europe/Berlin"))
        try {
            read { LocalDateTime.parse(it).atZone(ZoneId.of("Europe/Berlin")).toInstant().toEpochMilli() }
        } finally {
            TimeZone.setDefault(zone)
        }
    }

    private fun came(at: Long, now: Long) = MessageTimes.came(ServerMessage("a", 1, "x", at / 1000, 0), now)
    private fun until(at: Long, now: Long) = MessageTimes.until(ServerMessage("a", 1, "x", 0, at), now)

    @Test
    fun `when it came and until when, as the boards say it`() = inBerlin { at ->
        val now = at("2026-11-12T19:30")
        assertEquals("сегодня 00:00", came(at("2026-11-12T00:00"), now))
        assertEquals("вчера 23:59", came(at("2026-11-11T23:59"), now))
        assertEquals("10 ноября", came(at("2026-11-10T19:30"), now))
        assertEquals("истекает сегодня", until(at("2026-11-12T23:59"), now))
        assertEquals("истекает завтра", until(at("2026-11-13T00:00"), now))
        assertEquals("до 21 ноября", until(at("2026-11-21T19:30"), now))
        val edited = ServerMessage("a", 1, "x", at("2026-11-10T19:30") / 1000, 0, changedAt = at("2026-11-12T19:10"))
        assertEquals("изменено сегодня 19:10", MessageTimes.came(edited, now))
    }

    @Test
    fun `the next day is tomorrow over the end of a year and of February, and where the clock is changed`() = inBerlin { at ->
        for ((day, next) in listOf(
            "2026-12-31" to "2027-01-01",
            "2028-12-31" to "2029-01-01", // a year of 366 days
            "2027-02-28" to "2027-03-01",
            "2028-02-28" to "2028-02-29",
            "2028-02-29" to "2028-03-01",
            "2026-03-29" to "2026-03-30", // 23 hours
            "2026-10-25" to "2026-10-26", // 25 hours
        )) {
            for (time in listOf("00:00", "12:00", "23:59")) {
                assertEquals("$day $time", "истекает завтра", until(at("${next}T$time"), at("${day}T$time")))
                assertEquals("$day $time", "вчера $time", came(at("${day}T$time"), at("${next}T$time")))
            }
            assertEquals(day, "истекает сегодня", until(at("${day}T23:59"), at("${day}T00:00")))
        }
    }

    @Test
    fun `the core's NOTICES event is read as the set it carries`() {
        val json = set(notice("a", 1))
        val line = "__CSQTT_EVENT__|NOTICES|" + JSONObject().put("notices", json).toString()
        val parsed = TunnelEventParser.parse(line)
        assertEquals(TunnelEventParser.Event.Notices(json), parsed)
    }
}

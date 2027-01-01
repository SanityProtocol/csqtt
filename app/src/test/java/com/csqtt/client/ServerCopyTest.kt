package com.csqtt.client

import com.csqtt.deploy.run.BackupSeal
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.time.Instant
import java.time.ZoneOffset

/**
 * A backup of csqttPanel read on the phone (card p3-backup): the server's own kept files (rust-server/testdata, which its tests
 * hold to the format) say here what they say there, a file is refused in the server's words, and what goes on to a new server is
 * the content as the file has it.
 */
class ServerCopyTest {
    private fun kept(name: String) = File("../rust-server/testdata/$name").readBytes()
    private val password = "осень-7-синих-лодок"

    private fun opened(read: ServerCopy.Read): ServerCopy = (read as ServerCopy.Read.Opened).copy
    private fun refused(read: ServerCopy.Read): String = (read as ServerCopy.Read.Refused).text
    private fun refused(text: String): String = refused(ServerCopy.read(text.toByteArray()))

    @Test
    fun `the server's own file is read whole, with a password and without`() {
        val open = opened(ServerCopy.read(kept("backup-1-open.json")))
        assertEquals(JSONObject(String(kept("backup-1-open.json"))).getString("data"), String(open.content))
        val locked = ServerCopy.read(kept("backup-1-locked.json")) as ServerCopy.Read.Locked
        assertEquals("Пароль не подошёл.", refused(locked.open("$password!")))
        for (copy in listOf(open, opened(locked.open(password)))) {
            assertEquals(listOf<Any>(1_766_000_000L, "203.0.113.7", 46000, 46002, true, true, true),
                listOf(copy.madeAt, copy.host, copy.port, copy.webPort, copy.mainPassword, copy.lockOff, copy.wrapOn))
            assertEquals("2 клиента, 1 группа, 1 правило", copy.inside)
        }
    }

    /** Number 2: a key or a group has a binding to a device of its own (backup.rs). */
    @Test
    fun `a file where somebody has a binding of their own is read as well`() {
        val locked = ServerCopy.read(kept("backup-2-locked.json")) as ServerCopy.Read.Locked
        for (copy in listOf(opened(ServerCopy.read(kept("backup-2-open.json"))), opened(locked.open(password)))) {
            assertEquals("2 клиента, 1 группа, 1 правило", copy.inside)
            val store = JSONObject(String(copy.content)).getJSONObject("store")
            assertTrue(store.getJSONObject("passwords").getJSONObject("key-anna").getBoolean("bind_devices"))
            assertFalse(store.getJSONObject("groups").getJSONObject("g9").getBoolean("bind_devices"))
        }
    }

    @Test
    fun `a copy's title says its day as the phone has it, and the year of another one`() {
        val copy = opened(ServerCopy.read(kept("backup-1-open.json")))
        assertEquals("Копия от 17 декабря, 19:33", copy.title(ZoneOffset.UTC, Instant.parse("2025-12-24T10:00:00Z")))
        assertEquals("Копия от 17 декабря 2025, 22:33", copy.title(ZoneOffset.ofHours(3), Instant.parse("2026-12-24T10:00:00Z")))
    }

    @Test
    fun `an export of 2_6_0 is taken with the port most of its clients name`() {
        val client = { port: Int -> """{"password":"k$port","dtls_port":$port}""" }
        val text = """{"version":2,"exported_at":1766000000,"main_password":"","clients":[${client(47000)},${client(46000)},${client(46000)},{"password":"x"}]}"""
        val copy = opened(ServerCopy.read(text.toByteArray()))
        assertEquals(listOf<Any>(4, "", 46000, 0, false, false, false),
            listOf(copy.clients, copy.host, copy.port, copy.webPort, copy.mainPassword, copy.lockOff, copy.wrapOn))
        assertEquals("4 клиента", copy.inside)
        assertTrue(copy.old)
        assertFalse(opened(ServerCopy.read(kept("backup-1-open.json"))).old)
        assertArrayEquals(text.toByteArray(), copy.content)
    }

    @Test
    fun `what is no copy of this panel is refused, each in its words`() {
        val whole = String(kept("backup-1-open.json"))
        assertEquals("Файл повреждён или скачан не полностью. Возьмите другую копию.", refused(whole.dropLast(200)))
        assertEquals("Файл повреждён или скачан не полностью. Возьмите другую копию.", refused(whole.replace("46000", "46001")))
        assertEquals("Это не копия csqttPanel.", refused("not json"))
        assertEquals("Это не копия csqttPanel.", refused(""))
        assertEquals("Это не копия csqttPanel.", refused("""{"version":3,"exported_at":5,"profiles":[]}"""))
        assertEquals("Это копия swgPanel. Её восстанавливают в swgPanel.", refused("{\"product\":\"swgPanel\",\"backup\":1}\nmore"))
        assertEquals("Копия сделана в более новой версии (2.9.0). Сначала обновите приложение.",
            refused("""{"product":"csqttPanel","backup":3,"made_by":"2.9.0<b>"}""".replace("<b>", "")))
        assertEquals("В этой копии нет клиентов: новый сервер из неё не сделать.", refused("""{"version":2,"exported_at":5,"dns":"","clients":[]}"""))
        assertEquals("Файл больше 8 МБ: это не копия csqttPanel.", refused(ServerCopy.read(ByteArray(ServerCopy.FILE_LIMIT + 1))))
    }

    @Test
    fun `the content sealed for the way opens to itself`() {
        val copy = opened(ServerCopy.read(kept("backup-1-open.json")))
        val way = BackupSeal.forTheWay(copy.content)
        assertFalse(String(way.bytes).contains("203.0.113.7"))
        val again = opened((ServerCopy.read(way.bytes) as ServerCopy.Read.Locked).open(way.key))
        assertArrayEquals(copy.content, again.content)
        assertTrue(way.bytes.size < copy.content.size * 2)
    }
}

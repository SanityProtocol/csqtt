package com.csqtt.client

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** Card p3-calm-retries: a stream's failed handshake in «Логи» — a calm line, an error once at the third in a row. */
class HandshakeRetriesTest {
    private val silent = "рукопожатие не состоялось ($CORE_DTLS_SILENT)"
    private val unfinished = "рукопожатие не состоялось ($CORE_DTLS_UNFINISHED)"
    private val success = "DTLS-хендшейк успешен (ECDSA P-256)"
    private fun worker(id: Int, attempt: Int = 1) = "[ВОРКЕР #$id] Ошибка (попытка $attempt): инициализация SRTP"

    /** What a failure says beside its technical record: null for none, «!» before an error. */
    private fun HandshakeRetries.said(worker: Int, message: String): String? {
        val records = records(worker, message)
        assertEquals("dtls_try_$worker", records[0].key)
        assertEquals("[DTLS] Поток $worker: $message", records[0].message)
        assertFalse(records[0].isError)
        for (record in records) assertEquals(if (record.isError) LogLevel.ERR else LogLevel.NET, record.level)
        assertTrue(records.size <= 2)
        return records.getOrNull(1)?.let { (if (it.isError) "!" else "") + it.message }
    }

    @Test
    fun `two tries are calm, the third in a row is an error once, the later ones say nothing more`() {
        val retries = HandshakeRetries()
        assertEquals("Поток 7: нет ответа, пробуем ещё раз", retries.said(7, silent))
        assertEquals("Поток 7: нет ответа, пробуем ещё раз", retries.said(7, silent))
        assertEquals("!Поток 7: сервер не отвечает, 3 попытки подряд", retries.said(7, silent))
        repeat(5) { assertNull(retries.said(7, silent)) }
    }

    @Test
    fun `a server heard in the row is never said not to answer`() {
        for (heardAt in 0..2) {
            val retries = HandshakeRetries()
            val said = (0..2).map { retries.said(15, if (it == heardAt) unfinished else silent) }
            for (at in 0..1) {
                val what = if (at == heardAt) "подключение не завершилось" else "нет ответа"
                assertEquals("heard at $heardAt", "Поток 15: $what, пробуем ещё раз", said[at])
            }
            assertEquals("heard at $heardAt", "!Поток 15: подключение не завершается, 3 попытки подряд", said[2])
        }
    }

    @Test
    fun `a success ends the row, what was heard in it too`() {
        val retries = HandshakeRetries()
        retries.said(7, unfinished)
        retries.said(7, silent)
        assertEquals(
            listOf(HandshakeRetries.Record("dtls_status", "[DTLS] $success", false, LogLevel.OK)),
            retries.records(7, success),
        )
        assertEquals("Поток 7: нет ответа, пробуем ещё раз", retries.said(7, silent))
        assertEquals("Поток 7: нет ответа, пробуем ещё раз", retries.said(7, silent))
        assertEquals("!Поток 7: сервер не отвечает, 3 попытки подряд", retries.said(7, silent))
    }

    @Test
    fun `each stream has a row of its own`() {
        val retries = HandshakeRetries()
        repeat(2) { for (id in 1..40) assertEquals("Поток $id: нет ответа, пробуем ещё раз", retries.said(id, silent)) }
        retries.records(8, success)
        assertEquals("!Поток 7: сервер не отвечает, 3 попытки подряд", retries.said(7, silent))
        assertEquals("Поток 8: нет ответа, пробуем ещё раз", retries.said(8, silent))
    }

    @Test
    fun `streams wanted for a load, and a new run, count from nothing`() {
        val retries = HandshakeRetries()
        repeat(2) { retries.said(12, silent) }
        // let go in the middle of its next handshake, which ends after the shrink (the review's F1)
        assertEquals("!Поток 12: подключение не завершается, 3 попытки подряд", retries.said(12, unfinished))
        retries.streamsWanted()
        // the line of a failure recorded before it is still that failure's
        assertTrue(retries.covers(worker(12, 3)))
        repeat(2) { assertEquals("Поток 12: нет ответа, пробуем ещё раз", retries.said(12, silent)) }
        assertEquals("!Поток 12: сервер не отвечает, 3 попытки подряд", retries.said(12, silent))
        assertEquals("Поток 12: нет ответа, пробуем ещё раз", HandshakeRetries().said(12, silent))
    }

    @Test
    fun `any other ending is not a try made again and ends the row`() {
        val retries = HandshakeRetries()
        repeat(2) { retries.said(3, silent) }
        val refused = "рукопожатие не состоялось (DTLS: сервер прервал рукопожатие (alert 40))"
        assertEquals(
            listOf(HandshakeRetries.Record("dtls_err_3", "[DTLS] Поток 3: $refused", true, LogLevel.ERR)),
            retries.records(3, refused),
        )
        assertFalse("its worker's line is an error as before", retries.covers(worker(3, 3)))
        assertEquals("Поток 3: нет ответа, пробуем ещё раз", retries.said(3, silent))
    }

    @Test
    fun `the worker's own line is covered once, after a failure recorded here, and no other line is`() {
        val retries = HandshakeRetries()
        assertFalse(retries.covers(worker(7)))
        retries.said(7, silent)
        assertFalse(retries.covers(worker(8)))
        assertFalse(retries.covers("[ВОРКЕР #7] Ошибка (попытка 1): connection refused"))
        assertFalse(retries.covers("[ВОРКЕР #7] Ошибка (попытка 1): инициализация SRTP: прочее"))
        assertTrue(retries.covers(worker(7)))
        assertFalse(retries.covers(worker(7)))
        retries.said(7, silent)
        retries.records(7, success)
        assertFalse(retries.covers(worker(7)))
    }

    /** A real bad start (2026-12-23): streams 37, 15 and 38, their endings in the log's order. */
    @Test
    fun `a bad start at the three levels, and in the shared text`() {
        val book = LogBook()
        val retries = HandshakeRetries()
        val ends = listOf(37 to silent, 15 to silent, 38 to unfinished, 37 to silent, 15 to silent, 37 to silent, 15 to unfinished)
        book.beginConnection()
        for ((id, message) in ends) {
            for (record in retries.records(id, message)) book.append(record.key, record.message, 30, record.isError, record.level)
        }
        fun at(level: LogLevelFilter) = LogFilter.shown(book.snapshot(), level, null).drop(1).map { it.message }
        val failing = listOf("Поток 37: сервер не отвечает, 3 попытки подряд", "Поток 15: подключение не завершается, 3 попытки подряд")
        assertEquals(failing, at(LogLevelFilter.Errors))
        assertEquals(
            listOf("Поток 38: подключение не завершилось, пробуем ещё раз", "Поток 37: нет ответа, пробуем ещё раз", "Поток 15: нет ответа, пробуем ещё раз") + failing,
            at(LogLevelFilter.Normal),
        )
        assertEquals(2, book.unreadErrors.value)
        val shared = LogText.text(book.snapshot())
        assertTrue(shared, shared.contains("[DTLS] Поток 37: $silent") && shared.contains("[DTLS] Поток 38: $unfinished"))
        // every failure is there under «Подробные», the same one said again as ×N
        assertEquals(ends.size, book.snapshot().filter { it.key.startsWith(HandshakeRetries.DETAIL_KEY) }.sumOf { it.count })
        assertEquals(book.snapshot().drop(1).map { it.message }, at(LogLevelFilter.Detailed))
    }

    /** The texts and the worker's line are the core's: a change there must be followed here. */
    @Test
    fun `the core says both endings and the worker's line as they are read here`() {
        fun core(name: String) = listOf(File("rust-client/$name"), File("../rust-client/$name")).first(File::isFile).readText()
        val session = core("session.rs")
        assertTrue(session.contains("ServerSilent(\"$CORE_DTLS_SILENT\""))
        assertTrue(session.contains("bail!(\"$CORE_DTLS_UNFINISHED\")"))
        assertTrue(session.contains("error.context(\"инициализация SRTP\")"))
        assertTrue(core("worker.rs").contains("\"[ВОРКЕР #{id}] Ошибка (попытка {attempt}): {message}\""))
    }
}

package com.csqtt.client

/** The core's two texts of a handshake that got nowhere and is made again (rust-client/session.rs, run_dtls_handshake). */
internal const val CORE_DTLS_SILENT = "DTLS handshake got no answer from the server"
internal const val CORE_DTLS_UNFINISHED = "DTLS handshake did not finish in time"

/**
 * Card p3-calm-retries (2.6.1, item 28; the operator, 2026-12-23): what «Логи» say of a stream whose handshake failed and is
 * made again. A try is no error: one calm line. The third failure in a row of the same stream is one, said once; the later
 * ones of that row only under «Подробные», where every failure keeps the core's own text. «Сервер не отвечает» is said only
 * when nothing was heard in the whole row. One per core process, so a new run counts from nothing; the log reader's thread
 * alone uses it.
 */
internal class HandshakeRetries {
    data class Record(val key: String, val message: String, val isError: Boolean)

    private class Row(var failures: Int = 0, var heard: Boolean = false)

    private val rows = HashMap<Int, Row>()
    // the streams whose failure is recorded here and whose worker's own line on it may still come
    private val recorded = HashSet<Int>()

    /** The records of [worker]'s failed handshake, or null for an ending that is not only a try made again. */
    fun failed(worker: Int, message: String): List<Record>? {
        val unfinished = message.contains(CORE_DTLS_UNFINISHED)
        if (!unfinished && !message.contains(CORE_DTLS_SILENT)) {
            rows.remove(worker)
            recorded.remove(worker)
            return null
        }
        recorded.add(worker)
        val row = rows.getOrPut(worker, ::Row)
        row.failures += 1
        row.heard = row.heard || unfinished
        val stream = "Поток $worker:"
        val said = when {
            row.failures < IN_A_ROW -> {
                val what = if (unfinished) "подключение не завершилось" else "нет ответа"
                Record("stream_retry_$worker", "$stream $what, пробуем ещё раз", false)
            }
            row.failures == IN_A_ROW -> {
                val what = if (row.heard) "подключение не завершается" else "сервер не отвечает"
                Record("stream_failing_$worker", "$stream $what, $IN_A_ROW попытки подряд", true)
            }
            else -> null
        }
        return listOfNotNull(Record("$DETAIL_KEY$worker", "[DTLS] $stream $message", false), said)
    }

    /** [worker]'s handshake succeeded: its row is over. */
    fun succeeded(worker: Int) {
        rows.remove(worker)
        recorded.remove(worker)
    }

    /** «Динамически» let streams go: one that starts again later begins a row of its own. */
    fun streamsReleased() = rows.clear()

    /** The worker's own line on a failure recorded here («Ошибка (попытка N): инициализация SRTP»): it says nothing more. */
    fun covers(line: String): Boolean {
        val worker = WORKER_LINE.matchEntire(line)?.groupValues?.get(1)?.toIntOrNull() ?: return false
        return recorded.remove(worker)
    }

    companion object {
        /** The key of a failure's technical record, [LogFilter]'s heartbeat: «Подробные» alone. */
        const val DETAIL_KEY = "dtls_try_"
        private const val IN_A_ROW = 3
        private val WORKER_LINE = Regex("""\[ВОРКЕР #(\d+)] Ошибка \(попытка \d+\): инициализация SRTP""")
    }
}

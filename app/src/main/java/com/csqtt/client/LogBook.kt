package com.csqtt.client

import androidx.compose.runtime.Immutable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * One record of «Логи» (B5g): when, what, and how many times ([count]). A [separator] opens a connection or a deploy
 * («Подключение #N»). [priority] is the old status board's order, kept for P3's level filters (APP-PLAN K6).
 */
@Immutable
data class LogEntry(
    val id: Long,
    val timeMs: Long,
    val key: String,
    val message: String,
    val count: Int = 1,
    val priority: Int = 99,
    val isError: Boolean = false,
    val level: LogLevel? = null,
    val separator: Boolean = false,
)

/**
 * B5g: «Логи», always recorded (the operator, 2026-11-21: «Активное логирование» goes, APP-PLAN K7 reversed). The last
 * [capacity] records, under one lock, appended from any thread; nothing here touches UI state. A change stores [version],
 * which nothing collects while «Логи» is hidden or the screen is off: the tab copies the records only while it is shown.
 * A record said again within the last [FOLD_WINDOW] of its connection folds into one at the end (×N, the new time), so a
 * heartbeat — every worker's TURN refresh — stays one line instead of filling the log.
 */
internal class LogBook(
    private val capacity: Int = CAPACITY,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val lock = Any()
    private val records = ArrayDeque<LogEntry>(capacity)
    private var nextId = 1L
    private var connections = 0

    private val versionState = MutableStateFlow(0L)
    /** Bumped by every change; the tab copies [snapshot] when it moves. */
    val version: StateFlow<Long> = versionState
    private val unreadState = MutableStateFlow(0)
    /** Error records added since the tab was last opened (the nav badge); a fold adds none. */
    val unreadErrors: StateFlow<Int> = unreadState

    fun append(key: String, message: String, priority: Int, isError: Boolean, level: LogLevel?) {
        val text = message.take(MAX_TEXT)
        if (text.isEmpty()) return
        val now = clock()
        synchronized(lock) {
            if (!foldLocked(key, text, now)) {
                addLocked(LogEntry(nextId++, now, key, text, 1, priority, isError, level))
                if (isError) unreadState.value += 1
            }
            versionState.value += 1
        }
    }

    /** A new connection (a start, a switch, a restore): «Подключение #N», numbered within this process. */
    fun beginConnection() = section("Подключение #${synchronized(lock) { ++connections }}")

    fun beginDeploy() = section(DEPLOY_LABEL)

    private fun section(label: String) {
        val now = clock()
        synchronized(lock) {
            addLocked(LogEntry(nextId++, now, SECTION_KEY, label, separator = true))
            versionState.value += 1
        }
    }

    fun snapshot(): List<LogEntry> = synchronized(lock) { records.toList() }

    /**
     * B5g: the records an earlier process left (LogTail) go in front of this one's, under «Перезапуск приложения»; they
     * count as read. The newest are kept when they all do not fit. [lastExit] says why that process ended (LastExit),
     * given the time of the newest record it left: one record under the heading, and nothing when it gives nothing. A
     * process that recorded nothing left its own heading last, with the reason under it: this one's heading takes its
     * place and the reason stays, since it is the end of the process that wrote the records above it — so opening the
     * app again and again adds no row of headings (the device check), and [lastExit], which would then speak of a
     * process that recorded nothing, is not asked. True when it was asked, whatever it said.
     */
    fun restore(earlier: List<LogEntry>, lastExit: (sinceMs: Long) -> String? = { null }): Boolean {
        val carried = earlier.lastOrNull()
            ?.takeIf { it.key == EXIT_KEY && earlier.getOrNull(earlier.size - 2).isRestart() }
        val body = if (carried == null) earlier else earlier.dropLast(1)
        val kept = body.dropLastWhile { it.isRestart() }
        if (kept.isEmpty()) return false
        val now = clock()
        val asked = kept.size == body.size
        val reason = when {
            !asked -> carried
            else -> lastExit(kept.last().timeMs)?.take(MAX_TEXT)?.takeIf(String::isNotEmpty)
                ?.let { LogEntry(0, now, EXIT_KEY, it) }
        }
        synchronized(lock) {
            val current = records.toList()
            records.clear()
            kept.forEach { records.addLast(it.copy(id = nextId++)) }
            records.addLast(LogEntry(nextId++, now, SECTION_KEY, RESTART_LABEL, separator = true))
            reason?.let { records.addLast(it.copy(id = nextId++)) }
            current.forEach(records::addLast)
            while (records.size > capacity) records.removeFirst()
            versionState.value += 1
        }
        return asked
    }

    private fun LogEntry?.isRestart() = this != null && separator && message == RESTART_LABEL

    fun clear() {
        synchronized(lock) {
            records.clear()
            unreadState.value = 0
            versionState.value += 1
        }
    }

    fun markErrorsRead() {
        unreadState.value = 0
    }

    private fun addLocked(entry: LogEntry) {
        records.addLast(entry)
        if (records.size > capacity) records.removeFirst()
    }

    /** The same key and text among the last [FOLD_WINDOW] records since the last separator: counted, moved to the end. */
    private fun foldLocked(key: String, text: String, now: Long): Boolean {
        val last = records.lastIndex
        for (index in last downTo maxOf(0, last - FOLD_WINDOW + 1)) {
            val entry = records[index]
            if (entry.separator) return false
            if (entry.key == key && entry.message == text) {
                records.removeAt(index)
                records.addLast(entry.copy(timeMs = now, count = entry.count + 1))
                return true
            }
        }
        return false
    }

    companion object {
        const val CAPACITY = 500
        const val MAX_TEXT = 1_024
        const val FOLD_WINDOW = 8
        const val SECTION_KEY = "section"
        const val RESTART_LABEL = "Перезапуск приложения"
        /** The heading of a deploy's lines (LogFilter's «Деплой»). */
        const val DEPLOY_LABEL = "Деплой"
        /** The record under [RESTART_LABEL]: why the process before it ended (LastExit). */
        const val EXIT_KEY = "app_exit"

        /** The app's log. */
        val app = LogBook()
    }
}

package com.csqtt.client

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.csqtt.client.ui.design.Tone
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.time.Instant
import java.time.ZoneId
import java.util.Date
import java.util.Locale

/**
 * S9 (card p3-b8-notices): one message of a profile's server, as the phone keeps it. [createdAt]: when the server's owner
 * wrote it (s, the server's clock — said as «сегодня 19:30»); [expiresAt]: when it goes (ms, the PHONE's clock: the
 * server sends the seconds left, so a phone whose clock is off neither hides a live message nor keeps a dead one);
 * [changedAt]: when the phone got an edit of a message it held (ms; 0 — never edited), said as «изменено …».
 */
internal data class ServerMessage(
    val id: String,
    val rev: Long,
    val text: String,
    val createdAt: Long,
    val expiresAt: Long,
    val read: Boolean = false,
    val changedAt: Long = 0L,
)

/**
 * A message with the profile it came to and that profile's name, as Home, the list and the notification show it. One
 * message held by several profiles — swg-panel sends one message to every server a person's configs reach, Primary and
 * Backup alike — is one [ProfileMessage]: [name] names them all, [profile] is the first.
 */
internal data class ProfileMessage(val profile: Int, val name: String, val message: ServerMessage)

/**
 * S9: what a profile keeps of its server's messages. A NOTICES event carries the server's WHOLE set for the password: it
 * replaces the profile's list — an (id, rev) the profile holds keeps whether it was read; any other is new and unread,
 * an edit of a held message too (the operator, 2026-12-16, «A: New again»), marked with the moment it came; a message the
 * set lacks is gone (deleted on the server). Text as the app shows it: plain, at most [TEXT_MAX] characters.
 */
internal object NoticeStore {
    const val TEXT_MAX = 1000
    const val MAX = 20

    /** The set a NOTICES event carries, its expiries on the phone's clock from [nowMs]; null when it does not read. */
    fun parseSet(json: String, nowMs: Long): List<ServerMessage>? = runCatching {
        val root = JSONObject(json)
        if (root.optInt("version", 0) != 1) return null
        val array = root.getJSONArray("notices")
        (0 until array.length()).mapNotNull { index ->
            val item = array.optJSONObject(index) ?: return@mapNotNull null
            val id = item.optString("id").takeIf { it.isNotEmpty() && it.length <= 32 } ?: return@mapNotNull null
            val rev = item.optLong("rev", 0L).takeIf { it > 0 } ?: return@mapNotNull null
            val text = clean(item.optString("text")).takeIf { it.isNotBlank() } ?: return@mapNotNull null
            val left = item.optLong("expires_in", 0L).takeIf { it > 0 } ?: return@mapNotNull null
            ServerMessage(id, rev, text, item.optLong("created_at", 0L), nowMs + left * 1000L)
        }.distinctBy { it.id }.take(MAX)
    }.getOrNull()

    /**
     * The profile's list after the server's [set], at [nowMs]. A message held at that rev keeps its expiry unless the
     * server's moved by more than [EXPIRY_SLACK_MS]: the seconds left are counted again at every set, a second off each time,
     * and the store would be written at every connection for nothing (B8's review, F6).
     */
    fun merge(held: List<ServerMessage>, set: List<ServerMessage>, nowMs: Long): List<ServerMessage> = set.map { sent ->
        val same = held.firstOrNull { it.id == sent.id }
        when {
            same == null -> sent
            same.rev == sent.rev -> sent.copy(
                read = same.read,
                changedAt = same.changedAt,
                expiresAt = if (kotlin.math.abs(sent.expiresAt - same.expiresAt) <= EXPIRY_SLACK_MS) same.expiresAt else sent.expiresAt,
            )
            else -> sent.copy(read = false, changedAt = nowMs)
        }
    }

    const val EXPIRY_SLACK_MS = 60_000L

    /** Of [merged], the messages new to the phone: not held at that (id, rev) — what a notification tells. */
    fun fresh(held: List<ServerMessage>, merged: List<ServerMessage>): List<ServerMessage> =
        merged.filter { message -> held.none { it.id == message.id && it.rev == message.rev } }

    /**
     * One message, whichever profile holds it: the same id, rev and text (a server's own ids are 16 random hex, so two
     * servers' messages meet only when swg-panel sent one message to both).
     */
    fun sameMessage(a: ServerMessage, b: ServerMessage): Boolean = a.id == b.id && a.rev == b.rev && a.text == b.text

    /**
     * A profile's list after its server's [set] ([merge]), where [others] are the messages the phone's other profiles hold:
     * one of them read is read here too, and one any profile held is not new — no second card, no second notification for
     * a message the person has already seen through another server. The second: what is new to the phone.
     */
    fun mergeAcross(
        held: List<ServerMessage>,
        set: List<ServerMessage>,
        others: List<ServerMessage>,
        nowMs: Long,
    ): Pair<List<ServerMessage>, List<ServerMessage>> {
        val merged = live(merge(held, set, nowMs), nowMs).map { message ->
            when {
                !message.read && others.any { it.read && sameMessage(it, message) } -> message.copy(read = true)
                // an edit that first reaches the phone through this server (the other profile held the older rev): it is
                // «изменено» here too, and sorted by when it came (the verify's V3)
                message.changedAt == 0L && others.any { it.id == message.id && it.rev < message.rev } -> message.copy(changedAt = nowMs)
                else -> message
            }
        }
        val fresh = fresh(held, merged).filter { message -> others.none { sameMessage(it, message) } }
        return merged to fresh
    }

    /** [list] with [only] read (null: all of them) — a mark that reaches every profile's copy of that message. */
    fun markRead(list: List<ServerMessage>, only: ServerMessage?): List<ServerMessage> =
        list.map { if (only == null || sameMessage(it, only)) it.copy(read = true) else it }

    /**
     * Every profile's live messages as one list, newest first by when they came (an edit's moment for an edit): a message
     * several profiles hold once, under all their names, read when any copy at its rev is. An edit reaches the phone through
     * the server it connects with, so another profile may still hold the message's older rev: the highest rev of an id is
     * the message, a lower one is no second entry (B8's review, F3). The same id at the same rev with another text — two
     * servers' own ids meeting, which 16 random hex never do in practice — stays two messages.
     */
    fun listed(perProfile: List<Triple<Int, String, List<ServerMessage>>>, nowMs: Long): List<ProfileMessage> {
        val out = mutableListOf<ProfileMessage>()
        fun named(seen: String, name: String) = if (name in seen.split(", ")) seen else "$seen, $name"
        for ((profile, name, messages) in perProfile) {
            for (message in live(messages, nowMs)) {
                val at = out.indexOfFirst { it.message.id == message.id && (it.message.rev != message.rev || it.message.text == message.text) }
                if (at < 0) {
                    out += ProfileMessage(profile, name, message)
                    continue
                }
                val seen = out[at]
                out[at] = when {
                    message.rev > seen.message.rev -> ProfileMessage(seen.profile, named(seen.name, name), message)
                    message.rev < seen.message.rev -> seen.copy(name = named(seen.name, name))
                    else -> seen.copy(
                        name = named(seen.name, name),
                        message = seen.message.copy(
                            read = seen.message.read || message.read,
                            changedAt = maxOf(seen.message.changedAt, message.changedAt),
                        ),
                    )
                }
            }
        }
        return out.sortedByDescending { if (it.message.changedAt > 0L) it.message.changedAt else it.message.createdAt * 1000L }
    }

    fun live(list: List<ServerMessage>, nowMs: Long): List<ServerMessage> = list.filter { it.expiresAt > nowMs }

    /** Plain text: a line end kept, every other control character dropped, cut at [TEXT_MAX] characters (code points). */
    fun clean(text: String): String {
        val kept = text.replace("\r\n", "\n").filter { it == '\n' || !Character.isISOControl(it) }
        val cut = kept.offsetByCodePointsOrEnd(TEXT_MAX)
        return kept.substring(0, cut).trimEnd()
    }

    private fun String.offsetByCodePointsOrEnd(count: Int): Int =
        if (codePointCount(0, length) <= count) length else offsetByCodePoints(0, count)

    fun encode(list: List<ServerMessage>): String = JSONArray().apply {
        list.forEach { m ->
            put(
                JSONObject()
                    .put("id", m.id).put("rev", m.rev).put("text", m.text).put("created_at", m.createdAt)
                    .put("expires_at", m.expiresAt).put("read", m.read).put("changed_at", m.changedAt),
            )
        }
    }.toString()

    fun decode(raw: String?): List<ServerMessage> {
        if (raw.isNullOrBlank()) return emptyList()
        return runCatching {
            val array = JSONArray(raw)
            (0 until array.length()).mapNotNull { index ->
                val item = array.optJSONObject(index) ?: return@mapNotNull null
                ServerMessage(
                    id = item.optString("id").takeIf { it.isNotEmpty() } ?: return@mapNotNull null,
                    rev = item.optLong("rev", 1L),
                    text = clean(item.optString("text")),
                    createdAt = item.optLong("created_at", 0L),
                    expiresAt = item.optLong("expires_at", 0L),
                    read = item.optBoolean("read", false),
                    changedAt = item.optLong("changed_at", 0L),
                )
            }
        }.getOrDefault(emptyList())
    }
}

/** S9: the lines a message is told with — when it came, and until when it is shown (F-HomeMessage, F-Messages). */
internal object MessageTimes {
    private val ru = Locale.forLanguageTag("ru")

    /** «сегодня 19:30», «вчера 08:05», «12 ноября»; an edit: «изменено сегодня 20:10». */
    fun came(message: ServerMessage, nowMs: Long): String {
        val edited = message.changedAt > 0L
        val at = if (edited) message.changedAt else message.createdAt * 1000L
        val day = dayWord(at, nowMs)
        val time = SimpleDateFormat("HH:mm", ru).format(Date(at))
        val said = if (day != null) "$day $time" else SimpleDateFormat("d MMMM", ru).format(Date(at))
        return if (edited) "изменено $said" else said
    }

    /** «до 2 декабря», «истекает завтра», «истекает сегодня». */
    fun until(message: ServerMessage, nowMs: Long): String = when (dayWord(message.expiresAt, nowMs)) {
        "сегодня" -> "истекает сегодня"
        "завтра" -> "истекает завтра"
        else -> "до " + SimpleDateFormat("d MMMM", ru).format(Date(message.expiresAt))
    }

    private fun dayWord(atMs: Long, nowMs: Long): String? {
        val days = dayNumber(atMs) - dayNumber(nowMs)
        return when (days) {
            0L -> "сегодня"
            -1L -> "вчера"
            1L -> "завтра"
            else -> null
        }
    }

    /** The calendar's own count of days, in the phone's time zone: the day after 31 December is one more. */
    private fun dayNumber(ms: Long): Long = Instant.ofEpochMilli(ms).atZone(ZoneId.systemDefault()).toLocalDate().toEpochDay()
}

/**
 * S9: the message's own notification (F-Notifications: «Сообщение от сервера», «Хельсинки: …», «Прочитать») — posted when a
 * set brings a new message while the app is not in front, the newest of them; «Прочитать» and a tap open the list. Read in
 * the app, it goes. Without the notification permission the message is still on «Главная».
 */
internal object ServerMessageNotice {
    private const val CHANNEL_ID = CsqttConstants.Notifications.MESSAGES_CHANNEL_ID
    private const val NOTIFICATION_ID = CsqttConstants.Notifications.MESSAGES_NOTIFICATION_ID

    fun post(context: Context, newest: ProfileMessage) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            return
        }
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, context.getString(R.string.channel_messages), NotificationManager.IMPORTANCE_DEFAULT).apply {
                description = context.getString(R.string.channel_messages_about)
            },
        )
        val open = PendingIntent.getActivity(
            context,
            9,
            Intent(context, MainActivity::class.java)
                .putExtra(MainActivity.EXTRA_MESSAGES, true)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val title = context.getString(R.string.messages_notice_title)
        val line = context.getString(R.string.messages_notice_line, newest.name, newest.message.text.replace('\n', ' '))
        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_c)
            // news, not a state: the working blue
            .setColor(toneColor(context, Tone.Working))
            .noticeShape(context, title, line, newest.name)
            .setContentIntent(open)
            .addAction(0, context.getString(R.string.messages_notice_read), open)
            .setAutoCancel(true)
            .setCategory(NotificationCompat.CATEGORY_MESSAGE)
            .build()
        runCatching { manager.notify(NOTIFICATION_ID, notification) }
    }

    fun cancel(context: Context) {
        runCatching { context.getSystemService(NotificationManager::class.java)?.cancel(NOTIFICATION_ID) }
    }
}

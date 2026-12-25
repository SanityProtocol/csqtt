package com.csqtt.client

import com.csqtt.deploy.inspect.ServerTitle
import com.csqtt.deploy.run.BackupSeal
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Base64
import java.util.Locale

/**
 * A backup of csqttPanel as «Создать новый» takes it (card p3-backup): the file opened on this phone, by the format's own rules
 * (rust-server/backup.rs `open`), and what the form shows of it. [content] is what goes to the new server, sealed for one run
 * (BackupSeal): everybody's passwords are in it, so it is in memory alone, with the form's own.
 */
internal class ServerCopy(
    val content: ByteArray,
    /** Unix seconds. */
    val madeAt: Long,
    val clients: Int,
    val groups: Int,
    val rules: Int,
    /** Where the copy's links lead; "" in an old export, which does not say. */
    val host: String,
    /** 0: not said. */
    val port: Int,
    val webPort: Int,
    val mainPassword: Boolean,
    /** Its server let old apps in by DTLS; by WRAP. */
    val lockOff: Boolean,
    val wrapOn: Boolean,
    /** Its panel had a certificate of an authority. */
    val issued: Boolean = false,
    /** An export of 2.5 or 2.6.0. */
    val old: Boolean = false,
    /** The name its server had ([ServerTitle]); "" for none. */
    val serverTitle: String = "",
) {
    /** «Копия от 21 декабря, 09:12». */
    fun title(zone: ZoneId = ZoneId.systemDefault(), now: Instant = Instant.now()): String {
        val at = Instant.ofEpochSecond(madeAt).atZone(zone)
        val pattern = if (at.year == now.atZone(zone).year) "d MMMM, HH:mm" else "d MMMM yyyy, HH:mm"
        return "Копия от ${DateTimeFormatter.ofPattern(pattern, Locale.forLanguageTag("ru")).format(at)}"
    }

    /** «24 клиента, 3 группы, 2 правила». */
    val inside: String get() = listOfNotNull(
        "$clients ${ServerTexts.plural(clients, "клиент", "клиента", "клиентов")}",
        "$groups ${ServerTexts.plural(groups, "группа", "группы", "групп")}".takeIf { groups > 0 },
        "$rules ${ServerTexts.plural(rules, "правило", "правила", "правил")}".takeIf { rules > 0 },
    ).joinToString(", ")

    /** The line of the form's «Будет». */
    val will: String get() = "Из копии вернутся: $inside и настройки сервера."

    override fun toString() = "ServerCopy($inside)"

    /** What reading a file comes to. */
    sealed interface Read {
        class Opened(val copy: ServerCopy) : Read

        /** Its password is asked, and [open] tries one. */
        class Locked(private val salt: ByteArray, private val nonce: ByteArray, private val rounds: Int, private val sealed: ByteArray) : Read {
            /** Slow by design: off the main thread. */
            fun open(password: String): Read {
                val key = BackupSeal.key(password, salt, rounds)
                val plain = runCatching { BackupSeal.open(sealed, key, nonce) }.getOrNull() ?: return Refused(WRONG_PASSWORD)
                return content(String(plain, Charsets.UTF_8))
            }
        }

        class Refused(val text: String) : Read
    }

    companion object {
        /** backup.rs FILE_LIMIT_BYTES, ITERATIONS. */
        const val FILE_LIMIT = 11 * 1024 * 1024
        private const val ROUNDS_MAX = 6_000_000
        private const val FIRST_LINE = 4096
        private const val EXPORT_VERSION = 2
        private const val ISSUED = "issued"

        const val DAMAGED = "Файл повреждён или скачан не полностью. Возьмите другую копию."
        const val NOT_OURS = "Это не копия csqttPanel."
        const val TOO_BIG = "Файл больше 8 МБ: это не копия csqttPanel."
        const val WRONG_PASSWORD = "Пароль не подошёл."
        const val NO_CLIENTS = "В этой копии нет клиентов: новый сервер из неё не сделать."
        private const val NEWER = "Копия сделана в более новой версии%s. Сначала обновите приложение."

        fun read(file: ByteArray): Read {
            if (file.size > FILE_LIMIT) return Read.Refused(TOO_BIG)
            val text = String(file, Charsets.UTF_8).trim()
            // the other panel's file is not one JSON object: its first line says whose it is
            val first = text.lineSequence().first()
            if (first.length <= FIRST_LINE) json(first)?.optString("product")?.takeIf { it.isNotEmpty() && it != BackupSeal.PRODUCT }?.let { return other(it) }
            val shape = json(text) ?: return Read.Refused(if (text.startsWith("{")) DAMAGED else NOT_OURS)
            val product = shape.optString("product")
            if (!shape.has("product")) return export(shape, text)
            if (product != BackupSeal.PRODUCT) return other(product)
            val number = shape.optInt("backup", 0)
            if (number < 1) return Read.Refused(DAMAGED)
            if (number > BackupSeal.FORMAT) {
                val by = shape.optString("made_by").filter { it in '0'..'9' || it in 'a'..'z' || it in 'A'..'Z' || it == '.' || it == '-' }.take(20)
                return newer(by)
            }
            val data = shape.optString("data")
            if (sha256(data.toByteArray()) != shape.optString("sha256")) return Read.Refused(DAMAGED)
            val locked = shape.optJSONObject("locked") ?: return content(data)
            return runCatching {
                val decoder = Base64.getDecoder()
                val rounds = locked.getInt("iter").also { require(it in 1..ROUNDS_MAX) }
                Read.Locked(decoder.decode(locked.getString("salt")), decoder.decode(locked.getString("nonce")).also { require(it.size == 12) }, rounds, decoder.decode(data))
            }.getOrElse { Read.Refused(DAMAGED) }
        }

        private fun json(text: String): JSONObject? = runCatching { JSONObject(text) }.getOrNull()

        private fun other(product: String) =
            Read.Refused(if (product == "swgPanel") "Это копия swgPanel. Её восстанавливают в swgPanel." else NOT_OURS)

        private fun newer(by: String) = Read.Refused(NEWER.format(if (by.isEmpty()) "" else " ($by)"))

        private fun sha256(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

        /** What a file holds once it is open: `Content` of backup.rs. */
        private fun content(text: String): Read {
            val shape = json(text) ?: return Read.Refused(DAMAGED)
            val store = shape.optJSONObject("store")
            val server = shape.optJSONObject("server")
            val madeAt = shape.optLong("made_at")
            if (store == null || server == null || madeAt <= 0) return Read.Refused(DAMAGED)
            return Read.Opened(
                ServerCopy(
                    text.toByteArray(), madeAt, store.optJSONObject("passwords")?.length() ?: 0, store.optJSONObject("groups")?.length() ?: 0,
                    store.optJSONObject("routing_rules")?.length() ?: 0, server.optString("host").trim(), server.optInt("port"), server.optInt("web_port"),
                    store.optString("main_password").isNotEmpty(), store.optBoolean("ice_lock_off"), store.optBoolean("dtls_only_off"),
                    issued = server.optString("cert") == ISSUED, serverTitle = ServerTitle.clean(server.optString("title")),
                ),
            )
        }

        /** An export of 2.5 or 2.6.0. */
        private fun export(shape: JSONObject, text: String): Read {
            if (!shape.has("version") || !shape.has("exported_at") || listOf("clients", "main_password", "dns").none(shape::has)) return Read.Refused(NOT_OURS)
            if (shape.optInt("version") > EXPORT_VERSION) return newer("")
            val clients = shape.optJSONArray("clients") ?: JSONArray()
            if (clients.length() == 0) return Read.Refused(NO_CLIENTS)
            // the port its server had: the one most of its clients name
            val ports = (0 until clients.length()).mapNotNull { clients.optJSONObject(it)?.optInt("dtls_port")?.takeIf { port -> port > 0 } }
            return Read.Opened(
                ServerCopy(
                    text.toByteArray(), shape.optLong("exported_at"), clients.length(), shape.optJSONObject("groups")?.length() ?: 0,
                    shape.optJSONObject("routing_rules")?.length() ?: 0, "", ports.groupingBy { it }.eachCount().maxByOrNull { it.value }?.key ?: 0, 0,
                    shape.optString("main_password").isNotEmpty(), lockOff = false, wrapOn = false, old = true,
                ),
            )
        }
    }
}

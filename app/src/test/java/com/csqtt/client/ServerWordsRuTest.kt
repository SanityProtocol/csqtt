package com.csqtt.client

import com.csqtt.deploy.bundle.Bundle
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The rest of «Сервер»'s English in the app's own Russian (P3 plan §0 item 26c's b1 and b2; the operator, 2026-12-10: «Yes, a
 * small next card»): what a running card waits for, and why an installation is in its state, in its «Подробнее».
 */
class ServerWordsRuTest {
    private val names = listOf("systemd", "Docker", "UDP", "unattended-upgr")

    private fun latin(text: String): String = names.fold(text) { rest, name -> rest.replace(name, " ") }.filter { it in 'a'..'z' || it in 'A'..'Z' }

    /** Our server on the box, its unit's fields as [fields] set them (`key=value` replacing the stock line's own). */
    private fun stateLine(vararg fields: Pair<String, String>): String {
        val lines = Reports.ours("0a1b2c", 1).map { line ->
            if (!line.startsWith("CSQTT_INV|unit|")) line
            else fields.fold(line) { now, (key, value) -> now.replace(Regex("\\|$key=[^|]*"), "|$key=$value") }
        }
        return InstanceViews.of(Reports.box(Reports.report(more = lines)), 3, "203.0.113.5", emptyList()).single().let { InstanceViews.stateLine(it.entry.installation) }
    }

    @Test
    fun `a server that stopped or failed says why in «Подробнее», in Russian`() {
        for ((fields, said) in listOf(
            listOf("active" to "failed", "sub" to "failed", "result" to "exit-code", "status" to "1") to "завершился с ошибкой (код 1)",
            listOf("active" to "failed", "sub" to "failed", "result" to "signal", "status" to "9") to "остановлен сигналом 9",
            // a pre-step that failed with another code: the main process's status is 0, no code (the review's F1)
            listOf("active" to "failed", "sub" to "failed", "result" to "exit-code", "status" to "0", "pre_status" to "1") to "ошибка при запуске",
            listOf("active" to "failed", "sub" to "failed", "result" to "exit-code", "status" to "203") to "нет файла сервера",
            listOf("active" to "failed", "sub" to "failed", "result" to "exit-code", "pre_status" to "21") to "сеть сервера не поднялась (код 21)",
            listOf("active" to "failed", "sub" to "failed", "result" to "start-limit-hit", "status" to "0") to "слишком много перезапусков подряд",
            listOf("active" to "inactive", "sub" to "dead", "file_state" to "disabled") to "не запускается при загрузке",
        )) {
            val line = stateLine(*fields.toTypedArray())
            assertTrue("$fields: $line", line.contains(said))
            assertEquals(line, "", latin(line))
        }
    }

    @Test
    fun `the notes the classifier gives have their Russian, and one this build does not know says nothing`() {
        for ((detail, said) in listOf(
            "binary missing" to "нет файла сервера", "network-up exit 21" to "сеть сервера не поднялась (код 21)",
            "tun-recover exit 23" to "интерфейс сервера не восстановлен (код 23)", "disabled" to "не запускается при загрузке",
            "exit 137" to "завершился с ошибкой (код 137)", "exit-code, status 1" to "завершился с ошибкой (код 1)",
            "exit-code, status 0" to "ошибка при запуске", "exit-code" to "ошибка при запуске", "status 0" to "ошибка при запуске",
            "status 2" to "завершился с ошибкой (код 2)", "timeout" to "не уложился в отведённое время", "oom-kill" to "остановлен: не хватило памяти",
            "signal" to "остановлен сигналом", "signal, status 9" to "остановлен сигналом 9", "resources" to "systemd не смог подготовить запуск",
            "protocol" to "не сообщил о готовности", "start-limit-hit" to "слишком много перезапусков подряд",
            "core-dump, status 11" to "аварийно завершился (сигнал 11)", "watchdog" to "завис и был остановлен", "created" to "контейнер не запущен",
            "paused" to "контейнер на паузе", "serving outside its unit" to "работает в обход своей службы",
            "no unit or container" to "без службы и контейнера", "Docker остановлен" to "Docker остановлен",
        )) assertEquals(detail, said, ServerTexts.stateNote(detail))
        assertNull(ServerTexts.stateNote(""))
        assertNull("a note no row knows: the state alone", ServerTexts.stateNote("dead"))
    }

    @Test
    fun `what a running card waits for is Russian for every beat run sh sends`() {
        val script = Bundle.bytes("run.sh").toString(Charsets.UTF_8)
        val beats = Regex("""run_beat_start\s+"([^"]*)"""").findAll(script).map { it.groupValues[1] }.toSet()
        assertEquals(setOf("step \$st_i of \${st_n:-3}", "the package lock", "the package manager",
            // card p3-create-swg: swgPanel's download, install and removal
            "github.com", "the swgPanel installer", "the swgPanel uninstaller"), beats)
        // run_beat_start adds the lock's holder after the lock's name: «the package lock: unattended-upgr (812)» (the review's F3:
        // the form read from the script, so a changed separator fails here)
        assertTrue("run_beat_start's holder form", "rb_what=\"\$1: \$rb_who\"" in script)
        for ((beat, said) in listOf(
            "step 2 of 3" to "шаг 2 из 3", "the package lock" to "другая установка пакетов на сервере",
            "the package lock: unattended-upgr (812)" to "другая установка пакетов на сервере — unattended-upgr (812)",
            "the package manager" to "установка пакетов",
        )) assertEquals(beat, said, RunTexts.waiting(beat))
        assertNull("a beat this build does not know shows no line", RunTexts.waiting("the frobnicator"))
    }
}

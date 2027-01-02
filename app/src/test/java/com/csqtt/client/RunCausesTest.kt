package com.csqtt.client

import com.csqtt.deploy.bundle.Bundle
import com.csqtt.deploy.run.Core
import com.csqtt.deploy.run.UpdateRun
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Every failure a run can end with, in the app's own Russian (P3 plan §0 item 26c): the causes are read from the very
 * `run.sh` and `lib/authkey.sh` this build uploads, so a new English cause there fails this test until it has its row.
 */
class RunCausesTest {
    private companion object {
        const val UNIT = "sanity-csqtt-3f2a1c.service"
        const val CTR = "sanity-csqtt-3f2a1c"
        const val STATE = "/var/lib/sanityprotocol/csqtt/3f2a1c"
        const val RELEASE = "/opt/sanityprotocol/csqtt/3f2a1c/releases/2.6.0-0a1b2c3d"

        /** A name, port, path or id a cause carries: the card may show it as it is. */
        val NAMES = mapOf(
            "rr_port" to "51820", "rs_p" to "51820", "iv_port" to "51820", "iv_web" to "8443", "rr_holder" to "nginx",
            "rr_net" to "10.77.3.0/24", "rr_hit" to "10.77.0.0/16", "rr_own" to "csq3", "cr_iface" to "csq3", "rs_iface" to "csq3",
            "iv_iface" to "csq3", "rr_unit" to UNIT, "cr_unit" to UNIT, "in_unit" to UNIT, "up_unit" to UNIT, "iv_unit" to UNIT,
            "rb_unit" to "csqtt-docker-prereq.service", "cr_mv_unit" to "csqtt.service", "rr_bin" to "/usr/local/bin/csqtt",
            "hf_r" to "51820/udp", "cr_id" to "3f2a1c", "up_id" to "3f2a1c", "rm_id" to "3f2a1c", "rs_id" to "3f2a1c", "rt_id" to "3f2a1c",
            "cv_id" to "3f2a1c", "cv_ctr" to CTR, "cv_key" to "CSQTT_WEB_PASS", "cv_to" to "docker", "cs_why" to "$UNIT is not active", "CV_GUARD" to "/etc/systemd/system/sanityprotocol-convert.service",
            "le_id" to "3f2a1c", "rbm_id" to "3f2a1c", "ct_id" to "3f2a1c", "cr_of" to "20261210120000-ab12", "cr_made_by" to "20261210130000-cd34",
            "cr_slot" to "2", "rs_slot" to "2", "cr_who" to "sanity-csqtt-7a7a7a.service", "rs_who" to "sanity-csqtt-7a7a7a.service",
            "RUN_DIR" to "/var/lib/sanityprotocol/csqtt-deploy/20261224-1", "cr_state" to STATE, "in_state" to STATE, "cr_release" to RELEASE, "up_new" to RELEASE, "up_old" to RELEASE,
            "rc_new" to RELEASE, "cr_mv_dropin" to "/etc/systemd/system/csqtt.service.d/sanity-move.conf", "cr_mv_store" to "/etc/csqtt",
            "fr_v" to "/etc/csqtt", "cr_mv_role" to "main", "fr_role" to "main", "cr_mv_ctr" to CTR, "cr_ctr" to CTR, "rs_ctr" to CTR,
            "rt_ctr" to CTR, "up_ctr" to CTR, "iv_c" to CTR, "MV_STOCK" to "/var/lib/sanityprotocol/stock-", "cr_f" to "web_cert.pem",
            "UP_PENDING" to "$STATE/update.pending", "MF" to "$STATE/manifest.json", "LE_HOOK" to "/opt/sanityprotocol/le/le-hook.sh",
            "le_panel" to "192.168.1.10", "LE_CERTBOT" to "3.0.1", "rb_code" to "B14", "rs_up" to "/tmp/csqtt-run.aB3x",
            "ak_dir" to "/root/.ssh", "ak_file" to "/root/.ssh/authorized_keys", "iv_name" to "UDP", "iv_pid" to "4243",
            "iv_holders" to "4242 ", "fr_live" to " 4242", "2" to "https://example.com/rootfs.tar.gz",
            "rbm_cur" to "/opt/sanityprotocol/csqtt/vkcard/current", "rbm_to" to "/opt/sanityprotocol/csqtt/vkcard/releases/2.6.0-0a1b2c3d",
            "rbm_unit" to "/etc/systemd/system/sanity-csqtt-vkcard.service",
            // card p3-move-twice
            "as_v" to "csqtt.service", "cr_has" to "3", "cr_had" to "14",
            // card p3-create-swg
            "sf_ref" to "main", "si_role" to "master", "si_method" to "bare", "si_rc" to "1", "su_left" to " swg-panel-server.service swg-node",
            "su_rc" to "0",
            // the owner's own certificate: the server's own Russian, its field before it
            "cj_why" to "key: Ключ не от этого сертификата",
        )

        /** A program's own words a cause carries: never on the card (they go to the report). */
        val WORDS = mapOf("cr_said" to "bash: cannot execute binary file", "up_said" to "bash: cannot execute binary file",
            "rs_said" to "bash: cannot execute binary file", "rbm_why" to "its --config-dir is not /var/lib/sanityprotocol/csqtt/vkcard",
            // a reason of inst_verify's that a cause quotes: said in its own Russian, its English never on the card
            "up_why" to "$UNIT is not active", "cr_why" to "its container $CTR is not running: exec format error",
            "cv_said" to "bash: cannot execute binary file", "cv_why" to "its container $CTR is not running: exec format error")

        /** `$(…)` in a cause, by its command: a name, or a program's words. */
        val COMMANDS = mapOf(
            "apt_lock_holder" to ("unattended-upgr (812)" to true), "readlink" to (RELEASE to true), "python3" to ("Python 3.8.10" to true),
            "plan" to ("frobnicate" to true), "inst_start_lines" to ("Failed to start the server" to false),
            "dk_lines" to ("exec format error" to false), "cv_lines" to ("exec format error" to false), "head" to ("cp: No space left on device" to false),
            "up_where_runs" to ("activating" to false), "grep" to ("Certbot failed to authenticate some domains" to false),
            "tail" to ("ERROR: Could not find a version" to false), "cat" to ("Ключ не от этого сертификата" to true),
        )

        /** The causes that only pass another one on: each of those is read where it is made. */
        val PASSING = setOf("\$1", "\$cr_why", "\$rs_why", "\$rt_why", "\$le_why", "\$rc_cause", "\$cs_why", "\$cj_note")

        /** Words a card may hold in Latin letters: the names of programs and protocols. */
        val VOCABULARY = listOf("Let's Encrypt", "net.ipv4.ip_forward", "iptable_nat", "xt_TCPMSS", "python3-venv", "python3", "Python",
            "certbot", "firewalld", "iptables", "systemd", "Docker", "sysctl", "venv", "ufw", "CSQTT", "ACME", "IPv4", "TUN/TAP", "TUN",
            "NAT", "UDP", "TCP", "VPN", "VPS", "IP", "sqc", "swgPanel", "Ubuntu", "Debian")

        fun script(name: String) = Bundle.bytes(name).toString(Charsets.UTF_8).replace(Regex("\\\\\n\\s*"), " ")

        /** The double-quoted string that starts at [from] (after its quote), `$(…)` with quotes of its own inside it whole. */
        fun quoted(text: String, from: Int): String {
            var at = from
            var depth = 0
            var inner = false
            while (at < text.length) {
                val c = text[at]
                when {
                    c == '\\' -> at++
                    depth > 0 && c == '"' -> inner = !inner
                    !inner && c == '$' && text.getOrNull(at + 1) == '(' -> { depth++; at++ }
                    depth > 0 && !inner && c == ')' -> depth--
                    depth == 0 && c == '"' -> return text.substring(from, at)
                }
                at++
            }
            error("no end to the string at $from")
        }

        fun literals(text: String, call: Regex): List<String> = text.lines().filterNot { it.trim().startsWith("#") }.flatMap { line ->
            call.findAll(line).map { quoted(line, it.range.last + 1) }.toList()
        }

        /** Every cause run.sh can end a run with, as it is written (its variables in it). */
        fun runShCauses(): List<String> {
            val text = script("run.sh")
            val verify = text.substringAfter("\ninst_verify() {").substringBefore("\n}\n")
            return (literals(text, Regex("""(?:run_result failed-[a-z-]+|\bcr_fail|\brt_fail|\bup_back|\bup_rollback|\ble_keep|csqtt_emit START (?:refused|failed))\s+"""")) +
                literals(text, Regex("""run_result ok\s+"""")).map { it.removePrefix("the panel keeps its own certificate: ") }.filter { it.isNotEmpty() } +
                literals(verify, Regex("""\becho\s+"""")) + literals(text, Regex("\\b(?:le_why|rc_cause)=\""))).distinct()
        }

        /**
         * [cause] with its variables filled: one way for each, two where a default stands beside it (`${x:-…}`). The
         * second of each pair: whether the value may show on the card (a name), or must not (a program's words).
         */
        fun filled(cause: String): List<Pair<String, List<Pair<String, Boolean>>>> {
            var ways = listOf("" to emptyList<Pair<String, Boolean>>())
            var at = 0
            fun add(options: List<Pair<String, Boolean>>) {
                ways = ways.flatMap { (text, used) -> options.map { (value, name) -> text + value to used + (value to name) } }
            }
            while (at < cause.length) {
                val c = cause[at]
                if (c == '$' && cause.getOrNull(at + 1) == '(') {
                    val end = run { var depth = 0; var i = at; while (true) { if (cause[i] == '(') depth++; if (cause[i] == ')' && --depth == 0) break; i++ }; i }
                    val command = cause.substring(at + 2, end).trim().substringBefore(' ')
                    add(listOf(checkNotNull(COMMANDS[command]) { "give \$($command …) a sample" }))
                    at = end + 1
                } else if (c == '$' && cause.getOrNull(at + 1) == '{') {
                    val end = cause.indexOf('}', at)
                    val body = cause.substring(at + 2, end)
                    val name = body.takeWhile { it.isLetterOrDigit() || it == '_' }
                    val value = sample(name, cause)
                    add(when {
                        body.startsWith("$name:-") -> listOf(value, body.substringAfter(":-") to false)
                        body.startsWith("$name##*/") -> listOf(value.first.substringAfterLast('/') to true)
                        body.startsWith("$name%/*") -> listOf(value.first.substringBeforeLast('/') to true)
                        else -> listOf(value)
                    })
                    at = end + 1
                } else if (c == '$') {
                    val name = cause.substring(at + 1).let { rest -> if (rest.first().isDigit()) rest.take(1) else rest.takeWhile { it.isLetterOrDigit() || it == '_' } }
                    add(listOf(sample(name, cause)))
                    at += 1 + name.length
                } else {
                    ways = ways.map { (text, used) -> text + c to used }
                    at++
                }
            }
            return ways
        }

        /** `$1` is what the function was given: a cause passed on (`$1; …`), else a role or an id. */
        fun sample(name: String, cause: String): Pair<String, Boolean> = when {
            name == "1" && cause.startsWith("\$1;") -> "the new build does not serve: $UNIT is not active" to false
            name == "1" -> "main" to true
            name in WORDS -> WORDS.getValue(name) to false
            else -> checkNotNull(NAMES[name]) { "give \$$name a sample" } to true
        }

        /**
         * What [shown] holds in Latin letters once the names are taken out: [names], the programs' names, and every token
         * of [cause] (the cause as it was filled) shaped as a name — a path, a unit, an id, an address.
         */
        fun latin(shown: String, names: List<String>, cause: String = ""): String {
            val tokens = cause.split(' ').map { it.trim(',', ';', ':', '(', ')') }.filter { token -> token.any { it in "/.-_" || it.isDigit() } }
            var rest = shown
            for (name in (names + tokens + VOCABULARY).filter { it.isNotEmpty() }.sortedByDescending { it.length }) rest = rest.replace(name, " ")
            return rest.filter { it in 'a'..'z' || it in 'A'..'Z' }
        }
    }

    @Test
    fun everyCauseRunShCanEndARunWithIsSaidInRussianKeepingItsNamesAndNotItsProgramsWords() {
        val causes = runShCauses()
        assertTrue("run.sh's causes read: ${causes.size}", causes.size > 130)
        val failures = ArrayList<String>()
        for (cause in causes.filterNot { it in PASSING }) {
            for ((text, used) in filled(cause)) {
                val said = RunCauses.say(text)
                if (said == null) {
                    failures += "no row: $text"
                    continue
                }
                val left = latin(said, used.filter { it.second }.map { it.first.trim() }, text)
                if (left.isNotEmpty()) failures += "Latin «$left» in «$said» (of $text)"
                used.filterNot { it.second }.filter { it.first in said }.forEach { failures += "the program's words «${it.first}» in «$said»" }
            }
        }
        assertTrue(failures.joinToString("\n"), failures.isEmpty())
    }

    @Test
    fun aCopyTheServerRefusesIsSaidInItsOwnWords() {
        assertEquals("Сервер не принял копию: файл повреждён или скачан не полностью. Возьмите другую копию. Подробности в отчёте",
            RunCauses.say("the copy is not taken: Файл повреждён или скачан не полностью. Возьмите другую копию. Ничего не изменилось."))
    }

    @Test
    fun aRefusedCertificateIsSaidInTheServersOwnWords() {
        assertEquals("Ключ не от этого сертификата", RunCauses.say("own certificate, key: Ключ не от этого сертификата"))
        assertEquals(mapOf("panel" to "Сертификат выдан на a.example, а панель открывается по 203.0.113.5"),
            CreateTexts.refusedFiles("own certificate, host: Сертификат выдан на a.example, а панель открывается по 203.0.113.5"))
        assertEquals(mapOf(CreateTexts.KEY to "Ключ закрыт паролем: панель не сможет его открыть"),
            CreateTexts.refusedFiles("own certificate, key: Ключ закрыт паролем: панель не сможет его открыть"))
        assertEquals(emptyMap<String, String>(), CreateTexts.refusedFiles("cannot make /opt/x"))
    }

    @Test
    fun theCausesThatOnlyPassAnotherOnAreTheKnownOnes() {
        assertEquals(PASSING, runShCauses().filter { Regex("""\$[A-Za-z0-9_]+""").matches(it) }.toSet())
    }

    @Test
    fun theKeyScriptsRefusalsAreSaidInRussian() {
        val refusals = literals(script("lib/authkey.sh"), Regex("""\bak_fail\s+"""")).filterNot { it == "\$1" }
        assertTrue("authkey.sh's refusals read: ${refusals.size}", refusals.size >= 6)
        for (refusal in refusals) {
            val text = refusal.replace("\$ak_dir", "/root/.ssh").replace("\$ak_file", "/root/.ssh/authorized_keys")
            val said = RunCauses.say(text)
            assertNotNull(text, said)
            assertEquals(said, "", latin(said!!, listOf("/root/.ssh/authorized_keys", "/root/.ssh")))
        }
    }

    @Test
    fun theTrickyCausesGoToTheirOwnRows() {
        for ((cause, said) in listOf(
            "port 51820 is now held by the kernel (a VPN interface)" to "Порт 51820 теперь занят интерфейсом VPN. Проверьте сервер снова — приложение предложит другой порт",
            "port 51820 is now held by nginx" to "Порт 51820 теперь занят программой nginx. Проверьте сервер снова — приложение предложит другой порт",
            "the package lock is held by " to "Пакеты на сервере сейчас ставит другая программа. Дождитесь, пока она закончит, и повторите",
            "the core does not run here with this instance's flags: bash: x" to
                "Ядро CSQTT не запускается с настройками этой установки — возможно, у сервера другой процессор. Подробности в отчёте",
            "the core does not run here: bash: x" to "Ядро CSQTT не запускается на этом сервере — возможно, у него другой процессор. Подробности в отчёте",
            "Docker would not run $CTR: exec format error" to "Docker не запустил контейнер $CTR. Подробности в отчёте",
            "docker.service did not start" to "Не удалось запустить docker.service. Подробности в отчёте",
            "$UNIT did not start: " to "Не удалось запустить $UNIT. Подробности в отчёте",
            "$UNIT did not start on the new build: Failed" to "$UNIT не запускается на новой сборке. Подробности в отчёте",
            "the stock container $CTR would not stop" to "Контейнер прежней установки CSQTT $CTR не остановился. Остановите его и повторите",
            "the stock main container would not stop" to "Контейнер прежней установки CSQTT не остановился. Остановите его и удалите снова",
            "UDP 51820 is held by pids none (ours: 4243)" to "Сервер не открыл порт UDP 51820",
            "TCP 8443 is held by pids 4242 4250  (ours: 4243): docker said" to "Порт TCP 8443 заняли другие процессы (4242 4250): сервер его не открыл",
            "UDP 51820 is held by pids 4242 4243  (ours: 4243)" to "Порт UDP 51820 держит не только сервер: процессы 4242",
            "the panel listens on 127.0.0.1 only" to "Панель открыта только на 127.0.0.1 — сертификат ей не нужен",
            "the move was cut off" to "Перенос прервался",
            "sqc-3f2a1c does not serve in its new mode: its container $CTR is not running: exec format error" to
                "На новом месте сервер sqc-3f2a1c не заработал: контейнер $CTR не запущен",
            "its env sets export X in a form Docker and systemd read differently" to
                "Значение export X в настройках сервера Docker и systemd прочли бы по-разному: перенести такой сервер нельзя",
            "the move cut off before does not serve: its container $CTR is not running: exec format error" to
                "Прерванный ранее перенос не работает: контейнер $CTR не запущен",
            "the new build does not serve: $UNIT is not active; cannot switch back to $RELEASE" to
                "Новая сборка не работает: служба $UNIT не запущена; вернуться к прежней сборке $RELEASE не удалось",
            "the new build does not serve: $UNIT is not active; the store could not be put back: cp: No space" to
                "Новая сборка не работает: служба $UNIT не запущена; базу вернуть не удалось. Освободите место на диске сервера: база до обновления сохранена",
            "the new build does not serve: $UNIT is not active; the rollback did not serve either: the panel does not answer on 127.0.0.1:8443 (active, current -> $RELEASE)" to
                "Новая сборка не работает: служба $UNIT не запущена; после отката прежняя сборка тоже не работает: " +
                "панель сервера не отвечает на 127.0.0.1:8443",
            "the update to 2.6.1-0a1b2c3d left unfinished before does not serve: the server made no csq3" to
                "Прерванное ранее обновление до 2.6.1-0a1b2c3d не работает: сервер не создал интерфейс csq3",
            "bad instance id vkcard" to "Сервер не принял номер установки vkcard. Обновите приложение",
            // «Починить» of a server put in the app's folders by hand (P3 plan §0 item 26b, D3)
            "the unit of sqc-vkcard does not start it as the app's do: its ExecStart= has a --flag=value" to
                "Служба sqc-vkcard запускает сервер не так, как службы приложения: приложение её не меняло. Подробности в отчёте",
            "the build of sqc-vkcard is not known" to "Сборка сервера sqc-vkcard не определена: приложение не знает, как назвать её выпуск. Проверьте сервер снова",
        )) assertEquals(cause, said, RunCauses.say(cause))
    }

    @Test
    fun aComposedCauseWhoseReasonNoRowKnowsIsNoneOfOurs() {
        assertEquals(null, RunCauses.say("the new build does not serve: something new"))
        assertEquals(null, RunCauses.say("something new; cannot switch back to $RELEASE"))
    }

    @Test
    fun aStartTheServerRefusedIsSaidInRussianWithTheEnginesWordsInTheReportAlone() {
        assertEquals("Сервер не начал работу: работа 20261210120000-ab12 на сервере уже есть. Проверьте сервер снова",
            RunCauses.startRefused("run 20261210120000-ab12 exists"))
        assertEquals("Сервер не начал работу: сервер не ответил на запуск работы (код 126). Подробности в отчёте",
            RunCauses.startRefused("run.sh start gave no report (exit 126): sh: permission denied"))
        assertEquals("Сервер не начал работу — подробности в отчёте", RunCauses.startRefused("no room in /var"))
    }

    @Test
    fun aReadBackOfAPanelWithNoPasswordOfItsOwnSaysWhyAndWhatToDo() {
        // ReadBack's reason for an env with no CSQTT_WEB_PASS (HandmadeTest holds it from the engine's side; P3 plan §0 item 26b, D4)
        val none = RunCauses.readBack("the read-back has no web_pass", "vkcard")
        assertEquals("У панели сервера нет постоянного пароля — сервер задаёт новый при каждом запуске", none.fact)
        assertEquals("Задайте пароль панели (CSQTT_WEB_PASS) в /var/lib/sanityprotocol/csqtt/vkcard/env и перезапустите сервер", none.advice)
        assertEquals(RunCauses.Said("Настройки подключения с сервера прочитать не удалось"), RunCauses.readBack("the read-back has no udp_port", "vkcard"))
    }

    @Test
    fun theEnginesRefusalOfAnInstanceNotOfOursIsSaidInRussian() {
        // the operator's screenshot (2026-12-09): «Починить» of a hand-made instance, as the engine refuses it — of a name the
        // app does not work with since §0 item 26b (vkcard is one it takes)
        val text = listOf(
            "CSQTT_INV|exe|sha=${"ab".repeat(32)}|path=/opt/sanityprotocol/csqtt-vkcard/csqtt-server|size=1|label=v2.6.0|caption=1|startup=2.6.0|swg=1|mrtt=0",
            "CSQTT_INV|unit|id=sanity-csqtt-vk_card.service|load=loaded|active=active|sub=running|result=success|status=0|restarts=0|pid=0|" +
                "file_state=enabled|fragment=/etc/systemd/system/sanity-csqtt-vk_card.service|exec=/opt/sanityprotocol/csqtt-vkcard/csqtt-server|" +
                "exec_ok=1|flags=--listen 0.0.0.0:41234 --instance vkcard|pre=|pre_status=|env=",
        ).joinToString("\n") + "\nCSQTT_END|2\n"
        val inv = com.csqtt.deploy.inspect.Inventory.from((com.csqtt.deploy.wire.LineCodec.parse(text) as com.csqtt.deploy.wire.Report.Complete).lines)
        val install = com.csqtt.deploy.inspect.Classifier.classify(inv).installations.single()
        val refused = runCatching { UpdateRun.plan(install, inv, Core(ByteArray(1), "2.6.1")) }.exceptionOrNull()
        assertTrue(refused.toString(), refused is IllegalArgumentException)
        assertEquals("Установку ${install.name} создавало не это приложение, и работать с ней оно пока не умеет", RunCauses.engine(refused!!.message!!))
    }

    @Test
    fun aResultCardShowsTheAppsRussianAndNeverTheEnginesWords() {
        val request = RunRequest(Work.Repair, "sqc-3f2a1c")
        fun end(kind: String, cause: String) = RunEnd(request, "sqc-3f2a1c", kind, step = "verify", cause = cause)
        // a run's own cause: through the table, or said as the server's failure
        assertEquals("Служба $UNIT не запущена", RunTexts.shownCause(end("failed-cleaned", "$UNIT is not active")))
        assertEquals(RunCauses.SERVER_FAILED, RunTexts.shownCause(end("failed-rolled-back", "something run.sh says one day")))
        assertEquals("Файла сертификата нет на сервере", RunTexts.shownCause(end("failed-cleaned", "own certificate, cert: Файла сертификата нет на сервере")))
        assertEquals("", RunTexts.shownCause(end("failed-cleaned", "cancelled")))
        assertEquals("", RunTexts.shownCause(end("failed-cleaned", "")))
        // the app's own kinds: its sentence as it is
        assertEquals("Доступ к этому VPS по SSH не заполнен", RunTexts.shownCause(end(RunEnd.NOT_STARTED, "Доступ к этому VPS по SSH не заполнен")))
        assertEquals("Внутренняя ошибка приложения — подробности в «Логах»",
            RunTexts.shownCause(end(RunEnd.LOST, "Внутренняя ошибка приложения — подробности в «Логах»")))
    }

    @Test
    fun theEnginesWordsGoToTheReportAndAreKept() {
        val end = RunEnd(RunRequest(Work.Update, "sqc-3f2a1c"), "sqc-3f2a1c", RunEnd.NOT_STARTED, cause = RunCauses.startRefused("no room in /var"),
            detail = "no room in /var")
        val report = RunTexts.report(end, "Albania", "2.6.0")
        assertTrue(report, "\nПричина: Сервер не начал работу — подробности в отчёте\nПодробно: no room in /var\n" in "$report\n")
        val record = RunRecord(end.request, end.name, 1, end = end)
        assertEquals("no room in /var", RunRecord.decode(record.encode())!!.end!!.detail)
    }
}

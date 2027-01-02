package com.csqtt.client

/**
 * A run's failure in the app's own Russian (P3 plan §0 item 26c; the operator, 2026-12-09: «Russian on the card»). The
 * engine and the server script say why a run failed in English — `deploy-bundle/run.sh`'s causes, its start refusals, the
 * key script's refusals, the engine's own refusals. A result card says each in a sentence of its own: what happened and,
 * where there is one, what to do, keeping the names, ports, paths and ids the engine gave. The engine's words stay as they
 * are in the stored end and go to «Скопировать отчёт» (or «Логи») alone.
 *
 * One row per cause shape, matched against the whole cause. run.sh is uploaded by this app on every run, so the table and
 * the script always come from the same build: RunCausesTest reads `run.sh` and fails on any cause it can give without its
 * row here.
 */
internal object RunCauses {
    /** What a card says of a run.sh cause no row knows. */
    const val SERVER_FAILED = "Сервер сообщил о сбое — подробности в «Журнале» и в отчёте"

    /** What a card says of an engine refusal no row knows: followed by where its details are, [IN_REPORT] or [IN_LOGS]. */
    const val INTERNAL = "Внутренняя ошибка приложения"
    const val IN_REPORT = "в отчёте"
    const val IN_LOGS = "в «Логах»"

    /** The certificate's sheet could not read the server or have its files checked. */
    const val CERT_UNREAD = "Сервер не ответил на вопрос о сертификате — подробности $IN_LOGS"

    /** A cause in words: [fact], what happened; [advice], what to do ("" when the card's own lines and buttons say it). */
    data class Said(val fact: String, val advice: String = "") {
        val text: String get() = if (advice.isEmpty()) fact else "$fact. $advice"
    }

    /** run.sh's cause, a start refusal or the key script's refusal, in words; null when no row knows it. */
    fun said(cause: String): Said? = match(RUN, cause)

    fun say(cause: String): String? = said(cause)?.text

    /** The engine's own refusal (an exception's message) in words; null when no row knows it. */
    fun engine(message: String): String? = match(ENGINE, message)?.text

    /**
     * A read-back that failed (ReadBackFailed's reason), in words; [Said.advice] is "" when «Подключиться» again is what to do.
     * A panel with no password of its own in its env gets a new one at every start of its server (rust-server main.rs,
     * CSQTT_WEB_PASS), which no read-back can know: said so (P3 plan §0 item 26b, D4; the operator, 2026-12-10: «Say why»).
     */
    fun readBack(reason: String, instance: String): Said = if (reason == "the read-back has no web_pass") {
        Said("У панели сервера нет постоянного пароля — сервер задаёт новый при каждом запуске",
            "Задайте пароль панели (CSQTT_WEB_PASS) в /var/lib/sanityprotocol/csqtt/$instance/env и перезапустите сервер")
    } else Said("Настройки подключения с сервера прочитать не удалось")

    /**
     * Why a start that threw did not begin (2.6.1 item 13), as a fact to follow «Работа на сервере не началась:»: the link's
     * kinds as the link, the box's own error — the engine's upload words ([detail]) — as that, with what to do.
     */
    fun startFailed(kind: com.csqtt.deploy.ssh.SshFailure, detail: String): Said = when {
        kind == com.csqtt.deploy.ssh.SshFailure.TIMEOUT -> Said("сервер не ответил вовремя", "Сервер занят или связь с ним медленная: повторите позже")
        kind.retryable -> Said("связь оборвалась раньше")
        else -> match(UPLOAD, detail) ?: Said("сервер не принял файлы работы", "Подробности $IN_REPORT")
    }

    /** A start run.sh refused (StartOutcome.Refused): what the card says of it. */
    fun startRefused(reason: String): String =
        said(reason)?.let { "Сервер не начал работу: ${low(it.text)}" } ?: "Сервер не начал работу — подробности $IN_REPORT"

    /** [text] holds Russian: the app's own words (the engine's are English throughout). */
    fun russian(text: String): Boolean = text.any { it in 'а'..'я' || it in 'А'..'Я' || it == 'ё' || it == 'Ё' }

    /** [text] to follow a colon: its first letter lowered when it is Russian (a name that begins it stays as it is). */
    fun low(text: String): String = text.replaceFirstChar { if (it in 'А'..'Я' || it == 'Ё') it.lowercaseChar() else it }

    private class Row(pattern: String, val advice: String, val fact: (List<String>) -> String?) {
        val shape = Regex(pattern)
    }

    private fun match(rows: List<Row>, cause: String): Said? {
        val text = cause.trim()
        for (row in rows) {
            val found = row.shape.matchEntire(text) ?: continue
            return Said(row.fact(found.groupValues) ?: continue, row.advice)
        }
        return null
    }

    /** A reason a composite cause carries after its own words, in words to follow a colon; null when no row knows it. */
    private fun inner(cause: String): String? = said(cause)?.fact?.let(::low)

    private fun row(pattern: String, advice: String = "", fact: (List<String>) -> String?) = Row(pattern, advice, fact)

    private const val AGAIN = "Проверьте сервер снова"
    private const val UPDATE = "Обновите приложение"
    private const val WAIT_A_MINUTE = "Проверьте сервер через минуту"
    private const val RETRY = "Повторите"
    private const val DISK = "Проверьте, есть ли место на диске сервера"
    private const val DETAILS = "Подробности в отчёте"
    private const val STOP_IT = "Остановите его и повторите"
    private const val STOCK = "прежней установки CSQTT"

    /** What may follow a cause's own words: a program's last lines (inst_verify's reasons in Docker, a unit that did not start…). */
    private const val TAIL = "(?:: .*|:)?"

    private val RUN = listOf(
        // ── an update's way back (up_back): its own cause first, then what went wrong on the way back — before any row
        // that a cause's own words begin with («the new build does not serve: …» would take the whole) ──
        row("""(.+?); the store could not be put back$TAIL""", "Освободите место на диске сервера: база до обновления сохранена") {
            said(it[1])?.fact?.let { why -> "$why; базу вернуть не удалось" }
        },
        row("""(.+?); cannot switch back to (\S+)""") { said(it[1])?.fact?.let { why -> "$why; вернуться к прежней сборке ${it[2]} не удалось" } },
        row("""(.+?); the rollback did not serve either: (.+?)( \([^()]*, current -> [^()]*\))?""") {
            val why = said(it[1])?.fact
            val back = inner(it[2])
            if (why == null || back == null) null else "$why; после отката ${if (it[3].isEmpty()) "сервер" else "прежняя сборка"} тоже не работает: $back"
        },
        // ── the plan re-checked against the box (run_recheck) ──
        row("""cancelled""") { "Отменено" },
        row("""port (\d+) is now held by the kernel \(a VPN interface\)""", "$AGAIN — приложение предложит другой порт") { "Порт ${it[1]} теперь занят интерфейсом VPN" },
        row("""port (\d+) is now held by (.+)""", "$AGAIN — приложение предложит другой порт") { "Порт ${it[1]} теперь занят программой ${it[2]}" },
        row("""(\S+) now overlaps (\S+)""", "$AGAIN — приложение предложит другую подсеть") { "Подсеть ${it[1]} теперь пересекается с ${it[2]}" },
        row("""interface (\S+) appeared""", AGAIN) { "На сервере появился интерфейс ${it[1]}" },
        row("""(\S+) changed since the check""", AGAIN) { "Файл ${it[1]} изменился после проверки" },
        row("""(\S+) is gone""", AGAIN) { "${it[1]} больше нет на сервере" },
        // ── packages and the host's firewall ──
        row("""the package lock is held by ?(.*)""", "Дождитесь, пока она закончит, и повторите") {
            "Пакеты на сервере сейчас ставит другая программа" + it[1].takeIf { holder -> holder.isNotEmpty() }?.let { holder -> ": $holder" }.orEmpty()
        },
        row("""iptables could not be installed""", "Проверьте источники пакетов на сервере и повторите") { "Не удалось установить iptables" },
        // ── swgPanel's install and removal (card p3-create-swg) ──
        row("""python3 could not be installed""", "Проверьте источники пакетов на сервере и повторите") { "Не удалось установить python3" },
        row("""this system's python3 is older than 3\.8, which swgPanel needs""", "Нужна Ubuntu 20.04 или Debian 11 и новее") { "python3 на сервере старше 3.8, а swgPanel нужен 3.8" },
        row("""bad channel '(.*)'""", UPDATE) { "Приложение попросило неизвестную ветку swgPanel «${it[1]}»" },
        row("""swgPanel could not be downloaded from github\.com""", "Проверьте, что сервер открывает github.com, и повторите") { "swgPanel не скачалась с github.com" },
        row("""swgPanel's bootstrap\.sh came empty""", "Повторите") { "swgPanel скачалась пустой" },
        row("""bad plan: (\S+) on (\S+)""", UPDATE) { "Приложение попросило неизвестную установку swgPanel" },
        row("""swgPanel's installer stopped \(status (\d+)\)""", "Повторите: установщик доделает начатое, или удалите установленное") { "Установщик swgPanel остановился с кодом ${it[1]}" },
        row("""swgPanel's installer was stopped as asked""", "Повторите: установщик доделает начатое") { "Установщик swgPanel остановлен" },
        row("""swgPanel's uninstaller was stopped as asked""", "Повторите удаление") { "Удаление swgPanel остановлено" },
        row("""swgPanel's installer ended with no verdict \(status (\d+)\)""", "Посмотрите «Журнал» и повторите") { "Установщик swgPanel закончил, ничего не установив" },
        // installed-not-working: the `why` swgPanel's installers write in their result file (lib/common.sh; the review's O12)
        row("""the panel is installed but did not start""", WAIT_A_MINUTE) { "Панель установлена, но не запустилась" },
        row("""the (local )?node did not sync with (the|its) panel within (\d+) s""", WAIT_A_MINUTE) { "Нода не связалась с панелью за ${it[3]} с" },
        row("""the panel runs but did not answer within the wait""", WAIT_A_MINUTE) { "Панель запущена, но пока не отвечает" },
        row("""the panel did not answer within the wait \(it may still be issuing its certificate\)""", WAIT_A_MINUTE) {
            "Панель пока не отвечает: возможно, ещё получает сертификат"
        },
        row("""still on the box:(.*) \(the uninstaller's status (\d+)\)""", "Повторите удаление") { "На сервере осталось:${it[1]}" },
        row("""iptables is not installed \(the server's NAT needs it\)""", "Установите iptables и повторите") { "На сервере нет iptables, а без него сервер не настроит NAT" },
        row("""this box refuses forwarding \(net\.ipv4\.ip_forward\)""", "Попросите хостера её разрешить") { "Сервер не разрешает пересылку пакетов (net.ipv4.ip_forward)" },
        row("""ufw would not open (\S+)""", AGAIN) { "ufw не открыл ${it[1]}" },
        row("""firewalld would not open (\S+) to (\S+)""", AGAIN) { "firewalld не открыл ${it[1]} для ${it[2]}" },
        row("""firewalld would not open (\S+)""", AGAIN) { "firewalld не открыл ${it[1]}" },
        row("""firewalld would not take (\S+) into a zone of its own""", AGAIN) { "firewalld не выделил интерфейсу ${it[1]} свою зону" },
        row("""this firewalld has no policies \(0\.9 or newer is needed\)""", "Обновите firewalld и повторите") { "Этот firewalld слишком старый: нужна версия 0.9 или новее" },
        row("""firewalld would not let (\S+) forward""", AGAIN) { "firewalld не разрешил пересылку через ${it[1]}" },
        row("""firewalld would not reload""", AGAIN) { "firewalld не перезагрузил свои правила" },
        // ── an instance of ours that does not serve (inst_verify), alone or inside a cause below ──
        row("""its container (\S+) is not running$TAIL""") { "Контейнер ${it[1]} не запущен" },
        row("""(\S+) is not active$TAIL""") { "Служба ${it[1]} не запущена" },
        row("""(UDP|TCP) (\d+) is held by pids none \(ours: \S*\)$TAIL""") { "Сервер не открыл порт ${it[1]} ${it[2]}" },
        row("""(UDP|TCP) (\d+) is held by pids (.+?) \(ours: (\S*)\)$TAIL""") {
            val holders = it[3].split(' ').filter { pid -> pid.isNotEmpty() }
            if (it[4] in holders) "Порт ${it[1]} ${it[2]} держит не только сервер: процессы ${(holders - it[4]).joinToString(" ")}"
            else "Порт ${it[1]} ${it[2]} заняли другие процессы (${holders.joinToString(" ")}): сервер его не открыл"
        },
        row("""the server made no (\S+)$TAIL""") { "Сервер не создал интерфейс ${it[1]}" },
        row("""the panel does not answer on 127\.0\.0\.1:(\d+)$TAIL""") { "Панель сервера не отвечает на 127.0.0.1:${it[1]}" },
        row("""the new build does not serve: (.+)""") { inner(it[1])?.let { why -> "Новая сборка не работает: $why" } },
        row("""the move cut off before does not serve: (.+)""") { inner(it[1])?.let { why -> "Прерванный ранее перенос не работает: $why" } },
        row("""the update to (\S+) left unfinished before does not serve: (.+)""") {
            inner(it[2])?.let { why -> "Прерванное ранее обновление до ${it[1]} не работает: $why" }
        },
        row("""cannot reinstall the binary""", DISK) { "Не удалось заново установить ядро CSQTT" },
        row("""cannot keep a copy of the store aside$TAIL""", DISK) { "Не удалось отложить копию базы" },
        row("""cannot switch to (\S+)""", AGAIN) { "Не удалось переключиться на сборку ${it[1]}" },
        // ── a move of a stock install ──
        row("""cannot write (\S+) without its marker condition""", "Сервер работает, пока метка на месте") { "Не удалось убрать из ${it[1]} условие метки" },
        row("""(\S+) is not the stock \S+ (?:store|unit|container|install's)""", UPDATE) { "${it[1]}: это не часть $STOCK" },
        row("""(\S+) is not a stock certificate""", UPDATE) { "${it[1]} — не сертификат $STOCK" },
        row("""the stock container (\S+) is gone since the check""", AGAIN) { "Контейнер $STOCK ${it[1]} исчез после проверки" },
        row("""the stock container (\S+) would not stop""", STOP_IT) { "Контейнер $STOCK ${it[1]} не остановился" },
        row("""the stock \S+ server runs outside its unit""", STOP_IT) { "Сервер $STOCK работает в обход своей службы" },
        row("""the stock \S+ container would not stop""", "Остановите его и удалите снова") { "Контейнер $STOCK не остановился" },
        row("""the stock \S+ binary still runs outside its unit \(pid ?(.*)\)""", "Остановите его и удалите снова") {
            "Сервер $STOCK всё ещё работает в обход своей службы (процесс ${it[1].trim()})"
        },
        row("""cannot read (\S+)'s restart policy""", AGAIN) { "Не удалось узнать, как перезапускается контейнер ${it[1]}" },
        row("""cannot copy the stock (\S+)""", DISK) { "Не удалось скопировать ${it[1]} $STOCK" },
        row("""cannot switch""", AGAIN) { "Не удалось переключиться на новый сервер" },
        // ── Docker ──
        row("""Docker could not be enabled at boot""", AGAIN) { "Docker не удалось включить при загрузке сервера" },
        row("""Docker does not answer""", "Проверьте Docker на сервере") { "Docker на сервере не отвечает" },
        row("""Docker is not installed here""", AGAIN) { "На сервере нет Docker" },
        // (the app carries no image: the next install's check asks the release for it, and the server fetches it — card p3-alone-stays)
        row("""the root filesystem is not on the box, and none was uploaded or is to be fetched""", "$AGAIN: при следующей установке сервер скачает его сам") { "Образа системы для контейнера на сервере нет" },
        // (the release has it: the run's inspection asked for the file before anything was done — card p3-alone-stays)
        row("""cannot fetch the root filesystem from (\S+)""", RETRY) { "Образ системы не скачался с ${it[1]}" },
        row("""the root filesystem is damaged""", RETRY) { "Образ системы пришёл повреждённым" },
        row("""Docker would not import the root filesystem""", AGAIN) { "Docker не принял образ системы" },
        row("""cannot lay out the image's files""", AGAIN) { "Не удалось подготовить файлы образа" },
        row("""Docker would not build the image""", AGAIN) { "Docker не собрал образ" },
        row("""Docker would not run ([^\s:]+)$TAIL""", DETAILS) { "Docker не запустил контейнер ${it[1]}" },
        // ── a create, a restore, an update: the instance and its core ──
        row("""bad instance id ?(.*)""", UPDATE) { "Сервер не принял номер установки" + it[1].takeIf { id -> id.isNotEmpty() }?.let { id -> " $id" }.orEmpty() },
        row("""the plan's address is no address""", UPDATE) { "Адрес в плане не похож на адрес" },
        row("""the plan's title is not encoded""", UPDATE) { "Сервер не принял своё название" },
        row("""sqc-(\S+) is not what run \S+ left: it was finished or made again since \(run \S+\)""", "$AGAIN; чтобы работать с ней — «Подключиться»") {
            "Установка sqc-${it[1]} уже не та, что оставила прерванная работа: её завершили или создали заново"
        },
        row("""sqc-(\S+) exists already: an earlier run of this plan was cut off""", "Продолжите её («Продолжить») или проверьте сервер снова") {
            "Установка sqc-${it[1]} уже есть: прежняя работа по этому плану была прервана"
        },
        row("""slot (\S+) is now (\S+)'s""", "$AGAIN — приложение предложит другой") { "Служебный номер ${it[1]} теперь занят установкой ${it[2]}" },
        row("""slot (\S+) is (\S+)'s now""", "Удалите сохранённую базу или ту установку") { "Служебный номер ${it[1]} теперь занят установкой ${it[2]}" },
        row("""the uploaded core is damaged""", RETRY) { "Ядро CSQTT пришло на сервер повреждённым" },
        row("""the core does not run here$TAIL""", DETAILS) { "Ядро CSQTT не запускается на этом сервере — возможно, у него другой процессор" },
        row("""the core does not run in its image$TAIL""", DETAILS) { "Ядро CSQTT не запускается в своём образе Docker — возможно, у сервера другой процессор" },
        row("""the core does not run here with this instance's flags$TAIL""", DETAILS) { "Ядро CSQTT не запускается с настройками этой установки — возможно, у сервера другой процессор" },
        row("""the new core does not run here with this instance's flags$TAIL""", DETAILS) { "Новое ядро CSQTT не запускается с настройками этой установки — возможно, у сервера другой процессор" },
        row("""the new core does not run in its image$TAIL""", DETAILS) { "Новое ядро CSQTT не запускается в своём образе Docker — возможно, у сервера другой процессор" },
        row("""this box cannot make a TUN interface""", "Попросите хостера включить TUN/TAP") { "На сервере нельзя создать интерфейс TUN" },
        row("""this box's iptables cannot NAT \(see the step's output\)""", "Попросите хостера включить NAT (iptable_nat, xt_TCPMSS)") { "iptables на сервере не умеет NAT" },
        row("""cannot make (\S+)""", DISK) { "Не удалось создать папку ${it[1]}" },
        row("""cannot install the core""", DISK) { "Не удалось установить ядро CSQTT" },
        row("""cannot install the new release in (\S+)""", DISK) { "Не удалось установить новую сборку в ${it[1]}" },
        // ── a server made from a copy (card p3-backup) ──
        row("""the copy is not on the box any more""", "Откройте «Создать новый» и выберите его ещё раз") { "Файл копии на сервере не сохранился" },
        // (why, in the server's own words where it says it in the owner's: rust-server/backup.rs)
        row("""the copy is not taken: (.*)""", DETAILS) {
            "Сервер не принял копию" + if (russian(it[1])) ": ${low(it[1].removeSuffix(" Ничего не изменилось.").removeSuffix("."))}" else ""
        },
        row("""cannot write the main password""", DISK) { "Не удалось записать основной пароль" },
        row("""cannot write our renewal timer""", DISK) { "Не удалось записать таймер продления сертификата" },
        row("""cannot write (\S+)""", DISK) { "Не удалось записать ${it[1]}" },
        row("""(\S+) could not be enabled""", AGAIN) { "Не удалось включить ${it[1]} при загрузке сервера" },
        row("""(\S+) did not start on the new build$TAIL""", DETAILS) { "${it[1]} не запускается на новой сборке" },
        row("""(\S+?) did not start$TAIL""", DETAILS) { "Не удалось запустить ${it[1]}" },
        row("""sqc-(\S+) is not installed here""", AGAIN) { "Установки sqc-${it[1]} на сервере нет" },
        row("""sqc-(\S+) is not here""", AGAIN) { "Установки sqc-${it[1]} на сервере нет" },
        row("""sqc-(\S+)'s container is gone""", AGAIN) { "Контейнера установки sqc-${it[1]} больше нет" },
        row("""cannot keep sqc-(\S+)'s flags in (\S+)""", DISK) { "Не удалось сохранить настройки sqc-${it[1]} в ${it[2]}" },
        row("""sqc-(\S+) has no kept store to restore""", AGAIN) { "У sqc-${it[1]} нет сохранённой базы, из которой её можно восстановить" },
        row("""sqc-(\S+) is installed already""", AGAIN) { "Установка sqc-${it[1]} уже есть на сервере" },
        // ── two servers on one port (card p3-move-twice) ──
        row("""the new server has (\d+) of (\d+) clients""") { "На новом сервере оказалось ${it[1]} из ${it[2]} клиентов" },
        row("""the clients of (\S+) cannot be read""", AGAIN) { "Не удалось прочитать клиентов прежнего сервера (${it[1]})" },
        row("""another server on this port would not stop""", RETRY) { "Другой сервер на этом порту не остановился" },
        row("""(\S+) is not a stock (unit|container)""", UPDATE) { "Приложение назвало незнакомый сервер ${it[1]}" },
        row("""port (\d+) is held now""", "Освободите его или удалите сохранённую базу") { "Порт ${it[1]} теперь занят" },
        row("""interface (\S+) exists now""", AGAIN) { "Интерфейс ${it[1]} на сервере теперь уже есть" },
        row("""bad role (\S+)""", UPDATE) { "Приложение назвало незнакомую серверу роль ${it[1]}" },
        // ── «Перенести в Docker», «Вынести из Docker» (action_convert) ──
        row("""bad mode (.*)""", UPDATE) { "Приложение попросило неизвестный перенос" },
        row("""sqc-(\S+) is in that mode already""", AGAIN) { "Сервер sqc-${it[1]} уже перенесён" },
        row("""an update of sqc-(\S+) was left unfinished""", "Нажмите «Починить», потом повторите") { "Обновление sqc-${it[1]} осталось незаконченным" },
        row("""sqc-(\S+) does not serve now: (.+)""") { inner(it[2])?.let { why -> "Сервер sqc-${it[1]} не работает: $why" } },
        row("""sqc-(\S+) does not serve in its new mode: (.+)""") { inner(it[2])?.let { why -> "На новом месте сервер sqc-${it[1]} не заработал: $why" } },
        row("""its env sets (.+) in a form Docker and systemd read differently""") {
            "Значение ${it[1]} в настройках сервера Docker и systemd прочли бы по-разному: перенести такой сервер нельзя"
        },
        row("""Docker would not make (\S+)""", AGAIN) { "Docker не создал контейнер ${it[1]}" },
        row("""sqc-(\S+) would not stop""", AGAIN) { "Сервер sqc-${it[1]} не остановился" },
        row("""the move was cut off""") { "Перенос прервался" },
        // ── the owner's own certificate (2.6.1 item 39): the server's own words, already the app's ──
        row("""own certificate, (cert|key|host): (.+)""") { it[2] },
        row("""own certificate: the panel listens on 127\.0\.0\.1 only""") { "Панель открыта только на 127.0.0.1 — сертификат ей не нужен" },
        row("""own certificate: this server's version cannot use the owner's files""", "Обновите сервер") { "Эта версия сервера не берёт сертификат из файлов" },
        row("""own certificate: ?(.*)""", RETRY) { it[1].ifEmpty { "Сервер не взял сертификат" } },
        row("""it is the owner's own""") { "Панель берёт сертификат из файлов на сервере" },
        row("""the core cannot check the certificate""", UPDATE) { "Сервер не смог проверить сертификат" },
        row("""the server's own certificate could not be made""", DISK) { "Сервер не смог сделать себе новый сертификат" },
        row("""the certificate's timer would not start""", RETRY) { "Таймер, который следит за файлами сертификата, не запустился" },
        // ── the certificate's run: why the panel keeps its own (le_keep, the note says it), and its failures ──
        row("""the panel listens on 127\.0\.0\.1 only""") { "Панель открыта только на 127.0.0.1 — сертификат ей не нужен" },
        row("""no public IPv4 address or domain name to certify""") { "Нет публичного адреса IPv4 или доменного имени, на которое его выдать" },
        row("""(\S+) is no public address \(Let's Encrypt certifies public ones\)""") { "${it[1]} — не публичный адрес, а Let's Encrypt выдаёт сертификаты только публичным" },
        row("""TCP 80 is taken \(Let's Encrypt checks the address there\)""", "Освободите TCP 80") { "Порт TCP 80 занят, а Let's Encrypt проверяет адрес через него" },
        row("""python3 is not installed""") { "На сервере нет python3, а он нужен certbot" },
        row("""(.+) is older than 3\.10, which certbot (\S+) needs""") { "${it[1]} на сервере слишком старый: certbot ${it[2]} нужен Python 3.10 или новее" },
        row("""the package lock stays held ?(.*)""") { "Пакеты на сервере всё ещё ставит другая программа" + it[1].takeIf { held -> held.isNotEmpty() }?.let { held -> " $held" }.orEmpty() },
        row("""python3-venv could not be installed""") { "Не удалось установить python3-venv" },
        row("""python3 could not make a venv""") { "python3 не смог создать окружение venv" },
        row("""certbot (\S+) could not be installed$TAIL""") { "Не удалось установить certbot ${it[1]}" },
        row("""certbot (\S+) has no --ip-address""") { "certbot ${it[1]} не умеет выдавать сертификат на IP-адрес" },
        row("""Let's Encrypt gave none$TAIL""") { "Let's Encrypt не выдал сертификат" },
        row("""the plan's ACME CA is damaged""", UPDATE) { "Сертификат центра ACME в плане повреждён" },
        row("""the certificate could not be put in place""") { "Сертификат не удалось поставить на место" },
        row("""our renewal timer would not start""") { "Таймер продления сертификата не запустился" },
        row("""the server did not take the new certificate \(it keeps the one it had\)""", "Нажмите «Перезапустить» у сервера в списке") {
            "Сервер не принял новый сертификат и работает со старым"
        },
        // ── «Исправить» (repair-box), «Починить» of a lost manifest ──
        row("""(\S+) has its helper again, or is gone""", AGAIN) { "Исправлять уже нечего: служба ${it[1]} снова в порядке или её уже нет" },
        row("""the stock certificate timer no longer runs beside a stopped stock install""", AGAIN) { "Исправлять уже нечего: таймер сертификата $STOCK не работает" },
        row("""our sysctl drop-in is gone already""", AGAIN) { "Исправлять уже нечего: наших настроек sysctl на сервере нет" },
        row("""an instance of ours, a stock install or a csqtt server beside still needs our sysctl drop-in""", AGAIN) {
            "Наши настройки sysctl ещё нужны другому серверу CSQTT на этом VPS"
        },
        row("""no repair for (.+)""", UPDATE) { "Такого исправления сервер не знает: ${it[1]}" },
        row("""sqc-(\S+) has its manifest""", AGAIN) { "Чинить нечего: у sqc-${it[1]} манифест есть" },
        // a server put in the app's folders by hand, tidied in place (P3 plan §0 item 26b, D3): what its unit runs is said in
        // the report, never on the card
        row("""the unit of sqc-(\S+) does not start it as the app's do: .*""", DETAILS) {
            "Служба sqc-${it[1]} запускает сервер не так, как службы приложения: приложение её не меняло"
        },
        row("""the build of sqc-(\S+) is not known""", AGAIN) { "Сборка сервера sqc-${it[1]} не определена: приложение не знает, как назвать её выпуск" },
        row("""cannot turn (\S+) into the release (\S+)""", DISK) { "Не удалось сделать папку ${it[1]} выпуском ${it[2]}" },
        row("""unknown action ?(.*)""", UPDATE) { "Сервер не знает действия ${it[1]}".trim() },
        // ── a start run.sh refused (StartOutcome.Refused) ──
        row("""a run id is a-z, 0-9 and -""", UPDATE) { "Сервер не принял номер работы" },
        row("""no plan in (\S+)""", RETRY) { "План работы не дошёл до сервера" },
        row("""run (\S+) exists""", AGAIN) { "Работа ${it[1]} на сервере уже есть" },
        row("""systemd-run refused the run""", RETRY) { "systemd не запустил работу" },
        row("""run\.sh start gave no report \(exit (-?\d+)\)$TAIL""", DETAILS) { "Сервер не ответил на запуск работы (код ${it[1]})" },
        // ── «Вход без пароля»: the key script's refusals (lib/authkey.sh) ──
        row("""cannot create a file in (\S+); (\S+) is unchanged""", DISK) { "Не удалось создать файл в ${it[1]}; ${it[2]} не изменён" },
        row("""cannot create (\S+)""", DISK) { "Не удалось создать ${it[1]}" },
        row("""the line did not reach (\S+)""", DISK) { "Строка ключа не попала в ${it[1]}" },
        row("""cannot remove (\S+)""") { "Не удалось удалить ${it[1]}" },
        row("""could not rewrite (\S+) \(is the disk full\?\); it is unchanged""", DISK) { "Не удалось переписать ${it[1]}; файл не изменён" },
    )

    /** Uploads' own errors on the box (deploy ssh/Remote.kt), as a start's [startFailed] says them. */
    private val UPLOAD = listOf(
        row("""no room for the upload: /tmp has (\d+) MB free, /var/tmp (\d+) MB, (\d+) MB needed""", "Освободите место и повторите") {
            "на сервере не хватает места: в /tmp свободно ${it[1]} МБ, в /var/tmp — ${it[2]} МБ, а нужно ${it[3]} МБ"
        },
        row("""writing (/tmp|/var/tmp)/\S+ failed: .*(?:No space left on device|Disk quota exceeded).*""", "Освободите место и повторите") {
            "в ${it[1]} на сервере не хватило места"
        },
        row("""writing \S+ failed: .*""", DETAILS) { "файл не записался на сервере" },
        row("""\S+ arrived damaged: .*""", RETRY) { "файл пришёл на сервер повреждённым" },
        row("""mktemp -d failed in /tmp and /var/tmp""", DISK) { "на сервере не создать временную папку ни в /tmp, ни в /var/tmp" },
    )

    /**
     * The engine's refusals a normal flow reaches (a thrown exception's message); any other is [INTERNAL] — the access form
     * refuses an empty host or login and a bad port before the engine could.
     */
    private val ENGINE = listOf(
        // the operator's screenshot (2026-12-09): «Починить» of a hand-made sanity-csqtt-vkcard.service (§0 item 26b)
        row("""(\S+) is not an instance of ours""") { "Установку ${it[1]} создавало не это приложение, и работать с ней оно пока не умеет" },
    )
}

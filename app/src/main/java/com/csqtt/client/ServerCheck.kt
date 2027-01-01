package com.csqtt.client

import com.csqtt.deploy.inspect.SwgHost
import com.csqtt.deploy.inspect.Classification
import com.csqtt.deploy.inspect.Classifier
import com.csqtt.deploy.inspect.Finding
import com.csqtt.deploy.inspect.InstallState
import com.csqtt.deploy.inspect.Installation
import com.csqtt.deploy.inspect.Inventory
import com.csqtt.deploy.inspect.Owner
import com.csqtt.deploy.inspect.Preflight
import com.csqtt.deploy.inspect.PreflightRules
import com.csqtt.deploy.inspect.ProtocolLine
import com.csqtt.deploy.inspect.Runtime
import com.csqtt.deploy.inspect.Verdict
import com.csqtt.deploy.plan.Action
import com.csqtt.deploy.plan.BoxIssue
import com.csqtt.deploy.plan.Compatibility
import com.csqtt.deploy.plan.Entry
import com.csqtt.deploy.plan.Manager
import com.csqtt.deploy.plan.Offer
import com.csqtt.deploy.plan.Proposal
import com.csqtt.deploy.plan.ProposalRefused
import com.csqtt.deploy.plan.Proposer
import com.csqtt.deploy.plan.Version
import com.csqtt.deploy.run.DockerMode
import com.csqtt.deploy.run.UpdateRun
import com.csqtt.deploy.ssh.PrivilegeFailure
import com.csqtt.deploy.ssh.SshFailure
import com.csqtt.deploy.wire.LineCodec
import com.csqtt.deploy.wire.Report

/**
 * «Сервер» (P3 B4a) as the screens read it, from what deploy v3's engine found on a VPS: the check's six rows, what each
 * finding says, the list's cards and which profile is on which server. Pure: the engine's types in, words out, nothing
 * of Android — the owner (DeployOwner) runs the check, the tab draws this.
 */

/** A check's rows (the operator, 2026-12-01, variant B): two steps of the connection, then the inspection's four. */
internal enum class CheckRowId(val title: String) {
    Ssh("Подключение по SSH"),
    Root("Права root / sudo"),
    System("Система и архитектура"),
    Installs("Поиск установок"),
    Ports("Свободные порты"),
    Environment("Среда: пересылка, NAT, TUN, файрвол"),
}

internal enum class RowState { Done, Active, Pending, Failed }

internal data class CheckRow(val id: CheckRowId, val state: RowState, val fact: String? = null)

internal enum class CheckStage { Connecting, Elevating, Inspecting, Ended }

/** How the check became root, for its row: «root», «через sudo». */
internal enum class RootWay(val text: String) { Root("root"), Sudo("через sudo") }

/**
 * A check as far as it went. [login] is who signs in where («deploy@198.51.100.20:22»), [byKey] how. A failure ends it
 * where it happened: [ssh] before the sign-in was through, [privilege], the session lost after the sign-in ([lost],
 * at the [stage] it had reached), a report cut short ([broken]), or a complete report ([box]) the environment stops.
 */
internal data class CheckProgress(
    val login: String,
    val byKey: Boolean,
    val stage: CheckStage,
    val root: RootWay? = null,
    val ssh: SshFailure? = null,
    val privilege: PrivilegeFailure? = null,
    val lost: SshFailure? = null,
    val broken: Boolean = false,
    val box: ServerBox? = null,
) {
    val failed: Boolean
        get() = ssh != null || privilege != null || lost != null || broken || (stage == CheckStage.Ended && box?.opensList == false)
}

/** What a finding says on its row, and what to do about it. */
internal class Said(val fact: String, val help: String)

internal object ServerTexts {
    private const val SUPPORTED = "Нужен Debian 11, Ubuntu 20.04, AlmaLinux, Rocky или RHEL 8, Fedora 40 — или новее."

    fun ssh(kind: SshFailure, login: String): Said {
        val where = login.substringAfter('@')
        return when (kind) {
            SshFailure.DNS -> Said("Адрес ${where.substringBeforeLast(':')} не найден", "Проверьте адрес сервера и интернет на телефоне.")
            SshFailure.REFUSED -> Said("$where отклоняет соединение", "Порт SSH закрыт или указан не тот: проверьте его в письме хостера.")
            SshFailure.NO_ROUTE -> Said("До $where не добраться", "Проверьте адрес сервера и интернет на телефоне.")
            SshFailure.TIMEOUT -> Said("$where не отвечает", "Сервер выключен, адрес не тот или порт закрыт файрволом.")
            SshFailure.NOT_SSH -> Said(
                "На $where отвечает не SSH",
                "Проверьте порт. Так же выглядит блокировка адреса защитой сервера (fail2ban): тогда повторите позже.",
            )
            SshFailure.KEX -> Said("Не удалось договориться о шифровании", "SSH на сервере слишком старый или настроен необычно.")
            SshFailure.AUTH -> Said(
                "$login отверг пароль или ключ",
                "Повторять сами не будем: fail2ban мог бы заблокировать адрес. Проверьте логин и пароль из письма хостера, " +
                    "вход по паролю в sshd (PasswordAuthentication), а для ключа — что он добавлен на сервер.",
            )
            SshFailure.KEY_FORMAT -> Said("Ключ SSH не распознан", "Нужен приватный ключ: OpenSSH, RSA PEM, EC, PKCS#8 или PuTTY (.ppk).")
            SshFailure.KEY_PASSPHRASE -> Said("Ключ зашифрован, а пароль ключа не подошёл", "Укажите пароль ключа в «Ключ SSH».")
            SshFailure.CLOSED -> Said("Соединение оборвалось", "Сервер закрыл соединение. Проверьте снова.")
            // a changed key is a question of its own (DeployState.HostKeyChanged), never this row's
            SshFailure.HOST_KEY_CHANGED, SshFailure.OTHER -> Said("Не удалось подключиться", "Что ответил сервер, записано в «Логах».")
        }
    }

    /** The session was lost after the sign-in: the server did answer, so nothing here says it is down or unreachable. */
    fun lost(kind: SshFailure): Said = when (kind) {
        SshFailure.TIMEOUT -> Said("Сервер не ответил вовремя", "Сервер занят или связь с ним медленная. Проверьте снова.")
        else -> Said("Соединение оборвалось", "Связь с сервером прервалась посреди проверки. Проверьте снова.")
    }

    fun privilege(kind: PrivilegeFailure, login: String): Said = when (kind) {
        PrivilegeFailure.NO_SUDO -> Said("На сервере нет sudo", "Войдите как root или установите sudo и дайте его этому пользователю.")
        PrivilegeFailure.SUDO_PASSWORD_NEEDED -> Said("sudo просит пароль", "Укажите «Пароль sudo» в доступе по SSH.")
        PrivilegeFailure.SUDO_PASSWORD_WRONG -> Said(
            "sudo не принял пароль",
            "Проверьте пароль sudo. Повторять сами не будем: sudo считает неудачные попытки.",
        )
        PrivilegeFailure.NOT_IN_SUDOERS -> Said(
            "Пользователю ${login.substringBefore('@')} sudo не разрешён",
            "Добавьте его в sudoers или войдите как root.",
        )
    }

    /** The row a finding is said on. Every finding has one: a new one does not compile until it is placed. */
    fun rowOf(finding: Finding): CheckRowId = when (finding) {
        Finding.NOT_ROOT -> CheckRowId.Root
        Finding.OS_UNKNOWN, Finding.OS_UNSUPPORTED, Finding.OS_ROLLING, Finding.NO_SYSTEMD, Finding.NO_SYSTEMD_RUN,
        Finding.DECLARATIVE, Finding.ARCH_UNSUPPORTED, Finding.NOT_A_VPS, Finding.CONTAINER, Finding.DISK_LOW,
        Finding.RAM_LOW, Finding.CLOCK_SKEW, Finding.PKG_BUSY, Finding.PKG_HALF_CONFIGURED, Finding.TOOLS_MISSING,
        Finding.RUNDIR_NOEXEC -> CheckRowId.System
        Finding.DEPLOY_RUNNING, Finding.DOCKER_UNSUPPORTED -> CheckRowId.Installs
        Finding.PORT80_TAKEN -> CheckRowId.Ports
        Finding.TUN_DEVICE_MISSING, Finding.NO_TUN, Finding.TUN_UNTESTED, Finding.NO_NAT, Finding.NAT_UNTESTED,
        Finding.FORWARDING_LOCKED, Finding.NO_IPV4, Finding.UPLINK_LIKE_DOCKER_BRIDGE, Finding.BEHIND_NAT,
        Finding.FORWARD_DROPPED_BY_NFT, Finding.MIXED_IPTABLES, Finding.NFTABLES_FLUSHES, Finding.FIREWALLD, Finding.UFW,
        Finding.HOST_UNREACHABLE -> CheckRowId.Environment
    }

    /** What a finding that stops a new install says. The rest (warnings, notes) are the create form's to say. */
    fun stop(verdict: Verdict): Said {
        val detail = verdict.detail
        return when (verdict.finding) {
            Finding.NOT_ROOT -> Said("Проверка шла без прав root", "Войдите как root или дайте пользователю sudo.")
            Finding.OS_UNKNOWN -> Said("Система не определена: нет /etc/os-release", SUPPORTED)
            Finding.OS_UNSUPPORTED -> Said("$detail не поддерживается", "$SUPPORTED Обновите систему на VPS или возьмите другой.")
            Finding.NO_SYSTEMD -> Said("На сервере нет systemd", "Серверу нужен systemd: возьмите обычный VPS с Debian или Ubuntu.")
            Finding.NO_SYSTEMD_RUN -> Said("На сервере нет systemd-run", "Без этой команды установка не запускается: поставьте пакет systemd целиком.")
            Finding.DECLARATIVE -> Said(
                "Система собирается из своей конфигурации" + if (detail.isEmpty()) "" else " ($detail)",
                "На такой системе установщик ничего менять не может.",
            )
            Finding.ARCH_UNSUPPORTED -> Said("Архитектура $detail не поддерживается", "Нужен x86_64, aarch64 или armv7.")
            Finding.NOT_A_VPS -> Said("Это WSL, а не сервер", "Сервер ставится на обычный Linux-сервер.")
            Finding.TUN_DEVICE_MISSING -> Said(
                "Нет /dev/net/tun: без него сервер не создаст туннель",
                "Включите TUN в панели хостера (часто это галочка «TUN/TAP» у VPS на OpenVZ/LXC) и проверьте снова.",
            )
            Finding.NO_TUN -> Said("Ядро не даёт создать TUN", "Включить TUN может только хостер: галочка «TUN/TAP» в панели VPS или запрос в поддержку.")
            Finding.NO_NAT -> Said("NAT на сервере не работает", "Без NAT клиенты не выйдут в интернет. На OpenVZ/LXC его включает хостер.")
            Finding.FORWARDING_LOCKED -> Said("Пересылку пакетов включить нельзя", "ip_forward выключен и закрыт для записи: его включает хостер.")
            Finding.NO_IPV4 -> Said("У сервера нет выхода в интернет по IPv4", "Серверу нужен адрес IPv4 и маршрут по умолчанию.")
            Finding.UPLINK_LIKE_DOCKER_BRIDGE -> Said(
                "Сетевой интерфейс $detail назван как мост Docker",
                "Сервер отбрасывает трафик на интерфейсы с именем br-…: переименуйте интерфейс или возьмите другой VPS.",
            )
            Finding.FORWARD_DROPPED_BY_NFT -> Said(
                "Файрвол сервера отбрасывает пересылку" + if (detail.isEmpty()) "" else " ($detail)",
                "В nftables есть цепочка forward с политикой drop: разрешите пересылку или уберите эту таблицу.",
            )
            Finding.MIXED_IPTABLES -> Said(
                "Правила файрвола лежат сразу в iptables-legacy и в nft",
                "Оставьте одну систему: update-alternatives --config iptables.",
            )
            Finding.DISK_LOW -> Said(
                "Мало места на диске" + (Regex("^(\\d+) MB").find(detail)?.let { ": свободно ${it.groupValues[1]} МБ" } ?: ""),
                "Нужно не меньше 300 МБ свободного места.",
            )
            Finding.RUNDIR_NOEXEC -> Said("Из $detail нельзя запускать файлы (noexec)", "Установщик запускается оттуда: снимите noexec с этого каталога.")
            // not stops: said here only so that a finding raised to a stop later is still named
            else -> Said(verdict.finding.name + if (detail.isEmpty()) "" else ": $detail", "")
        }
    }

    /** A box problem in words: its title and what it means. The engine's code and detail stay for the ones without words. */
    fun issue(issue: BoxIssue): Pair<String, String> = when (issue.code) {
        "B9" -> "Два сервера на одном UDP-порту" to "Работает только один (${issue.detail}). Какой убрать, выбирается действиями у самой установки."
        "B10" -> "Порт сервера занят другой программой" to "Пока порт занят, сервер на нём не запустится."
        "B11" -> "Прежняя установка не дошла до конца" to "Она оборвалась на полпути; что от неё осталось, показано ниже."
        "B14", "B24" -> "Проблема сервера" to "Служба ${issue.subject} без своего помощника оставит Docker выключенным после перезагрузки."
        "B15" -> "Проблема сервера" to "Сервер перешёл под swg-panel, а таймер сертификата прежней установки всё ещё работает."
        "S1" -> "Проблема сервера" to "От нашей установки осталась настройка, которая включает пересылку пакетов при каждой загрузке."
        "B17" -> {
            // an MRTT beta under csqtt's names: its card offers no removal
            val goes = if (issue.detail.contains("; the MRTT beta ")) "" else " Если старым сервером больше никто не пользуется, удалите его ниже."
            when (val holder = Regex("^csqtt1 held by (.+?) \\(").find(issue.detail)?.groupValues?.get(1)) {
                "swgPanel" -> "Старый сервер csqtt может отключить сервер swgPanel" to
                    "При запуске он может удалить интерфейс csqtt1, на котором работает сервер swgPanel.$goes"
                else -> (if (holder == null) "Интерфейс csqtt1 занят другой программой" else "Интерфейс csqtt1 занят программой $holder") to
                    "Старый сервер csqtt может удалить его при запуске.$goes"
            }
        }
        "B20" -> "Проблема сервера" to "От swg-panel остались службы сервера, а её агент (swg-noded) не работает."
        "B21" -> "Проблема сервера" to "Переезд прежней установки на MRTT не дошёл до конца."
        "B23" -> "Проблема сервера" to "Сервер из приложения всё ещё работает рядом с MRTT, в той же подсети."
        // a problem the engine learns to name after this build: by its code, so that it can be looked up
        else -> "Проблема сервера" to "Код ${issue.code}"
    }

    fun plural(count: Int, one: String, few: String, many: String): String {
        val n = count % 100
        return when {
            n in 11..14 -> many
            n % 10 == 1 -> one
            n % 10 in 2..4 -> few
            else -> many
        }
    }

    /**
     * The engine's note on why an installation is in its state (the classifier's `detail`: «binary missing», «exit-code,
     * status 1», «exit 1», «disabled»…) in the app's own Russian (P3 plan §0 item 26c's b2: nothing English on «Сервер» but
     * names); null for none. A note this build does not know is said by its state alone.
     */
    fun stateNote(detail: String): String? {
        // (a status of 0 is no code: a unit whose pre-step failed reports its main process's 0; for a signal or a core dump
        // systemd's status is the signal's number, said as a signal)
        val number = Regex("""(?:^|\D)(\d+)$""").find(detail)?.groupValues?.get(1)?.takeIf { it != "0" }
        val code = number?.let { " (код $it)" }.orEmpty()
        return when {
            detail.isEmpty() -> null
            RunCauses.russian(detail) -> detail
            detail == "binary missing" -> "нет файла сервера"
            detail.startsWith("network-up exit") -> "сеть сервера не поднялась$code"
            detail.startsWith("tun-recover exit") -> "интерфейс сервера не восстановлен$code"
            detail == "disabled" -> "не запускается при загрузке"
            detail.startsWith("exit ") -> "завершился с ошибкой$code"
            detail == "serving outside its unit" -> "работает в обход своей службы"
            detail == "no unit or container" -> "без службы и контейнера"
            // a unit's systemd Result, with its exit status after it
            else -> when (detail.substringBefore(',').trim()) {
                "exit-code" -> if (number == null) "ошибка при запуске" else "завершился с ошибкой$code"
                "signal" -> "остановлен сигналом" + number?.let { " $it" }.orEmpty()
                "core-dump" -> "аварийно завершился" + number?.let { " (сигнал $it)" }.orEmpty()
                "timeout" -> "не уложился в отведённое время"
                "watchdog" -> "завис и был остановлен"
                "start-limit-hit" -> "слишком много перезапусков подряд"
                "oom-kill" -> "остановлен: не хватило памяти"
                "resources" -> "systemd не смог подготовить запуск"
                "protocol" -> "не сообщил о готовности"
                // a container's own state (created, paused, dead, removing) or a Result this build does not know
                "created" -> "контейнер не запущен"
                "paused" -> "контейнер на паузе"
                else -> if (!detail.startsWith("status ")) null else if (number == null) "ошибка при запуске" else "завершился с ошибкой$code"
            }
        }
    }

    /**
     * How long an installation runs by [nowSeconds] (card p3-phone-2, D9; the operator, 2026-12-15 point 7, 2026-12-16 «A»):
     * its age at the check ([uptime], read on the box) and the time since the check ([checkedAt]) — not the age frozen at
     * the check. A server restarted since reads wrong until the next check, as before. Null with no age read.
     */
    fun ageNow(uptime: Long?, checkedAt: Long, nowSeconds: Long): Long? =
        uptime?.let { if (checkedAt <= 0L) it else it + (nowSeconds - checkedAt).coerceAtLeast(0L) }

    /** When an installation started (epoch seconds): the check's time less its age then; null with no age or no check time. */
    fun startedAt(uptime: Long?, checkedAt: Long): Long? = uptime?.takeIf { checkedAt > 0L }?.let { checkedAt - it }

    /** «3 дня», «4 ч», «12 мин»: one unit, the largest that fits. */
    fun uptime(seconds: Long): String = when {
        seconds >= 86_400 -> (seconds / 86_400).toInt().let { "$it ${plural(it, "день", "дня", "дней")}" }
        seconds >= 3_600 -> "${seconds / 3_600} ч"
        seconds >= 60 -> "${seconds / 60} мин"
        else -> "меньше минуты"
    }

    private val SYSTEMS = mapOf(
        "ubuntu" to "Ubuntu", "debian" to "Debian", "raspbian" to "Raspbian", "almalinux" to "AlmaLinux", "rocky" to "Rocky Linux",
        "rhel" to "RHEL", "ol" to "Oracle Linux", "centos" to "CentOS", "fedora" to "Fedora",
    )

    /** «Ubuntu 24.04 · x86_64 · свободно 12 ГБ», from what the inspection read; a fact it did not read is left out. */
    fun system(preflight: Preflight): String {
        val os = preflight.facts("os")
        val name = SYSTEMS[os["id"]]?.let { "$it ${os["version"]}".trim() } ?: os["name"]
        val disk = preflight.facts("disk")
        val freeKb = listOfNotNull(disk["varlib_kb"].toLongOrNull(), disk["opt_kb"].toLongOrNull()).minOrNull()
        val free = freeKb?.let { kb -> if (kb >= 1_048_576) "свободно ${kb / 1_048_576} ГБ" else "свободно ${kb / 1024} МБ" }
        return listOfNotNull(name.takeIf { it.isNotEmpty() }, preflight.facts("arch")["machine"].takeIf { it.isNotEmpty() }, free).joinToString(" · ")
    }
}

/**
 * A VPS as a complete inspection found it: the report read once, into everything the screens ask of it. The list's
 * actions are worked out here, from the report, every time — never kept — so an app update cannot show a stale list.
 */
internal class ServerBox private constructor(
    val report: String,
    val preflight: Preflight,
    val verdicts: List<Verdict>,
    val inventory: Inventory,
    val classification: Classification,
    val entries: List<Entry>,
    val issues: List<BoxIssue>,
    val carried: Version,
    /**
     * «Создать новый» as the engine would start it, worked out once at the check's end and kept with the choice: its
     * ports are drawn at random, and the ones the check named are the ones the form opens with. Null where the engine
     * refuses to propose one.
     */
    val draft: Proposal?,
    /** Why the engine proposes no new server here, in its own words (a seventh instance of ours, no free subnet); null where it does. */
    val noDraft: String? = null,
    /**
     * When the report was read (epoch seconds; card p3-phone-2, D9): what an installation's age was measured against. Every
     * rebuild of a kept box passes its first check's time, never the moment it is made again (DeployOwner).
     */
    val checkedAt: Long = 0L,
) {
    /** What stops a new install on this VPS. */
    val stops: List<Verdict> = PreflightRules.stops(verdicts)

    /** What stops an update or a repair of what is installed, too. */
    val coreStops: List<Verdict> = PreflightRules.stopsACoreRun(verdicts)

    /**
     * Whether the check ends in the list (the operator, 2026-12-02): it does when nothing stops a new install, and also
     * when something does and servers were found — they are acted on whatever stops a new one, as the engine has it. A
     * stop with nothing found is the check's failure.
     */
    val opensList: Boolean get() = stops.isEmpty() || entries.isNotEmpty()

    /**
     * swgPanel on this VPS (card p3-create-swg; CREATE-NEW-PLAN §3.1), read from the same report every time, never kept: its
     * role, its release, its panel, its node's servers. Null where no part of it is here.
     */
    val swg: SwgHost? by lazy { SwgHost.from(preflight, inventory) }

    /** A server on swgPanel's node is one of the panel card's rows, never an instance card of its own (the plan's §1.8). */
    fun swgOwned(entry: Entry): Boolean = entry.installation.owner == Owner.SWG_BARE || entry.installation.owner == Owner.SWG_DOCKER

    /**
     * Whether «Создать новый» is offered: nothing stops a new install, and there is a way to make one — the engine's place
     * for one of ours («Отдельно»), or a swgPanel node here to put one on («На swgPanel»).
     */
    val canCreate: Boolean get() = stops.isEmpty() && (draft != null || swg?.role == SwgHost.Role.MASTER || swg?.role == SwgHost.Role.NODE)

    /** The servers among the entries: what «Нашлось N серверов CSQTT» counts — not leftovers, not another protocol's. */
    val servers: Int
        get() = entries.count { it.installation.state != InstallState.LEFTOVER && it.compatibility != Compatibility.OTHER_PROTOCOL }

    /** «1 сервер CSQTT», «8 записей» (leftovers and other protocols among them), «серверов CSQTT нет». */
    fun countText(): String = swg?.takeIf { it.role != null }?.let { host ->
        // the node's servers one by one (a Docker node's fold into one entry: SwgHost.servers), and every other server
        val n = host.servers.size + entries.count {
            !swgOwned(it) && it.installation.state != InstallState.LEFTOVER && it.compatibility != Compatibility.OTHER_PROTOCOL
        }
        if (n == 0) "swgPanel" else "swgPanel и $n ${ServerTexts.plural(n, "сервер", "сервера", "серверов")} CSQTT"
    } ?: when {
        entries.isEmpty() -> "серверов CSQTT нет"
        servers == entries.size -> "$servers ${ServerTexts.plural(servers, "сервер", "сервера", "серверов")} CSQTT"
        else -> "${entries.size} ${ServerTexts.plural(entries.size, "запись", "записи", "записей")}"
    }

    companion object {
        /** Null for a report that is not whole: nothing is read from a part of one. */
        fun from(report: String, carried: Version, nowEpochSeconds: Long, draft: Proposal?): ServerBox? {
            val lines = (LineCodec.parse(report) as? Report.Complete)?.lines ?: return null
            val preflight = Preflight.from(lines)
            val inventory = Inventory.from(lines)
            val classification = Classifier.classify(inventory)
            // with no proposal kept, the engine is asked whether it would make one: its refusal is what the list says
            // where «Создать новый» would stand (a refusal comes of the box's facts, never of the draw)
            val noDraft = if (draft != null) null else try {
                Proposer.propose(classification, inventory)
                null
            } catch (refused: ProposalRefused) {
                refused.reason
            }
            return ServerBox(
                report, preflight, PreflightRules.verdicts(preflight, nowEpochSeconds), inventory, classification,
                Manager.entries(classification, carried, inventory, docker = DockerMode.refusal(preflight) == null), Manager.boxIssues(classification), carried, draft, noDraft,
                nowEpochSeconds,
            )
        }

        /** A report just received, with its proposal made now: free ports, the first free interface and subnet. */
        fun checked(report: String, carried: Version, nowEpochSeconds: Long): ServerBox? {
            val box = from(report, carried, nowEpochSeconds, null) ?: return null
            val draft = try {
                Proposer.propose(box.classification, box.inventory)
            } catch (_: ProposalRefused) {
                null
            }
            return from(report, carried, nowEpochSeconds, draft)
        }
    }
}

/** The six rows of [progress]: where it stands, and at its end each row's own result. */
internal fun checkRows(progress: CheckProgress): List<CheckRow> {
    val how = if (progress.byKey) "ключ" else "пароль"
    val box = progress.box
    val rows = ArrayList<CheckRow>(6)
    rows += when {
        progress.ssh != null -> CheckRow(CheckRowId.Ssh, RowState.Failed, ServerTexts.ssh(progress.ssh, progress.login).fact)
        progress.stage == CheckStage.Connecting -> CheckRow(CheckRowId.Ssh, RowState.Active, progress.login)
        else -> CheckRow(CheckRowId.Ssh, RowState.Done, "${progress.login} · $how")
    }
    val notRoot = box?.stops?.firstOrNull { ServerTexts.rowOf(it.finding) == CheckRowId.Root }
    val lostAt = progress.lost?.let { ServerTexts.lost(it).fact }
    rows += when {
        progress.ssh != null || progress.stage == CheckStage.Connecting -> CheckRow(CheckRowId.Root, RowState.Pending)
        progress.privilege != null -> CheckRow(CheckRowId.Root, RowState.Failed, ServerTexts.privilege(progress.privilege, progress.login).fact)
        lostAt != null && progress.stage == CheckStage.Elevating -> CheckRow(CheckRowId.Root, RowState.Failed, lostAt)
        notRoot != null -> CheckRow(CheckRowId.Root, RowState.Failed, ServerTexts.stop(notRoot).fact)
        progress.stage == CheckStage.Elevating -> CheckRow(CheckRowId.Root, RowState.Active)
        else -> CheckRow(CheckRowId.Root, RowState.Done, progress.root?.text)
    }
    val inspection = listOf(CheckRowId.System, CheckRowId.Installs, CheckRowId.Ports, CheckRowId.Environment)
    when {
        // the session was lost while the inspection ran: said on its first row, the rest never came
        lostAt != null && progress.stage == CheckStage.Inspecting -> {
            rows += CheckRow(CheckRowId.System, RowState.Failed, lostAt)
            inspection.drop(1).forEach { rows += CheckRow(it, RowState.Pending) }
        }
        lostAt != null -> inspection.forEach { rows += CheckRow(it, RowState.Pending) }
        // one script, about a second: its four rows turn together
        box == null && !progress.broken && progress.stage == CheckStage.Inspecting -> inspection.forEach { rows += CheckRow(it, RowState.Active) }
        progress.broken -> {
            rows += CheckRow(CheckRowId.System, RowState.Failed, "Сервер ответил не полностью")
            inspection.drop(1).forEach { rows += CheckRow(it, RowState.Pending) }
        }
        box == null -> inspection.forEach { rows += CheckRow(it, RowState.Pending) }
        else -> for (id in inspection) {
            val stop = box.stops.firstOrNull { ServerTexts.rowOf(it.finding) == id }
            rows += if (stop != null) CheckRow(id, RowState.Failed, ServerTexts.stop(stop).fact) else CheckRow(
                id, RowState.Done,
                when (id) {
                    CheckRowId.System -> ServerTexts.system(box.preflight)
                    CheckRowId.Installs -> if (box.entries.isEmpty()) "не найдено" else "найдено ${box.entries.size}"
                    CheckRowId.Ports -> box.draft?.let { "UDP ${it.udpPort} · панель ${it.webPort}" }
                    else -> "в порядке"
                },
            )
        }
    }
    return rows
}

/** What to do about a failed check: the words under its rows. Null while it has not failed. */
internal fun checkHelp(progress: CheckProgress): String? = when {
    progress.ssh != null -> ServerTexts.ssh(progress.ssh, progress.login).help
    progress.privilege != null -> ServerTexts.privilege(progress.privilege, progress.login).help
    progress.lost != null -> ServerTexts.lost(progress.lost).help
    progress.broken -> "Ответ сервера оборвался на полпути. Проверьте снова."
    progress.stage == CheckStage.Ended && progress.box?.opensList == false ->
        progress.box.stops.first().let { ServerTexts.stop(it).help }
    else -> null
}

/** Whether a failed check is cured in «Доступ по SSH» (the sign-in or its rights), so its card offers the way there. */
internal fun checkAsksForAccess(progress: CheckProgress): Boolean = progress.ssh != null || progress.privilege != null

internal enum class Tone { Ok, Warn, Danger, Accent, Muted }

/** One action of a card or of its «Ещё»: what it is called, and in the menu what it does to the server. */
internal class ShownAction(val action: Action, val text: String, val sub: String?, val primary: Boolean, val danger: Boolean)

/**
 * A profile of the phone as «Сервер» needs it: where it connects ([host] empty: it dials nothing itself), the VPS
 * record it links, and the panel it holds a sign-in for ([panelHost] empty: none), at [webPort].
 */
internal data class ServerProfile(
    val index: Int,
    val name: String,
    val host: String,
    val port: Int,
    val vps: Int?,
    val panelHost: String = "",
    val webPort: Int = 0,
)

/** One installation as its card says it. [key] names it within its report. */
internal class InstanceView(
    val key: String,
    val title: String,
    val sub: String,
    val name: String,
    val state: Pair<String, Tone>,
    val live: Boolean,
    val qualifier: Pair<String, Tone>?,
    val note: String?,
    /** In the card's row, the recommended first: two at most, the row never wraps. */
    val actions: List<ShownAction>,
    /** Behind ⋮. */
    val more: List<ShownAction>,
    /** The profiles that connect to it. */
    val profiles: List<ServerProfile>,
    /**
     * The profile that holds its panel's sign-in, for «Подробнее»: it need not connect to it — a slot that dials
     * nothing holds its server's panel all the same (2.5.3's deploy-only slot).
     */
    val panelHolder: ServerProfile?,
    val entry: Entry,
    /** The profile the check proved out of date against this server («профиль устарел»), if one. */
    val stale: ServerProfile? = null,
) {
    /** The name its owner gave it; "" for none. With one the card is called by it, and [name] is «Подробнее»'s to show. */
    val ownTitle: String get() = entry.installation.title

    /** What a line or a log calls it. */
    val label: String get() = entry.installation.label

    /** «Переименовать»: a server of ours that is there. */
    val renames: Boolean get() = entry.installation.let { it.owner == Owner.OURS && it.state != InstallState.LEFTOVER } &&
        runCatching { com.csqtt.deploy.run.Maintenance.idOf(entry.installation) }.getOrNull() != null

    /**
     * The profile a read-back of this server is written into (D2): the one proved out of date, else the first that
     * connects to it, else the one that holds its panel's sign-in; null: a new profile is added.
     */
    val recordProfile: ServerProfile? get() = stale ?: profiles.firstOrNull() ?: panelHolder

    /**
     * The id «Подробнее» reads this server's panel by, over SSH (item 21 of 2.6.1): a server of ours, running or not, that
     * has a panel; null for a stock one, whose settings the app does not read, and for what is left of one.
     */
    val panelReadId: String?
        get() = entry.installation.takeIf { it.state != InstallState.LEFTOVER && it.claims.webPort != null }?.let { UpdateRun.idOf(it) }
}

/**
 * What a server card's «Подключиться» stands for, by the phone's state for that server (§0 item 26, change 1): one main
 * button at most, «Обновить с сервера» › the green state › «Подключиться».
 */
internal enum class ConnectSlot {
    /** «Обновить с сервера»: the profile proved out of date; a read-back, never a pick. */
    Refresh,

    /** «Подключиться» with no profile on the phone: the read-back, then the pick and the start. */
    ReadAndConnect,

    /** «Подключиться» with its profile on the phone, the VPN not on it: the pick and the start, no SSH. */
    Connect,

    /** The VPN runs on its profile: Home's word and colour in the button's place, nothing to tap. */
    On,
}

/** [ConnectSlot] of this card; [runsOn]: the profile the tunnel is on, null while it is off. Null: no CONNECT is offered. */
internal fun InstanceView.connectSlot(runsOn: Int?): ConnectSlot? = when {
    entry.offers.none { it.action == Action.CONNECT } -> null
    stale != null -> ConnectSlot.Refresh
    runsOn != null && profiles.any { it.index == runsOn } -> ConnectSlot.On
    profiles.isEmpty() -> ConnectSlot.ReadAndConnect
    else -> ConnectSlot.Connect
}

/**
 * The tunnel as a server card says it (§0 item 26, Q4 A): Home's own word for the state and a colour like Home's —
 * «Подключено» green, a start or a repair at work ([busy]), a pause or a wait in the warning's colour. [on]: the tunnel
 * runs, is paused or stops — the card of its profile shows this in place of «Подключиться».
 */
internal data class TunnelLook(val label: String, val tone: Tone, val busy: Boolean, val on: Boolean) {
    companion object {
        fun of(state: ConnectionState, wait: ProxyWait? = null): TunnelLook {
            val visuals = connectionVisuals(state)
            val tone = when {
                state is ConnectionState.Connected -> Tone.Ok
                visuals.status == StatusTone.Danger -> Tone.Danger
                visuals.status == StatusTone.Warn -> Tone.Warn
                visuals.status == StatusTone.Accent -> Tone.Accent
                else -> Tone.Muted
            }
            return TunnelLook(wait?.short ?: visuals.label, tone, visuals.disc == Disc.Busy, state.powerIsOn || state is ConnectionState.Stopping)
        }
    }
}

internal object InstanceViews {
    /** The cards of [box] on VPS [vps] at [vpsHost], with the phone's [profiles] put on the servers they connect to. */
    fun of(box: ServerBox, vps: Int, vpsHost: String, profiles: List<ServerProfile>, nowSeconds: Long = System.currentTimeMillis() / 1000): List<InstanceView> {
        val on = profilesOn(box, vps, vpsHost, profiles)
        val drift = drift(box, vps, profiles, on)
        return box.entries.map { entry ->
            view(entry, box, on[entry.installation.name].orEmpty(), drift?.takeIf { it.first === entry }?.second, panelHolder(entry, vps, vpsHost, profiles), nowSeconds)
        }
    }

    /**
     * Whose panel sign-in is this installation's: a profile that holds one for the panel's port the installation
     * listens on, and either links this VPS record or holds the record's address as its panel's. Whether the profile
     * dials the server is not asked.
     */
    internal fun panelHolder(entry: Entry, vps: Int, vpsHost: String, profiles: List<ServerProfile>): ServerProfile? {
        val web = entry.installation.claims.webPort ?: return null
        if (!holdsProfiles(entry)) return null
        return profiles.firstOrNull { p -> p.panelHost.isNotEmpty() && p.webPort == web && (p.vps == vps || p.panelHost.equals(vpsHost, ignoreCase = true)) }
    }

    /** An installation a profile can be for: a server of this protocol, there or stopped — never what is left of one. */
    private fun holdsProfiles(entry: Entry): Boolean =
        entry.installation.state != InstallState.LEFTOVER && entry.compatibility != Compatibility.OTHER_PROTOCOL

    /**
     * Which profile is for which installation: one that dials an address, to the installation's UDP port, and either
     * links this VPS record or dials the address the record signs in to. A profile that dials nothing (a slot that only
     * held the record) is on no server, and nothing is on leftovers or on another protocol's server, whatever port
     * they claim.
     */
    internal fun profilesOn(box: ServerBox, vps: Int, vpsHost: String, profiles: List<ServerProfile>): Map<String, List<ServerProfile>> =
        box.entries.associate { entry ->
            val port = entry.installation.claims.udpPort
            entry.installation.name to profiles.filter { p ->
                port != null && holdsProfiles(entry) && p.host.isNotEmpty() && p.port == port && (p.vps == vps || p.host.equals(vpsHost, ignoreCase = true))
            }
        }

    /**
     * A proof that a profile is out of date (the operator, 2026-12-01: only on proof, never for an outage): a profile
     * that links this VPS dials a port no installation here listens on, and exactly one server here that a profile can
     * be for has no profile on it — that server is the profile's, and its port has changed. Every such server counts,
     * also one the app cannot read a connection from (a stock one: «Подключиться» there is deferred): the profile may be
     * its own, and then nothing is claimed of another (card p3-engine-addresses, the review's F7). The claim, and
     * «Обновить с сервера» with it, is made only where that one server can be read.
     */
    internal fun drift(box: ServerBox, vps: Int, profiles: List<ServerProfile>, on: Map<String, List<ServerProfile>>): Pair<Entry, ServerProfile>? {
        val ports = box.entries.mapNotNull { it.installation.claims.udpPort }.toSet()
        val stale = profiles.filter { it.vps == vps && it.host.isNotEmpty() && it.port !in ports }
        val free = box.entries.filter { e -> e.installation.claims.udpPort != null && on[e.installation.name].isNullOrEmpty() && holdsProfiles(e) }
        val readable = free.singleOrNull()?.takeIf { e -> e.offers.any { it.action == Action.CONNECT } }
        return if (stale.size == 1 && readable != null) readable to stale.single() else null
    }

    private fun view(entry: Entry, box: ServerBox, profiles: List<ServerProfile>, stale: ServerProfile?, panelHolder: ServerProfile?, nowSeconds: Long): InstanceView {
        val install = entry.installation
        val shown = entry.offers.filterNot { it.folded }
        // the removal of a server is never one tap from the list: behind ⋮, with its question. Leftovers' own removal
        // («Удалить остатки») is in the row — it is what their card is for
        val row = shown.filter { it.action != Action.REMOVE && it.action != Action.REMOVE_WITH_STORE }.take(2)
        val rest = entry.offers.filterNot { it in row }
        val connectable = entry.offers.any { it.action == Action.CONNECT }
        val ours = install.owner == Owner.OURS
        val base = Manager.hasDatabase(install)
        val actions = row.map { shownAction(it, box.carried, ours, base) }.let { list ->
            // «Обновить с сервера» reads the connection back: first, in the place of «Подключиться» (one main button on a
            // card, §0 item 26), and the row keeps two
            if (stale == null) list
            else (listOf(ShownAction(Action.CONNECT, "Обновить с сервера", null, primary = true, danger = false)) +
                list.filter { it.action != Action.CONNECT }.map { ShownAction(it.action, it.text, it.sub, primary = false, danger = it.danger) }).take(2)
        }
        return InstanceView(
            key = install.name,
            title = install.title.ifEmpty { title(install) },
            sub = sub(install, ServerTexts.ageNow(install.uptimeSeconds, box.checkedAt, nowSeconds)),
            name = install.name,
            state = state(install.state),
            live = install.state == InstallState.RUNNING,
            qualifier = qualifier(entry, stale),
            note = note(entry, box.carried, profiles, stale, connectable),
            actions = actions,
            more = rest.map { shownAction(it, box.carried, ours, base) },
            profiles = profiles,
            panelHolder = panelHolder,
            entry = entry,
            stale = stale,
        )
    }

    private fun title(install: Installation): String {
        if (install.state == InstallState.LEFTOVER) {
            return if (install.owner == Owner.OURS) "CSQTT · остатки нашей установки" else "Остатки прежней установки csqtt"
        }
        val mrtt = install.owner == Owner.MRTT || install.owner == Owner.MRTT_BETA || install.build?.line == ProtocolLine.MRTT
        // a build whose version the inspection could not read is named without one
        val version = install.build?.version?.takeIf { it.isNotBlank() }?.let { Version.parse(it)?.toString() ?: it }
        val product = listOfNotNull(if (mrtt) "MRTT" else "CSQTT", version).joinToString(" ")
        val whose = when (install.owner) {
            Owner.OURS -> "сборка SanityProtocol"
            Owner.SWG_BARE, Owner.SWG_DOCKER -> install.claims.iface ?: "swgPanel"
            Owner.APP_STANDARD, Owner.APP_SIDE, Owner.SIDE_TOOL -> if (install.build?.sanityBuild == true) "сборка SanityProtocol" else "amurcanov"
            Owner.MRTT, Owner.MRTT_BETA -> "ttrroyy"
            Owner.HANDMADE, Owner.UNKNOWN -> "установлен вручную"
        }
        return "$product · $whose"
    }

    /** [age]: how long the installation runs by now ([ServerTexts.ageNow]); null where the inspection read no age. */
    private fun sub(install: Installation, age: Long?): String {
        // a named server's first line is its name: what it is comes before how it runs
        val named = install.title.isNotEmpty()
        if (install.state == InstallState.LEFTOVER) {
            return (if (named) title(install) + " · " else "") + if (Manager.hasDatabase(install)) "служба удалена · база клиентов сохранена"
            else "файлы в ${install.stores.firstOrNull()?.dir ?: install.name} · службы нет"
        }
        val runs = when (install.runtime) {
            Runtime.SYSTEMD -> "systemd"
            Runtime.DOCKER -> "Docker"
            Runtime.PROCESS -> "процесс без службы"
            Runtime.NONE -> null
        }
        // a count of 0 is none yet: systemd counts a restart only once its RestartSec is over (3 s in the app's units), so a
        // server whose start just failed reads «перезапускается» alone (card p3-server-envpass)
        val restarts = Regex("(\\d+) restarts").find(install.detail)?.groupValues?.get(1)?.toIntOrNull()?.takeIf { it > 0 }
        val how = when (install.state) {
            InstallState.RUNNING -> "работает" + (age?.let { " " + ServerTexts.uptime(it) } ?: "")
            InstallState.CRASH_LOOPING ->
                restarts?.let { "$it ${ServerTexts.plural(it, "перезапуск", "перезапуска", "перезапусков")}" } ?: ServerTexts.stateNote(install.detail)
            else -> ServerTexts.stateNote(install.detail)
        }
        val swg = "на swgPanel".takeIf { install.owner == Owner.SWG_BARE || install.owner == Owner.SWG_DOCKER }
        return listOfNotNull(
            title(install).substringBefore(" · ").takeIf { named }, swg, runs, how, install.claims.udpPort?.let { "UDP $it" }, install.claims.webPort?.let { "панель $it" },
        ).joinToString(" · ")
    }

    private fun state(state: InstallState): Pair<String, Tone> = when (state) {
        InstallState.RUNNING -> "работает" to Tone.Ok
        InstallState.CRASH_LOOPING -> "перезапускается" to Tone.Danger
        InstallState.FAILED -> "не запускается" to Tone.Danger
        InstallState.STOPPED -> "остановлен" to Tone.Muted
        InstallState.DORMANT -> "выключен" to Tone.Muted
        InstallState.LEFTOVER -> "остатки" to Tone.Muted
    }

    private fun qualifier(entry: Entry, stale: ServerProfile?): Pair<String, Tone>? = when {
        entry.compatibility == Compatibility.OUTDATED_21 -> "2.1 — устарел" to Tone.Warn
        entry.compatibility == Compatibility.OTHER_PROTOCOL -> "другой протокол" to Tone.Warn
        entry.compatibility == Compatibility.NEWER_THAN_APP -> "новее приложения" to Tone.Warn
        stale != null -> "профиль устарел" to Tone.Warn
        entry.installation.owner == Owner.SWG_BARE || entry.installation.owner == Owner.SWG_DOCKER -> "swgPanel" to Tone.Accent
        else -> null
    }

    private fun note(entry: Entry, carried: Version, profiles: List<ServerProfile>, stale: ServerProfile?, connectable: Boolean): String? {
        entry.note?.let { return it }
        if (stale != null) {
            return "На сервере UDP ${entry.installation.claims.udpPort}, в профиле «${stale.name}» — ${stale.port}. " +
                "«Обновить с сервера» прочитает данные с сервера"
        }
        val first = entry.offers.firstOrNull { !it.folded }?.action
        // a move turns on what the build it replaces did not keep (the confirm's orange lines, ProtectionLines): a 2.5 store
        // reads «Защита от сканеров» and «Без WRAP» as on, so the apps without the checks stop connecting — where the
        // installed build keeps both, its clients connect as before (card p3-prepublish)
        val moved = if (ProtectionLines.of(entry.installation.build).isEmpty()) "клиенты подключатся как раньше" else CUT_BY_MOVE
        return when {
            first == Action.UPDATE_FROM_21 -> "После обновления клиенты 2.1 перестанут подключаться: им нужна новая ссылка"
            // ours on an older build: the repair puts on the build the app carries, as the plan does (Proposer's UPDATE/REPAIR of
            // ours), and with it what that build keeps on (the planning session's p3-prepublish finding, its A1 words)
            first == Action.REPAIR && entry.installation.owner == Owner.OURS -> Version.parse(entry.installation.build?.version.orEmpty())
                ?.takeIf { carried > it }?.let { installed -> "«Починить» поставит сборку $carried вместо $installed, база клиентов остаётся; $moved" }
                ?: "«Починить» ставит тот же выпуск заново, база клиентов остаётся"
            first == Action.REPAIR -> "«Починить» перенесёт сервер на $carried с клиентами и паролями; $moved"
            first == Action.RESTORE -> "«Восстановить» вернёт сервер под тем же именем, с паролями клиентов"
            first == Action.UPDATE && entry.installation.owner != Owner.OURS -> "Переедет на $carried с клиентами и паролями; $moved"
            else -> phoneProfiles(profiles, connectable)
        }
    }

    /**
     * What the phone holds for a server, never «подключён»: that word is the VPN's alone (§0 item 26, R1); a swgPanel server's
     * row says it in the same words (card p3-swg-connect).
     */
    internal fun phoneProfiles(profiles: List<ServerProfile>, connectable: Boolean): String? = when {
        profiles.size == 1 -> "Профиль на телефоне: «${profiles.single().name}»"
        profiles.size > 1 -> "Профили на телефоне: " + profiles.joinToString(", ") { "«${it.name}»" }
        connectable -> "Профиля на телефоне нет: «Подключиться» создаст его и включит VPN"
        else -> null
    }

    internal fun shownAction(offer: Offer, carried: Version, ours: Boolean = true, base: Boolean = true): ShownAction {
        val (text, sub) = when (offer.action) {
            Action.CREATE -> "Создать новый" to null
            Action.CONNECT -> "Подключиться" to null
            Action.UPDATE -> "Обновить" to null
            Action.UPDATE_FROM_21 -> "Обновить до ${carried.major}.${carried.minor}" to null
            Action.RESTART -> "Перезапустить" to null
            Action.START -> "Запустить" to null
            Action.CERTIFICATE -> "Сертификат панели" to "свои файлы на сервере"
            Action.INTO_DOCKER -> "Перенести в Docker" to "пользователи и ссылки сохранятся"
            Action.OUT_OF_DOCKER -> "Вынести из Docker" to "пользователи и ссылки сохранятся"
            Action.REPAIR, Action.REBUILD_MANIFEST -> "Починить" to null
            Action.JOURNAL -> "Журнал" to "на сервере ничего не меняется"
            // only a server of ours comes back by «Восстановить»: what is left of another install is removed, no more
            Action.REMOVE -> "Удалить" to when {
                ours -> "база останется: «Восстановить» вернёт клиентов"
                base -> "база клиентов останется на сервере"
                else -> null
            }
            Action.REMOVE_WITH_STORE -> "Удалить вместе с базой" to "набранное подтверждение"
            Action.RESTORE -> "Восстановить" to null
            Action.REMOVE_LEFTOVERS -> "Удалить остатки" to null
        }
        val destroys = offer.action in setOf(Action.REMOVE, Action.REMOVE_WITH_STORE, Action.REMOVE_LEFTOVERS)
        return ShownAction(offer.action, text, sub, primary = offer.recommended && !destroys, danger = destroys)
    }
}

/**
 * What a move of another install costs where it turns the protections on, and where they are switched off again (card
 * p3-prepublish; no product named). The server panel's «Защита от сканеров» holds both: «Только приложения с проверкой» lets an old app
 * on DTLS back, «Без WRAP» one on WRAP — the card's name covers both (the operator, 2026-12-16: «A1»).
 */
internal const val CUT_BY_MOVE = "старые приложения перестанут подключаться, пока в панели сервера включена «Защита от сканеров»"

/** The check's notice under its VPS's name in the header (card p3-notices-look). */
internal const val SERVER_CHECK_READY = "Проверка готова"

/**
 * The question a checked VPS asks (K0; the operator, 2026-12-01: «итог и вопрос»): its title names the VPS — by its own
 * name in quotes, else by its address — and its line says what was found.
 */
internal fun serverQuestionTitle(name: String, host: String): String =
    if (name.isBlank()) "Проверка $host готова" else "Проверка «${name.trim()}» готова"

internal fun serverQuestionText(box: ServerBox): String = when {
    box.entries.isEmpty() && !box.canCreate -> "Серверов CSQTT на нём нет."
    box.entries.isEmpty() -> "Серверов CSQTT на нём нет. Можно создать новый."
    box.servers == box.entries.size ->
        "${ServerTexts.plural(box.servers, "Нашёлся", "Нашлось", "Нашлось")} ${box.servers} " +
            "${ServerTexts.plural(box.servers, "сервер", "сервера", "серверов")} CSQTT. " +
            "Что с ${ServerTexts.plural(box.servers, "ним", "ними", "ними")} сделать?"
    else -> "${ServerTexts.plural(box.entries.size, "Нашлась", "Нашлось", "Нашлось")} ${box.entries.size} " +
        "${ServerTexts.plural(box.entries.size, "запись", "записи", "записей")}. " +
        "Что с ${ServerTexts.plural(box.entries.size, "ней", "ними", "ними")} сделать?"
}

/**
 * The VPS «Сервер» shows (the session's choice is never stored): the one the picker chose while it is still there;
 * else one with a run under way; else one with a question; else the connection's own; else the first record.
 */
internal fun serverTabVps(entries: List<VpsEntry>, states: Map<Int, VpsState>, picked: Int?, connectionVps: Int?): VpsEntry? =
    entries.firstOrNull { it.index == picked }
        ?: entries.firstOrNull { states[it.index] is VpsState.Running }
        ?: entries.firstOrNull { entry ->
            when (val state = states[entry.index]) {
                is VpsState.Checked -> state.asked
                is VpsState.KeyChanged, is VpsState.Ended -> true
                else -> false
            }
        }
        ?: entries.firstOrNull { it.index == connectionVps }
        ?: entries.firstOrNull()

/** The line under a VPS's name: where it is, and what is known of it. [time] words a moment (epoch milliseconds). */
internal fun vpsLine(entry: VpsEntry, state: VpsState, time: (Long) -> String): String {
    val known = when (state) {
        VpsState.Unchecked -> "ещё не проверен"
        is VpsState.Checking -> "проверяется"
        is VpsState.Failed -> "проверка не удалась ${time(state.atMs)}"
        is VpsState.KeyChanged -> "SSH-ключ изменился"
        VpsState.KeyRefused -> "проверка остановлена"
        is VpsState.Checked -> "${state.box.countText()} · проверено ${time(state.atSeconds * 1000)}"
        is VpsState.Running -> RunTexts.running(state.run.request.work).replaceFirstChar { it.lowercase() }
        // under a result the list is as the server was inspected right after; with no list, the result says what is known
        is VpsState.Ended -> state.box?.let { "${it.countText()} · проверено ${time(state.atSeconds * 1000)}" }
            ?: RunTexts.title(state.end).replaceFirstChar { it.lowercase() }
    }
    // a VPS without a name of its own is called by its address: the line does not say the address twice
    return listOfNotNull("VPS", entry.host.takeIf { entry.name.isNotBlank() }, known).joinToString(" · ")
}

/** «Подробнее»: what the inspection read of one installation, a label and a value each; what it did not read is left out. */
internal fun instanceDetails(install: Installation, checkedAt: Long = 0L, time: (Long) -> String = { "" }): List<Pair<String, String>> {
    val unit = install.units.firstOrNull()
    val proc = install.procs.firstOrNull()
    val store = install.stores.firstOrNull()
    val base = store?.files?.firstOrNull { it == "csqtt.db" || it == "passwords.json" }
    val restarts = unit?.restarts ?: install.containers.firstOrNull()?.restarts
    return listOfNotNull(
        unit?.let { "Служба" to it.id },
        install.containers.firstOrNull()?.let { "Контейнер" to it.name },
        (unit?.exec?.takeIf { it.isNotEmpty() } ?: proc?.exe)?.let { "Бинарник" to it },
        listOfNotNull(install.build?.version?.takeIf { it.isNotBlank() }, proc?.sha?.takeIf { it.isNotEmpty() }?.let { "sha256 ${it.take(7)}…" })
            .takeIf { it.isNotEmpty() }?.let { "Сборка" to it.joinToString(" · ") },
        (install.claims.configDir ?: store?.dir)?.let { "Каталог" to it },
        base?.let { file ->
            "База" to listOfNotNull(
                file, install.clients?.let { "$it ${ServerTexts.plural(it, "клиент", "клиента", "клиентов")}" },
            ).joinToString(" · ")
        },
        install.claims.iface?.let { "Интерфейс" to listOfNotNull(it, install.claims.subnet).joinToString(" · ") },
        listOfNotNull(install.claims.udpPort?.let { "UDP $it" }, install.claims.webPort?.let { "панель $it" })
            .takeIf { it.isNotEmpty() }?.let { "Порты" to it.joinToString(" · ") },
        install.uptimeSeconds?.let { up ->
            // card p3-phone-2 (D9): the moment it started, which never goes stale; the age where the check time is unknown
            val started = ServerTexts.startedAt(up, checkedAt)?.let { time(it * 1000) }?.takeIf { it.isNotEmpty() }
            "Запущен" to listOfNotNull(
                started ?: ServerTexts.uptime(up), restarts?.let { "$it ${ServerTexts.plural(it, "перезапуск", "перезапуска", "перезапусков")}" },
            ).joinToString(" · ")
        },
    )
}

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
import com.csqtt.deploy.plan.Contest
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
 * where it happened: [ssh] before the sign-in was through, [privilege], the link lost once the server had answered ([lost],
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

    /** The link was lost in the sign-in or after it: the server did answer, so nothing here says it is down or unreachable. */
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
        // (two of the app's or stock ones are asked about instead: KeepChoice)
        "B9" -> "Два сервера на одном порту" to "Работает только один из них. Уберите лишний там, где его создавали."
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
     * What a person who came for a new server may want instead, as it keeps the clients of the one that is here: [Action.UPDATE] of
     * an older one, [Action.REPAIR] of one that is broken. Null beside servers that need neither (the operator, 2027-01-02),
     * and beside one whose port another server has: which of them works is the list's question (Contest), and one may be off by choice.
     */
    val insteadOfNew: Action? get() = entries.filter { !swgOwned(it) && Contest.rivals(it.installation, classification).isEmpty() }.flatMap { it.offers }.map { it.action }.let { offered ->
        when {
            Action.UPDATE in offered || Action.UPDATE_FROM_21 in offered -> Action.UPDATE
            Action.REPAIR in offered -> Action.REPAIR
            else -> null
        }
    }

    /**
     * Whether «Создать новый» is offered: nothing stops a new install, and there is a way to make one — the engine's place
     * for one of ours («Отдельно»), or a swgPanel node here to put one on («На swgPanel»).
     */
    val canCreate: Boolean get() = stops.isEmpty() && (draft != null || swg?.role == SwgHost.Role.MASTER || swg?.role == SwgHost.Role.NODE)

    /** The servers among the entries: what «Нашлось N серверов CSQTT» counts — not leftovers, not another protocol's. */
    val servers: Int
        get() = entries.count { it.installation.state != InstallState.LEFTOVER && it.compatibility != Compatibility.OTHER_PROTOCOL }

    /** «3 сервера», swgPanel's own among them; what is left of a removed one is none. «swgPanel» where it has none yet. */
    fun countText(): String {
        val host = swg?.takeIf { it.role != null }
        // the node's servers one by one (a Docker node's fold into one entry: SwgHost.servers), and every other server
        val n = host?.servers.orEmpty().size + entries.count { (host == null || !swgOwned(it)) && it.installation.state != InstallState.LEFTOVER }
        return when {
            n > 0 -> "$n ${ServerTexts.plural(n, "сервер", "сервера", "серверов")}"
            host != null -> "swgPanel"
            else -> "серверов нет"
        }
    }

    /** What is left here of removed servers, by name. */
    val leftovers: Set<String> get() = entries.filter { it.installation.state == InstallState.LEFTOVER }.mapTo(HashSet()) { it.installation.name }

    /** The leftovers «Скрыть» may put out of sight. One whose Docker is stopped may be a server that runs: it stays. */
    val hideable: Set<String> get() = entries.filter { it.installation.hides }.mapTo(HashSet()) { it.installation.name }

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
    val lostAt = progress.lost?.let { ServerTexts.lost(it).fact }
    rows += when {
        progress.ssh != null -> CheckRow(CheckRowId.Ssh, RowState.Failed, ServerTexts.ssh(progress.ssh, progress.login).fact)
        lostAt != null && progress.stage == CheckStage.Connecting -> CheckRow(CheckRowId.Ssh, RowState.Failed, lostAt)
        progress.stage == CheckStage.Connecting -> CheckRow(CheckRowId.Ssh, RowState.Active, progress.login)
        else -> CheckRow(CheckRowId.Ssh, RowState.Done, "${progress.login} · $how")
    }
    val notRoot = box?.stops?.firstOrNull { ServerTexts.rowOf(it.finding) == CheckRowId.Root }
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
internal data class ShownAction(val action: Action, val text: String, val sub: String?, val primary: Boolean, val danger: Boolean)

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
internal data class InstanceView(
    val key: String,
    val title: String,
    val sub: String,
    /** «Docker» or «bare-metal»; null where it is not known. */
    val tag: String?,
    val name: String,
    val state: Pair<String, Tone>,
    val live: Boolean,
    val qualifier: Pair<String, Tone>?,
    val note: String?,
    /** In the card's row, the recommended first: two at most, the row never wraps. */
    val actions: List<ShownAction>,
    /** «Обновить» of a running server of ours: a line over the row, in no button's place. */
    val update: ShownAction?,
    /** Behind ⋮, what takes away last. */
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
    /** The profiles of the servers a start of this one switches off (Contest): the phone may be on one of them. */
    val beside: List<ServerProfile> = emptyList(),
) {
    /** What is wrong with it, in a word; null where nothing is: a server that works is a green dot, and no word (the operator, 2027-01-01). */
    val word: Pair<String, Tone>? get() = if (live) qualifier else state

    /** The dot's colour; its word for a screen reader is [word]'s, else [state]'s. */
    val dot: Tone get() = word?.second ?: state.second

    /**
     * «Панель»: a server of ours that runs, whose panel opens from outside, at an address the phone holds or can read from the
     * server. What listens on the server alone is «Доступ к панели»'s to tell.
     */
    val opensPanel: Boolean get() = hasPanel && live && !entry.installation.claims.panelLocal

    /** «Доступ к панели»: how its panel is opened is known to the phone, or can be read from the server. */
    val hasPanel: Boolean get() = entry.installation.owner == Owner.OURS && (panelHolder != null || panelReadId != null)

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
    fun of(box: ServerBox, vps: Int, vpsHost: String, profiles: List<ServerProfile>): List<InstanceView> {
        val on = profilesOn(box, vps, vpsHost, profiles)
        val drift = drift(box, vps, profiles, on)
        return box.entries.map { entry ->
            view(entry, box, on[entry.installation.name].orEmpty(), drift?.takeIf { it.first === entry }?.second, panelHolder(entry, vps, vpsHost, profiles))
                .copy(beside = Contest.rivals(entry.installation, box.classification).flatMap { on[it.name].orEmpty() }.distinct())
        }.let { views ->
            // two that would read the same are told apart by their ports, and only they (the operator, 2027-01-01)
            val alike = views.groupingBy { Triple(it.title, it.sub, it.tag) }.eachCount()
            views.map { view ->
                val port = view.entry.installation.claims.udpPort
                if (port == null || alike.getValue(Triple(view.title, view.sub, view.tag)) == 1) view
                else view.copy(sub = listOf(view.sub, "порт $port").filter { it.isNotEmpty() }.joinToString(" · "))
            }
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

    private fun view(entry: Entry, box: ServerBox, profiles: List<ServerProfile>, stale: ServerProfile?, panelHolder: ServerProfile?): InstanceView {
        val install = entry.installation
        val shown = entry.offers.filterNot { it.folded }
        fun offered(action: Action) = shown.any { it.action == action }
        // a running server's new version is a line over its buttons and takes the place of none (the operator, 2027-01-01); a
        // server with no «Подключиться» (another app's) has «Обновить» as its button
        val update = shown.firstOrNull { it.action == Action.UPDATE && offered(Action.CONNECT) }
        // the row is what the server is for: the connection, the start or the repair, a broken one's log. What is left of one
        // has its removal there only where nothing brings it back
        val row = shown.filter {
            it !== update && it.action !in IN_MENU && !(it.action == Action.REMOVE_LEFTOVERS && offered(Action.RESTORE))
        }.take(2)
        // one «Удалить»: whether the base goes too is asked in its window
        val rest = entry.offers.filterNot { it in row || it === update || it.action == Action.REMOVE_WITH_STORE }
        val actions = row.map { shownAction(it, box.carried).let { a -> if (update != null && a.action == Action.CONNECT) a.copy(primary = true) else a } }.let { list ->
            // «Обновить с сервера» reads the connection back: in the place of «Подключиться» (one main button on a card, §0 item 26)
            if (stale == null) list
            else listOf(ShownAction(Action.CONNECT, "Обновить с сервера", null, primary = true, danger = false)) + list.filter { it.action != Action.CONNECT }
        }
        return InstanceView(
            key = install.name,
            title = install.title.ifEmpty { product(install) },
            sub = sub(install),
            tag = tag(install),
            name = install.name,
            state = state(install),
            live = install.state == InstallState.RUNNING,
            qualifier = qualifier(entry, stale),
            note = note(entry, stale),
            actions = actions,
            update = update?.let { shownAction(it, box.carried).copy(sub = "Есть новая версия: ${box.carried}") },
            more = rest.map { shownAction(it, box.carried) }.sortedBy { it.danger },
            profiles = profiles,
            panelHolder = panelHolder,
            entry = entry,
            stale = stale,
        )
    }

    private val IN_MENU = setOf(
        Action.RESTART, Action.CERTIFICATE, Action.INTO_DOCKER, Action.OUT_OF_DOCKER, Action.REMOVE, Action.REMOVE_WITH_STORE,
    )

    /** «CSQTT 2.6.1»; a build whose version the inspection could not read is named without one. */
    private fun product(install: Installation): String {
        val mrtt = install.owner == Owner.MRTT || install.owner == Owner.MRTT_BETA || install.build?.line == ProtocolLine.MRTT
        val version = install.build?.version?.takeIf { it.isNotBlank() }?.let { Version.parse(it)?.toString() ?: it }
        return listOfNotNull(if (mrtt) "MRTT" else "CSQTT", version).joinToString(" ")
    }

    /**
     * The line under a card's title: what a named server is, and whose it is where that is not the app's. Its service, ports and
     * running time are «Подробнее»'s (the operator, 2027-01-01).
     */
    private fun sub(install: Installation): String {
        if (install.dockerUnseen) return ""
        if (install.state == InstallState.LEFTOVER) return if (Manager.hasDatabase(install)) "база клиентов осталась" else "остались файлы"
        val whose = when (install.owner) {
            Owner.OURS, Owner.MRTT, Owner.MRTT_BETA -> null
            Owner.SWG_BARE, Owner.SWG_DOCKER -> listOfNotNull("на swgPanel", install.claims.iface).joinToString(" · ")
            Owner.APP_STANDARD, Owner.APP_SIDE, Owner.SIDE_TOOL -> if (install.build?.sanityBuild == true) "сборка SanityProtocol" else "другое приложение"
            Owner.HANDMADE, Owner.UNKNOWN -> "установлен вручную"
        }
        return listOfNotNull(product(install).takeIf { install.title.isNotEmpty() }, whose).joinToString(" · ")
    }

    /** What runs it, in a grey tag; null where that is not known, and for what is left of a server. */
    private fun tag(install: Installation): String? = when (install.runtime) {
        Runtime.SYSTEMD -> TAG_BARE
        Runtime.DOCKER -> TAG_DOCKER
        Runtime.PROCESS, Runtime.NONE -> null
    }

    /** How it runs, for «Подробнее»: its state's word, a restart loop's count, a failure's reason. */
    internal fun stateLine(install: Installation): String {
        // a count of 0 is none yet: systemd counts a restart only once its RestartSec is over (3 s in the app's units), so a
        // server whose start just failed reads «перезапускается» alone (card p3-server-envpass)
        val restarts = Regex("(\\d+) restarts").find(install.detail)?.groupValues?.get(1)?.toIntOrNull()?.takeIf { it > 0 }
        val how = when (install.state) {
            InstallState.RUNNING, InstallState.LEFTOVER -> null
            InstallState.CRASH_LOOPING ->
                restarts?.let { "$it ${ServerTexts.plural(it, "перезапуск", "перезапуска", "перезапусков")}" } ?: ServerTexts.stateNote(install.detail)
            else -> ServerTexts.stateNote(install.detail)
        }
        return listOfNotNull(state(install).first, how?.takeIf { it.isNotEmpty() }).distinct().joinToString(" · ")
    }

    private fun state(install: Installation): Pair<String, Tone> = when (install.state) {
        InstallState.RUNNING -> "работает" to Tone.Ok
        InstallState.CRASH_LOOPING -> "перезапускается" to Tone.Danger
        InstallState.FAILED -> "не запускается" to Tone.Danger
        InstallState.STOPPED -> "остановлен" to Tone.Muted
        InstallState.DORMANT -> "выключен" to Tone.Muted
        // (Docker, which may run it, was stopped and not asked: nothing says that it is gone)
        InstallState.LEFTOVER -> (if (install.dockerUnseen) "Docker остановлен" else "удалён") to Tone.Muted
    }

    private fun qualifier(entry: Entry, stale: ServerProfile?): Pair<String, Tone>? = when {
        entry.compatibility == Compatibility.OUTDATED_21 -> "устарел" to Tone.Warn
        entry.compatibility == Compatibility.OTHER_PROTOCOL -> "другой протокол" to Tone.Warn
        entry.compatibility == Compatibility.NEWER_THAN_APP -> "новее приложения" to Tone.Warn
        stale != null -> "профиль устарел" to Tone.Warn
        else -> null
    }

    /** Why nothing can be done with it, or what is out of date: what an action does is its question's to say (the operator, 2027-01-01). */
    private fun note(entry: Entry, stale: ServerProfile?): String? = entry.note ?: stale?.let {
        "На сервере UDP ${entry.installation.claims.udpPort}, в профиле «${it.name}» — ${it.port}. «Обновить с сервера» прочитает данные с сервера"
    }

    internal fun shownAction(offer: Offer, carried: Version): ShownAction {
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
            Action.REMOVE, Action.REMOVE_WITH_STORE -> "Удалить" to null
            Action.RESTORE -> "Восстановить" to null
            Action.REMOVE_LEFTOVERS -> "Удалить остатки" to null
        }
        val destroys = offer.action in setOf(Action.REMOVE, Action.REMOVE_WITH_STORE, Action.REMOVE_LEFTOVERS)
        return ShownAction(offer.action, text, sub, primary = offer.recommended && !destroys, danger = destroys)
    }
}

/** How a server is installed, as its card's tag says it. */
internal const val TAG_BARE = "bare-metal"
internal const val TAG_DOCKER = "Docker"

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

internal val Installation.hides: Boolean get() = state == InstallState.LEFTOVER && !dockerUnseen

/** Whether «Сервер» shows every VPS at once: as this session chose, else as the phone keeps it; one VPS is its own screen. */
internal fun serverTabAll(entries: List<VpsEntry>, session: Boolean?, stored: Boolean): Boolean = entries.size > 1 && (session ?: stored)

/**
 * The VPS of «Все серверы» the user is looking at, of [sections] — a VPS, where its section starts, how long it is — on a
 * screen from [start] to [end]: those whose head, [head] long, is whole on it, and one that takes half of it.
 */
internal fun sectionsInSight(sections: List<Triple<Int, Int, Int>>, start: Int, end: Int, head: Int): Set<Int> =
    sections.filter { (_, from, size) ->
        from >= start && from + head <= end || (minOf(end, from + size) - maxOf(start, from)) * 2 >= end - start
    }.mapTo(HashSet()) { it.first }

/** What a tap on a VPS does where a new server's place is chosen. */
internal enum class NewServerOn { Opens, Checks, Waits, Off }

/** Whether a new server can be put on a VPS in [state], and why not where its line does not say it. */
internal fun newServerOn(state: VpsState): Pair<NewServerOn, String?> = when (state) {
    VpsState.Unchecked, VpsState.KeyRefused, is VpsState.Failed -> NewServerOn.Checks to null
    is VpsState.Checking -> NewServerOn.Waits to null
    // (a check in place of a result with no list would take the result away unread: it is looked at on its own VPS)
    is VpsState.KeyChanged, is VpsState.Running -> NewServerOn.Off to null
    is VpsState.Checked, is VpsState.Ended -> state.list.let { box ->
        when {
            box == null -> NewServerOn.Off to null
            box.canCreate -> NewServerOn.Opens to null
            else -> NewServerOn.Off to (box.stops.firstOrNull()?.let { ServerTexts.stop(it).fact } ?: box.noDraft)
        }
    }
}

/**
 * What is known of a VPS, and when it was learnt. [counts]: how many servers it has, where they are not on the screen
 * themselves. [time] words a moment (epoch milliseconds).
 */
internal fun vpsKnown(state: VpsState, counts: Boolean, time: (Long) -> String): String {
    fun list(box: ServerBox, at: Long) = if (counts) box.countText() else "проверено ${time(at * 1000)}"
    return when (state) {
        VpsState.Unchecked -> "ещё не проверен"
        is VpsState.Checking -> "проверяется"
        is VpsState.Failed -> "проверка не удалась ${time(state.atMs)}"
        is VpsState.KeyChanged -> "SSH-ключ изменился"
        VpsState.KeyRefused -> "проверка остановлена"
        is VpsState.Checked -> list(state.box, state.atSeconds)
        is VpsState.Running -> RunTexts.running(state.run.request.work).replaceFirstChar { it.lowercase() }
        // under a result the list is as the server was inspected right after; with no list, the result says what is known
        is VpsState.Ended -> state.box?.let { list(it, state.atSeconds) } ?: RunTexts.title(state.end).replaceFirstChar { it.lowercase() }
    }
}

/** The line under a VPS's name: where it is, and [vpsKnown]. One without a name of its own is called by its address, said once. */
internal fun vpsLine(entry: VpsEntry, state: VpsState, counts: Boolean, time: (Long) -> String): String =
    listOfNotNull(entry.host.takeIf { entry.name.isNotBlank() }, vpsKnown(state, counts, time)).joinToString(" · ")

/** «Подробнее»: what the inspection read of one installation, a label and a value each; what it did not read is left out. */
internal fun instanceDetails(install: Installation, checkedAt: Long = 0L, time: (Long) -> String = { "" }): List<Pair<String, String>> {
    val unit = install.units.firstOrNull()
    val proc = install.procs.firstOrNull()
    val store = install.stores.firstOrNull()
    val base = store?.files?.firstOrNull { it == "csqtt.db" || it == "passwords.json" }
    val restarts = unit?.restarts ?: install.containers.firstOrNull()?.restarts
    return listOfNotNull(
        "Состояние" to InstanceViews.stateLine(install),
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

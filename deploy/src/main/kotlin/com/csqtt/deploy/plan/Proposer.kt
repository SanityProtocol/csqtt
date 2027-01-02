// SPDX-FileCopyrightText: 2026 SanityProtocol
// SPDX-License-Identifier: PolyForm-Noncommercial-1.0.0
//
// «Создать новый» (P2-PLAN §1.5; P2 B6): a proposal for a new instance of ours that collides with nothing on the box, the
// checks an edited one is held to, and the plan a choice becomes. Every installation's claims count, running or not: a
// stopped stock install's helper kills its port's holder and deletes its TUN when it next starts (server-footprints.md §3).
package com.csqtt.deploy.plan

import com.csqtt.deploy.inspect.Classification
import com.csqtt.deploy.inspect.Installation
import com.csqtt.deploy.inspect.Inventory
import com.csqtt.deploy.inspect.Owner
import kotlin.random.Random

/** A new instance: id (6 hex), its instance name `sqc-<id>`, interface, /24, ports, local-proxy slot, web bind. */
data class Proposal(val id: String, val iface: String, val subnet: String, val udpPort: Int, val webPort: Int, val slot: Int,
    /** null: every address; "127.0.0.1": behind the user's own reverse proxy (D22). */
    val webBind: String? = null,
    /** Docker mode (D4; P2 B13a): the instance a container of our own image, not a systemd unit. */
    val docker: Boolean = false) {
    val instance: String get() = "sqc-$id"
    val unit: String get() = "sanity-csqtt-$id.service"
}

/** A field of a proposal that cannot stand, and why (the app shows it beside the field). */
data class ProposalProblem(val field: String, val reason: String)

/** A proposal could not be made: why (a seventh instance of ours, every private /24 taken). */
class ProposalRefused(val reason: String) : Exception(reason)

/**
 * What the run re-checks first (§1.4): it fails cleaned, and the engine inspects again, if the box moved since. [ownPorts]
 * may be held, but only by this installation's own server (a move's stock ports); [binaryPath] and [binarySha] are its
 * unit's binary on disk, [container] its Docker container (B6 review F8).
 */
data class Expect(val freePorts: Set<Int>, val freeIface: String?, val freeSubnet: String?, val unit: String?, val binarySha: String?,
    val binaryPath: String? = null, val container: String? = null, val ownPorts: Set<Int> = emptySet())

/** A choice made: what runs, on what, what it will change and what it will not, and what the user types to confirm. */
data class Plan(val action: Action, val target: String?, val proposal: Proposal?, val expect: Expect, val will: List<String>,
    val unchanged: List<String>, val confirm: String?)

object Proposer {
    const val PORT_LO = 40_000
    const val PORT_HI = 59_999

    /** [ProposalProblem.reason] of a port something on the box holds. */
    const val PORT_TAKEN = "занят"

    /**
     * The family's own ports (main, side, the diagnostics): a stock install may come back on them. Never proposed; taken when asked
     * for, so that a server put back from a copy keeps the ports its people's links name (card p3-backup).
     */
    val FAMILY_PORTS = setOf(46_000, 46_002, 46_003, 46_004, 46_100, 46_102)

    /** swg-panel's own pools (§1.5): its dial-in exits' 42821–42899, WireGuard's 51820, its WDTT and csqtt defaults from 56000. */
    val SWG_PORTS = (42_821..42_899).toSet() + 51_820 + (56_000..56_009)

    /** Interface names the family's own helpers own or delete (stock deletes csqtt1 at every start, B17). */
    private val FAMILY_IFACE = Regex("^(csqtt|csqtp|mrtt|mrtx)")

    /** Local-proxy slots: 0 is the stock default instance's (and swg's), 1 the stock side's. */
    val SLOTS = 2..7
    private val ID = Regex("^[0-9a-f]{6}$")

    /**
     * What the removal of an instance whose manifest was lost leaves open, [after] «останутся»: its openings are found by their
     * names, and a port in firewalld's shared zone cannot be told from one opened before (B11c verify), nor is a ufw rule under
     * another comment the instance's by name (a server put in the app's folders by hand, P3 plan §0 item 26b, D4).
     */
    private fun openedElsewhere(after: String = "") =
        "Порты, открытые для него в общей зоне firewalld, правилами ufw с другим комментарием или правилами iptables и nftables, " +
            "добавленными вручную, ${after}останутся открытыми"

    /** The env key a server sets over its store's main password at every start (rust-server main.rs; card p3-server-envpass). */
    private const val MAIN_PASSWORD = "CSQTT_MAIN_PASSWORD"

    /** The first server build with --read-store. */
    private val READS_STORE = Version(2, 6, 0)

    /** The runs that tidy or start an instance of ours, and so take [MAIN_PASSWORD] out of its env (run.sh inst_env_main_out; «Запустить» is run.sh's restart). */
    private val ENV_PASSWORD_ACTIONS = setOf(Action.REBUILD_MANIFEST, Action.UPDATE, Action.REPAIR, Action.RESTART, Action.START, Action.RESTORE)

    const val ENV_PASSWORD = "Основной пароль будет убран из файла env: он уже хранится в базе сервера, и пароль, сменённый в панели, " +
        "перестанет возвращаться к прежнему при перезапуске"

    /** A server the app did not make: its id is no 6 hex (P3 plan §0 item 26b). */
    private fun handmade(install: Installation): Boolean = com.csqtt.deploy.inspect.InstanceId.of(install)?.let { !com.csqtt.deploy.inspect.InstanceId.ownShape(it) } == true

    private val IFACE = Regex("^[a-z][a-z0-9]{0,14}$")

    fun propose(classification: Classification, inv: Inventory, random: Random = Random.Default): Proposal {
        val ids = ourIds(classification, inv)
        var id: String
        do id = "%06x".format(random.nextInt(0x1000000)) while (id in ids)
        val ifaces = takenIfaces(classification, inv)
        val iface = (0..99).map { "sqc$it" }.first { it !in ifaces }
        val subnet = firstFree(blocking(classification, inv))
            ?: throw ProposalRefused("все частные подсети /24 на сервере заняты" + (covering(takenNets(classification, inv))?.let { " (${it.name})" } ?: ""))
        val slot = SLOTS.firstOrNull { it !in usedSlots(classification) }
            ?: throw ProposalRefused("на сервере уже ${SLOTS.count()} наших экземпляров — больше не поддерживается")
        val ports = FAMILY_PORTS + takenPorts(classification, inv)
        fun pick(other: Int?): Int {
            repeat(10_000) {
                val port = PORT_LO + random.nextInt(PORT_HI - PORT_LO + 1)
                if (port !in ports && port != other) return port
            }
            throw ProposalRefused("в $PORT_LO–$PORT_HI не нашлось свободного порта")
        }
        val udp = pick(null)
        return Proposal(id, iface, subnet, udp, pick(udp), slot)
    }

    /**
     * An edited proposal, held to what a fresh one is made from. [fromCopy]: a server made from a copy (card p3-backup) may have
     * the ports its people's links name, whichever they are, as long as nothing on this box holds them.
     */
    fun problems(p: Proposal, classification: Classification, inv: Inventory, fromCopy: Boolean = false): List<ProposalProblem> {
        val out = mutableListOf<ProposalProblem>()
        if (!ID.matches(p.id)) out += ProposalProblem("id", "6 шестнадцатеричных цифр")
        else if (p.id in ourIds(classification, inv)) out += ProposalProblem("id", "уже занят")
        if (!IFACE.matches(p.iface)) out += ProposalProblem("iface", "1–15 латинских букв и цифр, с буквы")
        else if (FAMILY_IFACE.containsMatchIn(p.iface)) out += ProposalProblem("iface", "имя занято программами csqtt и MRTT")
        else if (p.iface in takenIfaces(classification, inv)) out += ProposalProblem("iface", "уже есть на сервере")
        val net = parse(p.subnet)
        val network = net?.let { (n, _) -> "${n ushr 24 and 255}.${n ushr 16 and 255}.${n ushr 8 and 255}.${n and 255}/24" }
        when {
            net == null || net.second != 24 -> out += ProposalProblem("subnet", "нужна подсеть /24, например 10.77.0.0/24")
            p.subnet != network -> out += ProposalProblem("subnet", "адрес сети: $network")
            !isPrivate(net.first) || inStock(net.first) -> out += ProposalProblem("subnet", "частная сеть вне 10.66.0.0/16, например 10.77.0.0/24")
            else -> blocking(classification, inv).firstOrNull { it.overlaps(net.first, 24) }?.let { out += ProposalProblem("subnet", "пересекается с ${it.name}") }
        }
        val ports = if (fromCopy) heldPorts(classification, inv) else takenPorts(classification, inv)
        for ((field, port) in listOf("udpPort" to p.udpPort, "webPort" to p.webPort)) {
            if (port !in (if (fromCopy) 1 else 1024)..65_535) out += ProposalProblem(field, "1024–65535")
            else if (port in ports) out += ProposalProblem(field, PORT_TAKEN)
        }
        if (p.udpPort == p.webPort) out += ProposalProblem("webPort", "совпадает с UDP-портом")
        if (p.slot !in SLOTS) out += ProposalProblem("slot", "${SLOTS.first}–${SLOTS.last}")
        else if (p.slot in usedSlots(classification)) out += ProposalProblem("slot", "уже занят")
        if (p.webBind != null && p.webBind != "127.0.0.1") out += ProposalProblem("webBind", "все адреса или 127.0.0.1")
        return out
    }

    /** The plan for a new instance: nothing else on the box changes, and it says so by name. */
    fun createPlan(p: Proposal, classification: Classification): Plan = Plan(
        action = Action.CREATE,
        target = p.instance,
        proposal = p,
        expect = Expect(setOf(p.udpPort, p.webPort), p.iface, p.subnet, unit = null, binarySha = null),
        will = listOf("Новый сервер ${p.instance}: UDP ${p.udpPort}, панель ${p.webPort}" +
            (if (p.webBind != null) " (только ${p.webBind})" else "") + ", интерфейс ${p.iface}, подсеть ${p.subnet}"),
        unchanged = classification.installations.map { "${it.listed} — без изменений" },
        confirm = null,
    )

    /**
     * The plan for an offer on an installation. The run expects to find the installation's unit, its binary on disk and its
     * container as they were; a move (a stock install into our layout) carries the new instance it becomes: a fresh id,
     * interface, /24 and slot, its client-facing ports kept, held only by the server it replaces (§1.7; B6 review F7). That
     * instance is drawn here, so a caller shows and then runs this one plan (or passes a seeded [random]); it throws
     * [ProposalRefused] when the instance cannot be made, which the manager names instead of offering the move.
     */
    fun offerPlan(entry: Entry, offer: Offer, classification: Classification, inv: Inventory, carried: Version,
        random: Random = Random.Default): Plan {
        val install = entry.installation
        val move = install.owner != Owner.OURS && offer.action in setOf(Action.UPDATE, Action.REPAIR, Action.UPDATE_FROM_21)
        // (the servers this one's start sets aside: Contest)
        val aside = if (move || offer.action in setOf(Action.START, Action.RESTART, Action.RESTORE)) Contest.rivals(install, classification) else emptyList()
        val others = classification.installations.filter { it !== install && it !in aside }.map { "${it.listed} — без изменений" }
        val unit = install.units.firstOrNull()
        val binary = unit?.exec?.takeIf { it.isNotEmpty() }?.let { path -> inv.exeAt(path)?.let { path to it.sha } }
        val proposal = if (move) proposeMove(install, classification, inv, random) else null
        val stockPorts = setOfNotNull(install.claims.udpPort, install.claims.webPort)
        val installed = Version.parse(install.build?.version.orEmpty())
        val db = install.stores.firstOrNull()?.dir
        // a stock install's removal lists every object it has, what stays and why, before it is confirmed (B11b)
        val foreign = if (install.owner != Owner.OURS && offer.action in setOf(Action.REMOVE, Action.REMOVE_WITH_STORE, Action.REMOVE_LEFTOVERS)) {
            com.csqtt.deploy.run.ForeignRemoval.listing(install, classification, inv, purge = offer.action != Action.REMOVE)
        } else null
        val will = foreign?.will ?: when (offer.action) {
            Action.CONNECT -> listOf("Чтение настроек подключения ${install.label} (на сервере ничего не меняется)")
            // a server put in the app's folders by hand is tidied in place (P3 plan §0 item 26b, D3): said in one line; one the app
            // made gets the same steps only where its layout needs them, said as a condition (the card's verify 2, W5)
            Action.REBUILD_MANIFEST -> if (handmade(install)) listOf("${install.label}: папка current станет выпуском приложения (её файлы " +
                "останутся в нём), в службу добавится строка обновления, манифест будет записан по тому, что есть на сервере; " +
                "сервер не перезапускается, клиенты не затрагиваются", openedElsewhere("при удалении "))
            else listOf("${install.label}: его манифест будет собран заново по тому, что есть на сервере; сервер и клиенты не затрагиваются",
                "Если сервер ставили не через приложение: папка current станет выпуском приложения (её файлы останутся в нём), " +
                    "в службу добавится строка обновления; сервер не перезапускается",
                openedElsewhere("при удалении "))
            Action.UPDATE, Action.REPAIR -> if (install.owner == Owner.OURS) {
                if (installed != null && carried > installed) listOf("${install.label}: тот же экземпляр, сборка $carried вместо $installed, клиенты сохранятся")
                else listOf("${install.label}: тот же экземпляр, та же сборка заново, клиенты сохранятся")
            } else listOf("${install.label} переедет в наш формат как ${proposal?.instance}: клиенты, пароли, панель и порты сохранятся, " +
                "старая установка будет удалена после проверки")
            Action.UPDATE_FROM_21 -> listOf("${install.label} переедет на $carried как ${proposal?.instance}: клиенты 2.1 перестанут подключаться")
            Action.REMOVE -> listOf("${install.label} будет удалён" + (db?.let { "; база $it останется" + if (install.owner == Owner.OURS) " — «Восстановить» вернёт клиентов" else "" } ?: "")) +
                // its manifest lost, or a server the app did not make: what its removal cannot find by name stays open (the card's
                // whole-card review R6: a tidied hand-made server's own ufw rules)
                if (Manager.manifestLost(install) || handmade(install)) listOf(openedElsewhere()) else emptyList()
            Action.REMOVE_WITH_STORE, Action.REMOVE_LEFTOVERS -> listOf("${install.label} будет удалён" +
                if (install.stores.isNotEmpty()) " вместе с клиентами и настройками" else "") +
                // a server the app did not make: its own ufw rules stay, as for «Удалить» (the card's verify 2, W2)
                if (handmade(install)) listOf(openedElsewhere()) else emptyList()
            Action.RESTART -> listOf("${install.label} будет перезапущен: клиенты переподключатся")
            Action.START -> listOf("${install.label} будет запущен")
            Action.INTO_DOCKER, Action.OUT_OF_DOCKER -> listOf(
                "${install.label} будет работать " + (if (offer.action == Action.INTO_DOCKER) "в Docker" else "без Docker, как обычная служба") +
                    ": пользователи, пароли, ссылки, адрес и порты останутся прежними",
                "Подключения прервутся на несколько секунд и восстановятся сами",
                "Если на новом месте сервер не заработает, он вернётся обратно сам")
            Action.CERTIFICATE -> listOf("Панель ${install.label} возьмёт сертификат из файлов на сервере; сервер не перезапускается")
            Action.JOURNAL -> listOf("Журнал ${install.label} (на сервере ничего не меняется)")
            Action.RESTORE -> listOf("${install.label} вернётся под тем же именем, с сохранённой базой клиентов")
            Action.CREATE -> listOf("Новый сервер")
        }
        // a run that tidies or starts an instance of ours takes the main password out of its env, its store keeping it (card
        // p3-server-envpass; run.sh inst_env_main_out): said where its env has one (a server made by hand; the app's never do).
        // The tidy, a restart and a start read the store with the server's own binary, which reads it from 2.6.0 on
        // (--read-store): an older one keeps the line, so it is not said there (the card's review F1); an update,
        // a repair and a restore read with the app's own core
        val reads = offer.action !in setOf(Action.REBUILD_MANIFEST, Action.RESTART, Action.START) || (installed != null && installed >= READS_STORE)
        val envPassword = ENV_PASSWORD.takeIf {
            install.owner == Owner.OURS && offer.action in ENV_PASSWORD_ACTIONS && reads && install.stores.any { MAIN_PASSWORD in it.envKeys }
        }
        return Plan(offer.action, install.name, proposal,
            Expect(emptySet(), proposal?.iface, proposal?.subnet, unit?.id, binary?.second,
                binary?.first, install.containers.firstOrNull()?.id, if (move) stockPorts else emptySet()),
            will + (if (aside.isEmpty()) emptyList() else Contest.will(install, classification)) + listOfNotNull(proposal?.let { subnetNote(it.subnet, classification, inv) }, envPassword), if (offer.action in setOf(Action.CONNECT, Action.JOURNAL)) emptyList() else others, offer.confirm)
    }

    /** The instance a move becomes: our resources, the stock install's client-facing ports (its clients keep dialling them). */
    fun proposeMove(install: Installation, classification: Classification, inv: Inventory, random: Random = Random.Default): Proposal {
        val fresh = propose(classification, inv, random)
        return fresh.copy(udpPort = install.claims.udpPort ?: fresh.udpPort, webPort = install.claims.webPort ?: fresh.webPort)
    }

    private fun ourIds(c: Classification, inv: Inventory): Set<String> {
        val names = c.installations.flatMap { it.claims.names } + inv.files.map { it.path }
        return names.mapNotNull { Regex("sanity-csqtt-([0-9a-f]{6})|/sanityprotocol/csqtt/([0-9a-f]{6})").find(it) }
            .map { m -> m.groupValues.drop(1).first { it.isNotEmpty() } }.toSet()
    }

    private fun takenIfaces(c: Classification, inv: Inventory): Set<String> =
        (inv.tuns.map { it.name } + inv.addrs.map { it.dev } + c.installations.mapNotNull { it.claims.iface }).toSet()

    /**
     * A network the box uses: an address's, a route's or an installation's, [name]d as the screens say it. [broad]: a route of
     * the main table over a whole private range (a hoster's 10.0.0.0/8, a VPN's 0.0.0.0/1): a /24 of ours inside it wins over it
     * there, and takes only its own 256 addresses out of its reach.
     */
    private class Taken(val net: Int, val prefix: Int, holder: String, val broad: Boolean) {
        val name: String = "${text(net)}/$prefix" + if (holder.isEmpty()) "" else " ($holder)"

        fun overlaps(other: Int, otherPrefix: Int): Boolean = minOf(prefix, otherPrefix).let { masked(net, it) == masked(other, it) }
    }

    private fun takenNets(c: Classification, inv: Inventory): List<Taken> {
        fun taken(cidr: String, holder: String, broad: (Int, Int) -> Boolean = { _, _ -> false }) =
            parse(cidr)?.let { (net, prefix) -> Taken(net, prefix, holder, broad(net, prefix)) }
        return inv.addrs.mapNotNull { taken(it.cidr, it.dev) } +
            // (run.sh's run_recheck has the same rule for a broad route: change both)
            inv.routes.mapNotNull { r ->
                taken(r.dst, r.dev) { net, prefix -> r.table == "main" && PRIVATE.any { (range, p) -> prefix <= p && masked(range, prefix) == net } }
            } + c.installations.mapNotNull { install -> install.claims.subnet?.let { taken(it, install.name) } }
    }

    /** What a /24 of ours must stay clear of: every network in use; where that leaves none free, all but the [Taken.broad] ones. */
    private fun blocking(c: Classification, inv: Inventory): List<Taken> =
        takenNets(c, inv).let { all -> if (firstFree(all) != null) all else all.filterNot { it.broad } }

    /** The first /24 of [BLOCKS] clear of [taken]. */
    private fun firstFree(taken: List<Taken>): String? {
        for (block in BLOCKS) {
            if (taken.any { it.prefix <= 16 && it.overlaps(block, 16) }) continue
            for (third in if (block ushr 24 == 10) 0..255 else ROUND) {
                val net = block or (third shl 8)
                if (taken.none { it.overlaps(net, 24) }) return "${text(net)}/24"
            }
        }
        return null
    }

    /** The widest network over the whole of 10.77.0.0/16, where ours are made first; null where some of it is outside each. */
    private fun covering(taken: List<Taken>): Taken? = taken.filter { it.prefix <= 16 && it.overlaps(BLOCKS.first(), 16) }.minByOrNull { it.prefix }

    /** What the screens say of [subnet] beside it: the network it lies inside, or why it is not one of 10.77.0.0/16's; else null. */
    fun subnetNote(subnet: String, classification: Classification, inv: Inventory): String? {
        val (net, prefix) = parse(subnet) ?: return null
        if (prefix != 24 || blocking(classification, inv).any { it.overlaps(net, 24) }) return null
        val taken = takenNets(classification, inv)
        taken.filter { it.overlaps(net, 24) }.maxByOrNull { it.prefix }?.let { inside ->
            return "Свободных подсетей на сервере нет, поэтому ${text(net)}/24 взята внутри ${inside.name}: эти 256 адресов той сети станут серверу недоступны"
        }
        return covering(taken)?.let { "Подсети 10.77.0.0/16 заняты: ${it.name}. Взята свободная ${text(net)}/24" }
    }

    private fun takenPorts(c: Classification, inv: Inventory): Set<Int> = SWG_PORTS + heldPorts(c, inv)

    private fun heldPorts(c: Classification, inv: Inventory): Set<Int> =
        c.installations.flatMap { listOfNotNull(it.claims.udpPort, it.claims.webPort) }.toSet() + inv.listens.mapNotNull { it.port }

    /** The installation on the box whose port [port] is, running or not; null: another program holds it. */
    fun portHolder(port: Int, c: Classification): Installation? = c.installations.firstOrNull { port == it.claims.udpPort || port == it.claims.webPort }

    private fun ip(a: Int, b: Int): Int = (a shl 24) or (b shl 16)
    private fun text(n: Int): String = "${n ushr 24 and 255}.${n ushr 16 and 255}.${n ushr 8 and 255}.${n and 255}"
    private fun masked(n: Int, prefix: Int): Int = if (prefix == 0) 0 else n and (-1 shl (32 - prefix))

    /** RFC 1918 space: 10/8, 172.16/12, 192.168/16. */
    private val PRIVATE = listOf(ip(10, 0) to 8, ip(172, 16) to 12, ip(192, 168) to 16)
    private fun isPrivate(n: Int): Boolean = PRIVATE.any { (net, prefix) -> masked(n, prefix) == net }

    /** From 77 up and round: away from the low numbers other VPNs, home routers and a hoster's gateway or DNS take. */
    private val ROUND = (77..255) + (0..76)

    /** Where a new instance's /24 is looked for, in order: 10.77.0.0/16, the rest of 10/8 but the stock family's, 172.16/12, 192.168/16. */
    private val BLOCKS = ROUND.filter { it != 66 }.map { ip(10, it) } + (16..31).map { ip(172, it) } + ip(192, 168)

    /** The stock family's 10.66.0.0/16 (10.66.67/24 the main's, 10.66.68/24 the side's). */
    private fun inStock(n: Int): Boolean = (n ushr 16) == (10 shl 8 or 66)

    /** Every slot an instance of ours uses (its --instance-slot), running or not, or kept for «Восстановить» (B11a review F3). */
    private fun usedSlots(c: Classification): Set<Int> = c.installations.filter { it.owner == Owner.OURS }.flatMap { install ->
        install.procs.map { it.flags } + install.units.map { it.flags } + install.containers.map { it.flags } +
            install.stores.mapNotNull { it.keptFlags } + install.stores.mapNotNull { it.dockerFlags }
    }.mapNotNull { it["--instance-slot"]?.toIntOrNull() }.toSet()

    /** "a.b.c.d/n" as (network, prefix); a bare address is /32. */
    internal fun parse(cidr: String): Pair<Int, Int>? {
        val parts = cidr.trim().split('/')
        val octets = parts[0].split('.').map { it.toIntOrNull() ?: return null }
        if (octets.size != 4 || octets.any { it !in 0..255 }) return null
        val prefix = parts.getOrNull(1)?.toIntOrNull() ?: 32
        if (prefix !in 0..32) return null
        return masked(octets.fold(0) { acc, o -> (acc shl 8) or o }, prefix) to prefix
    }
}

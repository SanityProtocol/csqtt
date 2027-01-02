// SPDX-FileCopyrightText: 2026 SanityProtocol
// SPDX-License-Identifier: PolyForm-Noncommercial-1.0.0
//
// The instance manager (CSQTT-APP-PLAN §6.13; P2-PLAN §1.3, §1.5; P2 B6): for every installation the classifier found, what
// it is to this app and what the user may do with it; for «Создать новый», a proposal that collides with nothing on the
// box; and the plan a choice becomes, with what it will change, what it will not, and the facts the run re-checks before
// it touches anything. Pure: from the Classification and the Inventory only. Nothing runs without the user's choice.
package com.csqtt.deploy.plan

import com.csqtt.deploy.inspect.Classification
import com.csqtt.deploy.inspect.InstallState
import com.csqtt.deploy.inspect.InstanceId
import com.csqtt.deploy.inspect.Installation
import com.csqtt.deploy.inspect.Inventory
import com.csqtt.deploy.inspect.Owner
import com.csqtt.deploy.inspect.ProtocolLine
import com.csqtt.deploy.inspect.Runtime
import com.csqtt.deploy.run.ForeignRemoval
import kotlin.random.Random

/** A server build's version, as its label or startup string names it: 2.5.3, 2.5.1-2 (swg's), 2.6.0. */
data class Version(val major: Int, val minor: Int, val patch: Int, val build: Int = 0) : Comparable<Version> {
    override fun compareTo(other: Version): Int =
        compareValuesBy(this, other, { it.major }, { it.minor }, { it.patch }, { it.build })

    override fun toString() = "$major.$minor.$patch" + if (build > 0) "-$build" else ""

    companion object {
        private val SHAPE = Regex("^(\\d+)\\.(\\d+)(?:\\.(\\d+))?(?:-(\\d+))?")

        fun parse(text: String): Version? = SHAPE.find(text.trim())?.destructured?.let { (a, b, c, d) ->
            Version(a.toIntOrNull() ?: return null, b.toIntOrNull() ?: return null, c.toIntOrNull() ?: 0, d.toIntOrNull() ?: 0)
        }
    }
}

/** What an installation's build is to this app (§1.3 «совместим», «2.1 — устарел», «другой протокол», «новее»). */
enum class Compatibility { COMPATIBLE, OUTDATED_21, OTHER_PROTOCOL, NEWER_THAN_APP, UNKNOWN }

enum class Action {
    /** «Создать новый»: a new instance of ours, from a Proposal. */
    CREATE,

    /**
     * «Подключиться»: a small run that reads the connection back from a copy of the store and pushes nothing (M-148). An
     * instance of ours only: the read-back reads `sqc-<id>`, and a stock install's is a card of its own (the operator,
     * 2026-12-02: deferred).
     */
    CONNECT,

    /** «Обновить»: ours to the carried build; a stock 2.5 install moved into our layout (§1.7). */
    UPDATE,

    /** «Обновить до 2.6» from the 2.1 line or 2.0: its clients stop connecting. */
    UPDATE_FROM_21,
    RESTART,
    START,

    /** «Перенести в Docker» and «Вынести из Docker» (2.6.1 item 10): ours, the same store and build run the other way. */
    INTO_DOCKER,
    OUT_OF_DOCKER,

    /** «Сертификат панели» (2.6.1 item 39): the panel's certificate from its owner's own files on the box. */
    CERTIFICATE,

    /** «Починить»: ours, the same release again with the store kept; a broken stock 2.5 install, the same move as UPDATE. */
    REPAIR,

    /**
     * «Починить» an instance of ours whose manifest was lost (§1.3; B11c review F1): the manifest rebuilt from what lives on the
     * box by its id; the server and its clients untouched, whatever its build.
     */
    REBUILD_MANIFEST,
    JOURNAL,
    /** «Удалить»: the server goes, its store stays (M-110; APP-PLAN §6.10): ours comes back by «Восстановить». */
    REMOVE,

    /** «Удалить» with «Базу клиентов» checked: the server and its store, typed (M-134); a stock install's too (card p3-server-screens). */
    REMOVE_WITH_STORE,

    /** «Восстановить»: our leftovers brought back under the same id, the store kept. */
    RESTORE,
    REMOVE_LEFTOVERS,
}

/**
 * One action offered on an installation. [confirm] is what the user types to confirm a destructive choice (M-110–M-112),
 * set exactly when a clients' base goes ([Manager.TYPED]; the operator, 2027-01-01: «otherwise nothing is typed»). The
 * question's title names the server. [warning] is said before it.
 */
data class Offer(val action: Action, val recommended: Boolean = false, val folded: Boolean = false, val confirm: String? = null,
    val warning: String? = null)

/** One line of the list: the installation, what it is to us, what may be done, and why nothing may when nothing may. */
data class Entry(val installation: Installation, val compatibility: Compatibility, val offers: List<Offer>, val note: String?)

/**
 * A box problem with what the app can do about it (§1.3 "Box problems"): those in [Manager.REPAIRABLE] get «Исправить», the
 * rest (B9, B17…) a name. [subject]: the unit or file its repair acts on (BoxRepair's plan carries it).
 */
data class BoxIssue(val code: String, val detail: String, val repairable: Boolean, val subject: String = "")

object Manager {
    /** Typed where a clients' base goes, in any case (the operator, 2026-12-25: the server's name in it was too hard to type on a phone). */
    const val TYPED = "УДАЛИТЬ"

    /** What is typed for the removal of what is left of [install]: a clients' base in them goes too; with none, or a link alone, nothing is. */
    private fun typedForLeftovers(install: Installation) = TYPED.takeIf { hasDatabase(install) && install.stores.any { it.linkTarget.isEmpty() } }

    private val STOCK = setOf(Owner.APP_STANDARD, Owner.APP_SIDE, Owner.SIDE_TOOL)

    /**
     * §1.3's stock «Починить» list (B1, B2, B5, B6, B11, B18), with a crash loop and an exited container: the move fixes them;
     * and B7, a 2.1 binary failing on a 2.5 store, which «Обновить до 2.6» cures (B6 verify N1); and B16, both runtimes: the move
     * goes from the one that serves and takes both (P2 B13b).
     */
    private val MOVABLE = setOf("B1", "B2", "B3", "B4", "B5", "B6", "B7", "B11", "B16", "B18")

    /** Instances of ours one box holds: the local-proxy slots 2–7. */
    const val MAX_OURS = 6

    /**
     * The list's entries, from the classification and the inventory it was made from (B6 verify R2: required, so no caller
     * gets the weaker list): a holder the claims do not show is found in it (a listener), and a move whose new instance cannot
     * be made is named instead of offered. [docker]: the box can run ours in Docker (DockerMode.refusal is null).
     */
    fun entries(classification: Classification, carried: Version, inv: Inventory, docker: Boolean = false): List<Entry> =
        classification.installations.map { entry(it, classification, carried, inv, docker) }

    /**
     * Every box problem, named (B6 review F10): B14, B24, B15 and our own S1 get «Исправить»; the rest are said, never dropped,
     * so the user learns why an offer is missing (B10's foreign holder of a claimed port, B11's interrupted install…).
     */
    fun boxIssues(classification: Classification): List<BoxIssue> {
        // (two of these servers on one port are the app's own question: Contest)
        val asked = Contest.groups(classification).flatten().mapNotNull { it.claims.udpPort }.toSet()
        return classification.problems.filterNot { p -> p.code == "B9" && asked.any { p.detail.startsWith("UDP $it:") } }.map { problem ->
            BoxIssue(problem.code, problem.detail, repairable = problem.code in REPAIRABLE && problem.subject.isNotEmpty(), subject = problem.subject)
        }
    }

    /** The box problems «Исправить» has a run for (BoxRepair). */
    val REPAIRABLE = setOf("B14", "B24", "B15", "S1")

    /** An instance of ours whose manifest is gone (wiped by hand): its unit there, its state dir without manifest.json (§1.3). */
    fun manifestLost(install: Installation): Boolean = install.owner == Owner.OURS && install.units.isNotEmpty() &&
        install.stores.any { it.dir.startsWith("/var/lib/sanityprotocol/csqtt/") && "manifest.json" !in it.files }

    /** M-150 first, whatever the line (B6 review F3): a build newer than the carried one is never updated or repaired. */
    fun compatibility(install: Installation, carried: Version): Compatibility {
        val build = install.build ?: return Compatibility.UNKNOWN
        if (build.line == ProtocolLine.MRTT) return Compatibility.OTHER_PROTOCOL
        val version = Version.parse(build.version)
        if (version != null && version > carried) return Compatibility.NEWER_THAN_APP
        return when (build.line) {
            ProtocolLine.V20, ProtocolLine.V21 -> Compatibility.OUTDATED_21
            ProtocolLine.V25, ProtocolLine.V26 -> Compatibility.COMPATIBLE
            else -> Compatibility.UNKNOWN
        }
    }

    /** Which claim of an installation another server holds, and who: «UDP 46000» by «swg-csqtt-csqtt1.service». */
    data class Held(val what: String, val by: String)

    /**
     * Another live server holds a port of an installation that could start again: swg-panel's take-over of a stock install
     * (F1). A running installation holds its own (a clash with another is B9, named), and a leftover starts nothing, so
     * neither is held (B6 verify N2, N4). The holder is an installation's claim or a listener outside this installation (a swg
     * node's second server, a foreign process: N5). Ports only: a move never uses the old interface, and ending the stock
     * unit that would delete a foreign csqtt1 (B17) is what the move does (R1). [aside]: servers the start would switch off
     * first ([Contest]), which hold nothing then.
     */
    fun heldBy(install: Installation, classification: Classification, inv: Inventory, aside: List<Installation> = emptyList()): Held? {
        if (install.state == InstallState.RUNNING || (install.units.isEmpty() && install.containers.isEmpty())) return null
        val udp = install.claims.udpPort
        val web = install.claims.webPort
        classification.installations.firstOrNull { other ->
            other !== install && other !in aside && other.state in setOf(InstallState.RUNNING, InstallState.CRASH_LOOPING) &&
                ((udp != null && other.claims.udpPort == udp) || (web != null && other.claims.webPort == web))
        }?.let { other -> return Held(if (udp != null && other.claims.udpPort == udp) "UDP $udp" else "TCP $web", other.name) }
        val its = aside + install
        val own = its.flatMap { it.procs }.map { it.pid }.toSet()
        // this installation's own respawn, bound before the process view saw it (the server binds UDP before its TUN), is
        // no holder: a pid the view does not know, with this installation's binary name (R's hypothetical)
        val known = inv.procs.map { it.pid }.toSet()
        val ownNames = its.flatMap { i -> i.procs.map { it.comm } + i.units.map { it.exec.substringAfterLast('/').take(15) } }
            .filter { it.isNotEmpty() }.toSet()
        inv.listens.firstOrNull { l ->
            l.pid != null && l.pid !in own && !(l.pid !in known && l.comm in ownNames) &&
                ((l.proto == "udp" && udp != null && l.port == udp) || (l.proto == "tcp" && web != null && l.port == web))
        }?.let { return Held("${it.proto.uppercase()} ${it.port}", it.comm.ifEmpty { "pid ${it.pid}" }) }
        return null
    }

    /** A store with clients in it: what a move carries (B8's WAL without its database is none, F6). */
    fun hasDatabase(install: Installation): Boolean =
        install.stores.any { store -> store.files.any { it in setOf("csqtt.db", "passwords.json", "passwords.json.imported") } }

    private fun entry(install: Installation, classification: Classification, carried: Version, inv: Inventory, docker: Boolean): Entry {
        val compatibility = compatibility(install, carried)
        // Docker stopped: what it holds is unseen. A move would race its container back onto the port, a removal would delete
        // the store of an install that only waits for its daemon (B5 review F1)
        if (install.dockerUnseen) return Entry(install, compatibility, emptyList(), "Docker остановлен: запустите Docker и проверьте заново")
        return when (install.owner) {
            Owner.SWG_BARE, Owner.SWG_DOCKER -> Entry(install, compatibility, emptyList(), "Управляется swg-panel")
            Owner.MRTT, Owner.MRTT_BETA -> Entry(install, compatibility, emptyList(), "Другой протокол (MRTT)")
            Owner.HANDMADE, Owner.UNKNOWN -> Entry(install, compatibility, emptyList(), "Чужая установка")
            Owner.OURS -> ours(install, compatibility, classification, carried, inv, docker)
            in STOCK -> stock(install, compatibility, classification, inv)
            else -> Entry(install, compatibility, emptyList(), "Чужая установка")
        }
    }

    /** Another live server has this one's port or interface: nothing that would start this one again; removal, which B11
     *  bounds to this installation's own objects, folded. */
    private fun held(install: Installation, compatibility: Compatibility, held: Held) = Entry(install, compatibility,
        listOf(Offer(Action.REMOVE, folded = true,
            warning = "${held.what} занят ${held.by}: удаление его не тронет")),
        heldNote(held))

    private fun heldNote(held: Held) = "${held.what.replaceFirstChar { it.uppercase() }} занят: ${held.by}"

    private fun ours(install: Installation, compatibility: Compatibility, classification: Classification, carried: Version,
        inv: Inventory, docker: Boolean): Entry {
        // in the app's folders under a name no run takes, with names that disagree, or a container someone ran by hand: said,
        // nothing offered (P3 plan §0 item 26b, D2; the operator, 2026-12-10: «Say why, offer nothing risky»)
        val id = InstanceId.of(install, classification.installations)
            ?: return Entry(install, compatibility, emptyList(), "Сервер в папках приложения, приложение с ним не работает: он сделан не так, как делает приложение, или его папками пользуется другой сервер")
        // held by another of ours or a stock one (Contest): this one can take its place, with the other set aside; by anything
        // else, nothing starts it
        val rivals = Contest.rivals(install, classification)
        heldBy(install, classification, inv, rivals)?.let { return held(install, compatibility, it) }
        val held = heldBy(install, classification, inv)
        // the manifest lost: «Починить» rebuilds it from the live objects by the id, whatever the build; removal is bounded by
        // our names, as always (§1.3). One the app did not make (its id is no 6 hex) is tidied into the app's form by it (D3),
        // and offered nothing else until then: its removal keeps its unit's flags for «Восстановить», which reads them in the
        // form the tidy checks (the fix redesign R2; the operator, 2026-12-10: «Allow only the app's form»)
        if (manifestLost(install)) return if (InstanceId.ownShape(id)) {
            Entry(install, compatibility, listOf(Offer(Action.REBUILD_MANIFEST, recommended = true), Offer(Action.REMOVE)),
                "Манифест экземпляра потерян: «Починить» соберёт его заново")
        } else {
            Entry(install, compatibility, listOf(Offer(Action.REBUILD_MANIFEST, recommended = true)),
                "Сервер создан не этим приложением: «Починить» приведёт его к виду приложения")
        }
        val newer = compatibility == Compatibility.NEWER_THAN_APP
        val installed = Version.parse(install.build?.version.orEmpty())
        val update = !newer && installed != null && carried > installed
        val purge = Offer(Action.REMOVE_WITH_STORE, folded = true, confirm = TYPED)
        // two on one port: which of them works is chosen first (a start, a restart), and only then is one of them rebuilt
        if (rivals.isNotEmpty() && install.state != InstallState.LEFTOVER) return Entry(install, compatibility, listOfNotNull(
            Offer(Action.CONNECT, recommended = true).takeIf { install.state == InstallState.RUNNING },
            Offer(if (install.state == InstallState.RUNNING) Action.RESTART else Action.START),
            Offer(Action.JOURNAL).takeIf { install.state == InstallState.CRASH_LOOPING || install.state == InstallState.FAILED },
            Offer(Action.REMOVE), purge,
        ), held?.let { heldNote(it) })
        // a newer instance (another phone's app) is run, connected to and removed, never rebuilt from our older core (F4).
        // No «Переустановить начисто» (the operator, 2026-12-02): «Удалить» with the base and «Создать новый» do the same
        val offers = when (install.state) {
            InstallState.RUNNING -> listOfNotNull(
                Offer(Action.CONNECT, recommended = !update),
                if (update) Offer(Action.UPDATE, recommended = true) else null,
                Offer(Action.RESTART),
                // on the app's own build alone, whose server reads the files; a panel on 127.0.0.1 needs no certificate
                if (installed == carried && !install.claims.panelLocal) Offer(Action.CERTIFICATE) else null,
                // on the app's own build alone: 2.6.0 has no SOCKS5 in Docker, and an update goes first anyway
                if (installed != carried) null else if (install.runtime == Runtime.DOCKER) Offer(Action.OUT_OF_DOCKER)
                else if (docker) Offer(Action.INTO_DOCKER) else null,
                Offer(Action.REMOVE),
                purge,
            )
            InstallState.CRASH_LOOPING, InstallState.FAILED -> listOfNotNull(
                if (newer) null else Offer(Action.REPAIR, recommended = true),
                Offer(Action.JOURNAL, recommended = newer),
                Offer(Action.REMOVE),
                purge,
            )
            InstallState.STOPPED, InstallState.DORMANT -> listOf(Offer(Action.START, recommended = true), Offer(Action.REMOVE), purge)
            // «Восстановить» needs the flags «Удалить» kept: a create cut off leaves a store without them («Продолжить» is its).
            // A store a newer build ran is another app's to restore: its removal is folded, never recommended (B11a verify N2)
            InstallState.LEFTOVER -> (!newer && install.stores.any { it.keptFlags != null }).let { restorable ->
                listOfNotNull(
                    if (restorable) Offer(Action.RESTORE, recommended = true) else null,
                    Offer(Action.REMOVE_LEFTOVERS, recommended = !restorable && !newer, folded = newer,
                        confirm = typedForLeftovers(install)),
                )
            }
        }.sortedByDescending { it.recommended }
        val note = when {
            newer && install.state == InstallState.LEFTOVER -> "Восстановить можно приложением версии ${install.build?.version} или новее"
            newer -> "Обновить нельзя: установлена более новая версия"
            else -> null
        }
        return Entry(install, compatibility, offers, note)
    }

    private fun stock(install: Installation, compatibility: Compatibility, classification: Classification, inv: Inventory): Entry {
        heldBy(install, classification, inv, Contest.rivals(install, classification))?.let { return held(install, compatibility, it) }
        val held = heldBy(install, classification, inv)
        // the store a move of ours left behind (no unit of its own since): its leftovers are removed, never moved a second time
        // onto that instance's ports (B12 review F5); a stock server installed on it again (an old app run again) is an install
        if (install.units.isEmpty() && install.containers.isEmpty()) {
            install.stores.firstOrNull { it.movedTo.isNotEmpty() }?.let { moved ->
                return Entry(install, compatibility, listOf(Offer(Action.REMOVE_LEFTOVERS, recommended = true, confirm = typedForLeftovers(install))),
                    "Перенесена в ${moved.movedTo}: здесь осталась её прежняя база")
            }
        }
        val database = hasDatabase(install)
        // a leftover with nothing to repair is removed, its every object listed (§1.3); B2's binary with no unit is
        // an install cut off, and gets the move (B6 review F2)
        if (install.state == InstallState.LEFTOVER && install.units.isEmpty() && install.containers.isEmpty() &&
            install.broken.none { it in MOVABLE }) {
            return Entry(install, compatibility, listOf(Offer(Action.REMOVE_LEFTOVERS, recommended = true, confirm = typedForLeftovers(install))), null)
        }
        // no «Подключиться» on a stock install (the operator, 2026-12-02: deferred): nothing here reads its connection back
        // the server goes, the store stays (§6.10)
        val remove = Offer(Action.REMOVE, folded = true)
        // or both in the one run, where the store is its own directory: of a link the run would take the link alone
        val purge = Offer(Action.REMOVE_WITH_STORE, folded = true, confirm = TYPED).takeIf {
            database && ForeignRemoval.listing(install, classification, inv, purge = true)?.let { it.store != null && it.storeLink.isEmpty() } == true
        }
        val blocking = install.broken.filterNot { it in MOVABLE }
        val domain = install.stores.firstOrNull { it.domain.isNotEmpty() }?.domain
        val noMove = when {
            !database -> "База клиентов не найдена: переносить нечего"
            // PR3's domain mode (never released, fixtures only: C5): ours certifies an IP alone (domains are M-136, later), so a
            // move would drop its domain's certificate and renewal: named, never offered (P2 B14)
            domain != null -> "Панель на домене $domain: переезд её сертификат по домену не сохранит, он пока не поддерживается"
            blocking.isNotEmpty() -> "Сначала нужно разобраться: ${blocking.joinToString()}"
            classification.installations.count { it.owner == Owner.OURS } >= MAX_OURS -> "На сервере уже $MAX_OURS наших экземпляров"
            // the instance the move becomes must be possible (no free /24 among the box's own networks…): named, not offered (N3)
            else -> try {
                Proposer.proposeMove(install, classification, inv)
                null
            } catch (refused: ProposalRefused) {
                "Переезд невозможен: ${refused.reason}"
            }
        }
        return when (compatibility) {
            // never downgrade (M-150): a newer build than ours is removed, never «updated»
            Compatibility.NEWER_THAN_APP -> Entry(install, compatibility, listOfNotNull(remove, purge), "Обновить нельзя: установлена более новая версия")
            Compatibility.UNKNOWN -> Entry(install, compatibility, listOfNotNull(remove, purge), "Сборка не определена: обновлять её не будем")
            Compatibility.OUTDATED_21 -> Entry(install, compatibility, listOfNotNull(
                if (noMove == null) Offer(Action.UPDATE_FROM_21, recommended = true, warning = "Клиенты 2.1 перестанут подключаться") else null,
                remove, purge,
            ), noMove)
            else -> {
                val broken = install.state != InstallState.RUNNING || install.broken.isNotEmpty()
                val move = when {
                    noMove != null -> null
                    broken -> Offer(Action.REPAIR, recommended = true)
                    else -> Offer(Action.UPDATE, recommended = true)
                }
                Entry(install, compatibility, listOfNotNull(move, remove, purge), noMove ?: held?.let { heldNote(it) })
            }
        }
    }
}

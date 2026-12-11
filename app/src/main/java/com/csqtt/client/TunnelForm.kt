package com.csqtt.client

import com.csqtt.client.ui.legacy.utils.isValidTunnelPassword

/*
 * What the «Туннель» tab decides, apart from how it draws it (P3 B3): what an empty profile can still become, what a
 * field's text is short of, where the streams slider's mark stands, what a link lacks. Pure, so each has its unit test.
 */

/** The roles batch: the Туннель tab's one way to change an empty profile's mode. */
internal enum class ProfileModeAction { ENTER_SERVER, USE_LINK }

/**
 * Which text action the Туннель tab offers: only while the profile is empty ([emptyProfileLinkMode], the store's
 * emptyProfileMode: its link mode, or null once it holds a link, a server or a subscription) and the field on screen is
 * empty too. A tunnel that runs does not take it away (the operator, 2026-11-27: nothing is held while connected) —
 * also not from the profile it runs on, whose link or address can be emptied under it as any field of the form can:
 * what the form then holds is read by the next connection, as every change on the tab is.
 */
internal fun profileModeAction(emptyProfileLinkMode: Boolean?, field: String): ProfileModeAction? =
    when {
        emptyProfileLinkMode == null || field.isNotBlank() -> null
        emptyProfileLinkMode -> ProfileModeAction.ENTER_SERVER
        else -> ProfileModeAction.USE_LINK
    }

/**
 * An address typed or pasted with its port, «203.0.113.5:46000», as the two it is: the form puts each into its own
 * field instead of asking the user to. Null for anything else, an IPv6 address among it.
 */
internal fun splitHostPort(text: String): Pair<String, Int>? {
    val at = text.lastIndexOf(':')
    if (at <= 0 || text.indexOf(':') != at) return null
    val port = text.substring(at + 1).takeIf { it.isNotEmpty() && it.length <= 5 && it.all(Char::isDigit) }?.toInt()
    return if (port != null && port in 1..65535) text.substring(0, at) to port else null
}

/** An address that is the phone itself: a tunnel to it goes nowhere. */
internal fun peerIsLocal(peer: String): Boolean =
    peer == "0.0.0.0" || peer == "127.0.0.1" || peer.equals("localhost", ignoreCase = true) || peer == "::1"

internal enum class AddressIssue { Missing, HasPort, Local }

internal enum class PasswordIssue { Missing, Rule }

internal enum class LinkIssue { Missing, Invalid }

/** What is wrong with the form, field by field (the canvas, F-TunnelInvalid); nothing set, nothing wrong. */
internal data class TunnelIssues(
    val address: AddressIssue? = null,
    val port: Boolean = false,
    val password: PasswordIssue? = null,
    val link: LinkIssue? = null,
    /** Nothing to connect with: no hash of a call, and no VK account in a mode that makes them. */
    val hashes: Boolean = false,
) {
    val any: Boolean get() = address != null || port || password != null || link != null || hashes
}

/**
 * The form's issues. What a field holds wrongly is always said. What it merely lacks is said only once a start was
 * refused for it ([required]): a form being filled in is not a form full of errors. [password] is what its field
 * holds, the stored one or the one being typed.
 */
internal fun tunnelIssues(
    linkMode: Boolean,
    address: String,
    port: String,
    password: String,
    link: String,
    linkValid: Boolean,
    hashesReady: Boolean,
    required: Boolean,
): TunnelIssues {
    val hashes = required && !hashesReady
    if (linkMode) {
        val linkIssue = when {
            link.isBlank() -> LinkIssue.Missing.takeIf { required }
            !linkValid -> LinkIssue.Invalid
            else -> null
        }
        return TunnelIssues(link = linkIssue, hashes = hashes)
    }
    return TunnelIssues(
        address = when {
            address.isBlank() -> AddressIssue.Missing.takeIf { required }
            address.contains(':') -> AddressIssue.HasPort
            peerIsLocal(address) -> AddressIssue.Local
            else -> null
        },
        port = if (port.isEmpty()) required else port.toIntOrNull()?.let { it !in 1..65535 } ?: true,
        password = when {
            password.isEmpty() -> PasswordIssue.Missing.takeIf { required }
            !isValidTunnelPassword(password) -> PasswordIssue.Rule
            else -> null
        },
        hashes = hashes,
    )
}

/**
 * The «Потоки» slider (the canvas, F-TunnelMore): it stops at every ten, from ten to the profile's maximum (the
 * operator, 2026-12-01), and the server's limit, when the server named one, is marked on its track (S10's hint).
 */
internal object StreamsSlider {
    private const val STEP = WorkerCountPolicy.STEP

    /** «Динамически» (card p3-dynamic-streams): the first stop, held as 0 — a ten's step before the first ten. */
    const val DYNAMIC = CsqttConstants.Tunnel.DYNAMIC_STREAMS

    /** The counts the slider stops at: «Динамически» first, then every ten from ten to [maximum]. */
    fun stops(maximum: Int): List<Int> = listOf(DYNAMIC) + (STEP..maximum.coerceAtLeast(STEP) step STEP)

    /** Where [value] stands on the track, from 0 at its start («Динамически») to 1 at its end: one step a ten. */
    fun fraction(value: Int, maximum: Int): Float = (value.toFloat() / stops(maximum).last()).coerceIn(0f, 1f)

    /** The stop nearest to a touch at [fraction] of the track. */
    fun valueAt(fraction: Float, maximum: Int): Int {
        val stops = stops(maximum)
        val wanted = fraction.coerceIn(0f, 1f) * stops.last()
        return stops.minBy { kotlin.math.abs(it - wanted) }
    }

    /** How far «Динамически» reaches on the track: what it grows to, the way's top when that is less. */
    fun dynamicReach(maximum: Int): Int = minOf(CsqttConstants.Tunnel.DYNAMIC_TOP, stops(maximum).last())

    /**
     * The server's limit as a place on the track; null when the server named none. A limit the track has no place for
     * (fewer than the first stop, more than the profile's maximum) is marked at the end it lies beyond.
     */
    fun mark(serverLimit: Int?, maximum: Int): Float? = serverLimit?.let { fraction(it, maximum) }
}

/**
 * «Потоки на хеш» of «По хешам» (plan VK-ACCOUNT-ENTRY §3.6; the operator's Q3: «A + zones + count badge colour»): the
 * streams the account opens on every hash, 1–10 — VK gives an account 10 relays on one joined call (M3). Green up to 5,
 * orange from 6: after a network switch the dropped allocations hold their share of the 10 for up to 10 minutes (M13),
 * so above 5 some streams come back only then. The total the line under the track says counts the hashes a start uses
 * ([hashesAStartUses]), no more than the core takes.
 */
internal object PerHashStreams {
    const val MIN = 1
    const val MAX = CsqttConstants.Tunnel.STREAMS_PER_HASH_MAX
    const val SAFE = CsqttConstants.Tunnel.STREAMS_PER_HASH_SAFE

    /** «Динамически» (card p3-dynamic-streams): 0 in the key, the track's first stop, before 1. */
    const val DYNAMIC = CsqttConstants.Tunnel.DYNAMIC_STREAMS

    /** What a profile may hold: «Динамически», kept as it is, or a count of 1–10. */
    fun held(streams: Int): Int = if (streams == DYNAMIC) DYNAMIC else streams.coerceIn(MIN, MAX)

    /** The count on each link the core is started with: «Динамически» grows to [CsqttConstants.Tunnel.STREAMS_PER_HASH_DYNAMIC_TOP]. */
    fun perLink(streams: Int): Int = if (streams == DYNAMIC) CsqttConstants.Tunnel.STREAMS_PER_HASH_DYNAMIC_TOP else held(streams)

    /** Above [SAFE]: the orange part of the line, and its warning. */
    fun orange(streams: Int): Boolean = streams > SAFE

    /** Where [streams] stands on the track, from 0 at «Динамически» to 1 at 10: one step a stream. */
    fun fraction(streams: Int): Float = held(streams).toFloat() / MAX

    /**
     * Where the green part of the line ends and the orange begins, with its notch: at the [SAFE] stop itself, under the
     * scale's «5» — no green past it (the operator, 2026-12-03, on the built screen: «the green bar colour does not end
     * where it has to - it goes over 5»; it ended at the notch between 5 and 6).
     */
    fun edge(): Float = fraction(SAFE)

    /** The stop nearest to a touch at [fraction] of the track: «Динамически» (0) or 1–10. */
    fun valueAt(fraction: Float): Int = Math.round(fraction.coerceIn(0f, 1f) * MAX)

    /** The hashes the total counts: those a start uses, no more than the core takes (CORE_VK_HASHES). */
    fun hashes(startHashes: Int): Int = startHashes.coerceIn(0, CsqttConstants.Tunnel.CORE_VK_HASHES)

    fun total(streams: Int, startHashes: Int): Int = perLink(streams) * hashes(startHashes)
}

/** Where a count of streams on one hash stands (the operator, 2026-11-27): the slider's four colours. */
internal enum class StreamZone { Green, Blue, Orange, Red }

/**
 * How a profile's streams land on its calls, and what that load is called (the operator, 2026-11-27: the count is
 * said per hash, and the zones are counts per hash — a hash is a call, and two calls with twenty streams each are no
 * worse off than one call with twenty). The core deals the streams out in tens — each ten on one VK credential, which
 * is one more guest in the call — a ten to a hash in turn (`group_hash_index`). A count a profile holds is whole tens
 * (WorkerCountPolicy); for any other total the last ten is a part of one.
 */
internal object StreamsPlan {
    private const val GROUP = CsqttConstants.Tunnel.WORKERS_PER_GROUP

    /** The most streams on a hash that is still green, blue (what is recommended), orange; above the last, red. */
    const val GREEN_PER_HASH = 20
    const val RECOMMENDED_PER_HASH = 50
    const val ORANGE_PER_HASH = 70

    /** The most streams any one hash carries when [total] streams go over [hashes] calls. */
    fun perHash(total: Int, hashes: Int): Int {
        val calls = hashes.coerceAtLeast(1)
        val groups = (total + GROUP - 1) / GROUP
        var most = 0
        for (call in 0 until minOf(calls, groups)) {
            var carried = 0
            for (group in call until groups step calls) {
                carried += if (group == groups - 1) total - GROUP * (groups - 1) else GROUP
            }
            most = maxOf(most, carried)
        }
        return most
    }

    fun zone(perHash: Int): StreamZone = when {
        perHash <= GREEN_PER_HASH -> StreamZone.Green
        perHash <= RECOMMENDED_PER_HASH -> StreamZone.Blue
        perHash <= ORANGE_PER_HASH -> StreamZone.Orange
        else -> StreamZone.Red
    }

    /**
     * D13 (card p3-teams-guests; the operator, 2026-12-08): the own call's line has no warning zones where no account
     * can be used — «Без входа» — and keeps today's under «Авто» and «Аккаунт VK» (the run may move to the account, D7).
     */
    fun plain(access: VkAccess, identity: VkIdentity, held: Held): Boolean =
        (access == VkAccess.Around && access.accountNeed(identity, held) == AccountNeed.None) ||
            // card p3-teams-links (D23): a «По ссылкам» run that starts as a guest — no account at risk (card p3-dion:
            // Dion's guest as the main path too)
            access.teamsRun(identity, held)

    /** [plain] of a run that holds no Dion room. */
    fun plain(access: VkAccess, identity: VkIdentity, teamsHeld: Boolean = false): Boolean = plain(access, identity, Held(teams = teamsHeld))

    /** The zone of [total] streams over [hashes] calls. */
    fun zone(total: Int, hashes: Int): StreamZone = zone(perHash(total, hashes))

    /**
     * The largest total that keeps every one of [hashes] calls within [perHashLimit] (one of the three limits above,
     * whole tens); never above [maximum]. Where a zone ends on the slider's line.
     */
    fun totalWithin(perHashLimit: Int, hashes: Int, maximum: Int): Int = (hashes.coerceAtLeast(1) * perHashLimit).coerceAtMost(maximum)
}

/**
 * How many of a participant's own hash fields the sheet shows: every one that is filled, and room up to the count the
 * tunnel takes with the owner's hashes that are in use; one at least, so that there is always somewhere to paste.
 */
internal fun ownHashRows(ownerInUse: Int, own: List<String>): Int {
    val filled = own.indexOfLast { it.isNotBlank() } + 1
    return maxOf(filled, CsqttConstants.Tunnel.CORE_VK_HASHES - ownerInUse, 1).coerceAtMost(own.size)
}

/**
 * The hashes a start connects with, of the owner's in use and the profile's own: the ones no check found dead — and
 * every one of them when a check found them all dead, as a start then tries them all. What the «Потоки» zones count
 * and what [resolveConnectionSource] hands the core are this one list.
 */
internal fun hashesAStartUses(hashes: List<String>, results: Map<String, VkHashValidationStatus>): List<String> {
    val all = hashes.map(String::trim).filter { it.length >= 16 }.distinct()
    return VkHashValidationCodec.active(all, results).ifEmpty { all }
}

/**
 * Whether a field's draft still stands: it was typed over the value the store held then ([base]), and the store still
 * holds that value. Once the store holds anything else the draft is gone — what the draft says (it was written when
 * the field was left), or what another screen put there since (a deploy's end, a link taken by QR): a draft kept
 * through that would be shown over the new value and written back over it when the field is next left.
 */
internal fun <T> draftStands(draft: T?, base: T?, stored: T): Boolean =
    draft != null && draft != stored && (base == null || base == stored)

/**
 * A draft is written once. [left] is the draft a field's screen last left with — the tab changed, the app sent to the
 * background, the screen destroyed — its write issued then; null once the field is edited again. A draft equal to it
 * has had its write: it does not come back with the screen, where the field follows the store again, and a second
 * leave writes nothing for it. The base cannot say this ([draftStands]): it cannot tell «the store never changed» from
 * «the store took the draft and was put back since» — what the end of a deploy does to a port changed on «Туннель»,
 * writing the server's own again — and such a draft, standing, was shown over the newer value and written over it.
 */
internal fun draftLeft(draft: String?, left: String?): Boolean = draft != null && draft == left

/**
 * The profile the marks of a refused start were made for, as its slot read then: when the profile was [added] (0 for
 * one from before that was kept, or one typed into an empty slot), whether the slot held anything ([inUse]), and the
 * store's [epoch].
 */
internal data class RefusedProfile(val added: Long, val inUse: Boolean, val epoch: Int) {
    /**
     * What the marks are kept with once the slot reads as [added], [inUse] under [epoch], or null when they go.
     * A slot that reads as it did holds the same profile, whatever was added or deleted beside it: the marks stay. The
     * empty form a start was refused for, holding something now with no profile added, deleted or restored since (the
     * epoch changes at each of those, and at nothing a form writes), was filled by its own fields — an address typed,
     * a link pasted, which dates it: the marks follow it. Anything else is another profile in the slot, or none — the
     * refused one deleted, a profile made in its slot by «+» or an import, a backup restored over the empty form — and
     * the marks go: what takes the slot next does not open full of errors for it.
     */
    fun seenAs(added: Long, inUse: Boolean, epoch: Int): RefusedProfile? = when {
        added == this.added && inUse == this.inUse -> copy(epoch = epoch)
        !this.inUse && inUse && epoch == this.epoch -> RefusedProfile(added, inUse = true, epoch)
        else -> null
    }
}

/** What was refused for what the form holds, as the line over the form says it. */
internal enum class RefusalLine { Reconnect, Pick, Start }

/** A refusal over «Туннель»'s form: when a pick's is over, and which line says it (card p3-list-pick). */
internal object FormRefusal {
    /**
     * A pick's refusal ([pick]) for the profile [refused] is over once that profile is the connection — picked on
     * «Туннель», or in a list with no tunnel to end: nothing that was refused still stands, and the start that
     * follows says what the profile lacks. The shell asks this, under every tab, so the refusal goes whichever screen
     * the pick is made on and does not come back with the form (the review's F2).
     */
    fun pickIsOver(pick: Boolean, refused: Int, connection: Int?): Boolean = pick && refused >= 0 && connection == refused

    /**
     * The one line over the form: a reconnect's under a running tunnel on this profile ([runsHere]); a pick's while
     * one is kept for the profile and it is still not the connection ([pickHeld]); else a start's.
     */
    fun line(runsHere: Boolean, pickHeld: Boolean): RefusalLine = when {
        runsHere -> RefusalLine.Reconnect
        pickHeld -> RefusalLine.Pick
        else -> RefusalLine.Start
    }
}

/** What a participant's link is short of, said on a card of its own (the canvas, F-TunnelLinkStates). */
internal enum class LinkNote { NeedsHashes, AllRemoved, Outdated }

/**
 * The note for a link that parses. [ownerHashes] is the owner's set the profile connects with (what the server last
 * sent, else the link's own), [removed] the ones the participant took out, [results] the last check's. [access]: the
 * profile's way to VK — only «По хешам» uses hashes: «Свой звонок» and «С сервера» (card p3-vk-server-calls) use none, so
 * nothing is said of them (a missing account is said at the field, with its «Войти в VK»). [ownHashes]: the participant
 * has hashes of their own.
 */
internal fun linkNote(
    ownerHashes: List<String>,
    removed: Set<String>,
    results: Map<String, VkHashValidationStatus>,
    access: VkAccess,
    ownHashes: Boolean,
    /** card p3-teams-guests: «По ссылкам» as a guest says its own T6 line instead — links of its own would not help. */
    identity: VkIdentity = VkIdentity.Account,
    /** card p3-teams-links, p3-dion: what the profile holds ([Held]). */
    held: Held = Held(),
): LinkNote? {
    val inUse = ownerHashes.filterNot { it in removed }
    return when {
        access != VkAccess.Hashes || ownHashes || access.guestCannotJoin(identity, held) -> null
        ownerHashes.isEmpty() -> LinkNote.NeedsHashes
        // the owner gave hashes and the participant took every one out: they come back where they went
        inUse.isEmpty() -> LinkNote.AllRemoved
        // every hash the owner gave was checked and none answers: only a new link brings working ones
        inUse.all { results[it] == VkHashValidationStatus.Invalid } -> LinkNote.Outdated
        else -> null
    }
}

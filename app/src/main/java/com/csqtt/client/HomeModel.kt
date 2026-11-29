package com.csqtt.client

import java.text.Collator
import java.util.Locale
import kotlin.math.abs

/**
 * Home's two layouts (P3-PLAN §1.3a; the operator, 2026-11-26): the one connection, which is the default, or the list of
 * profiles. The header's switch on «Главная» goes from one to the other, and the choice is kept.
 */
internal enum class HomeLayout(val stored: String) {
    One("one"),
    List("list");

    val other: HomeLayout get() = if (this == One) List else One

    companion object {
        /** Nothing stored, or a value this build does not know, is the default. */
        fun fromStored(value: String?): HomeLayout = entries.firstOrNull { it.stored == value } ?: One
    }
}

/**
 * The corner control of «Одно подключение» (the operator, 2026-11-27): that layout has no list, so its card is the way
 * to another connection. [Switch] opens «Профили»; with a single connection there is nothing to switch to and the
 * control is [Add], which opens «Добавить профиль».
 */
internal enum class HomePick { Switch, Add }

/** Which of the two the control is. A profile that is off the main screen counts: «Профили» lists it. */
internal fun homePick(entries: List<ProfileEntry>): HomePick = if (entries.size >= 2) HomePick.Switch else HomePick.Add

/**
 * Where «Главная» as a list stands in the screen's height (the operator, 2026-11-29: «make the content centered
 * vertically … If the list grows past the screen bottom - it's going to be displayed as it is now»; and, asked what the
 * C does while a connect's lines come and go: «C stays put»). In pixels.
 */
internal object HomeRooms {
    /**
     * The room to leave above the content. [rest] is the height of what is there at rest — the C, the status, the
     * time, the line under it, the profiles' card — with the least rooms the layout keeps above the first of them and
     * under the card. While [rest] is shorter than the [screen], what is left over is split so that the rest stands as
     * far from the screen's top as the card's end from its bottom: [lead] is half of what the least room above has
     * over the least one under the card. Nothing that comes changes it — not a line, not a card (asked once more, with
     * what a card that does not fit would do, the operator chose «C never moves»): what does not fit under the card
     * goes past the screen's end and is scrolled to, as before the list stood in the middle. Content longer than the
     * screen starts at the top, as it always did.
     */
    fun above(screen: Int, rest: Int, lead: Int): Int = ((screen - rest) / 2 - lead).coerceAtLeast(0)
}

/** How the lists of profiles are ordered (the canvas, F-HomeSort): the user's own order unless they pick another. */
internal enum class ProfileSort(val stored: String) {
    Custom("custom"),
    Ping("ping"),
    Name("name"),
    Recent("recent"),
    Added("added");

    companion object {
        fun fromStored(value: String?): ProfileSort = entries.firstOrNull { it.stored == value } ?: Custom
    }
}

internal enum class ProfileKind { OwnServer, Link, Subscription }

/**
 * One profile as a list shows it. [peer] with [port], [link] and [subscriptionTitle] are what its second line is made
 * of, by [kind]; [workers] is the streams it is set to. [subscriptionUrl] tells one subscription's nodes from another's.
 * [originalName] is the name it came with, which a rename can be taken back to. [hidden]: it is NOT on the main screen
 * (the operator, 2026-11-29: a profile is on the main screen or off it; there is no «скрытый» any more) — «Главная»
 * leaves it out, «Профили» lists it after those that are on it. [pingMs] is its last on-demand ping, which nothing
 * stores. [lastConnectedAt] and [addedAt] are wall-clock milliseconds, 0 when not known: a profile from before these
 * were kept.
 */
internal data class ProfileEntry(
    val index: Int,
    val name: String,
    val kind: ProfileKind = ProfileKind.OwnServer,
    val peer: String = "",
    val link: String = "",
    val subscriptionTitle: String = "",
    val subscriptionUrl: String = "",
    val originalName: String = name,
    val port: Int = 0,
    val workers: Int = 0,
    val pinned: Boolean = false,
    val hidden: Boolean = false,
    val pingMs: Int? = null,
    val lastConnectedAt: Long = 0L,
    val addedAt: Long = 0L,
)

/** What a profile's row can do, as its swipe and its ⋮ menu offer it (the canvas, F-ProfileActions, F-NodeActions, F-HomeRowMenu). */
internal enum class ProfileAction { Rename, Pin, Unpin, OffMain, OpenTunnel, Delete }

internal object ProfileMenu {
    /**
     * A row's actions, in the order they are drawn. [eye]: the row has the eye at its left («Профили»), which takes it
     * off the main screen and puts it back, so nothing here does; on «Главная», whose rows have no eye, «Убрать с
     * главной» does — never for the [selected] row, the connection, which is always on it. [look]: the list opened from
     * «Туннель», where a tap on the row is «Открыть в «Туннеле»» itself. A subscription's node has no delete: its
     * subscription is deleted whole (the operator, 2026-11-26).
     */
    fun items(entry: ProfileEntry, selected: Boolean = false, look: Boolean = false, eye: Boolean = false): List<ProfileAction> = buildList {
        add(ProfileAction.Rename)
        add(if (entry.pinned) ProfileAction.Unpin else ProfileAction.Pin)
        if (!eye && !selected) add(ProfileAction.OffMain)
        if (!look) add(ProfileAction.OpenTunnel)
        if (entry.kind != ProfileKind.Subscription) add(ProfileAction.Delete)
    }
}

/** Why «Удалить» is refused for a profile; the row's swiped strip then stays open (the operator, 2026-11-28). */
internal enum class DeleteRefusal { Running, Deploying }

/** A profile the tunnel is on is not deleted from under it ([runsOnIt]); nor is any while a server is being installed. */
internal fun deleteRefusal(runsOnIt: Boolean, deploying: Boolean): DeleteRefusal? = when {
    runsOnIt -> DeleteRefusal.Running
    deploying -> DeleteRefusal.Deploying
    else -> null
}

/** The rows a list marks as just added: those it did not have at its last look. Nothing before its first look ([before] null). */
internal object FreshRows {
    /** How long a new row keeps its mark. */
    const val MARK_MS = 2_000L

    fun added(before: Set<Int>?, now: Set<Int>): Set<Int> = if (before == null) emptySet() else now - before
}

/**
 * Where a swiped row's strip of actions comes to rest when the finger lifts (the operator, 2026-11-28: «it needs to
 * slide easier»). A place runs from 0, shut, down to `open` — negative, the whole strip shown.
 */
internal object RowSwipe {
    /** The part of the strip's way a slow drag covers before the strip goes on to the other end by itself. */
    const val GO_ON = 1f / 3

    /**
     * A flick — a lift at [flick] px a second or faster, [velocity] negative to the left — decides by its direction
     * alone, however short it was. A slow lift goes by how far the strip was moved from the end the drag found it
     * nearer to ([start]): [GO_ON] of the way or more and it goes on to the other end, less and it returns.
     */
    fun rest(start: Float, value: Float, open: Float, velocity: Float, flick: Float): Float {
        if (velocity <= -flick) return open
        if (velocity >= flick) return 0f
        val from = if (start < open / 2) open else 0f
        val other = if (from == 0f) open else 0f
        return if (abs(value - from) >= abs(open) * GO_ON) other else from
    }
}

internal object ProfileOrder {
    /**
     * Every profile, as «Профили» lists them, in [sort]'s order: those on the main screen first, the others after them
     * (the operator, 2026-11-29: «Shown ones are displayed on top … same as we have sorting for pinned»); inside each
     * of the two, pinned ones first. [custom] is the user's own order, by profile index: a profile it does not name yet
     * (a new one) comes after those it names. What an order cannot tell apart keeps the user's own order.
     */
    fun listed(entries: List<ProfileEntry>, sort: ProfileSort, custom: List<Int>): List<ProfileEntry> {
        val place = custom.withIndex().associate { (position, index) -> index to position }
        val own = compareBy<ProfileEntry>({ place[it.index] ?: Int.MAX_VALUE }, { it.index })
        val order = when (sort) {
            ProfileSort.Custom -> own
            // no answer and never pinged come last
            ProfileSort.Ping -> compareBy<ProfileEntry> { it.pingMs ?: Int.MAX_VALUE }.then(own)
            ProfileSort.Name -> {
                // as Russian orders names, capitals and small letters together; its own instance, which no other thread has
                val names = Collator.getInstance(Locale.forLanguageTag("ru")).apply { strength = Collator.SECONDARY }
                Comparator<ProfileEntry> { a, b -> names.compare(a.name, b.name) }.then(own)
            }
            // the latest first; one never connected, or added before the date was kept, after those that have it
            ProfileSort.Recent -> compareByDescending<ProfileEntry> { it.lastConnectedAt }.then(own)
            ProfileSort.Added -> compareByDescending<ProfileEntry> { it.addedAt }.then(own)
        }
        return entries.sortedWith(compareBy<ProfileEntry> { part(it) }.then(order))
    }

    /** The main screen's rows: every profile that is on it — no limit (the operator, 2026-11-29) — in the lists' order. */
    fun shown(entries: List<ProfileEntry>, sort: ProfileSort, custom: List<Int>): List<ProfileEntry> =
        listed(entries, sort, custom).filterNot { it.hidden }

    /**
     * The part of a list a row stands in, in the order the parts come: on the main screen and pinned, on it, off it and
     * pinned, off it. A drag moves a row among the rows of its own part: across the border it would have to change the
     * row's pin or its eye.
     */
    fun part(entry: ProfileEntry): Int = (if (entry.hidden) 2 else 0) + (if (entry.pinned) 0 else 1)

    /**
     * The connection's heir when it is deleted (the operator, 2026-11-29: «switch to the previous in the list»): of the
     * [main] screen's rows, the one that stood before the [connection] and is not [gone], else the first after it; with
     * no such row, the first of all the profiles that stay — [main], then the [rest]; null when none stays.
     */
    fun heir(main: List<Int>, rest: List<Int>, connection: Int, gone: Set<Int>): Int? {
        val at = main.indexOf(connection)
        val before = if (at > 0) main.take(at).lastOrNull { it !in gone } else null
        val after = main.drop(at + 1).firstOrNull { it !in gone }
        return before ?: after ?: (main + rest).firstOrNull { it !in gone }
    }

    /**
     * The user's own order after the profile [moved] is put at [position] among the [shown] ones (a drag): the rows as
     * they stand with that one moved, then the profiles the list does not show, in the order they had in [custom].
     */
    fun moved(shown: List<ProfileEntry>, custom: List<Int>, moved: Int, position: Int): List<Int> {
        val rows = shown.map { it.index }.filter { it != moved }.toMutableList()
        rows.add(position.coerceIn(0, rows.size), moved)
        return rows + custom.filter { it !in rows }
    }

    /**
     * The user's own order after [moved] is put at [position] among its [group] — the rows of its own part of its card
     * ([part]), in the order shown. It goes before the row that follows it there, or after the group's last one; every
     * other row keeps its place around it. Null when the group holds nothing else: nothing moves.
     */
    fun movedInGroup(shown: List<ProfileEntry>, custom: List<Int>, group: List<Int>, moved: Int, position: Int): List<Int>? {
        val others = group.filter { it != moved }
        if (others.isEmpty()) return null
        val flat = shown.map { it.index }.filter { it != moved }
        val at = others.getOrNull(position.coerceAtLeast(0))?.let(flat::indexOf) ?: (flat.indexOf(others.last()) + 1)
        return moved(shown, custom, moved, at)
    }

    /**
     * The user's own order after the row [moved] of a card is dropped at [to] among the card's rows as they are drawn
     * ([card]): among the rows of its own [part] — a drop past a row whose pin or eye differs is none. [flat] is every
     * row of the lists in their order now, so a move made while they were in another order than the user's own keeps
     * every other row where it was shown, on the main screen or off it (the review's F5). Null when nothing moves.
     */
    fun dropped(flat: List<ProfileEntry>, custom: List<Int>, card: List<ProfileEntry>, moved: Int, to: Int): List<Int>? {
        val rows = card.map { it.index }
        val parts = card.associate { it.index to part(it) }
        val at = rows.indexOf(moved)
        if (at < 0 || to == at || to !in rows.indices || parts[rows[to]] != parts[moved]) return null
        // the row that follows it among those of its part is the one it is put before. The card's next row of another
        // part stands elsewhere in the lists' order — put before that, the row would leave its place on «Главная» too
        val mine = rows.filter { parts[it] == parts[moved] }
        return movedInGroup(flat, custom, mine, moved, to - rows.indexOf(mine.first()))
    }

    /**
     * Whether a subscription's own eye is open: a node of it other than the [connection] is on the main screen. The
     * connection is always on it and no eye takes it off, so it does not count: counted, the eye would stay open after
     * its tap took every other node off, and no second tap would ever put them back (the review's F1).
     */
    fun subscriptionOnMain(nodes: List<ProfileEntry>, connection: Int): Boolean = nodes.any { !it.hidden && it.index != connection }

    /**
     * Whether that eye has anything to move: a node other than the [connection]. A subscription whose one node is the
     * connection has none — its eye reads what is so, the node on the main screen, and a tap says why nothing changes
     * (the verify's N5).
     */
    fun subscriptionEyeMoves(nodes: List<ProfileEntry>, connection: Int): Boolean = nodes.any { it.index != connection }

    fun encode(order: List<Int>): String = order.joinToString(",")

    /** A stored order: what is not a profile index, or comes twice, is dropped. */
    fun decode(stored: String?): List<Int> = stored.orEmpty().split(',')
        .mapNotNull { it.trim().toIntOrNull() }
        .filter { it in CsqttConstants.Profiles.MIN_INDEX..CsqttConstants.Profiles.MAX_INDEX }
        .distinct()
}

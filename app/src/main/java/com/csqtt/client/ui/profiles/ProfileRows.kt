package com.csqtt.client.ui.profiles

import com.csqtt.client.ui.settings.modeText
import android.view.HapticFeedbackConstants
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animateIntAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalMinimumInteractiveComponentSize
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.csqtt.client.DeleteRefusal
import com.csqtt.client.PingOwner
import com.csqtt.client.PingStart
import com.csqtt.client.PingState
import com.csqtt.client.ProfileAction
import com.csqtt.client.ProfileEntry
import com.csqtt.client.ProfileKind
import com.csqtt.client.ProfileMenu
import com.csqtt.client.ProfileOrder
import com.csqtt.client.ProfileSort
import com.csqtt.client.R
import com.csqtt.client.WorkerCountPolicy
import com.csqtt.client.RowSwipe
import com.csqtt.client.TunnelManager
import com.csqtt.client.deleteRefusal
import com.csqtt.client.ui.components.Btn
import com.csqtt.client.ui.components.BtnKind
import com.csqtt.client.ui.components.Card
import com.csqtt.client.ui.components.Loader
import com.csqtt.client.ui.components.MsPill
import com.csqtt.client.ui.components.IconBtn
import com.csqtt.client.ui.components.MENU_CHECK_TAG
import com.csqtt.client.ui.components.Menu
import com.csqtt.client.ui.design.Csq
import com.csqtt.client.ui.design.Icons
import com.csqtt.client.ui.design.Type
import com.csqtt.client.ui.design.pluralText
import com.csqtt.client.ui.legacy.utils.parseCsqttLink
import com.csqtt.client.ui.shell.LocalNav
import com.csqtt.client.ui.shell.LocalOwners
import com.csqtt.client.ui.shell.LocalStore
import com.csqtt.client.ui.shell.Routes
import com.csqtt.client.ui.shell.Tab
import com.csqtt.client.ui.shell.pickOrSay
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/*
 * A profile's row, as «Главная» and the profiles sheet both draw it (the canvas, F-Home, F-Profiles and their states): a
 * tap picks it, a swipe left shows its actions in its place, the same actions are a menu under ⋮, a long press lifts it
 * to be put elsewhere, and TalkBack has all of it as the row's own actions. In «Профили» an eye at the row's left says,
 * and changes, whether the profile is on the main screen (the operator, 2026-11-29).
 */

/**
 * What a list's rows do: [pick] on a tap; [run] for an action of the swipe, the menu or TalkBack — true when it was
 * taken, false when it was refused and said why: the row's swiped strip then stays open (the operator, 2026-11-28: «I
 * want it to stay after refusal»); [eye], the eye of a row of «Профили». [look]: the list was opened from «Туннель»,
 * where a tap shows the profile and chooses nothing.
 */
internal class ProfileActs(
    val pick: (ProfileEntry) -> Unit,
    val run: (ProfileAction, ProfileEntry) -> Boolean,
    val eye: (ProfileEntry) -> Unit = {},
    val look: Boolean = false,
)

/**
 * The rows' actions for a list. [look]: the sheet opened from «Туннель» — a tap on a row shows that profile there and
 * leaves the connection (the operator, 2026-11-29: «when changing connection in tunnel - don't reconnect me»);
 * everywhere else a tap is a pick — unless it would move the tunnel onto a profile a start would refuse: then nothing
 * is picked, the list stays as it is and a message says so, with the way to what the profile lacks (pickOrSay). [afterPick] runs once the tap is stored: the
 * sheet closes itself there, in the same coroutine, so it is never cut short by its own sheet going (M-97).
 */
@Composable
internal fun profileActs(look: Boolean = false, afterPick: (ProfileEntry) -> Unit = {}): ProfileActs {
    val store = LocalStore.current
    val nav = LocalNav.current
    val context = LocalContext.current.applicationContext
    val owners = LocalOwners.current
    val messages = owners.messages
    // on the app's scope, whatever becomes of the screen: a reconnect asked for by a pick goes out, an eye is stored
    val scope = TunnelManager.scope
    return ProfileActs(
        look = look,
        pick = { entry ->
            scope.launch(Dispatchers.Main) {
                val taken = if (look) {
                    store.saveActiveProfile(entry.index)
                    true
                } else {
                    pickOrSay(context, nav, owners, store, entry.index)
                }
                // a pick that was not made leaves its sheet open: nothing was chosen, and the message stands in it
                if (taken) afterPick(entry)
            }
        },
        // one tap, and nothing said: the eye itself says it, and the row moves to its part of the list. The connection
        // is always on the main screen, and a tap on its eye says so
        eye = { entry ->
            scope.launch(Dispatchers.Main) {
                if (!store.setProfileHidden(entry.index, hidden = !entry.hidden)) messages.show(context.getString(R.string.profile_connection_on_main))
            }
        },
        run = { action, entry ->
            when (action) {
                ProfileAction.Rename -> true.also { nav.open(Routes.profileRename(entry.index)) }
                ProfileAction.Pin, ProfileAction.Unpin ->
                    true.also { scope.launch { store.setProfilePinned(entry.index, action == ProfileAction.Pin) } }
                // «Главная» alone has it: the row leaves the screen under the finger, so the way back is offered
                ProfileAction.OffMain -> true.also {
                    scope.launch(Dispatchers.Main) {
                        if (store.setProfileHidden(entry.index, hidden = true)) {
                            messages.show(context.getString(R.string.profile_off_main_done), context.getString(R.string.action_restore)) {
                                scope.launch { store.setProfileHidden(entry.index, hidden = false) }
                            }
                        }
                    }
                }
                // a look: «Туннель» shows the profile, and its top row says which one the connection is
                ProfileAction.OpenTunnel -> true.also {
                    scope.launch(Dispatchers.Main) {
                        store.saveActiveProfile(entry.index)
                        nav.closeRoutes(Routes.PROFILES)
                        nav.select(Tab.Tunnel)
                    }
                }
                ProfileAction.Delete -> {
                    val refused = deleteRefusal(
                        runsOnIt = TunnelManager.connectionState.value.powerIsOn && TunnelManager.runTargetProfile() == entry.index,
                        deploying = owners.deploy.busy.value,
                    )
                    when (refused) {
                        DeleteRefusal.Running -> messages.show(context.modeText(R.string.profile_delete_running, R.string.proxy_profile_delete_running))
                        DeleteRefusal.Deploying -> messages.show(context.getString(R.string.profile_delete_deploying))
                        null -> nav.open(Routes.profileDelete(entry.index))
                    }
                    refused == null
                }
            }
        },
    )
}

/** [on]: the action takes back what is on now — a pinned profile's pin — and the swiped row's icon says so by its colour. */
private class ActionLook(val icon: ImageVector, val label: Int, val sub: Int?, val danger: Boolean = false, val on: Boolean = false)

/**
 * How each action is drawn. The line under a menu item is one short line (26 characters at most: whole at a 1.3× font on
 * a 360 dp screen) and never wraps; «Удалить» has none (the operator, 2026-11-26).
 */
private fun look(action: ProfileAction): ActionLook = when (action) {
    ProfileAction.Rename -> ActionLook(Icons.pencil, R.string.profile_rename, R.string.profile_rename_sub)
    ProfileAction.Pin -> ActionLook(Icons.pin, R.string.profile_pin, R.string.profile_pin_sub)
    ProfileAction.Unpin -> ActionLook(Icons.pin, R.string.profile_unpin, R.string.profile_unpin_sub, on = true)
    ProfileAction.OffMain -> ActionLook(Icons.eyeOff, R.string.profile_off_main, R.string.profile_off_main_sub)
    ProfileAction.OpenTunnel -> ActionLook(Icons.key, R.string.profile_open_tunnel, R.string.profile_open_tunnel_sub)
    ProfileAction.Delete -> ActionLook(Icons.trash, R.string.action_delete, null, danger = true)
}

/**
 * One action's place in a swiped row's strip (the canvas, F-HomeSwipe). The row slides by exactly this for each action
 * and each is laid out exactly this wide: laid out wider (they were 48 dp, Material's least size for a button), the
 * strip was wider than its own way, and on the way back it stood with that much of itself still shown until it was
 * taken away (the operator, 2026-11-28: «it stops not at the end at the right border as it should»). 40 dp since
 * 2026-11-29 («the space between the icons needs to be a bit smaller»; it was 44).
 */
private val ActionWidth = 40.dp

/**
 * A swiped row's strip (the operator, 2026-11-29, on sketches: «i like B», «Rounded on the left»): it stands on the
 * row's own ground, its actions on a tray as high as the row — square at the row's end, rounded this much on the left.
 */
private val TrayShape = RoundedCornerShape(topStart = 12.dp, bottomStart = 12.dp)

/**
 * Left of the strip the row's ground comes in over this much, so the name goes under the strip instead of being cut by
 * it. Beside the strip, not of it: the strip's way is its actions' width alone.
 */
private val StripFade = 32.dp

/** A lift faster than this is a flick, and its direction alone says where the strip goes. */
private val Flick = 125.dp

/** The strip's way to rest: over half a pixel from its end, with no tail of frames that move nothing one can see. */
private val Settle = spring<Float>(visibilityThreshold = 0.5f)

/**
 * The size of a row's own mark (the pin) and of the action icons that cover it when the row is swiped (the operator,
 * 2026-11-28: «slider icons are too big. Make them same size as the pin icon when not slided»).
 */
private val MarkSize = 16.dp

/** What is touched — the eye, the ⋮ — is this wide and high, whatever is drawn in it. */
private val TouchBox = 48.dp

/**
 * The ⋮ (the operator, 2026-11-29: «I want the three dots to be in the center between the ping and the end of the
 * line», «20 dp looks good»): its dots stand this far from the row's end, and what stands before it — the ping, the
 * pin, the row's text — ends this far before the dots. The box that is touched is wider than that room and reaches over
 * the end of what stands before it, which is not tappable.
 */
internal val DotsFromEnd = 20.dp

private val DotsGlyph = 18.dp

/**
 * A row's second line: the profile's type as an [icon], what TalkBack hears for it ([kind]), and where it connects — or
 * why its last ping could not be made. [ping]: the row's ping (card p3-b9-ping), before the ⋮.
 */
internal class ProfileLine(val icon: ImageVector?, val kind: String?, val text: String, val ping: PingCell? = null)

/**
 * A row's ping (card p3-b9-ping): the loader while its check runs, else its last figure — [Figure.ms] null reads «нет
 * ответа», or «ошибка» where the check could not be made ([Figure.failed]: its cause is the row's second line; F-HomePing).
 */
internal sealed interface PingCell {
    data object Checking : PingCell

    data class Figure(val ms: Int?, val failed: Boolean = false) : PingCell
}

/** This line with [entry]'s ping from [pings]: the loader or its figure, and a check's cause in the place of the text. */
internal fun ProfileLine.withPing(entry: ProfileEntry, pings: PingState): ProfileLine {
    val figure = pings.figure(entry)
    val cell = when {
        entry.index in pings.checking -> PingCell.Checking
        figure != null -> PingCell.Figure(figure.ms, failed = figure.cause != null)
        else -> null
    }
    return ProfileLine(icon, kind, figure?.cause ?: text, cell)
}

/** The profiles with their last figures, for the lists' order («По пингу»): no answer and none taken sort last. */
internal fun List<ProfileEntry>.withPings(pings: PingState): List<ProfileEntry> =
    map { entry -> pings.figure(entry)?.ms?.let { entry.copy(pingMs = it) } ?: entry }

/** The tag of a row's eye and of its ⋮'s dots, by the profile's index: a device test finds them where they are drawn. */
internal fun eyeTag(profile: Int) = "profile-eye-$profile"

internal fun dotsTag(profile: Int) = "profile-dots-$profile"

/** The tag a row carries while it is marked as just added. */
internal fun freshTag(profile: Int) = "profile-fresh-$profile"

/** The tag of a swiped row's strip — its ground and its tray, without the fade beside it — and of the row it is of. */
internal fun stripTag(profile: Int) = "profile-strip-$profile"

internal fun rowTag(profile: Int) = "profile-row-$profile"

/**
 * One profile's row. [menu]: the ⋮ with the row's actions — on both lists since 2026-11-29. [eye]: the eye at the row's
 * left, in «Профили». [selected]: the connection. [shown]: in the list opened from «Туннель», the profile shown there
 * while it is not the connection — a grey of its own and the bold name (the operator, 2026-11-29: «A — grey»). [fresh]:
 * the row was just added — it is brought into sight and marked; the mark is a plain row's alone. [lifted]: the row is
 * held to be moved, on the raised ground its list draws under it. [more] are further
 * actions TalkBack is given: moving the row. [swipe] false holds the swipe back.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun ProfileRow(
    entry: ProfileEntry,
    line: ProfileLine,
    selected: Boolean,
    divided: Boolean,
    acts: ProfileActs,
    modifier: Modifier = Modifier,
    menu: Boolean = true,
    eye: Boolean = false,
    shown: Boolean = false,
    fresh: Boolean = false,
    lifted: Boolean = false,
    swipe: Boolean = true,
    more: List<CustomAccessibilityAction> = emptyList(),
) {
    val colors = Csq.colors
    val scope = rememberCoroutineScope()
    // The row's ground: the connection's tint, the shown profile's, a new row's — else none of its own, and the card's
    // shows. A chosen row is its tint and its bold name alone (the operator, 2026-11-28); a row just added is marked
    // for a moment, with nothing that moves
    val tint = when {
        selected -> colors.accentSoft
        shown -> colors.shown
        fresh -> colors.okSoft
        else -> null
    }
    // in the list opened from «Туннель» two rows are tinted, and TalkBack hears which is which in words
    val state = when {
        !acts.look -> null
        selected -> stringResource(R.string.profile_state_connection)
        shown -> stringResource(R.string.profile_state_shown)
        else -> null
    }
    val items = remember(entry, selected, acts.look, eye) { ProfileMenu.items(entry, selected, acts.look, eye) }
    val labels = items.map { stringResource(look(it).label) }
    // in whole pixels an action, as each is laid out: the strip's way is the strip's own width to the pixel
    val open = with(LocalDensity.current) { -(ActionWidth.roundToPx() * items.size).toFloat() }
    val flick = with(LocalDensity.current) { Flick.toPx() }
    val slide = remember { Animatable(0f) }
    // where the strip was when the drag found it
    val dragFrom = remember { mutableFloatStateOf(0f) }
    val close = { scope.launch { slide.animateTo(0f, Settle) } }
    // whether there is a strip to draw, not where it is: read as the place itself, the whole row was composed again on
    // every frame of a drag and of a settle
    val stripShown by remember { derivedStateOf { slide.value < 0f } }
    // the row's actions can change under an open strip (a pin taken, the connection moved here): it is fitted to the
    // ones it has now, once no settle is running — or its last action would stand outside the row
    LaunchedEffect(open) {
        snapshotFlow { slide.isRunning }.first { !it }
        if (slide.value < 0f) slide.snapTo(open)
    }
    val pinnedLabel = stringResource(R.string.profile_pinned)
    var menuOpen by rememberSaveable { mutableStateOf(false) }
    // a row that was just added comes into sight (the operator, 2026-11-28: «so that when I add something - I see what
    // I added»)
    val bring = remember { BringIntoViewRequester() }
    LaunchedEffect(fresh) { if (fresh) bring.bringIntoView() }

    Box(
        modifier.fillMaxWidth().bringIntoViewRequester(bring).draggable(
            // off while the row is being moved up or down: one gesture at a time
            enabled = swipe,
            orientation = Orientation.Horizontal,
            // at once, not queued: a delta that ran after the lift's settle would cancel it and leave the row half open
            state = rememberDraggableState { delta ->
                scope.launch(start = CoroutineStart.UNDISPATCHED) { slide.snapTo((slide.value + delta).coerceIn(open, 0f)) }
            },
            onDragStarted = { dragFrom.floatValue = slide.value },
            onDragStopped = { velocity ->
                slide.animateTo(RowSwipe.rest(dragFrom.floatValue, slide.value, open, velocity, flick), Settle)
            },
        )
            // the hairline to the row above, over the row and over its strip: an open strip does not take it away
            .drawWithContent {
                drawContent()
                if (divided) drawLine(colors.lineSoft, Offset(0f, 0f), Offset(size.width, 0f), 1.dp.toPx())
            }
            .testTag(rowTag(entry.index)),
    ) {
        Row(
            Modifier
                .fillMaxWidth()
                .defaultMinSize(minHeight = 56.dp)
                .background(tint ?: Color.Transparent)
                .then(if (fresh) Modifier.testTag(freshTag(entry.index)) else Modifier)
                .selectable(selected = selected, role = Role.RadioButton, onClick = { if (slide.value < 0f) close() else acts.pick(entry) })
                .semantics {
                    if (state != null) stateDescription = state
                    customActions = items.mapIndexed { index, action ->
                        CustomAccessibilityAction(labels[index]) { acts.run(action, entry); true }
                    } + more
                }
                // the eye and the ⋮ are their own touch boxes at the row's two ends, and stand in the row's whole height:
                // the room above and below is the text's own, so a row is as high as its text asks — 56 dp with a name
                // of one line, on both lists (the canvas) — and not as high as a touch box and that room together
                .padding(start = if (eye) 0.dp else 16.dp, end = if (menu) 0.dp else 16.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (eye) Eye(entry, acts)
            Column(Modifier.weight(1f).padding(vertical = 8.dp)) {
                Text(entry.name, style = if (selected || shown) Type.bodyStrong else Type.body, color = colors.text)
                Row(horizontalArrangement = Arrangement.spacedBy(5.dp), verticalAlignment = Alignment.CenterVertically) {
                    // the type, at the text's own height, where its words stood (the operator, 2026-11-29: «Same
                    // place, same size, just icon instead of text»); TalkBack hears it in words
                    if (line.icon != null) {
                        val size = with(LocalDensity.current) { Type.sub.fontSize.toDp() }
                        Icon(line.icon, contentDescription = line.kind, modifier = Modifier.size(size), tint = colors.muted)
                    }
                    Text(line.text, style = Type.sub, color = colors.muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
            if (entry.pinned) {
                Icon(Icons.pin, contentDescription = pinnedLabel, modifier = Modifier.padding(start = 12.dp).size(MarkSize), tint = colors.accentText)
            }
            // the ping ends where the ⋮'s room begins: [DotsFromEnd] before the dots (the operator, 2026-11-29)
            when (val ping = line.ping) {
                PingCell.Checking -> {
                    val checking = stringResource(R.string.ping_checking)
                    Loader(18.dp, colors.muted, Modifier.padding(start = 12.dp).semantics { contentDescription = checking })
                }
                is PingCell.Figure -> MsPill(ping.ms, Modifier.padding(start = 12.dp), failed = ping.failed)
                null -> Unit
            }
            if (menu) {
                Box {
                    Dots(entry) { menuOpen = true }
                    Menu(menuOpen, { menuOpen = false }) {
                        for (action in items) {
                            ActionItem(look(action)) {
                                menuOpen = false
                                acts.run(action, entry)
                            }
                        }
                    }
                }
            }
        }
        // the row keeps its place and its name; the actions come in from the right, over the end of it
        if (stripShown) {
            // The strip stands on the row's own ground — the card's, the connection's tint, the shown profile's — and
            // casts no shadow: one under it made an open row look a pixel thicker than the rest (the operator,
            // 2026-11-29). It is as high as the row and ends where the row ends
            // a row lifted to be moved is drawn on the raised ground: its open strip with it (the review's F3)
            val ground = tint ?: if (lifted) colors.raised else colors.surface
            val fade = remember(ground) { Brush.horizontalGradient(listOf(ground.copy(alpha = 0f), ground)) }
            Row(
                // never left of its place: with fewer actions than it was opened with, a strip on its way out is at the row's end
                Modifier.matchParentSize().offset { IntOffset((slide.value - open).roundToInt().coerceAtLeast(0), 0) },
                horizontalArrangement = Arrangement.End,
            ) {
                // The name goes under the strip instead of being cut by it. As strong as the strip is far out, so on
                // the way back it does not stand over the row's end, the ⋮ there. The strength is a layer's property:
                // read where the fade is drawn, it had the whole strip drawn anew at every frame of a swipe (measured:
                // an eighth more of the main thread's time than the build before)
                Box(
                    Modifier
                        .width(StripFade)
                        .fillMaxHeight()
                        .graphicsLayer {
                            alpha = if (open < 0f) (slide.value / open).coerceIn(0f, 1f) else 0f
                            compositingStrategy = CompositingStrategy.ModulateAlpha
                        }
                        .background(fade),
                )
                // each action is its cell and nothing more: Material's 48 dp around a button, squeezed into the cell, put the
                // button a pixel off it on screens where the two differ by an odd number of pixels (2.75×)
                CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides Dp.Unspecified) {
                    Row(
                        Modifier.fillMaxHeight().background(ground).background(colors.tray, TrayShape).testTag(stripTag(entry.index)),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        items.forEachIndexed { index, action ->
                            val drawn = look(action)
                            IconBtn(
                                // an action that was refused has said why, and the strip stays for the next tap
                                drawn.icon, labels[index], { if (acts.run(action, entry)) close() },
                                modifier = Modifier.width(ActionWidth),
                                // a pinned profile's pin is blue here as on the row it covers (the operator, 2026-11-28:
                                // «users need to know it's pinned or not while slided»)
                                tint = when {
                                    drawn.danger -> colors.danger
                                    drawn.on -> colors.accentText
                                    else -> colors.text
                                },
                                // the size of the mark each of them covers
                                glyph = MarkSize,
                            )
                        }
                    }
                }
            }
        }
    }
}

/**
 * The eye of a row of «Профили»: open and dark while the profile is on the main screen, crossed and pale while it is
 * not; one tap changes it. TalkBack hears «На главной», on or off.
 */
@Composable
private fun Eye(entry: ProfileEntry, acts: ProfileActs) {
    val colors = Csq.colors
    val label = stringResource(R.string.profile_on_main)
    Box(
        Modifier
            .size(TouchBox)
            .clip(CircleShape)
            .toggleable(value = !entry.hidden, role = Role.Switch, onValueChange = { acts.eye(entry) })
            .testTag(eyeTag(entry.index))
            .semantics { contentDescription = label },
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            if (entry.hidden) Icons.eyeOff else Icons.eye, contentDescription = null, modifier = Modifier.size(18.dp),
            tint = if (entry.hidden) colors.faint.copy(alpha = 0.6f) else colors.text,
        )
    }
}

/**
 * The ⋮ of a row, at the row's end: its dots [DotsFromEnd] from the end, and its touch box taking only twice that of
 * the row's width — the rest of the box lies over the end of what stands before it. So the dots are in the middle of
 * the room between that and the row's end.
 */
@Composable
private fun Dots(entry: ProfileEntry, onClick: () -> Unit) {
    val description = stringResource(R.string.profile_actions, entry.name)
    Box(
        Modifier
            .layout { measurable, constraints ->
                val box = measurable.measure(constraints)
                val room = (DotsFromEnd * 2).roundToPx().coerceAtMost(box.width)
                layout(room, box.height) { box.place(room - box.width, 0) }
            }
            .size(TouchBox)
            .clip(CircleShape)
            .clickable(role = Role.Button, onClick = onClick)
            .semantics { contentDescription = description },
        contentAlignment = Alignment.CenterEnd,
    ) {
        Icon(
            Icons.more, contentDescription = null, tint = Csq.colors.muted,
            modifier = Modifier.padding(end = DotsFromEnd - DotsGlyph / 2).size(DotsGlyph).testTag(dotsTag(entry.index)),
        )
    }
}

/**
 * One item of a row's menu. Its own row, not Material's item: that one is never wider than 280 dp, which cuts the line
 * under «Переименовать» at a 1.3× font; this one is as wide as its text.
 */
@Composable
private fun ActionItem(drawn: ActionLook, onClick: () -> Unit) {
    val colors = Csq.colors
    val ink = if (drawn.danger) colors.danger else colors.text
    Row(
        Modifier.fillMaxWidth().defaultMinSize(minHeight = 48.dp).clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 6.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(drawn.icon, contentDescription = null, modifier = Modifier.size(18.dp), tint = if (drawn.danger) ink else colors.muted)
        Column {
            Text(stringResource(drawn.label), style = Type.body, color = ink, maxLines = 1)
            if (drawn.sub != null) {
                Text(stringResource(drawn.sub), style = Type.sub, color = colors.muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}

/**
 * One card of rows that can be put in order, on «Главная» and in «Профили» alike (the operator, 2026-11-29: «Also allow
 * long-press and drag to re-position on main screen»): a long press lifts a row, and it is dropped among the rows of
 * its own part of the card — never past a row whose pin or whose eye differs (the canvas, F-HomeReorder,
 * F-ProfilesReorder). A move makes the order the user's own, and says nothing (the operator, 2026-11-28). [shown]: the
 * profile «Туннель» shows, where the list marks it — the one opened from there; -1 elsewhere. [flat] is the
 * list the stored order is made from: every profile, as the lists order them now, [rows] among them — also those this
 * screen does not draw, so they keep the order they were shown in. [footer] is drawn under the rows, in the same card.
 */
@Composable
internal fun ProfileGroup(
    rows: List<ProfileEntry>,
    flat: List<ProfileEntry>,
    order: List<Int>,
    sort: ProfileSort,
    connection: Int,
    acts: ProfileActs,
    eye: Boolean,
    shown: Int = -1,
    fresh: Set<Int> = emptySet(),
    footer: (@Composable () -> Unit)? = null,
    line: @Composable (ProfileEntry) -> ProfileLine,
) {
    val store = LocalStore.current
    val view = LocalView.current
    val colors = Csq.colors
    val moveUp = stringResource(R.string.profile_move_up)
    val moveDown = stringResource(R.string.profile_move_down)

    // the rows as a drop left them, until the store answers — with its rows, or with its order and sort when the rows
    // it shows did not change: no jump back in between, and nothing left drawn that the store does not hold
    val stored = rows.map { it.index }
    var dropped by remember { mutableStateOf<List<Int>?>(null) }
    LaunchedEffect(stored, order, sort) { dropped = null }
    val drawn = dropped?.mapNotNull { index -> rows.firstOrNull { it.index == index } }?.takeIf { it.size == rows.size } ?: rows

    var lifted by remember { mutableStateOf<Int?>(null) }
    var dragged by remember { mutableFloatStateOf(0f) }
    val heights = remember { mutableStateMapOf<Int, Int>() }
    // a gesture outlives the composition it began in: what it reads is read through state, as it is now
    val group by rememberUpdatedState(drawn.map { it.index })
    val parts by rememberUpdatedState(drawn.associate { it.index to ProfileOrder.part(it) })
    val flatNow by rememberUpdatedState(flat)
    val drawnNow by rememberUpdatedState(drawn)
    val orderNow by rememberUpdatedState(order)
    // a long press that lifts a row and is let go in place ends as the row's own tap: it picks nothing while a row is
    // lifted (read at the tap, which comes before the gesture's end)
    val guarded = ProfileActs(pick = { if (lifted == null) acts.pick(it) }, run = acts.run, eye = acts.eye, look = acts.look)

    /** Where the lifted row would land: past each neighbour whose middle it has crossed; -1 with none lifted. */
    fun landing(): Int {
        val from = group.indexOf(lifted)
        if (from < 0) return -1
        var to = from
        var passed = 0f
        val step = if (dragged > 0) 1 else -1
        var next = from + step
        // a row stays in its part of the card: it is not moved past a neighbour of another part
        while (next in group.indices && parts[group[next]] == parts[lifted]) {
            val height = heights[group[next]] ?: break
            if (abs(dragged) <= passed + height / 2f) break
            passed += height
            to = next
            next += step
        }
        return to
    }

    fun move(profile: Int, to: Int) {
        // among the rows of its own part of the card, and nowhere else (ProfileOrder.dropped)
        val next = ProfileOrder.dropped(flatNow, orderNow, drawnNow, profile, to) ?: return
        dropped = group.toMutableList().apply { remove(profile); add(to, profile) }
        // on the app's scope: the order is stored even if the screen goes the same moment. Nothing is said: the row is
        // where it was put
        TunnelManager.scope.launch(Dispatchers.Main) { store.saveProfileMove(next) }
    }

    // the rows are drawn again when the landing place changes, not at every pixel of the drag
    val from = group.indexOf(lifted)
    val to by remember { derivedStateOf { landing() } }
    Card(flush = true) {
        drawn.forEachIndexed { position, entry ->
            key(entry.index) {
                val isLifted = entry.index == lifted
                val room = lifted?.let { heights[it] } ?: 0
                // the rows between where the lifted one was and where it would land make room for it
                val shift by animateIntAsState(
                    when {
                        from < 0 || isLifted -> 0
                        position in (from + 1)..to -> -room
                        position in to until from -> room
                        else -> 0
                    },
                    label = "shift",
                )
                val part = ProfileOrder.part(entry)
                ProfileRow(
                    entry = entry,
                    line = line(entry),
                    selected = entry.index == connection,
                    divided = position > 0,
                    acts = guarded,
                    eye = eye,
                    // on a row that is both, the connection's tint alone
                    shown = entry.index == shown && entry.index != connection,
                    fresh = entry.index in fresh,
                    lifted = isLifted,
                    swipe = lifted == null,
                    // offered where the move does something: a neighbour of the same part
                    more = listOfNotNull(
                        if (drawn.getOrNull(position - 1)?.let(ProfileOrder::part) == part) CustomAccessibilityAction(moveUp) { move(entry.index, position - 1); true } else null,
                        if (drawn.getOrNull(position + 1)?.let(ProfileOrder::part) == part) CustomAccessibilityAction(moveDown) { move(entry.index, position + 1); true } else null,
                    ),
                    modifier = Modifier
                        .onSizeChanged { heights[entry.index] = it.height }
                        .zIndex(if (isLifted) 1f else 0f)
                        // the neighbours make room only while a row is lifted: at the drop the rows are in their new
                        // places already, and a shift still running out would throw them a row too far
                        .offset {
                            val up = lifted
                            IntOffset(0, if (up == entry.index) dragged.roundToInt() else if (up != null) shift else 0)
                        }
                        .then(if (isLifted) Modifier.shadow(8.dp).background(colors.raised) else Modifier)
                        .pointerInput(entry.index) {
                            detectDragGesturesAfterLongPress(
                                onDragStart = {
                                    dragged = 0f
                                    lifted = entry.index
                                    view.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                                },
                                onDragEnd = {
                                    val target = landing()
                                    lifted = null
                                    move(entry.index, target)
                                },
                                onDragCancel = { lifted = null },
                            ) { change, amount ->
                                change.consume()
                                // not past the ends of its own card
                                val at = group.indexOf(entry.index)
                                val above = group.take(at).sumOf { heights[it] ?: 0 }
                                val below = group.drop(at + 1).sumOf { heights[it] ?: 0 }
                                dragged = (dragged + amount.y).coerceIn(-above.toFloat(), below.toFloat())
                            }
                        },
                )
            }
        }
        footer?.invoke()
    }
}

// «По пингу» (card p3-b9-ping): those with no figure — never checked, or no answer — after the rest, in the own order
private val SortChoices = listOf(
    ProfileSort.Custom to R.string.home_sort_custom, ProfileSort.Ping to R.string.home_sort_ping, ProfileSort.Name to R.string.home_sort_name,
    ProfileSort.Recent to R.string.home_sort_recent, ProfileSort.Added to R.string.home_sort_added,
)

/** The lists' order, beside their heading on «Главная» and in the sheet: one setting for both. */
@Composable
internal fun SortMenu(sort: ProfileSort, onPick: (ProfileSort) -> Unit) {
    var open by rememberSaveable { mutableStateOf(false) }
    Box {
        IconBtn(Icons.sort, stringResource(R.string.home_sort), { open = true }, small = true, tint = Csq.colors.muted)
        Menu(open, { open = false }) {
            for ((choice, label) in SortChoices) {
                DropdownMenuItem(
                    // TalkBack says which order is the chosen one: the check mark alone is a picture
                    modifier = Modifier.semantics { selected = choice == sort },
                    text = { Text(stringResource(label), style = Type.body) },
                    trailingIcon = {
                        if (choice == sort) Icon(Icons.check, contentDescription = null, modifier = Modifier.size(18.dp).testTag(MENU_CHECK_TAG), tint = Csq.colors.muted)
                        else Spacer(Modifier.size(18.dp))
                    },
                    onClick = {
                        open = false
                        onPick(choice)
                    },
                )
            }
        }
    }
}

/** A profile's type as an icon (the operator, 2026-11-29): its own server, a link, a subscription's node. */
internal fun profileKindIcon(kind: ProfileKind): ImageVector = when (kind) {
    ProfileKind.OwnServer -> Icons.server
    ProfileKind.Link -> Icons.link
    ProfileKind.Subscription -> Icons.cloud
}

/** The same in words, for TalkBack, which cannot see the icon. */
internal fun profileKindName(kind: ProfileKind): Int = when (kind) {
    ProfileKind.OwnServer -> R.string.profile_own_server
    ProfileKind.Link -> R.string.profile_kind_link
    ProfileKind.Subscription -> R.string.profile_subscription
}

/**
 * A profile's second line as «Главная» says it: its type as an icon, then where it connects — its own server's address,
 * a link's server, its subscription's name. What a profile lacks is said in words after the icon: that is a fault, not
 * a type.
 */
@Composable
internal fun profileLine(entry: ProfileEntry): ProfileLine = ProfileLine(
    icon = profileKindIcon(entry.kind),
    kind = stringResource(profileKindName(entry.kind)),
    text = when (entry.kind) {
        ProfileKind.OwnServer -> entry.peer.ifEmpty { stringResource(R.string.tunnel_ctx_own_empty) }
        ProfileKind.Link -> linkHost(entry).ifEmpty { stringResource(R.string.profile_link_missing) }
        ProfileKind.Subscription -> entry.subscriptionTitle.ifEmpty { stringResource(R.string.profile_subscription) }
    },
)

/**
 * The same in the sheet, where there is room for more: the own server with its port; a node under its subscription's
 * heading by its server and its streams — with no icon: the heading over it says the type.
 */
@Composable
internal fun profileSheetLine(entry: ProfileEntry): ProfileLine = when (entry.kind) {
    ProfileKind.OwnServer -> ProfileLine(
        icon = profileKindIcon(entry.kind),
        kind = stringResource(profileKindName(entry.kind)),
        text = if (entry.peer.isEmpty()) stringResource(R.string.tunnel_ctx_own_empty) else "${entry.peer}:${entry.port}",
    )
    ProfileKind.Link -> profileLine(entry)
    ProfileKind.Subscription -> {
        val host = linkHost(entry)
        val streams = if (WorkerCountPolicy.dynamic(entry.workers)) stringResource(R.string.tunnel_streams_dynamic) else pluralText(R.plurals.profile_streams, entry.workers)
        ProfileLine(icon = null, kind = null, text = if (host.isEmpty()) streams else stringResource(R.string.profile_line_two, host, streams))
    }
}

@Composable
private fun linkHost(entry: ProfileEntry): String = remember(entry.link) { parseCsqttLink(entry.link)?.host.orEmpty() }

/**
 * «Пинг» on a list's heading (card p3-b9-ping, §0 item 22; card p3-ping-light): one press for «Список профилей» and the
 * «Профили» sheet — through [rows], the list's own (Home's shown profiles, or every profile of the sheet: PL-3, Q3), all at
 * once, the VPN on or off. «Отменить» while a press runs, wherever it was started.
 */
@Composable
internal fun PingButton(rows: List<ProfileEntry>) {
    val pings by PingOwner.state.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val messages = LocalOwners.current.messages
    if (pings.running) {
        Btn(stringResource(R.string.ping_cancel), { PingOwner.cancel() }, kind = BtnKind.Tonal, small = true, busy = true)
        return
    }
    val noNetwork = stringResource(R.string.ping_no_network)
    Btn(
        stringResource(R.string.ping_button),
        { if (PingOwner.start(context, rows) == PingStart.NoNetwork) messages.show(noNetwork) },
        kind = BtnKind.Tonal, small = true, icon = Icons.activity,
    )
}

/**
 * The round (+) after «Пинг» on a list's heading: «Добавить профиль». The one filled control of «Профили» on «Главная»
 * (the operator, 2026-11-25), and the same control beside the sheet's «Пинг» (the operator, 2026-12-17, csqtt 2.6.1 item 7).
 */
@Composable
internal fun AddProfileButton() {
    val nav = LocalNav.current
    val colors = Csq.colors
    val add = stringResource(R.string.profiles_add)
    Box(
        Modifier.minimumInteractiveComponentSize().size(36.dp).clip(CircleShape).background(colors.accent)
            .clickable(role = Role.Button) { nav.open(Routes.addProfile()) }
            .semantics { contentDescription = add },
        contentAlignment = Alignment.Center,
    ) {
        Icon(Icons.plus, contentDescription = null, modifier = Modifier.size(18.dp), tint = colors.onAccent)
    }
}

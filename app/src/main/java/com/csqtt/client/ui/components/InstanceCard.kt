package com.csqtt.client.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import com.csqtt.client.R
import com.csqtt.client.ui.design.Csq
import com.csqtt.client.ui.design.Icons
import com.csqtt.client.ui.design.Shape
import com.csqtt.client.ui.design.Type

/**
 * [danger]: it takes something away (a leftover's removal, the one removal a card's own row holds). [busy]: what it
 * started goes on (a read-back in its card, §0 item 26). [status]: no action but a state in its place, in that colour —
 * the VPN on this server (§0 item 26, Q4 A).
 */
internal class InstanceAction(
    val text: String, val primary: Boolean = false, val danger: Boolean = false, val busy: Boolean = false, val status: ChipKind? = null,
    val onClick: () -> Unit,
)

/** What a card says of its server in its head: see [CardHead]. [word]: what is wrong, null where nothing is. */
internal class CardState(val dot: ChipKind, val spoken: String, val word: Pair<String, ChipKind>? = null) {
    /** What the dot says to a screen reader: nothing where [word] is read beside it. */
    val unwritten: String? get() = spoken.takeIf { word == null }
}

/** A server's state as a coloured dot, said in [spoken] by a screen reader, null where a word beside it says it (the operator, 2027-01-01: no «работает»). */
@Composable
internal fun StatusDot(kind: ChipKind, spoken: String?, modifier: Modifier = Modifier) {
    Box(modifier.size(11.dp).background(kind.ink(), CircleShape).then(if (spoken == null) Modifier else Modifier.semantics { contentDescription = spoken }))
}

@Composable
private fun ChipKind.ink(): Color = when (this) {
    ChipKind.Ok -> Csq.colors.ok
    ChipKind.Warn -> Csq.colors.warn
    ChipKind.Danger -> Csq.colors.danger
    ChipKind.Accent -> Csq.colors.accent
    ChipKind.Muted -> Csq.colors.faint
}

/** «Docker», «bare-metal»: what a thing is, never how it does — grey in every state. */
@Composable
internal fun Tag(text: String, modifier: Modifier = Modifier) {
    Text(
        text, style = Type.chipSmall, color = Csq.colors.muted,
        modifier = modifier.background(Csq.colors.raised, Shape.pill).padding(horizontal = 8.dp, vertical = 2.dp),
    )
}

/** A server's head: its dot, its title, and under it what is wrong in a word, [sub] and [tag], which wrap and are never cut. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun CardHead(title: String, sub: String, tag: String?, state: CardState) {
    val colors = Csq.colors
    // (read by a screen reader in one: the state, the name, what is under it)
    Row(Modifier.fillMaxWidth().semantics(mergeDescendants = true) {}, horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
        StatusDot(state.dot, state.unwritten)
        Column(Modifier.weight(1f)) {
            Text(title, style = Type.bodyStrong, color = colors.text)
            val word = state.word
            if (word != null || sub.isNotEmpty() || tag != null) {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(7.dp), itemVerticalAlignment = Alignment.CenterVertically) {
                    val line = buildAnnotatedString {
                        word?.let { withStyle(SpanStyle(color = if (it.second == ChipKind.Muted) colors.muted else it.second.ink(), fontWeight = FontWeight.SemiBold)) { append(it.first) } }
                        if (word != null && sub.isNotEmpty()) append(" · ")
                        append(sub)
                    }
                    if (line.isNotEmpty()) Text(line, style = Type.sub, color = colors.muted)
                    if (tag != null) Tag(tag)
                }
            }
        }
    }
}

/** A new version: one line over a card's buttons, the whole of it a button, in the place of none of them. */
@Composable
internal fun UpdateLine(text: String, action: String, onClick: () -> Unit) {
    val colors = Csq.colors
    Row(
        Modifier.fillMaxWidth().defaultMinSize(minHeight = 40.dp).clip(Shape.field).background(colors.accentSoft)
            .clickable(role = Role.Button, onClick = onClick).padding(horizontal = 12.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(Icons.download, contentDescription = null, modifier = Modifier.size(16.dp), tint = colors.accentText)
        Text(text, style = Type.fact, color = colors.accentText, modifier = Modifier.weight(1f))
        Text(action, style = Type.buttonSmall, color = colors.accentText)
    }
}

/**
 * One installation found on a VPS (§6.13; the operator, 2027-01-01): its dot, what it is, a word only where something is
 * wrong, and only the actions that fit it, the recommended one first: side by side, each as wide as the other, where their
 * words fit whole; one under the other where they do not (a narrow screen, a large font) — a word is never cut. The rest,
 * «Подробнее» with them, are behind [onMore].
 */
@Composable
internal fun InstanceCard(
    title: String,
    sub: String,
    state: CardState,
    modifier: Modifier = Modifier,
    tag: String? = null,
    note: String? = null,
    actions: List<InstanceAction> = emptyList(),
    onMore: (() -> Unit)? = null,
    /** [UpdateLine]'s words and what it does. */
    update: Triple<String, String, () -> Unit>? = null,
    /** What the card's own work is doing, over its actions: a read-back's rows (§0 item 26, change 1). */
    progress: (@Composable () -> Unit)? = null,
    /** Why the last thing asked of the card did not happen, under its actions. */
    failure: String? = null,
) {
    val colors = Csq.colors
    Card(modifier, gap = 10.dp) {
        CardHead(title, sub, tag, state)
        if (note != null) Text(note, style = Type.sub, color = colors.text)
        progress?.invoke()
        update?.let { (text, action, run) -> UpdateLine(text, action, run) }
        if (actions.isNotEmpty() || onMore != null) {
            ActionsRow(hasMore = onMore != null) {
                for (action in actions) {
                    val status = action.status
                    if (status != null) {
                        StatusPill(action.text, status, action.busy, Modifier.defaultMinSize(minHeight = 40.dp))
                    } else {
                        Btn(
                            action.text, action.onClick, Modifier.defaultMinSize(minHeight = 40.dp),
                            kind = when {
                                action.primary -> BtnKind.Primary
                                action.danger -> BtnKind.Danger
                                else -> BtnKind.Plain
                            },
                            small = true, busy = action.busy,
                        )
                    }
                }
                if (onMore != null) IconBtn(Icons.more, stringResource(R.string.instance_more), onMore, outlined = true)
            }
        }
        if (failure != null) Text(failure, style = Type.sub, color = colors.danger, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
    }
}

/**
 * A state in a button's place, the button's shape and size, nothing to tap (§0 item 26, Q4 A): «Подключено» with the
 * plain check in the success colour; a start at work with the loader; a pause or a wait in its own colour. Said aloud
 * when it changes.
 */
@Composable
internal fun StatusPill(text: String, kind: ChipKind, busy: Boolean, modifier: Modifier = Modifier) {
    val colors = Csq.colors
    val (ground, ink) = when (kind) {
        ChipKind.Ok -> colors.okSoft to colors.ok
        ChipKind.Warn -> colors.warnSoft to colors.warn
        ChipKind.Danger -> colors.dangerSoft to colors.danger
        ChipKind.Accent -> colors.accentSoft to colors.accentText
        ChipKind.Muted -> colors.raised to colors.muted
    }
    Row(
        modifier.clip(Shape.pill).background(ground).semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite }
            .padding(horizontal = 12.dp, vertical = 6.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterHorizontally),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (busy) Loader(18.dp, ink) else if (kind == ChipKind.Ok) Icon(Icons.check, contentDescription = null, modifier = Modifier.size(18.dp), tint = ink)
        Text(text, style = Type.buttonSmall, color = ink, textAlign = TextAlign.Center, maxLines = 2)
    }
}

/**
 * A card's actions and, last, its ⋮ ([hasMore]). In one row, the actions sharing the width equally, while each one's
 * text fits its share on one line; else each action a row of its own, ⋮ beside the last.
 */
@Composable
internal fun ActionsRow(hasMore: Boolean, content: @Composable () -> Unit) {
    Layout(content, Modifier.fillMaxWidth()) { measurables, constraints ->
        val gap = 8.dp.roundToPx()
        val buttons = if (hasMore) measurables.dropLast(1) else measurables
        val more = if (hasMore) measurables.last().measure(Constraints()) else null
        val beside = more?.let { it.width + gap } ?: 0
        if (buttons.isEmpty()) {
            return@Layout layout(constraints.maxWidth, more?.height ?: 0) { more?.placeRelative(constraints.maxWidth - more.width, 0) }
        }
        val share = (constraints.maxWidth - beside - gap * (buttons.size - 1)) / buttons.size
        if (buttons.all { it.maxIntrinsicWidth(Constraints.Infinity) <= share }) {
            val placed = buttons.map { it.measure(Constraints.fixedWidth(share)) }
            val height = maxOf(placed.maxOf { it.height }, more?.height ?: 0)
            layout(constraints.maxWidth, height) {
                placed.forEachIndexed { at, button -> button.placeRelative(at * (share + gap), (height - button.height) / 2) }
                more?.placeRelative(constraints.maxWidth - more.width, (height - more.height) / 2)
            }
        } else {
            val placed = buttons.mapIndexed { at, button ->
                button.measure(Constraints.fixedWidth(constraints.maxWidth - if (at == buttons.lastIndex) beside else 0))
            }
            val height = placed.sumOf { it.height } + gap * (placed.size - 1)
            layout(constraints.maxWidth, height) {
                var y = 0
                for (button in placed) {
                    button.placeRelative(0, y)
                    y += button.height + gap
                }
                more?.let { it.placeRelative(constraints.maxWidth - it.width, height - placed.last().height + (placed.last().height - it.height) / 2) }
            }
        }
    }
}

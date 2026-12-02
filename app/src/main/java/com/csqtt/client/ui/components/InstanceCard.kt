package com.csqtt.client.ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import com.csqtt.client.R
import com.csqtt.client.ui.design.Csq
import com.csqtt.client.ui.design.Icons
import com.csqtt.client.ui.design.Type

/** [danger]: it takes something away (a leftover's removal, the one removal a card's own row holds). */
internal class InstanceAction(val text: String, val primary: Boolean = false, val danger: Boolean = false, val onClick: () -> Unit)

/**
 * One installation found on a VPS (§6.13): what it is, how it runs, its state in one chip and at most one [qualifier],
 * and only the actions that fit it, the recommended one first: side by side, each as wide as the other, where their
 * words fit whole; one under the other where they do not (a narrow screen, a large font) — a word is never cut. The
 * rest are behind [onMore], and «Подробнее» sits on the right.
 */
@Composable
internal fun InstanceCard(
    title: String,
    sub: String,
    state: Pair<String, ChipKind>,
    modifier: Modifier = Modifier,
    name: String? = null,
    stateLive: Boolean = false,
    qualifier: Pair<String, ChipKind>? = null,
    note: String? = null,
    actions: List<InstanceAction> = emptyList(),
    onMore: (() -> Unit)? = null,
    onDetails: (() -> Unit)? = null,
) {
    val colors = Csq.colors
    Card(modifier, gap = 10.dp) {
        Column {
            Text(title, style = Type.bodyStrong, color = colors.text)
            Text(sub, style = Type.sub, color = colors.muted)
            if (name != null) Text(name, style = Type.mono, color = colors.muted)
        }
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Chip(state.first, kind = state.second, dot = stateLive)
            if (qualifier != null) Chip(qualifier.first, kind = qualifier.second)
        }
        if (note != null) Text(note, style = Type.sub, color = colors.text)
        if (actions.isNotEmpty() || onMore != null) {
            ActionsRow(hasMore = onMore != null) {
                for (action in actions) {
                    Btn(
                        action.text, action.onClick, Modifier.defaultMinSize(minHeight = 40.dp),
                        kind = when {
                            action.primary -> BtnKind.Primary
                            action.danger -> BtnKind.Danger
                            else -> BtnKind.Plain
                        },
                        small = true,
                    )
                }
                if (onMore != null) IconBtn(Icons.more, stringResource(R.string.instance_more), onMore, outlined = true)
            }
        }
        if (onDetails != null) TextBtn(stringResource(R.string.instance_details), onDetails, Modifier.align(Alignment.End))
    }
}

/**
 * A card's actions and, last, its ⋮ ([hasMore]). In one row, the actions sharing the width equally, while each one's
 * text fits its share on one line; else each action a row of its own, ⋮ beside the last.
 */
@Composable
private fun ActionsRow(hasMore: Boolean, content: @Composable () -> Unit) {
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

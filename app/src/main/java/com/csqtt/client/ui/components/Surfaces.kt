package com.csqtt.client.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import com.csqtt.client.R
import com.csqtt.client.ui.design.Csq
import com.csqtt.client.ui.design.Icons
import com.csqtt.client.ui.design.Ink
import com.csqtt.client.ui.design.Shape
import com.csqtt.client.ui.design.Type
import kotlin.math.roundToInt

/** A card: the surface for one subject. [flush] holds a list of cells edge to edge. */
@Composable
internal fun Card(
    modifier: Modifier = Modifier,
    flush: Boolean = false,
    gap: Dp = 12.dp,
    content: @Composable ColumnScope.() -> Unit,
) {
    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(Shape.card)
            .background(Csq.colors.surface)
            .border(1.dp, Csq.colors.line, Shape.card)
            .then(if (flush) Modifier else Modifier.padding(horizontal = 16.dp, vertical = 14.dp)),
        verticalArrangement = if (flush) Arrangement.Top else Arrangement.spacedBy(gap),
        content = content,
    )
}

/**
 * A row of a list: a title, a quieter line under it, and what stands at its ends. [selected] is for a list one row of which
 * is the choice (the profiles): the row is tinted, its title bold, and TalkBack says «выбран»; null for a plain row.
 * [divided] draws the hairline to the row above.
 */
@Composable
internal fun Cell(
    title: String,
    modifier: Modifier = Modifier,
    sub: String? = null,
    selected: Boolean? = null,
    divided: Boolean = false,
    onClick: (() -> Unit)? = null,
    leading: (@Composable () -> Unit)? = null,
    trailing: (@Composable RowScope.() -> Unit)? = null,
    /** The second line's colour where it says something is wrong with the row; the words say it too. */
    subColor: Color? = null,
    /** What a tap does, for TalkBack, where the row does not say it (a row that leaves the app). */
    onClickLabel: String? = null,
) {
    val colors = Csq.colors
    val press = when {
        onClick == null -> Modifier
        selected != null -> Modifier.selectable(selected = selected, role = Role.RadioButton, onClick = onClick)
        else -> Modifier.clickable(role = Role.Button, onClickLabel = onClickLabel, onClick = onClick)
    }
    Row(
        modifier = modifier
            .fillMaxWidth()
            .defaultMinSize(minHeight = 56.dp)
            .background(if (selected == true) colors.accentSoft else Color.Transparent)
            .drawBehind {
                if (divided) drawLine(colors.lineSoft, Offset(0f, 0f), Offset(size.width, 0f), 1.dp.toPx())
            }
            .then(press)
            .padding(horizontal = 16.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        leading?.invoke()
        Column(Modifier.weight(1f)) {
            Text(title, style = if (selected == true) Type.bodyStrong else Type.body, color = colors.text)
            if (sub != null) Text(sub, style = Type.sub, color = subColor ?: colors.muted)
        }
        trailing?.invoke(this)
    }
}

internal enum class ChipKind { Ok, Warn, Danger, Accent, Muted }

/** A state in a word: the colour never says it alone. [dot] marks a state that is live (a running server). */
@Composable
internal fun Chip(text: String, modifier: Modifier = Modifier, kind: ChipKind = ChipKind.Muted, dot: Boolean = false, small: Boolean = false) {
    val colors = Csq.colors
    val (ground, ink) = when (kind) {
        ChipKind.Ok -> colors.okSoft to colors.ok
        ChipKind.Warn -> colors.warnSoft to colors.warn
        ChipKind.Danger -> colors.dangerSoft to colors.danger
        ChipKind.Accent -> colors.accentSoft to colors.accentText
        ChipKind.Muted -> colors.raised to colors.muted
    }
    Row(
        modifier = modifier
            .defaultMinSize(minHeight = if (small) 22.dp else 28.dp)
            .background(ground, Shape.pill)
            .padding(horizontal = if (small) 8.dp else 10.dp, vertical = 2.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (dot) Box(Modifier.size(8.dp).background(ink, CircleShape))
        Text(text, style = if (small) Type.chipSmall else Type.chip, color = ink, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

/**
 * A number or a mark in a pill, at least [least] high and wide, in its middle. The least size is the Box's: a Text given one
 * keeps its line at the top of it. [raise] lifts a mark that is drawn low in its line, in parts of the text's size.
 */
@Composable
internal fun CountPill(text: String, ink: Color, ground: Color, least: Dp, modifier: Modifier = Modifier, edge: Color? = null, raise: Float = 0f) {
    Box(
        modifier.defaultMinSize(minWidth = least, minHeight = least).background(ground, Shape.pill)
            .then(if (edge != null) Modifier.border(1.5.dp, edge, Shape.pill) else Modifier)
            .padding(horizontal = 5.dp, vertical = if (edge != null) 1.dp else 0.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(text, Modifier.offset { IntOffset(0, -(Type.badge.fontSize.toPx() * raise).roundToInt()) }, style = Type.badge, color = ink)
    }
}

internal enum class FactKind { Gone, Kept, Info }

/** What a confirmation changes, one line each: what goes, what stays, what to know. */
@Composable
internal fun Facts(items: List<Pair<FactKind, String>>, modifier: Modifier = Modifier) {
    val colors = Csq.colors
    Column(modifier.padding(vertical = 2.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        for ((kind, text) in items) {
            // TalkBack hears what the mark says: a cross and a tick are pictures (P3 B0's carry)
            val said = stringResource(
                when (kind) {
                    FactKind.Gone -> R.string.fact_gone
                    FactKind.Kept -> R.string.fact_kept
                    FactKind.Info -> R.string.fact_info
                },
            )
            Row(Modifier.semantics(mergeDescendants = true) { stateDescription = said }, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                val (icon, tint) = when (kind) {
                    FactKind.Gone -> Icons.close to colors.danger
                    FactKind.Kept -> Icons.check to colors.ok
                    FactKind.Info -> Icons.info to colors.accentText
                }
                Icon(icon, contentDescription = null, modifier = Modifier.padding(top = 1.dp).size(18.dp), tint = tint)
                Text(text, style = Type.fact, color = colors.text)
            }
        }
    }
}

/** A box of what a thing is, line by line: «Сервер … home.example.net:56000». Its lines are [ValueRow]s. */
@Composable
internal fun ValueBox(modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) {
    val colors = Csq.colors
    Column(
        modifier.fillMaxWidth().clip(Shape.context).background(colors.raised).border(1.dp, colors.lineSoft, Shape.context),
        content = content,
    )
}

/** One line of a [ValueBox]: what it is on the left, its value on the right. [divided] draws the hairline to the line above. */
@Composable
internal fun ValueRow(label: String, value: String, mono: Boolean = false, divided: Boolean = true, danger: Boolean = false) {
    val colors = Csq.colors
    Row(
        Modifier.fillMaxWidth().defaultMinSize(minHeight = 40.dp)
            .drawBehind { if (divided) drawLine(colors.lineSoft, Offset(0f, 0f), Offset(size.width, 0f), 1.dp.toPx()) }
            .padding(horizontal = 14.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(label, style = Type.fact, color = colors.muted)
        Text(
            value, style = if (mono) Type.mono else Type.fact, color = if (danger) colors.danger else colors.text,
            textAlign = TextAlign.End, modifier = Modifier.weight(1f),
        )
    }
}

internal enum class StepState { Done, Active, Pending, Failed, Warn }

internal class Step(val text: String, val state: StepState, val sub: String? = null)

/** The steps of a check or an install: done, the one that runs, the ones to come, and where it failed. */
@Composable
internal fun Steps(steps: List<Step>, modifier: Modifier = Modifier) {
    val colors = Csq.colors
    Column(modifier, verticalArrangement = Arrangement.spacedBy(2.dp)) {
        for (step in steps) {
            // TalkBack hears where the step stands: its mark is a picture (P3 B0's carry)
            val said = stringResource(
                when (step.state) {
                    StepState.Done -> R.string.step_done
                    StepState.Active -> R.string.step_active
                    StepState.Pending -> R.string.step_pending
                    StepState.Failed -> R.string.step_failed
                    StepState.Warn -> R.string.step_warn
                },
            )
            Row(
                Modifier.defaultMinSize(minHeight = 30.dp).padding(vertical = 3.dp).semantics(mergeDescendants = true) { stateDescription = said },
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                StepMark(step.state)
                Column(Modifier.weight(1f)) {
                    Text(
                        step.text,
                        style = if (step.state == StepState.Active) Type.bodyStrong else Type.body,
                        color = if (step.state == StepState.Pending) colors.muted else colors.text,
                    )
                    if (step.sub != null) Text(step.sub, style = Type.sub, color = colors.muted)
                }
            }
        }
    }
}

@Composable
private fun StepMark(state: StepState) {
    val colors = Csq.colors
    val (ground, ink) = when (state) {
        StepState.Done -> colors.okSoft to colors.ok
        StepState.Active -> colors.accent to colors.onAccent
        StepState.Pending -> colors.raised to colors.faint
        StepState.Failed -> colors.dangerSoft to colors.danger
        StepState.Warn -> colors.warnSoft to colors.warn
    }
    val pending = state == StepState.Pending
    Box(
        Modifier.size(22.dp).background(ground, CircleShape)
            .then(if (pending) Modifier.border(1.dp, colors.line, CircleShape) else Modifier),
        contentAlignment = Alignment.Center,
    ) {
        when (state) {
            StepState.Done -> Icon(Icons.check, null, Modifier.size(16.dp), tint = ink)
            StepState.Failed -> Icon(Icons.close, null, Modifier.size(16.dp), tint = ink)
            StepState.Warn -> Icon(Icons.warning, null, Modifier.size(16.dp), tint = ink)
            // the one moving thing on the screen: the step that runs
            StepState.Active -> Loader(16.dp, ink)
            StepState.Pending -> Unit
        }
    }
}

/** How far a run is, [fraction] of 1. */
@Composable
internal fun Prog(fraction: Float, modifier: Modifier = Modifier) {
    val done = fraction.coerceIn(0f, 1f)
    Box(
        modifier.fillMaxWidth().height(6.dp).clip(RoundedCornerShape(3.dp)).background(Csq.colors.raised)
            .semantics { progressBarRangeInfo = ProgressBarRangeInfo(done, 0f..1f) },
    ) {
        Box(Modifier.fillMaxHeight().fillMaxWidth(done).background(Csq.colors.accent, RoundedCornerShape(3.dp)))
    }
}

internal enum class TermKind { Plain, Muted, Ok, Error, Warn, Info }

/** The terminal's ground for a log: «Логи», an install's live log. The lines are [TermLine]s. */
@Composable
internal fun Term(modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) {
    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(Shape.context)
            .background(Ink.termBg)
            .border(1.dp, Csq.colors.line, Shape.context)
            .padding(horizontal = 14.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(5.dp),
        content = content,
    )
}

/** One line of a [Term]: when, what, and how many times in a row it came. */
@Composable
internal fun TermLine(text: String, modifier: Modifier = Modifier, kind: TermKind = TermKind.Plain, time: String? = null, repeats: Int = 1) {
    val ink = when (kind) {
        TermKind.Plain -> Ink.termText
        TermKind.Muted -> Ink.termMuted
        TermKind.Ok -> Ink.termOk
        TermKind.Error -> Ink.termError
        TermKind.Warn -> Ink.termWarn
        TermKind.Info -> Ink.termInfo
    }
    Row(modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        if (time != null) Text(time, style = Type.term, color = Ink.termMuted)
        Text(text, style = Type.term, color = ink, modifier = Modifier.weight(1f))
        if (repeats > 1) {
            Text(
                "×$repeats", style = Type.tag, color = Ink.termCount,
                modifier = Modifier.background(Ink.termCountBg, RoundedCornerShape(8.dp)).padding(horizontal = 6.dp),
            )
        }
    }
}

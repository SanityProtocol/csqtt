package com.csqtt.client.ui.components

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.csqtt.client.ui.design.Csq
import com.csqtt.client.ui.design.Icons
import com.csqtt.client.ui.design.Shape
import com.csqtt.client.ui.design.Type

/**
 * The loader, turning: something is being done right now. One turn in 900 ms, at one speed — the one piece every
 * control that is busy draws (a button, an icon button, a check's running step, a subnet being measured), so that
 * none of them shows it standing still (the operator, 2026-12-01: «now it is not circling»). The turn is read where
 * the icon is drawn, so a frame of it composes nothing again.
 */
@Composable
internal fun Loader(size: Dp, tint: Color, modifier: Modifier = Modifier) {
    val turn = rememberInfiniteTransition(label = "loader").animateFloat(
        0f, 360f, infiniteRepeatable(tween(LOADER_TURN_MS, easing = LinearEasing)), label = "turn",
    )
    Icon(
        Icons.loader, contentDescription = null, tint = tint,
        modifier = modifier.size(size).graphicsLayer { rotationZ = turn.value }.testTag(LOADER_TAG),
    )
}

/** One turn of the [Loader]. */
internal const val LOADER_TURN_MS = 900

/** The [Loader] on screen, for a device test that looks whether it turns. */
internal const val LOADER_TAG = "loader"

/** [Danger] is an action that removes, among others; [Destroy] is the one button of a dialog that confirms the removal. */
internal enum class BtnKind { Plain, Primary, Tonal, Danger, Destroy }

/**
 * A pill button. One primary per surface; [small] for a card's own actions, drawn at 36 dp: Compose widens a smaller
 * target's touch area to 48 dp by itself, so the rows stay as tight as they are drawn. [busy]: what the button starts
 * is being done — the [Loader] turns in its icon's place; whether it can be tapped meanwhile is [enabled]'s to say.
 */
@Composable
internal fun Btn(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    kind: BtnKind = BtnKind.Plain,
    small: Boolean = false,
    enabled: Boolean = true,
    icon: ImageVector? = null,
    busy: Boolean = false,
    /** What a tap does, for TalkBack, where the word does not say it (a button that leaves the app). */
    onClickLabel: String? = null,
) {
    val colors = Csq.colors
    val ground = when (kind) {
        BtnKind.Primary -> colors.accent
        BtnKind.Tonal -> colors.accentSoft
        BtnKind.Destroy -> colors.danger
        BtnKind.Plain, BtnKind.Danger -> colors.surface
    }
    val ink = when (kind) {
        BtnKind.Primary -> colors.onAccent
        BtnKind.Tonal -> colors.accentText
        BtnKind.Danger -> colors.danger
        BtnKind.Destroy -> colors.onDanger
        BtnKind.Plain -> colors.text
    }
    val edge = when (kind) {
        BtnKind.Primary, BtnKind.Tonal, BtnKind.Destroy -> Color.Transparent
        BtnKind.Plain, BtnKind.Danger -> colors.line
    }
    Row(
        modifier = modifier
            .alpha(if (enabled) 1f else 0.5f)
            // an icon with no word (the account rows' paste and «Перенести»): the width it had with its gap for a word, the
            // icon in the middle (csqtt 2.6.1 item 3)
            .defaultMinSize(minWidth = if (text.isNotEmpty()) Dp.Unspecified else if (small) 50.dp else 58.dp, minHeight = if (small) 36.dp else 48.dp)
            .clip(Shape.pill)
            .background(ground)
            .border(1.dp, edge, Shape.pill)
            .clickable(enabled = enabled, role = Role.Button, onClickLabel = onClickLabel, onClick = onClick)
            .padding(horizontal = if (small) 12.dp else 16.dp, vertical = 6.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // 18 dp high, as wide as the glyph is (a wider one: «Перенести»'s phone and arrow)
        if (busy) Loader(18.dp, ink)
        else if (icon != null) Icon(icon, contentDescription = null, modifier = Modifier.size(18.dp * (icon.viewportWidth / icon.viewportHeight), 18.dp), tint = ink)
        if (text.isNotEmpty()) {
            Text(
                text, style = if (small) Type.buttonSmall else Type.button, color = ink, textAlign = TextAlign.Center,
                maxLines = 2, overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

/** A text action: «Отмена» beside a dialog's button, «Подробнее» on a card. */
@Composable
internal fun TextBtn(text: String, onClick: () -> Unit, modifier: Modifier = Modifier, danger: Boolean = false) {
    Text(
        text, style = Type.button, color = if (danger) Csq.colors.danger else Csq.colors.accentText, maxLines = 1,
        // a label too long for its place ends in «…»: it is not cut mid-word with nothing to say so
        overflow = TextOverflow.Ellipsis,
        modifier = modifier
            .clip(Shape.pill)
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 10.dp),
    )
}

/**
 * An icon alone always says what it does: [description] is read by TalkBack. [outlined] is the icon beside a row of
 * buttons, drawn as one of them (an instance's «ещё»). [glyph] draws the icon at another size in the same target: a
 * row's actions at the size of the row's own marks. [busy]: what the icon starts is being done — the [Loader] turns in
 * its place.
 */
@Composable
internal fun IconBtn(
    icon: ImageVector,
    description: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    small: Boolean = false,
    outlined: Boolean = false,
    tint: Color = Csq.colors.text,
    glyph: Dp = if (small) 18.dp else 22.dp,
    busy: Boolean = false,
    /** False: drawn faded, and a tap does nothing (TalkBack says it is unavailable). */
    enabled: Boolean = true,
) {
    val frame = when {
        outlined -> Modifier.size(44.dp, 40.dp).clip(Shape.pill).border(1.dp, Csq.colors.line, Shape.pill)
        else -> Modifier.minimumInteractiveComponentSize().size(if (small) 36.dp else 44.dp).clip(CircleShape)
    }
    Box(
        modifier = modifier
            .then(frame)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .semantics { contentDescription = description },
        contentAlignment = Alignment.Center,
    ) {
        val ink = if (enabled) tint else tint.copy(alpha = DISABLED_ALPHA)
        if (busy) Loader(glyph, ink) else Icon(icon, contentDescription = null, modifier = Modifier.size(glyph), tint = ink)
    }
}

/** How much of its colour a control that cannot be used keeps. */
private const val DISABLED_ALPHA = 0.38f

package com.csqtt.client.ui.share

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.csqtt.client.R
import com.csqtt.client.ShareLook
import com.csqtt.client.ShareManager
import com.csqtt.client.ShareNews
import com.csqtt.client.ShareState
import com.csqtt.client.Tap
import com.csqtt.client.TunnelManager
import com.csqtt.client.connectionVisuals
import com.csqtt.client.shareLook
import com.csqtt.client.ui.components.LOADER_TURN_MS
import com.csqtt.client.ui.design.Csq
import com.csqtt.client.ui.design.Icons
import com.csqtt.client.ui.design.Shape
import com.csqtt.client.ui.design.Type
import com.csqtt.client.ui.design.pluralText
import com.csqtt.client.ui.home.HomeStart
import com.csqtt.client.ui.shell.LocalNav
import com.csqtt.client.ui.shell.NavModel
import com.csqtt.client.ui.shell.Routes
import com.csqtt.client.ui.shell.STOP_WAIT_MS
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** The set-up from its beginning; not [anew]: on what a start has just ended with. */
internal fun openShareSetup(nav: NavModel, anew: Boolean = true) {
    if (anew) ShareManager.forgetTrial()
    nav.open(Routes.shareSetup())
}

/**
 * «Раздать VPN» on «Главная», under the gear, in both layouts (the operator, 2026-12-23): a tap switches the sharing on and
 * off, a long one opens its sheet. [start] is the C's own start: a sharing asked for with the VPN off switches that on first.
 */
@Composable
internal fun HomeShareIcon(start: HomeStart, modifier: Modifier = Modifier) {
    val nav = LocalNav.current
    val state by ShareManager.state.collectAsStateWithLifecycle()
    val outside by ShareNews.outside.collectAsStateWithLifecycle(initialValue = false)
    val asked by ShareNews.ask.collectAsStateWithLifecycle()
    val start by rememberUpdatedState(start)

    fun begin() {
        TunnelManager.scope.launch(Dispatchers.Main) {
            if (ShareManager.missing() != null) return@launch openShareSetup(nav)
            // the C starts nothing until a stop under way is over
            withTimeoutOrNull(STOP_WAIT_MS) {
                TunnelManager.stopping.first { !it }
                TunnelManager.cooldownActive.first { !it }
            } ?: return@launch
            when (connectionVisuals(TunnelManager.currentConnectionState(), TunnelManager.cooldownActive.value, configurationValid = start.blocker == null).tap) {
                Tap.Start, Tap.Resume, Tap.Captcha -> {
                    start.tap()
                    // the C has said what is missing: there is no VPN to share
                    if (start.blocker != null) return@launch
                }
                Tap.Stop, Tap.Nothing -> Unit
            }
            ShareManager.on()
        }
    }

    LaunchedEffect(asked, start.loaded) {
        if (asked && start.loaded && ShareNews.ask.compareAndSet(expect = true, update = false)) begin()
    }
    ShareIcon(
        shareLook(state, outside),
        onTap = {
            when (val now = ShareManager.state.value) {
                is ShareState.Off -> if (start.loaded) begin()
                is ShareState.On, ShareState.Starting, ShareState.ByHand -> ShareManager.off()
                ShareState.Stopping -> Unit
                is ShareState.Lost -> nav.open(Routes.shareAsk(if (now.past) ShareAsk.PAST else ShareAsk.LEFT))
            }
        },
        onLong = {
            TunnelManager.scope.launch(Dispatchers.Main) {
                val now = ShareManager.state.value
                when {
                    now is ShareState.Lost -> nav.open(Routes.shareAsk(if (now.past) ShareAsk.PAST else ShareAsk.LEFT))
                    now is ShareState.Off && ShareManager.missing() != null -> openShareSetup(nav)
                    else -> nav.open(Routes.share())
                }
            }
        },
        modifier = modifier,
    )
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun ShareIcon(look: ShareLook, onTap: () -> Unit, onLong: () -> Unit, modifier: Modifier = Modifier) {
    val colors = Csq.colors
    val title = stringResource(R.string.share_title)
    val says = when (look) {
        ShareLook.Off -> stringResource(R.string.share_state_off)
        ShareLook.Turning -> stringResource(R.string.share_state_turning)
        ShareLook.Outside -> stringResource(R.string.share_outside)
        ShareLook.Left -> stringResource(R.string.share_left_title)
        is ShareLook.On -> sharedLine(look.devices)
    }
    val (ground, ink) = when (look) {
        ShareLook.Off -> Color.Transparent to colors.text
        ShareLook.Turning -> Color.Transparent to colors.accentText
        ShareLook.Outside -> colors.warnSoft to colors.warn
        is ShareLook.On, ShareLook.Left -> colors.accentSoft to colors.accentText
    }
    Box(modifier.minimumInteractiveComponentSize()) {
        Box(
            Modifier.size(44.dp).clip(CircleShape).background(ground)
                .combinedClickable(
                    role = Role.Button,
                    onClickLabel = stringResource(
                        when (look) {
                            is ShareLook.On, ShareLook.Turning -> R.string.share_stop
                            ShareLook.Left -> R.string.share_details
                            ShareLook.Off, ShareLook.Outside -> R.string.share_title
                        },
                    ),
                    onLongClickLabel = stringResource(R.string.share_details),
                    onLongClick = onLong, onClick = onTap,
                )
                .semantics {
                    contentDescription = title
                    stateDescription = says
                },
            contentAlignment = Alignment.Center,
        ) {
            if (look == ShareLook.Turning) Turn(colors.accent)
            Icon(Icons.hotspot, contentDescription = null, modifier = Modifier.size(22.dp), tint = ink)
        }
        // beside the clipped circle; the description has the number already
        if (look is ShareLook.On && look.devices > 0) {
            Text(
                look.devices.toString(), style = Type.badge, color = colors.accentText, textAlign = TextAlign.Center,
                modifier = Modifier.align(Alignment.TopEnd).offset(x = 4.dp, y = (-3).dp).clearAndSetSemantics {}
                    .defaultMinSize(minWidth = 20.dp, minHeight = 20.dp).background(colors.surface, Shape.pill)
                    .border(1.5.dp, colors.accent, Shape.pill).padding(horizontal = 5.dp, vertical = 1.dp),
            )
        }
    }
}

@Composable
internal fun sharedLine(devices: Int): String =
    if (devices == 0) stringResource(R.string.share_state_on_nobody) else pluralText(R.plurals.share_state_on, devices)

/** Half a ring that goes round, as fast as the app's loader. */
@Composable
internal fun Turn(color: Color, modifier: Modifier = Modifier.size(38.dp)) {
    val turn = rememberInfiniteTransition(label = "share").animateFloat(
        0f, 360f, infiniteRepeatable(tween(LOADER_TURN_MS, easing = LinearEasing)), label = "turn",
    )
    Box(
        modifier.graphicsLayer { rotationZ = turn.value }.drawBehind {
            val wide = 2.dp.toPx()
            drawArc(
                color, startAngle = 135f, sweepAngle = 180f, useCenter = false, topLeft = Offset(wide / 2, wide / 2),
                size = Size(size.width - wide, size.height - wide), style = Stroke(wide, cap = StrokeCap.Round),
            )
        },
    )
}

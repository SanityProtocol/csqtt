package com.csqtt.client.ui.share

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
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
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.csqtt.client.CableLook
import com.csqtt.client.R
import com.csqtt.client.ShareLook
import com.csqtt.client.ShareManager
import com.csqtt.client.ShareNews
import com.csqtt.client.ShareState
import com.csqtt.client.Tap
import com.csqtt.client.TunnelManager
import com.csqtt.client.connectionVisuals
import com.csqtt.client.shareLook
import com.csqtt.client.ui.components.CountPill
import com.csqtt.client.ui.components.LOADER_TURN_MS
import com.csqtt.client.ui.design.Csq
import com.csqtt.client.ui.design.Icons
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
    val cable by ShareManager.cableLook.collectAsStateWithLifecycle(initialValue = CableLook.Off)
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
    Beside(modifier, cable, onCable = { nav.open(Routes.share()) }) { ShareIcon(
        shareLook(state, outside),
        onTap = {
            when (ShareManager.state.value) {
                is ShareState.Off -> if (start.loaded) begin()
                is ShareState.On, ShareState.Starting, is ShareState.ByHand -> ShareManager.off()
                ShareState.Stopping -> Unit
                is ShareState.Lost -> nav.open(Routes.shareAsk(ShareAsk.PAST))
            }
        },
        onLong = {
            TunnelManager.scope.launch(Dispatchers.Main) {
                val now = ShareManager.state.value
                when {
                    now is ShareState.Lost -> nav.open(Routes.shareAsk(ShareAsk.PAST))
                    now is ShareState.Off && ShareManager.missing() != null -> openShareSetup(nav)
                    else -> nav.open(Routes.share())
                }
            }
        },
    ) }
}

/** The computer at the cable beside the hotspot while the phone shares over it (the operator, 2027-01-01): each with its own state. */
@Composable
private fun Beside(modifier: Modifier, cable: CableLook, onCable: () -> Unit, hotspot: @Composable () -> Unit) {
    val computer: @Composable () -> Unit = { if (cable != CableLook.Off) CableIcon(cable, onCable) }
    // on its side the phone has room for one beside the card
    if (LocalConfiguration.current.run { screenWidthDp > screenHeightDp }) Column(modifier) { hotspot(); computer() }
    else Row(modifier) { computer(); hotspot() }
}

@Composable
internal fun CableIcon(look: CableLook, onTap: () -> Unit, modifier: Modifier = Modifier) {
    val colors = Csq.colors
    val (ground, ink) = when (look) {
        CableLook.Off, CableLook.Plain -> Color.Transparent to colors.text
        CableLook.Coming -> Color.Transparent to colors.accentText
        CableLook.Past -> colors.warnSoft to colors.warn
        CableLook.Vpn -> colors.accentSoft to colors.accentText
    }
    IconFace(Icons.computer, stringResource(R.string.share_cable_row), stringResource(cableSays(look)), ground, ink, look == CableLook.Coming, modifier) {
        Modifier.clickable(role = Role.Button, onClickLabel = stringResource(R.string.share_details), onClick = onTap)
    }
}

/** What both icons are drawn with. */
@Composable
private fun IconFace(
    icon: ImageVector, title: String, says: String, ground: Color, ink: Color, turning: Boolean, modifier: Modifier = Modifier,
    badge: @Composable BoxScope.() -> Unit = {}, act: @Composable () -> Modifier,
) {
    Box(modifier.minimumInteractiveComponentSize()) {
        Box(
            Modifier.size(44.dp).clip(CircleShape).background(ground).then(act())
                .semantics {
                    contentDescription = title
                    stateDescription = says
                },
            contentAlignment = Alignment.Center,
        ) {
            if (turning) Turn(Csq.colors.accent)
            Icon(icon, contentDescription = null, modifier = Modifier.size(22.dp), tint = ink)
        }
        badge()
    }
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
        is ShareLook.On -> sharedLine(look.devices)
    }
    val (ground, ink) = when (look) {
        ShareLook.Off -> Color.Transparent to colors.text
        ShareLook.Turning -> Color.Transparent to colors.accentText
        ShareLook.Outside -> colors.warnSoft to colors.warn
        is ShareLook.On -> colors.accentSoft to colors.accentText
    }
    IconFace(
        Icons.hotspot, title, says, ground, ink, look == ShareLook.Turning, modifier,
        badge = {
            // beside the clipped circle; the description has the number already
            if (look is ShareLook.On && look.devices != null && look.devices > 0) {
                CountPill(
                    look.devices.toString(), ink = colors.accentText, ground = colors.surface, least = 20.dp, edge = colors.accent,
                    modifier = Modifier.align(Alignment.TopEnd).offset(x = 4.dp, y = (-3).dp).clearAndSetSemantics {},
                )
            }
        },
    ) {
        Modifier.combinedClickable(
            role = Role.Button,
            onClickLabel = stringResource(
                when (look) {
                    is ShareLook.On, ShareLook.Turning -> R.string.share_stop
                    ShareLook.Off, ShareLook.Outside -> R.string.share_title
                },
            ),
            onLongClickLabel = stringResource(R.string.share_details),
            onLongClick = onLong, onClick = onTap,
        )
    }
}

@Composable
internal fun sharedLine(devices: Int?): String = when (devices) {
    null -> stringResource(R.string.share_state_on)
    0 -> stringResource(R.string.share_state_on_nobody)
    else -> pluralText(R.plurals.share_state_on, devices)
}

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

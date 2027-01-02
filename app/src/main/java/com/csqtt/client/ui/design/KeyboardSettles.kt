package com.csqtt.client.ui.design

import android.os.Build
import android.view.View
import android.view.WindowInsets as SystemInsets
import android.view.WindowInsetsAnimation
import androidx.annotation.RequiresApi
import androidx.annotation.VisibleForTesting
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.imeAnimationTarget
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest

/** How long the keyboard's height may stand short of where Android says it goes: its motion moves it with every frame. */
private const val STANDS_STILL_MS = 600L

/** Set by KeyboardSettlesTest only: told of every height that had to be settled. */
@VisibleForTesting
internal var keyboardProbe: (() -> Unit)? = null

/**
 * A page lifted over the keyboard comes down with it on every system. While the keyboard moves, Compose takes its height
 * from the motion alone and the final one from the motion's end; where a system never says the end, says it of a motion
 * with no length, or ends another bar's motion first, the old height stays and the page stays cut. Here the height that
 * stands still away from its target is settled. One per window whose content is lifted over the keyboard; it does
 * nothing while the two agree, so nothing where the end comes as it should.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun KeyboardSettles() {
    val view = LocalView.current
    val density = LocalDensity.current
    val height = WindowInsets.ime
    val target = WindowInsets.imeAnimationTarget
    LaunchedEffect(view, density, height, target) {
        snapshotFlow { height.getBottom(density) to target.getBottom(density) }.collectLatest { (now, goes) ->
            if (now == goes) return@collectLatest
            delay(STANDS_STILL_MS)
            settle(view)
        }
    }
}

private fun settle(view: View) {
    keyboardProbe?.invoke()
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) endMotion(view)
    // with no motion under way the system's own answer is taken as it is
    view.requestApplyInsets()
}

/** Compose counts the keyboard's motion as over at any end it is told of. Before Android 11 it ends its own. */
@RequiresApi(Build.VERSION_CODES.R)
private fun endMotion(view: View) = view.dispatchWindowInsetsAnimationEnd(WindowInsetsAnimation(SystemInsets.Type.ime(), null, 1))

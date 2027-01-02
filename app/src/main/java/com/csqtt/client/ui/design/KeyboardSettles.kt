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

/** How long the keyboard's height may wait for its motion to begin once Android has said where it goes. */
private const val WAITS_MS = 600L

/** Set by KeyboardSettlesTest only: told of every height that had to be settled. */
@VisibleForTesting
internal var keyboardProbe: (() -> Unit)? = null

/**
 * A page lifted over the keyboard goes where the keyboard went though its motion was never told. While a motion is under
 * way Compose takes the height from its frames and the final one from its end; where a system says no frame and no end, or
 * the end of a motion with no length, the old height stays and the page stays cut at it. Here a height that has not moved
 * at all since its target changed is settled. One that has moved is left alone: Back held half way keeps the keyboard
 * between the two for as long as the finger does, or up again if it turns back. One per window in which something is typed
 * and which Compose lifts over the keyboard; a dialog is resized by the system.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun KeyboardSettles() {
    val view = LocalView.current
    val density = LocalDensity.current
    val height = WindowInsets.ime
    val target = WindowInsets.imeAnimationTarget
    LaunchedEffect(view, density, height, target) {
        var seen = height.getBottom(density)
        var aim = target.getBottom(density)
        var moved = false
        snapshotFlow { height.getBottom(density) to target.getBottom(density) }.collectLatest { (now, goes) ->
            if (goes != aim) {
                aim = goes
                moved = now != seen
            } else if (now != seen) moved = true
            seen = now
            if (now == goes || moved) return@collectLatest
            delay(WAITS_MS)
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

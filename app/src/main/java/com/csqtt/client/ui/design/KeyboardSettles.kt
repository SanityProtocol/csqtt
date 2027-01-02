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
import androidx.compose.runtime.DisposableEffect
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
 * A page lifted over the keyboard goes where the keyboard went though its motion was not told in full. While a motion is
 * under way Compose takes the height from its frames and the final one from its end, but only from the end of a motion
 * with a length. A closing by Back has none (-1 ms), and Android 17 can stop telling a window its frames: the old height
 * stays and the page stays cut at it. So the height is settled as soon as the system says the end and Compose has not taken it, and
 * where no end comes, when it has not moved at all since its target changed. One that has moved and whose end is not said
 * is left alone: Back held half way keeps the keyboard between the two for as long as the finger does, or up again if it
 * turns back. One per window in which something is typed and which Compose lifts over the keyboard; a dialog is resized by
 * the system.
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
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) DisposableEffect(view, density, height, target) {
        val window = view.rootView
        window.setWindowInsetsAnimationCallback(MotionEnds(view) { height.getBottom(density) != target.getBottom(density) })
        onDispose { window.setWindowInsetsAnimationCallback(null) }
    }
}

/** Hears the keyboard's motions at the window's root, where nobody else listens, and settles what an end has left [behind]. */
@RequiresApi(Build.VERSION_CODES.R)
private class MotionEnds(private val view: View, private val behind: () -> Boolean) :
    WindowInsetsAnimation.Callback(DISPATCH_MODE_CONTINUE_ON_SUBTREE) {
    private var last: WindowInsetsAnimation? = null

    override fun onPrepare(animation: WindowInsetsAnimation) {
        if (animation.typeMask and SystemInsets.Type.ime() != 0) last = animation
    }

    override fun onProgress(insets: SystemInsets, running: List<WindowInsetsAnimation>): SystemInsets = insets

    override fun onEnd(animation: WindowInsetsAnimation) {
        if (animation !== last) return
        // the root hears it first: Compose takes it now, and a motion that follows at once is prepared before this runs
        view.post { if (animation === last && behind()) settle(view) }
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

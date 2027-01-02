package com.csqtt.client.ui.components

import android.view.WindowManager
import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.VectorConverter
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.PressInteraction
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.SheetValue
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.input.pointer.PointerEvent
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerInputScope
import androidx.compose.ui.input.pointer.SuspendingPointerInputModifierNode
import androidx.compose.ui.input.pointer.changedToUp
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChangeIgnoreConsumed
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.input.pointer.util.addPointerInputChange
import androidx.compose.ui.node.DelegatingNode
import androidx.compose.ui.node.ModifierNodeElement
import androidx.compose.ui.node.PointerInputModifierNode
import androidx.compose.ui.platform.InspectorInfo
import androidx.compose.ui.platform.LocalAccessibilityManager
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.dismiss
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.Velocity
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import androidx.core.view.WindowCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.csqtt.client.Messages
import com.csqtt.client.ui.shell.LocalOwners
import com.csqtt.client.R
import com.csqtt.client.ui.design.Csq
import com.csqtt.client.ui.design.Icons
import com.csqtt.client.ui.design.Ink
import com.csqtt.client.ui.design.KeyboardSettles
import com.csqtt.client.ui.design.Shape
import com.csqtt.client.ui.design.Type
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * What the shell docks on the foot of every sheet: a sheet covers the tab bar, and what is docked on that — the apply
 * bar — must be seen where a change is made.
 */
internal val LocalSheetFoot = compositionLocalOf<(@Composable () -> Unit)?> { null }

/**
 * What a sheet's content asks of Back, ✕, a pull down and the scrim before the sheet goes ([SheetStepBack]): a step back
 * inside the sheet, while it has one.
 */
internal class SheetSteps {
    var back: (() -> Unit)? by mutableStateOf(null)

    /** Takes the content's step back, if it has one: true = taken, and the sheet stays. */
    fun take(): Boolean = back?.let { it(); true } ?: false
}

private val LocalSheetSteps = staticCompositionLocalOf<SheetSteps?> { null }

/** How far a pull down goes before it is a step back: past the touch slop, short of the sheet's own 56 dp to hide. */
private val PULL = 40.dp

/**
 * A pull down that takes [steps]' step back: a drag on what it is on, or a list in it pulled down past its top (the
 * list's own scroll first). The pull moves nothing, and the step is taken when the finger lets go, as the sheet's own
 * drag hides it then: taken halfway, the step would end the pull's hold and hand the rest of the same gesture to the
 * sheet's own drag.
 */
@Composable
private fun pullDownTakes(steps: SheetSteps): Modifier {
    val pull = with(LocalDensity.current) { PULL.toPx() }
    return remember(steps, pull) {
        var pulled = 0f
        fun release() {
            if (pulled > pull) steps.take()
            pulled = 0f
        }
        val list = object : NestedScrollConnection {
            override fun onPostScroll(consumed: Offset, available: Offset, source: NestedScrollSource): Offset {
                if (source != NestedScrollSource.UserInput || available.y <= 0f) return Offset.Zero
                pulled += available.y
                return available
            }

            // a list's drag ends in a fling, of any speed
            override suspend fun onPreFling(available: Velocity): Velocity {
                release()
                return Velocity.Zero
            }
        }
        Modifier.nestedScroll(list).pointerInput(Unit) {
            detectVerticalDragGestures(onDragEnd = { release() }, onDragCancel = { pulled = 0f }) { _, dy ->
                pulled = (pulled + dy).coerceAtLeast(0f)
            }
        }
    }
}

/**
 * In a [Sheet]'s content: while [enabled], Back, the sheet's ✕, a pull down and a tap on the scrim call [onBack] and leave
 * the sheet open — a step back inside it first (a search put away), the sheet's close on the next.
 */
@Composable
internal fun SheetStepBack(enabled: Boolean, onBack: () -> Unit) {
    val steps = LocalSheetSteps.current ?: return
    val step by rememberUpdatedState(onBack)
    DisposableEffect(steps, enabled) {
        val mine = { step() }
        if (enabled) steps.back = mine
        onDispose { if (steps.back === mine) steps.back = null }
    }
}

/**
 * A sheet from the bottom edge: a list to pick from, a form. Back, the scrim, a drag down and ✕ all call [onDismiss] —
 * after the content's step back while it has one ([SheetStepBack]): then a drag down is a pull that takes the step, and
 * the sheet does not move.
 * A sheet is a window over the activity's, where the app's short messages are drawn: with [messages] given, the sheet
 * on top shows them itself, at its foot (an «Отменить» must be within reach of the list it undoes). Under its content
 * it carries the shell's foot ([LocalSheetFoot]).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun Sheet(
    onDismiss: () -> Unit,
    title: String? = null,
    subtitle: String? = null,
    // the shell's own by default (P3 B6b-2, the review's F2): a message raised while any sheet is open — «Обновление
    // отложено…», «Неверная ссылка CSQTT» — is seen at the sheet's foot, not under its window
    messages: Messages? = LocalOwners.current.messages,
    /** The content holds a lazy list that scrolls by itself, given the room the sheet has left (weight it). */
    lazy: Boolean = false,
    content: @Composable ColumnScope.() -> Unit,
) {
    val colors = Csq.colors
    val steps = remember { SheetSteps() }
    // while the content has a step back the sheet does not move — its own drag is off, on its edges and its foot too — and
    // a pull takes the step: the sheet's drag ends in a fling that hides it without asking its state (M3 1.5)
    val stepping = steps.back != null
    val pull = if (stepping) pullDownTakes(steps) else Modifier
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        // a tap on the scrim or on the handle asks here before the sheet goes (M3 1.5: its hide asks its state)
        sheetState = rememberModalBottomSheetState(
            skipPartiallyExpanded = true,
            confirmValueChange = remember(steps) { { value -> value != SheetValue.Hidden || !steps.take() } },
        ),
        sheetGesturesEnabled = !stepping,
        shape = Shape.sheet,
        containerColor = colors.surface,
        contentColor = colors.text,
        tonalElevation = 0.dp,
        scrimColor = colors.scrim,
        // the handle is M3's tap to close too: as wide as the sheet only while a pull on it takes the step (the review's F1)
        dragHandle = {
            Box(if (stepping) Modifier.fillMaxWidth().then(pull) else Modifier, contentAlignment = Alignment.Center) {
                Box(Modifier.padding(top = 8.dp, bottom = 4.dp).size(36.dp, 4.dp).background(colors.line, RoundedCornerShape(2.dp)))
            }
        },
    ) {
        KeyboardSettles()
        // Back, on top of the sheet's own in its window: M3's would scale the sheet down with the gesture as a close and
        // leave it so when its hide is refused (the review's F2)
        BackHandler(enabled = stepping) { steps.take() }
        val foot = LocalSheetFoot.current
        // the content takes what room it needs, and scrolls in what is left over the foot
        Box(Modifier.weight(1f, fill = false).then(pull), contentAlignment = Alignment.BottomCenter) {
            Column(
                Modifier.fillMaxWidth().then(if (lazy) Modifier else Modifier.verticalScroll(rememberScrollState()))
                    .padding(start = 16.dp, end = 16.dp, bottom = 24.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                if (title != null) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(title, style = Type.dialogTitle, color = colors.text, modifier = Modifier.semantics { heading() })
                            if (subtitle != null) Text(subtitle, style = Type.sub, color = colors.muted)
                        }
                        IconBtn(Icons.close, stringResource(R.string.action_close), { if (!steps.take()) onDismiss() }, small = true)
                    }
                }
                CompositionLocalProvider(LocalSheetSteps provides steps) { content() }
            }
            if (messages != null) MessageHost(messages, Modifier.padding(bottom = 16.dp))
        }
        foot?.invoke()
    }
}

/** The screen height from which a dialog's answers stay in sight while its text scrolls. */
private const val ANSWERS_IN_SIGHT_FROM_DP = 480

/**
 * A question in the middle of the screen. Its [actions] end the row on the right: «Отмена», then the one that acts;
 * where they do not fit side by side they go one under the other. They stay in sight — only what is over them scrolls — on a
 * screen tall enough for that (a phone held upright). A question that would be lost with its dialog is not
 * closed by a tap beside it ([dismissOnOutside] false); Back and «Отмена» still close it.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun DialogFrame(
    title: String,
    onDismiss: () -> Unit,
    subtitle: String? = null,
    dismissOnOutside: Boolean = true,
    actions: (@Composable RowScope.() -> Unit)? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    val colors = Csq.colors
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false, dismissOnClickOutside = dismissOnOutside),
    ) {
        // the window dims what is behind it by the theme's scrim, not by the platform's default
        val window = (LocalView.current.parent as? DialogWindowProvider)?.window
        val dim = colors.scrim.alpha
        SideEffect { window?.setDimAmount(dim) }
        // on a phone held on its side the answers would leave a field no room over the keyboard: there the whole
        // dialog scrolls, answers and all, as it always did
        val answersInSight = LocalConfiguration.current.screenHeightDp >= ANSWERS_IN_SIGHT_FROM_DP
        Column(
            modifier = Modifier
                .padding(16.dp)
                .widthIn(max = 480.dp)
                .fillMaxWidth()
                .clip(Shape.dialog)
                .background(colors.surface)
                .border(1.dp, colors.line, Shape.dialog)
                .then(if (answersInSight) Modifier else Modifier.verticalScroll(rememberScrollState()))
                .padding(start = 18.dp, end = 18.dp, top = 20.dp, bottom = 16.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            // what a tall question says scrolls; its answers stay in sight under it (a narrow screen, a large font:
            // the button that acts was under the screen's edge, with nothing to say the dialog scrolls)
            Column(
                (if (answersInSight) Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()) else Modifier),
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                Column {
                    Text(title, style = Type.dialogTitle, color = colors.text, modifier = Modifier.semantics { heading() })
                    if (subtitle != null) Text(subtitle, style = Type.sub, color = colors.muted)
                }
                content()
            }
            if (actions != null) {
                FlowRow(
                    Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.End),
                    verticalArrangement = Arrangement.spacedBy(6.dp), itemVerticalAlignment = Alignment.CenterVertically,
                ) { actions() }
            }
        }
    }
}

/** [PageWindow]'s place for the page, for a test that measures it. */
internal const val PAGE_WINDOW_TAG = "page-window"

/**
 * Another site's page over the whole screen: the sign-ins to VK and to Dion (csqtt 2.6.1 item 8; the operator,
 * 2026-12-22: «make them both edge to edge»). Only the title and «Отмена» stand over it, so the page has the rest of the
 * screen to scroll in — Dion's stood in a box of 460 dp inside a dialog. Its fields stay above the keyboard.
 */
@Composable
internal fun PageWindow(title: String, onDismiss: () -> Unit, content: @Composable BoxScope.() -> Unit) {
    val colors = Csq.colors
    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
        val view = LocalView.current
        val window = (view.parent as? DialogWindowProvider)?.window
        KeyboardSettles()
        // the window's own ground is under the system's bars: their icons are drawn for it
        SideEffect {
            if (window != null) WindowCompat.getInsetsController(window, view).apply {
                isAppearanceLightStatusBars = !colors.isDark
                isAppearanceLightNavigationBars = !colors.isDark
            }
        }
        DisposableEffect(window) {
            val before = window?.attributes?.softInputMode
            window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
            onDispose { if (before != null) window.setSoftInputMode(before) }
        }
        Column(Modifier.fillMaxSize().background(colors.surface).windowInsetsPadding(WindowInsets.safeDrawing)) {
            Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(title, style = Type.dialogTitle, color = colors.text, modifier = Modifier.weight(1f).semantics { heading() })
                TextBtn(stringResource(R.string.action_cancel), onDismiss)
            }
            Box(Modifier.fillMaxWidth().weight(1f).testTag(PAGE_WINDOW_TAG), contentAlignment = Alignment.Center, content = content)
        }
    }
}

/**
 * A menu under its control: the theme's surface with an edge, so it stands off a sheet in the dark theme too. A menu
 * that marks the chosen one of its rows marks it with a check at the row's END, after its text, in every menu of the
 * app (the operator, 2026-12-01: «All the dropdown lists - the check mark must be aligned right - all screens»): its
 * `trailingIcon`, tagged [MENU_CHECK_TAG].
 */
@Composable
internal fun Menu(expanded: Boolean, onDismiss: () -> Unit, content: @Composable ColumnScope.() -> Unit) {
    val colors = Csq.colors
    DropdownMenu(
        expanded = expanded, onDismissRequest = onDismiss, shape = Shape.field, containerColor = colors.surface,
        border = BorderStroke(1.dp, colors.line), content = content,
    )
}

/** The check mark of a menu's chosen row, for a test that asks where it stands. */
internal const val MENU_CHECK_TAG = "menu-check"

/**
 * [ScreenFrame] for a long list (card p3-third-party: «Лицензии»'s 383 components): the same look, its rows composed only
 * as they come into view. [content]'s items stand with no gap between them, so that rows can make one card.
 */
@Composable
internal fun LazyScreenFrame(title: String, onBack: () -> Unit, modifier: Modifier = Modifier, content: LazyListScope.() -> Unit) {
    val colors = Csq.colors
    Box(modifier.fillMaxSize().background(colors.bg).windowInsetsPadding(WindowInsets.safeDrawing), contentAlignment = Alignment.TopCenter) {
        LazyColumn(Modifier.widthIn(max = 720.dp).fillMaxSize().padding(horizontal = 16.dp)) {
            item(key = "frame-back", contentType = "frame") {
                Box(Modifier.defaultMinSize(minHeight = 48.dp).padding(bottom = 10.dp), contentAlignment = Alignment.CenterStart) {
                    IconBtn(Icons.arrowLeft, stringResource(R.string.action_back), onBack)
                }
            }
            item(key = "frame-title", contentType = "frame") {
                Text(
                    title, style = Type.title, color = colors.text,
                    modifier = Modifier.padding(start = 4.dp, end = 4.dp, bottom = 10.dp).semantics { heading() },
                )
            }
            content()
        }
    }
}

/** A screen of its own over the tabs («Настройки»): the way back at the top, its title, and what it holds. */
@Composable
internal fun ScreenFrame(title: String, onBack: () -> Unit, modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) {
    val colors = Csq.colors
    Box(modifier.fillMaxSize().background(colors.bg).windowInsetsPadding(WindowInsets.safeDrawing), contentAlignment = Alignment.TopCenter) {
        Column(
            Modifier.widthIn(max = 720.dp).fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Box(Modifier.defaultMinSize(minHeight = 48.dp), contentAlignment = Alignment.CenterStart) {
                IconBtn(Icons.arrowLeft, stringResource(R.string.action_back), onBack)
            }
            Text(title, style = Type.title, color = colors.text, modifier = Modifier.padding(horizontal = 4.dp).semantics { heading() })
            content()
        }
    }
}

/**
 * How far, or how fast in a second, a message is drawn aside until it goes; how fast a finger draws it back, and is no finger
 * that only rolls as it is lifted; and the way over which a message fades.
 */
private val SwipeAway = 40.dp
private val FlingAway = 400.dp
private val DrawnBack = 100.dp
private val SwipeFade = 200.dp

/**
 * As [pointerInput], but what lies under it is touched too: a message stands over icons and rows for seconds, and a tap or a
 * hold on it is theirs, as if it were not there. They hear a touch before it in the main pass and after it in the initial one,
 * so what the message takes for itself it takes in the initial pass.
 */
private class SharedTouches(private val block: suspend PointerInputScope.() -> Unit) : ModifierNodeElement<SharedTouchesNode>() {
    override fun create() = SharedTouchesNode(block)
    override fun update(node: SharedTouchesNode) = Unit
    override fun InspectorInfo.inspectableProperties() { name = "sharedTouches" }

    // the first gesture is the message's for as long as it stands ([swipedAway] remembers it)
    override fun equals(other: Any?) = other is SharedTouches
    override fun hashCode() = 1
}

private class SharedTouchesNode(block: suspend PointerInputScope.() -> Unit) : DelegatingNode(), PointerInputModifierNode {
    private val touches = delegate(SuspendingPointerInputModifierNode(block))

    override fun onPointerEvent(pointerEvent: PointerEvent, pass: PointerEventPass, bounds: IntSize) = touches.onPointerEvent(pointerEvent, pass, bounds)
    override fun onCancelPointerInput() = touches.onCancelPointerInput()
    override fun sharePointerInputWithSiblings() = true
}

/**
 * Swiped left, right, up or down, a message goes (the operator, 2027-01-02): it follows the finger and fades on its way;
 * let go too early, or drawn back, it returns to its place. [onAway]: it is gone. TalkBack has the same as an action.
 */
@Composable
private fun Modifier.swipedAway(onAway: () -> Unit): Modifier {
    val away by rememberUpdatedState(onAway)
    val scope = rememberCoroutineScope()
    var at by remember { mutableStateOf(Offset.Zero) }
    // the finger is followed outside the offset: under a moving place its speed would be read wrong
    return then(SharedTouches {
        val speed = VelocityTracker()
        var glide: Job? = null
        fun glideTo(target: Offset) {
            glide = scope.launch { animate(Offset.VectorConverter, at, target, animationSpec = tween(150)) { now, _ -> at = now } }
        }
        fun letGo() {
            val (x, y) = speed.calculateVelocity()
            val far = at.getDistance()
            val onward = if (far > 0) (at.x * x + at.y * y) / far else 0f
            if (far >= SwipeAway.toPx() && onward > -DrawnBack.toPx() || onward >= FlingAway.toPx()) {
                glideTo(at * ((far + SwipeFade.toPx()) / far))
                glide?.invokeOnCompletion { away() }
            } else glideTo(Offset.Zero)
        }
        awaitEachGesture {
            val finger = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
            speed.addPointerInputChange(finger)
            var way = Offset.Zero
            // until the finger has moved past the slop the touch is not the message's, and nothing is taken
            var drawn = false
            var lifted = false
            try {
                while (!lifted) {
                    val change = awaitPointerEvent(PointerEventPass.Initial).changes.firstOrNull { it.id == finger.id } ?: break
                    lifted = change.changedToUp()
                    // a touch the system takes over, for its back gesture say, ends as a lift that is consumed already
                    if (!lifted && !change.pressed) break
                    speed.addPointerInputChange(change)
                    if (!lifted) {
                        val by = change.positionChangeIgnoreConsumed()
                        way += by
                        if (drawn) at += by
                        else if (way.getDistance() > viewConfiguration.touchSlop) {
                            drawn = true
                            glide?.cancel()
                            // what is past the slop counts: a quick flick has few moves
                            at += way * (1 - viewConfiguration.touchSlop / way.getDistance())
                        }
                    }
                    if (drawn) change.consume()
                }
            } finally {
                if (drawn) if (lifted) letGo() else glideTo(Offset.Zero)
            }
        }
    })
        // one with its text, as a screen reader stops at it; the button stays its own
        .semantics(mergeDescendants = true) { dismiss { away(); true } }
        .graphicsLayer {
            translationX = at.x
            translationY = at.y
            alpha = (1 - at.getDistance() / SwipeFade.toPx()).coerceIn(0f, 1f)
            // the shadow is drawn past the layer's edges, and a layer of its own picture would cut it
            compositingStrategy = CompositingStrategy.ModulateAlpha
        }
}

/**
 * A message's button, before what lies under the message ([SharedTouches]): the touch is taken at once, and a swipe that begins
 * on it takes it back. The click itself is a [clickable]'s, for a keyboard and a screen reader.
 */
@Composable
private fun Modifier.messageButton(onClick: () -> Unit): Modifier {
    val click by rememberUpdatedState(onClick)
    val look = remember { MutableInteractionSource() }
    return pointerInput(Unit) {
        awaitEachGesture {
            val down = awaitFirstDown(pass = PointerEventPass.Initial)
            down.consume()
            val press = PressInteraction.Press(down.position)
            look.tryEmit(press)
            val up = waitForUpOrCancellation(PointerEventPass.Initial)
            up?.consume()
            look.tryEmit(if (up != null) PressInteraction.Release(press) else PressInteraction.Cancel(press))
            if (up != null) click()
        }
    }.clickable(interactionSource = look, indication = LocalIndication.current, role = Role.Button) { click() }
}

/**
 * The app's short messages, over the tab bar, where a system toast would cover it. The message is the owner's
 * ([Messages]), so it is the same one on every tab; TalkBack reads it when it appears. It can be swiped away;
 * a tap or a hold on it is for what it lies on, except on its own button, whose end of the strip is the button's whole: beside
 * its word a finger would do what the hidden icon does.
 */
@Composable
internal fun MessageHost(messages: Messages, modifier: Modifier = Modifier) {
    val message by messages.current.collectAsStateWithLifecycle()
    val shown = message ?: return
    // the owner's clock: a message raised while no screen drew it has less time left, or none
    val left = remember(shown.id) { messages.remaining(shown) }
    // someone who asked the system for more time to read and to act gets it
    val accessibility = LocalAccessibilityManager.current
    LaunchedEffect(shown.id) {
        val asked = accessibility?.calculateRecommendedTimeoutMillis(left, containsText = true, containsControls = shown.action != null) ?: left
        delay(if (left > 0) maxOf(left, asked) else 0)
        messages.dismiss(shown.id)
    }
    if (left <= 0) return
    // each message its own: one that takes the place of a message drawn aside stands in its place
    key(shown.id) { Row(
        modifier = modifier
            .padding(horizontal = 12.dp)
            .widthIn(max = 560.dp)
            .fillMaxWidth()
            .swipedAway { messages.dismiss(shown.id) }
            .shadow(6.dp, Shape.message)
            .background(Ink.messageBg, Shape.message)
            .height(IntrinsicSize.Min)
            .semantics { liveRegion = LiveRegionMode.Polite },
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            shown.text, style = Type.message, color = Color.White,
            modifier = Modifier.weight(1f).padding(start = 16.dp, top = 12.dp, end = if (shown.action == null) 16.dp else 0.dp, bottom = 12.dp),
        )
        shown.action?.let { action ->
            Text(
                action, style = Type.messageAction, color = Ink.messageAction,
                modifier = Modifier.fillMaxHeight().messageButton { messages.act(shown.id) }
                    .padding(start = 12.dp, end = 16.dp).wrapContentHeight(),
            )
        }
    } }
}

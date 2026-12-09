package com.csqtt.client.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalAccessibilityManager
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.csqtt.client.Messages
import com.csqtt.client.R
import com.csqtt.client.ui.design.Csq
import com.csqtt.client.ui.design.Icons
import com.csqtt.client.ui.design.Ink
import com.csqtt.client.ui.design.Shape
import com.csqtt.client.ui.design.Type
import kotlinx.coroutines.delay

/**
 * What the shell docks on the foot of every sheet: a sheet covers the tab bar, and what is docked on that — the apply
 * bar — must be seen where a change is made.
 */
internal val LocalSheetFoot = compositionLocalOf<(@Composable () -> Unit)?> { null }

/**
 * A sheet from the bottom edge: a list to pick from, a form. Back, the scrim, a drag down and ✕ all call [onDismiss].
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
    messages: Messages? = null,
    /** The content holds a lazy list that scrolls by itself, given the room the sheet has left (weight it). */
    lazy: Boolean = false,
    content: @Composable ColumnScope.() -> Unit,
) {
    val colors = Csq.colors
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        shape = Shape.sheet,
        containerColor = colors.surface,
        contentColor = colors.text,
        tonalElevation = 0.dp,
        scrimColor = colors.scrim,
        dragHandle = {
            Box(Modifier.padding(top = 8.dp, bottom = 4.dp).size(36.dp, 4.dp).background(colors.line, RoundedCornerShape(2.dp)))
        },
    ) {
        val foot = LocalSheetFoot.current
        // the content takes what room it needs, and scrolls in what is left over the foot
        Box(Modifier.weight(1f, fill = false), contentAlignment = Alignment.BottomCenter) {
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
                        IconBtn(Icons.close, stringResource(R.string.action_close), onDismiss, small = true)
                    }
                }
                content()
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
 * The app's short messages, over the tab bar, where a system toast would cover it. The message is the owner's
 * ([Messages]), so it is the same one on every tab; TalkBack reads it when it appears.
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
    Row(
        modifier = modifier
            .padding(horizontal = 12.dp)
            .widthIn(max = 560.dp)
            .fillMaxWidth()
            .shadow(6.dp, Shape.message)
            .background(Ink.messageBg, Shape.message)
            .padding(horizontal = 16.dp, vertical = 12.dp)
            .semantics { liveRegion = LiveRegionMode.Polite },
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(shown.text, style = Type.message, color = Color.White, modifier = Modifier.weight(1f))
        shown.action?.let { action ->
            Text(
                action, style = Type.messageAction, color = Ink.messageAction,
                modifier = Modifier.clickable(role = Role.Button) { messages.act(shown.id) },
            )
        }
    }
}

package com.csqtt.client.ui.share

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.core.app.ActivityCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import com.csqtt.client.CheckMiss
import com.csqtt.client.CodeNeeds
import com.csqtt.client.R
import com.csqtt.client.SetupEnd
import com.csqtt.client.SetupMark
import com.csqtt.client.ShareFacts
import com.csqtt.client.ShareManager
import com.csqtt.client.ShareNews
import com.csqtt.client.SharePages
import com.csqtt.client.SharePairing
import com.csqtt.client.ShareSetup
import com.csqtt.client.shareSetup
import com.csqtt.client.trialIsStale
import com.csqtt.client.ui.components.Btn
import com.csqtt.client.ui.components.BtnKind
import com.csqtt.client.ui.components.Card
import com.csqtt.client.ui.components.ScreenFrame
import com.csqtt.client.ui.components.Toggle
import com.csqtt.client.ui.design.Csq
import com.csqtt.client.ui.design.Icons
import com.csqtt.client.ui.design.Shape
import com.csqtt.client.ui.design.Type
import com.csqtt.client.ui.shell.LocalNav
import com.csqtt.client.ui.shell.Routes
import com.csqtt.client.ui.shell.Tab
import com.csqtt.client.ui.tunnel.InfoTopic
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val LOOK_MS = 1_000L

/**
 * The set-up of «Раздать VPN» (the operator, 2026-12-23: a list of three steps): what is done is seen by csqtt itself, the
 * next step opens, and after the last one the phone is tried. Opened by the icon's first tap, and after a restart of the phone
 * where that switched its debugging off.
 */
@Composable
internal fun ShareSetupScreen(close: () -> Unit) {
    val nav = LocalNav.current
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val facts by produceState<ShareFacts?>(null, lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            launch { ShareManager.watchDebugging() }
            while (true) {
                value = withContext(Dispatchers.IO) { ShareManager.facts() }
                delay(LOOK_MS)
            }
        }
    }
    val trial by ShareManager.trial.collectAsStateWithLifecycle()
    // the user's own word of the developer options, where the phone does not say
    var passed by rememberSaveable { mutableStateOf<Boolean?>(null) }
    val setup = facts?.let { shareSetup(it, trial, passed) }
    LaunchedEffect(setup, trial) {
        if (setup == null) return@LaunchedEffect
        if (setup.end == SetupEnd.Checking && trial == null) ShareManager.tryPhone()
        if (facts?.let { trialIsStale(it, trial, passed) } == true) ShareManager.forgetTrial()
    }

    val leave = {
        SharePairing.end(context)
        close()
    }
    BackHandler { leave() }
    // the code's window is looked for from before the settings open: from behind them csqtt may start nothing
    // and the debugging of a phone that keeps its pairing is waited for, notifications or not
    val beginPairing = {
        val paired = facts?.paired == true
        // without the permission nothing is looked for, and a service that runs already does not begin to
        if (ShareManager.nearbyGranted(context) && (paired || notificationsAllowed(context))) runCatching { SharePairing.begin(context, paired) }
    }
    // the code is asked for as it is found to be needed: the user may have the phone's window open already
    LaunchedEffect(setup?.forgot == true && setup.needs == null) {
        if (setup?.forgot == true && setup.needs == null) beginPairing()
    }
    val beforeSettings = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        beginPairing()
        SharePages.debugging(context)
    }
    val activity = LocalActivity.current
    val needed = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { given ->
        // Android asks twice at most, then answers by itself: its settings are the way left
        if (!given) openPermission(activity, setup?.needs)
    }

    ScreenFrame(stringResource(R.string.share_title), onBack = leave) {
        if (setup != null) ShareSetupBody(
            setup,
            ShareSetupActs(
                developer = { SharePages.about(context) },
                passed = { passed = true },
                back = { passed = false },
                wireless = {
                    val ask = missingPermissions(context)
                    if (ask.isEmpty()) {
                        beginPairing()
                        SharePages.debugging(context)
                    } else beforeSettings.launch(ask.toTypedArray())
                },
                code = {
                    when (setup.needs) {
                        CodeNeeds.Notifications ->
                            if (Manifest.permission.POST_NOTIFICATIONS in missingPermissions(context)) needed.launch(Manifest.permission.POST_NOTIFICATIONS)
                            else SharePages.notifications(context)
                        CodeNeeds.Nearby -> needed.launch(ShareManager.LOCAL_NETWORK)
                        null -> {
                            beginPairing()
                            SharePages.wireless(context)
                        }
                    }
                },
                wifi = { SharePages.wifi(context) },
                check = { ShareManager.tryPhone() },
                restart = {
                    beginPairing()
                    SharePages.wireless(context)
                },
                itself = { nav.open(Routes.info(InfoTopic.SHARE_ITSELF)) },
                share = {
                    ShareNews.ask.value = true
                    nav.select(Tab.Home)
                },
            ),
        )
    }
}

private fun notificationsAllowed(context: Context) = NotificationManagerCompat.from(context).areNotificationsEnabled()

private fun missingPermissions(context: Context): List<String> = listOfNotNull(
    Manifest.permission.POST_NOTIFICATIONS.takeIf { Build.VERSION.SDK_INT >= 33 },
    ShareManager.LOCAL_NETWORK.takeIf { Build.VERSION.SDK_INT >= 37 },
).filter { ContextCompat.checkSelfPermission(context, it) != PackageManager.PERMISSION_GRANTED }

private fun openPermission(activity: Activity?, needs: CodeNeeds?) {
    val permission = when (needs) {
        CodeNeeds.Notifications -> Manifest.permission.POST_NOTIFICATIONS
        CodeNeeds.Nearby -> ShareManager.LOCAL_NETWORK
        null -> return
    }
    if (activity == null || ActivityCompat.shouldShowRequestPermissionRationale(activity, permission)) return
    if (needs == CodeNeeds.Notifications) SharePages.notifications(activity) else SharePages.appDetails(activity)
}

internal class ShareSetupActs(
    val developer: () -> Unit = {},
    /** The developer options are on, by the user's word. */
    val passed: () -> Unit = {},
    /** They are off after all: the phone's list of them does not open. */
    val back: () -> Unit = {},
    val wireless: () -> Unit = {},
    val code: () -> Unit = {},
    val wifi: () -> Unit = {},
    val check: () -> Unit = {},
    /** The debugging is to be switched off and on. */
    val restart: () -> Unit = {},
    /** How csqtt may be let switch the debugging on itself. */
    val itself: () -> Unit = {},
    val share: () -> Unit = {},
)

/** The code's step is there while it is needed, and as done where it was needed since the screen opened. */
@Composable
internal fun ShareSetupBody(setup: ShareSetup, acts: ShareSetupActs) {
    val colors = Csq.colors
    var withCode by rememberSaveable { mutableStateOf(false) }
    if (setup.code != SetupMark.Done) withCode = true
    Text(
        stringResource(if (setup.again) R.string.share_setup_lead_again else if (setup.forgot) R.string.share_setup_lead_forgot else R.string.share_setup_lead),
        style = Type.fact, color = colors.muted, modifier = Modifier.padding(horizontal = 4.dp),
    )
    Card(gap = 0.dp) {
        SetupStep(1, setup.developer, stringResource(if (setup.developer == SetupMark.Done) R.string.share_step1_done else R.string.share_step1)) {
            StepText(stringResource(R.string.share_step1_text))
            SystemLine(stringResource(R.string.share_step1_line), Build.DISPLAY)
            StepButton(stringResource(R.string.share_step1_open), acts.developer)
            if (setup.unseen) Btn(stringResource(R.string.share_step1_next), acts.passed, Modifier.fillMaxWidth())
        }
        SetupStep(2, setup.wireless, stringResource(if (setup.wireless == SetupMark.Done) R.string.share_step2_done else R.string.share_step2), last = !withCode) {
            if (setup.needs == CodeNeeds.Nearby) {
                StepText(stringResource(R.string.share_step3_nearby))
                StepButton(stringResource(R.string.share_step3_nearby_open), acts.code)
            } else {
                StepText(stringResource(if (setup.again) R.string.share_step2_text_again else R.string.share_step2_text))
                SystemLine(stringResource(R.string.share_step2_line), stringResource(R.string.share_step2_line_sub), switch = true)
                StepButton(stringResource(R.string.share_open_setting), acts.wireless)
                if (setup.unseen) StepLink(stringResource(R.string.share_step2_closed), acts.back)
                if (setup.hint) StepLink(stringResource(R.string.share_itself), acts.itself)
            }
        }
        if (withCode) SetupStep(3, setup.code, stringResource(if (setup.code == SetupMark.Done) R.string.share_step3_done else R.string.share_step3), last = true) {
            when (setup.needs) {
                CodeNeeds.Notifications -> {
                    StepText(stringResource(R.string.share_step3_notifications))
                    StepButton(stringResource(R.string.share_step3_notifications_open), acts.code)
                }
                CodeNeeds.Nearby -> {
                    StepText(stringResource(R.string.share_step3_nearby))
                    StepButton(stringResource(R.string.share_step3_nearby_open), acts.code)
                }
                null -> {
                    StepText(stringResource(R.string.share_step3_text))
                    SystemLine(stringResource(R.string.share_step3_line), stringResource(R.string.share_step3_line_sub))
                    StepButton(stringResource(R.string.share_open_setting), acts.code)
                }
            }
        }
    }
    when (setup.end) {
        SetupEnd.NoWifi -> EndCard(colors.warnSoft, Icons.alert, colors.warn, stringResource(R.string.share_no_wifi), stringResource(R.string.share_no_wifi_text)) {
            Btn(stringResource(R.string.share_no_wifi_open), acts.wifi, Modifier.fillMaxWidth())
        }
        SetupEnd.Checking -> EndCard(colors.surface, null, colors.accent, stringResource(R.string.share_checking), stringResource(R.string.share_checking_text), edge = colors.line)
        SetupEnd.Again -> if (setup.miss == CheckMiss.Debugging) {
            EndCard(colors.warnSoft, Icons.alert, colors.warn, stringResource(R.string.share_check_silent), stringResource(R.string.share_check_silent_text)) {
                Btn(stringResource(R.string.share_open_setting), acts.restart, Modifier.fillMaxWidth())
            }
        } else {
            val why = if (setup.miss == CheckMiss.PastVpn) R.string.share_check_past_text else R.string.share_check_failed_text
            EndCard(colors.warnSoft, Icons.alert, colors.warn, stringResource(R.string.share_check_failed), stringResource(why)) {
                Btn(stringResource(R.string.share_check_again), acts.check, Modifier.fillMaxWidth())
            }
        }
        SetupEnd.Ready, SetupEnd.ReadyByHand -> EndCard(
            colors.okSoft, Icons.check, colors.ok, stringResource(R.string.share_ready),
            stringResource(if (setup.end == SetupEnd.Ready) R.string.share_ready_text else R.string.share_ready_by_hand),
        ) { Btn(stringResource(R.string.share_now), acts.share, Modifier.fillMaxWidth(), kind = BtnKind.Primary, icon = Icons.hotspot) }
        null -> Unit
    }
    if (!setup.again) Row(Modifier.padding(horizontal = 6.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        Icon(Icons.info, contentDescription = null, modifier = Modifier.padding(top = 1.dp).size(18.dp), tint = colors.muted)
        Text(stringResource(R.string.share_setup_foot), style = Type.label.copy(fontWeight = null), color = colors.muted)
    }
}

/** A step of the list: its number, or a check once it is done; what to do is shown for the one that is next. */
@Composable
private fun SetupStep(number: Int, mark: SetupMark, title: String, last: Boolean = false, content: @Composable ColumnScope.() -> Unit) {
    val colors = Csq.colors
    val line = if (mark == SetupMark.Done) colors.ok else colors.line
    val spoken = stringResource(if (mark == SetupMark.Done) R.string.share_step_done else R.string.share_step_waiting, number)
    Row(
        Modifier.fillMaxWidth()
            .drawBehind { if (!last) drawLine(line, Offset(14.dp.toPx(), 32.dp.toPx()), Offset(14.dp.toPx(), size.height - 2.dp.toPx()), 2.dp.toPx()) }
            .padding(bottom = if (last) 0.dp else 18.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        val (ground, ink) = when (mark) {
            SetupMark.Done -> colors.okSoft to colors.ok
            SetupMark.Current -> colors.accent to colors.onAccent
            SetupMark.Waiting -> colors.raised to colors.muted
        }
        Box(
            Modifier.size(28.dp).background(ground, CircleShape).clearAndSetSemantics { contentDescription = spoken },
            contentAlignment = Alignment.Center,
        ) {
            if (mark == SetupMark.Done) Icon(Icons.check, contentDescription = null, modifier = Modifier.size(16.dp), tint = ink)
            else Text(number.toString(), style = Type.messageAction, color = ink)
        }
        Column(Modifier.weight(1f).padding(top = 4.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(
                title, style = if (mark == SetupMark.Current) Type.cardTitle else Type.body,
                color = if (mark == SetupMark.Waiting) colors.muted else colors.text,
            )
            if (mark == SetupMark.Current) content()
        }
    }
}

@Composable
private fun StepText(text: String) = Text(text, style = Type.fact, color = Csq.colors.text)

@Composable
private fun StepButton(text: String, onClick: () -> Unit) = Btn(text, onClick, Modifier.fillMaxWidth(), kind = BtnKind.Primary)

/** Under the step's button; at a large font it wraps, where a TextBtn would cut it. */
@Composable
private fun StepLink(text: String, onClick: () -> Unit) = Text(
    text, style = Type.button, color = Csq.colors.accentText, textAlign = TextAlign.Center,
    modifier = Modifier.fillMaxWidth().clip(Shape.pill).clickable(role = Role.Button, onClick = onClick).padding(horizontal = 12.dp, vertical = 10.dp),
)

/** A line of the phone's own settings, as it is to be looked for there; framed, and no control of ours. */
@Composable
private fun SystemLine(title: String, sub: String, switch: Boolean = false) {
    val colors = Csq.colors
    Row(
        Modifier.fillMaxWidth().clip(Shape.field).background(colors.raised).border(2.dp, colors.accent, Shape.field).padding(horizontal = 12.dp, vertical = 10.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(title, style = Type.fact, color = colors.text)
            Text(sub, style = Type.sub, color = colors.muted)
        }
        if (switch) Toggle(checked = false, enabled = true)
    }
}

/** What stands under the steps; with no [icon] something is being done. */
@Composable
private fun EndCard(ground: Color, icon: ImageVector?, tint: Color, title: String, text: String, edge: Color = Color.Transparent, button: (@Composable () -> Unit)? = null) {
    Column(
        Modifier.fillMaxWidth().clip(Shape.card).background(ground).border(1.dp, edge, Shape.card).padding(horizontal = 16.dp, vertical = 14.dp)
            .semantics { liveRegion = LiveRegionMode.Polite },
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            if (icon == null) Turn(tint, Modifier.padding(top = 1.dp).size(22.dp))
            else Icon(icon, contentDescription = null, modifier = Modifier.size(22.dp), tint = tint)
            Column(Modifier.weight(1f)) {
                Text(title, style = Type.bodyStrong, color = Csq.colors.text)
                Text(text, style = Type.fact, color = Csq.colors.text)
            }
        }
        button?.invoke()
    }
}

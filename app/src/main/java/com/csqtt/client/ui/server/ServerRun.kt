package com.csqtt.client.ui.server

import com.csqtt.client.ui.settings.modeText
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.csqtt.client.AppOwners
import com.csqtt.client.Confirmation
import com.csqtt.client.Confirmations
import com.csqtt.client.InstanceViews
import com.csqtt.client.KeepChoice
import com.csqtt.client.KeepRow
import com.csqtt.client.PanelAccess
import com.csqtt.client.R
import com.csqtt.client.RowState
import com.csqtt.client.RunEnd
import com.csqtt.client.RunRequest
import com.csqtt.client.RunStep
import com.csqtt.client.RunTexts
import com.csqtt.client.RunProgress
import com.csqtt.client.ServerBox
import com.csqtt.client.ServerProfile
import com.csqtt.client.SwgNodeView
import com.csqtt.client.SwgRows
import com.csqtt.client.TunnelManager
import com.csqtt.client.pauseRowShown
import com.csqtt.client.tunnelRunsOn
import com.csqtt.client.VpsEntry
import com.csqtt.client.VpsState
import com.csqtt.client.Work
import com.csqtt.client.cancelled
import com.csqtt.client.repeats
import com.csqtt.client.ui.components.Btn
import com.csqtt.client.ui.components.BtnKind
import com.csqtt.client.ui.components.Card
import com.csqtt.client.ui.components.CheckRow
import com.csqtt.client.ui.components.DialogFrame
import com.csqtt.client.ui.components.FactKind
import com.csqtt.client.ui.components.Facts
import com.csqtt.client.ui.components.Field
import com.csqtt.client.ui.components.Loader
import com.csqtt.client.ui.components.Sheet
import com.csqtt.client.ui.components.Step
import com.csqtt.client.ui.components.StepState
import com.csqtt.client.ui.components.Steps
import com.csqtt.client.ui.components.SwitchRow
import com.csqtt.client.ui.components.Term
import com.csqtt.client.ui.components.TermLine
import com.csqtt.client.ui.components.TextBtn
import com.csqtt.client.ui.components.ValueBox
import com.csqtt.client.ui.design.Csq
import com.csqtt.client.ui.design.Icons
import com.csqtt.client.ui.design.Shape
import com.csqtt.client.ui.design.Type
import com.csqtt.client.ui.shell.LocalNav
import com.csqtt.client.ui.shell.LocalOwners
import com.csqtt.client.ui.shell.LocalStore
import com.csqtt.client.ui.shell.Routes
import com.csqtt.client.ui.tunnel.Hairline
import com.csqtt.client.ui.tunnel.InfoTopic
import com.csqtt.deploy.plan.Action
import kotlinx.coroutines.delay

/**
 * «Сервер»'s runs as the tab draws them (P3 B4b-1; the canvas, F-Deploying, F-DeployDone, F-DeployFailed,
 * F-DeployInterrupted and the confirmations): the question before a run, the run's card in place, and what it ended
 * in. The run itself, and what is kept of it, live in DeployOwner: this only draws, and asks.
 */

/**
 * Asks the owner for [request] on VPS [vps]. One run goes on in the app at a time (D32): a second is not started,
 * and the message says where the first one runs. [connects]: a read-back that ends with the VPN started (§0 item 26).
 */
internal fun startRun(context: Context, owners: AppOwners, vps: Int, request: RunRequest, connects: Boolean = false) {
    if (owners.deploy.run(vps, request, connects = connects)) return
    val where = owners.deploy.vpsTitle(owners.deploy.active.value)
    owners.messages.show(
        if (where.isEmpty()) context.getString(R.string.server_run_wait) else context.getString(R.string.server_run_busy, where),
    )
}

internal fun RunStep.step() = Step(
    title,
    when (state) {
        RowState.Done -> StepState.Done
        RowState.Active -> StepState.Active
        RowState.Pending -> StepState.Pending
        RowState.Failed -> StepState.Failed
    },
    fact,
)

/** The last lines of a run, in the terminal's own colours. */
@Composable
private fun RunLog(lines: List<String>) {
    Term { for (line in lines) TermLine(line) }
}

/**
 * A run under way (F-Deploying): what is done, the step that turns, how far it is and what it waits for; its own
 * lines folded under it; «Отменить» while the engine can still stop it. The card is there on every return to the tab.
 */
@Composable
internal fun RunCard(index: Int, run: RunProgress) {
    val colors = Csq.colors
    val deploy = LocalOwners.current.deploy
    var log by rememberSaveable(run.startedAtMs) { mutableStateOf(false) }
    val elapsed by produceState(0L, run.startedAtMs) {
        while (true) {
            value = System.currentTimeMillis() - run.startedAtMs
            delay(1_000)
        }
    }
    Column(
        Modifier.fillMaxWidth().clip(Shape.card).background(colors.surface).border(1.dp, colors.accent, Shape.card).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(RunTexts.running(run.request.work), style = Type.cardTitle, color = colors.text, modifier = Modifier.semantics { heading() })
                if (run.name.isNotEmpty()) Text(run.name, style = Type.mono, color = colors.muted)
            }
            if (run.percent > 0) Text("${run.percent} %", style = Type.title, color = colors.accentText)
        }
        if (run.percent > 0) {
            Box(Modifier.fillMaxWidth().height(6.dp).clip(Shape.context).background(colors.raised)) {
                Box(Modifier.fillMaxWidth(run.percent.coerceIn(0, 100) / 100f).fillMaxHeight().background(colors.accent))
            }
        }
        Steps(run.steps.map { it.step() })
        Text(
            listOfNotNull(
                stringResource(R.string.server_run_elapsed, durationText(elapsed)),
                run.waitingFor?.let { stringResource(R.string.server_run_waiting, it) },
            ).joinToString(" · "),
            style = Type.sub, color = colors.muted,
        )
        val note = if (run.lost) RunTexts.lostNote(run.request.work) else run.quiet?.let { RunTexts.quietNote(run.request.work, it) }
        if (note != null) {
            Column(Modifier.fillMaxWidth().clip(Shape.context).background(colors.warnSoft).padding(12.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Text(note.first, style = Type.bodyStrong, color = colors.text)
                Text(note.second, style = Type.sub, color = colors.text)
            }
        } else if (run.lost) Text(stringResource(R.string.server_run_lost), style = Type.sub, color = colors.warn)
        RunPauseRow(index, run)
        if (run.log.isNotEmpty()) {
            Row(
                Modifier.fillMaxWidth().defaultMinSize(minHeight = 44.dp).clickable(role = Role.Button) { log = !log },
                horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(stringResource(R.string.server_run_log), style = Type.bodyStrong, color = colors.accentText)
                Icon(if (log) Icons.chevronUp else Icons.chevronDown, contentDescription = null, modifier = Modifier.size(18.dp), tint = colors.muted)
            }
            // the last of it: the whole is in «Журнал» of a result, and in its report
            if (log) RunLog(run.log.takeLast(RUN_LOG_SHOWN))
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(
                when {
                    run.cancelling -> stringResource(if (run.installing) R.string.server_run_stopping else R.string.server_run_cancelling)
                    run.phase == "switch" -> stringResource(R.string.server_run_no_cancel)
                    else -> ""
                },
                style = Type.sub, color = colors.muted, modifier = Modifier.weight(1f),
            )
            // (any other run's «Отменить» stays: asked while the link is lost, it is told at the next one — the review's R1)
            if (run.lost && note != null) Btn(stringResource(R.string.server_run_no_wait), { deploy.stopWaiting(index) }, small = true)
            else Btn(
                stringResource(if (run.installing) R.string.server_run_stop else R.string.server_run_cancel),
                { deploy.cancelRun(index) }, small = true, enabled = run.cancellable,
            )
        }
    }
    Text(stringResource(R.string.server_run_leave), style = Type.sub, color = colors.muted, modifier = Modifier.padding(horizontal = 6.dp))
}

private const val RUN_LOG_SHOWN = 12

/**
 * «Приостановить туннель» on the run's card (variant B; the operator, 2026-12-02): while the tunnel runs on a profile on
 * the installation the run works on, or is paused for it. On: «туннель на паузе · вернётся сам в конце работы».
 */
@Composable
private fun RunPauseRow(index: Int, run: RunProgress) {
    val deploy = LocalOwners.current.deploy
    val state by TunnelManager.connectionState.collectAsStateWithLifecycle()
    val asked by TunnelManager.workPause.collectAsStateWithLifecycle()
    val runsOn = tunnelRunsOn(state, TunnelManager.runTargetProfile())
    if (!pauseRowShown(run.request.tunnelProfiles, runsOn, asked != null)) return
    val profiles by LocalStore.current.serverProfiles.collectAsStateWithLifecycle(initialValue = null)
    val name = profiles?.firstOrNull { it.index == runsOn }?.name
    Hairline()
    PauseSwitch(
        asked != null, { deploy.pauseTunnel(index, it) },
        if (asked != null) stringResource(R.string.server_pause_on) else name?.let { stringResource(R.string.server_pause_now, it) },
    )
}

/** The profile on the installation ([onServer]) the tunnel runs on now: the confirmation offers the pause for it. */
@Composable
private fun rememberTunnelOn(onServer: List<ServerProfile>): ServerProfile? {
    val state by TunnelManager.connectionState.collectAsStateWithLifecycle()
    val runsOn = tunnelRunsOn(state, TunnelManager.runTargetProfile())
    return onServer.firstOrNull { it.index == runsOn }
}

/** The switch of «Приостановить туннель», with its «?». */
@Composable
private fun PauseSwitch(on: Boolean, change: (Boolean) -> Unit, sub: String?, modifier: Modifier = Modifier) {
    val nav = LocalNav.current
    SwitchRow(stringResource(R.string.server_pause), on, change, modifier, sub = sub, onInfo = { nav.open(Routes.info(InfoTopic.PAUSE)) })
}

private fun Context.copyPlain(label: String, text: String): Boolean {
    val clipboard = getSystemService(ClipboardManager::class.java) ?: return false
    return runCatching { clipboard.setPrimaryClip(ClipData.newPlainText(label, text)) }.isSuccess
}

/**
 * What a run ended in (F-DeployDone, F-DeployFailed, F-DeployInterrupted), when it waits for the user (§0 item 26, R3):
 * it stays until it is put away, with the list as the server is now under it. A run that ended well with something to
 * read says it (a good end with nothing to read is said once, in a line, and goes: [SaidOnce]); one that did not says
 * where it stopped and what the server is left as; one that was cut off or lost offers the way on.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ResultCard(entry: VpsEntry, state: VpsState.Ended) {
    val colors = Csq.colors
    val owners = LocalOwners.current
    val deploy = owners.deploy
    val store = LocalStore.current
    val nav = LocalNav.current
    val context = LocalContext.current.applicationContext
    val end = state.end
    val close = { deploy.closeResult(entry.index) }
    // «Удалить установленное» of a swgPanel install that did not finish: the removal's question over the result (the review's U8)
    var removing by rememberSaveable(entry.index) { mutableStateOf(false) }
    if (removing) {
        SwgRemoveDialog(entry.index, state.box?.swg, node = end.request.swg?.node) { removing = false }
    }
    if (end.kind == RunEnd.INTERRUPTED || end.kind == RunEnd.LOST) {
        NoteCard(
            Icons.warning, colors.warn, RunTexts.title(end),
            RunTexts.sentences(
                listOf(
                    end.step.takeIf { it.isNotEmpty() }?.let { stringResource(R.string.server_result_at_step, RunTexts.phase(it) ?: it) },
                    RunTexts.shownCause(end), RunTexts.left(end),
                ),
            ),
        ) {
            Btn(stringResource(R.string.server_check), { deploy.check(entry.index) }, small = true)
            when {
                end.kind == RunEnd.LOST -> Btn(stringResource(R.string.server_result_again), { deploy.followAgain(entry.index) }, kind = BtnKind.Primary, small = true)
                // cut off by a reboot: over what it left, as after one that failed (2.6.1 item 31)
                end.repeats -> Btn(
                    stringResource(R.string.server_retry),
                    { startRun(context, owners, entry.index, if (end.request.work == Work.SwgInstall) end.request.copy(swg = end.request.swg?.copy(again = true)) else end.request) },
                    kind = BtnKind.Primary, small = true,
                )
                end.resumable -> Btn(
                    stringResource(R.string.server_result_resume),
                    {
                        startRun(
                            context, owners, entry.index,
                            RunRequest(Work.Resume, profile = end.request.profile, resumeOf = end.runId, create = end.request.create, tunnelProfiles = end.request.tunnelProfiles),
                        )
                    },
                    kind = BtnKind.Primary, small = true,
                )
            }
        }
        return
    }
    val tint = if (end.ok) colors.ok else if (end.cancelled) colors.muted else colors.danger
    Column(
        Modifier.fillMaxWidth().clip(Shape.card).background(colors.surface).border(1.dp, tint, Shape.card).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Icon(if (end.ok) Icons.check else Icons.alert, contentDescription = null, modifier = Modifier.size(22.dp), tint = tint)
            Column(Modifier.weight(1f)) {
                Text(RunTexts.title(end), style = Type.bodyStrong, color = colors.text, modifier = Modifier.semantics { heading() })
                Text(listOf(end.name, RunTexts.took(end.tookMs)).filter { it.isNotEmpty() }.joinToString(" · "), style = Type.sub, color = colors.muted)
            }
        }
        if (!end.ok) {
            if (end.steps.isNotEmpty()) Steps(end.steps.map { it.step() })
            // a refusal of the app's own is its sentence; the installer's cause in the app's Russian, its own words in the
            // report alone (§0 item 26c)
            val cause = RunTexts.shownCause(end)
            if (cause.isNotEmpty()) {
                if (end.kind == RunEnd.NOT_STARTED) Text(cause, style = Type.body, color = colors.text)
                else {
                    Text(stringResource(R.string.server_result_cause), style = Type.sub, color = colors.muted)
                    Text(cause, style = Type.body, color = colors.text)
                }
            }
            RunTexts.left(end)?.let { Text(it, style = Type.sub, color = colors.text) }
            // (a server made through a panel writes its profile before the node starts it: it stays — the verify's V-owner-1)
            if (end.profile != null) RunTexts.profile(end)?.let { Text(it, style = Type.sub, color = colors.text) }
            else if (end.kind != RunEnd.NOT_STARTED && !end.cancelled) Text(stringResource(R.string.server_result_no_profile), style = Type.sub, color = colors.muted)
        } else {
            RunTexts.profile(end)?.let { line ->
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Icon(Icons.check, contentDescription = null, modifier = Modifier.size(18.dp), tint = colors.ok)
                    Text(line, style = Type.sub, color = colors.text, modifier = Modifier.weight(1f))
                }
            }
        }
        for (note in end.notes) Text(note, style = Type.sub, color = colors.text)
        // swgPanel installed (card p3-create-swg, F-NodeInstalled): the question «Шаг 2 из 2», kept like every deploy question
        if (end.ok && end.request.work == Work.SwgInstall) {
            SwgStep2(onLater = close, onNext = { nav.open(Routes.runConfirm(entry.index, Routes.CONFIRM_CREATE)) })
            return@Column
        }
        FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (!end.ok) {
                val copied = stringResource(R.string.server_result_copied)
                val version = com.csqtt.client.BuildConfig.VERSION_NAME
                Btn(
                    stringResource(R.string.server_result_copy),
                    { if (context.copyPlain("CSQTT", RunTexts.report(end, entry.title, version))) owners.messages.show(copied) },
                    small = true, icon = Icons.copy,
                )
                if (end.log.isNotEmpty()) Btn(stringResource(R.string.server_result_log), { nav.open(Routes.runLog(entry.index)) }, small = true)
            }
            Btn(stringResource(if (state.box != null) R.string.server_result_to_list else R.string.action_close), close, small = true)
            if (!end.ok && !end.cancelled) {
                // a create is asked again: its new server is proposed anew, and the question names it (the review's F9);
                // where the list under the result can put none, the way on is a check of the server (the verify's N4)
                val createsAgain = end.request.work == Work.Create
                // a swgPanel install that did not finish (§1.9): finished by «Повторить», or removed whole — with its node's record —
                // through the removal sheet (what goes, what stays); never after «Не начато», which installed nothing (the review's U8)
                if (end.request.work == Work.SwgInstall && end.kind != RunEnd.NOT_STARTED && state.box?.swg?.role != null) {
                    Btn(stringResource(R.string.swg_remove_installed), { removing = true }, small = true)
                }
                if (createsAgain && state.box?.canCreate != true) {
                    Btn(stringResource(R.string.server_check), { deploy.check(entry.index) }, kind = BtnKind.Primary, small = true)
                } else {
                    Btn(
                        // a create whose fields the server refused goes back to its form, with the reasons under them (card
                        // p3-alone-stays); any other is asked again through the same form (the review's F2)
                        stringResource(if (createsAgain && end.fields.isNotEmpty()) R.string.server_create_edit else R.string.server_retry),
                        {
                            if (createsAgain) nav.open(Routes.runConfirm(entry.index, Routes.CONFIRM_CREATE))
                            // a swgPanel install goes over what it left (the review's EK3): one that started
                            else if (end.request.work == Work.SwgInstall && end.kind != RunEnd.NOT_STARTED) {
                                startRun(context, owners, entry.index, end.request.copy(swg = end.request.swg?.copy(again = true)))
                            }
                            // the tap's own end, asked again: a «Подключиться» starts the VPN again (§0 item 26, the review's F1)
                            else startRun(context, owners, entry.index, end.request, connects = end.connects)
                        },
                        kind = BtnKind.Primary, small = true,
                    )
                }
            }
            // (no «Подключиться» here: the server's own card under the result has it, by the phone's state — §0 item 26, R1)
        }
    }
    end.outside?.takeIf { end.ok }?.let { note ->
        NoteCard(Icons.warning, colors.warn, note.title, if (note.panel) note.text else "${note.text}. ${stringResource(R.string.server_outside_text)}", note.hint) {
            if (note.panel) Btn(stringResource(R.string.server_outside_hide), { deploy.hideOutside(entry.index) }, small = true)
            Btn(stringResource(R.string.server_check_again), { deploy.recheckOutside(entry.index) }, small = true, busy = state.rechecking)
        }
    }
    end.profile?.takeIf { end.ok }?.let { profile ->
        val panel by produceState<PanelAccess?>(null, profile, end) { value = store.panelAccess(profile) }
        // card p3-phone-2 (D11): the run's own server, as the inspection right after the run read it
        val local = state.box?.entries?.firstOrNull { com.csqtt.deploy.inspect.InstanceId.of(it.installation) == end.instance }
            ?.installation?.claims?.panelLocal == true
        panel?.let { ValueBox { PanelAccessRows(it, local) } }
    }
}

/** The lines «Будет» and «Не изменится» of a run's question, as the engine words them. */
@Composable
private fun WillBox(confirmation: Confirmation) {
    ValueBox {
        Column(Modifier.padding(horizontal = 14.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(stringResource(R.string.server_confirm_will), style = Type.bodyStrong, color = Csq.colors.text)
            for (line in confirmation.warn) Text(line, style = Type.sub, color = Csq.colors.warn)
            for (line in confirmation.will) Text(line, style = Type.sub, color = Csq.colors.text)
            if (confirmation.unchanged.isNotEmpty()) {
                Text(stringResource(R.string.server_confirm_unchanged), style = Type.bodyStrong, color = Csq.colors.text, modifier = Modifier.padding(top = 6.dp))
                for (line in confirmation.unchanged) Text(line, style = Type.sub, color = Csq.colors.text)
            }
        }
    }
}

/** What a run's question is asked about: the list it was opened from, while that list still stands. */
@Composable
private fun rememberConfirmation(arg: String, close: () -> Unit): Triple<VpsEntry, ServerBox, Confirmation>? {
    val store = LocalStore.current
    val deploy = LocalOwners.current.deploy
    val ready by deploy.ready.collectAsStateWithLifecycle()
    val states by deploy.states.collectAsStateWithLifecycle()
    val entries by store.vpsEntries.collectAsStateWithLifecycle(initialValue = null)
    val profiles by store.serverProfiles.collectAsStateWithLifecycle(initialValue = null)
    if (!ready) return null
    val list = entries ?: return null
    val phone = profiles ?: return null
    val parts = arg.split('|')
    val entry = list.firstOrNull { it.index == parts.getOrNull(0)?.toIntOrNull() }
    val box = when (val state = states[entry?.index]) {
        is VpsState.Checked -> state.box
        is VpsState.Ended -> state.box
        else -> null
    }
    val kind = parts.getOrNull(1).orEmpty()
    val target = parts.getOrNull(2).orEmpty()
    val seed = parts.getOrNull(3)?.toLongOrNull() ?: 0L
    val confirmation = if (entry == null || box == null) null else remember(box, entry, phone, arg) {
        when (kind) {
            Routes.CONFIRM_FIX -> Confirmations.fix(box, target)
            else -> Action.entries.firstOrNull { it.name == kind }?.let { action ->
                InstanceViews.of(box, entry.index, entry.host, phone).firstOrNull { it.key == target }
                    ?.let { Confirmations.of(box, it, action, seed, entry.host) }
            }
        }
    }
    // the list it was opened from is gone (a new check, a run, the VPS deleted), or no longer offers this: so is the question
    if (entry == null || box == null || confirmation == null) {
        LaunchedEffect(Unit) { close() }
        return null
    }
    return Triple(entry, box, confirmation)
}

/**
 * The question before a run (F-UpdateConfirm, F-RemoveServer, F-Uninstall): what it will change and what it will not,
 * in the engine's own words; for a removal what goes and what stays, «Удалить и профили» over the profiles on that
 * server, and — where clients or settings are lost — the phrase to type. Nothing is sent to the server before the
 * answer.
 */
@Composable
internal fun RunConfirm(arg: String, close: () -> Unit) {
    // «Создать новый» is a form of its own, with «Будет» in it (P3 B4b-2): no question after it
    if (arg.split('|').getOrNull(1) == Routes.CONFIRM_CREATE) {
        CreateForm(arg, close)
        return
    }
    arg.split('|').let { parts ->
        val kind = parts.getOrNull(1)
        if (kind == Routes.CONFIRM_KEEP) {
            KeepQuestion(parts[0].toIntOrNull() ?: -1, parts.getOrNull(2).orEmpty(), close)
            return
        }
        if (kind == Routes.CONFIRM_SWG_RESTART || kind == Routes.CONFIRM_SWG_REMOVE) {
            SwgServerConfirm(parts[0].toIntOrNull() ?: -1, parts.getOrNull(2).orEmpty(), kind == Routes.CONFIRM_SWG_REMOVE, close)
            return
        }
    }
    val (entry, _, confirmation) = rememberConfirmation(arg, close) ?: return
    RunQuestion(entry.index, confirmation, close)
}

/**
 * «Какой сервер оставить?» (card p3-move-twice; the operator, 2027-01-02: a row, then «Оставить»): the servers of VPS [vps] on
 * the port of [key], none chosen for the user. One that starts by changing more than that goes on to its own question.
 */
@Composable
private fun KeepQuestion(vps: Int, key: String, close: () -> Unit) {
    val owners = LocalOwners.current
    val store = LocalStore.current
    val context = LocalContext.current.applicationContext
    val ready by owners.deploy.ready.collectAsStateWithLifecycle()
    val states by owners.deploy.states.collectAsStateWithLifecycle()
    val entries by store.vpsEntries.collectAsStateWithLifecycle(initialValue = null)
    val profiles by store.serverProfiles.collectAsStateWithLifecycle(initialValue = null)
    var picked by rememberSaveable { mutableStateOf("") }
    var further by rememberSaveable { mutableStateOf(false) }
    val seed = rememberSaveable { kotlin.random.Random.nextLong() }
    if (!ready) return
    val entry = (entries ?: return).firstOrNull { it.index == vps }
    val phone = profiles ?: return
    val box = when (val state = states[vps]) {
        is VpsState.Checked -> state.box
        is VpsState.Ended -> state.box
        else -> null
    }
    val views = remember(box, entry, phone) { if (box == null || entry == null) emptyList() else InstanceViews.of(box, vps, entry.host, phone) }
    val rows = remember(box, views, key) { if (box == null) emptyList() else KeepChoice.rows(box, views, key) }
    // the list it was opened from is gone, or has one server on the port now: so is the question
    if (entry == null || box == null || rows.isEmpty()) {
        LaunchedEffect(Unit) { close() }
        return
    }
    val chosen = rows.firstOrNull { it.key == picked }
    val view = views.firstOrNull { it.key == picked }
    val asked = remember(box, view, chosen) { if (view == null) null else chosen?.action?.let { Confirmations.of(box, view, it, seed, entry.host) } }
    if (further && asked != null) {
        RunQuestion(vps, asked, close)
        return
    }
    Sheet(onDismiss = close, title = stringResource(R.string.server_keep_title)) {
        Text(stringResource(R.string.server_keep_text), style = Type.body, color = Csq.colors.muted)
        Column(Modifier.selectableGroup(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            for (row in rows) KeepServer(row, selected = row.key == picked) { picked = row.key }
        }
        EndRow {
            TextBtn(stringResource(R.string.action_cancel), close)
            Btn(
                stringResource(R.string.server_keep),
                {
                    if (chosen?.settled == true) close()
                    else if (asked != null && chosen?.action?.let(KeepChoice::atOnce) == true) {
                        startRun(context, owners, vps, asked.request)
                        close()
                    } else further = true
                },
                kind = BtnKind.Primary, enabled = asked != null, modifier = Modifier.widthIn(min = 140.dp),
            )
        }
    }
}

/** A server of [KeepQuestion]: what it is and its clients, whether it works now. */
@Composable
private fun KeepServer(row: KeepRow, selected: Boolean, onPick: () -> Unit) {
    val colors = Csq.colors
    Column(
        Modifier.fillMaxWidth().clip(Shape.card).background(if (selected) colors.accentSoft else colors.surface)
            .border(1.dp, if (selected) colors.accent else colors.line, Shape.card)
            .selectable(selected = selected, enabled = row.action != null, role = Role.RadioButton, onClick = onPick)
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(row.title, style = Type.bodyStrong, color = if (selected) colors.accentText else if (row.action == null) colors.muted else colors.text, modifier = Modifier.weight(1f))
            row.clients?.let { Text(it, style = Type.bodyStrong, color = colors.text) }
        }
        Text(row.line, style = Type.sub, color = colors.muted)
    }
}

/**
 * «Перезапустить» or «Удалить» ([removes]) of the server [iface] of VPS [vps]'s swgPanel node (card p3-swg-actions): a
 * standalone server's own question. How many devices lose it is read from the panel as the question opens; nothing is
 * deleted before it is known.
 */
@Composable
private fun SwgServerConfirm(vps: Int, iface: String, removes: Boolean, close: () -> Unit) {
    val deploy = LocalOwners.current.deploy
    val store = LocalStore.current
    val ready by deploy.ready.collectAsStateWithLifecycle()
    val states by deploy.states.collectAsStateWithLifecycle()
    val written by store.swgServerProfiles.collectAsStateWithLifecycle(initialValue = null)
    if (!ready) return
    val profiles = written ?: return
    val box = when (val state = states[vps]) {
        is VpsState.Checked -> state.box
        is VpsState.Ended -> state.box
        else -> null
    }
    // the list it was opened from is gone, or has no such server: so is the question
    if (box?.swg?.servers?.any { it.iface == iface } != true) {
        LaunchedEffect(Unit) { close() }
        return
    }
    val mine = SwgRows.profiles(vps, iface, profiles.map { it.first }, profiles.associate { it.first.index to it.second })
    val nodes by deploy.swgNodes.collectAsStateWithLifecycle()
    val title = SwgRows.title(nodes[vps], iface)
    if (!removes) {
        RunQuestion(vps, Confirmations.swgRestart(iface, mine, title), close)
        return
    }
    val read by produceState<Pair<SwgNodeView?, String>?>(null, vps, iface) { value = deploy.swgNode(vps) }
    val server = read?.first?.servers?.firstOrNull { it.iface == iface }
    val devices = server?.devices
    val waiting: (@Composable () -> Unit)? = if (devices != null) null else {
        {
            val answer = read
            when {
                answer == null -> Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                    Loader(18.dp, Csq.colors.accentText)
                    Text(stringResource(R.string.swg_remove_reading), style = Type.body, color = Csq.colors.muted)
                }
                answer.first == null -> Text(stringResource(R.string.swg_remove_unread, answer.second), style = Type.body, color = Csq.colors.danger)
                else -> Text(stringResource(R.string.swg_server_gone), style = Type.body, color = Csq.colors.text)
            }
        }
    }
    RunQuestion(vps, Confirmations.swgRemove(iface, devices, mine, title), close, waiting)
}

/**
 * [confirmation] asked, and its run started on VPS [vps]. [waiting]: what a removal's dialog shows while the question is not
 * whole yet, or cannot be (a swgPanel server's devices are read as it opens): nothing is started meanwhile.
 */
@Composable
internal fun RunQuestion(vps: Int, confirmation: Confirmation, close: () -> Unit, waiting: (@Composable () -> Unit)? = null) {
    val owners = LocalOwners.current
    val context = LocalContext.current.applicationContext
    // «Приостановить туннель» (variant C): off by default, offered while the tunnel runs on a profile on this server
    var pause by rememberSaveable { mutableStateOf(false) }
    val tunnelOn = rememberTunnelOn(confirmation.onServer)
    val start = { request: RunRequest ->
        startRun(context, owners, vps, request.copy(pauseTunnel = pause && tunnelOn != null))
        close()
    }
    val pauseRow = @Composable {
        tunnelOn?.let { profile ->
            ValueBox {
                PauseSwitch(pause, { pause = it }, stringResource(R.string.server_pause_now, profile.name), Modifier.padding(horizontal = 14.dp, vertical = 8.dp))
            }
        }
    }
    if (!confirmation.danger) {
        Sheet(onDismiss = close, title = confirmation.title, subtitle = confirmation.subtitle) {
            WillBox(confirmation)
            confirmation.warning?.let { NoteCard(Icons.warning, Csq.colors.warn, it, "") }
            pauseRow()
            EndRow {
                TextBtn(stringResource(R.string.action_cancel), close)
                Btn(confirmation.button, { start(confirmation.request) }, kind = BtnKind.Primary, modifier = Modifier.widthIn(min = 140.dp))
            }
        }
        return
    }
    var withBase by rememberSaveable { mutableStateOf(false) }
    var withProfiles by rememberSaveable { mutableStateOf(false) }
    var typed by rememberSaveable { mutableStateOf("") }
    val asked = confirmation.withBase?.takeIf { withBase } ?: confirmation
    val names = confirmation.profiles.joinToString(", ") { "«${it.name}»" }
    val running = modeText(R.string.profile_delete_running, R.string.proxy_profile_delete_running)
    // the tunnel may run on a profile that would go with the server: it is not deleted from under its run
    val inUse = rememberTunnelOn(confirmation.profiles) != null && withProfiles
    DialogFrame(
        title = confirmation.title,
        subtitle = confirmation.subtitle,
        onDismiss = close,
        actions = {
            TextBtn(stringResource(R.string.action_cancel), close)
            Btn(
                confirmation.button,
                {
                    val drop = if (withProfiles) confirmation.profiles.map { it.index } else emptyList()
                    // (asked again at the tap: the tunnel may have started a moment ago)
                    if (TunnelManager.connectionState.value.powerIsOn && TunnelManager.runTargetProfile() in drop) owners.messages.show(running)
                    else start(asked.request.copy(dropProfiles = drop))
                },
                kind = BtnKind.Destroy, enabled = waiting == null && !inUse && wordTyped(asked.phrase, typed),
            )
        },
    ) {
        if (waiting != null) {
            waiting()
            return@DialogFrame
        }
        confirmation.lead?.let { Text(it, style = Type.body, color = Csq.colors.text) }
        confirmation.warning?.let { Text(it, style = Type.fact, color = Csq.colors.warn) }
        if (confirmation.facts.isNotEmpty()) Facts(confirmation.facts.map { (kept, line) -> (if (kept) FactKind.Kept else FactKind.Gone) to line })
        DeleteAlso(
            listOfNotNull(
                confirmation.withBase?.let {
                    // a word typed for a base that is no longer to go is not kept for the next tick
                    AlsoRow(stringResource(R.string.server_delete_base), withBase, { on -> withBase = on; typed = "" }, stringResource(R.string.server_delete_base_sub))
                },
                if (confirmation.profiles.isEmpty()) null else AlsoRow(
                    pluralStringResource(R.plurals.server_delete_connections, confirmation.profiles.size, names), withProfiles, { withProfiles = it },
                ),
            ),
        )
        if (inUse) Text(running, style = Type.fact, color = Csq.colors.warn)
        pauseRow()
        asked.phrase?.let { TypedWord(it, stringResource(R.string.server_delete_base_lost), typed) { value -> typed = value } }
    }
}

/** One box of «Удалить также». */
internal class AlsoRow(val title: String, val checked: Boolean, val onChange: (Boolean) -> Unit, val sub: String? = null)

/**
 * «Удалить также»: what a removal may take besides its server, each asked for and none ticked from the start (the operator,
 * 2027-01-01: «don't ask the users what to keep»).
 */
@Composable
internal fun DeleteAlso(rows: List<AlsoRow>) {
    if (rows.isEmpty()) return
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(stringResource(R.string.server_delete_also), style = Type.section, color = Csq.colors.muted, modifier = Modifier.padding(start = 4.dp).semantics { heading() })
        ValueBox {
            for (row in rows) CheckRow(row.title, row.checked, row.onChange, Modifier.padding(horizontal = 14.dp), sub = row.sub, boxFirst = true)
        }
    }
}

/** Whether [phrase] is typed: in any case, spaces at the ends dropped; nothing to type is typed. */
internal fun wordTyped(phrase: String?, typed: String): Boolean = phrase == null || typed.trim().equals(phrase, ignoreCase = true)

/** What is lost for good, in red, and the field for [phrase]. */
@Composable
internal fun TypedWord(phrase: String, lost: String, typed: String, onTyped: (String) -> Unit) {
    Text(lost, style = Type.fact, color = Csq.colors.danger)
    Field(stringResource(R.string.server_confirm_type, phrase), typed, onTyped, mono = true)
}

/** A log in a sheet: its lines in the terminal, «Копировать» for the whole of it. */
@Composable
private fun LogSheet(title: String, subtitle: String?, lines: List<String>?, failure: String?, close: () -> Unit) {
    val context = LocalContext.current.applicationContext
    val messages = LocalOwners.current.messages
    val copied = stringResource(R.string.server_log_copied)
    Sheet(onDismiss = close, title = title, subtitle = subtitle, messages = messages) {
        when {
            failure != null -> Text(failure, style = Type.body, color = Csq.colors.danger)
            lines == null -> Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                Loader(18.dp, Csq.colors.accentText)
                Text(stringResource(R.string.server_log_reading), style = Type.body, color = Csq.colors.muted)
            }
            lines.isEmpty() -> Text(stringResource(R.string.server_log_empty), style = Type.body, color = Csq.colors.muted)
            else -> RunLog(lines)
        }
        EndRow {
            if (!lines.isNullOrEmpty()) {
                Btn(stringResource(R.string.action_copy), { if (context.copyPlain("CSQTT", lines.joinToString("\n"))) messages.show(copied) }, icon = Icons.copy)
            }
            Btn(stringResource(R.string.action_close), close, modifier = Modifier.widthIn(min = 140.dp))
        }
    }
}

/** «Журнал» of an installation (the engine's JOURNAL): its unit's last lines, read when the sheet opens. */
@Composable
internal fun JournalSheet(close: () -> Unit) {
    val deploy = LocalOwners.current.deploy
    val journal by deploy.journal.collectAsStateWithLifecycle()
    val view = journal
    // nothing was asked for (the process died with the sheet open): there is nothing to show
    if (view == null) {
        LaunchedEffect(Unit) { close() }
        return
    }
    DisposableEffect(Unit) { onDispose { deploy.closeJournal() } }
    LogSheet(stringResource(R.string.server_journal_title), view.name, view.lines, view.failure, close)
}

/** «Журнал» of a run that ended: the lines its card kept. */
@Composable
internal fun RunLogSheet(arg: String, close: () -> Unit) {
    val deploy = LocalOwners.current.deploy
    val ready by deploy.ready.collectAsStateWithLifecycle()
    val states by deploy.states.collectAsStateWithLifecycle()
    if (!ready) return
    val end = (states[arg.toIntOrNull()] as? VpsState.Ended)?.end
    if (end == null) {
        LaunchedEffect(Unit) { close() }
        return
    }
    LogSheet(stringResource(R.string.server_run_log), RunTexts.named(end.request.work, end.name), end.log, null, close)
}

/** A sheet's last row: the buttons that end it, at the right; where they do not fit side by side, one under the other. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun EndRow(content: @Composable () -> Unit) {
    Hairline()
    FlowRow(
        Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
        verticalArrangement = Arrangement.spacedBy(8.dp), itemVerticalAlignment = Alignment.CenterVertically,
    ) { content() }
}

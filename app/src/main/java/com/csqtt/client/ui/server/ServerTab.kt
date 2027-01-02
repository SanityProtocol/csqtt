package com.csqtt.client.ui.server

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.core.net.toUri
import com.csqtt.client.CheckProgress
import com.csqtt.client.ConnectSlot
import com.csqtt.client.DeployOwner
import com.csqtt.client.GoodEnd
import com.csqtt.client.RecordWritten
import com.csqtt.client.RunProgress
import com.csqtt.client.RunTexts
import com.csqtt.client.ProxyWait
import com.csqtt.client.TunnelLook
import com.csqtt.client.connectSlot
import com.csqtt.client.RunRequest
import com.csqtt.client.Work
import com.csqtt.deploy.plan.Action
import com.csqtt.deploy.run.Maintenance
import androidx.lifecycle.compose.LifecycleResumeEffect
import kotlin.random.Random
import com.csqtt.client.InstanceView
import com.csqtt.client.InstanceViews
import com.csqtt.client.KeepChoice
import com.csqtt.client.PanelRead
import com.csqtt.client.R
import com.csqtt.client.RowState
import com.csqtt.client.ServerBox
import com.csqtt.client.ServerProfile
import com.csqtt.client.ServerTexts
import com.csqtt.client.ShownAction
import com.csqtt.client.Tone
import com.csqtt.client.TunnelManager
import com.csqtt.client.VpsAccess
import com.csqtt.client.VpsEntry
import com.csqtt.client.VpsState
import com.csqtt.client.checkAsksForAccess
import com.csqtt.client.checkHelp
import com.csqtt.client.checkRows
import com.csqtt.client.list
import com.csqtt.client.hides
import com.csqtt.client.sectionsInSight
import com.csqtt.client.serverTabAll
import com.csqtt.client.serverTabVps
import com.csqtt.client.vpsKnown
import com.csqtt.client.ui.components.Btn
import com.csqtt.client.ui.components.Sheet
import com.csqtt.client.ui.components.BtnKind
import com.csqtt.client.ui.components.Card
import com.csqtt.client.ui.components.CardState
import com.csqtt.client.ui.components.ChipKind
import com.csqtt.client.ui.components.Field
import com.csqtt.client.ui.components.IconBtn
import com.csqtt.client.ui.components.InstanceAction
import com.csqtt.client.ui.components.InstanceCard
import com.csqtt.client.ui.components.Menu
import com.csqtt.client.ui.components.SecretField
import com.csqtt.client.ui.components.Step
import com.csqtt.client.ui.components.StepState
import com.csqtt.client.ui.components.Steps
import com.csqtt.client.ui.components.TextBtn
import com.csqtt.client.ui.design.Csq
import com.csqtt.client.ui.design.Icons
import com.csqtt.client.ui.design.Shape
import com.csqtt.client.ui.design.Type
import com.csqtt.client.ui.shell.LocalNav
import com.csqtt.client.ui.shell.LocalOwners
import com.csqtt.client.ui.shell.LocalStore
import com.csqtt.client.ui.shell.LocalVpnStart
import com.csqtt.client.ui.shell.Routes
import com.csqtt.client.ui.shell.connectTo
import com.csqtt.client.ui.shell.SecretDrafts
import com.csqtt.client.ui.tunnel.Hairline
import com.csqtt.client.vpsLine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import android.content.Context
import android.content.Intent
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * «Сервер» (P3 B4a; the canvas's F-Server and its row): the user's VPS records, each with what a check found on it.
 * One button on a new VPS — «Проверить сервер», which changes nothing there; then the list of what is installed, each
 * with only the actions that fit it. The check and the runs, and what they ended in, live in [DeployOwner]: this only
 * draws, and asks (ServerRun.kt has a run's question, its card and its result).
 */
@Composable
internal fun ServerTab() {
    val store = LocalStore.current
    val deploy = LocalOwners.current.deploy
    val entries by store.vpsEntries.collectAsStateWithLifecycle(initialValue = null)
    val ready by deploy.ready.collectAsStateWithLifecycle()
    val states by deploy.states.collectAsStateWithLifecycle()
    val picked by deploy.picked.collectAsStateWithLifecycle()
    val form by deploy.form.collectAsStateWithLifecycle()
    val connectionVps by store.connectionVps.collectAsStateWithLifecycle(initialValue = null)
    val profiles by store.serverProfiles.collectAsStateWithLifecycle(initialValue = emptyList())
    val session by deploy.wide.collectAsStateWithLifecycle()
    val stored by store.allServers.collectAsStateWithLifecycle(initialValue = null)
    val all = serverTabAll(entries.orEmpty(), session, stored == true)
    // (here, so that an access form opened from it and closed comes back to the same place)
    val scroll = rememberLazyListState()
    if (ready && all && form == null) {
        AllServers(entries.orEmpty(), states, profiles, scroll)
        return
    }

    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()), horizontalAlignment = Alignment.CenterHorizontally) {
        Column(
            Modifier.widthIn(max = 720.dp).fillMaxWidth().padding(horizontal = 16.dp).padding(bottom = 16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(
                stringResource(R.string.tab_server), style = Type.title, color = Csq.colors.text,
                modifier = Modifier.padding(start = 4.dp, top = 2.dp).semantics { heading() },
            )
            // nothing is drawn from half of what is known: a VPS with a question would read as never checked
            val list = entries?.takeIf { ready && stored != null } ?: return@Column
            val current = serverTabVps(list, states, form?.toIntOrNull() ?: picked, connectionVps)
            // the VPS the tab shows stays the one shown: a check that ends on another does not move the screen
            LaunchedEffect(current?.index) { if (current != null && !all && picked != current.index) deploy.picked.value = current.index }
            when {
                form == DeployOwner.NEW_VPS -> AccessForm(null, canLeave = true)
                current == null -> EmptyCard { deploy.showForm(DeployOwner.NEW_VPS) }
                else -> {
                    val state = states[current.index] ?: VpsState.Unchecked
                    // the VPS whose list is looked at: its questions need no notification meanwhile
                    LookedAt(if (form == null) setOf(current.index) else emptySet())
                    VpsHead(current, state)
                    when {
                        form == current.index.toString() -> AccessForm(current, canLeave = all || state !is VpsState.Unchecked)
                        // (another VPS is another body: a panel's address still being read opens nothing once it was left)
                        else -> key(current.index) { VpsBody(current, state, profiles) }
                    }
                }
            }
        }
    }
}

/** Says which VPS the user is looking at while the app is in front. */
@Composable
private fun LookedAt(vps: Set<Int>) {
    val deploy = LocalOwners.current.deploy
    LifecycleResumeEffect(vps) {
        deploy.onScreen.value = vps
        onPauseOrDispose { if (deploy.onScreen.value == vps) deploy.onScreen.value = emptySet() }
    }
}

/**
 * «Все серверы» (the operator, 2027-01-01): every VPS one under another, each under its name with when it was checked and its
 * own ⋮, its servers as on its own screen. Looked at, it starts nothing: a VPS not checked yet offers «Проверить».
 */
@Composable
private fun AllServers(list: List<VpsEntry>, states: Map<Int, VpsState>, profiles: List<ServerProfile>, scroll: LazyListState) {
    val deploy = LocalOwners.current.deploy
    val nav = LocalNav.current
    var placing by rememberSaveable { mutableStateOf(false) }
    val head = with(LocalDensity.current) { 48.dp.roundToPx() }
    val inSight by remember(head) {
        derivedStateOf {
            val shown = scroll.layoutInfo
            sectionsInSight(
                shown.visibleItemsInfo.mapNotNull { item -> (item.key as? Int)?.let { Triple(it, item.offset, item.size) } },
                shown.viewportStartOffset, shown.viewportEndOffset, head,
            )
        }
    }
    LookedAt(inSight)
    // a run has a card of its own, at its VPS's head: it is brought into sight (a read-back goes on in the card it was asked in)
    val active by deploy.active.collectAsStateWithLifecycle()
    LaunchedEffect(active) {
        val at = list.indexOfFirst { it.index == active }
        val work = (active?.let { deploy.states.value[it] } as? VpsState.Running)?.run?.request?.work
        if (at >= 0 && work != Work.Connect && work != Work.SwgConnect && active !in inSight) scroll.animateScrollToItem(OVER_SECTIONS + at)
    }
    if (placing) VpsPickSheet(list, selected = null, onDismiss = { placing = false }, onAdd = { placing = false; deploy.showForm(DeployOwner.NEW_VPS) }) { vps ->
        placing = false
        nav.open(Routes.runConfirm(vps, Routes.CONFIRM_CREATE))
    }
    val wide = Modifier.widthIn(max = 720.dp).fillMaxWidth().padding(horizontal = 16.dp)
    LazyColumn(
        Modifier.fillMaxSize(), scroll, contentPadding = PaddingValues(bottom = 16.dp), verticalArrangement = Arrangement.spacedBy(10.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        item("title") {
            Text(
                stringResource(R.string.tab_server), style = Type.title, color = Csq.colors.text,
                modifier = wide.padding(start = 4.dp, top = 2.dp).semantics { heading() },
            )
        }
        item("all") {
            HeadBox(
                Icons.list, stringResource(R.string.server_all), stringResource(R.string.server_all_count, list.size),
                stringResource(R.string.server_all_description), wide,
            ) { nav.open(Routes.vpsList()) }
        }
        items(list, key = { it.index }) { entry ->
            val state = states[entry.index] ?: VpsState.Unchecked
            Column(wide, verticalArrangement = Arrangement.spacedBy(10.dp)) {
                SectionHead(entry, state)
                when (state) {
                    VpsState.Unchecked -> Btn(stringResource(R.string.server_all_check), { deploy.check(entry.index) }, Modifier.fillMaxWidth())
                    is VpsState.Failed -> CheckFailed(entry.index, state.progress)
                    else -> VpsBody(entry, state, profiles, alone = false)
                }
            }
        }
        item("create") {
            Btn(stringResource(R.string.server_create), { placing = true }, wide, kind = BtnKind.Tonal, icon = Icons.plus)
        }
    }
}

/** What stands over the first VPS of «Все серверы»: the tab's title, and the way to the list of them. */
private const val OVER_SECTIONS = 2

/** A VPS in «Все серверы»: its name, when it was checked or why that is not known, and its ⋮. */
@Composable
private fun SectionHead(entry: VpsEntry, state: VpsState) {
    var menu by rememberSaveable { mutableStateOf(false) }
    Row(
        Modifier.fillMaxWidth().defaultMinSize(minHeight = 48.dp).padding(start = 4.dp, top = 6.dp), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Column(Modifier.weight(1f)) {
            Text(entry.title, style = Type.cardTitle, color = Csq.colors.text, modifier = Modifier.semantics { heading() })
            Text(vpsKnown(state, counts = false, ::clockText), style = Type.sub, color = if (state is VpsState.Failed) Csq.colors.danger else Csq.colors.muted)
        }
        Box {
            IconBtn(Icons.more, stringResource(R.string.server_all_actions, entry.title), { menu = true })
            VpsMenu(entry, state, menu) { menu = false }
        }
    }
}

/** A check of VPS [index] that failed, in «Все серверы»: why, and what to do; its steps are on the VPS's own screen. */
@Composable
private fun CheckFailed(index: Int, progress: CheckProgress) {
    val deploy = LocalOwners.current.deploy
    checkHelp(progress)?.let { Text(it, style = Type.sub, color = Csq.colors.text, modifier = Modifier.padding(horizontal = 4.dp)) }
    Btn(stringResource(R.string.server_check_again), { deploy.check(index) }, Modifier.fillMaxWidth())
    if (checkAsksForAccess(progress)) Btn(stringResource(R.string.server_edit_access), { deploy.showForm(index.toString()) }, Modifier.fillMaxWidth())
}

/** [alone]: the VPS has the screen to itself, not one of «Все серверы», where a question waits to be opened and «Создать новый» is once, for all. */
@Composable
private fun VpsBody(entry: VpsEntry, state: VpsState, profiles: List<ServerProfile>, alone: Boolean = true) {
    val deploy = LocalOwners.current.deploy
    val nav = LocalNav.current
    when (state) {
        // a VPS nothing is known of is its access and the one button (F-ServerNew)
        VpsState.Unchecked -> AccessForm(entry, canLeave = false)
        is VpsState.Checking -> CheckCard(entry.index, state.progress, sinceMs = state.startedAtMs, tookMs = null)
        is VpsState.Failed -> CheckCard(entry.index, state.progress, sinceMs = null, tookMs = state.tookMs)
        is VpsState.KeyChanged -> {
            // D1: the question opens by itself where it arose, and stays one tap away until it is answered
            LaunchedEffect(state) { if (alone && nav.stack.none { it.route == Routes.HOST_KEY }) nav.open(Routes.hostKey(entry.index)) }
            NoteCard(
                Icons.warning, Csq.colors.warn, stringResource(R.string.server_key_changed_title),
                stringResource(R.string.server_key_card_text),
            ) { Btn(stringResource(R.string.server_key_answer), { nav.open(Routes.hostKey(entry.index)) }, kind = BtnKind.Primary, small = true) }
        }
        VpsState.KeyRefused -> NoteCard(
            Icons.warning, Csq.colors.warn, stringResource(R.string.server_key_refused_title),
            stringResource(R.string.server_key_refused_text),
        ) { Btn(stringResource(R.string.server_check_again), { deploy.check(entry.index) }, kind = BtnKind.Primary, small = true) }
        is VpsState.Checked -> {
            val said = rememberSaidOnce(entry.index)
            said?.let { SaidLine(it) }
            Found(entry, state.box, profiles, said = said, alone = alone)
        }
        is VpsState.Running -> {
            // a read-back is drawn in its server's card, over the list it was started from (§0 item 26, change 1); any
            // other run, and one followed again after the process died (no list), is the run's card
            val box = state.box
            val target = state.run.request.target
            // (a swgPanel server's read-back the same, in its row of the panel card: card p3-swg-connect)
            if (state.run.request.work == Work.Connect && box != null && box.entries.any { it.installation.name == target } ||
                state.run.request.work == Work.SwgConnect && box?.swg?.servers?.any { it.iface == target } == true
            ) {
                Found(entry, box!!, profiles, reading = state.run, alone = alone)
            } else {
                RunCard(entry.index, state.run)
            }
        }
        // a run's result stays until it is put away, over the list as the server is now
        is VpsState.Ended -> {
            ResultCard(entry, state)
            state.box?.let { Found(entry, it, profiles, alone = alone) }
        }
    }
}

/** F-ServerEmpty: no VPS yet, and the three steps to one. */
@Composable
private fun EmptyCard(onAdd: () -> Unit) {
    val colors = Csq.colors
    Card(gap = 10.dp) {
        Column(Modifier.fillMaxWidth().padding(vertical = 12.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Box(Modifier.size(52.dp).clip(Shape.context).background(colors.accentSoft), contentAlignment = Alignment.Center) {
                Icon(Icons.cloud, contentDescription = null, modifier = Modifier.size(24.dp), tint = colors.accentText)
            }
            Text(stringResource(R.string.server_empty_title), style = Type.cardTitle, color = colors.text, textAlign = TextAlign.Center)
            Text(stringResource(R.string.server_empty_text), style = Type.fact, color = colors.muted)
            Btn(stringResource(R.string.server_add_vps), onAdd, Modifier.fillMaxWidth(), kind = BtnKind.Primary, icon = Icons.plus)
        }
    }
}

/**
 * The VPS the tab is on: its name (its own, else its address) and what is known of it; a tap opens the list of them,
 * ⋮ its actions (F-VpsMenu).
 */
@Composable
private fun VpsHead(entry: VpsEntry, state: VpsState) {
    val colors = Csq.colors
    val nav = LocalNav.current
    var menu by rememberSaveable { mutableStateOf(false) }
    val line = vpsLine(entry, state, counts = false, ::clockText)
    val description = stringResource(R.string.server_vps_description, entry.title)
    Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        HeadBox(Icons.cloud, entry.title, line, description, Modifier.weight(1f)) { nav.open(Routes.vpsList()) }
        Box(Modifier.fillMaxHeight()) {
            Box(
                Modifier.width(52.dp).fillMaxHeight().clip(Shape.context).background(colors.raised)
                    .clickable(role = Role.Button, onClickLabel = stringResource(R.string.server_vps_actions)) { menu = true },
                contentAlignment = Alignment.Center,
            ) { Icon(Icons.more, contentDescription = stringResource(R.string.server_vps_actions), modifier = Modifier.size(22.dp), tint = colors.text) }
            VpsMenu(entry, state, menu) { menu = false }
        }
    }
}

/** What the tab shows, by name, and the way to another: a tap opens the list. */
@Composable
private fun HeadBox(icon: ImageVector, title: String, line: String, description: String, modifier: Modifier, onClick: () -> Unit) {
    val colors = Csq.colors
    Row(
        modifier.defaultMinSize(minHeight = 56.dp).clip(Shape.context).background(colors.surface).border(1.dp, colors.line, Shape.context)
            .clickable(role = Role.Button, onClickLabel = description, onClick = onClick)
            .padding(start = 14.dp, top = 10.dp, end = 10.dp, bottom = 10.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(icon, contentDescription = null, modifier = Modifier.size(22.dp), tint = colors.muted)
        Column(Modifier.weight(1f)) {
            Text(title, style = Type.bodyStrong, color = colors.text)
            Text(line, style = Type.sub, color = colors.muted)
        }
        Icon(Icons.chevrons, contentDescription = null, modifier = Modifier.size(18.dp), tint = colors.muted)
    }
}

/** ⋮ of a VPS (F-VpsMenu), [open] at where it stands. */
@Composable
private fun VpsMenu(entry: VpsEntry, state: VpsState, open: Boolean, close: () -> Unit) {
    val nav = LocalNav.current
    val store = LocalStore.current
    val deploy = LocalOwners.current.deploy
    val form by deploy.form.collectAsStateWithLifecycle()
    val hidden by remember(entry.index) { store.hiddenLeftovers(entry.index) }.collectAsStateWithLifecycle(initialValue = emptySet())
    Menu(open, close) {
        // a check while a run goes on here would take the run's place on the screen: it waits for the run's end
        val checking = state is VpsState.Checking || state is VpsState.Running
        MenuRow(Icons.refresh, stringResource(R.string.server_menu_recheck), null, enabled = !checking) {
            close()
            deploy.showForm(null)
            deploy.check(entry.index)
        }
        val out = state.list?.hideable.orEmpty().count { it in hidden }
        if (out > 0) MenuRow(Icons.eye, stringResource(R.string.server_menu_hidden, out), null) {
            close()
            TunnelManager.scope.launch { store.hideLeftovers(entry.index) { emptySet() } }
        }
        // «Вход без пароля» (P3 B4b-2): offered to a password login; once on, «Отключить» in its place. Not while
        // «Доступ по SSH» is the VPS's body: that form holds the sign-in it read, and saved it would write it back
        // over the key (the review's F1) — a VPS is checked, signed in to, first
        val accessShown = state is VpsState.Unchecked || form == entry.index.toString()
        if (accessShown) {
            // (nothing: the access form is on the screen)
        } else if (!entry.byKey) {
            MenuRow(Icons.key, stringResource(R.string.server_menu_key_on), stringResource(R.string.server_menu_key_on_sub), enabled = !checking) {
                close()
                nav.open(Routes.loginKey(entry.index, on = true))
            }
        } else if (entry.appKey) {
            MenuRow(Icons.key, stringResource(R.string.server_menu_key_off), stringResource(R.string.server_menu_key_off_sub), enabled = !checking) {
                close()
                nav.open(Routes.loginKey(entry.index, on = false))
            }
        }
        MenuRow(Icons.pencil, stringResource(R.string.server_menu_access), stringResource(R.string.server_menu_access_sub), enabled = !checking) {
            close()
            deploy.showForm(entry.index.toString())
        }
        MenuRow(Icons.pencil, stringResource(R.string.server_menu_rename), null) {
            close()
            nav.open(Routes.vpsRename(entry.index))
        }
        Hairline()
        MenuRow(Icons.trash, stringResource(R.string.server_menu_delete), stringResource(R.string.server_menu_delete_sub), danger = true) {
            close()
            nav.open(Routes.vpsDelete(entry.index))
        }
    }
}

/** A menu's row with a line under its name; a long line wraps, and the menu never runs past the screen (F-VpsMenu360). */
@Composable
internal fun MenuRow(icon: ImageVector?, title: String, sub: String?, enabled: Boolean = true, danger: Boolean = false, onClick: () -> Unit) {
    val colors = Csq.colors
    val ink = if (danger) colors.danger else colors.text
    DropdownMenuItem(
        enabled = enabled,
        leadingIcon = icon?.let { { Icon(it, contentDescription = null, modifier = Modifier.size(20.dp), tint = if (danger) colors.danger else colors.muted) } },
        text = {
            Column(Modifier.padding(vertical = 6.dp).widthIn(max = 260.dp)) {
                Text(title, style = Type.body, color = ink)
                if (sub != null) Text(sub, style = Type.sub, color = colors.muted)
            }
        },
        onClick = onClick,
    )
}

private const val DRAFT = "vps:"

/**
 * The one way the access form is opened, changed or left ([target]: a record's index, [DeployOwner.NEW_VPS], or null
 * for none): what was typed into the form it closes — its secrets, in memory — goes with it, so the next form, or
 * the next VPS to take a record's slot, never opens with another's password.
 */
internal fun DeployOwner.showForm(target: String?) {
    SecretDrafts.clear(DRAFT)
    form.value = target
}

/** «Сервер» on VPS [vps] alone: whatever form stood is left. */
internal fun DeployOwner.show(vps: Int) {
    showForm(null)
    picked.value = vps
    wide.value = false
}

/** «Сервер» on every VPS. */
internal fun DeployOwner.showAll() {
    showForm(null)
    wide.value = true
}

/** The memory-only half of the access form of [target] (a record's index, or [DeployOwner.NEW_VPS]): its secrets. */
internal object AccessDraft {
    fun key(target: String, field: String) = "$DRAFT$target:$field"
    const val PASSWORD = "password"
    const val PRIVATE_KEY = "key"
    const val PASSPHRASE = "passphrase"
    const val CERTIFICATE = "certificate"

    /** "1": sign in with the key; "0": with the password; untouched: as the record has it. */
    const val BY_KEY = "by-key"

    fun byKey(target: String, stored: Boolean): Boolean = SecretDrafts.typed(key(target, BY_KEY))?.let { it == "1" } ?: stored
}

/**
 * «Доступ по SSH» (F-ServerNew, F-ServerNewPassword): the VPS's address and who signs in, with the one button. Nothing
 * is stored while it is typed: «Проверить сервер» stores the form whole and checks. A password login has one password,
 * SSH's and sudo's alike; with a key the field is sudo's password, for a login that is not root.
 */
@Composable
private fun AccessForm(entry: VpsEntry?, canLeave: Boolean) {
    val store = LocalStore.current
    val owners = LocalOwners.current
    val deploy = owners.deploy
    val nav = LocalNav.current
    val context = LocalContext.current.applicationContext
    val target = entry?.index?.toString() ?: DeployOwner.NEW_VPS
    // what the record holds, secrets and all; nothing is drawn until it is read (a new VPS holds nothing)
    val stored by produceState<VpsAccess?>(if (entry == null) VpsAccess() else null, entry?.index) {
        if (entry != null) value = store.vpsAccess(entry.index) ?: VpsAccess()
    }
    val record = stored ?: return
    var name by rememberSaveable(target) { mutableStateOf<String?>(null) }
    var host by rememberSaveable(target) { mutableStateOf<String?>(null) }
    var port by rememberSaveable(target) { mutableStateOf<String?>(null) }
    var login by rememberSaveable(target) { mutableStateOf<String?>(null) }
    var asked by rememberSaveable(target) { mutableStateOf(false) }
    val byKey = AccessDraft.byKey(target, record.byKey)
    fun secret(field: String, kept: String): String = SecretDrafts.typed(AccessDraft.key(target, field)) ?: kept
    val access = VpsAccess(
        // the name as the record has it now: «Переименовать» may have changed it while the form stood
        name = name ?: entry?.name ?: record.name, host = host ?: record.host, sshPort = port ?: record.sshPort, login = login ?: record.login,
        password = secret(AccessDraft.PASSWORD, record.password), byKey = byKey,
        privateKey = secret(AccessDraft.PRIVATE_KEY, record.privateKey), keyPassphrase = secret(AccessDraft.PASSPHRASE, record.keyPassphrase),
        certificate = secret(AccessDraft.CERTIFICATE, record.certificate),
    )
    val hostError = stringResource(R.string.server_err_host).takeIf { asked && access.host.isBlank() }
    val portError = stringResource(R.string.server_err_port).takeIf { asked && access.sshPort.trim().toIntOrNull()?.let { it in 1..65535 } != true }
    val loginError = stringResource(R.string.server_err_login).takeIf { asked && access.login.isBlank() }
    val passwordError = stringResource(R.string.server_err_password).takeIf { asked && !byKey && access.password.isEmpty() }
    val keyError = stringResource(R.string.server_err_key).takeIf { asked && byKey && access.privateKey.isBlank() }
    fun leave() = deploy.showForm(null)
    // one «Проверить сервер» at a time: a second tap while the first is being stored would store a second record
    var storing by remember(target) { mutableStateOf(false) }
    Card {
        Text(stringResource(R.string.server_access_title), style = Type.cardTitle, color = Csq.colors.text, modifier = Modifier.semantics { heading() })
        Field(
            stringResource(R.string.server_field_name), access.name, { name = it },
            placeholder = stringResource(R.string.server_field_name_placeholder), hint = stringResource(R.string.server_field_name_hint),
        )
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Field(
                stringResource(R.string.server_field_host), access.host, { host = it.trim() }, Modifier.weight(2f), error = hostError,
                keyboard = KeyboardOptions(keyboardType = KeyboardType.Uri, autoCorrectEnabled = false),
            )
            Field(
                stringResource(R.string.server_field_port), access.sshPort, { typed -> port = typed.filter(Char::isDigit).take(5) }, Modifier.weight(1f),
                error = portError, keyboard = KeyboardOptions(keyboardType = KeyboardType.Number),
            )
        }
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Field(
                stringResource(R.string.server_field_login), access.login, { login = it.trim() }, Modifier.weight(1f), error = loginError,
                keyboard = KeyboardOptions(keyboardType = KeyboardType.Ascii, autoCorrectEnabled = false),
            )
            // a root login with the app's key keeps no password («Вход без пароля»): said as that, not as sudo's
            val rootByAppKey = byKey && record.appKeyPub.isNotEmpty() && access.privateKey == record.privateKey && access.login == "root"
            SecretField(
                stringResource(if (byKey && !rootByAppKey) R.string.server_field_sudo else R.string.server_field_password),
                AccessDraft.key(target, AccessDraft.PASSWORD), Modifier.weight(1f),
                placeholder = if (rootByAppKey) stringResource(R.string.server_key_no_password) else "",
                error = passwordError, hint = stringResource(R.string.server_field_sudo_hint).takeIf { byKey && !rootByAppKey }, stored = record.password,
            )
        }
        Row(Modifier.fillMaxWidth().defaultMinSize(minHeight = 44.dp), horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(stringResource(R.string.server_key_row), style = Type.body, color = Csq.colors.text)
                // the app's own key («Вход без пароля»): said as that; it is turned off in the VPS's menu, not changed here
                val appKey = byKey && record.appKeyPub.isNotEmpty() && access.privateKey == record.privateKey
                Text(
                    keyError ?: stringResource(if (appKey) R.string.server_key_app else if (byKey) R.string.server_key_set else R.string.server_key_none),
                    style = Type.sub, color = if (keyError != null) Csq.colors.danger else Csq.colors.muted,
                )
            }
            if (!(byKey && record.appKeyPub.isNotEmpty() && access.privateKey == record.privateKey)) {
                Btn(stringResource(if (byKey) R.string.server_key_change else R.string.action_add), { nav.open(Routes.sshKeys(target)) }, small = true)
            }
        }
    }
    Btn(
        stringResource(R.string.server_check),
        {
            asked = true
            val whole = access.host.isNotBlank() && access.login.isNotBlank() && access.sshPort.trim().toIntOrNull()?.let { it in 1..65535 } == true &&
                if (byKey) access.privateKey.isNotBlank() else access.password.isNotEmpty()
            if (whole && !storing) {
                storing = true
                // on the app's scope: asked for, the record is stored and its check runs whatever becomes of the screen
                TunnelManager.scope.launch(Dispatchers.Main) {
                    val index = store.saveVpsAccess(entry?.index, access)
                    if (index == null) {
                        storing = false
                        owners.messages.show(context.getString(R.string.server_no_slot))
                    } else {
                        // one of «Все серверы» is checked where it was: its form was opened from there
                        if (entry == null) deploy.show(index) else deploy.showForm(null)
                        deploy.check(index)
                    }
                }
            }
        },
        Modifier.fillMaxWidth(), kind = BtnKind.Primary, icon = Icons.search,
    )
    Text(
        stringResource(R.string.server_check_note), style = Type.sub, color = Csq.colors.muted, textAlign = TextAlign.Center,
        modifier = Modifier.fillMaxWidth(),
    )
    if (canLeave) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Center) { TextBtn(stringResource(R.string.action_cancel), ::leave) }
    }
}

/**
 * The check (F-ServerChecking, F-ServerCheckError, F-ServerCheckProblem; the operator, 2026-12-01, variant B): six rows,
 * the first two in turn, the inspection's four together; at its end each row says its own result. A failed check is the
 * same card in the error colour, with what to do and the way to do it.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun CheckCard(index: Int, progress: CheckProgress, sinceMs: Long?, tookMs: Long?) {
    val colors = Csq.colors
    val deploy = LocalOwners.current.deploy
    val failed = progress.failed
    val elapsed by produceState(tookMs ?: 0L, sinceMs, tookMs) {
        if (sinceMs != null) {
            while (true) {
                value = System.currentTimeMillis() - sinceMs
                delay(1_000)
            }
        }
    }
    Column(
        Modifier.fillMaxWidth().clip(Shape.card).background(colors.surface).border(1.dp, if (failed) colors.danger else colors.accent, Shape.card)
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            Text(
                stringResource(if (failed) R.string.server_check_failed_title else R.string.server_checking_title),
                style = Type.cardTitle, color = colors.text, modifier = Modifier.semantics { heading() },
            )
            Text(durationText(elapsed), style = Type.sub, color = colors.muted)
        }
        Steps(
            checkRows(progress).map { row ->
                Step(
                    row.id.title,
                    when (row.state) {
                        RowState.Done -> StepState.Done
                        RowState.Active -> StepState.Active
                        RowState.Pending -> StepState.Pending
                        RowState.Failed -> StepState.Failed
                    },
                    row.fact,
                )
            },
        )
        if (!failed) {
            Btn(stringResource(R.string.server_check_cancel), { deploy.cancel(index) }, small = true)
            return@Column
        }
        checkHelp(progress)?.let { help ->
            // a failure before the inspection's script ran has touched nothing either, and the card says so once
            Text("$help ${stringResource(R.string.server_unchanged)}", style = Type.sub, color = colors.text)
        }
        FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (checkAsksForAccess(progress)) {
                Btn(stringResource(R.string.server_edit_access), { deploy.showForm(index.toString()) }, small = true)
                Btn(stringResource(R.string.server_retry), { deploy.check(index) }, kind = BtnKind.Primary, small = true)
            } else {
                Btn(stringResource(R.string.server_check_again), { deploy.check(index) }, kind = BtnKind.Primary, small = true)
            }
        }
    }
    if (!failed) Text(stringResource(R.string.server_check_leave), style = Type.sub, color = colors.muted, modifier = Modifier.padding(horizontal = 6.dp))
}

/** A card that tells of one thing and offers what to do about it: a title, its text, its buttons at the right. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun NoteCard(icon: ImageVector, tint: Color, title: String, text: String, hint: String = "", actions: (@Composable () -> Unit)? = null) {
    val colors = Csq.colors
    Column(
        Modifier.fillMaxWidth().clip(Shape.card).background(colors.surface).border(1.dp, tint, Shape.card).padding(horizontal = 16.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Icon(icon, contentDescription = null, modifier = Modifier.size(22.dp), tint = tint)
            Column(Modifier.weight(1f)) {
                Text(title, style = Type.bodyStrong, color = colors.text)
                if (text.isNotEmpty()) Text(text, style = Type.sub, color = colors.text)
                if (hint.isNotEmpty()) Text(hint, style = Type.sub, color = colors.muted, modifier = Modifier.padding(top = 6.dp))
            }
        }
        if (actions != null) {
            FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End), verticalArrangement = Arrangement.spacedBy(8.dp)) { actions() }
        }
    }
}

/**
 * The run that ended well on VPS [vps] while it is said: for 5 s from its end, whatever draws it — a return to the tab
 * later shows nothing (§0 item 26, change 2; the operator, 2026-12-09: «display it for 5 seconds or so, and then hide»).
 */
@Composable
private fun rememberSaidOnce(vps: Int): GoodEnd? {
    val said by LocalOwners.current.deploy.goodEnd.collectAsStateWithLifecycle()
    val good = said?.takeIf { it.vps == vps } ?: return null
    // set from each end it says: the state is the composition's, and one made over an older end (gone by itself) would
    // otherwise keep the next end hidden
    val shown by produceState(System.currentTimeMillis() < good.atMs + GoodEnd.SHOWN_MS, good) {
        val left = good.atMs + GoodEnd.SHOWN_MS - System.currentTimeMillis()
        value = left > 0
        if (left > 0) {
            delay(left)
            value = false
        }
    }
    return good.takeIf { shown }
}

/** A good end's line over its list: what was done, on what, how long it took; no buttons — the list is the new state. */
@Composable
private fun SaidLine(good: GoodEnd) {
    val colors = Csq.colors
    val end = good.end
    Row(
        Modifier.fillMaxWidth().clip(Shape.card).background(if (end.ok) colors.okSoft else colors.raised)
            .semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite }.padding(horizontal = 14.dp, vertical = 12.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(Icons.check, contentDescription = null, modifier = Modifier.size(22.dp), tint = if (end.ok) colors.ok else colors.muted)
        Column(Modifier.weight(1f)) {
            Text(RunTexts.title(end), style = Type.bodyStrong, color = colors.text)
            Text(listOf(end.name, RunTexts.took(end.tookMs)).filter { it.isNotEmpty() }.joinToString(" · "), style = Type.sub, color = colors.muted)
        }
    }
}

/**
 * What the check found (F-Server, F-ServerSwg, F-ServerFoundOurs, F-ServerFound253, F-ServerBroken, F-ServerDrift): what
 * stops a new server here, if anything does (the operator, 2026-12-02: the list opens all the same); the box's own
 * problems; every installation as a card; and «Создать новый» where one can be made. Each server's «Подключиться» is
 * by the phone's state for it (§0 item 26, change 1); [reading]: a read-back under way, drawn in its server's card.
 */
@Composable
private fun Found(entry: VpsEntry, box: ServerBox, profiles: List<ServerProfile>, reading: RunProgress? = null, said: GoodEnd? = null, alone: Boolean = true) {
    val nav = LocalNav.current
    val owners = LocalOwners.current
    val store = LocalStore.current
    val vpn = LocalVpnStart.current
    val context = LocalContext.current.applicationContext
    val views = remember(box, entry, profiles) { InstanceViews.of(box, entry.index, entry.host, profiles) }
    // the tunnel as the cards say it: its state's word, and the connection it runs on — never its speeds, and outside the
    // views above, so a change of the state draws the cards' rows again and nothing else (the plan review's round 5)
    val tunnel = TunnelManager.connectionState.collectAsStateWithLifecycle()
    val waits = TunnelManager.waitSaid.collectAsStateWithLifecycle()
    val look by remember { derivedStateOf { TunnelLook.of(tunnel.value, ProxyWait.of(tunnel.value, waits.value)) } }
    val connection by store.connectionProfile.collectAsStateWithLifecycle(initialValue = null)
    val runsOn = connection?.takeIf { look.on }
    // null until read: a hidden leftover is not shown for a moment first
    val hidden by remember(entry.index) { store.hiddenLeftovers(entry.index) }.collectAsStateWithLifecycle(initialValue = null)
    // only what is still left of a server stays hidden: one restored, or removed for good, is forgotten
    LaunchedEffect(box, hidden) {
        if (hidden.orEmpty().any { it !in box.leftovers }) store.hideLeftovers(entry.index) { now -> now.filterTo(HashSet()) { it in box.leftovers } }
    }
    // what also stops an update is the stop to name: the card's second sentence is about it
    (box.coreStops.firstOrNull() ?: box.stops.firstOrNull())?.let { stop ->
        NoteCard(
            Icons.warning, Csq.colors.warn, stringResource(R.string.server_stop_title),
            ServerTexts.stop(stop).fact + ". " +
                stringResource(if (box.coreStops.isEmpty()) R.string.server_stop_works else R.string.server_stop_core),
        )
    }
    for (issue in box.issues) {
        val (title, text) = ServerTexts.issue(issue)
        NoteCard(
            Icons.warning, Csq.colors.warn, title, text,
            actions = if (issue.repairable) ({ Btn(stringResource(R.string.server_issue_fix), { nav.open(Routes.runConfirm(entry.index, Routes.CONFIRM_FIX, issue.code)) }, small = true) }) else null,
        )
    }
    for ((key, count) in KeepChoice.notices(box)) {
        NoteCard(
            Icons.warning, Csq.colors.warn, stringResource(if (count == 2) R.string.server_keep_two else R.string.server_keep_many),
            stringResource(R.string.server_keep_why),
        ) { Btn(stringResource(R.string.server_keep_choose), { nav.open(Routes.runConfirm(entry.index, Routes.CONFIRM_KEEP, key)) }, kind = BtnKind.Primary, small = true) }
    }
    // swgPanel here (card p3-create-swg, F-ServerNode): one card that holds its node's servers, which are no cards of their own
    val swgHost = box.swg?.takeIf { it.role != null }
    var removingSwg by rememberSaveable(entry.index) { mutableStateOf(false) }
    if (swgHost != null) {
        SwgPanelCard(
            entry.index, box, swgHost, onAdd = { nav.open(Routes.runConfirm(entry.index, Routes.CONFIRM_CREATE)) }, onRemove = { removingSwg = true },
            runsOn = runsOn, look = look, reading = reading, said = said,
        )
        if (removingSwg) {
            SwgRemoveDialog(entry.index, swgHost) { removingSwg = false }
        }
    }
    for (view in views) {
        if (swgHost != null && box.swgOwned(view.entry)) continue
        if (view.entry.installation.hides && (hidden?.contains(view.key) != false)) continue
        val slot = view.connectSlot(runsOn)
        Instance(
            entry.index, view, slot, look, reading?.takeIf { it.request.work == Work.Connect && it.request.target == view.key },
            said?.takeIf { it.connects && it.end.request.work == Work.Connect && it.end.request.target == view.key },
            onAction = { shown ->
                when (shown.action) {
                    // what changes nothing on the server asks nothing first: the journal is read, the connection is read back
                    Action.JOURNAL -> runCatching { Maintenance.idOf(view.entry.installation) }.getOrNull()?.let { id ->
                        owners.deploy.readJournal(entry.index, view.label, id)
                        nav.open(Routes.journal())
                    }
                    // (its own sheet: what stands there is read from the server first)
                    Action.CERTIFICATE -> nav.open(Routes.serverCert(entry.index, view.key))
                    // one handler, by the phone's state for this server, never by the button's words (§0 item 26)
                    Action.CONNECT -> when (slot) {
                        ConnectSlot.Refresh, ConnectSlot.ReadAndConnect -> startRun(
                            context, owners, entry.index, RunRequest(Work.Connect, view.key, profile = view.recordProfile?.index),
                            connects = slot == ConnectSlot.ReadAndConnect,
                        )
                        ConnectSlot.Connect -> view.recordProfile?.let { profile ->
                            TunnelManager.scope.launch(Dispatchers.Main) { connectTo(context, nav, owners, store, profile.index, vpn) }
                        }
                        ConnectSlot.On, null -> {}
                    }
                    // the draw of a move's new instance rides in the route: the question names it, and the run makes that one
                    // (one that would start beside another on its port: which of them works is asked first)
                    else -> nav.open(
                        if (KeepChoice.asks(box, view.entry, shown.action)) Routes.runConfirm(entry.index, Routes.CONFIRM_KEEP, view.key)
                        else Routes.runConfirm(entry.index, shown.action.name, view.key, Random.nextLong()),
                    )
                }
            },
            onRename = if (view.renames) ({ nav.open(Routes.serverRename(entry.index, view.key)) }) else null,
            onHide = if (view.entry.installation.hides) ({ TunnelManager.scope.launch { store.hideLeftovers(entry.index) { it + view.key } } }) else null,
        )
    }
    if (!alone) return
    if (box.canCreate) {
        Btn(
            stringResource(R.string.server_create), { nav.open(Routes.runConfirm(entry.index, Routes.CONFIRM_CREATE)) }, Modifier.fillMaxWidth(),
            kind = BtnKind.Tonal, icon = Icons.plus,
        )
    } else if (box.stops.isEmpty()) {
        // why no new server can be put here, in the engine's own words (a seventh of ours, no free subnet)
        box.noDraft?.let { reason ->
            Text(
                stringResource(R.string.server_no_create, reason), style = Type.sub, color = Csq.colors.muted, textAlign = TextAlign.Center,
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

internal fun Tone.chip(): ChipKind = when (this) {
    Tone.Ok -> ChipKind.Ok
    Tone.Warn -> ChipKind.Warn
    Tone.Danger -> ChipKind.Danger
    Tone.Accent -> ChipKind.Accent
    Tone.Muted -> ChipKind.Muted
}

/**
 * One server's card on VPS [vps]. Its «Подключиться» is [slot]'s (§0 item 26, change 1): the read-back under way in it
 * ([reading]) — the button busy and its rows over the actions, which go on with «Включаем VPN» while its end is said
 * ([started]); the VPN on its profile — Home's word for the tunnel ([look]) in the button's place; else the button.
 */
@Composable
private fun Instance(
    vps: Int, view: InstanceView, slot: ConnectSlot?, look: TunnelLook, reading: RunProgress?, started: GoodEnd?, onAction: (ShownAction) -> Unit,
    onRename: (() -> Unit)?, onHide: (() -> Unit)?,
) {
    val nav = LocalNav.current
    var menu by rememberSaveable(view.key) { mutableStateOf(false) }
    val panel = rememberPanelOpener(vps, view)
    val connecting = stringResource(R.string.server_card_connecting)
    val refreshing = stringResource(R.string.server_card_refreshing)
    val toPanel = stringResource(R.string.server_card_panel)
    val buttons = view.actions.map { action ->
        when {
            action.action != Action.CONNECT -> InstanceAction(action.text, action.primary, action.danger) { onAction(action) }
            reading != null -> InstanceAction(if (reading.connects) connecting else refreshing, primary = true, busy = true) {}
            // read back, the VPN being started (Android's questions may be over the card): still the one tap's, busy,
            // until the tunnel runs on it or the end is no longer said (the review's F4)
            started != null && slot != ConnectSlot.On -> InstanceAction(connecting, primary = true, busy = true) {}
            slot == ConnectSlot.On -> InstanceAction(look.label, busy = look.busy, status = look.tone.chip()) {}
            else -> InstanceAction(action.text, action.primary, action.danger) { onAction(action) }
        }
    }
    Box {
        InstanceCard(
            title = view.title,
            sub = view.sub,
            tag = view.tag,
            state = CardState(view.dot.chip(), view.word?.first ?: view.state.first, view.word?.let { it.first to it.second.chip() }),
            note = view.note,
            actions = if (view.opensPanel) buttons + InstanceAction(toPanel, busy = panel.opening, onClick = panel.open) else buttons,
            onMore = { menu = true },
            update = view.update?.let { Triple(it.sub.orEmpty(), it.text) { onAction(it) } },
            failure = panel.failure,
            progress = when {
                reading != null -> ({ Steps(RunTexts.connectRows(reading.written, reading.connects).map { it.step() }) })
                started != null -> {
                    val end = started.end
                    val vpn = if (slot == ConnectSlot.On && look.tone == Tone.Ok) RowState.Done else RowState.Active
                    ({ Steps(RunTexts.connectRows(RecordWritten(end.profile ?: -1, end.profileName, end.profileMade), true, vpn).map { it.step() }) })
                }
                else -> null
            },
        )
        // the menu opens at the card's own ⋮, at its right edge
        Box(Modifier.align(Alignment.BottomEnd).padding(end = 16.dp, bottom = 14.dp)) {
            Menu(menu, { menu = false }) {
                @Composable
                fun row(icon: ImageVector, text: String, sub: String? = null, danger: Boolean = false, run: () -> Unit) = MenuRow(icon, text, sub, danger = danger) {
                    menu = false
                    run()
                }
                if (onHide != null) row(Icons.eyeOff, stringResource(R.string.server_card_hide), run = onHide)
                row(Icons.info, stringResource(R.string.instance_details)) { nav.open(Routes.instanceDetails(vps, view.key)) }
                if (view.hasPanel) row(Icons.key, stringResource(R.string.server_panel_title)) { nav.open(Routes.panelAccess(vps, view.key)) }
                if (onRename != null) row(Icons.pencil, stringResource(R.string.server_title_rename), run = onRename)
                for (action in view.more) {
                    if (action.danger) Hairline()
                    row(action.action.icon(), action.text, action.sub, action.danger) { onAction(action) }
                }
            }
        }
    }
}

private fun Action.icon(): ImageVector = when (this) {
    Action.RESTART -> Icons.refresh
    Action.CERTIFICATE -> Icons.shield
    Action.INTO_DOCKER, Action.OUT_OF_DOCKER -> Icons.layers
    Action.JOURNAL -> Icons.list
    Action.REMOVE, Action.REMOVE_WITH_STORE, Action.REMOVE_LEFTOVERS -> Icons.trash
    else -> Icons.server
}

/** «Панель» of a card: [open] it, [opening] while its address is read from the server, [failure] why it did not open. */
private class PanelOpener(val opening: Boolean, val failure: String?, val open: () -> Unit)

/**
 * Opens [view]'s panel in the browser: at the address this phone's profile holds, else read over SSH, seconds of work the
 * button shows; kept nowhere. Left meanwhile, it opens nothing.
 */
@Composable
private fun rememberPanelOpener(vps: Int, view: InstanceView): PanelOpener {
    val store = LocalStore.current
    val deploy = LocalOwners.current.deploy
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var opening by remember(view.key) { mutableStateOf(false) }
    var failure by remember(view.key) { mutableStateOf<String?>(null) }
    val notOpened = stringResource(R.string.link_not_opened)
    val onlyThere = stringResource(R.string.server_panel_local)
    val unknown = stringResource(R.string.server_panel_unknown)
    return PanelOpener(opening, failure) {
        if (!opening) scope.launch {
            opening = true
            failure = null
            try {
                val held = view.panelHolder?.let { store.panelAccess(it.index) }
                val read = when {
                    held != null -> PanelRead.Read(held, local = false)
                    else -> view.panelReadId?.let { deploy.readPanel(vps, view.label, it) }
                }
                failure = when (read) {
                    is PanelRead.Read -> if (read.local) onlyThere else notOpened.takeUnless { context.openInBrowser(read.access.url) }
                    is PanelRead.Failed -> read.reason
                    else -> unknown
                }
            } finally {
                opening = false
            }
        }
    }
}

/** [url] in the browser; false where no app opens it. */
internal fun Context.openInBrowser(url: String): Boolean = runCatching {
    startActivity(Intent(Intent.ACTION_VIEW, url.toUri()).apply { addCategory(Intent.CATEGORY_BROWSABLE) })
}.isSuccess

/** «0:04»: how long a check has run, or ran. */
internal fun durationText(ms: Long): String = (ms / 1000).let { "${it / 60}:${(it % 60).toString().padStart(2, '0')}" }

private val CLOCK = DateTimeFormatter.ofPattern("HH:mm")
private val DAY_CLOCK = DateTimeFormatter.ofPattern("dd.MM HH:mm")

/** «20:33» of today; a day's date with it for an older moment. */
internal fun clockText(epochMs: Long): String {
    val at = Instant.ofEpochMilli(epochMs).atZone(ZoneId.systemDefault())
    return at.format(if (at.toLocalDate() == LocalDate.now()) CLOCK else DAY_CLOCK)
}

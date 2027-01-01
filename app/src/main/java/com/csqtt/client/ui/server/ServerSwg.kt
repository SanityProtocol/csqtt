package com.csqtt.client.ui.server

import android.content.Intent
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.csqtt.client.ConnectSlot
import com.csqtt.client.GoodEnd
import com.csqtt.client.R
import com.csqtt.deploy.inspect.SwgServer
import com.csqtt.client.ui.components.Sheet
import com.csqtt.client.ui.components.Tag
import com.csqtt.client.ui.components.StatusDot
import com.csqtt.client.ui.components.CardState
import com.csqtt.client.ui.components.CardHead
import com.csqtt.client.TAG_DOCKER
import com.csqtt.client.TAG_BARE
import com.csqtt.client.PanelAccess
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import com.csqtt.client.RecordWritten
import com.csqtt.client.RowState
import com.csqtt.client.RunProgress
import com.csqtt.client.RunRequest
import com.csqtt.client.RunTexts
import com.csqtt.client.ServerBox
import com.csqtt.client.ServerProfile
import com.csqtt.client.ServerTexts
import com.csqtt.client.SwgNodeAsk
import com.csqtt.client.SwgPanel
import com.csqtt.client.SwgRead
import com.csqtt.client.SwgRows
import com.csqtt.client.SwgServerAsk
import com.csqtt.client.SwgSpec
import com.csqtt.client.SwgTexts
import com.csqtt.client.Tone
import com.csqtt.client.TunnelLook
import com.csqtt.client.TunnelManager
import com.csqtt.client.VpsEntry
import com.csqtt.client.Work
import com.csqtt.client.copySensitive
import com.csqtt.client.ui.components.ActionsRow
import com.csqtt.client.ui.components.Btn
import com.csqtt.client.ui.components.BtnKind
import com.csqtt.client.ui.components.Card
import com.csqtt.client.ui.components.Cell
import com.csqtt.client.ui.components.Chip
import com.csqtt.client.ui.components.ChipKind
import com.csqtt.client.ui.components.DialogFrame
import com.csqtt.client.ui.components.Field
import com.csqtt.client.ui.components.IconBtn
import com.csqtt.client.ui.components.Loader
import com.csqtt.client.ui.components.RadioMark
import com.csqtt.client.ui.components.StatusPill
import com.csqtt.client.ui.components.Steps
import com.csqtt.client.ui.components.SwitchRow
import com.csqtt.client.ui.components.TextBtn
import com.csqtt.client.ui.components.ValueBox
import com.csqtt.client.ui.design.Csq
import com.csqtt.client.ui.design.Icons
import com.csqtt.client.ui.design.Type
import com.csqtt.client.ui.profiles.copiedText
import com.csqtt.client.ui.shell.LocalNav
import com.csqtt.client.ui.shell.LocalOwners
import com.csqtt.client.ui.shell.LocalStore
import com.csqtt.client.ui.shell.LocalVpnStart
import com.csqtt.client.ui.shell.SecretDrafts
import com.csqtt.client.ui.shell.connectTo
import com.csqtt.deploy.inspect.ServerTitle
import com.csqtt.deploy.inspect.SwgHost
import com.csqtt.deploy.plan.Manager
import com.csqtt.deploy.run.SwgInstall
import com.csqtt.deploy.run.SwgMaster
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/*
 * «Создать новый»: «Отдельно» or «На swgPanel» (card p3-create-swg; CREATE-NEW-PLAN §1.2–§1.8, boards F-CreateMaster,
 * F-CreateNode, F-CreateNodeCode, F-CreateOnNode, F-CreateOnNodeCode, F-NodeInstalled, F-ServerNode; the card's boards
 * variants/create-swg). What the form holds is the user's; what only the panel or the box can say they say, here.
 */

internal const val HOW_ALONE = "alone"
internal const val HOW_SWG = "swg"

/** The one choice (§1.2): «Отдельно» or «На swgPanel», the second's line saying what this server has. */
@Composable
internal fun HowChoice(how: String, onHow: (String) -> Unit, host: SwgHost?, aloneRefused: String?) {
    SectionLabel(stringResource(R.string.swg_how))
    Card(flush = true) {
        Cell(
            stringResource(R.string.swg_alone), sub = aloneRefused?.let { stringResource(R.string.swg_alone_off, it) } ?: stringResource(R.string.swg_alone_sub),
            selected = how == HOW_ALONE, onClick = if (aloneRefused == null) ({ onHow(HOW_ALONE) }) else null, leading = { RadioMark(how == HOW_ALONE) },
            divided = true,
        )
        val line = when (host?.role) {
            SwgHost.Role.MASTER -> stringResource(R.string.swg_on_master, host.version.ifEmpty { "?" })
            SwgHost.Role.NODE -> stringResource(R.string.swg_on_node, host.version.ifEmpty { "?" })
            SwgHost.Role.HOST -> stringResource(R.string.swg_on_host, host.version.ifEmpty { "?" })
            null -> stringResource(R.string.swg_on_none)
        }
        Cell(stringResource(R.string.swg_on), sub = line, selected = how == HOW_SWG, onClick = { onHow(HOW_SWG) }, leading = { RadioMark(how == HOW_SWG) })
    }
}

@Composable
private fun SectionLabel(text: String) {
    Text(text, style = Type.section, color = Csq.colors.muted, modifier = Modifier.padding(start = 4.dp, top = 4.dp))
}

/** «swgPanel на этом сервере» (F-CreateOnNode): what it is, from the inspection alone. */
@Composable
private fun HostFacts(host: SwgHost, box: ServerBox, nodeName: String?) {
    ValueBox {
        Column(Modifier.padding(horizontal = 14.dp, vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(R.string.swg_here), style = Type.bodyStrong, color = Csq.colors.text, modifier = Modifier.weight(1f))
                if (host.running) Chip(stringResource(R.string.swg_state_running), kind = ChipKind.Ok, dot = true, small = true)
                else Chip(stringResource(R.string.swg_state_stopped), kind = ChipKind.Warn, small = true)
            }
            val role = when {
                host.role == SwgHost.Role.MASTER && nodeName != null -> stringResource(R.string.swg_role_master_named, nodeName)
                host.role == SwgHost.Role.MASTER -> stringResource(R.string.swg_role_master)
                host.role == SwgHost.Role.HOST -> stringResource(R.string.swg_role_host)
                nodeName != null -> stringResource(R.string.swg_role_node_named, nodeName)
                else -> stringResource(R.string.swg_role_node)
            }
            val method = stringResource(if (host.method == SwgHost.Method.DOCKER) R.string.swg_method_docker else R.string.swg_method_bare)
            Text(listOf(role, stringResource(R.string.swg_facts_version, host.version.ifEmpty { "?" }), method).joinToString(" · "), style = Type.sub, color = Csq.colors.muted)
            val panel = host.pagesUrl ?: host.nodePanelUrl.takeIf { host.role == SwgHost.Role.NODE }
            Text(listOfNotNull(ServerTexts.system(box.preflight).ifEmpty { null }, panel?.let { stringResource(R.string.swg_facts_panel, it) }).joinToString(" · "),
                style = Type.sub, color = Csq.colors.muted)
        }
    }
}

/**
 * «На swgPanel» of VPS [vps]: swgPanel not here → «Шаг 1 из 2» (a master or a node); a panel alone → said; a node → the
 * server's form (its access read first: root's code on a master's box, the app's token or «Код из панели» for a node).
 */
@Composable
internal fun SwgCreateBody(vps: Int, entry: VpsEntry, box: ServerBox, title: String, close: () -> Unit) {
    val host = box.swg
    when (host?.role) {
        null -> SwgInstallBody(vps, entry, box, close)
        SwgHost.Role.HOST -> {
            HostFacts(host, box, null)
            Text(com.csqtt.client.DeployOwner.SWG_HOST_ONLY, style = Type.sub, color = Csq.colors.text)
            OpenPanelRow(host.pagesUrl)
            EndRow { TextBtn(stringResource(R.string.action_cancel), close) }
        }
        else -> SwgServerBody(vps, entry, box, host, title, close)
    }
}

@Composable
private fun OpenPanelRow(url: String?) {
    val context = LocalContext.current
    if (url == null) return
    Btn(stringResource(R.string.server_panel_open), {
        runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, url.toUri()).apply { addCategory(Intent.CATEGORY_BROWSABLE) }) }
    }, small = true, icon = Icons.external)
}

// ---- «Шаг 1 из 2»: a master or a node ---------------------------------------------------------------------------------

internal object SwgDrafts {
    fun key(vps: Int) = "swg:$vps:pass"

    /** A master's password, in memory while the form is open (SecretDrafts), drawn once; kept by the run before it starts. */
    fun password(vps: Int): String = SecretDrafts.typed(key(vps)) ?: SwgInstall.password().also { SecretDrafts.type(key(vps), it) }

    fun move(from: Int, to: Int) {
        SecretDrafts.clear(key(to))
        SecretDrafts.move(key(from), key(to))
    }
}

@Composable
private fun SwgInstallBody(vps: Int, entry: VpsEntry, box: ServerBox, close: () -> Unit) {
    val owners = LocalOwners.current
    val deploy = owners.deploy
    val store = LocalStore.current
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val panels by produceState<List<SwgPanel>?>(null) { value = store.swgPanels() }
    // (a record of this VPS's own panel, kept through a removal that kept its data, is no panel to join: V2-4)
    val known = panels?.filter { it.vps != vps } ?: return
    // a master where the app knows no panel, a node where it knows one (§1.5)
    // (what the VPS does not decide stays as it was set, whichever VPS the form goes on for: the role, the login, the certificate, Docker)
    var role by rememberSaveable { mutableStateOf(if (known.isEmpty()) "master" else "node") }
    val proposal = remember(vps) { SwgInstall.proposeMaster(box.preflight, box.inventory, entry.host, entry.title) }
    var address by rememberSaveable(vps) { mutableStateOf(proposal.address) }
    var port by rememberSaveable(vps) { mutableStateOf(proposal.port.toString()) }
    var user by rememberSaveable { mutableStateOf(proposal.user) }
    var password by remember(vps) { mutableStateOf(SwgDrafts.password(vps)) }
    var le by rememberSaveable { mutableStateOf(proposal.letsEncrypt) }
    // a login a removal kept: the install starts on the method that kept it (the verify's V-es-2)
    var docker by rememberSaveable { mutableStateOf(box.swg?.kept == setOf(SwgHost.Method.DOCKER)) }
    var nodeName by rememberSaveable(vps) { mutableStateOf(proposal.nodeName) }
    var endpoint by rememberSaveable(vps) { mutableStateOf(proposal.endpoint) }
    var unfolded by rememberSaveable(vps) { mutableStateOf(false) }
    // the panel added last is chosen: a code just read (§2.3a) or paired lands here chosen
    var panelId by rememberSaveable(vps) { mutableStateOf(known.lastOrNull()?.id.orEmpty()) }
    var code by rememberSaveable(vps) { mutableStateOf("") }
    var codeSaid by rememberSaveable(vps) { mutableStateOf("") }
    var pairing by remember { mutableStateOf(false) }
    var asked by rememberSaveable(vps) { mutableStateOf(false) }
    var all by remember(vps) { mutableStateOf(known) }
    val stop = SwgInstall.stops(box.preflight, box.swg, docker).firstOrNull()?.let { (s, d) -> SwgTexts.stop(s, d) }
    // a login a removal kept by the chosen method: that method's installer keeps it, given no password (KEEP_AUTH; the review's
    // R7); the other method's never sees it, and installs a login of the app's (the verify's V-es-2)
    val kept = (if (docker) SwgHost.Method.DOCKER else SwgHost.Method.BARE) in box.swg?.kept.orEmpty()

    SectionLabel(stringResource(R.string.swg_step1))
    Card(flush = true) {
        Cell(stringResource(R.string.swg_role_master), sub = stringResource(R.string.swg_master_sub), selected = role == "master", onClick = { role = "master" },
            leading = { RadioMark(role == "master") }, divided = true)
        Cell(stringResource(R.string.swg_role_node), sub = stringResource(R.string.swg_node_sub), selected = role == "node", onClick = { role = "node" },
            leading = { RadioMark(role == "node") })
    }
    val portN = port.toIntOrNull()?.takeIf { it in 1..65_535 }
    // the installers take ASCII only (v_name), and name the node after the hostname otherwise (the review's EK5)
    val nameOk = SwgInstall.nodeNameOk(nodeName)
    // run_recheck refuses a port any socket holds, UDP too (EK7)
    val portBusy = portN == null || box.inventory.listens.any { it.port == portN }
    // a bare `admin` is rewritten to adminNNN by both installers (the review's U4)
    val userOk = user.isNotBlank() && user != "admin"
    val passwordOk = password.length >= 8
    val panel = all.firstOrNull { it.id == panelId }
    // the name first (card p3-server-title): swgPanel's own name of this server, a master's node included
    Field(stringResource(R.string.swg_node_name), nodeName, { nodeName = it.take(40) },
        error = stringResource(R.string.swg_node_name_bad).takeIf { asked && !nameOk }, hint = stringResource(R.string.swg_node_name_hint))
    if (role == "master") {
        SectionLabel(stringResource(R.string.swg_sec_panel))
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Field(stringResource(R.string.swg_panel_address), address, { address = it.trim() }, Modifier.weight(2f),
                error = stringResource(R.string.swg_address_bad).takeIf { asked && address.isBlank() },
                hint = stringResource(R.string.server_create_address_hint), keyboard = KeyboardOptions(keyboardType = KeyboardType.Uri, autoCorrectEnabled = false))
            Field(stringResource(R.string.swg_port), port, { port = it.filter(Char::isDigit).take(5) }, Modifier.weight(1f),
                error = stringResource(R.string.swg_port_busy).takeIf { asked && portBusy },
                keyboard = KeyboardOptions(keyboardType = KeyboardType.Number))
        }
        if (kept) {
            Text(stringResource(R.string.swg_kept_login), style = Type.sub, color = Csq.colors.muted)
        } else Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Field(stringResource(R.string.swg_login), user, { user = it.filter { c -> c in 'a'..'z' || c in 'A'..'Z' || c in '0'..'9' || c == '_' || c == '-' }.take(32) },
                Modifier.weight(1f), error = stringResource(R.string.swg_login_bad).takeIf { asked && !userOk },
                keyboard = KeyboardOptions(keyboardType = KeyboardType.Ascii, autoCorrectEnabled = false))
            // letters, digits, `.`, `_`, `-`: a Docker .env takes the password unquoted, where compose reads `$` as a variable (U17)
            Field(stringResource(R.string.swg_password), password, {
                password = it.filter { c -> c in 'a'..'z' || c in 'A'..'Z' || c in '0'..'9' || c in "._-" }.take(64); SecretDrafts.type(SwgDrafts.key(vps), password)
            },
                Modifier.weight(1f), mono = true, error = stringResource(R.string.swg_password_short).takeIf { asked && !passwordOk },
                trailing = { IconBtn(Icons.refresh, stringResource(R.string.swg_password_new), { password = SwgInstall.password(); SecretDrafts.type(SwgDrafts.key(vps), password) }, small = true) })
        }
    } else {
        SectionLabel(stringResource(R.string.swg_sec_yours))
        if (asked && panel == null) Text(stringResource(R.string.swg_panel_none), style = Type.sub, color = Csq.colors.danger)
        if (all.isNotEmpty()) {
            Card(flush = true) {
                all.forEachIndexed { i, p ->
                    Cell(p.url.ifEmpty { p.id }, selected = panelId == p.id, onClick = { panelId = p.id }, leading = { RadioMark(panelId == p.id) },
                        divided = i < all.lastIndex)
                }
            }
        }
        Field(
            stringResource(R.string.swg_code), code, { code = it.trim(); codeSaid = "" }, mono = true,
            error = codeSaid.ifEmpty { null }, hint = stringResource(R.string.swg_code_hint),
            trailing = {
                IconBtn(Icons.clipboard, stringResource(R.string.swg_code_paste), { code = copiedText(context); codeSaid = "" }, small = true)
            },
        )
        if (code.isNotEmpty()) {
            Btn(stringResource(R.string.swg_code_take), {
                pairing = true
                scope.launch {
                    val (p, said) = deploy.swgPair(code)
                    pairing = false
                    if (p != null) {
                        all = store.swgPanels()
                        panelId = p.id
                        code = ""
                    } else codeSaid = said
                }
            }, small = true, busy = pairing, enabled = !pairing)
        }
    }
    SectionLabel(stringResource(R.string.server_create_sec_options))
    ValueBox {
        Column(Modifier.padding(horizontal = 14.dp, vertical = 2.dp)) {
            if (role == "master") SwitchRow(stringResource(R.string.swg_le), le, { le = it }, sub = stringResource(R.string.swg_le_sub), modifier = Modifier.padding(vertical = 4.dp))
            SwitchRow(stringResource(R.string.swg_docker), docker, { docker = it }, modifier = Modifier.padding(vertical = 4.dp))
            Row(
                Modifier.fillMaxWidth().defaultMinSize(minHeight = 48.dp).clickable(role = Role.Button) { unfolded = !unfolded },
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    Text(stringResource(R.string.swg_endpoint_row), style = Type.body, color = Csq.colors.text)
                    Text(stringResource(R.string.swg_endpoint_auto, endpoint), style = Type.sub, color = Csq.colors.muted)
                }
                Icon(if (unfolded) Icons.chevronUp else Icons.chevronDown, null, Modifier.size(18.dp), tint = Csq.colors.muted)
            }
            if (unfolded) {
                Field(stringResource(R.string.swg_endpoint), endpoint, { endpoint = it.trim() }, modifier = Modifier.padding(bottom = 10.dp),
                    keyboard = KeyboardOptions(keyboardType = KeyboardType.Uri, autoCorrectEnabled = false))
            }
        }
    }
    // over a kept login the installer reads its user from it: given a bare `admin`, as by hand
    val master = SwgMaster(address, portN ?: 0, le, if (kept) SwgInstall.KEPT_USER else user, nodeName, endpoint, docker)
    ValueBox {
        Column(Modifier.padding(horizontal = 14.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(stringResource(R.string.swg_will), style = Type.bodyStrong, color = Csq.colors.text)
            Text(
                if (role == "master") stringResource(if (kept) R.string.swg_will_master_kept else R.string.swg_will_master,
                    "https://$address" + (portN?.takeIf { it != 443 }?.let { ":$it" } ?: ""))
                else stringResource(R.string.swg_will_node, nodeName, panel?.url?.ifEmpty { null } ?: panel?.id.orEmpty()),
                style = Type.sub, color = Csq.colors.text,
            )
            Text(stringResource(R.string.swg_changes), style = Type.bodyStrong, color = Csq.colors.text, modifier = Modifier.padding(top = 6.dp))
            Text(stringResource(if (role == "master") R.string.swg_changes_master else R.string.swg_changes_node), style = Type.sub, color = Csq.colors.text)
            if (role == "master") {
                portN?.let { Text(stringResource(R.string.swg_changes_port, it.toString()), style = Type.sub, color = Csq.colors.text) }
                if (le) Text(stringResource(R.string.swg_changes_80), style = Type.sub, color = Csq.colors.text)
            }
            Text(stringResource(R.string.server_confirm_unchanged), style = Type.bodyStrong, color = Csq.colors.text, modifier = Modifier.padding(top = 6.dp))
            for (line in com.csqtt.client.CreateSummary.unchanged(box)) Text(line, style = Type.sub, color = Csq.colors.text)
            Text(stringResource(R.string.swg_next), style = Type.sub, color = Csq.colors.muted, modifier = Modifier.padding(top = 4.dp))
        }
    }
    stop?.let { Text(it, style = Type.sub, color = Csq.colors.danger) }
    EndRow {
        TextBtn(stringResource(R.string.action_cancel), close)
        Btn(
            stringResource(R.string.swg_install),
            {
                asked = true
                // every field that keeps it back says so under it (the review's U5); a master's node name is checked too (U20)
                val ready = stop == null && nameOk && if (role == "master") address.isNotBlank() && !portBusy && (kept || (userOk && passwordOk)) else panel != null
                if (ready) {
                    val spec = if (role == "master") SwgSpec(master = master) else SwgSpec(node = SwgNodeAsk(panelId, nodeName, docker, endpoint))
                    if (deploy.run(vps, RunRequest(Work.SwgInstall, swg = spec), swgPassword = password.takeIf { role == "master" && !kept })) {
                        SecretDrafts.clear(SwgDrafts.key(vps))
                        deploy.picked.value = vps
                        close()
                    } else {
                        val where = deploy.vpsTitle(deploy.active.value)
                        owners.messages.show(if (where.isEmpty()) context.getString(R.string.server_run_wait) else context.getString(R.string.server_run_busy, where))
                    }
                }
            },
            kind = BtnKind.Primary, modifier = Modifier.widthIn(min = 170.dp), enabled = stop == null,
        )
    }
}

// ---- a node is here: «Сервер CSQTT» (F-CreateOnNode), or its access first (F-CreateOnNodeCode) --------------------------

@Composable
private fun SwgServerBody(vps: Int, entry: VpsEntry, box: ServerBox, host: SwgHost, title: String, close: () -> Unit) {
    val owners = LocalOwners.current
    val deploy = owners.deploy
    val context = LocalContext.current
    val reads by deploy.swgReads.collectAsStateWithLifecycle()
    val read = reads[vps]
    LaunchedEffect(vps) { if (read == null || read is SwgRead.Failed) deploy.swgRead(vps) }
    HostFacts(host, box, (read as? SwgRead.Ready)?.node?.name)
    when (read) {
        null, SwgRead.Reading -> Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
            Loader(18.dp, Csq.colors.muted)
            Text(stringResource(R.string.swg_reading), style = Type.sub, color = Csq.colors.muted)
        }
        is SwgRead.Failed -> {
            Text(read.reason, style = Type.sub, color = Csq.colors.danger)
            EndRow {
                TextBtn(stringResource(R.string.action_cancel), close)
                Btn(stringResource(R.string.swg_read_again), { deploy.swgRead(vps) }, kind = BtnKind.Primary)
            }
        }
        is SwgRead.NeedCode -> {
            var code by rememberSaveable(vps) { mutableStateOf("") }
            SectionLabel(stringResource(R.string.swg_sec_access))
            Text(read.said.ifEmpty { stringResource(R.string.swg_code_need) }, style = Type.sub, color = if (read.said.isEmpty()) Csq.colors.text else Csq.colors.danger)
            Field(stringResource(R.string.swg_code), code, { code = it.trim() }, mono = true, hint = stringResource(R.string.swg_code_hint),
                trailing = { IconBtn(Icons.clipboard, stringResource(R.string.swg_code_paste), { code = copiedText(context) }, small = true) })
            EndRow {
                TextBtn(stringResource(R.string.action_cancel), close)
                Btn(stringResource(R.string.swg_code_take), { deploy.swgRead(vps, code) }, kind = BtnKind.Primary, enabled = code.isNotEmpty())
            }
        }
        is SwgRead.Ready -> SwgServerForm(vps, entry, box, read, ServerTitle.clean(title), close)
    }
}

@Composable
private fun SwgServerForm(vps: Int, entry: VpsEntry, box: ServerBox, read: SwgRead.Ready, title: String, close: () -> Unit) {
    val owners = LocalOwners.current
    val deploy = owners.deploy
    val context = LocalContext.current
    val d = read.defaults
    if (d == null) {
        Text(read.why, style = Type.sub, color = Csq.colors.danger)
        EndRow {
            TextBtn(stringResource(R.string.action_cancel), close)
            Btn(stringResource(R.string.swg_read_again), { deploy.swgRead(vps) }, kind = BtnKind.Primary)
        }
        return
    }
    var host by rememberSaveable(vps, read.node.id) { mutableStateOf(d.host.takeIf { it != "0.0.0.0" } ?: entry.host) }
    var port by rememberSaveable(vps, read.node.id) { mutableStateOf(d.port.toString()) }
    var subnet by rememberSaveable(vps, read.node.id) { mutableStateOf(d.subnet) }
    var iface by rememberSaveable(vps, read.node.id) { mutableStateOf(d.iface) }
    var asked by rememberSaveable(vps) { mutableStateOf(false) }
    val portN = port.toIntOrNull()?.takeIf { it in 1..65_535 }
    // the one check on the phone before the request (§1.4): against what this box's inspection says is claimed
    val problems = buildMap {
        if (host.isBlank() || host.any(Char::isWhitespace)) put("host", context.getString(R.string.swg_address_bad))
        if (portN == null || box.inventory.listens.any { it.proto.startsWith("udp") && it.port == portN }) put("port", context.getString(R.string.swg_port_busy))
        if (!Regex("^[A-Za-z0-9][A-Za-z0-9_-]{0,14}$").matches(iface) || box.inventory.tuns.any { it.name == iface }) put("iface", context.getString(R.string.swg_iface_bad))
        if (!Regex("""^\d{1,3}\.\d{1,3}\.\d{1,3}\.0/24$""").matches(subnet)) put("subnet", context.getString(R.string.swg_subnet_bad))
    }
    fun err(f: String) = problems[f]?.takeIf { asked }
    SectionLabel(stringResource(R.string.swg_sec_server))
    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        Field(stringResource(R.string.server_create_connect), host, { host = it.trim() }, Modifier.weight(2f), error = err("host"),
            hint = stringResource(R.string.server_create_address_hint), keyboard = KeyboardOptions(keyboardType = KeyboardType.Uri, autoCorrectEnabled = false))
        Field(stringResource(R.string.server_create_udp), port, { port = it.filter(Char::isDigit).take(5) }, Modifier.weight(1f), error = err("port"),
            hint = stringResource(R.string.server_create_free_port).takeIf { err("port") == null }, keyboard = KeyboardOptions(keyboardType = KeyboardType.Number))
    }
    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        Field(stringResource(R.string.server_create_subnet), subnet, { subnet = it.trim() }, Modifier.weight(2f), error = err("subnet"), mono = true,
            hint = stringResource(R.string.server_create_free_subnet).takeIf { err("subnet") == null })
        Field(stringResource(R.string.server_create_iface), iface, { iface = it.trim().take(15) }, Modifier.weight(1f), error = err("iface"), mono = true,
            hint = stringResource(R.string.server_create_free_iface).takeIf { err("iface") == null })
    }
    val store = LocalStore.current
    // (a profile an earlier server of this name left on the phone is the one that is written: it keeps its name where none is typed)
    val linked by store.swgServerProfiles.collectAsStateWithLifecycle(initialValue = emptyList())
    val left = linked.firstOrNull { it.second == com.csqtt.client.SwgRef(read.panel.id, read.node.id, iface) }?.first?.name
    val profileName by produceState("", vps, title, left) { value = if (title.isEmpty() && left != null) left else store.newServerProfileName(vps, title) }
    ValueBox {
        Column(Modifier.padding(horizontal = 14.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(stringResource(R.string.swg_will), style = Type.bodyStrong, color = Csq.colors.text)
            Text(stringResource(R.string.swg_will_server, host, port, iface, profileName), style = Type.sub, color = Csq.colors.text)
            Text(stringResource(R.string.server_confirm_unchanged), style = Type.bodyStrong, color = Csq.colors.text, modifier = Modifier.padding(top = 6.dp))
            for (line in com.csqtt.client.CreateSummary.unchanged(box)) Text(line, style = Type.sub, color = Csq.colors.text)
            Text("• " + stringResource(R.string.swg_changes_server, port), style = Type.sub, color = Csq.colors.text, modifier = Modifier.padding(top = 4.dp))
        }
    }
    EndRow {
        TextBtn(stringResource(R.string.action_cancel), close)
        Btn(
            stringResource(R.string.server_create_install_swg),
            {
                asked = true
                if (problems.isEmpty() && portN != null) {
                    val ask = SwgServerAsk(read.panel.id, read.node.id, iface, host, portN, subnet, title)
                    if (deploy.run(vps, RunRequest(Work.SwgCreate, swg = SwgSpec(server = ask)))) {
                        deploy.picked.value = vps
                        close()
                    }
                    else {
                        val where = deploy.vpsTitle(deploy.active.value)
                        owners.messages.show(if (where.isEmpty()) context.getString(R.string.server_run_wait) else context.getString(R.string.server_run_busy, where))
                    }
                }
            },
            kind = BtnKind.Primary, modifier = Modifier.widthIn(min = 140.dp),
        )
    }
}

// ---- the list: the panel card (F-ServerNode) ---------------------------------------------------------------------------

/**
 * swgPanel on this VPS as one card that HOLDS its servers (the operator, 2026-12-01; its look, 2027-01-01): its head — the
 * icon with the dot, the name, the address, the release and how it is installed — opens the panel as one target; ⋮ has
 * «Подробнее», «Доступ к панели» (a master this app installed) and «Удалить с сервера». Then each server of its node with
 * «Подключиться» and «В панели», the rest behind its ⋮ (card p3-swg-actions); «Ещё один CSQTT в панель», or «Подключить
 * панель» where the app has no access to it.
 */
@Composable
internal fun SwgPanelCard(
    vps: Int, box: ServerBox, host: SwgHost, onAdd: () -> Unit, onRemove: () -> Unit,
    runsOn: Int? = null, look: TunnelLook? = null, reading: RunProgress? = null, said: GoodEnd? = null,
) {
    val context = LocalContext.current
    val owners = LocalOwners.current
    val store = LocalStore.current
    val nav = LocalNav.current
    val vpn = LocalVpnStart.current
    // the profiles the app wrote for swgPanel servers, with their refs (card p3-swg-connect)
    val swgProfiles by store.swgServerProfiles.collectAsStateWithLifecycle(initialValue = emptyList())
    val profiles = swgProfiles.map { it.first }
    val refs = swgProfiles.associate { it.first.index to it.second }
    val panels by produceState<List<SwgPanel>>(emptyList(), vps) { value = store.swgPanels() }
    val access = panels.any { it.vps == vps || (it.url.isNotEmpty() && it.url.trimEnd('/').equals(host.nodePanelUrl.trimEnd('/'), ignoreCase = true)) }
    // read again when a check settles a lost install's login (the verify's V-owner-5)
    val settled by owners.deploy.swgLogins.collectAsStateWithLifecycle()
    val login by produceState(Pair("", ""), vps, settled) { value = store.swgPanelLogin(vps) }
    var menu by rememberSaveable(vps) { mutableStateOf(false) }
    var showAccess by rememberSaveable(vps) { mutableStateOf(false) }
    var showDetails by rememberSaveable(vps) { mutableStateOf(false) }
    val url = host.pagesUrl ?: host.nodePanelUrl.takeIf { it.startsWith("https://") }
    val state = if (host.running) CardState(ChipKind.Ok, stringResource(R.string.swg_state_running)) else stringResource(R.string.swg_state_stopped).let {
        CardState(ChipKind.Danger, it, it to ChipKind.Danger)
    }
    if (showDetails) SwgDetailsSheet(host) { showDetails = false }
    if (showAccess) Sheet(onDismiss = { showAccess = false }, title = stringResource(R.string.swg_access), subtitle = stringResource(R.string.swg_name)) {
        ValueBox { PanelAccessRows(PanelAccess(url.orEmpty(), login.first, login.second), titled = false) }
        EndRow { Btn(stringResource(R.string.action_close), { showAccess = false }, modifier = Modifier.widthIn(min = 140.dp)) }
    }
    Card(flush = true, gap = 0.dp) {
        Row(Modifier.fillMaxWidth().padding(end = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            SwgHead(host, url, state, Modifier.weight(1f))
            Box {
                IconBtn(Icons.more, stringResource(R.string.swg_more), { menu = true }, small = true)
                com.csqtt.client.ui.components.Menu(menu, { menu = false }) {
                    MenuRow(Icons.info, stringResource(R.string.instance_details), null) { menu = false; showDetails = true }
                    if (login.first.isNotEmpty()) MenuRow(Icons.key, stringResource(R.string.swg_access), null) { menu = false; showAccess = true }
                    com.csqtt.client.ui.tunnel.Hairline()
                    MenuRow(Icons.trash, stringResource(R.string.swg_remove), null, danger = true) { menu = false; onRemove() }
                }
            }
        }
        // what the rows can do through the panel (card p3-swg-actions): asked once for a list, on the screen
        val nodes by owners.deploy.swgNodes.collectAsStateWithLifecycle()
        val node = nodes[vps]
        val active by owners.deploy.active.collectAsStateWithLifecycle()
        // (again once a run on this VPS is over and left nothing of the panel's behind)
        LaunchedEffect(vps, box, node == null, active == vps) { owners.deploy.swgLook(vps) }
        val connecting = stringResource(R.string.server_card_connecting)
        val refreshing = stringResource(R.string.server_card_refreshing)
        host.servers.forEach { server -> key(server.iface) {
            val acts = SwgRows.acts(node, server)
            var more by rememberSaveable { mutableStateOf(false) }
            // a standalone card's «Подключиться», by the phone's state for this server (card p3-swg-connect)
            val mine = SwgRows.profiles(vps, server.iface, profiles, refs)
            val slot = SwgRows.slot(mine, server.port, runsOn)
            val running = reading?.takeIf { it.request.work == Work.SwgConnect && it.request.target == server.iface }
            val started = said?.takeIf { it.connects && it.end.request.work == Work.SwgConnect && it.end.request.target == server.iface }
            fun start(connects: Boolean) {
                if (!owners.deploy.swgConnect(vps, server.iface, connects)) owners.messages.show(context.getString(R.string.server_run_wait))
            }
            var details by rememberSaveable { mutableStateOf(false) }
            val title = SwgRows.title(node, server.iface).ifEmpty { stringResource(R.string.swg_server_plain) }
            if (details) SwgServerDetailsSheet(title, server) { details = false }
            com.csqtt.client.ui.tunnel.Hairline()
            Column(
                Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                val word = when {
                    acts.leaving -> stringResource(R.string.swg_server_leaving) to ChipKind.Warn
                    !server.running -> stringResource(R.string.swg_server_stopped) to ChipKind.Muted
                    slot == ConnectSlot.Refresh -> stringResource(R.string.swg_profile_stale) to ChipKind.Warn
                    else -> null
                }
                CardHead(title, server.iface, null, CardState(word?.second ?: ChipKind.Ok, word?.first ?: stringResource(R.string.swg_state_running), word))
                if (acts.leaving) {
                    Text(stringResource(R.string.swg_server_leaving_text), style = Type.sub, color = Csq.colors.text)
                    return@Column
                }
                SwgRows.note(mine, server.port)?.let { Text(it, style = Type.sub, color = Csq.colors.text) }
                when {
                    running != null -> Steps(RunTexts.connectRows(running.written, running.connects, work = Work.SwgConnect).map { it.step() })
                    started != null -> {
                        val end = started.end
                        val on = if (slot == ConnectSlot.On && look?.tone == Tone.Ok) RowState.Done else RowState.Active
                        Steps(RunTexts.connectRows(RecordWritten(end.profile ?: -1, end.profileName, end.profileMade), true, on, Work.SwgConnect).map { it.step() })
                    }
                }
                val stopped = running == null && started == null && slot != ConnectSlot.On && slot != ConnectSlot.Refresh && !server.running
                val inPanel = {
                    SwgRows.page(host, node, server.iface)?.let { context.openInBrowser(it) }
                    Unit
                }
                // ⋮ as a standalone card's
                val menu = @Composable {
                    Box {
                        IconBtn(Icons.more, stringResource(R.string.instance_more), { more = true }, outlined = true)
                        com.csqtt.client.ui.components.Menu(more, { more = false }) {
                            MenuRow(Icons.info, stringResource(R.string.instance_details), null) { more = false; details = true }
                            if (acts.rename) MenuRow(Icons.pencil, stringResource(R.string.server_title_rename), null) {
                                more = false
                                nav.open(com.csqtt.client.ui.shell.Routes.serverRename(vps, server.iface, onPanel = true))
                            }
                            if (acts.restart) MenuRow(Icons.refresh, stringResource(R.string.swg_restart), null) {
                                more = false
                                nav.open(com.csqtt.client.ui.shell.Routes.runConfirm(vps, com.csqtt.client.ui.shell.Routes.CONFIRM_SWG_RESTART, server.iface))
                            }
                            if (acts.remove) {
                                com.csqtt.client.ui.tunnel.Hairline()
                                MenuRow(Icons.trash, stringResource(R.string.swg_remove_action), null, danger = true) {
                                    more = false
                                    nav.open(com.csqtt.client.ui.shell.Routes.runConfirm(vps, com.csqtt.client.ui.shell.Routes.CONFIRM_SWG_REMOVE, server.iface))
                                }
                            }
                        }
                    }
                }
                val opens = SwgRows.page(host, node, server.iface) != null
                // a stopped server: nothing to connect to — it is started in the panel (the review's F1)
                if (stopped) Text(stringResource(R.string.swg_server_start_in_panel), style = Type.sub, color = Csq.colors.muted)
                ActionsRow(hasMore = true) {
                    val wide = Modifier.defaultMinSize(minHeight = 40.dp)
                    when {
                        stopped -> {}
                        running != null -> Btn(if (running.connects) connecting else refreshing, {}, wide, kind = BtnKind.Primary, small = true, busy = true)
                        // read back, the VPN being started: still the one tap's, busy, until the tunnel runs on it (as a card's F4)
                        started != null && slot != ConnectSlot.On -> Btn(connecting, {}, wide, kind = BtnKind.Primary, small = true, busy = true)
                        slot == ConnectSlot.On && look != null -> StatusPill(look.label, look.tone.chip(), look.busy, wide)
                        // the panel moved the server's port: the profile read again, the VPN left as it is
                        slot == ConnectSlot.Refresh -> Btn(stringResource(R.string.home_refresh_server), { start(connects = false) }, wide, kind = BtnKind.Primary, small = true)
                        // its profile on the phone: the pick and the start, no SSH
                        slot == ConnectSlot.Connect -> Btn(stringResource(R.string.swg_connect), {
                            mine.firstOrNull()?.let { profile -> TunnelManager.scope.launch(Dispatchers.Main) { connectTo(context, nav, owners, store, profile.index, vpn) } }
                        }, wide, kind = BtnKind.Primary, small = true)
                        // none: this phone's device in the panel, the profile, the VPN — in this row
                        else -> Btn(stringResource(R.string.swg_connect), { start(connects = true) }, wide, kind = BtnKind.Primary, small = true)
                    }
                    if (opens) Btn(stringResource(R.string.swg_in_panel), inPanel, wide, small = true)
                    menu()
                }
            }
        } }
        com.csqtt.client.ui.tunnel.Hairline()
        Row(
            Modifier.fillMaxWidth().clickable(role = Role.Button, onClick = onAdd).defaultMinSize(minHeight = 48.dp)
                .padding(horizontal = 16.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Icon(if (access) Icons.plus else Icons.link, null, Modifier.size(18.dp), tint = Csq.colors.accentText)
            Column {
                Text(stringResource(if (!access) R.string.swg_connect_panel else if (host.servers.isEmpty()) R.string.swg_add_server else R.string.swg_add_server_more), style = Type.bodyStrong, color = Csq.colors.accentText)
                // a master on this box is reached through it: no code (the review's U19)
                if (!access && host.role != SwgHost.Role.MASTER) Text(stringResource(R.string.swg_connect_panel_sub), style = Type.sub, color = Csq.colors.muted)
            }
        }
    }
}

/** The panel card's head, one target that opens the panel at [url]; with no address known it is no button. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SwgHead(host: SwgHost, url: String?, state: CardState, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val messages = LocalOwners.current.messages
    val notOpened = stringResource(R.string.link_not_opened)
    val open = stringResource(R.string.server_panel_open)
    Row(
        modifier.then(
            if (url == null) Modifier else Modifier.clickable(role = Role.Button, onClickLabel = open) { if (!context.openInBrowser(url)) messages.show(notOpened) },
        ).padding(start = 16.dp, end = 8.dp, top = 14.dp, bottom = 14.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(26.dp)) {
            Icon(Icons.layers, null, Modifier.size(24.dp), tint = Csq.colors.accentText)
            StatusDot(state.dot, state.spoken, Modifier.align(Alignment.BottomEnd).border(1.5.dp, Csq.colors.surface, CircleShape))
        }
        Column(Modifier.weight(1f)) {
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(R.string.swg_name), style = Type.bodyStrong, color = Csq.colors.text)
                if (url != null) Icon(Icons.external, null, Modifier.size(14.dp), tint = Csq.colors.muted)
            }
            // where it is, without the scheme and the path: the whole of it is in «Доступ к панели»
            url?.toUri()?.encodedAuthority?.let { Text(it, style = Type.sub, color = Csq.colors.muted) }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(7.dp), itemVerticalAlignment = Alignment.CenterVertically) {
                state.word?.let { Text(it.first, style = Type.sub, color = Csq.colors.danger) }
                if (host.version.isNotEmpty()) Text(host.version, style = Type.sub, color = Csq.colors.muted)
                Tag(if (host.method == SwgHost.Method.DOCKER) TAG_DOCKER else TAG_BARE)
            }
        }
    }
}

/** «Подробнее» of the panel's card: what it is to this box, its release, how it is installed, its whole address. */
@Composable
private fun SwgDetailsSheet(host: SwgHost, close: () -> Unit) = FactsSheet(
    stringResource(R.string.swg_name),
    listOfNotNull(
        stringResource(R.string.swg_detail_role) to stringResource(when (host.role) {
            SwgHost.Role.MASTER -> R.string.swg_role_master
            SwgHost.Role.HOST -> R.string.swg_role_host
            else -> R.string.swg_role_node
        }),
        stringResource(R.string.swg_detail_state) to stringResource(if (host.running) R.string.swg_state_running else R.string.swg_state_stopped),
        host.version.takeIf { it.isNotEmpty() }?.let { stringResource(R.string.swg_detail_version) to it },
        stringResource(R.string.swg_detail_install) to (if (host.method == SwgHost.Method.DOCKER) TAG_DOCKER else TAG_BARE),
        (host.pagesUrl ?: host.nodePanelUrl).takeIf { it.isNotEmpty() }?.let { stringResource(R.string.swg_detail_address) to it },
    ),
    close,
)

/** «Подробнее» of a server of its node, as the box shows it. */
@Composable
private fun SwgServerDetailsSheet(title: String, server: SwgServer, close: () -> Unit) = FactsSheet(
    title,
    listOfNotNull(
        stringResource(R.string.swg_detail_state) to stringResource(if (server.running) R.string.swg_state_running else R.string.swg_server_stopped),
        stringResource(R.string.swg_detail_iface) to server.iface,
        server.port?.let { stringResource(R.string.swg_detail_port) to "UDP $it" },
    ),
    close,
)

@Composable
private fun FactsSheet(title: String, facts: List<Pair<String, String>>, close: () -> Unit) = Sheet(onDismiss = close, title = title) {
    ValueBox { facts.forEachIndexed { at, (label, value) -> DetailRow(label, value, divided = at > 0) } }
    EndRow { Btn(stringResource(R.string.action_close), close, modifier = Modifier.widthIn(min = 140.dp)) }
}

// ---- after an install: «Шаг 2 из 2» (F-NodeInstalled) ------------------------------------------------------------------

@Composable
internal fun SwgStep2(onLater: () -> Unit, onNext: () -> Unit) {
    Card(gap = 10.dp, modifier = Modifier.border(1.dp, Csq.colors.accent, com.csqtt.client.ui.design.Shape.card)) {
        Text(stringResource(R.string.swg_step2), style = Type.bodyStrong, color = Csq.colors.text)
        Text(stringResource(R.string.swg_step2_text), style = Type.sub, color = Csq.colors.text)
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Btn(stringResource(R.string.swg_later), onLater, Modifier.weight(1f))
            Btn(stringResource(R.string.swg_go_on), onNext, Modifier.weight(1f), kind = BtnKind.Primary)
        }
    }
}

// ---- a panel's code read by «Добавить профиль» (§2.3a; the operator 2026-11-27 «Let's make it smart», Q8 «Both») ---------

internal object SwgHandOver {
    /**
     * [text] a panel's code (a scan, a paste): exchanged at once — it lives 15 minutes and works once — and the «Сервер» tab
     * opened where the node goes: one VPS, its «Создать новый» (a fresh check first where none is kept); several, the VPS
     * list; none, «Добавить VPS». «На swgPanel · Нода» then has this panel chosen. False: [text] is no panel's code.
     */
    fun take(text: String, context: android.content.Context, nav: com.csqtt.client.ui.shell.NavModel, owners: com.csqtt.client.AppOwners,
        store: com.csqtt.client.SettingsStore, close: () -> Unit): Boolean {
        val read = com.csqtt.client.SwgCode.read(text) ?: return false
        if (read.url.isEmpty()) {
            owners.messages.show(context.getString(R.string.swg_handover_box_code))
            return true
        }
        com.csqtt.client.TunnelManager.scope.launch(kotlinx.coroutines.Dispatchers.Main) {
            val (panel, said) = owners.deploy.swgPair(text)
            if (panel == null) {
                owners.messages.show(said)
                return@launch
            }
            close()
            nav.select(com.csqtt.client.ui.shell.Tab.Server)
            val vpses = store.vpsEntries.first()
            val one = vpses.singleOrNull()
            when {
                one == null -> {}
                else -> owners.deploy.picked.value = one.index
            }
            if (vpses.size > 1) nav.open(com.csqtt.client.ui.shell.Routes.vpsList())
            if (one != null) {
                val box = (owners.deploy.states.value[one.index] as? com.csqtt.client.VpsState.Checked)?.box
                if (box?.canCreate == true) nav.open(com.csqtt.client.ui.shell.Routes.runConfirm(one.index, com.csqtt.client.ui.shell.Routes.CONFIRM_CREATE))
                else owners.deploy.check(one.index)
            }
            owners.messages.show(context.getString(R.string.swg_handover_done, panel.url))
        }
        return true
    }
}

// ---- «Удалить с сервера» (plan K6; the operator's Q1 «In 2.6.0») -------------------------------------------------------

/**
 * «Удалить с сервера» of swgPanel (CREATE-NEW-PLAN §1.9): what stops, and its panel's own data under «Удалить также», typed
 * for as a clients' base is (the operator, 2027-01-01: «stays unless checked»). [node]: a failed node install's own, whose
 * removal also deletes its record the panel never heard from. A node has no panel's data: nothing is asked of it.
 */
@Composable
internal fun SwgRemoveDialog(vps: Int, host: SwgHost?, node: SwgNodeAsk? = null, close: () -> Unit) {
    val owners = LocalOwners.current
    val context = LocalContext.current
    val hasData = host?.panel != null
    var data by rememberSaveable(vps) { mutableStateOf(false) }
    var typed by rememberSaveable(vps) { mutableStateOf("") }
    val phrase = Manager.TYPED.takeIf { data }
    DialogFrame(
        title = stringResource(R.string.swg_remove_title),
        onDismiss = close,
        actions = {
            TextBtn(stringResource(R.string.action_cancel), close)
            Btn(stringResource(R.string.swg_remove_action), {
                if (owners.deploy.run(vps, RunRequest(Work.SwgUninstall, swg = SwgSpec(node = node, keepData = hasData && !data)))) close()
                else owners.messages.show(context.getString(R.string.server_run_wait))
            }, kind = BtnKind.Destroy, enabled = wordTyped(phrase, typed))
        },
    ) {
        Text(stringResource(if (hasData) R.string.swg_remove_stops else R.string.swg_remove_stops_node), style = Type.body, color = Csq.colors.text)
        // what swgPanel's own uninstaller leaves (the operator, 2026-12-16 «Leave it, say so»), where it is (the review's U9)
        if (host?.acme == true) Text(stringResource(R.string.swg_remove_acme), style = Type.sub, color = Csq.colors.muted)
        if (hasData) {
            DeleteAlso(listOf(AlsoRow(stringResource(R.string.swg_remove_data), data, { on -> data = on; typed = "" }, stringResource(R.string.swg_remove_data_sub))))
        }
        phrase?.let { TypedWord(it, stringResource(R.string.swg_remove_data_lost), typed) { value -> typed = value } }
    }
}

package com.csqtt.client.ui.server

import androidx.compose.foundation.clickable
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Arrangement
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.csqtt.client.CreateSpec
import com.csqtt.client.CreateSummary
import com.csqtt.client.ProtectionLines
import com.csqtt.client.CreateTexts
import com.csqtt.client.CreateWait
import com.csqtt.client.R
import com.csqtt.client.RunRequest
import com.csqtt.client.ServerBox
import com.csqtt.client.VpsEntry
import com.csqtt.client.VpsState
import com.csqtt.client.Work
import com.csqtt.client.ui.components.Btn
import com.csqtt.client.ui.components.BtnKind
import com.csqtt.client.ui.components.Field
import com.csqtt.client.ui.components.IconBtn
import com.csqtt.client.ui.components.Sheet
import com.csqtt.client.ui.components.SwitchRow
import com.csqtt.client.ui.components.TextBtn
import com.csqtt.client.ui.components.ValueBox
import com.csqtt.client.ui.design.Csq
import com.csqtt.client.ui.design.Icons
import com.csqtt.client.ui.design.Type
import com.csqtt.client.ui.shell.LocalNav
import com.csqtt.client.ui.shell.LocalOwners
import com.csqtt.client.ui.shell.LocalStore
import com.csqtt.client.ui.shell.Routes
import com.csqtt.client.ui.shell.SecretDrafts
import com.csqtt.deploy.plan.Proposer
import com.csqtt.deploy.run.Addresses
import com.csqtt.deploy.run.CreateRun
import com.csqtt.deploy.run.Credentials
import com.csqtt.deploy.run.DockerMode

/**
 * «Создать новый» (F-CreateNewP3, F-CreateNewLocalPanel; P3 B4b-2): the check's proposal as a form — the two addresses
 * and their ports, the subnet and the interface, Docker, «Панель только для своего прокси», Let's Encrypt and «Пароли
 * сервера» — with «Будет» under it in the engine's words, and «Установить» that starts the run at once. What the phone
 * can hold the form to, it holds before anything is sent; what only the server can say (where a typed domain leads,
 * whether it fetches Docker's image) the run's first steps ask while the form waits, and a refusal is said under its
 * field (the operator, 2026-12-03). The passwords are in memory alone ([SecretDrafts]), never in the run's record.
 */

/** The form's passwords, in memory while it is open: what «Пароли сервера» shows and «Установить» sends. */
internal object CreateDrafts {
    private const val PREFIX = "create:"
    fun key(vps: Int, field: String) = "$PREFIX$vps:$field"

    const val MAIN = "main"
    const val USER = "user"
    const val PASS = "pass"
    const val EDITED = "edited"

    /** Drawn once per form: the engine's own passwords until the user changes them. */
    fun ensure(vps: Int) {
        if (SecretDrafts.typed(key(vps, MAIN)) != null) return
        val drawn = Credentials.generate()
        SecretDrafts.type(key(vps, MAIN), drawn.mainPassword)
        SecretDrafts.type(key(vps, USER), drawn.webUser)
        SecretDrafts.type(key(vps, PASS), drawn.webPass)
    }

    fun credentials(vps: Int): Credentials? = runCatching {
        Credentials(SecretDrafts[key(vps, MAIN)], SecretDrafts[key(vps, USER)], SecretDrafts[key(vps, PASS)], Credentials.generate().secretPath)
    }.getOrNull()

    fun edited(vps: Int): Boolean = SecretDrafts.typed(key(vps, EDITED)) == "1"

    fun clear(vps: Int) = SecretDrafts.clear("$PREFIX$vps:")

    fun problem(value: String): String? = CreateTexts.passwordProblem(value)

    const val MAX = CreateTexts.PASSWORD_MAX
}

@Composable
private fun SectionTitle(text: String) {
    Text(text, style = Type.section, color = Csq.colors.muted, modifier = Modifier.padding(start = 4.dp, top = 4.dp).semantics { heading() })
}

/**
 * Two fields side by side, the first [wide] times as wide as the second (the address and its port, the subnet and the
 * interface). Their labels take the same number of lines, so the two boxes stand level where one label wraps (a narrow
 * screen, a large font).
 */
@Composable
private fun Pair21(labels: Pair<String, String>, first: @Composable (Modifier, Int) -> Unit, second: @Composable (Modifier, Int) -> Unit, wide: Float = 2f) {
    val measurer = rememberTextMeasurer()
    val density = LocalDensity.current
    BoxWithConstraints {
        val gap = 10.dp
        val lines = with(density) {
            val all = (maxWidth - gap).toPx()
            val widths = listOf(all * wide / (wide + 1), all / (wide + 1)).map { (it - 2.dp.toPx()).toInt().coerceAtLeast(1) }
            listOf(labels.first, labels.second).zip(widths).maxOf { (text, width) ->
                measurer.measure(text, Type.label, constraints = Constraints(maxWidth = width)).lineCount
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(gap)) {
            first(Modifier.weight(wide), lines)
            second(Modifier.weight(1f), lines)
        }
    }
}

/**
 * The form of VPS [arg] (its record's index), over the list it was opened from. Closed, it forgets what it held — the
 * passwords with it. While its run's first steps go on it waits; closed then, a refusal is the run's «Не начато».
 */
@Composable
internal fun CreateForm(arg: String, close: () -> Unit) {
    val owners = LocalOwners.current
    val deploy = owners.deploy
    val store = LocalStore.current
    val nav = LocalNav.current
    val context = LocalContext.current.applicationContext
    val ready by deploy.ready.collectAsStateWithLifecycle()
    val states by deploy.states.collectAsStateWithLifecycle()
    val entries by store.vpsEntries.collectAsStateWithLifecycle(initialValue = null)
    val wait by deploy.createWait.collectAsStateWithLifecycle()
    val vps = arg.substringBefore('|').toIntOrNull()
    val entry: VpsEntry? = entries?.firstOrNull { it.index == vps }
    val state = vps?.let { states[it] }
    // the list the form was opened over: while its run's first steps go on the VPS shows the run, and the form keeps it
    val kept = remember(vps) { arrayOfNulls<ServerBox>(1) }
    val box = when (state) {
        is VpsState.Checked -> state.box
        is VpsState.Ended -> state.box
        else -> null
    }?.also { kept[0] = it } ?: kept[0]
    // the run this form started goes on: the form waits on its first steps
    val waiting = wait is CreateWait.Waiting && wait?.vps == vps
    val leave = {
        if (vps != null) {
            deploy.formLeft(vps)
            CreateDrafts.clear(vps)
        }
        close()
    }
    if (!ready || entries == null) return
    if (vps == null || entry == null || box == null || !box.canCreate) {
        // the list it was opened from is gone (a new check, the VPS deleted), or puts no new server any more
        LaunchedEffect(Unit) { leave() }
        return
    }
    val draft = box.draft
    // the one choice (card p3-create-swg; CREATE-NEW-PLAN §1.2, the operator's Q1): «На swgPanel» where swgPanel is here, or
    // where the engine has no place for one of ours; «Отдельно» everywhere else
    var how by rememberSaveable(vps) { mutableStateOf(if (box.swg?.role != null || draft == null) HOW_SWG else HOW_ALONE) }
    if (how == HOW_SWG || draft == null) {
        Sheet(
            onDismiss = leave, title = stringResource(R.string.server_create),
            subtitle = if (box.entries.isEmpty()) stringResource(R.string.server_create_sub_empty) else stringResource(R.string.server_create_sub_beside),
        ) {
            HowChoice(how, { how = it }, box.swg, aloneRefused = if (draft == null) box.noDraft.orEmpty() else null)
            SwgCreateBody(vps, entry, box, leave)
        }
        return
    }
    // the form is on the screen: a refusal is said in it (a screen made again — the phone turned — is the same form)
    DisposableEffect(vps) {
        deploy.formShown(vps, true)
        onDispose { deploy.formShown(vps, false) }
    }
    // a create that failed, asked again («Повторить»), opens with what was sent before; else with the check's proposal
    val retry = (state as? VpsState.Ended)?.end?.takeIf { it.request.work == Work.Create && !it.ok }?.request?.create
    val own = remember(box, entry.host) { CreateRun.publicAddress(box.preflight, entry.host) }
    val start = retry ?: CreateSpec.of(draft)
    var connect by rememberSaveable(vps) { mutableStateOf(start.connect ?: own) }
    var udp by rememberSaveable(vps) { mutableStateOf(start.udpPort.toString()) }
    var subnet by rememberSaveable(vps) { mutableStateOf(start.subnet) }
    var iface by rememberSaveable(vps) { mutableStateOf(start.iface) }
    var panel by rememberSaveable(vps) { mutableStateOf(start.panel ?: own) }
    var web by rememberSaveable(vps) { mutableStateOf(start.webPort.toString()) }
    var docker by rememberSaveable(vps) { mutableStateOf(start.docker) }
    var local by rememberSaveable(vps) { mutableStateOf(start.localPanel) }
    var le by rememberSaveable(vps) { mutableStateOf(start.le) }
    var asked by rememberSaveable(vps) { mutableStateOf(false) }
    // what the server refused, field by field: shown until that field is changed
    var refused by remember(vps) { mutableStateOf<Map<String, String>>(emptyMap()) }
    var folded by rememberSaveable(vps) { mutableStateOf(true) }
    // the passwords are drawn before the form is first drawn: «Пароли сервера» never reads as refused for a moment
    remember(vps) { CreateDrafts.ensure(vps) }
    LaunchedEffect(wait) {
        when (val w = wait) {
            is CreateWait.Refused -> if (w.vps == vps) {
                refused = w.fields
                deploy.createWait.value = null
            }
            is CreateWait.Started -> if (w.vps == vps) {
                deploy.createWait.value = null
                CreateDrafts.clear(vps)
                close()
            }
            else -> {}
        }
    }
    val profileName by produceState("", vps) { value = store.newServerProfileName(vps) }
    val dockerRefusal = DockerMode.refusal(box.preflight)
    fun typed(text: String) = text.trim().takeIf { it.isNotEmpty() && it != own }
    val spec = CreateSpec(
        udp.toIntOrNull() ?: 0, web.toIntOrNull() ?: 0, iface.trim(), subnet.trim(),
        // a panel only the user's own proxy reaches has no address of its own: one typed before the switch is not sent
        connect = typed(connect), panel = if (local) null else typed(panel), docker = docker && dockerRefusal == null, localPanel = local, le = le,
    )
    // what the phone can hold the form to: the addresses' shape, and the engine's own rules against the list it has
    val local0 = buildMap {
        spec.connect?.let { a -> Addresses.problem(a)?.let { put("connect", it) } }
        spec.panel?.let { a -> Addresses.problem(a)?.let { put("panel", it) } }
        for (problem in Proposer.problems(spec.applied(draft), box.classification, box.inventory)) {
            if (problem.field in CreateTexts.FIELDS) putIfAbsent(problem.field, problem.reason)
        }
        if (udp.toIntOrNull() == null) put("udpPort", "1024–65535")
        if (web.toIntOrNull() == null) put("webPort", "1024–65535")
    }
    val secretsBad = CreateDrafts.credentials(vps) == null
    fun error(field: String): String? = refused[field] ?: local0[field]?.takeIf { asked }

    /** «свободен ✓» (the board's): the value is free on this VPS as the check found it, while nothing is said against it. */
    val freeWords = mapOf(
        R.string.server_create_free_port to stringResource(R.string.server_create_free_port),
        R.string.server_create_free_subnet to stringResource(R.string.server_create_free_subnet),
        R.string.server_create_free_iface to stringResource(R.string.server_create_free_iface),
    )
    fun free(field: String, word: Int): String? = freeWords[word].takeIf { field !in local0 && field !in refused }
    fun changed(field: String) {
        if (field in refused) refused = refused - field
    }
    val shownConnect = spec.connect ?: own
    val shownPanel = spec.panel ?: own
    Sheet(
        onDismiss = leave,
        title = stringResource(R.string.server_create),
        subtitle = if (box.entries.isEmpty()) stringResource(R.string.server_create_sub_empty) else stringResource(R.string.server_create_sub_beside),
    ) {
        HowChoice(how, { how = it }, box.swg, aloneRefused = null)
        SectionTitle(stringResource(R.string.server_create_sec_connection))
        Pair21(
            stringResource(R.string.server_create_connect) to stringResource(R.string.server_create_udp),
            { m, l ->
                Field(
                    stringResource(R.string.server_create_connect), connect, { connect = it.trim(); changed("connect") }, m, labelLines = l, error = error("connect"),
                    hint = stringResource(R.string.server_create_address_hint).takeIf { error("connect") == null }, enabled = !waiting,
                    keyboard = KeyboardOptions(keyboardType = KeyboardType.Uri, autoCorrectEnabled = false),
                )
            },
            { m, l ->
                Field(
                    stringResource(R.string.server_create_udp), udp, { udp = it.filter(Char::isDigit).take(5); changed("udpPort") }, m, labelLines = l,
                    error = error("udpPort"), hint = free("udpPort", R.string.server_create_free_port), enabled = !waiting,
                    keyboard = KeyboardOptions(keyboardType = KeyboardType.Number),
                )
            },
        )
        Pair21(
            stringResource(R.string.server_create_subnet) to stringResource(R.string.server_create_iface),
            { m, l ->
                Field(
                    stringResource(R.string.server_create_subnet), subnet, { subnet = it.trim(); changed("subnet") }, m, labelLines = l, error = error("subnet"),
                    hint = free("subnet", R.string.server_create_free_subnet), mono = true, enabled = !waiting, keyboard = KeyboardOptions(keyboardType = KeyboardType.Uri, autoCorrectEnabled = false),
                )
            },
            { m, l ->
                Field(
                    stringResource(R.string.server_create_iface), iface, { iface = it.trim().take(15); changed("iface") }, m, labelLines = l, error = error("iface"),
                    hint = free("iface", R.string.server_create_free_iface), mono = true, enabled = !waiting, keyboard = KeyboardOptions(keyboardType = KeyboardType.Ascii, autoCorrectEnabled = false),
                )
            },
        )
        SectionTitle(stringResource(R.string.server_create_sec_panel))
        Pair21(
            stringResource(R.string.server_create_panel) to stringResource(R.string.server_create_web),
            { m, l ->
                Field(
                    stringResource(R.string.server_create_panel), if (local) CreateSpec.LOCAL_PANEL else panel, { panel = it.trim(); changed("panel") }, m, labelLines = l,
                    error = error("panel").takeIf { !local },
                    hint = stringResource(if (local) R.string.server_create_panel_local_hint else R.string.server_create_address_hint)
                        .takeIf { local || error("panel") == null },
                    enabled = !waiting && !local, keyboard = KeyboardOptions(keyboardType = KeyboardType.Uri, autoCorrectEnabled = false),
                )
            },
            { m, l ->
                Field(
                    stringResource(R.string.server_create_web), web, { web = it.filter(Char::isDigit).take(5); changed("webPort") }, m, labelLines = l,
                    error = error("webPort"), hint = free("webPort", R.string.server_create_free_port), enabled = !waiting,
                    keyboard = KeyboardOptions(keyboardType = KeyboardType.Number),
                )
            },
        )
        SectionTitle(stringResource(R.string.server_create_sec_options))
        ValueBox {
            Column(Modifier.padding(horizontal = 14.dp, vertical = 2.dp)) {
                SwitchRow(
                    stringResource(R.string.server_create_docker), docker && dockerRefusal == null, { docker = it; changed("docker") },
                    sub = error("docker") ?: dockerRefusal?.let { stringResource(R.string.server_create_docker_refused, it) }
                        ?: stringResource(if (docker) R.string.server_create_docker_on else R.string.server_create_docker_off),
                    enabled = !waiting && dockerRefusal == null, modifier = Modifier.padding(vertical = 4.dp),
                )
                SwitchRow(
                    stringResource(R.string.server_create_local), local, { local = it; changed("panel") },
                    sub = stringResource(R.string.server_create_local_sub), enabled = !waiting, modifier = Modifier.padding(vertical = 4.dp),
                )
                // a panel only the user's own proxy reaches gets no certificate (Le: none for 127.0.0.1)
                if (!local) {
                    SwitchRow(
                        stringResource(R.string.server_create_le), le, { le = it }, sub = stringResource(R.string.server_create_le_sub), enabled = !waiting,
                        modifier = Modifier.padding(vertical = 4.dp),
                    )
                }
                Row(
                    Modifier.fillMaxWidth().defaultMinSize(minHeight = 48.dp), horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(stringResource(R.string.server_create_secrets), style = Type.body, color = Csq.colors.text)
                        Text(
                            when {
                                secretsBad -> stringResource(R.string.server_create_secrets_bad)
                                CreateDrafts.edited(vps) -> stringResource(R.string.server_create_secrets_yours)
                                else -> stringResource(R.string.server_create_secrets_auto)
                            },
                            style = Type.sub, color = if (secretsBad) Csq.colors.danger else Csq.colors.muted,
                        )
                    }
                    Btn(stringResource(R.string.server_key_change), { nav.open(Routes.createSecrets(vps)) }, small = true, enabled = !waiting)
                }
            }
        }
        run {
            ValueBox {
                Column(Modifier.padding(horizontal = 14.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(stringResource(R.string.server_confirm_will), style = Type.bodyStrong, color = Csq.colors.text)
                    Text(CreateSummary.will(spec, draft.id, shownConnect, shownPanel, profileName), style = Type.sub, color = Csq.colors.text)
                    for (line in ProtectionLines.create) Text(line, style = Type.sub, color = Csq.colors.text)
                    Text(stringResource(R.string.server_confirm_unchanged), style = Type.bodyStrong, color = Csq.colors.text, modifier = Modifier.padding(top = 6.dp))
                    for (line in CreateSummary.unchanged(box)) Text(line, style = Type.sub, color = Csq.colors.text)
                    val changes = CreateSummary.changes(box, spec, shownPanel)
                    Row(
                        Modifier.fillMaxWidth().defaultMinSize(minHeight = 40.dp).clickable(role = Role.Button) { folded = !folded },
                        horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            stringResource(R.string.server_create_changes, CreateTexts.points(changes.size)),
                            style = Type.bodyStrong, color = Csq.colors.accentText, modifier = Modifier.weight(1f),
                        )
                        Icon(if (folded) Icons.chevronDown else Icons.chevronUp, contentDescription = null, modifier = Modifier.size(18.dp), tint = Csq.colors.muted)
                    }
                    if (!folded) for (line in changes) Text("• $line", style = Type.sub, color = Csq.colors.text)
                }
            }
        }
        if (waiting) Text(stringResource(R.string.server_create_asking), style = Type.sub, color = Csq.colors.muted)
        EndRow {
            TextBtn(stringResource(R.string.action_cancel), leave)
            Btn(
                stringResource(if (waiting) R.string.server_create_checking else R.string.server_create_install),
                {
                    asked = true
                    val credentials = CreateDrafts.credentials(vps)
                    // what the server refused is asked again as it stands: a name fixed at the hoster needs no edit here
                    if (local0.isEmpty() && credentials != null && !waiting) {
                        refused = emptyMap()
                        // only the server can say where a typed name leads, and whether it gets Docker's image: the form waits
                        val waits = spec.typed.any { Addresses.isName(it) } || spec.docker
                        if (deploy.run(vps, RunRequest(Work.Create, create = spec), credentials, waits)) {
                            if (!waits) {
                                CreateDrafts.clear(vps)
                                close()
                            }
                        } else {
                            val where = deploy.vpsTitle(deploy.active.value)
                            owners.messages.show(
                                if (where.isEmpty()) context.getString(R.string.server_run_wait) else context.getString(R.string.server_run_busy, where),
                            )
                        }
                    }
                },
                kind = BtnKind.Primary, modifier = Modifier.widthIn(min = 140.dp), busy = waiting, enabled = !waiting,
            )
        }
    }
}

/**
 * «Пароли сервера» (F-DeploySecrets): the connection's password and the panel's sign-in the new server is given, drawn
 * by the engine until changed here; held to the engine's characters. Nothing is stored: they go with «Установить».
 */
@Composable
internal fun CreateSecretsSheet(arg: String, close: () -> Unit) {
    val vps = arg.toIntOrNull()
    if (vps == null) {
        LaunchedEffect(Unit) { close() }
        return
    }
    // what is typed here is in memory alone (SecretDrafts, never the saved state: M-174), apart from the form's own until
    // «Сохранить» (the review's F6)
    fun sheet(field: String) = CreateDrafts.key(vps, "sheet-$field")
    remember(vps) {
        for (field in listOf(CreateDrafts.MAIN, CreateDrafts.USER, CreateDrafts.PASS)) {
            if (SecretDrafts.typed(sheet(field)) == null) SecretDrafts.type(sheet(field), SecretDrafts[CreateDrafts.key(vps, field)])
        }
    }
    val main = SecretDrafts[sheet(CreateDrafts.MAIN)]
    val user = SecretDrafts[sheet(CreateDrafts.USER)]
    val pass = SecretDrafts[sheet(CreateDrafts.PASS)]
    val leave = {
        SecretDrafts.clear(CreateDrafts.key(vps, "sheet-"))
        close()
    }
    var shown by rememberSaveable { mutableStateOf(true) }
    var asked by rememberSaveable { mutableStateOf(false) }
    val hidden: VisualTransformation = if (shown) VisualTransformation.None else PasswordVisualTransformation()
    fun err(value: String) = CreateDrafts.problem(value)?.takeIf { asked }
    fun accept(value: String) = value.filterNot(Char::isWhitespace).take(CreateDrafts.MAX)
    Sheet(onDismiss = leave, title = stringResource(R.string.server_create_secrets), subtitle = stringResource(R.string.server_create_secrets_title_sub)) {
        Field(
            stringResource(R.string.server_create_main), main, { SecretDrafts.type(sheet(CreateDrafts.MAIN), accept(it)) }, mono = true, visual = hidden, error = err(main),
            hint = stringResource(R.string.server_create_main_hint),
            keyboard = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false),
            trailing = { IconBtn(Icons.refresh, stringResource(R.string.server_create_draw), { SecretDrafts.type(sheet(CreateDrafts.MAIN), Credentials.generate().mainPassword) }, small = true) },
        )
        // one per row: the panel's password is twenty characters, whole on the narrowest screen
        Field(
            stringResource(R.string.server_create_user), user, { SecretDrafts.type(sheet(CreateDrafts.USER), accept(it)) }, error = err(user),
            keyboard = KeyboardOptions(keyboardType = KeyboardType.Ascii, autoCorrectEnabled = false),
        )
        Field(
            stringResource(R.string.server_create_pass), pass, { SecretDrafts.type(sheet(CreateDrafts.PASS), accept(it)) }, mono = true, visual = hidden, error = err(pass),
            keyboard = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false),
            trailing = { IconBtn(Icons.refresh, stringResource(R.string.server_create_draw_panel), { SecretDrafts.type(sheet(CreateDrafts.PASS), Credentials.generate().webPass) }, small = true) },
        )
        Text(stringResource(R.string.server_create_secrets_rule), style = Type.sub, color = Csq.colors.muted)
        SwitchRow(stringResource(R.string.server_create_show), shown, { shown = it })
        Text(stringResource(R.string.server_create_secrets_note), style = Type.sub, color = Csq.colors.muted)
        EndRow {
            TextBtn(stringResource(R.string.action_cancel), leave)
            Btn(
                stringResource(R.string.action_save),
                {
                    asked = true
                    if (listOf(main, user, pass).all { CreateDrafts.problem(it) == null }) {
                        SecretDrafts.type(CreateDrafts.key(vps, CreateDrafts.MAIN), main)
                        SecretDrafts.type(CreateDrafts.key(vps, CreateDrafts.USER), user)
                        SecretDrafts.type(CreateDrafts.key(vps, CreateDrafts.PASS), pass)
                        SecretDrafts.type(CreateDrafts.key(vps, CreateDrafts.EDITED), "1")
                        leave()
                    }
                },
                kind = BtnKind.Primary, modifier = Modifier.widthIn(min = 140.dp),
            )
        }
    }
}

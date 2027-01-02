package com.csqtt.client.ui.server

import androidx.compose.foundation.background
import androidx.compose.foundation.border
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
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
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
import com.csqtt.client.R
import com.csqtt.client.RunEnd
import com.csqtt.client.RunRequest
import com.csqtt.client.ServerBox
import com.csqtt.client.ServerCopy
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
import com.csqtt.client.ui.design.Shape
import com.csqtt.client.ui.design.Type
import com.csqtt.client.ui.shell.LocalNav
import com.csqtt.client.ui.shell.LocalOwners
import com.csqtt.client.ui.shell.LocalStore
import com.csqtt.client.ui.shell.Routes
import com.csqtt.client.ui.shell.SecretDrafts
import com.csqtt.deploy.inspect.ServerTitle
import com.csqtt.deploy.inspect.SwgHost
import com.csqtt.deploy.plan.Action
import com.csqtt.deploy.plan.Proposal
import com.csqtt.deploy.plan.Proposer
import com.csqtt.deploy.run.Addresses
import com.csqtt.deploy.run.CertFiles
import com.csqtt.deploy.run.CreateRun
import com.csqtt.deploy.run.Credentials
import com.csqtt.deploy.run.DockerMode
import com.csqtt.deploy.run.OwnCert

/**
 * «Создать новый» (F-CreateNewP3, F-CreateNewLocalPanel; P3 B4b-2): the check's proposal as a form — the two addresses
 * and their ports, the subnet and the interface, Docker, «Панель только для своего прокси», Let's Encrypt and «Пароли
 * сервера» — with «Будет» under it in the engine's words, and «Установить» that starts the run at once. What the phone
 * can hold the form to, it holds before anything is sent; what only the server can say (where a typed domain leads,
 * whether the release has Docker's image) the run's first step asks, the form closed (card p3-alone-stays, the operator:
 * the install screen at once): a refusal is the run's «Не начато», whose «Изменить» opens the form again with what was
 * sent, each refused field's reason under it (the operator, 2026-12-03). The passwords are in memory alone
 * ([SecretDrafts]), never in the run's record: kept for that «Изменить», drawn anew by a fresh form.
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

    /** The form goes on for VPS [to]: its passwords and its copy with it, over what an older form may have left there. */
    fun move(from: Int, to: Int) {
        SecretDrafts.clear("$PREFIX$to:")
        SecretDrafts.move("$PREFIX$from:", "$PREFIX$to:")
        CreateCopies.move(from, to)
    }

    fun clear(vps: Int) {
        SecretDrafts.clear("$PREFIX$vps:")
        CreateCopies.clear(vps)
    }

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

/** The form's VPS, first of its fields, and where to change a wrong tap; [moved]: what it proposes is this VPS's now. */
@Composable
private fun VpsField(name: String, moved: Boolean, onClick: () -> Unit) {
    val colors = Csq.colors
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        val label = stringResource(R.string.server_create_vps)
        Text(label, style = Type.label, color = colors.muted, modifier = Modifier.padding(start = 2.dp))
        Row(
            Modifier.fillMaxWidth().defaultMinSize(minHeight = 46.dp).clip(Shape.field).background(colors.raised).border(1.dp, colors.line, Shape.field)
                .clickable(role = Role.DropdownList, onClickLabel = stringResource(R.string.server_pick_title), onClick = onClick)
                .padding(horizontal = 14.dp, vertical = 10.dp).semantics(mergeDescendants = true) { contentDescription = "$label: $name" },
            horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(name, style = Type.body, color = colors.text, modifier = Modifier.weight(1f))
            Icon(Icons.chevronDown, contentDescription = null, modifier = Modifier.size(18.dp), tint = colors.muted)
        }
        if (moved) Text(stringResource(R.string.server_create_moved, name), style = Type.sub, color = colors.muted, modifier = Modifier.padding(start = 2.dp))
    }
}

/**
 * The form of a new server, opened for VPS [arg] (its record's index) and changed to another in its first field: what the
 * VPS decides is proposed anew, what the user set stays (the operator, 2027-01-01). Closed, it forgets what it held — the
 * passwords with it, unless «Установить» closed it: they wait for an «Изменить» of the run it started.
 */
@Composable
internal fun CreateForm(arg: String, close: () -> Unit) {
    val owners = LocalOwners.current
    val deploy = owners.deploy
    val store = LocalStore.current
    val ready by deploy.ready.collectAsStateWithLifecycle()
    val states by deploy.states.collectAsStateWithLifecycle()
    val entries by store.vpsEntries.collectAsStateWithLifecycle(initialValue = null)
    val opened = arg.substringBefore('|').toIntOrNull()
    var vps by rememberSaveable { mutableStateOf(opened) }
    val entry: VpsEntry? = entries?.firstOrNull { it.index == vps }
    val state = vps?.let { states[it] }
    // the list the form was opened over: the moment its run starts the VPS shows the run, and the form keeps it
    val kept = remember(vps) { arrayOfNulls<ServerBox>(1) }
    val box = when (state) {
        is VpsState.Checked -> state.box
        is VpsState.Ended -> state.box
        else -> null
    }?.also { kept[0] = it } ?: kept[0]
    val leave = {
        vps?.let {
            CreateDrafts.clear(it)
            SwgDrafts.clear(it)
        }
        close()
    }
    val list = entries
    if (!ready || list == null) return
    val at = vps
    if (at == null || entry == null || box == null || !box.canCreate) {
        // the list it was opened from is gone (a new check, the VPS deleted), or puts no new server any more
        LaunchedEffect(Unit) { leave() }
        return
    }
    val draft = box.draft
    // a create that failed, asked again («Повторить», «Изменить»), opens with what was sent before; else with the check's proposal
    // (on the VPS it was opened for: one changed to starts from its own proposal)
    val failed = (state as? VpsState.Ended)?.end?.takeIf { at == opened && it.request.work == Work.Create && !it.ok }
    val retry = failed?.request?.create
    // a fresh sheet draws the passwords anew; one opened again over its failed run keeps what was sent — once per sheet, above
    // its two forms, so a phone turned or «На swgPanel» and back is the same sheet (the review's F1). Drawn before the form is
    // first drawn: «Пароли сервера» never reads as refused for a moment
    rememberSaveable {
        if (failed == null) CreateDrafts.clear(at)
        true
    }
    // the one choice (card p3-create-swg; CREATE-NEW-PLAN §1.2, the operator's Q1): «На swgPanel» where swgPanel is here, or
    // where the engine has no place for one of ours; «Отдельно» everywhere else — and where «Отдельно» was asked and did
    // not end well, since its «Повторить» is that again (card p3-alone-stays: it led to the swgPanel form on alb-onyx)
    val first = rememberSaveable(at) { if (draft != null && (retry != null || box.swg?.role == null)) HOW_ALONE else HOW_SWG }
    var chosen by rememberSaveable { mutableStateOf<String?>(null) }
    // (never «Отдельно» over a VPS that takes none: the choice may have been made for another)
    val how = if (draft == null) HOW_SWG else chosen ?: first
    val forms = rememberSaveableStateHolder()
    // one name for both ways of installing: typed once, it stays while the other is looked at
    val before = (state as? VpsState.Ended)?.end?.takeIf { !it.ok }?.request
    var title by rememberSaveable { mutableStateOf(before?.create?.title ?: before?.swg?.server?.title.orEmpty()) }
    var picking by rememberSaveable { mutableStateOf(false) }
    // (with one VPS there is nothing to choose from)
    val where = @Composable {
        if (list.size > 1) VpsField(entry.title, moved = at != opened) { picking = true }
        // (from inside the form: its window stands over the form's, also where both are made again on a turned phone)
        if (picking) VpsPickSheet(list, selected = at, onDismiss = { picking = false }, onAccess = leave) { to ->
            picking = false
            if (to != at) {
                CreateDrafts.move(at, to)
                SwgDrafts.move(at, to)
                vps = to
            }
        }
    }
    if (how == HOW_SWG || draft == null) {
        Sheet(
            onDismiss = leave, title = stringResource(R.string.server_create),
            subtitle = if (box.entries.isEmpty()) stringResource(R.string.server_create_sub_empty) else stringResource(R.string.server_create_sub_beside),
        ) {
            where()
            // (a new node is named by its own field; a server is named here)
            if (box.swg?.role == SwgHost.Role.MASTER || box.swg?.role == SwgHost.Role.NODE) TitleField(title) { title = it }
            HowChoice(how, { chosen = it }, box.swg, aloneRefused = if (draft == null) box.noDraft.orEmpty() else null)
            SwgCreateBody(at, entry, box, title, leave)
        }
        return
    }
    // what the form holds stays while «На swgPanel» is looked at, a phone turned meanwhile included
    forms.SaveableStateProvider(HOW_ALONE) { AloneForm(at, entry, box, draft, failed, how, { chosen = it }, title, { title = it }, where, leave, close) }
}

/** «Название сервера» (card p3-server-title), first in the forms and never asked for. */
@Composable
private fun TitleField(title: String, onTitle: (String) -> Unit) = Field(
    stringResource(R.string.server_title_field), title, { onTitle(ServerTitle.typed(it)) },
    placeholder = stringResource(R.string.server_title_placeholder), hint = stringResource(R.string.server_title_hint),
)

/** What the form proposes for one VPS alone, and how far it was asked there. */
private class VpsFields(val connect: MutableState<String>, val udp: MutableState<String>, val subnet: MutableState<String>, val iface: MutableState<String>,
    val panel: MutableState<String>, val web: MutableState<String>, val asked: MutableState<Boolean>, val folded: MutableState<Boolean>)

/** «Отдельно»: the form of a server of our own on VPS [vps], from the check's proposal [draft] or the create that [failed]. */
@Composable
private fun AloneForm(vps: Int, entry: VpsEntry, box: ServerBox, draft: Proposal, failed: RunEnd?, how: String, choose: (String) -> Unit,
    title: String, onTitle: (String) -> Unit, where: @Composable () -> Unit, leave: () -> Unit, close: () -> Unit) {
    val owners = LocalOwners.current
    val deploy = owners.deploy
    val store = LocalStore.current
    val nav = LocalNav.current
    val context = LocalContext.current.applicationContext
    val retry = failed?.request?.create
    val own = remember(box, entry.host) { CreateRun.publicAddress(box.preflight, entry.host) }
    val start = retry ?: CreateSpec.of(draft)
    // the VPS's own. By `key`, not by rememberSaveable's input: that one is not asked where the form comes back from «На swgPanel»
    // (its state holder restores what was kept), and a server of this VPS would take the other's address (the review's F1)
    val its = key(vps) {
        VpsFields(
            connect = rememberSaveable { mutableStateOf(start.connect ?: own) }, udp = rememberSaveable { mutableStateOf(start.udpPort.toString()) },
            subnet = rememberSaveable { mutableStateOf(start.subnet) }, iface = rememberSaveable { mutableStateOf(start.iface) },
            panel = rememberSaveable { mutableStateOf(start.panel ?: own) }, web = rememberSaveable { mutableStateOf(start.webPort.toString()) },
            asked = rememberSaveable { mutableStateOf(false) }, folded = rememberSaveable { mutableStateOf(true) },
        )
    }
    var connect by its.connect
    var udp by its.udp
    var subnet by its.subnet
    var iface by its.iface
    var panel by its.panel
    var web by its.web
    // not the VPS's to decide: as it was set, whichever VPS the form goes on for
    var docker by rememberSaveable { mutableStateOf(start.docker) }
    var local by rememberSaveable { mutableStateOf(start.localPanel) }
    var le by rememberSaveable { mutableStateOf(start.le) }
    // the panel's certificate from its owner's files on the server (2.6.1 item 39), in place of `le`
    var byFiles by rememberSaveable { mutableStateOf(start.files != null) }
    var chain by rememberSaveable { mutableStateOf(start.files?.chain.orEmpty()) }
    var certKey by rememberSaveable { mutableStateOf(start.files?.key.orEmpty()) }
    var asked by its.asked
    // what the server refused, field by field (the run's «Не начато», card p3-alone-stays): shown until that field is changed
    var refused by remember(vps) { mutableStateOf(failed?.fields.orEmpty()) }
    var folded by its.folded
    remember(vps) { CreateDrafts.ensure(vps) }
    val profileName by produceState("", vps, title) { value = store.newServerProfileName(vps, ServerTitle.clean(title)) }
    val dockerRefusal = DockerMode.refusal(box.preflight)
    fun typed(text: String) = text.trim().takeIf { it.isNotEmpty() && it != own }
    // «Из резервной копии» (card p3-backup): asked for, and here in memory; one asked again after the app was closed is not
    var fromCopy by rememberSaveable { mutableStateOf(start.backup) }
    val copy = CreateCopies[vps]
    /** The copy's ports, and its domain, where its links can lead to this server; an old export names its port alone. */
    fun fill(c: ServerCopy) {
        if (title.isBlank()) onTitle(c.serverTitle)
        val name = c.host.takeIf(Addresses::isName)
        if (name != null) {
            connect = name
            panel = name
        } else if (c.host.isNotEmpty() && c.host != own && c.host != connect) return
        if (c.port in PORTS) udp = c.port.toString()
        if (c.webPort in PORTS) web = c.webPort.toString()
    }
    // (not where the file was picked: a phone whose theme or font changed meanwhile has this form drawn anew by then)
    LaunchedEffect(vps, copy) {
        CreateCopies.toFill(vps)?.let {
            fromCopy = true
            refused = emptyMap()
            fill(it)
        }
    }
    val spec = CreateSpec(
        udp.toIntOrNull() ?: 0, web.toIntOrNull() ?: 0, iface.trim(), subnet.trim(),
        // a panel only the user's own proxy reaches has no address of its own: one typed before the switch is not sent
        connect = typed(connect), panel = if (local) null else typed(panel), docker = docker && dockerRefusal == null, localPanel = local, le = le,
        backup = fromCopy || copy != null, title = ServerTitle.clean(title),
        files = if (byFiles && !local) CertFiles(chain.trim(), certKey.trim()) else null,
    )
    // what the phone can hold the form to: the addresses' shape, and the engine's own rules against the list it has
    val local0 = buildMap {
        spec.connect?.let { a -> Addresses.problem(a)?.let { put("connect", it) } }
        spec.panel?.let { a -> Addresses.problem(a)?.let { put("panel", it) } }
        for (problem in Proposer.problems(spec.applied(draft), box.classification, box.inventory, fromCopy = spec.backup)) {
            if (problem.field in CreateTexts.FIELDS) putIfAbsent(problem.field, problem.reason)
        }
        if (udp.toIntOrNull() == null) put("udpPort", "1024–65535")
        if (web.toIntOrNull() == null) put("webPort", "1024–65535")
        spec.files?.let { files ->
            OwnCert.problem(files.chain)?.let { put(CreateTexts.CHAIN, it) }
            OwnCert.problem(files.key)?.let { put(CreateTexts.KEY, it) }
        }
    }
    val secretsBad = CreateDrafts.credentials(vps) == null
    /** The field holds the copy's own port: whatever is wrong with it is said at once, it was not typed here. */
    fun copyPort(field: String): Int? = copy?.let { if (field == "udpPort") it.port else it.webPort }
        ?.takeIf { it != 0 && it == (if (field == "udpPort") spec.udpPort else spec.webPort) }
    fun error(field: String): String? = refused[field] ?: local0[field]?.takeIf { asked || field in PORT_FIELDS && copyPort(field) != null }

    /** «свободен ✓» (the board's): the value is free on this VPS as the check found it, while nothing is said against it. */
    val freeWords = mapOf(
        R.string.server_create_free_port to stringResource(R.string.server_create_free_port),
        R.string.server_create_free_subnet to stringResource(R.string.server_create_free_subnet),
        R.string.server_create_free_iface to stringResource(R.string.server_create_free_iface),
    )
    val asCopyFree = stringResource(R.string.server_copy_as_free)
    fun free(field: String, word: Int): String? =
        (if (field in PORT_FIELDS && copyPort(field) != null) asCopyFree else freeWords[word]).takeIf { field !in local0 && field !in refused }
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
        where()
        // who uses the server that is here stays on it (card p3-move-twice); one made from a copy has the copy's clients
        val instead = box.insteadOfNew
        if (copy == null && instead != null) ValueBox {
            Column(Modifier.padding(horizontal = 14.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(stringResource(R.string.server_create_starts_empty), style = Type.bodyStrong, color = Csq.colors.text)
                Text(stringResource(if (instead == Action.REPAIR) R.string.server_create_starts_empty_repair else R.string.server_create_starts_empty_text), style = Type.sub, color = Csq.colors.text)
            }
        }
        TitleField(title, onTitle)
        HowChoice(how, choose, box.swg, aloneRefused = null)
        CopyRow(
            vps, missing = fromCopy && copy == null,
            onDropped = {
                if (copy != null && title == copy.serverTitle) onTitle("")
                CreateCopies.clear(vps)
                fromCopy = false
                refused = emptyMap()
                connect = own
                panel = own
                udp = draft.udpPort.toString()
                web = draft.webPort.toString()
            },
        )
        if (copy != null && copy.host.isNotEmpty() && copy.host != shownConnect && copy.host != own) {
            val text = if (Addresses.isName(copy.host)) R.string.server_copy_other_name_text else R.string.server_copy_other_host_text
            NoteCard(Icons.warning, Csq.colors.warn, stringResource(R.string.server_copy_other_host), stringResource(text, copy.host))
        }
        if (copy?.old == true) {
            NoteCard(Icons.warning, Csq.colors.warn, stringResource(R.string.server_copy_old), stringResource(R.string.server_copy_old_text))
        }
        val addressHint = { shown: String -> if (copy != null && copy.host == shown) R.string.server_copy_as else R.string.server_create_address_hint }
        SectionTitle(stringResource(R.string.server_create_sec_connection))
        Pair21(
            stringResource(R.string.server_create_connect) to stringResource(R.string.server_create_udp),
            { m, l ->
                Field(
                    stringResource(R.string.server_create_connect), connect, { connect = it.trim(); changed("connect") }, m, labelLines = l, error = error("connect"),
                    hint = stringResource(addressHint(shownConnect)).takeIf { error("connect") == null },
                    keyboard = KeyboardOptions(keyboardType = KeyboardType.Uri, autoCorrectEnabled = false),
                )
            },
            { m, l ->
                Field(
                    stringResource(R.string.server_create_udp), udp, { udp = it.filter(Char::isDigit).take(5); changed("udpPort") }, m, labelLines = l,
                    error = error("udpPort"), hint = free("udpPort", R.string.server_create_free_port),
                    keyboard = KeyboardOptions(keyboardType = KeyboardType.Number),
                )
            },
        )
        CopyPortBusy(box, copyPort("udpPort").takeIf { local0["udpPort"] == Proposer.PORT_TAKEN }, web = false)
        Pair21(
            stringResource(R.string.server_create_subnet) to stringResource(R.string.server_create_iface),
            { m, l ->
                Field(
                    stringResource(R.string.server_create_subnet), subnet, { subnet = it.trim(); changed("subnet") }, m, labelLines = l, error = error("subnet"),
                    hint = free("subnet", R.string.server_create_free_subnet), mono = true, keyboard = KeyboardOptions(keyboardType = KeyboardType.Uri, autoCorrectEnabled = false),
                )
            },
            { m, l ->
                Field(
                    stringResource(R.string.server_create_iface), iface, { iface = it.trim().take(15); changed("iface") }, m, labelLines = l, error = error("iface"),
                    hint = free("iface", R.string.server_create_free_iface), mono = true, keyboard = KeyboardOptions(keyboardType = KeyboardType.Ascii, autoCorrectEnabled = false),
                )
            },
        )
        // the subnet the engine could not take from 10.77.0.0/16, or took inside a wide route: what is in the way, by name
        if (free("subnet", R.string.server_create_free_subnet) != null) Proposer.subnetNote(spec.subnet, box.classification, box.inventory)?.let {
            Text(it, style = Type.sub, color = Csq.colors.muted, modifier = Modifier.padding(horizontal = 4.dp))
        }
        SectionTitle(stringResource(R.string.server_create_sec_panel))
        Pair21(
            stringResource(R.string.server_create_panel) to stringResource(R.string.server_create_web),
            { m, l ->
                Field(
                    stringResource(R.string.server_create_panel), if (local) CreateSpec.LOCAL_PANEL else panel, { panel = it.trim(); changed("panel") }, m, labelLines = l,
                    error = error("panel").takeIf { !local },
                    hint = stringResource(if (local) R.string.server_create_panel_local_hint else addressHint(shownPanel))
                        .takeIf { local || error("panel") == null },
                    enabled = !local, keyboard = KeyboardOptions(keyboardType = KeyboardType.Uri, autoCorrectEnabled = false),
                )
            },
            { m, l ->
                Field(
                    stringResource(R.string.server_create_web), web, { web = it.filter(Char::isDigit).take(5); changed("webPort") }, m, labelLines = l,
                    error = error("webPort"), hint = free("webPort", R.string.server_create_free_port),
                    keyboard = KeyboardOptions(keyboardType = KeyboardType.Number),
                )
            },
        )
        CopyPortBusy(box, copyPort("webPort").takeIf { local0["webPort"] == Proposer.PORT_TAKEN }, web = true)
        // a panel only the user's own proxy reaches gets no certificate (Le: none for 127.0.0.1)
        if (!local) {
            SectionTitle(stringResource(R.string.server_cert_title))
            CertChoice(le && !byFiles, byFiles, noneSub = if (copy?.issued == true) R.string.server_copy_le_off else R.string.server_cert_none_sub) { wantsLe, wantsFiles ->
                le = wantsLe
                byFiles = wantsFiles
                changed("panel")
            }
            if (byFiles) CertFields(
                chain, { chain = it; changed(CreateTexts.CHAIN) }, error(CreateTexts.CHAIN),
                certKey, { certKey = it; changed(CreateTexts.KEY) }, error(CreateTexts.KEY),
            )
        }
        SectionTitle(stringResource(R.string.server_create_sec_options))
        ValueBox {
            Column(Modifier.padding(horizontal = 14.dp, vertical = 2.dp)) {
                SwitchRow(
                    stringResource(R.string.server_create_docker), docker && dockerRefusal == null, { docker = it; changed("docker") },
                    sub = error("docker") ?: dockerRefusal?.let { stringResource(R.string.server_create_docker_refused, it) }
                        ?: stringResource(if (docker) R.string.server_create_docker_on else R.string.server_create_docker_off),
                    enabled = dockerRefusal == null, modifier = Modifier.padding(vertical = 4.dp),
                )
                SwitchRow(
                    stringResource(R.string.server_create_local), local, { local = it; changed("panel") },
                    sub = stringResource(R.string.server_create_local_sub), modifier = Modifier.padding(vertical = 4.dp),
                )
                Row(
                    Modifier.fillMaxWidth().defaultMinSize(minHeight = 48.dp), horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(stringResource(R.string.server_create_secrets), style = Type.body, color = Csq.colors.text)
                        Text(
                            when {
                                secretsBad -> stringResource(R.string.server_create_secrets_bad)
                                copy?.mainPassword == true ->
                                    stringResource(if (CreateDrafts.edited(vps)) R.string.server_copy_secrets_yours else R.string.server_copy_secrets)
                                CreateDrafts.edited(vps) -> stringResource(R.string.server_create_secrets_yours)
                                else -> stringResource(R.string.server_create_secrets_auto)
                            },
                            style = Type.sub, color = if (secretsBad) Csq.colors.danger else Csq.colors.muted,
                        )
                    }
                    Btn(stringResource(R.string.server_key_change), { nav.open(Routes.createSecrets(vps)) }, small = true)
                }
            }
        }
        run {
            ValueBox {
                Column(Modifier.padding(horizontal = 14.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(stringResource(R.string.server_confirm_will), style = Type.bodyStrong, color = Csq.colors.text)
                    Text(CreateSummary.will(spec, draft.id, shownConnect, shownPanel, profileName), style = Type.sub, color = Csq.colors.text)
                    if (copy != null) Text(copy.will, style = Type.sub, color = Csq.colors.text)
                    for (line in copy?.let(ProtectionLines::from) ?: ProtectionLines.create) Text(line, style = Type.sub, color = Csq.colors.text)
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
        EndRow {
            TextBtn(stringResource(R.string.action_cancel), leave)
            Btn(
                stringResource(R.string.server_create_install_alone),
                {
                    asked = true
                    val credentials = CreateDrafts.credentials(vps)
                    // what the server refused is asked again as it stands: a name fixed at the hoster needs no edit here, nor does
                    // the copy's own port once its program is stopped (the run looks at the server anew)
                    val stands = local0.filterNot { (field, reason) ->
                        reason == Proposer.PORT_TAKEN && copyPort(field)?.let { Proposer.portHolder(it, box.classification) == null } == true
                    }
                    if (stands.isEmpty() && credentials != null && !(fromCopy && copy == null)) {
                        refused = emptyMap()
                        // the install screen at once (card p3-alone-stays): what only the server can say, the run's first step
                        // asks; the passwords stay for its «Изменить»
                        if (deploy.run(vps, RunRequest(Work.Create, create = spec), credentials, copy = copy?.content)) {
                            // (a panel's password typed under «На swgPanel» is no server's of ours)
                            SwgDrafts.clear(vps)
                            deploy.picked.value = vps
                            close()
                        } else {
                            val where = deploy.vpsTitle(deploy.active.value)
                            owners.messages.show(
                                if (where.isEmpty()) context.getString(R.string.server_run_wait) else context.getString(R.string.server_run_busy, where),
                            )
                        }
                    }
                },
                kind = BtnKind.Primary, modifier = Modifier.widthIn(min = 140.dp),
            )
        }
    }
}

private val PORTS = 1..65_535
private val PORT_FIELDS = setOf("udpPort", "webPort")

/** The copy's port is held by something here ([port] null: it is not), across the row: the field is too narrow for it. */
@Composable
private fun CopyPortBusy(box: ServerBox, port: Int?, web: Boolean) {
    if (port != null) Text(CreateTexts.copyPortBusy(port, web, Proposer.portHolder(port, box.classification)), style = Type.sub, color = Csq.colors.danger, modifier = Modifier.padding(horizontal = 4.dp))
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
    // the copy's own password for the connection stays: everybody's links name it (card p3-backup)
    val mainOfCopy = CreateCopies[vps]?.mainPassword == true
    val hidden: VisualTransformation = if (shown) VisualTransformation.None else PasswordVisualTransformation()
    fun err(value: String) = CreateDrafts.problem(value)?.takeIf { asked }
    fun accept(value: String) = value.filterNot(Char::isWhitespace).take(CreateDrafts.MAX)
    Sheet(onDismiss = leave, title = stringResource(R.string.server_create_secrets), subtitle = stringResource(if (mainOfCopy) R.string.server_copy_secrets_sub else R.string.server_create_secrets_title_sub)) {
        if (!mainOfCopy) Field(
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

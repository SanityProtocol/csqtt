package com.csqtt.client.ui.server

import com.csqtt.client.ui.settings.modeText
import android.content.Intent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.csqtt.client.DeployOwner
import com.csqtt.client.InstanceViews
import com.csqtt.client.PanelAccess
import com.csqtt.client.PanelRead
import com.csqtt.client.InstanceView
import com.csqtt.client.R
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.draw.alpha
import com.csqtt.client.checkHelp
import com.csqtt.client.NewServerOn
import com.csqtt.client.newServerOn
import com.csqtt.client.serverTabAll
import com.csqtt.client.ServerBox
import com.csqtt.client.SwgRows
import com.csqtt.client.TunnelManager
import com.csqtt.client.VpsAccess
import com.csqtt.client.VpsDeletePreview
import com.csqtt.client.VpsEntry
import com.csqtt.client.VpsState
import com.csqtt.client.copySensitive
import com.csqtt.client.instanceDetails
import com.csqtt.client.ui.components.Btn
import com.csqtt.client.ui.components.BtnKind
import com.csqtt.client.ui.components.Card
import com.csqtt.client.ui.components.Cell
import com.csqtt.client.ui.components.CheckRow
import com.csqtt.client.ui.components.DialogFrame
import com.csqtt.client.ui.components.FactKind
import com.csqtt.client.ui.components.Facts
import com.csqtt.client.ui.components.Field
import com.csqtt.client.ui.components.IconBtn
import com.csqtt.client.ui.components.Loader
import com.csqtt.client.ui.components.SecretField
import com.csqtt.client.ui.components.Sheet
import com.csqtt.client.ui.components.TextBtn
import com.csqtt.client.ui.components.ValueBox
import com.csqtt.client.ui.components.ValueRow
import com.csqtt.client.ui.design.Csq
import com.csqtt.client.ui.design.Icons
import com.csqtt.client.ui.design.Type
import com.csqtt.client.ui.profiles.restoreRemoved
import com.csqtt.client.ui.shell.LocalNav
import com.csqtt.client.ui.shell.LocalOwners
import com.csqtt.client.ui.shell.LocalStore
import com.csqtt.client.ui.shell.Routes
import com.csqtt.client.ui.shell.SecretDrafts
import com.csqtt.client.ui.tunnel.Hairline
import com.csqtt.client.vpsLine
import com.csqtt.deploy.inspect.ServerTitle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** The VPS record a dialog is about, once the store has answered; one that is gone closes the dialog. */
@Composable
internal fun rememberVps(arg: String, close: () -> Unit): VpsEntry? {
    val entries by LocalStore.current.vpsEntries.collectAsStateWithLifecycle(initialValue = null)
    val loaded = entries ?: return null
    val entry = loaded.firstOrNull { it.index == arg.toIntOrNull() }
    if (entry == null) LaunchedEffect(Unit) { close() }
    return entry
}

/** A value too long for a row beside its label goes under it, whole: a path is read, not guessed from its start. */
private const val LONG_VALUE = 24

@Composable
internal fun DetailRow(label: String, value: String, divided: Boolean) {
    if (value.length <= LONG_VALUE) {
        ValueRow(label, value, mono = true, divided = divided)
        return
    }
    if (divided) Hairline()
    Column(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 8.dp)) {
        Text(label, style = Type.fact, color = Csq.colors.muted)
        Text(value, style = Type.mono, color = Csq.colors.text)
    }
}

/**
 * «Серверы (VPS)» (F-VpsList): every VPS record, the one the tab is on marked; a tap goes to one, the pencil renames
 * it, «Добавить VPS» opens the access form of a new one. A VPS is not a profile: deleting one leaves the profiles.
 */
@Composable
internal fun VpsListSheet(close: () -> Unit) {
    val store = LocalStore.current
    val nav = LocalNav.current
    val deploy = LocalOwners.current.deploy
    val entries by store.vpsEntries.collectAsStateWithLifecycle(initialValue = null)
    val states by deploy.states.collectAsStateWithLifecycle()
    val picked by deploy.picked.collectAsStateWithLifecycle()
    val session by deploy.wide.collectAsStateWithLifecycle()
    val stored by store.allServers.collectAsStateWithLifecycle(initialValue = false)
    // kept for the next start of the app; the session's own choice is at once
    fun keep(all: Boolean) = TunnelManager.scope.launch { store.saveAllServers(all) }
    Sheet(onDismiss = close, title = stringResource(R.string.server_list_title)) {
        val list = entries ?: return@Sheet
        if (list.isNotEmpty()) {
            val all = serverTabAll(list, session, stored)
            Card(flush = true, gap = 0.dp) {
                if (list.size > 1) Cell(
                    stringResource(R.string.server_all), sub = stringResource(R.string.server_all_sub), selected = all,
                    onClick = {
                        keep(true)
                        deploy.showAll()
                        close()
                    },
                    leading = { Icon(Icons.list, contentDescription = null, modifier = Modifier.size(22.dp), tint = Csq.colors.muted) },
                )
                list.forEachIndexed { at, entry ->
                    Cell(
                        entry.title,
                        sub = vpsLine(entry, states[entry.index] ?: VpsState.Unchecked, counts = true, ::clockText),
                        selected = !all && entry.index == picked,
                        divided = at > 0 || list.size > 1,
                        onClick = {
                            keep(false)
                            deploy.show(entry.index)
                            close()
                        },
                        trailing = {
                            IconBtn(
                                Icons.pencil, stringResource(R.string.server_rename_description, entry.title), { nav.open(Routes.vpsRename(entry.index)) },
                                small = true, tint = Csq.colors.muted,
                            )
                        },
                    )
                }
            }
        }
        Btn(
            stringResource(R.string.server_add_vps),
            {
                deploy.showForm(DeployOwner.NEW_VPS)
                close()
            },
            Modifier.fillMaxWidth(), icon = Icons.plus,
        )
        Text(
            stringResource(R.string.server_list_note), style = Type.sub, color = Csq.colors.muted, textAlign = TextAlign.Center,
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

/**
 * «Где создать сервер?»: the VPS of [list], a tap [onPick]s one. One not checked yet, or that did not answer, is checked by the
 * tap and then picked; one that takes no new server says why. [onAdd]: «Добавить VPS», where no form is left by it.
 */
@Composable
internal fun VpsPickSheet(list: List<VpsEntry>, selected: Int?, onDismiss: () -> Unit, onAdd: (() -> Unit)? = null, onAccess: () -> Unit = onDismiss, onPick: (Int) -> Unit) {
    val deploy = LocalOwners.current.deploy
    val states by deploy.states.collectAsStateWithLifecycle()
    var waiting by rememberSaveable { mutableStateOf<Int?>(null) }
    val arrived = waiting?.takeIf { newServerOn(states[it] ?: VpsState.Unchecked).first == NewServerOn.Opens }
    LaunchedEffect(arrived) { if (arrived != null) onPick(arrived) }
    // the tapped one keeps no password: its access form opened on the tab, and [onAccess] clears the way to it
    val form by deploy.form.collectAsStateWithLifecycle()
    LaunchedEffect(form, waiting) { if (waiting != null && form == waiting.toString()) onAccess() }
    Sheet(onDismiss = onDismiss, title = stringResource(R.string.server_pick_title)) {
        Card(flush = true, gap = 0.dp) {
            list.forEachIndexed { at, entry ->
                val state = states[entry.index] ?: VpsState.Unchecked
                val (on, why) = newServerOn(state)
                val tap: (() -> Unit)? = when (on) {
                    NewServerOn.Opens -> ({ onPick(entry.index) })
                    NewServerOn.Checks -> ({
                        waiting = entry.index
                        deploy.check(entry.index)
                    })
                    // (a check under way: the tap waits for its end)
                    NewServerOn.Waits -> ({ waiting = entry.index })
                    NewServerOn.Off -> null
                }
                Cell(
                    entry.title,
                    modifier = if (tap == null) Modifier.alpha(0.5f).semantics { disabled() } else Modifier,
                    sub = listOfNotNull(
                        vpsLine(entry, state, counts = true, ::clockText), why, (state as? VpsState.Failed)?.let { checkHelp(it.progress) },
                    ).joinToString(". "),
                    subColor = Csq.colors.danger.takeIf { state is VpsState.Failed },
                    selected = selected?.let { it == entry.index },
                    divided = at > 0,
                    onClick = tap,
                    trailing = if (on == NewServerOn.Waits) ({ Loader(18.dp, Csq.colors.accent) }) else null,
                )
            }
        }
        if (onAdd != null) Btn(stringResource(R.string.server_add_vps), onAdd, Modifier.fillMaxWidth(), icon = Icons.plus)
    }
}

/** «Переименовать VPS» (F-VpsRename): its own label; left empty, the VPS is called by its address. */
@Composable
internal fun VpsRenameDialog(arg: String, close: () -> Unit) {
    val store = LocalStore.current
    val entry = rememberVps(arg, close) ?: return
    // null until something is typed: the field shows the name as it stands
    var typed by rememberSaveable { mutableStateOf<String?>(null) }
    DialogFrame(
        title = stringResource(R.string.server_rename_title),
        onDismiss = close,
        actions = {
            TextBtn(stringResource(R.string.action_cancel), close)
            Btn(
                stringResource(R.string.action_save),
                {
                    // on the app's scope: the name is stored even if the dialog's own scope ends with it
                    TunnelManager.scope.launch { store.renameVps(entry.index, typed ?: entry.name) }
                    close()
                },
                kind = BtnKind.Primary,
            )
        },
    ) {
        Field(stringResource(R.string.server_field_name), typed ?: entry.name, { typed = it }, hint = stringResource(R.string.server_field_name_hint))
    }
}

/**
 * «Переименовать» of a server (card p3-server-title): the name is the server's own, kept on it, so another phone sees it too;
 * left empty, the server is called as one that never had a name. The dialog stays until it is written: a server that did not
 * answer leaves what was typed.
 */
@Composable
internal fun ServerRenameDialog(arg: String, close: () -> Unit) {
    val owners = LocalOwners.current
    val store = LocalStore.current
    val (vps, kind, key) = arg.split('|', limit = 3).let { Triple(it[0], it.getOrNull(1), it.getOrNull(2).orEmpty()) }
    val onPanel = kind == "swg"
    val entry = rememberVps(vps, close) ?: return
    val states by owners.deploy.states.collectAsStateWithLifecycle()
    val nodes by owners.deploy.swgNodes.collectAsStateWithLifecycle()
    val phone by store.serverProfiles.collectAsStateWithLifecycle(initialValue = null)
    val swg by store.swgServerProfiles.collectAsStateWithLifecycle(initialValue = null)
    val own = phone ?: return
    val onSwg = swg ?: return
    val box = when (val state = states[entry.index]) {
        is VpsState.Checked -> state.box
        is VpsState.Ended -> state.box
        else -> null
    }
    val view = if (onPanel || box == null) null else InstanceViews.of(box, entry.index, entry.host, own).firstOrNull { it.key == key }
    val listed = if (onPanel) nodes[entry.index]?.servers?.firstOrNull { it.iface == key } else null
    if (view == null && listed == null) {
        LaunchedEffect(Unit) { close() }
        return
    }
    val was = view?.ownTitle ?: listed?.title.orEmpty()
    val profiles = view?.profiles?.map { it.index }
        ?: SwgRows.profiles(entry.index, key, onSwg.map { it.first }, onSwg.associate { it.first.index to it.second }).map { it.index }
    val follow by produceState(emptyList<String>(), profiles, was) { value = store.titleFollowerNames(entry.index, profiles, was) }
    var typed by rememberSaveable { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    var failure by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    DialogFrame(
        title = stringResource(R.string.server_title_rename_title),
        subtitle = view?.name ?: key,
        onDismiss = close,
        actions = {
            TextBtn(stringResource(R.string.action_cancel), close)
            Btn(
                stringResource(R.string.action_save),
                {
                    val title = ServerTitle.clean(typed ?: was)
                    if (title == was) close() else {
                        busy = true
                        failure = null
                        scope.launch {
                            failure = owners.deploy.rename(entry.index, key, onPanel, title, profiles)
                            busy = false
                            if (failure == null) close()
                        }
                    }
                },
                kind = BtnKind.Primary, busy = busy, enabled = !busy,
            )
        },
    ) {
        val hint = when (follow.size) {
            0 -> stringResource(R.string.server_title_rename_hint)
            1 -> stringResource(R.string.server_title_rename_follow, follow.single())
            else -> stringResource(R.string.server_title_rename_follow_many, follow.joinToString(", ") { "«$it»" })
        }
        Field(
            stringResource(R.string.server_title_field), typed ?: was, { typed = ServerTitle.typed(it); failure = null },
            placeholder = stringResource(R.string.server_title_placeholder), error = failure, hint = hint, enabled = !busy,
        )
    }
}

/**
 * «Удалить VPS из приложения» (F-VpsDelete, F-VpsDeleteChecked; the operator, 2026-12-01): the phone forgets how it
 * signs in to the VPS, and nothing changes on it. The profiles that connect to its servers stay and connect as before;
 * «Удалить и профили» is for a server that is gone, and turns their lines from kept to gone. The message after it has
 * «Вернуть» (F-VpsDeleted).
 */
@Composable
internal fun VpsDeleteDialog(arg: String, close: () -> Unit) {
    val store = LocalStore.current
    val owners = LocalOwners.current
    val context = LocalContext.current.applicationContext
    val entry = rememberVps(arg, close) ?: return
    val read by remember(entry.index) { store.vpsDeletePreview(entry.index) }.collectAsStateWithLifecycle(initialValue = null)
    val (preview, names) = read ?: return
    var withProfiles by rememberSaveable { mutableStateOf(false) }
    fun quoted(profiles: List<Int>) = profiles.joinToString(", ") { "«${names[it].orEmpty()}»" }
    DialogFrame(
        title = stringResource(if (entry.name.isBlank()) R.string.server_delete_title_address else R.string.server_delete_title, entry.title),
        onDismiss = close,
        actions = {
            TextBtn(stringResource(R.string.action_cancel), close)
            Btn(stringResource(R.string.action_delete), { deleteVps(context, owners, store, entry, preview, withProfiles); close() }, kind = BtnKind.Destroy)
        },
    ) {
        // the app's own key leaves with the VPS (the operator, 2026-12-03): its line is taken off the server first
        Text(stringResource(if (entry.appKey) R.string.server_delete_text_key else R.string.server_delete_text), style = Type.body, color = Csq.colors.text)
        Facts(
            listOf(
                FactKind.Gone to stringResource(if (entry.appKey) R.string.server_delete_gone_key else R.string.server_delete_gone_ssh),
                FactKind.Kept to stringResource(R.string.server_delete_kept_server),
            ) + (preview.keep + preview.shadows).map { profile ->
                when {
                    withProfiles -> FactKind.Gone to stringResource(R.string.server_delete_gone_profile, names[profile].orEmpty())
                    // a profile that dials nothing itself connects nobody: it stays as what holds the panel's sign-in
                    profile in preview.shadows -> FactKind.Kept to stringResource(R.string.server_delete_kept_holder, names[profile].orEmpty())
                    else -> FactKind.Kept to stringResource(R.string.server_delete_kept_profile, names[profile].orEmpty())
                }
            },
        )
        if (entry.appKey) Text(stringResource(R.string.server_delete_key_note), style = Type.sub, color = Csq.colors.muted)
        if (preview.keep.isNotEmpty() || preview.shadows.isNotEmpty()) {
            ValueBox {
                CheckRow(
                    stringResource(R.string.server_delete_with_profiles), withProfiles, { withProfiles = it },
                    Modifier.padding(horizontal = 14.dp),
                    sub = stringResource(R.string.server_delete_with_profiles_sub, quoted(preview.keep + preview.shadows)),
                )
            }
        }
    }
}

private fun deleteVps(
    context: android.content.Context,
    owners: com.csqtt.client.AppOwners,
    store: com.csqtt.client.SettingsStore,
    entry: VpsEntry,
    preview: VpsDeletePreview,
    withProfiles: Boolean,
) {
    val messages = owners.messages
    TunnelManager.scope.launch(Dispatchers.Main) {
        val goes = if (withProfiles) preview.keep + preview.shadows else emptyList()
        // the tunnel may run on a profile that would go with the VPS: it is not deleted from under its run
        if (TunnelManager.connectionState.value.powerIsOn && TunnelManager.runTargetProfile() in goes) {
            messages.show(context.modeText(R.string.profile_delete_running, R.string.proxy_profile_delete_running))
            return@launch
        }
        // a run on it goes on at the server whatever the phone forgets: its result needs the record
        if (owners.deploy.active.value == entry.index) {
            messages.show(context.getString(R.string.server_delete_running))
            return@launch
        }
        // a check of it still under way ends here: there is no record left for its result; nor a form for its access
        owners.deploy.cancel(entry.index)
        owners.deploy.showForm(null)
        // the app's own key leaves the server with the VPS: taken off first, over its own sign-in (the operator, 2026-12-03)
        if (entry.appKey) messages.show(context.getString(R.string.server_delete_key_working))
        val keyOff = if (entry.appKey) owners.deploy.removeAppKey(entry.index) else true
        // another key's sign-in goes on: nothing was tried, and the VPS stays until it can be done whole (the verify's N1)
        if (keyOff == null) {
            messages.show(context.getString(R.string.server_key_wait))
            return@launch
        }
        val keyStays = entry.appKey && !keyOff
        val removed = store.deleteVps(entry.index, withProfiles)
        val text = context.getString(if (entry.name.isBlank()) R.string.server_deleted_address else R.string.server_deleted, entry.title) +
            if (keyStays) context.getString(R.string.server_deleted_key_stays) else ""
        // what went is kept while the message stands: «Вернуть» writes the record back whole, and the profiles with it
        messages.show(text, context.getString(R.string.action_restore)) { restoreRemoved(context, store, messages, removed) }
    }
}

/**
 * «SSH-ключ сервера изменился» (F-HostKeyChanged; D1): both fingerprints, whole, and the two answers. It is a question
 * until it is answered — it comes back with the screen and with the process — and closing it is «Отмена»: the new key is
 * taken only by «Доверять новому ключу», and exactly the one shown.
 */
@Composable
internal fun HostKeyDialog(arg: String, close: () -> Unit) {
    val deploy = LocalOwners.current.deploy
    val ready by deploy.ready.collectAsStateWithLifecycle()
    val states by deploy.states.collectAsStateWithLifecycle()
    val index = arg.toIntOrNull()
    // what was kept is read first: a question restored with the process is not closed for want of its state
    if (!ready) return
    val question = states[index] as? VpsState.KeyChanged
    if (index == null || question == null) {
        LaunchedEffect(Unit) { close() }
        return
    }
    val refuse = {
        deploy.refuseKey(index)
        close()
    }
    DialogFrame(
        title = stringResource(R.string.server_key_changed_title),
        onDismiss = refuse,
        dismissOnOutside = false,
        actions = {
            TextBtn(stringResource(R.string.action_cancel), refuse)
            Btn(
                stringResource(R.string.server_key_trust),
                {
                    deploy.trustKey(index)
                    close()
                },
                kind = BtnKind.Primary,
            )
        },
    ) {
        Text(stringResource(R.string.server_key_changed_text, "${question.host}:${question.port}"), style = Type.body, color = Csq.colors.text)
        Text(stringResource(R.string.server_key_changed_warn), style = Type.fact, color = Csq.colors.muted)
        ValueBox {
            Column(Modifier.padding(horizontal = 14.dp, vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                for ((label, print) in listOf(R.string.server_key_was to question.pinned, R.string.server_key_now to question.presented)) {
                    Column {
                        Text(stringResource(label), style = Type.sub, color = Csq.colors.muted)
                        // whole, never cut: it is there to be compared
                        Text(print, style = Type.mono, color = Csq.colors.text)
                    }
                }
            }
        }
    }
}

private const val MAX_KEY_FILE = 64 * 1024

/**
 * «Ключ SSH» (F-SshKeys): the private key the access form signs in with, pasted or read from a file, its passphrase
 * and an OpenSSH certificate where the server asks for one. In memory only until «Проверить сервер» stores the form;
 * «Сохранить» puts it into the form's draft, any other way out drops what was typed here.
 */
@Composable
internal fun SshKeysSheet(target: String, close: () -> Unit) {
    val store = LocalStore.current
    val context = LocalContext.current.applicationContext
    val messages = LocalOwners.current.messages
    val index = target.toIntOrNull()
    val stored by produceState<VpsAccess?>(if (index == null) VpsAccess() else null, index) {
        if (index != null) value = store.vpsAccess(index) ?: VpsAccess()
    }
    val record = stored ?: return
    fun own(field: String) = AccessDraft.key(target, "sheet-$field")
    fun form(field: String, kept: String) = SecretDrafts.typed(AccessDraft.key(target, field)) ?: kept
    val holdsKey = form(AccessDraft.PRIVATE_KEY, record.privateKey).isNotBlank()
    val byKey = AccessDraft.byKey(target, record.byKey)
    var asked by rememberSaveable { mutableStateOf(false) }
    val typedKey = SecretDrafts[own(AccessDraft.PRIVATE_KEY)]
    val leave = {
        SecretDrafts.clear(AccessDraft.key(target, "sheet-"))
        close()
    }
    val fileFailed = stringResource(R.string.server_keys_file_failed)
    val pick = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            TunnelManager.scope.launch(Dispatchers.Main) {
                val text = withContext(Dispatchers.IO) {
                    runCatching {
                        context.contentResolver.openInputStream(uri)?.use { input ->
                            // a key is a few kilobytes: whatever else was picked is not read into memory whole
                            val bytes = ByteArray(MAX_KEY_FILE)
                            var size = 0
                            while (size < bytes.size) {
                                val read = input.read(bytes, size, bytes.size - size)
                                if (read < 0) break
                                size += read
                            }
                            String(bytes, 0, size, Charsets.UTF_8)
                        }
                    }.getOrNull()
                }
                if (text.isNullOrBlank()) messages.show(fileFailed) else SecretDrafts.type(own(AccessDraft.PRIVATE_KEY), text)
            }
        }
    }
    Sheet(onDismiss = leave, title = stringResource(R.string.server_keys_title), subtitle = stringResource(R.string.server_keys_sub), messages = messages) {
        Field(
            stringResource(R.string.server_keys_private), typedKey, { SecretDrafts.type(own(AccessDraft.PRIVATE_KEY), it) },
            placeholder = stringResource(if (holdsKey) R.string.server_keys_private_stored else R.string.server_keys_private_placeholder),
            error = stringResource(R.string.server_err_key).takeIf { asked && typedKey.isBlank() && !holdsKey },
            hint = stringResource(R.string.server_keys_private_hint), mono = true, lines = 5,
        )
        Row { Btn(stringResource(R.string.server_keys_file), { pick.launch(arrayOf("*/*")) }, small = true, icon = Icons.clipboard) }
        SecretField(
            stringResource(R.string.server_keys_passphrase), own(AccessDraft.PASSPHRASE),
            placeholder = stringResource(R.string.server_keys_passphrase_placeholder), stored = form(AccessDraft.PASSPHRASE, record.keyPassphrase),
        )
        Field(
            stringResource(R.string.server_keys_cert),
            SecretDrafts.typed(own(AccessDraft.CERTIFICATE)) ?: form(AccessDraft.CERTIFICATE, record.certificate),
            { SecretDrafts.type(own(AccessDraft.CERTIFICATE), it) },
            placeholder = stringResource(R.string.server_keys_cert_placeholder), mono = true, lines = 3,
        )
        EndRow {
            if (byKey) {
                TextBtn(
                    stringResource(R.string.server_keys_remove),
                    {
                        SecretDrafts.type(AccessDraft.key(target, AccessDraft.BY_KEY), "0")
                        leave()
                    },
                    danger = true,
                )
            }
            Btn(
                stringResource(R.string.action_save),
                {
                    asked = true
                    if (typedKey.isNotBlank() || holdsKey) {
                        if (typedKey.isNotBlank()) SecretDrafts.type(AccessDraft.key(target, AccessDraft.PRIVATE_KEY), typedKey.trim() + "\n")
                        for (field in listOf(AccessDraft.PASSPHRASE, AccessDraft.CERTIFICATE)) {
                            SecretDrafts.typed(own(field))?.let { SecretDrafts.type(AccessDraft.key(target, field), it) }
                        }
                        SecretDrafts.type(AccessDraft.key(target, AccessDraft.BY_KEY), "1")
                        leave()
                    }
                },
                kind = BtnKind.Primary, modifier = Modifier.widthIn(min = 140.dp),
            )
        }
    }
}

/** The VPS, the list and the card a sheet of one installation ([arg]: «vps|key») was opened over; [close]d where they are gone. */
@Composable
private fun rememberInstance(arg: String, close: () -> Unit): Triple<VpsEntry, ServerBox, InstanceView>? {
    val store = LocalStore.current
    val deploy = LocalOwners.current.deploy
    val ready by deploy.ready.collectAsStateWithLifecycle()
    val states by deploy.states.collectAsStateWithLifecycle()
    val entries by store.vpsEntries.collectAsStateWithLifecycle(initialValue = null)
    val profiles by store.serverProfiles.collectAsStateWithLifecycle(initialValue = null)
    if (!ready) return null
    val list = entries ?: return null
    val phone = profiles ?: return null
    val index = arg.substringBefore('|').toIntOrNull()
    val entry = list.firstOrNull { it.index == index }
    // the list it was opened from: a check's, or the one under a run's result
    val box = when (val state = states[index]) {
        is VpsState.Checked -> state.box
        is VpsState.Ended -> state.box
        else -> null
    }
    val view = if (entry == null || box == null) null else remember(box, entry, phone) {
        InstanceViews.of(box, entry.index, entry.host, phone).firstOrNull { it.key == arg.substringAfter('|') }
    }
    // the list it was opened from is gone (a new check, the VPS deleted): so is what it showed
    if (entry == null || box == null || view == null) {
        LaunchedEffect(Unit) { close() }
        return null
    }
    return Triple(entry, box, view)
}

/** «Подробнее» (F-InstanceDetails): what the inspection read of one installation. Nothing here changes the server. */
@Composable
internal fun InstanceDetailsSheet(arg: String, close: () -> Unit) {
    val messages = LocalOwners.current.messages
    val (_, box, view) = rememberInstance(arg, close) ?: return
    Sheet(onDismiss = close, title = view.title, messages = messages) {
        ValueBox {
            instanceDetails(view.entry.installation, box.checkedAt, ::clockText).forEachIndexed { at, (label, value) -> DetailRow(label, value, divided = at > 0) }
        }
        EndRow { Btn(stringResource(R.string.action_close), close, modifier = Modifier.widthIn(min = 140.dp)) }
    }
}

/**
 * «Доступ к панели» of a server: the link, the login and the password (the operator, 2026-12-01: «Показать доступ») — as a
 * profile of this phone holds them, else read over SSH while the sheet is open, with no profile made and nothing kept (item
 * 21 of 2.6.1; the operator, 2026-12-22: «open panel of any server they want without having to connect to it first»).
 */
@Composable
internal fun PanelAccessSheet(arg: String, close: () -> Unit) {
    val store = LocalStore.current
    val deploy = LocalOwners.current.deploy
    val messages = LocalOwners.current.messages
    val (entry, _, view) = rememberInstance(arg, close) ?: return
    val holder = view.panelHolder?.index
    val readId = view.panelReadId
    val name = view.label
    val local = view.entry.installation.claims.panelLocal
    val unknown = stringResource(R.string.server_panel_unknown)
    var attempt by remember { mutableIntStateOf(0) }
    val panel by produceState<PanelRead>(PanelRead.Reading, holder, readId, attempt) {
        val held = holder?.let { store.panelAccess(it) }
        value = when {
            held != null -> PanelRead.Read(held, local)
            readId == null -> PanelRead.Failed(unknown)
            else -> {
                value = PanelRead.Reading
                deploy.readPanel(entry.index, name, readId)
            }
        }
    }
    Sheet(onDismiss = close, title = stringResource(R.string.server_panel_title), subtitle = view.title, messages = messages) {
        when (val read = panel) {
            is PanelRead.Read -> ValueBox { PanelAccessRows(read.access, local = read.local, titled = false) }
            else -> ValueBox { PanelReadRows((read as? PanelRead.Failed)?.reason) { attempt++ } }
        }
        EndRow { Btn(stringResource(R.string.action_close), close, modifier = Modifier.widthIn(min = 140.dp)) }
    }
}

/** The panel's block while it is read from the server, and where it could not be ([failure]): why, and «Повторить». */
@Composable
private fun PanelReadRows(failure: String?, retry: () -> Unit) {
    Column(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (failure == null) {
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                Loader(18.dp, Csq.colors.accentText)
                Text(stringResource(R.string.server_panel_reading), style = Type.sub, color = Csq.colors.muted)
            }
        } else {
            Text(failure, style = Type.sub, color = Csq.colors.danger)
            Btn(stringResource(R.string.server_retry), retry, small = true)
        }
    }
}

/**
 * How a server's panel is opened, as a profile holds it or its server gave it: the link — whole —, «Открыть» and
 * «Копировать», the login and the password behind «Показать». In «Доступ к панели», and under a result that wrote the profile,
 * where the block says what it is ([titled]).
 * [local] (card p3-phone-2, D11; the operator, 2026-12-15 point 6): the panel listens on the server alone (`--web-bind
 * 127.0.0.1`, «Панель только для своего прокси»), so no outside link opens it — said, with the address on the server to
 * copy for the user's proxy or SSH tunnel.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun PanelAccessRows(access: PanelAccess, local: Boolean = false, titled: Boolean = true) {
    val context = LocalContext.current
    val messages = LocalOwners.current.messages
    // shown until the screen is made again, and no longer: as a password's field does
    var shown by remember { mutableStateOf(false) }
    Column(Modifier.padding(horizontal = 14.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (titled) Text(stringResource(R.string.server_panel_title), style = Type.cardTitle, color = Csq.colors.text)
        if (local) {
            Text(stringResource(R.string.server_panel_local), style = Type.sub, color = Csq.colors.text)
            val address = access.localUrl()
            Text(address, style = Type.mono, color = Csq.colors.muted)
            val copied = stringResource(R.string.server_panel_copied)
            // the address carries the panel's secret path: copied as a password is
            Btn(stringResource(R.string.server_panel_copy_local), { if (context.copySensitive("panel", address)) messages.show(copied) }, small = true, icon = Icons.copy)
        } else if (access.url.isNotEmpty()) {
        // whole: it is the address the user types or checks against the browser's
        Text(access.url, style = Type.mono, color = Csq.colors.accentText)
        // side by side where they fit, one under the other on a narrow screen: a word is never cut
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            val notOpened = stringResource(R.string.link_not_opened)
            Btn(
                stringResource(R.string.server_panel_open),
                { if (!context.openInBrowser(access.url)) messages.show(notOpened) },
                small = true,
            )
            val copied = stringResource(R.string.server_panel_copied)
            Btn(
                stringResource(R.string.action_copy),
                // the link carries the panel's secret path: copied as a password is
                { if (context.copySensitive("panel", access.url)) messages.show(copied) },
                small = true, icon = Icons.copy,
            )
        }
        }
    }
    ValueRow(stringResource(R.string.server_panel_login), access.login, mono = true)
    Row(
        Modifier.fillMaxWidth().padding(start = 14.dp, end = 6.dp), horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(stringResource(R.string.server_panel_password), style = Type.fact, color = Csq.colors.muted)
        val passwordCopied = stringResource(R.string.server_panel_password_copied)
        val hiddenSaid = stringResource(R.string.server_panel_password_hidden)
        // a tap copies it, shown or hidden (a hidden one is the one most worth copying), marked sensitive as the link is
        Text(
            if (shown) access.password else "••••••••", style = Type.mono, color = Csq.colors.text, textAlign = TextAlign.End,
            modifier = Modifier.weight(1f)
                .heightIn(min = 48.dp)
                .clickable(onClickLabel = stringResource(R.string.server_panel_copy_password), role = Role.Button) {
                    if (context.copySensitive("password", access.password)) messages.show(passwordCopied)
                }
                // hidden, TalkBack says so, never eight bullets (the review's F6)
                .then(if (shown) Modifier else Modifier.semantics { contentDescription = hiddenSaid })
                .wrapContentHeight(),
        )
        // card p3-phone-2 (D10; the operator, 2026-12-15 point 10): the icon says that a tap copies — the same copy
        IconBtn(Icons.copy, stringResource(R.string.server_panel_copy_password), {
            if (context.copySensitive("password", access.password)) messages.show(passwordCopied)
        }, small = true, tint = Csq.colors.muted)
        TextBtn(stringResource(if (shown) R.string.server_panel_hide else R.string.server_panel_show), { shown = !shown })
    }
}

package com.csqtt.client.ui.settings

import com.csqtt.client.LinkImport
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.runtime.produceState
import android.provider.DocumentsContract
import android.content.ClipboardManager
import android.content.Context
import android.net.Uri
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.triStateToggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.unit.dp
import com.csqtt.client.BackupParts
import com.csqtt.client.PendingRestore
import com.csqtt.client.R
import com.csqtt.client.StoreBackup
import com.csqtt.client.TunnelManager
import com.csqtt.client.VpnPlan
import com.csqtt.client.copySensitive
import com.csqtt.client.ui.components.Btn
import com.csqtt.client.ui.components.BtnKind
import com.csqtt.client.ui.components.Card
import com.csqtt.client.ui.components.CheckRow
import com.csqtt.client.ui.components.DialogFrame
import com.csqtt.client.ui.components.Seg
import com.csqtt.client.ui.components.Sheet
import com.csqtt.client.ui.design.Csq
import com.csqtt.client.ui.design.Icons
import com.csqtt.client.ui.design.Type
import com.csqtt.client.ui.shell.LocalNav
import com.csqtt.client.ui.shell.LocalOwners
import com.csqtt.client.ui.shell.LocalStore
import com.csqtt.client.ui.shell.Routes
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** The most a file read for an import may hold: a backup of 32 profiles is far below it. */
private const val FILE_LIMIT = 2 * 1024 * 1024

/**
 * «Импорт и экспорт настроек» (P3 B6a-3; board F-ImportExport; M-42): over «Настройки». «Экспорт»: «Все профили (полная
 * копия)» as the master of the four parts ([BackupParts]), the two things a full copy carries only when asked — the servers'
 * passwords and the Wi-Fi's networks —, the warning, «Скопировать» and «Сохранить». «Импорт»: the parts a partial file
 * writes into the open profile, «Из файла» and «Из буфера»; a full copy is recognised by itself and asks first
 * ([RestoreConfirmDialog]). Each result is said on the sheet's own card: a message is drawn under a sheet.
 */
@Composable
internal fun BackupSheet(close: () -> Unit) {
    val context = LocalContext.current.applicationContext
    val store = LocalStore.current
    val nav = LocalNav.current
    val colors = Csq.colors
    var importing by rememberSaveable { mutableStateOf(false) }
    var tunnel by rememberSaveable { mutableStateOf(true) }
    var deploy by rememberSaveable { mutableStateOf(true) }
    var routes by rememberSaveable { mutableStateOf(true) }
    var settings by rememberSaveable { mutableStateOf(true) }
    var passwords by rememberSaveable { mutableStateOf(false) }
    var wifi by rememberSaveable { mutableStateOf(false) }
    var resultText by rememberSaveable { mutableStateOf<String?>(null) }
    var resultOk by rememberSaveable { mutableStateOf(true) }
    val parts = BackupParts(tunnel, deploy, routes, settings)
    // the profile a one-profile file is read from and written into: the open one, which «Настройки» covers (F8)
    val active by store.activeProfile.collectAsStateWithLifecycle(initialValue = null)
    val entries by store.profileEntries.collectAsStateWithLifecycle(initialValue = emptyList())
    val openName = entries.firstOrNull { it.index == active }?.name
    fun set(next: BackupParts) {
        tunnel = next.tunnel
        deploy = next.deploy
        routes = next.routes
        settings = next.settings
    }
    fun say(text: String, ok: Boolean) {
        resultText = text
        resultOk = ok
    }

    // what is written: the full copy with what was asked for, or the open profile's parts — read when asked, from the store
    suspend fun exported(): String = if (parts.all) {
        store.exportBackupJson(serverSecrets = passwords, wifi = wifi)
    } else {
        store.exportConfigJson(includeTunnel = tunnel, includeDeploy = deploy, includeExceptions = routes, includeSettings = settings)
    }
    suspend fun import(text: String, fromFile: Boolean) {
        // the sections of a one-profile file the chosen parts take (the review's F5: a file holding none is said so)
        val taken = runCatching { org.json.JSONObject(text) }.getOrNull()?.let { root ->
            listOf(tunnel to "tunnel", deploy to "deploy", routes to "exceptions", settings to "settings").filter { (on, key) -> on && root.has(key) }
        }
        when {
            text.isBlank() -> say(context.getString(if (fromFile) R.string.backup_file_empty else R.string.backup_empty), ok = false)
            StoreBackup.isBackup(text) -> {
                // a full copy replaces everything: it asks first, and never while a run owns the store — running, starting,
                // stopping or paused (the review's F2: LinkImport's rule)
                if (LinkImport.tunnelBusy()) {
                    say(context.modeText(R.string.backup_vpn_on, R.string.proxy_backup_vpn_on), ok = false)
                } else {
                    // kept encrypted off the main thread: a file may be 2 MiB (the review's F10); a keystore that fails says so
                    // (F7)
                    val id = withContext(Dispatchers.IO) { runCatching { PendingRestore.put(context, text) }.getOrNull() }
                    if (id == null) say(context.getString(R.string.backup_keep_failed), ok = false)
                    else nav.open(Routes.restoreConfirm(id))
                }
            }
            parts.none -> say(context.getString(R.string.backup_pick_one), ok = false)
            taken == null -> say(context.getString(R.string.backup_import_failed), ok = false)
            taken.isEmpty() -> say(context.getString(R.string.backup_no_parts), ok = false)
            else -> {
                val vpnBefore = store.vpnSettings.first()
                val ok = runCatching {
                    store.importConfigJson(text, includeTunnel = tunnel, includeDeploy = deploy, includeExceptions = routes, includeSettings = settings)
                }.getOrDefault(false)
                if (!ok) {
                    say(context.getString(R.string.backup_import_failed), ok = false)
                    return
                }
                // what it wrote of the VPN interface's own settings reaches a tunnel on this profile at once, as an edit on
                // the screens does (card p3-apply-bar); the core's part waits for a reconnect, under the apply bar
                if (VpnPlan.settingsDiffer(vpnBefore, store.vpnSettings.first(), Build.VERSION.SDK_INT) &&
                    store.selectedProfileIndex.first() == TunnelManager.runTargetProfile()
                ) {
                    TunnelManager.reloadVpn()
                }
                val names = taken.joinToString(", ") { (_, key) ->
                    context.getString(
                        when (key) {
                            "tunnel" -> R.string.backup_part_tunnel
                            "deploy" -> R.string.backup_part_deploy
                            "exceptions" -> R.string.backup_part_routes
                            else -> R.string.backup_part_settings
                        },
                    ).lowercase()
                }
                say(context.getString(R.string.backup_imported_parts, names), ok = true)
            }
        }
    }

    val saveFile = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri: Uri? ->
        if (uri == null) return@rememberLauncherForActivityResult
        TunnelManager.scope.launch(Dispatchers.Main) {
            // whether the document was opened for writing: only then did this save change it (the verify's V2)
            var opened = false
            val error = runCatching {
                val text = exported()
                withContext(Dispatchers.IO) {
                    val out = context.contentResolver.openOutputStream(uri, "wt") ?: error(context.getString(R.string.backup_no_stream))
                    opened = true
                    out.use { it.write(text.toByteArray()) }
                }
            }.exceptionOrNull()
            if (error == null) {
                say(context.getString(R.string.backup_saved), ok = true)
            } else {
                // what this save cut short goes (the review's F7) — a document never opened is left as it was: it may be one
                // the user picked to write over (the verify's V2)
                if (opened) withContext(Dispatchers.IO) { runCatching { DocumentsContract.deleteDocument(context.contentResolver, uri) } }
                say(context.getString(R.string.backup_save_failed, error.message ?: error.javaClass.simpleName), ok = false)
            }
        }
    }
    val openFile = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri == null) return@rememberLauncherForActivityResult
        TunnelManager.scope.launch(Dispatchers.Main) {
            val read = withContext(Dispatchers.IO) {
                runCatching {
                    (context.contentResolver.openInputStream(uri) ?: error(context.getString(R.string.backup_no_stream))).use { input ->
                        // read in steps up to one byte past the limit: InputStream.readNBytes is Android 13's alone (the
                        // review's F1), as «Маршруты»'s file reads it
                        val out = java.io.ByteArrayOutputStream()
                        val buffer = ByteArray(8192)
                        while (out.size() <= FILE_LIMIT) {
                            val n = input.read(buffer, 0, minOf(buffer.size, FILE_LIMIT + 1 - out.size()))
                            if (n < 0) break
                            out.write(buffer, 0, n)
                        }
                        require(out.size() <= FILE_LIMIT) { context.getString(R.string.backup_too_big) }
                        out.toString(Charsets.UTF_8.name())
                    }
                }
            }
            read.fold({ import(it, fromFile = true) }, { say(context.getString(R.string.backup_read_failed, it.message ?: it.javaClass.simpleName), ok = false) })
        }
    }

    Sheet(close, title = stringResource(R.string.backup_title)) {
        Seg(
            listOf(stringResource(R.string.backup_export), stringResource(R.string.backup_import)),
            if (importing) 1 else 0,
            { picked ->
                importing = picked == 1
                resultText = null
            },
        )
        if (!importing) {
            Card(flush = true) {
                Column(Modifier.padding(horizontal = 16.dp)) {
                    MasterRow(stringResource(R.string.backup_all), stringResource(R.string.backup_all_sub), parts.master) { set(parts.masterTapped()) }
                }
            }
        }
        Text(stringResource(R.string.backup_parts), style = Type.section, color = colors.muted, modifier = Modifier.padding(start = 4.dp))
        Card(flush = true) {
            Column(Modifier.padding(horizontal = 16.dp)) {
                CheckRow(stringResource(R.string.backup_part_tunnel), tunnel, { tunnel = it })
                CheckRow(stringResource(R.string.backup_part_deploy), deploy, { deploy = it })
                CheckRow(stringResource(R.string.backup_part_routes), routes, { routes = it })
                CheckRow(stringResource(R.string.backup_part_settings), settings, { settings = it })
            }
        }
        if (!importing && parts.all) {
            Text(stringResource(R.string.backup_extra), style = Type.section, color = colors.muted, modifier = Modifier.padding(start = 4.dp))
            Card(flush = true) {
                Column(Modifier.padding(horizontal = 16.dp)) {
                    CheckRow(stringResource(R.string.backup_passwords), passwords, { passwords = it }, sub = stringResource(R.string.backup_passwords_sub))
                    CheckRow(stringResource(R.string.backup_wifi), wifi, { wifi = it }, sub = stringResource(R.string.backup_wifi_sub))
                }
            }
        }
        // what a one-profile file is read into is said on «Импорт» always, where all four parts are its default (the
        // verify's V1); on «Экспорт» only for a partial copy
        if (importing || !parts.all) {
            openName?.let { Text(stringResource(R.string.backup_profile, it), style = Type.sub, color = colors.muted, modifier = Modifier.padding(horizontal = 4.dp)) }
        }
        // the file holds connection passwords and call links with the full copy, «Туннель» or «Деплой» (the review's F8)
        if (!importing && (parts.all || tunnel || deploy)) {
            Note(
                stringResource(if (passwords && parts.all) R.string.backup_warning_ssh else R.string.backup_warning),
                stringResource(R.string.backup_warning_keep), Icons.lock, colors.warn, colors.warnSoft,
            )
        }
        if (importing) Text(stringResource(R.string.backup_import_hint), style = Type.sub, color = colors.muted, modifier = Modifier.padding(horizontal = 4.dp))
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (importing) {
                Btn(
                    stringResource(R.string.backup_from_file), { openFile.launch(arrayOf("application/json", "text/*")) },
                    Modifier.weight(1f), kind = BtnKind.Primary, icon = Icons.file,
                )
                Btn(
                    stringResource(R.string.backup_from_clipboard),
                    { TunnelManager.scope.launch(Dispatchers.Main) { import(readClipboard(context), fromFile = false) } },
                    Modifier.weight(1f), icon = Icons.clipboard,
                )
            } else {
                Btn(
                    stringResource(R.string.backup_copy),
                    {
                        TunnelManager.scope.launch(Dispatchers.Main) {
                            val copied = runCatching { context.copySensitive(COPY_LABEL, exported()) }.getOrDefault(false)
                            say(context.getString(if (copied) R.string.backup_copied else R.string.backup_copy_failed), ok = copied)
                        }
                    },
                    Modifier.weight(1f), kind = BtnKind.Primary, icon = Icons.copy, enabled = !parts.none,
                )
                Btn(
                    stringResource(R.string.backup_save), { saveFile.launch(fileName(full = parts.all)) },
                    Modifier.weight(1f), icon = Icons.file, enabled = !parts.none,
                )
            }
        }
        resultText?.let { text ->
            // TalkBack hears it, as it heard classic's toasts (the review's F9)
            Note(
                text, null, if (resultOk) Icons.check else Icons.alert, if (resultOk) colors.ok else colors.danger,
                if (resultOk) colors.okSoft else colors.dangerSoft,
                Modifier.semantics { liveRegion = LiveRegionMode.Polite },
            )
        }
    }
}

private const val COPY_LABEL = "CSQTT config"

/** The file's name as classic wrote it, the system's «Сохранить как» choosing where. */
private fun fileName(full: Boolean): String =
    "${if (full) "csqtt-backup" else "csqtt-config"}-${SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())}.json"

private fun readClipboard(context: Context): String =
    (context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).primaryClip
        ?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(context)?.toString()?.trim().orEmpty()

/** «Все профили (полная копия)»: a check that is also «—» while some of the parts are chosen. */
@Composable
private fun MasterRow(title: String, sub: String, state: Boolean?, onTap: () -> Unit) {
    val colors = Csq.colors
    val toggle = when (state) {
        true -> ToggleableState.On
        false -> ToggleableState.Off
        null -> ToggleableState.Indeterminate
    }
    Row(
        Modifier.fillMaxWidth().defaultMinSize(minHeight = 44.dp).triStateToggleable(toggle, role = Role.Checkbox, onClick = onTap),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f).padding(vertical = 8.dp)) {
            Text(title, style = Type.body, color = colors.text)
            Text(sub, style = Type.sub, color = colors.muted)
        }
        val on = state != false
        Box(
            Modifier.size(20.dp).clip(RoundedCornerShape(6.dp))
                .background(if (on) colors.accent else Color.Transparent)
                .border(2.dp, if (on) colors.accent else colors.track, RoundedCornerShape(6.dp)),
            contentAlignment = Alignment.Center,
        ) {
            when (state) {
                true -> Icon(Icons.check, contentDescription = null, modifier = Modifier.size(14.dp), tint = colors.onAccent)
                null -> Box(Modifier.size(10.dp, 2.dp).background(colors.onAccent))
                false -> Unit
            }
        }
    }
}

/** A line on its own tinted ground: the warning, a result. */
@Composable
private fun Note(title: String, text: String?, icon: androidx.compose.ui.graphics.vector.ImageVector, tint: Color, ground: Color, modifier: Modifier = Modifier) {
    Row(
        modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(ground).padding(horizontal = 12.dp, vertical = 10.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Icon(icon, contentDescription = null, modifier = Modifier.size(18.dp), tint = tint)
        Column {
            Text(title, style = Type.sub, color = Csq.colors.text)
            if (text != null) Text(text, style = Type.sub, color = Csq.colors.muted)
        }
    }
}

/**
 * «Восстановить полную копию?» (U4): a route of the shell over the sheet, its file kept by [PendingRestore] under the
 * route's id — the same question after a tab change, a recreate and a process death. «Заменить» restores while the VPN is
 * off; «Отмена» drops the kept file.
 */
@Composable
internal fun RestoreConfirmDialog(id: String, close: () -> Unit) {
    val context = LocalContext.current.applicationContext
    val store = LocalStore.current
    val nav = LocalNav.current
    val owners = LocalOwners.current
    // read off the main thread (a file of up to 2 MiB, decrypted after a process death: the review's F10); nothing is
    // drawn until it answers, and a file no longer kept closes the question
    val kept by produceState<KeptFile?>(null, id) { value = withContext(Dispatchers.IO) { KeptFile(PendingRestore.get(context, id)) } }
    val file = kept ?: return
    val json = file.json
    if (json == null) {
        // answered, replaced by a newer file, or the app started afresh: nothing to ask
        LaunchedEffect(id) { close() }
        return
    }
    val withWifi = remember(json) { StoreBackup.hasWifi(json) }
    var refused by rememberSaveable { mutableStateOf<String?>(null) }
    // in memory alone: a restore under way is this composition's, and one made again finds it over (the review's F6)
    var working by remember { mutableStateOf(false) }
    val cancel = {
        if (!working) {
            PendingRestore.clear(context, id)
            close()
        }
    }
    DialogFrame(
        // a tap beside it is no answer: the file it asks about would be lost with it (the review's F3; LinkImportDialog's)
        stringResource(R.string.backup_restore_title), cancel, dismissOnOutside = false,
        actions = {
            Btn(stringResource(R.string.action_cancel), cancel, small = true, enabled = !working)
            Btn(
                stringResource(R.string.backup_restore_replace),
                {
                    // a run may have started, or be paused, while the question stood (the review's F2: LinkImport's rule)
                    if (LinkImport.tunnelBusy()) {
                        refused = context.modeText(R.string.backup_vpn_on, R.string.proxy_backup_vpn_on)
                    } else {
                        working = true
                        TunnelManager.scope.launch(Dispatchers.Main) {
                            val ok = store.restoreBackupJson(json)
                            working = false
                            if (ok) {
                                PendingRestore.clear(context, id)
                                // the sheet under it said what it holds of the old store: it goes too
                                nav.stack.filter { it.route == Routes.BACKUP }.forEach(nav::close)
                                close()
                                owners.messages.show(context.getString(R.string.backup_restored))
                            } else {
                                refused = context.getString(R.string.backup_restore_failed)
                            }
                        }
                    }
                },
                kind = BtnKind.Primary, small = true, busy = working, enabled = !working,
            )
        },
    ) {
        Text(stringResource(R.string.backup_restore_text), style = Type.fact, color = Csq.colors.text)
        if (withWifi) Text(stringResource(R.string.backup_restore_wifi), style = Type.fact, color = Csq.colors.text)
        refused?.let { Text(it, style = Type.sub, color = Csq.colors.danger) }
    }
}

/** What [PendingRestore] gave for a question's id once read: the file, or null when none is kept for it. */
private class KeptFile(val json: String?)

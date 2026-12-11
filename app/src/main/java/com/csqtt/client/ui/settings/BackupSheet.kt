package com.csqtt.client.ui.settings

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
    suspend fun import(text: String) {
        when {
            text.isBlank() -> say(context.getString(R.string.backup_empty), ok = false)
            StoreBackup.isBackup(text) -> {
                // a full copy replaces everything: it asks first, and never while the VPN runs on what it replaces
                if (TunnelManager.running.value) {
                    say(context.getString(R.string.backup_vpn_on), ok = false)
                } else {
                    nav.open(Routes.restoreConfirm(PendingRestore.put(context, text)))
                }
            }
            parts.none -> say(context.getString(R.string.backup_pick_one), ok = false)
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
                say(context.getString(R.string.backup_imported), ok = true)
            }
        }
    }

    val saveFile = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri: Uri? ->
        if (uri == null) return@rememberLauncherForActivityResult
        TunnelManager.scope.launch(Dispatchers.Main) {
            val text = exported()
            val error = withContext(Dispatchers.IO) {
                runCatching { context.contentResolver.openOutputStream(uri, "wt")!!.use { it.write(text.toByteArray()) } }.exceptionOrNull()
            }
            if (error == null) say(context.getString(R.string.backup_saved), ok = true)
            else say(context.getString(R.string.backup_save_failed, error.message ?: error.javaClass.simpleName), ok = false)
        }
    }
    val openFile = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri == null) return@rememberLauncherForActivityResult
        TunnelManager.scope.launch(Dispatchers.Main) {
            val read = withContext(Dispatchers.IO) {
                runCatching {
                    context.contentResolver.openInputStream(uri)!!.use { input ->
                        val bytes = input.readNBytes(FILE_LIMIT + 1)
                        require(bytes.size <= FILE_LIMIT) { context.getString(R.string.backup_too_big) }
                        bytes.toString(Charsets.UTF_8)
                    }
                }
            }
            read.fold({ import(it) }, { say(context.getString(R.string.backup_read_failed, it.message ?: it.javaClass.simpleName), ok = false) })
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
        if (!importing && !parts.none) {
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
                    { TunnelManager.scope.launch(Dispatchers.Main) { import(readClipboard(context)) } },
                    Modifier.weight(1f), icon = Icons.clipboard,
                )
            } else {
                Btn(
                    stringResource(R.string.backup_copy),
                    {
                        TunnelManager.scope.launch(Dispatchers.Main) {
                            if (context.copySensitive(COPY_LABEL, exported())) say(context.getString(R.string.backup_copied), ok = true)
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
            Note(text, null, if (resultOk) Icons.check else Icons.alert, if (resultOk) colors.ok else colors.danger, if (resultOk) colors.okSoft else colors.dangerSoft)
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
private fun Note(title: String, text: String?, icon: androidx.compose.ui.graphics.vector.ImageVector, tint: Color, ground: Color) {
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(ground).padding(horizontal = 12.dp, vertical = 10.dp),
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
    val json = remember(id) { PendingRestore.get(context, id) }
    if (json == null) {
        // answered, replaced by a newer file, or the app started afresh: nothing to ask
        LaunchedEffect(id) { close() }
        return
    }
    var refused by rememberSaveable { mutableStateOf<String?>(null) }
    var working by rememberSaveable { mutableStateOf(false) }
    val cancel = {
        PendingRestore.clear(context, id)
        close()
    }
    DialogFrame(
        stringResource(R.string.backup_restore_title), cancel,
        actions = {
            Btn(stringResource(R.string.action_cancel), cancel, small = true)
            Btn(
                stringResource(R.string.backup_restore_replace),
                {
                    // the VPN can have been started while the question stood
                    if (TunnelManager.running.value) {
                        refused = context.getString(R.string.backup_vpn_on)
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
                kind = BtnKind.Primary, small = true, busy = working,
            )
        },
    ) {
        Text(stringResource(R.string.backup_restore_text), style = Type.fact, color = Csq.colors.text)
        if (StoreBackup.hasWifi(json)) Text(stringResource(R.string.backup_restore_wifi), style = Type.fact, color = Csq.colors.text)
        refused?.let { Text(it, style = Type.sub, color = Csq.colors.danger) }
    }
}

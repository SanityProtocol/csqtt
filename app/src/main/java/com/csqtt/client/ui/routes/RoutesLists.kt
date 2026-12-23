package com.csqtt.client.ui.routes

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.csqtt.client.R
import com.csqtt.client.ImportSource
import com.csqtt.client.RoutingEntries
import com.csqtt.client.RoutingImportResult
import com.csqtt.client.RoutingRulesExport
import com.csqtt.client.RoutingRulesImport
import com.csqtt.client.RuDomains
import com.csqtt.client.TunnelManager
import com.csqtt.client.ui.components.Btn
import com.csqtt.client.ui.components.BtnKind
import com.csqtt.client.ui.components.Card
import com.csqtt.client.ui.components.CheckRow
import com.csqtt.client.ui.components.DialogFrame
import com.csqtt.client.ui.components.Field
import com.csqtt.client.ui.components.Seg
import com.csqtt.client.ui.components.Sheet
import com.csqtt.client.ui.components.TextBtn
import com.csqtt.client.ui.design.Csq
import com.csqtt.client.ui.design.Icons
import com.csqtt.client.ui.design.pluralText
import com.csqtt.client.ui.design.russianPlural
import com.csqtt.client.ui.design.Type
import com.csqtt.client.ui.shell.LocalOwners
import com.csqtt.client.ui.tunnel.HoldDraft
import com.csqtt.client.ui.tunnel.rememberProfileStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * «Домены» and «IP-адреса» (the canvas, F-Domains, «IP-адреса — так же»): the mode, the profile's own list as text — one
 * entry a line, or by commas or spaces — what of it is read, and «Очистить». The domains' list is the user's own:
 * «Список RU доменов» is a row of its own on the tab. Stored on «Сохранить» and on any other way of closing but «Отмена».
 * [arg]: «<profile>|domains» or «<profile>|ips».
 */
@Composable
internal fun RoutesListSheet(arg: String, close: () -> Unit) {
    val profile = arg.substringBefore('|').toIntOrNull()
    if (profile == null) {
        LaunchedEffect(Unit) { close() }
        return
    }
    val ips = arg.substringAfter('|') == "ips"
    val colors = Csq.colors
    val store = rememberProfileStore(profile)
    val owners = LocalOwners.current
    val stored by store.routesView.collectAsStateWithLifecycle(initialValue = null)
    val parse: (String) -> List<String> = if (ips) RoutingEntries::parseIpsFromText else RoutingEntries::parseDomainsFromText
    var whiteDraft by rememberSaveable { mutableStateOf<Boolean?>(null) }
    var blackDraft by rememberSaveable { mutableStateOf<String?>(null) }
    var whiteListDraft by rememberSaveable { mutableStateOf<String?>(null) }

    val view = stored
    // a rule the owner forced: their list, locked, and the user's own beside it
    val forcedRule = view?.serverRule?.takeIf { view.forced }
    if (view != null && forcedRule != null) {
        ForcedListSheet(
            profile, ips, forcedRule, view.added,
            onChange = { change -> writeRoutes(owners.drafts, store, profile) { store.saveForcedAdditions(change) } }, close = close,
        )
        return
    }
    val routing = view?.routing
    val storedWhite = if (ips) routing?.ipIsWhitelist else routing?.domainIsWhitelist
    val storedBlack = (if (ips) routing?.directIpsBlack else routing?.directDomainsBlack)?.let { parse(it).joinToString("\n") }
    val storedWhiteList = (if (ips) routing?.directIpsWhite else routing?.directDomainsWhite)?.let { parse(it).joinToString("\n") }
    val white = whiteDraft ?: storedWhite ?: false
    val black = blackDraft ?: storedBlack.orEmpty()
    val whiteList = whiteListDraft ?: storedWhiteList.orEmpty()
    val text = if (white) whiteList else black
    val parsed = remember(text) { parse(text) }
    val read = parsed.size
    // «!домен» goes through the tunnel whatever the mode (the review's F10)
    val forced = parsed.count { it.startsWith("!") }

    val save = {
        if (view != null && (whiteDraft != null || blackDraft != null || whiteListDraft != null)) {
            val nextBlack = parse(black).joinToString(",")
            val nextWhite = parse(whiteList).joinToString(",")
            val now = view.routing
            val changed = if (ips) {
                white != now.ipIsWhitelist || nextBlack != parse(now.directIpsBlack).joinToString(",") || nextWhite != parse(now.directIpsWhite).joinToString(",")
            } else {
                white != now.domainIsWhitelist || nextBlack != parse(now.directDomainsBlack).joinToString(",") ||
                    nextWhite != parse(now.directDomainsWhite).joinToString(",")
            }
            if (changed) {
                writeRoutes(owners.drafts, store, profile) {
                    if (ips) store.saveIpRules(white, nextBlack, nextWhite) else store.saveDomainRules(white, nextBlack, nextWhite)
                }
            }
        }
    }
    HoldDraft(save)

    Sheet(
        onDismiss = {
            save()
            close()
        },
        title = stringResource(if (ips) R.string.routes_ips else R.string.routes_domains), messages = owners.messages,
    ) {
        if (view == null) return@Sheet
        Text(stringResource(R.string.routes_through), style = Type.label, color = colors.muted, modifier = Modifier.padding(start = 4.dp))
        Seg(
            listOf(stringResource(R.string.routes_mode_except), stringResource(R.string.routes_mode_only)),
            if (white) 1 else 0, { whiteDraft = it == 1 },
        )
        Field(
            label = stringResource(if (ips) R.string.routes_ips_field else R.string.routes_domains_field),
            value = text, mono = true, lines = 6,
            onValueChange = { if (white) whiteListDraft = it else blackDraft = it },
            hint = stringResource(if (ips) R.string.routes_ips_hint else R.string.routes_domains_hint),
        )
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(
                when {
                    white -> stringResource(R.string.routes_parsed_tunnel, read)
                    forced > 0 -> stringResource(R.string.routes_parsed_mixed, read, read - forced, forced)
                    else -> stringResource(R.string.routes_parsed_direct, read)
                },
                style = Type.sub, color = colors.muted, modifier = Modifier.weight(1f).padding(start = 2.dp),
            )
            if (text.isNotBlank()) TextBtn(stringResource(R.string.action_clear), { if (white) whiteListDraft = "" else blackDraft = "" }, danger = true)
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.End), verticalAlignment = Alignment.CenterVertically) {
            TextBtn(stringResource(R.string.action_cancel), close)
            Btn(
                stringResource(R.string.action_save),
                {
                    save()
                    close()
                },
                kind = BtnKind.Primary, modifier = Modifier.widthIn(min = 140.dp),
            )
        }
    }
}

/** What the rules' dialog said last: a line, and whether it is good news. */
private data class TransferResult(val text: String, val ok: Boolean)

/** A rules file is read up to this size; the importer refuses more ([RoutingRulesImport]'s 1 МБ). */
private const val FILE_LIMIT = (1 shl 20) + 1

/**
 * «Импорт и экспорт правил» (the canvas, F-RulesTransfer; M-63, W20; a sheet like the tab's other parts, the operator,
 * 2026-12-09: «make the export / import same slider-screens like the rest … instead of a popup»): the rules the tab shows — the parts ticked — to a
 * file the user picks or the clipboard, and back from either; an import is checked whole before anything is written, and
 * says what it brought and what it left out.
 */
@Composable
internal fun RulesTransferSheet(profileArg: String, close: () -> Unit) {
    val profile = profileArg.toIntOrNull()
    if (profile == null) {
        LaunchedEffect(Unit) { close() }
        return
    }
    val colors = Csq.colors
    val context = LocalContext.current.applicationContext
    val store = rememberProfileStore(profile)
    val owners = LocalOwners.current
    val stored by store.routesView.collectAsStateWithLifecycle(initialValue = null)
    var importing by rememberSaveable { mutableStateOf(false) }
    var apps by rememberSaveable { mutableStateOf(true) }
    var domains by rememberSaveable { mutableStateOf(true) }
    var ipsOn by rememberSaveable { mutableStateOf(true) }
    var resultText by rememberSaveable { mutableStateOf<String?>(null) }
    var resultOk by rememberSaveable { mutableStateOf(true) }
    val result = resultText?.let { TransferResult(it, resultOk) }
    fun say(text: String, ok: Boolean) {
        resultText = text
        resultOk = ok
    }
    val nothing = !apps && !domains && !ipsOn

    // the rules as the store holds them when asked, not as this screen drew them: a file picked after the app was made
    // again comes back before its first frame has read the store (the review's F8). What the tab shows (B5b): under
    // «Правила сервера» the server's rule is exported, and an import starts from it, becomes the profile's own rules and
    // puts the profile on «Свои правила» — else the import would not show
    suspend fun exported(): String = RoutingRulesExport.json(store.routesView.first().inForce.rules, apps, domains, ipsOn)
    suspend fun import(text: String, source: ImportSource) {
        val view = store.routesView.first()
        // under a forced rule the file goes into the profile's own rules, which wait: the server's are not theirs to start from
        val shown = if (view.forced) view.ownRules else view.inForce
        when (val parsed = RoutingRulesImport.parse(text, apps, domains, ipsOn, shown.rules, source)) {
            is RoutingImportResult.Refused -> say(parsed.reason, ok = false)
            is RoutingImportResult.Ready -> {
                val plan = parsed.plan
                // apps, domains and IPs only: the VPN made again as a copy makes it (once, also when the import moves the
                // profile off its server's rule)
                reloadingRun(context, listOf(profile)) { store.applyRoutingImport(plan, base = shown.takeIf { view.onServer }) }
                val parts = listOfNotNull(
                    plan.apps?.let { context.getString(R.string.routes_imported_apps, plan.appCount) },
                    plan.domains?.let { context.getString(R.string.routes_imported_domains, plan.domainCount) },
                    plan.ips?.let { context.getString(R.string.routes_imported_ips, plan.ipCount) },
                )
                val lines = listOfNotNull(
                    context.getString(R.string.routes_imported, parts.joinToString(", ")),
                    plan.skipped.takeIf { it > 0 }?.let { russianPlural(context, R.plurals.routes_imported_skipped, it) },
                    plan.overCap.takeIf { it > 0 }?.let { russianPlural(context, R.plurals.routes_imported_over_cap, it) },
                    context.getString(R.string.routes_imported_waits).takeIf { view.forced },
                    context.getString(R.string.routes_imported_live).takeIf { !view.forced && TunnelManager.running.value && TunnelManager.runTargetProfile() == profile },
                )
                say(lines.joinToString(" "), ok = true)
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
            if (error == null) say(context.getString(R.string.routes_exported_file), ok = true)
            else say(context.getString(R.string.routes_export_failed, error.message ?: error.javaClass.simpleName), ok = false)
        }
    }
    val openFile = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri == null) return@rememberLauncherForActivityResult
        TunnelManager.scope.launch(Dispatchers.Main) {
            val read = withContext(Dispatchers.IO) {
                runCatching {
                    context.contentResolver.openInputStream(uri)!!.use { input ->
                        // what is past the limit is not read: the importer refuses the text as too big
                        val out = java.io.ByteArrayOutputStream()
                        val buffer = ByteArray(8192)
                        while (out.size() < FILE_LIMIT) {
                            val n = input.read(buffer, 0, minOf(buffer.size, FILE_LIMIT - out.size()))
                            if (n < 0) break
                            out.write(buffer, 0, n)
                        }
                        out.toString(Charsets.UTF_8.name())
                    }
                }
            }
            read.fold({ import(it, ImportSource.File) }) { say(context.getString(R.string.routes_import_failed, it.message ?: it.javaClass.simpleName), ok = false) }
        }
    }

    Sheet(onDismiss = close, title = stringResource(R.string.routes_transfer), messages = owners.messages) {
        Seg(
            listOf(stringResource(R.string.routes_export), stringResource(R.string.routes_import)),
            if (importing) 1 else 0, {
                importing = it == 1
                resultText = null
            },
        )
        Card(flush = true) {
            Column(Modifier.padding(horizontal = 16.dp)) {
                CheckRow(stringResource(R.string.routes_apps), apps, { apps = it })
                CheckRow(stringResource(R.string.routes_domains), domains, { domains = it })
                CheckRow(stringResource(R.string.routes_ips), ipsOn, { ipsOn = it })
            }
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (importing) {
                Btn(
                    stringResource(R.string.routes_from_file), { if (nothing) say(context.getString(R.string.routes_pick_one), false) else openFile.launch(arrayOf("application/json", "text/*")) },
                    kind = BtnKind.Primary, icon = Icons.file, modifier = Modifier.weight(1f), enabled = stored != null,
                )
                Btn(
                    stringResource(R.string.routes_from_clipboard),
                    { TunnelManager.scope.launch(Dispatchers.Main) { import(readClipboard(context), ImportSource.Clipboard) } },
                    icon = Icons.clipboard, modifier = Modifier.weight(1f), enabled = stored != null,
                )
            } else {
                Btn(
                    stringResource(R.string.routes_to_file),
                    { if (nothing) say(context.getString(R.string.routes_pick_one), false) else saveFile.launch(context.getString(R.string.routes_file_name)) },
                    kind = BtnKind.Primary, icon = Icons.file, modifier = Modifier.weight(1f), enabled = stored != null,
                )
                Btn(
                    stringResource(R.string.routes_to_clipboard),
                    {
                        if (nothing) {
                            say(context.getString(R.string.routes_pick_one), false)
                        } else {
                            TunnelManager.scope.launch(Dispatchers.Main) {
                                (context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager)
                                    .setPrimaryClip(ClipData.newPlainText(context.getString(R.string.routes_transfer), exported()))
                                say(context.getString(R.string.routes_exported_clipboard), ok = true)
                            }
                        }
                    },
                    icon = Icons.copy, modifier = Modifier.weight(1f), enabled = stored != null,
                )
            }
        }
        if (result != null) {
            Row(
                Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(if (result.ok) colors.okSoft else colors.dangerSoft)
                    .padding(horizontal = 12.dp, vertical = 10.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Icon(if (result.ok) Icons.check else Icons.alert, contentDescription = null, modifier = Modifier.size(18.dp), tint = if (result.ok) colors.ok else colors.danger)
                Text(result.text, style = Type.sub, color = colors.text)
            }
        }
    }
}

private fun readClipboard(context: Context): String {
    val clip = (context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).primaryClip ?: return ""
    if (clip.itemCount == 0) return ""
    return clip.getItemAt(0).coerceToText(context)?.toString().orEmpty()
}

/**
 * «Список RU доменов» (the canvas, F-RoutesRuList; the operator, 2026-11-29: «display a popup with explanation, and a link
 * or a button "view list on github"»): what the list is, when it acts, and the whole list on GitHub, in the browser.
 */
@Composable
internal fun RuListDialog(close: () -> Unit) {
    val context = LocalContext.current.applicationContext
    val count = remember { RuDomains.count(context) }
    DialogFrame(
        title = stringResource(R.string.routes_ru_list), onDismiss = close,
        actions = {
            TextBtn(stringResource(R.string.action_close), close)
            Btn(
                stringResource(R.string.routes_ru_github),
                {
                    runCatching {
                        context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(RuDomains.URL)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                    }
                    close()
                },
                kind = BtnKind.Primary, icon = Icons.external,
            )
        },
    ) {
        Text(
            stringResource(R.string.routes_ru_info, pluralText(R.plurals.routes_ru_info_count, count)),
            style = Type.body, color = Csq.colors.text,
        )
        Text(stringResource(R.string.routes_ru_info_when), style = Type.body, color = Csq.colors.text)
    }
}

package com.csqtt.client.ui.routes

import android.content.Context
import android.os.Build
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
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
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.csqtt.client.CopyDone
import com.csqtt.client.ProfileEntry
import com.csqtt.client.ProfileKind
import com.csqtt.client.ProfileOrder
import com.csqtt.client.ProfileScope
import com.csqtt.client.ProfileSort
import com.csqtt.client.R
import com.csqtt.client.RulesSource
import com.csqtt.client.RulesUse
import com.csqtt.client.SettingsStore
import com.csqtt.client.TunnelManager
import com.csqtt.client.VpnPlan
import com.csqtt.client.ui.components.Btn
import com.csqtt.client.ui.components.BtnKind
import com.csqtt.client.ui.components.Seg
import com.csqtt.client.ui.components.Sheet
import com.csqtt.client.ui.components.TextBtn
import com.csqtt.client.ui.design.Csq
import com.csqtt.client.ui.design.Icons
import com.csqtt.client.ui.design.Type
import com.csqtt.client.ui.design.pluralText
import com.csqtt.client.ui.design.russianPlural
import com.csqtt.client.ui.profiles.profileKindIcon
import com.csqtt.client.ui.shell.LocalOwners
import com.csqtt.client.ui.shell.LocalStore
import com.csqtt.client.ui.tunnel.rememberProfileStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** The kinds of a server's rule a list sheet shows ([ServerListSheet]'s argument after the profile). */
internal object ServerList {
    const val APPS = "apps"
    const val DOMAINS = "domains"
    const val IPS = "ips"
}

/**
 * A list of the rule a profile's server sent (the canvas, F-RoutesServerApps, F-RoutesServerDomains; the operator,
 * 2026-11-29: «they should be clickable, so that the user can see what is inside … Just as text on screen»): what the list
 * does, then its entries as plain rows — an app by its icon, name and package; a domain or an address one a row. Nothing
 * to edit. It reads the stored rule: a rule the server replaces is followed, one it takes away closes it. [arg]:
 * «<profile>|apps», «…|domains» or «…|ips».
 */
@Composable
internal fun ServerListSheet(arg: String, close: () -> Unit) {
    val profile = arg.substringBefore('|').toIntOrNull()
    val kind = arg.substringAfter('|')
    if (profile == null || kind !in setOf(ServerList.APPS, ServerList.DOMAINS, ServerList.IPS)) {
        LaunchedEffect(Unit) { close() }
        return
    }
    val store = rememberProfileStore(profile)
    val owners = LocalOwners.current
    val colors = Csq.colors
    val view by store.routesView.collectAsStateWithLifecycle(initialValue = null)
    val rule = view?.serverRule
    if (view != null && rule == null) {
        LaunchedEffect(Unit) { close() }
        return
    }
    val title = stringResource(
        when (kind) {
            ServerList.APPS -> R.string.routes_apps
            ServerList.DOMAINS -> R.string.routes_domains
            else -> R.string.routes_ips
        },
    )
    Sheet(onDismiss = close, title = title, subtitle = stringResource(R.string.routes_server_rules), messages = owners.messages, lazy = true) {
        if (rule == null) return@Sheet
        val (white, entries) = when (kind) {
            ServerList.APPS -> rule.isWhite to rule.packages
            ServerList.DOMAINS -> rule.domainsIsWhite to rule.domains
            else -> rule.ipIsWhite to rule.ips
        }
        val line = when {
            white -> stringResource(
                when (kind) {
                    ServerList.APPS -> R.string.routes_server_apps_only
                    ServerList.DOMAINS -> R.string.routes_server_domains_only
                    else -> R.string.routes_server_ips_only
                },
            )
            else -> pluralText(
                when (kind) {
                    ServerList.APPS -> R.plurals.routes_server_apps_direct
                    ServerList.DOMAINS -> R.plurals.routes_server_domains_direct
                    else -> R.plurals.routes_server_ips_direct
                },
                entries.size,
            )
        }
        Text(line, style = Type.label, color = colors.muted, modifier = Modifier.padding(start = 4.dp))
        LazyColumn(
            Modifier.weight(1f, fill = false).fillMaxWidth().heightIn(min = 56.dp).clip(RoundedCornerShape(20.dp)).background(colors.surface),
        ) {
            itemsIndexed(entries, key = { _, entry -> entry }, contentType = { _, _ -> kind }) { index, entry ->
                if (kind == ServerList.APPS) ServerAppRow(entry, divided = index > 0) else PlainRow(entry, divided = index > 0)
            }
        }
    }
}

/** A row's line on top, between it and the one before. */
private fun Modifier.dividedTop(divided: Boolean, color: androidx.compose.ui.graphics.Color) =
    drawBehind { if (divided) drawLine(color, Offset(0f, 0f), Offset(size.width, 0f), 1.dp.toPx()) }

/** A domain or an address of the server's list, as text. */
@Composable
private fun PlainRow(text: String, divided: Boolean) {
    val colors = Csq.colors
    Text(
        text, style = Type.body, color = colors.text,
        modifier = Modifier.fillMaxWidth().defaultMinSize(minHeight = 40.dp).dividedTop(divided, colors.lineSoft)
            .padding(horizontal = 16.dp, vertical = 10.dp),
    )
}

/**
 * An app of the server's list: its icon and name when the phone has it, its package under them; an app the phone does not
 * have — its package and «не установлено».
 */
@Composable
private fun ServerAppRow(packageName: String, divided: Boolean) {
    val colors = Csq.colors
    val context = LocalContext.current.applicationContext
    // null: not read yet; "" : not on this phone
    val label by produceState<String?>(initialValue = null, packageName) {
        value = withContext(Dispatchers.IO) { appLabel(context, packageName).orEmpty() }
    }
    val icon by produceState(initialValue = AppIcons.kept(packageName), packageName) {
        if (value == null) value = withContext(Dispatchers.IO) { AppIcons.read(context, packageName) }
    }
    val missing = label == ""
    Row(
        Modifier.fillMaxWidth().defaultMinSize(minHeight = 56.dp).dividedTop(divided, colors.lineSoft).padding(horizontal = 16.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(32.dp).clip(RoundedCornerShape(10.dp)).background(colors.raised), contentAlignment = Alignment.Center) {
            val drawn = icon
            if (drawn != null) Image(drawn, contentDescription = null, modifier = Modifier.size(28.dp))
            else if (missing) Icon(Icons.phone, contentDescription = null, modifier = Modifier.size(18.dp), tint = colors.muted)
        }
        Column(Modifier.weight(1f)) {
            Text(label?.takeIf { it.isNotEmpty() } ?: packageName, style = Type.body, color = colors.text, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(
                if (missing) stringResource(R.string.routes_server_app_missing) else packageName,
                style = Type.sub, color = colors.muted, maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

/** The name the phone gives an app it has; null when it has none of that package. */
private fun appLabel(context: Context, packageName: String): String? = runCatching {
    val pm = context.packageManager
    pm.getApplicationLabel(pm.getApplicationInfo(packageName, 0)).toString()
}.getOrNull()

/** «В этот профиль»'s first row: this profile's own server's rule. */
private const val FROM_SERVER = -1

/**
 * «Скопировать правила» (the canvas, F-RoutesCopy, F-RoutesCopyHere, F-RoutesCopied; P3 plan §0 item 21): «В другие
 * профили» — rows marked, «Все» on a group, «Скопировать в N» — or «В этот профиль» — one row, the first «Правила сервера»
 * while this profile has its server's rule. A copy takes what the source uses now, in place of the targets' own rules, and
 * puts them on «Свои правила»; DNS and the local networks stay. The message after it has «Вернуть».
 */
@Composable
internal fun CopyRulesSheet(profileArg: String, close: () -> Unit) {
    val profile = profileArg.toIntOrNull()
    if (profile == null) {
        LaunchedEffect(Unit) { close() }
        return
    }
    val shell = LocalStore.current
    val store = rememberProfileStore(profile)
    val owners = LocalOwners.current
    val context = LocalContext.current.applicationContext
    val colors = Csq.colors
    val loaded by shell.profileEntries.collectAsStateWithLifecycle(initialValue = null)
    val sort by shell.profileSort.collectAsStateWithLifecycle(initialValue = ProfileSort.Custom)
    val order by shell.profileOrder.collectAsStateWithLifecycle(initialValue = emptyList())
    val metas by shell.subscriptionMeta.collectAsStateWithLifecycle(initialValue = emptyMap())
    val uses by shell.rulesUses.collectAsStateWithLifecycle(initialValue = emptyMap())
    val view by store.routesView.collectAsStateWithLifecycle(initialValue = null)
    var here by rememberSaveable { mutableStateOf(false) }
    var marked by rememberSaveable { mutableStateOf(listOf<Int>()) }
    var from by rememberSaveable { mutableStateOf<Int?>(null) }

    val entries = loaded.orEmpty()
    val me = entries.firstOrNull { it.index == profile }
    val listed = remember(entries, sort, order) { ProfileOrder.listed(entries, sort, order).filter { it.index != profile } }
    val own = listed.filter { it.kind != ProfileKind.Subscription }
    val subscriptions = listed.filter { it.kind == ProfileKind.Subscription }.groupBy { it.subscriptionUrl }
    val hasServer = view?.serverRule != null
    // a source or a target that is gone meanwhile is no choice
    val shownMarked = marked.filter { m -> listed.any { it.index == m } }
    val source = from?.takeIf { it == FROM_SERVER && hasServer || listed.any { e -> e.index == it } }

    fun copy(rules: RulesSource, targets: List<Int>, said: (CopyDone) -> String) {
        val messages = owners.messages
        TunnelManager.scope.launch(Dispatchers.Main) {
            val done = reloadingRun(context, targets) { shell.copyRules(rules, targets) }
            if (done.profiles == 0) {
                messages.show(context.getString(R.string.routes_copy_nothing))
                return@launch
            }
            val over = done.overCap.takeIf { it > 0 }?.let { " " + russianPlural(context, R.plurals.routes_imported_over_cap, it) }.orEmpty()
            val waits = targets.any { SettingsStore(context, ProfileScope.Fixed(it)).routesView.first().forced }
            messages.show(said(done) + over + (if (waits) ". " + context.getString(R.string.routes_copied_waits) else ""), context.getString(R.string.action_restore)) {
                TunnelManager.scope.launch(Dispatchers.Main) {
                    if (!reloadingRun(context, targets) { shell.restoreRemoved(done.removed) }) messages.show(context.getString(R.string.routes_copy_restore_failed))
                }
            }
        }
        close()
    }

    Sheet(
        onDismiss = close, title = stringResource(R.string.routes_copy),
        subtitle = me?.let { stringResource(R.string.routes_copy_of, it.name) }, messages = owners.messages,
    ) {
        Seg(
            listOf(stringResource(R.string.routes_copy_to_others), stringResource(R.string.routes_copy_here)),
            if (here) 1 else 0, { here = it == 1 },
        )
        if (here && hasServer) {
            CopyRow(
                name = stringResource(R.string.routes_server_rules),
                line = me?.peer?.takeIf { it.isNotBlank() }?.let { stringResource(R.string.routes_copy_server_of, it) }
                    ?: stringResource(R.string.routes_copy_server),
                icon = Icons.link.takeIf { me?.kind == ProfileKind.Link } ?: Icons.server,
                marked = source == FROM_SERVER, single = true,
                onClick = { from = FROM_SERVER },
            )
        }
        val groups = buildList {
            if (own.isNotEmpty()) add(context.getString(R.string.profiles_mine) to own)
            for ((url, nodes) in subscriptions) {
                val title = metas[url]?.title?.takeIf { it.isNotBlank() } ?: nodes.first().subscriptionTitle
                add((if (title.isEmpty()) context.getString(R.string.profile_subscription) else context.getString(R.string.profile_subscription_named, title)) to nodes)
            }
        }
        for ((heading, rows) in groups) {
            Row(Modifier.fillMaxWidth().padding(start = 4.dp, top = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(heading, style = Type.section, color = colors.muted, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                if (!here) {
                    val indexes = rows.map { it.index }
                    TextBtn(stringResource(R.string.routes_copy_all), {
                        marked = if (shownMarked.containsAll(indexes)) shownMarked - indexes.toSet() else (shownMarked + indexes).distinct()
                    })
                }
            }
            Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(20.dp)).background(colors.surface)) {
                rows.forEachIndexed { i, entry ->
                    CopyRow(
                        name = entry.name,
                        line = stringResource(
                            when (uses[entry.index]) {
                                RulesUse.Server -> R.string.routes_server_rules
                                RulesUse.AllTunnel -> R.string.routes_all_tunnel
                                else -> R.string.routes_own_rules
                            },
                        ),
                        icon = profileKindIcon(entry.kind).takeIf { entry.kind != ProfileKind.Subscription },
                        marked = if (here) source == entry.index else entry.index in shownMarked,
                        single = here, divided = i > 0,
                        onClick = {
                            if (here) from = entry.index
                            else marked = if (entry.index in shownMarked) shownMarked - entry.index else shownMarked + entry.index
                        },
                    )
                }
            }
        }
        Row(Modifier.fillMaxWidth().padding(top = 4.dp), horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.End), verticalAlignment = Alignment.CenterVertically) {
            TextBtn(stringResource(R.string.action_cancel), close)
            if (here) {
                val fromEntry = listed.firstOrNull { it.index == source }
                Btn(
                    when {
                        source == FROM_SERVER -> stringResource(R.string.routes_copy_server_button)
                        fromEntry != null -> stringResource(R.string.routes_copy_from, fromEntry.name)
                        else -> stringResource(R.string.routes_copy_button)
                    },
                    {
                        when {
                            source == FROM_SERVER -> copy(RulesSource.Server(profile), listOf(profile)) { context.getString(R.string.routes_copied_server) }
                            fromEntry != null -> copy(RulesSource.Profile(fromEntry.index), listOf(profile)) { context.getString(R.string.routes_copied_from, fromEntry.name) }
                        }
                    },
                    kind = BtnKind.Primary, enabled = source != null, modifier = Modifier.widthIn(min = 140.dp),
                )
            } else {
                Btn(
                    if (shownMarked.isEmpty()) stringResource(R.string.routes_copy_button) else stringResource(R.string.routes_copy_to, shownMarked.size),
                    { copy(RulesSource.Profile(profile), shownMarked) { russianPlural(context, R.plurals.routes_copied_to, it.profiles) } },
                    kind = BtnKind.Primary, enabled = shownMarked.isNotEmpty(), modifier = Modifier.widthIn(min = 140.dp),
                )
            }
        }
    }
}

/** A row of «Скопировать правила»: a profile — or this profile's server — and what it uses now; marked by a tap. */
@Composable
private fun CopyRow(
    name: String,
    line: String,
    icon: androidx.compose.ui.graphics.vector.ImageVector?,
    marked: Boolean,
    single: Boolean,
    divided: Boolean = false,
    onClick: () -> Unit,
) {
    val colors = Csq.colors
    Row(
        Modifier.fillMaxWidth().defaultMinSize(minHeight = 56.dp)
            .then(if (marked) Modifier.background(colors.accentSoft) else Modifier.dividedTop(divided, colors.lineSoft))
            // said as marked or not, as a box or a choice of one
            .then(
                if (single) Modifier.selectable(selected = marked, role = Role.RadioButton, onClick = onClick)
                else Modifier.toggleable(value = marked, role = Role.Checkbox, onValueChange = { onClick() }),
            )
            .padding(horizontal = 16.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(name, style = if (marked) Type.bodyStrong else Type.body, color = colors.text, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                if (icon != null) Icon(icon, contentDescription = null, modifier = Modifier.size(14.dp), tint = colors.muted)
                Text(line, style = Type.sub, color = colors.muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}

/**
 * [write] of own rules — apps, domains, IPs, never DNS or the local networks (a copy, its «Вернуть», an import) — and the
 * VPN made again when it changed what the interface of a run on one of [profiles] is built from. Not where the profile is
 * on its server's rule before or after the write: there the own apps build nothing, and a choice the write moved reaches
 * the run by its observer, which makes the interface again itself (TunnelManager.initObservers) — once, not twice (the
 * max review's F5). [writeRoutes] is the same for one profile's DNS, LAN and lists.
 */
internal suspend fun <T> reloadingRun(context: Context, profiles: Collection<Int>, write: suspend () -> T): T {
    val run = TunnelManager.runTargetProfile().takeIf { TunnelManager.running.value && it in profiles }
    val store = run?.let { SettingsStore(context, ProfileScope.Fixed(it)) }
    val before = store?.vpnSettings?.first()
    val serverBefore = store?.routesView?.first()?.onServer == true
    val result = write()
    if (store != null && before != null && TunnelManager.running.value && TunnelManager.runTargetProfile() == run &&
        !serverBefore && store.routesView.first().onServer.not() &&
        VpnPlan.settingsDiffer(before, store.vpnSettings.first(), Build.VERSION.SDK_INT)
    ) {
        TunnelManager.reloadVpn()
    }
    return result
}

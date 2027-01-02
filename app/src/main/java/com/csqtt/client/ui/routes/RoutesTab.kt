package com.csqtt.client.ui.routes

import android.os.Build
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import com.csqtt.client.DnsChoice
import com.csqtt.client.DnsProviders
import com.csqtt.client.DnsRefusal
import com.csqtt.client.Drafts
import com.csqtt.client.R
import com.csqtt.client.RoutesView
import com.csqtt.client.RuDomains
import com.csqtt.client.ServerRoutingRule
import com.csqtt.client.SettingsStore
import com.csqtt.client.TunnelAuthSnapshot
import com.csqtt.client.TunnelManager
import com.csqtt.client.VpnPlan
import com.csqtt.client.dnsRefusal
import com.csqtt.client.domainsOnlyListed
import com.csqtt.client.draftLeft
import com.csqtt.client.draftStands
import com.csqtt.client.ui.components.Card
import com.csqtt.client.ui.components.Field
import com.csqtt.client.ui.components.LockedLine
import com.csqtt.client.ui.components.Seg
import com.csqtt.client.ui.components.Select
import com.csqtt.client.ui.components.SwitchRow
import com.csqtt.client.ui.components.Toggle
import com.csqtt.client.ui.design.Csq
import com.csqtt.client.ui.design.Icons
import com.csqtt.client.ui.design.pluralText
import com.csqtt.client.ui.design.Type
import com.csqtt.client.ui.shell.LocalNav
import com.csqtt.client.ui.shell.LocalOwners
import com.csqtt.client.ui.shell.LocalRun
import com.csqtt.client.ui.shell.LocalStore
import com.csqtt.client.ui.shell.Routes
import com.csqtt.client.ui.tunnel.ShownProfile
import com.csqtt.client.ui.tunnel.commitWhenLeft
import com.csqtt.client.ui.tunnel.rememberProfileStore
import com.csqtt.client.ui.tunnel.shownIsNotConnection
import kotlinx.coroutines.flow.first

/**
 * A write of «Маршруты» for [profile], on the app's scope, so a sheet closed or a tab left the same moment still stores it.
 * A tunnel running on the profile takes it at once, with no reconnect: the core takes domains and IPs by the routing
 * observer's push (M-57), and the interface is made again when what it is built from changed — the apps, the IP black
 * list (Android 13+), the local networks, the DNS ([VpnPlan.settingsDiffer]).
 */
internal fun writeRoutes(drafts: Drafts, store: SettingsStore, profile: Int, write: suspend () -> Unit) {
    drafts.write(TunnelManager.scope) {
        val before = store.vpnSettings.first()
        write()
        if (TunnelManager.running.value && TunnelManager.runTargetProfile() == profile &&
            VpnPlan.settingsDiffer(before, store.vpnSettings.first(), Build.VERSION.SDK_INT)
        ) {
            TunnelManager.reloadVpn()
        }
    }
}

/** Where the DNS field's draft that left with its screen is noted ([draftLeft]), among «Туннель»'s notes of the profile. */
internal fun dnsLeftKey(profile: Int, epoch: Int) = "tunnel:$profile:$epoch:dns:left"

/**
 * «Маршруты» (the canvas, F-Routes, F-RoutesSynced, F-RoutesOwn; plan §0 item 21, cards B5a and B5b): what goes through
 * the tunnel and what goes direct, for the profile «Туннель» shows, named by «Туннель»'s own line. A profile whose server
 * sent a rule — kept from its last connect, with the tunnel on, off or elsewhere — has «Правила сервера | Свои правила»
 * on top: the server's rows, each opening its list to read, or the profile's own, to change. A switch, like an edit of
 * the own rules, takes effect at once with the tunnel on (the operator, 2026-12-10: «At once»). Then DNS, the local
 * networks, «Скопировать правила» and the rules' file.
 */
@Composable
internal fun RoutesTab(auth: TunnelAuthSnapshot, epoch: Int, left: MutableMap<String, String>) {
    val profile = auth.profile
    val store = rememberProfileStore(profile)
    val shell = LocalStore.current
    val nav = LocalNav.current
    val drafts = LocalOwners.current.drafts
    val context = LocalContext.current.applicationContext
    val entries by shell.profileEntries.collectAsStateWithLifecycle(initialValue = emptyList())
    val connectionIndex by shell.connectionProfile.collectAsStateWithLifecycle(initialValue = null)
    // null until the store has answered: nothing is drawn from a default (§4.2 rule 3)
    val stored by store.routesView.collectAsStateWithLifecycle(initialValue = null)
    val config by TunnelManager.config.collectAsStateWithLifecycle()
    // the run, when it is this profile's: its DNS is this profile's to show
    val run = LocalRun.current?.takeIf { it.profile == profile }
    val view = stored
    // «Только прокси»: which apps go here and what the local network does is the other app's. The stored choices stay
    val proxyStored by shell.proxyMode.collectAsStateWithLifecycle(initialValue = null)
    val proxy = proxyStored == true
    if (view == null || proxyStored == null) {
        Spacer(Modifier.fillMaxSize())
        return
    }
    val rule = view.serverRule
    val serverDns = config?.takeIf { run != null && it.startsWith("TUNCONF:") }?.removePrefix("TUNCONF:")?.split(":")?.getOrNull(1)
        ?.trim()?.takeIf { it.isNotEmpty() }
    val ruCount = remember { RuDomains.count(context) }
    val entry = entries.firstOrNull { it.index == profile }
    val connection = entries.firstOrNull { it.index == connectionIndex }?.takeIf { shownIsNotConnection(profile, connectionIndex) }
    val write = { block: suspend () -> Unit -> writeRoutes(drafts, store, profile, block) }
    // what «Приложения» shows first — the own list or the server's — read while the tab is on screen: the sheet opens with
    // its rows and their icons. Again each time the app comes back to the screen: what was read goes when it leaves
    // (card p3-phone-2, R3: CsqttApplication.onTrimMemory), and this tab may have stayed composed the while
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    // the choice as it is at each return, not as it was when the tab was first shown (the verify's V3)
    val chosen by rememberUpdatedState(if (view.onServer && rule != null) rule.packages.toSet() else if (view.appsWhitelist) view.whiteApps else view.blackApps)
    LaunchedEffect(profile, view.onServer, lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) { readAppsAhead(context, chosen) }
    }

    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()), horizontalAlignment = Alignment.CenterHorizontally) {
        Column(
            Modifier.widthIn(max = 720.dp).fillMaxWidth().padding(horizontal = 16.dp).padding(bottom = 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Column(Modifier.padding(start = 4.dp, top = 2.dp)) {
                Text(stringResource(R.string.tab_routes), style = Type.title, color = Csq.colors.text, modifier = Modifier.semantics { heading() })
                Text(stringResource(R.string.routes_lead), style = Type.sub, color = Csq.colors.muted)
            }
            if (entry != null) ShownProfile(entry, connection, onTunnel = false)
            if (view.forced) {
                ForcedNote(proxy)
            } else if (rule != null) {
                Seg(
                    listOf(stringResource(R.string.routes_server_rules), stringResource(R.string.routes_own_rules)),
                    if (view.own) 1 else 0, { picked -> write { store.saveRoutingOwn(picked == 1) } },
                )
            }
            if (rule != null && view.forced) {
                // the same rows, each opening the list to add to
                Card(flush = true) {
                    AppsRow(forcedSub(ServerList.APPS, rule, view.added), proxy) { nav.open(Routes.routesApps(profile)) }
                    RuleRow(Icons.globe, stringResource(R.string.routes_domains), forcedSub(ServerList.DOMAINS, rule, view.added), divided = true) {
                        nav.open(Routes.routesList(profile, ips = false))
                    }
                    RuleRow(null, stringResource(R.string.routes_ips), forcedSub(ServerList.IPS, rule, view.added), divided = true, mark = "IP") {
                        nav.open(Routes.routesList(profile, ips = true))
                    }
                    if (rule.templateDomains) RuListRow(on = true, whitelist = rule.domainsOnlyListed, count = ruCount, locked = true, onChange = {})
                }
            } else if (rule != null && view.onServer) {
                ServerRules(rule, ruCount, proxy) { kind -> nav.open(Routes.serverList(profile, kind)) }
            } else {
                OwnRules(
                    view, ruCount, proxy,
                    onApps = { nav.open(Routes.routesApps(profile)) },
                    onDomains = { nav.open(Routes.routesList(profile, ips = false)) },
                    onIps = { nav.open(Routes.routesList(profile, ips = true)) },
                    onRuList = { on -> write { store.saveTemplateDomainsEnabled(on) } },
                )
            }
            DnsCard(
                view, serverDns, profile, epoch, left,
                onStore = { value -> write { store.saveDnsOverride(value) } },
            )
            Card(gap = 4.dp) {
                SwitchRow(
                    stringResource(R.string.routes_lan), view.lanBypass && !proxy, { on -> write { store.saveLanBypass(on) } },
                    sub = stringResource(if (proxy) R.string.proxy_routes_lan else R.string.routes_lan_sub),
                    enabled = view.fixed.lan == null && !proxy, dim = proxy,
                )
                if (!proxy) {
                    if (view.fixed.lan != null) LockedLine()
                    Text(stringResource(R.string.routes_lan_server), style = Type.sub, color = Csq.colors.muted)
                }
            }
            Card(flush = true) {
                RuleRow(Icons.copy, stringResource(R.string.routes_copy), null) { nav.open(Routes.copyRules(profile)) }
                RuleRow(Icons.upDown, stringResource(R.string.routes_transfer), null, divided = true) { nav.open(Routes.rulesTransfer(profile)) }
            }
        }
    }
}

/** «Приложения», grey with the reason under «Только прокси». */
@Composable
private fun AppsRow(sub: String?, proxy: Boolean, onClick: (() -> Unit)?) = RuleRow(
    Icons.phone, stringResource(R.string.routes_apps), if (proxy) stringResource(R.string.proxy_routes_apps) else sub,
    dim = proxy, onClick = onClick.takeIf { !proxy },
)

/** A rules card's row: what kind of rule it is, its summary, and the way into it ([onClick]; none for a row to read). */
@Composable
private fun RuleRow(
    icon: ImageVector?,
    title: String,
    sub: String?,
    divided: Boolean = false,
    mark: String? = null,
    dim: Boolean = false,
    onClick: (() -> Unit)?,
) {
    val colors = Csq.colors
    Row(
        Modifier.fillMaxWidth().defaultMinSize(minHeight = 56.dp)
            .drawBehind { if (divided) drawLine(colors.lineSoft, Offset(0f, 0f), Offset(size.width, 0f), 1.dp.toPx()) }
            .then(if (onClick != null) Modifier.clickable(role = Role.Button, onClick = onClick) else Modifier)
            .padding(horizontal = 16.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        KindMark(icon, mark)
        Column(Modifier.weight(1f)) {
            Text(title, style = Type.bodyStrong, color = if (dim) colors.muted else colors.text)
            if (sub != null) Text(sub, style = Type.sub, color = colors.muted)
        }
        if (onClick != null) Icon(Icons.chevronRight, contentDescription = null, modifier = Modifier.size(18.dp), tint = colors.faint)
    }
}

/** What kind of rule a row is: its icon, or its letters («IP»), on a square of its own (the canvas's `.cc`). */
@Composable
internal fun KindMark(icon: ImageVector?, mark: String? = null) {
    val colors = Csq.colors
    Box(Modifier.size(32.dp).clip(RoundedCornerShape(10.dp)).background(colors.raised), contentAlignment = Alignment.Center) {
        if (icon != null) Icon(icon, contentDescription = null, modifier = Modifier.size(18.dp), tint = colors.muted)
        else if (mark != null) Text(mark, style = Type.tag, color = colors.muted)
    }
}

/** The profile's own rules: each row opens its list; the fourth is «Список RU доменов», a switch. */
@Composable
private fun OwnRules(
    view: RoutesView,
    ruCount: Int,
    proxy: Boolean,
    onApps: () -> Unit,
    onDomains: () -> Unit,
    onIps: () -> Unit,
    onRuList: (Boolean) -> Unit,
) {
    val routing = view.routing
    val appsSub = when {
        view.allApps -> stringResource(R.string.routes_all_tunnel)
        view.appsWhitelist -> if (view.whiteApps.isEmpty()) stringResource(R.string.routes_only_none) else stringResource(R.string.routes_only, view.whiteApps.size)
        view.blackApps.isEmpty() -> stringResource(R.string.routes_all_tunnel)
        else -> stringResource(R.string.routes_except, view.blackApps.size)
    }
    val listed = remember(routing.activeDomains) { com.csqtt.client.RoutingEntries.parseDomainsFromText(routing.activeDomains) }
    // «!домен» goes through the tunnel: in «Всё, кроме выбранных» it is no exception (the review's F10)
    val direct = listed.count { !it.startsWith("!") }
    val domainsSub = when {
        listed.isEmpty() -> stringResource(R.string.routes_not_set)
        routing.domainIsWhitelist -> stringResource(R.string.routes_only, listed.size)
        // only «!домен»: the row speaks of the user's own, and «Список RU доменов» may still send its own direct (V3)
        direct == 0 -> stringResource(R.string.routes_forced_only, listed.size)
        else -> stringResource(R.string.routes_except_own, direct)
    }
    val ips = remember(routing.activeIps) { com.csqtt.client.RoutingEntries.parseIpsFromText(routing.activeIps).size }
    val ipsSub = when {
        ips == 0 -> stringResource(R.string.routes_not_set)
        routing.ipIsWhitelist -> stringResource(R.string.routes_only, ips)
        else -> stringResource(R.string.routes_except, ips)
    }
    Card(flush = true) {
        AppsRow(appsSub, proxy, onApps)
        RuleRow(Icons.globe, stringResource(R.string.routes_domains), domainsSub, divided = true, onClick = onDomains)
        RuleRow(null, stringResource(R.string.routes_ips), ipsSub, divided = true, mark = "IP", onClick = onIps)
        RuListRow(on = routing.templateDomainsEnabled, whitelist = routing.domainIsWhitelist, count = ruCount, locked = false, onChange = onRuList)
    }
}

/**
 * «Правила сервера»: the rule this profile's server last sent (M-55's rows); a row with entries opens its list to read
 * ([onOpen] with [ServerList]'s kind), «Не настроено» opens nothing, the RU list's switch is the server's, locked.
 */
@Composable
private fun ServerRules(rule: ServerRoutingRule, ruCount: Int, proxy: Boolean, onOpen: (String) -> Unit) {
    fun sub(white: Boolean, count: Int, listed: Boolean = count > 0) = when {
        !listed -> null
        white -> R.string.routes_only to count
        else -> R.string.routes_except to count
    }
    val apps = sub(rule.isWhite, rule.packages.size, rule.packagesListed)
    val domains = sub(rule.domainsIsWhite, rule.domains.size)
    val ips = sub(rule.ipIsWhite, rule.ips.size)
    Card(flush = true) {
        AppsRow(
            apps?.let { stringResource(it.first, it.second) } ?: stringResource(R.string.routes_all_tunnel), proxy,
            onClick = { onOpen(ServerList.APPS) }.takeIf { rule.packages.isNotEmpty() },
        )
        RuleRow(
            Icons.globe, stringResource(R.string.routes_domains), domains?.let { stringResource(it.first, it.second) } ?: stringResource(R.string.routes_not_set),
            divided = true, onClick = { onOpen(ServerList.DOMAINS) }.takeIf { rule.domains.isNotEmpty() },
        )
        RuleRow(
            null, stringResource(R.string.routes_ips), ips?.let { stringResource(it.first, it.second) } ?: stringResource(R.string.routes_not_set),
            divided = true, mark = "IP", onClick = { onOpen(ServerList.IPS) }.takeIf { rule.ips.isNotEmpty() },
        )
        RuListRow(on = rule.templateDomains, whitelist = rule.domainsIsWhite, count = ruCount, locked = true, onChange = {})
    }
}

/**
 * «Список RU доменов» (plan §0 item 21): a tap on its text explains it — the «?» says so — and the switch alone switches.
 * The list acts only with the domains on «Всё, кроме выбранных»: on «Только выбранные» the switch is off-limits and the
 * row says why. [locked]: the server's choice, shown.
 */
@Composable
private fun RuListRow(on: Boolean, whitelist: Boolean, count: Int, locked: Boolean, onChange: (Boolean) -> Unit) {
    val colors = Csq.colors
    val nav = LocalNav.current
    val title = stringResource(R.string.routes_ru_list)
    val sub = when {
        whitelist -> stringResource(R.string.routes_ru_whitelist)
        on -> pluralText(R.plurals.routes_ru_on, count)
        else -> stringResource(R.string.routes_ru_off)
    }
    val enabled = !locked && !whitelist
    Row(
        Modifier.fillMaxWidth().defaultMinSize(minHeight = 56.dp)
            .drawBehind { drawLine(colors.lineSoft, Offset(0f, 0f), Offset(size.width, 0f), 1.dp.toPx()) }
            .padding(start = 16.dp, end = 16.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        KindMark(Icons.layers)
        Column(
            Modifier.weight(1f).clickable(role = Role.Button, onClickLabel = stringResource(R.string.setting_about, title)) { nav.open(Routes.ruList()) }
                .padding(vertical = 8.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(title, style = Type.bodyStrong, color = colors.text, modifier = Modifier.weight(1f, fill = false))
                Icon(Icons.help, contentDescription = null, modifier = Modifier.padding(start = 6.dp).size(16.dp), tint = colors.faint)
            }
            Text(sub, style = Type.sub, color = colors.muted)
        }
        Box(
            Modifier.defaultMinSize(minWidth = 48.dp, minHeight = 48.dp)
                .toggleable(value = on && !whitelist, enabled = enabled, role = Role.Switch, onValueChange = onChange)
                .semantics { contentDescription = title },
            contentAlignment = Alignment.Center,
        ) { Toggle(on && !whitelist, enabled) }
    }
}

/**
 * «DNS» (D26; the operator, 2026-11-29: «Server, short list (it will grow later), and custom»): the server's, the short
 * list, or «Ручной DNS» with 1–2 IPv4 addresses. A choice from the list is stored at once; the field is stored when it is
 * left (both of B3's rules: the draft's base, [draftStands], and the leave, [draftLeft]), and a value it cannot use is
 * refused at the field with the reason, never written.
 */
@Composable
private fun DnsCard(
    view: RoutesView,
    serverDns: String?,
    profile: Int,
    epoch: Int,
    left: MutableMap<String, String>,
    onStore: (String) -> Unit,
) {
    val stored = view.dnsOverride
    val choice = DnsChoice.of(stored)
    val focus = LocalFocusManager.current
    // «Ручной DNS» picked, its addresses not stored yet: the field is open, and what is stored works until it holds them.
    // Not kept past the screen: a pick with nothing typed is no choice in force, and the tab shows what is stored when
    // it is back (a draft typed in it keeps the field open, below)
    var manualPicked by remember { mutableStateOf(false) }
    // once the store holds a value that is no «Ручной DNS» — a pair of the short list typed into the field, or another
    // screen's write — the select says that one (the review's F6)
    LaunchedEffect(stored) { if (DnsChoice.of(stored) != DnsChoice.Manual) manualPicked = false }
    var draft by rememberSaveable { mutableStateOf<String?>(null) }
    var base by rememberSaveable { mutableStateOf<String?>(null) }
    var refused by rememberSaveable { mutableStateOf(false) }
    val note = dnsLeftKey(profile, epoch)
    val noted = left[note]
    // a draft that no longer stands, or that left with its screen, goes: the field follows the store again. One that
    // left is not shown even for the frame before that
    LaunchedEffect(draft, base, stored, noted) {
        val typed = draft
        if (typed != null && (draftLeft(typed, noted) || !draftStands(typed, base, stored))) {
            draft = null
            base = null
            refused = false
        }
        if (draft == null && noted != null) left.remove(note)
    }
    val shownDraft = draft?.takeUnless { draftLeft(it, noted) }
    // the owner set the server's DNS (card p3-controls-app): nothing to pick, and nothing half-typed to show
    val locked = view.fixed.dns
    val manual = !locked && (choice == DnsChoice.Manual || manualPicked || shownDraft != null)
    val server = stringResource(R.string.routes_dns_server)
    val manualName = stringResource(R.string.routes_dns_manual)
    val sub = when {
        manual -> stringResource(R.string.routes_dns_manual_sub)
        choice is DnsChoice.Provider -> choice.provider.pair.replace(",", ", ")
        else -> serverDns?.let { stringResource(R.string.routes_dns_server_now, DnsProviders.of(it)?.name ?: it.replace(",", ", ")) }
            ?: stringResource(R.string.routes_dns_server_sub)
    }
    val shownChoice = if (manual) MANUAL else when (choice) {
        is DnsChoice.Provider -> choice.provider.name
        else -> SERVER
    }
    val options = listOf(SERVER to server) + DnsProviders.SHORT.map { it.name to it.name } + listOf(MANUAL to manualName)
    val text = shownDraft ?: stored.takeIf { choice == DnsChoice.Manual }.orEmpty()
    // what the field cannot use: a draft refused when it was left, or a stored value that cannot work now (a private
    // address once the local networks are no longer direct)
    val reason = when {
        shownDraft != null -> if (refused) dnsRefusal(shownDraft, view.lanBypass) else null
        choice == DnsChoice.Manual -> dnsRefusal(stored, view.lanBypass)
        else -> null
    }
    val commit = { leaving: Boolean ->
        val typed = draft
        when {
            typed == null || locked -> Unit
            // a field emptied is refused with the reason like any value it cannot use, never put back unsaid (F6):
            // «С сервера» is the list's own choice
            draftLeft(typed, left[note]) || !draftStands(typed, base, stored) -> {
                if (leaving) left[note] = typed
                draft = null
                base = null
                refused = false
            }
            dnsRefusal(typed, view.lanBypass) != null -> refused = true
            else -> {
                if (leaving) left[note] = typed
                onStore(typed.split(',', ' ', ';', '\n').map(String::trim).filter(String::isNotEmpty).distinct().joinToString(","))
            }
        }
    }
    Card(gap = 8.dp) {
        Row(Modifier.fillMaxWidth().defaultMinSize(minHeight = 44.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Column(Modifier.weight(1f)) {
                Text(stringResource(R.string.routes_dns), style = Type.body, color = Csq.colors.text)
                Text(sub, style = Type.sub, color = Csq.colors.muted)
                if (locked) LockedLine()
            }
            Select(
                selected = shownChoice, options = options, description = stringResource(R.string.routes_dns), enabled = !locked,
                onSelect = { picked ->
                    draft = null
                    base = null
                    refused = false
                    left.remove(note)
                    when (picked) {
                        MANUAL -> manualPicked = true
                        SERVER -> {
                            manualPicked = false
                            onStore("")
                        }
                        else -> {
                            manualPicked = false
                            DnsProviders.SHORT.firstOrNull { it.name == picked }?.let { onStore(it.pair) }
                        }
                    }
                },
            )
        }
        if (manual) {
            Field(
                label = stringResource(R.string.routes_dns_field), value = text, mono = true,
                placeholder = stringResource(R.string.routes_dns_placeholder),
                error = reason?.let { dnsReasonText(it) },
                keyboard = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Done),
                // «Готово» leaves the field: it is stored, or refused with the reason
                onDone = { focus.clearFocus() },
                onValueChange = { typed ->
                    if (draft == null || draftLeft(draft, noted)) base = stored
                    draft = typed
                    refused = false
                    left.remove(note)
                },
                modifier = Modifier.commitWhenLeft(commit),
            )
        }
    }
}

private const val SERVER = "server"
private const val MANUAL = "manual"

@Composable
private fun dnsReasonText(reason: DnsRefusal): String = stringResource(
    when (reason) {
        DnsRefusal.Count, DnsRefusal.NotIpv4 -> R.string.routes_dns_count
        DnsRefusal.Unusable -> R.string.routes_dns_unusable
        DnsRefusal.PrivateNeedsLan -> R.string.routes_dns_private
    },
)

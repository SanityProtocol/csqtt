package com.csqtt.client.ui.routes

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.csqtt.client.AddRefusal
import com.csqtt.client.ForcedAdditions
import com.csqtt.client.R
import com.csqtt.client.ServerRoutingRule
import com.csqtt.client.addEntries
import com.csqtt.client.appsOnlyListed
import com.csqtt.client.domainsOnlyListed
import com.csqtt.client.ipsOnlyListed
import com.csqtt.client.ui.components.Card
import com.csqtt.client.ui.components.Field
import com.csqtt.client.ui.components.IconBtn
import com.csqtt.client.ui.components.LockedLine
import com.csqtt.client.ui.components.Seg
import com.csqtt.client.ui.components.Sheet
import com.csqtt.client.ui.design.Csq
import com.csqtt.client.ui.design.Icons
import com.csqtt.client.ui.design.Type
import com.csqtt.client.ui.design.pluralText
import com.csqtt.client.ui.shell.LocalNav
import com.csqtt.client.ui.shell.LocalOwners
import com.csqtt.client.ui.shell.Routes
import com.csqtt.client.ui.tunnel.HoldDraft

/*
 * Card p3-controls-app: «Маршруты» under a rule the server's owner forced (the operator's pick, 2026-12-23: two blocks —
 * the server's list folded into one locked row, the user's own under it).
 */

/** In place of «Правила сервера | Свои правила»: nothing to choose, and what can still be done. «Только прокси» ([proxy]) has no apps. */
@Composable
internal fun ForcedNote(proxy: Boolean) {
    val colors = Csq.colors
    Card(gap = 4.dp) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.lock, contentDescription = null, modifier = Modifier.size(20.dp), tint = colors.text)
            Text(stringResource(R.string.routes_forced_title), style = Type.bodyStrong, color = colors.text)
        }
        Text(stringResource(if (proxy) R.string.proxy_routes_forced else R.string.routes_forced_text), style = Type.sub, color = colors.muted)
    }
}

/** A row's line: where the kind's entries go, how many are the server's and how many the user's. */
@Composable
internal fun forcedSub(kind: String, rule: ServerRoutingRule, added: ForcedAdditions): String {
    val (only, server, yours) = when (kind) {
        ServerList.APPS -> Triple(rule.appsOnlyListed, rule.packages.size, (added.apps(rule.appsOnlyListed) - rule.packages.toSet()).size)
        ServerList.DOMAINS -> Triple(rule.domainsOnlyListed, rule.domains.size, (added.domains(rule.domainsOnlyListed) - rule.domains.toSet()).size)
        else -> Triple(rule.ipsOnlyListed, rule.ips.size, (added.ips(rule.ipsOnlyListed) - rule.ips.toSet()).size)
    }
    if (server == 0 && yours == 0) return stringResource(R.string.routes_forced_none)
    val parts = listOfNotNull(
        if (server > 0) stringResource(R.string.routes_forced_server_count, server) else null,
        if (yours > 0) pluralText(if (kind == ServerList.APPS) R.plurals.routes_forced_yours_apps else R.plurals.routes_forced_yours, yours) else null,
    )
    return stringResource(if (only) R.string.routes_forced_tunnel else R.string.routes_forced_direct, parts.joinToString(", "))
}

/** The owner's mode, shown and not offered, and their list behind one row ([onOpen]; none where the owner listed nothing). */
@Composable
internal fun ForcedHead(kind: String, only: Boolean, count: Int, onOpen: () -> Unit) {
    val colors = Csq.colors
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Seg(
            listOf(stringResource(R.string.routes_mode_except), stringResource(R.string.routes_mode_only)),
            if (only) 1 else 0, {}, enabled = false,
        )
        LockedLine(Modifier.padding(start = 2.dp))
    }
    if (count == 0) return
    Card(flush = true) {
        Row(
            Modifier.fillMaxWidth().defaultMinSize(minHeight = 56.dp).clickable(role = Role.Button, onClick = onOpen)
                .padding(horizontal = 16.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(Icons.lock, contentDescription = null, modifier = Modifier.size(20.dp), tint = colors.muted)
            Column(Modifier.weight(1f)) {
                Text(stringResource(R.string.routes_forced_from_server), style = Type.bodyStrong, color = colors.text)
                Text(
                    pluralText(
                        when (kind) {
                            ServerList.APPS -> R.plurals.routes_forced_apps
                            ServerList.DOMAINS -> R.plurals.routes_forced_domains
                            else -> R.plurals.routes_forced_ips
                        },
                        count,
                    ),
                    style = Type.sub, color = colors.muted,
                )
            }
            Icon(Icons.chevronRight, contentDescription = null, modifier = Modifier.size(18.dp), tint = colors.faint)
        }
    }
}

/**
 * «Домены» or «IP-адреса» under a forced rule: the owner's part, what the user added — each with its ✕ — and a field that adds
 * one more, or several pasted at once. Each is stored at once ([onChange]): the list is what acts, as the owner's is. What is
 * left in the field is added when the sheet closes, as every draft is.
 */
@Composable
internal fun ForcedListSheet(profile: Int, ips: Boolean, rule: ServerRoutingRule, added: ForcedAdditions, onChange: ((ForcedAdditions) -> ForcedAdditions) -> Unit, close: () -> Unit) {
    val colors = Csq.colors
    val nav = LocalNav.current
    val kind = if (ips) ServerList.IPS else ServerList.DOMAINS
    val only = if (ips) rule.ipsOnlyListed else rule.domainsOnlyListed
    val server = if (ips) rule.ips else rule.domains
    val mine = (if (ips) added.ips(only) else added.domains(only)) - server.toSet()
    var draft by rememberSaveable { mutableStateOf("") }
    var refused by rememberSaveable { mutableStateOf<AddRefusal?>(null) }
    fun with(now: ForcedAdditions, list: List<String>) = if (ips) now.withIps(only, list) else now.withDomains(only, list)
    fun held(now: ForcedAdditions) = if (ips) now.ips(only) else now.domains(only)

    // null: nothing typed
    fun add() {
        if (draft.isBlank()) return
        val typed = draft
        val done = addEntries(typed, ips, server + mine)
        if (done.entries.isNotEmpty()) onChange { now -> with(now, addEntries(typed, ips, server + held(now)).entries.let { held(now) + it }) }
        refused = done.refusal
        // what was refused stays in the field, to be put right
        draft = done.left
    }
    HoldDraft { add() }

    Sheet(
        onDismiss = {
            add()
            close()
        },
        title = stringResource(if (ips) R.string.routes_ips else R.string.routes_domains),
        subtitle = stringResource(if (only) R.string.routes_forced_lead_tunnel else R.string.routes_forced_lead_direct),
        messages = LocalOwners.current.messages,
    ) {
        ForcedHead(kind, only, server.size) { nav.open(Routes.serverList(profile, kind)) }
        if (mine.isNotEmpty()) {
            Text(stringResource(R.string.routes_forced_added), style = Type.section, color = colors.muted, modifier = Modifier.padding(start = 4.dp))
            Card(flush = true) {
                mine.forEachIndexed { index, entry ->
                    key(entry) {
                        Row(
                            Modifier.fillMaxWidth().defaultMinSize(minHeight = 48.dp)
                                .drawBehind { if (index > 0) drawLine(colors.lineSoft, Offset(0f, 0f), Offset(size.width, 0f), 1.dp.toPx()) }
                                .padding(start = 16.dp, end = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(entry, style = Type.body, color = colors.text, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                            IconBtn(Icons.close, stringResource(R.string.routes_forced_remove, entry), { onChange { now -> with(now, held(now) - entry) } }, small = true, tint = colors.muted)
                        }
                    }
                }
            }
        }
        val addText = stringResource(if (ips) R.string.routes_forced_add_ip else R.string.routes_forced_add_domain)
        Field(
            label = "", value = draft, placeholder = addText, mono = false,
            onValueChange = {
                draft = it
                refused = null
            },
            error = refused?.let {
                stringResource(
                    when (it) {
                        AddRefusal.Forced -> if (only) R.string.routes_forced_bang_only else R.string.routes_forced_bang
                        AddRefusal.Listed -> R.string.routes_forced_listed
                        AddRefusal.Unread -> if (ips) R.string.routes_forced_bad_ip else R.string.routes_forced_bad_domain
                        AddRefusal.Full -> R.string.routes_forced_full
                    },
                )
            },
            hint = when {
                ips -> stringResource(R.string.routes_ips_hint)
                only -> stringResource(R.string.routes_forced_bang_only)
                else -> stringResource(R.string.routes_forced_bang)
            },
            keyboard = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Done),
            onDone = { add() },
            trailing = { IconBtn(Icons.plus, addText, { add() }, small = true, tint = colors.muted) },
        )
    }
}

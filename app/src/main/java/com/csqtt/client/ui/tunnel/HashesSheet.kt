package com.csqtt.client.ui.tunnel

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.snapshots.SnapshotStateList
import androidx.compose.runtime.toMutableStateList
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.csqtt.client.CallLinks
import com.csqtt.client.CsqttConstants
import com.csqtt.client.R
import com.csqtt.client.ReceivedHashes
import com.csqtt.client.TunnelManager
import com.csqtt.client.VkHashCheck
import com.csqtt.client.VkHashValidationCodec
import com.csqtt.client.VkHashValidationStatus
import com.csqtt.client.LinkKind
import com.csqtt.client.LinkMaker
import com.csqtt.client.LinkTabs
import com.csqtt.client.VkIdentity
import com.csqtt.client.ui.components.Btn
import com.csqtt.client.ui.components.BtnKind
import com.csqtt.client.ui.components.Card
import com.csqtt.client.ui.components.Chip
import com.csqtt.client.ui.components.ChipKind
import com.csqtt.client.ui.components.Seg
import com.csqtt.client.ui.components.Field
import com.csqtt.client.ui.components.IconBtn
import com.csqtt.client.ui.components.Sheet
import com.csqtt.client.ui.components.TextBtn
import com.csqtt.client.ui.design.Csq
import com.csqtt.client.ui.design.Icons
import com.csqtt.client.ui.design.Type
import com.csqtt.client.ui.legacy.utils.parseCsqttLink
import com.csqtt.client.ui.legacy.utils.stripVkUrlStatic
import com.csqtt.client.ui.profiles.copiedText
import com.csqtt.client.ui.shell.LocalNav
import com.csqtt.client.ui.shell.LocalOwners
import com.csqtt.client.ui.shell.Routes
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

private const val MIN_LENGTH = 16

/**
 * What is stored of the fields: each hash once, links to calls cut down to their hash, what is too short left out — and
 * (card p3-teams-links) a line naming VK Teams' host that is no Teams call link: a VK Teams link is kept whole; (card
 * p3-dion) a line naming Dion's site that is no room link: a room is kept whole.
 */
internal fun hashesToStore(fields: List<String>): String =
    fields.map { stripVkUrlStatic(it) }.filter { it.length >= MIN_LENGTH && !notTeamsLink(it) && !notDionRoom(it) }.distinct().joinToString(",")

/** A line that names VK Teams' host but is no Teams call link (card p3-teams-links, the canvas teams-links/sheet): refused. */
internal fun notTeamsLink(line: String): Boolean = CallLinks.namesTeams(line) && !CallLinks.isTeams(line)

/** Card p3-dion (D35, sheet.png): a line that names Dion's site but is not a room link — refused, as [notTeamsLink]. */
internal fun notDionRoom(line: String): Boolean = CallLinks.namesDion(line) && !CallLinks.isDion(line)

/**
 * «Ссылки на звонки» (the canvas, F-Hashes, F-HashesParticipant; card p3-phone-2, D6: three tabs) — the profile's own links
 * by kind, VK Teams · VK · Dion, each tab its own top text and up to six of its kind, each link with what the last check said
 * of it; for a participant, the server's of the tab's kind first — never shown, each to be taken out or put back. The tabs
 * are a view over the one stored list ([LinkTabs]). The check runs above the screens ([VkHashCheck], U2): the sheet can be
 * closed while it runs. «Сохранить» stores the fields, and so does closing the sheet any other way than «Отмена»: a link
 * that was pasted is not lost to a swipe. [arg]: the profile, and the kind a «Главная» stop asks for (`<profile>|<kind>`).
 */
@Composable
internal fun HashesSheet(arg: String, close: () -> Unit) {
    val profile = arg.substringBefore('|').toIntOrNull()
    if (profile == null) {
        LaunchedEffect(Unit) { close() }
        return
    }
    val asked = LinkKind.ofKey(arg.substringAfter('|', ""))
    val colors = Csq.colors
    val context = LocalContext.current.applicationContext
    val store = rememberProfileStore(profile)
    val drafts = LocalOwners.current.drafts
    val stored by store.vkHashes.collectAsStateWithLifecycle(initialValue = null)
    val linkMode by store.csqttLinkMode.collectAsStateWithLifecycle(initialValue = false)
    val link by store.csqttLink.collectAsStateWithLifecycle(initialValue = "")
    val received by store.receivedHashes.collectAsStateWithLifecycle(initialValue = emptyList())
    val removed by store.linkHashesRemoved.collectAsStateWithLifecycle(initialValue = emptySet())
    val resultsJson by store.vkHashCheckResults.collectAsStateWithLifecycle(initialValue = "{}")
    val fingerprint by store.selectedFingerprint.collectAsStateWithLifecycle(initialValue = CsqttConstants.Tunnel.DEFAULT_FINGERPRINT)
    val clientIds by store.activeClientIds.collectAsStateWithLifecycle(initialValue = CsqttConstants.Tunnel.DEFAULT_CLIENT_IDS)
    val identity by store.vkIdentity.collectAsStateWithLifecycle(initialValue = VkIdentity.Auto)
    val check by VkHashCheck.state.collectAsStateWithLifecycle()
    // the check asks VK with the phone's account (plan VK-ACCOUNT-ENTRY §3.8): with none, the button leads to the sign-in
    val token by store.vkAccessToken.collectAsStateWithLifecycle(initialValue = null)
    val nav = LocalNav.current
    // «Создать ссылку» (card p3-create-links): a Dion room needs the phone's signed-in Dion account
    val making by LinkMaker.state.collectAsStateWithLifecycle()
    val dionAccounts by store.dionAccounts.collectAsStateWithLifecycle(initialValue = emptyList())
    val dionSelected by store.dionSelected.collectAsStateWithLifecycle(initialValue = "")
    // and a VK call its selected VK account
    val vkAccounts by store.vkAccounts.collectAsStateWithLifecycle(initialValue = null)
    val vkSelected by store.vkSelectedAccount.collectAsStateWithLifecycle(initialValue = null)

    // each tab's fields as typed: the stored links of its kind once the store has answered, then the user's edits. The
    // user's own links only: the server's never enter the saved state
    val saver = listSaver<SnapshotStateList<String>, String>(save = { it.toList() }, restore = { it.toMutableStateList() })
    val teamsFields = rememberSaveable(saver = saver) { mutableStateListOf() }
    val vkFields = rememberSaveable(saver = saver) { mutableStateListOf() }
    val dionFields = rememberSaveable(saver = saver) { mutableStateListOf() }
    val tabs = mapOf(LinkKind.Teams to teamsFields, LinkKind.Vk to vkFields, LinkKind.Dion to dionFields)
    // the stored links this sheet has shown, or stored itself: one that is in the store and not here was made since («+»), goes
    // into a field, and is never written over by a save of older fields
    val seen = rememberSaveable(saver = saver) { mutableStateListOf() }
    LaunchedEffect(stored) {
        val links = storedHashes(stored ?: return@LaunchedEffect)
        if (teamsFields.isEmpty()) {
            LinkTabs.split(links).forEach { (kind, list) -> tabs.getValue(kind).addAll(list) }
            seen.addAll(links)
            // what failed in a sheet closed since is not said in this one
            LinkMaker.forget()
        } else {
            LinkMaker.take(links, seen, tabs, LinkMaker.state.value)
        }
    }
    val all = LinkTabs.join(tabs)

    // a field that is edited forgets what the last check said of the hash that stood in it: entered again (its call
    // was started again), the hash is tried, and reads as not checked until it is
    val forgotten = rememberSaveable(saver = listSaver(save = { it.toList() }, restore = { it.toMutableStateList() })) { mutableStateListOf<String>() }
    // those of them a check was started for since. The check drops what the last one said of them itself, before it
    // asks (VkHashCheck.start): when it is done they are checked hashes again, shown and kept as it found them
    val rechecking = rememberSaveable(saver = listSaver(save = { it.toList() }, restore = { it.toMutableStateList() })) { mutableStateListOf<String>() }
    val checked = remember(resultsJson) { VkHashValidationCodec.decode(resultsJson) }
    val results = checked - forgotten.toSet()
    val ownerHashes = remember(linkMode, link, received) {
        if (linkMode) ReceivedHashes.ownerSet(parseCsqttLink(link)?.serverSet.orEmpty(), received) else emptyList()
    }
    val ownerInUse = ownerHashes.filterNot { it in removed }
    val checking = (check as? VkHashCheck.State.Running)?.profile == profile
    val checkBusy = check is VkHashCheck.State.Running
    // the check asks VK with the account: VK links only — a VK Teams link is a guest's (card p3-teams-links)
    val toCheck = (ownerInUse + all.map(String::trim)).filter { it.length >= MIN_LENGTH && CallLinks.isVk(it) && !notTeamsLink(it) && !notDionRoom(it) }.distinct()
    val last = (check as? VkHashCheck.State.Done)?.takeIf { it.profile == profile && it.hashes == toCheck }
    // waited for on the check itself, not on its state as drawn: a check that ends as the one before it did is no
    // change of that state to see
    LaunchedEffect(rechecking.size) {
        if (rechecking.isEmpty()) return@LaunchedEffect
        VkHashCheck.state.first { it !is VkHashCheck.State.Running }
        forgotten.removeAll(rechecking)
        rechecking.clear()
    }
    // on the app's scope: the fields are stored also when the sheet goes the same moment
    // (nothing to store before the fields were read: an empty list would wipe the stored hashes)
    val save = {
        if (teamsFields.isNotEmpty()) {
            // not those a check is running for: it has dropped their old verdicts, and its own are not to follow them
            val gone = forgotten.toSet() - rechecking.toSet()
            val next = storedHashes(hashesToStore(LinkTabs.join(tabs)))
            val shown = seen.toSet()
            seen.addAll(next.filter { it !in shown })
            drafts.write(TunnelManager.scope) {
                // the tabs give the links back by kind: a list that holds the same of each kind stays as it is stored
                store.saveCallLinks(next, shown)
                store.forgetVkHashCheckResults(gone)
            }
        }
    }
    // «Переподключить» on this sheet's foot takes what the fields hold, as «Сохранить» would
    HoldDraft(save)
    // the tab in sight: the one a stop asked for, else the first holding a link (the server's in use count), else VK Teams —
    // until the user changes a link: from then on it stays, so a tab whose last link is emptied to be typed again does
    // not turn into another under the fingers
    // the links as a run will hold them: the server's in use and the own ones as they would be stored, wherever typed, each once
    val inUse = (ownerInUse + all.map(String::trim).filter { it.length >= MIN_LENGTH && !notTeamsLink(it) && !notDionRoom(it) }).distinct()
    var picked by rememberSaveable { mutableStateOf<String?>(null) }
    val held = inUse.map(LinkKind::of).toSet()
    val tab = picked?.let(LinkKind::ofKey) ?: LinkTabs.start(asked, held)
    val stay = { if (picked == null) picked = tab.key }
    val edit = { fields: SnapshotStateList<String>, index: Int, raw: String ->
        val next = stripVkUrlStatic(raw.filterNot(Char::isWhitespace))
        val previous = fields[index].trim()
        if (next != previous) {
            stay()
            if (previous in checked && previous !in forgotten) forgotten.add(previous)
            // what «+» could not do is over with the field's next edit
            LinkMaker.forget()
            fields[index] = next
        }
    }

    Sheet(
        onDismiss = {
            save()
            close()
        },
        title = stringResource(R.string.hashes_title),
        subtitle = stringResource(if (ownerHashes.isEmpty()) R.string.hashes_sub_owner else R.string.hashes_sub_participant),
        messages = LocalOwners.current.messages,
    ) {
        // the sheet is made at once, and its fields when the store has answered: windows stack in the order they are made
        if (teamsFields.isEmpty()) return@Sheet
        // each tab names its kind and how many links it holds — the profile's own and the server's in use
        Seg(
            LinkKind.entries.map { kind ->
                val count = inUse.count { LinkKind.of(it) == kind }
                stringResource(kind.tabName()) + if (count > 0) " $count" else ""
            },
            LinkKind.entries.indexOf(tab),
            { picked = LinkKind.entries[it].key },
        )
        // a tab the connection's «Авторизация» does not use says so first
        val unused = when {
            tab == LinkKind.Vk && identity == VkIdentity.Guest -> R.string.hashes_tab_vk_unused
            tab == LinkKind.Teams && identity == VkIdentity.Account -> R.string.hashes_tab_teams_unused
            else -> null
        }
        unused?.let { Text(stringResource(it), style = Type.sub, color = colors.warn, modifier = Modifier.padding(start = 4.dp)) }
        Text(stringResource(tab.topText()), style = Type.sub, color = colors.text, modifier = Modifier.padding(start = 4.dp))
        val server = ownerHashes.filter { LinkKind.of(it) == tab }
        if (server.isNotEmpty()) {
            Section(stringResource(R.string.hashes_from_owner))
            Card(flush = true) {
                server.forEachIndexed { index, hash ->
                    OwnerRow(index, hash in removed, results[hash], divided = index > 0, kind = tab) {
                        // taken out and put back at once: each is its own action, with its way back beside it
                        stay()
                        val next = if (hash in removed) removed - hash else removed + hash
                        TunnelManager.scope.launch { store.saveLinkHashesRemoved(next) }
                    }
                }
            }
        }
        // the own ones under their heading on every sheet — an own server's too — and, for VK, what «+» does, what it risks for the
        // account (the operator, 2026-12-30: a line always in sight), and how to make one by hand
        Section(stringResource(R.string.hashes_own))
        if (tab == LinkKind.Vk) {
            Text(stringResource(R.string.hashes_own_make), style = Type.sub, color = colors.muted, modifier = Modifier.padding(start = 4.dp))
            Text(stringResource(R.string.hashes_own_hint), style = Type.sub, color = colors.muted, modifier = Modifier.padding(start = 4.dp))
        }
        val fields = tabs.getValue(tab)
        val rows = if (ownerHashes.isEmpty()) fields.size else LinkTabs.rows(server.count { it !in removed }, fields)
        // a link twice is said where it stands again, over the three tabs in their order
        val firstOf = all.map(String::trim)
        val offset = LinkKind.entries.takeWhile { it != tab }.sumOf { tabs.getValue(it).size }
        val busy = making as? LinkMaker.State.Making
        val failed = (making as? LinkMaker.State.Failed)?.takeIf { it.profile == profile && it.kind == tab }
        // «+»: a link for this field. With no account to make a Dion room or a VK call with, the way to one
        val make = { index: Int ->
            stay()
            when (tab) {
                LinkKind.Teams -> LinkMaker.start(context, profile, tab, index)
                LinkKind.Vk -> if (!vkSelected.isNullOrEmpty() && failed?.why != LinkMaker.Why.Account) {
                    LinkMaker.start(context, profile, tab, index)
                } else {
                    save()
                    // the account VK did not take is dealt with there: the next «+» makes a link
                    LinkMaker.forget()
                    if (vkAccounts.isNullOrEmpty()) openVkSignIn(nav, profile) else nav.open(Routes.vkAccounts(profile))
                }
                LinkKind.Dion -> {
                    val account = dionAccounts.firstOrNull { it.key == dionSelected }
                    if (account?.signedIn(System.currentTimeMillis() / 1000) == true) {
                        LinkMaker.start(context, profile, tab, index)
                    } else {
                        save()
                        if (account == null && dionAccounts.isNotEmpty()) nav.open(Routes.dionAccounts(profile)) else openDionSignInForPhone(nav, profile)
                    }
                }
            }
        }
        for (index in 0 until rows) {
            val value = fields[index]
            val first = firstOf.indexOfFirst { it.isNotBlank() && it == value.trim() }
            val error = when {
                // card p3-teams-links: VK Teams' host, but not a call link of it
                notTeamsLink(value) -> stringResource(R.string.hashes_not_teams)
                // card p3-dion: Dion's site, but not a room of it
                notDionRoom(value) -> stringResource(R.string.hashes_not_dion)
                value.isNotBlank() && value.length < MIN_LENGTH -> stringResource(R.string.hashes_short)
                value.isNotBlank() && first != offset + index -> stringResource(R.string.hashes_duplicate)
                value.isEmpty() && failed?.field == index -> stringResource(failed.why.text(tab))
                else -> null
            }
            HashField(
                number = index + 1,
                value = value,
                status = results[value.trim()],
                checking = checking && value.trim().length >= MIN_LENGTH && CallLinks.isVk(value),
                teams = CallLinks.isTeams(value),
                dion = CallLinks.isDion(value),
                error = error,
                // a link of another kind stays where it was typed and says where «Сохранить» puts it
                hint = LinkTabs.elsewhere(tab, value)?.takeIf { error == null && value.length >= MIN_LENGTH }
                    ?.let { stringResource(R.string.hashes_elsewhere, stringResource(it.kindName()), stringResource(it.tabName())) },
                // a link to a call is cut down to its hash as it is typed or pasted
                onChange = { raw -> edit(fields, index, raw) },
                paste = { copiedText(context).takeIf { it.isNotBlank() }?.let { edit(fields, index, it) } },
                making = busy?.let { it.profile == profile && it.kind == tab && it.field == index } == true,
                // one at a time; on the VK tab once the phone's accounts are read
                make = if (busy == null && (tab != LinkKind.Vk || (vkAccounts != null && vkSelected != null))) ({ make(index) }) else null,
            )
        }
        // a kind past what the core takes (a link typed into another kind's tab): the first ones run
        val kindTotal = inUse.count { LinkKind.of(it) == tab }
        if (kindTotal > LinkTabs.PER_TAB) {
            Text(stringResource(R.string.hashes_limit, LinkTabs.PER_TAB), style = Type.sub, color = colors.muted)
        }
        if (tab == LinkKind.Vk && last != null && last.unchecked > 0) {
            Text(stringResource(R.string.hashes_unchecked, last.unchecked), style = Type.sub, color = colors.muted)
        }
        // «Проверить актив» asks VK with the account: on the VK tab alone
        if (tab == LinkKind.Vk) {
            val signedOut = token?.isBlank() == true
            Btn(
                when {
                    checking -> stringResource(R.string.hashes_checking)
                    // one check at a time, whichever profile it is for
                    checkBusy -> stringResource(R.string.hashes_check_busy)
                    signedOut -> stringResource(R.string.hashes_check_sign_in)
                    ownerHashes.isNotEmpty() -> stringResource(R.string.hashes_check_count, toCheck.size)
                    else -> stringResource(R.string.hashes_check)
                },
                {
                    if (signedOut) {
                        save()
                        openVkSignIn(nav, profile)
                    } else {
                        val again = forgotten.filter { it in toCheck }.toSet()
                        if (VkHashCheck.start(context, profile, toCheck, fingerprint, clientIds, enteredAgain = again)) rechecking.addAll(again)
                    }
                },
                modifier = Modifier.fillMaxWidth(), kind = BtnKind.Tonal, icon = if (signedOut) Icons.user else Icons.activity, busy = checking,
                enabled = !checkBusy && (signedOut || toCheck.isNotEmpty()) && token != null,
            )
            if (checking) {
                Text(
                    stringResource(R.string.hashes_check_close), style = Type.sub, color = colors.muted, textAlign = TextAlign.Center,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
        Hairline()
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

/** Why «+» made no link, under its field. */
private fun LinkMaker.Why.text(tab: LinkKind): Int = when (tab) {
    LinkKind.Dion -> when (this) {
        LinkMaker.Why.NoAnswer -> R.string.hashes_make_dion_no_answer
        LinkMaker.Why.SignIn -> R.string.hashes_make_dion_sign_in
        LinkMaker.Why.Changed -> R.string.hashes_make_changed
        LinkMaker.Why.Wait, LinkMaker.Why.Refused, LinkMaker.Why.Account, LinkMaker.Why.Confirm -> R.string.hashes_make_dion_refused
    }
    LinkKind.Vk -> when (this) {
        LinkMaker.Why.NoAnswer -> R.string.hashes_make_vk_no_answer
        LinkMaker.Why.Wait -> R.string.hashes_make_vk_wait
        LinkMaker.Why.Changed -> R.string.hashes_make_changed
        LinkMaker.Why.Account, LinkMaker.Why.SignIn -> R.string.hashes_make_vk_account
        LinkMaker.Why.Confirm -> R.string.hashes_make_vk_confirm
        LinkMaker.Why.Refused -> R.string.hashes_make_vk_refused
    }
    LinkKind.Teams -> when (this) {
        LinkMaker.Why.NoAnswer -> R.string.hashes_make_teams_no_answer
        LinkMaker.Why.Wait -> R.string.hashes_make_teams_wait
        LinkMaker.Why.Changed -> R.string.hashes_make_changed
        LinkMaker.Why.Refused, LinkMaker.Why.SignIn, LinkMaker.Why.Account, LinkMaker.Why.Confirm -> R.string.hashes_make_teams_refused
    }
}

/** A tab's name: «VK Teams», «VK», «Dion». */
private fun LinkKind.tabName(): Int = when (this) {
    LinkKind.Teams -> R.string.hashes_tab_teams
    LinkKind.Vk -> R.string.hashes_tab_vk
    LinkKind.Dion -> R.string.hashes_tab_dion
}

/** What a link of this kind is, in a field's line: «ссылка VK Teams», «ссылка VK», «комната Dion». */
private fun LinkKind.kindName(): Int = when (this) {
    LinkKind.Teams -> R.string.hashes_kind_teams
    LinkKind.Vk -> R.string.hashes_kind_vk
    LinkKind.Dion -> R.string.hashes_kind_dion
}

/** A tab's own top text (D6): what its links are and how a run takes them. */
private fun LinkKind.topText(): Int = when (this) {
    LinkKind.Teams -> R.string.hashes_tab_teams_text
    LinkKind.Vk -> R.string.hashes_tab_vk_text
    LinkKind.Dion -> R.string.hashes_tab_dion_text
}

@Composable
private fun Section(text: String) {
    Text(text, style = Type.section, color = Csq.colors.muted, modifier = Modifier.padding(start = 4.dp, top = 2.dp).semantics { heading() })
}

/** One of the owner's hashes: its number, what the last check said, and never the hash itself (K9). */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun OwnerRow(index: Int, removed: Boolean, status: VkHashValidationStatus?, divided: Boolean, kind: LinkKind, toggle: () -> Unit) {
    val colors = Csq.colors
    val teams = kind == LinkKind.Teams
    val dion = kind == LinkKind.Dion
    val (word, kind) = when {
        removed -> R.string.hashes_owner_off to ChipKind.Muted
        // card p3-teams-links: a server's VK Teams link is a guest's — no check of the account's says anything of it
        teams || dion -> R.string.hashes_owner_guest to ChipKind.Accent
        status == VkHashValidationStatus.Valid -> R.string.hashes_owner_ok to ChipKind.Ok
        status == VkHashValidationStatus.Invalid -> R.string.hashes_owner_bad to ChipKind.Danger
        else -> R.string.hashes_owner_new to ChipKind.Muted
    }
    Row(
        Modifier.fillMaxWidth().defaultMinSize(minHeight = 52.dp)
            .drawBehind { if (divided) drawLine(colors.lineSoft, Offset(0f, 0f), Offset(size.width, 0f), 1.dp.toPx()) }
            .padding(horizontal = 12.dp, vertical = 6.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            // the status goes under the row's name where the two do not fit side by side: it is never cut
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(2.dp),
                itemVerticalAlignment = Alignment.CenterVertically,
            ) {
                Text(stringResource(if (dion) R.string.hashes_owner_dion_n else if (teams) R.string.hashes_owner_teams_n else R.string.hashes_owner_n, index + 1), style = Type.fact, color = colors.text)
                Chip(stringResource(word), kind = kind, small = true)
            }
            Text(
                stringResource(if (removed) R.string.hashes_owner_hidden else R.string.hashes_owner_masked),
                style = if (removed) Type.sub else Type.mono, color = if (removed) colors.muted else colors.faint,
            )
        }
        Btn(stringResource(if (removed) R.string.hashes_return else R.string.hashes_remove), toggle, small = true)
    }
}

/** One of the profile's own hashes: the field, its status beside its label, and a paste or a clear at its end. */
@Composable
private fun HashField(
    number: Int,
    value: String,
    status: VkHashValidationStatus?,
    checking: Boolean,
    error: String?,
    onChange: (String) -> Unit,
    paste: () -> Unit,
    /** card p3-teams-links: a VK Teams link — a guest's, with no check of the account's. */
    teams: Boolean = false,
    /** card p3-dion: a Dion room — a guest's too. */
    dion: Boolean = false,
    /** Card p3-phone-2 (D6): a link of another kind — where «Сохранить» puts it. */
    hint: String? = null,
    /** Card p3-create-links: a link is being made for this field. */
    making: Boolean = false,
    /** «+»: makes a link for this field; null where there is none to press. */
    make: (() -> Unit)? = null,
) {
    val colors = Csq.colors
    Field(
        stringResource(R.string.hashes_field, number), value, onChange,
        placeholder = stringResource(if (making) R.string.hashes_making else R.string.hashes_placeholder), mono = true, error = error, hint = hint,
        // what the last check said, in a word beside the label: the colour never says it alone
        labelEnd = {
            if (value.length >= MIN_LENGTH && error == null) {
                when {
                    teams -> Chip(stringResource(R.string.hashes_teams_guest), kind = ChipKind.Accent, small = true)
                    dion -> Chip(stringResource(R.string.hashes_dion_guest), kind = ChipKind.Accent, small = true)
                    checking -> Chip(stringResource(R.string.hashes_checking), kind = ChipKind.Accent, small = true)
                    status == VkHashValidationStatus.Valid -> Chip(stringResource(R.string.hashes_ok), kind = ChipKind.Ok, small = true)
                    status == VkHashValidationStatus.Invalid -> Chip(stringResource(R.string.hashes_bad), kind = ChipKind.Danger, small = true)
                    else -> Chip(stringResource(R.string.hashes_new), kind = ChipKind.Muted, small = true)
                }
            }
        },
        trailing = {
            if (value.isEmpty()) {
                if (!making) {
                    Row {
                        make?.let { IconBtn(Icons.plus, stringResource(R.string.hashes_make, number), it, small = true, tint = colors.muted) }
                        IconBtn(Icons.clipboard, stringResource(R.string.hashes_paste, number), paste, small = true, tint = colors.muted)
                    }
                }
            } else {
                IconBtn(Icons.close, stringResource(R.string.hashes_clear, number), { onChange("") }, small = true, tint = colors.muted)
            }
        },
    )
}

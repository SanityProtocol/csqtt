package com.csqtt.client.ui.tunnel

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.csqtt.client.DionAccounts
import com.csqtt.client.R
import com.csqtt.client.TunnelManager
import com.csqtt.client.ui.components.Btn
import com.csqtt.client.ui.components.BtnKind
import com.csqtt.client.ui.components.Card
import com.csqtt.client.ui.components.Cell
import com.csqtt.client.ui.components.DialogFrame
import com.csqtt.client.ui.components.FactKind
import com.csqtt.client.ui.components.Facts
import com.csqtt.client.ui.components.IconBtn
import com.csqtt.client.ui.components.Sheet
import com.csqtt.client.ui.components.TextBtn
import com.csqtt.client.ui.design.Csq
import com.csqtt.client.ui.design.Icons
import com.csqtt.client.ui.design.Type
import com.csqtt.client.ui.shell.LocalNav
import com.csqtt.client.ui.shell.LocalOwners
import com.csqtt.client.ui.shell.NavModel
import com.csqtt.client.ui.shell.Routes
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/**
 * An own server's panel, read on «Туннель» whatever the way (card p3-dion-account, plan CALL-PROVIDERS §20.13 O5, §24 Round
 * 2): its VK and Dion accounts' states, which the rows that name the server's accounts, the lists' server sections and
 * «С сервера»'s offer read. The two lists ask once more at each opening (item 43), over the
 * server's SSH too, which this reading never signs in to: it goes with a change of tabs (item 45). True while the profile
 * holds a panel.
 */
@Composable
internal fun rememberServerPanel(view: TunnelView): Boolean {
    val context = LocalContext.current.applicationContext
    val hasPanel by produceState<Boolean?>(null, view.profile) { value = view.store.serverPanelWithCert(view.profile) != null }
    LaunchedEffect(view.profile, hasPanel) {
        if (hasPanel == true) {
            launch { ServerAccounts.refresh(view.store, view.profile, context, asked = false) }
            launch { ServerDionAccounts.refresh(view.store, view.profile, context, asked = false) }
        }
    }
    return hasPanel == true
}

/** «Аккаунт VK» naming the SERVER's account (D47: «С сервера»), its block's words as one line after «сервер:». */
@Composable
internal fun ServerVkRow(view: TunnelView) {
    val nav = LocalNav.current
    val ui = ServerAccounts.states[view.profile] ?: ServerAccountUi()
    val status = ui.status
    val line = when {
        status == null && ui.unreachable -> stringResource(R.string.server_row_unreachable)
        status == null -> null
        status.inUse -> pluralStringResource(R.plurals.server_account_used, status.issued, status.userId, status.issued)
        status.works -> pluralStringResource(R.plurals.server_account_spare, status.issued, status.userId, status.issued)
        status.held -> stringResource(R.string.server_row_vk_broken)
        else -> stringResource(R.string.server_row_vk_none)
    }
    NavRow(
        stringResource(R.string.tunnel_account),
        line?.let { stringResource(R.string.server_row, it) },
        danger = status != null && status.held && !status.works,
    ) { nav.open(Routes.vkAccounts(view.profile)) }
}

/** «Аккаунт Dion» naming the SERVER's account (D47: «С сервера», and «По ссылкам», whose room the server's account makes). */
@Composable
internal fun ServerDionRow(view: TunnelView) {
    val nav = LocalNav.current
    val ui = ServerDionAccounts.states[view.profile] ?: ServerDionUi()
    val status = ui.status
    // a server older than card p3-dion has no Dion account: no row
    if (ui.swg || status?.known == false) return
    val line = when {
        status == null && ui.unreachable -> stringResource(R.string.server_row_unreachable)
        status == null -> null
        status.held && !status.works -> stringResource(R.string.server_row_dion_broken)
        status.works && status.guests == com.csqtt.client.ServerVkAccount.GUESTS_CLOSED -> stringResource(R.string.server_row_dion_closed)
        status.works && !status.room -> stringResource(R.string.server_row_dion_no_room)
        status.works -> stringResource(R.string.server_row_dion_ok, checkedAgo(status.checked))
        else -> stringResource(R.string.server_row_dion_none)
    }
    NavRow(
        stringResource(R.string.tunnel_dion_account), line?.let { stringResource(R.string.server_row, it) },
        danger = status != null && status.held && !status.works,
    ) { nav.open(Routes.dionAccounts(view.profile)) }
}

/**
 * The phone's «Аккаунт Dion» (card p3-dion-account, §20.13 O2; D45): the selected account and its room's state, a chevron to
 * «Аккаунты Dion». Nothing red while the room works — a lapsed sign-in with a room is grey; none selected is red. With no
 * Dion account on the phone «Войти в Dion», tonal (D12: the run goes on through VK without it).
 */
@Composable
internal fun DionRow(view: TunnelView) {
    val nav = LocalNav.current
    if (view.dionAccounts.isEmpty()) {
        Btn(
            stringResource(R.string.tunnel_dion_sign_in), { openDionSignInForPhone(nav, view.profile) },
            modifier = Modifier.fillMaxWidth(), icon = Icons.user, kind = BtnKind.Tonal,
        )
        return
    }
    val index = view.dionAccounts.indexOfFirst { it.key == view.dionSelected }
    val entry = view.dionAccounts.getOrNull(index)
    NavRow(
        stringResource(R.string.tunnel_dion_account),
        entry?.let { dionLine(it, it.email.ifEmpty { stringResource(R.string.vk_account_n, index + 1) }) } ?: stringResource(R.string.dion_choose),
        // neither a room nor a sign-in is red, as in its list (D45; the review's F7)
        danger = entry == null || !entry.usable(System.currentTimeMillis() / 1000),
    ) { nav.open(Routes.dionAccounts(view.profile)) }
}

/** What a Dion account is now (D45, O3): its room's state after [name] — red only with neither a room nor a sign-in. */
@Composable
internal fun dionLine(entry: DionAccounts.Entry, name: String): String {
    val now = System.currentTimeMillis() / 1000
    return when {
        entry.room.isNotEmpty() && entry.signedIn(now) -> stringResource(R.string.dion_line_ready, name)
        entry.room.isNotEmpty() -> stringResource(R.string.dion_line_lapsed, name)
        entry.signedIn(now) -> stringResource(R.string.dion_line_pending, name)
        else -> stringResource(R.string.dion_line_gone, name)
    }
}

/** «Войти в Dion» for the PHONE (card p3-dion-account, A1): the same page as the server's sign-in, its cookies kept here. */
internal fun openDionSignInForPhone(nav: NavModel, profile: Int) {
    nav.open(Routes.dionSignInForPhone(profile))
}

@Composable
private fun SectionLabel(text: String) {
    Text(text, style = Type.section, color = Csq.colors.muted, modifier = Modifier.padding(start = 4.dp, top = 2.dp).semantics { heading() })
}

/**
 * «Аккаунты Dion» (card p3-dion-account, §20.13 O3, O4; boards `variants/dion2/out/accounts.png`): VK's list's twin — the
 * phone's Dion accounts, the selected one tinted (no mark, no word), a trash a row, «Войти в другой аккаунт Dion»; on an own
 * server the section «Сервер «…»» with the server's Dion account and its buttons. Deleting needs no stopped tunnel: the
 * run's room lives on Dion's side whatever the phone keeps; the meeting stays in the user's Dion list (said in the question).
 */
@Composable
internal fun DionAccountsSheet(profileArg: String, close: () -> Unit) {
    val profile = profileArg.toIntOrNull()
    if (profile == null) {
        LaunchedEffect(Unit) { close() }
        return
    }
    val colors = Csq.colors
    val nav = LocalNav.current
    val messages = LocalOwners.current.messages
    val context = LocalContext.current.applicationContext
    val store = rememberProfileStore(profile)
    val storedAccounts by store.dionAccounts.collectAsStateWithLifecycle(initialValue = null)
    val storedSelected by store.dionSelected.collectAsStateWithLifecycle(initialValue = null)
    // (card p3-create-swg: a server made on swgPanel is the phone's own too — its account goes through the panel)
    val hasPanel by produceState<Boolean?>(null, profile) { value = store.serverPanelWithCert(profile) != null || store.swgRefs()[profile] != null }
    val serverName by produceState("", profile) { value = store.profileEntries.first().firstOrNull { it.index == profile }?.name.orEmpty() }
    var deleting by rememberSaveable { mutableStateOf<String?>(null) }
    val own = hasPanel == true
    // each opening asks the panel: it may answer now, or its account may have changed (item 43)
    LaunchedEffect(own) { if (own) ServerDionAccounts.refresh(store, profile, context) }
    Sheet(
        onDismiss = close, title = stringResource(R.string.dion_accounts_title),
        subtitle = if (own) null else stringResource(R.string.vk_accounts_sub), messages = messages,
    ) {
        val accounts = storedAccounts ?: return@Sheet
        val selectedKey = storedSelected ?: return@Sheet
        if (own) SectionLabel(stringResource(R.string.accounts_phone_section))
        if (accounts.isNotEmpty()) {
            Card(flush = true) {
                accounts.forEachIndexed { index, account ->
                    val name = stringResource(R.string.vk_account_n, index + 1)
                    val selected = account.key == selectedKey
                    val now = System.currentTimeMillis() / 1000
                    Cell(
                        title = name,
                        sub = dionLine(account, account.email.ifEmpty { name }),
                        subColor = colors.danger.takeIf { !account.usable(now) },
                        selected = selected, divided = index > 0,
                        onClick = { if (!selected) TunnelManager.scope.launch(Dispatchers.Main) { store.selectDionAccount(account.key) } },
                        trailing = {
                            IconBtn(Icons.trash, stringResource(R.string.vk_account_delete, name), { deleting = account.key }, small = true, tint = colors.muted)
                        },
                    )
                }
            }
        }
        Btn(
            stringResource(if (accounts.isEmpty()) R.string.tunnel_dion_sign_in else R.string.dion_sign_in_other),
            { openDionSignInForPhone(nav, profile) },
            modifier = Modifier.fillMaxWidth(), icon = Icons.user,
            kind = if (selectedKey.isEmpty()) BtnKind.Primary else BtnKind.Plain,
        )
        if (own) {
            SectionLabel(stringResource(R.string.accounts_server_section, serverName))
            Card { ServerDionBlock(profile) }
            Text(stringResource(R.string.accounts_dion_separate), style = Type.sub, color = colors.muted)
        }
        DoneRow(close)
    }

    deleting?.let { key ->
        DialogFrame(
            title = stringResource(R.string.dion_delete_title), onDismiss = { deleting = null },
            actions = {
                TextBtn(stringResource(R.string.action_cancel), { deleting = null })
                Btn(
                    stringResource(R.string.action_delete),
                    {
                        deleting = null
                        TunnelManager.scope.launch(Dispatchers.Main) {
                            store.removeDionAccount(key)
                            messages.show(context.getString(R.string.dion_account_removed))
                        }
                    },
                    kind = BtnKind.Destroy, modifier = Modifier.widthIn(min = 140.dp),
                )
            },
        ) {
            Facts(listOf(FactKind.Gone to stringResource(R.string.dion_delete_gone), FactKind.Kept to stringResource(R.string.dion_delete_kept)))
        }
    }
}

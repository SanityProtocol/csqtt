package com.csqtt.client.ui.tunnel

import android.content.Context
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.csqtt.client.OneAccountOnePlace
import com.csqtt.client.R
import com.csqtt.client.ServerVkAccount
import com.csqtt.client.SettingsStore
import com.csqtt.client.TunnelManager
import com.csqtt.client.VkAccounts
import com.csqtt.client.ui.profiles.copiedText
import com.csqtt.client.ui.components.Btn
import com.csqtt.client.ui.components.Card
import com.csqtt.client.ui.components.Cell
import com.csqtt.client.ui.components.BtnKind
import com.csqtt.client.ui.components.DialogFrame
import com.csqtt.client.ui.components.FactKind
import com.csqtt.client.ui.components.Facts
import com.csqtt.client.ui.components.Field
import com.csqtt.client.ui.components.IconBtn
import com.csqtt.client.ui.components.Sheet
import com.csqtt.client.ui.components.TextBtn
import com.csqtt.client.ui.design.Csq
import com.csqtt.client.ui.design.Icons
import com.csqtt.client.ui.design.Type
import com.csqtt.client.ui.shell.LocalNav
import com.csqtt.client.ui.shell.LocalOwners
import com.csqtt.client.ui.shell.Routes
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** What «Аккаунт VK сервера» shows of [profile]'s server: its account as last read, and a line of the last act. */
internal data class ServerAccountUi(
    val status: ServerVkAccount.Status? = null,
    /** The panel did not answer the last reading, and nothing is known from before: [line] says so. */
    val unreachable: Boolean = false,
    /** A refusal or a failure of the last act, said under the buttons (red). */
    val line: String? = null,
    /**
     * A server on swgPanel (card p3-create-swg, the operator's Q2): its account goes through the panel, which keeps nothing
     * and lets nothing read it back — [swgGiven] is the VK id the phone gave it ("" when unknown), null when none was.
     */
    val swg: Boolean = false,
    val swgGiven: String? = null,
)

/**
 * «Аккаунт VK сервера» (card p3-vk-server-calls; the canvas, out/server.png, out/move.png, out/owner.png): the owner's
 * server's VK account, by profile, as its panel last said it, and what the three buttons and «Убрать» do — each over the
 * panel's API (ServerVkAccount). Kept here, beside the form: it survives the form being drawn again.
 */
internal object ServerAccounts {
    val states = mutableStateMapOf<Int, ServerAccountUi>()
    val readings = PanelReadings()

    private fun failure(context: Context, outcome: ServerVkAccount.Outcome): String = when (outcome) {
        is ServerVkAccount.Outcome.Refused -> context.getString(
            R.string.server_account_failed, outcome.message.ifBlank { context.getString(R.string.server_account_code, outcome.code) },
        )
        ServerVkAccount.Outcome.CertificateChanged -> context.getString(R.string.server_account_cert)
        ServerVkAccount.Outcome.PasswordNotAscii -> context.getString(R.string.server_account_password)
        is ServerVkAccount.Outcome.Failed -> context.getString(if (outcome.local) R.string.server_panel_local else R.string.server_account_unreachable)
        is ServerVkAccount.Outcome.Ok -> ""
    }

    private suspend fun take(store: SettingsStore, profile: Int, result: ServerVkAccount.Result, context: Context): ServerVkAccount.Status? {
        store.recordServerPanelCert(profile, result.observed)
        return when (val outcome = result.outcome) {
            is ServerVkAccount.Outcome.Ok -> {
                store.saveServerVkId(profile, outcome.status.userId.takeIf { outcome.status.held }.orEmpty())
                val known = states[profile]?.status
                // a give's or a removal's answer names no way: the last reading's stays
                val status = if (outcome.status.vkCalls.isEmpty() && known != null) outcome.status.copy(vkCalls = known.vkCalls) else outcome.status
                states[profile] = ServerAccountUi(status)
                status
            }
            else -> {
                states[profile] = (states[profile] ?: ServerAccountUi()).copy(
                    unreachable = outcome is ServerVkAccount.Outcome.Failed && states[profile]?.status == null,
                    line = failure(context, outcome),
                )
                null
            }
        }
    }

    private fun deploy(context: Context) = (context.applicationContext as com.csqtt.client.CsqttApplication).owners.deploy

    private suspend fun swgServer(store: SettingsStore, profile: Int): Boolean =
        store.serverPanelWithCert(profile) == null && store.swgRefs()[profile] != null

    /** A swgPanel server's give or removal, through its panel (card p3-create-swg): true when the panel took it. */
    private suspend fun swgAct(store: SettingsStore, profile: Int, context: Context, cookies: String, token: String, userId: String, remove: Boolean): Boolean {
        val answer = deploy(context).swgAccount(profile, "vk", cookies, token, remove)
        if (answer is com.csqtt.client.SwgAnswer.Ok) {
            store.saveServerVkId(profile, if (remove) "" else userId)
            states[profile] = ServerAccountUi(swg = true, swgGiven = if (remove) null else userId)
            return true
        }
        val line = when (answer) {
            is com.csqtt.client.SwgAnswer.Refused -> com.csqtt.client.SwgWords.refusal(answer)
            else -> com.csqtt.client.SwgWords.answer(answer, "")
        }
        states[profile] = (states[profile] ?: ServerAccountUi(swg = true)).copy(line = line)
        return false
    }

    /** [asked]: somebody opened the list. «Туннель» reads on its own too, and then signs in to nothing (item 45). */
    suspend fun refresh(store: SettingsStore, profile: Int, context: Context, asked: Boolean = true) {
        if (swgServer(store, profile)) {
            readings.another(profile, store.swgRefs()[profile] ?: return)
            // nothing to read: the id the phone gave it, as it recorded it
            states[profile] = ServerAccountUi(swg = true, swgGiven = store.serverVkIds()[profile]?.takeIf { it.isNotEmpty() })
            return
        }
        val (panel, cert) = store.serverPanelWithCert(profile) ?: return
        if (readings.another(profile, panel)) states.remove(profile)
        if (!asked && panel.localOnly) return
        readings.read(profile, { withContext(Dispatchers.IO) { ServerVkAccount.status(panel, cert, overSsh = asked) } }) { result ->
            // what the list read over SSH stands: «Туннель» alone cannot ask that way
            if (!asked && result.outcome is ServerVkAccount.Outcome.Failed && states[profile]?.status != null) return@read
            val status = take(store, profile, result, context)
            if (status != null) states[profile] = ServerAccountUi(status)
        }
    }

    /**
     * Gives the server an account — a sign-in's or pasted [cookies], or a [token] — unless the phone holds its [userId]
     * (Q26: «Перенести» is the way then). True when the server took it.
     */
    suspend fun give(store: SettingsStore, profile: Int, cookies: String, token: String, userId: String, via: String, context: Context): Boolean = readings.act(profile) {
        if (via != VIA_MOVE && OneAccountOnePlace.phoneHolds(userId, store.vkAccounts.first().map { it.key })) {
            states[profile] = (states[profile] ?: ServerAccountUi()).copy(line = context.getString(R.string.server_account_on_phone))
            return@act false
        }
        if (swgServer(store, profile)) return@act swgAct(store, profile, context, cookies, token, userId, remove = false)
        val (panel, cert) = store.serverPanelWithCert(profile) ?: return@act false
        val result = withContext(Dispatchers.IO) { ServerVkAccount.give(panel, cert, cookies, token, via) }
        val status = take(store, profile, result, context) ?: return@act false
        // a pasted token's id is the server's to learn: one the phone holds goes back off the server (Q26)
        if (via != VIA_MOVE && OneAccountOnePlace.phoneHolds(status.userId, store.vkAccounts.first().map { it.key })) {
            withContext(Dispatchers.IO) { ServerVkAccount.remove(panel, cert) }.let { take(store, profile, it, context) }
            states[profile] = (states[profile] ?: ServerAccountUi()).copy(line = context.getString(R.string.server_account_on_phone))
            return@act false
        }
        true
    }

    /** «Перенести»: the phone's account [key] goes to the server and leaves the phone (Q26). True when it moved. */
    suspend fun move(store: SettingsStore, profile: Int, key: String, context: Context): Boolean {
        val (cookies, token) = store.phoneAccountForMove(key) ?: return false
        if (!give(store, profile, cookies, if (cookies.isBlank()) token else "", key, VIA_MOVE, context)) return false
        store.removeVkAccount(key)
        // the sign-in page may still hold the moved account's session: it is the server's now (D2; the review's F19)
        com.csqtt.client.VkAuthWebViewManager.clearVkSessionCookies()
        return true
    }

    suspend fun remove(store: SettingsStore, profile: Int, context: Context): Boolean = readings.act(profile) {
        if (swgServer(store, profile)) return@act swgAct(store, profile, context, "", "", "", remove = true)
        val (panel, cert) = store.serverPanelWithCert(profile) ?: return@act false
        val result = withContext(Dispatchers.IO) { ServerVkAccount.remove(panel, cert) }
        val status = take(store, profile, result, context) ?: return@act false
        // the server's way went back to «Свой звонок» with its account (D8): so it is read here too (the review's F17)
        states[profile] = ServerAccountUi(status.copy(vkCalls = ""))
        true
    }

    const val VIA_SIGN_IN = "sign-in"
    const val VIA_PASTE = "paste"
    const val VIA_MOVE = "move"
}

/**
 * The phone's own sign-in or paste refused because a server of this phone holds the account (Q26): said under the
 * sign-in on «Туннель» (refuse.png, RF2) until the next account is taken.
 */
internal object PhoneAccountRefusal {
    var line by mutableStateOf<String?>(null)
}

/** The refusal for a phone account [userId] a server of this phone holds; null when none does. */
internal suspend fun phoneAccountRefusal(store: SettingsStore, userId: String, context: Context): String? {
    val ids = store.serverVkIds()
    if (ids.isEmpty()) return null
    val names = store.profileEntries.first().associate { it.index to it.name }
    val server = OneAccountOnePlace.serverHolding(userId, ids, names) ?: return null
    return context.getString(R.string.vk_account_on_server, server)
}

/**
 * The server's VK account, in «Аккаунты VK»'s section «Сервер «…»» (card p3-dion-account, §20.13 O4, D46 — accounts.png;
 * before it under the phone's account on «Туннель»: the canvas, out/server.png S4/S5, out/owner.png): an own server's
 * profile whose panel this phone holds, as «Туннель» last read it ([rememberServerPanel]). With none on the server — or VK
 * refused it — three buttons: «Войти в VK» (a sign-in whose session goes to the server only), paste, and «Перенести» from
 * the phone; with one, its state and «Убрать».
 */
@Composable
internal fun ServerVkBlock(profile: Int) {
    val colors = Csq.colors
    val nav = LocalNav.current
    val ui = ServerAccounts.states[profile] ?: ServerAccountUi()
    if (ui.swg) {
        SwgServerVk(profile, ui)
        return
    }
    val status = ui.status
    val asking = ServerAccounts.readings.asking(profile)
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Column(Modifier.weight(1f)) {
            Text(stringResource(R.string.accounts_server_account), style = Type.body, color = colors.text)
            when {
                status == null && asking -> Text(stringResource(R.string.server_account_asking), style = Type.sub, color = colors.muted)
                status == null && ui.unreachable -> Text(ui.line.orEmpty(), style = Type.sub, color = colors.muted)
                status == null -> Unit
                // card p3-teams-guests (as the server's panel says it, call-providers/out/panel.png): the account is the
                // reserve of the server's VK Teams guests — unused while VK lets them in, in use when it does not
                status.inUse -> Text(
                    pluralStringResource(R.plurals.server_account_used, status.issued, status.userId, status.issued),
                    style = Type.sub, color = colors.warn,
                )
                status.works -> Text(
                    pluralStringResource(R.plurals.server_account_spare, status.issued, status.userId, status.issued),
                    style = Type.sub, color = colors.muted,
                )
                status.held -> Text(stringResource(R.string.server_account_broken), style = Type.sub, color = colors.danger)
                else -> Text(stringResource(R.string.server_account_none), style = Type.sub, color = colors.muted)
            }
        }
        if (status?.held == true) {
            IconBtn(Icons.trash, stringResource(R.string.server_account_remove), { nav.open(Routes.serverVkRemove(profile)) }, small = true)
        }
    }
    if (status != null && !status.works) {
        val paste = stringResource(R.string.server_account_paste)
        val move = stringResource(R.string.server_account_move)
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            Btn(
                stringResource(R.string.tunnel_note_sign_in), { openVkSignInForServer(nav, profile) },
                modifier = Modifier.weight(1f), icon = Icons.user, kind = BtnKind.Primary,
            )
            Btn("", { nav.open(Routes.serverVkPaste(profile)) }, modifier = Modifier.semantics { contentDescription = paste }, icon = Icons.clipboard, kind = BtnKind.Tonal)
            Btn("", { nav.open(Routes.serverVkMove(profile)) }, modifier = Modifier.semantics { contentDescription = move }, icon = Icons.phoneMove, kind = BtnKind.Tonal)
        }
        Text(
            ui.line ?: stringResource(R.string.server_account_under), style = Type.sub,
            color = if (ui.line != null) colors.danger else colors.muted,
        )
    } else if (ui.line != null && (status != null || !ui.unreachable && !asking)) {
        Text(ui.line, style = Type.sub, color = colors.danger)
    }
}

/**
 * The same block for a server on swgPanel (card p3-create-swg, the operator's Q2; variants/create-swg board 4): the id
 * given and «Что сервер ответил, видно в панели», with «Убрать»; none given — the three buttons, as for an own server.
 */
@Composable
private fun SwgServerVk(profile: Int, ui: ServerAccountUi) {
    val colors = Csq.colors
    val nav = LocalNav.current
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Column(Modifier.weight(1f)) {
            Text(stringResource(R.string.accounts_server_account), style = Type.body, color = colors.text)
            Text(
                when (ui.swgGiven) {
                    // nothing the phone knows of: what the server holds is the panel's to show (Q2; the verify's U12)
                    null -> stringResource(R.string.swg_account_in_panel)
                    "" -> stringResource(R.string.swg_account_given_noid)
                    else -> stringResource(R.string.swg_account_given, ui.swgGiven)
                },
                style = Type.sub, color = colors.muted,
            )
        }
        if (ui.swgGiven != null) IconBtn(Icons.trash, stringResource(R.string.server_account_remove), { nav.open(Routes.serverVkRemove(profile)) }, small = true)
    }
    if (ui.swgGiven != null) {
        Text(stringResource(R.string.swg_account_in_panel), style = Type.sub, color = colors.muted)
    } else {
        val paste = stringResource(R.string.server_account_paste)
        val move = stringResource(R.string.server_account_move)
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            Btn(stringResource(R.string.tunnel_note_sign_in), { openVkSignInForServer(nav, profile) }, modifier = Modifier.weight(1f), icon = Icons.user, kind = BtnKind.Primary)
            Btn("", { nav.open(Routes.serverVkPaste(profile)) }, modifier = Modifier.semantics { contentDescription = paste }, icon = Icons.clipboard, kind = BtnKind.Tonal)
            Btn("", { nav.open(Routes.serverVkMove(profile)) }, modifier = Modifier.semantics { contentDescription = move }, icon = Icons.phoneMove, kind = BtnKind.Tonal)
        }
        Text(stringResource(R.string.server_account_under), style = Type.sub, color = colors.muted)
    }
    ui.line?.let { Text(it, style = Type.sub, color = colors.danger) }
}

/** «Войти в VK» FOR the server: the page's VK cookies are cleared before (and after) — they go to the server only (D2). */
internal fun openVkSignInForServer(nav: com.csqtt.client.ui.shell.NavModel, profile: Int) {
    com.csqtt.client.VkAuthWebViewManager.clearVkSessionCookies { nav.open(Routes.vkSignInForServer(profile)) }
}

/** «Аккаунт VK для сервера» (the canvas, out/server.png S4P): a token or a `Cookie` header, sent to the server only. */
@Composable
internal fun ServerVkPasteSheet(profileArg: String, close: () -> Unit) {
    val profile = profileArg.toIntOrNull()
    if (profile == null) {
        LaunchedEffect(Unit) { close() }
        return
    }
    val store = rememberProfileStore(profile)
    val context = LocalContext.current.applicationContext
    val messages = LocalOwners.current.messages
    // never in saved state: a pasted cookie is a whole VK session (M-174; the review's F9)
    var typed by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    fun send(text: String) {
        val value = text.trim()
        if (value.isEmpty() || busy) return
        busy = true
        TunnelManager.scope.launch(Dispatchers.Main) {
            val parsed = com.csqtt.client.VkTokenParse.parse(value)
            if (parsed != null && parsed.expiresIn > 0L) {
                // D30, as the phone's own field: a token that ends within a day would stop the server's calls (F18)
                busy = false
                error = context.getString(R.string.server_paste_expiring)
                return@launch
            }
            val ok = if (parsed != null) {
                ServerAccounts.give(store, profile, "", parsed.token, parsed.userId, ServerAccounts.VIA_PASTE, context)
            } else {
                // cookies are minted here first: their account is known before anything is sent (the review's F26)
                val cookies = value.removePrefix("Cookie:").trim()
                val mint = com.csqtt.client.VkWebToken.mint(cookies)
                val minted = mint as? com.csqtt.client.VkWebToken.Mint.Minted
                ServerAccounts.give(
                    store, profile, minted?.let { com.csqtt.client.VkWebToken.merge(cookies, it.setCookies) } ?: cookies, "",
                    minted?.userId.orEmpty(), ServerAccounts.VIA_PASTE, context,
                )
            }
            busy = false
            if (ok) {
                messages.show(context.getString(R.string.server_account_given))
                close()
            } else {
                error = ServerAccounts.states[profile]?.line
            }
        }
    }
    Sheet(onDismiss = close, title = stringResource(R.string.server_paste_title), subtitle = stringResource(R.string.server_paste_sub), messages = messages) {
        Field(
            stringResource(R.string.server_paste_field), typed, { typed = it; error = null },
            placeholder = stringResource(R.string.server_paste_placeholder), mono = true, error = error,
            hint = stringResource(R.string.server_paste_hint).takeIf { error == null },
            trailing = {
                IconBtn(Icons.clipboard, stringResource(R.string.action_paste), { copiedText(context).let { typed = it.trim(); send(it) } }, small = true, tint = Csq.colors.muted)
            },
        )
        Hairline()
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End), verticalAlignment = Alignment.CenterVertically) {
            TextBtn(stringResource(R.string.action_cancel), close)
            Btn(stringResource(R.string.server_paste_send), { send(typed) }, kind = BtnKind.Primary, modifier = Modifier.widthIn(min = 140.dp), enabled = typed.isNotBlank() && !busy)
        }
    }
}

/**
 * «Аккаунт с телефона» (the canvas, out/move.png; Q26): one of the phone's accounts goes to the server and leaves the
 * phone. Its line says so; the phone's selected one says what is left after it, before «Перенести».
 */
@Composable
internal fun ServerVkMoveSheet(profileArg: String, close: () -> Unit) {
    val profile = profileArg.toIntOrNull()
    if (profile == null) {
        LaunchedEffect(Unit) { close() }
        return
    }
    val colors = Csq.colors
    val store = rememberProfileStore(profile)
    val context = LocalContext.current.applicationContext
    val messages = LocalOwners.current.messages
    val accounts by store.vkAccounts.collectAsStateWithLifecycle(initialValue = null)
    val selected by store.vkSelectedAccount.collectAsStateWithLifecycle(initialValue = "")
    var picked by rememberSaveable { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    var waits by remember { mutableStateOf(false) }
    val list = accounts ?: return
    if (list.isEmpty()) {
        LaunchedEffect(Unit) { close() }
        return
    }
    val chosen = picked ?: list.firstOrNull { it.key != selected }?.key ?: list.first().key
    Sheet(onDismiss = close, title = stringResource(R.string.server_move_title), subtitle = stringResource(R.string.server_move_sub), messages = messages) {
        Text(stringResource(R.string.server_move_line), style = Type.sub, color = colors.muted)
        AccountPickList(list, chosen, selected) { picked = it }
        if (chosen == selected) Text(stringResource(R.string.server_move_selected_warn), style = Type.sub, color = colors.warn)
        ServerAccounts.states[profile]?.line?.let { Text(it, style = Type.sub, color = colors.danger) }
        // the account leaves the phone: a tunnel on it would go on sharing its session with the server (Q26), so the move
        // waits for the stop, as a deletion does (vkDeleteWaits)
        if (waits) Text(stringResource(R.string.server_move_running), style = Type.sub, color = colors.danger)
        Hairline()
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End), verticalAlignment = Alignment.CenterVertically) {
            TextBtn(stringResource(R.string.action_cancel), close)
            Btn(
                stringResource(R.string.server_move_action),
                {
                    if (vkDeleteWaits()) {
                        waits = true
                    } else if (!busy) {
                        waits = false
                        busy = true
                        TunnelManager.scope.launch(Dispatchers.Main) {
                            val moved = ServerAccounts.move(store, profile, chosen, context)
                            busy = false
                            if (moved) {
                                messages.show(context.getString(R.string.server_account_moved))
                                close()
                            }
                        }
                    }
                },
                kind = BtnKind.Primary, modifier = Modifier.widthIn(min = 140.dp), enabled = !busy,
            )
        }
    }
}

/** «Убрать аккаунт VK с сервера?» (the canvas, out/owner.png): what goes and what stays, then «Убрать». */
@Composable
internal fun ServerVkRemoveDialog(profileArg: String, close: () -> Unit) {
    val profile = profileArg.toIntOrNull()
    if (profile == null) {
        LaunchedEffect(Unit) { close() }
        return
    }
    val store = rememberProfileStore(profile)
    val context = LocalContext.current.applicationContext
    val messages = LocalOwners.current.messages
    DialogFrame(
        title = stringResource(R.string.server_remove_title), onDismiss = close,
        actions = {
            TextBtn(stringResource(R.string.action_cancel), close)
            Btn(
                stringResource(R.string.server_remove_action),
                {
                    close()
                    TunnelManager.scope.launch(Dispatchers.Main) {
                        if (ServerAccounts.remove(store, profile, context)) messages.show(context.getString(R.string.server_account_removed))
                    }
                },
                kind = BtnKind.Danger, modifier = Modifier.widthIn(min = 140.dp),
            )
        },
    ) {
        Facts(
            listOf(
                FactKind.Gone to stringResource(R.string.server_remove_gone),
                FactKind.Kept to stringResource(R.string.server_remove_kept),
                FactKind.Info to stringResource(R.string.server_remove_info),
            ),
        )
    }
}

/** The phone's accounts to pick one of: the picked one tinted (Cell); the phone's selected one says so. */
@Composable
private fun AccountPickList(list: List<VkAccounts.Entry>, chosen: String, selected: String, pick: (String) -> Unit) {
    Card(flush = true) {
        list.forEachIndexed { index, entry ->
            Cell(
                title = stringResource(R.string.vk_account_n, index + 1),
                sub = when {
                    entry.key == selected && entry.userId.isNotEmpty() -> stringResource(R.string.server_move_selected, entry.userId)
                    entry.userId.isNotEmpty() -> stringResource(R.string.server_move_id, entry.userId)
                    else -> stringResource(R.string.vk_account_pasted)
                },
                selected = entry.key == chosen, divided = index > 0,
                onClick = { pick(entry.key) },
            )
        }
    }
}

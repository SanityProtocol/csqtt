package com.csqtt.client.ui.tunnel

import android.graphics.Outline
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.view.WindowManager
import android.widget.FrameLayout
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.produceState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.csqtt.client.R
import com.csqtt.client.RunKeeps
import com.csqtt.client.RunKey
import com.csqtt.client.TunnelManager
import com.csqtt.client.VkAuthPhase
import com.csqtt.client.VkAuthSession
import com.csqtt.client.VkSignedIn
import com.csqtt.client.SettingsStore
import com.csqtt.client.VkAccess
import com.csqtt.client.VkAuthWebViewManager
import com.csqtt.client.VkHashValidationCodec
import com.csqtt.client.VkHashValidationStatus
import com.csqtt.client.VkTokenParse
import com.csqtt.client.noticeTime
import com.csqtt.client.ui.components.Btn
import com.csqtt.client.ui.components.BtnKind
import com.csqtt.client.ui.components.Card
import com.csqtt.client.ui.components.Cell
import com.csqtt.client.ui.components.Chip
import com.csqtt.client.ui.components.ChipKind
import com.csqtt.client.ui.components.DialogFrame
import com.csqtt.client.ui.components.Field
import com.csqtt.client.ui.components.IconBtn
import com.csqtt.client.ui.components.NowLine
import com.csqtt.client.ui.components.Sheet
import com.csqtt.client.ui.components.TextBtn
import com.csqtt.client.ui.design.Csq
import com.csqtt.client.ui.design.Icons
import com.csqtt.client.ui.design.Shape
import com.csqtt.client.ui.design.Type
import com.csqtt.client.ui.profiles.copiedText
import com.csqtt.client.ui.shell.LocalNav
import com.csqtt.client.ui.shell.LocalOwners
import com.csqtt.client.ui.shell.LocalRun
import com.csqtt.client.ui.shell.Routes
import com.csqtt.client.ui.shell.SecretDrafts
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import com.csqtt.client.ui.profiles.restoreRemoved
import kotlinx.coroutines.launch

private fun tokenDraftKey(profile: Int) = "vk:$profile:token"

/** Whether a deletion waits for the tunnel to stop, as the tunnel stands now ([RunKeeps.deletionWaits]). */
internal fun vkDeleteWaits(): Boolean = RunKeeps.deletionWaits(
    running = TunnelManager.running.value, starting = TunnelManager.starting.value,
    paused = TunnelManager.autoPausedForWifi.value, stopping = TunnelManager.stopping.value,
)

/**
 * The field a token is pasted into, in «Аккаунты VK» and in «Токен VK» ([label] is each sheet's own): a permanent
 * token, or the address the sign-in ends on (M-82, D30). A token that reads is stored at once — its account is in the
 * phone's list and is the selected one from there — and [taken] is told.
 */
@Composable
private fun TokenField(profile: Int, store: SettingsStore, label: String, taken: () -> Unit = {}) {
    val colors = Csq.colors
    val messages = LocalOwners.current.messages
    val context = LocalContext.current.applicationContext
    val key = tokenDraftKey(profile)
    val typed = SecretDrafts[key]
    var tokenError by rememberSaveable { mutableStateOf<String?>(null) }
    val badToken = stringResource(R.string.vk_token_bad)
    val expiringToken = stringResource(R.string.vk_token_expiring)

    fun useToken(text: String) {
        val parsed = VkTokenParse.parse(text)
        when {
            parsed == null -> tokenError = badToken
            // D30: an expiring token would stop working within a day, mid-use
            parsed.expiresIn > 0L -> tokenError = expiringToken
            else -> TunnelManager.scope.launch(Dispatchers.Main) {
                // one account, one place (Q26): a token that names an account a server of this phone holds is refused
                val refusal = phoneAccountRefusal(store, parsed.userId, context)
                if (refusal != null) {
                    tokenError = refusal
                    return@launch
                }
                tokenError = null
                PhoneAccountRefusal.line = null
                SecretDrafts.clear(key)
                store.saveVkAccessToken(parsed.token, parsed.userId, 0L)
                messages.show(context.getString(R.string.vk_token_saved))
                taken()
            }
        }
    }

    Field(
        label, typed,
        {
            SecretDrafts[key] = it.trim()
            tokenError = null
        },
        placeholder = stringResource(R.string.vk_token_placeholder), mono = true, error = tokenError,
        hint = stringResource(R.string.vk_token_hint).takeIf { tokenError == null },
        trailing = {
            // a paste is the whole token at once: taken there and then
            IconBtn(Icons.clipboard, stringResource(R.string.action_paste), { useToken(copiedText(context)) }, small = true, tint = colors.muted)
        },
    )
    if (typed.isNotEmpty()) Btn(stringResource(R.string.vk_token_use), { useToken(typed) }, kind = BtnKind.Tonal, modifier = Modifier.fillMaxWidth())
}

/** A sheet's last line: «Готово», which only closes — what is done in the sheet is done at once. */
@Composable
internal fun DoneRow(leave: () -> Unit) {
    Hairline()
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
        Btn(stringResource(R.string.action_done), leave, kind = BtnKind.Primary, modifier = Modifier.widthIn(min = 140.dp))
    }
}

/**
 * The question before the first VK sign-in or pasted token (card p3-vk-account-entry; the operator, 2026-12-03: «At first
 * VK sign-in»; the canvas, «Вход в VK»): both ways of «Звонки VK» act as the user's account, so the risk is said once for
 * the app, before the account is first given. [content] follows the answer: «Продолжить» keeps it ([SettingsStore.
 * autoJsRiskAcknowledged], the app's one key), «Отмена» closes. Nothing is drawn until the store has answered.
 */
@Composable
private fun AfterRiskQuestion(store: SettingsStore, close: () -> Unit, content: @Composable () -> Unit) {
    val acknowledged by store.autoJsRiskAcknowledged.collectAsStateWithLifecycle(initialValue = null)
    when (acknowledged) {
        null -> Unit
        true -> content()
        false -> DialogFrame(
            title = stringResource(R.string.risk_sign_in_title), onDismiss = close, dismissOnOutside = false,
            actions = {
                TextBtn(stringResource(R.string.action_cancel), close)
                Btn(
                    stringResource(R.string.action_continue),
                    { TunnelManager.scope.launch { store.saveAutoJsRiskAcknowledged(true) } },
                    kind = BtnKind.Primary, modifier = Modifier.widthIn(min = 140.dp),
                )
            },
        ) {
            Text(stringResource(R.string.risk_sign_in), style = Type.fact, color = Csq.colors.text)
        }
    }
}

/**
 * «Токен VK» (the canvas, F-VkToken; card p3-vk-phone-account, the operator, 2026-12-01: «If I click on token - only
 * display token»): what «Токен» beside «Войти в VK» opens — the token's field alone. The phone holds no account
 * there, so there is no list; the sign-in is the button behind the sheet. A token taken closes it: the form then shows
 * the account's row.
 */
@Composable
internal fun VkTokenSheet(profileArg: String, close: () -> Unit) {
    val profile = profileArg.toIntOrNull()
    if (profile == null) {
        LaunchedEffect(Unit) { close() }
        return
    }
    val store = rememberProfileStore(profile)
    // a token being typed is dropped when the sheet is left, not when the screen is made again under it
    val leave = {
        SecretDrafts.clear(tokenDraftKey(profile))
        close()
    }
    val messages = LocalOwners.current.messages
    AfterRiskQuestion(store, leave) {
        Sheet(onDismiss = leave, title = stringResource(R.string.vk_token_title), subtitle = stringResource(R.string.vk_accounts_sub), messages = messages) {
            TokenField(profile, store, stringResource(R.string.vk_token_field_alone), taken = leave)
            DoneRow(leave)
        }
    }
}

/**
 * «Аккаунты VK» (the canvas, F-VkAccounts, F-VkAccountsRefused; M-79, D30): the VK accounts of this phone, the one
 * selected — for every connection (card p3-vk-phone-account) — and the ways to another: a sign-in, or a permanent token
 * pasted by hand. What is done here is done at once: «Готово» only closes. An account VK refused stays in the list, its
 * line in red with when; none is selected after it until the user picks one, and it may be picked again. With the
 * tunnel on — for whichever profile: the account is every connection's — the run keeps the account it started with
 * (RunKeeps), so another one taken here is for the next connection: the sheet says which account the tunnel is on now, under the list, and the bar on its foot
 * offers the reconnect (card p3-apply-bar). A deletion waits for the stop of a tunnel on any profile
 * ([vkDeleteWaits]) and takes the account from the phone (card p3-vk-refusal-codes); the last one deleted, the sheet
 * has nothing left to show and closes — the form behind it offers the sign-in and the token.
 */
@Composable
internal fun VkAccountsSheet(profileArg: String, close: () -> Unit) {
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
    // null until the store has answered: «нет аккаунтов» is not said of accounts not yet read (§4.2 rule 3)
    val storedAccounts by store.vkAccounts.collectAsStateWithLifecycle(initialValue = null)
    val storedSelected by store.vkSelectedAccount.collectAsStateWithLifecycle(initialValue = null)
    // the account the run is on, while it is not the selected one: null when nothing of it waits. The account is the
    // phone's, so a tunnel on any profile is the one it waits for
    val runAccount = LocalRun.current?.takeIf { RunKey.ACCOUNT in it.keys }?.uses
    // the account asked to be deleted, until the question is answered: its key in the list
    var deleting by rememberSaveable { mutableStateOf<String?>(null) }
    // card p3-dion-account (§20.13 O4, D46): an own server's account is the list's second section, named for its scope
    // (card p3-create-swg: a server made on swgPanel is the phone's own too — its account goes through the panel)
    val hasPanel by produceState<Boolean?>(null, profile) { value = store.serverPanelWithCert(profile) != null || store.swgRefs()[profile] != null }
    val serverName by produceState("", profile) { value = store.profileEntries.first().firstOrNull { it.index == profile }?.name.orEmpty() }
    val own = hasPanel == true
    // opened before «Туннель» read the panel (from «Главная»'s stop): the sheet reads it itself (the review's F8)
    LaunchedEffect(own) { if (own && ServerAccounts.states[profile] == null) ServerAccounts.refresh(store, profile, context) }
    // a token being typed is dropped when the sheet is left, not when the screen is made again under it
    val leave = {
        SecretDrafts.clear(tokenDraftKey(profile))
        close()
    }

    /** Whether an account may be deleted now; says why not. */
    fun mayDelete(): Boolean = !vkDeleteWaits().also { waits -> if (waits) messages.show(context.getString(R.string.vk_delete_running)) }

    // The sheet is made at once and its content when the store has answered: a sheet made later than the sign-in opened
    // over it would lie over that sign-in once the screen is made again (windows stack in the order they are made).
    // The two answers are read here and handed in
    val accountsNow = storedAccounts
    val selectedNow = storedSelected
    Sheet(
        onDismiss = leave, title = stringResource(R.string.vk_accounts_title),
        subtitle = if (own) null else stringResource(R.string.vk_accounts_sub), messages = messages,
    ) {
        val accounts = accountsNow ?: return@Sheet
        val selectedKey = selectedNow ?: return@Sheet
        if (own) {
            Text(
                stringResource(R.string.accounts_phone_section), style = Type.section, color = colors.muted,
                modifier = Modifier.padding(start = 4.dp, top = 2.dp).semantics { heading() },
            )
        }
        if (accounts.isEmpty()) {
            Text(stringResource(R.string.vk_accounts_none), style = Type.fact, color = colors.muted)
        } else {
            Card(flush = true) {
                accounts.forEachIndexed { index, account ->
                    val name = stringResource(R.string.vk_account_n, index + 1)
                    // The chosen account is the tinted row, with no mark before it and no word after it (the operator,
                    // 2026-11-28: «just row selection with no first part», and of «выбран»: «only one account is
                    // allowed to be selected, so if the row is selected - why do we need that word»). The rows say
                    // «selected» to TalkBack as the choices they are (Cell)
                    val selected = account.key == selectedKey
                    Cell(
                        title = name,
                        // how the account came, after its id (the operator, 2026-12-03: «через вход, через токен, с
                        // сервера»); one VK refused says so in its place, with when (the row turns red); a token pasted
                        // with no address around it names no id
                        sub = when {
                            account.refusedAt > 0L && account.userId.isEmpty() ->
                                stringResource(R.string.vk_account_refused, noticeTime(account.refusedAt))
                            account.refusedAt > 0L -> stringResource(R.string.vk_account_refused_id, account.userId, noticeTime(account.refusedAt))
                            account.userId.isEmpty() -> stringResource(R.string.vk_account_pasted)
                            account.signedIn -> stringResource(R.string.vk_account_signed_in, account.userId)
                            else -> stringResource(R.string.vk_account_token, account.userId)
                        },
                        subColor = colors.danger.takeIf { account.refusedAt > 0L },
                        selected = selected, divided = index > 0,
                        onClick = {
                            if (!selected) {
                                TunnelManager.scope.launch(Dispatchers.Main) {
                                    if (!store.selectVkAccount(account.key)) messages.show(context.getString(R.string.vk_account_unreadable))
                                }
                            }
                        },
                        trailing = {
                            IconBtn(
                                Icons.trash, stringResource(R.string.vk_account_delete, name), { if (mayDelete()) deleting = account.key },
                                small = true, tint = colors.muted,
                            )
                        },
                    )
                }
            }
        }
        // the tunnel keeps the account it started with: which one that is, while another is selected
        runAccount?.let { used ->
            val listed = accounts.indexOfFirst { it.key == used.accountId }
            NowLine(
                when {
                    listed < 0 -> runAccountName(used)
                    accounts[listed].userId.isEmpty() -> stringResource(R.string.vk_account_n, listed + 1)
                    else -> stringResource(R.string.now_account_n, listed + 1, accounts[listed].userId)
                },
            )
        }
        Btn(
            stringResource(if (accounts.isEmpty()) R.string.vk_sign_in_first else R.string.vk_sign_in_other),
            { openVkSignIn(nav, profile) },
            modifier = Modifier.fillMaxWidth(), icon = Icons.user,
            kind = if (selectedKey.isEmpty()) BtnKind.Primary else BtnKind.Plain,
        )
        TokenField(profile, store, stringResource(R.string.vk_token_field))
        if (own) {
            Text(
                stringResource(R.string.accounts_server_section, serverName), style = Type.section, color = colors.muted,
                modifier = Modifier.padding(start = 4.dp, top = 2.dp).semantics { heading() },
            )
            Card { ServerVkBlock(profile) }
            Text(stringResource(R.string.accounts_vk_one_place), style = Type.sub, color = colors.muted)
        }
        DoneRow(leave)
    }

    deleting?.let { key ->
        DialogFrame(
            title = stringResource(R.string.vk_delete_title), onDismiss = { deleting = null },
            actions = {
                TextBtn(stringResource(R.string.action_cancel), { deleting = null })
                Btn(
                    stringResource(R.string.action_delete),
                    {
                        deleting = null
                        // asked again: the tunnel may have been started while the question was open
                        if (mayDelete()) {
                            // the selected account goes with its VK session in the app, so that the next sign-in does
                            // not quietly bring the same account back
                            if (key == storedSelected) VkAuthWebViewManager.clearVkSessionCookies()
                            // the last account of the list: the sheet has nothing left to show, and the form behind it
                            // offers the sign-in and the token
                            val last = storedAccounts?.singleOrNull()?.key == key
                            TunnelManager.scope.launch(Dispatchers.Main) {
                                val removed = store.removeVkAccount(key)
                                // «Вернуть» (the operator, 2026-11-29): the account comes back to the list, selected
                                // again when it was. The app's own VK session is not brought back: the token is what a
                                // tunnel uses
                                messages.show(context.getString(R.string.vk_account_removed), context.getString(R.string.action_restore)) {
                                    restoreRemoved(context, store, messages, removed)
                                }
                                if (last) leave()
                            }
                        }
                    },
                    kind = BtnKind.Destroy,
                )
            },
        ) {
            Text(stringResource(R.string.vk_delete_text), style = Type.fact, color = colors.text)
        }
    }
}

/**
 * What a sign-in that is through stores (plan VK-ACCOUNT-ENTRY §3.2): the account's cookies and the web token minted
 * with them, for the phone — its account is the selected one of every connection. The profile's way is not touched.
 */
internal suspend fun storeSignIn(store: SettingsStore, signedIn: VkSignedIn) {
    store.saveVkCookieAccount(signedIn.cookies, signedIn.minted)
}

/**
 * A sign-in's end (card p3-vk-server-calls, Q26): FOR the server ([forServer]), its cookies — with what the mint rotated —
 * go to [profile]'s server, and the page's VK cookies are cleared after (D2); for the phone, the account is stored unless a
 * server of this phone holds it. The message to show, or null.
 */
internal suspend fun finishSignIn(store: SettingsStore, profile: Int, forServer: Boolean, signedIn: VkSignedIn, context: android.content.Context): String? {
    if (forServer) {
        val cookies = com.csqtt.client.VkWebToken.merge(signedIn.cookies, signedIn.minted.setCookies)
        val given = ServerAccounts.give(store, profile, cookies, "", signedIn.minted.userId, ServerAccounts.VIA_SIGN_IN, context)
        com.csqtt.client.VkAuthWebViewManager.clearVkSessionCookies()
        return if (given) context.getString(R.string.server_account_given) else ServerAccounts.states[profile]?.line
    }
    // said where the sign-in was asked for, and as a message: with accounts on the phone the line has no place on the form
    phoneAccountRefusal(store, signedIn.minted.userId, context)?.let {
        PhoneAccountRefusal.line = it
        com.csqtt.client.VkAuthWebViewManager.clearVkSessionCookies()
        return it
    }
    PhoneAccountRefusal.line = null
    storeSignIn(store, signedIn)
    return context.getString(R.string.vk_token_saved)
}

/**
 * The sign-in to VK (the canvas, F-VkSignIn), in a window of its own: VK's page needs the height and the keyboard. It
 * is a route of the shell, so it is still there after the screen was made again (U4); the page then starts over, with
 * VK's own session kept in its cookies. What it ends on — the account's cookies and the web token minted with them — is
 * stored for the phone. The first sign-in of the app is asked about before it ([AfterRiskQuestion]).
 */
@Composable
internal fun VkSignInDialog(profileArg: String, close: () -> Unit) {
    val profile = Routes.vkSignInArg(profileArg)
    if (profile == null) {
        LaunchedEffect(Unit) { close() }
        return
    }
    val store = rememberProfileStore(profile)
    val forServer = Routes.vkSignInIsForServer(profileArg)
    AfterRiskQuestion(store, close) { VkSignInPage(store, profile, forServer, close) }
}

@Composable
private fun VkSignInPage(store: SettingsStore, profile: Int, forServer: Boolean, close: () -> Unit) {
    val colors = Csq.colors
    val context = LocalContext.current
    val app = context.applicationContext
    val messages = LocalOwners.current.messages
    val lifecycleOwner = LocalLifecycleOwner.current
    var ready by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var phase by remember { mutableStateOf(VkAuthPhase.LOGIN) }

    val webView = remember { VkAuthWebViewManager.acquire(context) }
    val session = remember {
        VkAuthSession(
            onUiReady = { ready = true },
            onToken = { signedIn: VkSignedIn ->
                close()
                // on the app's scope: the account is stored whatever becomes of the window. Under a running tunnel it is
                // for the next connection: the run keeps the account it started with, and the bar says what waits
                TunnelManager.scope.launch(Dispatchers.Main) {
                    finishSignIn(store, profile, forServer, signedIn, app)?.let { messages.show(it) }
                }
            },
            onError = { error = it },
            onPhaseChange = { phase = it },
        )
    }
    DisposableEffect(session, webView, lifecycleOwner) {
        session.attach(webView)
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_STOP -> session.pause()
                Lifecycle.Event.ON_START -> session.resume()
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            session.stop()
            VkAuthWebViewManager.release(webView)
            // a sign-in FOR the server leaves no VK session on the phone, ended or left half-way (D2; the review's F19)
            if (forServer) VkAuthWebViewManager.clearVkSessionCookies()
        }
    }
    val pageAlpha by animateFloatAsState(if (ready && error == null) 1f else 0f, label = "vk-page")

    Dialog(onDismissRequest = close, properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
        val view = LocalView.current
        val window = (view.parent as? DialogWindowProvider)?.window
        val dim = colors.scrim.alpha
        SideEffect { window?.setDimAmount(dim) }
        // the page's fields stay above the keyboard
        DisposableEffect(window) {
            val before = window?.attributes?.softInputMode
            window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
            onDispose { if (before != null) window.setSoftInputMode(before) }
        }
        Box(Modifier.fillMaxSize().systemBarsPadding().imePadding().padding(16.dp), contentAlignment = Alignment.Center) {
            Column(
                Modifier.widthIn(max = 480.dp).fillMaxSize().clip(Shape.dialog).background(colors.surface).border(1.dp, colors.line, Shape.dialog)
                    .padding(start = 18.dp, end = 18.dp, top = 14.dp, bottom = 12.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        stringResource(if (phase == VkAuthPhase.TOKEN) R.string.vk_sign_in_token else R.string.vk_sign_in_title),
                        style = Type.dialogTitle, color = colors.text, modifier = Modifier.weight(1f).semantics { heading() },
                    )
                    IconBtn(Icons.close, stringResource(R.string.action_close), close, small = true)
                }
                if (phase == VkAuthPhase.LOGIN) Text(stringResource(R.string.vk_sign_in_note), style = Type.sub, color = colors.muted)
                Box(Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.Center) {
                    AndroidView(
                        factory = { ctx ->
                            FrameLayout(ctx).apply {
                                isFocusable = false
                                isFocusableInTouchMode = false
                                descendantFocusability = ViewGroup.FOCUS_AFTER_DESCENDANTS
                                val radius = 16f * ctx.resources.displayMetrics.density
                                outlineProvider = object : ViewOutlineProvider() {
                                    override fun getOutline(view: View, outline: Outline) = outline.setRoundRect(0, 0, view.width, view.height, radius)
                                }
                                clipToOutline = true
                                addView(webView, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
                                post { webView.requestFocus() }
                            }
                        },
                        modifier = Modifier.fillMaxSize().alpha(pageAlpha),
                    )
                    if (!ready && error == null) CircularProgressIndicator(color = colors.accent)
                    error?.let { message ->
                        Column(Modifier.padding(16.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(12.dp)) {
                            Text(message, style = Type.body, color = colors.danger, textAlign = TextAlign.Center)
                            Btn(stringResource(R.string.action_close), close, kind = BtnKind.Primary)
                        }
                    }
                }
            }
        }
    }
}

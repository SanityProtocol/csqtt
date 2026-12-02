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
import com.csqtt.client.PanelApi
import com.csqtt.client.R
import com.csqtt.client.RunKeeps
import com.csqtt.client.RunKey
import com.csqtt.client.TunnelManager
import com.csqtt.client.VkAuthPayload
import com.csqtt.client.VkAuthPhase
import com.csqtt.client.VkAuthSession
import com.csqtt.client.SettingsStore
import com.csqtt.client.VkAccess
import com.csqtt.client.VkAuthWebViewManager
import com.csqtt.client.VkHashValidationCodec
import com.csqtt.client.VkHashValidationStatus
import com.csqtt.client.VkPoolHandOver
import com.csqtt.client.VkPoolState
import com.csqtt.client.VkTokenParse
import com.csqtt.client.handOverNoticeLine
import com.csqtt.client.handOverNoticeText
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
import kotlinx.coroutines.flow.map
import com.csqtt.client.ui.profiles.restoreRemoved
import kotlinx.coroutines.launch

private fun tokenDraftKey(profile: Int) = "vk:$profile:token"

/** The pool as read from the store: null inside means the profile's run uses none; no [PoolRead] yet, not read yet. */
internal data class PoolRead(val pool: VkPoolState?)

/** Whether a deletion waits for the tunnel to stop, as the tunnel stands now ([RunKeeps.deletionWaits]). */
internal fun vkDeleteWaits(): Boolean = RunKeeps.deletionWaits(
    running = TunnelManager.running.value, starting = TunnelManager.starting.value,
    paused = TunnelManager.autoPausedForWifi.value, stopping = TunnelManager.stopping.value,
)

/** The square at the head of a row of the pool's calls. An account's row has none: its choice is the row's own tint. */
@Composable
private fun RowMark(content: @Composable () -> Unit) {
    Box(Modifier.size(32.dp).background(Csq.colors.raised, RoundedCornerShape(10.dp)), contentAlignment = Alignment.Center) { content() }
}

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
            else -> {
                tokenError = null
                SecretDrafts.clear(key)
                TunnelManager.scope.launch(Dispatchers.Main) {
                    store.saveVkAccessToken(parsed.token, parsed.userId, 0L)
                    messages.show(context.getString(R.string.vk_token_saved))
                }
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
private fun DoneRow(leave: () -> Unit) {
    Hairline()
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
        Btn(stringResource(R.string.action_done), leave, kind = BtnKind.Primary, modifier = Modifier.widthIn(min = 140.dp))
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
    Sheet(
        onDismiss = leave, title = stringResource(R.string.vk_token_title), subtitle = stringResource(R.string.vk_accounts_sub),
        messages = LocalOwners.current.messages,
    ) {
        TokenField(profile, store, stringResource(R.string.vk_token_field_alone), taken = leave)
        DoneRow(leave)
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
        onDismiss = leave, title = stringResource(R.string.vk_accounts_title), subtitle = stringResource(R.string.vk_accounts_sub),
        messages = messages,
    ) {
        val accounts = accountsNow ?: return@Sheet
        val selectedKey = selectedNow ?: return@Sheet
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
                        // an account VK refused says so in place of its token's kind, with when (the row turns red);
                        // a token pasted with no address around it names no id
                        sub = when {
                            account.refusedAt > 0L && account.userId.isEmpty() ->
                                stringResource(R.string.vk_account_refused, noticeTime(account.refusedAt))
                            account.refusedAt > 0L -> stringResource(R.string.vk_account_refused_id, account.userId, noticeTime(account.refusedAt))
                            account.userId.isEmpty() -> stringResource(R.string.vk_account_pasted)
                            else -> stringResource(R.string.vk_account_id, account.userId)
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
 * What a sign-in that is through stores: the account's token, for the phone — its account is the selected one of every
 * connection — and, asked for where no way of [store]'s profile had calls to connect with ([thenApi]: a link's note),
 * «Через API» for that profile, so that the account just signed in to makes the calls. Never «В обход API»: that way is asked about before it is taken.
 */
internal suspend fun storeSignIn(store: SettingsStore, payload: VkAuthPayload, thenApi: Boolean) {
    store.saveVkAccessToken(payload.token, payload.userId, payload.expiresIn)
    if (thenApi) store.saveVkAccess(VkAccess.Api)
}

/**
 * The sign-in to VK (the canvas, F-VkSignIn), in a window of its own: VK's page needs the height and the keyboard. It
 * is a route of the shell, so it is still there after the screen was made again (U4); the page then starts over, with
 * VK's own session kept in its cookies. The token it ends on is stored for the phone — and, opened from a link's note
 * that says no way has calls to connect with (the argument's second part, Routes.THEN_API), the profile it was opened
 * for is then put on «Через API»: the account just signed in to makes its calls.
 */
@Composable
internal fun VkSignInDialog(profileArg: String, close: () -> Unit) {
    val (profile, thenApi) = Routes.vkSignInArg(profileArg)
    if (profile == null) {
        LaunchedEffect(Unit) { close() }
        return
    }
    val colors = Csq.colors
    val context = LocalContext.current
    val app = context.applicationContext
    val messages = LocalOwners.current.messages
    val lifecycleOwner = LocalLifecycleOwner.current
    val store = rememberProfileStore(profile)
    var ready by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var phase by remember { mutableStateOf(VkAuthPhase.LOGIN) }

    val webView = remember { VkAuthWebViewManager.acquire(context) }
    val session = remember {
        VkAuthSession(
            onUiReady = { ready = true },
            onToken = { payload: VkAuthPayload ->
                close()
                // on the app's scope: the token VK gave is stored whatever becomes of the window
                TunnelManager.scope.launch(Dispatchers.Main) {
                    // only a permanent token reaches here (M-82 / D30: an expiring one is refused at sign-in). Under a
                    // running tunnel it is stored for the next connection: the run keeps the account it started with,
                    // and the bar says what waits
                    storeSignIn(store, payload, thenApi)
                    messages.show(app.getString(R.string.vk_token_saved))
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

/**
 * The mark before the line of the pool's hand-over ([ok]: how the last one went, null while there was none): the plain
 * check once the server took the hashes, the alert when it did not, and «i» while nothing was sent — a check beside
 * «ещё ничего не передано» would say it was. The circled check that stood here is gone from the app (the operator,
 * 2026-12-02: «Don't use this icon anywhere … This one is a Sberbank icon», «Просто галочка без круга», «А: серый «i»»).
 */
internal fun handOverMark(ok: Boolean?): ImageVector = when (ok) {
    true -> Icons.check
    false -> Icons.alert
    null -> Icons.info
}

/**
 * «Пул звонков VK» (the canvas, F-VkPool; D6): the calls the owner's account keeps for its server's participants, what
 * the server's panel last took, and the two things to do with them. The pool fills itself at every connect: this sheet
 * shows it, and does the same on demand.
 */
@Composable
internal fun VkPoolSheet(profileArg: String, close: () -> Unit) {
    val profile = profileArg.toIntOrNull()
    if (profile == null) {
        LaunchedEffect(Unit) { close() }
        return
    }
    val colors = Csq.colors
    val messages = LocalOwners.current.messages
    val context = LocalContext.current.applicationContext
    val store = rememberProfileStore(profile)
    // read here and handed to the sheet's content, which is made at once (see VkAccountsSheet). The pool comes wrapped,
    // so that «пулом не пользуется» is not said of a pool not yet read
    val read by remember(store) { store.vkPoolState.map { PoolRead(it) } }.collectAsStateWithLifecycle(initialValue = null)
    val storedToken by store.vkAccessToken.collectAsStateWithLifecycle(initialValue = "")
    val storedAccounts by store.vkAccounts.collectAsStateWithLifecycle(initialValue = emptyList())
    val accountsHeld = storedAccounts.isNotEmpty()
    val resultsJson by store.vkHashCheckResults.collectAsStateWithLifecycle(initialValue = "{}")
    val results = remember(resultsJson) { VkHashValidationCodec.decode(resultsJson) }
    // above the screens: calls being made are shown as being made after the screen was made again too
    val working by VkPoolHandOver.working.collectAsStateWithLifecycle()
    val loaded = read
    val state = loaded?.pool
    val token = storedToken

    fun refresh(oneMore: Boolean) {
        val pool = state?.pool.orEmpty()
        when {
            // no account to make a call with: the phone holds none, or holds some and none is selected
            token.isBlank() -> messages.show(context.getString(if (accountsHeld) R.string.vk_pool_choose_account else R.string.vk_pool_no_token))
            oneMore && pool.size >= PanelApi.MAX_DEFAULT_HASHES ->
                messages.show(context.getString(R.string.vk_pool_full, PanelApi.MAX_DEFAULT_HASHES))
            else -> {
                val dead = pool.filterTo(HashSet()) { results[it] == VkHashValidationStatus.Invalid }
                // on the app's scope: calls being made are kept, and handed over, whatever becomes of the sheet
                TunnelManager.scope.launch(Dispatchers.Main) {
                    val done = runCatching { VkPoolHandOver.refresh(context, store, profile, dead, oneMore) }.getOrNull()
                    // what happened is said as it happened: a call that was asked for and not made is not answered
                    // with «переданы серверу»
                    val said = when {
                        done == null -> null
                        // a token VK calls dead or a blocked page — the account is kept, marked and unselected by
                        // now — an account VK asks to confirm: what VK said and what to do, as a stop says it
                        done.refusal != null -> done.refusal.cause
                        oneMore && done.made == 0 -> context.getString(R.string.vk_pool_none_made)
                        done.handOver != null -> handOverNoticeText(done.handOver.second)
                        else -> context.getString(R.string.vk_pool_none_made)
                    }
                    said?.let(messages::show)
                }
            }
        }
    }

    Sheet(onDismiss = close, title = stringResource(R.string.vk_pool_title), messages = messages) {
        val pool = state
        when {
            loaded == null -> Unit
            pool == null -> Text(stringResource(R.string.vk_pool_unused), style = Type.fact, color = colors.muted)
            else -> {
                if (pool.pool.isEmpty()) {
                    Text(stringResource(R.string.vk_pool_empty), style = Type.fact, color = colors.muted)
                } else {
                    Card(flush = true) {
                        pool.pool.forEachIndexed { index, hash ->
                            val dead = results[hash] == VkHashValidationStatus.Invalid
                            Cell(
                                // a call is named by the end of its hash: enough to tell two apart, not enough to join it
                                title = stringResource(R.string.vk_pool_call, index + 1, hash.takeLast(4)),
                                sub = stringResource(if (hash in pool.sent) R.string.vk_pool_sent else R.string.vk_pool_not_sent),
                                divided = index > 0,
                                leading = { RowMark { Icon(Icons.phone, contentDescription = null, modifier = Modifier.size(18.dp), tint = colors.muted) } },
                                trailing = {
                                    Chip(
                                        stringResource(if (dead) R.string.vk_pool_dead else R.string.vk_pool_live),
                                        kind = if (dead) ChipKind.Warn else ChipKind.Ok, small = true,
                                    )
                                },
                            )
                        }
                    }
                }
                val handOver = pool.handOver
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                    Icon(
                        handOverMark(handOver?.ok), contentDescription = null, modifier = Modifier.size(18.dp),
                        tint = when (handOver?.ok) {
                            true -> colors.ok
                            false -> colors.danger
                            null -> colors.faint
                        },
                    )
                    Text(
                        handOver?.let { remember(it) { handOverNoticeLine(it) } } ?: stringResource(R.string.vk_pool_never_sent),
                        style = Type.fact, color = colors.text, modifier = Modifier.weight(1f),
                    )
                }
                Text(stringResource(R.string.vk_pool_note), style = Type.sub, color = colors.muted)
                // of one height, whichever label takes two lines on a narrow screen
                Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Btn(
                        stringResource(R.string.vk_pool_create), { refresh(oneMore = true) },
                        modifier = Modifier.weight(1f).fillMaxHeight(), kind = BtnKind.Tonal, icon = Icons.plus, enabled = !working,
                    )
                    Btn(
                        stringResource(if (working) R.string.vk_pool_working else R.string.vk_pool_refresh), { refresh(oneMore = false) },
                        modifier = Modifier.weight(1f).fillMaxHeight(), icon = Icons.refresh, busy = working, enabled = !working,
                    )
                }
            }
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
            TextBtn(stringResource(R.string.action_close), close)
        }
    }
}

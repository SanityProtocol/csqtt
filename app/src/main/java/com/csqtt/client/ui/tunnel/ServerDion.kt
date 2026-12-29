package com.csqtt.client.ui.tunnel

import android.annotation.SuppressLint
import android.content.Context
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.csqtt.client.DionPageLog
import com.csqtt.client.DionSession
import com.csqtt.client.R
import com.csqtt.client.ServerDionAccount
import com.csqtt.client.ServerPanel
import com.csqtt.client.ServerVkAccount
import com.csqtt.client.SettingsStore
import com.csqtt.client.SubscriptionCertRecord
import com.csqtt.client.TunnelManager
import com.csqtt.client.dionKeep
import com.csqtt.client.ui.components.Btn
import com.csqtt.client.ui.components.BtnKind
import com.csqtt.client.ui.components.Card
import com.csqtt.client.ui.components.Cell
import com.csqtt.client.ui.components.DialogFrame
import com.csqtt.client.ui.components.FactKind
import com.csqtt.client.ui.components.Facts
import com.csqtt.client.ui.components.Field
import com.csqtt.client.ui.components.IconBtn
import com.csqtt.client.ui.components.PageWindow
import com.csqtt.client.ui.components.Sheet
import com.csqtt.client.ui.components.TextBtn
import com.csqtt.client.ui.design.Csq
import com.csqtt.client.ui.design.Icons
import com.csqtt.client.ui.design.Type
import com.csqtt.client.ui.profiles.copiedText
import com.csqtt.client.ui.shell.LocalNav
import com.csqtt.client.ui.shell.LocalOwners
import com.csqtt.client.ui.shell.Routes
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** What «Аккаунт Dion сервера» shows of [profile]'s server: its account as last read, and a line of the last act. */
internal data class ServerDionUi(
    val status: ServerDionAccount.Status? = null,
    /** The panel did not answer the last reading, and nothing is known from before: [line] says so. */
    val unreachable: Boolean = false,
    /** A refusal or a failure of the last act, said under the buttons (red). */
    val line: String? = null,
    /** A server on swgPanel (card p3-create-swg, Q2): nothing reads its account back; [swgGiven] a sign-in was given through the panel. */
    val swg: Boolean = false,
    val swgGiven: Boolean = false,
)

/**
 * «Аккаунт Dion сервера» (card p3-dion, plan CALL-PROVIDERS §17.4 A8; the operator's D29, D35 — `variants/dion/out/owner.png`):
 * the owner's server's Dion account, by profile, as its panel last said it, and what «Войти в Dion», «Вставить» and
 * «Убрать» do over the panel's API ([ServerDionAccount]). Kept here, beside the form: it survives the form being drawn again.
 */
internal object ServerDionAccounts {
    val states = mutableStateMapOf<Int, ServerDionUi>()
    val readings = PanelReadings()

    /** A move to [profile]'s server on its way: kept here, for its sheet can be closed and opened again meanwhile. */
    val moving = mutableStateMapOf<Int, Boolean>()

    private fun failure(context: Context, outcome: ServerDionAccount.Outcome): String = when (outcome) {
        is ServerDionAccount.Outcome.Refused -> context.getString(
            R.string.server_account_failed, outcome.message.ifBlank { context.getString(R.string.server_account_code, outcome.code) },
        )
        ServerDionAccount.Outcome.CertificateChanged -> context.getString(R.string.server_account_cert)
        ServerDionAccount.Outcome.PasswordNotAscii -> context.getString(R.string.server_account_password)
        is ServerDionAccount.Outcome.Failed -> context.getString(if (outcome.local) R.string.server_panel_local else R.string.server_account_unreachable)
        is ServerDionAccount.Outcome.Ok -> ""
    }

    private suspend fun take(store: SettingsStore, profile: Int, result: ServerDionAccount.Result, context: Context, keepRoom: Boolean): Boolean {
        store.recordServerPanelCert(profile, result.observed)
        return when (val outcome = result.outcome) {
            is ServerDionAccount.Outcome.Ok -> {
                // a give's or a removal's answer names no room: the last reading's stays
                val known = states[profile]?.status
                val status = if (keepRoom && known != null) outcome.status.copy(room = known.room, checked = known.checked) else outcome.status
                states[profile] = ServerDionUi(status)
                true
            }
            else -> {
                states[profile] = (states[profile] ?: ServerDionUi()).copy(
                    unreachable = outcome is ServerDionAccount.Outcome.Failed && states[profile]?.status == null,
                    line = failure(context, outcome),
                )
                false
            }
        }
    }

    private suspend fun swgServer(store: SettingsStore, profile: Int): Boolean =
        store.serverPanelWithCert(profile) == null && store.swgRefs()[profile] != null

    /** A swgPanel server's give or removal, through its panel (card p3-create-swg): true when the panel took it. */
    private suspend fun swgAct(store: SettingsStore, profile: Int, context: Context, cookies: String, remove: Boolean, move: Boolean = false): Boolean {
        val answer = (context.applicationContext as com.csqtt.client.CsqttApplication).owners.deploy.swgAccount(profile, "dion", cookies, "", remove)
        if (answer is com.csqtt.client.SwgAnswer.Ok) {
            states[profile] = ServerDionUi(swg = true, swgGiven = !remove)
            return true
        }
        val said = if (answer is com.csqtt.client.SwgAnswer.Refused) com.csqtt.client.SwgWords.refusal(answer) else com.csqtt.client.SwgWords.answer(answer, "")
        // no answer to a move: nothing reads the account back through the panel, so the owner looks there
        val line = if (move && answer is com.csqtt.client.SwgAnswer.Unreachable && !answer.unsent) context.getString(R.string.server_dion_move_unknown_swg, said) else said
        states[profile] = (states[profile] ?: ServerDionUi(swg = true)).copy(line = line)
        return false
    }

    /** [asked]: somebody opened the list. «Туннель» reads on its own too, and then signs in to nothing (item 45). */
    suspend fun refresh(store: SettingsStore, profile: Int, context: Context, asked: Boolean = true) {
        if (swgServer(store, profile)) {
            if (readings.another(profile, store.swgRefs()[profile] ?: return) || states[profile] == null) states[profile] = ServerDionUi(swg = true)
            return
        }
        val (panel, cert) = store.serverPanelWithCert(profile) ?: return
        if (readings.another(profile, panel)) states.remove(profile)
        if (!asked && panel.localOnly) return
        readings.read(profile, { withContext(Dispatchers.IO) { ServerDionAccount.status(panel, cert, overSsh = asked) } }) { result ->
            // what the list read over SSH stands: «Туннель» alone cannot ask that way
            if (!asked && result.outcome is ServerDionAccount.Outcome.Failed && states[profile]?.status != null) return@read
            take(store, profile, result, context, keepRoom = false)
        }
    }

    /** Gives the server its Dion account (the two cookies). True when the server took it. */
    suspend fun give(store: SettingsStore, profile: Int, cookies: String, context: Context): Boolean = readings.act(profile) {
        if (swgServer(store, profile)) return@act swgAct(store, profile, context, cookies, remove = false)
        val (panel, cert) = store.serverPanelWithCert(profile) ?: return@act false
        take(store, profile, withContext(Dispatchers.IO) { ServerDionAccount.give(panel, cert, cookies) }, context, keepRoom = true)
    }

    /**
     * «Перенести» (csqtt 2.6.1 item 4): the phone's account [key] goes to the server and leaves the phone once the server
     * said yes ([DionSession.move]). True when it moved; else its line says why. A tunnel on the account runs on: its room
     * is Dion's, and a run's streams are guests of it.
     */
    suspend fun move(store: SettingsStore, profile: Int, key: String, context: Context): Boolean {
        if (moving[profile] == true) return false
        moving[profile] = true
        // what an earlier act said is not this one's
        states[profile]?.let { states[profile] = it.copy(line = null) }
        val moved = try {
            readings.act(profile) {
                DionSession.move(store.dionKeep(), key) { cookies ->
                    withContext(Dispatchers.Main) { if (swgServer(store, profile)) swgAct(store, profile, context, cookies, remove = false, move = true) else moveToOwn(store, profile, cookies, context) }
                }
            }
        } finally {
            moving.remove(profile)
        }
        val line = when (moved) {
            DionSession.Moved.NoAnswer -> R.string.server_dion_move_no_dion
            DionSession.Moved.Ended -> R.string.server_dion_move_ended
            // the give said it
            DionSession.Moved.Done, DionSession.Moved.Kept -> null
        }
        if (line != null) states[profile] = (states[profile] ?: ServerDionUi(swg = swgServer(store, profile))).copy(line = context.getString(line))
        return moved == DionSession.Moved.Done
    }

    private suspend fun moveToOwn(store: SettingsStore, profile: Int, cookies: String, context: Context): Boolean {
        // the certificate read for each request: the first one's is recorded, and the next is held to it
        suspend fun ask(call: (ServerPanel, SubscriptionCertRecord?) -> ServerDionAccount.Result): ServerDionAccount.Result {
            val (panel, cert) = store.serverPanelWithCert(profile) ?: return ServerDionAccount.Result(ServerDionAccount.Outcome.Failed(""), null)
            return withContext(Dispatchers.IO) { call(panel, cert) }.also { store.recordServerPanelCert(profile, it.observed) }
        }
        val moved = ServerDionAccount.moved({ ask { panel, cert -> ServerDionAccount.status(panel, cert) } }, { ask { panel, cert -> ServerDionAccount.give(panel, cert, cookies) } })
        take(store, profile, moved.result, context, keepRoom = true)
        if (moved.unsure) states[profile] = (states[profile] ?: ServerDionUi()).copy(line = context.getString(R.string.server_dion_move_unknown))
        return moved.taken
    }

    suspend fun remove(store: SettingsStore, profile: Int, context: Context): Boolean = readings.act(profile) {
        if (swgServer(store, profile)) return@act swgAct(store, profile, context, "", remove = true)
        val (panel, cert) = store.serverPanelWithCert(profile) ?: return@act false
        take(store, profile, withContext(Dispatchers.IO) { ServerDionAccount.remove(panel, cert) }, context, keepRoom = true)
    }
}

/**
 * The server's Dion account, in «Аккаунты Dion»'s section «Сервер «…»» (card p3-dion-account, §20.13 O4, D46 —
 * accounts.png; before it under «Аккаунт VK сервера» on «Туннель»: D35, owner.png), as last read. The panel being asked, one
 * that did not answer and a server too old for Dion are said here, with no buttons (item 43: the section was missing).
 */
@Composable
internal fun ServerDionBlock(profile: Int) {
    val colors = Csq.colors
    val nav = LocalNav.current
    val ui = ServerDionAccounts.states[profile] ?: ServerDionUi()
    // a server on swgPanel (card p3-create-swg, Q2): what was given through the panel, never read back
    val status = if (ui.swg) ServerDionAccount.Status(if (ui.swgGiven) "given" else ServerVkAccount.STATE_NONE)
    // a server older than card p3-dion has no Dion account to take (the review's F8): no sign-in that cannot land
    else ui.status?.takeIf { it.known } ?: return ServerNotRead(
        when {
            ui.status != null -> stringResource(R.string.server_dion_too_old)
            ServerDionAccounts.readings.asking(profile) -> stringResource(R.string.server_account_asking)
            ui.unreachable -> ui.line
            else -> null
        },
        ui.line.takeUnless { ui.status != null || ui.unreachable || ServerDionAccounts.readings.asking(profile) },
    )
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Column(Modifier.weight(1f)) {
            Text(stringResource(R.string.accounts_server_account), style = Type.body, color = colors.text)
            val (line, tone) = when {
                ui.swg && ui.swgGiven -> stringResource(R.string.swg_dion_given) to colors.muted
                // nothing the phone knows of: what the server holds is the panel's to show (Q2; the verify's U12)
                ui.swg -> stringResource(R.string.swg_account_in_panel) to colors.muted
                status.held && !status.works -> stringResource(R.string.server_dion_broken) to colors.danger
                status.works && status.guests == com.csqtt.client.ServerVkAccount.GUESTS_CLOSED -> stringResource(R.string.server_dion_closed) to colors.warn
                status.works && !status.room -> stringResource(R.string.server_dion_no_room) to colors.muted
                status.works -> stringResource(R.string.server_dion_ok, checkedAgo(status.checked)) to colors.muted
                else -> stringResource(R.string.server_dion_none) to colors.muted
            }
            Text(line, style = Type.sub, color = tone)
        }
        if (status.held) IconBtn(Icons.trash, stringResource(R.string.server_dion_remove), { nav.open(Routes.serverDionRemove(profile)) }, small = true)
    }
    if (ui.swg && ui.swgGiven) Text(stringResource(R.string.swg_account_in_panel), style = Type.sub, color = colors.muted)
    else if (!status.works) {
        val paste = stringResource(R.string.server_dion_paste)
        val move = stringResource(R.string.server_account_move)
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            Btn(stringResource(R.string.server_dion_sign_in), { nav.open(Routes.dionSignIn(profile)) }, modifier = Modifier.weight(1f), icon = Icons.user, kind = BtnKind.Tonal)
            Btn("", { nav.open(Routes.serverDionPaste(profile)) }, modifier = Modifier.semantics { contentDescription = paste }, icon = Icons.clipboard, kind = BtnKind.Tonal)
            Btn("", { nav.open(Routes.serverDionMove(profile)) }, modifier = Modifier.semantics { contentDescription = move }, icon = Icons.phoneMove, kind = BtnKind.Tonal)
        }
    }
    ui.line?.let { Text(it, style = Type.sub, color = colors.danger) }
}

/** «Аккаунт сервера» with nothing to show of it: why, or what the panel said (red). */
@Composable
private fun ServerNotRead(why: String?, line: String?) {
    Column(Modifier.fillMaxWidth()) {
        Text(stringResource(R.string.accounts_server_account), style = Type.body, color = Csq.colors.text)
        why?.let { Text(it, style = Type.sub, color = Csq.colors.muted) }
        line?.let { Text(it, style = Type.sub, color = Csq.colors.danger) }
    }
}

@Composable
internal fun checkedAgo(at: Long): String {
    if (at <= 0L) return stringResource(R.string.server_dion_not_checked)
    val minutes = ((System.currentTimeMillis() / 1000 - at) / 60).coerceAtLeast(0)
    return when {
        minutes < 1 -> stringResource(R.string.server_dion_checked_now)
        minutes < 60 -> stringResource(R.string.server_dion_checked_min, minutes.toInt())
        else -> stringResource(R.string.server_dion_checked_h, (minutes / 60).toInt())
    }
}

/** The page's Dion cookies go: a sign-in FOR the server leaves no Dion session on the phone, sent or not (§2.3, A8). */
internal fun clearDionCookies() {
    val manager = CookieManager.getInstance()
    for (origin in DION_ORIGINS) {
        manager.getCookie(origin).orEmpty().split(';').map { it.trim().substringBefore('=') }.filter(String::isNotEmpty).distinct().forEach { name ->
            for (domain in listOf("", "; Domain=.dion.vc")) manager.setCookie(origin, "$name=; Max-Age=0; Path=/$domain")
        }
    }
    manager.flush()
}

private val DION_ORIGINS = listOf("https://dion.vc", "https://api.dion.vc", "https://auth.dion.vc")

/**
 * «Войти в Dion» FOR the owner's server (card p3-dion, A8; owner.png): Dion's own sign-in page in a web view; once its two
 * cookies are there they go to the server, and the page's Dion cookies are wiped whatever became of the send — on the
 * phone no Dion session stays in the page (plan §2.3). VBridge 3.29 signs in the same way (its DionLogin): a page, its two
 * cookies. Card p3-dion-account (A1): FOR the phone ([Routes.dionSignInIsForPhone]) the same page, the two cookies kept in
 * the phone's own Dion accounts (DionSession.signIn: the account, its room) instead of sent — and wiped from the page just
 * the same, so a later sign-in for a server starts from nothing (A5): the phone's session reaches a server by «Перенести» alone.
 */
@SuppressLint("SetJavaScriptEnabled")
@Composable
internal fun DionSignInDialog(profileArg: String, close: () -> Unit) {
    val forPhone = Routes.dionSignInIsForPhone(profileArg)
    val profile = profileArg.substringBefore('|').toIntOrNull()
    if (profile == null) {
        LaunchedEffect(Unit) { close() }
        return
    }
    val store = rememberProfileStore(profile)
    val context = LocalContext.current
    val app = context.applicationContext
    val messages = LocalOwners.current.messages
    var sent by remember { mutableStateOf(false) }
    // a page that cannot be shown — not loaded, Dion's HTTP error, its renderer gone — says why, with «Повторить», which
    // makes a new web view
    var attempt by remember { mutableIntStateOf(0) }
    var failed by remember { mutableStateOf<String?>(null) }
    val webView = remember(attempt) {
        clearDionCookies()
        failed = null
        WebView(context).apply {
            // as tall as its place, as the VK sign-in's and the captcha's web views are (card p3-dion-fit): Compose's
            // AndroidView leaves a view WRAP_CONTENT, and a web view sized to its content makes the page's CSS `100%` heights
            // 0 — Dion's page (html, body, #root { height: 100% }) then centred its form on a 0-px page, above the screen,
            // under `body { overflow: hidden }`: the black box of the operator's OnePlus (WebView 159; 134 did not do it)
            layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            webViewClient = DionPageClient { cause -> if (failed == null) failed = dionPageFailed(cause) }
            CookieManager.getInstance().setAcceptCookie(true)
            CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)
            loadUrl(DION_SIGN_IN)
        }
    }
    // the page's cookies, looked at every second: both there — the sign-in is done
    LaunchedEffect(webView) {
        while (!sent) {
            delay(1000)
            val manager = CookieManager.getInstance()
            val headers = DION_ORIGINS.map { manager.getCookie(it) }
            // the access JWT under either name: Dion's page sets vc-authentication-token now (D-M7, 2026-12-12; vc-access-token
            // until 2026-12-08) — a sign-in that waited for the old name never ended
            val access = headers.firstNotNullOfOrNull { ServerDionAccount.accessOf(it) }
            val refresh = headers.firstNotNullOfOrNull { ServerDionAccount.cookieValue(it, "vc-refresh-token") }
            val cookies = ServerDionAccount.cookiesOf(access, refresh) ?: continue
            sent = true
            clearDionCookies()
            close()
            TunnelManager.scope.launch(Dispatchers.Main) {
                if (forPhone && access != null && refresh != null) {
                    val done = DionSession.signIn(store.dionKeep(), access.trim(), refresh.trim())
                    messages.show(
                        app.getString(
                            when {
                                done !is DionSession.SignIn.Done -> R.string.dion_phone_sign_in_refused
                                done.room.isNotEmpty() -> R.string.dion_phone_signed_in
                                else -> R.string.dion_phone_signed_in_no_room
                            },
                        ),
                    )
                } else {
                    val ok = ServerDionAccounts.give(store, profile, cookies, app)
                    messages.show(app.getString(if (ok) R.string.dion_sign_in_sent else R.string.dion_sign_in_not_sent))
                }
            }
        }
    }
    DisposableEffect(webView) {
        onDispose {
            webView.stopLoading()
            webView.destroy()
            clearDionCookies()
        }
    }
    PageWindow(stringResource(if (forPhone) R.string.dion_phone_sign_in_title else R.string.dion_sign_in_title), close) {
        // a page not loaded, an HTTP error, its renderer gone: the words and «Повторить» in the web view's place
        val cause = failed
        if (cause != null) {
            Column(Modifier.padding(16.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(stringResource(R.string.dion_page_failed, cause), style = Type.body, color = Csq.colors.text, textAlign = TextAlign.Center)
                Btn(stringResource(R.string.server_retry), { attempt++ }, kind = BtnKind.Tonal)
            }
        } else {
            key(webView) { AndroidView(factory = { webView }, modifier = Modifier.fillMaxSize()) }
        }
    }
}

/** The words of a sign-in page that could not be shown, from resources. */
private class DionPageCauses(val network: String, val http: String, val closed: String) {
    fun network(what: CharSequence?) = String.format(network, what?.toString().orEmpty())
    fun http(code: Int) = String.format(http, code)

    companion object {
        fun of(context: Context) = DionPageCauses(
            context.getString(R.string.dion_page_network), context.getString(R.string.dion_page_http),
            context.getString(R.string.dion_page_closed),
        )
    }
}

/** The page's own failures: the main frame not loaded, an HTTP error of it, its renderer gone (kept from ending the app). */
private class DionPageClient(private val fail: (String) -> Unit) : WebViewClient() {
    private var causes: DionPageCauses? = null
    private fun causes(view: WebView) = causes ?: DionPageCauses.of(view.context).also { causes = it }

    override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
        if (request.isForMainFrame) fail(causes(view).network(error.description))
    }

    override fun onReceivedHttpError(view: WebView, request: WebResourceRequest, response: WebResourceResponse) {
        if (request.isForMainFrame && response.statusCode >= 400) fail(causes(view).http(response.statusCode))
    }

    // true: the app lives on; this web view is not used again — «Повторить» makes a new one
    override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
        fail(causes(view).closed)
        return true
    }
}

/** The cause, said in «Логи» with the phone's web view (its version is what differs between two phones). */
private fun dionPageFailed(cause: String): String {
    val webView = runCatching { WebView.getCurrentWebViewPackage()?.versionName }.getOrNull() ?: "?"
    DionPageLog.failed(cause, webView)
    return cause
}

private const val DION_SIGN_IN = "https://dion.vc/auth/?referrer=https%3A%2F%2Fdion.vc%2F"

/** «Вставить» (A8): the two cookies of a sign-in elsewhere, sent to the server only — never kept on the phone. */
@Composable
internal fun ServerDionPasteSheet(profileArg: String, close: () -> Unit) {
    val profile = profileArg.toIntOrNull()
    if (profile == null) {
        LaunchedEffect(Unit) { close() }
        return
    }
    val store = rememberProfileStore(profile)
    val context = LocalContext.current.applicationContext
    val messages = LocalOwners.current.messages
    // never in saved state: two cookies are a whole Dion session
    var typed by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    fun send(text: String) {
        val value = text.trim()
        if (value.isEmpty() || busy) return
        busy = true
        TunnelManager.scope.launch(Dispatchers.Main) {
            val ok = ServerDionAccounts.give(store, profile, value, context)
            busy = false
            if (ok) {
                messages.show(context.getString(R.string.dion_sign_in_sent))
                close()
            } else {
                error = ServerDionAccounts.states[profile]?.line
            }
        }
    }
    Sheet(onDismiss = close, title = stringResource(R.string.server_dion_paste_title), subtitle = stringResource(R.string.server_dion_paste_sub), messages = messages) {
        Field(
            stringResource(R.string.server_dion_paste_field), typed, { typed = it; error = null },
            placeholder = stringResource(R.string.server_dion_paste_placeholder), mono = true, error = error,
            hint = stringResource(R.string.server_dion_paste_hint).takeIf { error == null },
            trailing = {
                IconBtn(Icons.clipboard, stringResource(R.string.action_paste), { copiedText(context).let { typed = it.trim(); send(it) } }, small = true, tint = Csq.colors.muted)
            },
        )
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End), verticalAlignment = Alignment.CenterVertically) {
            TextBtn(stringResource(R.string.action_cancel), close)
            Btn(stringResource(R.string.server_paste_send), { send(typed) }, kind = BtnKind.Primary, modifier = Modifier.widthIn(min = 140.dp), enabled = typed.isNotBlank() && !busy)
        }
    }
}

/**
 * «Аккаунт с телефона» for Dion (csqtt 2.6.1 item 4), VK's sheet's twin: one of the phone's Dion accounts goes to the server
 * and leaves the phone. Only a sign-in that still renews can move; its number is the one «Аккаунты Dion» shows. No
 * stopped tunnel is asked for, as in «Аккаунты Dion»'s deletion: the run's room lives on Dion's side.
 */
@Composable
internal fun ServerDionMoveSheet(profileArg: String, close: () -> Unit) {
    val profile = profileArg.toIntOrNull()
    if (profile == null) {
        LaunchedEffect(Unit) { close() }
        return
    }
    val colors = Csq.colors
    val store = rememberProfileStore(profile)
    val context = LocalContext.current.applicationContext
    val messages = LocalOwners.current.messages
    val accounts by store.dionAccounts.collectAsStateWithLifecycle(initialValue = null)
    val selected by store.dionSelected.collectAsStateWithLifecycle(initialValue = "")
    var picked by rememberSaveable { mutableStateOf<String?>(null) }
    val busy = ServerDionAccounts.moving[profile] == true
    val now = System.currentTimeMillis() / 1000
    val list = (accounts ?: return).withIndex().filter { it.value.signedIn(now) }
    val chosen = (list.firstOrNull { it.value.key == picked } ?: list.firstOrNull { it.value.key != selected } ?: list.firstOrNull())?.value
    Sheet(onDismiss = close, title = stringResource(R.string.server_move_title), subtitle = stringResource(R.string.server_dion_move_sub), messages = messages) {
        if (chosen != null) {
            Text(stringResource(R.string.server_move_line), style = Type.sub, color = colors.muted)
            Card(flush = true) {
                list.forEachIndexed { row, (index, entry) ->
                    val name = stringResource(R.string.vk_account_n, index + 1)
                    val who = entry.email.ifEmpty { name }
                    Cell(
                        title = name, sub = if (entry.key == selected) stringResource(R.string.server_dion_move_selected, who) else who,
                        selected = entry.key == chosen.key, divided = row > 0, onClick = { picked = entry.key },
                    )
                }
            }
            Text(stringResource(if (chosen.room.isEmpty()) R.string.server_dion_move_room else R.string.server_dion_move_rooms), style = Type.sub, color = colors.muted)
            if (chosen.key == selected) Text(stringResource(R.string.server_dion_move_selected_warn), style = Type.sub, color = colors.warn)
        } else if (!busy) {
            Text(stringResource(R.string.server_dion_move_none), style = Type.sub, color = colors.muted)
        }
        ServerDionAccounts.states[profile]?.line?.let { Text(it, style = Type.sub, color = colors.danger) }
        Hairline()
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End), verticalAlignment = Alignment.CenterVertically) {
            TextBtn(stringResource(R.string.action_cancel), close)
            Btn(
                stringResource(R.string.server_move_action),
                {
                    if (chosen != null) {
                        TunnelManager.scope.launch(Dispatchers.Main) {
                            if (ServerDionAccounts.move(store, profile, chosen.key, context)) {
                                messages.show(context.getString(R.string.server_dion_moved))
                                close()
                            }
                        }
                    }
                },
                kind = BtnKind.Primary, modifier = Modifier.widthIn(min = 140.dp), enabled = chosen != null && !busy,
            )
        }
    }
}

/** «Убрать аккаунт Dion с сервера?»: what goes and what stays, then «Убрать». */
@Composable
internal fun ServerDionRemoveDialog(profileArg: String, close: () -> Unit) {
    val profile = profileArg.toIntOrNull()
    if (profile == null) {
        LaunchedEffect(Unit) { close() }
        return
    }
    val store = rememberProfileStore(profile)
    val context = LocalContext.current.applicationContext
    val messages = LocalOwners.current.messages
    DialogFrame(
        title = stringResource(R.string.server_dion_remove_title), onDismiss = close,
        actions = {
            TextBtn(stringResource(R.string.action_cancel), close)
            Btn(
                stringResource(R.string.server_remove_action),
                {
                    close()
                    TunnelManager.scope.launch(Dispatchers.Main) {
                        if (ServerDionAccounts.remove(store, profile, context)) messages.show(context.getString(R.string.server_dion_removed))
                    }
                },
                kind = BtnKind.Danger, modifier = Modifier.widthIn(min = 140.dp),
            )
        },
    ) {
        Facts(
            listOf(
                FactKind.Gone to stringResource(R.string.server_dion_remove_gone),
                FactKind.Kept to stringResource(R.string.server_dion_remove_kept),
            ),
        )
    }
}

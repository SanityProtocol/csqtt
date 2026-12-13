package com.csqtt.client.ui.tunnel

import android.annotation.SuppressLint
import android.content.Context
import android.webkit.ConsoleMessage
import android.webkit.CookieManager
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.isImeVisible
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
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
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.csqtt.client.DionPageLog
import com.csqtt.client.DionSession
import com.csqtt.client.R
import com.csqtt.client.ServerDionAccount
import com.csqtt.client.SettingsStore
import com.csqtt.client.TunnelManager
import com.csqtt.client.dionKeep
import com.csqtt.client.ui.components.Btn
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
import com.csqtt.client.ui.profiles.copiedText
import com.csqtt.client.ui.shell.Dest
import com.csqtt.client.ui.shell.Layer
import com.csqtt.client.ui.shell.LocalNav
import com.csqtt.client.ui.shell.LocalOwners
import com.csqtt.client.ui.shell.NavModel
import com.csqtt.client.ui.shell.Routes
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** What «Аккаунт Dion сервера» shows of [profile]'s server: its account as last read, and a line of the last act. */
internal data class ServerDionUi(
    val status: ServerDionAccount.Status? = null,
    /** A refusal or a failure of the last act, said under the buttons (red). */
    val line: String? = null,
)

/**
 * «Аккаунт Dion сервера» (card p3-dion, plan CALL-PROVIDERS §17.4 A8; the operator's D29, D35 — `variants/dion/out/owner.png`):
 * the owner's server's Dion account, by profile, as its panel last said it, and what «Войти в Dion», «Вставить» and
 * «Убрать» do over the panel's API ([ServerDionAccount]). Kept here, beside the form: it survives the form being drawn again.
 */
internal object ServerDionAccounts {
    val states = mutableStateMapOf<Int, ServerDionUi>()

    private fun failure(context: Context, outcome: ServerDionAccount.Outcome): String = when (outcome) {
        is ServerDionAccount.Outcome.Refused -> context.getString(
            R.string.server_account_failed, outcome.message.ifBlank { context.getString(R.string.server_account_code, outcome.code) },
        )
        ServerDionAccount.Outcome.CertificateChanged -> context.getString(R.string.server_account_cert)
        ServerDionAccount.Outcome.PasswordNotAscii -> context.getString(R.string.server_account_password)
        is ServerDionAccount.Outcome.Failed -> context.getString(R.string.server_account_unreachable)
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
                states[profile] = (states[profile] ?: ServerDionUi()).copy(line = failure(context, outcome))
                false
            }
        }
    }

    suspend fun refresh(store: SettingsStore, profile: Int, context: Context) {
        val (panel, cert) = store.serverPanelWithCert(profile) ?: return
        take(store, profile, withContext(Dispatchers.IO) { ServerDionAccount.status(panel, cert) }, context, keepRoom = false)
    }

    /** Gives the server its Dion account (the two cookies). True when the server took it. */
    suspend fun give(store: SettingsStore, profile: Int, cookies: String, context: Context): Boolean {
        val (panel, cert) = store.serverPanelWithCert(profile) ?: return false
        return take(store, profile, withContext(Dispatchers.IO) { ServerDionAccount.give(panel, cert, cookies) }, context, keepRoom = true)
    }

    suspend fun remove(store: SettingsStore, profile: Int, context: Context): Boolean {
        val (panel, cert) = store.serverPanelWithCert(profile) ?: return false
        return take(store, profile, withContext(Dispatchers.IO) { ServerDionAccount.remove(panel, cert) }, context, keepRoom = true)
    }
}

/**
 * The server's Dion account, in «Аккаунты Dion»'s section «Сервер «…»» (card p3-dion-account, §20.13 O4, D46 —
 * accounts.png; before it under «Аккаунт VK сервера» on «Туннель»: D35, owner.png), as «Туннель» last read it.
 */
@Composable
internal fun ServerDionBlock(profile: Int) {
    val colors = Csq.colors
    val nav = LocalNav.current
    val ui = ServerDionAccounts.states[profile] ?: ServerDionUi()
    // a server older than card p3-dion has no Dion account to take (the review's F8): no block, no sign-in that cannot land
    val status = ui.status?.takeIf { it.known } ?: return
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Column(Modifier.weight(1f)) {
            Text(stringResource(R.string.accounts_server_account), style = Type.body, color = colors.text)
            val (line, tone) = when {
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
    if (!status.works) {
        val paste = stringResource(R.string.server_dion_paste)
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            Btn(stringResource(R.string.server_dion_sign_in), { openDionSignIn(nav, Routes.dionSignIn(profile)) }, modifier = Modifier.weight(1f), icon = Icons.user, kind = BtnKind.Tonal)
            Btn("", { nav.open(Routes.serverDionPaste(profile)) }, modifier = Modifier.semantics { contentDescription = paste }, icon = Icons.clipboard, kind = BtnKind.Tonal)
        }
    }
    ui.line?.let { Text(it, style = Type.sub, color = colors.danger) }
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
 * the same, so a later sign-in for a server starts from nothing and the phone's session never reaches a server (A5).
 */
@SuppressLint("SetJavaScriptEnabled")
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun DionSignInScreen(profileArg: String, close: () -> Unit) {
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
    // a page that cannot be shown says why, with «Повторить» (the operator's phone, 2026-12-12: an empty black box — the
    // dark ground of Dion's page with nothing drawn on it, and no way on but «Отмена»); «Повторить» makes a new web view
    var attempt by remember { mutableIntStateOf(0) }
    var failed by remember { mutableStateOf<String?>(null) }
    // a page that finished loading and drew nothing: said above the web view, which stays — a slow page still comes (F1)
    var empty by remember { mutableStateOf(false) }
    var finished by remember { mutableStateOf(false) }
    val causes = DionPageCauses.of(app)
    val webView = remember(attempt) {
        clearDionCookies()
        failed = null
        empty = false
        finished = false
        WebView(context).apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            webViewClient = DionPageClient(
                fail = { cause -> if (failed == null) failed = dionPageFailed(cause) },
                finished = { finished = true },
            )
            webChromeClient = DionPageConsole()
            CookieManager.getInstance().setAcceptCookie(true)
            CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)
            loadUrl(DION_SIGN_IN)
        }
    }
    // a page that finished loading and drew nothing (its script failed or never ran): no text DION_PAGE_WAIT_MS after its
    // main frame finished — said above the page, which stays and is looked at again, so a late page clears it (F1)
    LaunchedEffect(webView) {
        // or a page whose load never ends (a script held by the network): its count starts DION_PAGE_LOAD_MS after the load
        // began all the same (the verify's V1)
        val loadCap = System.currentTimeMillis() + DION_PAGE_LOAD_MS
        while (!finished && failed == null && System.currentTimeMillis() < loadCap) delay(500)
        val until = System.currentTimeMillis() + DION_PAGE_WAIT_MS
        while (failed == null) {
            delay(2_000)
            if (failed == null && pageText(webView) > 0) {
                empty = false
                // what the page drew and the room it has, once: a page drawn but not seen on a phone is told apart from one
                // that drew nothing (card p3-dion-page; the operator's OnePlus on Android 17 showed a black box)
                pageFacts(webView)?.let { DionPageLog.shown(it) }
                return@LaunchedEffect
            }
            if (!empty && System.currentTimeMillis() >= until) {
                dionPageFailed(causes.empty)
                empty = true
            }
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
    // a screen of its own, the page filling it (card p3-dion-page; the operator, 2026-12-13: «Full screen, no dialog»): in the
    // dialog's rounded clip the web view drew a black box on their OnePlus (Android 17) while the page itself was there;
    // a screen has no clip, no window of its own, and room above the keyboard (safeDrawing holds the keyboard's inset)
    val colors = Csq.colors
    Column(
        Modifier.fillMaxSize().background(colors.bg).windowInsetsPadding(WindowInsets.safeDrawing).padding(horizontal = 16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Box(Modifier.defaultMinSize(minHeight = 48.dp), contentAlignment = Alignment.CenterStart) {
            IconBtn(Icons.arrowLeft, stringResource(R.string.action_back), close)
        }
        // while the keyboard is up the page takes the room (the review's N3: in landscape the title and the note left the
        // page next to nothing above the keyboard)
        if (!WindowInsets.isImeVisible) {
            Text(
                stringResource(if (forPhone) R.string.dion_phone_sign_in_title else R.string.dion_sign_in_title), style = Type.title,
                color = colors.text, modifier = Modifier.padding(horizontal = 4.dp).semantics { heading() },
            )
            Text(stringResource(if (forPhone) R.string.dion_phone_sign_in_note else R.string.dion_sign_in_note), style = Type.sub, color = colors.muted)
        }
        // a page not loaded, an HTTP error, its renderer gone: the web view goes (nothing on it to use); an empty page: it
        // stays under the words, so a page that comes late is used
        val cause = failed ?: causes.empty.takeIf { empty }
        if (cause != null) {
            Text(stringResource(R.string.dion_page_failed, cause), style = Type.body, color = Csq.colors.text)
            Btn(stringResource(R.string.server_retry), { attempt++ }, kind = BtnKind.Tonal)
        }
        if (failed == null) {
            key(webView) { AndroidView(factory = { webView }, modifier = Modifier.fillMaxWidth().weight(1f).padding(bottom = 8.dp)) }
        }
    }
}

/** The words of a sign-in page that could not be shown, from resources. */
private class DionPageCauses(val network: String, val http: String, val closed: String, val empty: String) {
    fun network(what: CharSequence?) = String.format(network, what?.toString().orEmpty())
    fun http(code: Int) = String.format(http, code)

    companion object {
        fun of(context: Context) = DionPageCauses(
            context.getString(R.string.dion_page_network), context.getString(R.string.dion_page_http),
            context.getString(R.string.dion_page_closed), context.getString(R.string.dion_page_empty),
        )
    }
}

/** The page's own failures: the main frame not loaded, an HTTP error of it, its renderer gone (kept from ending the app). */
private class DionPageClient(private val fail: (String) -> Unit, private val finished: () -> Unit) : WebViewClient() {
    private var causes: DionPageCauses? = null
    private fun causes(view: WebView) = causes ?: DionPageCauses.of(view.context).also { causes = it }

    override fun onPageFinished(view: WebView, url: String?) {
        finished()
    }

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

/** The page's script errors, a few, into «Логи»: what a phone that shows nothing can tell us. */
private class DionPageConsole : WebChromeClient() {
    private var said = 0

    override fun onConsoleMessage(message: ConsoleMessage): Boolean {
        if (message.messageLevel() == ConsoleMessage.MessageLevel.ERROR && said < 3) {
            said++
            DionPageLog.script(said, message.message())
        }
        return false
    }
}

/** The cause, said in «Логи» with the phone's web view (its version is what differs between two phones). */
private fun dionPageFailed(cause: String): String {
    val webView = runCatching { WebView.getCurrentWebViewPackage()?.versionName }.getOrNull() ?: "?"
    DionPageLog.failed(cause, webView)
    return cause
}

/** The length of the text the page drew; 0 while it drew none, the page cannot be read or does not answer in 3 s. */
private suspend fun pageText(webView: WebView): Int = kotlinx.coroutines.withTimeoutOrNull(3_000) { pageTextNow(webView) } ?: 0

private suspend fun pageTextNow(webView: WebView): Int = kotlinx.coroutines.suspendCancellableCoroutine { done ->
    runCatching {
        webView.evaluateJavascript("(document.body && document.body.innerText || '').trim().length") { value ->
            if (done.isActive) done.resumeWith(Result.success(value?.trim('"')?.toIntOrNull() ?: 0))
        }
    }.onFailure { if (done.isActive) done.resumeWith(Result.success(0)) }
}

/**
 * «Войти в Dion» opened as a screen (card p3-dion-page): over the sheet it was asked from — a screen is drawn under the
 * sheets — so the sheets close first; the sign-in's message says the result on «Туннель».
 */
internal fun openDionSignIn(nav: NavModel, dest: Dest) {
    nav.stack.filter { it.layer == Layer.Sheet }.forEach(nav::close)
    nav.open(dest)
}

/** The page's text length, its window and its document size in CSS px, and the view's in device px; null if not read. */
private suspend fun pageFacts(webView: WebView): String? = kotlinx.coroutines.withTimeoutOrNull(3_000) {
    kotlinx.coroutines.suspendCancellableCoroutine<String?> { done ->
        runCatching {
            webView.evaluateJavascript(
                "[(document.body && document.body.innerText || '').trim().length, innerWidth, innerHeight, " +
                    "document.documentElement.scrollHeight, devicePixelRatio].join(' ')",
            ) { value -> if (done.isActive) done.resumeWith(Result.success(value?.trim('"'))) }
        }.onFailure { if (done.isActive) done.resumeWith(Result.success(null)) }
    }
}?.let { js -> DionPageLog.facts(js, webView.width, webView.height, webView.isHardwareAccelerated) }

private const val DION_PAGE_WAIT_MS = 20_000L
private const val DION_PAGE_LOAD_MS = 40_000L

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
            placeholder = "vc-access-token=…; vc-refresh-token=…", mono = true, error = error,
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

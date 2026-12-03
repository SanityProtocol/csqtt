package com.csqtt.client

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.core.net.toUri
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicInteger

/**
 * A sign-in that is through (card p3-vk-account-entry, plan VK-ACCOUNT-ENTRY §3.2): the account's `login.vk.ru` cookie
 * header and the web token minted with it at once, which proved the cookies and named the account. No OAuth grant is
 * scraped any more: both ways of «Звонки VK» enter calls with VK's web token, minted from the cookies whenever needed.
 */
internal class VkSignedIn(val cookies: String, val minted: VkWebToken.Mint.Minted) {
    override fun toString(): String = "VkSignedIn(userId=${minted.userId})"
}

internal enum class VkAuthPhase { LOGIN, TOKEN }

/**
 * «Войти через приложение VK» on VK's login page (plan VK-ACCOUNT-ENTRY §3.2; the operator's Q17: «Try it, else a
 * note»): the page asks Android for VK's own app by an `intent://` or a `vk://` link. Only VK's app is let through —
 * an `intent://` from a web page can name any exported component and carry extras (Android's intent-redirection class,
 * review 2's Round 6): its package must be VK's, it is made browsable, and its component and selector are cleared; a
 * `vk://` / `vkontakte://` link goes to VK's app alone. Any other link is dropped, as every non-web link was (M-80).
 */
internal object VkAppLink {
    const val PACKAGE = "com.vkontakte.android"

    /** Whether a link of [scheme] naming [packageName] (an `intent://`'s package; null for the others) may be passed on. */
    fun allowed(scheme: String?, packageName: String?): Boolean = when (scheme?.lowercase()) {
        "intent" -> packageName == PACKAGE
        "vk", "vkontakte" -> true
        else -> false
    }

    /** The intent [url] becomes, or null when it is not VK's app's. */
    fun intentFor(url: String): Intent? {
        val scheme = url.substringBefore(':', "").lowercase()
        return when (scheme) {
            "intent" -> runCatching { Intent.parseUri(url, Intent.URI_INTENT_SCHEME) }.getOrNull()
                ?.takeIf { allowed(scheme, it.`package`) }
                ?.apply {
                    addCategory(Intent.CATEGORY_BROWSABLE)
                    component = null
                    selector = null
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
            "vk", "vkontakte" -> Intent(Intent.ACTION_VIEW, Uri.parse(url)).apply {
                addCategory(Intent.CATEGORY_BROWSABLE)
                setPackage(PACKAGE)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            else -> null
        }
    }
}

/** The VK login WebView's navigation rules (M-80), pure so they are tested without a WebView. */
internal object VkLoginNavigation {
    /** Only web pages load in the login WebView; `vk://`, `intent://` and the like are dropped, not failed on. */
    fun isWebScheme(scheme: String?): Boolean =
        scheme.equals("https", ignoreCase = true) || scheme.equals("http", ignoreCase = true)

    /**
     * After a main-frame error and its grace period, the login fails only if the view still shows the failed page. A
     * redirect cut short by the next one also reports an error, but the view has moved on by then (L-59).
     */
    fun failsAfterGrace(currentUrl: String?, failedUrl: String): Boolean =
        currentUrl.isNullOrBlank() || currentUrl == failedUrl
}

internal object VkAuthWebViewManager {
    private val mainHandler = Handler(Looper.getMainLooper())

    fun acquire(context: Context): WebView = createWebView(context)

    /**
     * Expires VK's session cookies; [onCleared] runs on the main thread once every deletion has landed (or failed), so a
     * sign-in opened from it can never see the old session and quietly bring its account back (B5e2 review F1).
     */
    fun clearVkSessionCookies(onCleared: () -> Unit = {}) {
        mainHandler.post {
            val done = { mainHandler.post(onCleared) }
            runCatching {
                val manager = CookieManager.getInstance()
                val deletions = VK_AUTH_COOKIE_ORIGINS.flatMap { origin ->
                    vkCookieDeletionHeaders(origin, manager.getCookie(origin)).map { origin to it }
                }
                if (deletions.isEmpty()) {
                    manager.flush()
                    done()
                } else {
                    val remaining = AtomicInteger(deletions.size)
                    deletions.forEach { (origin, header) ->
                        manager.setCookie(origin, header) {
                            if (remaining.decrementAndGet() == 0) {
                                manager.flush()
                                done()
                            }
                        }
                    }
                }
            }.onFailure { done() }
        }
    }

    fun release(view: WebView) {
        mainHandler.post {
            runCatching { CookieManager.getInstance().flush() }
            runCatching {
                (view.parent as? ViewGroup)?.removeView(view)
                view.stopLoading()
                view.webViewClient = WebViewClient()
                view.loadUrl("about:blank")
                view.clearHistory()
                view.destroy()
            }
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun createWebView(context: Context): WebView {
        val view = WebView(context)
        view.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            javaScriptCanOpenWindowsAutomatically = true
            useWideViewPort = true
            loadWithOverviewMode = true
            setSupportZoom(false)
            builtInZoomControls = false
        }
        runCatching {
            CookieManager.getInstance().setAcceptCookie(true)
            CookieManager.getInstance().setAcceptThirdPartyCookies(view, true)
        }
        return view
    }
}

@SuppressLint("SetJavaScriptEnabled")
internal class VkAuthSession(
    private val onUiReady: () -> Unit,
    private val onToken: (VkSignedIn) -> Unit,
    private val onError: (String) -> Unit,
    private val onPhaseChange: (VkAuthPhase) -> Unit = {},
) {
    private val mainHandler = Handler(Looper.getMainLooper())

    private var webView: WebView? = null
    private var finished = false
    private var mintRetried = false
    private var startedAt = 0L
    private var pausedAt = 0L
    private var uiReadyReported = false
    private var phase = VkAuthPhase.LOGIN
    private var paused = false
    private var pendingMint = false

    fun attach(view: WebView) {
        webView = view
        startedAt = System.currentTimeMillis()
        view.webViewClient = object : WebViewClient() {
            override fun onPageFinished(v: WebView, url: String) {
                if (!uiReadyReported) {
                    uiReadyReported = true
                    onUiReady()
                }
            }

            override fun onPageCommitVisible(v: WebView, url: String) {
                if (!uiReadyReported) {
                    uiReadyReported = true
                    onUiReady()
                }
            }

            override fun shouldOverrideUrlLoading(v: WebView, request: WebResourceRequest): Boolean {
                if (!VkLoginNavigation.isWebScheme(request.url.scheme)) {
                    // VK's own app only, sanitized (VkAppLink); every other non-web link is dropped
                    VkAppLink.intentFor(request.url.toString())?.let { intent ->
                        runCatching { v.context.startActivity(intent) }
                    }
                    return true
                }
                val path = request.url.path ?: ""
                if (phase == VkAuthPhase.LOGIN && (path.startsWith("/feed") || isVkLoggedIn())) {
                    switchToTokenPhase(v)
                    return true
                }
                return false
            }
            override fun onReceivedError(v: WebView, request: WebResourceRequest, error: WebResourceError) {
                if (!request.isForMainFrame) return
                if (finished) return
                val failedUrl = request.url.toString()
                mainHandler.postDelayed({
                    if (!finished && VkLoginNavigation.failsAfterGrace(webView?.url, failedUrl)) {
                        finishWithError("Не удалось открыть страницу авторизации VK — проверьте интернет")
                    }
                }, CsqttConstants.VkAutoHash.AUTH_ERROR_GRACE_MS)
            }
        }

        if (view.progress == 100 && !uiReadyReported) {
            uiReadyReported = true
            onUiReady()
        }

        if (isVkLoggedIn()) {
            switchToTokenPhase(view)
        } else {
            phase = VkAuthPhase.LOGIN
            onPhaseChange(phase)
            if (view.url.isNullOrBlank() || view.url == "about:blank") {
                view.loadUrl(CsqttConstants.VkAutoHash.VK_LOGIN_URL)
            }
        }
        scheduleMonitor()
    }

    fun stop() {
        finished = true
        mainHandler.removeCallbacksAndMessages(null)
        webView = null
    }

    fun pause() {
        if (finished || paused) return
        paused = true
        pausedAt = System.currentTimeMillis()
        mainHandler.removeCallbacks(monitorTick)
        webView?.onPause()
    }

    fun resume() {
        if (finished || !paused) return
        val resumedAt = System.currentTimeMillis()
        if (pausedAt != 0L) {
            startedAt += (resumedAt - pausedAt).coerceAtLeast(0L)
            pausedAt = 0L
        }
        paused = false
        webView?.onResume()
        if (pendingMint) {
            pendingMint = false
            webView?.let(::switchToTokenPhase)
        }
        scheduleMonitor()
    }

    private fun scheduleMonitor() {
        mainHandler.removeCallbacks(monitorTick)
        if (!finished && !paused) {
            mainHandler.postDelayed(monitorTick, CsqttConstants.VkAutoHash.AUTH_MONITOR_INTERVAL_MS)
        }
    }

    /**
     * Signed in: the page's `login.vk.ru` cookies mint VK's web token at once (VkWebToken), which proves them and names the
     * account. A mint that got no answer is tried once more; VK saying the cookies sign no one in ends the sign-in.
     */
    private fun switchToTokenPhase(view: WebView) {
        if (paused) {
            pendingMint = true
            return
        }
        phase = VkAuthPhase.TOKEN
        onPhaseChange(phase)
        view.stopLoading()
        view.loadDataWithBaseURL(null, TOKEN_WAITING_HTML, "text/html", "UTF-8", null)
        val cookies = runCatching { CookieManager.getInstance().getCookie(VkWebToken.COOKIE_ORIGIN) }.getOrNull().orEmpty()
        kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.IO).launch {
            if (finished) return@launch
            val mint = VkWebToken.mint(cookies)
            mainHandler.post {
                if (finished) return@post
                when (mint) {
                    is VkWebToken.Mint.Minted -> {
                        finished = true
                        mainHandler.removeCallbacksAndMessages(null)
                        runCatching { CookieManager.getInstance().flush() }
                        onToken(VkSignedIn(cookies, mint))
                    }
                    is VkWebToken.Mint.Refused -> finishWithError(SIGN_IN_REFUSED)
                    is VkWebToken.Mint.Failed -> if (!mintRetried) {
                        mintRetried = true
                        mainHandler.postDelayed({ if (!finished) webView?.let(::switchToTokenPhase) }, CsqttConstants.VkAutoHash.AUTH_SILENT_RETRY_DELAY_MS)
                    } else {
                        finishWithError("Не удалось получить токен VK: ${mint.reason}")
                    }
                }
            }
        }
    }

    private fun isVkLoggedIn(): Boolean {
        val manager = CookieManager.getInstance()
        val domains = listOf(
            "https://vk.com/", "https://vk.ru/", "https://id.vk.ru/", "https://id.vk.com/",
            "https://login.vk.com/", "https://login.vk.ru/", "https://m.vk.com/", "https://m.vk.ru/"
        )
        return domains.any { domain ->
            runCatching { manager.getCookie(domain) }.getOrNull()?.contains("remixsid") == true
        }
    }

    private val monitorTick = object : Runnable {
        override fun run() {
            if (finished || paused) return
            val view = webView
            if (view == null) {
                stop()
                return
            }
            if (System.currentTimeMillis() - startedAt > CsqttConstants.VkAutoHash.AUTH_TIMEOUT_MS) {
                finishWithError("Тайм-аут ожидания access_token")
                return
            }

            when (phase) {
                VkAuthPhase.LOGIN -> {
                    if (isVkLoggedIn()) {
                        switchToTokenPhase(view)
                    } else {
                        val currentUrl = view.url.orEmpty()
                        val path = runCatching { currentUrl.toUri().path }.getOrNull() ?: ""
                        if (path.startsWith("/feed")) {
                            switchToTokenPhase(view)
                        } else {
                            view.evaluateJavascript(
                                "(function() { return document.body && (document.body.innerText.includes('Мессенджер') || document.body.innerText.includes('Лента')); })();"
                            ) { result ->
                                if (result == "true" && phase == VkAuthPhase.LOGIN) {
                                    switchToTokenPhase(view)
                                }
                            }
                        }
                    }
                }
                VkAuthPhase.TOKEN -> Unit
            }

            scheduleMonitor()
        }
    }

    private fun finishWithError(message: String) {
        if (finished) return
        finished = true
        mainHandler.removeCallbacksAndMessages(null)
        onError(message)
    }

    companion object {
        const val SIGN_IN_REFUSED = "VK не принял вход: войдите ещё раз"

        private val TOKEN_WAITING_HTML = """
            <!DOCTYPE html>
            <html>
            <head>
                <meta charset="utf-8">
                <meta name="viewport" content="width=device-width,initial-scale=1">
                <style>
                    html, body {
                        width: 100%;
                        height: 100%;
                        margin: 0;
                        background: #f2f3f5;
                        font-family: Arial, sans-serif;
                    }
                    body {
                        display: flex;
                        flex-direction: column;
                        align-items: center;
                        justify-content: center;
                        gap: 18px;
                    }
                    .title {
                        color: #2787f5;
                        font-size: 20px;
                        font-weight: 600;
                    }
                    .dots span {
                        display: inline-block;
                        width: 10px;
                        height: 10px;
                        margin: 0 4px;
                        border-radius: 50%;
                        background: #2787f5;
                        animation: csqtt-blink 1.2s infinite ease-in-out;
                    }
                    .dots span:nth-child(2) { animation-delay: .2s; }
                    .dots span:nth-child(3) { animation-delay: .4s; }
                    @keyframes csqtt-blink {
                        0%, 80%, 100% { opacity: .25; transform: scale(.85); }
                        40% { opacity: 1; transform: scale(1); }
                    }
                </style>
            </head>
            <body>
                <div class="title">Секунду…</div>
                <div class="dots"><span></span><span></span><span></span></div>
            </body>
            </html>
        """.trimIndent()
    }
}

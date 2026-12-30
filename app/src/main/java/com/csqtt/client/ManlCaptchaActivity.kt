package com.csqtt.client

import com.csqtt.client.ui.settings.modeText
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.os.Bundle
import android.util.Log
import android.view.ContextThemeWrapper
import android.view.ViewGroup
import android.webkit.*
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import com.csqtt.client.ui.components.Card
import com.csqtt.client.ui.components.IconBtn
import com.csqtt.client.ui.components.Loader
import com.csqtt.client.ui.components.TextBtn
import com.csqtt.client.ui.design.Csq
import com.csqtt.client.ui.design.CsqTheme
import com.csqtt.client.ui.design.Icons
import com.csqtt.client.ui.design.Type
import com.csqtt.client.ui.design.isDarkMode
import com.csqtt.client.ui.design.systemBars
import com.csqtt.client.ui.shell.FirstFrame
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

class ManlCaptchaActivity : ComponentActivity() {
    private var captchaWebView: WebView? = null
    private var loadedUrl: String? = null
    private val interceptorJSCode = """
        (function() {
            if (window.__csqtt_interceptor_installed) return;
            window.__csqtt_interceptor_installed = true;

            const origFetch = window.fetch;
            window.fetch = async function() {
                const args = arguments;
                const url = args[0] || '';
                if (typeof url === 'string' && url.includes('captchaNotRobot.check')) {
                    const response = await origFetch.apply(this, args);
                    const clone = response.clone();
                    try {
                        const data = await clone.json();
                        if (data.response && data.response.success_token) {
                            window.CsqttCaptcha.onSuccess(data.response.success_token);
                        } else if (data.error) {
                            window.CsqttCaptcha.onError(JSON.stringify(data.error));
                        }
                    } catch(e) {}
                    return response;
                }
                return origFetch.apply(this, args);
            };

            const origXHROpen = XMLHttpRequest.prototype.open;
            const origXHRSend = XMLHttpRequest.prototype.send;
            XMLHttpRequest.prototype.open = function(method, url) {
                this._csqtt_url = url;
                return origXHROpen.apply(this, arguments);
            };
            XMLHttpRequest.prototype.send = function() {
                const xhr = this;
                if (xhr._csqtt_url && xhr._csqtt_url.includes('captchaNotRobot.check')) {
                    xhr.addEventListener('load', function() {
                        try {
                            const data = JSON.parse(xhr.responseText);
                            if (data.response && data.response.success_token) {
                                window.CsqttCaptcha.onSuccess(data.response.success_token);
                            } else if (data.error) {
                                window.CsqttCaptcha.onError(JSON.stringify(data.error));
                            }
                        } catch(e) {}
                    });
                }
                return origXHRSend.apply(this, arguments);
            };
        })();
    """.trimIndent()

    /** The page's WebView, for a device test that asks the page what it is told of light and dark. */
    @androidx.annotation.VisibleForTesting
    internal val webViewForTest: WebView? get() = captchaWebView

    /** The page's styles, set from the screen's colours when its page is drawn ([pageStyles]). */
    @Volatile
    private var pageStylesJs: String = ""

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        val discardStaleUiState = UpdateLaunchGuard.consumeStaleSavedState(this)
        super.onCreate(if (discardStaleUiState) null else savedInstanceState)
        // B5h2: a tap that comes after the need ended (a stale tile, widget or notification) opens the app instead
        if (!ManlCaptchaWebViewManager.needed.value) {
            // over the app, finishing reveals it; alone in its task, the app is opened (review F2)
            if (isTaskRoot) {
                runCatching { startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
            }
            finish()
            return
        }
        ManlCaptchaWebViewManager.activeActivity = this
        // the screen lives as long as the need: solved, connected or stopped closes it, while in the background too
        lifecycleScope.launch {
            ManlCaptchaWebViewManager.needed.first { !it }
            finish()
        }

        // «Оформление» as the app last drew it (its first-frame mirror: the store answers later), for the bars, the screen
        // and VK's page alike (the review's F1 F2: the bars followed the phone, the page the light window theme)
        val mode = FirstFrame(this).themeMode
        val dark = isDarkMode(mode, resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES)
        systemBars(dark)
        setContent {
            CsqTheme(mode) {
                val colors = Csq.colors
                pageStylesJs = pageStyles(colors.text, colors.muted, colors.raised, colors.accent)
                // the ask the core is waiting on; between asks the screen waits for the next one (B5h2)
                val ask by ManlCaptchaWebViewManager.liveAsk.collectAsState()
                val uri = ask?.takeIf(CaptchaUriPolicy::isAllowed)
                var isLoading by remember { mutableStateOf(true) }
                LaunchedEffect(ask) {
                    if (ask != null && uri == null) {
                        ManlCaptchaWebViewManager.notifyResult(Result.failure(IllegalArgumentException("Недопустимый адрес captcha")))
                    }
                }
                LaunchedEffect(uri) {
                    isLoading = uri != null
                    show(captchaWebView, uri ?: BLANK)
                }
                CaptchaScreen(
                    waiting = uri == null,
                    loading = isLoading,
                    // hides the screen: the run keeps waiting, «Нужна капча» opens it again
                    onClose = { finish() },
                    onCancelAndStop = { cancelAndStop() },
                ) {
                    AndroidView(
                        modifier = Modifier.fillMaxSize(),
                        factory = { ctx ->
                            // a window theme of the screen's darkness: the WebView tells VK's page light or dark by it
                            WebView(ContextThemeWrapper(ctx, if (dark) android.R.style.Theme_Material_NoActionBar else android.R.style.Theme_Material_Light_NoActionBar)).apply {
                                captchaWebView = this
                                setBackgroundColor(android.graphics.Color.TRANSPARENT)
                                layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
                                settings.apply {
                                    javaScriptEnabled = true
                                    domStorageEnabled = true
                                    mediaPlaybackRequiresUserGesture = false
                                    loadWithOverviewMode = true
                                    useWideViewPort = true
                                    blockNetworkLoads = false
                                    allowFileAccess = false
                                    allowContentAccess = false
                                    cacheMode = WebSettings.LOAD_DEFAULT
                                }
                                addJavascriptInterface(object {
                                    @JavascriptInterface
                                    fun onSuccess(token: String) {
                                        Log.d("ManlCaptchaWV", "Token received")
                                        ManlCaptchaWebViewManager.notifyResult(Result.success(token))
                                        finish()
                                    }
                                    // VK refused the answer: that ask is over, and the screen waits for the next one
                                    @JavascriptInterface
                                    fun onError(err: String) {
                                        Log.e("ManlCaptchaWV", "Error: $err")
                                        ManlCaptchaWebViewManager.notifyResult(Result.failure(Exception("VK Captcha error: $err")))
                                    }
                                }, "CsqttCaptcha")
                                webViewClient = object : WebViewClient() {
                                    override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean =
                                        !CaptchaUriPolicy.isAllowed(request.url.toString())

                                    override fun onPageStarted(view: WebView?, url: String?, favicon: android.graphics.Bitmap?) {
                                        super.onPageStarted(view, url, favicon)
                                        if (url != BLANK) view?.evaluateJavascript(interceptorJSCode, null)
                                    }

                                    override fun onPageFinished(view: WebView?, url: String?) {
                                        super.onPageFinished(view, url)
                                        // the blank page between asks may finish after the next ask began loading
                                        if (url == BLANK) return
                                        view?.evaluateJavascript(interceptorJSCode, null)
                                        view?.evaluateJavascript(pageStylesJs, null)
                                        isLoading = false
                                    }
                                }
                                webChromeClient = WebChromeClient()
                                show(this, uri ?: BLANK)
                            }
                        },
                    )
                }
            }
        }
    }

    /** «Отменить и выключить VPN»: the run stops, the ask ends, the screen closes (F-Captcha; B1's carry). */
    private fun cancelAndStop() {
        cancelAndStopRun()
        ManlCaptchaWebViewManager.notifyResult(Result.failure(Exception("Cancelled and stopped by user")))
        finish()
    }

    /** Loads [target] once: the WebView's creation and the ask's effect may both ask for it. */
    private fun show(view: WebView?, target: String) {
        if (view == null || loadedUrl == target) return
        loadedUrl = target
        view.loadUrl(target)
    }

    /** Counted in [MainActivity.activeActivities] from this start to its stop: over the app's own task only. */
    private var countedInFront = false

    // an opaque screen stops the activity under it: over the app it is counted as the app in front, as its translucent
    // self let the activity under it be, so a notice meant for the background does not pop up over it (the review's F4);
    // alone in its task (opened from the notice with the app gone) it is not, so a stop's cause is still posted — the
    // screen closes onto the launcher, where no app tells it (the verify's V1)
    override fun onStart() {
        super.onStart()
        ManlCaptchaWebViewManager.screenStarted = true
        countedInFront = !isTaskRoot
        if (countedInFront) MainActivity.activeActivities++
    }

    override fun onStop() {
        if (countedInFront) MainActivity.activeActivities = (MainActivity.activeActivities - 1).coerceAtLeast(0)
        countedInFront = false
        ManlCaptchaWebViewManager.screenStarted = false
        super.onStop()
    }

    override fun onDestroy() {
        captchaWebView?.let { webView ->
            runCatching {
                webView.stopLoading()
                webView.removeJavascriptInterface("CsqttCaptcha")
                webView.webViewClient = WebViewClient()
                webView.webChromeClient = null
                webView.loadUrl("about:blank")
                webView.removeAllViews()
                webView.destroy()
            }
        }
        captchaWebView = null
        super.onDestroy()
        if (ManlCaptchaWebViewManager.activeActivity === this) {
            ManlCaptchaWebViewManager.activeActivity = null
        }
    }
}

private const val BLANK = "about:blank"

/** How «Отменить и выключить VPN» stops the run; a device test puts a stand-in here (there is no run to stop). */
@Volatile
@androidx.annotation.VisibleForTesting
internal var cancelAndStopRun: () -> Unit = { TunnelManager.stop() }

/**
 * F-Captcha (P3 B6b-4): a header «Проверка VK» with ✕ — the screen hides, the run keeps waiting —, what is asked, VK's page
 * in a card ([page]), in its place between asks the wait for the next one (B5h2), and «Отменить и выключить VPN», the
 * screen's one stop (VK's own cross is hidden by [pageStyles]).
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun CaptchaScreen(
    waiting: Boolean,
    loading: Boolean,
    onClose: () -> Unit,
    onCancelAndStop: () -> Unit,
    page: @Composable () -> Unit,
) {
    val colors = Csq.colors
    Box(Modifier.fillMaxSize().background(colors.bg).windowInsetsPadding(WindowInsets.safeDrawing), contentAlignment = Alignment.TopCenter) {
        Column(
            Modifier.widthIn(max = 720.dp).fillMaxSize().padding(start = 16.dp, end = 8.dp, bottom = 8.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(Modifier.fillMaxWidth().defaultMinSize(minHeight = 56.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    stringResource(R.string.captcha_title), style = Type.dialogTitle, color = colors.text,
                    modifier = Modifier.weight(1f).semantics { heading() },
                )
                IconBtn(Icons.close, stringResource(R.string.action_close), onClose)
            }
            // the line gives the page its room while the keyboard is up (VK's text captcha; the review's F6)
            if (!WindowInsets.isImeVisible) {
                Text(stringResource(R.string.captcha_line), style = Type.sub, color = colors.muted, modifier = Modifier.padding(end = 8.dp))
            }
            // flush: VK's page gets the card's whole width (the review's F6)
            Card(Modifier.weight(1f).padding(end = 8.dp), flush = true) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    // the page stays composed between asks (its WebView loads the blank page), covered by the wait
                    page()
                    if (waiting) {
                        Column(
                            Modifier.fillMaxSize().background(colors.surface).padding(24.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(16.dp, Alignment.CenterVertically),
                        ) {
                            Loader(28.dp, colors.accent)
                            Text(
                                stringResource(R.string.captcha_waiting), style = Type.body, color = colors.text,
                                textAlign = TextAlign.Center, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                            )
                        }
                    } else if (loading) {
                        Loader(28.dp, colors.accent)
                    }
                }
            }
            TextBtn(modeText(R.string.captcha_cancel_stop, R.string.proxy_captcha_cancel_stop), onCancelAndStop, Modifier.align(Alignment.CenterHorizontally), danger = true)
        }
    }
}

/**
 * The page's own styles (B5h2's, in the screen's colours since B6b-4): VK's overlay, logo and type switch hidden, its card
 * transparent on the screen's, its words in [text] / [muted], its slider's track [raised] with an [accent] arrow, and VK's
 * cross hidden — «Отменить и выключить VPN» is the screen's one stop (a page whose classes changed shows VK's cross again, which
 * closes VK's own card and stops nothing; the review's F3).
 */
internal fun pageStyles(text: Color, muted: Color, raised: Color, accent: Color): String {
    fun css(color: Color) = String.format(java.util.Locale.ROOT, "#%06X", 0xFFFFFF and color.toArgb())
    return """
        (function() {
            const old = document.getElementById('csqtt-page-styles');
            if (old) old.remove();
            const style = document.createElement('style');
            style.id = 'csqtt-page-styles';
            style.innerHTML = `
                .vkc__VisuallyHiddenModalOverlay-module__host,
                .vkc__ModalOverlay-module__host,
                .vkc__KaleidoscopeScreen-module__logoBlock,
                .vkc__KaleidoscopeScreen-module__captchaId,
                .vkc__SliderCaptcha-module__descriptionLink,
                .vkc__SliderCaptcha-module__changeTypeButton,
                .vkc__ModalCardBase-module__dismiss {
                    display: none !important;
                }
                body, html, .vkc__ModalCard-module__host, .vkc__AppRoot-module__host, .vkui__root,
                .vkc__ModalCardBase-module__container {
                    background: transparent !important;
                    box-shadow: none !important;
                }
                .vkc__RefreshButton-module__text, .vkc__SliderCaptcha-module__description { color: ${css(text)} !important; }
                .vkc__SwipeButton-module__track { background-color: ${css(raised)} !important; }
                .vkc__SwipeButton-module__track span { color: ${css(accent)} !important; }
                body { color: ${css(muted)}; }
            `;
            document.head.appendChild(style);
        })();
    """.trimIndent()
}

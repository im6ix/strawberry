package ai.strawberry.browse

import android.annotation.SuppressLint
import android.content.Context
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.webkit.JavascriptInterface
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONTokener
import kotlin.coroutines.cancellation.CancellationException
import kotlin.coroutines.resume

/**
 * Real-Chromium tier. One offscreen WebView for the whole app run: cookies live in the app-wide
 * CookieManager, so a challenge cleared in the visible assist pass is gone for later loads.
 */
open class AndroidWebViewEngine(context: Context) : WebViewEngine {

    private val appContext = context.applicationContext
    private val detector = ChallengeDetector()
    private val adBlocker by lazy { AdBlocker.fromContext(appContext) }
    private val mutex = Mutex()

    private var current: WebView? = null
    @Volatile private var mainFrameStatus = 200
    @Volatile private var payload: CompletableDeferred<String?>? = null

    override suspend fun load(url: String, visible: Boolean): WebViewResult =
        withContext(Dispatchers.Main) {
            mutex.withLock {
                try {
                    loadLocked(url, visible)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    WebViewResult.Error(e.message ?: "webview failure")
                }
            }
        }

    /** The shared WebView, for loads and page controls. Call on the main thread. */
    fun webView(): WebView = obtainWebView()

    /** Destroys the hidden WebView on the main thread; safe when it was never created. */
    suspend fun close() {
        withContext(Dispatchers.Main.immediate) {
            mutex.withLock {
                current?.let { view ->
                    current = null
                    (view.parent as? ViewGroup)?.removeView(view)
                    view.destroy()
                }
            }
        }
    }

    /**
     * The shared WebView ready to be attached by Compose's AndroidView: visible, and detached
     * from any previous host so the one view can move screens in the same frame without hitting
     * "specified child already has a parent".
     */
    fun hostWebView(): WebView = obtainWebView().also { view ->
        (view.parent as? ViewGroup)?.removeView(view)
        view.visibility = View.VISIBLE
    }

    /**
     * InteractTool support: make sure [url] is loaded in the shared WebView, apply the action,
     * let lazy loaders fire, and re-extract the page. The tab is already opening for the human,
     * and the shared cookie jar carries any login into later fetches.
     */
    override suspend fun interact(url: String, action: String, selector: String?): WebViewResult =
        withContext(Dispatchers.Main) {
            mutex.withLock {
                try {
                    interactLocked(url, action, selector)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    WebViewResult.Error(e.message ?: "interact failure")
                }
            }
        }

    private suspend fun interactLocked(url: String, action: String, selector: String?): WebViewResult {
        val view = obtainWebView()
        // The browser tab is opening for the human before this call, so never hide it while loading.
        view.visibility = View.VISIBLE
        if (view.url != url) {
            // A challenge here reports Blocked at once (the tab is already opening for the human).
            when (val loaded = loadLocked(url, visible = false, keepVisible = true)) {
                is WebViewResult.Extracted -> Unit
                is WebViewResult.Blocked -> return loaded
                is WebViewResult.Error -> return loaded
            }
        }

        when (action) {
            "scroll_down" -> evaluateString(
                view,
                "window.scrollBy(0, Math.round(window.innerHeight * 0.9))",
            )
            "scroll_to_bottom" -> evaluateString(
                view,
                "window.scrollTo(0, (document.body ? document.body.scrollHeight : 0))",
            )
            "click" -> {
                val sel = selector?.trim().takeUnless { it.isNullOrEmpty() }
                    ?: return WebViewResult.Error("missing selector for click")
                val outcome = evaluateString(
                    view,
                    "(function(){var el=document.querySelector(${org.json.JSONObject.quote(sel)});" +
                        "if(!el)return \"MISSING\";el.click();return \"OK\"})()",
                )
                if (outcome == "MISSING") return WebViewResult.Error("no element matches the selector")
                if (outcome == null) return WebViewResult.Error("invalid selector")
            }
            else -> return WebViewResult.Error("unknown action: $action")
        }

        // Lazy loaders need a beat after the action before their content exists.
        delay(SETTLE_MS * 2)

        val html = withTimeoutOrNull(LOAD_TIMEOUT_MS) { evaluateString(view, HTML_SNIPPET) }
            ?: return WebViewResult.Error("extraction failed")
        val verdict = withContext(Dispatchers.Default) {
            detector.inspect(html.take(MAX_INSPECT_CHARS), mainFrameStatus)
        }
        return when (verdict) {
            is ChallengeVerdict.Ok -> {
                val json = runBridge(view) ?: return WebViewResult.Error("extraction failed")
                // A click can navigate; index the page under the URL the WebView actually landed on.
                runCatching { ExtractionJs.pageFrom(json, view.url ?: url) }
                    .map { WebViewResult.Extracted(it) }
                    .getOrElse { WebViewResult.Error("extraction failed") }
            }
            is ChallengeVerdict.Challenge -> WebViewResult.Blocked(verdict.reason)
            ChallengeVerdict.EmptyShell -> WebViewResult.Error("page not readable after the action")
        }
    }

    private suspend fun loadLocked(
        url: String,
        visible: Boolean,
        keepVisible: Boolean = false,
    ): WebViewResult {
        val view = obtainWebView()
        if (!keepVisible) view.visibility = if (visible) View.VISIBLE else View.INVISIBLE
        mainFrameStatus = 200
        payload = null

        // A visible assist load waits for the human to finish the check; it only ends on a clean
        // page, cancellation, or a fatal extraction failure. Hidden agent fetches keep the 20s cap.
        val deadline = if (visible) Long.MAX_VALUE else SystemClock.uptimeMillis() + LOAD_TIMEOUT_MS
        val finished = loadUrl(view, url)

        // Hidden fetches keep the 20s per-visit cap; a visible assist page waits for the human.
        if (visible) {
            finished.await()
        } else if (withTimeoutOrNull(LOAD_TIMEOUT_MS) { finished.await() } == null) {
            return WebViewResult.Error("load timeout")
        }
        delay(SETTLE_MS)

        var lastChallenge: String? = null
        while (true) {
            val html = try {
                withTimeout(LOAD_TIMEOUT_MS) { evaluateString(view, HTML_SNIPPET) }
            } catch (e: TimeoutCancellationException) {
                return WebViewResult.Error("load timeout")
            }
            if (html == null) return WebViewResult.Error("extraction failed")
            val verdict = withContext(Dispatchers.Default) {
                detector.inspect(html.take(MAX_INSPECT_CHARS), mainFrameStatus)
            }
            when (verdict) {
                is ChallengeVerdict.Ok -> {
                    val json = runBridge(view) ?: return WebViewResult.Error("extraction failed")
                    return runCatching { ExtractionJs.pageFrom(json, url) }
                        .map { WebViewResult.Extracted(it) }
                        .getOrElse { WebViewResult.Error("extraction failed") }
                }
                is ChallengeVerdict.Challenge -> {
                    // A visible load stays in the challenge page while the human solves it.
                    if (!visible) return WebViewResult.Blocked(verdict.reason)
                    lastChallenge = verdict.reason
                }
                ChallengeVerdict.EmptyShell -> Unit
            }

            if (visible) {
                delay(POLL_MS)
            } else {
                val remaining = deadline - SystemClock.uptimeMillis()
                if (remaining <= 0) {
                    return lastChallenge?.let { WebViewResult.Blocked(it) }
                        ?: WebViewResult.Error("load timeout")
                }
                delay(minOf(POLL_MS, remaining))
            }
        }
    }

    private fun loadUrl(view: WebView, url: String): CompletableDeferred<Unit> {
        val finished = CompletableDeferred<Unit>()
        view.webViewClient = pageClient { finished.complete(Unit) }
        view.loadUrl(url)
        return finished
    }

    private fun pageClient(onFinished: (() -> Unit)? = null): WebViewClient =
        object : WebViewClient() {
            override fun shouldInterceptRequest(
                view: WebView,
                request: WebResourceRequest,
            ): WebResourceResponse? =
                if (adBlocker.isBlocked(request.url.toString())) adBlocker.blockedResponse() else null

            override fun onPageFinished(view: WebView, url: String) {
                adBlocker.injectCosmeticStyle(view)
                onFinished?.invoke()
            }

            override fun onReceivedHttpError(
                view: WebView,
                request: WebResourceRequest,
                errorResponse: WebResourceResponse,
            ) {
                if (request.isForMainFrame) mainFrameStatus = errorResponse.statusCode
            }
        }

    @SuppressLint("SetJavaScriptEnabled")
    private fun obtainWebView(): WebView {
        current?.let { return it }
        val view = WebView(appContext).also { web ->
            web.settings.javaScriptEnabled = true
            web.settings.domStorageEnabled = true
            web.addJavascriptInterface(Bridge(), ExtractionJs.BRIDGE_NAME)
            web.webViewClient = pageClient()
        }
        current = view
        return view
    }

    private suspend fun runBridge(view: WebView): String? {
        val result = CompletableDeferred<String?>()
        payload = result
        view.evaluateJavascript(ExtractionJs.BRIDGE, null)
        return withTimeoutOrNull(BRIDGE_TIMEOUT_MS) { result.await() }
    }

    private suspend fun evaluateString(view: WebView, script: String): String? =
        suspendCancellableCoroutine { continuation ->
            view.evaluateJavascript(script) { raw -> continuation.resume(unquote(raw)) }
        }

    private fun unquote(raw: String?): String? {
        if (raw == null || raw == "null") return null
        return runCatching { JSONTokener(raw).nextValue() as? String }.getOrNull()
    }

    private inner class Bridge {
        @JavascriptInterface
        fun post(json: String) {
            payload?.complete(json)
        }

        @JavascriptInterface
        fun error(message: String) {
            payload?.complete(null)
        }
    }

    companion object {
        const val LOAD_TIMEOUT_MS = 20_000L
        const val SETTLE_MS = 1_500L
        const val POLL_MS = 500L
        private const val BRIDGE_TIMEOUT_MS = 5_000L
        private const val MAX_INSPECT_CHARS = 2_000_000
        private const val HTML_SNIPPET =
            "(function(){return document.documentElement ? document.documentElement.outerHTML : \"\"})()"
    }
}

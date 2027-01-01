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
     * BrowserTool support: ensure [url] is loaded in the shared WebView, run [action] from
     * [BrowserActionJs], wait for navigation/DOM settle, and return a fresh semantic snapshot.
     */
    override suspend fun browserAction(
        url: String,
        action: String,
        ref: String?,
        text: String?,
        option: String?,
        visible: Boolean,
    ): BrowserResult =
        withContext(Dispatchers.Main) {
            mutex.withLock {
                try {
                    browserActionLocked(url, action, ref, text, option, visible)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    BrowserResult.Error(e.message ?: "browser action failure")
                }
            }
        }

    private suspend fun browserActionLocked(
        url: String,
        action: String,
        ref: String?,
        text: String?,
        option: String?,
        visible: Boolean,
    ): BrowserResult {
        val view = obtainWebView()
        view.visibility = if (visible) View.VISIBLE else View.INVISIBLE
        val isNavAction = action == BrowserActionJs.ACTION_BACK ||
            action == BrowserActionJs.ACTION_FORWARD ||
            action == BrowserActionJs.ACTION_REFRESH

        if (view.url != url && (!isNavAction || view.url.isNullOrBlank())) {
            when (val loaded = loadLocked(url, visible = false, keepVisible = visible)) {
                is WebViewResult.Extracted -> Unit
                is WebViewResult.Blocked -> return BrowserResult.Blocked(loaded.reason)
                is WebViewResult.Error -> return BrowserResult.Error(loaded.reason)
            }
        }

        val mutatesPage = action != BrowserActionJs.ACTION_SNAPSHOT
        when (action) {
            BrowserActionJs.ACTION_SNAPSHOT -> Unit
            BrowserActionJs.ACTION_BACK -> {
                if (!view.canGoBack()) return BrowserResult.Error("no previous page in history")
                view.goBack()
            }
            BrowserActionJs.ACTION_FORWARD -> {
                if (!view.canGoForward()) return BrowserResult.Error("no next page in history")
                view.goForward()
            }
            BrowserActionJs.ACTION_REFRESH -> view.reload()
            else -> {
                val raw = withTimeoutOrNull(BRIDGE_TIMEOUT_MS) {
                    evaluateString(view, BrowserActionJs.script(action, ref, text, option))
                }
                when (val outcome = BrowserActionJs.parseOutcome(raw)) {
                    ActionOutcome.Ok -> Unit
                    is ActionOutcome.Error -> return BrowserResult.Error(outcome.reason)
                }
            }
        }

        if (mutatesPage) {
            waitForSettle(view)
        }

        val html = withTimeoutOrNull(LOAD_TIMEOUT_MS) { evaluateString(view, HTML_SNIPPET) }
            ?: return BrowserResult.Error("snapshot extraction failed")
        val verdict = withContext(Dispatchers.Default) {
            detector.inspect(html.take(MAX_INSPECT_CHARS), mainFrameStatus)
        }
        return when (verdict) {
            is ChallengeVerdict.Ok -> {
                val snapRaw = withTimeoutOrNull(BRIDGE_TIMEOUT_MS) {
                    evaluateString(view, SnapshotJs.SNIPPET)
                } ?: return BrowserResult.Error("snapshot extraction failed")
                val actualUrl = view.url ?: url
                val snapshot = runCatching { SnapshotJs.parse(snapRaw, actualUrl) }
                    .getOrElse { return BrowserResult.Error("snapshot parse failed") }
                val page = runBridge(view)
                    ?.let { json -> runCatching { ExtractionJs.pageFrom(json, actualUrl) }.getOrNull() }
                    ?: ExtractedPage("", snapshot.url, snapshot.title, snapshot.snapshot, emptyList())
                BrowserResult.Snapshot(snapshot, page)
            }
            is ChallengeVerdict.Challenge -> BrowserResult.Blocked(verdict.reason)
            ChallengeVerdict.EmptyShell -> BrowserResult.Error("page not readable after the action")
        }
    }

    private suspend fun waitForSettle(view: WebView) {
        delay(ACTION_SETTLE_MS)
        val deadline = SystemClock.uptimeMillis() + SETTLE_TIMEOUT_MS
        while (SystemClock.uptimeMillis() < deadline) {
            val ready = evaluateString(view, "document.readyState") == "complete"
            if (view.progress >= 100 && ready) break
            delay(SETTLE_POLL_MS)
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
    @Suppress("DEPRECATION")
    private fun obtainWebView(): WebView {
        current?.let { return it }
        val view = WebView(appContext).also { web ->
            web.settings.javaScriptEnabled = true
            web.settings.domStorageEnabled = true
            web.settings.saveFormData = false
            web.settings.setSupportMultipleWindows(false)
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
        private const val ACTION_SETTLE_MS = 600L
        private const val SETTLE_TIMEOUT_MS = 5_000L
        private const val SETTLE_POLL_MS = 200L
        private const val BRIDGE_TIMEOUT_MS = 5_000L
        private const val MAX_INSPECT_CHARS = 2_000_000
        private const val HTML_SNIPPET =
            "(function(){return document.documentElement ? document.documentElement.outerHTML : \"\"})()"
    }
}

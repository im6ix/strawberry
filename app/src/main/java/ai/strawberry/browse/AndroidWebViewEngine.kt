package ai.strawberry.browse

import android.annotation.SuppressLint
import android.content.Context
import android.os.SystemClock
import android.view.View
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

    /** The shared WebView, for the assist dialog to display. Call on the main thread. */
    fun webView(): WebView = obtainWebView()

    private suspend fun loadLocked(url: String, visible: Boolean): WebViewResult {
        val view = obtainWebView()
        view.visibility = if (visible) View.VISIBLE else View.INVISIBLE
        mainFrameStatus = 200
        payload = null

        val deadline = SystemClock.uptimeMillis() + LOAD_TIMEOUT_MS
        val finished = loadUrl(view, url)

        if (withTimeoutOrNull(LOAD_TIMEOUT_MS) { finished.await() } == null) {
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

            val remaining = deadline - SystemClock.uptimeMillis()
            if (remaining <= 0) {
                return lastChallenge?.let { WebViewResult.Blocked(it) }
                    ?: WebViewResult.Error("load timeout")
            }
            delay(minOf(POLL_MS, remaining))
        }
    }

    private fun loadUrl(view: WebView, url: String): CompletableDeferred<Unit> {
        val finished = CompletableDeferred<Unit>()
        view.webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView, url: String) {
                finished.complete(Unit)
            }

            override fun onReceivedHttpError(
                view: WebView,
                request: WebResourceRequest,
                errorResponse: WebResourceResponse,
            ) {
                if (request.isForMainFrame) mainFrameStatus = errorResponse.statusCode
            }
        }
        view.loadUrl(url)
        return finished
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun obtainWebView(): WebView {
        current?.let { return it }
        val view = WebView(appContext).also { web ->
            web.settings.javaScriptEnabled = true
            web.settings.domStorageEnabled = true
            web.addJavascriptInterface(Bridge(), ExtractionJs.BRIDGE_NAME)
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

package ai.strawberry.browse

import ai.strawberry.agent.ActivityEvent
import ai.strawberry.agent.PageCache
import java.net.URI

sealed class WebViewResult {
    data class Extracted(val page: ExtractedPage) : WebViewResult()
    data class Blocked(val reason: String) : WebViewResult()
    data class Error(val reason: String) : WebViewResult()
}

sealed class BrowserResult {
    data class Snapshot(val snapshot: BrowserSnapshot, val page: ExtractedPage) : BrowserResult()
    data class Blocked(val reason: String) : BrowserResult()
    data class Error(val reason: String) : BrowserResult()
}

interface WebViewEngine {
    suspend fun load(url: String, visible: Boolean): WebViewResult

    /**
     * Drives the shared WebView on a page: loads [url] if needed, runs [action] from
     * [BrowserActionJs], waits for navigation/DOM settle, and returns a fresh semantic snapshot
     * plus extracted page text.
     */
    suspend fun browserAction(
        url: String,
        action: String,
        ref: String? = null,
        text: String? = null,
        option: String? = null,
        visible: Boolean = true,
    ): BrowserResult
}

sealed class PageOutcome {
    data class Extracted(val page: ExtractedPage) : PageOutcome()
    data class Failed(val reason: String) : PageOutcome()
}

class FetchEngine(
    private val fast: FastFetcher,
    private val web: WebViewEngine,
    private val detector: ChallengeDetector,
    private val cache: PageCache,
    private val assist: AssistGateway,
) {

    suspend fun fetch(url: String, onActivity: (ActivityEvent) -> Unit): PageOutcome {
        cache.get(url)?.let { return PageOutcome.Extracted(it) }

        if (!isHttpUrl(url)) return fail(url, "invalid url", onActivity)

        when (val result = fast.fetch(url)) {
            is FastFetchResult.Html -> {
                if (detector.inspect(result.html, result.status) is ChallengeVerdict.Ok) {
                    val text = PageTextExtractor.extract(result.html, url)
                    return PageOutcome.Extracted(
                        cache.put(ExtractedPage("", url, text.title, text.text, text.links)),
                    )
                }
                // Challenge and EmptyShell both fall through to the WebView tier.
            }
            is FastFetchResult.Error -> Unit // includes 403/503: the WebView tier gets the next try.
        }

        return when (val loaded = web.load(url, visible = false)) {
            is WebViewResult.Extracted -> PageOutcome.Extracted(cache.put(loaded.page))
            is WebViewResult.Blocked -> assistAndReload(url, loaded.reason, onActivity)
            is WebViewResult.Error -> fail(url, loaded.reason, onActivity)
        }
    }

    private suspend fun assistAndReload(
        url: String,
        blockReason: String,
        onActivity: (ActivityEvent) -> Unit,
    ): PageOutcome {
        onActivity(ActivityEvent.Stuck(url))
        if (!assist.request(url)) return fail(url, blockReason, onActivity)

        // Hidden reload: the human already finished, so a still-blocked page must fail fast
        // back to the model instead of polling a visible challenge page forever.
        return when (val loaded = web.load(url, visible = false)) {
            is WebViewResult.Extracted -> {
                onActivity(ActivityEvent.Resumed(url))
                PageOutcome.Extracted(cache.put(loaded.page))
            }
            is WebViewResult.Blocked -> fail(url, loaded.reason, onActivity)
            is WebViewResult.Error -> fail(url, loaded.reason, onActivity)
        }
    }

    private fun fail(
        url: String,
        reason: String,
        onActivity: (ActivityEvent) -> Unit,
    ): PageOutcome.Failed {
        onActivity(ActivityEvent.VisitFailed(url, reason))
        return PageOutcome.Failed(reason)
    }

    private fun isHttpUrl(url: String): Boolean {
        val uri = runCatching { URI(url) }.getOrNull() ?: return false
        val scheme = uri.scheme?.lowercase()
        return (scheme == "http" || scheme == "https") && !uri.host.isNullOrEmpty()
    }
}

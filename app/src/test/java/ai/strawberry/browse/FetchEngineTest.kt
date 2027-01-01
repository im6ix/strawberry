package ai.strawberry.browse

import ai.strawberry.agent.ActivityEvent
import ai.strawberry.agent.PageCache
import ai.strawberry.runSuspending
import java.io.IOException
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class FetchEngineTest {

    private val url = "https://example.com/article"

    private val readableHtml = """
        <html><head><title>Strawberry season</title></head>
        <body><h1>Strawberries</h1><p>Ripe berries arrive in June.</p><a href="/next">Next</a></body></html>
    """.trimIndent()

    private val challengeHtml = "<html><body><p>Just a moment...</p></body></html>"

    // No MockWebServer: an OkHttp interceptor feeds FastFetcher canned tier results.
    private class FakeFast(script: (String) -> FastFetchResult) {
        var calls = 0
        val fetcher: FastFetcher = FastFetcher(
            OkHttpClient.Builder().addInterceptor { chain ->
                calls++
                when (val result = script(chain.request().url.toString())) {
                    is FastFetchResult.Html -> Response.Builder()
                        .request(chain.request())
                        .protocol(Protocol.HTTP_1_1)
                        .code(result.status)
                        .message("fake")
                        .body(result.html.toResponseBody("text/html".toMediaType()))
                        .build()
                    is FastFetchResult.Error -> throw IOException(result.reason)
                }
            }.build(),
        )
    }

    private class FakeWeb(vararg results: WebViewResult) : WebViewEngine {
        val loads = mutableListOf<Pair<String, Boolean>>()
        private val queue = results.toMutableList()

        override suspend fun load(url: String, visible: Boolean): WebViewResult {
            loads += url to visible
            return queue.removeAt(0)
        }

        override suspend fun browserAction(
            url: String,
            action: String,
            ref: String?,
            text: String?,
            option: String?,
            visible: Boolean,
        ): BrowserResult = error("not used")
    }

    private class FakeAssist(private val grant: Boolean) : AssistGateway {
        val requests = mutableListOf<String>()

        override suspend fun request(url: String): Boolean {
            requests += url
            return grant
        }
    }

    private fun engine(
        fast: FakeFast,
        web: FakeWeb,
        cache: PageCache = PageCache(),
        assist: AssistGateway = FakeAssist(false),
    ): FetchEngine = FetchEngine(fast.fetcher, web, ChallengeDetector(), cache, assist)

    private fun fetch(
        engine: FetchEngine,
        url: String = this.url,
        events: MutableList<ActivityEvent> = mutableListOf(),
    ): PageOutcome = runSuspending { engine.fetch(url, events::add) }

    @Test
    fun `readable fast page skips webview`() {
        val fast = FakeFast { FastFetchResult.Html(readableHtml, 200) }
        val web = FakeWeb()

        val outcome = fetch(engine(fast, web))

        val page = (outcome as PageOutcome.Extracted).page
        assertEquals("p1", page.pageId)
        assertEquals(url, page.url)
        assertEquals("Strawberry season", page.title)
        assertTrue(page.text.contains("Ripe berries"))
        assertEquals(1, fast.calls)
        assertEquals(0, web.loads.size)
    }

    @Test
    fun `challenge routes to webview`() {
        val fast = FakeFast { FastFetchResult.Html(challengeHtml, 200) }
        val webPage = ExtractedPage("", url, "After JS", "rendered text", emptyList())
        val web = FakeWeb(WebViewResult.Extracted(webPage))

        val outcome = fetch(engine(fast, web))

        assertEquals("After JS", (outcome as PageOutcome.Extracted).page.title)
        assertEquals(listOf(url to false), web.loads)
        assertEquals(1, fast.calls)
    }

    @Test
    fun `login page asks assist and resumes with the authenticated page`() {
        val loginHtml = """
            <html><head><title>Sign in</title></head><body>
            <form action="/login"><h1>Sign in</h1>
            <input type="password" name="password"><button>Log in</button></form>
            </body></html>
        """.trimIndent()
        val fast = FakeFast { FastFetchResult.Html(loginHtml, 200) }
        val authenticated = ExtractedPage("", url, "Members only", "welcome back", emptyList())
        val web = FakeWeb(WebViewResult.Blocked("login required"), WebViewResult.Extracted(authenticated))
        val assist = FakeAssist(grant = true)
        val events = mutableListOf<ActivityEvent>()

        val outcome = fetch(engine(fast, web, assist = assist), events = events)

        assertEquals("Members only", (outcome as PageOutcome.Extracted).page.title)
        assertEquals(listOf(url to false, url to false), web.loads)
        assertEquals(listOf(url), assist.requests)
        assertEquals(listOf(ActivityEvent.Stuck(url), ActivityEvent.Resumed(url)), events)
    }

    @Test
    fun `empty shell routes to webview`() {
        val shellHtml = "<html><body><div id=\"root\"></div>" +
            "<script>1</script><script>2</script><script>3</script>" +
            "<script>4</script><script>5</script><script>6</script></body></html>"
        val fast = FakeFast { FastFetchResult.Html(shellHtml, 200) }
        val webPage = ExtractedPage("", url, "Rendered", "js content", emptyList())
        val web = FakeWeb(WebViewResult.Extracted(webPage))

        val outcome = fetch(engine(fast, web))

        assertEquals("Rendered", (outcome as PageOutcome.Extracted).page.title)
        assertEquals(listOf(url to false), web.loads)
    }

    @Test
    fun `webview blocked asks assist then reloads hidden`() {
        val fast = FakeFast { FastFetchResult.Html(challengeHtml, 200) }
        val reloaded = ExtractedPage("", url, "Cleared", "cleared text", emptyList())
        val web = FakeWeb(WebViewResult.Blocked("captcha"), WebViewResult.Extracted(reloaded))
        val assist = FakeAssist(grant = true)
        val events = mutableListOf<ActivityEvent>()

        val outcome = fetch(engine(fast, web, assist = assist), events = events)

        assertEquals("Cleared", (outcome as PageOutcome.Extracted).page.title)
        assertEquals(listOf(url to false, url to false), web.loads)
        assertEquals(listOf(url), assist.requests)
        assertEquals(listOf(ActivityEvent.Stuck(url), ActivityEvent.Resumed(url)), events)
    }

    @Test
    fun `still blocked after assist fails the page instead of waiting`() {
        val fast = FakeFast { FastFetchResult.Html(challengeHtml, 200) }
        val web = FakeWeb(WebViewResult.Blocked("captcha"), WebViewResult.Blocked("captcha"))
        val assist = FakeAssist(grant = true)
        val events = mutableListOf<ActivityEvent>()

        val outcome = fetch(engine(fast, web, assist = assist), events = events)

        assertTrue("expected Failed, was $outcome", outcome is PageOutcome.Failed)
        assertEquals("captcha", (outcome as PageOutcome.Failed).reason)
        assertEquals(listOf(url to false, url to false), web.loads)
        assertEquals(
            listOf(ActivityEvent.Stuck(url), ActivityEvent.VisitFailed(url, "captcha")),
            events,
        )
    }

    @Test
    fun `assist declined fails the page`() {
        val fast = FakeFast { FastFetchResult.Html(challengeHtml, 200) }
        val web = FakeWeb(WebViewResult.Blocked("captcha"))
        val assist = FakeAssist(grant = false)
        val events = mutableListOf<ActivityEvent>()

        val outcome = fetch(engine(fast, web, assist = assist), events = events)

        assertTrue("expected Failed, was $outcome", outcome is PageOutcome.Failed)
        assertEquals(listOf(url to false), web.loads)
        assertEquals(listOf(url), assist.requests)
        assertEquals(listOf(ActivityEvent.Stuck(url), ActivityEvent.VisitFailed(url, "captcha")), events)
    }

    @Test
    fun `fast and web both fail yields Failed`() {
        val fast = FakeFast { FastFetchResult.Error("HTTP 503") }
        val web = FakeWeb(WebViewResult.Error("load timeout"))
        val assist = FakeAssist(grant = true)

        val outcome = fetch(engine(fast, web, assist = assist))

        assertEquals(PageOutcome.Failed("load timeout"), outcome)
        assertEquals(1, fast.calls)
        assertEquals(listOf(url to false), web.loads)
        assertEquals(0, assist.requests.size)
    }

    @Test
    fun `second fetch of same url hits cache`() {
        val fast = FakeFast { FastFetchResult.Html(readableHtml, 200) }
        val web = FakeWeb()
        val engine = engine(fast, web)

        val first = fetch(engine) as PageOutcome.Extracted
        val second = fetch(engine) as PageOutcome.Extracted

        assertEquals(1, fast.calls)
        assertEquals(0, web.loads.size)
        assertEquals(first.page.pageId, second.page.pageId)
        assertEquals("p1", second.page.pageId)
    }

    @Test
    fun `malformed url never reaches tiers`() {
        val fast = FakeFast { FastFetchResult.Html(readableHtml, 200) }
        val web = FakeWeb()
        val assist = FakeAssist(grant = true)
        val engine = engine(fast, web, assist = assist)

        for (bad in listOf("not a url", "ftp://example.com/x", "https://", "example.com/page")) {
            val outcome = fetch(engine, url = bad)
            assertTrue("expected Failed for $bad, was $outcome", outcome is PageOutcome.Failed)
        }

        assertEquals(0, fast.calls)
        assertEquals(0, web.loads.size)
        assertEquals(0, assist.requests.size)
    }

}

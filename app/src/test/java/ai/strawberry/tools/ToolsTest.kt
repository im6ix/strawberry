package ai.strawberry.tools

import ai.strawberry.agent.ActivityEvent
import ai.strawberry.agent.PageCache
import ai.strawberry.agent.RunContext
import ai.strawberry.browse.AssistGateway
import ai.strawberry.browse.ChallengeDetector
import ai.strawberry.browse.ExtractedPage
import ai.strawberry.browse.FastFetchResult
import ai.strawberry.browse.FastFetcher
import ai.strawberry.browse.FetchEngine
import ai.strawberry.browse.WebViewEngine
import ai.strawberry.browse.WebViewResult
import ai.strawberry.search.DdgSearcher
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.coroutines.Continuation
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.startCoroutine
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ToolsTest {

    private val url = "https://example.com/article"

    private val readableHtml = """
        <html><head><title>Strawberry season</title></head>
        <body><p>Ripe berries arrive in June.</p>
        <a href="/next">Next</a><a href="https://other.test/x">Other</a></body></html>
    """.trimIndent()

    private val searchHtml = """
        <table>
        <tr><td><a class="result-link" href="https://example.com/a">First hit</a></td></tr>
        <tr><td class="result-snippet">First snippet</td></tr>
        <tr><td><a class="result-link" href="https://example.com/b">Second hit</a></td></tr>
        <tr><td class="result-snippet">Second snippet</td></tr>
        </table>
    """.trimIndent()

    private val batteryText = """
        Intro line
        The battery drains fast.
        Middle line
        Replace the battery yearly.
        Outro line
    """.trimIndent()

    // No network: canned HTTP through an OkHttp interceptor, scripted WebView tier.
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
        private val queue = results.toMutableList()

        override suspend fun load(url: String, visible: Boolean): WebViewResult = queue.removeAt(0)

        override suspend fun interact(url: String, action: String, selector: String?): WebViewResult =
            error("not used")
    }

    private class FakeAssist : AssistGateway {
        override suspend fun request(url: String): Boolean = false
    }

    private fun engine(fast: FakeFast, cache: PageCache, web: FakeWeb = FakeWeb()): FetchEngine =
        FetchEngine(fast.fetcher, web, ChallengeDetector(), cache, FakeAssist())

    private fun context(
        cache: PageCache = PageCache(),
        events: MutableList<ActivityEvent> = mutableListOf(),
    ): RunContext = RunContext(cache, emit = { events += it })

    private fun searcher(code: Int, body: String): DdgSearcher = DdgSearcher(
        OkHttpClient.Builder().addInterceptor { chain ->
            Response.Builder()
                .request(chain.request())
                .protocol(Protocol.HTTP_1_1)
                .code(code)
                .message("fake")
                .body(body.toResponseBody("text/html".toMediaType()))
                .build()
        }.build(),
        "https://fake.invalid/lite/?q=",
    )

    @Test
    fun `visit tool rejects url without scheme`() {
        val fast = FakeFast { FastFetchResult.Html(readableHtml, 200) }
        val cache = PageCache()
        val tool = VisitTool(engine(fast, cache))

        val result = runSuspending {
            tool.execute(JSONObject().put("url", "example.com"), context(cache))
        }

        assertFalse(result.ok)
        val error = result.json.getString("error")
        assertTrue("expected 'bad url' prefix, was '$error'", error.startsWith("bad url"))
        assertEquals(0, fast.calls)
    }

    @Test
    fun `visit returns page_id text and links json`() {
        val fast = FakeFast { FastFetchResult.Html(readableHtml, 200) }
        val cache = PageCache()
        val events = mutableListOf<ActivityEvent>()
        val tool = VisitTool(engine(fast, cache))

        val result = runSuspending {
            tool.execute(JSONObject().put("url", url), context(cache, events))
        }

        assertTrue(result.json.toString(), result.ok)
        assertEquals("p1", result.json.getString("page_id"))
        assertEquals("Strawberry season", result.json.getString("title"))
        assertTrue(result.json.getString("text").contains("Ripe berries"))

        val links = result.json.getJSONArray("links")
        assertEquals(2, links.length())
        assertEquals("Next", links.getJSONObject(0).getString("text"))
        assertEquals("https://example.com/next", links.getJSONObject(0).getString("url"))
        assertEquals("Other", links.getJSONObject(1).getString("text"))
        assertEquals("https://other.test/x", links.getJSONObject(1).getString("url"))

        assertTrue(events.contains(ActivityEvent.Visiting(url)))
    }

    @Test
    fun `visit failure is error result with skip hint`() {
        val fast = FakeFast { FastFetchResult.Error("HTTP 503") }
        val web = FakeWeb(WebViewResult.Error("load timeout"))
        val cache = PageCache()
        val tool = VisitTool(engine(fast, cache, web))

        val result = runSuspending {
            tool.execute(JSONObject().put("url", url), context(cache))
        }

        assertFalse(result.ok)
        val error = result.json.getString("error")
        assertTrue("expected reason, was '$error'", error.contains("load timeout"))
        assertTrue("expected skip hint, was '$error'", error.lowercase().contains("skip"))
    }

    @Test
    fun `web_search returns hits array`() {
        val events = mutableListOf<ActivityEvent>()
        val tool = WebSearchTool(searcher(200, searchHtml))

        val result = runSuspending {
            tool.execute(JSONObject().put("query", "strawberry season"), context(events = events))
        }

        assertTrue(result.json.toString(), result.ok)
        val results = result.json.getJSONArray("results")
        assertEquals(2, results.length())
        assertEquals("First hit", results.getJSONObject(0).getString("title"))
        assertEquals("https://example.com/a", results.getJSONObject(0).getString("url"))
        assertEquals("First snippet", results.getJSONObject(0).getString("snippet"))
        assertFalse(result.json.has("note"))
        assertEquals(ActivityEvent.Searching("strawberry season"), events.single())

        val anomaly = WebSearchTool(searcher(500, ""))
        val failed = runSuspending {
            anomaly.execute(JSONObject().put("query", "strawberry season"), context())
        }

        assertFalse(failed.ok)
        assertTrue(failed.json.has("results"))
        assertTrue(failed.json.has("note"))
    }

    @Test
    fun `find_on_page returns matches with context`() {
        val cache = PageCache()
        val page = cache.put(
            ExtractedPage("", "https://example.com/battery", "Battery", batteryText, emptyList()),
        )
        val tool = FindOnPageTool()

        val result = runSuspending {
            tool.execute(
                JSONObject().put("page_id", page.pageId).put("needle", "battery"),
                context(cache),
            )
        }

        assertTrue(result.json.toString(), result.ok)
        val matches = result.json.getJSONArray("matches")
        assertEquals(2, matches.length())

        val first = matches.getJSONObject(0)
        assertEquals("The battery drains fast.", first.getString("line"))
        assertEquals("Intro line", first.getString("before"))
        assertEquals("Middle line", first.getString("after"))

        val second = matches.getJSONObject(1)
        assertEquals("Replace the battery yearly.", second.getString("line"))
        assertEquals("Middle line", second.getString("before"))
        assertEquals("Outro line", second.getString("after"))

        val unknown = runSuspending {
            tool.execute(
                JSONObject().put("page_id", "p99").put("needle", "battery"),
                context(cache),
            )
        }

        assertFalse(unknown.ok)
        assertTrue(unknown.json.getString("error").contains("unknown"))
    }

    @Test
    fun `find_on_page is case-insensitive`() {
        val cache = PageCache()
        val page = cache.put(
            ExtractedPage("", "https://example.com/battery", "Battery", batteryText, emptyList()),
        )

        val result = runSuspending {
            FindOnPageTool().execute(
                JSONObject().put("page_id", page.pageId).put("needle", "BATTERY"),
                context(cache),
            )
        }

        assertTrue(result.json.toString(), result.ok)
        assertEquals(2, result.json.getJSONArray("matches").length())
    }

    @Test
    fun `find_on_page builds sentence windows on single-line text`() {
        val cache = PageCache()
        val page = cache.put(
            ExtractedPage(
                "",
                "https://example.com/battery",
                "Battery",
                "Intro sentence. The battery drains fast. Outro sentence.",
                emptyList(),
            ),
        )

        val result = runSuspending {
            FindOnPageTool().execute(
                JSONObject().put("page_id", page.pageId).put("needle", "battery"),
                context(cache),
            )
        }

        assertTrue(result.json.toString(), result.ok)
        val matches = result.json.getJSONArray("matches")
        assertEquals(1, matches.length())
        val match = matches.getJSONObject(0)
        assertEquals("The battery drains fast.", match.getString("line"))
        assertEquals("Intro sentence.", match.getString("before"))
        assertEquals("Outro sentence.", match.getString("after"))
    }

    @Test
    fun `missing arguments yield error results`() {
        val cache = PageCache()
        val tools = listOf(
            WebSearchTool(searcher(200, searchHtml)),
            VisitTool(engine(FakeFast { FastFetchResult.Html(readableHtml, 200) }, cache)),
            FindOnPageTool(),
        )

        for (tool in tools) {
            val result = runSuspending { tool.execute(JSONObject(), context(cache)) }
            assertFalse("${tool.name} should reject missing arguments", result.ok)
        }
    }

    @Test
    fun `tool schemas match spec`() {
        val expected = JSONArray(
            """
            [
              {"type": "function", "function": {
                "name": "web_search",
                "description": "Search the web (DuckDuckGo). Returns up to 10 results with title, url and snippet. Use to get seed URLs; then visit() the promising ones.",
                "parameters": {"type": "object", "properties": {
                  "query": {"type": "string"}}, "required": ["query"]}}},
              {"type": "function", "function": {
                "name": "visit",
                "description": "Open a URL and read the page. Returns the page title, its readable text (truncated), up to 30 outbound links, and a page_id usable with find_on_page. If a page fails, skip it and continue.",
                "parameters": {"type": "object", "properties": {
                  "url": {"type": "string"}}, "required": ["url"]}}},
              {"type": "function", "function": {
                "name": "find_on_page",
                "description": "Search within a page you already visited, by its page_id. Returns matching lines with context. Cheaper than visiting again.",
                "parameters": {"type": "object", "properties": {
                  "page_id": {"type": "string"},
                  "needle": {"type": "string"}}, "required": ["page_id", "needle"]}}}
            ]
            """.trimIndent(),
        )
        val tools = listOf(
            WebSearchTool(searcher(200, searchHtml)),
            VisitTool(engine(FakeFast { FastFetchResult.Html(readableHtml, 200) }, PageCache())),
            FindOnPageTool(),
        )

        tools.forEachIndexed { i, tool ->
            assertEquals(expected.getJSONObject(i).toString(), tool.schema().toString())
        }
    }

    private fun <T> runSuspending(block: suspend () -> T): T {
        var outcome: Result<T>? = null
        val done = CountDownLatch(1)
        block.startCoroutine(
            Continuation(EmptyCoroutineContext) { result ->
                outcome = result
                done.countDown()
            },
        )
        assertTrue("tool did not finish", done.await(10, TimeUnit.SECONDS))
        return outcome!!.getOrThrow()
    }
}

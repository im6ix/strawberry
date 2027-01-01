package ai.strawberry.tools

import ai.strawberry.agent.ActivityEvent
import ai.strawberry.agent.PageCache
import ai.strawberry.agent.RunContext
import ai.strawberry.browse.BrowserActionJs
import ai.strawberry.browse.BrowserResult
import ai.strawberry.browse.BrowserSnapshot
import ai.strawberry.browse.ExtractedPage
import ai.strawberry.browse.WebViewEngine
import ai.strawberry.browse.WebViewResult
import kotlinx.coroutines.test.runTest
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
class BrowserToolTest {

    @Test
    fun `snapshot forwards to engine, updates cache, and returns semantic snapshot`() = runTest {
        val cache = PageCache()
        val initial = cache.put(makePage("Initial", "initial text"))
        val engine = FakeBrowserEngine()
        val tool = BrowserTool(engine, visible = true)

        val result = tool.execute(
            JSONObject().put("page_id", initial.pageId).put("action", BrowserActionJs.ACTION_SNAPSHOT),
            RunContext(cache, emit = {}),
        )

        assertTrue(result.ok)
        assertEquals(initial.pageId, result.json.getString("page_id"))
        assertEquals("https://shop.example/reviews", result.json.getString("url"))
        assertEquals("Reviews", result.json.getString("title"))
        assertTrue(result.json.getString("snapshot").contains("""button "Next" [ref=e1]"""))
        assertEquals("https://shop.example/reviews", engine.lastCall!!.url)
        assertEquals("snapshot", engine.lastCall!!.action)
        assertTrue(engine.lastCall!!.visible)
        assertEquals("Reviews", cache.getById(initial.pageId)!!.title)
    }

    @Test
    fun `click, type, select, press pass ref, text, and option through`() = runTest {
        val cache = PageCache()
        val page = cache.put(makePage("Form", "text"))
        val engine = FakeBrowserEngine()
        val tool = BrowserTool(engine, visible = false)

        val typeRes = tool.execute(
            JSONObject()
                .put("page_id", page.pageId)
                .put("action", BrowserActionJs.ACTION_TYPE)
                .put("ref", "e2")
                .put("text", "calculus"),
            RunContext(cache, emit = {}),
        )
        assertTrue(typeRes.ok)
        assertEquals("e2", engine.lastCall!!.ref)
        assertEquals("calculus", engine.lastCall!!.text)
        assertFalse(engine.lastCall!!.visible)

        val selRes = tool.execute(
            JSONObject()
                .put("page_id", page.pageId)
                .put("action", BrowserActionJs.ACTION_SELECT)
                .put("ref", "e3")
                .put("option", "Spring"),
            RunContext(cache, emit = {}),
        )
        assertTrue(selRes.ok)
        assertEquals("Spring", engine.lastCall!!.option)
    }

    @Test
    fun `validates missing page_id, ref, text, and option before calling engine`() = runTest {
        val cache = PageCache()
        val page = cache.put(makePage("Form", "text"))
        val engine = FakeBrowserEngine()
        val tool = BrowserTool(engine)

        assertFalse(
            tool.execute(JSONObject().put("page_id", "p99").put("action", "snapshot"), RunContext(cache, emit = {})).ok,
        )
        assertFalse(
            tool.execute(JSONObject().put("page_id", page.pageId).put("action", "click"), RunContext(cache, emit = {})).ok,
        )
        assertFalse(
            tool.execute(
                JSONObject().put("page_id", page.pageId).put("action", "type").put("ref", "e1"),
                RunContext(cache, emit = {}),
            ).ok,
        )
        assertFalse(
            tool.execute(
                JSONObject().put("page_id", page.pageId).put("action", "select").put("ref", "e1"),
                RunContext(cache, emit = {}),
            ).ok,
        )
        assertFalse(
            tool.execute(
                JSONObject().put("page_id", page.pageId).put("action", "press"),
                RunContext(cache, emit = {}),
            ).ok,
        )
        assertEquals(null, engine.lastCall)
    }

    @Test
    fun `emits Interacting activity and surfaces blocked or error results`() = runTest {
        val cache = PageCache()
        val page = cache.put(makePage("Reviews", "text"))
        val events = mutableListOf<ActivityEvent>()
        val engine = FakeBrowserEngine().apply {
            result = BrowserResult.Blocked("captcha")
        }

        val blocked = BrowserTool(engine).execute(
            JSONObject().put("page_id", page.pageId).put("action", "scroll_down"),
            RunContext(cache, emit = { events += it }),
        )
        assertFalse(blocked.ok)
        assertTrue(blocked.json.getString("error").contains("captcha"))
        assertEquals(ActivityEvent.Interacting("https://shop.example/reviews", "scroll_down"), events.single())

        engine.result = BrowserResult.Error("stale ref: e5")
        val err = BrowserTool(engine).execute(
            JSONObject().put("page_id", page.pageId).put("action", "click").put("ref", "e5"),
            RunContext(cache, emit = {}),
        )
        assertFalse(err.ok)
        assertTrue(err.json.getString("error").contains("stale ref"))
    }
}

private data class BrowserCall(
    val url: String,
    val action: String,
    val ref: String?,
    val text: String?,
    val option: String?,
    val visible: Boolean,
)

private class FakeBrowserEngine : WebViewEngine {
    var lastCall: BrowserCall? = null
    var result: BrowserResult = BrowserResult.Snapshot(
        snapshot = BrowserSnapshot(
            url = "https://shop.example/reviews",
            title = "Reviews",
            snapshot = """page "Reviews" https://shop.example/reviews""" + "\n" + """button "Next" [ref=e1]""",
        ),
        page = makePage("Reviews", "reviews body"),
    )

    override suspend fun load(url: String, visible: Boolean): WebViewResult =
        error("not used")

    override suspend fun browserAction(
        url: String,
        action: String,
        ref: String?,
        text: String?,
        option: String?,
        visible: Boolean,
    ): BrowserResult {
        lastCall = BrowserCall(url, action, ref, text, option, visible)
        return result
    }
}

private fun makePage(title: String, text: String, url: String = "https://shop.example/reviews") =
    ExtractedPage(pageId = "", url = url, title = title, text = text, links = emptyList())

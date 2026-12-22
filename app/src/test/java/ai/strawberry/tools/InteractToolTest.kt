package ai.strawberry.tools

import ai.strawberry.agent.ActivityEvent
import ai.strawberry.agent.PageCache
import ai.strawberry.agent.RunContext
import ai.strawberry.browse.ExtractedPage
import ai.strawberry.browse.WebViewResult
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class InteractToolTest {

    private fun context(vararg events: MutableList<ActivityEvent>): RunContext {
        val cache = PageCache()
        cache.put(ExtractedPage("p1", "https://shop.example/reviews", "Reviews", "old text", emptyList()))
        return RunContext(cache, emit = { event -> events.firstOrNull()?.add(event) ?: Unit })
    }

    @Test
    fun `scroll to bottom returns the re-extracted page`() = runTest {
        val engine = FakeEngine()
        val tool = InteractTool(engine)
        val args = JSONObject().put("page_id", "p1").put("action", "scroll_to_bottom")
        val ctx = context()

        val result = tool.execute(args, ctx)

        assertTrue(result.ok)
        assertEquals("Title after scroll", result.json.getString("title"))
        assertEquals("newly loaded text", result.json.getString("text"))
        assertEquals("p1", result.json.getString("page_id"))
        assertEquals("newly loaded text", ctx.cache.get("https://shop.example/reviews")?.text)
        assertEquals("https://shop.example/reviews", engine.lastUrl)
        assertEquals("scroll_to_bottom", engine.lastAction)
    }

    @Test
    fun `click passes the selector through`() = runTest {
        val engine = FakeEngine()
        val tool = InteractTool(engine)
        val args = JSONObject()
            .put("page_id", "p1")
            .put("action", "click")
            .put("selector", "button.next")

        val result = tool.execute(args, context())

        assertTrue(result.ok)
        assertEquals("button.next", engine.lastSelector)
    }

    @Test
    fun `click without a selector is an error`() = runTest {
        val tool = InteractTool(FakeEngine())
        val args = JSONObject().put("page_id", "p1").put("action", "click")

        val result = tool.execute(args, context())

        assertFalse(result.ok)
        assertTrue(result.json.getString("error").contains("selector"))
    }

    @Test
    fun `unknown page id is an error`() = runTest {
        val tool = InteractTool(FakeEngine())
        val args = JSONObject().put("page_id", "nope").put("action", "scroll_down")

        val result = tool.execute(args, context())

        assertFalse(result.ok)
        assertTrue(result.json.getString("error").contains("page_id"))
    }

    @Test
    fun `click navigation keeps the same page id and replaces the cached page`() = runTest {
        val engine = FakeEngine()
        engine.result = WebViewResult.Extracted(
            ExtractedPage("", "https://shop.example/reviews/2", "Next page", "newly loaded text", emptyList()),
        )
        val ctx = context()
        val args = JSONObject()
            .put("page_id", "p1")
            .put("action", "click")
            .put("selector", "button.next")

        val result = InteractTool(engine).execute(args, ctx)

        assertTrue(result.json.toString(), result.ok)
        assertEquals("p1", result.json.getString("page_id"))
        val cached = ctx.cache.getById("p1")!!
        assertEquals("https://shop.example/reviews/2", cached.url)
        assertEquals("newly loaded text", cached.text)
        assertNull("old URL alias must not shadow the updated page", ctx.cache.get("https://shop.example/reviews"))
        assertEquals(1, ctx.cache.size)
    }

    @Test
    fun `interacting emits an activity event for the feed`() = runTest {
        val events = mutableListOf<ActivityEvent>()
        val tool = InteractTool(FakeEngine())
        val args = JSONObject().put("page_id", "p1").put("action", "scroll_down")

        tool.execute(args, context(events))

        assertEquals(ActivityEvent.Interacting("https://shop.example/reviews", "scroll_down"), events.single())
    }

    @Test
    fun `engine errors become error results that tell the model to continue`() = runTest {
        val engine = FakeEngine()
        engine.result = WebViewResult.Error("element not found")
        val tool = InteractTool(engine)

        val result = tool.execute(
            JSONObject().put("page_id", "p1").put("action", "click").put("selector", "button.next"),
            context(),
        )

        assertFalse(result.ok)
        assertTrue(result.json.getString("error").contains("element not found"))
        assertTrue(result.json.getString("error").contains("continue", ignoreCase = true))
    }
}

private class FakeEngine : ai.strawberry.browse.WebViewEngine {
    var lastUrl: String? = null
    var lastAction: String? = null
    var lastSelector: String? = null
    var result: WebViewResult = WebViewResult.Extracted(makePage("Title after scroll", "newly loaded text"))

    override suspend fun load(url: String, visible: Boolean): WebViewResult = result

    override suspend fun interact(url: String, action: String, selector: String?): WebViewResult {
        lastUrl = url
        lastAction = action
        lastSelector = selector
        return result
    }
}

private fun makePage(title: String, text: String) =
    ExtractedPage("p1", "https://shop.example/reviews", title, text, emptyList())

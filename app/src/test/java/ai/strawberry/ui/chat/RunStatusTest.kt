package ai.strawberry.ui.chat

import ai.strawberry.agent.RunStatus
import ai.strawberry.agent.RunContext
import ai.strawberry.agent.Tool
import ai.strawberry.agent.ToolRegistry
import ai.strawberry.agent.ToolResult
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class RunStatusTest {

    private fun started(name: String, status: String? = null) =
        FeedItem.ToolStarted(
            name,
            JSONObject().apply { if (status != null) put("status", status) },
        )

    @Test
    fun `status follows the active tool and resets to thinking when it finishes`() {
        val search = started("web_search", "searching")

        assertEquals("thinking", statusOf(emptyList(), "", true))
        assertEquals("searching", statusOf(listOf(search), "", true))
        assertEquals(
            "thinking",
            statusOf(listOf(search, FeedItem.ToolFinished("web_search", true)), "", true),
        )
        assertEquals(
            "thinking",
            statusOf(listOf(started("web_search", "not-a-status")), "", true),
        )
        assertEquals(
            "finalizing",
            statusOf(listOf(search, FeedItem.ToolFinished("web_search", true)), "draft", true),
        )
        assertEquals(
            "thought",
            statusOf(
                listOf(search, FeedItem.ToolFinished("web_search", true), FeedItem.Done(0)),
                "done",
                false,
            ),
        )
    }

    @Test
    fun `stopped and failed runs get their own labels`() {
        assertEquals("stopped", statusOf(listOf(FeedItem.Aborted), "", false))
        assertEquals("failed", statusOf(listOf(FeedItem.Failed("boom")), "", false))
    }

    @Test
    fun `status labels capitalize the first letter`() {
        assertEquals("Searching", statusLabel("searching"))
        assertEquals("Thought", statusLabel(RunStatus.THOUGHT))
    }

    @Test
    fun `every tool schema exposes the optional status enum`() {
        val tool = object : Tool {
            override val name = "probe"
            override fun schema(): JSONObject = JSONObject()
                .put("type", "function")
                .put(
                    "function",
                    JSONObject()
                        .put("name", name)
                        .put(
                            "parameters",
                            JSONObject()
                                .put("type", "object")
                                .put("properties", JSONObject().put("url", JSONObject().put("type", "string")))
                                .put("required", JSONArray().put("url")),
                        ),
                )

            override suspend fun execute(args: JSONObject, ctx: RunContext): ToolResult =
                ToolResult(true, JSONObject())
        }

        val parameters = ToolRegistry(listOf(tool)).schemas()
            .getJSONObject(0)
            .getJSONObject("function")
            .getJSONObject("parameters")
        val properties = parameters.getJSONObject("properties")
        val status = properties.getJSONObject("status")

        assertEquals("string", status.getString("type"))
        val allowed = status.getJSONArray("enum")
        assertEquals(
            RunStatus.words,
            (0 until allowed.length()).map { allowed.getString(it) },
        )
        assertEquals("url", parameters.getJSONArray("required").getString(0))
        assertTrue(properties.has("url"))
        assertEquals(1, parameters.getJSONArray("required").length())
    }

}

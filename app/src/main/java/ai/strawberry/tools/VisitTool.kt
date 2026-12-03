package ai.strawberry.tools

import ai.strawberry.agent.ActivityEvent
import ai.strawberry.agent.RunContext
import ai.strawberry.agent.Tool
import ai.strawberry.agent.ToolResult
import ai.strawberry.browse.FetchEngine
import ai.strawberry.browse.PageOutcome
import java.net.URI
import org.json.JSONArray
import org.json.JSONObject

class VisitTool(private val engine: FetchEngine) : Tool {

    override val name = "visit"

    override fun schema(): JSONObject = JSONObject()
        .put("type", "function")
        .put(
            "function",
            JSONObject()
                .put("name", name)
                .put(
                    "description",
                    "Open a URL and read the page. Returns the page title, its readable text " +
                        "(truncated), up to 30 outbound links, and a page_id usable with find_on_page. " +
                        "If a page fails, skip it and continue.",
                )
                .put(
                    "parameters",
                    JSONObject()
                        .put("type", "object")
                        .put("properties", JSONObject().put("url", JSONObject().put("type", "string")))
                        .put("required", JSONArray().put("url")),
                ),
        )

    override suspend fun execute(args: JSONObject, ctx: RunContext): ToolResult {
        val url = args.optString("url").trim()
        val scheme = schemeOf(url)
        if (scheme != "http" && scheme != "https") return ToolResult.error("bad url: $url")

        ctx.emit(ActivityEvent.Visiting(url))
        return when (val outcome = engine.fetch(url, ctx.emit)) {
            is PageOutcome.Extracted -> {
                val page = outcome.page
                ToolResult(
                    true,
                    JSONObject()
                        .put("page_id", page.pageId)
                        .put("title", page.title)
                        .put("text", page.text)
                        .put(
                            "links",
                            JSONArray().apply {
                                for (link in page.links) {
                                    put(JSONObject().put("text", link.text).put("url", link.url))
                                }
                            },
                        ),
                )
            }
            is PageOutcome.Failed ->
                ToolResult.error("visit failed: ${outcome.reason}. Skip this page and continue.")
        }
    }

    private fun schemeOf(url: String): String? =
        runCatching { URI(url).scheme?.lowercase() }.getOrNull()
}

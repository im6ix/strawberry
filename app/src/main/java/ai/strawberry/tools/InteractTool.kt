package ai.strawberry.tools

import ai.strawberry.agent.ActivityEvent
import ai.strawberry.agent.RunContext
import ai.strawberry.agent.Tool
import ai.strawberry.agent.ToolResult
import ai.strawberry.browse.WebViewEngine
import ai.strawberry.browse.WebViewResult
import org.json.JSONArray
import org.json.JSONObject

/**
 * Drives the shared WebView on a page the agent already opened: scroll it (to load lazy sections
 * like reviews or "next page" rows) or click an element, then read the updated page. The visible
 * pass means the human can watch each action in the in-app browser and take over at any time.
 */
class InteractTool(private val engine: WebViewEngine) : Tool {

    override val name = "interact"

    override fun schema(): JSONObject = JSONObject()
        .put("type", "function")
        .put(
            "function",
            JSONObject()
                .put("name", name)
                .put(
                    "description",
                    "Act on a page you opened with visit(), then read the updated content. " +
                        "scroll_down / scroll_to_bottom load lazy sections (reviews, 'next page' " +
                        "buttons); click activates an element. Always prefer visit + find_on_page " +
                        "first; use this only when content needs scrolling or a click to appear.",
                )
                .put(
                    "parameters",
                    JSONObject()
                        .put("type", "object")
                        .put(
                            "properties",
                            JSONObject()
                                .put("page_id", JSONObject().put("type", "string"))
                                .put(
                                    "action",
                                    JSONObject().put(
                                        "type",
                                        "string",
                                    ).put(
                                        "enum",
                                        JSONArray().put("scroll_down").put("scroll_to_bottom").put("click"),
                                    ),
                                )
                                .put("selector", JSONObject().put("type", "string")),
                        )
                        .put("required", JSONArray().put("page_id").put("action")),
                ),
        )

    override suspend fun execute(args: JSONObject, ctx: RunContext): ToolResult {
        val pageId = args.optString("page_id")
        val action = args.optString("action")
        val page = ctx.cache.getById(pageId)
            ?: return ToolResult.error("unknown page_id: $pageId. Use the page_id from visit().")

        val selector = args.optString("selector").takeIf { it.isNotBlank() }
        if (action == "click" && selector == null) {
            return ToolResult.error("click needs a css selector, e.g. button.next")
        }

        ctx.emit(ActivityEvent.Interacting(page.url, action))

        return when (val result = engine.interact(page.url, action, selector)) {
            is WebViewResult.Extracted -> {
                val fresh = ctx.cache.replace(page, result.page)
                ToolResult(
                    true,
                    JSONObject()
                        .put("page_id", fresh.pageId)
                        .put("title", fresh.title)
                        .put("text", fresh.text)
                        .put(
                            "note",
                            "content after $action${selector?.let { " on $it" } ?: ""}",
                        ),
                )
            }
            is WebViewResult.Blocked ->
                ToolResult.error("page is blocked (${result.reason}); the human may clear it. Continue with other pages.")
            is WebViewResult.Error ->
                ToolResult.error("interact failed: ${result.reason}. Continue with other pages.")
        }
    }
}

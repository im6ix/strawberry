package ai.strawberry.tools

import ai.strawberry.agent.ActivityEvent
import ai.strawberry.agent.RunContext
import ai.strawberry.agent.Tool
import ai.strawberry.agent.ToolResult
import ai.strawberry.browse.BrowserActionJs
import ai.strawberry.browse.BrowserResult
import ai.strawberry.browse.WebViewEngine
import org.json.JSONArray
import org.json.JSONObject

/**
 * Drives the shared WebView using semantic snapshots and short element refs (`e1`, `e2`, ...).
 * Replaces the legacy selector-based interact tool.
 */
class BrowserTool(
    private val engine: WebViewEngine,
    private val visible: Boolean = true,
) : Tool {

    override val name = "browser"

    override fun schema(): JSONObject = JSONObject()
        .put("type", "function")
        .put(
            "function",
            JSONObject()
                .put("name", name)
                .put(
                    "description",
                    "Inspect and control a page opened with visit() using Playwright-style semantic " +
                        "snapshots and short refs (e1, e2, ...). Call action='snapshot' first to " +
                        "see interactive elements and their refs, then click, type, select, " +
                        "check/uncheck, press, scroll, or navigate (back/forward/refresh). " +
                        "Prefer visit + find_on_page for simple reading.",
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
                                    JSONObject()
                                        .put("type", "string")
                                        .put("enum", JSONArray(BrowserActionJs.ALL_ACTIONS)),
                                )
                                .put(
                                    "ref",
                                    JSONObject()
                                        .put("type", "string")
                                        .put("description", "Element ref from the latest snapshot, e.g. e4."),
                                )
                                .put(
                                    "text",
                                    JSONObject()
                                        .put("type", "string")
                                        .put("description", "Text to enter for action='type'."),
                                )
                                .put(
                                    "option",
                                    JSONObject()
                                        .put("type", "string")
                                        .put("description", "Option label or value for 'select', or key name (Enter, Escape, Tab) for 'press'."),
                                ),
                        )
                        .put("required", JSONArray().put("page_id").put("action")),
                ),
        )

    override suspend fun execute(args: JSONObject, ctx: RunContext): ToolResult {
        val pageId = args.optString("page_id")
        val action = args.optString("action")
        val page = ctx.cache.getById(pageId)
            ?: return ToolResult.error("unknown page_id: $pageId. Use the page_id from visit().")

        if (action !in BrowserActionJs.ALL_ACTIONS) {
            return ToolResult.error("unknown action: $action")
        }

        val ref = args.optString("ref").trim().takeIf { it.isNotEmpty() }
        val text = if (args.has("text") && !args.isNull("text")) args.optString("text") else null
        val option = args.optString("option").trim().takeIf { it.isNotEmpty() }

        if (action in REF_REQUIRED_ACTIONS && ref == null) {
            return ToolResult.error("$action requires a ref from the latest snapshot (call action='snapshot' first)")
        }
        if (action == BrowserActionJs.ACTION_TYPE && text == null) {
            return ToolResult.error("type requires text")
        }
        if (action == BrowserActionJs.ACTION_SELECT && option == null) {
            return ToolResult.error("select requires an option label or value")
        }
        if (action == BrowserActionJs.ACTION_PRESS && option == null) {
            return ToolResult.error("press requires a key name in option (e.g. Enter, Escape, Tab)")
        }

        ctx.emit(ActivityEvent.Interacting(page.url, action))

        return when (val result = engine.browserAction(page.url, action, ref, text, option, visible)) {
            is BrowserResult.Snapshot -> {
                val fresh = ctx.cache.replace(page, result.page)
                val body = JSONObject()
                    .put("page_id", fresh.pageId)
                    .put("url", result.snapshot.url)
                    .put("title", result.snapshot.title)
                    .put("snapshot", result.snapshot.snapshot)
                    .put("note", noteFor(action, ref, option))
                if (result.snapshot.truncated) body.put("truncated", true)
                ToolResult(true, body)
            }
            is BrowserResult.Blocked ->
                ToolResult.error("page is blocked (${result.reason}); the human may clear it. Continue with other pages.")
            is BrowserResult.Error ->
                ToolResult.error("browser $action failed: ${result.reason}")
        }
    }

    private fun noteFor(action: String, ref: String?, option: String?): String = when {
        action == BrowserActionJs.ACTION_SNAPSHOT -> "semantic snapshot captured"
        ref != null && option != null -> "$action on $ref ($option)"
        ref != null -> "$action on $ref"
        option != null -> "$action ($option)"
        else -> action
    }

    private companion object {
        val REF_REQUIRED_ACTIONS = setOf(
            BrowserActionJs.ACTION_CLICK,
            BrowserActionJs.ACTION_TYPE,
            BrowserActionJs.ACTION_SELECT,
            BrowserActionJs.ACTION_CHECK,
            BrowserActionJs.ACTION_UNCHECK,
        )
    }
}

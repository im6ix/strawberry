package ai.strawberry.tools

import ai.strawberry.agent.ActivityEvent
import ai.strawberry.agent.RunContext
import ai.strawberry.agent.Tool
import ai.strawberry.agent.ToolResult
import ai.strawberry.search.DdgSearcher
import org.json.JSONArray
import org.json.JSONObject

class WebSearchTool(private val searcher: DdgSearcher) : Tool {

    override val name = "web_search"

    override fun schema(): JSONObject = JSONObject()
        .put("type", "function")
        .put(
            "function",
            JSONObject()
                .put("name", name)
                .put(
                    "description",
                    "Search the web (DuckDuckGo). Returns up to 10 results with title, url and " +
                        "snippet. Use to get seed URLs; then visit() the promising ones.",
                )
                .put(
                    "parameters",
                    JSONObject()
                        .put("type", "object")
                        .put("properties", JSONObject().put("query", JSONObject().put("type", "string")))
                        .put("required", JSONArray().put("query")),
                ),
        )

    override suspend fun execute(args: JSONObject, ctx: RunContext): ToolResult {
        val query = args.optString("query")
        if (query.isBlank()) return ToolResult.error("missing query")

        ctx.emit(ActivityEvent.Searching(query))
        val result = searcher.search(query)
        val json = JSONObject().put(
            "results",
            JSONArray().apply {
                for (hit in result.hits) {
                    put(JSONObject().put("title", hit.title).put("url", hit.url).put("snippet", hit.snippet))
                }
            },
        )
        result.note?.let { json.put("note", it) }
        return ToolResult(result.note == null, json)
    }
}

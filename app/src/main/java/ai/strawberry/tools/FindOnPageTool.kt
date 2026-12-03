package ai.strawberry.tools

import ai.strawberry.agent.RunContext
import ai.strawberry.agent.Tool
import ai.strawberry.agent.ToolResult
import org.json.JSONArray
import org.json.JSONObject

class FindOnPageTool : Tool {

    override val name = "find_on_page"

    override fun schema(): JSONObject = JSONObject()
        .put("type", "function")
        .put(
            "function",
            JSONObject()
                .put("name", name)
                .put(
                    "description",
                    "Search within a page you already visited, by its page_id. Returns matching " +
                        "lines with context. Cheaper than visiting again.",
                )
                .put(
                    "parameters",
                    JSONObject()
                        .put("type", "object")
                        .put(
                            "properties",
                            JSONObject()
                                .put("page_id", JSONObject().put("type", "string"))
                                .put("needle", JSONObject().put("type", "string")),
                        )
                        .put("required", JSONArray().put("page_id").put("needle")),
                ),
        )

    override suspend fun execute(args: JSONObject, ctx: RunContext): ToolResult {
        val pageId = args.optString("page_id")
        val needle = args.optString("needle")
        if (pageId.isBlank()) return ToolResult.error("missing page_id")
        if (needle.isBlank()) return ToolResult.error("missing needle")

        val page = ctx.cache.getById(pageId) ?: return ToolResult.error("unknown page_id: $pageId")
        val lines = segments(page.text)
        val matches = JSONArray()
        lines.forEachIndexed { i, line ->
            if (line.contains(needle, ignoreCase = true)) {
                matches.put(
                    JSONObject()
                        .put("line", line)
                        .put("before", lines.getOrNull(i - 1).orEmpty())
                        .put("after", lines.getOrNull(i + 1).orEmpty()),
                )
            }
        }
        return ToolResult(true, JSONObject().put("matches", matches))
    }

    // The fast extractor emits one whitespace-normalized line, so fall back to sentence windows.
    private fun segments(text: String): List<String> =
        if (text.contains('\n')) {
            text.lines()
        } else {
            text.split(SENTENCE_BREAK).map { it.trim() }.filter { it.isNotEmpty() }
        }

    private companion object {
        val SENTENCE_BREAK = Regex("(?<=[.?!])\\s+")
    }
}

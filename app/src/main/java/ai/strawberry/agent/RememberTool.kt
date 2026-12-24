package ai.strawberry.agent

import ai.strawberry.store.MemoryScope
import ai.strawberry.store.MemorySource
import ai.strawberry.store.MemoryStore
import java.time.Clock
import org.json.JSONArray
import org.json.JSONObject

/**
 * Explicit durable memory write. Shared entries cover general user facts/preferences;
 * agent entries cover private job rules. Writes are immediate and never approval-gated.
 */
class RememberTool(
    private val memories: MemoryStore,
    private val clock: Clock = Clock.systemUTC(),
) : Tool {

    override val name: String = NAME

    override fun schema(): JSONObject = JSONObject()
        .put("type", "function")
        .put(
            "function",
            JSONObject()
                .put("name", name)
                .put(
                    "description",
                    "Remember one concise durable fact or rule immediately, with no approval. " +
                        "Use scope \"shared\" for general facts/preferences about the user " +
                        "(visible to every agent), or scope \"agent\" for job knowledge and rules " +
                        "private to you.",
                )
                .put(
                    "parameters",
                    JSONObject()
                        .put("type", "object")
                        .put(
                            "properties",
                            JSONObject()
                                .put(
                                    "scope",
                                    JSONObject()
                                        .put("type", "string")
                                        .put("enum", JSONArray().put("shared").put("agent"))
                                        .put("description", "shared for user facts; agent for your own job rules"),
                                )
                                .put(
                                    "text",
                                    JSONObject()
                                        .put("type", "string")
                                        .put("description", "Short standalone durable fact or rule"),
                                ),
                        )
                        .put("required", JSONArray().put("scope").put("text")),
                ),
        )

    override suspend fun execute(args: JSONObject, ctx: RunContext): ToolResult {
        val agentId = ctx.info.agentId
            ?: return ToolResult.error("remember requires an agent context")
        val scope = MemoryScope.fromKey(args.optString("scope"))
            ?: return ToolResult.error("scope must be \"shared\" or \"agent\"")
        val text = args.optString("text").trim()
        if (text.isEmpty()) return ToolResult.error("text is required")
        val entry = memories.remember(
            scope = scope,
            agentId = agentId,
            text = text,
            source = MemorySource.EXPLICIT,
            now = ctx.info.clock.millis(),
        ) ?: return ToolResult.error("memory could not be saved")
        return ToolResult(
            true,
            JSONObject()
                .put("remembered", true)
                .put("id", entry.id)
                .put("scope", entry.scope.key)
                .put("text", entry.text),
        )
    }

    companion object {
        const val NAME = "remember"
    }
}

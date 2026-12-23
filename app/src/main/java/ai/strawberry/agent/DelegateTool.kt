package ai.strawberry.agent

import org.json.JSONObject

/** Thrown by the runtime when a turn-chain limit ends the whole chain immediately. */
class TurnChainStopException(message: String) : RuntimeException(message)

/** Runtime-provided delegation tool: the runner installs the handler through [RunInfo.delegate]. */
class DelegateTool : Tool {

    override val name = "delegate"

    override fun schema(): JSONObject = JSONObject()
        .put("type", "function")
        .put(
            "function",
            JSONObject()
                .put("name", name)
                .put(
                    "description",
                    "Hand a standalone task to another agent. Posts a visible @mention and returns " +
                        "the teammate's final answer to you.",
                )
                .put(
                    "parameters",
                    JSONObject()
                        .put("type", "object")
                        .put(
                            "properties",
                            JSONObject()
                                .put("agent", JSONObject().put("type", "string").put("description", "Exact teammate name from the team directory"))
                                .put("task", JSONObject().put("type", "string").put("description", "Complete standalone task for the teammate")),
                        )
                        .put("required", org.json.JSONArray().put("agent").put("task")),
                ),
        )

    override suspend fun execute(args: JSONObject, ctx: RunContext): ToolResult {
        val handler = ctx.info.delegate
            ?: return ToolResult.error("delegation is not available in this run")
        val agent = args.optString("agent").trim()
        val task = args.optString("task").trim()
        if (agent.isEmpty()) return ToolResult.error("agent is required")
        if (task.isEmpty()) return ToolResult.error("task is required")
        return handler(agent, task)
    }
}

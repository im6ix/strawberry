package ai.strawberry.agent

import org.json.JSONArray
import org.json.JSONObject

/** Sends one user-visible assistant chat message through the host-provided delivery callback. */
class SendMessageTool(
    private val send: suspend (String) -> ToolResult,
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
                    "Send one chat message to the user. This is the only way to talk to the user: " +
                        "use it for every visible reply, progress update, result, and follow-up " +
                        "question. Send one short thought per call, then call it again for the next " +
                        "message when ready.",
                )
                .put(
                    "parameters",
                    JSONObject()
                        .put("type", "object")
                        .put(
                            "properties",
                            JSONObject().put(
                                "text",
                                JSONObject()
                                    .put("type", "string")
                                    .put("description", "The exact message to send to the user"),
                            ),
                        )
                        .put("required", JSONArray().put("text")),
                ),
        )

    override suspend fun execute(args: JSONObject, ctx: RunContext): ToolResult {
        val text = args.optString("text").trim()
        if (text.isEmpty()) return ToolResult.error("text is required")
        return send(text)
    }

    companion object {
        const val NAME = "send_message"
    }
}

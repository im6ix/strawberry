package ai.strawberry.agent

import ai.strawberry.store.Approval
import ai.strawberry.store.ApprovalKind
import org.json.JSONArray
import org.json.JSONObject

/** Lets an agent pause and ask the user a fixed-choice question; Cancel is always appended. */
class AskUserTool : Tool {

    override val name = "ask_user"

    override fun schema(): JSONObject = JSONObject()
        .put("type", "function")
        .put(
            "function",
            JSONObject()
                .put("name", name)
                .put(
                    "description",
                    "Ask the user a question with fixed choices when you need a decision or " +
                        "missing detail before continuing. The user can always Cancel the task.",
                )
                .put(
                    "parameters",
                    JSONObject()
                        .put("type", "object")
                        .put(
                            "properties",
                            JSONObject()
                                .put(
                                    "question",
                                    JSONObject()
                                        .put("type", "string")
                                        .put("description", "Short question shown on the approval card"),
                                )
                                .put(
                                    "options",
                                    JSONObject()
                                        .put("type", "array")
                                        .put("description", "2-6 fixed answer choices (Cancel is always added)")
                                        .put("items", JSONObject().put("type", "string")),
                                ),
                        )
                        .put("required", JSONArray().put("question").put("options")),
                ),
        )

    override suspend fun execute(args: JSONObject, ctx: RunContext): ToolResult {
        val question = args.optString("question").trim()
        if (question.isEmpty()) return ToolResult.error("question is required")
        val rawOptions = args.optJSONArray("options")
            ?: return ToolResult.error("options must be an array of strings")
        val choices = buildList {
            for (i in 0 until rawOptions.length()) {
                val value = rawOptions.opt(i)
                if (value !is String) continue
                val clean = value.trim()
                if (clean.isNotEmpty() &&
                    !clean.equals(Approval.OPTION_CANCEL, ignoreCase = true) &&
                    clean !in this@buildList
                ) {
                    add(clean)
                }
            }
        }
        if (choices.isEmpty()) {
            return ToolResult.error("options must include at least one choice besides Cancel")
        }
        throw ApprovalRequiredException(
            ApprovalRequest(
                kind = ApprovalKind.ASK_USER,
                question = question,
                options = choices + Approval.OPTION_CANCEL,
            ),
        )
    }
}

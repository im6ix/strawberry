package ai.strawberry.agent

import ai.strawberry.net.ChatModel
import ai.strawberry.net.ChatRequest
import ai.strawberry.net.ChatResult
import ai.strawberry.net.PendingToolCall
import ai.strawberry.net.StreamEvent
import org.json.JSONObject

/** Grapes-style scripted model: records requests and replays queued answer/tool/fail steps. */
class ScriptedModel(vararg steps: Step) : ChatModel {

    sealed class Step {
        data class Answer(val text: String) : Step()
        data class Tool(val name: String, val args: JSONObject, val id: String = "call_1") : Step()
        data class Fail(val error: Throwable) : Step()
        data object Stop : Step()
    }

    private val queue = ArrayDeque(steps.toList())
    val requests: MutableList<ChatRequest> = mutableListOf()

    fun enqueue(step: Step) {
        queue.addLast(step)
    }

    override suspend fun streamChat(req: ChatRequest, onEvent: (StreamEvent) -> Unit): ChatResult {
        requests += req
        val step = queue.removeFirstOrNull()
            ?: throw AssertionError("ScriptedModel ran out of steps for request ${requests.size}")
        return when (step) {
            is Step.Answer -> {
                onEvent(StreamEvent.TextDelta(step.text))
                ChatResult(step.text, emptyList())
            }
            is Step.Tool -> ChatResult(
                "",
                listOf(PendingToolCall(0, step.id, step.name, step.args.toString())),
            )
            is Step.Fail -> throw step.error
            Step.Stop -> ChatResult("", emptyList())
        }
    }
}

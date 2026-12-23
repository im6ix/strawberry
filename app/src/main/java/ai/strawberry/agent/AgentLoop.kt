package ai.strawberry.agent

import ai.strawberry.net.ChatMessage
import ai.strawberry.net.ChatModel
import ai.strawberry.net.ChatRequest
import ai.strawberry.net.PendingToolCall
import ai.strawberry.net.StreamEvent
import kotlin.coroutines.cancellation.CancellationException
import java.time.ZonedDateTime
import org.json.JSONObject

class AgentLoop(
    private val client: ChatModel,
    private val registry: ToolRegistry,
    private val maxToolCalls: Int = DEFAULT_MAX_TOOL_CALLS,
    private val cache: PageCache = PageCache(),
    private val systemPrompt: String = SystemPrompt.text(ZonedDateTime.now()),
    private val runInfo: (String) -> RunInfo = { RunInfo() },
) {

    suspend fun run(
        model: String,
        turn: ChatMessage,
        history: List<ChatMessage>,
        emit: (LoopEvent) -> Unit,
    ): String {
        val messages = mutableListOf(ChatMessage("system", systemPrompt))
        messages += history
        messages += turn
        val ctx = RunContext(cache, { emit(it) }, runInfo(model))
        var executed = 0
        var lastText = ""

        while (true) {
            val result = client.streamChat(ChatRequest(model, messages.toList(), registry.schemas())) { event ->
                if (event is StreamEvent.TextDelta) emit(LoopEvent.AnswerDelta(event.text))
            }
            lastText = result.content

            // A truncated or empty stream is a valid (possibly empty) answer, never a crash.
            if (result.toolCalls.isEmpty()) return done(result.content, ctx, emit)

            messages += ChatMessage("assistant", result.content, toolCalls = result.toolCalls)

            for (call in result.toolCalls) {
                if (executed >= maxToolCalls) return done(forcedAnswer(lastText), ctx, emit)
                executed++
                val toolResult = dispatch(call, ctx, emit)
                messages += ChatMessage("tool", toolResult.json.toString(), toolCallId = call.id)

                if (executed == maxToolCalls - 1) {
                    emit(LoopEvent.WrapUpNotice)
                    messages += ChatMessage("user", SystemPrompt.wrapUpNotice)
                }
                if (executed >= maxToolCalls) return done(forcedAnswer(lastText), ctx, emit)
            }
        }
    }

    private suspend fun dispatch(
        call: PendingToolCall,
        ctx: RunContext,
        emit: (LoopEvent) -> Unit,
    ): ToolResult {
        val args = runCatching { JSONObject(call.args) }.getOrNull()
        if (args == null) {
            emit(LoopEvent.ToolStarted(call.name, JSONObject()))
            return ToolResult.error("bad arguments JSON for tool ${call.name}").also {
                emit(LoopEvent.ToolFinished(it))
            }
        }

        emit(LoopEvent.ToolStarted(call.name, args))
        val tool = registry.get(call.name)
        val result = if (tool == null) {
            ToolResult.error("unknown tool: ${call.name}")
        } else {
            try {
                tool.execute(args, ctx)
            } catch (e: CancellationException) {
                throw e
            } catch (e: TurnChainStopException) {
                throw e
            } catch (e: Exception) {
                ToolResult.error("${call.name} failed: ${e.message}")
            }
        }
        emit(LoopEvent.ToolFinished(result))
        return result
    }

    private fun forcedAnswer(lastText: String): String = lastText.ifBlank { CAP_ANSWER }

    private fun done(answer: String, ctx: RunContext, emit: (LoopEvent) -> Unit): String {
        emit(LoopEvent.Done(ctx.cache.size))
        return answer
    }

    companion object {
        /** Hard budget of tool calls per run; enough for multi-hop research without runaway loops. */
        const val DEFAULT_MAX_TOOL_CALLS = 60
        private const val CAP_ANSWER = "I reached the browsing step limit before finishing. Try a narrower request."
    }
}

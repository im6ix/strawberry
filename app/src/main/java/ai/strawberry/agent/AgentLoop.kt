package ai.strawberry.agent

import ai.strawberry.net.ChatMessage
import ai.strawberry.net.ChatModel
import ai.strawberry.net.ChatRequest
import ai.strawberry.net.ModelCatalog
import ai.strawberry.net.PendingToolCall
import ai.strawberry.net.StreamEvent
import kotlin.coroutines.cancellation.CancellationException
import java.time.ZonedDateTime
import org.json.JSONArray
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
        val tools = registry.schemas()
        val usableTokens = ContextBudget.usableWindow(ModelCatalog.contextWindow(model))
        val toolResultLimit = ContextBudget.toolResultTokenLimit(usableTokens)
        val ctx = RunContext(cache, { emit(it) }, runInfo(model))
        var executed = 0
        var lastText = ""

        while (true) {
            fitToolResultsToBudget(messages, tools, usableTokens)
            val result = client.streamChat(ChatRequest(model, messages.toList(), tools)) { event ->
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
                val content = ContextBudget.clipText(toolResult.json.toString(), toolResultLimit)
                messages += ChatMessage("tool", content, toolCallId = call.id)

                if (executed == maxToolCalls - 1) {
                    emit(LoopEvent.WrapUpNotice)
                    messages += ChatMessage("user", SystemPrompt.wrapUpNotice)
                }
                if (executed >= maxToolCalls) return done(forcedAnswer(lastText), ctx, emit)
            }
        }
    }

    /** Clips the oldest in-run tool results first when a tool loop would overflow the window. */
    private fun fitToolResultsToBudget(
        messages: MutableList<ChatMessage>,
        tools: JSONArray,
        usableTokens: Int,
    ) {
        val toolsTokens = ContextBudget.estimateToolSchemasTokens(tools)
        var total = ContextBudget.estimateMessagesTokens(messages) + toolsTokens
        if (total <= usableTokens) return
        var changed = true
        while (total > usableTokens && changed) {
            changed = false
            for (i in messages.indices) {
                val message = messages[i]
                if (message.role != "tool") continue
                val currentTokens = ContextBudget.estimateMessageTokens(message)
                val contentTokens = (currentTokens - ContextBudget.MESSAGE_OVERHEAD_TOKENS).coerceAtLeast(0)
                val minTokens = MIN_TOOL_CONTENT_TOKENS
                if (contentTokens <= minTokens) continue
                val over = total - usableTokens
                val desired = (contentTokens - over).coerceAtLeast(minTokens)
                val target = if (desired >= contentTokens) contentTokens / 2 else desired
                val clipped = ContextBudget.clipText(message.content, target.coerceAtLeast(minTokens))
                if (clipped != message.content) {
                    messages[i] = message.copy(content = clipped)
                    changed = true
                    total = ContextBudget.estimateMessagesTokens(messages) + toolsTokens
                    if (total <= usableTokens) return
                }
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
        private const val MIN_TOOL_CONTENT_TOKENS = 32
        private const val CAP_ANSWER = "I reached the browsing step limit before finishing. Try a narrower request."
    }
}

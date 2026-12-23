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
    private val providedToolSchemas: JSONArray? = null,
) {

    private class BudgetedPrompt(
        var system: ChatMessage,
        val history: MutableList<ChatMessage>,
        var turn: ChatMessage,
        val inRun: MutableList<ChatMessage>,
        var tools: JSONArray,
    )

    suspend fun run(
        model: String,
        turn: ChatMessage,
        history: List<ChatMessage>,
        emit: (LoopEvent) -> Unit,
    ): String {
        val baseTools = providedToolSchemas ?: registry.schemas()
        val usableTokens = ContextBudget.usableWindow(ModelCatalog.contextWindow(model))
        val toolResultLimit = ContextBudget.toolResultTokenLimit(usableTokens)
        val ctx = RunContext(cache, { emit(it) }, runInfo(model))
        val prompt = BudgetedPrompt(
            system = ChatMessage("system", systemPrompt),
            history = history.toMutableList(),
            turn = turn,
            inRun = mutableListOf(),
            tools = baseTools,
        )
        var executed = 0
        var lastText = ""

        while (true) {
            fitToBudget(prompt, baseTools, usableTokens)
            val messages = buildList {
                add(prompt.system)
                addAll(prompt.history)
                add(prompt.turn)
                addAll(prompt.inRun)
            }
            val result = client.streamChat(ChatRequest(model, messages, prompt.tools)) { event ->
                if (event is StreamEvent.TextDelta) emit(LoopEvent.AnswerDelta(event.text))
            }
            lastText = result.content

            // A truncated or empty stream is a valid (possibly empty) answer, never a crash.
            if (result.toolCalls.isEmpty()) return done(result.content, ctx, emit)

            prompt.inRun += ChatMessage("assistant", result.content, toolCalls = result.toolCalls)

            for (call in result.toolCalls) {
                if (executed >= maxToolCalls) return done(forcedAnswer(lastText), ctx, emit)
                executed++
                val toolResult = dispatch(call, ctx, emit)
                val content = ContextBudget.clipText(toolResult.json.toString(), toolResultLimit)
                prompt.inRun += ChatMessage("tool", content, toolCallId = call.id)

                if (executed == maxToolCalls - 1) {
                    emit(LoopEvent.WrapUpNotice)
                    prompt.inRun += ChatMessage("user", SystemPrompt.wrapUpNotice)
                }
                if (executed >= maxToolCalls) return done(forcedAnswer(lastText), ctx, emit)
            }
        }
    }

    /**
     * Enforces the usable window on every model request. Transient in-run tool payloads are
     * clipped and old in-run exchanges dropped first; then old history, oversized fixed
     * system/turn content, and finally tool schemas are fitted so no request can exceed budget.
     */
    private fun fitToBudget(
        prompt: BudgetedPrompt,
        baseTools: JSONArray,
        usableTokens: Int,
    ) {
        prompt.tools = ContextBudget.fitToolSchemas(
            baseTools,
            ContextBudget.toolSchemaTokenCap(usableTokens),
        )
        var total = estimatePromptTokens(prompt)
        if (total <= usableTokens) return

        // 1. Clip tool results oldest-first, then assistant text and tool-call arguments.
        total = clipInRunContent(prompt, total, usableTokens)
        if (total <= usableTokens) return

        // 2. Drop oldest whole in-run exchanges (assistant call plus its tool results).
        while (total > usableTokens && prompt.inRun.isNotEmpty()) {
            val end = firstInRunGroupEnd(prompt.inRun)
            prompt.inRun.subList(0, end).clear()
            total = estimatePromptTokens(prompt)
        }
        if (total <= usableTokens) return

        // 3. Fit system prompt and current turn into the space left after tool schemas.
        val fixedBudget = (usableTokens - ContextBudget.estimateToolSchemasTokens(prompt.tools))
            .coerceAtLeast(0)
        val systemTokens = ContextBudget.estimateMessageTokens(prompt.system)
        val turnTokens = ContextBudget.estimateMessageTokens(prompt.turn)
        val (systemBudget, turnBudget) = ContextBudget.splitBudget(
            systemTokens,
            turnTokens,
            fixedBudget,
        )
        if (systemTokens > systemBudget) {
            prompt.system = prompt.system.copy(
                content = ContextBudget.clipText(
                    prompt.system.content,
                    (systemBudget - ContextBudget.MESSAGE_OVERHEAD_TOKENS).coerceAtLeast(0),
                ),
            )
        }
        if (turnTokens > turnBudget) {
            prompt.turn = ContextBudget.clipMessage(prompt.turn, turnBudget)
        }
        total = estimatePromptTokens(prompt)
        if (total <= usableTokens) return

        // 4. Drop oldest verbatim history messages until the request fits.
        while (total > usableTokens && prompt.history.isNotEmpty()) {
            prompt.history.removeAt(0)
            total = estimatePromptTokens(prompt)
        }
        if (total <= usableTokens) return

        // 5. Last resort: fit tool schemas to the remaining message budget.
        val messageTokens = ContextBudget.estimateMessageTokens(prompt.system) +
            ContextBudget.estimateMessagesTokens(prompt.history) +
            ContextBudget.estimateMessageTokens(prompt.turn) +
            ContextBudget.estimateMessagesTokens(prompt.inRun)
        prompt.tools = ContextBudget.fitToolSchemas(
            prompt.tools,
            (usableTokens - messageTokens).coerceAtLeast(0),
        )
    }

    private fun clipInRunContent(
        prompt: BudgetedPrompt,
        initialTotal: Int,
        usableTokens: Int,
    ): Int {
        var total = initialTotal
        for (i in prompt.inRun.indices) {
            if (total <= usableTokens) break
            val message = prompt.inRun[i]
            if (message.role == "tool") {
                val contentTokens = ContextBudget.estimateTextTokens(message.content)
                if (contentTokens > 0) {
                    val target = (contentTokens - (total - usableTokens)).coerceAtLeast(0)
                    val clipped = ContextBudget.clipText(message.content, target)
                    if (clipped != message.content) {
                        prompt.inRun[i] = message.copy(content = clipped)
                        total = estimatePromptTokens(prompt)
                    }
                }
            } else if (message.role == "assistant") {
                if (total > usableTokens && message.content.isNotEmpty()) {
                    val current = prompt.inRun[i]
                    val contentTokens = ContextBudget.estimateTextTokens(current.content)
                    val target = (contentTokens - (total - usableTokens)).coerceAtLeast(0)
                    val clipped = ContextBudget.clipText(current.content, target)
                    if (clipped != current.content) {
                        prompt.inRun[i] = current.copy(content = clipped)
                        total = estimatePromptTokens(prompt)
                    }
                }
                if (total > usableTokens && prompt.inRun[i].toolCalls.isNotEmpty()) {
                    var calls = prompt.inRun[i].toolCalls
                    for (j in calls.indices) {
                        if (total <= usableTokens) break
                        val call = calls[j]
                        val argsTokens = ContextBudget.estimateTextTokens(call.args)
                        if (argsTokens <= 0) continue
                        val target = (argsTokens - (total - usableTokens)).coerceAtLeast(0)
                        val clipped = ContextBudget.clipText(call.args, target)
                        if (clipped != call.args) {
                            calls = calls.toMutableList().also { it[j] = call.copy(args = clipped) }
                            prompt.inRun[i] = prompt.inRun[i].copy(toolCalls = calls)
                            total = estimatePromptTokens(prompt)
                        }
                    }
                }
            }
        }
        return total
    }

    private fun firstInRunGroupEnd(messages: List<ChatMessage>): Int {
        if (messages.isEmpty()) return 0
        if (messages[0].role != "assistant") return 1
        var i = 1
        while (i < messages.size && messages[i].role == "tool") i++
        return i
    }

    private fun estimatePromptTokens(prompt: BudgetedPrompt): Int =
        ContextBudget.estimateMessageTokens(prompt.system) +
            ContextBudget.estimateMessagesTokens(prompt.history) +
            ContextBudget.estimateMessageTokens(prompt.turn) +
            ContextBudget.estimateMessagesTokens(prompt.inRun) +
            ContextBudget.estimateToolSchemasTokens(prompt.tools)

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

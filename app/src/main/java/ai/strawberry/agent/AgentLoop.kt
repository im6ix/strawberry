package ai.strawberry.agent

import ai.strawberry.net.ChatMessage
import ai.strawberry.net.ChatModel
import ai.strawberry.net.ChatRequest
import ai.strawberry.net.ModelCatalog
import ai.strawberry.net.PendingToolCall
import ai.strawberry.net.StreamEvent
import ai.strawberry.store.ApprovalKind
import kotlin.coroutines.cancellation.CancellationException
import java.time.ZonedDateTime
import org.json.JSONArray
import org.json.JSONObject

/** Serializable state of one in-flight model/tool loop, captured at an approval boundary. */
data class LoopSnapshot(
    val agentId: Long?,
    val depth: Int,
    val model: String,
    val system: ChatMessage,
    val history: List<ChatMessage>,
    val turn: ChatMessage,
    val inRun: List<ChatMessage>,
    val baseToolsJson: String,
    val promptToolsJson: String,
    val executed: Int,
    val lastText: String,
    val pendingCalls: List<PendingToolCall>,
    val cachePages: List<ai.strawberry.browse.ExtractedPage>,
    val messages: List<SentMessage> = emptyList(),
)

/** Unwinds a chain to the runtime with the deepest approval and every suspended loop frame. */
class LoopParkSignal(
    val request: ApprovalRequest,
    val frames: List<LoopSnapshot>,
) : RuntimeException(approvalMessage(request))

private fun approvalMessage(request: ApprovalRequest): String = when (request.kind) {
    ApprovalKind.ASK_USER -> "waiting for user answer: ${request.question}"
    ApprovalKind.POLICY_GATE -> "waiting for permission: ${request.question}"
}

/** How a parked loop call continues once the user has answered. */
sealed class LoopResume {
    /** The selected ask_user choice label, returned to the model as the tool result. */
    data class Answer(val text: String) : LoopResume()

    /** A tool result provided by the runtime (for example a completed delegated child). */
    data class Result(val result: ToolResult) : LoopResume()

    /** Execute the pending capability-gated call without gating it a second time. */
    data object ExecuteApproved : LoopResume()
}

class AgentLoop(
    private val client: ChatModel,
    private val registry: ToolRegistry,
    private val maxToolCalls: Int = DEFAULT_MAX_TOOL_CALLS,
    private val cache: PageCache = PageCache(),
    private val systemPrompt: String = SystemPrompt.text(ZonedDateTime.now()),
    private val runInfo: (String) -> RunInfo = { RunInfo() },
    private val providedToolSchemas: JSONArray? = null,
    private val sentMessages: () -> List<SentMessage> = { emptyList() },
) {

    private class BudgetedPrompt(
        var system: ChatMessage,
        val history: MutableList<ChatMessage>,
        var turn: ChatMessage,
        val inRun: MutableList<ChatMessage>,
        var tools: JSONArray,
    )

    private class LoopState(
        val model: String,
        val prompt: BudgetedPrompt,
        var executed: Int,
        var lastText: String,
        var pendingCalls: List<PendingToolCall>,
    )

    suspend fun run(
        model: String,
        turn: ChatMessage,
        history: List<ChatMessage>,
        emit: (LoopEvent) -> Unit,
    ): String {
        val baseTools = providedToolSchemas ?: registry.schemas()
        val ctx = RunContext(cache, { emit(it) }, runInfo(model))
        val prompt = BudgetedPrompt(
            system = ChatMessage("system", systemPrompt),
            history = history.toMutableList(),
            turn = turn,
            inRun = mutableListOf(),
            tools = baseTools,
        )
        val state = LoopState(
            model = model,
            prompt = prompt,
            executed = 0,
            lastText = "",
            pendingCalls = emptyList(),
        )
        return continueLoop(state, baseTools, ctx, emit, resume = null, newMessages = emptyList())
    }

    /**
     * Continues a parked loop from its snapshot with the user's decision for the pending call.
     * Any further approval raises a fresh [LoopParkSignal] from the current frame downward.
     */
    suspend fun resume(
        model: String,
        snapshot: LoopSnapshot,
        resume: LoopResume,
        emit: (LoopEvent) -> Unit,
        newMessages: List<ChatMessage> = emptyList(),
    ): String {
        val baseTools = JSONArray(snapshot.baseToolsJson)
        val prompt = BudgetedPrompt(
            system = snapshot.system,
            history = snapshot.history.toMutableList(),
            turn = snapshot.turn,
            inRun = snapshot.inRun.toMutableList(),
            tools = JSONArray(snapshot.promptToolsJson),
        )
        val state = LoopState(
            model = model,
            prompt = prompt,
            executed = snapshot.executed,
            lastText = snapshot.lastText,
            pendingCalls = snapshot.pendingCalls,
        )
        val ctx = RunContext(cache, { emit(it) }, runInfo(model))
        return continueLoop(state, baseTools, ctx, emit, resume = resume, newMessages = newMessages)
    }

    private suspend fun continueLoop(
        state: LoopState,
        baseTools: JSONArray,
        ctx: RunContext,
        emit: (LoopEvent) -> Unit,
        resume: LoopResume?,
        newMessages: List<ChatMessage>,
    ): String {
        val usableTokens = ContextBudget.usableWindow(ModelCatalog.contextWindow(state.model))
        val toolResultLimit = ContextBudget.toolResultTokenLimit(usableTokens)
        val pendingNewMessages = newMessages.toMutableList()
        var pendingResume: LoopResume? = resume

        while (true) {
            if (state.pendingCalls.isEmpty()) {
                if (pendingNewMessages.isNotEmpty()) {
                    state.prompt.inRun += pendingNewMessages
                    pendingNewMessages.clear()
                }
                fitToBudget(state.prompt, baseTools, usableTokens)
                val messages = buildList {
                    add(state.prompt.system)
                    addAll(state.prompt.history)
                    add(state.prompt.turn)
                    addAll(state.prompt.inRun)
                }
                val result = client.streamChat(
                    ChatRequest(state.model, messages, state.prompt.tools),
                ) { event ->
                    if (event is StreamEvent.TextDelta) emit(LoopEvent.AnswerDelta(event.text))
                }
                state.lastText = result.content

                // A truncated or empty stream is a valid (possibly empty) answer, never a crash.
                if (result.toolCalls.isEmpty()) return finish(result.content, ctx, emit)

                state.prompt.inRun += ChatMessage(
                    "assistant",
                    result.content,
                    toolCalls = result.toolCalls,
                )
                state.pendingCalls = result.toolCalls
            }

            val call = state.pendingCalls.first()
            val action = pendingResume
            pendingResume = null
            val toolResult: ToolResult = if (action != null) {
                try {
                    when (action) {
                        is LoopResume.Answer -> ToolResult(true, JSONObject().put("answer", action.text))
                        is LoopResume.Result -> action.result
                        LoopResume.ExecuteApproved -> dispatch(call, ctx, emit, preApproved = true)
                    }
                } catch (e: ApprovalRequiredException) {
                    throw LoopParkSignal(e.request, listOf(snapshot(state, baseTools, ctx)))
                } catch (e: LoopParkSignal) {
                    val frame = snapshot(state, baseTools, ctx)
                    throw LoopParkSignal(e.request, listOf(frame) + e.frames)
                }
            } else {
                if (state.executed >= maxToolCalls) {
                    return finish(forcedAnswer(state.lastText), ctx, emit)
                }
                state.executed++
                try {
                    dispatch(call, ctx, emit, preApproved = false)
                } catch (e: ApprovalRequiredException) {
                    throw LoopParkSignal(e.request, listOf(snapshot(state, baseTools, ctx)))
                } catch (e: LoopParkSignal) {
                    val frame = snapshot(state, baseTools, ctx)
                    throw LoopParkSignal(e.request, listOf(frame) + e.frames)
                }
            }

            val content = ContextBudget.clipText(toolResult.json.toString(), toolResultLimit)
            state.prompt.inRun += ChatMessage("tool", content, toolCallId = call.id)
            state.pendingCalls = state.pendingCalls.drop(1)

            if (state.executed == maxToolCalls - 1) {
                emit(LoopEvent.WrapUpNotice)
                state.prompt.inRun += ChatMessage("user", SystemPrompt.wrapUpNotice)
            }
            if (state.executed >= maxToolCalls) {
                return finish(forcedAnswer(state.lastText), ctx, emit)
            }
        }
    }

    private fun snapshot(
        state: LoopState,
        baseTools: JSONArray,
        ctx: RunContext,
    ): LoopSnapshot = LoopSnapshot(
        agentId = ctx.info.agentId,
        depth = ctx.info.delegationDepth,
        model = state.model,
        system = state.prompt.system,
        history = state.prompt.history.toList(),
        turn = state.prompt.turn,
        inRun = state.prompt.inRun.toList(),
        baseToolsJson = baseTools.toString(),
        promptToolsJson = state.prompt.tools.toString(),
        executed = state.executed,
        lastText = state.lastText,
        pendingCalls = state.pendingCalls.toList(),
        cachePages = ctx.cache.snapshot(),
        messages = sentMessages(),
    )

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
        preApproved: Boolean,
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
            val capability = tool.capability ?: PolicyGate.capabilityForToolName(tool.name)
            val hasAgentContext = ctx.info.agentId != null || ctx.info.agentName.isNotBlank()
            val gateResult: ToolResult? = if (!preApproved && capability != null && hasAgentContext) {
                val granted = capability.allowsPersistentGrant &&
                    ctx.info.agentId != null &&
                    ctx.info.hasGrant(capability)
                if (granted) {
                    null
                } else {
                    when (val gate = tool.approvalGate(args, ctx)) {
                        is ToolGate.Approval -> throw ApprovalRequiredException(gate.request)
                        is ToolGate.Invalid -> ToolResult.error(gate.message)
                        null -> throw ApprovalRequiredException(
                            PolicyGate.requestFor(ctx.info.agentName, capability),
                        )
                    }
                }
            } else {
                null
            }
            if (gateResult != null) {
                gateResult
            } else {
                try {
                    tool.execute(args, ctx)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: TurnChainStopException) {
                    throw e
                } catch (e: ApprovalRequiredException) {
                    throw e
                } catch (e: LoopParkSignal) {
                    throw e
                } catch (e: Exception) {
                    ToolResult.error("${call.name} failed: ${e.message}")
                }
            }
        }
        emit(LoopEvent.ToolFinished(result))
        return result
    }

    private fun forcedAnswer(lastText: String): String = lastText.ifBlank { CAP_ANSWER }

    /**
     * Routes a plain assistant reply through the real send_message tool so it is saved,
     * streamed, and collected like any other assistant message.
     */
    private suspend fun finish(
        answer: String,
        ctx: RunContext,
        emit: (LoopEvent) -> Unit,
    ): String {
        if (answer.isNotBlank() && registry.get(SendMessageTool.NAME) != null) {
            val call = PendingToolCall(
                index = 0,
                id = "send_message_auto",
                name = SendMessageTool.NAME,
                args = JSONObject().put("text", answer).toString(),
            )
            dispatch(call, ctx, emit, preApproved = false)
            return done("", ctx, emit)
        }
        return done(answer, ctx, emit)
    }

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

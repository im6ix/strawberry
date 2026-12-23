package ai.strawberry.agent

import ai.strawberry.net.ChatModel
import ai.strawberry.net.ModelCatalog
import ai.strawberry.store.Agent
import ai.strawberry.store.AgentStore
import ai.strawberry.store.AgentThread
import ai.strawberry.store.ChatStore
import ai.strawberry.store.StoredThreadMessage
import ai.strawberry.store.ThreadKind
import ai.strawberry.ui.common.ImageStore
import java.time.Clock
import java.time.ZoneId
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject

/** Tunable turn-chain limits. */
data class TurnChainLimits(
    val maxDelegationDepth: Int = TurnChainRunner.MAX_DELEGATION_DEPTH,
    val maxAgentTurns: Int = TurnChainRunner.MAX_AGENT_TURNS,
)

data class TurnAnswer(
    val agentId: Long,
    val agentName: String,
    val content: String,
)

data class TurnChainResult(
    val threadId: Long,
    val answers: List<TurnAnswer>,
    val stoppedAtLimit: Boolean = false,
)

/**
 * Executes one user message through one or more agent runs, including group routing and
 * delegation frames. Each agent gets its own prompt, model, tools and transcript view.
 */
class TurnChainRunner(
    private val store: ChatStore,
    private val agents: AgentStore,
    private val client: ChatModel,
    private val defaultModel: () -> String = { ModelCatalog.defaultId },
    private val toolFactory: (Agent, AgentThread, PageCache) -> List<Tool> = { _, _, _ -> emptyList() },
    private val router: GroupRouter = GroupRouter(client, defaultModel),
    private val limits: TurnChainLimits = TurnChainLimits(),
    private val maxToolCalls: Int = AgentLoop.DEFAULT_MAX_TOOL_CALLS,
    private val clock: Clock = Clock.systemDefaultZone(),
    private val zone: ZoneId = ZoneId.systemDefault(),
    private val compactor: ThreadCompactor = ThreadCompactor(store, agents, client, defaultModel),
    private val compactionScope: CoroutineScope? = null,
) {

    private val contextAssembler = ContextAssembler()

    suspend fun run(
        threadId: Long,
        prompt: String,
        attachmentPath: String? = null,
        attachmentMime: String? = null,
        saveUserMessage: Boolean = true,
        emit: (LoopEvent) -> Unit = {},
    ): TurnChainResult = lockFor(threadId).withLock {
        runLocked(
            threadId = threadId,
            prompt = prompt,
            attachmentPath = attachmentPath,
            attachmentMime = attachmentMime,
            saveUserMessage = saveUserMessage,
            emit = emit,
        )
    }

    private fun lockFor(threadId: Long): Mutex {
        val slot = ((threadId and Long.MAX_VALUE) % THREAD_LOCKS.size).toInt()
        return THREAD_LOCKS[slot]
    }

    private suspend fun runLocked(
        threadId: Long,
        prompt: String,
        attachmentPath: String?,
        attachmentMime: String?,
        saveUserMessage: Boolean,
        emit: (LoopEvent) -> Unit,
    ): TurnChainResult {
        val initialThread = store.thread(threadId)
            ?: return TurnChainResult(threadId, emptyList())
        if (saveUserMessage) {
            store.saveMessage(threadId, "user", prompt, attachmentPath, attachmentMime)
        }
        compactLazily(threadId)
        val thread = store.thread(threadId) ?: initialThread
        val afterUser = store.messageRows(threadId)
        val currentUserIndex = afterUser.indexOfLast { it.message.role == "user" }
        val baseHistory = if (currentUserIndex >= 0) {
            afterUser.filterIndexed { index, _ -> index != currentUserIndex }
        } else {
            afterUser
        }
        val rootImages = attachmentPath?.let { path ->
            listOfNotNull(runCatching { ImageStore.base64(path) }.getOrNull())
        } ?: emptyList()
        val turnCounter = intArrayOf(0)
        val answers = mutableListOf<TurnAnswer>()
        var stoppedAtLimit = false

        try {
            val targets = resolveTargets(thread, prompt, baseHistory)
            for (target in targets) {
                val allNow = store.messageRows(threadId)
                // Keep earlier history, earlier agents' outputs, and the current prompt as the turn.
                val history = if (currentUserIndex >= 0 && currentUserIndex < allNow.size) {
                    allNow.filterIndexed { index, _ -> index != currentUserIndex }
                } else {
                    allNow
                }
                val chain = ChainState()
                val answer = runFrame(
                    thread = thread,
                    agent = target,
                    depth = 0,
                    historyMessages = history,
                    turnText = prompt,
                    images = rootImages,
                    chain = chain,
                    turnCounter = turnCounter,
                    emit = emit,
                )
                answers += TurnAnswer(target.id, target.name, answer)
            }
        } catch (e: TurnChainStopException) {
            stoppedAtLimit = true
            if (store.threadExists(threadId)) {
                store.saveMessage(threadId, "system", NOTICE_TURN_LIMIT)
            }
        }
        maybeCompactAsync(threadId)
        return TurnChainResult(threadId, answers, stoppedAtLimit)
    }

    private suspend fun resolveTargets(
        thread: AgentThread,
        prompt: String,
        recentMessages: List<StoredThreadMessage>,
    ): List<Agent> = when (thread.kind) {
        ThreadKind.DIRECT -> listOfNotNull(thread.ownerAgentId?.let(agents::get))
        ThreadKind.GROUP -> {
            val members = store.members(thread.id).mapNotNull(agents::get)
            val mentioned = mentionedAgents(prompt, members)
            if (mentioned.isNotEmpty()) {
                mentioned
            } else {
                val chosen = router.chooseStored(
                    userMessage = prompt,
                    recent = recentMessages.map { it.message },
                    members = members,
                    speakerNames = agents.list().associate { it.id to it.name },
                )
                val valid = chosen?.takeIf { candidate -> members.any { it.id == candidate.id } }
                if (valid != null) {
                    listOf(valid)
                } else {
                    store.saveMessage(thread.id, "system", NOTICE_NO_MENTION)
                    emptyList()
                }
            }
        }
    }

    private fun mentionedAgents(prompt: String, members: List<Agent>): List<Agent> {
        if (members.isEmpty()) return emptyList()
        val found = mutableListOf<Pair<Int, Agent>>()
        val claimed = BooleanArray(prompt.length)
        members.sortedByDescending { it.name.length }.forEach { member ->
            if (member.name.isBlank()) return@forEach
            val regex = Regex(
                "(?i)(?<![\\p{L}\\p{N}_])@" + Regex.escape(member.name) + "(?![\\p{L}\\p{N}_])",
            )
            regex.findAll(prompt).forEach { match ->
                val range = match.range
                if ((range.first..range.last).none { claimed[it] }) {
                    for (i in range) claimed[i] = true
                    found += range.first to member
                }
            }
        }
        return found.sortedBy { it.first }.map { it.second }.distinctBy { it.id }
    }

    private suspend fun runFrame(
        thread: AgentThread,
        agent: Agent,
        depth: Int,
        historyMessages: List<StoredThreadMessage>,
        turnText: String,
        images: List<String>,
        chain: ChainState,
        turnCounter: IntArray,
        emit: (LoopEvent) -> Unit,
    ): String {
        if (turnCounter[0] >= limits.maxAgentTurns) {
            throw TurnChainStopException("agent turn limit reached")
        }
        turnCounter[0]++

        val model = agent.modelId?.takeIf { it.isNotBlank() } ?: defaultModel()
        val cache = PageCache()
        val tools = toolFactory(agent, thread, cache).toMutableList()
        if (tools.none { it.name == DELEGATE_TOOL }) tools += DelegateTool()
        if (tools.none { it.name == RecallTools.SEARCH }) tools += RecallTools.all(store, agents)
        val registry = ToolRegistry(tools)
        val names = agents.list().associate { it.id to it.name }
        val systemPrompt = SystemPrompt.forAgent(
            agent = agent,
            teammates = agents.directory(excludeAgentId = agent.id),
            now = clock.instant().atZone(zone),
        )
        val summaryState = store.threadSummary(thread.id)
        val assembled = contextAssembler.assemble(
            agentId = agent.id,
            speakerNames = names,
            baseSystemPrompt = systemPrompt,
            toolSchemas = registry.schemas(),
            contextWindow = ModelCatalog.contextWindow(model),
            summary = summaryState?.summary,
            summaryThroughMessageId = summaryState?.throughMessageId,
            historyMessages = historyMessages,
            turnText = turnText,
            turnImages = images,
        )
        val runInfo = RunInfo(
            chatId = thread.id,
            modelId = model,
            scheduleRun = null,
            clock = clock,
            agentId = agent.id,
            threadId = thread.id,
            isGroupThread = thread.kind == ThreadKind.GROUP,
            delegate = { targetName, task ->
                handleDelegate(
                    caller = agent,
                    depth = depth,
                    thread = thread,
                    chain = chain,
                    targetName = targetName,
                    task = task,
                    turnCounter = turnCounter,
                    emit = emit,
                )
            },
        )
        val loop = AgentLoop(
            client = client,
            registry = registry,
            maxToolCalls = maxToolCalls,
            cache = cache,
            systemPrompt = assembled.systemPrompt,
            runInfo = { runInfo },
            providedToolSchemas = assembled.toolSchemas,
        )
        val answer = loop.run(model, assembled.turn, assembled.history, emit)
        if (store.threadExists(thread.id)) {
            store.saveAgentMessage(thread.id, agent.id, "assistant", answer)
        }
        return answer
    }

    private suspend fun handleDelegate(
        caller: Agent,
        depth: Int,
        thread: AgentThread,
        chain: ChainState,
        targetName: String,
        task: String,
        turnCounter: IntArray,
        emit: (LoopEvent) -> Unit,
    ): ToolResult {
        val target = agents.list().firstOrNull {
            it.name.equals(targetName.trim(), ignoreCase = true) ||
                it.id.toString() == targetName.trim()
        } ?: return ToolResult.error("unknown agent: $targetName")

        if (thread.kind == ThreadKind.GROUP && !store.isMember(thread.id, target.id)) {
            return ToolResult.error("${target.name} is not a member of this group")
        }
        if (depth >= limits.maxDelegationDepth) {
            return ToolResult.error("delegation depth limit reached")
        }
        if (turnCounter[0] >= limits.maxAgentTurns) {
            throw TurnChainStopException("agent turn limit reached")
        }
        val signature = "${target.id}:${task.trim()}"
        if (!chain.visitedSignatures.add(signature)) {
            return ToolResult.error("already delegated to ${target.name} with that same task")
        }
        if (!store.threadExists(thread.id)) return ToolResult.error("thread no longer exists")

        val mention = "@${target.name} ${task.trim()}"
        store.saveAgentMessage(thread.id, caller.id, "assistant", mention)
        val priorMessages = store.messageRows(thread.id)
        val delegatedTurn = "Delegated by ${caller.name}. Complete this task and reply with the result:\n${task.trim()}"
        return try {
            val answer = runFrame(
                thread = thread,
                agent = target,
                depth = depth + 1,
                historyMessages = priorMessages,
                turnText = delegatedTurn,
                images = emptyList(),
                chain = chain,
                turnCounter = turnCounter,
                emit = { event ->
                    // Keep nested streaming out of the root answer; its final message is persisted
                    // as a visible thread message and returned to the caller as the tool result.
                    if (event !is LoopEvent.AnswerDelta && event !is LoopEvent.Done) emit(event)
                },
            )
            ToolResult(
                true,
                JSONObject()
                    .put("agent", target.name)
                    .put("response", answer)
                    .put("answer", answer),
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: TurnChainStopException) {
            throw e
        } catch (e: Exception) {
            ToolResult.error("${target.name} failed: ${e.message ?: "unknown error"}")
        }
    }

    private suspend fun compactLazily(threadId: Long) {
        if (!store.threadExists(threadId)) return
        try {
            compactor.compactIfNeeded(threadId)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // Summarizer failure leaves the old summary/watermark in place.
        }
    }

    private fun maybeCompactAsync(threadId: Long) {
        val scope = compactionScope ?: return
        if (!store.threadExists(threadId)) return
        scope.launch {
            try {
                compactor.compactIfNeeded(threadId)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
            }
        }
    }

    private class ChainState {
        val visitedSignatures: MutableSet<String> = mutableSetOf()
    }

    companion object {
        private const val THREAD_LOCK_STRIPES = 64
        private val THREAD_LOCKS = Array(THREAD_LOCK_STRIPES) { Mutex() }
        const val MAX_DELEGATION_DEPTH = 3
        const val MAX_AGENT_TURNS = 8
        const val DELEGATE_TOOL = "delegate"
        const val NOTICE_NO_MENTION =
            "I couldn't pick a group member for that message. Mention someone with @Name to choose who should answer."
        const val NOTICE_TURN_LIMIT =
            "Stopped: reached the limit of $MAX_AGENT_TURNS agent turns for one message."
    }
}

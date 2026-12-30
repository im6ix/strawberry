package ai.strawberry.agent

import ai.strawberry.memory.LearningNoteExtractor
import ai.strawberry.memory.MemoryPrompt
import ai.strawberry.net.ChatMessage
import ai.strawberry.net.ChatModel
import ai.strawberry.net.ModelCatalog
import ai.strawberry.store.Agent
import ai.strawberry.store.AgentStore
import ai.strawberry.store.AgentThread
import ai.strawberry.store.Approval
import ai.strawberry.store.ApprovalKind
import ai.strawberry.store.ApprovalStore
import ai.strawberry.store.CheckpointStatus
import ai.strawberry.store.ChatStore
import ai.strawberry.store.MemoryStore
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
import org.json.JSONArray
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
    val messages: List<SentMessage> = emptyList(),
)

data class TurnChainResult(
    val threadId: Long,
    val answers: List<TurnAnswer>,
    val stoppedAtLimit: Boolean = false,
    val parked: Boolean = false,
    val approvalId: Long? = null,
    val messages: List<SentMessage> = emptyList(),
)

/** Runtime configuration for a scheduled background turn chain. */
data class BackgroundRunInfo(
    val scheduleId: Long,
    val scheduleRunId: Long,
    val revision: Int,
    val mode: String,
    val threadId: Long,
    val ownerAgentId: Long?,
)

/**
 * Executes one user message through one or more agent runs, including group routing and
 * delegation frames. Each agent gets its own prompt, model, tools and transcript view.
 * Approvals park the entire frame stack as a persisted checkpoint and resume later.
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
    private val approvalStore: ApprovalStore? = null,
    private val approvalTtlMillis: () -> Long = { DEFAULT_APPROVAL_TTL_MS },
    private val onApprovalCreated: ((Approval) -> Unit)? = null,
    private val spawnStarter: (suspend (Agent, AgentThread, String) -> Unit)? = null,
    private val memoryStore: MemoryStore = MemoryStore(store),
    private val learningExtractor: LearningNoteExtractor? = null,
    private val background: BackgroundRunInfo? = null,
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
        val savedPromptId = if (saveUserMessage) {
            store.saveMessage(threadId, "user", prompt, attachmentPath, attachmentMime)
        } else {
            null
        }
        compactLazily(threadId)
        val thread = store.thread(threadId) ?: initialThread
        val afterUser = store.messageRows(threadId)
        val currentUserIndex = if (savedPromptId != null) {
            afterUser.indexOfFirst { it.id == savedPromptId }
        } else {
            afterUser.indexOfLast { it.message.role == "user" }
        }
        val promptMessageId = savedPromptId ?: afterUser.getOrNull(currentUserIndex)?.id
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
        val runMessages = mutableListOf<SentMessage>()
        val chain = ChainState()
        var stoppedAtLimit = false
        var targets: List<Agent> = emptyList()
        var targetIndex = 0

        try {
            targets = resolveTargets(thread, prompt, baseHistory)
            for ((index, target) in targets.withIndex()) {
                targetIndex = index
                val allNow = store.messageRows(threadId)
                // Keep earlier history, earlier agents' outputs, and the current prompt as the turn.
                val history = historyForPrompt(allNow, promptMessageId, currentUserIndex)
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
                    runMessages = runMessages,
                )
                answers += answer
            }
        } catch (e: LoopParkSignal) {
            val approval = park(
                thread = thread,
                signal = e,
                targets = targets,
                targetIndex = targetIndex,
                answers = answers.toList(),
                messages = runMessages.toList(),
                prompt = prompt,
                promptMessageId = promptMessageId,
                attachmentPath = attachmentPath,
                attachmentMime = attachmentMime,
                rootImages = rootImages,
                turnCounter = turnCounter[0],
                chain = chain,
            )
            return TurnChainResult(
                threadId = threadId,
                answers = answers.toList(),
                parked = true,
                approvalId = approval.id,
                messages = runMessages.toList(),
            )
        } catch (e: TurnChainStopException) {
            stoppedAtLimit = true
            if (store.threadExists(threadId)) {
                store.saveMessage(threadId, "system", NOTICE_TURN_LIMIT)
            }
        }
        maybeCompactAsync(threadId)
        return TurnChainResult(threadId, answers, stoppedAtLimit, messages = runMessages.toList())
    }

    /**
     * Runs one scheduled occurrence through the same turn-chain runtime as a chat run:
     * owning agent identity, memory, tools, delegation, approvals and limits all apply.
     * The synthetic scheduled prompt is never stored as a user message; only delegated
     * messages are persisted here. The final root answer is returned to the caller for
     * scheduled delivery.
     */
    suspend fun runBackground(
        prompt: String,
        emit: (LoopEvent) -> Unit = {},
    ): TurnChainResult {
        val info = background ?: error("background run configuration is missing")
        val threadId = info.threadId
        return lockFor(threadId).withLock {
            val initialThread = store.thread(threadId)
                ?: return@withLock TurnChainResult(threadId, emptyList())
            compactLazily(threadId)
            val thread = store.thread(threadId) ?: initialThread
            val ownerId = info.ownerAgentId ?: thread.ownerAgentId
            val target = ownerId?.let { agents.get(it) }
                ?: return@withLock TurnChainResult(threadId, emptyList())
            val history = store.messageRows(threadId)
            val turnCounter = intArrayOf(0)
            val answers = mutableListOf<TurnAnswer>()
            val runMessages = mutableListOf<SentMessage>()
            val chain = ChainState()
            var stoppedAtLimit = false
            try {
                val answer = runFrame(
                    thread = thread,
                    agent = target,
                    depth = 0,
                    historyMessages = history,
                    turnText = prompt,
                    images = emptyList(),
                    chain = chain,
                    turnCounter = turnCounter,
                    emit = emit,
                    runMessages = runMessages,
                )
                answers += answer
            } catch (e: LoopParkSignal) {
                val approval = park(
                    thread = thread,
                    signal = e,
                    targets = listOf(target),
                    targetIndex = 0,
                    answers = answers.toList(),
                    messages = runMessages.toList(),
                    prompt = prompt,
                    promptMessageId = null,
                    attachmentPath = null,
                    attachmentMime = null,
                    rootImages = emptyList(),
                    turnCounter = turnCounter[0],
                    chain = chain,
                )
                return@withLock TurnChainResult(
                    threadId = threadId,
                    answers = answers.toList(),
                    parked = true,
                    approvalId = approval.id,
                    messages = runMessages.toList(),
                )
            } catch (e: TurnChainStopException) {
                stoppedAtLimit = true
                if (store.threadExists(threadId)) {
                    store.saveMessage(threadId, "system", NOTICE_TURN_LIMIT)
                }
            }
            maybeCompactAsync(threadId)
            TurnChainResult(threadId, answers, stoppedAtLimit, messages = runMessages.toList())
        }
    }

    /** Resumes a parked background chain checkpoint; the caller already claimed it for resume. */
    suspend fun resumeBackground(
        approval: Approval,
        checkpoint: ChainCheckpoint,
        initialAction: LoopResume,
        emit: (LoopEvent) -> Unit = {},
    ): TurnChainResult {
        val info = background
            ?: error("background run configuration is missing")
        if (checkpoint.background == null || info.scheduleId != checkpoint.background.scheduleId ||
            info.scheduleRunId != checkpoint.background.scheduleRunId
        ) {
            error("background checkpoint does not match the runner configuration")
        }
        return lockFor(checkpoint.threadId).withLock {
            val thread = store.thread(checkpoint.threadId)
                ?: return@withLock TurnChainResult(checkpoint.threadId, emptyList())
            if (!checkpoint.canResume(store, agents, approval)) {
                return@withLock TurnChainResult(checkpoint.threadId, emptyList())
            }
            approvalStore?.markCheckpoint(approval.id, CheckpointStatus.RESUMED)
            resumeCheckpoint(thread, checkpoint, initialAction, emit)
        }
    }

    /**
     * Resumes a parked foreground chain after its approval was answered. Caller must have
     * already transitioned the approval out of pending; any new approval parks a new checkpoint.
     */
    suspend fun resumeApproval(
        approvalId: Long,
        emit: (LoopEvent) -> Unit = {},
    ): TurnChainResult {
        val approvalStore = approvalStore
            ?: return TurnChainResult(0L, emptyList())
        val approval = approvalStore.get(approvalId)
            ?: return TurnChainResult(0L, emptyList())
        val threadId = approval.threadId
        return lockFor(threadId).withLock {
            val stored = approvalStore.activeCheckpoint(approvalId)
                ?: return@withLock TurnChainResult(threadId, emptyList())
            val checkpoint = ChainCheckpointCodec.decode(stored.payload)
            if (checkpoint == null || checkpoint.background != null) {
                approvalStore.markCheckpoint(approvalId, CheckpointStatus.CANCELLED)
                return@withLock TurnChainResult(threadId, emptyList())
            }
            val thread = store.thread(threadId)
            if (thread == null || !checkpoint.canResume(store, agents, approval)) {
                approvalStore.markCheckpoint(approvalId, CheckpointStatus.CANCELLED)
                return@withLock TurnChainResult(threadId, emptyList())
            }
            val action = when (approval.kind) {
                ApprovalKind.ASK_USER -> LoopResume.Answer(approval.answer.orEmpty())
                ApprovalKind.POLICY_GATE -> LoopResume.ExecuteApproved
            }
            approvalStore.markCheckpoint(approvalId, CheckpointStatus.RESUMED)
            try {
                resumeCheckpoint(thread, checkpoint, action, emit)
            } catch (e: CancellationException) {
                approvalStore.markCheckpoint(approvalId, CheckpointStatus.CANCELLED)
                throw e
            } catch (e: Exception) {
                approvalStore.markCheckpoint(approvalId, CheckpointStatus.CANCELLED)
                throw e
            }
        }
    }

    private suspend fun resumeCheckpoint(
        thread: AgentThread,
        checkpoint: ChainCheckpoint,
        initialAction: LoopResume,
        emit: (LoopEvent) -> Unit,
    ): TurnChainResult {
        val answers = checkpoint.answers.toMutableList()
        val runMessages = checkpoint.messages.ifEmpty {
            checkpoint.answers.flatMap { it.messages } + checkpoint.frames.flatMap { it.messages }
        }.toMutableList()
        val chain = ChainState(checkpoint.visitedSignatures)
        val turnCounter = intArrayOf(checkpoint.turnCounter)
        val frames = checkpoint.frames.toMutableList()
        var currentTargetIndex = checkpoint.targetIndex
        var action = initialAction
        // Snapshot messages added while parked once; messages produced during this resume are
        // returned through frame results, not replayed back into every frame as new user input.
        val speakerNames = agents.list().associate { it.id to it.name }
        val pausedRows = checkpoint.watermarkMessageId?.let { watermark ->
            store.messageRows(thread.id).filter { it.id > watermark }
        }.orEmpty()
        while (frames.isNotEmpty()) {
            val snap = frames.last()
            val agent = snap.agentId?.let { agents.get(it) }
            if (agent == null) {
                if (frames.size > 1) {
                    frames.removeAt(frames.lastIndex)
                    action = LoopResume.Result(ToolResult.error("delegated agent is no longer available"))
                    continue
                }
                return TurnChainResult(thread.id, answers.toList(), messages = runMessages.toList())
            }
            val threadNow = store.thread(thread.id)
            if (threadNow == null) return TurnChainResult(thread.id, answers.toList(), messages = runMessages.toList())
            val cache = PageCache().also { it.restore(snap.cachePages) }
            val frameMessages = snap.messages.toMutableList()
            val tools = toolsFor(agent, threadNow, cache, emit, frameMessages, runMessages)
            val registry = ToolRegistry(tools)
            val runInfo = runInfoFor(agent, snap.depth, threadNow, chain, turnCounter, emit, runMessages)
            val loop = AgentLoop(
                client = client,
                registry = registry,
                maxToolCalls = maxToolCalls,
                cache = cache,
                systemPrompt = snap.system.content,
                runInfo = { runInfo },
                providedToolSchemas = JSONArray(snap.baseToolsJson),
                sentMessages = { frameMessages.toList() },
            )
            val newMessages = pausedRows.mapNotNull { row ->
                TranscriptRenderer.toChatMessage(agent.id, speakerNames, row.message)
            }
            try {
                loop.resume(snap.model, snap, action, emit, newMessages)
                val frameAnswer = TurnAnswer(
                    agentId = agent.id,
                    agentName = agent.name,
                    content = combinedMessageText(frameMessages),
                    messages = frameMessages.toList(),
                )
                if (store.threadExists(thread.id)) {
                    recordLearning(agent, thread.id, snap.turn.content, frameAnswer.content)
                }
                frames.removeAt(frames.lastIndex)
                if (frames.isEmpty()) {
                    answers += frameAnswer
                    break
                }
                action = LoopResume.Result(delegateResult(agent, frameAnswer.content))
            } catch (e: LoopParkSignal) {
                val allFrames = frames.dropLast(1) + e.frames
                val approval = park(
                    thread = threadNow,
                    signal = LoopParkSignal(e.request, allFrames),
                    targets = checkpoint.targetIds.mapNotNull { agents.get(it) },
                    targetIndex = currentTargetIndex,
                    answers = answers.toList(),
                    messages = runMessages.toList(),
                    prompt = checkpoint.prompt,
                    promptMessageId = checkpoint.promptMessageId,
                    attachmentPath = checkpoint.attachmentPath,
                    attachmentMime = checkpoint.attachmentMime,
                    rootImages = checkpoint.rootImages,
                    turnCounter = turnCounter[0],
                    chain = chain,
                )
                return TurnChainResult(
                    threadId = thread.id,
                    answers = answers.toList(),
                    parked = true,
                    approvalId = approval.id,
                    messages = runMessages.toList(),
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: TurnChainStopException) {
                if (store.threadExists(thread.id)) {
                    store.saveMessage(thread.id, "system", NOTICE_TURN_LIMIT)
                }
                maybeCompactAsync(thread.id)
                return TurnChainResult(thread.id, answers.toList(), stoppedAtLimit = true, messages = runMessages.toList())
            } catch (e: Exception) {
                if (frames.size > 1) {
                    frames.removeAt(frames.lastIndex)
                    action = LoopResume.Result(
                        ToolResult.error("${agent.name} failed: ${e.message ?: "unknown error"}"),
                    )
                    continue
                }
                throw e
            }
        }

        // The resumed root frame finished; continue any remaining root targets for the message.
        val threadNow = store.thread(thread.id)
            ?: return TurnChainResult(thread.id, answers.toList(), messages = runMessages.toList())
        val targetIds = checkpoint.targetIds
        for (index in (currentTargetIndex + 1) until targetIds.size) {
            currentTargetIndex = index
            val target = agents.get(targetIds[index]) ?: continue
            val allNow = store.messageRows(thread.id)
            val history = historyForPrompt(allNow, checkpoint.promptMessageId, -1)
            try {
                val answer = runFrame(
                    thread = threadNow,
                    agent = target,
                    depth = 0,
                    historyMessages = history,
                    turnText = checkpoint.prompt,
                    images = checkpoint.rootImages,
                    chain = chain,
                    turnCounter = turnCounter,
                    emit = emit,
                    runMessages = runMessages,
                )
                answers += answer
            } catch (e: LoopParkSignal) {
                val approval = park(
                    thread = threadNow,
                    signal = e,
                    targets = targetIds.mapNotNull { agents.get(it) },
                    targetIndex = currentTargetIndex,
                    answers = answers.toList(),
                    messages = runMessages.toList(),
                    prompt = checkpoint.prompt,
                    promptMessageId = checkpoint.promptMessageId,
                    attachmentPath = checkpoint.attachmentPath,
                    attachmentMime = checkpoint.attachmentMime,
                    rootImages = checkpoint.rootImages,
                    turnCounter = turnCounter[0],
                    chain = chain,
                )
                return TurnChainResult(
                    threadId = thread.id,
                    answers = answers.toList(),
                    parked = true,
                    approvalId = approval.id,
                    messages = runMessages.toList(),
                )
            } catch (e: TurnChainStopException) {
                if (store.threadExists(thread.id)) {
                    store.saveMessage(thread.id, "system", NOTICE_TURN_LIMIT)
                }
                maybeCompactAsync(thread.id)
                return TurnChainResult(thread.id, answers.toList(), stoppedAtLimit = true, messages = runMessages.toList())
            }
        }
        maybeCompactAsync(thread.id)
        return TurnChainResult(thread.id, answers.toList(), messages = runMessages.toList())
    }

    private fun historyForPrompt(
        allNow: List<StoredThreadMessage>,
        promptMessageId: Long?,
        fallbackCurrentUserIndex: Int,
    ): List<StoredThreadMessage> =
        if (promptMessageId != null) {
            allNow.filter { it.id != promptMessageId }
        } else if (fallbackCurrentUserIndex in allNow.indices) {
            allNow.filterIndexed { index, _ -> index != fallbackCurrentUserIndex }
        } else {
            allNow
        }

    private fun toolsFor(
        agent: Agent,
        thread: AgentThread,
        cache: PageCache,
        emit: (LoopEvent) -> Unit,
        frameMessages: MutableList<SentMessage>,
        runMessages: MutableList<SentMessage>,
    ): List<Tool> {
        val registered = toolFactory(agent, thread, cache).toMutableList()
        val sendIndex = registered.indexOfFirst { it.name == SendMessageTool.NAME }
        val sendMessage = if (sendIndex >= 0) {
            registered.removeAt(sendIndex)
        } else {
            SendMessageTool { text ->
                val quietMonitorReply = background?.mode.equals("monitor", ignoreCase = true) &&
                    text.equals("NO_REPLY", ignoreCase = true)
                if (quietMonitorReply) {
                    ToolResult(true, JSONObject().put("sent", true))
                } else {
                    val saved = runCatching {
                        store.saveAgentMessage(thread.id, agent.id, "assistant", text)
                    }.getOrNull()
                    if (saved == null) {
                        ToolResult.error("message could not be saved")
                    } else {
                        val message = SentMessage(agent.id, text, messageId = saved)
                        frameMessages += message
                        runMessages += message
                        emit(LoopEvent.MessageSent(agent.id, text))
                        ToolResult(true, JSONObject().put("sent", true))
                    }
                }
            }
        }
        // send_message is the only way to reply, so keep it first: schema fitting trims the tail.
        val tools = mutableListOf<Tool>(sendMessage)
        tools += registered
        if (tools.none { it.name == DELEGATE_TOOL }) tools += DelegateTool()
        if (tools.none { it.name == RecallTools.SEARCH }) tools += RecallTools.all(store, agents)
        if (tools.none { it.name == RememberTool.NAME }) tools += RememberTool(memoryStore, clock)
        if (tools.none { it.name == AskUserTool().name }) tools += AskUserTool()
        if (tools.none { it.name == SpawnAgentTool.NAME }) {
            tools += SpawnAgentTool(
                agents = agents,
                store = store,
                startRun = spawnStarter ?: { _, thread, task ->
                    if (background != null) {
                        error("a background run must provide an explicit spawnStarter")
                    }
                    run(thread.id, task, saveUserMessage = false)
                    Unit
                },
            )
        }
        return PolicyGate.wrap(tools)
    }

    private fun runInfoFor(
        agent: Agent,
        depth: Int,
        thread: AgentThread,
        chain: ChainState,
        turnCounter: IntArray,
        emit: (LoopEvent) -> Unit,
        runMessages: MutableList<SentMessage>,
    ): RunInfo = RunInfo(
        chatId = thread.id,
        modelId = agent.modelId?.takeIf { it.isNotBlank() } ?: defaultModel(),
        scheduleRun = background?.let { ScheduleRunContext(it.scheduleId, it.scheduleRunId) },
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
                runMessages = runMessages,
            )
        },
        agentName = agent.name,
        delegationDepth = depth,
        hasGrant = { capability -> agents.hasGrant(agent.id, capability.key) },
    )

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
        runMessages: MutableList<SentMessage>,
    ): TurnAnswer {
        if (turnCounter[0] >= limits.maxAgentTurns) {
            throw TurnChainStopException("agent turn limit reached")
        }
        turnCounter[0]++

        val model = agent.modelId?.takeIf { it.isNotBlank() } ?: defaultModel()
        val cache = PageCache()
        val frameMessages = mutableListOf<SentMessage>()
        val tools = toolsFor(agent, thread, cache, emit, frameMessages, runMessages)
        val registry = ToolRegistry(tools)
        val names = agents.list().associate { it.id to it.name }
        val systemPrompt = SystemPrompt.forAgent(
            agent = agent,
            teammates = agents.directory(excludeAgentId = agent.id),
            now = clock.instant().atZone(zone),
        )
        val summaryState = store.threadSummary(thread.id)
        val memoryPrompt = MemoryPrompt.format(
            shared = memoryStore.sharedEntries().map { it.text },
            own = memoryStore.agentEntries(agent.id).map { it.text },
            maxTokens = ContextBudget.memoryTokenLimit(
                ContextBudget.usableWindow(ModelCatalog.contextWindow(model)),
            ),
        )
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
            memoryPrompt = memoryPrompt,
        )
        val runInfo = runInfoFor(agent, depth, thread, chain, turnCounter, emit, runMessages)
            .copy(modelId = model)
        val loop = AgentLoop(
            client = client,
            registry = registry,
            maxToolCalls = maxToolCalls,
            cache = cache,
            systemPrompt = assembled.systemPrompt,
            runInfo = { runInfo },
            providedToolSchemas = assembled.toolSchemas,
            sentMessages = { frameMessages.toList() },
        )
        loop.run(model, assembled.turn, assembled.history, emit)
        val frameAnswer = TurnAnswer(
            agentId = agent.id,
            agentName = agent.name,
            content = combinedMessageText(frameMessages),
            messages = frameMessages.toList(),
        )
        if (store.threadExists(thread.id)) {
            recordLearning(agent, thread.id, turnText, frameAnswer.content)
        }
        return frameAnswer
    }

    private fun combinedMessageText(messages: List<SentMessage>): String =
        messages.joinToString("\n\n") { it.content }

    private suspend fun recordLearning(
        agent: Agent,
        threadId: Long,
        turnText: String,
        answer: String,
    ) {
        val extractor = learningExtractor ?: return
        val transcript = buildString {
            append("User: ")
            append(turnText.trim())
            append("\n")
            append(agent.name)
            append(": ")
            append(answer.trim())
        }
        try {
            extractor.extractAndStore(agent, threadId, transcript)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            // Learning extraction is best-effort and never fails the user's run.
        }
    }

    private fun park(
        thread: AgentThread,
        signal: LoopParkSignal,
        targets: List<Agent>,
        targetIndex: Int,
        answers: List<TurnAnswer>,
        messages: List<SentMessage>,
        prompt: String,
        promptMessageId: Long?,
        attachmentPath: String?,
        attachmentMime: String?,
        rootImages: List<String>,
        turnCounter: Int,
        chain: ChainState,
    ): Approval {
        val approvalStore = approvalStore
            ?: error("ApprovalStore is required to park an approval request")
        val deepest = signal.frames.lastOrNull()
            ?: error("parked chain has no frames")
        val requestingAgentId = deepest.agentId
            ?: error("parked frame has no requesting agent")
        val pendingCall = deepest.pendingCalls.firstOrNull()
        val request = signal.request
        val now = clock.millis()
        val expiresAt = now + approvalTtlMillis().coerceAtLeast(0L)
        val base = ChainCheckpoint(
            threadId = thread.id,
            targetIds = targets.map { it.id },
            targetIndex = targetIndex,
            answers = answers,
            messages = messages,
            turnCounter = turnCounter,
            visitedSignatures = chain.visitedSignatures.toSet(),
            prompt = prompt,
            promptMessageId = promptMessageId,
            attachmentPath = attachmentPath,
            attachmentMime = attachmentMime,
            rootImages = rootImages,
            frames = signal.frames,
            background = background?.let {
                BackgroundCheckpoint(
                    scheduleId = it.scheduleId,
                    scheduleRunId = it.scheduleRunId,
                    revision = it.revision,
                    mode = it.mode,
                )
            },
        )
        val approval = approvalStore.createPending(
            threadId = thread.id,
            requestingAgentId = requestingAgentId,
            kind = request.kind,
            capability = request.capability?.key,
            toolName = pendingCall?.name,
            toolCallId = pendingCall?.id,
            question = request.question,
            options = request.options,
            expiresAt = expiresAt,
            now = now,
            payload = request.payload,
            checkpointPayload = { messageId ->
                ChainCheckpointCodec.encode(base.copy(watermarkMessageId = messageId))
            },
        )
        onApprovalCreated?.invoke(approval)
        return approval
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
        runMessages: MutableList<SentMessage>,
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
                    // Keep nested streaming out of the root answer; its sent messages are returned
                    // to the caller as the tool result and shown in the thread.
                    if (event !is LoopEvent.AnswerDelta && event !is LoopEvent.Done) emit(event)
                },
                runMessages = runMessages,
            )
            delegateResult(target, answer.content)
        } catch (e: CancellationException) {
            throw e
        } catch (e: TurnChainStopException) {
            throw e
        } catch (e: LoopParkSignal) {
            throw e
        } catch (e: Exception) {
            ToolResult.error("${target.name} failed: ${e.message ?: "unknown error"}")
        }
    }

    private fun delegateResult(target: Agent, answer: String): ToolResult = ToolResult(
        true,
        JSONObject()
            .put("agent", target.name)
            .put("response", answer)
            .put("answer", answer),
    )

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

    private class ChainState(initial: Set<String> = emptySet()) {
        val visitedSignatures: MutableSet<String> = initial.toMutableSet()
    }

    companion object {
        private const val THREAD_LOCK_STRIPES = 64
        private val THREAD_LOCKS = Array(THREAD_LOCK_STRIPES) { Mutex() }
        const val MAX_DELEGATION_DEPTH = 3
        const val MAX_AGENT_TURNS = 8
        const val DELEGATE_TOOL = "delegate"
        const val DEFAULT_APPROVAL_TTL_MS = 24L * 60L * 60L * 1000L
        const val NOTICE_NO_MENTION =
            "I couldn't pick a group member for that message. Mention someone with @Name to choose who should answer."
        const val NOTICE_TURN_LIMIT =
            "Stopped: reached the limit of $MAX_AGENT_TURNS agent turns for one message."
    }
}

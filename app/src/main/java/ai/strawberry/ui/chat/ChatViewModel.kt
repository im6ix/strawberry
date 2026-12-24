package ai.strawberry.ui.chat

import ai.strawberry.agent.AgentDeriver
import ai.strawberry.agent.DerivedAgent
import ai.strawberry.agent.LoopEvent
import ai.strawberry.agent.TranscriptRenderer
import ai.strawberry.agent.TurnChainRunner
import ai.strawberry.approval.ApprovalManager
import ai.strawberry.approval.ApprovalResult
import ai.strawberry.browse.AssistGateway
import ai.strawberry.net.ChatMessage
import ai.strawberry.net.ModelCatalog
import ai.strawberry.store.AgentStore
import ai.strawberry.store.Approval
import ai.strawberry.store.ApprovalStatus
import ai.strawberry.store.ApprovalStore
import ai.strawberry.store.ChatStore
import ai.strawberry.store.StoredMessage
import ai.strawberry.store.ThreadKind
import ai.strawberry.ui.common.ImageStore
import android.os.SystemClock
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Owns at most one agent run. [newRunner] is called once per [send]; it must build a fresh
 * AgentLoop with a fresh PageCache (cache is per-run state, never session state).
 *
 * When [agents] and [newTurnChain] are supplied, sends run through the multi-agent
 * [TurnChainRunner]; otherwise the original single-run path is preserved for lightweight hosts.
 */
class ChatViewModel(
    private val store: ChatStore,
    private val newRunner: (AssistGateway) -> AgentRunner,
    private val assist: AssistSession,
    private val scope: CoroutineScope = MainScope(),
    private val defaultModel: () -> String = { ModelCatalog.defaultId },
    private val agents: AgentStore? = null,
    private val newTurnChain: ((AssistGateway) -> TurnChainRunner)? = null,
    private val deriveAgent: (suspend (String) -> DerivedAgent)? = null,
    private val approvalStore: ApprovalStore? = null,
    private val approvalManager: ApprovalManager? = null,
) {

    private val _state = MutableStateFlow(ChatUiState(modelId = defaultModel()))
    val state: StateFlow<ChatUiState> = _state.asStateFlow()
    private val metadata = ThreadMetadata(store, agents, defaultModel)

    private var job: Job? = null
    private var foregroundRunStartedAt = 0L
    private val approvalJobs = mutableListOf<Job>()
    private val pendingContinuations = ArrayDeque<QueuedContinuation>()
    private val spawnedRuns = mutableMapOf<Long, SpawnedRun>()

    private class QueuedContinuation(val targetThread: Long) {
        val gate = CompletableDeferred<Unit>()
        var job: Job? = null
        var generation = 0
        var promoted = false
    }

    private class SpawnedRun(
        val threadId: Long,
        val startedAt: Long,
    ) {
        var job: Job? = null
        var feed: List<FeedItem> = emptyList()
        var answer: String = ""
        var interactUrl: String? = null
    }

    private fun activeApprovalJobs(): List<Job> {
        approvalJobs.removeAll { !it.isActive }
        return approvalJobs.toList()
    }

    private fun hasForegroundWork(): Boolean =
        job?.isActive == true ||
            activeApprovalJobs().isNotEmpty() ||
            pendingContinuations.isNotEmpty()

    private fun hasActiveRun(): Boolean =
        hasForegroundWork() || spawnedRuns[chatId] != null

    private fun runningForCurrentChat(hasPending: Boolean): Boolean =
        hasPending || spawnedRuns[chatId] != null

    private fun startedAtForCurrentChat(current: ChatUiState, hasPending: Boolean): Long {
        val spawned = spawnedRuns[chatId]
        if (spawned != null) return spawned.startedAt
        if (hasPending) return current.runStartedAt
        return 0L
    }

    /** Runs the next queued approval continuation as the foreground run once the prior one ends. */
    private fun promoteNextContinuation(): Boolean {
        while (pendingContinuations.isNotEmpty()) {
            val next = pendingContinuations.removeFirst()
            val work = next.job
            if (work == null || !work.isActive) continue
            next.generation = ++runGeneration
            next.promoted = true
            job = work
            val startedAt = SystemClock.elapsedRealtime()
            foregroundRunStartedAt = startedAt
            val visibleStartedAt = spawnedRuns[chatId]?.startedAt ?: startedAt
            _state.update { current ->
                if (chatId == next.targetThread) {
                    current.copy(
                        isRunning = true,
                        answer = "",
                        feed = emptyList(),
                        interactUrl = null,
                        runStartedAt = startedAt,
                    )
                } else {
                    current.copy(isRunning = true, runStartedAt = visibleStartedAt)
                }
            }
            next.gate.complete(Unit)
            return true
        }
        return false
    }

    /** Model chosen for an agent that has not been created yet (the first-message flow). */
    private var pendingModelOverride: String? = null

    // Read on OkHttp's dispatcher thread from the stream callback; written on main.
    @Volatile private var chatId: Long? = null

    // Bumped by send/stop so a run's late completion (or finally) cannot overwrite a newer run.
    private var runGeneration = 0

    init {
        scope.launch {
            assist.pending.collect { request -> _state.update { it.copy(assistRequest = request) } }
        }
        scope.launch {
            ModelCatalog.availableFlow.collect {
                if (_state.value.modelId.isBlank() && defaultModel().isNotBlank()) {
                    _state.update { it.copy(modelId = defaultModel()) }
                }
            }
        }
    }

    private fun approvalsFor(threadId: Long?): List<Approval> {
        if (threadId == null) return emptyList()
        approvalManager?.expireOverdue()
        return approvalStore?.forThread(threadId).orEmpty()
    }

    private fun reloadStateFromStore(threadId: Long) {
        val meta = metadata.forThread(store.thread(threadId))
        val transcript = store.messages(threadId)
        val approvals = approvalsFor(threadId)
        _state.update { current ->
            current.copy(
                transcript = transcript,
                approvals = approvals,
                focusedApprovalId = current.focusedApprovalId?.takeIf { id ->
                    transcript.any { it.approvalId == id } &&
                        approvals.any { it.id == id && it.status == ApprovalStatus.PENDING }
                },
                speakerNames = meta.speakerNames,
                agentId = meta.agentId,
                agentName = meta.agentName,
                agentEmoji = meta.agentEmoji,
                agentColor = meta.agentColor,
                threadTitle = meta.threadTitle,
                isGroup = meta.isGroup,
                groupMemberNames = meta.groupMemberNames,
                modelId = meta.modelId,
                memberModelIds = meta.memberModelIds,
            )
        }
    }

    fun open(chatId: Long, approvalId: Long? = null) {
        if (!store.chatExists(chatId)) {
            if (this.chatId == chatId) {
                this.chatId = null
                pendingModelOverride = null
                val cancelledSpawned = spawnedRuns.remove(chatId)
                cancelledSpawned?.job?.cancel()
                val foreground = hasForegroundWork()
                _state.update {
                    it.copy(
                        chatId = null,
                        transcript = emptyList(),
                        approvals = emptyList(),
                        focusedApprovalId = null,
                        answer = "",
                        feed = emptyList(),
                        interactUrl = null,
                        pendingNewAgent = false,
                        agentId = null,
                        agentName = "",
                        agentEmoji = "",
                        agentColor = "",
                        threadTitle = "",
                        isGroup = false,
                        groupMemberNames = emptyList(),
                        memberModelIds = emptyList(),
                        isRunning = foreground,
                        runStartedAt = if (foreground) {
                            foregroundRunStartedAt.takeIf { it > 0L } ?: it.runStartedAt
                        } else {
                            0L
                        },
                    )
                }
            }
            return
        }
        approvalManager?.expireOverdue()
        val meta = metadata.forThread(store.thread(chatId))
        val approvals = approvalStore?.forThread(chatId).orEmpty()
        val focusedApprovalId = approvalId?.takeIf { id -> approvals.any { it.id == id } }
        val focusRequest = if (focusedApprovalId != null) {
            _state.value.approvalFocusRequest + 1
        } else {
            _state.value.approvalFocusRequest
        }
        pendingModelOverride = null
        val foreground = hasForegroundWork()
        val spawned = spawnedRuns[chatId]
        // Re-entering the chat that is already open (back from Home mid-run) keeps its live state.
        if (this.chatId == chatId) {
            _state.update { current ->
                val running = foreground || spawned != null || current.isRunning
                current.copy(
                    transcript = store.messages(chatId),
                    approvals = approvals,
                    focusedApprovalId = focusedApprovalId,
                    approvalFocusRequest = focusRequest,
                    modelId = meta.modelId,
                    memberModelIds = meta.memberModelIds,
                    speakerNames = meta.speakerNames,
                    isRunning = running,
                    runStartedAt = spawned?.startedAt ?: when {
                        foreground -> foregroundRunStartedAt.takeIf { it > 0L } ?: current.runStartedAt
                        running -> current.runStartedAt
                        else -> 0L
                    },
                    feed = spawned?.feed ?: current.feed,
                    answer = spawned?.answer ?: current.answer,
                    interactUrl = spawned?.interactUrl ?: current.interactUrl,
                )
            }
            return
        }
        this.chatId = chatId
        val startedAt = spawned?.startedAt ?: if (foreground) {
            foregroundRunStartedAt.takeIf { it > 0L } ?: _state.value.runStartedAt
        } else {
            0L
        }
        _state.update {
            it.copy(
                chatId = chatId,
                transcript = store.messages(chatId),
                approvals = approvals,
                focusedApprovalId = focusedApprovalId,
                approvalFocusRequest = focusRequest,
                answer = spawned?.answer ?: "",
                feed = spawned?.feed ?: emptyList(),
                interactUrl = spawned?.interactUrl,
                pendingNewAgent = false,
                agentId = meta.agentId,
                agentName = meta.agentName,
                agentEmoji = meta.agentEmoji,
                agentColor = meta.agentColor,
                threadTitle = meta.threadTitle,
                isGroup = meta.isGroup,
                groupMemberNames = meta.groupMemberNames,
                modelId = meta.modelId,
                memberModelIds = meta.memberModelIds,
                speakerNames = meta.speakerNames,
                isRunning = foreground || spawned != null,
                runStartedAt = startedAt,
            )
        }
    }

    /** Refreshes the visible transcript from SQLite when a background run updated this chat. */
    fun refreshFromStore(chatId: Long) {
        if (this.chatId != chatId) return
        reloadStateFromStore(chatId)
    }

    /** Starts a fresh chat from the stored default model without touching a run already in flight. */
    fun newChat() {
        chatId = null
        pendingModelOverride = null
        val foreground = hasForegroundWork()
        val startedAt = if (foreground) {
            foregroundRunStartedAt.takeIf { it > 0L } ?: _state.value.runStartedAt
        } else {
            0L
        }
        _state.update {
            it.copy(
                chatId = null,
                transcript = emptyList(),
                approvals = emptyList(),
                focusedApprovalId = null,
                answer = "",
                feed = emptyList(),
                interactUrl = null,
                modelId = defaultModel(),
                memberModelIds = emptyList(),
                pendingNewAgent = false,
                agentId = null,
                agentName = "",
                agentEmoji = "",
                agentColor = "",
                threadTitle = "",
                isGroup = false,
                groupMemberNames = emptyList(),
                isRunning = foreground,
                runStartedAt = startedAt,
            )
        }
    }

    /** Prepares a fresh composer whose first message creates a new agent and its main thread. */
    fun startNewAgent() {
        chatId = null
        pendingModelOverride = null
        val foreground = hasForegroundWork()
        val startedAt = if (foreground) {
            foregroundRunStartedAt.takeIf { it > 0L } ?: _state.value.runStartedAt
        } else {
            0L
        }
        _state.update {
            it.copy(
                chatId = null,
                transcript = emptyList(),
                approvals = emptyList(),
                focusedApprovalId = null,
                answer = "",
                feed = emptyList(),
                interactUrl = null,
                modelId = defaultModel(),
                memberModelIds = emptyList(),
                pendingNewAgent = true,
                agentId = null,
                agentName = "",
                agentEmoji = "",
                agentColor = "",
                threadTitle = "",
                isGroup = false,
                groupMemberNames = emptyList(),
                isRunning = foreground,
                runStartedAt = startedAt,
            )
        }
    }

    /** From a direct agent chat: creates another direct thread for the same speaking agent. */
    fun newDirectThreadForCurrentAgent() {
        val agentStore = agents
        if (agentStore == null) {
            newChat()
            return
        }
        val current = _state.value
        val currentThread = current.chatId?.let { store.thread(it) }
        val ownerId = current.agentId
            ?: currentThread?.takeIf { it.kind == ThreadKind.DIRECT }?.ownerAgentId
        if (ownerId != null) {
            val thread = store.newThread(ownerId)
            open(thread.id)
        } else {
            // Group threads have no owner: return to Strawberry's default chat instead of
            // creating an extra direct thread for it.
            val strawberry = agentStore.strawberry()
            open(store.mainThread(strawberry.id).id)
        }
    }

    /**
     * The composer's model picker edits the speaking agent's model override. For a new agent it
     * is applied at creation; group chats have no single model, so the picker is not shown there.
     */
    fun setModel(id: String) {
        val agentStore = agents
        if (agentStore == null) {
            _state.update { it.copy(modelId = id) }
            return
        }
        val current = _state.value
        if (current.pendingNewAgent) {
            pendingModelOverride = id
            _state.update { it.copy(modelId = id) }
            return
        }
        if (current.isGroup) return
        val ownerId = current.agentId
            ?: current.chatId?.let { store.thread(it) }
                ?.takeIf { it.kind == ThreadKind.DIRECT }
                ?.ownerAgentId
        val owner = ownerId?.let { agentStore.get(it) } ?: agentStore.strawberry()
        agentStore.update(owner.copy(modelId = id))
        _state.update { it.copy(modelId = id) }
    }

    /** Clears the live session too, so a cleared history cannot be repopulated or shown stale. */
    fun clearHistory() {
        stop()
        runGeneration++
        val remainingSpawned = spawnedRuns.values.toList()
        spawnedRuns.clear()
        remainingSpawned.forEach { it.job?.cancel() }
        chatId = null
        pendingModelOverride = null
        store.clearAll()
        _state.update {
            ChatUiState(
                modelId = it.modelId,
                memberModelIds = emptyList(),
                speakerNames = metadata.forThread(null).speakerNames,
                focusedApprovalId = null,
            )
        }
    }

    fun send(prompt: String, attachments: List<StoredAttachment> = emptyList()): Boolean {
        if (hasActiveRun()) return false
        if (agents != null && newTurnChain != null) {
            sendThroughTurnChain(prompt, attachments)
            return true
        }
        val chat = chatId?.takeIf { store.chatExists(it) } ?: store.newChat().also { chatId = it }
        val history = store.messages(chat)
            .filter { it.role == "user" || it.role == "assistant" }
            .map {
                ChatMessage(
                    role = it.role,
                    content = TranscriptRenderer.contentWithImagePlaceholder(it),
                )
            }
        val first = attachments.firstOrNull()
        val saved = StoredMessage("user", prompt, first?.path, first?.mime)
        store.saveMessage(chat, saved.role, saved.content, saved.attachmentPath, saved.attachmentMime)
        val turn = ChatMessage(
            role = "user",
            content = prompt,
            images = attachments.mapNotNull { ImageStore.base64(it.path) },
        )
        val model = _state.value.modelId
        val generation = ++runGeneration
        val startedAt = SystemClock.elapsedRealtime()
        foregroundRunStartedAt = startedAt
        _state.update {
            it.copy(
                chatId = chat,
                isRunning = true,
                answer = "",
                feed = emptyList(),
                interactUrl = null,
                runStartedAt = startedAt,
                transcript = it.transcript + saved,
            )
        }

        job = scope.launch {
            val self = currentCoroutineContext()[Job]
            var lastTool = "tool"
            var completed = false
            try {
                val answer = newRunner(assist).run(model, turn, history) { event ->
                    if (isActive && generation == runGeneration && chatId == chat) {
                        if (event is LoopEvent.ToolStarted) lastTool = event.name
                        _state.update { it.withEvent(event, lastTool) }
                    }
                }
                completed = true
                if (generation == runGeneration) {
                    val sender = store.threadOwnerAgentId(chat)
                        ?: runCatching { store.strawberryAgentId() }.getOrNull()
                    store.saveAgentMessage(chat, sender, "assistant", answer)
                    if (job === self) job = null
                    val hasPending = pendingContinuations.isNotEmpty()
                    if (!hasPending) foregroundRunStartedAt = 0L
                    _state.update {
                        val running = runningForCurrentChat(hasPending)
                        val startedAt = startedAtForCurrentChat(it, hasPending)
                        if (chatId == chat) {
                            it.copy(
                                isRunning = running,
                                runStartedAt = startedAt,
                                answer = answer,
                                transcript = it.transcript + StoredMessage(
                                    role = "assistant",
                                    content = answer,
                                    senderAgentId = sender,
                                ),
                            )
                        } else {
                            it.copy(
                                isRunning = running,
                                runStartedAt = startedAt,
                            )
                        }
                    }
                    if (hasPending) promoteNextContinuation()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                completed = true
                if (generation == runGeneration) {
                    if (job === self) job = null
                    val hasPending = pendingContinuations.isNotEmpty()
                    if (!hasPending) foregroundRunStartedAt = 0L
                    _state.update {
                        it.copy(
                            isRunning = runningForCurrentChat(hasPending),
                            runStartedAt = startedAtForCurrentChat(it, hasPending),
                            feed = if (chatId == chat) {
                                it.feed + FeedItem.Failed(e.message ?: "run failed")
                            } else {
                                it.feed
                            },
                        )
                    }
                    if (hasPending) promoteNextContinuation()
                }
            } finally {
                if (!completed && generation == runGeneration && _state.value.isRunning) {
                    if (job === self) job = null
                    val hasPending = pendingContinuations.isNotEmpty()
                    if (!hasPending) foregroundRunStartedAt = 0L
                    _state.update {
                        it.copy(
                            isRunning = runningForCurrentChat(hasPending),
                            runStartedAt = startedAtForCurrentChat(it, hasPending),
                            feed = if (chatId == chat) it.feed + FeedItem.Aborted else it.feed,
                        )
                    }
                    if (hasPending) promoteNextContinuation()
                } else if (job === self) {
                    job = null
                    if (pendingContinuations.isEmpty()) foregroundRunStartedAt = 0L
                }
            }
        }
        return true
    }

    private fun sendThroughTurnChain(prompt: String, attachments: List<StoredAttachment>) {
        val agentStore = agents ?: return
        val chainFactory = newTurnChain ?: return
        val generation = ++runGeneration
        val first = attachments.firstOrNull()
        val startedAt = SystemClock.elapsedRealtime()
        foregroundRunStartedAt = startedAt
        _state.update {
            it.copy(
                isRunning = true,
                answer = "",
                feed = emptyList(),
                interactUrl = null,
                runStartedAt = startedAt,
            )
        }

        job = scope.launch {
            val self = currentCoroutineContext()[Job]
            var targetChat: Long? = null
            var lastTool = "tool"
            var completed = false
            try {
                val pendingNew = _state.value.pendingNewAgent
                if (pendingNew) {
                    val derived = try {
                        deriveAgent?.invoke(prompt) ?: AgentDeriver.fallback(prompt)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        AgentDeriver.fallback(prompt)
                    }
                    val created = agentStore.create(
                        name = derived.name,
                        description = derived.description,
                        instructions = derived.instructions,
                        avatarEmoji = derived.avatarEmoji,
                        avatarColor = derived.avatarColor,
                        modelId = pendingModelOverride ?: derived.modelId,
                    )
                    pendingModelOverride = null
                    val main = store.createMainThread(created.id)
                    targetChat = main.id
                    if (generation == runGeneration) {
                        chatId = main.id
                        val meta = metadata.forThread(main)
                        _state.update {
                            it.copy(
                                chatId = main.id,
                                pendingNewAgent = false,
                                agentId = meta.agentId,
                                agentName = meta.agentName,
                                agentEmoji = meta.agentEmoji,
                                agentColor = meta.agentColor,
                                threadTitle = meta.threadTitle,
                                isGroup = false,
                                groupMemberNames = emptyList(),
                                modelId = meta.modelId,
                                memberModelIds = meta.memberModelIds,
                                speakerNames = meta.speakerNames,
                                transcript = emptyList(),
                            )
                        }
                    }
                } else {
                    val existing = chatId?.takeIf { store.threadExists(it) }
                    val chat = existing ?: run {
                        val strawberryId = agentStore.strawberry().id
                        val thread = store.mainThread(strawberryId)
                        chatId = thread.id
                        thread.id
                    }
                    targetChat = chat
                    val meta = metadata.forThread(store.thread(chat))
                    if (generation == runGeneration) {
                        _state.update {
                            it.copy(
                                chatId = chat,
                                pendingNewAgent = false,
                                agentId = meta.agentId,
                                agentName = meta.agentName,
                                agentEmoji = meta.agentEmoji,
                                agentColor = meta.agentColor,
                                threadTitle = meta.threadTitle,
                                isGroup = meta.isGroup,
                                groupMemberNames = meta.groupMemberNames,
                                modelId = meta.modelId,
                                memberModelIds = meta.memberModelIds,
                                speakerNames = meta.speakerNames,
                            )
                        }
                    }
                }

                val chat = targetChat
                store.saveMessage(chat, "user", prompt, first?.path, first?.mime)
                if (generation == runGeneration) {
                    _state.update {
                        it.copy(
                            chatId = chat,
                            transcript = store.messages(chat),
                            approvals = approvalsFor(chat),
                            speakerNames = metadata.forThread(store.thread(chat)).speakerNames,
                        )
                    }
                }

                val chain = chainFactory(assist)
                val result = chain.run(
                    threadId = chat,
                    prompt = prompt,
                    attachmentPath = first?.path,
                    attachmentMime = first?.mime,
                    saveUserMessage = false,
                ) { event ->
                    if (isActive && generation == runGeneration && chatId == chat) {
                        if (event is LoopEvent.ToolStarted) lastTool = event.name
                        _state.update { it.withEvent(event, lastTool) }
                    }
                }
                completed = true
                if (generation == runGeneration) {
                    val meta = metadata.forThread(store.thread(chat))
                    val answer = result.answers.lastOrNull()?.content.orEmpty()
                    if (job === self) job = null
                    val hasPending = pendingContinuations.isNotEmpty()
                    if (!hasPending) foregroundRunStartedAt = 0L
                    _state.update { current ->
                        val running = runningForCurrentChat(hasPending)
                        val startedAt = startedAtForCurrentChat(current, hasPending)
                        if (chatId == chat) {
                            current.copy(
                                isRunning = running,
                                runStartedAt = startedAt,
                                answer = answer,
                                transcript = store.messages(chat),
                                approvals = approvalsFor(chat),
                                speakerNames = meta.speakerNames,
                                agentId = meta.agentId,
                                agentName = meta.agentName,
                                agentEmoji = meta.agentEmoji,
                                agentColor = meta.agentColor,
                                threadTitle = meta.threadTitle,
                                isGroup = meta.isGroup,
                                groupMemberNames = meta.groupMemberNames,
                                modelId = meta.modelId,
                                memberModelIds = meta.memberModelIds,
                            )
                        } else {
                            current.copy(
                                isRunning = running,
                                runStartedAt = startedAt,
                            )
                        }
                    }
                    if (hasPending) promoteNextContinuation()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                completed = true
                if (generation == runGeneration) {
                    if (job === self) job = null
                    val hasPending = pendingContinuations.isNotEmpty()
                    if (!hasPending) foregroundRunStartedAt = 0L
                    val chat = targetChat
                    _state.update { current ->
                        val transcript = if (chat != null && chatId == chat) {
                            store.messages(chat)
                        } else {
                            current.transcript
                        }
                        current.copy(
                            isRunning = runningForCurrentChat(hasPending),
                            runStartedAt = startedAtForCurrentChat(current, hasPending),
                            transcript = transcript,
                            approvals = if (chat != null && chatId == chat) approvalsFor(chat) else current.approvals,
                            feed = if (chat != null && chatId == chat) {
                                current.feed + FeedItem.Failed(e.message ?: "run failed")
                            } else {
                                current.feed
                            },
                        )
                    }
                    if (hasPending) promoteNextContinuation()
                }
            } finally {
                if (!completed && generation == runGeneration && _state.value.isRunning) {
                    if (job === self) job = null
                    val hasPending = pendingContinuations.isNotEmpty()
                    if (!hasPending) foregroundRunStartedAt = 0L
                    val chat = targetChat
                    _state.update {
                        it.copy(
                            isRunning = runningForCurrentChat(hasPending),
                            runStartedAt = startedAtForCurrentChat(it, hasPending),
                            feed = if (chat != null && chatId == chat) it.feed + FeedItem.Aborted else it.feed,
                        )
                    }
                    if (hasPending) promoteNextContinuation()
                } else if (job === self) {
                    job = null
                    if (pendingContinuations.isEmpty()) foregroundRunStartedAt = 0L
                }
            }
        }
    }

    /**
     * Starts a spawned helper's first run as a tracked background run in the view model's scope.
     * The run stays visible from the helper chat, rejects sends there while it owns the thread,
     * and is cancelled by Stop without depending on the activity lifecycle.
     */
    fun startSpawnedRun(threadId: Long, task: String): Job {
        val chainFactory = newTurnChain ?: error("turn chain is not configured")
        val handle = SpawnedRun(threadId, SystemClock.elapsedRealtime())
        val work = scope.launch(start = CoroutineStart.LAZY) {
            var lastTool = "tool"
            var finalAnswer: String? = null
            var failure: String? = null
            try {
                val result = chainFactory(assist).run(
                    threadId = threadId,
                    prompt = task,
                    saveUserMessage = false,
                ) { event ->
                    if (spawnedRuns[threadId] !== handle) return@run
                    if (event is LoopEvent.ToolStarted) lastTool = event.name
                    val updated = ChatUiState(feed = handle.feed, answer = handle.answer)
                        .withEvent(event, lastTool)
                    handle.feed = updated.feed
                    handle.answer = updated.answer
                    if (updated.interactUrl != null) handle.interactUrl = updated.interactUrl
                    if (chatId == threadId) {
                        _state.update { current ->
                            current.copy(
                                feed = handle.feed,
                                answer = handle.answer,
                                interactUrl = handle.interactUrl ?: current.interactUrl,
                                isRunning = true,
                                runStartedAt = handle.startedAt,
                            )
                        }
                    }
                }
                finalAnswer = result.answers.lastOrNull()?.content
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                failure = e.message ?: "run failed"
            } finally {
                if (spawnedRuns[threadId] === handle) {
                    spawnedRuns.remove(threadId)
                    if (chatId == threadId) {
                        val transcript = if (store.threadExists(threadId)) {
                            store.messages(threadId)
                        } else {
                            _state.value.transcript
                        }
                        val meta = metadata.forThread(store.thread(threadId))
                        val approvals = approvalsFor(threadId)
                        _state.update { current ->
                            val running = hasForegroundWork()
                            val startedAt = if (running) {
                                foregroundRunStartedAt.takeIf { it > 0L } ?: current.runStartedAt
                            } else {
                                0L
                            }
                            current.copy(
                                feed = if (failure != null) {
                                    handle.feed + FeedItem.Failed(failure)
                                } else {
                                    handle.feed
                                },
                                answer = finalAnswer ?: handle.answer,
                                transcript = transcript,
                                approvals = approvals,
                                speakerNames = meta.speakerNames,
                                agentId = meta.agentId,
                                agentName = meta.agentName,
                                agentEmoji = meta.agentEmoji,
                                agentColor = meta.agentColor,
                                threadTitle = meta.threadTitle,
                                isGroup = meta.isGroup,
                                groupMemberNames = meta.groupMemberNames,
                                modelId = meta.modelId,
                                memberModelIds = meta.memberModelIds,
                                isRunning = running,
                                runStartedAt = startedAt,
                            )
                        }
                    }
                    if (pendingContinuations.isNotEmpty()) promoteNextContinuation()
                }
            }
        }
        handle.job = work
        spawnedRuns[threadId] = handle
        if (chatId == threadId) {
            _state.update {
                it.copy(
                    isRunning = true,
                    runStartedAt = handle.startedAt,
                    feed = handle.feed,
                    answer = handle.answer,
                )
            }
        }
        work.start()
        return work
    }

    /**
     * Answers an approval card. Foreground answers run the continuation immediately; a
     * continuation answered while another run is active waits its turn, then becomes the
     * foreground run so its progress and stop control stay visible.
     */
    fun answerApproval(approvalId: Long, option: String) {
        val manager = approvalManager ?: return
        val targetThread = chatId ?: return
        _state.update { current ->
            if (current.focusedApprovalId == approvalId) {
                current.copy(focusedApprovalId = null)
            } else {
                current
            }
        }
        val local = !hasActiveRun()
        val handle = QueuedContinuation(targetThread)
        val work = scope.launch(start = CoroutineStart.LAZY) {
            val self = currentCoroutineContext()[Job]
            var result: ApprovalResult? = null
            var failure: String? = null
            var lastTool = "tool"
            try {
                result = manager.answerAndResume(
                    approvalId = approvalId,
                    option = option,
                    emit = { event ->
                        if (handle.promoted &&
                            handle.generation == runGeneration &&
                            isActive &&
                            chatId == targetThread
                        ) {
                            if (event is LoopEvent.ToolStarted) lastTool = event.name
                            _state.update { it.withEvent(event, lastTool) }
                        }
                    },
                    runner = newTurnChain?.invoke(assist),
                    onStateChanged = {
                        if (chatId == targetThread) reloadStateFromStore(targetThread)
                    },
                    beforeResume = { handle.gate.await() },
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                failure = e.message ?: "run failed"
            } finally {
                approvalJobs.remove(self)
                val wasCurrent = job === self
                if (wasCurrent) job = null
                if (!handle.promoted) {
                    pendingContinuations.remove(handle)
                    if (wasCurrent && pendingContinuations.isEmpty()) foregroundRunStartedAt = 0L
                    if (chatId == targetThread) reloadStateFromStore(targetThread)
                } else if (handle.generation == runGeneration) {
                    val failed = (result as? ApprovalResult.Failed)?.message ?: failure
                    val completedAnswer = (result as? ApprovalResult.Completed)?.answer.orEmpty()
                    val hasPending = pendingContinuations.isNotEmpty()
                    if (wasCurrent && !hasPending) foregroundRunStartedAt = 0L
                    _state.update { current ->
                        val running = runningForCurrentChat(hasPending)
                        val startedAt = startedAtForCurrentChat(current, hasPending)
                        if (chatId != targetThread) {
                            current.copy(
                                isRunning = running,
                                runStartedAt = startedAt,
                            )
                        } else {
                            current.copy(
                                isRunning = running,
                                runStartedAt = startedAt,
                                answer = completedAnswer,
                                transcript = store.messages(targetThread),
                                approvals = approvalsFor(targetThread),
                                feed = if (failed != null) current.feed + FeedItem.Failed(failed) else current.feed,
                            )
                        }
                    }
                    if (hasPending) promoteNextContinuation()
                }
            }
        }
        handle.job = work
        approvalJobs += work
        if (local) {
            handle.generation = ++runGeneration
            handle.promoted = true
            handle.gate.complete(Unit)
            job = work
            val startedAt = SystemClock.elapsedRealtime()
            foregroundRunStartedAt = startedAt
            _state.update {
                it.copy(
                    isRunning = true,
                    answer = "",
                    feed = emptyList(),
                    interactUrl = null,
                    runStartedAt = startedAt,
                )
            }
        } else {
            pendingContinuations.addLast(handle)
        }
        work.start()
    }

    /**
     * Stops the run immediately: the UI stops and shows Aborted even if the HTTP call takes a
     * moment to unwind. The cancelled run's late completion is fenced off by [runGeneration].
     */
    fun stop() {
        runGeneration++
        val activeRun = job
        val activeApprovals = activeApprovalJobs()
        val activeSpawned = chatId?.let { spawnedRuns.remove(it) }
        job = null
        foregroundRunStartedAt = 0L
        approvalJobs.clear()
        pendingContinuations.clear()
        // Cancel queued approval continuations before releasing the active chain's lock so they
        // cannot resume on the strength of the run cancellation.
        activeApprovals.forEach { it.cancel() }
        if (activeRun != null && activeApprovals.none { it === activeRun }) activeRun.cancel()
        activeSpawned?.job?.cancel()
        assist.cancel()
        _state.update {
            if (it.isRunning || activeSpawned != null) {
                it.copy(
                    isRunning = false,
                    runStartedAt = 0L,
                    feed = it.feed + FeedItem.Aborted,
                    assistRequest = null,
                    interactUrl = null,
                )
            } else {
                it.copy(assistRequest = null, interactUrl = null)
            }
        }
    }

    /** Removes exactly the row at [index], its copied image, and the same row from the visible transcript. */
    fun deleteMessage(chatId: Long, index: Int) {
        val row = store.messages(chatId).getOrNull(index)
        val attachment = row?.attachmentPath
        val removedApprovals = store.deleteMessageAt(chatId, index)
        approvalManager?.onApprovalCardsRemoved(removedApprovals, "approval message deleted")
        attachment?.let(ImageStore::delete)
        if (this.chatId != chatId) return
        val removedApprovalId = row?.approvalId
        _state.update {
            val focused = it.focusedApprovalId?.takeUnless { id -> id == removedApprovalId }
            if (index !in it.transcript.indices) {
                it.copy(approvals = approvalsFor(chatId), focusedApprovalId = focused)
            } else {
                it.copy(
                    transcript = it.transcript.filterIndexed { i, _ -> i != index },
                    approvals = approvalsFor(chatId),
                    focusedApprovalId = focused,
                )
            }
        }
    }

    /**
     * Edit hand-off: stop any in-flight run, purge the thread from [index] onward (the rest is
     * stale once a prompt changes), remove the purged rows' copied images, and leave refilling
     * the composer to the caller.
     */
    fun editMessage(index: Int) {
        if (hasActiveRun() || _state.value.isRunning) stop()
        val chat = chatId ?: return
        val rows = store.messages(chat)
        if (index !in rows.indices) return
        val purged = rows.drop(index)
        purged.forEach { row -> row.attachmentPath?.let(ImageStore::delete) }
        val removedApprovalIds = purged.mapNotNull { it.approvalId }.toSet()
        val removedApprovals = store.deleteFromAt(chat, index)
        approvalManager?.onApprovalCardsRemoved(removedApprovals, "approval message edited away")
        _state.update {
            it.copy(
                transcript = rows.take(index),
                approvals = approvalsFor(chat),
                focusedApprovalId = it.focusedApprovalId?.takeUnless { id -> id in removedApprovalIds },
            )
        }
    }

    /**
     * Returns from the manual browser to the conversation with an explicit re-check turn, using
     * the cookies/local storage the user just created in the browser. Any active run is stopped
     * first because this is a direct request to look again now.
     */
    fun recheck(url: String) {
        if (hasActiveRun()) stop()
        val target = url.trim()
        val prompt = if (target.isEmpty()) {
            "I've finished in the browser. Please check the page again now."
        } else {
            "I've finished in the browser. Please check $target again now."
        }
        send(prompt)
    }

    fun onAssistTapped() = assist.onAssistTapped()

    /** The human tapped Continue on the paused screen: resume the waiting run now. */
    fun continueAfterHuman() = assist.continueAfterHuman()

}

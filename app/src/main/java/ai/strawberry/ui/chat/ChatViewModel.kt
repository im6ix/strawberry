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
    private val approvalJobs = mutableListOf<Job>()
    private val pendingContinuations = ArrayDeque<QueuedContinuation>()

    private class QueuedContinuation(val targetThread: Long) {
        val gate = CompletableDeferred<Unit>()
        var job: Job? = null
        var generation = 0
        var promoted = false
    }

    private fun activeApprovalJobs(): List<Job> {
        approvalJobs.removeAll { !it.isActive }
        return approvalJobs.toList()
    }

    private fun hasActiveRun(): Boolean =
        job?.isActive == true ||
            activeApprovalJobs().isNotEmpty() ||
            pendingContinuations.isNotEmpty()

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
                    current.copy(isRunning = true, runStartedAt = startedAt)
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
        // Re-entering the chat that is already open (back from Home mid-run) keeps its live state.
        if (this.chatId == chatId) {
            _state.update {
                it.copy(
                    transcript = store.messages(chatId),
                    approvals = approvals,
                    focusedApprovalId = focusedApprovalId,
                    approvalFocusRequest = focusRequest,
                    modelId = meta.modelId,
                    memberModelIds = meta.memberModelIds,
                    speakerNames = meta.speakerNames,
                )
            }
            return
        }
        this.chatId = chatId
        _state.update {
            it.copy(
                chatId = chatId,
                transcript = store.messages(chatId),
                approvals = approvals,
                focusedApprovalId = focusedApprovalId,
                approvalFocusRequest = focusRequest,
                answer = "",
                feed = emptyList(),
                interactUrl = null,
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

    /** Refreshes the visible transcript from SQLite when a background run updated this chat. */
    fun refreshFromStore(chatId: Long) {
        if (this.chatId != chatId) return
        reloadStateFromStore(chatId)
    }

    /** Starts a fresh chat from the stored default model without touching a run already in flight. */
    fun newChat() {
        chatId = null
        pendingModelOverride = null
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
            )
        }
    }

    /** Prepares a fresh composer whose first message creates a new agent and its main thread. */
    fun startNewAgent() {
        chatId = null
        pendingModelOverride = null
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
        _state.update {
            it.copy(
                chatId = chat,
                isRunning = true,
                answer = "",
                feed = emptyList(),
                interactUrl = null,
                runStartedAt = SystemClock.elapsedRealtime(),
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
                    _state.update {
                        if (chatId == chat) {
                            it.copy(
                                isRunning = hasPending,
                                runStartedAt = if (hasPending) it.runStartedAt else 0L,
                                answer = answer,
                                transcript = it.transcript + StoredMessage(
                                    role = "assistant",
                                    content = answer,
                                    senderAgentId = sender,
                                ),
                            )
                        } else {
                            it.copy(
                                isRunning = hasPending,
                                runStartedAt = if (hasPending) it.runStartedAt else 0L,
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
                    _state.update {
                        it.copy(
                            isRunning = hasPending,
                            runStartedAt = if (hasPending) it.runStartedAt else 0L,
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
                    _state.update {
                        it.copy(
                            isRunning = hasPending,
                            runStartedAt = if (hasPending) it.runStartedAt else 0L,
                            feed = if (chatId == chat) it.feed + FeedItem.Aborted else it.feed,
                        )
                    }
                    if (hasPending) promoteNextContinuation()
                } else if (job === self) {
                    job = null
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
        _state.update {
            it.copy(
                isRunning = true,
                answer = "",
                feed = emptyList(),
                interactUrl = null,
                runStartedAt = SystemClock.elapsedRealtime(),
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
                    _state.update { current ->
                        if (chatId == chat) {
                            current.copy(
                                isRunning = hasPending,
                                runStartedAt = if (hasPending) current.runStartedAt else 0L,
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
                                isRunning = hasPending,
                                runStartedAt = if (hasPending) current.runStartedAt else 0L,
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
                    val chat = targetChat
                    _state.update { current ->
                        val transcript = if (chat != null && chatId == chat) {
                            store.messages(chat)
                        } else {
                            current.transcript
                        }
                        current.copy(
                            isRunning = hasPending,
                            runStartedAt = if (hasPending) current.runStartedAt else 0L,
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
                    val chat = targetChat
                    _state.update {
                        it.copy(
                            isRunning = hasPending,
                            runStartedAt = if (hasPending) it.runStartedAt else 0L,
                            feed = if (chat != null && chatId == chat) it.feed + FeedItem.Aborted else it.feed,
                        )
                    }
                    if (hasPending) promoteNextContinuation()
                } else if (job === self) {
                    job = null
                }
            }
        }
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
                if (job === self) job = null
                if (!handle.promoted) {
                    pendingContinuations.remove(handle)
                    if (chatId == targetThread) reloadStateFromStore(targetThread)
                } else if (handle.generation == runGeneration) {
                    val failed = (result as? ApprovalResult.Failed)?.message ?: failure
                    val completedAnswer = (result as? ApprovalResult.Completed)?.answer.orEmpty()
                    val hasPending = pendingContinuations.isNotEmpty()
                    _state.update { current ->
                        if (chatId != targetThread) {
                            current.copy(
                                isRunning = hasPending,
                                runStartedAt = if (hasPending) current.runStartedAt else 0L,
                            )
                        } else {
                            current.copy(
                                isRunning = hasPending,
                                runStartedAt = if (hasPending) current.runStartedAt else 0L,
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
            _state.update {
                it.copy(
                    isRunning = true,
                    answer = "",
                    feed = emptyList(),
                    interactUrl = null,
                    runStartedAt = SystemClock.elapsedRealtime(),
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
        job = null
        approvalJobs.clear()
        pendingContinuations.clear()
        // Cancel queued approval continuations before releasing the active chain's lock so they
        // cannot resume on the strength of the run cancellation.
        activeApprovals.forEach { it.cancel() }
        if (activeRun != null && activeApprovals.none { it === activeRun }) activeRun.cancel()
        assist.cancel()
        _state.update {
            if (it.isRunning) {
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

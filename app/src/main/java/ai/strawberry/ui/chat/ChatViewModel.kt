package ai.strawberry.ui.chat

import ai.strawberry.agent.ActivityEvent
import ai.strawberry.agent.AgentDeriver
import ai.strawberry.agent.DerivedAgent
import ai.strawberry.agent.LoopEvent
import ai.strawberry.agent.TurnChainRunner
import ai.strawberry.assist.AssistRequest
import ai.strawberry.browse.AssistGateway
import ai.strawberry.net.ChatMessage
import ai.strawberry.net.ModelCatalog
import ai.strawberry.store.Agent
import ai.strawberry.store.AgentStore
import ai.strawberry.store.AgentThread
import ai.strawberry.store.ChatStore
import ai.strawberry.store.StoredMessage
import ai.strawberry.store.ThreadKind
import ai.strawberry.ui.common.ImageStore
import android.os.SystemClock
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONObject

/** One agent-loop invocation. The factory is called per send, so every run gets a fresh loop + cache. */
fun interface AgentRunner {
    suspend fun run(
        model: String,
        turn: ChatMessage,
        history: List<ChatMessage>,
        emit: (LoopEvent) -> Unit,
    ): String
}

/** The ViewModel's window onto AssistCoordinator (T10); T12 adapts the real coordinator. */
interface AssistSession : AssistGateway {
    val pending: StateFlow<AssistRequest?>
    fun onAssistTapped()
    fun continueAfterHuman()
    fun cancel()
}

/** Ordered event-log entry; T12 formats these into feed row copy. */
sealed class FeedItem {
    data class Searching(val query: String) : FeedItem()
    data class Visiting(val url: String) : FeedItem()
    data class Stuck(val url: String) : FeedItem()
    data class Resumed(val url: String) : FeedItem()
    data class VisitFailed(val url: String, val reason: String) : FeedItem()
    data class Interacting(val url: String, val action: String) : FeedItem()
    data class ToolStarted(val name: String, val args: JSONObject) : FeedItem()
    data class ToolFinished(val name: String, val ok: Boolean, val hits: Int? = null) : FeedItem()
    data object WrapUpNotice : FeedItem()
    data class Done(val visitedPages: Int) : FeedItem()
    data object Aborted : FeedItem()
    data class Failed(val message: String) : FeedItem()
}

/** One picked image already copied into app storage. */
data class StoredAttachment(val path: String, val mime: String)

data class ChatUiState(
    val feed: List<FeedItem> = emptyList(),
    val assistRequest: AssistRequest? = null,
    val isRunning: Boolean = false,
    val answer: String = "",
    val transcript: List<StoredMessage> = emptyList(),
    val modelId: String = ModelCatalog.defaultId,
    val memberModelIds: List<String> = emptyList(),
    val chatId: Long? = null,
    /** Monotonic start time of the active run; 0 when idle. Keeps the feed timer across navigation. */
    val runStartedAt: Long = 0L,
    /** Set while the agent drives the shared browser; MainActivity auto-opens the tab over the app. */
    val interactUrl: String? = null,
    val agentId: Long? = null,
    val agentName: String = "",
    val agentEmoji: String = "",
    val agentColor: String = "",
    val threadTitle: String = "",
    val isGroup: Boolean = false,
    val groupMemberNames: List<String> = emptyList(),
    val speakerNames: Map<Long, String> = emptyMap(),
    val pendingNewAgent: Boolean = false,
)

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
) {

    private val _state = MutableStateFlow(ChatUiState(modelId = defaultModel()))
    val state: StateFlow<ChatUiState> = _state.asStateFlow()

    private var job: Job? = null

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

    fun open(chatId: Long) {
        if (!store.chatExists(chatId)) {
            if (this.chatId == chatId) {
                this.chatId = null
                pendingModelOverride = null
                _state.update {
                    it.copy(
                        chatId = null,
                        transcript = emptyList(),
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
        val meta = metadataFor(store.thread(chatId))
        pendingModelOverride = null
        // Re-entering the chat that is already open (back from Home mid-run) keeps its live state.
        if (this.chatId == chatId) {
            _state.update {
                it.copy(
                    transcript = store.messages(chatId),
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
        val meta = metadataFor(store.thread(chatId))
        _state.update {
            it.copy(
                transcript = store.messages(chatId),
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

    /** Starts a fresh chat from the stored default model without touching a run already in flight. */
    fun newChat() {
        chatId = null
        pendingModelOverride = null
        _state.update {
            it.copy(
                chatId = null,
                transcript = emptyList(),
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
                speakerNames = metadataFor(null).speakerNames,
            )
        }
    }

    fun send(prompt: String, attachments: List<StoredAttachment> = emptyList()) {
        if (job?.isActive == true) return
        if (agents != null && newTurnChain != null) {
            sendThroughTurnChain(prompt, attachments)
            return
        }
        val chat = chatId?.takeIf { store.chatExists(it) } ?: store.newChat().also { chatId = it }
        val history = store.messages(chat)
            .filter { it.role == "user" || it.role == "assistant" }
            .map {
                ChatMessage(
                    role = it.role,
                    content = it.content,
                    images = it.attachmentPath?.let(ImageStore::base64)?.let { b64 -> listOf(b64) }
                        ?: emptyList(),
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
            var lastTool = "tool"
            var completed = false
            try {
                val answer = newRunner(assist).run(model, turn, history) { event ->
                    if (isActive && chatId == chat) {
                        if (event is LoopEvent.ToolStarted) lastTool = event.name
                        _state.update { it.withEvent(event, lastTool) }
                    }
                }
                completed = true
                if (generation == runGeneration) {
                    val sender = store.threadOwnerAgentId(chat)
                        ?: runCatching { store.strawberryAgentId() }.getOrNull()
                    store.saveAgentMessage(chat, sender, "assistant", answer)
                    _state.update {
                        if (chatId == chat) {
                            it.copy(
                                isRunning = false,
                                runStartedAt = 0L,
                                answer = answer,
                                transcript = it.transcript + StoredMessage(
                                    role = "assistant",
                                    content = answer,
                                    senderAgentId = sender,
                                ),
                            )
                        } else {
                            it.copy(isRunning = false, runStartedAt = 0L)
                        }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                completed = true
                if (generation == runGeneration) {
                    _state.update {
                        it.copy(
                            isRunning = false,
                            runStartedAt = 0L,
                            feed = if (chatId == chat) {
                                it.feed + FeedItem.Failed(e.message ?: "run failed")
                            } else {
                                it.feed
                            },
                        )
                    }
                }
            } finally {
                if (!completed && generation == runGeneration && _state.value.isRunning) {
                    _state.update {
                        it.copy(
                            isRunning = false,
                            runStartedAt = 0L,
                            feed = if (chatId == chat) it.feed + FeedItem.Aborted else it.feed,
                        )
                    }
                }
            }
        }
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
                        val meta = metadataFor(main)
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
                    val meta = metadataFor(store.thread(chat))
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
                            speakerNames = metadataFor(store.thread(chat)).speakerNames,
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
                    if (isActive && chatId == chat) {
                        if (event is LoopEvent.ToolStarted) lastTool = event.name
                        _state.update { it.withEvent(event, lastTool) }
                    }
                }
                completed = true
                if (generation == runGeneration) {
                    val meta = metadataFor(store.thread(chat))
                    val answer = result.answers.lastOrNull()?.content.orEmpty()
                    _state.update { current ->
                        if (chatId == chat) {
                            current.copy(
                                isRunning = false,
                                runStartedAt = 0L,
                                answer = answer,
                                transcript = store.messages(chat),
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
                            current.copy(isRunning = false, runStartedAt = 0L)
                        }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                completed = true
                if (generation == runGeneration) {
                    val chat = targetChat
                    _state.update { current ->
                        val transcript = if (chat != null && chatId == chat) {
                            store.messages(chat)
                        } else {
                            current.transcript
                        }
                        current.copy(
                            isRunning = false,
                            runStartedAt = 0L,
                            transcript = transcript,
                            feed = if (chat != null && chatId == chat) {
                                current.feed + FeedItem.Failed(e.message ?: "run failed")
                            } else {
                                current.feed
                            },
                        )
                    }
                }
            } finally {
                if (!completed && generation == runGeneration && _state.value.isRunning) {
                    val chat = targetChat
                    _state.update {
                        it.copy(
                            isRunning = false,
                            runStartedAt = 0L,
                            feed = if (chat != null && chatId == chat) it.feed + FeedItem.Aborted else it.feed,
                        )
                    }
                }
            }
        }
    }

    /**
     * Stops the run immediately: the UI stops and shows Aborted even if the HTTP call takes a
     * moment to unwind. The cancelled run's late completion is fenced off by [runGeneration].
     */
    fun stop() {
        runGeneration++
        job?.cancel()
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
        val attachment = store.messages(chatId).getOrNull(index)?.attachmentPath
        store.deleteMessageAt(chatId, index)
        attachment?.let(ImageStore::delete)
        if (this.chatId != chatId) return
        _state.update {
            if (index !in it.transcript.indices) {
                it
            } else {
                it.copy(transcript = it.transcript.filterIndexed { i, _ -> i != index })
            }
        }
    }

    /**
     * Edit hand-off: stop any in-flight run, purge the thread from [index] onward (the rest is
     * stale once a prompt changes), remove the purged rows' copied images, and leave refilling
     * the composer to the caller.
     */
    fun editMessage(index: Int) {
        if (_state.value.isRunning) stop()
        val chat = chatId ?: return
        val rows = store.messages(chat)
        if (index !in rows.indices) return
        rows.drop(index).forEach { row -> row.attachmentPath?.let(ImageStore::delete) }
        store.deleteFromAt(chat, index)
        _state.update { it.copy(transcript = rows.take(index)) }
    }

    /**
     * Returns from the manual browser to the conversation with an explicit re-check turn, using
     * the cookies/local storage the user just created in the browser. Any active run is stopped
     * first because this is a direct request to look again now.
     */
    fun recheck(url: String) {
        if (job?.isActive == true) stop()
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

    private data class ThreadMeta(
        val agentId: Long? = null,
        val agentName: String = "",
        val agentEmoji: String = "",
        val agentColor: String = "",
        val threadTitle: String = "",
        val isGroup: Boolean = false,
        val groupMemberNames: List<String> = emptyList(),
        val modelId: String = "",
        val memberModelIds: List<String> = emptyList(),
        val speakerNames: Map<Long, String> = emptyMap(),
    )

    private fun effectiveModel(agent: Agent): String =
        agent.modelId?.takeIf { it.isNotBlank() } ?: defaultModel()

    private fun metadataFor(thread: AgentThread?): ThreadMeta {
        val all = agents?.list().orEmpty()
        val speakerNames = all.associate { it.id to it.name }
        if (thread == null) return ThreadMeta(modelId = defaultModel(), speakerNames = speakerNames)
        if (thread.kind == ThreadKind.GROUP) {
            val members = store.members(thread.id).mapNotNull { id -> all.firstOrNull { it.id == id } }
            val names = members.map { it.name }.ifEmpty {
                store.members(thread.id).map { "Agent $it" }
            }
            val memberModels = members.map(::effectiveModel).ifEmpty { listOf(defaultModel()) }
            return ThreadMeta(
                threadTitle = thread.title,
                isGroup = true,
                groupMemberNames = names,
                modelId = defaultModel(),
                memberModelIds = memberModels,
                speakerNames = speakerNames,
            )
        }
        val owner: Agent? = thread.ownerAgentId?.let { id -> all.firstOrNull { it.id == id } }
            ?: thread.ownerAgentId?.let { runCatching { agents?.get(it) }.getOrNull() }
        return ThreadMeta(
            agentId = owner?.id ?: thread.ownerAgentId,
            agentName = owner?.name.orEmpty(),
            agentEmoji = owner?.avatarEmoji.orEmpty(),
            agentColor = owner?.avatarColor.orEmpty(),
            threadTitle = thread.title,
            isGroup = false,
            modelId = owner?.let(::effectiveModel) ?: defaultModel(),
            speakerNames = speakerNames,
        )
    }

    private fun ChatUiState.withEvent(event: LoopEvent, toolName: String): ChatUiState = when (event) {
        is LoopEvent.AnswerDelta -> copy(answer = answer + event.text)
        // Any text streamed before a tool call is preamble, not the final answer; clear it
        // so the live document starts clean when the model's next response streams in.
        is LoopEvent.ToolStarted -> copy(
            answer = "",
            feed = feed + FeedItem.ToolStarted(event.name, event.args),
        )
        is LoopEvent.ToolFinished -> {
            val hits = if (toolName == "web_search" && event.result.ok) {
                event.result.json.optJSONArray("results")?.length()
            } else {
                null
            }
            copy(feed = feed + FeedItem.ToolFinished(toolName, event.result.ok, hits))
        }
        is ActivityEvent.Searching -> copy(feed = feed + FeedItem.Searching(event.query))
        is ActivityEvent.Visiting -> copy(feed = feed + FeedItem.Visiting(event.url))
        is ActivityEvent.Stuck -> copy(feed = feed + FeedItem.Stuck(event.url))
        is ActivityEvent.Resumed -> copy(feed = feed + FeedItem.Resumed(event.url))
        is ActivityEvent.VisitFailed -> copy(feed = feed + FeedItem.VisitFailed(event.url, event.reason))
        is ActivityEvent.Interacting -> copy(
            feed = feed + FeedItem.Interacting(event.url, event.action),
            interactUrl = event.url,
        )
        LoopEvent.WrapUpNotice -> copy(feed = feed + FeedItem.WrapUpNotice)
        is LoopEvent.Done -> copy(feed = feed + FeedItem.Done(event.visitedPages))
    }
}

package ai.strawberry.ui

import ai.strawberry.agent.ActivityEvent
import ai.strawberry.agent.LoopEvent
import ai.strawberry.assist.AssistRequest
import ai.strawberry.browse.AssistGateway
import ai.strawberry.net.ChatMessage
import ai.strawberry.net.ModelCatalog
import ai.strawberry.store.ChatStore
import ai.strawberry.store.StoredMessage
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
    fun cancel()
}

/** Ordered event-log entry; T12 formats these into feed row copy. */
sealed class FeedItem {
    data class Searching(val query: String) : FeedItem()
    data class Visiting(val url: String) : FeedItem()
    data class Stuck(val url: String) : FeedItem()
    data class Resumed(val url: String) : FeedItem()
    data class VisitFailed(val url: String, val reason: String) : FeedItem()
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
    val modelId: String = ModelCatalog.DEFAULT_MODEL,
    val chatId: Long? = null,
)

/**
 * Owns at most one agent run. [newRunner] is called once per [send]; it must build a fresh
 * AgentLoop with a fresh PageCache (cache is per-run state, never session state).
 */
class ChatViewModel(
    private val store: ChatStore,
    private val newRunner: (AssistGateway) -> AgentRunner,
    private val assist: AssistSession,
    private val scope: CoroutineScope = MainScope(),
    private val defaultModel: () -> String = { ModelCatalog.DEFAULT_MODEL },
) {

    private val _state = MutableStateFlow(ChatUiState(modelId = defaultModel()))
    val state: StateFlow<ChatUiState> = _state.asStateFlow()

    private var job: Job? = null
    private var chatId: Long? = null

    init {
        scope.launch {
            assist.pending.collect { request -> _state.update { it.copy(assistRequest = request) } }
        }
    }

    fun open(chatId: Long) {
        // Re-entering the chat that is already open (back from Home mid-run) keeps its live state.
        if (this.chatId == chatId) {
            _state.update { it.copy(transcript = store.messages(chatId)) }
            return
        }
        this.chatId = chatId
        _state.update {
            it.copy(
                chatId = chatId,
                transcript = store.messages(chatId),
                answer = "",
                feed = emptyList(),
                assistRequest = null,
            )
        }
    }

    /** Starts a fresh chat from the stored default model without touching a run already in flight. */
    fun newChat() {
        chatId = null
        _state.update {
            it.copy(
                chatId = null,
                transcript = emptyList(),
                answer = "",
                feed = emptyList(),
                assistRequest = null,
                modelId = defaultModel(),
            )
        }
    }

    fun setModel(id: String) {
        _state.update { it.copy(modelId = id) }
    }

    fun send(prompt: String, attachments: List<StoredAttachment> = emptyList()) {
        if (job?.isActive == true) return
        val chat = chatId ?: store.newChat().also { chatId = it }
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
        _state.update {
            it.copy(
                chatId = chat,
                isRunning = true,
                answer = "",
                feed = emptyList(),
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
                store.saveMessage(chat, "assistant", answer)
                _state.update {
                    if (chatId == chat) {
                        it.copy(
                            isRunning = false,
                            answer = answer,
                            transcript = it.transcript + StoredMessage("assistant", answer),
                        )
                    } else {
                        it.copy(isRunning = false)
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                completed = true
                _state.update {
                    it.copy(
                        isRunning = false,
                        feed = if (chatId == chat) {
                            it.feed + FeedItem.Failed(e.message ?: "run failed")
                        } else {
                            it.feed
                        },
                    )
                }
            } finally {
                if (!completed) {
                    _state.update {
                        it.copy(
                            isRunning = false,
                            feed = if (chatId == chat) it.feed + FeedItem.Aborted else it.feed,
                        )
                    }
                }
            }
        }
    }

    fun stop() {
        job?.cancel()
        assist.cancel()
        _state.update { it.copy(assistRequest = null) }
    }

    /** Removes exactly one stored row and drops the same row from the visible transcript. */
    fun deleteMessage(chatId: Long, role: String, content: String) {
        store.deleteMessage(chatId, role, content)
        if (this.chatId != chatId) return
        _state.update {
            val index = it.transcript.indexOfFirst { row -> row.role == role && row.content == content }
            if (index < 0) {
                it
            } else {
                it.copy(transcript = it.transcript.filterIndexed { i, _ -> i != index })
            }
        }
    }

    fun onAssistTapped() = assist.onAssistTapped()

    private fun ChatUiState.withEvent(event: LoopEvent, toolName: String): ChatUiState = when (event) {
        is LoopEvent.AnswerDelta -> copy(answer = answer + event.text)
        is LoopEvent.ToolStarted -> copy(feed = feed + FeedItem.ToolStarted(event.name, event.args))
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
        LoopEvent.WrapUpNotice -> copy(feed = feed + FeedItem.WrapUpNotice)
        is LoopEvent.Done -> copy(feed = feed + FeedItem.Done(event.visitedPages))
    }
}

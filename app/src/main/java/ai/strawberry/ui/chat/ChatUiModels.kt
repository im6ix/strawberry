package ai.strawberry.ui.chat

import ai.strawberry.agent.LoopEvent
import ai.strawberry.assist.AssistRequest
import ai.strawberry.browse.AssistGateway
import ai.strawberry.net.ChatMessage
import ai.strawberry.net.ModelCatalog
import ai.strawberry.store.Approval
import ai.strawberry.store.StoredMessage
import ai.strawberry.ui.common.AgentVisual
import kotlinx.coroutines.flow.StateFlow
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
    val approvals: List<Approval> = emptyList(),
    /** Approval tapped from a notification, scrolled to once the chat is visible. */
    val focusedApprovalId: Long? = null,
    /** Bumped on every approval notification focus request so re-tapping the same card scrolls again. */
    val approvalFocusRequest: Long = 0L,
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
    val agentAvatarPath: String = "",
    val threadTitle: String = "",
    val isGroup: Boolean = false,
    val groupMemberNames: List<String> = emptyList(),
    val groupMembers: List<AgentVisual> = emptyList(),
    val speakerNames: Map<Long, String> = emptyMap(),
    val speakerVisuals: Map<Long, AgentVisual> = emptyMap(),
    val pendingNewAgent: Boolean = false,
)

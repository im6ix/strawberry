package ai.strawberry.ui.chat

import ai.strawberry.agent.ActivityEvent
import ai.strawberry.agent.LoopEvent
import ai.strawberry.agent.SendMessageTool
import ai.strawberry.net.ModelCatalog
import ai.strawberry.store.Agent
import ai.strawberry.store.AgentStore
import ai.strawberry.store.AgentThread
import ai.strawberry.store.ChatStore
import ai.strawberry.store.StoredMessage
import ai.strawberry.store.ThreadKind
import ai.strawberry.ui.common.AgentVisual
import ai.strawberry.ui.common.toVisual

internal data class ThreadMeta(
    val agentId: Long? = null,
    val agentName: String = "",
    val agentEmoji: String = "",
    val agentColor: String = "",
    val agentAvatarPath: String = "",
    val threadTitle: String = "",
    val isGroup: Boolean = false,
    val groupMemberNames: List<String> = emptyList(),
    val groupMembers: List<AgentVisual> = emptyList(),
    val modelId: String = "",
    val memberModelIds: List<String> = emptyList(),
    val speakerNames: Map<Long, String> = emptyMap(),
    val speakerVisuals: Map<Long, AgentVisual> = emptyMap(),
)

/** Resolves a thread's visible label, model selection and speaker directory. */
internal class ThreadMetadata(
    private val store: ChatStore,
    private val agents: AgentStore?,
    private val defaultModel: () -> String,
) {
    fun forThread(thread: AgentThread?): ThreadMeta {
        val all = agents?.list().orEmpty()
        val speakerNames = all.associate { it.id to it.name }
        val speakerVisuals = all.associate { it.id to it.toVisual() }
        if (thread == null) {
            return ThreadMeta(
                modelId = defaultModel(),
                speakerNames = speakerNames,
                speakerVisuals = speakerVisuals,
            )
        }
        if (thread.kind == ThreadKind.GROUP) {
            val memberIds = store.members(thread.id)
            val members = memberIds.mapNotNull { id -> all.firstOrNull { it.id == id } }
            val memberVisuals = members.map { it.toVisual() }
            val names = members.map { it.name }.ifEmpty {
                memberIds.map { "Agent $it" }
            }
            val memberModels = members.map(::effectiveModel).ifEmpty { listOf(defaultModel()) }
            return ThreadMeta(
                threadTitle = thread.title,
                isGroup = true,
                groupMemberNames = names,
                groupMembers = memberVisuals,
                modelId = defaultModel(),
                memberModelIds = memberModels,
                speakerNames = speakerNames,
                speakerVisuals = speakerVisuals,
            )
        }
        val owner: Agent? = thread.ownerAgentId?.let { id -> all.firstOrNull { it.id == id } }
            ?: thread.ownerAgentId?.let { runCatching { agents?.get(it) }.getOrNull() }
        return ThreadMeta(
            agentId = owner?.id ?: thread.ownerAgentId,
            agentName = owner?.name.orEmpty(),
            agentEmoji = owner?.avatarEmoji.orEmpty(),
            agentColor = owner?.avatarColor.orEmpty(),
            agentAvatarPath = owner?.avatarPath.orEmpty(),
            threadTitle = thread.title,
            isGroup = false,
            modelId = owner?.let(::effectiveModel) ?: defaultModel(),
            speakerNames = speakerNames,
            speakerVisuals = speakerVisuals,
        )
    }

    private fun effectiveModel(agent: Agent): String =
        agent.modelId?.takeIf { it.isNotBlank() } ?: defaultModel()
}

internal fun ChatUiState.withMeta(meta: ThreadMeta): ChatUiState = copy(
    agentId = meta.agentId,
    agentName = meta.agentName,
    agentEmoji = meta.agentEmoji,
    agentColor = meta.agentColor,
    agentAvatarPath = meta.agentAvatarPath,
    threadTitle = meta.threadTitle,
    isGroup = meta.isGroup,
    groupMemberNames = meta.groupMemberNames,
    groupMembers = meta.groupMembers,
    modelId = meta.modelId,
    memberModelIds = meta.memberModelIds,
    speakerNames = meta.speakerNames,
    speakerVisuals = meta.speakerVisuals,
)

internal fun ChatUiState.withEvent(event: LoopEvent, toolName: String): ChatUiState = when (event) {
    is LoopEvent.AnswerDelta -> copy(answer = answer + event.text)
    // Any text streamed before a tool call is preamble, not the final answer; clear it
    // so the live document starts clean when the model's next response streams in.
    is LoopEvent.ToolStarted -> if (event.name == SendMessageTool.NAME) {
        copy(answer = "")
    } else {
        copy(
            answer = "",
            feed = feed + FeedItem.ToolStarted(event.name, event.args),
        )
    }
    is LoopEvent.ToolFinished -> if (toolName == SendMessageTool.NAME) {
        this
    } else {
        val hits = if (toolName == "web_search" && event.result.ok) {
            event.result.json.optJSONArray("results")?.length()
        } else {
            null
        }
        copy(feed = feed + FeedItem.ToolFinished(toolName, event.result.ok, hits))
    }
    is LoopEvent.MessageSent -> copy(
        transcript = transcript + StoredMessage(
            role = "assistant",
            content = event.content,
            senderAgentId = event.senderAgentId,
        ),
    )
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

package ai.strawberry.store

/** One persisted message; [attachmentPath] and [attachmentMime] are set only when a file was attached. */
data class StoredMessage(
    val role: String,
    val content: String,
    val attachmentPath: String? = null,
    val attachmentMime: String? = null,
    /** The speaking agent for agent messages; null for user and system messages. */
    val senderAgentId: Long? = null,
    /** Set for inline approval-card rows linked to an approvals table record. */
    val approvalId: Long? = null,
)

/** A stored message together with its stable SQLite id, used by summaries and recall. */
data class StoredThreadMessage(
    val id: Long,
    val message: StoredMessage,
)

data class ThreadSummaryState(
    val summary: String?,
    val throughMessageId: Long?,
)

/** One bounded recall search result over an accessible thread's messages or summary. */
data class HistoryHit(
    val threadId: Long,
    val threadTitle: String,
    val updatedAt: Long,
    val source: String,
    val snippet: String,
)

/** One row of the home history list, derived from a thread's messages and never stored itself. */
data class ChatSummary(
    val id: Long,
    val createdAt: Long,
    val title: String,
    val preview: String,
    val sourceCount: Int,
    val answered: Boolean,
    val kind: String = "direct",
    val ownerAgentId: Long? = null,
    val isMain: Boolean = false,
    val agentName: String? = null,
    val agentEmoji: String? = null,
    val agentColor: String? = null,
    val agentAvatarPath: String? = null,
    val memberNames: List<String> = emptyList(),
    val memberIds: List<Long> = emptyList(),
    val updatedAt: Long = createdAt,
)

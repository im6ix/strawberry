package ai.strawberry.store

/** Whether an approval is an agent's explicit question or a runtime policy gate. */
enum class ApprovalKind {
    ASK_USER,
    POLICY_GATE;

    internal fun db(): String = name.lowercase()

    companion object {
        internal fun fromDb(value: String): ApprovalKind =
            entries.firstOrNull { it.name.equals(value, ignoreCase = true) } ?: ASK_USER
    }
}

enum class ApprovalStatus {
    PENDING,
    ANSWERED,
    EXPIRED,
    CANCELLED;

    internal fun db(): String = name.lowercase()

    companion object {
        internal fun fromDb(value: String): ApprovalStatus =
            entries.firstOrNull { it.name.equals(value, ignoreCase = true) } ?: PENDING
    }
}

/** One persisted approval card. [options] are fixed labels and always end with Cancel. */
data class Approval(
    val id: Long,
    val threadId: Long,
    val requestingAgentId: Long,
    val kind: ApprovalKind,
    val capability: String? = null,
    val toolName: String? = null,
    val toolCallId: String? = null,
    val question: String,
    val options: List<String>,
    val status: ApprovalStatus,
    val createdAt: Long,
    val expiresAt: Long,
    val answeredAt: Long? = null,
    val answer: String? = null,
    val messageId: Long? = null,
    val payload: String? = null,
) {
    val isPending: Boolean get() = status == ApprovalStatus.PENDING

    companion object {
        const val OPTION_ALLOW_ONCE = "Allow once"
        const val OPTION_CREATE = "Create"
        const val OPTION_CANCEL = "Cancel"

        fun alwaysAllowOption(agentName: String): String = "Always allow for $agentName"
    }
}

enum class CheckpointStatus {
    ACTIVE,
    RESUMED,
    CANCELLED,
    EXPIRED;

    internal fun db(): String = name.lowercase()

    companion object {
        internal fun fromDb(value: String): CheckpointStatus =
            entries.firstOrNull { it.name.equals(value, ignoreCase = true) } ?: ACTIVE
    }
}

/** A persisted parked-chain checkpoint linked to its approval. */
data class StoredCheckpoint(
    val id: Long,
    val threadId: Long,
    val approvalId: Long,
    val payload: String,
    val status: CheckpointStatus,
    val createdAt: Long,
    val expiresAt: Long,
)

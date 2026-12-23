package ai.strawberry.store

/** One persistent agent identity. [instructions] are private to that agent. */
data class Agent(
    val id: Long,
    val name: String,
    val description: String,
    val instructions: String,
    val avatarEmoji: String,
    val avatarColor: String,
    val avatarPath: String? = null,
    val modelId: String? = null,
    val isSupervisor: Boolean = false,
    val createdByAgentId: Long? = null,
    val createdAt: Long = 0L,
    val updatedAt: Long = 0L,
) {
    /** Short display form used by compact labels. */
    val avatar: String get() = avatarEmoji.ifBlank { name.take(1).uppercase() }
}

enum class ThreadKind {
    DIRECT,
    GROUP;

    internal fun db(): String = name.lowercase()
    companion object {
        internal fun fromDb(value: String): ThreadKind =
            entries.firstOrNull { it.name.equals(value, ignoreCase = true) } ?: DIRECT
    }
}

/** A direct thread owned by one agent or a group thread with explicit members. */
data class AgentThread(
    val id: Long,
    val kind: ThreadKind,
    val title: String,
    val ownerAgentId: Long? = null,
    val isMain: Boolean = false,
    val summary: String? = null,
    val summaryThroughMessageId: Long? = null,
    val createdAt: Long = 0L,
    val updatedAt: Long = 0L,
)

/** Deterministic palette + emoji picker for auto-created agents. */
object AgentAvatars {
    val emojis: List<String> = listOf(
        "🍓", "📚", "🧭", "🗓️", "✈️", "💡", "🎯", "🧪", "🛠️", "📝", "🌱", "🎨",
    )
    val colors: List<String> = listOf(
        "#D95D6E", "#4F8A8B", "#6C7BD9", "#C27A3A", "#4A9B72", "#8C6BB1",
        "#B65C8A", "#3F8FA8", "#A46B3F", "#5B8C5A", "#7A68A8", "#C05A5A",
    )

    data class Look(val emoji: String, val color: String)

    fun pick(seed: String): Look {
        val hash = seed.fold(17) { acc, ch -> 31 * acc + ch.code }.let { if (it == Int.MIN_VALUE) 0 else kotlin.math.abs(it) }
        return Look(emojis[hash % emojis.size], colors[(hash / emojis.size) % colors.size])
    }
}

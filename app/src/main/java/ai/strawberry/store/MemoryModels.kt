package ai.strawberry.store

/** The two durable memory buckets: shared user facts and one agent's private job knowledge. */
enum class MemoryScope(val key: String) {
    SHARED("shared"),
    AGENT("agent");

    companion object {
        fun fromKey(value: String): MemoryScope? =
            entries.firstOrNull { it.key.equals(value.trim(), ignoreCase = true) }
    }
}

/** Whether an entry was written explicitly by an agent tool or curated by the background sweep. */
enum class MemorySource(val key: String) {
    EXPLICIT("explicit"),
    SWEEP("sweep");

    companion object {
        fun fromKey(value: String): MemorySource =
            entries.firstOrNull { it.key.equals(value.trim(), ignoreCase = true) } ?: EXPLICIT
    }
}

/** One concise durable memory entry. Shared entries have a null [agentId]. */
data class MemoryEntry(
    val id: Long,
    val scope: MemoryScope,
    val agentId: Long?,
    val text: String,
    val source: MemorySource,
    val createdAt: Long,
    val updatedAt: Long,
)

/** One passive learning observation waiting for the next Strawberry sweep. */
data class LearningNote(
    val id: Long,
    val agentId: Long,
    val threadId: Long?,
    val text: String,
    val createdAt: Long,
    val consumedAt: Long?,
)

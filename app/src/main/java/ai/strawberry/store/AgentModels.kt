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
        "#3A3A3A", "#454545", "#505050", "#5B5B5B", "#666666", "#717171",
        "#404040", "#4B4B4B", "#565656", "#616161", "#6C6C6C", "#777777",
    )

    /** Converts any stored hex colour to a neutral grey while keeping its brightness identity. */
    fun monochromeArgb(hex: String): Int {
        val argb = android.graphics.Color.parseColor(hex)
        val r = android.graphics.Color.red(argb)
        val g = android.graphics.Color.green(argb)
        val b = android.graphics.Color.blue(argb)
        if (r == g && g == b) return argb
        val luminance = (r * 299 + g * 587 + b * 114) / 1000
        val shade = (48 + luminance * 120 / 255).coerceIn(48, 168)
        return android.graphics.Color.rgb(shade, shade, shade)
    }

    data class Look(val emoji: String, val color: String)

    fun pick(seed: String): Look {
        val hash = seed.fold(17) { acc, ch -> 31 * acc + ch.code }.let { if (it == Int.MIN_VALUE) 0 else kotlin.math.abs(it) }
        return Look(emojis[hash % emojis.size], colors[(hash / emojis.size) % colors.size])
    }
}

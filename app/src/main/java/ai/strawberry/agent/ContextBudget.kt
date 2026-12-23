package ai.strawberry.agent

import ai.strawberry.net.ChatMessage
import kotlin.math.ceil
import kotlin.math.floor
import org.json.JSONArray

/**
 * Deterministic token budgeting shared by prompt assembly, compaction and within-run tool loops.
 * Estimates intentionally carry a safety margin; they never rely on exact tokenizer parity.
 */
object ContextBudget {
    /** Share of the model window reserved for output and tool-call turns. */
    const val RESERVE_FRACTION = 0.28

    /** Compact once the verbatim tail passes this share of the usable input budget. */
    const val COMPACTION_THRESHOLD_FRACTION = 0.55

    /** Rough target share of the usable budget kept verbatim after compaction. */
    const val VERBATIM_TARGET_FRACTION = 0.28

    /** Per-image cost used when a current-turn image is sent as base64. */
    const val IMAGE_TOKENS = 1_000

    const val MESSAGE_OVERHEAD_TOKENS = 4

    private const val CHARS_PER_TOKEN = 4.0
    private const val SAFETY_FACTOR = 1.15
    private const val TRUNCATION_MARKER = "\n…[truncated]"
    private const val MIN_TOOL_RESULT_TOKENS = 48

    fun estimateTextTokens(text: String): Int =
        if (text.isEmpty()) 0 else ceil(text.length / CHARS_PER_TOKEN * SAFETY_FACTOR).toInt()

    fun estimateMessageTokens(message: ChatMessage): Int =
        MESSAGE_OVERHEAD_TOKENS +
            estimateTextTokens(message.content) +
            message.images.size * IMAGE_TOKENS

    fun estimateMessagesTokens(messages: List<ChatMessage>): Int =
        messages.sumOf { estimateMessageTokens(it) }

    fun estimateToolSchemasTokens(tools: JSONArray): Int =
        estimateTextTokens(tools.toString())

    fun usableWindow(contextWindow: Int): Int =
        floor(contextWindow * (1.0 - RESERVE_FRACTION)).toInt().coerceAtLeast(1)

    fun compactionThreshold(usableTokens: Int): Int =
        floor(usableTokens * COMPACTION_THRESHOLD_FRACTION).toInt().coerceAtLeast(1)

    fun verbatimTarget(usableTokens: Int): Int =
        floor(usableTokens * VERBATIM_TARGET_FRACTION).toInt().coerceAtLeast(1)

    fun toolResultTokenLimit(usableTokens: Int): Int =
        (usableTokens * 0.25).toInt().coerceAtLeast(MIN_TOOL_RESULT_TOKENS)

    /** Clips text to a conservative character count that fits within [maxTokens]. */
    fun clipText(text: String, maxTokens: Int): String {
        if (maxTokens <= 0) return ""
        if (estimateTextTokens(text) <= maxTokens) return text
        val maxChars = floor(maxTokens / SAFETY_FACTOR * CHARS_PER_TOKEN).toInt().coerceAtLeast(0)
        if (maxChars <= 0) return ""
        if (maxChars <= TRUNCATION_MARKER.length) return text.take(maxChars)
        return text.take(maxChars - TRUNCATION_MARKER.length) + TRUNCATION_MARKER
    }

    /** Clips plain display text to [maxChars] with an ellipsis, bounded to at most [maxChars]. */
    fun clipChars(text: String, maxChars: Int): String {
        if (maxChars <= 0) return ""
        if (text.length <= maxChars) return text
        if (maxChars == 1) return "…"
        return text.take(maxChars - 1) + "…"
    }
}

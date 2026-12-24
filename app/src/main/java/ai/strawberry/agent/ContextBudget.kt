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

    /** Bounded share of the usable input window reserved for injected memory. */
    const val MEMORY_BUDGET_FRACTION = 0.12

    /** Per-image cost used when a current-turn image is sent as base64. */
    const val IMAGE_TOKENS = 1_000

    const val MESSAGE_OVERHEAD_TOKENS = 4

    private const val CHARS_PER_TOKEN = 4.0
    private const val SAFETY_FACTOR = 1.15
    private const val TRUNCATION_MARKER = "\n…[truncated]"
    private const val MIN_TOOL_RESULT_TOKENS = 48
    private const val TOOL_CALL_OVERHEAD_TOKENS = 12

    fun estimateTextTokens(text: String): Int =
        if (text.isEmpty()) 0 else ceil(text.length / CHARS_PER_TOKEN * SAFETY_FACTOR).toInt()

    fun estimateMessageTokens(message: ChatMessage): Int =
        MESSAGE_OVERHEAD_TOKENS +
            estimateTextTokens(message.content) +
            message.images.size * IMAGE_TOKENS +
            (message.toolCallId?.let { estimateTextTokens(it) } ?: 0) +
            message.toolCalls.sumOf { call ->
                TOOL_CALL_OVERHEAD_TOKENS +
                    estimateTextTokens(call.id) +
                    estimateTextTokens(call.name) +
                    estimateTextTokens(call.args)
            }

    /** Fits a fixed system + user instruction pair into [usableTokens], clipping the user first. */
    fun fitPromptMessages(systemPrompt: String, userPrompt: String, usableTokens: Int): List<ChatMessage> {
        val system = ChatMessage("system", systemPrompt)
        val user = ChatMessage("user", userPrompt)
        val systemTokens = estimateMessageTokens(system)
        val userTokens = estimateMessageTokens(user)
        if (systemTokens + userTokens <= usableTokens) return listOf(system, user)
        val userBudget = usableTokens - systemTokens
        if (userBudget >= MESSAGE_OVERHEAD_TOKENS) {
            return listOf(system, clipMessage(user, userBudget))
        }
        val (systemBudget, clippedUserBudget) = splitBudget(systemTokens, userTokens, usableTokens)
        return listOf(clipMessage(system, systemBudget), clipMessage(user, clippedUserBudget))
    }

    fun estimateMessagesTokens(messages: List<ChatMessage>): Int =
        messages.sumOf { estimateMessageTokens(it) }

    fun estimateToolSchemasTokens(tools: JSONArray): Int =
        estimateTextTokens(tools.toString())

    /** Leaves at least a quarter of the usable window for the system prompt and current turn. */
    fun toolSchemaTokenCap(usableTokens: Int): Int {
        val reserve = maxOf(usableTokens / 4, MESSAGE_OVERHEAD_TOKENS * 2 + 16)
        return (usableTokens - reserve).coerceAtLeast(0)
    }

    /** Keeps the fitting tool schemas in order; never emits an over-budget tools array. */
    fun fitToolSchemas(tools: JSONArray, maxTokens: Int): JSONArray {
        if (maxTokens <= 0 || tools.length() == 0) return JSONArray()
        if (estimateToolSchemasTokens(tools) <= maxTokens) return tools
        val fitted = JSONArray()
        for (i in 0 until tools.length()) {
            val item = tools.opt(i) ?: continue
            val candidate = JSONArray()
            for (j in 0 until fitted.length()) candidate.put(fitted.get(j))
            candidate.put(item)
            if (estimateToolSchemasTokens(candidate) <= maxTokens) {
                fitted.put(item)
            }
        }
        return fitted
    }

    /**
     * Splits [total] tokens between two competing fixed components. A component that already
     * fits in half the budget is kept intact and the other is clipped; if both are oversized,
     * the budget is shared so neither is dropped completely.
     */
    fun splitBudget(firstDesired: Int, secondDesired: Int, total: Int): Pair<Int, Int> {
        if (total <= 0) return 0 to 0
        if (firstDesired + secondDesired <= total) return firstDesired to secondDesired
        val half = total / 2
        return when {
            firstDesired <= half -> firstDesired to (total - firstDesired).coerceAtLeast(0)
            secondDesired <= half -> (total - secondDesired).coerceAtLeast(0) to secondDesired
            else -> {
                val minEach = minOf(MESSAGE_OVERHEAD_TOKENS, total / 2)
                val first = ((total * 55) / 100).coerceIn(minEach, total - minEach)
                first to (total - first)
            }
        }
    }

    /** Clips a single message to [maxTokens], preferring text over trailing images. */
    fun clipMessage(message: ChatMessage, maxTokens: Int): ChatMessage {
        if (estimateMessageTokens(message) <= maxTokens) return message
        if (maxTokens <= 0) {
            return message.copy(content = "", images = emptyList(), toolCalls = emptyList())
        }
        var result = message
        while (result.images.isNotEmpty() && estimateMessageTokens(result) > maxTokens) {
            result = result.copy(images = result.images.dropLast(1))
        }
        if (estimateMessageTokens(result) <= maxTokens) return result
        val withoutContent = result.copy(content = "")
        val contentBudget = (maxTokens - estimateMessageTokens(withoutContent)).coerceAtLeast(0)
        result = result.copy(content = clipText(result.content, contentBudget))
        if (estimateMessageTokens(result) <= maxTokens) return result
        if (result.toolCalls.isNotEmpty()) {
            var calls = result.toolCalls
            var i = calls.lastIndex
            while (i >= 0 && estimateMessageTokens(result.copy(toolCalls = calls)) > maxTokens) {
                val call = calls[i]
                val excess = estimateMessageTokens(result.copy(toolCalls = calls)) - maxTokens
                val argBudget = (estimateTextTokens(call.args) - excess).coerceAtLeast(0)
                calls = calls.toMutableList().also { it[i] = call.copy(args = clipText(call.args, argBudget)) }
                i--
            }
            result = result.copy(toolCalls = calls)
        }
        if (estimateMessageTokens(result) <= maxTokens) return result
        return result.copy(content = "", images = emptyList(), toolCalls = emptyList())
    }

    fun usableWindow(contextWindow: Int): Int =
        floor(contextWindow * (1.0 - RESERVE_FRACTION)).toInt().coerceAtLeast(1)

    fun compactionThreshold(usableTokens: Int): Int =
        floor(usableTokens * COMPACTION_THRESHOLD_FRACTION).toInt().coerceAtLeast(1)

    fun verbatimTarget(usableTokens: Int): Int =
        floor(usableTokens * VERBATIM_TARGET_FRACTION).toInt().coerceAtLeast(1)

    /** Injected memory can never consume more than its bounded share of the usable window. */
    fun memoryTokenLimit(usableTokens: Int): Int =
        floor(usableTokens * MEMORY_BUDGET_FRACTION).toInt().coerceAtLeast(1)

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

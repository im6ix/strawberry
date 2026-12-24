package ai.strawberry.agent

import ai.strawberry.net.ChatMessage
import ai.strawberry.store.StoredMessage
import ai.strawberry.store.StoredThreadMessage
import org.json.JSONArray

/** Renders stored messages for model context with clear multi-agent speaker labels. */
object TranscriptRenderer {
    const val IMAGE_PLACEHOLDER = "[image]"

    fun contentWithImagePlaceholder(message: StoredMessage): String {
        val hasImage = !message.attachmentPath.isNullOrBlank() ||
            message.attachmentMime?.startsWith("image/") == true
        if (!hasImage) return message.content
        return if (message.content.isBlank()) {
            IMAGE_PLACEHOLDER
        } else {
            "${message.content}\n$IMAGE_PLACEHOLDER"
        }
    }

    /**
     * prompt message for one stored row. History images are always the short placeholder;
     * only the current turn carries base64 image parts.
     */
    fun toChatMessage(
        agentId: Long,
        speakerNames: Map<Long, String>,
        message: StoredMessage,
    ): ChatMessage? {
        val content = contentWithImagePlaceholder(message)
        return when (message.role) {
            "user" -> ChatMessage("user", content)
            "assistant" -> {
                val sender = message.senderAgentId
                if (sender == agentId) {
                    ChatMessage("assistant", content)
                } else {
                    val name = sender?.let { speakerNames[it] } ?: senderNameFallback(sender)
                    ChatMessage("user", "$name: $content")
                }
            }
            "system" -> ChatMessage("user", "System notice: ${message.content}")
            "approval" -> ChatMessage("user", "Approval card: ${message.content}")
            else -> null
        }
    }

    /** Speaker-labeled plain text line for summaries and recall output. */
    fun transcriptLine(
        speakerNames: Map<Long, String>,
        message: StoredMessage,
    ): String? {
        val content = contentWithImagePlaceholder(message)
        return when (message.role) {
            "user" -> "User: $content"
            "assistant" -> {
                val sender = message.senderAgentId
                val name = sender?.let { speakerNames[it] } ?: senderNameFallback(sender)
                "$name: $content"
            }
            "system" -> "System: ${message.content}"
            "approval" -> "Approval: ${message.content}"
            else -> null
        }
    }

    fun speakerName(speakerNames: Map<Long, String>, senderAgentId: Long?): String =
        senderAgentId?.let { speakerNames[it] } ?: senderNameFallback(senderAgentId)

    private fun senderNameFallback(senderAgentId: Long?): String =
        if (senderAgentId == null) "Agent" else "Agent $senderAgentId"
}

data class AssembledContext(
    val systemPrompt: String,
    val history: List<ChatMessage>,
    val turn: ChatMessage,
    val estimatedInputTokens: Int,
    val tailTokens: Int,
    val droppedHistoryMessages: Int,
    val toolSchemas: JSONArray = JSONArray(),
)

/**
 * Pure prompt/context assembly: counts the fixed prompt, tool schemas, summary and current
 * turn against the usable window, then fills the verbatim tail newest-first.
 */
class ContextAssembler {

    fun assemble(
        agentId: Long,
        speakerNames: Map<Long, String>,
        baseSystemPrompt: String,
        toolSchemas: JSONArray,
        contextWindow: Int,
        summary: String?,
        summaryThroughMessageId: Long?,
        historyMessages: List<StoredThreadMessage>,
        turnText: String,
        turnImages: List<String>,
        memoryPrompt: String = "",
    ): AssembledContext {
        val usableTokens = ContextBudget.usableWindow(contextWindow)
        val memoryBlock = if (memoryPrompt.isBlank()) {
            ""
        } else {
            ContextBudget.clipText(
                memoryPrompt.trim(),
                ContextBudget.memoryTokenLimit(usableTokens),
            ).trim()
        }
        val combinedBaseSystem = if (memoryBlock.isEmpty()) {
            baseSystemPrompt
        } else {
            "${baseSystemPrompt.trimEnd()}\n\n$memoryBlock"
        }
        val effectiveTools = ContextBudget.fitToolSchemas(
            toolSchemas,
            ContextBudget.toolSchemaTokenCap(usableTokens),
        )
        val toolsTokens = ContextBudget.estimateToolSchemasTokens(effectiveTools)

        val requestedSystemTokens = ContextBudget.MESSAGE_OVERHEAD_TOKENS +
            ContextBudget.estimateTextTokens(combinedBaseSystem)
        val requestedTurn = ChatMessage("user", turnText, images = turnImages)
        val requestedTurnTokens = ContextBudget.estimateMessageTokens(requestedTurn)
        val budgetForSystemAndTurn = (usableTokens - toolsTokens).coerceAtLeast(0)
        val (systemBudget, turnBudget) = ContextBudget.splitBudget(
            requestedSystemTokens,
            requestedTurnTokens,
            budgetForSystemAndTurn,
        )
        val baseSystem = if (requestedSystemTokens <= systemBudget) {
            combinedBaseSystem
        } else {
            ContextBudget.clipText(
                combinedBaseSystem,
                (systemBudget - ContextBudget.MESSAGE_OVERHEAD_TOKENS).coerceAtLeast(0),
            )
        }
        val turn = if (requestedTurnTokens <= turnBudget) {
            requestedTurn
        } else {
            ContextBudget.clipMessage(requestedTurn, turnBudget)
        }

        val validSummary = !summary.isNullOrBlank() && summaryThroughMessageId != null &&
            !(
                historyMessages.any { it.id <= summaryThroughMessageId } &&
                    historyMessages.none { it.id == summaryThroughMessageId }
            )
        val effectiveWatermark = if (validSummary) summaryThroughMessageId else null
        val tailRows = if (effectiveWatermark == null) {
            historyMessages
        } else {
            historyMessages.filter { it.id > effectiveWatermark }
        }

        val summaryPrefix = "\n\nEarlier conversation summary:\n"
        var summaryText = if (validSummary) summary.trim() else null
        if (!summaryText.isNullOrEmpty()) {
            val baseSystemTokens = ContextBudget.estimateMessageTokens(ChatMessage("system", baseSystem))
            val turnTokens = ContextBudget.estimateMessageTokens(turn)
            val availableAfterFixed = usableTokens - toolsTokens - baseSystemTokens - turnTokens
            val availableForSummary = availableAfterFixed - ContextBudget.estimateTextTokens(summaryPrefix)
            if (availableForSummary <= 0) {
                summaryText = null
            } else {
                val desiredTailTokens = renderedTokens(agentId, speakerNames, tailRows)
                val reserveForTail = if (tailRows.isEmpty()) {
                    0
                } else {
                    minOf(
                        desiredTailTokens,
                        ContextBudget.verbatimTarget(usableTokens),
                        availableForSummary / 2,
                    ).coerceAtLeast(0)
                }
                val maxSummaryTokens = (availableForSummary - reserveForTail).coerceAtLeast(0)
                if (maxSummaryTokens <= 0) {
                    summaryText = null
                } else if (ContextBudget.estimateTextTokens(summaryText) > maxSummaryTokens) {
                    summaryText = ContextBudget.clipText(summaryText, maxSummaryTokens)
                        .takeIf { it.isNotBlank() }
                }
            }
        }
        val systemPrompt = if (summaryText.isNullOrBlank()) {
            baseSystem
        } else {
            "$baseSystem$summaryPrefix$summaryText"
        }

        val fixedTokens = ContextBudget.estimateMessageTokens(ChatMessage("system", systemPrompt)) +
            toolsTokens +
            ContextBudget.estimateMessageTokens(turn)
        var remaining = (usableTokens - fixedTokens).coerceAtLeast(0)
        val selectedNewestFirst = mutableListOf<Pair<StoredThreadMessage, ChatMessage>>()
        var tailTokens = 0

        for (row in tailRows.asReversed()) {
            val rendered = TranscriptRenderer.toChatMessage(agentId, speakerNames, row.message) ?: continue
            val tokens = ContextBudget.estimateMessageTokens(rendered)
            if (tokens > remaining) break
            selectedNewestFirst += row to rendered
            tailTokens += tokens
            remaining -= tokens
        }

        val selected = selectedNewestFirst.asReversed()
        val history = selected.map { it.second }
        return AssembledContext(
            systemPrompt = systemPrompt,
            history = history,
            turn = turn,
            estimatedInputTokens = fixedTokens + tailTokens,
            tailTokens = tailTokens,
            droppedHistoryMessages = tailRows.size - selected.size,
            toolSchemas = effectiveTools,
        )
    }

    private fun renderedTokens(
        agentId: Long,
        speakerNames: Map<Long, String>,
        rows: List<StoredThreadMessage>,
    ): Int = rows.sumOf { row ->
        TranscriptRenderer.toChatMessage(agentId, speakerNames, row.message)
            ?.let(ContextBudget::estimateMessageTokens)
            ?: 0
    }
}

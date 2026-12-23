package ai.strawberry.agent

import ai.strawberry.net.ChatMessage
import ai.strawberry.net.ChatModel
import ai.strawberry.net.ChatRequest
import ai.strawberry.net.ModelCatalog
import ai.strawberry.store.AgentStore
import ai.strawberry.store.AgentThread
import ai.strawberry.store.ChatStore
import ai.strawberry.store.StoredThreadMessage
import ai.strawberry.store.ThreadKind
import kotlin.coroutines.cancellation.CancellationException
import org.json.JSONArray

/**
 * Incremental rolling summarizer for one thread. Summarization failures leave the prior
 * summary/watermark unchanged; raw messages are never deleted by compaction.
 */
class ThreadCompactor(
    private val store: ChatStore,
    private val agents: AgentStore,
    private val client: ChatModel,
    private val defaultModel: () -> String = { ModelCatalog.defaultId },
) {

    private data class CompactionPlan(
        val thread: AgentThread,
        val previousSummary: String?,
        val expectedOldWatermark: Long?,
        val chunk: List<StoredThreadMessage>,
        val throughMessageId: Long,
        val expectedMessagesThrough: Int,
        val transcriptTokenBudget: Int,
    )

    /**
     * Lazily compacts as many oldest chunks as needed for the verbatim tail to fall back under
     * the threshold. If a summarizer call fails, progress already committed is kept and the
     * remaining tail is retried on the next lazy/async pass.
     */
    suspend fun compactIfNeeded(threadId: Long): Boolean {
        var compacted = false
        while (compactOnce(threadId)) {
            compacted = true
        }
        return compacted
    }

    private suspend fun compactOnce(threadId: Long): Boolean {
        val thread = store.thread(threadId) ?: return false
        val rows = store.messageRows(threadId)
        val plan = buildPlan(thread, rows) ?: return false
        val model = defaultModel().trim()
        if (model.isBlank()) return false
        val names = speakerNames()
        val lines = mutableListOf<String>()
        var remaining = plan.transcriptTokenBudget
        for (row in plan.chunk) {
            if (remaining <= 0) break
            val line = TranscriptRenderer.transcriptLine(names, row.message) ?: continue
            val clipped = ContextBudget.clipText(line, remaining)
            if (clipped.isNotBlank()) {
                lines += clipped
                remaining -= ContextBudget.estimateTextTokens(clipped)
            }
        }
        val transcript = lines.joinToString("\n")
        val previous = plan.previousSummary?.trim().orEmpty().ifBlank { "(none)" }
        val userPrompt = """Previous summary:
$previous

Older messages to fold into the updated summary (chronological):
$transcript"""
        val result = try {
            client.streamChat(
                ChatRequest(
                    model = model,
                    messages = listOf(
                        ChatMessage("system", SUMMARY_SYSTEM_PROMPT),
                        ChatMessage("user", userPrompt),
                    ),
                    tools = JSONArray(),
                ),
            ) { }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            return false
        }
        val summary = result.content.trim()
        if (summary.isBlank()) return false
        return store.commitSummary(
            threadId = plan.thread.id,
            expectedOldWatermark = plan.expectedOldWatermark,
            throughMessageId = plan.throughMessageId,
            expectedMessagesThrough = plan.expectedMessagesThrough,
            summary = summary,
        )
    }

    fun needsCompaction(threadId: Long): Boolean {
        val thread = store.thread(threadId) ?: return false
        return buildPlan(thread, store.messageRows(threadId)) != null
    }

    /** Effective context window: owner model for direct threads, smallest member model for groups. */
    fun effectiveContextWindow(thread: AgentThread): Int = when (thread.kind) {
        ThreadKind.DIRECT -> {
            val owner = thread.ownerAgentId?.let { agents.get(it) }
            val model = owner?.modelId?.takeIf { it.isNotBlank() } ?: defaultModel().trim()
            ModelCatalog.contextWindow(model)
        }
        ThreadKind.GROUP -> {
            val members = store.members(thread.id).mapNotNull { agents.get(it) }
            if (members.isEmpty()) {
                ModelCatalog.contextWindow(defaultModel().trim())
            } else {
                members.minOf { member ->
                    val model = member.modelId?.takeIf { it.isNotBlank() } ?: defaultModel().trim()
                    ModelCatalog.contextWindow(model)
                }
            }
        }
    }

    private fun buildPlan(thread: AgentThread, rows: List<StoredThreadMessage>): CompactionPlan? {
        if (rows.isEmpty()) return null
        val names = speakerNames()
        val usable = ContextBudget.usableWindow(effectiveContextWindow(thread))
        val storedSummary = thread.summary?.trim()?.takeIf { it.isNotEmpty() }
        val storedWatermark = thread.summaryThroughMessageId
        val summaryValid = storedSummary != null &&
            storedWatermark != null &&
            rows.any { it.id == storedWatermark }
        val activeSummary = if (summaryValid) storedSummary else null
        val activeWatermark = if (summaryValid) storedWatermark else null
        val tailRows = if (activeWatermark == null) {
            rows
        } else {
            rows.filter { it.id > activeWatermark }
        }
        if (tailRows.isEmpty()) return null
        val tailTokens = tailRows.sumOf { rowTokens(names, it) }
        if (tailTokens <= ContextBudget.compactionThreshold(usable)) return null

        val leaveTarget = ContextBudget.verbatimTarget(usable)
        var leaveFrom = tailRows.size
        var leaveTokens = 0
        for (i in tailRows.indices.reversed()) {
            val tokens = rowTokens(names, tailRows[i])
            if (leaveFrom != tailRows.size && leaveTokens + tokens > leaveTarget) break
            leaveTokens += tokens
            leaveFrom = i
            if (leaveTokens >= leaveTarget) break
        }
        val desiredChunk = tailRows.subList(0, leaveFrom)
        if (desiredChunk.isEmpty()) return null

        val summaryModel = defaultModel().trim()
        val summarizerUsable = ContextBudget.usableWindow(ModelCatalog.contextWindow(summaryModel))
        val maxPreviousTokens = (summarizerUsable / 3).coerceAtLeast(64)
        val previousSummary = activeSummary?.let { ContextBudget.clipText(it, maxPreviousTokens) }
        val overhead = ContextBudget.estimateTextTokens(SUMMARY_SYSTEM_PROMPT) +
            ContextBudget.estimateTextTokens(previousSummary.orEmpty()) + 200
        val chunkBudget = (summarizerUsable - overhead).coerceAtLeast(MIN_CHUNK_TOKENS)
        val chunk = mutableListOf<StoredThreadMessage>()
        var chunkTokens = 0
        for (row in desiredChunk) {
            val tokens = rowTokens(names, row)
            if (chunk.isNotEmpty() && chunkTokens + tokens > chunkBudget) break
            chunk += row
            chunkTokens += tokens
            if (chunkTokens >= chunkBudget) break
        }
        if (chunk.isEmpty()) return null
        val throughId = chunk.last().id
        val expectedThrough = rows.count { it.id <= throughId }
        return CompactionPlan(
            thread = thread,
            previousSummary = previousSummary,
            expectedOldWatermark = storedWatermark,
            chunk = chunk,
            throughMessageId = throughId,
            expectedMessagesThrough = expectedThrough,
            transcriptTokenBudget = chunkBudget,
        )
    }

    private fun rowTokens(names: Map<Long, String>, row: StoredThreadMessage): Int {
        val rendered = TranscriptRenderer.toChatMessage(-1L, names, row.message)
            ?: return 0
        return ContextBudget.estimateMessageTokens(rendered)
    }

    private fun speakerNames(): Map<Long, String> =
        agents.list().associate { it.id to it.name }

    private companion object {
        const val MIN_CHUNK_TOKENS = 256
        val SUMMARY_SYSTEM_PROMPT = """
            You maintain a rolling summary of a multi-agent conversation thread.
            Fold the older messages into the previous summary and return one updated plain-text summary.
            Preserve task state, decisions, outcomes, open questions, pending approvals and their answers,
            key links, user instructions not yet captured as memory, and who said what using agent names.
            Drop small talk, repeated reasoning, and tool chatter. Be concise and do not add commentary.
        """.trimIndent()
    }
}

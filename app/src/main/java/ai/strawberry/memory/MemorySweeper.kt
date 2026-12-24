package ai.strawberry.memory

import ai.strawberry.agent.ContextBudget
import ai.strawberry.net.ChatMessage
import ai.strawberry.net.ChatModel
import ai.strawberry.net.ChatRequest
import ai.strawberry.net.ModelCatalog
import ai.strawberry.store.AgentStore
import ai.strawberry.store.LearningNote
import ai.strawberry.store.MemoryStore
import java.util.Locale
import kotlin.coroutines.cancellation.CancellationException
import org.json.JSONArray
import org.json.JSONObject

/** Outcome of one silent Strawberry memory sweep. */
sealed interface MemorySweepResult {
    data object NoPending : MemorySweepResult
    data class Completed(
        val agentsProcessed: Int,
        val notesConsumed: Int,
    ) : MemorySweepResult
    data class Failed(val message: String) : MemorySweepResult
}

/**
 * Strawberry's silent background memory sweep: each agent with pending notes reviews its
 * private memory, then Strawberry merges the team's user learnings into shared memory.
 * Memory writes and note consumption commit together only after every model pass succeeds.
 */
class MemorySweeper(
    private val memories: MemoryStore,
    private val agents: AgentStore,
    private val modelProvider: () -> ChatModel?,
    private val defaultModel: () -> String = { ModelCatalog.defaultId },
    private val now: () -> Long = { System.currentTimeMillis() },
) {

    private data class AgentPass(
        val shared: List<String>,
        val agentMemory: List<String>,
    )

    suspend fun sweep(): MemorySweepResult {
        val pending = memories.pendingNotes()
        if (pending.isEmpty()) return MemorySweepResult.NoPending

        val model = defaultModel().trim()
        if (model.isBlank()) return MemorySweepResult.Failed("no model is configured")
        val client = try {
            modelProvider()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            null
        } ?: return MemorySweepResult.Failed("No API key is saved.")

        val snapshotAt = now()
        val grouped = pending.groupBy { it.agentId }
        val agentUpdates = linkedMapOf<Long, List<String>>()
        val sharedLearnings = mutableListOf<String>()
        val consumedIds = mutableListOf<Long>()
        var processed = 0

        for ((agentId, notes) in grouped) {
            val agent = agents.get(agentId)
            if (agent == null) {
                // Notes left behind by a removed agent can be dropped once the sweep succeeds.
                consumedIds += notes.map { it.id }
                continue
            }
            val pass = askAgent(
                client = client,
                model = model,
                agentName = agent.name,
                description = agent.description,
                currentMemory = memories.agentEntries(agentId).map { it.text },
                notes = notes,
            ) ?: return MemorySweepResult.Failed("agent memory pass failed for ${agent.name}")
            agentUpdates[agentId] = pass.agentMemory
            sharedLearnings += pass.shared
            consumedIds += notes.map { it.id }
            processed++
        }

        val sharedMemory = if (processed == 0) {
            memories.sharedEntries().map { it.text }
        } else {
            mergeShared(
                client = client,
                model = model,
                currentShared = memories.sharedEntries().map { it.text },
                learnings = sharedLearnings,
            ) ?: return MemorySweepResult.Failed("shared memory merge failed")
        }

        return try {
            memories.applySweep(
                agentMemories = agentUpdates,
                shared = sharedMemory,
                consumedNoteIds = consumedIds,
                now = now(),
                snapshotAt = snapshotAt,
            )
            MemorySweepResult.Completed(
                agentsProcessed = processed,
                notesConsumed = consumedIds.size,
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            MemorySweepResult.Failed(e.message ?: "memory write failed")
        }
    }

    private suspend fun askAgent(
        client: ChatModel,
        model: String,
        agentName: String,
        description: String,
        currentMemory: List<String>,
        notes: List<LearningNote>,
    ): AgentPass? {
        val current = currentMemory.joinToString("\n") { "- $it" }.ifBlank { "(none)" }
        val pending = notes.joinToString("\n") { note ->
            val thread = note.threadId?.let { "thread $it; " }.orEmpty()
            "- ($thread${note.id}) ${note.text}"
        }
        val userPrompt = """Agent: $agentName
Description: ${description.ifBlank { "(none)" }}
Current memory:
$current
Pending learning notes:
$pending"""
        val content = complete(client, model, AGENT_SYSTEM_PROMPT, userPrompt) ?: return null
        val json = extractObject(content) ?: return null
        val sharedArray = json.optJSONArray("shared")
            ?: json.optJSONArray("shared_learnings")
            ?: json.optJSONArray("user_learnings")
            ?: json.optJSONArray("user_memory")
        val agentArray = json.optJSONArray("agent_memory")
            ?: json.optJSONArray("agent_memories")
            ?: json.optJSONArray("agent")
            ?: json.optJSONArray("job_learnings")
        if (sharedArray == null && agentArray == null) return null
        return AgentPass(
            shared = cleanList(sharedArray),
            // A missing agent_memory field means "keep current entries" rather than wiping them.
            agentMemory = if (agentArray != null) cleanList(agentArray) else currentMemory,
        )
    }

    private suspend fun mergeShared(
        client: ChatModel,
        model: String,
        currentShared: List<String>,
        learnings: List<String>,
    ): List<String>? {
        val current = currentShared.joinToString("\n") { "- $it" }.ifBlank { "(none)" }
        val incoming = learnings.distinct().joinToString("\n") { "- $it" }.ifBlank { "(none)" }
        val userPrompt = """Current shared memory:
$current
User learnings from agents:
$incoming"""
        val content = complete(client, model, SHARED_SYSTEM_PROMPT, userPrompt) ?: return null
        val trimmed = content.trim()
        val array = extractObject(trimmed)?.let { json ->
            json.optJSONArray("shared")
                ?: json.optJSONArray("entries")
                ?: json.optJSONArray("memory")
        } ?: extractArray(trimmed)
        return array?.let(::cleanList)
    }

    private suspend fun complete(
        client: ChatModel,
        model: String,
        systemPrompt: String,
        userPrompt: String,
    ): String? {
        return try {
            val usable = ContextBudget.usableWindow(ModelCatalog.contextWindow(model))
            val result = client.streamChat(
                ChatRequest(
                    model = model,
                    messages = ContextBudget.fitPromptMessages(systemPrompt, userPrompt, usable),
                    tools = JSONArray(),
                ),
            ) { }
            result.content
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            null
        }
    }

    private fun extractObject(text: String): JSONObject? {
        val start = text.indexOf('{')
        val end = text.lastIndexOf('}')
        if (start < 0 || end <= start) return null
        return runCatching { JSONObject(text.substring(start, end + 1)) }.getOrNull()
    }

    private fun extractArray(text: String): JSONArray? {
        val start = text.indexOf('[')
        val end = text.lastIndexOf(']')
        if (start < 0 || end <= start) return null
        return runCatching { JSONArray(text.substring(start, end + 1)) }.getOrNull()
    }

    private fun cleanList(array: JSONArray?): List<String> {
        if (array == null) return emptyList()
        val out = mutableListOf<String>()
        val seen = mutableSetOf<String>()
        for (i in 0 until array.length()) {
            val raw = when (val item = array.opt(i)) {
                is String -> item
                is JSONObject -> item.optString("text").ifBlank { item.optString("memory") }
                else -> ""
            }
            val clean = raw.trim().replace(Regex("\\s+"), " ")
                .takeIf { it.isNotEmpty() }
                ?.take(MAX_ENTRY_CHARS)
                ?: continue
            val key = clean.lowercase(Locale.ROOT)
            if (seen.add(key)) out += clean
            if (out.size >= MAX_ENTRIES) break
        }
        return out
    }

    private companion object {
        const val MAX_ENTRIES = 100
        const val MAX_ENTRY_CHARS = 2_000

        val AGENT_SYSTEM_PROMPT = """
            You consolidate memory for one personal agent during a silent background sweep.
            You receive the agent's name and description, its current private memory entries, and pending learning notes from recent runs.
            Return only a JSON object with exactly these array fields:
            - "shared": durable general facts or preferences about the user worth adding to shared memory (visible to every agent)
            - "agent_memory": the complete updated list of this agent's own private memory entries, reconciling pending job learnings with current entries

            Merge duplicates, replace outdated facts, discard noise, and keep every entry concise and standalone.
            Preserve still-relevant current entries. Do not add commentary or markdown fences.
        """.trimIndent()

        val SHARED_SYSTEM_PROMPT = """
            You consolidate shared memory about the user during a silent background sweep.
            You receive the current shared memory entries and durable user learnings collected from the agent team.
            Return only a JSON object with one array field:
            - "shared": the complete updated list of concise, standalone shared memory entries

            Preserve still-relevant current entries. Merge duplicates, replace superseded facts, resolve contradictions, discard noise, and keep the list compact.
            Do not add commentary or markdown fences.
        """.trimIndent()
    }
}

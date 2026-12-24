package ai.strawberry.memory

import ai.strawberry.agent.ContextBudget
import ai.strawberry.net.ChatMessage
import ai.strawberry.net.ChatModel
import ai.strawberry.net.ChatRequest
import ai.strawberry.net.ModelCatalog
import ai.strawberry.store.Agent
import ai.strawberry.store.LearningNote
import ai.strawberry.store.MemoryStore
import java.util.Locale
import kotlin.coroutines.cancellation.CancellationException
import org.json.JSONArray
import org.json.JSONObject

/**
 * Lightweight post-run model pass that extracts durable user facts and job learnings into
 * the learning-note inbox. It never rewrites memory directly and never fails the agent run.
 */
class LearningNoteExtractor(
    private val client: ChatModel?,
    private val modelId: () -> String,
    private val memoryStore: MemoryStore?,
    private val clock: () -> Long = { System.currentTimeMillis() },
) {

    suspend fun extractAndStore(
        agent: Agent,
        threadId: Long?,
        transcript: String,
    ): List<LearningNote> {
        val notes = extract(agent, transcript)
        if (notes.isEmpty() || memoryStore == null) return emptyList()
        return try {
            memoryStore.addNotes(agent.id, threadId, notes, clock())
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            emptyList()
        }
    }

    /** Returns parsed note texts (empty on any model/parse/network failure). */
    suspend fun extract(agent: Agent, transcript: String): List<String> {
        val chatModel = client ?: return emptyList()
        val model = modelId().trim()
        if (model.isBlank() || transcript.isBlank()) return emptyList()
        val userPrompt = """Agent: ${agent.name}
Description: ${agent.description.ifBlank { "(none)" }}
Run transcript:
${transcript.trim()}"""
        return try {
            val usable = ContextBudget.usableWindow(ModelCatalog.contextWindow(model))
            val result = chatModel.streamChat(
                ChatRequest(
                    model = model,
                    messages = ContextBudget.fitPromptMessages(SYSTEM_PROMPT, userPrompt, usable),
                    tools = JSONArray(),
                ),
            ) { }
            parseNotes(result.content)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            emptyList()
        }
    }

    private fun parseNotes(text: String): List<String> {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return emptyList()
        val array = when {
            trimmed.startsWith("[") -> runCatching {
                JSONArray(trimmed.substring(0, trimmed.lastIndexOf(']') + 1))
            }.getOrNull()
            else -> {
                val start = trimmed.indexOf('{')
                val end = trimmed.lastIndexOf('}')
                if (start < 0 || end <= start) return emptyList()
                val obj = runCatching { JSONObject(trimmed.substring(start, end + 1)) }.getOrNull()
                obj?.optJSONArray("notes")
                    ?: obj?.optJSONArray("learnings")
                    ?: obj?.optJSONArray("observations")
            }
        } ?: return emptyList()
        val out = mutableListOf<String>()
        val seen = mutableSetOf<String>()
        for (i in 0 until array.length()) {
            val raw = when (val item = array.opt(i)) {
                is String -> item
                is JSONObject -> item.optString("text").ifBlank { item.optString("note") }
                else -> ""
            }
            val clean = cleanNote(raw) ?: continue
            val key = clean.lowercase(Locale.ROOT)
            if (seen.add(key)) out += clean
            if (out.size >= MAX_NOTES) break
        }
        return out
    }

    private fun cleanNote(raw: String): String? =
        raw.trim().replace(Regex("\\s+"), " ")
            .takeIf { it.isNotEmpty() }
            ?.take(MAX_NOTE_CHARS)

    private companion object {
        const val MAX_NOTES = 8
        const val MAX_NOTE_CHARS = 500
        val SYSTEM_PROMPT = """
            You extract durable memory candidates from one agent run.
            Return only a JSON object with one field:
            - "notes": array of concise standalone strings (possibly empty)

            Capture:
            - durable user facts and preferences (name, timezone, favorite color, courses, recurring habits)
            - durable job knowledge or rules the agent learned for its own work (for example exam color rules or a portal workflow)

            Ignore transient chatter, one-off task results, guesses, and secrets like passwords.
            Never invent facts. If nothing durable was learned, return {"notes":[]}.
            Do not add commentary or markdown fences.
        """.trimIndent()
    }
}

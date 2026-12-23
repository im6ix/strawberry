package ai.strawberry.agent

import ai.strawberry.net.ChatMessage
import ai.strawberry.net.ChatModel
import ai.strawberry.net.ChatRequest
import ai.strawberry.net.ModelCatalog
import ai.strawberry.store.AgentAvatars
import java.util.Locale
import kotlin.coroutines.cancellation.CancellationException
import org.json.JSONArray
import org.json.JSONObject

/** Agent fields derived from the user's first message when creating a new agent. */
data class DerivedAgent(
    val name: String,
    val description: String,
    val instructions: String,
    val avatarEmoji: String,
    val avatarColor: String,
    val modelId: String? = null,
)

/**
 * One cheap model call derives an agent identity from the user's request. Any failure or invalid
 * response falls back to deterministic values so agent creation never blocks a new chat.
 */
class AgentDeriver(
    private val client: ChatModel?,
    private val modelId: () -> String,
    private val clock: () -> Long = { System.currentTimeMillis() },
) {
    suspend fun derive(request: String): DerivedAgent {
        val fallback = fallback(request)
        val chatModel = client ?: return fallback
        val model = modelId().trim()
        if (model.isBlank()) return fallback
        return try {
            val usable = ContextBudget.usableWindow(ModelCatalog.contextWindow(model))
            val result = chatModel.streamChat(
                ChatRequest(
                    model = model,
                    messages = ContextBudget.fitPromptMessages(SYSTEM_PROMPT, request, usable),
                    tools = JSONArray(),
                ),
            ) { }
            parse(result.content, request) ?: fallback
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            fallback
        }
    }

    private fun parse(text: String, request: String): DerivedAgent? {
        val json = extractJson(text) ?: return null
        val name = json.optString("name").trim().takeIf { it.isNotBlank() } ?: return null
        val fallback = fallback(request)
        val description = json.optString("description").trim().ifBlank { fallback.description }
        val instructions = json.optString("instructions").trim().ifBlank { fallback.instructions }
        val avatar = AgentAvatars.pick(name)
        val emoji = json.optString("avatarEmoji").trim().takeIf { it.isNotBlank() } ?: avatar.emoji
        val color = json.optString("avatarColor").trim().takeIf { it.matches(Regex("#[0-9A-Fa-f]{6}")) }
            ?: avatar.color
        val model = json.optString("modelId").trim().takeIf { it.isNotBlank() }
        return DerivedAgent(
            name = name.take(40),
            description = description.take(280),
            instructions = instructions.take(4000),
            avatarEmoji = emoji,
            avatarColor = color,
            modelId = model,
        )
    }

    private fun extractJson(text: String): JSONObject? {
        val start = text.indexOf('{')
        val end = text.lastIndexOf('}')
        if (start < 0 || end <= start) return null
        return runCatching { JSONObject(text.substring(start, end + 1)) }.getOrNull()
    }

    companion object {
        private const val SYSTEM_PROMPT =
            """You create a compact identity for a new personal agent from the user's request.
Return only a JSON object with exactly these string fields:
- name: short, human-friendly agent name (1-3 words, e.g. "University")
- description: one short public sentence other agents use to decide whether to ask this agent for help
- instructions: private job brief for the agent (what to do, where, what matters, when to report)
- avatarEmoji: one emoji suited to the agent
- avatarColor: a hex color like #4F8A8B
Do not add commentary or markdown fences."""

        fun fallback(request: String): DerivedAgent {
            val clean = request.trim().replace(Regex("\\s+"), " ")
            val words = clean.split(' ').map { it.trim { ch -> ch.isWhitespace() || ch in ".,!?;:\"'" } }
                .filter { it.isNotBlank() }
            val stop = setOf(
                "please", "can", "you", "i", "want", "need", "an", "a", "the", "to", "me",
                "my", "for", "this", "is", "on", "of", "and", "help", "create", "make",
                "agent", "that", "will", "with", "could", "would", "like",
            )
            val meaningful = words.filter { it.lowercase(Locale.US) !in stop }.take(3)
            val chosen = (meaningful.ifEmpty { words.take(3) }).joinToString(" ")
            val name = chosen.split(' ').joinToString(" ") { word ->
                word.replaceFirstChar { if (it.isLowerCase()) it.titlecase(Locale.US) else it.toString() }
            }.take(32).trim().ifEmpty { "New Agent" }
            val look = AgentAvatars.pick(name + clean)
            val description = clean.take(140).let { if (clean.length > 140) "$it…" else it }
                .ifBlank { "A personal agent that helps with the user's requests." }
            return DerivedAgent(
                name = name,
                description = description,
                instructions = clean.ifBlank { "Help the user with their requests." }.take(4000),
                avatarEmoji = look.emoji,
                avatarColor = look.color,
                modelId = null,
            )
        }
    }
}

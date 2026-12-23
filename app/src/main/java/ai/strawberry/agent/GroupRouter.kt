package ai.strawberry.agent

import ai.strawberry.net.ChatMessage
import ai.strawberry.net.ChatModel
import ai.strawberry.net.ChatRequest
import ai.strawberry.store.Agent
import ai.strawberry.store.StoredMessage
import kotlin.coroutines.cancellation.CancellationException
import org.json.JSONArray

/** Hidden cheap model call that picks one current group member to answer a message. */
class GroupRouter(
    private val client: ChatModel,
    private val modelId: () -> String,
) {
    suspend fun choose(
        userMessage: String,
        recentMessages: List<String>,
        members: List<Agent>,
    ): Agent? {
        if (members.isEmpty()) return null
        val model = modelId().trim()
        if (model.isBlank()) return null
        val directory = members.joinToString("\n") { "- ${it.name}: ${it.description.ifBlank { "no description" }}" }
        val recent = recentMessages.takeLast(8).joinToString("\n").ifBlank { "(none)" }
        val request = """User message: $userMessage

Recent thread context:
$recent

Group members:
$directory

Pick exactly one member who should act first. Reply with only that member's exact name, or NONE if no member fits."""
        return try {
            val result = client.streamChat(
                ChatRequest(
                    model = model,
                    messages = listOf(
                        ChatMessage(
                            "system",
                            "You route a group chat message to one member agent. Choose only from the listed members.",
                        ),
                        ChatMessage("user", request),
                    ),
                    tools = JSONArray(),
                ),
            ) { }
            pickMember(result.content, members)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
    }

    /** Convenience overload using stored recent messages and optional speaker names. */
    suspend fun chooseStored(
        userMessage: String,
        recent: List<StoredMessage>,
        members: List<Agent>,
        speakerNames: Map<Long, String> = emptyMap(),
    ): Agent? = choose(
        userMessage = userMessage,
        recentMessages = recent
            .filter { it.role == "user" || it.role == "assistant" }
            .map { message ->
                val speaker = if (message.role == "user") {
                    "User"
                } else {
                    message.senderAgentId?.let { speakerNames[it] } ?: "Agent"
                }
                "$speaker: ${message.content}"
            },
        members = members,
    )

    private fun pickMember(text: String, members: List<Agent>): Agent? {
        val cleaned = text.trim()
        if (cleaned.isEmpty()) return null
        if (cleaned.equals("NONE", ignoreCase = true)) return null
        members.firstOrNull { it.name.equals(cleaned, ignoreCase = true) }?.let { return it }
        // Accept a JSON object like {"agent":"Name"} or a short sentence naming one member.
        val byMention = members
            .mapNotNull { member ->
                val index = cleaned.indexOf("@${member.name}", ignoreCase = true)
                if (index >= 0) member to index else null
            }
            .minByOrNull { it.second }
        if (byMention != null) return byMention.first
        val byName = members
            .sortedByDescending { it.name.length }
            .mapNotNull { member ->
                if (member.name.isBlank()) return@mapNotNull null
                val match = Regex(
                    "(?i)(?<![\\p{L}\\p{N}_])" + Regex.escape(member.name) + "(?![\\p{L}\\p{N}_])",
                ).find(cleaned) ?: return@mapNotNull null
                member to match.range.first
            }
            .minByOrNull { it.second }
        return byName?.first
    }
}

package ai.strawberry.agent

import ai.strawberry.net.ChatMessage
import ai.strawberry.net.ChatModel
import ai.strawberry.net.ChatRequest
import ai.strawberry.net.ModelCatalog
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
        val usable = ContextBudget.usableWindow(ModelCatalog.contextWindow(model))
        val rawDirectory = members.joinToString("\n") {
            "- ${it.name}: ${it.description.ifBlank { "no description" }}"
        }
        val rawRecent = recentMessages.takeLast(RECENT_MESSAGE_LIMIT)
            .joinToString("\n")
            .ifBlank { "(none)" }
        val template = """User message: $USER_SLOT

Recent thread context:
$RECENT_SLOT

Group members:
$DIRECTORY_SLOT

$ROUTER_RULES"""
        val systemTokens = ContextBudget.estimateMessageTokens(ChatMessage("system", ROUTER_SYSTEM_PROMPT))
        val fieldTokens = (usable - systemTokens - ContextBudget.MESSAGE_OVERHEAD_TOKENS -
            ContextBudget.estimateTextTokens(template))
            .coerceAtLeast(0)
        var remaining = fieldTokens
        val directoryBudget = minOf(ContextBudget.estimateTextTokens(rawDirectory), remaining / 3)
        remaining -= directoryBudget
        val userBudget = minOf(ContextBudget.estimateTextTokens(userMessage), (remaining * 2) / 3)
        remaining -= userBudget
        val recentBudget = minOf(ContextBudget.estimateTextTokens(rawRecent), remaining)
        val directory = directoryWithin(members, directoryBudget)
        val userText = ContextBudget.clipText(userMessage, userBudget)
        val recent = ContextBudget.clipText(rawRecent, recentBudget).ifBlank { "(none)" }
        val request = """User message: $userText

Recent thread context:
$recent

Group members:
$directory

$ROUTER_RULES"""
        return try {
            val result = client.streamChat(
                ChatRequest(
                    model = model,
                    messages = ContextBudget.fitPromptMessages(ROUTER_SYSTEM_PROMPT, request, usable),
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
        recentMessages = recent.asReversed().asSequence()
            .filter { it.role == "user" || it.role == "assistant" }
            .take(RECENT_MESSAGE_LIMIT)
            .toList()
            .asReversed()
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

    private fun directoryWithin(members: List<Agent>, tokenBudget: Int): String {
        if (tokenBudget <= 0) return ""
        val full = members.joinToString("\n") {
            "- ${it.name}: ${it.description.ifBlank { "no description" }}"
        }
        if (ContextBudget.estimateTextTokens(full) <= tokenBudget) return full
        val namesOnly = members.joinToString("\n") { "- ${it.name}" }
        val prefixTokens = members.sumOf { ContextBudget.estimateTextTokens("- ${it.name}: ") } +
            members.size
        if (prefixTokens > tokenBudget) {
            return ContextBudget.clipText(namesOnly, tokenBudget)
        }
        val descriptionShare = ((tokenBudget - prefixTokens) / members.size).coerceAtLeast(0)
        val compact = members.joinToString("\n") { member ->
            val prefix = "- ${member.name}: "
            if (descriptionShare <= 0) {
                "- ${member.name}"
            } else {
                prefix + ContextBudget.clipText(
                    member.description.ifBlank { "no description" },
                    descriptionShare,
                )
            }
        }
        return if (ContextBudget.estimateTextTokens(compact) <= tokenBudget) {
            compact
        } else {
            namesOnly
        }
    }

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

    private companion object {
        const val RECENT_MESSAGE_LIMIT = 8
        const val USER_SLOT = "<current-message>"
        const val RECENT_SLOT = "<recent-context>"
        const val DIRECTORY_SLOT = "<group-members>"
        const val ROUTER_RULES =
            "Pick exactly one member who should act first. Reply with only that member's exact name, " +
                "or NONE if no member fits."
        const val ROUTER_SYSTEM_PROMPT =
            "You route a group chat message to one member agent. Choose only from the listed members."
    }
}

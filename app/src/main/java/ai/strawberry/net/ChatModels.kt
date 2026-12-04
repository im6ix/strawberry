package ai.strawberry.net

import org.json.JSONArray

data class ChatMessage(
    val role: String,
    val content: String,
    val toolCallId: String? = null,
    val toolCalls: List<PendingToolCall> = emptyList(),
    /** Base64 JPEG payloads; when non-empty the wire content becomes multimodal parts. */
    val images: List<String> = emptyList(),
)

data class ChatRequest(
    val model: String,
    val messages: List<ChatMessage>,
    val tools: JSONArray,
)

sealed class StreamEvent {
    data class TextDelta(val text: String) : StreamEvent()
    data class ToolCallStart(val index: Int) : StreamEvent()
    data class ToolCallArgDelta(val index: Int, val fragment: String) : StreamEvent()
    data object Finished : StreamEvent()
}

data class PendingToolCall(
    val index: Int,
    val id: String,
    val name: String,
    val args: String,
)

data class ChatResult(
    val content: String,
    val toolCalls: List<PendingToolCall>,
)

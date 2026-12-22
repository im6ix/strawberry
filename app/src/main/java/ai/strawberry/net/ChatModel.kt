package ai.strawberry.net

/** Model boundary: production uses [GoApiClient]; tests use a scripted adapter. */
interface ChatModel {
    suspend fun streamChat(req: ChatRequest, onEvent: (StreamEvent) -> Unit): ChatResult
}

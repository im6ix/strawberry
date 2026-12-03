package ai.strawberry.browse

/** true = the user cleared the challenge. */
interface AssistGateway {
    suspend fun request(url: String): Boolean
}

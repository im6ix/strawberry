package ai.strawberry.ui.assist

import ai.strawberry.assist.AssistCoordinator
import ai.strawberry.assist.AssistRequest
import ai.strawberry.browse.AndroidWebViewEngine
import ai.strawberry.ui.chat.AssistSession
import kotlinx.coroutines.flow.StateFlow

/** Adapter from the view model's narrow AssistSession seam to the real coordinator. */
class AssistSessionImpl(
    @Suppress("UNUSED_PARAMETER") engine: AndroidWebViewEngine,
    private val coordinator: AssistCoordinator,
) : AssistSession {

    override val pending: StateFlow<AssistRequest?> = coordinator.request

    override fun onAssistTapped() = coordinator.onAssistTapped()

    override fun continueAfterHuman() = coordinator.resume(cleared = true)

    override fun cancel() = coordinator.cancel()

    override suspend fun request(url: String): Boolean = coordinator.request(url)
}

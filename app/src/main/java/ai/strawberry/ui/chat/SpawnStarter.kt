package ai.strawberry.ui.chat

import ai.strawberry.store.Agent
import ai.strawberry.store.AgentThread
import ai.strawberry.store.ChatEvents
import kotlinx.coroutines.Job

/**
 * Production spawn_agent starter: notifies observers before a spawned helper's first run starts,
 * hands the run to [startSpawnedRun] for view-model tracking, and notifies again when the run
 * settles (completes, fails, or is cancelled) so visible chats and the chat list refresh.
 */
internal fun spawnStarterFor(
    chatEvents: ChatEvents,
    startSpawnedRun: (Long, String) -> Job,
): suspend (Agent, AgentThread, String) -> Unit = { _, thread, task ->
    chatEvents.notifyChanged(thread.id)
    val spawned = startSpawnedRun(thread.id, task)
    spawned.invokeOnCompletion {
        chatEvents.notifyChanged(thread.id)
    }
}

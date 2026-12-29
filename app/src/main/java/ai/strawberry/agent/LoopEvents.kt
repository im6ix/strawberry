package ai.strawberry.agent

import org.json.JSONObject

sealed class LoopEvent {
    data class AnswerDelta(val text: String) : LoopEvent()
    data class ToolStarted(val name: String, val args: JSONObject) : LoopEvent()
    data class ToolFinished(val result: ToolResult) : LoopEvent()
    data class MessageSent(val senderAgentId: Long, val content: String) : LoopEvent()
    data object WrapUpNotice : LoopEvent()
    data class Done(val visitedPages: Int) : LoopEvent()
}

// ActivityEvents ride the same stream as LoopEvents so the run's emit callback reaches the feed.
sealed class ActivityEvent : LoopEvent() {
    data class Searching(val query: String) : ActivityEvent()
    data class Visiting(val url: String) : ActivityEvent()
    data class Stuck(val url: String) : ActivityEvent()
    data class Resumed(val url: String) : ActivityEvent()
    data class VisitFailed(val url: String, val reason: String) : ActivityEvent()
    data class Interacting(val url: String, val action: String) : ActivityEvent()
}

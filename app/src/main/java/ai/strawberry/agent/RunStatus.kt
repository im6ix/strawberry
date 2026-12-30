package ai.strawberry.agent

object RunStatus {
    const val THINKING = "thinking"
    const val FINALIZING = "finalizing"
    const val THOUGHT = "thought"

    val words: List<String> = listOf(
        THINKING, "planning", "searching", "browsing", "reading", "checking",
        "comparing", "writing", "summarizing", "scheduling", "rescheduling",
        "pausing", "canceling", "remembering", "recording", "asking",
        "delegating", "creating", "editing", "waiting", FINALIZING,
    )

    fun normalize(raw: String?): String? =
        raw?.trim()?.lowercase()?.takeIf { it in words }
}

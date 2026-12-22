package ai.strawberry.schedule

/** One fresh background agent instance for a single scheduled run. */
interface BackgroundAgent {
    suspend fun run(prompt: String): String
    fun close() {}
}

fun interface BackgroundAgentFactory {
    fun create(schedule: Schedule, run: ScheduleRun, baseline: Observation?): BackgroundAgent
}

package ai.strawberry.schedule

/** One fresh background agent instance for a single scheduled run. */
interface BackgroundAgent {
    suspend fun run(prompt: String): String
    fun close() {}
}

fun interface BackgroundAgentFactory {
    fun create(schedule: Schedule, run: ScheduleRun, baseline: Observation?): BackgroundAgent
}

/** Thrown by a background agent when it parked its loop on an approval checkpoint. */
class BackgroundRunParkedException(val approvalId: Long) : RuntimeException("parked on approval $approvalId")

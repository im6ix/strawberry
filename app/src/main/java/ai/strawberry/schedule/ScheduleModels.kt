package ai.strawberry.schedule

enum class ScheduleKind { ONCE, RECURRING }
enum class ScheduleMode { REPORT, MONITOR }
enum class RunStatus { RUNNING, SUCCEEDED, FAILED, SKIPPED, CANCELLED, PARKED }
enum class ObservationStatus { VERIFIED, UNAVAILABLE }

data class Observation(
    val status: ObservationStatus,
    val sourceUrl: String,
    val value: String?,
    val summary: String,
    val checkedAt: Long,
)

data class Schedule(
    val id: Long,
    val chatId: Long,
    val title: String,
    val prompt: String,
    val kind: ScheduleKind,
    val cron: String?,
    val runAt: Long?,
    val timeZone: String,
    val mode: ScheduleMode,
    val modelId: String,
    val enabled: Boolean,
    val revision: Int,
    val nextRunAt: Long?,
    val createdAt: Long,
    val updatedAt: Long,
    val completedAt: Long? = null,
    val baseline: Observation? = null,
    /** Owning agent; legacy schedules are owned by Strawberry after migration. */
    val agentId: Long = 0L,
    /** Target delivery thread; kept in sync with legacy [chatId]. */
    val threadId: Long = chatId,
)

data class ScheduleRun(
    val id: Long,
    val scheduleId: Long,
    val revision: Int,
    val scheduledFor: Long,
    val startedAt: Long,
    val finishedAt: Long? = null,
    val status: RunStatus,
    val error: String? = null,
    val messageId: Long? = null,
    val observation: Observation? = null,
)

data class ScheduleWorkerInput(
    val scheduleId: Long,
    val revision: Int,
    val scheduledFor: Long,
)

data class RunCompletion(
    val run: ScheduleRun,
    val schedule: Schedule,
    val shouldEnqueueNext: Boolean,
)

package ai.strawberry.schedule

/** Persists/cleans up background wakeups for schedules. */
interface ScheduleScheduler {
    fun replace(schedule: Schedule)
    fun enqueueNext(schedule: Schedule)
    fun cancel(scheduleId: Long)
    fun cancelAll()
}

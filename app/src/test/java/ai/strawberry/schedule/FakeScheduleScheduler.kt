package ai.strawberry.schedule

class FakeScheduleScheduler : ScheduleScheduler {
    val replaced = mutableListOf<Schedule>()
    val enqueuedNext = mutableListOf<Schedule>()
    val cancelled = mutableListOf<Long>()
    var cancelAllCount = 0
    override fun replace(schedule: Schedule) { replaced += schedule }
    override fun enqueueNext(schedule: Schedule) { enqueuedNext += schedule }
    override fun cancel(scheduleId: Long) { cancelled += scheduleId }
    override fun cancelAll() { cancelAllCount++ }
}

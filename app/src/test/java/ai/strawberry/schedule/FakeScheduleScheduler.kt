package ai.strawberry.schedule

class FakeScheduleScheduler : ScheduleScheduler {
    val replaced = mutableListOf<Schedule>()
    val enqueuedNext = mutableListOf<Schedule>()
    val cancelled = mutableListOf<Long>()
    var cancelAllCount = 0
    var onReplace: (Schedule) -> Unit = {}
    var onEnqueueNext: (Schedule) -> Unit = {}
    var onCancel: (Long) -> Unit = {}
    override fun replace(schedule: Schedule) {
        onReplace(schedule)
        replaced += schedule
    }
    override fun enqueueNext(schedule: Schedule) {
        onEnqueueNext(schedule)
        enqueuedNext += schedule
    }
    override fun cancel(scheduleId: Long) {
        onCancel(scheduleId)
        cancelled += scheduleId
    }
    override fun cancelAll() { cancelAllCount++ }
}

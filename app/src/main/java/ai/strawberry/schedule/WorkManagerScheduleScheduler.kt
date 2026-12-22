package ai.strawberry.schedule

import android.content.Context
import androidx.work.Constraints
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.workDataOf
import java.time.Clock
import java.util.concurrent.TimeUnit

/** Enqueues one WorkManager request per next schedule occurrence, tagged per schedule. */
class WorkManagerScheduleScheduler(
    private val context: Context,
    private val workManager: WorkManager = WorkManager.getInstance(context.applicationContext),
    private val clock: Clock = Clock.systemUTC(),
) : ScheduleScheduler {

    override fun replace(schedule: Schedule) {
        workManager.cancelAllWorkByTag(tagFor(schedule.id))
        if (schedule.nextRunAt != null) enqueue(schedule)
    }

    override fun enqueueNext(schedule: Schedule) {
        if (schedule.nextRunAt != null) enqueue(schedule)
    }

    override fun cancel(scheduleId: Long) {
        workManager.cancelAllWorkByTag(tagFor(scheduleId))
    }

    override fun cancelAll() {
        workManager.cancelAllWorkByTag(GLOBAL_TAG)
    }

    private fun enqueue(schedule: Schedule) {
        val nextRunAt = schedule.nextRunAt ?: return
        val delay = maxOf(0L, nextRunAt - clock.millis())
        val data = workDataOf(
            ScheduleWorker.KEY_SCHEDULE_ID to schedule.id,
            ScheduleWorker.KEY_REVISION to schedule.revision,
            ScheduleWorker.KEY_SCHEDULED_FOR to nextRunAt,
        )
        val request = OneTimeWorkRequestBuilder<ScheduleWorker>()
            .setInputData(data)
            .setInitialDelay(delay, TimeUnit.MILLISECONDS)
            .setConstraints(
                Constraints.Builder()
                    .setRequiredNetworkType(NetworkType.CONNECTED)
                    .build(),
            )
            .addTag(tagFor(schedule.id))
            .addTag(GLOBAL_TAG)
            .build()
        workManager.enqueueUniqueWork(uniqueName(schedule, nextRunAt), ExistingWorkPolicy.KEEP, request)
    }

    private fun tagFor(scheduleId: Long): String = "schedule-$scheduleId"

    private fun uniqueName(schedule: Schedule, nextRunAt: Long): String =
        "strawberry-schedule-${schedule.id}-${schedule.revision}-$nextRunAt"

    companion object {
        const val GLOBAL_TAG = "strawberry-schedule"
    }
}

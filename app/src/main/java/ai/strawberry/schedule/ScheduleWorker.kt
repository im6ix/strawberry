package ai.strawberry.schedule

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters

/** WorkManager entry point: parses worker input and delegates to the stored run executor. */
class ScheduleWorker(
    appContext: Context,
    params: WorkerParameters,
    private val executor: ScheduledRunExecutor,
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val scheduleId = inputData.getLong(KEY_SCHEDULE_ID, -1L)
        val revision = inputData.getInt(KEY_REVISION, -1)
        val scheduledFor = inputData.getLong(KEY_SCHEDULED_FOR, -1L)
        if (scheduleId <= 0L || revision <= 0 || scheduledFor < 0L) return Result.success()
        executor.execute(ScheduleWorkerInput(scheduleId, revision, scheduledFor))
        return Result.success()
    }

    companion object {
        const val KEY_SCHEDULE_ID = "scheduleId"
        const val KEY_REVISION = "revision"
        const val KEY_SCHEDULED_FOR = "scheduledFor"
    }
}

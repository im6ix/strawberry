package ai.strawberry.memory

import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import java.util.concurrent.TimeUnit
import kotlin.coroutines.cancellation.CancellationException

/** Schedules the internal silent daily memory sweep through WorkManager. */
interface MemorySweepScheduler {
    fun schedule()
}

class WorkManagerMemorySweepScheduler(
    context: Context,
    private val workManager: WorkManager = WorkManager.getInstance(context.applicationContext),
    private val intervalHours: Long = DEFAULT_INTERVAL_HOURS,
) : MemorySweepScheduler {

    override fun schedule() {
        val request = PeriodicWorkRequestBuilder<MemorySweepWorker>(
            intervalHours,
            TimeUnit.HOURS,
        )
            .setConstraints(
                Constraints.Builder()
                    .setRequiredNetworkType(NetworkType.CONNECTED)
                    .build(),
            )
            .addTag(TAG)
            .build()
        workManager.enqueueUniquePeriodicWork(
            WORK_NAME,
            ExistingPeriodicWorkPolicy.KEEP,
            request,
        )
    }

    companion object {
        const val TAG = "strawberry-memory-sweep"
        const val WORK_NAME = "strawberry-memory-sweep"
        const val DEFAULT_INTERVAL_HOURS = 24L
    }
}

/** Silent periodic worker: never posts chat messages and never asks for approval. */
class MemorySweepWorker(
    appContext: Context,
    params: WorkerParameters,
    private val sweeper: MemorySweeper,
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        return try {
            when (sweeper.sweep()) {
                is MemorySweepResult.Failed -> Result.retry()
                else -> Result.success()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            // Notes stay pending; WorkManager retries with normal backoff.
            Result.retry()
        }
    }
}

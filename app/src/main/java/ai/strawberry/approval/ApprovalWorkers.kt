package ai.strawberry.approval

import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import java.util.concurrent.TimeUnit
import kotlin.coroutines.cancellation.CancellationException

/** WorkManager-backed approval continuation and expiry cleanup. */
class WorkManagerApprovalWorkScheduler(
    context: Context,
    private val workManager: WorkManager = WorkManager.getInstance(context.applicationContext),
) : ApprovalWorkScheduler {

    override fun enqueueContinuation(approvalId: Long) {
        val request = OneTimeWorkRequestBuilder<ApprovalContinuationWorker>()
            .setInputData(workDataOf(ApprovalContinuationWorker.KEY_APPROVAL_ID to approvalId))
            .setConstraints(
                Constraints.Builder()
                    .setRequiredNetworkType(NetworkType.CONNECTED)
                    .build(),
            )
            .addTag(CONTINUATION_TAG)
            .build()
        workManager.enqueueUniqueWork(
            "strawberry-approval-$approvalId",
            ExistingWorkPolicy.KEEP,
            request,
        )
    }

    override fun scheduleCleanup() {
        val request = PeriodicWorkRequestBuilder<ApprovalCleanupWorker>(
            CLEANUP_INTERVAL_HOURS,
            TimeUnit.HOURS,
        )
            .addTag(CLEANUP_TAG)
            .build()
        workManager.enqueueUniquePeriodicWork(
            CLEANUP_WORK_NAME,
            ExistingPeriodicWorkPolicy.KEEP,
            request,
        )
    }

    companion object {
        const val CONTINUATION_TAG = "strawberry-approval-continuation"
        const val CLEANUP_TAG = "strawberry-approval-cleanup"
        const val CLEANUP_WORK_NAME = "strawberry-approval-cleanup"
        const val CLEANUP_INTERVAL_HOURS = 6L
    }
}

/** Resumes one answered approval checkpoint, including after the app process was restarted. */
class ApprovalContinuationWorker(
    appContext: Context,
    params: WorkerParameters,
    private val manager: ApprovalManager,
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val approvalId = inputData.getLong(KEY_APPROVAL_ID, -1L)
        if (approvalId <= 0L) return Result.success()
        return try {
            manager.resumeAnswered(approvalId)
            Result.success()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            Result.success()
        }
    }

    companion object {
        const val KEY_APPROVAL_ID = "approvalId"
    }
}

/** Periodic lazy-expiry sweep; creates no per-approval timer or wake lock. */
class ApprovalCleanupWorker(
    appContext: Context,
    params: WorkerParameters,
    private val manager: ApprovalManager,
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        runCatching { manager.expireOverdue() }
        return Result.success()
    }
}

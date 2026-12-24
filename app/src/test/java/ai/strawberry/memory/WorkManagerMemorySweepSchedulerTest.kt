package ai.strawberry.memory

import android.app.Application
import android.util.Log
import androidx.work.Configuration
import androidx.work.NetworkType
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.testing.SynchronousExecutor
import androidx.work.testing.WorkManagerTestInitHelper
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class WorkManagerMemorySweepSchedulerTest {

    private lateinit var app: Application
    private lateinit var workManager: WorkManager

    @Before
    fun setUp() {
        app = RuntimeEnvironment.getApplication()
        WorkManagerTestInitHelper.initializeTestWorkManager(
            app,
            Configuration.Builder()
                .setMinimumLoggingLevel(Log.DEBUG)
                .setExecutor(SynchronousExecutor())
                .build(),
        )
        workManager = WorkManager.getInstance(app)
    }

    private fun active(): List<WorkInfo> =
        workManager.getWorkInfosByTag(WorkManagerMemorySweepScheduler.TAG)
            .get(5, TimeUnit.SECONDS)
            .filter { it.state == WorkInfo.State.ENQUEUED }

    @Test
    fun `schedule enqueues one daily periodic connected work request`() {
        val scheduler = WorkManagerMemorySweepScheduler(app, workManager)

        scheduler.schedule()
        scheduler.schedule()

        val work = active()
        assertEquals(1, work.size)
        val info = work.single()
        assertEquals(NetworkType.CONNECTED, info.constraints.requiredNetworkType)
        assertTrue(info.tags.contains(WorkManagerMemorySweepScheduler.TAG))
        val db = workManager.javaClass.getMethod("getWorkDatabase").invoke(workManager)
        val dao = db.javaClass.getMethod("workSpecDao").invoke(db)
        val spec = dao.javaClass.getMethod("getWorkSpec", String::class.java)
            .invoke(dao, info.id.toString())
        val workerClass = spec.javaClass.getField("workerClassName").get(spec)
        assertEquals(MemorySweepWorker::class.java.name, workerClass)
        val interval = spec.javaClass.getField("intervalDuration").getLong(spec)
        assertEquals(TimeUnit.HOURS.toMillis(24), interval)
    }
}

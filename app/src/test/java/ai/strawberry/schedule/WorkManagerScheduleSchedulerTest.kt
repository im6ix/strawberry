package ai.strawberry.schedule

import android.app.Application
import android.util.Log
import androidx.work.Configuration
import androidx.work.Data
import androidx.work.NetworkType
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.testing.SynchronousExecutor
import androidx.work.testing.WorkManagerTestInitHelper
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class WorkManagerScheduleSchedulerTest {

    private lateinit var app: Application
    private lateinit var workManager: WorkManager
    private val clock = Clock.fixed(Instant.ofEpochMilli(1_000L), ZoneOffset.UTC)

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

    private fun schedule(
        id: Long = 7L,
        revision: Int = 1,
        nextRunAt: Long? = 11_000L,
    ) = Schedule(
        id = id,
        chatId = 1L,
        title = "T",
        prompt = "P",
        kind = ScheduleKind.RECURRING,
        cron = "0 9 * * *",
        runAt = null,
        timeZone = "UTC",
        mode = ScheduleMode.REPORT,
        modelId = "m",
        enabled = true,
        revision = revision,
        nextRunAt = nextRunAt,
        createdAt = 0L,
        updatedAt = 0L,
    )

    private fun scheduler() = WorkManagerScheduleScheduler(app, workManager, clock)

    private fun infosByTag(tag: String): List<WorkInfo> =
        workManager.getWorkInfosByTag(tag).get(5, TimeUnit.SECONDS)

    private fun activeByTag(tag: String): List<WorkInfo> =
        infosByTag(tag).filter { it.state == WorkInfo.State.ENQUEUED }

    private fun spec(id: UUID): Any? {
        val db = workManager.javaClass.getMethod("getWorkDatabase").invoke(workManager)
        val dao = db.javaClass.getMethod("workSpecDao").invoke(db)
        return dao.javaClass.getMethod("getWorkSpec", String::class.java).invoke(dao, id.toString())
    }

    private fun specInput(spec: Any): Data = spec.javaClass.getField("input").get(spec) as Data
    private fun specField(spec: Any, name: String): Any? = spec.javaClass.getField(name).get(spec)

    @Test
    fun `replace enqueues unique work with input delay tag and network constraint`() {
        scheduler().replace(schedule())

        val infos = activeByTag("schedule-7")
        assertEquals(1, infos.size)
        val info = infos.single()
        assertEquals(10_000L, info.initialDelayMillis)
        assertEquals(NetworkType.CONNECTED, info.constraints.requiredNetworkType)
        assertTrue(info.tags.contains("schedule-7"))
        assertTrue(info.tags.contains("strawberry-schedule"))

        val workSpec = spec(info.id)
        assertNotNull(workSpec)
        assertEquals(ScheduleWorker::class.java.name, specField(workSpec!!, "workerClassName"))
        val input = specInput(workSpec)
        assertEquals(7L, input.getLong(ScheduleWorker.KEY_SCHEDULE_ID, -1L))
        assertEquals(1, input.getInt(ScheduleWorker.KEY_REVISION, -1))
        assertEquals(11_000L, input.getLong(ScheduleWorker.KEY_SCHEDULED_FOR, -1L))
        assertEquals(
            1,
            workManager.getWorkInfosForUniqueWork("strawberry-schedule-7-1-11000")
                .get(5, TimeUnit.SECONDS).size,
        )
    }

    @Test
    fun `replace cancels old tagged work and enqueues updated revision`() {
        val scheduler = scheduler()
        scheduler.replace(schedule(revision = 1, nextRunAt = 11_000L))
        val old = activeByTag("schedule-7").single()

        scheduler.replace(schedule(revision = 2, nextRunAt = 21_000L))

        val active = activeByTag("schedule-7")
        assertEquals(1, active.size)
        val fresh = active.single()
        assertNotEquals(old.id, fresh.id)
        val freshSpec = spec(fresh.id)!!
        val freshInput = specInput(freshSpec)
        assertEquals(2, freshInput.getInt(ScheduleWorker.KEY_REVISION, -1))
        assertEquals(21_000L, freshInput.getLong(ScheduleWorker.KEY_SCHEDULED_FOR, -1L))
        assertEquals(20_000L, specField(freshSpec, "initialDelay"))
        val oldSpec = spec(old.id)
        assertTrue(oldSpec == null || specField(oldSpec, "state") == WorkInfo.State.CANCELLED)
    }

    @Test
    fun `enqueueNext keeps current work and enqueues next occurrence`() {
        val scheduler = scheduler()
        val first = schedule(revision = 1, nextRunAt = 11_000L)
        scheduler.replace(first)

        scheduler.enqueueNext(first.copy(nextRunAt = 21_000L))

        val active = activeByTag("schedule-7")
        assertEquals(2, active.size)
        assertTrue(active.all { it.state == WorkInfo.State.ENQUEUED })
        val scheduledFor = active.map { specInput(spec(it.id)!!).getLong(ScheduleWorker.KEY_SCHEDULED_FOR, -1L) }
        assertEquals(setOf(11_000L, 21_000L), scheduledFor.toSet())
    }

    @Test
    fun `cancel removes one schedule and cancelAll removes every schedule`() {
        val scheduler = scheduler()
        scheduler.replace(schedule(id = 7L, nextRunAt = 11_000L))
        scheduler.replace(schedule(id = 8L, nextRunAt = 12_000L))

        scheduler.cancel(7L)
        assertTrue(activeByTag("schedule-7").isEmpty())
        assertEquals(1, activeByTag("schedule-8").size)

        scheduler.cancelAll()
        assertTrue(activeByTag("strawberry-schedule").isEmpty())
        assertTrue(activeByTag("schedule-8").isEmpty())
    }
}

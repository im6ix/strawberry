package ai.strawberry.schedule

import ai.strawberry.AppContainer
import ai.strawberry.AppPrefs
import ai.strawberry.StrawberryApp
import ai.strawberry.agent.ScriptedModel
import ai.strawberry.net.ChatModel
import ai.strawberry.settings.FakeKeyProvider
import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import androidx.work.Data
import androidx.work.ListenableWorker
import androidx.work.testing.TestListenableWorkerBuilder
import androidx.work.workDataOf
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.util.concurrent.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ScheduleWorkerTest {

    private lateinit var app: StrawberryApp
    private lateinit var scheduler: FakeScheduleScheduler
    private var model: ChatModel = ScriptedModel()
    private lateinit var container: AppContainer
    private val utc = ZoneId.of("UTC")
    private val fixedInstant = Instant.parse("2026-12-23T09:30:00Z")
    private val clock: Clock = Clock.fixed(fixedInstant, utc)
    private val due = fixedInstant.toEpochMilli()
    private val expectedNext = Instant.parse("2026-12-24T09:00:00Z").toEpochMilli()
    private var chatId = 0L

    @Before
    fun setUp() {
        app = RuntimeEnvironment.getApplication() as StrawberryApp
        app.deleteDatabase("strawberry.db")
        app.deleteDatabase("strawberry_schedules.db")
        val prefs = app.getSharedPreferences(AppPrefs.FILE, Context.MODE_PRIVATE)
        prefs.edit().clear().commit()
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        scheduler = FakeScheduleScheduler()
        container = AppContainer(
            context = app,
            clock = clock,
            zone = utc,
            keyProvider = FakeKeyProvider(),
            schedulerOverride = scheduler,
            modelFactory = { _, _ -> model },
        )
        app.container = container
        chatId = container.chatStore.newChat()
    }

    private fun makeSchedule(): Schedule = container.scheduleStore.create(
        chatId = chatId,
        title = "Uni updates",
        prompt = "Check the university portal.",
        kind = ScheduleKind.RECURRING,
        cron = "0 9 * * *",
        runAt = null,
        timeZone = "UTC",
        mode = ScheduleMode.REPORT,
        modelId = "model-a",
        nextRunAt = due,
        baseline = null,
        now = 100L,
    )

    private fun buildWorker(data: Data): ScheduleWorker =
        TestListenableWorkerBuilder.from(app, ScheduleWorker::class.java)
            .setWorkerFactory(container.workerFactory)
            .setInputData(data)
            .build()

    @Test
    fun `production app work manager configuration uses the custom worker factory`() {
        val config = app.workManagerConfiguration
        assertEquals(container.workerFactory, config.workerFactory)

        val worker = TestListenableWorkerBuilder.from(app, ScheduleWorker::class.java)
            .setWorkerFactory(config.workerFactory)
            .build()

        assertEquals(ScheduleWorker::class.java, worker.javaClass)
    }

    @Test
    fun `merged manifest disables the default work manager startup initializer`() {
        val packageInfo = app.packageManager.getPackageInfo(
            app.packageName,
            PackageManager.GET_PROVIDERS or PackageManager.GET_META_DATA,
        )
        val provider = packageInfo.providers?.firstOrNull {
            it.name == "androidx.startup.InitializationProvider"
        }
        assertTrue(provider != null)
        assertNull(provider!!.metaData?.get("androidx.work.WorkManagerInitializer"))
    }

    @Test
    fun `valid worker input runs executor and saves reply and next wakeup`() {
        container.secure.saveApiKey("sk-test")
        model = ScriptedModel(ScriptedModel.Step.Answer("Worker reply."))
        val schedule = makeSchedule()
        val worker = buildWorker(
            workDataOf(
                ScheduleWorker.KEY_SCHEDULE_ID to schedule.id,
                ScheduleWorker.KEY_REVISION to schedule.revision,
                ScheduleWorker.KEY_SCHEDULED_FOR to due,
            ),
        )

        val result = runBlocking { worker.doWork() }

        assertEquals(ListenableWorker.Result.success(), result)
        val messages = container.chatStore.messages(chatId)
        assertEquals(1, messages.size)
        assertEquals("Worker reply.", messages[0].content)
        val run = container.scheduleStore.latestRun(schedule.id)!!
        assertEquals(RunStatus.SUCCEEDED, run.status)
        assertEquals(1L, run.messageId)
        assertEquals(expectedNext, container.scheduleStore.get(schedule.id)!!.nextRunAt)
        assertEquals(1, scheduler.enqueuedNext.size)
        assertEquals(expectedNext, scheduler.enqueuedNext.single().nextRunAt)
    }

    @Test
    fun `missing or invalid worker input returns success without side effects`() {
        val schedule = makeSchedule()
        model = ScriptedModel()

        val missing = buildWorker(Data.EMPTY)
        val invalid = buildWorker(
            workDataOf(
                ScheduleWorker.KEY_SCHEDULE_ID to -1L,
                ScheduleWorker.KEY_REVISION to 0,
                ScheduleWorker.KEY_SCHEDULED_FOR to -1L,
            ),
        )

        val first = runBlocking { missing.doWork() }
        val second = runBlocking { invalid.doWork() }

        assertEquals(ListenableWorker.Result.success(), first)
        assertEquals(ListenableWorker.Result.success(), second)
        assertTrue(container.scheduleStore.runs(schedule.id).isEmpty())
        assertTrue(container.chatStore.messages(chatId).isEmpty())
        assertTrue(scheduler.enqueuedNext.isEmpty())
    }

    @Test
    fun `cancellation propagates and records cancelled run without side effects`() {
        container.secure.saveApiKey("sk-test")
        model = ScriptedModel(ScriptedModel.Step.Fail(CancellationException("stop")))
        val schedule = makeSchedule()
        val worker = buildWorker(
            workDataOf(
                ScheduleWorker.KEY_SCHEDULE_ID to schedule.id,
                ScheduleWorker.KEY_REVISION to schedule.revision,
                ScheduleWorker.KEY_SCHEDULED_FOR to due,
            ),
        )

        runBlocking {
            try {
                worker.doWork()
                fail("expected cancellation")
            } catch (expected: CancellationException) {
                // rethrown as required
            }
        }

        assertEquals(RunStatus.CANCELLED, container.scheduleStore.latestRun(schedule.id)!!.status)
        assertTrue(container.chatStore.messages(chatId).isEmpty())
        assertTrue(scheduler.enqueuedNext.isEmpty())
        assertEquals(due, container.scheduleStore.get(schedule.id)!!.nextRunAt)
    }
}

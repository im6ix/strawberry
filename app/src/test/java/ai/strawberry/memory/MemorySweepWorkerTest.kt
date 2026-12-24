package ai.strawberry.memory

import ai.strawberry.AppContainer
import ai.strawberry.AppPrefs
import ai.strawberry.StrawberryApp
import ai.strawberry.agent.ScriptedModel
import ai.strawberry.schedule.FakeScheduleScheduler
import ai.strawberry.settings.FakeKeyProvider
import ai.strawberry.store.MemoryScope
import android.Manifest
import android.content.Context
import androidx.work.ListenableWorker
import androidx.work.testing.TestListenableWorkerBuilder
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class MemorySweepWorkerTest {

    private class FakeMemorySweepScheduler : MemorySweepScheduler {
        var scheduled = 0
        override fun schedule() {
            scheduled++
        }
    }

    private lateinit var app: StrawberryApp
    private lateinit var scheduler: FakeMemorySweepScheduler
    private lateinit var model: ScriptedModel
    private lateinit var container: AppContainer

    @Before
    fun setUp() {
        app = RuntimeEnvironment.getApplication() as StrawberryApp
        app.deleteDatabase("strawberry.db")
        app.deleteDatabase("strawberry_schedules.db")
        app.getSharedPreferences(AppPrefs.FILE, Context.MODE_PRIVATE).edit().clear().commit()
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        scheduler = FakeMemorySweepScheduler()
        model = ScriptedModel()
        container = AppContainer(
            context = app,
            keyProvider = FakeKeyProvider(),
            schedulerOverride = FakeScheduleScheduler(),
            memorySweepSchedulerOverride = scheduler,
            modelFactory = { _, _ -> model },
        )
        app.container = container
        AppPrefs.setDefaultModel(app.getSharedPreferences(AppPrefs.FILE, Context.MODE_PRIVATE), "sweep-model")
        container.secure.saveApiKey("sk-test")
    }

    private fun buildWorker() = TestListenableWorkerBuilder.from(app, MemorySweepWorker::class.java)
        .setWorkerFactory(container.workerFactory)
        .build()

    @Test
    fun `scheduling memory sweep uses internal periodic scheduler`() {
        container.scheduleMemorySweep()
        assertEquals(1, scheduler.scheduled)
    }

    @Test
    fun `worker runs silent sweep consumes notes and posts no chat messages`() = runBlocking {
        val calendar = container.agentStore.create("Calendar", "Manages events.", "Track exams.")
        container.memoryStore.remember(MemoryScope.SHARED, null, "Favorite color is red.", now = 1)
        container.memoryStore.addNote(calendar.id, 1L, "Exams red, quizzes green.", now = 2)
        model.enqueue(
            ScriptedModel.Step.Answer(
                """{"shared":["Lives in Berlin."],"agent_memory":["Exams red, quizzes green."]}""",
            ),
        )
        model.enqueue(
            ScriptedModel.Step.Answer(
                """{"shared":["Favorite color is red.","Lives in Berlin."]}""",
            ),
        )

        val result = runBlocking { buildWorker().doWork() }

        assertEquals(ListenableWorker.Result.success(), result)
        assertTrue(container.memoryStore.pendingNotes().isEmpty())
        assertEquals(
            setOf("Favorite color is red.", "Lives in Berlin."),
            container.memoryStore.sharedEntries().map { it.text }.toSet(),
        )
        assertEquals(
            listOf("Exams red, quizzes green."),
            container.memoryStore.agentEntries(calendar.id).map { it.text },
        )
        assertTrue(container.chatStore.messages(calendar.id).isEmpty())
        assertTrue(container.scheduleStore.list().isEmpty())
        assertTrue(
            shadowOf(app.getSystemService(android.app.NotificationManager::class.java))
                .allNotifications.isEmpty(),
        )
    }

    @Test
    fun `worker retries failed sweep and preserves pending notes`() = runBlocking {
        val calendar = container.agentStore.create("Calendar", "Manages events.", "Track exams.")
        container.memoryStore.addNote(calendar.id, 1L, "Durable fact.", now = 2)
        model.enqueue(ScriptedModel.Step.Fail(RuntimeException("offline")))

        val result = runBlocking { buildWorker().doWork() }

        assertEquals(ListenableWorker.Result.retry(), result)
        assertEquals(1, container.memoryStore.pendingNotes().size)
    }
}

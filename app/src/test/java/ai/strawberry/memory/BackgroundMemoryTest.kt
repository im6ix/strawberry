package ai.strawberry.memory

import ai.strawberry.AppContainer
import ai.strawberry.AppPrefs
import ai.strawberry.agent.ScriptedModel
import ai.strawberry.schedule.FakeScheduleScheduler
import ai.strawberry.schedule.ScheduleKind
import ai.strawberry.schedule.ScheduleMode
import ai.strawberry.schedule.ScheduleWorkerInput
import ai.strawberry.settings.FakeKeyProvider
import ai.strawberry.store.MemoryScope
import android.Manifest
import android.content.Context
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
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
class BackgroundMemoryTest {

    private lateinit var app: android.app.Application
    private val utc = ZoneId.of("UTC")
    private val fixedInstant = Instant.parse("2026-12-23T09:30:00Z")
    private val clock: Clock = Clock.fixed(fixedInstant, utc)
    private lateinit var container: AppContainer

    @Before
    fun setUp() {
        app = RuntimeEnvironment.getApplication()
        app.deleteDatabase("strawberry.db")
        app.deleteDatabase("strawberry_schedules.db")
        app.getSharedPreferences(AppPrefs.FILE, Context.MODE_PRIVATE).edit().clear().commit()
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
    }

    @Test
    fun `scheduled run injects memory and records passive learning notes for owner agent`() = runBlocking {
        val model = ScriptedModel(
            ScriptedModel.Step.Answer("Exam moved to Friday."),
            ScriptedModel.Step.Answer("""{"notes":["Exam moved to Friday."]}"""),
        )
        container = AppContainer(
            context = app,
            clock = clock,
            zone = utc,
            keyProvider = FakeKeyProvider(),
            schedulerOverride = FakeScheduleScheduler(),
            modelFactory = { _, _ -> model },
        )
        container.secure.saveApiKey("sk-test")
        val calendar = container.agentStore.create("Calendar", "Manages events.", "Track exams.")
        container.memoryStore.remember(MemoryScope.SHARED, null, "Favorite color is red.", now = 1)
        container.memoryStore.remember(MemoryScope.AGENT, calendar.id, "Exams are red.", now = 2)
        val thread = container.chatStore.mainThread(calendar.id)
        val due = fixedInstant.toEpochMilli()
        val schedule = container.scheduleStore.create(
            chatId = thread.id,
            title = "Calendar updates",
            prompt = "Check my calendar for exam changes.",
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

        container.scheduledRunExecutor.execute(ScheduleWorkerInput(schedule.id, schedule.revision, due))

        assertEquals(2, model.requests.size)
        val agentRequest = model.requests[0]
        assertEquals("model-a", agentRequest.model)
        val system = agentRequest.messages.first().content
        assertTrue(system.contains("You are Calendar"))
        assertTrue(system.contains("Favorite color is red."))
        assertTrue(system.contains("Exams are red."))
        val toolNames = (0 until agentRequest.tools.length()).map {
            agentRequest.tools.getJSONObject(it).getJSONObject("function").getString("name")
        }
        assertTrue(toolNames.contains("remember"))
        assertEquals("Check my calendar for exam changes." in system, false)

        val notes = container.memoryStore.pendingNotes()
        assertEquals(listOf("Exam moved to Friday."), notes.map { it.text })
        assertEquals(calendar.id, notes.single().agentId)
        assertEquals(thread.id, notes.single().threadId)
        assertEquals(listOf("Exam moved to Friday."), container.chatStore.messages(thread.id).map { it.content })
        assertTrue(container.approvalStore.forThread(thread.id).isEmpty())
    }
}

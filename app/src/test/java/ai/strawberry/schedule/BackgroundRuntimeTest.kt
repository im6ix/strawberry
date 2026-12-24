package ai.strawberry.schedule

import ai.strawberry.AppContainer
import ai.strawberry.AppPrefs
import ai.strawberry.StrawberryApp
import ai.strawberry.agent.ScriptedModel
import ai.strawberry.approval.ApprovalResult
import ai.strawberry.approval.ApprovalWorkScheduler
import ai.strawberry.calendar.CalendarColors
import ai.strawberry.calendar.FakeCalendarGateway
import ai.strawberry.settings.FakeKeyProvider
import ai.strawberry.store.MemoryScope
import android.Manifest
import android.content.Context
import androidx.work.ListenableWorker
import androidx.work.testing.TestListenableWorkerBuilder
import androidx.work.workDataOf
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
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
class BackgroundRuntimeTest {

    private lateinit var app: StrawberryApp
    private val utc = ZoneId.of("UTC")
    private val fixedInstant = Instant.parse("2026-12-23T09:30:00Z")
    private val clock: Clock = Clock.fixed(fixedInstant, utc)
    private val due = fixedInstant.toEpochMilli()
    private val expectedNext = Instant.parse("2026-12-24T09:00:00Z").toEpochMilli()
    private lateinit var scheduleScheduler: FakeScheduleScheduler
    private lateinit var approvalScheduler: RecordingApprovalScheduler

    private class RecordingApprovalScheduler : ApprovalWorkScheduler {
        val continuations = mutableListOf<Long>()
        override fun enqueueContinuation(approvalId: Long) {
            continuations += approvalId
        }
        override fun scheduleCleanup() = Unit
    }

    @Before
    fun setUp() {
        app = RuntimeEnvironment.getApplication() as StrawberryApp
        app.deleteDatabase("strawberry.db")
        app.deleteDatabase("strawberry_schedules.db")
        app.getSharedPreferences(AppPrefs.FILE, Context.MODE_PRIVATE).edit().clear().commit()
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        scheduleScheduler = FakeScheduleScheduler()
        approvalScheduler = RecordingApprovalScheduler()
    }

    private fun container(
        model: ScriptedModel,
        calendar: FakeCalendarGateway? = null,
    ): AppContainer = AppContainer(
        context = app,
        clock = clock,
        zone = utc,
        keyProvider = FakeKeyProvider(),
        schedulerOverride = scheduleScheduler,
        approvalWorkSchedulerOverride = approvalScheduler,
        modelFactory = { _, _ -> model },
        calendarGatewayOverride = calendar,
    ).also {
        app.container = it
        it.secure.saveApiKey("sk-test")
    }

    private fun scheduleFor(
        container: AppContainer,
        ownerId: Long,
        title: String = "Calendar updates",
        prompt: String = "Check exams and report.",
    ): Schedule {
        val thread = container.chatStore.mainThread(ownerId)
        return container.scheduleStore.create(
            chatId = thread.id,
            title = title,
            prompt = prompt,
            kind = ScheduleKind.RECURRING,
            cron = "0 9 * * *",
            runAt = null,
            timeZone = "UTC",
            mode = ScheduleMode.REPORT,
            modelId = "schedule-model",
            nextRunAt = due,
            baseline = null,
            now = 100L,
        )
    }

    @Test
    fun `scheduled run uses owner identity memory model and can delegate`() = runBlocking {
        val model = ScriptedModel(
            ScriptedModel.Step.Tool(
                "delegate",
                JSONObject().put("agent", "University").put("task", "Check quiz dates"),
                id = "call_delegate",
            ),
            ScriptedModel.Step.Answer("Quiz is Friday."),
            ScriptedModel.Step.Answer("""{"notes":["Quiz is Friday."]}"""),
            ScriptedModel.Step.Answer("University says the quiz is Friday."),
            ScriptedModel.Step.Answer("""{"notes":[]}"""),
        )
        val container = container(model)
        val calendar = container.agentStore.create(
            name = "Calendar",
            description = "Manages events.",
            instructions = "Track exams and report changes.",
            modelId = "owner-model",
        )
        val university = container.agentStore.create("University", "Checks quizzes.", "Watch the portal.")
        container.memoryStore.remember(MemoryScope.SHARED, null, "Favorite color is red.", now = 1)
        container.memoryStore.remember(MemoryScope.AGENT, calendar.id, "Exams are red.", now = 2)
        val schedule = scheduleFor(container, calendar.id)

        container.scheduledRunExecutor.execute(
            ScheduleWorkerInput(schedule.id, schedule.revision, due),
        )

        val first = model.requests.first()
        assertEquals("owner-model", first.model)
        val system = first.messages.first().content
        assertTrue(system.contains("You are Calendar"))
        assertTrue(system.contains("Track exams and report changes."))
        assertTrue(system.contains("Favorite color is red."))
        assertTrue(system.contains("Exams are red."))
        assertTrue(system.contains("delegate tool"))
        assertTrue(first.messages[1].content.contains("Scheduled task: Calendar updates"))

        val threadId = container.chatStore.mainThread(calendar.id).id
        val messages = container.chatStore.messages(threadId)
        assertEquals(listOf("assistant", "assistant", "assistant"), messages.map { it.role })
        assertTrue(messages.none { it.content.contains("Scheduled task:") })
        assertTrue(messages[0].content.startsWith("@University Check quiz dates"))
        assertEquals(calendar.id, messages[0].senderAgentId)
        assertEquals("Quiz is Friday.", messages[1].content)
        assertEquals("University says the quiz is Friday.", messages[2].content)
        assertEquals(calendar.id, messages[2].senderAgentId)
        assertEquals(RunStatus.SUCCEEDED, container.scheduleStore.latestRun(schedule.id)!!.status)
        assertEquals(expectedNext, container.scheduleStore.get(schedule.id)!!.nextRunAt)
        assertEquals(1, scheduleScheduler.enqueuedNext.size)

        val notes = container.memoryStore.pendingNotes()
        assertEquals(listOf("Quiz is Friday."), notes.map { it.text })
        assertEquals(university.id, notes.single().agentId)
        assertEquals(container.chatStore.mainThread(calendar.id).id, notes.single().threadId)
    }

    @Test
    fun `scheduled run parks on a delegated approval and resumes the whole chain from background`() = runBlocking {
        val model = ScriptedModel(
            ScriptedModel.Step.Tool(
                "delegate",
                JSONObject().put("agent", "University").put("task", "Check which exam is next"),
                id = "call_delegate",
            ),
            ScriptedModel.Step.Tool(
                "ask_user",
                JSONObject()
                    .put("question", "Which exam?")
                    .put("options", JSONArray().put("Math")),
                id = "call_ask",
            ),
            ScriptedModel.Step.Answer("Math exam is Friday."),
            ScriptedModel.Step.Answer("""{"notes":[]}"""),
            ScriptedModel.Step.Answer("University says the Math exam is Friday."),
            ScriptedModel.Step.Answer("""{"notes":[]}"""),
        )
        val container = container(model)
        val calendar = container.agentStore.create("Calendar", "Manages events.", "Track exams.")
        val university = container.agentStore.create("University", "Checks quizzes.", "Watch quizzes.")
        val schedule = scheduleFor(container, calendar.id)

        container.scheduledRunExecutor.execute(
            ScheduleWorkerInput(schedule.id, schedule.revision, due),
        )

        val approval = container.approvalStore.pendingForThread(container.chatStore.mainThread(calendar.id).id).single()
        assertEquals(ai.strawberry.store.ApprovalKind.ASK_USER, approval.kind)
        assertEquals("ask_user", approval.toolName)
        assertEquals(university.id, approval.requestingAgentId)
        assertEquals(RunStatus.PARKED, container.scheduleStore.latestRun(schedule.id)!!.status)
        assertEquals(expectedNext, container.scheduleStore.get(schedule.id)!!.nextRunAt)
        val checkpoint = container.approvalStore.activeCheckpoint(approval.id)!!
        val decoded = ai.strawberry.agent.ChainCheckpointCodec.decode(checkpoint.payload)!!
        assertEquals(2, decoded.frames.size)
        assertEquals(schedule.id, decoded.background!!.scheduleId)

        val answer = container.approvalManager.answerAndResume(approval.id, "Math")
        assertTrue(answer is ApprovalResult.Enqueued)
        assertEquals(listOf(approval.id), approvalScheduler.continuations)
        val resumed = container.approvalManager.resumeAnswered(approval.id)
        assertTrue(resumed is ApprovalResult.Completed)
        assertEquals(
            "University says the Math exam is Friday.",
            (resumed as ApprovalResult.Completed).answer,
        )

        val threadId = container.chatStore.mainThread(calendar.id).id
        val messages = container.chatStore.messages(threadId)
        assertEquals(
            listOf("assistant", "approval", "assistant", "assistant"),
            messages.map { it.role },
        )
        assertTrue(messages[0].content.startsWith("@University Check which exam is next"))
        assertEquals(calendar.id, messages[0].senderAgentId)
        assertTrue(messages[1].content.contains("Which exam?"))
        assertEquals("Math exam is Friday.", messages[2].content)
        assertEquals(university.id, messages[2].senderAgentId)
        assertEquals("University says the Math exam is Friday.", messages[3].content)
        assertEquals(calendar.id, messages[3].senderAgentId)
        assertEquals(RunStatus.SUCCEEDED, container.scheduleStore.latestRun(schedule.id)!!.status)
        assertEquals(
            ai.strawberry.store.CheckpointStatus.RESUMED,
            container.approvalStore.checkpointForApproval(approval.id)!!.status,
        )
        assertEquals(expectedNext, container.scheduleStore.get(schedule.id)!!.nextRunAt)
    }

    @Test
    fun `scheduled check can add a color coded calendar event after permission`() = runBlocking {
        val model = ScriptedModel(
            ScriptedModel.Step.Tool(
                "calendar_create_event",
                JSONObject()
                    .put("title", "Math exam")
                    .put("start", "2026-12-24T09:00:00Z")
                    .put("end", "2026-12-24T11:00:00Z")
                    .put("color", "red")
                    .put("colorGroup", "Exams"),
                id = "call_cal",
            ),
            ScriptedModel.Step.Answer("Added the Math exam to your Exams calendar."),
            ScriptedModel.Step.Answer("""{"notes":[]}"""),
        )
        val calendarGateway = FakeCalendarGateway(supportsColors = false)
        val container = container(model, calendarGateway)
        val calendar = container.agentStore.create(
            name = "Calendar",
            description = "Manages events.",
            instructions = "Add important exams to the calendar.",
        )
        container.memoryStore.remember(MemoryScope.AGENT, calendar.id, "Exams are red.", now = 1)
        container.agentStore.grant(calendar.id, "calendar_write")
        val schedule = scheduleFor(container, calendar.id)

        container.scheduledRunExecutor.execute(
            ScheduleWorkerInput(schedule.id, schedule.revision, due),
        )

        assertEquals(RunStatus.SUCCEEDED, container.scheduleStore.latestRun(schedule.id)!!.status)
        val firstSystem = model.requests.first().messages.first().content
        assertTrue(firstSystem.contains("Exams are red."))
        assertEquals(1, calendarGateway.events.size)
        val saved = calendarGateway.events.values.single()
        val exams = calendarGateway.calendars.single { it.displayName == "Exams" }
        assertEquals(exams.id, saved.calendarId)
        assertEquals(CalendarColors.parse("red"), exams.color)
        val toolResult = JSONObject(model.requests[1].messages.last().content)
        assertEquals("color_group_calendar", toolResult.getString("colorMechanism"))
        val threadId = container.chatStore.mainThread(calendar.id).id
        assertEquals(
            "Added the Math exam to your Exams calendar.",
            container.chatStore.messages(threadId).last().content,
        )
        assertTrue(container.approvalStore.pending().isEmpty())
    }

    @Test
    fun `background calendar write approval parks and resumes through the work manager worker`() = runBlocking {
        val model = ScriptedModel(
            ScriptedModel.Step.Tool(
                "calendar_create_event",
                JSONObject()
                    .put("title", "Quiz")
                    .put("start", "2026-12-24T12:00:00Z")
                    .put("end", "2026-12-24T13:00:00Z")
                    .put("color", "green")
                    .put("colorGroup", "Quizzes"),
                id = "call_cal",
            ),
            ScriptedModel.Step.Answer("Added the quiz."),
            ScriptedModel.Step.Answer("""{"notes":[]}"""),
            ScriptedModel.Step.Answer("""{"notes":[]}"""),
        )
        val calendarGateway = FakeCalendarGateway(supportsColors = true)
        val container = container(model, calendarGateway)
        val calendar = container.agentStore.create("Calendar", "Manages events.", "Add events.")
        val schedule = scheduleFor(container, calendar.id)

        container.scheduledRunExecutor.execute(
            ScheduleWorkerInput(schedule.id, schedule.revision, due),
        )

        val threadId = container.chatStore.mainThread(calendar.id).id
        val approval = container.approvalStore.pendingForThread(threadId).single()
        assertEquals("calendar_write", approval.capability)
        assertTrue(calendarGateway.events.isEmpty())
        assertEquals(RunStatus.PARKED, container.scheduleStore.latestRun(schedule.id)!!.status)

        val answer = container.approvalManager.answerAndResume(approval.id, "Allow once")
        assertTrue(answer is ApprovalResult.Enqueued)
        val worker = TestListenableWorkerBuilder.from(app, ai.strawberry.approval.ApprovalContinuationWorker::class.java)
            .setWorkerFactory(container.workerFactory)
            .setInputData(
                workDataOf(ai.strawberry.approval.ApprovalContinuationWorker.KEY_APPROVAL_ID to approval.id),
            )
            .build()
        assertEquals(ListenableWorker.Result.success(), worker.doWork())

        assertEquals(1, calendarGateway.events.size)
        assertEquals(CalendarColors.parse("green"), calendarGateway.events.values.single().eventColor)
        assertEquals(RunStatus.SUCCEEDED, container.scheduleStore.latestRun(schedule.id)!!.status)
        assertEquals("Added the quiz.", container.chatStore.messages(threadId).last().content)
        assertFalse(container.chatStore.messages(threadId).any { it.role == "user" })
        assertNotNull(container.approvalStore.checkpointForApproval(approval.id))
    }
}

package ai.strawberry

import ai.strawberry.agent.ScriptedModel
import ai.strawberry.schedule.FakeScheduleScheduler
import ai.strawberry.schedule.ScheduleKind
import ai.strawberry.schedule.ScheduleMode
import ai.strawberry.settings.FakeKeyProvider
import ai.strawberry.store.Approval
import ai.strawberry.store.ApprovalKind
import ai.strawberry.store.ApprovalStatus
import ai.strawberry.store.CheckpointStatus
import android.Manifest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AppContainerTest {

    private lateinit var scheduler: FakeScheduleScheduler
    private lateinit var container: AppContainer

    @Before
    fun setUp() {
        val app = RuntimeEnvironment.getApplication()
        app.deleteDatabase("strawberry_schedules.db")
        scheduler = FakeScheduleScheduler()
        container = AppContainer(
            context = app,
            keyProvider = FakeKeyProvider(),
            schedulerOverride = scheduler,
            modelFactory = { _, _ -> ScriptedModel() },
        )
    }

    @Test
    fun `clearSchedules clears store and cancels all scheduler work`() {
        val app = RuntimeEnvironment.getApplication()
        org.robolectric.Shadows.shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        container.notifier.notify(1L, null, "Uni", "Update", 11)
        assertEquals(
            1,
            org.robolectric.Shadows.shadowOf(app.getSystemService(android.app.NotificationManager::class.java))
                .allNotifications.size,
        )
        container.scheduleStore.create(
            chatId = 1L,
            title = "Uni",
            prompt = "Check uni",
            kind = ScheduleKind.RECURRING,
            cron = "0 9 * * *",
            runAt = null,
            timeZone = "UTC",
            mode = ScheduleMode.REPORT,
            modelId = "model-a",
            nextRunAt = 1000L,
            baseline = null,
            now = 100L,
        )
        assertTrue(container.scheduleStore.list().isNotEmpty())

        container.clearSchedules()

        assertTrue(container.scheduleStore.list().isEmpty())
        assertEquals(1, scheduler.cancelAllCount)
        assertTrue(
            org.robolectric.Shadows.shadowOf(app.getSystemService(android.app.NotificationManager::class.java))
                .allNotifications.isEmpty(),
        )
    }

    @Test
    fun `foreground schedule tools are the five management tools`() {
        assertEquals(
            setOf(
                "schedule_create",
                "schedule_list",
                "schedule_update",
                "schedule_pause",
                "schedule_cancel",
            ),
            container.foregroundScheduleTools().map { it.name }.toSet(),
        )
    }

    @Test
    fun `deleteAgent cancels owned schedules and refuses Strawberry`() {
        val agents = container.agentStore
        val strawberry = agents.strawberry()
        val calendar = agents.create("Calendar", "Events.", "Track exams.")
        val study = agents.create("Study", "Quizzes.", "Track quizzes.")
        val main = container.chatStore.mainThread(calendar.id)
        val strawberrySchedule = container.scheduleStore.create(
            chatId = container.chatStore.mainThread(strawberry.id).id,
            title = "Strawberry job",
            prompt = "Check",
            kind = ScheduleKind.RECURRING,
            cron = "0 9 * * *",
            runAt = null,
            timeZone = "UTC",
            mode = ScheduleMode.REPORT,
            modelId = "model-a",
            nextRunAt = 1000L,
            baseline = null,
            now = 100L,
            agentId = strawberry.id,
            threadId = container.chatStore.mainThread(strawberry.id).id,
        )
        val calendarSchedule = container.scheduleStore.create(
            chatId = main.id,
            title = "Calendar job",
            prompt = "Check schedule",
            kind = ScheduleKind.RECURRING,
            cron = "0 9 * * *",
            runAt = null,
            timeZone = "UTC",
            mode = ScheduleMode.REPORT,
            modelId = "model-a",
            nextRunAt = 1000L,
            baseline = null,
            now = 100L,
            agentId = calendar.id,
            threadId = main.id,
        )
        val studySchedule = container.scheduleStore.create(
            chatId = container.chatStore.mainThread(study.id).id,
            title = "Study job",
            prompt = "Check study",
            kind = ScheduleKind.RECURRING,
            cron = "0 9 * * *",
            runAt = null,
            timeZone = "UTC",
            mode = ScheduleMode.REPORT,
            modelId = "model-a",
            nextRunAt = 1000L,
            baseline = null,
            now = 100L,
            agentId = study.id,
            threadId = container.chatStore.mainThread(study.id).id,
        )

        assertFalse(container.deleteAgent(strawberry.id))
        assertNotNull(agents.get(strawberry.id))
        assertNotNull(container.scheduleStore.get(strawberrySchedule.id))

        assertTrue(container.deleteAgent(calendar.id))
        assertNull(agents.get(calendar.id))
        assertNull(container.scheduleStore.get(calendarSchedule.id))
        assertTrue(calendarSchedule.id in scheduler.cancelled)
        assertNotNull(container.scheduleStore.get(strawberrySchedule.id))
        assertNotNull(container.scheduleStore.get(studySchedule.id))
        assertFalse(container.deleteAgent(999_999L))
    }

    @Test
    fun `deleteAgent cancels pending approvals requested by it but preserves completed answers`() {
        val agents = container.agentStore
        val calendar = agents.create("Calendar", "Events.", "Track exams.")
        val study = agents.create("Study", "Quizzes.", "Track quizzes.")
        val studyMain = container.chatStore.mainThread(study.id)
        fun approval(question: String): Approval = container.approvalStore.createPending(
            threadId = studyMain.id,
            requestingAgentId = calendar.id,
            kind = ApprovalKind.ASK_USER,
            capability = null,
            toolName = "ask_user",
            toolCallId = "call",
            question = question,
            options = listOf("Yes"),
            expiresAt = 100_000L,
            now = 100L,
        ) { "{}" }
        val pending = approval("Pending?")
        val completed = approval("Completed?")
        container.approvalStore.answer(completed.id, "Yes", now = 200L)
        container.approvalStore.markCheckpoint(completed.id, CheckpointStatus.RESUMED)

        assertTrue(container.deleteAgent(calendar.id))

        assertEquals(ApprovalStatus.CANCELLED, container.approvalStore.get(pending.id)!!.status)
        val kept = container.approvalStore.get(completed.id)!!
        assertEquals(ApprovalStatus.ANSWERED, kept.status)
        assertEquals("Yes", kept.answer)
    }

    @Test
    fun `deleteAgent preserves expired approvals with active checkpoints`() {
        val agents = container.agentStore
        val calendar = agents.create("Calendar", "Events.", "Track exams.")
        val study = agents.create("Study", "Quizzes.", "Track quizzes.")
        val studyMain = container.chatStore.mainThread(study.id)
        val expired = container.approvalStore.createPending(
            threadId = studyMain.id,
            requestingAgentId = calendar.id,
            kind = ApprovalKind.ASK_USER,
            capability = null,
            toolName = "ask_user",
            toolCallId = "call",
            question = "Expired?",
            options = listOf("Yes"),
            expiresAt = 100_000L,
            now = 100L,
        ) { "{}" }
        container.chatStore.writableDatabase.execSQL(
            "UPDATE approvals SET status = ? WHERE id = ?",
            arrayOf<Any>(ApprovalStatus.EXPIRED.db(), expired.id),
        )

        assertTrue(container.deleteAgent(calendar.id))

        val kept = container.approvalStore.get(expired.id)!!
        assertEquals(ApprovalStatus.EXPIRED, kept.status)
        assertNull(kept.answer)
        assertEquals(
            CheckpointStatus.ACTIVE,
            container.approvalStore.checkpointForApproval(expired.id)!!.status,
        )
    }
}

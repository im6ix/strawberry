package ai.strawberry.approval

import ai.strawberry.AppContainer
import ai.strawberry.StrawberryApp
import ai.strawberry.agent.PageCache
import ai.strawberry.agent.RunContext
import ai.strawberry.agent.RunInfo
import ai.strawberry.agent.ScriptedModel
import ai.strawberry.agent.SentMessage
import ai.strawberry.schedule.FakeScheduleScheduler
import ai.strawberry.schedule.RunStatus
import ai.strawberry.schedule.ScheduleKind
import ai.strawberry.schedule.ScheduleMode
import ai.strawberry.schedule.ScheduleWorkerInput
import ai.strawberry.settings.FakeKeyProvider
import ai.strawberry.store.ApprovalKind
import ai.strawberry.store.ApprovalStatus
import ai.strawberry.store.CheckpointStatus
import android.Manifest
import android.content.Context
import androidx.work.ListenableWorker
import androidx.work.testing.TestListenableWorkerBuilder
import androidx.work.workDataOf
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertFalse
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
class ApprovalBackgroundTest {

    private lateinit var app: StrawberryApp
    private lateinit var container: AppContainer
    private lateinit var scheduleScheduler: FakeScheduleScheduler
    private lateinit var approvalScheduler: FakeApprovalScheduler
    private lateinit var model: ScriptedModel
    private val utc = ZoneId.of("UTC")
    private val fixedInstant = Instant.parse("2026-12-23T09:30:00Z")
    private val clock: Clock = Clock.fixed(fixedInstant, utc)
    private val due = fixedInstant.toEpochMilli()
    private val expectedNext = Instant.parse("2026-12-24T09:00:00Z").toEpochMilli()
    private var chatId = 0L

    private class FakeApprovalScheduler : ApprovalWorkScheduler {
        val continuations = mutableListOf<Long>()
        var cleanupCount = 0
        override fun enqueueContinuation(approvalId: Long) {
            continuations += approvalId
        }
        override fun scheduleCleanup() {
            cleanupCount++
        }
    }

    @Before
    fun setUp() {
        app = RuntimeEnvironment.getApplication() as StrawberryApp
        app.deleteDatabase("strawberry.db")
        app.deleteDatabase("strawberry_schedules.db")
        app.getSharedPreferences("strawberry", Context.MODE_PRIVATE).edit().clear().commit()
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        scheduleScheduler = FakeScheduleScheduler()
        approvalScheduler = FakeApprovalScheduler()
        model = ScriptedModel()
        container = AppContainer(
            context = app,
            clock = clock,
            zone = utc,
            keyProvider = FakeKeyProvider(),
            schedulerOverride = scheduleScheduler,
            approvalWorkSchedulerOverride = approvalScheduler,
            modelFactory = { _, _ -> model },
        )
        app.container = container
        container.secure.saveApiKey("sk-test")
        chatId = container.chatStore.newChat()
    }

    private fun makeSchedule(mode: ScheduleMode = ScheduleMode.REPORT) = container.scheduleStore.create(
        chatId = chatId,
        title = "Uni updates",
        prompt = "Check the university portal.",
        kind = ScheduleKind.RECURRING,
        cron = "0 9 * * *",
        runAt = null,
        timeZone = "UTC",
        mode = mode,
        modelId = "model-a",
        nextRunAt = due,
        baseline = null,
        now = 100L,
    )

    private fun parkScheduleRun(): Pair<Long, Long> {
        model.enqueue(
            ScriptedModel.Step.Tool(
                "ask_user",
                JSONObject()
                    .put("question", "Should I report a change?")
                    .put("options", JSONArray().put("Yes").put("No")),
                id = "call_1",
            ),
        )
        val schedule = makeSchedule()
        runBlocking {
            container.scheduledRunExecutor.execute(
                ScheduleWorkerInput(schedule.id, schedule.revision, due),
            )
        }
        val approval = container.approvalStore.pendingForThread(chatId).single()
        return schedule.id to approval.id
    }

    private fun blockingResumeManager(
        started: CompletableDeferred<Unit>,
        gate: CompletableDeferred<Unit>,
    ) = ApprovalManager(
        approvals = container.approvalStore,
        agents = container.agentStore,
        chatStore = container.chatStore,
        scheduleStore = container.scheduleStore,
        notifier = container.notifier,
        presence = ai.strawberry.notify.AppPresence(),
        chatEvents = ai.strawberry.store.ChatEvents(),
        scheduler = approvalScheduler,
        clock = clock,
        backgroundResume = { _, _, _, _ ->
            started.complete(Unit)
            gate.await()
            BackgroundResumeResult.Answer(listOf(SentMessage(0L, "never delivered")))
        },
    )

    @Test
    fun `background scheduled run parks advances next run and answer enqueues continuation`() {
        val (scheduleId, approvalId) = parkScheduleRun()

        val approval = container.approvalStore.get(approvalId)!!
        assertEquals(ApprovalKind.ASK_USER, approval.kind)
        assertEquals(ApprovalStatus.PENDING, approval.status)
        val schedule = container.scheduleStore.get(scheduleId)!!
        assertEquals(expectedNext, schedule.nextRunAt)
        assertEquals(1, scheduleScheduler.enqueuedNext.size)
        assertEquals(RunStatus.PARKED, container.scheduleStore.latestRun(scheduleId)!!.status)
        val messages = container.chatStore.messages(chatId)
        assertEquals(listOf("approval"), messages.map { it.role })
        assertTrue(container.chatStore.summaries().isNotEmpty() || container.chatStore.thread(chatId) != null)
        assertEquals(
            CheckpointStatus.ACTIVE,
            container.approvalStore.activeCheckpoint(approvalId)!!.status,
        )
        // Notification posted and still present while unanswered.
        assertEquals(1, shadowOf(app.getSystemService(android.app.NotificationManager::class.java)).allNotifications.size)

        model.enqueue(ScriptedModel.Step.Answer("Portal changed: quiz moved."))
        val answer = runBlocking {
            container.approvalManager.answerAndResume(approvalId, "Yes")
        }
        assertTrue(answer is ApprovalResult.Enqueued)
        assertEquals(listOf(approvalId), approvalScheduler.continuations)
        assertEquals(ApprovalStatus.ANSWERED, container.approvalStore.get(approvalId)!!.status)
        // Notification cleared as soon as the card is answered.
        assertTrue(shadowOf(app.getSystemService(android.app.NotificationManager::class.java)).allNotifications.isEmpty())

        val resumed = runBlocking {
            container.approvalManager.resumeAnswered(approvalId)
        }
        assertTrue(resumed is ApprovalResult.Completed)
        assertEquals("Portal changed: quiz moved.", (resumed as ApprovalResult.Completed).answer)
        val delivered = container.chatStore.messages(chatId).last()
        assertEquals("assistant", delivered.role)
        assertEquals("Portal changed: quiz moved.", delivered.content)
        val run = container.scheduleStore.getRun(container.scheduleStore.latestRun(scheduleId)!!.id)!!
        assertEquals(RunStatus.SUCCEEDED, run.status)
        assertEquals(CheckpointStatus.RESUMED, container.approvalStore.checkpointForApproval(approvalId)!!.status)
        assertEquals(expectedNext, container.scheduleStore.get(scheduleId)!!.nextRunAt)
    }


    @Test
    fun `background progress before park survives and resume does not duplicate it`() {
        model.enqueue(
            ScriptedModel.Step.Tool(
                "send_message",
                JSONObject().put("text", "checking first"),
                id = "msg_1",
            ),
        )
        model.enqueue(
            ScriptedModel.Step.Tool(
                "ask_user",
                JSONObject()
                    .put("question", "Should I report a change?")
                    .put("options", JSONArray().put("Yes").put("No")),
                id = "call_1",
            ),
        )
        val schedule = makeSchedule()
        runBlocking {
            container.scheduledRunExecutor.execute(
                ScheduleWorkerInput(schedule.id, schedule.revision, due),
            )
        }
        val approval = container.approvalStore.pendingForThread(chatId).single()
        val parked = container.chatStore.messages(chatId)
        assertEquals(listOf("assistant", "approval"), parked.map { it.role })
        assertEquals("checking first", parked[0].content)

        model.enqueue(ScriptedModel.Step.Answer("Portal changed."))
        runBlocking { container.approvalManager.answerAndResume(approval.id, "Yes") }
        val resumed = runBlocking { container.approvalManager.resumeAnswered(approval.id) }

        assertTrue(resumed is ApprovalResult.Completed)
        val messages = container.chatStore.messages(chatId)
        assertEquals(listOf("assistant", "approval", "assistant"), messages.map { it.role })
        assertEquals(
            listOf("checking first", "Portal changed."),
            messages.filter { it.role == "assistant" }.map { it.content },
        )
    }

    @Test
    fun `resumed background notification attributes last delegated message to its sender`() {
        val (_, approvalId) = parkScheduleRun()
        val delegate = container.agentStore.create("Calendar", "Manages events.", "Check exams.")
        val answered = runBlocking { container.approvalManager.answerAndResume(approvalId, "Yes") }
        assertTrue(answered is ApprovalResult.Enqueued)
        val manager = ApprovalManager(
            approvals = container.approvalStore,
            agents = container.agentStore,
            chatStore = container.chatStore,
            scheduleStore = container.scheduleStore,
            notifier = container.notifier,
            presence = ai.strawberry.notify.AppPresence(),
            chatEvents = ai.strawberry.store.ChatEvents(),
            scheduler = approvalScheduler,
            clock = clock,
            backgroundResume = { _, _, _, _ ->
                BackgroundResumeResult.Answer(listOf(SentMessage(delegate.id, "Delegate final.")))
            },
        )

        val resumed = runBlocking { manager.resumeAnswered(approvalId) }

        assertTrue(resumed is ApprovalResult.Completed)
        val posted = shadowOf(app.getSystemService(android.app.NotificationManager::class.java))
            .allNotifications.single()
        assertEquals("Calendar", posted.extras.getString(android.app.Notification.EXTRA_TITLE))
        assertEquals(
            "Delegate final.",
            posted.extras.getCharSequence(android.app.Notification.EXTRA_TEXT).toString(),
        )
    }

    @Test
    fun `cancelling a background continuation cancels checkpoint and parked run`() {
        val (scheduleId, approvalId) = parkScheduleRun()
        val answered = container.approvalStore.answer(approvalId, "Yes", fixedInstant.toEpochMilli())
        assertTrue(answered is ai.strawberry.store.ApprovalAnswerOutcome.Answered)
        val started = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        val manager = ApprovalManager(
            approvals = container.approvalStore,
            agents = container.agentStore,
            chatStore = container.chatStore,
            scheduleStore = container.scheduleStore,
            notifier = container.notifier,
            presence = ai.strawberry.notify.AppPresence(),
            chatEvents = ai.strawberry.store.ChatEvents(),
            scheduler = approvalScheduler,
            clock = clock,
            backgroundResume = { _, _, _, _ ->
                started.complete(Unit)
                gate.await()
                ai.strawberry.approval.BackgroundResumeResult.Answer(listOf(SentMessage(0L, "never delivered")))
            },
        )

        runBlocking {
            val job = launch { manager.resumeAnswered(approvalId) }
            started.await()
            job.cancelAndJoin()
        }

        assertEquals(
            CheckpointStatus.CANCELLED,
            container.approvalStore.checkpointForApproval(approvalId)!!.status,
        )
        assertEquals(RunStatus.CANCELLED, container.scheduleStore.getRun(container.scheduleStore.latestRun(scheduleId)!!.id)!!.status)
        assertTrue(container.chatStore.messages(chatId).none { it.role == "assistant" })
    }

    @Test
    fun `deleting a thread during in-flight background resume cancels parked run`() {
        val (scheduleId, approvalId) = parkScheduleRun()
        val answered = container.approvalStore.answer(approvalId, "Yes", fixedInstant.toEpochMilli())
        assertTrue(answered is ai.strawberry.store.ApprovalAnswerOutcome.Answered)
        val started = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        val manager = blockingResumeManager(started, gate)

        val outcome = runBlocking {
            var result: ApprovalResult? = null
            val job = launch { result = manager.resumeAnswered(approvalId) }
            started.await()
            assertEquals(
                CheckpointStatus.RESUMED,
                container.approvalStore.checkpointForApproval(approvalId)!!.status,
            )
            container.approvalManager.deleteThread(chatId)
            assertEquals(RunStatus.CANCELLED, container.scheduleStore.latestRun(scheduleId)!!.status)
            gate.complete(Unit)
            job.join()
            result
        }

        assertTrue(outcome is ApprovalResult.Dropped || outcome is ApprovalResult.Cancelled)
        assertEquals(RunStatus.CANCELLED, container.scheduleStore.latestRun(scheduleId)!!.status)
        assertTrue(container.chatStore.messages(chatId).isEmpty())
        assertTrue(shadowOf(app.getSystemService(android.app.NotificationManager::class.java)).allNotifications.isEmpty())
    }

    @Test
    fun `deleting an answered card during in-flight background resume cancels parked run`() {
        val (scheduleId, approvalId) = parkScheduleRun()
        val answered = container.approvalStore.answer(approvalId, "Yes", fixedInstant.toEpochMilli())
        assertTrue(answered is ai.strawberry.store.ApprovalAnswerOutcome.Answered)
        val started = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        val manager = blockingResumeManager(started, gate)

        val outcome = runBlocking {
            var result: ApprovalResult? = null
            val job = launch { result = manager.resumeAnswered(approvalId) }
            started.await()
            val removed = container.chatStore.deleteMessageAt(chatId, 0)
            container.approvalManager.onApprovalCardsRemoved(removed, "message deleted")
            assertEquals(listOf(approvalId), removed)
            assertEquals(RunStatus.CANCELLED, container.scheduleStore.latestRun(scheduleId)!!.status)
            gate.complete(Unit)
            job.join()
            result
        }

        assertTrue(outcome is ApprovalResult.Dropped || outcome is ApprovalResult.Cancelled)
        assertEquals(ApprovalStatus.CANCELLED, container.approvalStore.get(approvalId)!!.status)
        assertEquals(
            CheckpointStatus.CANCELLED,
            container.approvalStore.checkpointForApproval(approvalId)!!.status,
        )
        assertEquals(RunStatus.CANCELLED, container.scheduleStore.latestRun(scheduleId)!!.status)
        assertTrue(container.chatStore.messages(chatId).none { it.role == "assistant" })
        assertTrue(shadowOf(app.getSystemService(android.app.NotificationManager::class.java)).allNotifications.isEmpty())
    }

    @Test
    fun `restart re-enqueues answered active background checkpoint and resumes it`() {
        val (scheduleId, approvalId) = parkScheduleRun()
        val answered = container.approvalStore.answer(approvalId, "Yes", fixedInstant.toEpochMilli())
        assertTrue(answered is ai.strawberry.store.ApprovalAnswerOutcome.Answered)
        assertEquals(
            CheckpointStatus.ACTIVE,
            container.approvalStore.checkpointForApproval(approvalId)!!.status,
        )

        model.enqueue(ScriptedModel.Step.Answer("Resumed after restart."))
        val restarted = AppContainer(
            context = app,
            clock = clock,
            zone = utc,
            keyProvider = FakeKeyProvider(),
            schedulerOverride = scheduleScheduler,
            approvalWorkSchedulerOverride = approvalScheduler,
            modelFactory = { _, _ -> model },
        )

        assertTrue(approvalId in approvalScheduler.continuations)
        assertEquals(
            CheckpointStatus.ACTIVE,
            restarted.approvalStore.checkpointForApproval(approvalId)!!.status,
        )
        assertEquals(RunStatus.PARKED, restarted.scheduleStore.latestRun(scheduleId)!!.status)

        val worker = TestListenableWorkerBuilder.from(app, ApprovalContinuationWorker::class.java)
            .setWorkerFactory(restarted.workerFactory)
            .setInputData(
                workDataOf(ApprovalContinuationWorker.KEY_APPROVAL_ID to approvalId),
            )
            .build()
        val result = runBlocking { worker.doWork() }

        assertEquals(ListenableWorker.Result.success(), result)
        assertEquals("Resumed after restart.", container.chatStore.messages(chatId).last().content)
        assertEquals(RunStatus.SUCCEEDED, restarted.scheduleStore.latestRun(scheduleId)!!.status)
        assertEquals(
            CheckpointStatus.RESUMED,
            restarted.approvalStore.checkpointForApproval(approvalId)!!.status,
        )
    }

    @Test
    fun `restart cancels stale resumed background checkpoint and parked run`() {
        val (scheduleId, approvalId) = parkScheduleRun()
        val answered = container.approvalStore.answer(approvalId, "Yes", fixedInstant.toEpochMilli())
        assertTrue(answered is ai.strawberry.store.ApprovalAnswerOutcome.Answered)
        assertTrue(container.approvalStore.claimActiveCheckpoint(approvalId))
        assertEquals(
            CheckpointStatus.RESUMED,
            container.approvalStore.checkpointForApproval(approvalId)!!.status,
        )

        val restarted = AppContainer(
            context = app,
            clock = clock,
            zone = utc,
            keyProvider = FakeKeyProvider(),
            schedulerOverride = scheduleScheduler,
            approvalWorkSchedulerOverride = approvalScheduler,
            modelFactory = { _, _ -> model },
        )

        val run = restarted.scheduleStore.latestRun(scheduleId)!!
        assertEquals(RunStatus.CANCELLED, run.status)
        assertEquals("interrupted", run.error)
        assertEquals(
            CheckpointStatus.CANCELLED,
            restarted.approvalStore.checkpointForApproval(approvalId)!!.status,
        )
    }

    @Test
    fun `worker retry drops stale resumed checkpoint and cancels parked run`() {
        val (scheduleId, approvalId) = parkScheduleRun()
        val answered = container.approvalStore.answer(approvalId, "Yes", fixedInstant.toEpochMilli())
        assertTrue(answered is ai.strawberry.store.ApprovalAnswerOutcome.Answered)
        assertTrue(container.approvalStore.claimActiveCheckpoint(approvalId))

        val result = runBlocking { container.approvalManager.resumeAnswered(approvalId) }

        assertTrue(result is ApprovalResult.Dropped)
        val run = container.scheduleStore.latestRun(scheduleId)!!
        assertEquals(RunStatus.CANCELLED, run.status)
        assertEquals("interrupted", run.error)
        assertEquals(
            CheckpointStatus.CANCELLED,
            container.approvalStore.checkpointForApproval(approvalId)!!.status,
        )
    }

    @Test
    fun `deleting an approval card cancels its parked background run and notification`() {
        val (scheduleId, approvalId) = parkScheduleRun()
        assertEquals(1, shadowOf(app.getSystemService(android.app.NotificationManager::class.java)).allNotifications.size)

        val removed = container.chatStore.deleteMessageAt(chatId, 0)
        container.approvalManager.onApprovalCardsRemoved(removed, "message deleted")

        assertEquals(listOf(approvalId), removed)
        assertEquals(ApprovalStatus.CANCELLED, container.approvalStore.get(approvalId)!!.status)
        assertNotNull(container.approvalStore.get(approvalId)!!.answeredAt)
        assertEquals(
            CheckpointStatus.CANCELLED,
            container.approvalStore.checkpointForApproval(approvalId)!!.status,
        )
        assertEquals(RunStatus.CANCELLED, container.scheduleStore.latestRun(scheduleId)!!.status)
        assertTrue(shadowOf(app.getSystemService(android.app.NotificationManager::class.java)).allNotifications.isEmpty())
    }

    @Test
    fun `deleting an approval card while background continuation waits does not resume`() {
        val (scheduleId, approvalId) = parkScheduleRun()
        model.enqueue(ScriptedModel.Step.Answer("Should not be delivered."))
        container.presence.setForeground(true)
        val started = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        val callsBefore = model.requests.size

        val result = runBlocking {
            var outcome: ApprovalResult? = null
            val job = launch {
                outcome = container.approvalManager.answerAndResume(
                    approvalId = approvalId,
                    option = "Yes",
                    beforeResume = {
                        started.complete(Unit)
                        gate.await()
                    },
                )
            }
            started.await()
            val removed = container.chatStore.deleteMessageAt(chatId, 0)
            container.approvalManager.onApprovalCardsRemoved(removed, "message deleted")
            gate.complete(Unit)
            job.join()
            outcome
        }

        assertTrue(result is ApprovalResult.Cancelled || result is ApprovalResult.Dropped)
        assertEquals(callsBefore, model.requests.size)
        assertEquals(RunStatus.CANCELLED, container.scheduleStore.latestRun(scheduleId)!!.status)
        assertEquals(
            CheckpointStatus.CANCELLED,
            container.approvalStore.checkpointForApproval(approvalId)!!.status,
        )
        assertTrue(container.chatStore.messages(chatId).none { it.role == "assistant" })
        assertTrue(shadowOf(app.getSystemService(android.app.NotificationManager::class.java)).allNotifications.isEmpty())
    }

    @Test
    fun `pausing a schedule while background continuation waits does not resume`() {
        val (scheduleId, approvalId) = parkScheduleRun()
        model.enqueue(ScriptedModel.Step.Answer("Should not be delivered."))
        container.presence.setForeground(true)
        val started = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        val callsBefore = model.requests.size
        val pause = container.foregroundScheduleTools().single { it.name == "schedule_pause" }

        val result = runBlocking {
            var outcome: ApprovalResult? = null
            val job = launch {
                outcome = container.approvalManager.answerAndResume(
                    approvalId = approvalId,
                    option = "Yes",
                    beforeResume = {
                        started.complete(Unit)
                        gate.await()
                    },
                )
            }
            started.await()
            val paused = pause.execute(
                JSONObject().put("id", scheduleId),
                RunContext(PageCache(), {}, RunInfo(chatId = chatId)),
            )
            assertTrue(paused.ok)
            gate.complete(Unit)
            job.join()
            outcome
        }

        assertTrue(result is ApprovalResult.Cancelled || result is ApprovalResult.Dropped)
        assertEquals(callsBefore, model.requests.size)
        assertEquals(RunStatus.CANCELLED, container.scheduleStore.latestRun(scheduleId)!!.status)
        assertEquals(
            CheckpointStatus.CANCELLED,
            container.approvalStore.checkpointForApproval(approvalId)!!.status,
        )
        assertTrue(container.chatStore.messages(chatId).none { it.role == "assistant" })
        assertTrue(shadowOf(app.getSystemService(android.app.NotificationManager::class.java)).allNotifications.isEmpty())
    }

    @Test
    fun `deleting a thread while background continuation waits does not resume`() {
        val (scheduleId, approvalId) = parkScheduleRun()
        model.enqueue(ScriptedModel.Step.Answer("Should not be delivered."))
        container.presence.setForeground(true)
        val started = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        val callsBefore = model.requests.size

        val result = runBlocking {
            var outcome: ApprovalResult? = null
            val job = launch {
                outcome = container.approvalManager.answerAndResume(
                    approvalId = approvalId,
                    option = "Yes",
                    beforeResume = {
                        started.complete(Unit)
                        gate.await()
                    },
                )
            }
            started.await()
            container.approvalManager.deleteThread(chatId)
            gate.complete(Unit)
            job.join()
            outcome
        }

        assertTrue(result is ApprovalResult.Cancelled || result is ApprovalResult.Dropped)
        assertEquals(callsBefore, model.requests.size)
        assertEquals(RunStatus.CANCELLED, container.scheduleStore.latestRun(scheduleId)!!.status)
        assertTrue(shadowOf(app.getSystemService(android.app.NotificationManager::class.java)).allNotifications.isEmpty())
    }

    @Test
    fun `deleting an answered card does not cancel the run reparked on a newer approval`() {
        val (scheduleId, firstApprovalId) = parkScheduleRun()
        model.enqueue(
            ScriptedModel.Step.Tool(
                "ask_user",
                JSONObject()
                    .put("question", "Confirm the second step?")
                    .put("options", JSONArray().put("Yes")),
                id = "call_2",
            ),
        )
        model.enqueue(ScriptedModel.Step.Answer("Finished after the second approval."))

        val firstAnswer = runBlocking {
            container.approvalManager.answerAndResume(firstApprovalId, "Yes")
        }
        assertTrue(firstAnswer is ApprovalResult.Enqueued)
        val resumedFirst = runBlocking {
            container.approvalManager.resumeAnswered(firstApprovalId)
        }
        assertTrue(resumedFirst is ApprovalResult.ParkedAgain)
        val secondApprovalId = (resumedFirst as ApprovalResult.ParkedAgain).newApprovalId
        assertEquals(
            CheckpointStatus.RESUMED,
            container.approvalStore.checkpointForApproval(firstApprovalId)!!.status,
        )
        assertEquals(
            CheckpointStatus.ACTIVE,
            container.approvalStore.checkpointForApproval(secondApprovalId)!!.status,
        )
        assertEquals(RunStatus.PARKED, container.scheduleStore.latestRun(scheduleId)!!.status)

        val removed = container.chatStore.deleteMessageAt(chatId, 0)
        container.approvalManager.onApprovalCardsRemoved(removed, "message deleted")
        // Defensive: passing the historical card id directly must not cancel the newer parked run.
        container.approvalManager.onApprovalCardsRemoved(listOf(firstApprovalId), "message deleted")

        assertEquals(RunStatus.PARKED, container.scheduleStore.latestRun(scheduleId)!!.status)
        assertEquals(ApprovalStatus.PENDING, container.approvalStore.get(secondApprovalId)!!.status)
        assertEquals(
            CheckpointStatus.ACTIVE,
            container.approvalStore.checkpointForApproval(secondApprovalId)!!.status,
        )

        val secondAnswer = runBlocking {
            container.approvalManager.answerAndResume(secondApprovalId, "Yes")
        }
        assertTrue(secondAnswer is ApprovalResult.Enqueued)
        val resumedSecond = runBlocking {
            container.approvalManager.resumeAnswered(secondApprovalId)
        }
        assertTrue(resumedSecond is ApprovalResult.Completed)
        assertEquals(
            "Finished after the second approval.",
            (resumedSecond as ApprovalResult.Completed).answer,
        )
        assertEquals(RunStatus.SUCCEEDED, container.scheduleStore.latestRun(scheduleId)!!.status)
    }

    @Test
    fun `failed schedule update keeps parked run approval checkpoint and notification`() {
        val (scheduleId, approvalId) = parkScheduleRun()
        val before = container.scheduleStore.get(scheduleId)!!
        scheduleScheduler.onReplace = { candidate ->
            if (candidate.revision == before.revision + 1) {
                throw IllegalStateException("scheduler unavailable")
            }
        }
        val update = container.foregroundScheduleTools().single { it.name == "schedule_update" }

        val result = runBlocking {
            update.execute(
                JSONObject().put("id", scheduleId).put("cron", "0 10 * * *"),
                RunContext(PageCache(), {}, RunInfo(chatId = chatId)),
            )
        }

        assertFalse(result.ok)
        assertTrue(result.toString().contains("scheduler unavailable"))
        assertEquals(before, container.scheduleStore.get(scheduleId))
        assertEquals(RunStatus.PARKED, container.scheduleStore.latestRun(scheduleId)!!.status)
        assertEquals(ApprovalStatus.PENDING, container.approvalStore.get(approvalId)!!.status)
        assertEquals(
            CheckpointStatus.ACTIVE,
            container.approvalStore.checkpointForApproval(approvalId)!!.status,
        )
        assertEquals(1, shadowOf(app.getSystemService(android.app.NotificationManager::class.java)).allNotifications.size)
    }

    @Test
    fun `pausing a schedule cancels its parked approval card notification and run`() {
        val (scheduleId, approvalId) = parkScheduleRun()
        assertEquals(1, shadowOf(app.getSystemService(android.app.NotificationManager::class.java)).allNotifications.size)

        val pause = container.foregroundScheduleTools().single { it.name == "schedule_pause" }
        val result = runBlocking {
            pause.execute(
                JSONObject().put("id", scheduleId),
                RunContext(PageCache(), {}, RunInfo(chatId = chatId)),
            )
        }

        assertTrue(result.ok)
        assertEquals(ApprovalStatus.CANCELLED, container.approvalStore.get(approvalId)!!.status)
        assertEquals(
            CheckpointStatus.CANCELLED,
            container.approvalStore.checkpointForApproval(approvalId)!!.status,
        )
        assertEquals(RunStatus.CANCELLED, container.scheduleStore.latestRun(scheduleId)!!.status)
        assertTrue(shadowOf(app.getSystemService(android.app.NotificationManager::class.java)).allNotifications.isEmpty())
        val card = container.chatStore.messages(chatId).single { it.role == "approval" }
        assertEquals("Should I report a change?\nCancelled", card.content)
    }

    @Test
    fun `deleting a long thread segment cancels its approval without hitting bind limits`() {
        val agent = container.agentStore.strawberry()
        repeat(1_100) { index ->
            container.chatStore.saveMessage(chatId, "user", "bulk $index")
        }
        val approval = container.approvalStore.createPending(
            threadId = chatId,
            requestingAgentId = agent.id,
            kind = ApprovalKind.ASK_USER,
            capability = null,
            toolName = "ask_user",
            toolCallId = "call_many",
            question = "Proceed?",
            options = listOf("Yes"),
            expiresAt = fixedInstant.toEpochMilli() + 60_000L,
            now = fixedInstant.toEpochMilli(),
            checkpointPayload = { "{}" },
        )

        val removed = container.chatStore.deleteFromAt(chatId, 0)

        assertEquals(listOf(approval.id), removed)
        assertEquals(ApprovalStatus.CANCELLED, container.approvalStore.get(approval.id)!!.status)
        assertNotNull(container.approvalStore.get(approval.id)!!.answeredAt)
        assertTrue(container.chatStore.messages(chatId).isEmpty())
    }

    @Test
    fun `deleting a thread cancels its parked background run and notification`() {
        val (scheduleId, approvalId) = parkScheduleRun()
        assertEquals(1, shadowOf(app.getSystemService(android.app.NotificationManager::class.java)).allNotifications.size)

        container.approvalManager.deleteThread(chatId)

        assertNull(container.chatStore.thread(chatId))
        assertNull(container.approvalStore.get(approvalId))
        assertEquals(RunStatus.CANCELLED, container.scheduleStore.latestRun(scheduleId)!!.status)
        assertTrue(shadowOf(app.getSystemService(android.app.NotificationManager::class.java)).allNotifications.isEmpty())
    }

    @Test
    fun `failed thread deletion keeps parked run and notification`() {
        val (scheduleId, approvalId) = parkScheduleRun()
        assertEquals(1, shadowOf(app.getSystemService(android.app.NotificationManager::class.java)).allNotifications.size)
        container.chatStore.writableDatabase.execSQL(
            "CREATE TRIGGER fail_thread_delete BEFORE DELETE ON threads " +
                "BEGIN SELECT RAISE(ABORT, 'boom'); END",
        )

        assertTrue(runCatching { container.chatStore.deleteThread(chatId) }.isFailure)

        assertNotNull(container.chatStore.thread(chatId))
        assertNotNull(container.approvalStore.get(approvalId))
        assertEquals(RunStatus.PARKED, container.scheduleStore.latestRun(scheduleId)!!.status)
        assertEquals(
            1,
            shadowOf(app.getSystemService(android.app.NotificationManager::class.java))
                .allNotifications.size,
        )
    }

    @Test
    fun `deleting thread through ChatStore cancels parked run notification and notifies events`() {
        val (scheduleId, approvalId) = parkScheduleRun()
        assertEquals(1, shadowOf(app.getSystemService(android.app.NotificationManager::class.java)).allNotifications.size)
        val seen = mutableListOf<Long>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        scope.launch { container.chatEvents.changed.collect { seen += it } }
        try {
            container.chatStore.deleteThread(chatId)
        } finally {
            scope.cancel()
        }

        assertNull(container.chatStore.thread(chatId))
        assertNull(container.approvalStore.get(approvalId))
        assertEquals(RunStatus.CANCELLED, container.scheduleStore.latestRun(scheduleId)!!.status)
        assertTrue(shadowOf(app.getSystemService(android.app.NotificationManager::class.java)).allNotifications.isEmpty())
        assertTrue(chatId in seen)
    }

    @Test
    fun `expired background approval notes thread clears notification and keeps recurring next run`() {
        val (scheduleId, approvalId) = parkScheduleRun()
        assertEquals(1, shadowOf(app.getSystemService(android.app.NotificationManager::class.java)).allNotifications.size)

        val expiredCount = container.approvalManager.expireOverdue(
            now = fixedInstant.toEpochMilli() + 25L * 60L * 60L * 1000L,
        )

        assertEquals(1, expiredCount)
        assertEquals(ApprovalStatus.EXPIRED, container.approvalStore.get(approvalId)!!.status)
        assertEquals(
            CheckpointStatus.EXPIRED,
            container.approvalStore.checkpointForApproval(approvalId)!!.status,
        )
        val messages = container.chatStore.messages(chatId)
        assertEquals("system", messages.last().role)
        assertTrue(messages.last().content.contains("expired", ignoreCase = true))
        assertTrue(shadowOf(app.getSystemService(android.app.NotificationManager::class.java)).allNotifications.isEmpty())
        assertEquals(expectedNext, container.scheduleStore.get(scheduleId)!!.nextRunAt)
        assertEquals(RunStatus.CANCELLED, container.scheduleStore.latestRun(scheduleId)!!.status)
    }

    @Test
    fun `late answer to expired approval is rejected without resuming`() {
        val (_, approvalId) = parkScheduleRun()
        container.approvalManager.expireOverdue(
            now = fixedInstant.toEpochMilli() + 25L * 60L * 60L * 1000L,
        )

        val late = runBlocking {
            container.approvalManager.answerAndResume(approvalId, "Yes")
        }

        assertTrue(late is ApprovalResult.Rejected)
        assertEquals(ApprovalStatus.EXPIRED, container.approvalStore.get(approvalId)!!.status)
        assertTrue(approvalScheduler.continuations.isEmpty())
        assertTrue(container.chatStore.messages(chatId).none { it.role == "assistant" })
    }

    @Test
    fun `cancel option aborts background parked chain cleanly`() {
        val (scheduleId, approvalId) = parkScheduleRun()
        val cancelled = runBlocking {
            container.approvalManager.answerAndResume(approvalId, "Cancel")
        }

        assertTrue(cancelled is ApprovalResult.Cancelled)
        assertEquals(ApprovalStatus.CANCELLED, container.approvalStore.get(approvalId)!!.status)
        assertEquals(
            CheckpointStatus.CANCELLED,
            container.approvalStore.checkpointForApproval(approvalId)!!.status,
        )
        assertEquals(RunStatus.CANCELLED, container.scheduleStore.latestRun(scheduleId)!!.status)
        assertTrue(container.chatStore.messages(chatId).none { it.role == "assistant" })
        assertTrue(approvalScheduler.continuations.isEmpty())
    }

    @Test
    fun `serialized checkpoint is stored and active checksum-safe`() {
        val (_, approvalId) = parkScheduleRun()
        val checkpoint = container.approvalStore.activeCheckpoint(approvalId)!!
        val decoded = ai.strawberry.agent.ChainCheckpointCodec.decode(checkpoint.payload)
        assertNotNull(decoded)
        assertNotNull(decoded!!.background)
        assertEquals(1, decoded.frames.size)
    }

    @Test
    fun `continuation worker resumes an enqueued background answer after app restart-style wakeup`() {
        val (_, approvalId) = parkScheduleRun()
        model.enqueue(ScriptedModel.Step.Answer("Worker delivered digest."))
        val answer = runBlocking { container.approvalManager.answerAndResume(approvalId, "Yes") }
        assertTrue(answer is ApprovalResult.Enqueued)

        val worker = TestListenableWorkerBuilder.from(app, ApprovalContinuationWorker::class.java)
            .setWorkerFactory(container.workerFactory)
            .setInputData(
                workDataOf(ApprovalContinuationWorker.KEY_APPROVAL_ID to approvalId),
            )
            .build()

        val result = runBlocking { worker.doWork() }
        assertEquals(ListenableWorker.Result.success(), result)
        assertEquals("Worker delivered digest.", container.chatStore.messages(chatId).last().content)
        assertEquals(ApprovalStatus.ANSWERED, container.approvalStore.get(approvalId)!!.status)
    }

    @Test
    fun `cleanup worker expires overdue approval`() {
        val (_, approvalId) = parkScheduleRun()
        val worker = TestListenableWorkerBuilder.from(app, ApprovalCleanupWorker::class.java)
            .setWorkerFactory(container.workerFactory)
            .build()
        // Container clock is fixed; expire directly in the test clock window through manager too.
        assertTrue(container.approvalManager.expireOverdue(
            now = fixedInstant.toEpochMilli() + 25L * 60L * 60L * 1000L,
        ) >= 1)
        assertEquals(ApprovalStatus.EXPIRED, container.approvalStore.get(approvalId)!!.status)
        val result = runBlocking { worker.doWork() }
        assertEquals(ListenableWorker.Result.success(), result)
        assertEquals(ApprovalStatus.EXPIRED, container.approvalStore.get(approvalId)!!.status)
    }

    @Test
    fun `approval notification is suppressed while its thread is open and tap carries approval id`() {
        val thread = container.chatStore.newChat()
        val agent = container.agentStore.strawberry()
        val approval = container.approvalStore.createPending(
            threadId = thread,
            requestingAgentId = agent.id,
            kind = ApprovalKind.ASK_USER,
            capability = null,
            toolName = "ask_user",
            toolCallId = "call_1",
            question = "Proceed with the check?",
            options = listOf("Yes", "Cancel"),
            expiresAt = fixedInstant.toEpochMilli() + 60_000L,
            now = fixedInstant.toEpochMilli(),
            checkpointPayload = { "{}" },
        )
        container.presence.setForeground(true)
        container.presence.setActiveChat(thread)
        container.approvalManager.onApprovalCreated(approval)
        val manager = app.getSystemService(android.app.NotificationManager::class.java)
        assertTrue(shadowOf(manager).allNotifications.isEmpty())

        container.presence.setActiveChat(null)
        container.approvalManager.onApprovalCreated(approval)
        val posted = shadowOf(manager).allNotifications
        assertEquals(1, posted.size)
        assertEquals(
            "Strawberry has a question",
            posted.single().extras.getString(android.app.Notification.EXTRA_TITLE),
        )
        assertEquals(
            "Proceed with the check?",
            posted.single().extras.getCharSequence(android.app.Notification.EXTRA_TEXT).toString(),
        )
        val intent = shadowOf(posted.single().contentIntent).savedIntent
        assertEquals(thread, intent.getLongExtra(ai.strawberry.notify.ScheduleNotifier.EXTRA_CHAT_ID, -1L))
        assertEquals(approval.id, intent.getLongExtra(ai.strawberry.notify.ScheduleNotifier.EXTRA_APPROVAL_ID, -1L))

        runBlocking {
            val result = container.approvalManager.answerAndResume(approval.id, "Cancel")
            assertTrue(result is ApprovalResult.Cancelled)
        }
        assertTrue(shadowOf(manager).allNotifications.isEmpty())
        assertFalse(container.approvalStore.get(approval.id)!!.isPending)
    }
}

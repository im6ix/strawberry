package ai.strawberry.schedule

import ai.strawberry.notify.AppPresence
import ai.strawberry.notify.ScheduleNotifier
import ai.strawberry.store.AgentStore
import ai.strawberry.store.ChatEvents
import ai.strawberry.store.ChatStore
import android.Manifest
import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import java.io.IOException
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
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
class ScheduledRunExecutorTest {

    private lateinit var app: Application
    private lateinit var store: ScheduleStore
    private lateinit var chatStore: ChatStore
    private lateinit var scheduler: FakeScheduleScheduler
    private lateinit var presence: AppPresence
    private lateinit var notifier: ScheduleNotifier
    private lateinit var events: ChatEvents
    private lateinit var manager: NotificationManager
    private var chatId = 0L

    private val fixedInstant = Instant.parse("2026-12-23T09:30:00Z")
    private val clock: Clock = Clock.fixed(fixedInstant, ZoneOffset.UTC)
    private val expectedNext = Instant.parse("2026-12-24T09:00:00Z").toEpochMilli()

    private class RecordingAgent(
        private val action: suspend (String) -> String,
    ) : BackgroundAgent {
        val prompts = mutableListOf<String>()
        var closed = false
        override suspend fun run(prompt: String): String {
            prompts += prompt
            return action(prompt)
        }
        override fun close() {
            closed = true
        }
    }

    private class RecordingFactory(
        private val make: (Schedule, ScheduleRun, Observation?) -> BackgroundAgent,
    ) : BackgroundAgentFactory {
        val calls = mutableListOf<Triple<Schedule, ScheduleRun, Observation?>>()
        override fun create(schedule: Schedule, run: ScheduleRun, baseline: Observation?): BackgroundAgent {
            calls += Triple(schedule, run, baseline)
            return make(schedule, run, baseline)
        }
    }

    @Before
    fun setUp() {
        app = RuntimeEnvironment.getApplication()
        app.deleteDatabase("strawberry_schedules.db")
        app.deleteDatabase("strawberry.db")
        store = ScheduleStore(app)
        chatStore = ChatStore(app)
        scheduler = FakeScheduleScheduler()
        presence = AppPresence()
        notifier = ScheduleNotifier(app, presence)
        events = ChatEvents()
        manager = app.getSystemService(NotificationManager::class.java)
        manager.cancelAll()
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        chatId = chatStore.newChat()
    }

    private fun due(): Long = fixedInstant.toEpochMilli()

    private fun makeSchedule(
        kind: ScheduleKind = ScheduleKind.RECURRING,
        mode: ScheduleMode = ScheduleMode.REPORT,
        cron: String? = if (kind == ScheduleKind.RECURRING) "0 9 * * *" else null,
        runAt: Long? = if (kind == ScheduleKind.ONCE) due() else null,
        nextRunAt: Long? = due(),
        baseline: Observation? = null,
        enabled: Boolean = true,
        revision: Int = 1,
    ): Schedule {
        val created = store.create(
            chatId,
            "Uni updates",
            "Check the university portal.",
            kind,
            cron,
            runAt,
            "UTC",
            mode,
            "model-a",
            nextRunAt,
            baseline,
            now = 100L,
        )
        val adjusted = created.copy(enabled = enabled, revision = revision)
        if (adjusted != created) store.update(adjusted)
        return adjusted
    }

    private fun input(
        schedule: Schedule,
        scheduledFor: Long = schedule.nextRunAt!!,
        revision: Int = schedule.revision,
    ) = ScheduleWorkerInput(schedule.id, revision, scheduledFor)

    private fun executor(
        factory: BackgroundAgentFactory,
        chat: ChatStore = chatStore,
        notificationService: ScheduleNotifier = notifier,
    ) = ScheduledRunExecutor(
        chatStore = chat,
        scheduleStore = store,
        scheduler = scheduler,
        notifier = notificationService,
        chatEvents = events,
        agentFactory = factory,
        clock = clock,
    )

    private fun executeAndCollect(
        input: ScheduleWorkerInput,
        executor: ScheduledRunExecutor,
    ): List<Long> {
        val seen = mutableListOf<Long>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val collector = scope.launch { events.changed.collect { seen += it } }
        try {
            runBlocking { executor.execute(input) }
        } finally {
            collector.cancel()
            scope.cancel()
        }
        return seen
    }

    private fun notifications(): List<Notification> = shadowOf(manager).allNotifications

    @Test
    fun `stale disabled missing and revision mismatch inputs do nothing`() {
        val schedule = makeSchedule()
        val factory = RecordingFactory { _, _, _ -> throw AssertionError("factory must not run") }
        val exec = executor(factory)

        runBlocking {
            exec.execute(ScheduleWorkerInput(9999L, 1, due()))
            exec.execute(input(schedule, revision = 2))
            exec.execute(input(schedule, scheduledFor = due() - 1))
            store.update(schedule.copy(enabled = false, nextRunAt = null))
            exec.execute(input(schedule))
        }

        assertTrue(factory.calls.isEmpty())
        assertTrue(store.runs(schedule.id).isEmpty())
        assertTrue(chatStore.messages(chatId).isEmpty())
        assertTrue(notifications().isEmpty())
    }

    @Test
    fun `overlap records skipped run and schedules next without calling factory`() {
        val schedule = makeSchedule()
        store.startRun(schedule.id, schedule.revision, due(), now = 100L)
        val factory = RecordingFactory { _, _, _ -> throw AssertionError("factory must not run") }

        val seen = executeAndCollect(input(schedule), executor(factory))

        val runs = store.runs(schedule.id)
        assertEquals(2, runs.size)
        assertEquals(RunStatus.RUNNING, runs[0].status)
        assertEquals(RunStatus.SKIPPED, runs[1].status)
        assertTrue(factory.calls.isEmpty())
        assertEquals(1, scheduler.enqueuedNext.size)
        assertEquals(expectedNext, store.get(schedule.id)!!.nextRunAt)
        assertEquals(expectedNext, scheduler.enqueuedNext.single().nextRunAt)
        assertTrue(chatStore.messages(chatId).isEmpty())
        assertTrue(notifications().isEmpty())
        assertTrue(seen.isEmpty())
    }

    @Test
    fun `report success saves message links run emits event notifies and schedules next`() {
        val schedule = makeSchedule()
        val agent = RecordingAgent { "Daily digest." }
        val factory = RecordingFactory { _, _, _ -> agent }

        val seen = executeAndCollect(input(schedule), executor(factory))

        val messages = chatStore.messages(chatId)
        assertEquals(1, messages.size)
        assertEquals("assistant", messages[0].role)
        assertEquals("Daily digest.", messages[0].content)
        val run = store.latestRun(schedule.id)!!
        assertEquals(RunStatus.SUCCEEDED, run.status)
        assertEquals(1L, run.messageId)
        assertEquals(listOf(chatId), seen)
        val posted = notifications()
        assertEquals(1, posted.size)
        assertEquals("Uni updates", posted[0].extras.getString(Notification.EXTRA_TITLE))
        assertEquals("Daily digest.", posted[0].extras.getCharSequence(Notification.EXTRA_TEXT).toString())
        assertEquals(expectedNext, store.get(schedule.id)!!.nextRunAt)
        assertEquals(1, scheduler.enqueuedNext.size)
        assertEquals(expectedNext, scheduler.enqueuedNext.single().nextRunAt)
        assertTrue(agent.closed)
        assertTrue(agent.prompts.single().contains("Scheduled task: Uni updates"))
    }

    @Test
    fun `monitor NO_REPLY stays quiet but succeeds and schedules next`() {
        val baseline = Observation(
            ObservationStatus.VERIFIED, "https://uni.example", "q1", "Quiz 1", checkedAt = 100L,
        )
        val schedule = makeSchedule(mode = ScheduleMode.MONITOR, baseline = baseline)
        val agent = RecordingAgent { " NO_REPLY " }
        val factory = RecordingFactory { _, _, _ -> agent }

        val seen = executeAndCollect(input(schedule), executor(factory))

        assertTrue(chatStore.messages(chatId).isEmpty())
        assertTrue(notifications().isEmpty())
        assertTrue(seen.isEmpty())
        val run = store.latestRun(schedule.id)!!
        assertEquals(RunStatus.SUCCEEDED, run.status)
        assertNull(run.messageId)
        assertTrue(agent.closed)
        assertEquals(expectedNext, store.get(schedule.id)!!.nextRunAt)
        assertEquals(1, scheduler.enqueuedNext.size)
        assertEquals("q1", store.get(schedule.id)!!.baseline!!.value)
    }

    @Test
    fun `failure saves plain message links run notifies and schedules next`() {
        val schedule = makeSchedule()
        val agent = RecordingAgent { throw IOException("offline") }
        val factory = RecordingFactory { _, _, _ -> agent }

        val seen = executeAndCollect(input(schedule), executor(factory))

        val messages = chatStore.messages(chatId)
        assertEquals(1, messages.size)
        val text = messages[0].content
        assertTrue(text.contains("I couldn't run \"Uni updates\""))
        assertTrue(text.contains("the network request failed"))
        val run = store.latestRun(schedule.id)!!
        assertEquals(RunStatus.FAILED, run.status)
        assertEquals(1L, run.messageId)
        assertEquals("offline", run.error)
        assertEquals(listOf(chatId), seen)
        val posted = notifications()
        assertEquals(1, posted.size)
        assertEquals(text, posted[0].extras.getCharSequence(Notification.EXTRA_TEXT).toString())
        assertTrue(agent.closed)
        assertEquals(expectedNext, store.get(schedule.id)!!.nextRunAt)
        assertEquals(1, scheduler.enqueuedNext.size)
    }

    @Test
    fun `cancellation records cancelled keeps quiet and leaves next run untouched`() {
        val schedule = makeSchedule()
        val started = CompletableDeferred<Unit>()
        val agent = RecordingAgent {
            started.complete(Unit)
            awaitCancellation()
        }
        val factory = RecordingFactory { _, _, _ -> agent }
        val exec = executor(factory)

        runBlocking {
            val job = launch { exec.execute(input(schedule)) }
            started.await()
            job.cancelAndJoin()
            assertTrue(job.isCancelled)
        }

        val run = store.latestRun(schedule.id)!!
        assertEquals(RunStatus.CANCELLED, run.status)
        assertTrue(chatStore.messages(chatId).isEmpty())
        assertTrue(notifications().isEmpty())
        assertTrue(scheduler.enqueuedNext.isEmpty())
        assertEquals(due(), store.get(schedule.id)!!.nextRunAt)
        assertTrue(agent.closed)
    }

    @Test
    fun `revision changed during run cancels without message notification or next`() {
        val schedule = makeSchedule()
        val agent = RecordingAgent {
            store.update(store.get(schedule.id)!!.copy(revision = 2, nextRunAt = 9999L))
            "newer schedule answer"
        }
        val factory = RecordingFactory { _, _, _ -> agent }

        executeAndCollect(input(schedule), executor(factory))

        val run = store.latestRun(schedule.id)!!
        assertEquals(RunStatus.CANCELLED, run.status)
        assertTrue(chatStore.messages(chatId).isEmpty())
        assertTrue(notifications().isEmpty())
        assertTrue(scheduler.enqueuedNext.isEmpty())
        val saved = store.get(schedule.id)!!
        assertEquals(2, saved.revision)
        assertEquals(9999L, saved.nextRunAt)
        assertTrue(agent.closed)
    }

    @Test
    fun `schedule deleted during run exits quietly without throwing`() {
        val schedule = makeSchedule()
        val agent = RecordingAgent {
            store.delete(schedule.id)
            "answer for a deleted schedule"
        }
        val factory = RecordingFactory { _, _, _ -> agent }

        executeAndCollect(input(schedule), executor(factory))

        assertTrue(store.runs(schedule.id).isEmpty())
        assertTrue(chatStore.messages(chatId).isEmpty())
        assertTrue(notifications().isEmpty())
        assertTrue(scheduler.enqueuedNext.isEmpty())
        assertTrue(agent.closed)
    }

    @Test
    fun `failure after schedule deleted stays quiet`() {
        val schedule = makeSchedule()
        val agent = RecordingAgent {
            store.delete(schedule.id)
            throw IOException("offline")
        }
        val factory = RecordingFactory { _, _, _ -> agent }

        executeAndCollect(input(schedule), executor(factory))

        assertTrue(chatStore.messages(chatId).isEmpty())
        assertTrue(notifications().isEmpty())
        assertTrue(scheduler.enqueuedNext.isEmpty())
        assertTrue(agent.closed)
    }

    @Test
    fun `one-time success completes and disables without enqueueNext`() {
        val schedule = makeSchedule(kind = ScheduleKind.ONCE, runAt = due())
        val agent = RecordingAgent { "Reminder!" }
        val factory = RecordingFactory { _, _, _ -> agent }

        executeAndCollect(input(schedule), executor(factory))

        val saved = store.get(schedule.id)!!
        assertFalse(saved.enabled)
        assertNull(saved.nextRunAt)
        assertEquals(due(), saved.completedAt)
        assertTrue(scheduler.enqueuedNext.isEmpty())
        assertEquals(1, chatStore.messages(chatId).size)
        assertTrue(agent.closed)
    }

    @Test
    fun `denied notification permission still saves and links message`() {
        shadowOf(app).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val schedule = makeSchedule()
        val agent = RecordingAgent { "Saved anyway" }
        val factory = RecordingFactory { _, _, _ -> agent }

        val seen = executeAndCollect(input(schedule), executor(factory))

        assertEquals(1, chatStore.messages(chatId).size)
        val run = store.latestRun(schedule.id)!!
        assertEquals(RunStatus.SUCCEEDED, run.status)
        assertEquals(1L, run.messageId)
        assertTrue(notifications().isEmpty())
        assertEquals(listOf(chatId), seen)
        assertTrue(agent.closed)
    }

    @Test
    fun `future occurrence matching next run is ignored without side effects`() {
        val future = due() + 60_000L
        val schedule = makeSchedule(nextRunAt = future)
        val factory = RecordingFactory { _, _, _ -> throw AssertionError("factory must not run") }

        executeAndCollect(input(schedule, scheduledFor = future), executor(factory))

        assertTrue(factory.calls.isEmpty())
        assertTrue(store.runs(schedule.id).isEmpty())
        assertTrue(chatStore.messages(chatId).isEmpty())
        assertTrue(notifications().isEmpty())
        assertTrue(scheduler.enqueuedNext.isEmpty())
        assertEquals(future, store.get(schedule.id)!!.nextRunAt)
    }

    @Test
    fun `stale running run from an earlier process is recovered before executing`() {
        val schedule = makeSchedule()
        val previousProcess = ScheduleStore(app)
        val stale = previousProcess.startRun(schedule.id, schedule.revision, due(), now = 100L)
        val agent = RecordingAgent { "Recovered answer." }

        executeAndCollect(input(schedule), executor(RecordingFactory { _, _, _ -> agent }))

        val runs = store.runs(schedule.id)
        assertEquals(2, runs.size)
        assertEquals(stale.id, runs[0].id)
        assertEquals(RunStatus.CANCELLED, runs[0].status)
        assertEquals("interrupted", runs[0].error)
        assertEquals(RunStatus.SUCCEEDED, runs[1].status)
        assertEquals(1, chatStore.messages(chatId).size)
        assertEquals(1, scheduler.enqueuedNext.size)
    }

    @Test
    fun `pause after message save rolls back message and leaves run cancelled`() {
        val schedule = makeSchedule()
        val agent = RecordingAgent { "Stale answer." }
        val racingChat = object : ChatStore(app) {
            override fun saveMessage(
                threadId: Long,
                senderAgentId: Long?,
                role: String,
                content: String,
                attachmentPath: String?,
                attachmentMime: String?,
            ): Long {
                val id = super.saveMessage(threadId, senderAgentId, role, content, attachmentPath, attachmentMime)
                val current = store.get(schedule.id)!!
                store.updateAndCancelActiveRuns(
                    current.copy(
                        enabled = false,
                        nextRunAt = null,
                        revision = current.revision + 1,
                        updatedAt = clock.millis(),
                    ),
                    clock.millis(),
                )
                return id
            }
        }

        executeAndCollect(input(schedule), executor(RecordingFactory { _, _, _ -> agent }, chat = racingChat))

        assertTrue(chatStore.messages(chatId).isEmpty())
        val saved = store.get(schedule.id)!!
        assertFalse(saved.enabled)
        assertEquals(2, saved.revision)
        assertEquals(RunStatus.CANCELLED, store.runs(schedule.id).single().status)
        assertTrue(notifications().isEmpty())
        assertTrue(scheduler.enqueuedNext.isEmpty())
    }

    @Test
    fun `cancel after message save deletes the saved message`() {
        val schedule = makeSchedule()
        val agent = RecordingAgent { "Answer for cancelled schedule." }
        val racingChat = object : ChatStore(app) {
            override fun saveMessage(
                threadId: Long,
                senderAgentId: Long?,
                role: String,
                content: String,
                attachmentPath: String?,
                attachmentMime: String?,
            ): Long {
                val id = super.saveMessage(threadId, senderAgentId, role, content, attachmentPath, attachmentMime)
                store.delete(schedule.id)
                return id
            }
        }

        executeAndCollect(input(schedule), executor(RecordingFactory { _, _, _ -> agent }, chat = racingChat))

        assertTrue(store.runs(schedule.id).isEmpty())
        assertTrue(chatStore.messages(chatId).isEmpty())
        assertTrue(notifications().isEmpty())
        assertTrue(scheduler.enqueuedNext.isEmpty())
    }

    @Test
    fun `message saved after history clear is rolled back`() {
        val schedule = makeSchedule()
        val agent = RecordingAgent { "Racing history clear." }
        val racingChat = object : ChatStore(app) {
            override fun saveMessage(
                threadId: Long,
                senderAgentId: Long?,
                role: String,
                content: String,
                attachmentPath: String?,
                attachmentMime: String?,
            ): Long {
                // Simulate clearSchedules + clearHistory completing before this save lands.
                store.clearAll()
                chatStore.clearAll()
                return super.saveMessage(threadId, senderAgentId, role, content, attachmentPath, attachmentMime)
            }
        }

        executeAndCollect(input(schedule), executor(RecordingFactory { _, _, _ -> agent }, chat = racingChat))

        assertTrue(chatStore.messages(chatId).isEmpty())
        assertTrue(notifications().isEmpty())
        assertTrue(scheduler.enqueuedNext.isEmpty())
    }

    @Test
    fun `notification failure after delivery keeps success and schedules next`() {
        val schedule = makeSchedule()
        val agent = RecordingAgent { "Delivered despite notify failure." }
        val failingNotifier = object : ScheduleNotifier(app, presence) {
            override fun notify(chatId: Long, title: String, body: String, id: Int) {
                throw IllegalStateException("notify failed")
            }
        }

        executeAndCollect(
            input(schedule),
            executor(RecordingFactory { _, _, _ -> agent }, notificationService = failingNotifier),
        )

        val messages = chatStore.messages(chatId)
        assertEquals(1, messages.size)
        assertEquals("Delivered despite notify failure.", messages[0].content)
        assertEquals(RunStatus.SUCCEEDED, store.latestRun(schedule.id)!!.status)
        assertEquals(expectedNext, store.get(schedule.id)!!.nextRunAt)
        assertEquals(1, scheduler.enqueuedNext.size)
    }

    @Test
    fun `enqueue failure after delivery does not create a duplicate failure message`() {
        val schedule = makeSchedule()
        val agent = RecordingAgent { "Delivered answer." }
        scheduler.onEnqueueNext = { throw IllegalStateException("enqueue failed") }

        executeAndCollect(input(schedule), executor(RecordingFactory { _, _, _ -> agent }))

        val messages = chatStore.messages(chatId)
        assertEquals(1, messages.size)
        assertEquals("Delivered answer.", messages[0].content)
        assertEquals(RunStatus.SUCCEEDED, store.latestRun(schedule.id)!!.status)
        assertEquals(expectedNext, store.get(schedule.id)!!.nextRunAt)
        assertEquals(1, notifications().size)
        assertTrue(scheduler.enqueuedNext.isEmpty())
    }

    @Test
    fun `failure path still attempts next scheduling when notify and enqueue fail`() {
        val schedule = makeSchedule()
        val agent = RecordingAgent { throw IOException("offline") }
        val failingNotifier = object : ScheduleNotifier(app, presence) {
            override fun notify(chatId: Long, title: String, body: String, id: Int) {
                throw IllegalStateException("notify failed")
            }
        }
        var enqueueAttempts = 0
        scheduler.onEnqueueNext = {
            enqueueAttempts++
            throw IllegalStateException("enqueue failed")
        }

        executeAndCollect(
            input(schedule),
            executor(RecordingFactory { _, _, _ -> agent }, notificationService = failingNotifier),
        )

        val messages = chatStore.messages(chatId)
        assertEquals(1, messages.size)
        assertTrue(messages[0].content.contains("I couldn't run \"Uni updates\""))
        assertEquals(RunStatus.FAILED, store.latestRun(schedule.id)!!.status)
        assertEquals(expectedNext, store.get(schedule.id)!!.nextRunAt)
        assertEquals(1, enqueueAttempts)
    }

    @Test
    fun `scheduled messages are attributed to the owning agent`() {
        val agents = AgentStore(app)
        val strawberry = agents.strawberry()
        val schedule = makeSchedule()
        val strawberryAgent = RecordingAgent { "Daily digest." }
        executeAndCollect(input(schedule), executor(RecordingFactory { _, _, _ -> strawberryAgent }))
        assertEquals(strawberry.id, chatStore.messages(chatId).single().senderAgentId)

        val calendar = agents.create("Calendar", "Tracks events.", "Check exams.")
        val thread = chatStore.newThread(calendar.id)
        val agentSchedule = store.create(
            thread.id,
            "Exam check",
            "Check the exam page.",
            ScheduleKind.RECURRING,
            "0 9 * * *",
            null,
            "UTC",
            ScheduleMode.REPORT,
            "model-a",
            due(),
            null,
            now = 100L,
        )
        val calendarAgent = RecordingAgent { "Exam update." }
        executeAndCollect(
            input(agentSchedule),
            executor(RecordingFactory { _, _, _ -> calendarAgent }),
        )
        assertEquals(calendar.id, chatStore.messages(thread.id).single().senderAgentId)
        assertEquals("Exam update.", chatStore.messages(thread.id).single().content)
    }

    @Test
    fun `missing api key factory failure saves message and schedules next`() {
        val schedule = makeSchedule()
        val factory = BackgroundAgentFactory { _, _, _ ->
            throw IllegalStateException("No API key is saved.")
        }

        val seen = executeAndCollect(input(schedule), executor(factory))

        val messages = chatStore.messages(chatId)
        assertEquals(1, messages.size)
        assertTrue(messages[0].content.contains("I couldn't run \"Uni updates\""))
        assertTrue(messages[0].content.contains("No API key is saved", ignoreCase = true))
        val run = store.latestRun(schedule.id)!!
        assertEquals(RunStatus.FAILED, run.status)
        assertEquals(1L, run.messageId)
        assertEquals("No API key is saved.", run.error)
        assertEquals(listOf(chatId), seen)
        assertEquals(1, notifications().size)
        assertEquals(expectedNext, store.get(schedule.id)!!.nextRunAt)
        assertEquals(1, scheduler.enqueuedNext.size)
    }
}

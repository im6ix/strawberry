package ai.strawberry.schedule

import ai.strawberry.agent.SentMessage
import ai.strawberry.notify.ScheduleNotifier
import ai.strawberry.store.AgentStore
import android.Manifest
import android.app.Notification
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ScheduledRunExecutorTest : ScheduledRunExecutorTestBase() {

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
    fun `report delivers to the schedule thread instead of the agent main chat`() {
        val strawberryId = chatStore.strawberryAgentId()
        val main = chatStore.mainThread(strawberryId)
        val extra = chatStore.newThread(strawberryId)
        val schedule = store.create(
            chatId = extra.id,
            title = "Study reminder",
            prompt = "Remind me to study.",
            kind = ScheduleKind.ONCE,
            cron = null,
            runAt = due(),
            timeZone = "UTC",
            mode = ScheduleMode.REPORT,
            modelId = "model-a",
            nextRunAt = due(),
            baseline = null,
            now = 100L,
            agentId = strawberryId,
            threadId = extra.id,
        )
        val agent = RecordingAgent { "Time to study." }
        val factory = RecordingFactory { _, _, _ -> agent }

        val seen = executeAndCollect(input(schedule), executor(factory))

        val messages = chatStore.messages(extra.id)
        assertEquals(1, messages.size)
        assertEquals("Time to study.", messages.single().content)
        assertTrue(chatStore.messages(main.id).isEmpty())
        assertEquals(listOf(extra.id), seen)
        val posted = notifications().single()
        val saved = shadowOf(posted.contentIntent).savedIntent
        assertEquals(extra.id, saved.getLongExtra(ScheduleNotifier.EXTRA_CHAT_ID, -1L))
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
        assertEquals("Strawberry", posted[0].extras.getString(Notification.EXTRA_TITLE))
        assertEquals("Uni updates", posted[0].extras.getCharSequence(Notification.EXTRA_SUB_TEXT).toString())
        assertEquals("Daily digest.", posted[0].extras.getCharSequence(Notification.EXTRA_TEXT).toString())
        assertTrue(posted[0].getLargeIcon() != null)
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
    fun `multiple messages are saved in order with one notification for the last`() {
        val schedule = makeSchedule()
        val agent = object : BackgroundAgent {
            override suspend fun run(prompt: String): List<SentMessage> = listOf(
                SentMessage(0L, "on it."),
                SentMessage(0L, "TM271: 30 of 50"),
            )
        }
        val factory = RecordingFactory { _, _, _ -> agent }

        val seen = executeAndCollect(input(schedule), executor(factory))

        val messages = chatStore.messages(chatId)
        assertEquals(listOf("on it.", "TM271: 30 of 50"), messages.map { it.content })
        val run = store.latestRun(schedule.id)!!
        assertEquals(RunStatus.SUCCEEDED, run.status)
        assertEquals(2L, run.messageId)
        assertEquals(listOf(chatId), seen)
        val posted = notifications()
        assertEquals(1, posted.size)
        assertEquals("TM271: 30 of 50", posted[0].extras.getCharSequence(Notification.EXTRA_TEXT).toString())
    }

    @Test
    fun `notification attributes last delegated message to its sender`() {
        val agents = AgentStore(app)
        val delegate = agents.create("Calendar", "Manages events.", "Check exams.")
        val schedule = makeSchedule()
        val agent = object : BackgroundAgent {
            override suspend fun run(prompt: String): List<SentMessage> = listOf(
                SentMessage(0L, "Owner progress."),
                SentMessage(delegate.id, "Delegate final."),
            )
        }

        executeAndCollect(input(schedule), executor(RecordingFactory { _, _, _ -> agent }))

        val posted = notifications().single()
        assertEquals("Calendar", posted.extras.getString(Notification.EXTRA_TITLE))
        assertEquals(
            "Delegate final.",
            posted.extras.getCharSequence(Notification.EXTRA_TEXT).toString(),
        )
    }

    @Test
    fun `report run with no sent messages fails with empty answer`() {
        val schedule = makeSchedule(mode = ScheduleMode.REPORT)
        val agent = object : BackgroundAgent {
            override suspend fun run(prompt: String): List<SentMessage> = emptyList()
        }
        val factory = RecordingFactory { _, _, _ -> agent }

        executeAndCollect(input(schedule), executor(factory))

        val messages = chatStore.messages(chatId)
        assertEquals(1, messages.size)
        assertTrue(messages.single().content.contains("no answer was returned"))
        val run = store.latestRun(schedule.id)!!
        assertEquals(RunStatus.FAILED, run.status)
        assertEquals(1, notifications().size)
    }

    @Test
    fun `monitor run with no sent messages completes quietly`() {
        val schedule = makeSchedule(mode = ScheduleMode.MONITOR)
        val agent = object : BackgroundAgent {
            override suspend fun run(prompt: String): List<SentMessage> = emptyList()
        }
        val factory = RecordingFactory { _, _, _ -> agent }

        val seen = executeAndCollect(input(schedule), executor(factory))

        assertTrue(chatStore.messages(chatId).isEmpty())
        assertTrue(notifications().isEmpty())
        assertTrue(seen.isEmpty())
        val run = store.latestRun(schedule.id)!!
        assertEquals(RunStatus.SUCCEEDED, run.status)
        assertNull(run.messageId)
        assertEquals(expectedNext, store.get(schedule.id)!!.nextRunAt)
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

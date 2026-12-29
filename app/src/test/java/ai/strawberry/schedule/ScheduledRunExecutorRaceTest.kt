package ai.strawberry.schedule

import ai.strawberry.notify.ScheduleNotifier
import ai.strawberry.store.AgentStore
import ai.strawberry.store.ChatStore
import android.Manifest
import android.app.Notification
import android.app.NotificationManager
import java.io.IOException
import java.time.Instant
import kotlinx.coroutines.CompletableDeferred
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
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ScheduledRunExecutorRaceTest : ScheduledRunExecutorTestBase() {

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
        val failingNotifier = object : ScheduleNotifier(app, presence, AgentStore(app)) {
            override fun notify(chatId: Long, agentId: Long?, title: String, body: String, id: Int) {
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
        val failingNotifier = object : ScheduleNotifier(app, presence, AgentStore(app)) {
            override fun notify(chatId: Long, agentId: Long?, title: String, body: String, id: Int) {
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
}

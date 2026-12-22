package ai.strawberry.schedule

import ai.strawberry.notify.ScheduleNotifier
import ai.strawberry.store.ChatEvents
import ai.strawberry.store.ChatStore
import java.io.IOException
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

/** Runs one due scheduled occurrence, delivers its message, and enqueues the next occurrence. */
class ScheduledRunExecutor(
    private val chatStore: ChatStore,
    private val scheduleStore: ScheduleStore,
    private val scheduler: ScheduleScheduler,
    private val notifier: ScheduleNotifier,
    private val chatEvents: ChatEvents,
    private val agentFactory: BackgroundAgentFactory,
    private val clock: Clock = Clock.systemDefaultZone(),
) {

    suspend fun execute(input: ScheduleWorkerInput) {
        val schedule = scheduleStore.get(input.scheduleId) ?: return
        if (!schedule.enabled) return
        if (schedule.revision != input.revision) return
        val nextRunAt = schedule.nextRunAt ?: return
        if (nextRunAt != input.scheduledFor) return

        val now = clock.millis()
        if (scheduleStore.activeRun(schedule.id) != null) {
            scheduleStore.recordSkippedRun(schedule.id, input.revision, input.scheduledFor, now)
            advanceNext(schedule, now)
            return
        }

        val run = scheduleStore.startRun(schedule.id, input.revision, input.scheduledFor, now)
        var agent: BackgroundAgent? = null
        try {
            agent = agentFactory.create(schedule, run, schedule.baseline)
            val answer = agent.run(BackgroundPrompt.build(schedule))

            val current = scheduleStore.get(schedule.id)
            if (current == null || current.revision != input.revision) {
                runCatching { scheduleStore.finishRun(run.id, RunStatus.CANCELLED, now = clock.millis()) }
                return
            }
            if (current.mode == ScheduleMode.MONITOR && answer.trim().equals("NO_REPLY", ignoreCase = true)) {
                scheduleStore.finishRun(run.id, RunStatus.SUCCEEDED, now = clock.millis())
                advanceNext(schedule, clock.millis())
                return
            }
            if (answer.isBlank()) {
                fail(schedule, run, input.revision, "no answer was returned", "empty answer")
                return
            }

            val messageId = chatStore.saveMessage(schedule.chatId, "assistant", answer)
            scheduleStore.finishRun(
                run.id,
                RunStatus.SUCCEEDED,
                messageId = messageId,
                now = clock.millis(),
            )
            chatEvents.notifyChanged(schedule.chatId)
            notifier.notify(schedule.chatId, schedule.title, answer, messageId.toInt())
            advanceNext(schedule, clock.millis())
        } catch (e: CancellationException) {
            withContext(NonCancellable) {
                runCatching {
                    scheduleStore.finishRun(run.id, RunStatus.CANCELLED, now = clock.millis())
                }
            }
            throw e
        } catch (e: Exception) {
            fail(
                schedule,
                run,
                input.revision,
                failureReason(e),
                e.message ?: e.javaClass.simpleName,
            )
        } finally {
            agent?.let { runCatching { it.close() } }
        }
    }

    private fun fail(
        schedule: Schedule,
        run: ScheduleRun,
        revision: Int,
        reason: String,
        technical: String?,
    ) {
        val current = scheduleStore.get(schedule.id)
        if (current == null || current.revision != revision) {
            runCatching { scheduleStore.finishRun(run.id, RunStatus.CANCELLED, now = clock.millis()) }
            return
        }
        val message = "I couldn't run \"${schedule.title}\" because ${reason.trimEnd('.')}."
        val messageId = chatStore.saveMessage(schedule.chatId, "assistant", message)
        scheduleStore.finishRun(
            run.id,
            RunStatus.FAILED,
            error = technical,
            messageId = messageId,
            now = clock.millis(),
        )
        chatEvents.notifyChanged(schedule.chatId)
        notifier.notify(schedule.chatId, schedule.title, message, messageId.toInt())
        advanceNext(schedule, clock.millis())
    }

    private fun advanceNext(schedule: Schedule, now: Long) {
        val latest = scheduleStore.get(schedule.id) ?: return
        if (latest.revision != schedule.revision) return
        when (latest.kind) {
            ScheduleKind.RECURRING -> {
                val next = latest.cron?.let { cron ->
                    CronSchedule.parse(cron).nextAfter(
                        Instant.ofEpochMilli(now),
                        ZoneId.of(latest.timeZone),
                    )?.toEpochMilli()
                }
                val updated = scheduleStore.advanceSchedule(
                    latest.id,
                    latest.revision,
                    next,
                    enabled = true,
                    completedAt = null,
                    now,
                )
                if (updated != null && next != null) scheduler.enqueueNext(updated)
            }
            ScheduleKind.ONCE -> {
                scheduleStore.advanceSchedule(
                    latest.id,
                    latest.revision,
                    null,
                    enabled = false,
                    completedAt = now,
                    now,
                )
            }
        }
    }

    private fun failureReason(error: Throwable): String = when (error) {
        is IOException -> "the network request failed"
        is IllegalStateException -> error.message?.takeIf { it.isNotBlank() } ?: "something went wrong"
        else -> "something went wrong"
    }
}

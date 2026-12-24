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

    private sealed interface AgentOutcome {
        data class Answer(val text: String) : AgentOutcome
        data object NoReply : AgentOutcome
        data class Failure(val reason: String, val technical: String?) : AgentOutcome
        data class Parked(val approvalId: Long) : AgentOutcome
    }

    suspend fun execute(input: ScheduleWorkerInput) {
        val checkedAt = clock.millis()
        val schedule = scheduleStore.get(input.scheduleId) ?: return
        if (!schedule.enabled) return
        if (schedule.revision != input.revision) return
        val nextRunAt = schedule.nextRunAt ?: return
        if (nextRunAt != input.scheduledFor) return
        if (input.scheduledFor > checkedAt) return

        scheduleStore.recoverInterruptedRuns(checkedAt)
        val now = clock.millis()
        if (scheduleStore.activeRun(schedule.id) != null) {
            scheduleStore.recordSkippedRun(schedule.id, input.revision, input.scheduledFor, now)
            advanceNext(schedule, now)
            return
        }

        val run = scheduleStore.startRun(schedule.id, input.revision, input.scheduledFor, now)
        when (val outcome = runAgent(schedule, run)) {
            is AgentOutcome.Answer -> deliverMessage(
                schedule = schedule,
                run = run,
                input = input,
                status = RunStatus.SUCCEEDED,
                error = null,
                text = outcome.text,
            )
            AgentOutcome.NoReply -> completeNoReply(schedule, run, input)
            is AgentOutcome.Failure -> deliverFailure(schedule, run, input, outcome.reason, outcome.technical)
            is AgentOutcome.Parked -> parkRun(schedule, run, input)
        }
    }

    private suspend fun runAgent(schedule: Schedule, run: ScheduleRun): AgentOutcome {
        var agent: BackgroundAgent? = null
        try {
            agent = agentFactory.create(schedule, run, schedule.baseline)
            val answer = agent.run(BackgroundPrompt.build(schedule))
            return when {
                schedule.mode == ScheduleMode.MONITOR && answer.trim().equals("NO_REPLY", ignoreCase = true) ->
                    AgentOutcome.NoReply
                answer.isBlank() -> AgentOutcome.Failure("no answer was returned", "empty answer")
                else -> AgentOutcome.Answer(answer)
            }
        } catch (e: CancellationException) {
            withContext(NonCancellable) {
                runCatching {
                    scheduleStore.finishRunIfRunning(run.id, RunStatus.CANCELLED, now = clock.millis())
                }
            }
            throw e
        } catch (e: BackgroundRunParkedException) {
            return AgentOutcome.Parked(e.approvalId)
        } catch (e: Exception) {
            return AgentOutcome.Failure(
                failureReason(e),
                e.message ?: e.javaClass.simpleName,
            )
        } finally {
            agent?.let { runCatching { it.close() } }
        }
    }

    private fun deliverFailure(
        schedule: Schedule,
        run: ScheduleRun,
        input: ScheduleWorkerInput,
        reason: String,
        technical: String?,
    ) {
        val message = "I couldn't run \"${schedule.title}\" because ${reason.trimEnd('.')}."
        deliverMessage(schedule, run, input, RunStatus.FAILED, technical, message)
    }

    private fun deliverMessage(
        schedule: Schedule,
        run: ScheduleRun,
        input: ScheduleWorkerInput,
        status: RunStatus,
        error: String?,
        text: String,
    ) {
        val messageId = runCatching {
            val sender = schedule.agentId.takeIf { it > 0L }
                ?: chatStore.threadOwnerAgentId(schedule.threadId)
                ?: runCatching { chatStore.strawberryAgentId() }.getOrNull()
            chatStore.saveAgentMessage(schedule.threadId, sender, "assistant", text)
        }.getOrNull()
        val finalStatus = if (messageId == null) RunStatus.FAILED else status
        val finalError = if (messageId == null) error ?: "chat message could not be saved" else error

        val completion = runCatching {
            scheduleStore.finishRunAndAdvance(
                runId = run.id,
                scheduleId = schedule.id,
                revision = input.revision,
                status = finalStatus,
                error = finalError,
                messageId = messageId,
                now = clock.millis(),
            )
        }.getOrNull()

        if (completion == null) {
            if (messageId != null) runCatching { chatStore.deleteMessage(messageId) }
            runCatching {
                scheduleStore.finishRunIfRunning(run.id, RunStatus.CANCELLED, now = clock.millis())
            }
            return
        }
        if (messageId != null) {
            runCatching { chatEvents.notifyChanged(schedule.threadId) }
            runCatching { notifier.notify(schedule.threadId, schedule.title, text, messageId.toInt()) }
        }
        enqueueNextSafely(completion)
    }

    private fun parkRun(
        schedule: Schedule,
        run: ScheduleRun,
        input: ScheduleWorkerInput,
    ) {
        val completion = runCatching {
            scheduleStore.finishRunAndAdvance(
                runId = run.id,
                scheduleId = schedule.id,
                revision = input.revision,
                status = RunStatus.PARKED,
                now = clock.millis(),
            )
        }.getOrNull()
        if (completion == null) {
            runCatching {
                scheduleStore.finishRunIfRunning(run.id, RunStatus.CANCELLED, now = clock.millis())
            }
            return
        }
        enqueueNextSafely(completion)
    }

    private fun completeNoReply(
        schedule: Schedule,
        run: ScheduleRun,
        input: ScheduleWorkerInput,
    ) {
        val completion = runCatching {
            scheduleStore.finishRunAndAdvance(
                runId = run.id,
                scheduleId = schedule.id,
                revision = input.revision,
                status = RunStatus.SUCCEEDED,
                now = clock.millis(),
            )
        }.getOrNull()
        if (completion == null) {
            runCatching {
                scheduleStore.finishRunIfRunning(run.id, RunStatus.CANCELLED, now = clock.millis())
            }
            return
        }
        enqueueNextSafely(completion)
    }

    private fun enqueueNextSafely(completion: RunCompletion) {
        if (!completion.shouldEnqueueNext) return
        runCatching { scheduler.enqueueNext(completion.schedule) }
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
                if (updated != null && next != null) {
                    runCatching { scheduler.enqueueNext(updated) }
                }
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

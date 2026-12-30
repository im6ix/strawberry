package ai.strawberry.approval

import ai.strawberry.agent.Capability
import ai.strawberry.agent.ChainCheckpoint
import ai.strawberry.agent.ChainCheckpointCodec
import ai.strawberry.agent.LoopEvent
import ai.strawberry.agent.LoopResume
import ai.strawberry.agent.SentMessage
import ai.strawberry.agent.SpawnProposal
import ai.strawberry.agent.TurnChainResult
import ai.strawberry.agent.TurnChainRunner
import ai.strawberry.agent.canResume
import ai.strawberry.notify.AppPresence
import ai.strawberry.notify.ScheduleNotifier
import ai.strawberry.schedule.RunStatus
import ai.strawberry.schedule.ScheduleMode
import ai.strawberry.schedule.ScheduleStore
import ai.strawberry.store.AgentStore
import ai.strawberry.store.Approval
import ai.strawberry.store.ApprovalAnswerOutcome
import ai.strawberry.store.ApprovalKind
import ai.strawberry.store.ApprovalStatus
import ai.strawberry.store.ApprovalStore
import ai.strawberry.store.ChatEvents
import ai.strawberry.store.ChatStore
import ai.strawberry.store.CheckpointStatus
import ai.strawberry.store.StoredCheckpoint
import java.time.Clock
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import org.json.JSONObject

/** Result of one answer action, used by the UI/worker to refresh or show quiet errors. */
sealed class ApprovalResult {
    data class Completed(val approval: Approval, val answer: String? = null) : ApprovalResult()
    data class ParkedAgain(val approval: Approval, val newApprovalId: Long) : ApprovalResult()
    data class Cancelled(val approval: Approval) : ApprovalResult()
    data class Expired(val approval: Approval) : ApprovalResult()
    data class Enqueued(val approval: Approval) : ApprovalResult()
    data class Rejected(val reason: String) : ApprovalResult()
    data class Dropped(val approval: Approval, val reason: String) : ApprovalResult()
    data class Failed(val approval: Approval, val message: String) : ApprovalResult()
}

/** Outcome of resuming a scheduled background run's parked checkpoint. */
sealed class BackgroundResumeResult {
    data class Answer(val messages: List<SentMessage>) : BackgroundResumeResult()
    data class Parked(val approvalId: Long) : BackgroundResumeResult()
    data class Failed(val reason: String, val technical: String? = null) : BackgroundResumeResult()
}

/** Background scheduling boundary for approval continuations and expiry cleanup. */
interface ApprovalWorkScheduler {
    fun enqueueContinuation(approvalId: Long)
    fun scheduleCleanup()
}

/**
 * Coordinates approval lifecycle across the store, notifications, grants, expiry, and
 * foreground/background continuation execution.
 */
class ApprovalManager(
    private val approvals: ApprovalStore,
    private val agents: AgentStore,
    private val chatStore: ChatStore,
    private val scheduleStore: ScheduleStore?,
    private val notifier: ScheduleNotifier,
    private val presence: AppPresence,
    private val chatEvents: ChatEvents,
    private val scheduler: ApprovalWorkScheduler,
    private val clock: Clock = Clock.systemDefaultZone(),
    private val backgroundResume: (suspend (
        Approval,
        ChainCheckpoint,
        LoopResume,
        (LoopEvent) -> Unit,
    ) -> BackgroundResumeResult)? = null,
    private val localResume: (suspend (Long, (LoopEvent) -> Unit) -> TurnChainResult)? = null,
) {

    fun onApprovalCreated(approval: Approval) {
        val agentName = agents.get(approval.requestingAgentId)?.name ?: "An agent"
        val spawn = if (approval.capability == Capability.SPAWN_AGENT.key) {
            SpawnProposal.fromJson(approval.payload)
        } else {
            null
        }
        val title = when {
            spawn != null -> "$agentName wants to create ${spawn.name}"
            approval.kind == ApprovalKind.ASK_USER -> "$agentName has a question"
            else -> "$agentName needs permission"
        }
        val body = spawn?.description?.ifBlank { spawn.task } ?: approval.question
        notifier.notifyApproval(
            threadId = approval.threadId,
            approvalId = approval.id,
            title = title,
            body = body,
            agentId = approval.requestingAgentId,
        )
        chatEvents.notifyChanged(approval.threadId)
    }

    /** Lazily expires overdue approvals and clears their checkpoints/notifications. */
    fun expireOverdue(now: Long = clock.millis()): Int {
        val expired = approvals.expireOverdue(now)
        expired.forEach { approval ->
            notifier.cancelApproval(approval.id)
            cleanupBackgroundCheckpoint(approval.id, "approval expired", now)
            chatEvents.notifyChanged(approval.threadId)
        }
        return expired.size
    }

    /** Clears notifications and scheduled parked work for approval cards removed with messages. */
    fun onApprovalCardsRemoved(approvalIds: Collection<Long>, reason: String = "approval removed") {
        if (approvalIds.isEmpty()) return
        val now = clock.millis()
        approvalIds.forEach { approvalId ->
            notifier.cancelApproval(approvalId)
            cleanupBackgroundCheckpoint(approvalId, reason, now)
            approvals.get(approvalId)?.let { approval ->
                chatEvents.notifyChanged(approval.threadId)
            }
        }
    }

    /**
     * Snapshots notifications and parked schedule runs tied to a thread before its rows go away.
     * Returns cleanup to invoke only after the thread deletion transaction commits.
     */
    internal fun prepareThreadDeleteCleanup(threadId: Long): () -> Unit {
        val now = clock.millis()
        val approvalsToClean = approvals.forThread(threadId).map { approval ->
            val background = approvals.checkpointForApproval(approval.id)
                ?.let { backgroundRef(it.payload) }
            approval.id to background
        }
        return {
            approvalsToClean.forEach { (approvalId, background) ->
                notifier.cancelApproval(approvalId)
                if (background != null && !hasOtherActiveCheckpoint(approvalId, background)) {
                    scheduleStore?.finishParkedRun(
                        runId = background.scheduleRunId,
                        status = RunStatus.CANCELLED,
                        error = "thread deleted",
                        now = now,
                    )
                }
            }
        }
    }

    /** Deletes a thread after cancelling its approvals, notifications, and parked schedule runs. */
    fun deleteThread(threadId: Long) {
        val wiredToStore = chatStore.onBeforeThreadDelete != null
        val cleanup = if (!wiredToStore) prepareThreadDeleteCleanup(threadId) else null
        chatStore.deleteThread(threadId)
        if (!wiredToStore) {
            cleanup?.invoke()
            chatEvents.notifyChanged(threadId)
        }
    }

    /** Cancels pending/active approvals requested by an agent once its record is removed. */
    fun cancelForAgent(agentId: Long, reason: String = "agent deleted") {
        val now = clock.millis()
        approvals.forRequestingAgent(agentId).forEach { approval ->
            val pending = approval.status == ApprovalStatus.PENDING
            if (!pending && approvals.activeCheckpoint(approval.id) == null) return@forEach
            notifier.cancelApproval(approval.id)
            val cancelled = approvals.cancelPendingOrActive(approval.id, now)
            cleanupBackgroundCheckpoint(approval.id, reason, now)
            if (cancelled != null) chatEvents.notifyChanged(approval.threadId)
        }
    }

    /** Cancels pending/unresumed parked approvals and runs belonging to a changed schedule. */
    fun cancelForSchedule(scheduleId: Long, reason: String = "schedule changed") {
        if (scheduleId <= 0L) return
        val now = clock.millis()
        val cancellable = approvals.activeCheckpoints() +
            approvals.checkpointsWithStatus(CheckpointStatus.RESUMED).filter { stored ->
                val background = backgroundRef(stored.payload) ?: return@filter false
                scheduleStore?.getRun(background.scheduleRunId)?.status == RunStatus.PARKED
            }
        val approvalIds = cancellable.mapNotNull { stored ->
            val background = backgroundRef(stored.payload) ?: return@mapNotNull null
            if (background.scheduleId != scheduleId) return@mapNotNull null
            stored.approvalId
        }.distinct()
        approvalIds.forEach { approvalId ->
            approvals.cancelPendingOrActive(approvalId, now)
            notifier.cancelApproval(approvalId)
            cleanupBackgroundCheckpoint(approvalId, reason, now)
            approvals.get(approvalId)?.let { approval ->
                chatEvents.notifyChanged(approval.threadId)
            }
        }
    }

    /**
     * Recovers continuations interrupted by process death. Answered approvals whose checkpoint
     * is still ACTIVE never started executing (for example while queued behind another run), so
     * their continuation is re-enqueued. Stale RESUMED checkpoints are cancelled along with any
     * parked background run, since that resume may have partially executed. Also cleans any
     * active checkpoint whose approval is gone or no longer active.
     */
    fun recoverInterruptedResumes(now: Long = clock.millis()): Int {
        var recovered = 0
        approvals.activeCheckpoints().forEach { stored ->
            val approval = approvals.get(stored.approvalId)
            if (approval == null) {
                if (cancelActiveCheckpoint(stored, "approval no longer exists", now)) recovered++
                return@forEach
            }
            when (approval.status) {
                ApprovalStatus.ANSWERED -> {
                    val state = loadResumeState(approval.id, approval, now)
                    when (state) {
                        is ResumeState.Ready -> {
                            scheduler.enqueueContinuation(approval.id)
                            recovered++
                        }
                        is ResumeState.Stopped -> recovered++
                    }
                }
                ApprovalStatus.CANCELLED, ApprovalStatus.EXPIRED -> {
                    if (cancelActiveCheckpoint(stored, "approval is no longer active", now)) {
                        recovered++
                    }
                }
                ApprovalStatus.PENDING -> Unit
            }
        }
        approvals.checkpointsWithStatus(CheckpointStatus.RESUMED).forEach { stored ->
            val background = backgroundRef(stored.payload) ?: return@forEach
            if (recoverStaleResumed(stored, background, now)) recovered++
        }
        return recovered
    }

    /**
     * Transitions an approval out of pending and resumes its continuation when the app is
     * foreground (or an explicit foreground runner is supplied); otherwise queues a worker.
     */
    suspend fun answerAndResume(
        approvalId: Long,
        option: String,
        emit: (LoopEvent) -> Unit = {},
        runner: TurnChainRunner? = null,
        onStateChanged: () -> Unit = {},
        beforeResume: suspend () -> Unit = {},
    ): ApprovalResult {
        expireOverdue()
        val now = clock.millis()
        return when (val outcome = approvals.answer(approvalId, option, now)) {
            is ApprovalAnswerOutcome.Rejected -> ApprovalResult.Rejected(outcome.reason)
            is ApprovalAnswerOutcome.Expired -> {
                notifier.cancelApproval(approvalId)
                cleanupBackgroundCheckpoint(approvalId, "approval expired", now)
                chatEvents.notifyChanged(outcome.approval.threadId)
                ApprovalResult.Expired(outcome.approval)
            }
            is ApprovalAnswerOutcome.Cancelled -> {
                notifier.cancelApproval(approvalId)
                cleanupBackgroundCheckpoint(approvalId, "approval cancelled", now)
                chatEvents.notifyChanged(outcome.approval.threadId)
                onStateChanged()
                ApprovalResult.Cancelled(outcome.approval)
            }
            is ApprovalAnswerOutcome.Answered -> {
                val approval = outcome.approval
                notifier.cancelApproval(approvalId)
                chatEvents.notifyChanged(approval.threadId)
                onStateChanged()
                if (approvals.activeCheckpoint(approvalId) == null) {
                    return handleMissingActiveCheckpoint(approval, now)
                        ?: ApprovalResult.Completed(approval)
                }
                val initial = loadResumeState(approvalId, approval, now)
                if (initial is ResumeState.Stopped) return initial.result
                val ready = initial as ResumeState.Ready
                val resumeLocally = runner != null || presence.isForeground()
                if (ready.checkpoint.background != null) {
                    if (resumeLocally) {
                        val current = awaitResumeState(ready.approval, beforeResume)
                        if (current is ResumeState.Stopped) return current.result
                        val resumed = current as ResumeState.Ready
                        resumeBackground(resumed.approval, resumed.checkpoint, emit)
                    } else {
                        scheduler.enqueueContinuation(approvalId)
                        ApprovalResult.Enqueued(ready.approval)
                    }
                } else if (runner != null) {
                    val current = awaitResumeState(ready.approval, beforeResume)
                    if (current is ResumeState.Stopped) return current.result
                    val resumed = current as ResumeState.Ready
                    resumeForegroundWithRunner(resumed.approval, runner, emit)
                } else if (resumeLocally && localResume != null) {
                    val current = awaitResumeState(ready.approval, beforeResume)
                    if (current is ResumeState.Stopped) return current.result
                    val resumed = current as ResumeState.Ready
                    resumeForegroundLocally(resumed.approval, emit)
                } else {
                    scheduler.enqueueContinuation(approvalId)
                    ApprovalResult.Enqueued(ready.approval)
                }
            }
        }
    }

    /** Worker entry point: resumes an already-answered approval checkpoint in the background. */
    suspend fun resumeAnswered(
        approvalId: Long,
        emit: (LoopEvent) -> Unit = {},
        runner: TurnChainRunner? = null,
    ): ApprovalResult {
        expireOverdue()
        val approval = approvals.get(approvalId)
            ?: return ApprovalResult.Rejected("approval not found")
        if (approval.status != ApprovalStatus.ANSWERED) {
            if (approval.status == ApprovalStatus.EXPIRED) return ApprovalResult.Expired(approval)
            if (approval.status == ApprovalStatus.CANCELLED) return ApprovalResult.Cancelled(approval)
            return ApprovalResult.Rejected("approval is still pending")
        }
        if (approvals.activeCheckpoint(approvalId) == null) {
            return handleMissingActiveCheckpoint(approval, clock.millis())
                ?: ApprovalResult.Completed(approval)
        }
        val initial = loadResumeState(approvalId, approval, clock.millis())
        if (initial is ResumeState.Stopped) return initial.result
        val ready = initial as ResumeState.Ready
        return if (ready.checkpoint.background != null) {
            resumeBackground(ready.approval, ready.checkpoint, emit)
        } else if (runner != null) {
            resumeForegroundWithRunner(ready.approval, runner, emit)
        } else if (localResume != null) {
            resumeForegroundLocally(ready.approval, emit)
        } else {
            approvals.markCheckpoint(ready.approval.id, CheckpointStatus.CANCELLED)
            cleanupBackgroundCheckpoint(ready.approval.id, "no runner is available", clock.millis())
            ApprovalResult.Dropped(ready.approval, "no runner is available")
        }
    }

    private suspend fun awaitResumeState(
        approval: Approval,
        beforeResume: suspend () -> Unit,
    ): ResumeState {
        awaitBeforeResume(approval, beforeResume)
        return loadResumeState(approval.id, approval, clock.millis())
    }

    private suspend fun awaitBeforeResume(
        approval: Approval,
        beforeResume: suspend () -> Unit,
    ) {
        try {
            beforeResume()
        } catch (e: CancellationException) {
            withContext(NonCancellable) {
                approvals.markCheckpoint(approval.id, CheckpointStatus.CANCELLED)
                cleanupBackgroundCheckpoint(approval.id, "cancelled", clock.millis())
            }
            throw e
        }
    }

    private fun loadResumeState(
        approvalId: Long,
        fallbackApproval: Approval,
        now: Long,
    ): ResumeState {
        val approval = approvals.get(approvalId)
            ?: return ResumeState.Stopped(
                ApprovalResult.Dropped(fallbackApproval, "approval no longer exists"),
            )
        when (approval.status) {
            ApprovalStatus.CANCELLED ->
                return ResumeState.Stopped(ApprovalResult.Cancelled(approval))
            ApprovalStatus.EXPIRED ->
                return ResumeState.Stopped(ApprovalResult.Expired(approval))
            ApprovalStatus.PENDING ->
                return ResumeState.Stopped(
                    ApprovalResult.Dropped(approval, "approval is no longer answered"),
                )
            ApprovalStatus.ANSWERED -> Unit
        }
        val stored = approvals.activeCheckpoint(approvalId)
            ?: return ResumeState.Stopped(
                ApprovalResult.Dropped(approval, "checkpoint is no longer active"),
            )
        val checkpoint = ChainCheckpointCodec.decode(stored.payload)
        if (checkpoint == null) {
            approvals.markCheckpoint(approvalId, CheckpointStatus.CANCELLED)
            return ResumeState.Stopped(
                ApprovalResult.Dropped(approval, "checkpoint could not be read"),
            )
        }
        if (!isResumable(approval, checkpoint)) {
            approvals.markCheckpoint(approvalId, CheckpointStatus.CANCELLED)
            cleanupBackgroundCheckpoint(approvalId, "thread, agent, or schedule is no longer valid", now)
            return ResumeState.Stopped(
                ApprovalResult.Dropped(approval, "thread, agent, or schedule is no longer valid"),
            )
        }
        return ResumeState.Ready(approval, checkpoint)
    }

    private fun decisionFor(approval: Approval): LoopResume = when (approval.kind) {
        ApprovalKind.ASK_USER -> LoopResume.Answer(approval.answer.orEmpty())
        ApprovalKind.POLICY_GATE -> LoopResume.ExecuteApproved
    }

    private fun isResumable(approval: Approval, checkpoint: ChainCheckpoint): Boolean {
        if (!checkpoint.canResume(chatStore, agents, approval)) return false
        val background = checkpoint.background ?: return true
        val schedules = scheduleStore ?: return false
        val schedule = schedules.get(background.scheduleId) ?: return false
        if (schedule.revision != background.revision) return false
        if (schedule.threadId != checkpoint.threadId) return false
        val run = schedules.getRun(background.scheduleRunId) ?: return false
        return run.status == RunStatus.PARKED
    }

    private suspend fun resumeForegroundWithRunner(
        approval: Approval,
        runner: TurnChainRunner,
        emit: (LoopEvent) -> Unit,
    ): ApprovalResult {
        return try {
            val result = runner.resumeApproval(approval.id, emit)
            if (result.parked && result.approvalId != null) {
                val next = approvals.get(result.approvalId)
                if (next != null) {
                    ApprovalResult.ParkedAgain(approval, next.id)
                } else {
                    ApprovalResult.Completed(approval, result.answers.lastOrNull()?.content)
                }
            } else {
                ApprovalResult.Completed(approval, result.answers.lastOrNull()?.content)
            }
        } catch (e: CancellationException) {
            withContext(NonCancellable) {
                approvals.markCheckpoint(approval.id, CheckpointStatus.CANCELLED)
                cleanupBackgroundCheckpoint(approval.id, "cancelled", clock.millis())
            }
            throw e
        } catch (e: Exception) {
            approvals.markCheckpoint(approval.id, CheckpointStatus.CANCELLED)
            chatEvents.notifyChanged(approval.threadId)
            ApprovalResult.Failed(approval, e.message ?: "run failed")
        }
    }

    private suspend fun resumeForegroundLocally(
        approval: Approval,
        emit: (LoopEvent) -> Unit,
    ): ApprovalResult {
        val resume = localResume
            ?: return ApprovalResult.Dropped(approval, "no runner is available")
        return try {
            val result = resume(approval.id, emit)
            if (result.parked && result.approvalId != null) {
                ApprovalResult.ParkedAgain(approval, result.approvalId)
            } else {
                ApprovalResult.Completed(approval, result.answers.lastOrNull()?.content)
            }
        } catch (e: CancellationException) {
            withContext(NonCancellable) {
                approvals.markCheckpoint(approval.id, CheckpointStatus.CANCELLED)
                cleanupBackgroundCheckpoint(approval.id, "cancelled", clock.millis())
            }
            throw e
        } catch (e: Exception) {
            approvals.markCheckpoint(approval.id, CheckpointStatus.CANCELLED)
            chatEvents.notifyChanged(approval.threadId)
            ApprovalResult.Failed(approval, e.message ?: "run failed")
        }
    }

    private suspend fun resumeBackground(
        approval: Approval,
        checkpoint: ChainCheckpoint,
        emit: (LoopEvent) -> Unit,
    ): ApprovalResult {
        val resume = backgroundResume
            ?: return ApprovalResult.Dropped(approval, "background resume is not configured")
        val state = loadResumeState(approval.id, approval, clock.millis())
        if (state is ResumeState.Stopped) return state.result
        val ready = state as ResumeState.Ready
        val currentApproval = ready.approval
        val currentCheckpoint = ready.checkpoint
        if (currentCheckpoint !== checkpoint && currentCheckpoint != checkpoint) {
            return ApprovalResult.Dropped(currentApproval, "checkpoint changed before resume")
        }
        val background = currentCheckpoint.background
            ?: return ApprovalResult.Dropped(
                currentApproval,
                "checkpoint is no longer a background continuation",
            )
        if (!approvals.claimActiveCheckpoint(currentApproval.id)) {
            val stopped = loadResumeState(currentApproval.id, currentApproval, clock.millis())
            return (stopped as? ResumeState.Stopped)?.result
                ?: ApprovalResult.Dropped(currentApproval, "checkpoint is no longer active")
        }
        val decision = decisionFor(currentApproval)
        return try {
            when (val outcome = resume(currentApproval, currentCheckpoint, decision, emit)) {
                is BackgroundResumeResult.Answer -> {
                    deliverBackgroundAnswer(currentApproval, currentCheckpoint, outcome.messages)
                }
                is BackgroundResumeResult.Parked -> {
                    ApprovalResult.ParkedAgain(currentApproval, outcome.approvalId)
                }
                is BackgroundResumeResult.Failed -> {
                    deliverBackgroundFailure(
                        currentApproval,
                        currentCheckpoint,
                        outcome.reason,
                        outcome.technical,
                    )
                }
            }
        } catch (e: CancellationException) {
            withContext(NonCancellable) {
                approvals.markCheckpoint(currentApproval.id, CheckpointStatus.CANCELLED)
                scheduleStore?.finishParkedRun(
                    runId = background.scheduleRunId,
                    status = RunStatus.CANCELLED,
                    error = "cancelled",
                    now = clock.millis(),
                )
            }
            throw e
        } catch (e: Exception) {
            deliverBackgroundFailure(
                approval = currentApproval,
                checkpoint = currentCheckpoint,
                reason = "something went wrong",
                technical = e.message,
            )
        }
    }

    private fun deliverBackgroundAnswer(
        approval: Approval,
        checkpoint: ChainCheckpoint,
        messages: List<SentMessage>,
    ): ApprovalResult {
        stoppedDeliveryResult(approval, checkpoint)?.let { return it }
        val background = checkpoint.background
        if (background != null && scheduleStore != null) {
            val run = scheduleStore.getRun(background.scheduleRunId)
            if (run == null || run.status != RunStatus.PARKED) {
                approvals.markCheckpoint(approval.id, CheckpointStatus.CANCELLED)
                return ApprovalResult.Dropped(approval, "scheduled run is no longer parked")
            }
        }
        val schedule = background?.let { scheduleStore?.get(it.scheduleId) }
        if (background == null || schedule == null || !chatStore.threadExists(schedule.threadId)) {
            approvals.markCheckpoint(approval.id, CheckpointStatus.CANCELLED)
            if (background != null) {
                scheduleStore?.finishParkedRun(
                    runId = background.scheduleRunId,
                    status = RunStatus.CANCELLED,
                    error = "schedule or thread no longer exists",
                    now = clock.millis(),
                )
            }
            return ApprovalResult.Dropped(approval, "schedule or thread no longer exists")
        }
        val now = clock.millis()
        if (schedule.revision != background.revision) {
            scheduleStore?.finishParkedRun(
                runId = background.scheduleRunId,
                status = RunStatus.CANCELLED,
                error = "schedule changed",
                now = now,
            )
            approvals.markCheckpoint(approval.id, CheckpointStatus.CANCELLED)
            return ApprovalResult.Dropped(approval, "schedule changed")
        }
        val cleaned = messages
            .map { it.copy(content = it.content.trim()) }
            .filter { it.content.isNotEmpty() }
        if (schedule.mode == ScheduleMode.MONITOR &&
            (cleaned.isEmpty() || cleaned.all { it.content.equals("NO_REPLY", ignoreCase = true) })
        ) {
            scheduleStore?.finishParkedRun(
                runId = background.scheduleRunId,
                status = RunStatus.SUCCEEDED,
                now = now,
            )
            approvals.markCheckpoint(approval.id, CheckpointStatus.RESUMED)
            return ApprovalResult.Completed(approval, null)
        }
        if (cleaned.isEmpty()) {
            return deliverBackgroundFailure(
                approval = approval,
                checkpoint = checkpoint,
                reason = "no answer was returned",
                technical = "empty answer",
            )
        }
        val defaultSender = schedule.agentId.takeIf { it > 0L }
            ?: chatStore.threadOwnerAgentId(schedule.threadId)
            ?: approval.requestingAgentId
        val deliveredIds = mutableListOf<Long>()
        val newlySavedIds = mutableListOf<Long>()
        var saveFailed = false
        for (message in cleaned) {
            val existing = message.messageId
            if (existing != null) {
                deliveredIds += existing
                continue
            }
            val sender = message.agentId.takeIf { it > 0L } ?: defaultSender
            val id = runCatching {
                chatStore.saveAgentMessage(schedule.threadId, sender, "assistant", message.content)
            }.getOrNull()
            if (id == null) {
                saveFailed = true
                break
            }
            deliveredIds += id
            newlySavedIds += id
        }
        if (saveFailed) {
            newlySavedIds.forEach { id -> runCatching { chatStore.deleteMessage(id) } }
            deliveredIds.removeAll(newlySavedIds.toSet())
        }
        if (saveFailed || deliveredIds.isEmpty()) {
            scheduleStore?.finishParkedRun(
                runId = background.scheduleRunId,
                status = RunStatus.FAILED,
                error = "chat message could not be saved",
                now = now,
            )
            approvals.markCheckpoint(approval.id, CheckpointStatus.CANCELLED)
            return ApprovalResult.Failed(approval, "chat message could not be saved")
        }
        val messageId = deliveredIds.last()
        val lastText = cleaned.last().content
        val lastSender = cleaned.last().agentId.takeIf { it > 0L } ?: defaultSender
        scheduleStore?.finishParkedRun(
            runId = background.scheduleRunId,
            status = RunStatus.SUCCEEDED,
            messageId = messageId,
            now = now,
        )
        approvals.markCheckpoint(approval.id, CheckpointStatus.RESUMED)
        runCatching { chatEvents.notifyChanged(schedule.threadId) }
        runCatching {
            notifier.notify(schedule.threadId, lastSender, schedule.title, lastText, messageId.toInt())
        }
        return ApprovalResult.Completed(approval, lastText)
    }

    private fun deliverBackgroundFailure(
        approval: Approval,
        checkpoint: ChainCheckpoint,
        reason: String,
        technical: String?,
    ): ApprovalResult {
        stoppedDeliveryResult(approval, checkpoint)?.let { return it }
        val background = checkpoint.background
        if (background != null && scheduleStore != null) {
            val run = scheduleStore.getRun(background.scheduleRunId)
            if (run == null || run.status != RunStatus.PARKED) {
                approvals.markCheckpoint(approval.id, CheckpointStatus.CANCELLED)
                return ApprovalResult.Dropped(approval, "scheduled run is no longer parked")
            }
        }
        val schedule = background?.let { scheduleStore?.get(it.scheduleId) }
        if (background == null || schedule == null || !chatStore.threadExists(schedule.threadId)) {
            approvals.markCheckpoint(approval.id, CheckpointStatus.CANCELLED)
            if (background != null) {
                scheduleStore?.finishParkedRun(
                    runId = background.scheduleRunId,
                    status = RunStatus.CANCELLED,
                    error = "schedule or thread no longer exists",
                    now = clock.millis(),
                )
            }
            return ApprovalResult.Dropped(approval, "schedule or thread no longer exists")
        }
        val now = clock.millis()
        if (schedule.revision != background.revision) {
            scheduleStore?.finishParkedRun(
                runId = background.scheduleRunId,
                status = RunStatus.CANCELLED,
                error = "schedule changed",
                now = now,
            )
            approvals.markCheckpoint(approval.id, CheckpointStatus.CANCELLED)
            return ApprovalResult.Dropped(approval, "schedule changed")
        }
        val message = "I couldn't run \"${schedule.title}\" because ${reason.trimEnd('.')}."
        val sender = schedule.agentId.takeIf { it > 0L }
            ?: chatStore.threadOwnerAgentId(schedule.threadId)
            ?: approval.requestingAgentId
        val messageId = runCatching {
            chatStore.saveAgentMessage(schedule.threadId, sender, "assistant", message)
        }.getOrNull()
        scheduleStore?.finishParkedRun(
            runId = background.scheduleRunId,
            status = RunStatus.FAILED,
            error = technical ?: reason,
            messageId = messageId,
            now = now,
        )
        approvals.markCheckpoint(approval.id, CheckpointStatus.RESUMED)
        if (messageId != null) {
            runCatching { chatEvents.notifyChanged(schedule.threadId) }
            runCatching { notifier.notify(schedule.threadId, sender, schedule.title, message, messageId.toInt()) }
        }
        return ApprovalResult.Failed(approval, message)
    }

    private fun stoppedDeliveryResult(
        approval: Approval,
        checkpoint: ChainCheckpoint,
    ): ApprovalResult? {
        val current = approvals.get(approval.id)
        val result = when {
            current == null -> ApprovalResult.Dropped(approval, "approval no longer exists")
            current.status == ApprovalStatus.CANCELLED -> ApprovalResult.Cancelled(current)
            current.status == ApprovalStatus.EXPIRED -> ApprovalResult.Expired(current)
            current.status == ApprovalStatus.PENDING ->
                ApprovalResult.Dropped(current, "approval is no longer answered")
            else -> return null
        }
        checkpoint.background?.let { background ->
            val ref = BackgroundRef(background.scheduleId, background.scheduleRunId)
            if (!hasOtherActiveCheckpoint(approval.id, ref)) {
                scheduleStore?.finishParkedRun(
                    runId = background.scheduleRunId,
                    status = RunStatus.CANCELLED,
                    error = "approval is no longer active",
                    now = clock.millis(),
                )
            }
        }
        return result
    }

    private fun handleMissingActiveCheckpoint(approval: Approval, now: Long): ApprovalResult? {
        val stored = approvals.checkpointForApproval(approval.id) ?: return null
        if (stored.status != CheckpointStatus.RESUMED) return null
        val background = backgroundRef(stored.payload) ?: return null
        if (!recoverStaleResumed(stored, background, now)) return null
        return ApprovalResult.Dropped(approval, "background continuation was interrupted")
    }

    private fun cancelActiveCheckpoint(
        stored: StoredCheckpoint,
        error: String,
        now: Long,
    ): Boolean {
        val updated = approvals.markCheckpoint(stored.approvalId, CheckpointStatus.CANCELLED)
        val background = backgroundRef(stored.payload)
        if (background != null && !hasOtherActiveCheckpoint(stored.approvalId, background)) {
            scheduleStore?.finishParkedRun(
                runId = background.scheduleRunId,
                status = RunStatus.CANCELLED,
                error = error,
                now = now,
            )
        }
        return updated
    }

    private fun recoverStaleResumed(
        stored: StoredCheckpoint,
        background: BackgroundRef,
        now: Long,
    ): Boolean {
        val schedules = scheduleStore ?: return false
        val run = schedules.getRun(background.scheduleRunId) ?: return false
        if (run.status != RunStatus.PARKED) return false
        if (hasOtherActiveCheckpoint(stored.approvalId, background)) return false
        val cancelled = schedules.finishParkedRun(
            runId = background.scheduleRunId,
            status = RunStatus.CANCELLED,
            error = "interrupted",
            now = now,
        )
        if (!cancelled) return false
        approvals.markCheckpoint(stored.approvalId, CheckpointStatus.CANCELLED)
        return true
    }

    private data class BackgroundRef(val scheduleId: Long, val scheduleRunId: Long)

    private fun backgroundRef(payload: String): BackgroundRef? {
        val background = runCatching {
            JSONObject(payload).optJSONObject("background")
        }.getOrNull() ?: return null
        val scheduleId = background.optLong("scheduleId", -1L)
        val runId = background.optLong("scheduleRunId", -1L)
        if (scheduleId <= 0L || runId <= 0L) return null
        return BackgroundRef(scheduleId, runId)
    }

    private fun hasOtherActiveCheckpoint(
        approvalId: Long,
        background: BackgroundRef,
    ): Boolean = approvals.activeCheckpoints().any { stored ->
        stored.approvalId != approvalId &&
            backgroundRef(stored.payload)?.let { other ->
                other.scheduleId == background.scheduleId &&
                    other.scheduleRunId == background.scheduleRunId
            } == true
    }

    private sealed class ResumeState {
        data class Ready(val approval: Approval, val checkpoint: ChainCheckpoint) : ResumeState()
        data class Stopped(val result: ApprovalResult) : ResumeState()
    }

    private fun cleanupBackgroundCheckpoint(approvalId: Long, error: String, now: Long) {
        val stored = approvals.checkpointForApproval(approvalId) ?: return
        val background = backgroundRef(stored.payload) ?: return
        // A historical resumed checkpoint may belong to a run now reparked on a newer
        // approval; only cancel the parked run when no other active checkpoint owns it.
        if (hasOtherActiveCheckpoint(approvalId, background)) return
        scheduleStore?.finishParkedRun(
            runId = background.scheduleRunId,
            status = RunStatus.CANCELLED,
            error = error,
            now = now,
        )
    }
}

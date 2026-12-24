package ai.strawberry.schedule

import ai.strawberry.store.AgentStore
import ai.strawberry.store.ChatStore
import android.content.ContentValues
import android.content.Context
import java.util.Collections

/** Persists schedules, their run history, revisions, and verified monitor baselines. */
class ScheduleStore(context: Context) {

    /** Run ids owned by this process/store instance; older RUNNING rows are interrupted leftovers. */
    private val liveRunIds: MutableSet<Long> = Collections.synchronizedSet(mutableSetOf())
    private val appContext = context.applicationContext
    private val database = ScheduleDatabase(appContext)
    private val runStore = ScheduleRunStore(database, liveRunIds)
    private val chats by lazy { ChatStore(appContext) }
    private val agents by lazy { AgentStore(appContext) }

    init {
        if (database.hasLegacyOwnershipRows()) {
            database.backfillOwnership(agents.strawberry().id)
        }
    }

    fun create(
        chatId: Long,
        title: String,
        prompt: String,
        kind: ScheduleKind,
        cron: String?,
        runAt: Long?,
        timeZone: String,
        mode: ScheduleMode,
        modelId: String,
        nextRunAt: Long?,
        baseline: Observation?,
        now: Long,
        agentId: Long? = null,
        threadId: Long? = null,
    ): Schedule {
        val resolvedThreadId = threadId ?: chatId
        val resolvedAgentId = agentId?.takeIf { it > 0L }
            ?: chats.threadOwnerAgentId(resolvedThreadId)
            ?: agents.strawberry().id
        val values = ContentValues().apply {
            put("chat_id", resolvedThreadId)
            put("agent_id", resolvedAgentId)
            put("thread_id", resolvedThreadId)
            put("title", title)
            put("prompt", prompt)
            put("kind", kind.db())
            putNullableString("cron", cron)
            putNullableLong("run_at", runAt)
            put("time_zone", timeZone)
            put("mode", mode.db())
            put("model_id", modelId)
            put("enabled", 1)
            put("revision", 1)
            putNullableLong("next_run_at", nextRunAt)
            put("created_at", now)
            put("updated_at", now)
            putNull("completed_at")
            putBaseline(baseline)
        }
        val id = database.writableDatabase.insertOrThrow("schedules", null, values)
        return checkNotNull(get(id)) { "schedule $id was not created" }
    }

    fun get(id: Long): Schedule? = database.getSchedule(id)

    /** Main direct thread for an agent; used to default agent-created schedules to its home. */
    fun mainThreadId(agentId: Long): Long? =
        if (agentId <= 0L) null else runCatching { chats.mainThread(agentId).id }.getOrNull()

    fun list(): List<Schedule> = database.listSchedules()

    fun update(schedule: Schedule): Schedule {
        val updated = database.writableDatabase.update(
            "schedules",
            schedule.toValues(),
            "id = ?",
            arrayOf(schedule.id.toString()),
        )
        check(updated == 1) { "schedule ${schedule.id} was not found" }
        return schedule
    }

    /** Updates a schedule and cancels any in-flight run atomically, e.g. for pause/edit. */
    fun updateAndCancelActiveRuns(schedule: Schedule, now: Long): Schedule {
        val db = database.writableDatabase
        val activeIds = mutableListOf<Long>()
        db.beginTransaction()
        try {
            db.query(
                "schedule_runs",
                arrayOf("id"),
                "schedule_id = ? AND status IN (?, ?)",
                arrayOf(schedule.id.toString(), RunStatus.RUNNING.db(), RunStatus.PARKED.db()),
                null,
                null,
                null,
            ).use { cursor -> while (cursor.moveToNext()) activeIds += cursor.getLong(0) }

            val updated = db.update(
                "schedules",
                schedule.toValues(),
                "id = ?",
                arrayOf(schedule.id.toString()),
            )
            check(updated == 1) { "schedule ${schedule.id} was not found" }
            if (activeIds.isNotEmpty()) {
                val runValues = ContentValues().apply {
                    put("finished_at", now)
                    put("status", RunStatus.CANCELLED.db())
                    putNull("error")
                }
                db.update(
                    "schedule_runs",
                    runValues,
                    "schedule_id = ? AND status IN (?, ?)",
                    arrayOf(schedule.id.toString(), RunStatus.RUNNING.db(), RunStatus.PARKED.db()),
                )
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        liveRunIds.removeAll(activeIds.toSet())
        return schedule
    }

    fun advanceSchedule(
        id: Long,
        revision: Int,
        nextRunAt: Long?,
        enabled: Boolean,
        completedAt: Long?,
        now: Long,
    ): Schedule? {
        val values = ContentValues().apply {
            putNullableLong("next_run_at", nextRunAt)
            put("enabled", if (enabled) 1 else 0)
            putNullableLong("completed_at", completedAt)
            put("updated_at", now)
        }
        val updated = database.writableDatabase.update(
            "schedules",
            values,
            "id = ? AND revision = ?",
            arrayOf(id.toString(), revision.toString()),
        )
        return if (updated == 1) get(id) else null
    }

    fun delete(id: Long) {
        database.writableDatabase.apply {
            beginTransaction()
            try {
                delete("schedule_runs", "schedule_id = ?", arrayOf(id.toString()))
                delete("schedules", "id = ?", arrayOf(id.toString()))
                setTransactionSuccessful()
            } finally {
                endTransaction()
            }
        }
    }

    fun clearAll() {
        database.writableDatabase.apply {
            beginTransaction()
            try {
                delete("schedule_runs", null, null)
                delete("schedules", null, null)
                setTransactionSuccessful()
            } finally {
                endTransaction()
            }
        }
    }

    fun startRun(scheduleId: Long, revision: Int, scheduledFor: Long, now: Long): ScheduleRun =
        runStore.startRun(scheduleId, revision, scheduledFor, now)

    fun recordSkippedRun(scheduleId: Long, revision: Int, scheduledFor: Long, now: Long): ScheduleRun =
        runStore.recordSkippedRun(scheduleId, revision, scheduledFor, now)

    fun recordObservation(runId: Long, scheduleId: Long, observation: Observation, now: Long): Boolean =
        runStore.recordObservation(runId, scheduleId, observation, now)

    fun finishRun(
        runId: Long,
        status: RunStatus,
        error: String? = null,
        messageId: Long? = null,
        now: Long,
    ): ScheduleRun = runStore.finishRun(runId, status, error, messageId, now)

    fun finishRunIfRunning(
        runId: Long,
        status: RunStatus,
        error: String? = null,
        messageId: Long? = null,
        now: Long,
    ): Boolean = runStore.finishRunIfRunning(runId, status, error, messageId, now)

    fun finishRunAndAdvance(
        runId: Long,
        scheduleId: Long,
        revision: Int,
        status: RunStatus,
        error: String? = null,
        messageId: Long? = null,
        now: Long,
    ): RunCompletion? = runStore.finishRunAndAdvance(
        runId = runId,
        scheduleId = scheduleId,
        revision = revision,
        status = status,
        error = error,
        messageId = messageId,
        now = now,
    )

    fun finishParkedRun(
        runId: Long,
        status: RunStatus,
        error: String? = null,
        messageId: Long? = null,
        now: Long,
    ): Boolean = runStore.finishParkedRun(runId, status, error, messageId, now)

    fun recoverInterruptedRuns(now: Long): Int = runStore.recoverInterruptedRuns(now)

    fun getRun(id: Long): ScheduleRun? = database.getRun(id)

    fun runs(scheduleId: Long): List<ScheduleRun> = database.runs(scheduleId)

    fun latestRun(scheduleId: Long): ScheduleRun? = database.latestRun(scheduleId)

    fun activeRun(scheduleId: Long): ScheduleRun? = database.activeRun(scheduleId)
}

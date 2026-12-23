package ai.strawberry.schedule

import android.content.ContentValues
import java.time.Instant
import java.time.ZoneId

/** Persists run records, observations, atomic completion, and live-run recovery. */
internal class ScheduleRunStore(
    private val database: ScheduleDatabase,
    private val liveRunIds: MutableSet<Long>,
) {

    fun startRun(scheduleId: Long, revision: Int, scheduledFor: Long, now: Long): ScheduleRun {
        val values = ContentValues().apply {
            put("schedule_id", scheduleId)
            put("revision", revision)
            put("scheduled_for", scheduledFor)
            put("started_at", now)
            putNull("finished_at")
            put("status", RunStatus.RUNNING.db())
            putNull("error")
            putNull("message_id")
            putNull("observation_status")
            putNull("observation_source_url")
            putNull("observation_value")
            putNull("observation_summary")
            putNull("observation_checked_at")
        }
        val id = database.writableDatabase.insertOrThrow("schedule_runs", null, values)
        liveRunIds += id
        return checkNotNull(database.getRun(id)) { "run $id was not created" }
    }

    fun recordSkippedRun(scheduleId: Long, revision: Int, scheduledFor: Long, now: Long): ScheduleRun {
        val values = ContentValues().apply {
            put("schedule_id", scheduleId)
            put("revision", revision)
            put("scheduled_for", scheduledFor)
            put("started_at", now)
            put("finished_at", now)
            put("status", RunStatus.SKIPPED.db())
            putNull("error")
            putNull("message_id")
            putNull("observation_status")
            putNull("observation_source_url")
            putNull("observation_value")
            putNull("observation_summary")
            putNull("observation_checked_at")
        }
        val id = database.writableDatabase.insertOrThrow("schedule_runs", null, values)
        return checkNotNull(database.getRun(id)) { "run $id was not created" }
    }

    fun recordObservation(runId: Long, scheduleId: Long, observation: Observation, now: Long): Boolean {
        val db = database.writableDatabase
        db.beginTransaction()
        try {
            var eligible = false
            var runRevision = 0
            db.query(
                "schedule_runs",
                arrayOf("schedule_id", "status", "observation_status", "revision"),
                "id = ?",
                arrayOf(runId.toString()),
                null,
                null,
                null,
            ).use { cursor ->
                if (cursor.moveToFirst()) {
                    val status = cursor.getString(1)
                    eligible = cursor.getLong(0) == scheduleId &&
                        (status == RunStatus.RUNNING.db() || status == RunStatus.PARKED.db()) &&
                        cursor.isNull(2)
                    runRevision = cursor.getInt(3)
                }
            }
            if (!eligible) return false

            val runValues = ContentValues().apply {
                put("observation_status", observation.status.db())
                put("observation_source_url", observation.sourceUrl)
                putNullableString("observation_value", observation.value)
                put("observation_summary", observation.summary)
                put("observation_checked_at", observation.checkedAt)
            }
            db.update("schedule_runs", runValues, "id = ?", arrayOf(runId.toString()))

            // Only a verified observation replaces the persisted baseline, and only when no
            // newer occurrence has already recorded an observation under the same schedule.
            if (observation.status == ObservationStatus.VERIFIED) {
                val hasNewerObservation = db.query(
                    "schedule_runs",
                    arrayOf("id"),
                    "schedule_id = ? AND id > ? AND observation_status IS NOT NULL",
                    arrayOf(scheduleId.toString(), runId.toString()),
                    null,
                    null,
                    null,
                    "1",
                ).use { it.moveToFirst() }
                if (!hasNewerObservation) {
                    val scheduleValues = ContentValues().apply { putBaseline(observation) }
                    db.update(
                        "schedules",
                        scheduleValues,
                        "id = ? AND revision = ?",
                        arrayOf(scheduleId.toString(), runRevision.toString()),
                    )
                }
            }
            db.setTransactionSuccessful()
            return true
        } finally {
            db.endTransaction()
        }
    }

    fun finishRun(
        runId: Long,
        status: RunStatus,
        error: String? = null,
        messageId: Long? = null,
        now: Long,
    ): ScheduleRun {
        val values = ContentValues().apply {
            put("finished_at", now)
            put("status", status.db())
            putNullableString("error", error)
            putNullableLong("message_id", messageId)
        }
        val updated = database.writableDatabase.update(
            "schedule_runs",
            values,
            "id = ?",
            arrayOf(runId.toString()),
        )
        check(updated == 1) { "run $runId was not found" }
        liveRunIds.remove(runId)
        return checkNotNull(database.getRun(runId)) { "run $runId was not found" }
    }

    /** Cancels a run only while it is still RUNNING; used when delivery lost its race with an edit. */
    fun finishRunIfRunning(
        runId: Long,
        status: RunStatus,
        error: String? = null,
        messageId: Long? = null,
        now: Long,
    ): Boolean {
        val values = ContentValues().apply {
            put("finished_at", now)
            put("status", status.db())
            putNullableString("error", error)
            putNullableLong("message_id", messageId)
        }
        val updated = database.writableDatabase.update(
            "schedule_runs",
            values,
            "id = ? AND status = ?",
            arrayOf(runId.toString(), RunStatus.RUNNING.db()),
        )
        if (updated == 1) liveRunIds.remove(runId)
        return updated == 1
    }

    /**
     * Atomically validates the schedule revision, finishes the run, and advances the schedule.
     * Returns null when the schedule was edited, paused, deleted, or the run is no longer running.
     */
    fun finishRunAndAdvance(
        runId: Long,
        scheduleId: Long,
        revision: Int,
        status: RunStatus,
        error: String? = null,
        messageId: Long? = null,
        now: Long,
    ): RunCompletion? {
        val db = database.writableDatabase
        db.beginTransaction()
        try {
            val run = db.query(
                "schedule_runs",
                null,
                "id = ?",
                arrayOf(runId.toString()),
                null,
                null,
                null,
            ).use { if (it.moveToFirst()) it.toRun() else null } ?: return null
            val schedule = db.query(
                "schedules",
                null,
                "id = ?",
                arrayOf(scheduleId.toString()),
                null,
                null,
                null,
            ).use { if (it.moveToFirst()) it.toSchedule() else null } ?: return null

            if (run.scheduleId != scheduleId || run.revision != revision) return null
            if (run.status != RunStatus.RUNNING) return null
            if (schedule.revision != revision || !schedule.enabled) return null

            val nextRunAt: Long?
            val enabled: Boolean
            val completedAt: Long?
            when (schedule.kind) {
                ScheduleKind.RECURRING -> {
                    nextRunAt = schedule.cron?.let { cron ->
                        CronSchedule.parse(cron).nextAfter(
                            Instant.ofEpochMilli(now),
                            ZoneId.of(schedule.timeZone),
                        )?.toEpochMilli()
                    }
                    enabled = true
                    completedAt = null
                }
                ScheduleKind.ONCE -> {
                    nextRunAt = null
                    enabled = false
                    completedAt = now
                }
            }

            val runValues = ContentValues().apply {
                put("finished_at", now)
                put("status", status.db())
                putNullableString("error", error)
                putNullableLong("message_id", messageId)
            }
            val updatedRun = db.update(
                "schedule_runs",
                runValues,
                "id = ? AND status = ?",
                arrayOf(runId.toString(), RunStatus.RUNNING.db()),
            )
            if (updatedRun != 1) return null

            val scheduleValues = ContentValues().apply {
                putNullableLong("next_run_at", nextRunAt)
                put("enabled", if (enabled) 1 else 0)
                putNullableLong("completed_at", completedAt)
                put("updated_at", now)
            }
            val updatedSchedule = db.update(
                "schedules",
                scheduleValues,
                "id = ? AND revision = ?",
                arrayOf(scheduleId.toString(), revision.toString()),
            )
            if (updatedSchedule != 1) return null

            db.setTransactionSuccessful()
            liveRunIds.remove(runId)
            return RunCompletion(
                run = run.copy(
                    finishedAt = now,
                    status = status,
                    error = error,
                    messageId = messageId,
                ),
                schedule = schedule.copy(
                    nextRunAt = nextRunAt,
                    enabled = enabled,
                    completedAt = completedAt,
                    updatedAt = now,
                ),
                shouldEnqueueNext = schedule.kind == ScheduleKind.RECURRING && nextRunAt != null,
            )
        } finally {
            db.endTransaction()
        }
    }

    /** Updates a run that was parked on an approval once its continuation finishes. */
    fun finishParkedRun(
        runId: Long,
        status: RunStatus,
        error: String? = null,
        messageId: Long? = null,
        now: Long,
    ): Boolean {
        val values = ContentValues().apply {
            put("finished_at", now)
            put("status", status.db())
            putNullableString("error", error)
            putNullableLong("message_id", messageId)
        }
        val updated = database.writableDatabase.update(
            "schedule_runs",
            values,
            "id = ? AND status = ?",
            arrayOf(runId.toString(), RunStatus.PARKED.db()),
        )
        return updated == 1
    }

    /** Marks RUNNING rows that do not belong to this live store instance as interrupted/cancelled. */
    fun recoverInterruptedRuns(now: Long): Int {
        val db = database.writableDatabase
        val staleIds = mutableListOf<Long>()
        db.beginTransaction()
        try {
            db.query(
                "schedule_runs",
                arrayOf("id"),
                "status = ?",
                arrayOf(RunStatus.RUNNING.db()),
                null,
                null,
                null,
            ).use { cursor ->
                while (cursor.moveToNext()) {
                    val id = cursor.getLong(0)
                    if (!liveRunIds.contains(id)) staleIds += id
                }
            }
            if (staleIds.isNotEmpty()) {
                val values = ContentValues().apply {
                    put("finished_at", now)
                    put("status", RunStatus.CANCELLED.db())
                    put("error", "interrupted")
                }
                for (id in staleIds) {
                    db.update(
                        "schedule_runs",
                        values,
                        "id = ? AND status = ?",
                        arrayOf(id.toString(), RunStatus.RUNNING.db()),
                    )
                }
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        return staleIds.size
    }
}

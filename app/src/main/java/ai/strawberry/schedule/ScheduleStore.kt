package ai.strawberry.schedule

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper

/** Persists schedules, their run history, revisions, and verified monitor baselines. */
class ScheduleStore(context: Context) :
    SQLiteOpenHelper(context.applicationContext, DB_NAME, null, DB_VERSION) {

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            "CREATE TABLE schedules (" +
                "id INTEGER PRIMARY KEY AUTOINCREMENT, " +
                "chat_id INTEGER NOT NULL, " +
                "title TEXT NOT NULL, " +
                "prompt TEXT NOT NULL, " +
                "kind TEXT NOT NULL, " +
                "cron TEXT, " +
                "run_at INTEGER, " +
                "time_zone TEXT NOT NULL, " +
                "mode TEXT NOT NULL, " +
                "model_id TEXT NOT NULL, " +
                "enabled INTEGER NOT NULL, " +
                "revision INTEGER NOT NULL, " +
                "next_run_at INTEGER, " +
                "created_at INTEGER NOT NULL, " +
                "updated_at INTEGER NOT NULL, " +
                "completed_at INTEGER, " +
                "baseline_source_url TEXT, " +
                "baseline_value TEXT, " +
                "baseline_summary TEXT, " +
                "baseline_checked_at INTEGER)",
        )
        db.execSQL(
            "CREATE TABLE schedule_runs (" +
                "id INTEGER PRIMARY KEY AUTOINCREMENT, " +
                "schedule_id INTEGER NOT NULL, " +
                "revision INTEGER NOT NULL, " +
                "scheduled_for INTEGER NOT NULL, " +
                "started_at INTEGER NOT NULL, " +
                "finished_at INTEGER, " +
                "status TEXT NOT NULL, " +
                "error TEXT, " +
                "message_id INTEGER, " +
                "observation_status TEXT, " +
                "observation_source_url TEXT, " +
                "observation_value TEXT, " +
                "observation_summary TEXT, " +
                "observation_checked_at INTEGER)",
        )
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit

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
    ): Schedule {
        val values = ContentValues().apply {
            put("chat_id", chatId)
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
        val id = writableDatabase.insertOrThrow("schedules", null, values)
        return checkNotNull(get(id)) { "schedule $id was not created" }
    }

    fun get(id: Long): Schedule? =
        readableDatabase.query("schedules", null, "id = ?", arrayOf(id.toString()), null, null, null)
            .use { if (it.moveToFirst()) it.toSchedule() else null }

    fun list(): List<Schedule> =
        readableDatabase.query("schedules", null, null, null, null, null, "id ASC").use { cursor ->
            buildList { while (cursor.moveToNext()) add(cursor.toSchedule()) }
        }

    fun update(schedule: Schedule): Schedule {
        val values = ContentValues().apply {
            put("chat_id", schedule.chatId)
            put("title", schedule.title)
            put("prompt", schedule.prompt)
            put("kind", schedule.kind.db())
            putNullableString("cron", schedule.cron)
            putNullableLong("run_at", schedule.runAt)
            put("time_zone", schedule.timeZone)
            put("mode", schedule.mode.db())
            put("model_id", schedule.modelId)
            put("enabled", if (schedule.enabled) 1 else 0)
            put("revision", schedule.revision)
            putNullableLong("next_run_at", schedule.nextRunAt)
            put("created_at", schedule.createdAt)
            put("updated_at", schedule.updatedAt)
            putNullableLong("completed_at", schedule.completedAt)
            putBaseline(schedule.baseline)
        }
        val updated = writableDatabase.update("schedules", values, "id = ?", arrayOf(schedule.id.toString()))
        check(updated == 1) { "schedule ${schedule.id} was not found" }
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
        val updated = writableDatabase.update(
            "schedules",
            values,
            "id = ? AND revision = ?",
            arrayOf(id.toString(), revision.toString()),
        )
        return if (updated == 1) get(id) else null
    }

    fun delete(id: Long) {
        writableDatabase.apply {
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
        writableDatabase.apply {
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
        val id = writableDatabase.insertOrThrow("schedule_runs", null, values)
        return checkNotNull(getRun(id)) { "run $id was not created" }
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
        val id = writableDatabase.insertOrThrow("schedule_runs", null, values)
        return checkNotNull(getRun(id)) { "run $id was not created" }
    }

    fun recordObservation(runId: Long, scheduleId: Long, observation: Observation, now: Long): Boolean {
        val db = writableDatabase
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
                    eligible = cursor.getLong(0) == scheduleId &&
                        cursor.getString(1) == RunStatus.RUNNING.db() &&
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

            // Only a verified observation replaces the persisted baseline.
            if (observation.status == ObservationStatus.VERIFIED) {
                val scheduleValues = ContentValues().apply { putBaseline(observation) }
                db.update(
                    "schedules",
                    scheduleValues,
                    "id = ? AND revision = ?",
                    arrayOf(scheduleId.toString(), runRevision.toString()),
                )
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
        val updated = writableDatabase.update("schedule_runs", values, "id = ?", arrayOf(runId.toString()))
        check(updated == 1) { "run $runId was not found" }
        return checkNotNull(getRun(runId)) { "run $runId was not found" }
    }

    fun getRun(id: Long): ScheduleRun? =
        readableDatabase.query("schedule_runs", null, "id = ?", arrayOf(id.toString()), null, null, null)
            .use { if (it.moveToFirst()) it.toRun() else null }

    fun runs(scheduleId: Long): List<ScheduleRun> =
        readableDatabase.query(
            "schedule_runs",
            null,
            "schedule_id = ?",
            arrayOf(scheduleId.toString()),
            null,
            null,
            "id ASC",
        ).use { cursor -> buildList { while (cursor.moveToNext()) add(cursor.toRun()) } }

    fun latestRun(scheduleId: Long): ScheduleRun? =
        readableDatabase.query(
            "schedule_runs",
            null,
            "schedule_id = ?",
            arrayOf(scheduleId.toString()),
            null,
            null,
            "id DESC",
            "1",
        ).use { if (it.moveToFirst()) it.toRun() else null }

    fun activeRun(scheduleId: Long): ScheduleRun? =
        readableDatabase.query(
            "schedule_runs",
            null,
            "schedule_id = ? AND status = ?",
            arrayOf(scheduleId.toString(), RunStatus.RUNNING.db()),
            null,
            null,
            "id DESC",
            "1",
        ).use { if (it.moveToFirst()) it.toRun() else null }

    private fun ContentValues.putNullableLong(key: String, value: Long?) {
        if (value == null) putNull(key) else put(key, value)
    }

    private fun ContentValues.putNullableString(key: String, value: String?) {
        if (value == null) putNull(key) else put(key, value)
    }

    private fun ContentValues.putBaseline(observation: Observation?) {
        if (observation == null) {
            putNull("baseline_source_url")
            putNull("baseline_value")
            putNull("baseline_summary")
            putNull("baseline_checked_at")
        } else {
            put("baseline_source_url", observation.sourceUrl)
            putNullableString("baseline_value", observation.value)
            put("baseline_summary", observation.summary)
            put("baseline_checked_at", observation.checkedAt)
        }
    }

    private fun Cursor.toSchedule(): Schedule {
        val baselineUrl = getStringOrNull("baseline_source_url")
        val baselineCheckedAt = getLongOrNull("baseline_checked_at")
        val baseline = if (baselineUrl != null && baselineCheckedAt != null) {
            Observation(
                status = ObservationStatus.VERIFIED,
                sourceUrl = baselineUrl,
                value = getStringOrNull("baseline_value"),
                summary = getStringOrNull("baseline_summary").orEmpty(),
                checkedAt = baselineCheckedAt,
            )
        } else {
            null
        }
        return Schedule(
            id = getLong(getColumnIndexOrThrow("id")),
            chatId = getLong(getColumnIndexOrThrow("chat_id")),
            title = getString(getColumnIndexOrThrow("title")),
            prompt = getString(getColumnIndexOrThrow("prompt")),
            kind = ScheduleKind.valueOf(getString(getColumnIndexOrThrow("kind")).uppercase()),
            cron = getStringOrNull("cron"),
            runAt = getLongOrNull("run_at"),
            timeZone = getString(getColumnIndexOrThrow("time_zone")),
            mode = ScheduleMode.valueOf(getString(getColumnIndexOrThrow("mode")).uppercase()),
            modelId = getString(getColumnIndexOrThrow("model_id")),
            enabled = getInt(getColumnIndexOrThrow("enabled")) != 0,
            revision = getInt(getColumnIndexOrThrow("revision")),
            nextRunAt = getLongOrNull("next_run_at"),
            createdAt = getLong(getColumnIndexOrThrow("created_at")),
            updatedAt = getLong(getColumnIndexOrThrow("updated_at")),
            completedAt = getLongOrNull("completed_at"),
            baseline = baseline,
        )
    }

    private fun Cursor.toRun(): ScheduleRun {
        val observationStatus = getStringOrNull("observation_status")
        val observation = observationStatus?.let {
            Observation(
                status = ObservationStatus.valueOf(it.uppercase()),
                sourceUrl = getStringOrNull("observation_source_url").orEmpty(),
                value = getStringOrNull("observation_value"),
                summary = getStringOrNull("observation_summary").orEmpty(),
                checkedAt = getLongOrNull("observation_checked_at") ?: 0L,
            )
        }
        return ScheduleRun(
            id = getLong(getColumnIndexOrThrow("id")),
            scheduleId = getLong(getColumnIndexOrThrow("schedule_id")),
            revision = getInt(getColumnIndexOrThrow("revision")),
            scheduledFor = getLong(getColumnIndexOrThrow("scheduled_for")),
            startedAt = getLong(getColumnIndexOrThrow("started_at")),
            finishedAt = getLongOrNull("finished_at"),
            status = RunStatus.valueOf(getString(getColumnIndexOrThrow("status")).uppercase()),
            error = getStringOrNull("error"),
            messageId = getLongOrNull("message_id"),
            observation = observation,
        )
    }

    private fun Cursor.getStringOrNull(name: String): String? {
        val index = getColumnIndexOrThrow(name)
        return if (isNull(index)) null else getString(index)
    }

    private fun Cursor.getLongOrNull(name: String): Long? {
        val index = getColumnIndexOrThrow(name)
        return if (isNull(index)) null else getLong(index)
    }

    private fun ScheduleKind.db(): String = name.lowercase()
    private fun ScheduleMode.db(): String = name.lowercase()
    private fun RunStatus.db(): String = name.lowercase()
    private fun ObservationStatus.db(): String = name.lowercase()

    private companion object {
        const val DB_NAME = "strawberry_schedules.db"
        const val DB_VERSION = 1
    }
}

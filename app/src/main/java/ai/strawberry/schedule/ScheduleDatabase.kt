package ai.strawberry.schedule

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper

/** Owns the schedule SQLite schema and maps database rows to the schedule models. */
internal class ScheduleDatabase(context: Context) :
    SQLiteOpenHelper(context.applicationContext, DB_NAME, null, DB_VERSION) {

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            "CREATE TABLE schedules (" +
                "id INTEGER PRIMARY KEY AUTOINCREMENT, " +
                "chat_id INTEGER NOT NULL, " +
                "agent_id INTEGER, " +
                "thread_id INTEGER, " +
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

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) {
            if (!hasColumn(db, "schedules", "agent_id")) {
                db.execSQL("ALTER TABLE schedules ADD COLUMN agent_id INTEGER")
            }
            if (!hasColumn(db, "schedules", "thread_id")) {
                db.execSQL("ALTER TABLE schedules ADD COLUMN thread_id INTEGER")
            }
        }
    }

    fun hasLegacyOwnershipRows(): Boolean =
        readableDatabase.rawQuery(
            "SELECT 1 FROM schedules WHERE agent_id IS NULL OR thread_id IS NULL LIMIT 1",
            null,
        ).use { it.moveToFirst() }

    fun backfillOwnership(strawberryId: Long) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            db.execSQL(
                "UPDATE schedules SET thread_id = chat_id WHERE thread_id IS NULL",
            )
            db.execSQL(
                "UPDATE schedules SET agent_id = ? WHERE agent_id IS NULL",
                arrayOf(strawberryId),
            )
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    private fun hasColumn(db: SQLiteDatabase, table: String, column: String): Boolean =
        db.rawQuery("PRAGMA table_info($table)", null).use { cursor ->
            var found = false
            while (cursor.moveToNext()) {
                if (cursor.getString(1) == column) found = true
            }
            found
        }

    fun getSchedule(id: Long): Schedule? =
        readableDatabase.query("schedules", null, "id = ?", arrayOf(id.toString()), null, null, null)
            .use { if (it.moveToFirst()) it.toSchedule() else null }

    fun listSchedules(): List<Schedule> =
        readableDatabase.query("schedules", null, null, null, null, null, "id ASC").use { cursor ->
            buildList { while (cursor.moveToNext()) add(cursor.toSchedule()) }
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

    private companion object {
        const val DB_NAME = "strawberry_schedules.db"
        const val DB_VERSION = 2
    }
}

internal fun Schedule.toValues(): ContentValues = ContentValues().apply {
    put("chat_id", threadId)
    put("agent_id", agentId)
    put("thread_id", threadId)
    put("title", title)
    put("prompt", prompt)
    put("kind", kind.db())
    putNullableString("cron", cron)
    putNullableLong("run_at", runAt)
    put("time_zone", timeZone)
    put("mode", mode.db())
    put("model_id", modelId)
    put("enabled", if (enabled) 1 else 0)
    put("revision", revision)
    putNullableLong("next_run_at", nextRunAt)
    put("created_at", createdAt)
    put("updated_at", updatedAt)
    putNullableLong("completed_at", completedAt)
    putBaseline(baseline)
}

internal fun ContentValues.putNullableLong(key: String, value: Long?) {
    if (value == null) putNull(key) else put(key, value)
}

internal fun ContentValues.putNullableString(key: String, value: String?) {
    if (value == null) putNull(key) else put(key, value)
}

internal fun ContentValues.putBaseline(observation: Observation?) {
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

internal fun Cursor.toSchedule(): Schedule {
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
        agentId = getLongOrNull("agent_id") ?: 0L,
        threadId = getLongOrNull("thread_id") ?: getLong(getColumnIndexOrThrow("chat_id")),
    )
}

internal fun Cursor.toRun(): ScheduleRun {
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

internal fun Cursor.getStringOrNull(name: String): String? {
    val index = getColumnIndexOrThrow(name)
    return if (isNull(index)) null else getString(index)
}

internal fun Cursor.getLongOrNull(name: String): Long? {
    val index = getColumnIndexOrThrow(name)
    return if (isNull(index)) null else getLong(index)
}

internal fun ScheduleKind.db(): String = name.lowercase()
internal fun ScheduleMode.db(): String = name.lowercase()
internal fun RunStatus.db(): String = name.lowercase()
internal fun ObservationStatus.db(): String = name.lowercase()

package ai.strawberry.tools

import ai.strawberry.agent.RunContext
import ai.strawberry.agent.Tool
import ai.strawberry.agent.ToolResult
import ai.strawberry.schedule.CronSchedule
import ai.strawberry.schedule.Observation
import ai.strawberry.schedule.ObservationStatus
import ai.strawberry.schedule.RunStatus
import ai.strawberry.schedule.Schedule
import ai.strawberry.schedule.ScheduleKind
import ai.strawberry.schedule.ScheduleMode
import ai.strawberry.schedule.ScheduleRules
import ai.strawberry.schedule.ScheduleScheduler
import ai.strawberry.schedule.ScheduleStore
import java.time.Clock
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.format.DateTimeParseException
import kotlin.coroutines.cancellation.CancellationException
import org.json.JSONArray
import org.json.JSONObject

/** Shared JSON shape returned by schedule management tools. */
fun existingScheduleJson(schedule: Schedule): JSONObject = JSONObject()
    .put("id", schedule.id)
    .put("chatId", schedule.chatId)
    .put("title", schedule.title)
    .put("prompt", schedule.prompt)
    .put("kind", schedule.kind.name.lowercase())
    .put("cron", schedule.cron ?: JSONObject.NULL)
    .put("runAt", schedule.runAt ?: JSONObject.NULL)
    .put("timeZone", schedule.timeZone)
    .put("mode", schedule.mode.name.lowercase())
    .put("modelId", schedule.modelId)
    .put("enabled", schedule.enabled)
    .put("revision", schedule.revision)
    .put("nextRunAt", schedule.nextRunAt ?: JSONObject.NULL)
    .put("completedAt", schedule.completedAt ?: JSONObject.NULL)
    .put("baseline", observationJson(schedule.baseline))

private fun observationJson(observation: Observation?): Any =
    if (observation == null) {
        JSONObject.NULL
    } else {
        JSONObject()
            .put("status", observation.status.name.lowercase())
            .put("sourceUrl", observation.sourceUrl)
            .put("value", observation.value ?: JSONObject.NULL)
            .put("summary", observation.summary)
            .put("checkedAt", observation.checkedAt)
    }

class ScheduleCreateTool(
    private val store: ScheduleStore,
    private val scheduler: ScheduleScheduler,
    private val hasApiKey: () -> Boolean,
    private val clock: Clock = Clock.systemDefaultZone(),
    private val defaultZone: () -> ZoneId = { ZoneId.systemDefault() },
    private val onScheduleCreated: () -> Unit = {},
) : Tool {

    override val name = "schedule_create"

    override fun schema(): JSONObject = functionSchema(
        name = name,
        description = "Create a background check that runs once later or on a cron schedule and " +
            "delivers its result into this chat.",
        properties = JSONObject()
            .put("title", JSONObject().put("type", "string"))
            .put("prompt", JSONObject().put("type", "string"))
            .put(
                "kind",
                JSONObject().put("type", "string").put("enum", JSONArray().put("once").put("recurring")),
            )
            .put("cron", JSONObject().put("type", "string").put("description", "5-field cron for recurring checks"))
            .put("runAt", JSONObject().put("type", "string").put("description", "ISO-8601 timestamp with offset for one-time checks"))
            .put("timeZone", JSONObject().put("type", "string").put("description", "IANA timezone; defaults to device timezone"))
            .put(
                "mode",
                JSONObject().put("type", "string").put("enum", JSONArray().put("report").put("monitor")),
            )
            .put("baselineObservation", baselineSchema()),
        required = listOf("title", "prompt", "kind"),
    )

    override suspend fun execute(args: JSONObject, ctx: RunContext): ToolResult {
        return try {
            if (ctx.info.isGroupThread) {
                return ToolResult.error("Schedules must be created from a direct chat with one owning agent.")
            }
            val now = clock.millis()
            val chatId = ctx.info.chatId
                ?: return ToolResult.error("schedule tools require an active chat")
            val modelId = ctx.info.modelId?.takeIf { it.isNotBlank() }
                ?: return ToolResult.error("schedule tools require an active model")
            val title = requiredText(args, "title")
            val prompt = requiredText(args, "prompt")
            val kind = parseKind(requiredText(args, "kind"))
            val mode = if (hasValue(args, "mode")) parseMode(requiredText(args, "mode")) else ScheduleMode.REPORT
            val timeZone = if (hasValue(args, "timeZone")) {
                requiredText(args, "timeZone")
            } else {
                defaultZone().id
            }
            ScheduleRules.zone(timeZone)

            val cron: String?
            val runAt: Long?
            if (kind == ScheduleKind.RECURRING) {
                cron = requiredText(args, "cron")
                runAt = null
            } else {
                cron = null
                runAt = parseRunAt(requiredText(args, "runAt"))
            }
            if (!hasApiKey()) {
                return ToolResult.error("No API key is saved. Add one in Settings before creating a schedule.")
            }
            val baseline = parseBaselineArg(args, "baselineObservation", now)
            val next = ScheduleRules.requireNextRun(kind, cron, runAt, timeZone, now)
                ?: return ToolResult.error("schedule has no upcoming run")

            val created = store.create(
                chatId = chatId,
                title = title,
                prompt = prompt,
                kind = kind,
                cron = cron,
                runAt = runAt,
                timeZone = timeZone,
                mode = mode,
                modelId = modelId,
                nextRunAt = next,
                baseline = baseline,
                now = now,
            )
            try {
                scheduler.replace(created)
            } catch (e: Exception) {
                store.delete(created.id)
                return ToolResult.error("couldn't schedule the check: ${e.message ?: "scheduling failed"}")
            }
            onScheduleCreated()
            ToolResult(true, existingScheduleJson(created).put("timing", timingText(created)))
        } catch (e: CancellationException) {
            throw e
        } catch (e: IllegalArgumentException) {
            ToolResult.error(e.message ?: "invalid arguments")
        } catch (e: Exception) {
            ToolResult.error("couldn't save the schedule: ${e.message ?: "storage failed"}")
        }
    }
}

class ScheduleListTool(private val store: ScheduleStore) : Tool {

    override val name = "schedule_list"

    override fun schema(): JSONObject = functionSchema(
        name = name,
        description = "List the scheduled checks stored on this device with their timing, mode, " +
            "enabled state, next run, baseline, and last run status.",
        properties = JSONObject(),
        required = emptyList(),
    )

    override suspend fun execute(args: JSONObject, ctx: RunContext): ToolResult {
        val chatId = ctx.info.chatId
            ?: return ToolResult.error("schedule tools require an active chat")
        val schedules = JSONArray()
        for (schedule in store.list().filter { it.chatId == chatId }) {
            val lastStatus = store.latestRun(schedule.id)?.status?.name ?: JSONObject.NULL
            schedules.put(existingScheduleJson(schedule).put("lastRunStatus", lastStatus))
        }
        return ToolResult(true, JSONObject().put("schedules", schedules))
    }
}

class ScheduleUpdateTool(
    private val store: ScheduleStore,
    private val scheduler: ScheduleScheduler,
    private val clock: Clock = Clock.systemDefaultZone(),
    private val defaultZone: () -> ZoneId = { ZoneId.systemDefault() },
) : Tool {

    override val name = "schedule_update"

    override fun schema(): JSONObject = functionSchema(
        name = name,
        description = "Update one scheduled check by id. Re-validates timing, increments its " +
            "revision, cancels old pending work, and schedules the next run when enabled.",
        properties = JSONObject()
            .put("id", JSONObject().put("type", "integer"))
            .put("title", JSONObject().put("type", "string"))
            .put("prompt", JSONObject().put("type", "string"))
            .put("kind", JSONObject().put("type", "string").put("enum", JSONArray().put("once").put("recurring")))
            .put("cron", JSONObject().put("type", "string"))
            .put("runAt", JSONObject().put("type", "string"))
            .put("timeZone", JSONObject().put("type", "string"))
            .put("mode", JSONObject().put("type", "string").put("enum", JSONArray().put("report").put("monitor")))
            .put("baselineObservation", baselineSchema())
            .put("enabled", JSONObject().put("type", "boolean")),
        required = listOf("id"),
    )

    override suspend fun execute(args: JSONObject, ctx: RunContext): ToolResult {
        return try {
            val now = clock.millis()
            val chatId = ctx.info.chatId
                ?: return ToolResult.error("schedule tools require an active chat")
            val id = parseId(args)
            val existing = store.get(id)?.takeIf { it.chatId == chatId }
                ?: return ToolResult.error("schedule not found: $id")

            val title = if (args.has("title")) requiredText(args, "title") else existing.title
            val prompt = if (args.has("prompt")) requiredText(args, "prompt") else existing.prompt
            val kind = if (hasValue(args, "kind")) parseKind(requiredText(args, "kind")) else existing.kind
            val mode = if (hasValue(args, "mode")) parseMode(requiredText(args, "mode")) else existing.mode
            val timeZone = if (hasValue(args, "timeZone")) {
                requiredText(args, "timeZone")
            } else {
                existing.timeZone.ifBlank { defaultZone().id }
            }
            ScheduleRules.zone(timeZone)

            var cron = if (args.has("cron")) nullableStringArg(args, "cron") else existing.cron
            var runAt = if (args.has("runAt")) nullableRunAtArg(args, "runAt") else existing.runAt
            if (kind == ScheduleKind.ONCE) cron = null else runAt = null

            val baseline = when {
                !args.has("baselineObservation") -> existing.baseline
                args.isNull("baselineObservation") -> null
                else -> parseBaselineArg(args, "baselineObservation", now)
            }
            val enabled = if (args.has("enabled")) {
                parseBooleanArg(args, "enabled")
                    ?: return ToolResult.error("enabled must be true or false")
            } else {
                existing.enabled
            }

            if (kind == ScheduleKind.ONCE && enabled && existing.completedAt != null && !args.has("runAt")) {
                return ToolResult.error("enabling a completed one-time schedule requires a new future runAt")
            }

            val nextRunAt: Long?
            if (enabled) {
                nextRunAt = ScheduleRules.requireNextRun(kind, cron, runAt, timeZone, now)
                    ?: return ToolResult.error("schedule has no upcoming run")
            } else {
                if (kind == ScheduleKind.RECURRING) {
                    require(!cron.isNullOrBlank()) { "cron is required for a recurring schedule" }
                    try {
                        CronSchedule.parse(cron)
                    } catch (e: IllegalArgumentException) {
                        throw IllegalArgumentException("invalid cron: ${e.message}", e)
                    }
                }
                nextRunAt = null
            }

            val updated = existing.copy(
                title = title,
                prompt = prompt,
                kind = kind,
                cron = cron,
                runAt = runAt,
                timeZone = timeZone,
                mode = mode,
                enabled = enabled,
                revision = existing.revision + 1,
                nextRunAt = nextRunAt,
                updatedAt = now,
                completedAt = if (enabled) null else existing.completedAt,
                baseline = baseline,
            )
            try {
                scheduler.cancel(id)
            } catch (e: Exception) {
                return ToolResult.error("couldn't schedule the check: ${e.message ?: "scheduling failed"}")
            }
            try {
                store.updateAndCancelActiveRuns(updated, now)
            } catch (e: Exception) {
                runCatching { if (existing.enabled && existing.nextRunAt != null) scheduler.replace(existing) }
                return ToolResult.error("couldn't save the schedule: ${e.message ?: "storage failed"}")
            }
            if (enabled) {
                try {
                    scheduler.replace(updated)
                } catch (e: Exception) {
                    runCatching { store.update(existing) }
                    runCatching { scheduler.cancel(id) }
                    runCatching { if (existing.enabled && existing.nextRunAt != null) scheduler.replace(existing) }
                    return ToolResult.error("couldn't schedule the check: ${e.message ?: "scheduling failed"}")
                }
            }
            ToolResult(true, existingScheduleJson(updated).put("timing", timingText(updated)))
        } catch (e: CancellationException) {
            throw e
        } catch (e: IllegalArgumentException) {
            ToolResult.error(e.message ?: "invalid arguments")
        } catch (e: Exception) {
            ToolResult.error("schedule update failed: ${e.message ?: "storage failed"}")
        }
    }
}

class SchedulePauseTool(
    private val store: ScheduleStore,
    private val scheduler: ScheduleScheduler,
    private val clock: Clock = Clock.systemDefaultZone(),
) : Tool {

    override val name = "schedule_pause"

    override fun schema(): JSONObject = functionSchema(
        name = name,
        description = "Pause one scheduled check by id: clears its next run and cancels pending work.",
        properties = JSONObject().put("id", JSONObject().put("type", "integer")),
        required = listOf("id"),
    )

    override suspend fun execute(args: JSONObject, ctx: RunContext): ToolResult {
        return try {
            val now = clock.millis()
            val chatId = ctx.info.chatId
                ?: return ToolResult.error("schedule tools require an active chat")
            val id = parseId(args)
            val existing = store.get(id)?.takeIf { it.chatId == chatId }
                ?: return ToolResult.error("schedule not found: $id")
            val updated = existing.copy(
                enabled = false,
                nextRunAt = null,
                revision = existing.revision + 1,
                updatedAt = now,
            )
            try {
                scheduler.cancel(id)
            } catch (e: Exception) {
                return ToolResult.error("couldn't schedule the check: ${e.message ?: "scheduling failed"}")
            }
            try {
                store.updateAndCancelActiveRuns(updated, now)
            } catch (e: Exception) {
                runCatching { if (existing.enabled && existing.nextRunAt != null) scheduler.replace(existing) }
                return ToolResult.error("couldn't save the schedule: ${e.message ?: "storage failed"}")
            }
            ToolResult(true, existingScheduleJson(updated).put("timing", timingText(updated)))
        } catch (e: CancellationException) {
            throw e
        } catch (e: IllegalArgumentException) {
            ToolResult.error(e.message ?: "invalid arguments")
        } catch (e: Exception) {
            ToolResult.error("schedule pause failed: ${e.message ?: "storage failed"}")
        }
    }
}

class ScheduleCancelTool(
    private val store: ScheduleStore,
    private val scheduler: ScheduleScheduler,
) : Tool {

    override val name = "schedule_cancel"

    override fun schema(): JSONObject = functionSchema(
        name = name,
        description = "Cancel and delete one scheduled check by id and its pending work. " +
            "Prior chat messages stay.",
        properties = JSONObject().put("id", JSONObject().put("type", "integer")),
        required = listOf("id"),
    )

    override suspend fun execute(args: JSONObject, ctx: RunContext): ToolResult {
        return try {
            val chatId = ctx.info.chatId
                ?: return ToolResult.error("schedule tools require an active chat")
            val id = parseId(args)
            val existing = store.get(id)?.takeIf { it.chatId == chatId }
                ?: return ToolResult.error("schedule not found: $id")
            try {
                scheduler.cancel(id)
            } catch (e: Exception) {
                return ToolResult.error("couldn't cancel the check: ${e.message ?: "scheduling failed"}")
            }
            try {
                store.delete(id)
            } catch (e: Exception) {
                runCatching { if (existing.enabled && existing.nextRunAt != null) scheduler.replace(existing) }
                return ToolResult.error("couldn't delete the schedule: ${e.message ?: "storage failed"}")
            }
            ToolResult(true, JSONObject().put("cancelled", id))
        } catch (e: CancellationException) {
            throw e
        } catch (e: IllegalArgumentException) {
            ToolResult.error(e.message ?: "invalid arguments")
        } catch (e: Exception) {
            ToolResult.error("schedule cancel failed: ${e.message ?: "storage failed"}")
        }
    }
}

class ScheduleRecordObservationTool(
    private val store: ScheduleStore,
    private val clock: Clock = Clock.systemDefaultZone(),
) : Tool {

    override val name = "schedule_record_observation"

    override fun schema(): JSONObject = functionSchema(
        name = name,
        description = "Record the result observed by the current scheduled run: verified with a " +
            "non-empty value, or unavailable with a null value. Only available inside a scheduled run.",
        properties = JSONObject()
            .put(
                "status",
                JSONObject().put("type", "string").put("enum", JSONArray().put("verified").put("unavailable")),
            )
            .put("sourceUrl", JSONObject().put("type", "string"))
            .put("summary", JSONObject().put("type", "string"))
            .put("value", JSONObject().put("type", "string").put("description", "required for verified; null for unavailable")),
        required = listOf("status", "sourceUrl", "summary"),
    )

    override suspend fun execute(args: JSONObject, ctx: RunContext): ToolResult {
        return try {
            val scheduleRun = ctx.info.scheduleRun
                ?: return ToolResult.error("schedule_record_observation is only available during a scheduled run")
            val statusText = requiredText(args, "status").lowercase()
            val status = when (statusText) {
                "verified" -> ObservationStatus.VERIFIED
                "unavailable" -> ObservationStatus.UNAVAILABLE
                else -> return ToolResult.error("status must be verified or unavailable")
            }
            val sourceUrl = requiredText(args, "sourceUrl")
            require(ScheduleRules.parseUrl(sourceUrl) != null) { "sourceUrl must be an http(s) URL" }
            val summary = requiredText(args, "summary")
            val value: String? = when (status) {
                ObservationStatus.VERIFIED -> requiredText(args, "value")
                ObservationStatus.UNAVAILABLE -> {
                    if (args.has("value") && !args.isNull("value")) {
                        return ToolResult.error("value must be null for an unavailable observation")
                    }
                    null
                }
            }

            val run = store.getRun(scheduleRun.runId)
                ?: return ToolResult.error("scheduled run not found")
            if (run.scheduleId != scheduleRun.scheduleId) {
                return ToolResult.error("scheduled run does not belong to this schedule")
            }
            if (run.status != RunStatus.RUNNING) {
                return ToolResult.error("scheduled run is not running")
            }
            if (run.observation != null) {
                return ToolResult.error("an observation is already recorded for this run")
            }

            val now = clock.millis()
            val observation = Observation(status, sourceUrl, value, summary, now)
            if (!store.recordObservation(scheduleRun.runId, scheduleRun.scheduleId, observation, now)) {
                return ToolResult.error("could not record the observation")
            }
            ToolResult(
                true,
                JSONObject()
                    .put("recorded", true)
                    .put("status", statusText)
                    .put("sourceUrl", sourceUrl)
                    .put("value", value ?: JSONObject.NULL)
                    .put("summary", summary),
            )
        } catch (e: IllegalArgumentException) {
            ToolResult.error(e.message ?: "invalid arguments")
        }
    }
}

private fun functionSchema(
    name: String,
    description: String,
    properties: JSONObject,
    required: List<String>,
): JSONObject = JSONObject()
    .put("type", "function")
    .put(
        "function",
        JSONObject()
            .put("name", name)
            .put("description", description)
            .put(
                "parameters",
                JSONObject()
                    .put("type", "object")
                    .put("properties", properties)
                    .put("required", JSONArray().apply { required.forEach { put(it) } }),
            ),
    )

private fun baselineSchema(): JSONObject = JSONObject()
    .put("type", "object")
    .put(
        "properties",
        JSONObject()
            .put("status", JSONObject().put("type", "string").put("enum", JSONArray().put("verified")))
            .put("sourceUrl", JSONObject().put("type", "string"))
            .put("value", JSONObject().put("type", "string"))
            .put("summary", JSONObject().put("type", "string")),
    )
    .put("required", JSONArray().put("status").put("sourceUrl").put("value").put("summary"))

private fun timingText(schedule: Schedule): String = when (schedule.kind) {
    ScheduleKind.ONCE -> "once at ${schedule.runAt?.let { Instant.ofEpochMilli(it).toString() } ?: "?"}"
    ScheduleKind.RECURRING -> "recurring (${schedule.cron ?: "?"}) in ${schedule.timeZone}"
}

private fun hasValue(args: JSONObject, key: String): Boolean = args.has(key) && !args.isNull(key)

private fun requiredText(args: JSONObject, key: String): String {
    require(hasValue(args, key)) { "$key is required" }
    val raw = args.opt(key)
    require(raw is String) { "$key must be a string" }
    val text = raw.trim()
    require(text.isNotEmpty()) { "$key must not be blank" }
    return text
}

private fun nullableStringArg(args: JSONObject, key: String): String? {
    if (!hasValue(args, key)) return null
    val raw = args.opt(key)
    require(raw is String) { "$key must be a string" }
    return raw.trim().takeIf { it.isNotEmpty() }
}

private fun parseId(args: JSONObject): Long {
    require(hasValue(args, "id")) { "id is required" }
    val raw = args.opt("id")
    val id = when (raw) {
        is Number -> raw.toLong()
        is String -> raw.trim().toLongOrNull()
        else -> null
    }
    require(id != null && id > 0) { "id must be a positive integer" }
    return id
}

private fun parseKind(text: String): ScheduleKind = when (text.lowercase()) {
    "once" -> ScheduleKind.ONCE
    "recurring" -> ScheduleKind.RECURRING
    else -> throw IllegalArgumentException("kind must be once or recurring")
}

private fun parseMode(text: String): ScheduleMode = when (text.lowercase()) {
    "report" -> ScheduleMode.REPORT
    "monitor" -> ScheduleMode.MONITOR
    else -> throw IllegalArgumentException("mode must be report or monitor")
}

private fun parseRunAt(text: String): Long {
    val trimmed = text.trim()
    require(trimmed.isNotEmpty()) { "runAt must not be blank" }
    return try {
        OffsetDateTime.parse(trimmed).toInstant().toEpochMilli()
    } catch (e: DateTimeParseException) {
        throw IllegalArgumentException("invalid runAt: expected ISO-8601 timestamp with offset")
    }
}

private fun nullableRunAtArg(args: JSONObject, key: String): Long? {
    if (!hasValue(args, key)) return null
    val raw = args.opt(key)
    require(raw is String) { "$key must be an ISO-8601 timestamp with offset" }
    return parseRunAt(raw)
}

private fun parseBaselineArg(args: JSONObject, key: String, now: Long): Observation? {
    if (!hasValue(args, key)) return null
    val raw = args.opt(key)
    require(raw is JSONObject) { "$key must be an object" }
    val observation = try {
        ScheduleRules.parseObservationJson(raw)
    } catch (e: IllegalArgumentException) {
        throw IllegalArgumentException("invalid $key: ${e.message}", e)
    }
    return observation?.copy(checkedAt = now)
}

private fun parseBooleanArg(args: JSONObject, key: String): Boolean? {
    val raw = args.opt(key) ?: return null
    return when (raw) {
        is Boolean -> raw
        is String -> when (raw.trim().lowercase()) {
            "true" -> true
            "false" -> false
            else -> null
        }
        else -> null
    }
}

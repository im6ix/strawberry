package ai.strawberry.tools

import ai.strawberry.schedule.Observation
import ai.strawberry.schedule.Schedule
import ai.strawberry.schedule.ScheduleKind
import ai.strawberry.schedule.ScheduleMode
import ai.strawberry.schedule.ScheduleRules
import java.time.Instant
import java.time.OffsetDateTime
import java.time.format.DateTimeParseException
import org.json.JSONArray
import org.json.JSONObject

fun existingScheduleJson(schedule: Schedule): JSONObject = JSONObject()
    .put("id", schedule.id)
    .put("chatId", schedule.chatId)
    .put("agentId", schedule.agentId)
    .put("threadId", schedule.threadId)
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

internal fun functionSchema(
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

internal fun baselineSchema(): JSONObject = JSONObject()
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

internal fun timingText(schedule: Schedule): String = when (schedule.kind) {
    ScheduleKind.ONCE -> "once at ${schedule.runAt?.let { Instant.ofEpochMilli(it).toString() } ?: "?"}"
    ScheduleKind.RECURRING -> "recurring (${schedule.cron ?: "?"}) in ${schedule.timeZone}"
}

internal fun hasValue(args: JSONObject, key: String): Boolean = args.has(key) && !args.isNull(key)

internal fun requiredText(args: JSONObject, key: String): String {
    require(hasValue(args, key)) { "$key is required" }
    val raw = args.opt(key)
    require(raw is String) { "$key must be a string" }
    val text = raw.trim()
    require(text.isNotEmpty()) { "$key must not be blank" }
    return text
}

internal fun nullableStringArg(args: JSONObject, key: String): String? {
    if (!hasValue(args, key)) return null
    val raw = args.opt(key)
    require(raw is String) { "$key must be a string" }
    return raw.trim().takeIf { it.isNotEmpty() }
}

internal fun parseId(args: JSONObject): Long {
    require(hasValue(args, "id")) { "id is required" }
    val raw = args.opt("id")
    val id = (raw as? Number)?.toLong() ?: (raw as? String)?.trim()?.toLongOrNull()
    require(id != null && id > 0) { "id must be a positive integer" }
    return id
}

internal fun parseKind(text: String): ScheduleKind = when (text.lowercase()) {
    "once" -> ScheduleKind.ONCE
    "recurring" -> ScheduleKind.RECURRING
    else -> throw IllegalArgumentException("kind must be once or recurring")
}

internal fun parseMode(text: String): ScheduleMode = when (text.lowercase()) {
    "report" -> ScheduleMode.REPORT
    "monitor" -> ScheduleMode.MONITOR
    else -> throw IllegalArgumentException("mode must be report or monitor")
}

internal fun parseRunAt(text: String): Long {
    val trimmed = text.trim()
    require(trimmed.isNotEmpty()) { "runAt must not be blank" }
    return try {
        OffsetDateTime.parse(trimmed).toInstant().toEpochMilli()
    } catch (e: DateTimeParseException) {
        throw IllegalArgumentException("invalid runAt: expected ISO-8601 timestamp with offset")
    }
}

internal fun nullableRunAtArg(args: JSONObject, key: String): Long? {
    if (!hasValue(args, key)) return null
    val raw = args.opt(key)
    require(raw is String) { "$key must be an ISO-8601 timestamp with offset" }
    return parseRunAt(raw)
}

internal fun parseBaselineArg(args: JSONObject, key: String, now: Long): Observation? {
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

internal fun parseBooleanArg(args: JSONObject, key: String): Boolean? {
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

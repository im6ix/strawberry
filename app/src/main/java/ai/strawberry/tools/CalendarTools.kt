package ai.strawberry.tools

import ai.strawberry.agent.Capability
import ai.strawberry.agent.RunContext
import ai.strawberry.agent.Tool
import ai.strawberry.agent.ToolResult
import ai.strawberry.calendar.CalendarColors
import ai.strawberry.calendar.CalendarEvent
import ai.strawberry.calendar.CalendarEventInput
import ai.strawberry.calendar.CalendarGateway
import ai.strawberry.calendar.CalendarInfo
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.ZonedDateTime
import kotlin.coroutines.cancellation.CancellationException
import org.json.JSONArray
import org.json.JSONObject

/** Builds the four calendar tools for one configured device gateway. */
fun calendarTools(
    gateway: CalendarGateway,
    clock: Clock = Clock.systemDefaultZone(),
    zone: ZoneId = ZoneId.systemDefault(),
): List<Tool> = listOf(
    CalendarListTool(gateway),
    CalendarEventsTool(gateway, clock, zone),
    CalendarCreateEventTool(gateway, clock, zone),
    CalendarUpdateEventTool(gateway, clock, zone),
    CalendarDeleteEventTool(gateway),
)

class CalendarListTool(private val gateway: CalendarGateway) : Tool {

    override val name = "calendar_list"
    override val capability: Capability = Capability.CALENDAR_READ

    override fun schema(): JSONObject = functionSchema(
        name = name,
        description = "List the device calendars available on this phone, including id, display " +
            "name, color, visibility, and whether each calendar is writable. Requires calendar " +
            "read permission.",
        properties = JSONObject(),
        required = emptyList(),
    )

    override suspend fun execute(args: JSONObject, ctx: RunContext): ToolResult {
        return try {
            ensureRead(gateway)?.let { return ToolResult.error(it) }
            val calendars = JSONArray()
            gateway.listCalendars().forEach { calendars.put(calendarJson(it)) }
            ToolResult(true, JSONObject().put("calendars", calendars).put("count", calendars.length()))
        } catch (e: CancellationException) {
            throw e
        } catch (e: SecurityException) {
            ToolResult.error("Calendar permission is not granted.")
        } catch (e: Exception) {
            ToolResult.error("couldn't list calendars: ${e.message ?: "unknown error"}")
        }
    }
}

class CalendarEventsTool(
    private val gateway: CalendarGateway,
    private val clock: Clock = Clock.systemDefaultZone(),
    private val zone: ZoneId = ZoneId.systemDefault(),
) : Tool {

    override val name = "calendar_events"
    override val capability: Capability = Capability.CALENDAR_READ

    override fun schema(): JSONObject = functionSchema(
        name = name,
        description = "List calendar events in a time range (default: the next 30 days), " +
            "optionally filtered by calendarId or search text. Returns at most $MAX_EVENT_RESULTS " +
            "events, including recurring occurrences; narrow the range or query if truncated. " +
            "Requires calendar read permission.",
        properties = JSONObject()
            .put("calendarId", JSONObject().put("type", "integer"))
            .put("start", JSONObject().put("type", "string").put("description", "ISO-8601 start or epoch millis; defaults to now"))
            .put("end", JSONObject().put("type", "string").put("description", "ISO-8601 end or epoch millis; defaults to start + 30 days"))
            .put("query", JSONObject().put("type", "string").put("description", "Optional text filter on title, location, or description")),
        required = emptyList(),
    )

    override suspend fun execute(args: JSONObject, ctx: RunContext): ToolResult {
        return try {
            ensureRead(gateway)?.let { return ToolResult.error(it) }
            val calendarId = optionalLongArg(args, "calendarId")
            val start = parseOptionalTime(args, "start", zone) ?: clock.millis()
            val end = parseOptionalTime(args, "end", zone) ?: (start + DEFAULT_RANGE_MS)
            require(end > start) { "end must be after start" }
            val query = nullableStringArg(args, "query")?.takeIf { it.isNotBlank() }
            val allEvents = gateway.listEvents(calendarId, start, end, query)
            val truncated = allEvents.size > MAX_EVENT_RESULTS
            val events = JSONArray()
            allEvents.take(MAX_EVENT_RESULTS).forEach { events.put(eventJson(it)) }
            ToolResult(
                true,
                JSONObject()
                    .put("events", events)
                    .put("count", events.length())
                    .put("truncated", truncated)
                    .put("start", Instant.ofEpochMilli(start).toString())
                    .put("end", Instant.ofEpochMilli(end).toString()),
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: IllegalArgumentException) {
            ToolResult.error(e.message ?: "invalid arguments")
        } catch (e: SecurityException) {
            ToolResult.error("Calendar permission is not granted.")
        } catch (e: Exception) {
            ToolResult.error("couldn't read calendar events: ${e.message ?: "unknown error"}")
        }
    }
}

class CalendarCreateEventTool(
    private val gateway: CalendarGateway,
    private val clock: Clock = Clock.systemDefaultZone(),
    private val zone: ZoneId = ZoneId.systemDefault(),
) : Tool {

    override val name = "calendar_create_event"
    override val capability: Capability = Capability.CALENDAR_WRITE

    override fun schema(): JSONObject = functionSchema(
        name = name,
        description = "Create a calendar event. If color is requested, uses a per-event color " +
            "when the provider supports it, otherwise places the event in a dedicated " +
            "color-group calendar (optionally named with colorGroup, for example Exams) and " +
            "reports which mechanism was used.",
        properties = JSONObject()
            .put("title", JSONObject().put("type", "string"))
            .put("start", JSONObject().put("type", "string").put("description", "ISO-8601 start or epoch millis"))
            .put("end", JSONObject().put("type", "string").put("description", "ISO-8601 end or epoch millis"))
            .put("calendarId", JSONObject().put("type", "integer").put("description", "Target calendar; defaults to the first writable calendar"))
            .put("allDay", JSONObject().put("type", "boolean"))
            .put("location", JSONObject().put("type", "string"))
            .put("description", JSONObject().put("type", "string"))
            .put("timeZone", JSONObject().put("type", "string").put("description", "IANA timezone for the event"))
            .put("color", JSONObject().put("type", "string").put("description", "Named or #RRGGBB color"))
            .put("colorGroup", JSONObject().put("type", "string").put("description", "Dedicated calendar name used if per-event colors are not supported (e.g. Exams)")),
        required = listOf("title", "start", "end"),
    )

    override suspend fun execute(args: JSONObject, ctx: RunContext): ToolResult {
        return try {
            ensureWriteAndRead(gateway)?.let { return ToolResult.error(it) }
            val title = requiredText(args, "title")
            val start = requireTime(args, "start", zone)
            val end = requireTime(args, "end", zone)
            require(end > start) { "end must be after start" }
            val allDay = parseOptionalBoolean(args, "allDay") ?: false
            val location = nullableStringArg(args, "location")
            val description = nullableStringArg(args, "description")
            val timeZone = nullableTimeZone(args)
            val input = CalendarEventInput(
                title = title,
                startMillis = start,
                endMillis = end,
                allDay = allDay,
                location = location,
                description = description,
                timeZone = timeZone,
            )
            val requestedCalendarId = optionalLongArg(args, "calendarId") ?: defaultWritableCalendar(gateway).id
            val requestedCalendar = findWritableCalendar(gateway, requestedCalendarId)
            val color = parseColorArg(args)
            val groupName = nullableStringArg(args, "colorGroup")
            val plan = resolveColorPlan(gateway, requestedCalendar, color, groupName)
            val eventId = gateway.insertEvent(plan.calendarId, input, plan.eventColor)
            val event = gateway.getEvent(eventId)
                ?: return ToolResult.error("calendar event was created but could not be read back: $eventId")
            if (event.calendarId != plan.calendarId) {
                return ToolResult.error(
                    "calendar event was created in calendar ${event.calendarId} instead of ${plan.calendarId}: $eventId",
                )
            }
            val result = eventJson(event).apply {
                put("created", true)
                put("eventId", eventId)
                put("calendarId", event.calendarId)
                put("colorMechanism", plan.mechanism)
                put("requestedColor", color?.let(CalendarColors::format) ?: JSONObject.NULL)
                put("colorNote", plan.note ?: JSONObject.NULL)
            }
            ToolResult(true, result)
        } catch (e: CancellationException) {
            throw e
        } catch (e: IllegalArgumentException) {
            ToolResult.error(e.message ?: "invalid arguments")
        } catch (e: SecurityException) {
            ToolResult.error("Calendar permission is not granted.")
        } catch (e: Exception) {
            ToolResult.error("couldn't create the calendar event: ${e.message ?: "unknown error"}")
        }
    }
}

class CalendarUpdateEventTool(
    private val gateway: CalendarGateway,
    private val clock: Clock = Clock.systemDefaultZone(),
    private val zone: ZoneId = ZoneId.systemDefault(),
) : Tool {

    override val name = "calendar_update_event"
    override val capability: Capability = Capability.CALENDAR_WRITE

    override fun schema(): JSONObject = functionSchema(
        name = name,
        description = "Update an existing calendar event by id. Omitted fields stay unchanged. " +
            "If color changes and the provider ignores per-event colors, the event moves to a " +
            "dedicated color-group calendar and the result reports which mechanism was used.",
        properties = JSONObject()
            .put("eventId", JSONObject().put("type", "integer"))
            .put("calendarId", JSONObject().put("type", "integer"))
            .put("title", JSONObject().put("type", "string"))
            .put("start", JSONObject().put("type", "string"))
            .put("end", JSONObject().put("type", "string"))
            .put("allDay", JSONObject().put("type", "boolean"))
            .put("location", JSONObject().put("type", "string"))
            .put("description", JSONObject().put("type", "string"))
            .put("timeZone", JSONObject().put("type", "string"))
            .put("color", JSONObject().put("type", "string"))
            .put("colorGroup", JSONObject().put("type", "string")),
        required = listOf("eventId"),
    )

    override suspend fun execute(args: JSONObject, ctx: RunContext): ToolResult {
        return try {
            ensureWriteAndRead(gateway)?.let { return ToolResult.error(it) }
            val eventId = requireLongArg(args, "eventId")
            val existing = gateway.getEvent(eventId)
                ?: return ToolResult.error("calendar event not found: $eventId")
            val targetCalendarId = optionalLongArg(args, "calendarId") ?: existing.calendarId
            val targetCalendar = findWritableCalendar(gateway, targetCalendarId)
            val title = if (args.has("title")) requiredText(args, "title") else existing.title
            val start = if (args.has("start")) requireTime(args, "start", zone) else existing.startMillis
            val end = if (args.has("end")) requireTime(args, "end", zone) else existing.endMillis
            require(end > start) { "end must be after start" }
            val allDay = parseOptionalBoolean(args, "allDay") ?: existing.allDay
            val location = if (args.has("location")) nullableStringArg(args, "location") else existing.location
            val description = if (args.has("description")) nullableStringArg(args, "description") else existing.description
            val timeZone = if (args.has("timeZone")) nullableTimeZone(args) else existing.timeZone
            val input = CalendarEventInput(
                title = title,
                startMillis = start,
                endMillis = end,
                allDay = allDay,
                location = location,
                description = description,
                timeZone = timeZone,
            )
            val requestedColor = if (args.has("color")) parseColorArg(args) else existing.eventColor
            val groupName = nullableStringArg(args, "colorGroup")
            val plan = if (args.has("color")) {
                resolveColorPlan(gateway, targetCalendar, requestedColor, groupName)
            } else {
                ColorPlan(
                    eventColor = existing.eventColor,
                    calendarId = targetCalendar.id,
                    mechanism = if (requestedColor == null && existing.eventColor == null) {
                        "none"
                    } else {
                        "event_color"
                    },
                    note = null,
                )
            }
            val updated = gateway.updateEvent(eventId, plan.calendarId, input, plan.eventColor)
            if (!updated) return ToolResult.error("calendar event could not be updated: $eventId")
            var actualEventId = eventId
            var event = gateway.getEvent(eventId)
                ?: return ToolResult.error("calendar event could not be read after update: $eventId")
            var moveNote: String? = null
            if (event.calendarId != plan.calendarId) {
                actualEventId = gateway.insertEvent(plan.calendarId, input, plan.eventColor)
                event = gateway.getEvent(actualEventId)
                    ?: return ToolResult.error("calendar event was moved but could not be read back: $actualEventId")
                if (event.calendarId != plan.calendarId) {
                    return ToolResult.error(
                        "calendar event was recreated in calendar ${event.calendarId} instead of ${plan.calendarId}: $actualEventId",
                    )
                }
                if (!gateway.deleteEvent(eventId)) {
                    moveNote = "the previous event $eventId could not be removed from its " +
                        "calendar; delete it with calendar_delete_event if it still appears."
                }
            }
            val result = eventJson(event).apply {
                put("updated", true)
                put("eventId", actualEventId)
                if (actualEventId != eventId) put("previousEventId", eventId)
                if (moveNote != null) put("moveNote", moveNote)
                put("calendarId", event.calendarId)
                put("colorMechanism", plan.mechanism)
                put("requestedColor", requestedColor?.let(CalendarColors::format) ?: JSONObject.NULL)
                put("colorNote", plan.note ?: JSONObject.NULL)
            }
            ToolResult(true, result)
        } catch (e: CancellationException) {
            throw e
        } catch (e: IllegalArgumentException) {
            ToolResult.error(e.message ?: "invalid arguments")
        } catch (e: SecurityException) {
            ToolResult.error("Calendar permission is not granted.")
        } catch (e: Exception) {
            ToolResult.error("couldn't update the calendar event: ${e.message ?: "unknown error"}")
        }
    }
}

class CalendarDeleteEventTool(private val gateway: CalendarGateway) : Tool {

    override val name = "calendar_delete_event"
    override val capability: Capability = Capability.CALENDAR_WRITE

    override fun schema(): JSONObject = functionSchema(
        name = name,
        description = "Delete a calendar event by id. Requires calendar write permission.",
        properties = JSONObject().put("eventId", JSONObject().put("type", "integer")),
        required = listOf("eventId"),
    )

    override suspend fun execute(args: JSONObject, ctx: RunContext): ToolResult {
        return try {
            ensureWriteAndRead(gateway)?.let { return ToolResult.error(it) }
            val eventId = requireLongArg(args, "eventId")
            val existing = gateway.getEvent(eventId)
                ?: return ToolResult.error("calendar event not found: $eventId")
            if (!gateway.deleteEvent(eventId)) {
                return ToolResult.error("calendar event could not be deleted: $eventId")
            }
            ToolResult(
                true,
                JSONObject()
                    .put("deleted", true)
                    .put("eventId", eventId)
                    .put("title", existing.title)
                    .put("calendarId", existing.calendarId),
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: IllegalArgumentException) {
            ToolResult.error(e.message ?: "invalid arguments")
        } catch (e: SecurityException) {
            ToolResult.error("Calendar permission is not granted.")
        } catch (e: Exception) {
            ToolResult.error("couldn't delete the calendar event: ${e.message ?: "unknown error"}")
        }
    }
}

private data class ColorPlan(
    val eventColor: Int?,
    val calendarId: Long,
    val mechanism: String,
    val note: String?,
)

private fun resolveColorPlan(
    gateway: CalendarGateway,
    requestedCalendar: CalendarInfo,
    color: Int?,
    colorGroup: String?,
): ColorPlan {
    if (color == null) {
        return ColorPlan(null, requestedCalendar.id, "none", null)
    }
    if (gateway.supportsEventColors()) {
        return ColorPlan(
            eventColor = color,
            calendarId = requestedCalendar.id,
            mechanism = "event_color",
            note = "Stored using the per-event color ${CalendarColors.format(color)}.",
        )
    }
    val groupName = colorGroup?.trim()?.takeIf { it.isNotEmpty() }
        ?: "Strawberry ${CalendarColors.label(color)}"
    val groupId = gateway.findOrCreateColorGroupCalendar(groupName, color)
    return ColorPlan(
        eventColor = null,
        calendarId = groupId,
        mechanism = "color_group_calendar",
        note = "This calendar provider ignores per-event colors, so the event was placed in " +
            "dedicated color-group calendar \"$groupName\" (${CalendarColors.format(color)}).",
    )
}

private suspend fun ensureRead(gateway: CalendarGateway): String? {
    if (gateway.hasReadPermission()) return null
    val granted = gateway.requestPermissions(read = true, write = false)
    return if (granted || gateway.hasReadPermission()) {
        null
    } else {
        "Calendar permission is not granted. Allow calendar access to continue."
    }
}

private suspend fun ensureWriteAndRead(gateway: CalendarGateway): String? {
    if (gateway.hasWritePermission() && gateway.hasReadPermission()) return null
    val granted = gateway.requestPermissions(read = true, write = true)
    return if (granted || (gateway.hasReadPermission() && gateway.hasWritePermission())) {
        null
    } else {
        "Calendar permission is not granted. Allow calendar access to continue."
    }
}

private fun defaultWritableCalendar(gateway: CalendarGateway): CalendarInfo {
    val calendars = gateway.listCalendars()
    return calendars.firstOrNull { it.writable && it.visible }
        ?: calendars.firstOrNull { it.writable }
        ?: throw IllegalStateException("no writable calendar found on this device")
}

private fun findWritableCalendar(gateway: CalendarGateway, calendarId: Long): CalendarInfo {
    val calendar = gateway.listCalendars().firstOrNull { it.id == calendarId }
        ?: throw IllegalArgumentException("calendar not found: $calendarId")
    require(calendar.writable) { "calendar is read-only: ${calendar.displayName}" }
    return calendar
}

private fun parseColorArg(args: JSONObject): Int? {
    val raw = nullableStringArg(args, "color") ?: return null
    return CalendarColors.parse(raw)
        ?: throw IllegalArgumentException("color must be a named color or #RRGGBB")
}

private fun requireTime(args: JSONObject, key: String, zone: ZoneId): Long =
    parseOptionalTime(args, key, zone)
        ?: throw IllegalArgumentException("$key is required")

private fun parseOptionalTime(args: JSONObject, key: String, zone: ZoneId): Long? {
    if (!hasValue(args, key)) return null
    val raw = args.opt(key)
    return when (raw) {
        is Number -> raw.toLong()
        is String -> parseTimeText(raw, key, zone)
        null -> throw IllegalArgumentException("$key must be an ISO-8601 timestamp or epoch millis")
        else -> throw IllegalArgumentException("$key must be an ISO-8601 timestamp or epoch millis")
    }
}

private fun parseTimeText(raw: String, key: String, zone: ZoneId): Long {
    val text = raw.trim()
    require(text.isNotEmpty()) { "$key must not be blank" }
    fun attempt(block: () -> Long): Long? = runCatching(block).getOrNull()
    return attempt { Instant.parse(text).toEpochMilli() }
        ?: attempt { OffsetDateTime.parse(text).toInstant().toEpochMilli() }
        ?: attempt { ZonedDateTime.parse(text).toInstant().toEpochMilli() }
        ?: attempt { LocalDateTime.parse(text).atZone(zone).toInstant().toEpochMilli() }
        ?: attempt { LocalDate.parse(text).atStartOfDay(zone).toInstant().toEpochMilli() }
        ?: throw IllegalArgumentException("$key must be an ISO-8601 timestamp or epoch millis")
}

private fun nullableTimeZone(args: JSONObject): String? {
    if (!args.has("timeZone")) return null
    if (args.isNull("timeZone")) return null
    val raw = args.opt("timeZone")
    require(raw is String) { "timeZone must be a string" }
    val text = raw.trim()
    if (text.isEmpty()) return null
    try {
        ZoneId.of(text)
    } catch (e: Exception) {
        throw IllegalArgumentException("invalid timeZone: $text", e)
    }
    return text
}

private fun optionalLongArg(args: JSONObject, key: String): Long? {
    if (!hasValue(args, key)) return null
    val raw = args.opt(key)
    val value = (raw as? Number)?.toLong() ?: (raw as? String)?.trim()?.toLongOrNull()
    require(value != null) { "$key must be an integer" }
    return value
}

private fun requireLongArg(args: JSONObject, key: String): Long =
    optionalLongArg(args, key) ?: throw IllegalArgumentException("$key is required")

private fun parseOptionalBoolean(args: JSONObject, key: String): Boolean? {
    if (!hasValue(args, key)) return null
    return parseBooleanArg(args, key)
}

private fun calendarJson(calendar: CalendarInfo): JSONObject = JSONObject()
    .put("id", calendar.id)
    .put("name", calendar.displayName)
    .put("displayName", calendar.displayName)
    .put("accountName", calendar.accountName ?: JSONObject.NULL)
    .put("ownerAccount", calendar.ownerAccount ?: JSONObject.NULL)
    .put("color", calendar.color?.let(CalendarColors::format) ?: JSONObject.NULL)
    .put("accessLevel", calendar.accessLevel)
    .put("visible", calendar.visible)
    .put("writable", calendar.writable)

private fun eventJson(event: CalendarEvent?): JSONObject {
    if (event == null) return JSONObject()
    return JSONObject()
        .put("id", event.id)
        .put("calendarId", event.calendarId)
        .put("calendarName", event.calendarName ?: JSONObject.NULL)
        .put("title", event.title)
        .put("start", Instant.ofEpochMilli(event.startMillis).toString())
        .put("end", Instant.ofEpochMilli(event.endMillis).toString())
        .put("startMillis", event.startMillis)
        .put("endMillis", event.endMillis)
        .put("allDay", event.allDay)
        .put("location", event.location ?: JSONObject.NULL)
        .put("description", event.description ?: JSONObject.NULL)
        .put("color", event.eventColor?.let(CalendarColors::format) ?: JSONObject.NULL)
        .put("calendarColor", event.calendarColor?.let(CalendarColors::format) ?: JSONObject.NULL)
        .put("timeZone", event.timeZone ?: JSONObject.NULL)
}

private const val DEFAULT_RANGE_MS = 30L * 24L * 60L * 60L * 1000L
private const val MAX_EVENT_RESULTS = 100

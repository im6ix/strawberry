package ai.strawberry.calendar

import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.net.Uri
import android.provider.CalendarContract
import java.util.TimeZone

/** Android CalendarContract implementation with an on-device event-color support probe. */
class AndroidCalendarGateway(
    context: Context,
    private val permissions: CalendarPermissions = AndroidCalendarPermissions(context),
) : CalendarGateway {

    private val appContext = context.applicationContext
    private val resolver = appContext.contentResolver

    @Volatile
    private var eventColorSupport: Boolean? = null

    /** When the last probe ran; failed probes are retried at most once per hour per process. */
    @Volatile
    private var eventColorProbedAt: Long = 0L

    override fun hasReadPermission(): Boolean = permissions.hasRead()

    override fun hasWritePermission(): Boolean = permissions.hasWrite()

    override suspend fun requestPermissions(read: Boolean, write: Boolean): Boolean =
        permissions.request(read, write)

    override fun listCalendars(): List<CalendarInfo> {
        val projection = arrayOf(
            CalendarContract.Calendars._ID,
            CalendarContract.Calendars.CALENDAR_DISPLAY_NAME,
            CalendarContract.Calendars.ACCOUNT_NAME,
            CalendarContract.Calendars.ACCOUNT_TYPE,
            CalendarContract.Calendars.OWNER_ACCOUNT,
            CalendarContract.Calendars.CALENDAR_COLOR,
            CalendarContract.Calendars.CALENDAR_ACCESS_LEVEL,
            CalendarContract.Calendars.VISIBLE,
        )
        val out = mutableListOf<CalendarInfo>()
        resolver.query(
            CalendarContract.Calendars.CONTENT_URI,
            projection,
            null,
            null,
            "${CalendarContract.Calendars.CALENDAR_DISPLAY_NAME} COLLATE NOCASE ASC",
        )?.use { cursor ->
            while (cursor.moveToNext()) {
                val access = cursor.getIntOrZero(CalendarContract.Calendars.CALENDAR_ACCESS_LEVEL)
                val color = cursor.getIntOrNull(CalendarContract.Calendars.CALENDAR_COLOR)
                out += CalendarInfo(
                    id = cursor.getLongOrZero(CalendarContract.Calendars._ID),
                    displayName = cursor.getStringOrEmpty(CalendarContract.Calendars.CALENDAR_DISPLAY_NAME),
                    accountName = cursor.getStringOrNull(CalendarContract.Calendars.ACCOUNT_NAME),
                    accountType = cursor.getStringOrNull(CalendarContract.Calendars.ACCOUNT_TYPE),
                    ownerAccount = cursor.getStringOrNull(CalendarContract.Calendars.OWNER_ACCOUNT),
                    color = color,
                    accessLevel = access,
                    visible = cursor.getIntOrZero(CalendarContract.Calendars.VISIBLE) != 0,
                    writable = access >= CalendarContract.Calendars.CAL_ACCESS_CONTRIBUTOR,
                )
            }
        }
        return out
    }

    override fun listEvents(
        calendarId: Long?,
        startMillis: Long,
        endMillis: Long,
        query: String?,
    ): List<CalendarEvent> {
        val calendars = listCalendars().associateBy { it.id }
        val projection = arrayOf(
            CalendarContract.Instances.EVENT_ID,
            CalendarContract.Instances.CALENDAR_ID,
            CalendarContract.Instances.TITLE,
            CalendarContract.Instances.BEGIN,
            CalendarContract.Instances.END,
            CalendarContract.Instances.ALL_DAY,
            CalendarContract.Instances.EVENT_LOCATION,
            CalendarContract.Instances.DESCRIPTION,
            CalendarContract.Instances.EVENT_COLOR,
            CalendarContract.Instances.EVENT_TIMEZONE,
        )
        val selection = StringBuilder()
        val args = mutableListOf<String>()
        selection.append("${CalendarContract.Events.DELETED} = 0")
        if (calendarId != null) {
            selection.append(" AND ${CalendarContract.Instances.CALENDAR_ID} = ?")
            args += calendarId.toString()
        }
        val search = query?.trim().orEmpty()
        if (search.isNotEmpty()) {
            selection.append(
                " AND (${CalendarContract.Instances.TITLE} LIKE ?" +
                    " OR ${CalendarContract.Instances.DESCRIPTION} LIKE ?" +
                    " OR ${CalendarContract.Instances.EVENT_LOCATION} LIKE ?)",
            )
            val like = "%$search%"
            args += like
            args += like
            args += like
        }
        val uri = ContentUris.appendId(
            ContentUris.appendId(CalendarContract.Instances.CONTENT_URI.buildUpon(), startMillis),
            endMillis,
        ).build()
        val out = mutableListOf<CalendarEvent>()
        resolver.query(
            uri,
            projection,
            selection.toString(),
            args.toTypedArray(),
            "${CalendarContract.Instances.BEGIN} ASC",
        )?.use { cursor ->
            while (cursor.moveToNext()) {
                val start = cursor.getLongOrZero(CalendarContract.Instances.BEGIN)
                val rawEnd = cursor.getLongOrNull(CalendarContract.Instances.END)
                val end = rawEnd?.takeIf { it > start } ?: (start + DEFAULT_EVENT_DURATION_MS)
                val calId = cursor.getLongOrZero(CalendarContract.Instances.CALENDAR_ID)
                val calendar = calendars[calId]
                out += CalendarEvent(
                    id = cursor.getLongOrZero(CalendarContract.Instances.EVENT_ID),
                    calendarId = calId,
                    calendarName = calendar?.displayName,
                    title = cursor.getStringOrEmpty(CalendarContract.Instances.TITLE),
                    startMillis = start,
                    endMillis = end,
                    allDay = cursor.getIntOrZero(CalendarContract.Instances.ALL_DAY) != 0,
                    location = cursor.getStringOrNull(CalendarContract.Instances.EVENT_LOCATION),
                    description = cursor.getStringOrNull(CalendarContract.Instances.DESCRIPTION),
                    eventColor = cursor.getIntOrNull(CalendarContract.Instances.EVENT_COLOR),
                    calendarColor = calendar?.color,
                    timeZone = cursor.getStringOrNull(CalendarContract.Instances.EVENT_TIMEZONE),
                )
            }
        }
        return out
    }

    override fun getEvent(eventId: Long): CalendarEvent? {
        val calendars = listCalendars().associateBy { it.id }
        val projection = arrayOf(
            CalendarContract.Events._ID,
            CalendarContract.Events.CALENDAR_ID,
            CalendarContract.Events.TITLE,
            CalendarContract.Events.DTSTART,
            CalendarContract.Events.DTEND,
            CalendarContract.Events.ALL_DAY,
            CalendarContract.Events.EVENT_LOCATION,
            CalendarContract.Events.DESCRIPTION,
            CalendarContract.Events.EVENT_COLOR,
            CalendarContract.Events.EVENT_TIMEZONE,
        )
        return resolver.query(
            ContentUris.withAppendedId(CalendarContract.Events.CONTENT_URI, eventId),
            projection,
            null,
            null,
            null,
        )?.use { cursor ->
            if (!cursor.moveToFirst()) return@use null
            val start = cursor.getLongOrZero(CalendarContract.Events.DTSTART)
            val rawEnd = cursor.getLongOrNull(CalendarContract.Events.DTEND)
            val end = rawEnd?.takeIf { it > start } ?: (start + DEFAULT_EVENT_DURATION_MS)
            val calId = cursor.getLongOrZero(CalendarContract.Events.CALENDAR_ID)
            val calendar = calendars[calId]
            CalendarEvent(
                id = cursor.getLongOrZero(CalendarContract.Events._ID),
                calendarId = calId,
                calendarName = calendar?.displayName,
                title = cursor.getStringOrEmpty(CalendarContract.Events.TITLE),
                startMillis = start,
                endMillis = end,
                allDay = cursor.getIntOrZero(CalendarContract.Events.ALL_DAY) != 0,
                location = cursor.getStringOrNull(CalendarContract.Events.EVENT_LOCATION),
                description = cursor.getStringOrNull(CalendarContract.Events.DESCRIPTION),
                eventColor = cursor.getIntOrNull(CalendarContract.Events.EVENT_COLOR),
                calendarColor = calendar?.color,
                timeZone = cursor.getStringOrNull(CalendarContract.Events.EVENT_TIMEZONE),
            )
        }
    }

    override fun insertEvent(calendarId: Long, input: CalendarEventInput, eventColor: Int?): Long {
        val values = eventValues(calendarId, input, eventColor)
        val uri = resolver.insert(CalendarContract.Events.CONTENT_URI, values)
            ?: error("the calendar provider did not create the event")
        val id = ContentUris.parseId(uri)
        if (id <= 0L) error("the calendar provider returned an invalid event id")
        return id
    }

    override fun updateEvent(
        eventId: Long,
        calendarId: Long,
        input: CalendarEventInput,
        eventColor: Int?,
    ): Boolean {
        val values = eventValues(calendarId, input, eventColor)
        val updated = resolver.update(
            CalendarContract.Events.CONTENT_URI,
            values,
            "${CalendarContract.Events._ID} = ?",
            arrayOf(eventId.toString()),
        )
        return updated > 0
    }

    override fun deleteEvent(eventId: Long): Boolean {
        val deleted = resolver.delete(
            CalendarContract.Events.CONTENT_URI,
            "${CalendarContract.Events._ID} = ?",
            arrayOf(eventId.toString()),
        )
        return deleted > 0
    }

    override fun supportsEventColors(): Boolean {
        if (eventColorSupport == true) return true
        val now = System.currentTimeMillis()
        if (now - eventColorProbedAt < COLOR_PROBE_RETRY_MS) return false
        eventColorProbedAt = now
        val result = runCatching { probeEventColors() }.getOrDefault(false)
        if (result) eventColorSupport = true
        return result
    }

    override fun findOrCreateColorGroupCalendar(name: String, color: Int): Long {
        val cleanName = name.trim().ifBlank { "Strawberry ${CalendarColors.label(color)}" }
        val existing = listCalendars().firstOrNull {
            it.writable &&
                it.accountName == LOCAL_ACCOUNT_NAME &&
                it.accountType == LOCAL_ACCOUNT_TYPE &&
                it.displayName.equals(cleanName, ignoreCase = true)
        }
        if (existing != null) {
            if (existing.color == color) return existing.id
            if (updateCalendarColor(existing.id, color)) return existing.id
        }
        val values = ContentValues().apply {
            put(CalendarContract.Calendars.ACCOUNT_NAME, LOCAL_ACCOUNT_NAME)
            put(CalendarContract.Calendars.ACCOUNT_TYPE, LOCAL_ACCOUNT_TYPE)
            put(CalendarContract.Calendars.NAME, cleanName)
            put(CalendarContract.Calendars.CALENDAR_DISPLAY_NAME, cleanName)
            put(CalendarContract.Calendars.CALENDAR_COLOR, color)
            put(CalendarContract.Calendars.CALENDAR_ACCESS_LEVEL, CalendarContract.Calendars.CAL_ACCESS_OWNER)
            put(CalendarContract.Calendars.OWNER_ACCOUNT, LOCAL_ACCOUNT_NAME)
            put(CalendarContract.Calendars.CALENDAR_TIME_ZONE, TimeZone.getDefault().id)
            put(CalendarContract.Calendars.VISIBLE, 1)
            put(CalendarContract.Calendars.SYNC_EVENTS, 1)
        }
        val uri = CalendarContract.Calendars.CONTENT_URI.buildUpon()
            .appendQueryParameter(CalendarContract.CALLER_IS_SYNCADAPTER, "true")
            .appendQueryParameter(CalendarContract.Calendars.ACCOUNT_NAME, LOCAL_ACCOUNT_NAME)
            .appendQueryParameter(CalendarContract.Calendars.ACCOUNT_TYPE, LOCAL_ACCOUNT_TYPE)
            .build()
        val inserted = resolver.insert(uri, values)
            ?: error("the calendar provider did not create the color-group calendar")
        val id = ContentUris.parseId(inserted)
        if (id <= 0L) error("the calendar provider returned an invalid calendar id")
        return id
    }

    private fun updateCalendarColor(calendarId: Long, color: Int): Boolean = runCatching {
        resolver.update(
            CalendarContract.Calendars.CONTENT_URI,
            ContentValues().apply { put(CalendarContract.Calendars.CALENDAR_COLOR, color) },
            "${CalendarContract.Calendars._ID} = ?",
            arrayOf(calendarId.toString()),
        ) > 0
    }.getOrDefault(false)

    private fun eventValues(
        calendarId: Long,
        input: CalendarEventInput,
        eventColor: Int?,
    ): ContentValues = ContentValues().apply {
        put(CalendarContract.Events.CALENDAR_ID, calendarId)
        put(CalendarContract.Events.TITLE, input.title)
        put(CalendarContract.Events.DTSTART, input.startMillis)
        put(CalendarContract.Events.DTEND, input.endMillis)
        put(CalendarContract.Events.ALL_DAY, if (input.allDay) 1 else 0)
        putNullable(CalendarContract.Events.EVENT_LOCATION, input.location)
        putNullable(CalendarContract.Events.DESCRIPTION, input.description)
        val timeZone = input.timeZone?.takeIf { it.isNotBlank() }
            ?: if (input.allDay) "UTC" else TimeZone.getDefault().id
        put(CalendarContract.Events.EVENT_TIMEZONE, timeZone)
        put(CalendarContract.Events.EVENT_END_TIMEZONE, timeZone)
        if (eventColor == null) {
            putNull(CalendarContract.Events.EVENT_COLOR)
        } else {
            put(CalendarContract.Events.EVENT_COLOR, eventColor)
        }
    }

    /** Inserts a throwaway event, checks whether EVENT_COLOR survives, and always removes it. */
    private fun probeEventColors(): Boolean {
        val writable = listCalendars().filter { it.writable }
        val calendar = writable.firstOrNull { it.isStrawberryOwned() && it.visible }
            ?: writable.firstOrNull { it.isStrawberryOwned() }
            ?: writable.firstOrNull { it.visible }
            ?: writable.firstOrNull()
            ?: return false
        val now = System.currentTimeMillis()
        val probeColor = 0xFF3366CC.toInt()
        val probeInput = CalendarEventInput(
            title = "Strawberry color check",
            startMillis = now + PROBE_OFFSET_MS,
            endMillis = now + PROBE_OFFSET_MS + 60_000L,
            allDay = false,
        )
        val uri = resolver.insert(
            CalendarContract.Events.CONTENT_URI,
            eventValues(calendar.id, probeInput, probeColor),
        ) ?: return false
        val id = runCatching { ContentUris.parseId(uri) }.getOrNull() ?: return false
        if (id <= 0L) return false
        return try {
            val readBack = queryEventColor(id)
            if (readBack == probeColor) return true
            val updateColor = 0xFFCC3366.toInt()
            val updated = resolver.update(
                CalendarContract.Events.CONTENT_URI,
                ContentValues().apply { put(CalendarContract.Events.EVENT_COLOR, updateColor) },
                "${CalendarContract.Events._ID} = ?",
                arrayOf(id.toString()),
            )
            updated > 0 && queryEventColor(id) == updateColor
        } finally {
            runCatching {
                resolver.delete(
                    CalendarContract.Events.CONTENT_URI,
                    "${CalendarContract.Events._ID} = ?",
                    arrayOf(id.toString()),
                )
            }
        }
    }

    private fun CalendarInfo.isStrawberryOwned(): Boolean =
        accountName == LOCAL_ACCOUNT_NAME && accountType == LOCAL_ACCOUNT_TYPE

    private fun queryEventColor(eventId: Long): Int? {
        return resolver.query(
            CalendarContract.Events.CONTENT_URI,
            arrayOf(CalendarContract.Events.EVENT_COLOR),
            "${CalendarContract.Events._ID} = ?",
            arrayOf(eventId.toString()),
            null,
        )?.use { cursor ->
            if (!cursor.moveToFirst()) null else cursor.getIntOrNull(CalendarContract.Events.EVENT_COLOR)
        }
    }

    private fun ContentValues.putNullable(key: String, value: String?) {
        if (value == null) putNull(key) else put(key, value)
    }

    private fun Cursor.getStringOrNull(name: String): String? {
        val index = getColumnIndexOrThrow(name)
        return if (index < 0 || isNull(index)) null else getString(index)
    }

    private fun Cursor.getStringOrEmpty(name: String): String = getStringOrNull(name).orEmpty()

    private fun Cursor.getLongOrNull(name: String): Long? {
        val index = getColumnIndexOrThrow(name)
        return if (index < 0 || isNull(index)) null else getLong(index)
    }

    private fun Cursor.getLongOrZero(name: String): Long = getLongOrNull(name) ?: 0L

    private fun Cursor.getIntOrNull(name: String): Int? {
        val index = getColumnIndexOrThrow(name)
        if (index < 0 || isNull(index)) return null
        val value = getInt(index)
        return value
    }

    private fun Cursor.getIntOrZero(name: String): Int = getIntOrNull(name) ?: 0

    private companion object {
        const val DEFAULT_EVENT_DURATION_MS = 60L * 60L * 1000L
        const val PROBE_OFFSET_MS = 10L * 24L * 60L * 60L * 1000L
        const val COLOR_PROBE_RETRY_MS = 60L * 60L * 1000L
        const val LOCAL_ACCOUNT_NAME = "Strawberry"
        const val LOCAL_ACCOUNT_TYPE = "LOCAL"
    }
}

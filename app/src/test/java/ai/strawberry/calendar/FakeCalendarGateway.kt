package ai.strawberry.calendar

class FakeCalendarGateway(
    var supportsColors: Boolean = true,
) : CalendarGateway {

    val calendars = mutableListOf(
        CalendarInfo(
            id = 1L,
            displayName = "Personal",
            accountName = "me@example.com",
            accountType = "com.google",
            ownerAccount = "me@example.com",
            color = CalendarColors.parse("blue"),
            accessLevel = 700,
            visible = true,
            writable = true,
        ),
    )
    val events = linkedMapOf<Long, CalendarEvent>()
    var nextEventId = 100L
    var nextCalendarId = 200L
    var honorsCalendarMoves = true
    var failDeleteEvent = false
    var readGranted = true
    var writeGranted = true
    var grantOnRequest = false
    val requests = mutableListOf<Pair<Boolean, Boolean>>()
    val colorGroupCalls = mutableListOf<Pair<String, Int>>()

    override fun hasReadPermission(): Boolean = readGranted
    override fun hasWritePermission(): Boolean = writeGranted
    override suspend fun requestPermissions(read: Boolean, write: Boolean): Boolean {
        requests += read to write
        if (grantOnRequest) {
            if (read) readGranted = true
            if (write) writeGranted = true
        }
        return (!read || readGranted) && (!write || writeGranted)
    }

    override fun listCalendars(): List<CalendarInfo> = calendars.toList()

    override fun listEvents(
        calendarId: Long?,
        startMillis: Long,
        endMillis: Long,
        query: String?,
    ): List<CalendarEvent> = events.values.filter { event ->
        (calendarId == null || event.calendarId == calendarId) &&
            event.startMillis < endMillis && event.endMillis > startMillis &&
            (query.isNullOrBlank() || listOfNotNull(event.title, event.location, event.description)
                .any { it.contains(query, ignoreCase = true) })
    }

    override fun getEvent(eventId: Long): CalendarEvent? = events[eventId]

    override fun insertEvent(calendarId: Long, input: CalendarEventInput, eventColor: Int?): Long {
        val id = nextEventId++
        val calendar = calendars.firstOrNull { it.id == calendarId }
        events[id] = CalendarEvent(
            id = id,
            calendarId = calendarId,
            calendarName = calendar?.displayName,
            title = input.title,
            startMillis = input.startMillis,
            endMillis = input.endMillis,
            allDay = input.allDay,
            location = input.location,
            description = input.description,
            eventColor = if (supportsColors) eventColor else null,
            calendarColor = calendar?.color,
            timeZone = input.timeZone,
        )
        return id
    }

    override fun updateEvent(
        eventId: Long,
        calendarId: Long,
        input: CalendarEventInput,
        eventColor: Int?,
    ): Boolean {
        val existing = events[eventId] ?: return false
        val effectiveCalendarId = if (honorsCalendarMoves) calendarId else existing.calendarId
        val calendar = calendars.firstOrNull { it.id == effectiveCalendarId }
        events[eventId] = existing.copy(
            calendarId = effectiveCalendarId,
            calendarName = calendar?.displayName,
            title = input.title,
            startMillis = input.startMillis,
            endMillis = input.endMillis,
            allDay = input.allDay,
            location = input.location,
            description = input.description,
            eventColor = if (supportsColors) eventColor else null,
            calendarColor = calendar?.color,
            timeZone = input.timeZone,
        )
        return true
    }

    override fun deleteEvent(eventId: Long): Boolean =
        if (failDeleteEvent) false else events.remove(eventId) != null

    override fun supportsEventColors(): Boolean = supportsColors

    override fun findOrCreateColorGroupCalendar(name: String, color: Int): Long {
        colorGroupCalls += name to color
        val existing = calendars.firstOrNull {
            it.writable &&
                it.accountName == "Strawberry" &&
                it.accountType == "LOCAL" &&
                it.displayName.equals(name, ignoreCase = true)
        }
        if (existing != null) {
            val index = calendars.indexOf(existing)
            calendars[index] = existing.copy(color = color)
            return existing.id
        }
        val id = nextCalendarId++
        calendars += CalendarInfo(
            id = id,
            displayName = name,
            accountName = "Strawberry",
            accountType = "LOCAL",
            ownerAccount = "Strawberry",
            color = color,
            accessLevel = 700,
            visible = true,
            writable = true,
        )
        return id
    }
}
